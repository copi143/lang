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
 * 三个投影合入一个类：末次使用（原 CoreLastUse 的后向活性遍，产出 AST 上
 * 的 move 位）、唯一性格（原 CoreUniq 规则，读取 move 位）、失败回滚偏序
 * （原 CoreFailOrder 规则）。三者共用同一作用域骨架（CoreScopes）与
 * funDecls / variantNames / markNames / 运行时函数表，替换原先各写一遍的
 * 三次独立遍历；新增语法形态只需在一个类的三组遍历方法里同步。
 *
 * 期 3 扩展：引入「已取址」格——pin scope、deref (ptr[]) 产生借用，
 * 借用期间禁止 COW 优化（skip），强制走 rt_cow_slot / rt_set_slot_obj。
 * 配套 `-Xdump-ownership` 决策链输出供 LSP 与调试使用。
 *
 * 调用时序与旧管线一致：先 LastUse（move 位就位），再失败计划
 * （failPlanViolation 写入函数节点，coreNeedsUniqueVariant 据此判定唯一
 * 变体），最后唯一性。合并入口 [analyze] 按此次序一次执行；管线分步调用
 * 以在步骤之间插入形态验证。
 */
class CoreOwnership(private val program: CoreProgram) {
    /** 是否启用决策链转储（-Xdump-ownership）。 */
    private val dumpOwnership: Boolean = System.getProperty("lang.dump.ownership") == "true"

    /** 当前函数的 ANF 别名表(临时名 → 源名)。 */
    private var anfAliases: Map<String, String> = emptyMap()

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
    private sealed class State {
        object Uniq : State()
        object Shared : State()
        data class Borrowed(val depth: Int = 1) : State()
        object Escaped : State()
    }

    /** 逃逸窗口：esc/own 打开，end 关闭。 */
    private data class EscapeWindow(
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
    private val escapeWindows = ArrayDeque<EscapeWindow>()

    /** 失败偏序累加器：hasWrite/hasFail/violation 语义同原 CoreFailOrder。 */
    private class Acc {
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

    private val funDecls = program.functions.associateBy { it.name }
    private val variantNames = (program.decls.filterIsInstance<VariantTypeDecl>()
        .flatMap { it.variants.map { v -> v.name } } +
            program.decls.filterIsInstance<EnumDecl>().flatMap { it.rows.map { r -> r.name } }).toSet()
    private val markNames = program.decls.filterIsInstance<MarkDecl>().map { it.name }.toSet()
    private val scopes = CoreScopes<State>()
    private val breaks = ArrayDeque<MutableList<Map<String, State>>>()
    private val continues = ArrayDeque<MutableList<Map<String, State>>>()
    private val loopLabels = ArrayDeque<String?>()

    private var skip = Collections.newSetFromMap(IdentityHashMap<CoreAssignStmt, Boolean>())
    private var uniqueCalls = Collections.newSetFromMap(IdentityHashMap<CoreCallExpr, Boolean>())

    // ---------------------------------------- 末次使用投影（原 CoreLastUse）

    private val useIds = IdentityHashMap<CoreNameExpr, Int>()
    private val lvIds = IdentityHashMap<CoreNameLValue, Int>()
    private val bindIds = IdentityHashMap<CoreBindStmt, Int>()
    private val forIds = IdentityHashMap<CoreForStmt, Int>()
    private val localIds = mutableSetOf<Int>()
    private val lambdaUses = IdentityHashMap<CoreLambdaExpr, List<Int>>()
    private val lambdaUseStack = ArrayDeque<MutableList<Int>>()
    private val luScopes = CoreScopes<Int>()
    private var nextId = 0
    private val live = mutableSetOf<Int>()
    /** 每个活动循环的 (标签, 循环之后的活跃集)；break@label 据此选目标。 */
    private val loopExits = ArrayDeque<Pair<String?, Set<Int>>>()
    private var loopDepth = 0

    /** 失败计划所需的 var 对象参数名集（逐函数切换，原 CoreFailOrder 的通道）。 */
    private var varObjParams = setOf<String>()

    private fun isFlatSema(ty: SemaType): Boolean = (ty as? SemaType.Struct)?.name in program.flat

    /** 逐函数失败回滚计划：返回 Result 且接收可写对象参数的函数集。 */
    private fun failPlans(): Map<CoreFunction, Boolean> {
        val plans = IdentityHashMap<CoreFunction, Boolean>()
        for (coreFun in program.functions) {
            if (!coreNeedsFailPlan(coreFun, program.flat)) continue
            varObjParams =
                coreFun.params.filter { it.kind == BindKind.Var && it.type.isObjType && !isFlatSema(it.type) }
                    .map { it.name }.toSet()
            val acc = Acc()
            failBlock(coreFun.body, acc)
            plans[coreFun] = acc.violation
        }
        return plans
    }

    // ------------------------------------------------------ 失败偏序（FailOrder 投影）

    private fun analyzeFun(coreFun: CoreFunction, varParamsUnique: Boolean) {
        val failable = coreFun.retType.resultParts != null
        scopes.clear()
        escapeWindows.clear()
        scopes.push()
        for (p in coreFun.params) {
            if (!isTrackable(p.type)) continue
            val st = if (p.kind == BindKind.Var &&
                (varParamsUnique || (failable && cloneAtEntry(coreFun)))
            ) State.Uniq else State.Shared
            scopes.define(p.name, st)
        }
        block(coreFun.body)
        // 检查未闭合的逃逸窗口
        checkUnclosedEscapeWindows(coreFun)
        scopes.clear()
        escapeWindows.clear()
    }

    // ----- 状态工具 -----

    private fun unwrapCoreName(e: CoreExpr): CoreNameExpr? = when (e) {
        is CoreNameExpr -> e
        else -> null
    }

    private fun moved(e: CoreExpr): CoreNameExpr? = unwrapCoreName(e)?.takeIf { it.move }

    private fun delete(name: String) = scopes.delete(name)

    private fun stateOf(name: String): State? = scopes.lookup(name)

    private fun markShared(name: String) {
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
    private fun markBorrowed(name: String) {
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
    private fun unmarkBorrowed(name: String) {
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
    private fun extractVarName(e: CoreExpr): String? = when (e) {
        is CoreNameExpr -> e.name
        else -> null
    }

    private fun snapshot(): Map<String, State> = scopes.snapshot()

    private fun restore(snap: Map<String, State>) = scopes.restore(snap)

    private fun join(a: Map<String, State>, b: Map<String, State>): Map<String, State> {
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

    private fun raisedSince(entry: Map<String, State>): Boolean {
        val cur = snapshot()
        return entry.any { (k, v) ->
            v == State.Uniq && (cur[k] == State.Shared || cur[k] is State.Borrowed || cur[k] == State.Escaped)
        }
    }

    /** 记录决策链，供 -Xdump-ownership 输出。 */
    private fun recordDecision(stage: String, kind: String, name: String, reason: String, span: String) {
        decisions += OwnershipDecision(stage, kind, name, reason, span)
        if (dumpOwnership) {
            println("[OWNERSHIP] $stage | $kind | $name | $reason @ $span")
        }
    }

    // prov：表达式结果可能别名的局部绑定集合；null = 来源未知（视为 Shared）
    private fun stateFromProv(prov: Set<String>?): State = when {
        prov == null -> State.Shared
        prov.isEmpty() -> State.Uniq
        else -> {
            prov.forEach(::markShared)
            State.Shared
        }
    }

    // ------------------------------------------------------------ 逃逸窗口管理

    /** 打开逃逸窗口：esc/own 参数在 FFI 调用时打开。 */
    private fun openEscapeWindow(varName: String, kind: EscapeWindow.EscapeKind, callee: String, span: String) {
        escapeWindows.addLast(EscapeWindow(varName, kind, span, callee))
        val kindStr = if (kind == EscapeWindow.EscapeKind.ESC) "esc" else "own"
        recordDecision("Uniq", "escape_open", varName, "$kindStr 逃逸窗口打开 -> $callee", span)
    }

    /** 关闭逃逸窗口：end 参数或函数返回时关闭。匹配 varName + callee + 未闭合。 */
    private fun closeEscapeWindow(varName: String, callee: String, span: String) {
        val window = escapeWindows.lastOrNull { it.varName == varName && !it.closed && it.callee == callee }
        window?.let {
            it.closed = true
            it.closeSpan = span
            recordDecision("Uniq", "escape_close", varName, "逃逸窗口关闭 <- $callee", span)
        }
    }

    /** 检查未闭合的逃逸窗口，产生资源警告。 */
    private fun checkUnclosedEscapeWindows(coreFun: CoreFunction) {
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

    // ----- 语句 -----

    private fun block(block: CoreBlock) {
        scopes.push()
        for (stmt in block.stmts) stmt(stmt)
        scopes.pop()
    }

    private fun stmt(stmt: CoreStmt) {
        when (stmt) {
            is CoreBindStmt -> {
                val prov = expr(stmt.value)
                if (stmt.value.type.isObjType) {
                    val mv = moved(stmt.value)
                    if (mv != null) {
                        // move：新绑定继承源的状态，源死亡
                        scopes.define(stmt.name, stateOf(mv.name) ?: State.Uniq)
                        delete(mv.name)
                    } else {
                        scopes.define(stmt.name, stateFromProv(prov))
                    }
                }
            }

            is CoreAssignStmt -> assign(stmt)
            is CoreExprStmt -> expr(stmt.expr)
            is CoreMultiBranch -> {
                var base = snapshot()
                var joined: Map<String, State>? = null
                for (branch in stmt.branches) {
                    restore(base)
                    expr(branch.cond)
                    val afterCond = snapshot()
                    restore(afterCond)
                    block(branch.block)
                    val branchState = snapshot()
                    joined = if (joined == null) branchState else join(joined, branchState)
                    base = afterCond
                }
                restore(base)
                if (stmt.elseBlock != null) block(stmt.elseBlock)
                val elseState = if (stmt.elseBlock != null) snapshot() else base
                restore(joined?.let { join(it, elseState) } ?: elseState)
            }

            is CoreWhileStmt -> {
                expr(stmt.cond)
                loopBody(stmt.body, stmt.step, stmt.label)
            }

            is CoreForStmt -> {
                val prov = expr(stmt.start)
                stmt.end?.let { expr(it) }
                if (stmt.end == null && stmt.start.type.isObjType) {
                    val mv = moved(stmt.start)
                    if (mv != null) delete(mv.name)
                    else prov?.forEach(::markShared)
                }
                loopBody(stmt.body, null, stmt.label)
            }

            is CoreExitStmt -> stmt.value?.let {
                expr(it)
                if (stmt.effect == ExitEffect.Success) moved(it)?.let { mv -> delete(mv.name) }
            }

            is CoreBreakStmt -> targetLoop(stmt.label, breaks)?.add(snapshot())
            is CoreContinueStmt -> targetLoop(stmt.label, continues)?.add(snapshot())
            is CoreScopeStmt -> {
            // pin scope：进入时标记被 pin 变量为借用，退出时取消
            val pinnedName = stmt.block.stmts.firstOrNull()?.let { (it as? CoreBindStmt)?.name }
            pinnedName?.let { markBorrowed(it) }
            block(stmt.block)
            pinnedName?.let { unmarkBorrowed(it) }
        }
        }
    }

    /** 按标签从内到外找目标循环的挂载列表；无标签取最内层。 */
    private fun targetLoop(
        label: String?,
        stack: ArrayDeque<MutableList<Map<String, State>>>,
    ): MutableList<Map<String, State>>? {
        if (label == null) return stack.lastOrNull()
        for (i in stack.indices.reversed()) if (loopLabels.getOrNull(i) == label) return stack[i]
        return null
    }

    private fun loopBody(body: CoreBlock, step: CoreBlock?, label: String?) {
        breaks.addLast(mutableListOf())
        continues.addLast(mutableListOf())
        loopLabels.addLast(label)
        val entry = snapshot()
        val skipBefore = skip.toSet()
        val callsBefore = uniqueCalls.toSet()
        block(body)
        step?.let { block(it) }
        if (raisedSince(entry)) {
            skip.retainAll(skipBefore)
            uniqueCalls.retainAll(callsBefore)
            // continue 回到循环头：把 continue 到点状态并入头部估计后再重跑。
            var head = entry
            for (c in continues.last()) head = join(head, c)
            restore(join(head, snapshot()))
            block(body)
            step?.let { block(it) }
        }
        var exit = entry
        for (b in breaks.removeLast()) exit = join(exit, b)
        continues.removeLast()
        loopLabels.removeLast()
        restore(exit)
    }

    private fun assign(stmt: CoreAssignStmt) {
        when (val t = stmt.target) {
            is CoreNameLValue -> {
                val prov = expr(stmt.value)
                if (stmt.value.type.isObjType) {
                    val mv = moved(stmt.value)
                    if (mv != null) {
                        setState(t.name, stateOf(mv.name) ?: State.Uniq)
                        delete(mv.name)
                    } else {
                        setState(t.name, stateFromProv(prov))
                    }
                }
            }

            is CoreFieldLValue -> {
                writePoint(stmt, t)
                val prov = expr(stmt.value)
                if (stmt.value.type.isObjType) {
                    val mv = moved(stmt.value)
                    if (mv != null) delete(mv.name)
                    else prov?.forEach(::markShared)
                }
            }

            is CoreIndexLValue -> {
                writePoint(stmt, t)
                expr(t.index)
                expr(stmt.value)
            }

            is CoreDerefLValue -> expr(stmt.value)
        }
    }

    private fun setState(name: String, st: State) {
        scopes.frameOf(name)?.set(name, st)
    }

    private fun writePoint(stmt: CoreAssignStmt, target: CoreLValue) {
        val root = when (target) {
            is CoreFieldLValue -> rootName(target)
            is CoreIndexLValue -> rootName(target)
            else -> return
        } ?: return
        val kind = when (val s = root.symbol) {
            is LocalSymbol -> s.kind
            is ParamSymbol -> s.kind
            else -> BindKind.Val
        }
        if (kind != BindKind.Var) return
        val st = stateOf(root.name)
        // 已取址（Borrowed）或已逃逸时禁止 COW 跳过，强制走 rt_cow_slot / rt_set_slot_obj
        if (st == State.Uniq) skip.add(stmt)
        else if (st is State.Borrowed) {
            // 借用期间记录决策：禁止 COW skip
            recordDecision("Uniq", "cow_skip", root.name, "已取址（借用深度 ${st.depth}），禁止 COW 优化，强制 rt_cow_slot", stmt.span.toString())
        }
    }

    private fun rootName(lv: CoreLValue): CoreNameLValue? = when (lv) {
        is CoreNameLValue -> lv
        is CoreFieldLValue -> rootName(lv.receiver)
        is CoreIndexLValue -> rootName(lv.receiver)
        else -> null
    }

    // ----- 表达式（返回 prov） -----

    private fun expr(e: CoreExpr): Set<String>? = when (e) {
        is CoreMutNewExpr -> expr(e.value)
        is CoreMapLit -> e.entries.flatMap { listOf(expr(it.first), expr(it.second)) }.reduceOrNull { a, b ->
            if (a == null || b == null) null else a + b
        } ?: emptySet()
        is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreCharLit -> emptySet()
        is CoreStringLit -> emptySet()
        is CoreZeroExpr -> emptySet()

        is CoreTagExpr -> {
            expr(e.value)
            emptySet()
        }

        is CorePayloadExpr -> {
            expr(e.value)
            if (e.type.isObjType) null else emptySet()
        }

        is CoreNameExpr -> when {
            e.name in variantNames -> emptySet()
            e.type.isObjType -> setOf(e.name)
            else -> emptySet()
        }

        is CoreResultExpr -> {
            for (arg in e.args) {
                val prov = expr(arg)
                val mv = moved(arg)
                if (mv != null) delete(mv.name) else prov?.forEach(::markShared)
            }
            emptySet()
        }

        is CoreUnaryMinus -> {
            expr(e.inner)
            emptySet()
        }

        is CoreCastExpr -> {
            expr(e.inner)
            emptySet()
        }

        is CoreBinaryExpr -> {
            expr(e.left)
            expr(e.right)
            emptySet()
        }

        is CoreFieldExpr -> {
            expr(e.receiver)
            null
        }

        is CoreIndexExpr -> {
            expr(e.receiver)
            expr(e.index)
            emptySet()
        }

        is CoreDerefExpr -> {
            // deref (ptr[]) 产生借用：接收者在 deref 期间被借用
            // 标记接收者为借用（若是本地变量），直接从表达式提取名字，避免递归调用 expr 产生副作用
            val recvName = extractVarName(e.receiver)
            recvName?.let { markBorrowed(it) }
            emptySet()
        }

        is CoreNewExpr -> {
            for ((_, v) in e.fields) {
                val prov = expr(v)
                if (v.type.isObjType) {
                    val mv = moved(v)
                    if (mv != null) delete(mv.name)
                    else prov?.forEach(::markShared)
                }
            }
            emptySet()
        }

        is CoreArrayLit -> {
            // 元素是标量白名单,copy 语义,无需共享标记;仅维持求值遍历。
            e.elements.forEach { expr(it) }
            emptySet()
        }

        is CoreCallExpr -> call(e)
        is CoreDispatchCall -> {
            e.args.forEach { expr(it) }
            null
        }
        is CoreIfExpr -> ifExpr(e)
        is CoreBlockExpr -> blockProv(e.block)
        is CoreLambdaExpr -> {
            // 捕获快照让外层绑定与闭包共享；lambda 体稍后执行，不参与当前函数的到点状态。
            e.captures.forEach { markShared(it.name) }
            emptySet()
        }

        is CoreMatchExpr -> matchExpr(e)
        is CoreCatchExpr -> error("CoreUniq: CoreCatchExpr 应已由 LowerCatch 下降")
        is CoreFailExpr -> error("CoreUniq: CoreFailExpr 应已由 LowerCatch 下降")
    }

    private fun ifExpr(e: CoreIfExpr): Set<String>? {
        expr(e.cond)
        val base = snapshot()
        val thenProv = blockProv(e.thenBlock)
        val thenState = snapshot()
        restore(base)
        val elseProv = if (e.elseBlock != null) blockProv(e.elseBlock) else emptySet()
        val elseState = if (e.elseBlock != null) snapshot() else base
        restore(join(thenState, elseState))
        return if (thenProv == null || elseProv == null) null else thenProv + elseProv
    }

    private fun blockProv(block: CoreBlock): Set<String>? {
        scopes.push()
        val last = block.stmts.lastOrNull()
        for (stmt in block.stmts.dropLast(1)) stmt(stmt)
        val prov = when (last) {
            null -> emptySet()
            is CoreExprStmt -> expr(last.expr)
            else -> {
                stmt(last)
                emptySet()
            }
        }
        scopes.pop()
        return prov
    }

    private fun matchExpr(e: CoreMatchExpr): Set<String>? {
        expr(e.scrutinee)
        val scrutObj = e.scrutinee.type.isObjType
        var joined = snapshot()
        var prov: Set<String>? = emptySet()
        e.arms.forEachIndexed { i, arm ->
            if (i > 0) restore(joined)
            scopes.push()
            val pat = arm.pattern
            if (scrutObj && pat is Pattern.Name && pat.inner == null && pat.name !in variantNames) {
                scopes.define(pat.name, State.Shared)
            }
            arm.guard?.let { expr(it) }
            val p = expr(arm.result)
            scopes.pop()
            joined = join(joined, snapshot())
            prov = if (prov == null || p == null) null else prov + p
        }
        restore(joined)
        return prov
    }

    private fun call(e: CoreCallExpr): Set<String>? {
        val (name, args) = when (val c = e.callee) {
            is CoreNameExpr -> c.name to e.args
            is CoreFieldExpr -> c.field to (listOf(c.receiver) + e.args)
            else -> {
                e.args.forEach { expr(it) }
                return null
            }
        }
        when (name) {
            "print", "len", "codepoint", "array", "same" -> {
                args.forEach { expr(it) }
                return emptySet()
            }
        }
        if (name in variantNames) {
            args.forEach { expr(it) }
            return emptySet()
        }
        val fn = funDecls[name] ?: run {
            args.forEach { expr(it) }
            return null
        }
        val runtimeArgs = projectRuntimeArguments(fn, args, "CoreUniq")

        // FFI 逃逸窗口处理：检查参数和返回类型的 escapeMarker
        handleFfiEscapeMarkers(fn, args, e.span.toString())

        val provs = runtimeArgs.map { expr(it.expr) }
        // Result 可持有对象实参；即使返回值本身不是 Obj*，也会产生共享。
        val retObj = fn.retType?.isObjType == true || fn.retType.resultParts != null
        val hasVarMutObjParam = fn.params.any { it.kind != BindKind.Val && it.type.isObjType }
        // 所有 var 对象实参都可证唯一 → 可调用被调方的唯一变体
        if (needsUniqueVariant(fn) && fn.params.withIndex().all { (i, p) ->
                p.kind != BindKind.Var || !p.type.isObjType ||
                        unwrapCoreName(
                            runtimeArgs.getOrNull(i)?.expr ?: return@all false
                        )?.let { stateOf(it.name) == State.Uniq } == true
            }
        ) {
            uniqueCalls.add(e)
        }
        val result = mutableSetOf<String>()
        var unknown = false
        fn.params.forEachIndexed { i, p ->
            if (i >= runtimeArgs.size || !p.type.isObjType) return@forEachIndexed
            val arg = runtimeArgs[i].expr
            when (p.kind) {
                BindKind.Val -> {
                    val mv = moved(arg)
                    if (mv != null) {
                        // move 实参：所有权随调用转移，源死亡，不构成别名
                        delete(mv.name)
                        return@forEachIndexed
                    }
                    if (retObj || hasVarMutObjParam) provs[i]?.forEach(::markShared)
                    if (retObj) {
                        val pr = provs[i]
                        if (pr == null) unknown = true else result += pr
                    }
                }

                else -> {
                    if (retObj) {
                        val a = unwrapCoreName(arg)
                        if (a != null) {
                            result += a.name
                            markShared(a.name)
                        }
                    }
                }
            }
        }
        return when {
            !retObj -> emptySet()
            unknown -> null
            else -> result
        }
    }

    // ------------------------------------------------------ 失败偏序遍历（FailOrder 投影）

    private fun failPlansMerge(dst: Acc, src: Acc, sequential: Boolean) {
        if (sequential && dst.hasWrite && src.hasFail) dst.violation = true
        dst.hasWrite = dst.hasWrite || src.hasWrite
        dst.hasFail = dst.hasFail || src.hasFail
        dst.violation = dst.violation || src.violation
    }

    private fun failBlock(block: CoreBlock, acc: Acc) {
        for (stmt in block.stmts) failStmt(stmt, acc)
    }

    private fun failStmt(stmt: CoreStmt, acc: Acc) {
        when (stmt) {
            is CoreBindStmt -> {
                val e = Acc()
                failExpr(stmt.value, e)
                failPlansMerge(acc, e, sequential = true)
            }

            is CoreAssignStmt -> {
                val e = Acc()
                failExpr(stmt.value, e)
                if (stmt.target is CoreIndexLValue) failExpr(stmt.target.index, e)
                failPlansMerge(acc, e, sequential = true)
                if (writesVarObjParam(stmt.target)) acc.hasWrite = true
            }

            is CoreExprStmt -> {
                val e = Acc()
                failExpr(stmt.expr, e)
                failPlansMerge(acc, e, sequential = true)
            }

            is CoreMultiBranch -> {
                var anyFail = false
                for (branch in stmt.branches) {
                    val c = Acc()
                    failExpr(branch.cond, c)
                    failPlansMerge(acc, c, sequential = true)
                    val b = Acc()
                    failBlock(branch.block, b)
                    if (b.hasFail) anyFail = true
                    failPlansMerge(acc, b, sequential = false)
                }
                val e = Acc()
                stmt.elseBlock?.let { failBlock(it, e) }
                if (e.hasFail) anyFail = true
                if (acc.hasWrite && anyFail) acc.violation = true
                failPlansMerge(acc, e, sequential = false)
            }

            is CoreWhileStmt -> {
                val c = Acc()
                failExpr(stmt.cond, c)
                failPlansMerge(acc, c, sequential = true)
                val b = Acc()
                failBlock(stmt.body, b)
                stmt.step?.let { failBlock(it, b) }
                if (b.hasWrite && (b.hasFail || c.hasFail)) b.violation = true
                failPlansMerge(acc, b, sequential = true)
            }

            is CoreForStmt -> {
                val s = Acc()
                failExpr(stmt.start, s)
                stmt.end?.let { failExpr(it, s) }
                failPlansMerge(acc, s, sequential = true)
                val b = Acc()
                failBlock(stmt.body, b)
                if (b.hasWrite && b.hasFail) b.violation = true
                failPlansMerge(acc, b, sequential = true)
            }

            is CoreExitStmt -> {
                val e = Acc()
                stmt.value?.let {
                    failExpr(it, e)
                    if (it.type is SemaType.Or && stmt.target is CoreFrame.Function) e.hasFail = true
                }
                if (stmt.effect == ExitEffect.Fail) e.hasFail = true
                failPlansMerge(acc, e, sequential = true)
            }

            is CoreBreakStmt -> Unit
            is CoreContinueStmt -> Unit
            is CoreScopeStmt -> {
                // pin scope 在失败顺序分析中也需要处理借用状态
                val pinnedName = stmt.block.stmts.firstOrNull()?.let { (it as? CoreBindStmt)?.name }
                pinnedName?.let { markBorrowed(it) }
                failBlock(stmt.block, acc)
                pinnedName?.let { unmarkBorrowed(it) }
            }
        }
    }

    private fun writesVarObjParam(target: CoreLValue): Boolean = when (target) {
        is CoreNameLValue -> target
        is CoreFieldLValue -> rootName(target)
        is CoreIndexLValue -> rootName(target)
        else -> null
    }?.let { it.name in varObjParams } ?: false

    private fun failExpr(e: CoreExpr, acc: Acc) {
        when (e) {
            is CoreFailExpr -> error("CoreFailOrder: CoreFailExpr 应已由 LowerCatch 下降")

            is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreCharLit, is CoreStringLit, is CoreNameExpr, is CoreZeroExpr -> Unit
            is CoreMapLit -> e.entries.forEach { expr(it.first); expr(it.second) }
            is CoreMutNewExpr -> failExpr(e.value, acc)

            is CoreDispatchCall -> e.args.forEach { failExpr(it, acc) }

            is CoreTagExpr -> failExpr(e.value, acc)
            is CorePayloadExpr -> failExpr(e.value, acc)

            is CoreResultExpr -> e.args.forEach { failExpr(it, acc) }
            is CoreUnaryMinus -> failExpr(e.inner, acc)
            is CoreCastExpr -> failExpr(e.inner, acc)
            is CoreBinaryExpr -> {
                failExpr(e.left, acc)
                failExpr(e.right, acc)
            }

            is CoreFieldExpr -> failExpr(e.receiver, acc)
            is CoreIndexExpr -> {
                failExpr(e.receiver, acc)
                failExpr(e.index, acc)
            }

            is CoreDerefExpr -> {
                // deref 产生借用：接收者在 deref 期间被借用
                failExpr(e.receiver, acc)
                // 标记接收者为借用（若是本地变量），直接从表达式提取名字，避免调用 expr 产生副作用
                val recvName = extractVarName(e.receiver)
                recvName?.let { markBorrowed(it) }
            }

            is CoreNewExpr -> e.fields.forEach { failExpr(it.second, acc) }
            is CoreArrayLit -> e.elements.forEach { failExpr(it, acc) }
            is CoreCallExpr -> failCall(e, acc)
            is CoreIfExpr -> {
                failExpr(e.cond, acc)
                failBlock(e.thenBlock, acc)
                e.elseBlock?.let { failBlock(it, acc) }
            }

            is CoreBlockExpr -> failBlock(e.block, acc)
            is CoreLambdaExpr -> {
                e.body.stmts.forEach { failStmt(it, acc) }
                e.tailExpr?.let { failExpr(it, acc) }
            }

            is CoreMatchExpr -> {
                failExpr(e.scrutinee, acc)
                e.arms.forEach { failExpr(it.result, acc) }
            }

            is CoreCatchExpr -> error("CoreFailOrder: CoreCatchExpr 应已由 LowerCatch 下降")
        }
    }

    private fun failCall(e: CoreCallExpr, acc: Acc) {
        val (name, args) = when (val c = e.callee) {
            is CoreNameExpr -> c.name to e.args
            is CoreFieldExpr -> c.field to (listOf(c.receiver) + e.args)
            else -> {
                e.args.forEach { failExpr(it, acc) }
                return
            }
        }
        args.forEach { failExpr(it, acc) }
        val fn = funDecls[name] ?: return
        val runtimeArgs = projectRuntimeArguments(fn, args, "CoreFailOrder")
        // 把 var 对象参数传给其它函数的 var/mut 对象参数 = 对它的写
        fn.params.forEachIndexed { i, p ->
            if (i >= runtimeArgs.size || p.kind == BindKind.Val || !p.type.isObjType || isFlatSema(p.type)) {
                return@forEachIndexed
            }
            val a = unwrapCoreName(runtimeArgs[i].expr)
            if (a != null && a.name in varObjParams) acc.hasWrite = true
        }

        // FFI 逃逸窗口处理（FailOrder 也需处理）
        handleFfiEscapeMarkers(fn, args, e.span.toString())
    }

    /** 处理 FFI 调用的 escapeMarker：esc/own 参数开窗，own 返回记录逃逸，end 返回关闭匹配窗口。 */
    private fun handleFfiEscapeMarkers(fn: CoreFunction, args: List<CoreExpr>, span: String) {
        if (!fn.isFfi) return
        val runtimeArgs = projectRuntimeArguments(fn, args, "CoreOwnership")
        // 处理参数的 escapeMarker
        fn.params.forEachIndexed { i, p ->
            if (i < runtimeArgs.size) {
                val escapeMarker = when (val sema = p.type) {
                    is SemaType.Addr -> sema.escapeMarker
                    is SemaType.Ptr -> sema.escapeMarker
                    else -> null
                }
                if (escapeMarker == "esc" || escapeMarker == "own") {
                    val argExpr = runtimeArgs[i].expr
                    val varName = extractVarName(argExpr) ?: "anon"
                    val kind = if (escapeMarker == "own") EscapeWindow.EscapeKind.OWN else EscapeWindow.EscapeKind.ESC
                    openEscapeWindow(varName, kind, fn.name, span)
                }
            }
        }
        // 处理返回类型的 escapeMarker
        val retEscapeMarker = when (val ret = fn.retType) {
            is SemaType.Addr -> ret.escapeMarker
            is SemaType.Ptr -> ret.escapeMarker
            else -> null
        }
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
    private fun isTrackable(ty: SemaType): Boolean = isCoreTrackableType(ty, program.flat)

    // 非 failable 收 var 对象参数的函数直接克隆；
    // failable 只有在「写之后不会失败」（无回滚压力）时才克隆唯一版本
    private fun needsUniqueVariant(coreFun: CoreFunction): Boolean =
        coreNeedsUniqueVariant(coreFun, program.flat)

    // 普通变体里 failable 的 var 对象参数：violation → 入口 rt_clone（天然唯一）；
    // 否则入口 rt_retain（共享计数以保失败时原对象不动）
    private fun cloneAtEntry(coreFun: CoreFunction): Boolean =
        coreFun.failPlanViolation != false

    // ------------------------------------------------------ 末次使用（LastUse 投影）

    fun analyzeLastUse() {
        for (coreFun in program.functions) {
            luResolveFun(coreFun)
            luBackwardFun(coreFun)
        }
        if (dumpOwnership) {
            for (d in decisions) println("[OWNERSHIP] ${d.stage} | ${d.kind} | ${d.name} | ${d.reason} @ ${d.spanText}")
        }
    }

    // ----- 第一遍：前向解析名字到 id -----

    private fun luDefine(name: String): Int {
        val id = nextId++
        luScopes.define(name, id)
        return id
    }

    private fun luResolveFun(coreFun: CoreFunction) {
        luScopes.clear()
        luScopes.push()
        for (p in coreFun.params) luDefine(p.name)
        luResolveBlock(coreFun.body)
        luScopes.pop()
    }

    private fun luResolveBlock(block: CoreBlock) {
        luScopes.push()
        for (stmt in block.stmts) luResolveStmt(stmt)
        luScopes.pop()
    }

    private fun luResolveLValue(lv: CoreLValue) {
        when (lv) {
            is CoreNameLValue -> luLookup(lv.name)?.let { lvIds[lv] = it }
            is CoreFieldLValue -> luResolveLValue(lv.receiver)
            is CoreIndexLValue -> {
                luResolveLValue(lv.receiver)
                luResolveExpr(lv.index)
            }

            is CoreDerefLValue -> luResolveExpr(lv.expr)
        }
    }

    private fun luResolveStmt(stmt: CoreStmt) {
        when (stmt) {
            is CoreBindStmt -> {
                luResolveExpr(stmt.value)
                bindIds[stmt] = luDefine(stmt.name).also { if (stmt.owned) localIds += it }
            }

            is CoreAssignStmt -> {
                luResolveLValue(stmt.target)
                luResolveExpr(stmt.value)
            }

            is CoreExprStmt -> luResolveExpr(stmt.expr)
            is CoreMultiBranch -> {
                stmt.branches.forEach { luResolveExpr(it.cond); luResolveBlock(it.block) }
                stmt.elseBlock?.let { luResolveBlock(it) }
            }

            is CoreWhileStmt -> {
                luResolveExpr(stmt.cond)
                luResolveBlock(stmt.body)
                stmt.step?.let { luResolveBlock(it) }
            }

            is CoreForStmt -> {
                luResolveExpr(stmt.start)
                stmt.end?.let { luResolveExpr(it) }
                luScopes.push()
                forIds[stmt] = luDefine(stmt.name)
                luResolveBlock(stmt.body)
                luScopes.pop()
            }

            is CoreExitStmt -> stmt.value?.let { luResolveExpr(it) }
            is CoreBreakStmt -> Unit
            is CoreContinueStmt -> Unit
            is CoreScopeStmt -> luResolveBlock(stmt.block)
        }
    }

    private fun luRecordUse(id: Int) {
        for (list in lambdaUseStack) if (id !in list) list += id
    }

    private fun luResolveExpr(e: CoreExpr) {
        when (e) {
            is CoreMapLit -> e.entries.forEach { luResolveExpr(it.first); luResolveExpr(it.second) }
            is CoreNameExpr -> luLookup(e.name)?.let { id ->
                useIds[e] = id
                luRecordUse(id)
            }

            is CoreDispatchCall -> e.args.forEach(::luResolveExpr)

            is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreCharLit, is CoreStringLit,
            is CoreZeroExpr -> Unit
            is CoreMutNewExpr -> luExprB(e.value)

            is CoreTagExpr -> luResolveExpr(e.value)
            is CorePayloadExpr -> luResolveExpr(e.value)
            is CoreResultExpr -> e.args.forEach(::luResolveExpr)
            is CoreUnaryMinus -> luResolveExpr(e.inner)
            is CoreCastExpr -> luResolveExpr(e.inner)
            is CoreBinaryExpr -> {
                luResolveExpr(e.left)
                luResolveExpr(e.right)
            }

            is CoreFieldExpr -> luResolveExpr(e.receiver)
            is CoreIndexExpr -> {
                luResolveExpr(e.receiver)
                luResolveExpr(e.index)
            }

            is CoreDerefExpr -> luResolveExpr(e.receiver)

            is CoreNewExpr -> e.fields.forEach { luResolveExpr(it.second) }
            is CoreArrayLit -> e.elements.forEach { luResolveExpr(it) }
            is CoreCallExpr -> {
                when (val c = e.callee) {
                    is CoreNameExpr -> luLookup(c.name)?.let { id ->
                        useIds[c] = id
                        luRecordUse(id)
                    }

                    is CoreFieldExpr -> luResolveExpr(c.receiver)
                    else -> luResolveExpr(c)
                }
                e.args.forEach(::luResolveExpr)
            }

            is CoreIfExpr -> {
                luResolveExpr(e.cond)
                luResolveBlock(e.thenBlock)
                e.elseBlock?.let { luResolveBlock(it) }
            }

            is CoreBlockExpr -> luResolveBlock(e.block)
            is CoreMatchExpr -> {
                luResolveExpr(e.scrutinee)
                for (arm in e.arms) {
                    luScopes.push()
                    val pat = arm.pattern
                    if (pat is Pattern.Result && pat.inner is Pattern.Name) luDefine(pat.inner.name)
                    if (pat is Pattern.Name) {
                        luDefine(pat.name)
                        (pat.inner as? Pattern.Name)?.let { luDefine(it.name) }
                    }
                    arm.guard?.let { luResolveExpr(it) }
                    luResolveExpr(arm.result)
                    luScopes.pop()
                }
            }

            is CoreCatchExpr -> error("CoreLastUse: CoreCatchExpr 应已由 LowerCatch 下降")
            is CoreFailExpr -> error("CoreLastUse: CoreFailExpr 应已由 LowerCatch 下降")
            is CoreLambdaExpr -> {
                val uses = mutableListOf<Int>()
                lambdaUseStack.addLast(uses)
                luScopes.push()
                for ((name, _) in e.params) luDefine(name)
                luResolveBlock(e.body)
                e.tailExpr?.let { luResolveExpr(it) }
                luScopes.pop()
                lambdaUseStack.removeLast()
                lambdaUses[e] = uses
            }
        }
    }

    private fun luLookup(name: String): Int? = luScopes.lookup(name)

    // ----- 第二遍：后向活性 -----

    private fun luBackwardFun(coreFun: CoreFunction) {
        live.clear()
        loopExits.clear()
        loopDepth = 0
        anfAliases = anfAliasMap(coreFun.body)
        luStmts(coreFun.body.stmts)
        anfAliases = emptyMap()
    }

    /** ANF 前向别名表:值名 → 绑定名(s = __anf$1 ⇒ __anf$1 解析到 s;move 决策回写源名供 hover)。 */
    private fun anfAliasMap(block: CoreBlock): Map<String, String> {
        val out = mutableMapOf<String, String>()
        fun walkStmts(list: List<CoreStmt>) {
            for (stmt in list) when (stmt) {
                is CoreBindStmt -> if (stmt.value is CoreNameExpr && stmt.name != (stmt.value as CoreNameExpr).name) {
                    (stmt.value as CoreNameExpr).let { out[it.name] = stmt.name }
                }

                is CoreMultiBranch -> {
                    stmt.branches.forEach { walkStmts(it.block.stmts) }
                    stmt.elseBlock?.let { walkStmts(it.stmts) }
                }

                is CoreScopeStmt -> walkStmts(stmt.block.stmts)
                is CoreWhileStmt -> walkStmts(stmt.body.stmts)
                else -> Unit
            }
        }

        walkStmts(block.stmts)
        return out
    }

    /** 沿 ANF 别名链前向解析到用户可见的绑定名(临时链可多级)。 */
    private fun sourceNameOf(name: String): String {
        var cur = name
        var guard = 0
        while (cur in anfAliases && guard++ < 16) cur = anfAliases.getValue(cur)
        return cur
    }

    private fun luStmts(list: List<CoreStmt>) {
        for (stmt in list.asReversed()) luStmtB(stmt)
    }


    private fun luMoveCheck(e: CoreExpr) {
        if (loopDepth > 0) return
        val n = unwrapCoreName(e) ?: return
        if (!n.type.isObjType) return
        val id = useIds[n] ?: return
        if (id !in localIds) return
        if (id !in live) {
            n.move = true
            // move 决策记录:hover 与 -Xdump-ownership 的数据源。
            // ANF 临时沿别名链回写源名(用户可悬停的名字)。
            val src = sourceNameOf(n.name)
            decisions += OwnershipDecision("LastUse", "move", src, "末次使用,move 位", n.span.toString())
        }
    }

    private fun luStmtB(stmt: CoreStmt) {
        when (stmt) {
            is CoreBindStmt -> {
                if (stmt.owned) luMoveCheck(stmt.value)
                luExprB(stmt.value)
                bindIds[stmt]?.let { live -= it }
            }

            is CoreAssignStmt -> luAssignB(stmt)
            is CoreExprStmt -> luExprB(stmt.expr)
            is CoreMultiBranch -> {
                val after = live.toSet()
                val acc = after.toMutableSet()
                stmt.elseBlock?.let {
                    live.clear()
                    live += after
                    luStmts(it.stmts)
                    acc += live
                }
                for (branch in stmt.branches.asReversed()) {
                    live.clear()
                    live += after
                    luStmts(branch.block.stmts)
                    acc += live
                }
                live.clear()
                live += acc
                for (branch in stmt.branches.asReversed()) luExprB(branch.cond)
            }

            is CoreWhileStmt -> {
                val after = live.toSet()
                loopExits.addLast(stmt.label to after)
                loopDepth++
                do {
                    val prev = live.toSet()
                    // 逆序：cond -> step -> body（源顺序 body -> step -> cond）。
                    luExprB(stmt.cond)
                    stmt.step?.let { luStmts(it.stmts) }
                    luStmts(stmt.body.stmts)
                } while (live.toSet() != prev)
                loopDepth--
                loopExits.removeLast()
            }

            is CoreForStmt -> {
                val after = live.toSet()
                loopExits.addLast(stmt.label to after)
                loopDepth++
                do {
                    val prev = live.toSet()
                    luStmts(stmt.body.stmts)
                } while (live.toSet() != prev)
                loopDepth--
                loopExits.removeLast()
                forIds[stmt]?.let { live -= it }
                stmt.end?.let { luExprB(it) }
                if (stmt.end == null) luMoveCheck(stmt.start)
                luExprB(stmt.start)
            }

            is CoreExitStmt -> {
                if (stmt.effect == ExitEffect.Success) stmt.value?.let { luMoveCheck(it) }
                live.clear()
                stmt.value?.let { luExprB(it) }
            }

            is CoreBreakStmt -> {
                val target = if (stmt.label == null) loopExits.lastOrNull()
                else loopExits.lastOrNull { it.first == stmt.label }
                if (target != null) {
                    live.clear()
                    live += target.second
                }
            }

            // continue 不退出循环：其活性就是循环头活性，而当前点已在循环内（活动集为循环头估计）。
            is CoreContinueStmt -> Unit

            is CoreScopeStmt -> {
            // pin scope：进入时标记被 pin 变量为借用，退出时取消
            val pinnedName = stmt.block.stmts.firstOrNull()?.let { (it as? CoreBindStmt)?.name }
            pinnedName?.let { markBorrowed(it) }
            luStmts(stmt.block.stmts)
            pinnedName?.let { unmarkBorrowed(it) }
        }
        }
    }

    private fun luAssignB(stmt: CoreAssignStmt) {
        when (val t = stmt.target) {
            is CoreNameLValue -> {
                luMoveCheck(stmt.value)
                // 先杀死目标绑定再加入 RHS 的读:自赋值(v = v)的右值读是对
                // 旧值的使用,必须先移除绑定 id 再加回,否则读被写吞掉,
                // 更早的读会被误判为末次使用(move)而清空槽位。
                lvIds[t]?.let { live -= it }
                luExprB(stmt.value)
            }

            is CoreFieldLValue -> {
                luMoveCheck(stmt.value)
                luExprB(stmt.value)
                luLvalueUseB(t.receiver)
            }

            is CoreIndexLValue -> {
                luExprB(stmt.value)
                luExprB(t.index)
                luLvalueUseB(t.receiver)
            }

            is CoreDerefLValue -> {
                luExprB(stmt.value)
                luExprB(t.expr)
            }
        }
    }

    private fun luLvalueUseB(lv: CoreLValue) {
        when (lv) {
            is CoreNameLValue -> lvIds[lv]?.let { live += it }
            is CoreFieldLValue -> luLvalueUseB(lv.receiver)
            is CoreIndexLValue -> {
                luExprB(lv.index)
                luLvalueUseB(lv.receiver)
            }

            is CoreDerefLValue -> luExprB(lv.expr)
        }
    }

    private fun luExprB(e: CoreExpr) {
        when (e) {
            is CoreMapLit -> e.entries.forEach { luExprB(it.first); luExprB(it.second) }
            is CoreNameExpr -> useIds[e]?.let { live += it }
            is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreCharLit, is CoreStringLit,
            is CoreZeroExpr -> Unit

            is CoreTagExpr -> luExprB(e.value)
            is CorePayloadExpr -> luExprB(e.value)
            is CoreMutNewExpr -> luExprB(e.value)
            is CoreResultExpr -> e.args.forEach {
                luMoveCheck(it)
                luExprB(it)
            }

            is CoreUnaryMinus -> luExprB(e.inner)
            is CoreCastExpr -> luExprB(e.inner)
            is CoreBinaryExpr -> {
                luExprB(e.left)
                luExprB(e.right)
            }

            is CoreFieldExpr -> luExprB(e.receiver)
            is CoreIndexExpr -> {
                luExprB(e.receiver)
                luExprB(e.index)
            }

            is CoreDerefExpr -> {
            // deref 产生借用：接收者在 deref 期间被借用
            luExprB(e.receiver)
            // 标记接收者为借用（若是本地变量），直接从表达式提取名字，避免调用 expr 产生副作用
            val recvName = extractVarName(e.receiver)
            recvName?.let { markBorrowed(it) }
        }

            is CoreNewExpr -> e.fields.forEach {
                luMoveCheck(it.second)
                luExprB(it.second)
            }

            is CoreArrayLit -> e.elements.forEach {
                luMoveCheck(it)
                luExprB(it)
            }

            is CoreCallExpr -> luCallB(e)
            is CoreDispatchCall -> e.args.forEach { luExprB(it) }
            is CoreIfExpr -> {
                val after = live.toSet()
                luBlockB(e.thenBlock)
                val thenLive = live.toSet()
                live.clear()
                live += after
                if (e.elseBlock != null) luBlockB(e.elseBlock)
                live += thenLive
                luExprB(e.cond)
            }

            is CoreBlockExpr -> luBlockB(e.block)
            is CoreLambdaExpr -> {
                lambdaUses[e]?.let { live += it }
            }

            is CoreMatchExpr -> {
                val after = live.toSet()
                val acc = mutableSetOf<Int>()
                for (arm in e.arms) {
                    live.clear()
                    live += after
                    arm.guard?.let { luExprB(it) }
                    luExprB(arm.result)
                    acc += live
                }
                live.clear()
                live += acc
                luExprB(e.scrutinee)
            }

            is CoreCatchExpr -> error("CoreLastUse: CoreCatchExpr 应已由 LowerCatch 下降")
            is CoreFailExpr -> error("CoreLastUse: CoreFailExpr 应已由 LowerCatch 下降")
        }
    }

    private fun luBlockB(block: CoreBlock) = luStmts(block.stmts)

    private fun luCallB(e: CoreCallExpr) {
        val (name, args) = when (val c = e.callee) {
            is CoreNameExpr -> {
                useIds[c]?.let { live += it }
                c.name to e.args
            }

            is CoreFieldExpr -> c.field to (listOf(c.receiver) + e.args)
            else -> {
                e.args.forEach { luExprB(it) }
                return
            }
        }
        when (name) {
            // same 是纯读借用:不 move(实参不消费),走下方的借用路径。
            "print", "len", "codepoint", "array" -> {
                args.forEach {
                    luMoveCheck(it)
                    luExprB(it)
                }
                return
            }
        }
        if (name in variantNames) {
            args.forEach { luExprB(it) }
            return
        }
        val fn = funDecls[name]
        if (fn == null) {
            args.forEach { luExprB(it) }
            return
        }
        projectRuntimeArguments(fn, args, "CoreLastUse").forEach { runtimeArg ->
            if (runtimeArg.param.kind == BindKind.Val) luMoveCheck(runtimeArg.expr)
            luExprB(runtimeArg.expr)
        }
    }

    private fun analyzeVariant(coreFun: CoreFunction, varParamsUnique: Boolean): CoreFnAnalysis {
        skip = Collections.newSetFromMap(IdentityHashMap())
        uniqueCalls = Collections.newSetFromMap(IdentityHashMap())
        analyzeFun(coreFun, varParamsUnique)
        return CoreFnAnalysis(skip, uniqueCalls)
    }
}
