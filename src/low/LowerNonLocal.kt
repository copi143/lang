package lang.low

import lang.ast.ActType
import lang.ast.AddrType
import lang.ast.ArrayType
import lang.ast.BinOp
import lang.ast.BindKind
import lang.ast.LocalSymbol
import lang.ast.BuiltinType
import lang.ast.BuiltinSymbol
import lang.ast.Color
import lang.ast.ConstSymbol
import lang.ast.EnumDecl
import lang.ast.FunSymbol
import lang.ast.FunType
import lang.ast.NamedType
import lang.ast.OrType
import lang.ast.ParenType
import lang.ast.PtrType
import lang.ast.SemaType
import lang.ast.SliceType
import lang.ast.StructDecl
import lang.ast.TableRowDecl
import lang.ast.Symbol
import lang.ast.TypeAst
import lang.ast.VariantSymbol
import lang.ast.VariantTypeDecl
import lang.core.CoreAssignStmt
import lang.core.CoreBinaryExpr
import lang.core.CoreBindStmt
import lang.core.CoreBlock
import lang.core.CoreBlockExpr
import lang.core.CoreBoolLit
import lang.core.CoreBreakStmt
import lang.core.CoreCallExpr
import lang.core.CoreCastExpr
import lang.core.CoreCharLit
import lang.core.CoreExitStmt
import lang.core.CoreDerefLValue
import lang.core.CoreExpr
import lang.core.CoreExprStmt
import lang.core.CoreFieldExpr
import lang.core.CoreFieldLValue
import lang.core.CoreFloatLit
import lang.core.CoreForStmt
import lang.core.CoreFunction
import lang.core.CoreIndexExpr
import lang.core.CoreIndexLValue
import lang.core.CoreIntLit
import lang.core.CoreMatchExpr
import lang.core.CoreCatchExpr
import lang.core.CoreIfExpr
import lang.core.CoreLambdaExpr
import lang.core.CoreLValue
import lang.core.CoreMultiBranch
import lang.core.CoreNameExpr
import lang.core.CoreNameLValue
import lang.core.CoreNewExpr
import lang.core.CoreProgram
import lang.core.CorePayloadExpr
import lang.core.CoreResultExpr
import lang.core.CoreScopeStmt
import lang.core.CoreStmt
import lang.core.CoreStringLit
import lang.core.CoreTagExpr
import lang.core.CoreUnaryMinus
import lang.core.CoreWalk
import lang.core.CoreWhileStmt
import lang.core.CoreZeroExpr
import lang.core.ExitEffect
import lang.core.CoreFrameRef
import lang.core.FunctionFrame
import lang.core.InlinePolicy
import lang.core.LambdaFrame

    internal fun CoreToLow.FunctionLowering.nlPtrFor(frameId: Int): LowValue? {
        if (lambdaCtx != null) return lambdaNl
        if (coreFun?.frameId == frameId) return currentNl
        return null
    }


    /** NlRet 结构：槽 0 = pending(i32)，有返回值时槽 1 = 值。 */
    internal fun CoreToLow.FunctionLowering.nlRetType(ret: LowType?): LowStruct = LowStruct(
        "NlRet",
        if (ret == null) listOf(LowI32) else listOf(LowI32, ret),
    )


    /** 本函数是某个 lambda 的非局部退出目标时，entry 分配 NlRet 帧并清零。 */
    internal fun CoreToLow.FunctionLowering.maybeAllocNlFrame() {
        if (coreFun == null || !nlInfo.any) return
        val isTarget = coreFun.frameId in nlInfo.targets
        if (!isTarget) return
        val ty = nlRetType(sig.ret)
        val frame = builder.alloca(ty, "nl.frame")
        val pendingPtr = builder.temp(LowPtr(LowI32))
        builder.emit(LowGep(pendingPtr, frame, listOf(zeroI32)))
        builder.emit(LowStore(pendingPtr, zeroI32))
        currentNl = frame
        currentNlType = ty
    }


    /**
     * 调用点传播检查（程序含非局部 lambda 时在每个直接 / 间接调用后）：
     * pending 未置则继续；本帧命中（NlRet.pending=1）则消费并返回真实结果；
     * 否则丢弃 var 写回、释放本地、返回零值继续上抛。
     */
    internal fun CoreToLow.FunctionLowering.propagationCheck(pend: List<Pair<LowValue, SemaType>> = emptyList()) {
        if (!nlInfo.any || builder.terminated()) return
        val cont = builder.newLabel("nl.cont")
        val prop = builder.newLabel("nl.prop")
        val pending = builder.temp(LowI32)
        builder.emit(LowLoad(pending, nlPendingGlobal, LowI32))
        val cond = builder.temp(LowI1)
        builder.emit(LowCmp(cond, LowCmpPred.Ne, pending, zeroI32))
        builder.terminate(LowCondBr(cond, prop, emptyList(), cont, emptyList()))

        builder.position(prop)
        val nl = currentNl
        if (nl != null) {
            val outerEnd = builder.newLabel("nl.outer")
            val ownPendingPtr = builder.temp(LowPtr(LowI32))
            builder.emit(LowGep(ownPendingPtr, nl, listOf(zeroI32)))
            val own = builder.temp(LowI32)
            builder.emit(LowLoad(own, ownPendingPtr, LowI32))
            val ownCond = builder.temp(LowI1)
            builder.emit(LowCmp(ownCond, LowCmpPred.Ne, own, zeroI32))
            val ownBB = builder.newLabel("nl.own")
            builder.terminate(LowCondBr(ownCond, ownBB, emptyList(), outerEnd, emptyList()))

            builder.position(ownBB)
            // 消费：清全局 pending，返回 NlRet 值。Result 目标按 ok 位分支写回
            //（ok 提交 / err 回滚，对齐 emit 的 emitResultReturnValue），其余按成功。
            // own 分支接管展开点实参的释放（正常返回后调用点的释放代码不可达）。
            builder.emit(LowStore(nlPendingGlobal, zeroI32))
            fun releasePend() {
                for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
            }
            val ret = currentRet
            if (ret is LowResult) {
                val valuePtr = builder.temp(LowPtr(ret))
                builder.emit(LowGep(valuePtr, nl, listOf(oneI32)))
                val value = builder.temp(ret)
                builder.emit(LowLoad(value, valuePtr, ret))
                val tagPtr = builder.temp(LowPtr(LowI32))
                builder.emit(LowGep(tagPtr, valuePtr, listOf(zeroI32)))
                val tag = builder.temp(LowI32)
                builder.emit(LowLoad(tag, tagPtr, LowI32))
                val okCond = builder.temp(LowI1)
                builder.emit(LowCmp(okCond, LowCmpPred.Eq, tag, oneI32))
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
                    val valuePtr = builder.temp(LowPtr(ret))
                    builder.emit(LowGep(valuePtr, nl, listOf(oneI32)))
                    val value = builder.temp(ret)
                    builder.emit(LowLoad(value, valuePtr, ret))
                    builder.terminate(LowReturn(value))
                }
            }

            builder.position(outerEnd)
            propagateReturn(pend)
        } else {
            propagateReturn(pend)
        }
        builder.position(cont)
    }


    /** 非局部出口正在展开当前帧：不提交 inout（归还引用）、释放本地与展开点实参、返回零值上抛。 */
    internal fun CoreToLow.FunctionLowering.propagateReturn(pend: List<Pair<LowValue, SemaType>> = emptyList()) {
        releaseInoutLocalRefs()
        releaseAllOwned()
        for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
        val ret = currentRet
        builder.terminate(LowReturn(ret?.let { zeroValue(it) }))
    }


    /** 目标函数的 NlRet 结构类型。 */
    internal fun CoreToLow.FunctionLowering.nlTypeForTarget(target: FunctionFrame): LowStruct {
        val targetDecl = funByName.entries.firstOrNull { it.value.frameId == target.frameId }?.value
            ?: error("CoreToLow: 未知目标帧 ${target.frameId}")
        return nlRetType(signature(targetDecl).ret)
    }


    /**
     * 非局部 return / fail：写目标函数的 NlRet（值 + pending），置模块 pending，
     * 释放本地后按零值返回，由各调用点的传播检查接力到目标帧。
     */
    internal fun CoreToLow.FunctionLowering.lowerNonLocalExit(stmt: CoreExitStmt, target: CoreFrameRef) {
        val funTarget = target as? FunctionFrame
            ?: error("CoreToLow: 暂不支持指向 lambda 帧的非局部退出")
        val nl = nlPtrFor(funTarget.frameId)
            ?: error("CoreToLow: 非局部退出的目标帧不可达")
        // 目标函数的返回类型（Result 打包语义与目标一致）。
        val targetDecl = funByName.entries.firstOrNull { it.value.frameId == funTarget.frameId }?.value
            ?: error("CoreToLow: 未知目标帧 ${funTarget.frameId}")
        val targetRet = signature(targetDecl).ret
        val ok = stmt.effect == ExitEffect.Success
        val value = stmt.value
        if (targetRet != null) {
            val lv = if (value == null || isVoidType(value.type)) null else lowerExpr(value)
            val stored: LowValue = if (targetRet is LowResult) {
                if (ok && lv != null && lowTypeOf(value!!.type) == targetRet) {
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
            val valuePtr = builder.temp(LowPtr(targetRet))
            builder.emit(LowGep(valuePtr, nl, listOf(oneI32)))
            builder.emit(LowStore(valuePtr, stored))
        }
        val pendingPtr = builder.temp(LowPtr(LowI32))
        builder.emit(LowGep(pendingPtr, nl, listOf(zeroI32)))
        builder.emit(LowStore(pendingPtr, oneI32))
        builder.emit(LowStore(LowGlobalRef("rt_nl_pending", LowPtr(LowI32)), oneI32))
        // 本地不提交 inout，归还引用后按零值返回。
        releaseInoutLocalRefs()
        releaseAllOwned()
        val ret = currentRet
        builder.terminate(LowReturn(ret?.let { zeroValue(it) }))
    }
