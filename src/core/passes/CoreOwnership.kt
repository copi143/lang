package lumos.core.passes

import lumos.ast.*
import lumos.ast.core.*
import lumos.core.pipeline.projectRuntimeArguments
import lumos.sema.isObjType
import lumos.sema.resultParts
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Core AST 上的统一所有权数据流分析（docs/ownership.md §9 期 2/3）。
 *
 * 三个投影共用本类的状态与工具：末次使用（后向活性遍，产出 AST 上的
 * move 位）、唯一性格（值格状态机，读取 move 位）、失败回滚偏序。
 * 遍历本体按投影分居扩展文件——结构与 CoreToLow 的宿主+扩展同款：
 * - [CoreOwnershipLastUse]：luResolve* 前向解析 + luStmtB/luExprB 后向活性；
 * - [CoreOwnershipUniq]：analyzeFun/block/stmt/expr/call 值格遍历；
 * - [CoreOwnershipFailOrder]：failBlock/failStmt/failExpr/failCall 偏序遍历。
 * 新增语法形态需在三个投影的遍历方法里同步（形态枚举见各文件）。
 *
 * 本文件承载：投影共享的状态字段（作用域栈 CoreScopes、逃逸窗口、
 * LastUse 的 id 表与活性集）、状态工具（markShared/markBorrowed/join
 * 等格运算）、FFI 逃逸窗口管理、公共入口（[analyze]/[analyzeUniq]/
 * [failPlansOf]）。期 3 引入「已取址」格——pin scope、deref (ptr[])
 * 产生借用，借用期间禁止 COW 优化（skip），强制走 rt_cow_slot /
 * rt_set_slot_obj。配套 `-Xdump-ownership` 决策链输出供 LSP 与调试使用。
 *
 * 调用时序与旧管线一致：先 LastUse（move 位就位），再失败计划
 * （failPlanViolation 写入函数节点，coreNeedsUniqueVariant 据此判定唯一
 * 变体），最后唯一性。合并入口 [analyze] 按此次序一次执行；管线分步调用
 * 以在步骤之间插入形态验证。
 */
class CoreOwnership(internal val program: CoreProgram) {
    /** 是否启用决策链转储（-Xdump-ownership）。 */
    internal val dumpOwnership: Boolean = System.getProperty("lang.dump.ownership") == "true"

    /** 当前函数的 ANF 别名表(临时名 → 源名)。 */
    internal var anfAliases: Map<String, String> = emptyMap()

    /** 决策记录（LSP hover 与 -Xdump-ownership 的数据源）。 */
    val decisions = mutableListOf<OwnershipDecision>()

    /** 决策记录条目，用于 -Xdump-ownership 输出。 */
    private data class Decision(
        val stage: String,          // 阶段：LastUse/FailOrder/Uniq
        val kind: String,           // 类型：move/borrow/cow_skip/unique_call/release等
        val name: String,           // 变量名或调用名
        val reason: String,         // 决策理由
        val span: String,           // 源码位置
    )

    /** 所有权格：独占 / 共享 / 已取址（借用，含嵌套深度） / 已逃逸。 */
    internal sealed class State {
        object Uniq : State()
        object Shared : State()
        data class Borrowed(val depth: Int = 1) : State()
        object Escaped : State()
    }

    /** 逃逸窗口：esc/own 打开，end 关闭。 */
    internal data class EscapeWindow(
        val varName: String,           // 逃逸的变量名
        val kind: EscapeKind,          // esc / own
        val openSpan: String,          // 打开位置
        val callee: String,            // 调用的 FFI 函数
        var closed: Boolean = false,   // 是否已闭合
        var closeSpan: String? = null, // 关闭位置
    ) {
        enum class EscapeKind { ESC, OWN }
    }

    /** 当前函数的活跃逃逸窗口栈。 */
    internal val escapeWindows = ArrayDeque<EscapeWindow>()

    /** 失败偏序累加器：hasWrite/hasFail/violation 语义同原 CoreFailOrder。 */
    internal class Acc {
        var hasWrite = false
        var hasFail = false
        var violation = false
    }

    /** 统一分析结果：唯一性格两变体 + 失败回滚计划（FailOrder 投影）。 */
    class Result(
        val normal: Map<CoreFunction, CoreFnAnalysis>,
        val unique: Map<CoreFunction, CoreFnAnalysis>,
        val failPlans: Map<CoreFunction, Boolean>,
    )

    /** 唯一性格投影（不含失败计划），供管线分步调用。 */
    class UniqResult(
        val normal: Map<CoreFunction, CoreFnAnalysis>,
        val unique: Map<CoreFunction, CoreFnAnalysis>,
    )

    internal val funDecls = program.functions.associateBy { it.name }
    internal val variantNames = (program.decls.filterIsInstance<VariantTypeDecl>()
        .flatMap { it.variants.map { v -> v.name } } +
            program.decls.filterIsInstance<EnumDecl>().flatMap { it.rows.map { r -> r.name } }).toSet()
    private val markNames = program.decls.filterIsInstance<MarkDecl>().map { it.name }.toSet()
    internal val scopes = CoreScopes<State>()
    internal val breaks = ArrayDeque<MutableList<Map<String, State>>>()
    internal val continues = ArrayDeque<MutableList<Map<String, State>>>()
    internal val loopLabels = ArrayDeque<String?>()

    internal var skip = Collections.newSetFromMap(IdentityHashMap<CoreAssignStmt, Boolean>())
    internal var uniqueCalls = Collections.newSetFromMap(IdentityHashMap<CoreCallExpr, Boolean>())

    // ---------------------------------------- 末次使用投影（原 CoreLastUse）

    internal val useIds = IdentityHashMap<CoreNameExpr, Int>()
    internal val lvIds = IdentityHashMap<CoreNameLValue, Int>()
    internal val bindIds = IdentityHashMap<CoreBindStmt, Int>()
    internal val forIds = IdentityHashMap<CoreForStmt, Int>()
    internal val localIds = mutableSetOf<Int>()
    internal val lambdaUses = IdentityHashMap<CoreLambdaExpr, List<Int>>()
    internal val lambdaUseStack = ArrayDeque<MutableList<Int>>()
    internal val live = mutableSetOf<Int>()

    /**
     * move 位记录开关(LastUse 两遍法的第二遍才开):不动点的早期迭代
     * 活性尚不全,只写不清的 move 位若在此时落钉就永久错——第一遍
     * 只推进活性到不动点,第二遍用收敛后的稳定集落位。
     */
    internal var luRecording = false
    /** 每个活动循环的 (标签, 循环之后的活跃集)；break@label 据此选目标。 */
    internal val loopExits = ArrayDeque<Pair<String?, Set<Int>>>()
    internal var loopDepth = 0

    /** 失败计划所需的 var 对象参数名集（逐函数切换，原 CoreFailOrder 的通道）。 */
    internal var varObjParams = setOf<String>()

    internal fun isFlatSema(ty: SemaType): Boolean = (ty as? SemaType.Struct)?.name in program.flat


    // ------------------------------------------------------ 失败偏序（FailOrder 投影）


    // ----- 状态工具 -----

    internal fun unwrapCoreName(e: CoreExpr): CoreNameExpr? = when (e) {
        is CoreNameExpr -> e
        else -> null
    }

    internal fun moved(e: CoreExpr): CoreNameExpr? = unwrapCoreName(e)?.takeIf { it.move }

    internal fun delete(name: String) = scopes.delete(name)

    internal fun stateOf(name: String): State? = scopes.lookup(name)

    internal fun markShared(name: String) {
        scopes.frameOf(name)?.let { frame ->
            val old = frame[name]
            val newState = when (old) {
                null -> State.Shared
                is State.Borrowed -> State.Borrowed(old.depth)
                else -> State.Shared
            }
            frame[name] = newState
        }
    }

    /** 标记借用：进入 pin scope 或 deref 时调用。若已是 Borrowed 则 depth+1，否则置为 Borrowed(1)。 */
    internal fun markBorrowed(name: String) {
        scopes.frameOf(name)?.let { frame ->
            val old = frame[name]
            val newState = when (old) {
                null -> State.Borrowed(1)
                is State.Borrowed -> State.Borrowed(old.depth + 1)
                else -> State.Borrowed(1)
            }
            frame[name] = newState
        }
    }

    /** 结束借用：退出 pin scope 或 deref 生命周期时调用。depth-1，归零转 Shared。 */
    internal fun unmarkBorrowed(name: String) {
        scopes.frameOf(name)?.let { frame ->
            val old = frame[name]
            val newState = when (old) {
                is State.Borrowed -> if (old.depth > 1) State.Borrowed(old.depth - 1) else State.Shared
                else -> old
            }
            newState?.let { frame[name] = it }
        }
    }

    /** 从表达式中提取变量名（仅支持 CoreNameExpr），用于借用追踪而不产生副作用。 */
    internal fun extractVarName(e: CoreExpr): String? = when (e) {
        is CoreNameExpr -> e.name
        else -> null
    }

    /**
     * pin scope 的首绑定（即被 pin 的变量）进入借用，块作用域结束后恢复。
     * 借用是 Uniq 投影专有的概念（操作 scopes），只有 Uniq 投影调用本函数。
     */
    internal inline fun <R> pinBorrowed(block: CoreBlock, body: () -> R): R {
        val pinnedName = block.stmts.firstOrNull()?.let { (it as? CoreBindStmt)?.name }
        pinnedName?.let { markBorrowed(it) }
        try {
            return body()
        } finally {
            pinnedName?.let { unmarkBorrowed(it) }
        }
    }

    /** deref (ptr[]) 使接收者（本地变量时）进入借用；仅 Uniq 投影在遍历子节点后调用。 */
    internal fun markDerefBorrowed(receiver: CoreExpr) {
        extractVarName(receiver)?.let { markBorrowed(it) }
    }

    /** 具名调用的目标与展开后的实参表（receiver 前置）；callee 非具名返回 null。 */
    internal data class CallTarget(
        val name: String,
        val args: List<CoreExpr>,
        /** callee 名字是局部槽(函数值变量/参数,SlotResolve 已分配 slotId)——
         *  间接调用:Check 层按函数值类型核对过实参,所有权层保守处理,
         *  不按全局函数表投影(名字可能遮蔽同名全局函数,签名无关)。 */
        val fromSlot: Boolean,
    )

    internal fun callTargetOf(e: CoreCallExpr): CallTarget? = when (val c = e.callee) {
        is CoreNameExpr -> CallTarget(c.name, e.args, c.slotId != null)
        is CoreFieldExpr -> CallTarget(c.field, listOf(c.receiver) + e.args, false)
        else -> null
    }

    internal fun snapshot(): Map<String, State> = scopes.snapshot()

    internal fun restore(snap: Map<String, State>) = scopes.restore(snap)

    internal fun join(a: Map<String, State>, b: Map<String, State>): Map<String, State> {
        val m = a.toMutableMap()
        for ((k, v) in b) {
            val av = m[k]
            m[k] = when {
                av == null -> v
                v == State.Shared -> State.Shared
                av == State.Shared -> State.Shared
                av is State.Borrowed && v is State.Borrowed -> State.Borrowed(maxOf(av.depth, v.depth))
                av == State.Escaped || v == State.Escaped -> State.Escaped
                else -> State.Shared
            }
        }
        return m
    }

    internal fun raisedSince(entry: Map<String, State>): Boolean {
        val cur = snapshot()
        return entry.any { (k, v) ->
            v == State.Uniq && (cur[k] == State.Shared || cur[k] is State.Borrowed || cur[k] == State.Escaped)
        }
    }

    /** 记录决策链，供 -Xdump-ownership 输出。 */
    internal fun recordDecision(stage: String, kind: String, name: String, reason: String, span: String) {
        decisions += OwnershipDecision(stage, kind, name, reason, span)
        if (dumpOwnership) {
            println("[OWNERSHIP] $stage | $kind | $name | $reason @ $span")
        }
    }

    // prov：表达式结果可能别名的局部绑定集合；null = 来源未知（视为 Shared）
    internal fun stateFromProv(prov: Set<String>?): State = when {
        prov == null -> State.Shared
        prov.isEmpty() -> State.Uniq
        else -> {
            prov.forEach(::markShared)
            State.Shared
        }
    }

    // ------------------------------------------------------------ 逃逸窗口管理

    /** 打开逃逸窗口：esc/own 参数在 FFI 调用时打开。 */
    internal fun openEscapeWindow(varName: String, kind: EscapeWindow.EscapeKind, callee: String, span: String) {
        escapeWindows.addLast(EscapeWindow(varName, kind, span, callee))
        val kindStr = if (kind == EscapeWindow.EscapeKind.ESC) "esc" else "own"
        recordDecision("Uniq", "escape_open", varName, "$kindStr 逃逸窗口打开 -> $callee", span)
    }

    /** 关闭逃逸窗口：end 参数或函数返回时关闭。匹配 varName + callee + 未闭合。 */
    internal fun closeEscapeWindow(varName: String, callee: String, span: String) {
        val window = escapeWindows.lastOrNull { it.varName == varName && !it.closed && it.callee == callee }
        window?.let {
            it.closed = true
            it.closeSpan = span
            recordDecision("Uniq", "escape_close", varName, "逃逸窗口关闭 <- $callee", span)
        }
    }

    /** 检查未闭合的逃逸窗口，产生资源警告。 */
    internal fun checkUnclosedEscapeWindows(coreFun: CoreFunction) {
        for (w in escapeWindows) {
            if (!w.closed) {
                val kindStr = if (w.kind == EscapeWindow.EscapeKind.ESC) "esc" else "own"
                recordDecision("Uniq", "escape_leak", w.varName, "逃逸窗口未闭合（缺 end 调用），设计性泄漏：$kindStr ${w.callee} @ ${w.openSpan}", w.openSpan)
            }
        }
    }

    /** 检测引用环：identity 字段指回自身。 */
    fun detectReferenceCycles() {
        // 简化实现：检查 identity struct 字段是否直接或间接指向自身
        // 完整实现需要构建对象图并做环检测
        for (decl in program.decls.filterIsInstance<StructDecl>()) {
            if (decl.identity) {
                // 检查字段是否包含自身类型（TypeAst 层面检查 NamedType）
                for (field in decl.fields) {
                    if (field.type is NamedType && field.type.name == decl.name) {
                        recordDecision("Uniq", "ref_cycle", decl.name, "identity struct ${decl.name} 字段 ${field.name} 直接引用自身，必然泄漏", decl.span.toString())
                    }
                }
            }
        }
    }

    /** 处理 FFI 调用的逃逸标记注解：esc/own 参数开窗，own 返回记录逃逸，end 返回关闭匹配窗口。 */
    internal fun handleFfiEscapeMarkers(fn: CoreFunction, args: List<CoreExpr>, span: String) {
        if (!fn.isFfi) return
        val runtimeArgs = projectRuntimeArguments(fn, args, "CoreOwnership")
        // 处理参数的逃逸标记(签名元数据:FunDecl 参数注解穿入 CoreFunction)
        fn.params.forEachIndexed { i, p ->
            if (i < runtimeArgs.size) {
                val escapeMarker = fn.paramEscapes.getOrNull(i)
                if (escapeMarker == "esc" || escapeMarker == "own") {
                    val argExpr = runtimeArgs[i].expr
                    val varName = extractVarName(argExpr) ?: "anon"
                    val kind = if (escapeMarker == "own") EscapeWindow.EscapeKind.OWN else EscapeWindow.EscapeKind.ESC
                    openEscapeWindow(varName, kind, fn.name, span)
                }
            }
        }
        // 处理返回位的逃逸标记
        val retEscapeMarker = fn.retEscape
        if (retEscapeMarker == "own") {
            recordDecision("Uniq", "escape_ret", "ret", "返回值带 own 标记，已逃逸", span)
        } else if (retEscapeMarker == "end") {
            // 匹配同一 callee 的最近未闭合窗口；若有多个 esc/own 参数，优先关闭同名（varName 未知时回退到任一）
            val window = escapeWindows.lastOrNull { it.callee == fn.name && !it.closed }
            window?.let {
                it.closed = true
                it.closeSpan = span
                recordDecision("Uniq", "escape_close", "ret", "end 标记关闭逃逸窗口 <- ${fn.name}", span)
            } ?: recordDecision("Uniq", "escape_end_unmatched", "ret", "end 标记但无匹配的打开窗口: ${fn.name}", span)
        }
    }

    // ------------------------------------------------------------ 唯一性（Uniq 投影）

    /**
     * 失败回滚计划（FailOrder 投影）。管线在唯一性之前调用本方法：
     * failPlanViolation 写入函数节点后，coreNeedsUniqueVariant 才能据此
     * 判定唯一变体的存在性。
     */
    fun failPlansOf(): Map<CoreFunction, Boolean> = failPlans()

    /**
     * 统一入口（测试与独立使用）：先失败计划，后唯一性（与旧
     * CoreFailOrder → CoreUniq 次序一致）。
     */
    fun analyze(): Result {
        analyzeLastUse()
        // 引用环检测仅需全程一次（遍历所有 struct 定义），不放在 per-function 的 analyzeFun 中。
        detectReferenceCycles()
        val plans = failPlans()
        val normal = IdentityHashMap<CoreFunction, CoreFnAnalysis>()
        val unique = IdentityHashMap<CoreFunction, CoreFnAnalysis>()
        for (coreFun in program.functions) {
            normal[coreFun] = analyzeVariant(coreFun, varParamsUnique = false)
            if (needsUniqueVariant(coreFun)) {
                unique[coreFun] = analyzeVariant(coreFun, varParamsUnique = true)
            }
        }
        return Result(normal, unique, plans)
    }

    /**
     * 唯一性格（Uniq 投影），与 [failPlansOf] 分两步调用：
     * 读取函数节点上已有的 failPlanViolation（上一步写入）。
     */
    fun analyzeUniq(): UniqResult {
        val normal = IdentityHashMap<CoreFunction, CoreFnAnalysis>()
        val unique = IdentityHashMap<CoreFunction, CoreFnAnalysis>()
        for (coreFun in program.functions) {
            normal[coreFun] = analyzeVariant(coreFun, varParamsUnique = false)
            if (needsUniqueVariant(coreFun)) {
                unique[coreFun] = analyzeVariant(coreFun, varParamsUnique = true)
            }
        }
        return UniqResult(normal, unique)
    }

    // flat struct 是纯值，无 rc，不属于对象世界
    internal fun isTrackable(ty: SemaType): Boolean = isCoreTrackableType(ty, program.flat)

    // 非 failable 收 var 对象参数的函数直接克隆；
    // failable 只有在「写之后不会失败」（无回滚压力）时才克隆唯一版本
    internal fun needsUniqueVariant(coreFun: CoreFunction): Boolean =
        coreNeedsUniqueVariant(coreFun, program.flat)

    // 普通变体里 failable 的 var 对象参数：violation → 入口 rt_clone（天然唯一）；
    // 否则入口 rt_retain（共享计数以保失败时原对象不动）
    internal fun cloneAtEntry(coreFun: CoreFunction): Boolean =
        coreFun.failPlanViolation != false


}
