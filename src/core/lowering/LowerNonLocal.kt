package lumos.core.lowering

/**
 * P4 非局部退出（FunctionLowering 扩展）：目标函数的 NlRet 帧分配、lambda 内
 * return / fail 写目标帧（lowerNonLocalExit）、每个调用点后的传播检查
 * （propagationCheck）与目标帧消费（按 Result ok 位提交 / 回滚 inout 写回）。
 * 程序级状态经 `ctx` 访问。
 */

import lumos.ast.SemaType
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreFrame
import lumos.ast.core.ExitEffect
import lumos.ast.low.*

/**
 * 取目标帧的退出帧指针：
 * - 具名函数帧：当前函数用 `currentNl`，lambda 体内用 env 转发的 `lambdaNl`；
 * - lambda 帧：目标就是本 lambda 用 `currentLambdaNl`，否则按转发列表下标取 env 转发槽；
 * - 循环帧：循环在本帧内(具名函数体或本 lambda 体)用活动循环的控制帧,否则按
 *   forwardLoops 的下标取 env 转发槽。
 */
internal fun CoreToLow.FunctionLowering.nlPtrFor(frame: CoreFrame): LowValue? = when (frame) {
    is CoreFrame.Function ->
        if (coreFun != null && coreFun.frameId == frame.frameId) currentNl
        else if (lambdaCtx != null) lambdaNl
        else null

    is CoreFrame.Lambda ->
        if (lambdaCtx != null) {
            if (lambdaCtx.expr.frameId == frame.frameId) {
                currentLambdaNl
            } else {
                val idx = ctx.nlInfo.lambdaForward.getValue(lambdaCtx.expr.frameId).indexOf(frame.frameId)
                lambdaTargetNls.getOrNull(idx)
            }
        } else null

    is CoreFrame.Loop -> loopEnds.lastOrNull { it.id == frame.loopId }?.ctl
        ?: lambdaCtx?.let { c ->
            val idx = c.expr.forwardLoops.indexOf(frame.loopId)
            if (idx < 0) null else lambdaLoopPtrs.getOrNull(idx)
        }
}

/** 循环控制帧 {pending: i32, kind: i32}:kind 1 = break(跳循环出口),2 = continue(跳步进/条件)。 */
internal fun loopCtlType(): LowType.Struct = LowType.Struct("LoopCtl", listOf(LowI32, LowI32))

/** NlRet 结构：槽 0 = pending(i32)，有返回值时槽 1 = 值。 */
internal fun CoreToLow.FunctionLowering.nlRetType(ret: LowType?): LowType.Struct = LowType.Struct(
    "NlRet",
    if (ret == null) listOf(LowI32) else listOf(LowI32, ret),
)

/** 本函数是某个 lambda 的非局部退出目标时，entry 分配 NlRet 帧并清零。 */
internal fun CoreToLow.FunctionLowering.maybeAllocNlFrame() {
    if (coreFun == null || !ctx.nlInfo.any) return
    val isTarget = coreFun.frameId in ctx.nlInfo.targets
    if (!isTarget) return
    val ty = nlRetType(sig.ret)
    val frame = builder.alloca(ty, "nl.frame")
    val pendingPtr = builder.temp(LowType.Ptr(LowI32))
    builder.emit(LowGep(pendingPtr, frame, listOf(ctx.zeroI32)))
    builder.emit(LowStore(pendingPtr, ctx.zeroI32))
    currentNl = frame
    currentNlType = ty
}

/**
 * @mem(region)(L3)的 region 装配:entry 分配 bump 区并 push 为 current
 * ——体内一切 rt_alloc 族的堆分配自动进 region(rt 层 current region
 * 分派,含 rt 内部构造 str_cat/push 等);递归每层一个 region(每层的
 * prologue 各自 new/push,退出 pop/free 配对)。非 region 函数 no-op。
 */
internal fun CoreToLow.FunctionLowering.maybeRegionSetup() {
    if (coreFun == null || !coreFun.memRegion) return
    val r = builder.temp(LowType.Ptr(null))
    callRt(r, "rt_region_new", emptyList())
    callRt(null, "rt_region_push", listOf(r))
    currentRegion = r
}

/**
 * @mem(region)(L3)的 region 拆解:pop current(恢复外层)+ free 整块
 * ——挂在 releaseAllOwned 的同级位置,return/fail/NL 上抛的每条退出
 * 路径各发一次(与 owned 释放同覆盖;各退出块互斥,运行时各执行一次)。
 * 不清 currentRegion——提前返回路径先拆解时若清状态,后续生成顺序上
 * 更晚的退出路径(汇合块 return)会漏发 pop/free。非 region 函数 no-op。
 */
internal fun CoreToLow.FunctionLowering.regionTeardown() {
    val r = currentRegion ?: return
    callRt(null, "rt_region_pop", listOf(r))
    callRt(null, "rt_region_free", listOf(r))
}

/**
 * 调用点传播检查（程序含非局部 lambda 时在每个直接 / 间接调用后）：
 * pending 未置则继续；本帧命中（NlRet.pending=1）则消费并返回真实结果；
 * 否则丢弃 inout 写回、释放本地、返回零值继续上抛。
 */
internal fun CoreToLow.FunctionLowering.propagationCheck(
    pend: List<Pair<LowValue, SemaType>> = emptyList(),
    /** 传播路径上被丢弃的调用结果（正常路径继续持有，不在此列释放）。 */
    abandoned: List<Pair<LowValue, SemaType>> = emptyList(),
) {
    if (!ctx.nlInfo.any || builder.terminated()) return
    val cont = builder.newLabel("nl.cont")
    val prop = builder.newLabel("nl.prop")
    val pending = builder.temp(LowI32)
    builder.emit(LowLoad(pending, ctx.nlPendingGlobal, LowI32))
    val cond = builder.temp(LowI1)
    builder.emit(LowCmp(cond, LowCmpPred.Ne, pending, ctx.zeroI32))
    builder.terminate(LowCondBr(cond, prop, emptyList(), cont, emptyList()))

    builder.position(prop)
    // 本帧内的循环控制帧(内→外):跨 lambda 的 break/continue 落到其中之一——消费后
    // 释放调用点临时与循环体内的 owned 绑定,跳到该循环的出口/步进;没有命中则继续
    // 查本帧的退出帧。本帧没有带控制帧的循环时零开销(不生成这些分支)。
    loopEnds.reversed().filter { it.ctl != null }.forEach { frame ->
        val ctl = frame.ctl!!
        val ownBB = builder.newLabel("nl.loop.own")
        val passBB = builder.newLabel("nl.loop.pass")
        val pendingPtr = builder.temp(LowType.Ptr(LowI32))
        builder.emit(LowGep(pendingPtr, ctl, listOf(ctx.zeroI32)))
        val own = builder.temp(LowI32)
        builder.emit(LowLoad(own, pendingPtr, LowI32))
        val ownCond = builder.temp(LowI1)
        builder.emit(LowCmp(ownCond, LowCmpPred.Ne, own, ctx.zeroI32))
        builder.terminate(LowCondBr(ownCond, ownBB, emptyList(), passBB, emptyList()))

        builder.position(ownBB)
        // 消费:清全局 pending 与本控制帧(各轮入口恒为 0);调用点的待释放临时与
        // 循环体内(循环层之后)的 owned 绑定照 break/continue 的纪律释放。
        builder.emit(LowStore(ctx.nlPendingGlobal, ctx.zeroI32))
        builder.emit(LowStore(pendingPtr, ctx.zeroI32))
        for ((v, sema) in pend + abandoned) dropOwnedTemp(LV(v, true), sema)
        releaseScopesDownTo(frame.depth)
        val kindPtr = builder.temp(LowType.Ptr(LowI32))
        builder.emit(LowGep(kindPtr, ctl, listOf(ctx.oneI32)))
        val kind = builder.temp(LowI32)
        builder.emit(LowLoad(kind, kindPtr, LowI32))
        val isBreak = builder.temp(LowI1)
        builder.emit(LowCmp(isBreak, LowCmpPred.Eq, kind, ctx.oneI32))
        builder.terminate(LowCondBr(isBreak, frame.end, emptyList(), frame.cont, emptyList()))

        builder.position(passBB)
    }
    // 本帧「自己拥有」的退出帧：具名函数帧或本 lambda 的退出帧（互斥）。
    val nl = currentNl ?: currentLambdaNl
    if (nl != null) {
        val outerEnd = builder.newLabel("nl.outer")
        val ownPendingPtr = builder.temp(LowType.Ptr(LowI32))
        builder.emit(LowGep(ownPendingPtr, nl, listOf(ctx.zeroI32)))
        val own = builder.temp(LowI32)
        builder.emit(LowLoad(own, ownPendingPtr, LowI32))
        val ownCond = builder.temp(LowI1)
        builder.emit(LowCmp(ownCond, LowCmpPred.Ne, own, ctx.zeroI32))
        val ownBB = builder.newLabel("nl.own")
        builder.terminate(LowCondBr(ownCond, ownBB, emptyList(), outerEnd, emptyList()))

        builder.position(ownBB)
        // 消费：清全局 pending，返回 NlRet 值。Result 目标按 ok 位分支写回
        //（ok 提交 / err 回滚），其余按成功。
        // own 分支接管展开点实参的释放（正常返回后调用点的释放代码不可达）。
        builder.emit(LowStore(ctx.nlPendingGlobal, ctx.zeroI32))
        fun releasePend() {
            for ((v, sema) in pend + abandoned) dropOwnedTemp(LV(v, true), sema)
        }

        val ret = currentRet
        if (ret is LowType.Result) {
            val valuePtr = builder.temp(LowType.Ptr(ret))
            builder.emit(LowGep(valuePtr, nl, listOf(ctx.oneI32)))
            val value = builder.temp(ret)
            builder.emit(LowLoad(value, valuePtr, ret))
            val tag = tagOf(valuePtr)
            val okCond = builder.temp(LowI1)
            builder.emit(LowCmp(okCond, LowCmpPred.Eq, tag, ctx.oneI32))
            val okBB = builder.newLabel("nl.res.ok")
            val errBB = builder.newLabel("nl.res.err")
            builder.terminate(LowCondBr(okCond, okBB, emptyList(), errBB, emptyList()))
            builder.position(okBB)
            commitInout(success = true)
            releaseAllOwned()
            releasePend()
            builder.terminate(LowReturn(value))
            builder.position(errBB)
            commitInout(success = false)
            releaseAllOwned()
            releasePend()
            builder.terminate(LowReturn(value))
        } else {
            commitInout(success = true)
            releaseAllOwned()
            releasePend()
            if (ret == null) {
                builder.terminate(LowReturn(null))
            } else {
                val valuePtr = builder.temp(LowType.Ptr(ret))
                builder.emit(LowGep(valuePtr, nl, listOf(ctx.oneI32)))
                val value = builder.temp(ret)
                builder.emit(LowLoad(value, valuePtr, ret))
                builder.terminate(LowReturn(value))
            }
        }

        builder.position(outerEnd)
        propagateReturn(pend, abandoned)
    } else {
        propagateReturn(pend, abandoned)
    }
    builder.position(cont)
}

/** 非局部出口正在展开当前帧：不提交 inout（归还引用）、释放本地与展开点实参、返回零值上抛。 */
internal fun CoreToLow.FunctionLowering.propagateReturn(
    pend: List<Pair<LowValue, SemaType>> = emptyList(),
    abandoned: List<Pair<LowValue, SemaType>> = emptyList(),
) {
    releaseInoutLocalRefs()
    releaseAllOwned()
    for ((v, sema) in pend + abandoned) dropOwnedTemp(LV(v, true), sema)
    val ret = currentRet
    builder.terminate(LowReturn(ret?.let { zeroValue(it) }))
}

/** 目标帧（具名函数 / lambda）的 NlRet 结构类型;循环帧是控制帧 {pending, kind}。 */
internal fun CoreToLow.FunctionLowering.nlTypeForTarget(target: CoreFrame): LowType.Struct = when (target) {
    is CoreFrame.Function -> {
        val targetDecl = ctx.funByName.entries.firstOrNull { it.value.frameId == target.frameId }?.value
            ?: error("CoreToLow: 未知目标帧 ${target.frameId}")
        nlRetType(ctx.signature(targetDecl).ret)
    }

    is CoreFrame.Lambda -> nlRetType(ctx.lambdaRetById[target.frameId])
    is CoreFrame.Loop -> loopCtlType()
}

/**
 * 非局部 return / fail / 跨 lambda leave / 跨 lambda break|continue：写目标帧
 * （NlRet 的值 + pending,或循环控制帧的 kind + pending），置模块 pending，释放本地后
 * 按零值返回，由各调用点的传播检查接力到目标帧。
 */
internal fun CoreToLow.FunctionLowering.lowerNonLocalExit(stmt: CoreExitStmt, target: CoreFrame) {
    val nl = nlPtrFor(target)
        ?: error("CoreToLow: 非局部退出的目标帧不可达")
    if (target is CoreFrame.Loop) {
        // 跨 lambda 的 break/continue:写目标循环控制帧 {pending ← 1, kind ← 1|2}。
        val pendingPtr = builder.temp(LowType.Ptr(LowI32))
        builder.emit(LowGep(pendingPtr, nl, listOf(ctx.zeroI32)))
        val kindPtr = builder.temp(LowType.Ptr(LowI32))
        builder.emit(LowGep(kindPtr, nl, listOf(ctx.oneI32)))
        val kind = if (stmt.effect == ExitEffect.Break) 1 else 2
        builder.emit(LowStore(kindPtr, LowConstInt(kind.toLong(), LowI32)))
        builder.emit(LowStore(pendingPtr, ctx.oneI32))
        builder.emit(LowStore(ctx.nlPendingGlobal, ctx.oneI32))
        releaseInoutLocalRefs()
        releaseAllOwned()
        val ret = currentRet
        builder.terminate(LowReturn(ret?.let { zeroValue(it) }))
        return
    }
    // 目标帧的返回类型（Result 打包语义与目标一致）。
    val targetRet = when (target) {
        is CoreFrame.Function -> {
            val targetDecl = ctx.funByName.entries.firstOrNull { it.value.frameId == target.frameId }?.value
                ?: error("CoreToLow: 未知目标帧 ${target.frameId}")
            ctx.signature(targetDecl).ret
        }

        is CoreFrame.Lambda -> ctx.lambdaRetById[target.frameId]
    }
    val ok = stmt.effect == ExitEffect.Success
    val value = stmt.value
    if (targetRet != null) {
        val lv = if (value == null || ctx.isVoidType(value.type)) null else lowerExpr(value)
        val stored: LowValue = if (targetRet is LowType.Result) {
            // (lv != null 蕴含 value != null,显式判空只为智能转换生效。)
            if (ok && lv != null && value != null && ctx.lowTypeOf(value.type) == targetRet) {
                // 嵌套 Result 透传：borrow 来源槽随后会被释放，NlRet 侧须持一份。
                if (!lv.owned) retainResult(lv.value, targetRet, value.type as SemaType.Or)
                lv.value
            } else {
                buildResult(targetRet, ok, lv, value?.type)
            }
        } else {
            // 对象值同理：borrow 的载荷要越过本地释放存活到目标帧消费。
            if (lv != null && !lv.owned && value != null && isObj(value.type)) {
                retain(lv.value, targetRet)
            }
            lv?.value ?: zeroValue(targetRet)
        }
        val valuePtr = builder.temp(LowType.Ptr(targetRet))
        builder.emit(LowGep(valuePtr, nl, listOf(ctx.oneI32)))
        builder.emit(LowStore(valuePtr, stored))
    }
    val pendingPtr = builder.temp(LowType.Ptr(LowI32))
    builder.emit(LowGep(pendingPtr, nl, listOf(ctx.zeroI32)))
    builder.emit(LowStore(pendingPtr, ctx.oneI32))
    builder.emit(LowStore(ctx.nlPendingGlobal, ctx.oneI32))
    // 本地不提交 inout，归还引用后按零值返回。
    releaseInoutLocalRefs()
    releaseAllOwned()
    val ret = currentRet
    builder.terminate(LowReturn(ret?.let { zeroValue(it) }))
}
