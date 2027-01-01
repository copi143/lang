package lumos.core.passes

import lumos.ast.*
import lumos.ast.core.*
import lumos.core.pipeline.projectRuntimeArguments
import lumos.sema.isObjType
import lumos.sema.resultParts
import lumos.core.passes.CoreOwnership.State
import lumos.shared.identitySet

/**
 * CoreOwnership 的唯一性投影（Uniq）：值格状态机上的前向遍历。
 *
 * 对每个 CoreFunction 以「独占 / 共享 / 借用 / 逃逸」格跟踪每个本地绑定，
 * 产出变异点集合 skip（State.Uniq 时 COW 跳过）与唯一变体调用集合
 * uniqueCalls。状态与共享工具在宿主 [CoreOwnership] 上。
 */
internal fun CoreOwnership.analyzeFun(coreFun: CoreFunction, varParamsUnique: Boolean) {
    val failable = coreFun.retType.resultParts != null
    scopes.clear()
    escapeWindows.clear()
    scopes.push()
    for (p in coreFun.params) {
        if (!isTrackable(p.type)) continue
        val st = if (p.kind == BindKind.Inout &&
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
// ----- 语句 -----

internal fun CoreOwnership.block(block: CoreBlock) {
    scopes.push()
    for (stmt in block.stmts) stmt(stmt)
    scopes.pop()
}

internal fun CoreOwnership.stmt(stmt: CoreStmt) {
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
        is CoreScopeStmt -> pinBorrowed(stmt.block) { block(stmt.block) }
    }
}

/** 按标签从内到外找目标循环的挂载列表；无标签取最内层。 */
internal fun CoreOwnership.targetLoop(
    label: String?,
    stack: ArrayDeque<MutableList<Map<String, State>>>,
): MutableList<Map<String, State>>? {
    if (label == null) return stack.lastOrNull()
    for (i in stack.indices.reversed()) if (loopLabels.getOrNull(i) == label) return stack[i]
    return null
}

internal fun CoreOwnership.loopBody(body: CoreBlock, step: CoreBlock?, label: String?) {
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

internal fun CoreOwnership.assign(stmt: CoreAssignStmt) {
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

internal fun CoreOwnership.setState(name: String, st: State) {
    scopes.frameOf(name)?.set(name, st)
}

internal fun CoreOwnership.writePoint(stmt: CoreAssignStmt, target: CoreLValue) {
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
    if (kind != BindKind.Var && kind != BindKind.Inout) return
    val st = stateOf(root.name)
    // 已取址（Borrowed）或已逃逸时禁止 COW 跳过，强制走 rt_cow_slot / rt_set_slot_obj
    if (st == State.Uniq) skip.add(stmt)
    else if (st is State.Borrowed) {
        // 借用期间记录决策：禁止 COW skip
        recordDecision("Uniq", "cow_skip", root.name, "已取址（借用深度 ${st.depth}），禁止 COW 优化，强制 rt_cow_slot", stmt.span.toString())
    }
}

internal fun CoreOwnership.rootName(lv: CoreLValue): CoreNameLValue? = when (lv) {
    is CoreNameLValue -> lv
    is CoreFieldLValue -> rootName(lv.receiver)
    is CoreIndexLValue -> rootName(lv.receiver)
    else -> null
}

// ----- 表达式（返回 prov） -----

internal fun CoreOwnership.expr(e: CoreExpr): Set<String>? = when (e) {
    is CoreMutNewExpr -> expr(e.value)
    is CoreMapLit -> e.entries.flatMap { listOf(expr(it.first), expr(it.second)) }.reduceOrNull { a, b ->
        if (a == null || b == null) null else a + b
    } ?: emptySet()
    is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreTriboolLit, is CoreCharLit -> emptySet()
    is CoreStringLit -> emptySet()
    is CoreZeroExpr -> emptySet()
    is CoreFnAddrExpr, is CoreTrapExpr -> emptySet()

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
        e.dynBound?.let(::expr)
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
        // 下标读出的对象元素与接收者共享(数组的 struct/数组元素、Map 的值):提供者是接收者的
        // 提供者集合。此前一律 emptySet——`var u = list[0]` 的 u 被当成新鲜的唯一值,写 u 时跳过
        // 写时复制,改动直接落在与 list 共享的对象上(值语义被破坏)。标量元素没有别名,照旧空集。
        val prov = expr(e.receiver)
        expr(e.index)
        if (e.type.isObjType) prov else emptySet()
    }

    is CoreDerefExpr -> {
        // deref (ptr[]) 产生借用；不递归 expr(receiver)——避免其副作用
        // （共享/移动标记），借用语义由 [markDerefBorrowed] 统一给出。
        markDerefBorrowed(e.receiver)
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
    is CoreCatchExpr -> error("CoreOwnership Uniq: CoreCatchExpr 应已由 LowerCatch 下降")
    is CoreFailExpr -> error("CoreOwnership Uniq: CoreFailExpr 应已由 LowerCatch 下降")
}

internal fun CoreOwnership.ifExpr(e: CoreIfExpr): Set<String>? {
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

internal fun CoreOwnership.blockProv(block: CoreBlock): Set<String>? {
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

internal fun CoreOwnership.matchExpr(e: CoreMatchExpr): Set<String>? {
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

internal fun CoreOwnership.call(e: CoreCallExpr): Set<String>? {
    val (name, args, fromSlot) = callTargetOf(e) ?: run {
        e.args.forEach { expr(it) }
        return null
    }
    if (fromSlot) {
        // 间接调用(callee 是局部槽的函数值):实参逐个处理,不按全局函数
        // 投影——名字可能遮蔽同名全局函数(签名无关,见 CallTarget.fromSlot)。
        args.forEach { expr(it) }
        return null
    }
    // same 在 Uniq 投影按内建纯读处理(不参与共享计算);LastUse 后向遍
    // (luCallB)刻意不含 same——它是纯读借用,实参不 move,走借用路径。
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
    val hasInoutObjParam = fn.params.any { it.kind == BindKind.Inout && it.type.isObjType }
    // 所有 inout 对象实参都可证唯一 → 可调用被调方的唯一变体（var 局部副本无写回通道）
    if (needsUniqueVariant(fn) && fn.params.withIndex().all { (i, p) ->
            p.kind != BindKind.Inout || !p.type.isObjType ||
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
            BindKind.Inout -> {
                if (retObj) {
                    val a = unwrapCoreName(arg)
                    if (a != null) {
                        result += a.name
                        markShared(a.name)
                    }
                }
            }

            else -> {
                // val 与 var 都按值传入：调用方实参不被写回；仅当被调返回对象
                // 或含 inout 对象参数可能把实参别名带出时保守标记共享。
                val mv = moved(arg)
                if (mv != null) {
                    // move 实参：所有权随调用转移，源死亡，不构成别名
                    delete(mv.name)
                    return@forEachIndexed
                }
                if (retObj || hasInoutObjParam) provs[i]?.forEach(::markShared)
                if (retObj) {
                    val pr = provs[i]
                    if (pr == null) unknown = true else result += pr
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
internal fun CoreOwnership.analyzeVariant(coreFun: CoreFunction, varParamsUnique: Boolean): CoreFnAnalysis {
    skip = identitySet()
    uniqueCalls = identitySet()
    analyzeFun(coreFun, varParamsUnique)
    return CoreFnAnalysis(skip, uniqueCalls)
}
