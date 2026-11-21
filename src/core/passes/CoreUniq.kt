package lumos.core.passes

import lumos.ast.*
import lumos.ast.core.*
import lumos.core.pipeline.projectRuntimeArguments
import lumos.sema.isObjType
import lumos.sema.resultParts
import java.util.Collections
import java.util.IdentityHashMap

/** flat struct 是纯值，无 rc，不属于对象世界。 */
internal fun isCoreTrackableType(type: SemaType, flat: Set<String>): Boolean =
    type.isObjType && (type as? SemaType.Struct)?.name !in flat

/** 需要失败回滚计划：返回 Result 且接收可写对象参数。 */
fun coreNeedsFailPlan(coreFun: CoreFunction, flat: Set<String>): Boolean =
    coreFun.retType.resultParts != null && coreFun.params.any {
        it.kind == BindKind.Var && isCoreTrackableType(it.type, flat)
    }

/**
 * 是否需要唯一性变体。非 failable 的 var 对象函数总是需要；failable 时只有
 * 已证明“写后不会失败”的函数才需要。
 */
fun coreNeedsUniqueVariant(coreFun: CoreFunction, flat: Set<String>): Boolean {
    val hasVarObj = coreFun.params.any {
        it.kind == BindKind.Var && isCoreTrackableType(it.type, flat)
    }
    if (!hasVarObj) return false
    if (coreFun.retType.resultParts == null) return true
    return coreFun.failPlanViolation == false
}

/**
 * Core AST 上的唯一性数据流分析。
 *
 * 对每个 CoreFunction 分别分析普通变体和唯一变体，产生基于 Core 节点身份的
 * skip / uniqueCalls 集合。move 判定来自 CoreLastUse 写好的 CoreNameExpr.move。
 */
class CoreUniq(private val program: CoreProgram) {
    private enum class State { Uniq, Shared }

    class Result(
        val normal: Map<CoreFunction, CoreFnAnalysis>,
        val unique: Map<CoreFunction, CoreFnAnalysis>,
    )

    private val funDecls = program.functions.associateBy { it.name }
    private val variantNames = (program.decls.filterIsInstance<VariantTypeDecl>()
        .flatMap { it.variants.map { v -> v.name } } +
            program.decls.filterIsInstance<EnumDecl>().flatMap { it.rows.map { r -> r.name } }).toSet()
    private val markNames = program.decls.filterIsInstance<MarkDecl>().map { it.name }.toSet()
    private val scopes = ArrayDeque<MutableMap<String, State>>()
    private val breaks = ArrayDeque<MutableList<Map<String, State>>>()
    private val continues = ArrayDeque<MutableList<Map<String, State>>>()
    private val loopLabels = ArrayDeque<String?>()

    private var skip = Collections.newSetFromMap(IdentityHashMap<CoreAssignStmt, Boolean>())
    private var uniqueCalls = Collections.newSetFromMap(IdentityHashMap<CoreCallExpr, Boolean>())

    fun analyze(): Result {
        val normal = IdentityHashMap<CoreFunction, CoreFnAnalysis>()
        val unique = IdentityHashMap<CoreFunction, CoreFnAnalysis>()
        for (coreFun in program.functions) {
            normal[coreFun] = analyzeVariant(coreFun, varParamsUnique = false)
            if (needsUniqueVariant(coreFun)) {
                unique[coreFun] = analyzeVariant(coreFun, varParamsUnique = true)
            }
        }
        return Result(normal, unique)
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

    private fun analyzeVariant(coreFun: CoreFunction, varParamsUnique: Boolean): CoreFnAnalysis {
        skip = Collections.newSetFromMap(IdentityHashMap())
        uniqueCalls = Collections.newSetFromMap(IdentityHashMap())
        analyzeFun(coreFun, varParamsUnique)
        return CoreFnAnalysis(skip, uniqueCalls)
    }

    private fun analyzeFun(coreFun: CoreFunction, varParamsUnique: Boolean) {
        val failable = coreFun.retType.resultParts != null
        scopes.clear()
        scopes.addLast(mutableMapOf())
        for (p in coreFun.params) {
            if (!isTrackable(p.type)) continue
            val st = if (p.kind == BindKind.Var &&
                (varParamsUnique || (failable && cloneAtEntry(coreFun)))
            ) State.Uniq else State.Shared
            scopes.last()[p.name] = st
        }
        block(coreFun.body)
        scopes.clear()
    }

    // ----- 状态工具 -----

    private fun unwrapCoreName(e: CoreExpr): CoreNameExpr? = when (e) {
        is CoreNameExpr -> e
        else -> null
    }

    private fun moved(e: CoreExpr): CoreNameExpr? = unwrapCoreName(e)?.takeIf { it.move }

    private fun delete(name: String) {
        for (s in scopes.asReversed()) {
            if (s.remove(name) != null) return
        }
    }

    private fun stateOf(name: String): State? {
        for (s in scopes.asReversed()) s[name]?.let { return it }
        return null
    }

    private fun markShared(name: String) {
        for (s in scopes.asReversed()) {
            if (name in s) {
                s[name] = State.Shared
                return
            }
        }
    }

    private fun snapshot(): Map<String, State> {
        val m = HashMap<String, State>()
        for (s in scopes) m.putAll(s)
        return m
    }

    private fun restore(snap: Map<String, State>) {
        for (s in scopes) for (k in s.keys) snap[k]?.let { s[k] = it }
    }

    private fun join(a: Map<String, State>, b: Map<String, State>): Map<String, State> {
        val m = a.toMutableMap()
        for ((k, v) in b) if (v == State.Shared) m[k] = State.Shared
        return m
    }

    private fun raisedSince(entry: Map<String, State>): Boolean {
        val cur = snapshot()
        return entry.any { (k, v) -> v == State.Uniq && cur[k] == State.Shared }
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

    // ----- 语句 -----

    private fun block(block: CoreBlock) {
        scopes.addLast(mutableMapOf())
        for (stmt in block.stmts) stmt(stmt)
        scopes.removeLast()
    }

    private fun stmt(stmt: CoreStmt) {
        when (stmt) {
            is CoreBindStmt -> {
                val prov = expr(stmt.value)
                if (stmt.value.type.isObjType) {
                    val mv = moved(stmt.value)
                    if (mv != null) {
                        // move：新绑定继承源的状态，源死亡
                        scopes.last()[stmt.name] = stateOf(mv.name) ?: State.Uniq
                        delete(mv.name)
                    } else {
                        scopes.last()[stmt.name] = stateFromProv(prov)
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
            is CoreScopeStmt -> block(stmt.block)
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
        for (s in scopes.asReversed()) {
            if (name in s) {
                s[name] = st
                return
            }
        }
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
        if (stateOf(root.name) == State.Uniq) skip.add(stmt)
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
            expr(e.receiver)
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
        scopes.addLast(mutableMapOf())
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
        scopes.removeLast()
        return prov
    }

    private fun matchExpr(e: CoreMatchExpr): Set<String>? {
        expr(e.scrutinee)
        val scrutObj = e.scrutinee.type.isObjType
        var joined = snapshot()
        var prov: Set<String>? = emptySet()
        e.arms.forEachIndexed { i, arm ->
            if (i > 0) restore(joined)
            scopes.addLast(mutableMapOf())
            val pat = arm.pattern
            if (scrutObj && pat is Pattern.Name && pat.inner == null && pat.name !in variantNames) {
                scopes.last()[pat.name] = State.Shared
            }
            arm.guard?.let { expr(it) }
            val p = expr(arm.result)
            scopes.removeLast()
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
}
