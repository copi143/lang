package lumos.core.passes

import lumos.ast.*
import lumos.ast.core.*
import lumos.core.pipeline.projectRuntimeArguments
import lumos.sema.isObjType
import lumos.sema.resultParts
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Core AST 上的统一所有权数据流分析（docs/ownership.md §9 期 2）。
 *
 * 单次遍历产出两个投影：唯一性格（原 CoreUniq 规则，读取 CoreLastUse 写好
 * 的 move 位）与失败回滚偏序（原 CoreFailOrder 规则）。两者共用同一作用域
 * 骨架、funDecls / variantNames / markNames / 运行时函数表，替换原先各写
 * 一遍的两次独立遍历。
 *
 * 调用时序：分析入口 [analyze] 先算失败计划（FailOrder 投影，供
 * coreNeedsUniqueVariant 判定），再算唯一性（Uniq 投影），与旧管线的
 * CoreFailOrder → CoreUniq 次序一致。
 */
class CoreOwnership(private val program: CoreProgram) {
    /** 唯一性格：独占（引用计数为一）或共享。 */
    private enum class State { Uniq, Shared }

    /** 失败偏序累加器：hasWrite/hasFail/violation 语义同原 CoreFailOrder。 */
    private class Acc {
        var hasWrite = false
        var hasFail = false
        var violation = false
    }

    /** 统一分析结果：唯一性格两变体 + 失败回滚计划（FailOrder 投影）。 */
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
        scopes.push()
        for (p in coreFun.params) {
            if (!isTrackable(p.type)) continue
            val st = if (p.kind == BindKind.Var &&
                (varParamsUnique || (failable && cloneAtEntry(coreFun)))
            ) State.Uniq else State.Shared
            scopes.define(p.name, st)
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

    private fun delete(name: String) = scopes.delete(name)

    private fun stateOf(name: String): State? = scopes.lookup(name)

    private fun markShared(name: String) {
        scopes.frameOf(name)?.set(name, State.Shared)
    }

    private fun snapshot(): Map<String, State> = scopes.snapshot()

    private fun restore(snap: Map<String, State>) = scopes.restore(snap)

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

    private fun failStmt(stmt: CoreStmt, acc: Acc): Unit = when (stmt) {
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
            if (writesVarObjParam(stmt.target)) acc.hasWrite = true else Unit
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
        is CoreScopeStmt -> failBlock(stmt.block, acc)
    }

    private fun writesVarObjParam(target: CoreLValue): Boolean = when (target) {
        is CoreNameLValue -> target
        is CoreFieldLValue -> rootName(target)
        is CoreIndexLValue -> rootName(target)
        else -> null
    }?.let { it.name in varObjParams } ?: false

    private fun failExpr(e: CoreExpr, acc: Acc): Unit = when (e) {
        is CoreFailExpr -> error("CoreFailOrder: CoreFailExpr 应已由 LowerCatch 下降")

        is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreCharLit, is CoreStringLit, is CoreNameExpr, is CoreZeroExpr -> Unit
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

        is CoreDerefExpr -> failExpr(e.receiver, acc)

        is CoreNewExpr -> e.fields.forEach { failExpr(it.second, acc) }
        is CoreArrayLit -> e.elements.forEach { failExpr(it, acc) }
        is CoreCallExpr -> failCall(e, acc)
        is CoreIfExpr -> {
            failExpr(e.cond, acc)
            failBlock(e.thenBlock, acc)
            e.elseBlock?.let { failBlock(it, acc) } ?: Unit
        }

        is CoreBlockExpr -> failBlock(e.block, acc)
        is CoreLambdaExpr -> {
            e.body.stmts.forEach { failStmt(it, acc) }
            e.tailExpr?.let { failExpr(it, acc) } ?: Unit
        }

        is CoreMatchExpr -> {
            failExpr(e.scrutinee, acc)
            e.arms.forEach { failExpr(it.result, acc) }
        }

        is CoreCatchExpr -> error("CoreFailOrder: CoreCatchExpr 应已由 LowerCatch 下降")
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

    private fun analyzeVariant(coreFun: CoreFunction, varParamsUnique: Boolean): CoreFnAnalysis {
        skip = Collections.newSetFromMap(IdentityHashMap())
        uniqueCalls = Collections.newSetFromMap(IdentityHashMap())
        analyzeFun(coreFun, varParamsUnique)
        return CoreFnAnalysis(skip, uniqueCalls)
    }
}
