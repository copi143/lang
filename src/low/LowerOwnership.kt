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

    /** 托管对象类型：进入 rc 世界的值。struct 一律走运行时对象（flat 布局优化属后端）。 */
    internal fun CoreToLow.FunctionLowering.isObj(type: SemaType): Boolean = when (type) {
        SemaType.Str, SemaType.ArrayI32 -> true
        is SemaType.Struct -> true
        is SemaType.Variant -> type.name !in flatVariants
        is SemaType.Or -> false
        else -> false
    }


    internal val objPtr: LowType get() = LowPtr(null)


    internal fun CoreToLow.FunctionLowering.retain(value: LowValue, type: LowType) {
        builder.emit(LowRetain(value, type))
    }


    internal fun CoreToLow.FunctionLowering.release(value: LowValue, type: LowType) {
        builder.emit(LowRelease(value, type))
    }


    /** 丢弃 owned 临时：对象直接释放，Result 释放有效载荷分支。 */
    internal fun CoreToLow.FunctionLowering.dropOwnedTemp(v: LV, sema: SemaType) {
        if (!v.owned || sema == SemaType.Unit) return
        val ty = lowTypeOf(sema)
        if (ty is LowResult && sema is SemaType.Or) {
            releaseResult(v.value, ty, sema)
        } else if (isObj(sema)) {
            release(v.value, ty)
        } else if (sema is SemaType.Fun) {
            // 闭包是 rt 堆对象（RT_CLOSURE 的 free 自带 env 回收）。
            release(v.value, LowPtr(null))
        }
    }


    /**
     * 绑定按值语义接管：owned 直接转移，borrow 拷贝一份。
     * 对象 retain；Result 聚合按值拷贝时 retain 有效载荷（对应释放时的分支 release）。
     */
    internal fun CoreToLow.FunctionLowering.takeOwnership(v: LV, sema: SemaType): LowValue {
        if (!v.owned) {
            val ty = lowTypeOf(sema)
            if (isObj(sema)) {
                retain(v.value, ty)
            } else if (sema is SemaType.Or && ty is LowResult) {
                retainResult(v.value, ty, sema)
            }
        }
        return v.value
    }


    internal fun CoreToLow.FunctionLowering.releaseBinding(name: String, type: LowType, sema: SemaType) {
        val slot = slots[name] ?: return
        val v = builder.temp(type)
        builder.emit(LowLoad(v, slot, type))
        if (type is LowResult && sema is SemaType.Or) {
            releaseResult(v, type, sema)
        } else {
            release(v, type)
        }
    }


    /** 弹出并逆序释放当前帧的 owned 绑定。 */
    internal fun CoreToLow.FunctionLowering.releaseFrame() {
        val frame = ownedScopes.removeLast()
        for ((name, ty, sema) in frame.asReversed()) releaseBinding(name, ty, sema)
    }


    /** 释放 Result 的有效载荷分支；纯标量载荷的 Result 无所有权动作。 */
    internal fun CoreToLow.FunctionLowering.releaseResult(value: LowValue, type: LowResult, sema: SemaType.Or) {
        if (!isObj(sema.ok) && !isObj(sema.err)) return
        val addr = addressOf(value, type)
        val tagPtr = builder.temp(LowPtr(LowI32))
        builder.emit(LowGep(tagPtr, addr, listOf(zeroI32)))
        val tag = builder.temp(LowI32)
        builder.emit(LowLoad(tag, tagPtr, LowI32))
        releaseResultByTag(addr, type, sema, tag)
    }


    /** 按 tag 分支释放字段 1 / 2（三块）。 */
    internal fun CoreToLow.FunctionLowering.releaseResultByTag(addr: LowValue, type: LowResult, sema: SemaType.Or, tag: LowValue) {
        val condT = builder.temp(LowI1)
        builder.emit(LowCmp(condT, LowCmpPred.Eq, tag, oneI32))
        val okBB = builder.newLabel("res.ok")
        val errBB = builder.newLabel("res.err")
        val endBB = builder.newLabel("res.end")
        builder.terminate(LowCondBr(condT, okBB, emptyList(), errBB, emptyList()))
        builder.position(okBB)
        if (isObj(sema.ok)) releaseCell(addr, type.ok, 1L)
        builder.terminate(LowBr(endBB, emptyList()))
        builder.position(errBB)
        if (isObj(sema.err)) releaseCell(addr, type.err, 2L)
        builder.terminate(LowBr(endBB, emptyList()))
        builder.position(endBB)
    }


    internal fun CoreToLow.FunctionLowering.releaseCell(addr: LowValue, cellType: LowType, index: Long) {
        val ptr = builder.temp(LowPtr(cellType))
        builder.emit(LowGep(ptr, addr, listOf(LowConstInt(index, LowI32))))
        val v = builder.temp(cellType)
        builder.emit(LowLoad(v, ptr, cellType))
        release(v, cellType)
    }


    /** 拷贝 Result：retain 有效载荷分支（透传返回等场景）。 */
    internal fun CoreToLow.FunctionLowering.retainResult(value: LowValue, type: LowResult, sema: SemaType.Or) {
        if (!isObj(sema.ok) && !isObj(sema.err)) return
        val addr = addressOf(value, type)
        val tagPtr = builder.temp(LowPtr(LowI32))
        builder.emit(LowGep(tagPtr, addr, listOf(zeroI32)))
        val tag = builder.temp(LowI32)
        builder.emit(LowLoad(tag, tagPtr, LowI32))
        val condT = builder.temp(LowI1)
        builder.emit(LowCmp(condT, LowCmpPred.Eq, tag, oneI32))
        val okBB = builder.newLabel("res.ret.ok")
        val errBB = builder.newLabel("res.ret.err")
        val endBB = builder.newLabel("res.ret.end")
        builder.terminate(LowCondBr(condT, okBB, emptyList(), errBB, emptyList()))
        builder.position(okBB)
        if (isObj(sema.ok)) {
            val (ptr, v) = loadCell(addr, type.ok, 1L)
            retain(v, type.ok)
        }
        builder.terminate(LowBr(endBB, emptyList()))
        builder.position(errBB)
        if (isObj(sema.err)) {
            val (ptr, v) = loadCell(addr, type.err, 2L)
            retain(v, type.err)
        }
        builder.terminate(LowBr(endBB, emptyList()))
        builder.position(endBB)
    }


    internal fun CoreToLow.FunctionLowering.loadCell(addr: LowValue, cellType: LowType, index: Long): Pair<LowValue, LowValue> {
        val ptr = builder.temp(LowPtr(cellType))
        builder.emit(LowGep(ptr, addr, listOf(LowConstInt(index, LowI32))))
        val v = builder.temp(cellType)
        builder.emit(LowLoad(v, ptr, cellType))
        return ptr to v
    }


    /**
     * 退出路径（return / fail）释放全部活跃帧。
     * 词法帧随后恢复：fallthrough 路径的绑定仍由各块结束负责释放，
     * 两条路径各释放一次，引用计数保持平衡。
     */
    internal fun CoreToLow.FunctionLowering.releaseAllOwned() {
        val snapshot = ownedScopes.toList()
        while (ownedScopes.isNotEmpty()) releaseFrame()
        ownedScopes.addAll(snapshot)
    }


    /** 非局部出口展开时的 inout 归还：只归还本地引用，不写回调用方（语义由目标帧决定）。 */
    internal fun CoreToLow.FunctionLowering.releaseInoutLocalRefs() {
        for (p in inoutParams) {
            val cur = builder.temp(p.ty)
            builder.emit(LowLoad(cur, p.localSlot, p.ty))
            if (p.sema != null && isObj(p.sema)) release(cur, p.ty)
        }
    }


    /**
     * var / mut 参数的提交：提交时释放调用方槽旧值并把本地当前值转移过去；
     * 不提交（var 的失败路径）则归还本地副本的引用。mut 的修改总是提交。
     */
    internal fun CoreToLow.FunctionLowering.commitInout(success: Boolean) {
        for (p in inoutParams) {
            val cur = builder.temp(p.ty)
            builder.emit(LowLoad(cur, p.localSlot, p.ty))
            val commit = success || p.alwaysCommit
            val obj = p.sema != null && isObj(p.sema!!)
            if (commit) {
                if (obj) {
                    val old = builder.temp(p.ty)
                    builder.emit(LowLoad(old, p.callerAddr, p.ty))
                    release(old, p.ty)
                }
                builder.emit(LowStore(p.callerAddr, cur))
            } else if (obj) {
                release(cur, p.ty)
            }
        }
    }


    /** 变异基址：按需 COW 并写回绑定槽；skip（唯一引用）直接用当前值。
     *  嵌套变异（struct 字段里的数组）走 rt_cow_slot：槽内对象按需复制并更新槽。 */
    internal fun CoreToLow.FunctionLowering.mutationBase(recv: CoreLValue, assign: CoreAssignStmt): LowValue {
        if (recv is CoreFieldLValue) {
            val outer = mutationBase(recv.receiver, assign)
            val index = fieldIndexOf(recv.receiver, recv.field)
            val t = builder.temp(objPtr)
            callRt(
                t, "rt_cow_slot",
                listOf(outer, LowConstInt(index.toLong(), LowI32)),
            )
            return t
        }
        val nameLv = recv as? CoreNameLValue
            ?: error("CoreToLow: 变异接收者必须是绑定")
        val sema = nameLv.symbol?.type ?: error("CoreToLow: 变异接收者缺少符号")
        if (!isObj(sema)) error("CoreToLow: 只对托管对象做 COW 变异")
        val ty = lowTypeOf(sema)
        val slot = slots.getValue(nameLv.name)
        val cur = builder.temp(ty)
        builder.emit(LowLoad(cur, slot, ty))
        // mut 是别名语义：变异直接改共享对象；var 按需 COW。
        val kind = (nameLv.symbol as? LocalSymbol)?.kind
        if (kind == BindKind.Mut || skipCow(assign)) return cur
        val cowed = builder.temp(ty)
        builder.emit(LowCow(cowed, cur, ty))
        builder.emit(LowStore(slot, cowed))
        return cowed
    }


    internal fun CoreToLow.FunctionLowering.skipCow(assign: CoreAssignStmt): Boolean {
        // 只信 normal 变体：unique.skip 仅在调用点走 unique 版本（实参引用转移）时成立，
        // Low 层是单一函数体，一律按保守版本判定；共享对象上的变异必须 COW。
        val fn = coreFun ?: return false
        return assign in fn.normal.skip
    }


    internal fun CoreToLow.FunctionLowering.fieldSemaOf(receiver: CoreLValue, field: String): SemaType {
        val structName = structNameOf(receiver) ?: error("CoreToLow: 字段接收者不是 struct")
        val decl = structDecls.getValue(structName)
        val ast = decl.fields.firstOrNull { it.name == field }?.type
            ?: error("CoreToLow: struct $structName 没有字段 $field")
        return semaOfTypeAst(ast) ?: SemaType.I32
    }


    /** 接收者是 move 的 owned 引用时，读取用毕即释放（字段 / 下标都是借用语义）。 */
    internal fun CoreToLow.FunctionLowering.borrowReceiver(v: LV, sema: SemaType) {
        if (v.owned && isObj(sema)) release(v.value, lowTypeOf(sema))
    }


    /**
     * 聚合值的寻址：LowResult 是 first-class 值，取字段需要地址。
     * 统一经临时 alloca + store；绑定槽直连与消解留给后续优化。
     */
    internal fun CoreToLow.FunctionLowering.addressOf(value: LowValue, type: LowType): LowValue {
        val slot = builder.alloca(type, "addr")
        builder.emit(LowStore(slot, value))
        return slot
    }


    /** 零值：嵌套 Result 递归构造 err 零值；struct 在 Low 层是指针，零值为 null。 */
    internal fun CoreToLow.FunctionLowering.zeroValue(type: LowType): LowValue = when (type) {
        is LowInt -> LowConstInt(0L, type)
        is LowFloat -> LowConstFloat(0.0, type)
        is LowResult -> buildResult(type, ok = false, payload = null, payloadSema = null)
        else -> LowConstNull(type)
    }


    /**
     * Result 构造。载荷按值语义接管（owned 转移 / borrow 的对象载荷 retain 一份）。
     */
    internal fun CoreToLow.FunctionLowering.buildResult(
        type: LowResult,
        ok: Boolean,
        payload: LV?,
        payloadSema: SemaType?,
    ): LowValue {
        val slot = builder.alloca(type, "result")
        val tagPtr = builder.temp(LowPtr(LowI32))
        builder.emit(LowGep(tagPtr, slot, listOf(zeroI32)))
        builder.emit(LowStore(tagPtr, LowConstInt(if (ok) 1L else 0L, LowI32)))

        fun cell(index: Long, cellType: LowType, v: LowValue?) {
            val ptr = builder.temp(LowPtr(cellType))
            builder.emit(LowGep(ptr, slot, listOf(LowConstInt(index, LowI32))))
            builder.emit(LowStore(ptr, v ?: zeroValue(cellType)))
        }

        val payloadType = if (ok) type.ok else type.err
        if (payload != null && payloadSema != null && !payload.owned && isObj(payloadSema)) {
            retain(payload.value, payloadType)
        }
        if (ok) {
            cell(1L, type.ok, payload?.value)
            cell(2L, type.err, null)
        } else {
            cell(2L, type.err, payload?.value)
            cell(1L, type.ok, null)
        }

        val result = builder.temp(type)
        builder.emit(LowLoad(result, slot, type))
        return result
    }
