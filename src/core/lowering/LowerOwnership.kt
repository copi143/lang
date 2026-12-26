package lumos.core.lowering

import lumos.shared.num.IeeeFormat
import lumos.shared.num.IeeeValue
/**
 * 所有权与引用计数（FunctionLowering 扩展）：retain / release、绑定接管
 * （takeOwnership）、块级 owned 作用域（releaseFrame / releaseAllOwned）、
 * Result 聚合的构造与分支释放（buildResult / releaseResult）、inout 参数提交
 * （commitInout）与临时释放（dropOwnedTemp）。程序级状态经 `ctx` 访问。
 */

import lumos.ast.BindKind
import lumos.ast.LocalSymbol
import lumos.ast.SemaType
import lumos.ast.core.CoreAssignStmt
import lumos.ast.core.CoreDerefLValue
import lumos.ast.core.CoreFieldLValue
import lumos.ast.core.CoreLValue
import lumos.ast.core.CoreNameLValue
import lumos.ast.low.*

/** 托管对象类型：进入 rc 世界的值。struct 一律走运行时对象（flat 布局优化属后端）。 */
internal fun CoreToLow.FunctionLowering.isObj(type: SemaType): Boolean = ctx.isObjSema(type)

internal val objPtr: LowType get() = LowType.Ptr(null)

internal fun CoreToLow.FunctionLowering.retain(value: LowValue, type: LowType) {
    // 静态 Obj(rc 哨兵)与零值槽(ZeroExpr → null,rt 侧 no-op)的 retain
    // 均在编译期消除——空指针 rc 调用是不透明屏障,LLVM 折不掉。
    if (ctx.isStaticObjGlobal(value)) return
    if (value is LowConstNull) return
    builder.emit(LowRetain(value, type))
}

internal fun CoreToLow.FunctionLowering.release(value: LowValue, type: LowType) {
    // 静态 Obj(rc 哨兵)与零值槽的 release 同上(rt_release(null) no-op)。
    if (ctx.isStaticObjGlobal(value)) return
    if (value is LowConstNull) return
    builder.emit(LowRelease(value, type))
}

/** 丢弃 owned 临时：对象直接释放，Result 释放有效载荷分支。 */
internal fun CoreToLow.FunctionLowering.dropOwnedTemp(v: LV, sema: SemaType) {
    if (!v.owned || sema == SemaType.Unit) return
    val ty = ctx.lowTypeOf(sema)
    if (ty is LowType.Result && sema is SemaType.Or) {
        releaseResult(v.value, ty, sema)
    } else if (isObj(sema)) {
        // 闭包（SemaType.Fun）也是 rt 堆对象，RT_CLOSURE 的 free 自带 env 回收。
        release(v.value, ty)
    }
}

/**
 * 绑定按值语义接管：owned 直接转移，borrow 拷贝一份。
 * 对象 retain；Result 聚合按值拷贝时 retain 有效载荷（对应释放时的分支 release）。
 */
internal fun CoreToLow.FunctionLowering.takeOwnership(v: LV, sema: SemaType): LowValue {
    if (!v.owned) {
        val ty = ctx.lowTypeOf(sema)
        if (isObj(sema)) {
            retain(v.value, ty)
        } else if (sema is SemaType.Or && ty is LowType.Result) {
            retainResult(v.value, ty, sema)
        }
    }
    return v.value
}

internal fun CoreToLow.FunctionLowering.releaseBinding(slotId: Int, type: LowType, sema: SemaType) {
    val slot = slots[slotId] ?: return
    // 本块内已被 move 清空(槽恒 null,位置即支配):release 是 no-op——
    // rt_release(null) 是不透明调用,LLVM 删不掉,发射侧消除。记录按**槽**
    // 键:转名别名与源绑定同槽,共享同一条 move 事实。
    if (movedSlots[slot] == builder.currentLabel()) return
    val v = builder.temp(type)
    builder.emit(LowLoad(v, slot, type))
    if (type is LowType.Result && sema is SemaType.Or) {
        releaseResult(v, type, sema)
    } else {
        release(v, type)
    }
}

/** owned 帧里的一条释放责任。 */
internal sealed interface OwnedEntry {
    /** owned 绑定:释放槽内的值(对象,或带载荷的 Result)。 */
    data class Binding(val slotId: Int, val type: LowType, val sema: SemaType) : OwnedEntry

    /**
     * 栈上 MIXED 记录(LowerStackify.lowerStackMixedRecord):记录本体是 alloca,不释放;
     * [objFieldOffsets] 是它接管的对象字段(记录内字节偏移),各 release 一次——
     * 即 rt_free_obj 对 RT_MIXED 所做的那段循环。
     */
    class StackRecord(val slot: LowTemp, val objFieldOffsets: List<Int>) : OwnedEntry
}

private fun CoreToLow.FunctionLowering.releaseOwned(entry: OwnedEntry) {
    when (entry) {
        is OwnedEntry.Binding -> releaseBinding(entry.slotId, entry.type, entry.sema)
        is OwnedEntry.StackRecord -> releaseStackRecord(entry)
    }
}

/** 栈上 MIXED 记录的帧释放:逐对象字段 load + release。字段读取恒为借用、不会被移走,这些引用自始至终由记录持有。 */
private fun CoreToLow.FunctionLowering.releaseStackRecord(record: OwnedEntry.StackRecord) {
    for (offset in record.objFieldOffsets) {
        val field = builder.temp(objPtr)
        builder.emit(LowLoad(field, objFieldSlot(record.slot, offset), objPtr, align = 8))
        release(field, objPtr)
    }
}

/** 弹出并逆序释放当前帧的 owned 条目(owned 绑定与栈上 MIXED 记录的对象字段)。 */
internal fun CoreToLow.FunctionLowering.releaseFrame() {
    val frame = ownedScopes.removeLast()
    for (entry in frame.asReversed()) releaseOwned(entry)
}

/**
 * 释放栈顶到 depth（不含 depth）的所有 owned 绑定，但**不弹栈**。
 *
 * break / continue 只在当前控制流路径上离开这些作用域：同一块在其它路径上仍会正常
 * 走到块尾，由 lowerBlock 的 releaseFrame 释放。弹栈会让那些路径丢掉帧而漏释放，
 * 所以这里只发释放指令，帧由各层 lowerBlock 的清理循环按路径分别弹出。
 */
internal fun CoreToLow.FunctionLowering.releaseScopesDownTo(depth: Int) {
    for (i in ownedScopes.size - 1 downTo depth) {
        for (entry in ownedScopes[i].asReversed()) releaseOwned(entry)
    }
}

/** 释放 Result 的有效载荷分支；纯标量载荷的 Result 无所有权动作。 */
internal fun CoreToLow.FunctionLowering.releaseResult(value: LowValue, type: LowType.Result, sema: SemaType.Or) {
    if (!hasOwnedCell(sema)) return
    val addr = addressOf(value, type)
    releaseResultByTag(addr, type, sema, tagOf(addr))
}

/** 按 tag 分支释放字段 1 / 2（三块）。 */
internal fun CoreToLow.FunctionLowering.releaseResultByTag(
    addr: LowValue, type: LowType.Result, sema: SemaType.Or, tag: LowValue
) {
    val condT = builder.temp(LowI1)
    builder.emit(LowCmp(condT, LowCmpPred.Eq, tag, ctx.oneI32))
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

/** Result 槽是否携带引用语义（对象或嵌套 Result）。 */
internal fun CoreToLow.FunctionLowering.hasOwnedCell(sema: SemaType.Or): Boolean =
    isObj(sema.ok) || isObj(sema.err) || sema.ok is SemaType.Or || sema.err is SemaType.Or

/** 释放一个 Result 槽：对象直接释放；嵌套 Result 按 tag 递归释放有效分支。 */
internal fun CoreToLow.FunctionLowering.releaseOwnedCell(
    addr: LowValue,
    cellType: LowType,
    cellSema: SemaType,
    index: Long,
) {
    if (isObj(cellSema)) {
        releaseCell(addr, cellType, index)
    } else if (cellSema is SemaType.Or && cellType is LowType.Result) {
        val (ptr, v) = loadCell(addr, cellType, index)
        releaseResultByTag(ptr, cellType, cellSema, tagOf(ptr))
    }
}

/** 读聚合(Result / boxed variant)地址 slot 0 的 tag；两者共用此布局约定。 */
internal fun CoreToLow.FunctionLowering.tagOf(addr: LowValue): LowValue {
    val tagPtr = builder.temp(LowType.Ptr(LowI32))
    builder.emit(LowGep(tagPtr, addr, listOf(ctx.zeroI32)))
    val tag = builder.temp(LowI32)
    builder.emit(LowLoad(tag, tagPtr, LowI32))
    return tag
}

internal fun CoreToLow.FunctionLowering.releaseCell(addr: LowValue, cellType: LowType, index: Long) {
    val ptr = builder.temp(LowType.Ptr(cellType))
    builder.emit(LowGep(ptr, addr, listOf(LowConstInt(index, LowI32))))
    val v = builder.temp(cellType)
    builder.emit(LowLoad(v, ptr, cellType))
    release(v, cellType)
}

/** retain 一个 Result 槽：对象直接 retain；嵌套 Result 递归。 */
internal fun CoreToLow.FunctionLowering.retainOwnedCell(
    addr: LowValue,
    cellType: LowType,
    cellSema: SemaType,
    index: Long,
) {
    if (isObj(cellSema)) {
        val (ptr, v) = loadCell(addr, cellType, index)
        retain(v, cellType)
    } else if (cellSema is SemaType.Or && cellType is LowType.Result) {
        val (ptr, v) = loadCell(addr, cellType, index)
        retainResult(v, cellType, cellSema)
    }
}

/** 拷贝 Result：retain 有效载荷分支（透传返回等场景）。 */
internal fun CoreToLow.FunctionLowering.retainResult(value: LowValue, type: LowType.Result, sema: SemaType.Or) {
    if (!hasOwnedCell(sema)) return
    retainResultAt(addressOf(value, type), type, sema)
}

/** 同 [retainResult]，直接作用于 Result 的地址（绑定槽、从 env 重组出的本地槽）。 */
internal fun CoreToLow.FunctionLowering.retainResultAt(addr: LowValue, type: LowType.Result, sema: SemaType.Or) {
    if (!hasOwnedCell(sema)) return
    val tag = tagOf(addr)
    val condT = builder.temp(LowI1)
    builder.emit(LowCmp(condT, LowCmpPred.Eq, tag, ctx.oneI32))
    val okBB = builder.newLabel("res.ret.ok")
    val errBB = builder.newLabel("res.ret.err")
    val endBB = builder.newLabel("res.ret.end")
    builder.terminate(LowCondBr(condT, okBB, emptyList(), errBB, emptyList()))
    builder.position(okBB)
    retainOwnedCell(addr, type.ok, sema.ok, 1L)
    builder.terminate(LowBr(endBB, emptyList()))
    builder.position(errBB)
    retainOwnedCell(addr, type.err, sema.err, 2L)
    builder.terminate(LowBr(endBB, emptyList()))
    builder.position(endBB)
}

internal fun CoreToLow.FunctionLowering.loadCell(
    addr: LowValue, cellType: LowType, index: Long
): Pair<LowValue, LowValue> {
    val ptr = builder.temp(LowType.Ptr(cellType))
    builder.emit(LowGep(ptr, addr, listOf(LowConstInt(index, LowI32))))
    val v = builder.temp(cellType)
    builder.emit(LowLoad(v, ptr, cellType))
    return ptr to v
}

/**
 * 退出路径（return / fail）释放全部活跃帧（等价于 releaseScopesDownTo(0):
 * 只发释放指令不弹栈——词法帧随后由 fallthrough 路径的各块尾负责释放,
 * 两条路径各释放一次,引用计数保持平衡）。@mem(region) 函数在此同步拆解
 * region(pop + free——与 owned 释放同覆盖每条退出路径;非 region no-op)。
 */
internal fun CoreToLow.FunctionLowering.releaseAllOwned() {
    releaseScopesDownTo(0)
    regionTeardown()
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
        val obj = p.sema != null && isObj(p.sema)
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
        // rt_cow_slot 按 8 字节槽序定址（被嵌套变异的字段必为对象槽）。
        val structName = structNameOf(recv.receiver) ?: error("CoreToLow: 变异接收者不是 struct")
        val unit = ctx.fieldUnitOf(structName, recv.field)
        val t = builder.temp(objPtr)
        if (ctx.isIdentitySema(fieldSemaOf(recv.receiver, recv.field))) {
            // 身份字段投影:恒共享,直取槽对象(不 COW)。
            callRt(t, "rt_slot_obj", listOf(outer, LowConstInt(unit.toLong(), LowI32)))
        } else {
            callRt(
                t, "rt_cow_slot",
                listOf(outer, LowConstInt(unit.toLong(), LowI32)),
            )
        }
        return t
    }
    if (recv is CoreDerefLValue) {
        // 经 mut[T] 盒的深层写(b[].v / n[][0]):盒本身不被替换。
        // 身份元素直取槽对象;值元素槽内 COW(此前取出的句柄保持旧值)。
        val mutTy = recv.expr.type as? SemaType.Mut
            ?: error("CoreToLow: 变异接收者的解引用不是 mut[T]")
        val box = lowerExpr(recv.expr).value
        val t = builder.temp(objPtr)
        if (ctx.isIdentitySema(mutTy.elem)) {
            callRt(t, "rt_slot_obj", listOf(box, ctx.zeroI32))
        } else {
            callRt(t, "rt_cow_slot", listOf(box, ctx.zeroI32))
        }
        return t
    }
    val nameLv = recv as? CoreNameLValue ?: error("CoreToLow: 变异接收者必须是绑定")
    val sema = nameLv.symbol?.type ?: error("CoreToLow: 变异接收者缺少符号")
    if (!isObj(sema)) error("CoreToLow: 只对托管对象做 COW 变异")
    val ty = ctx.lowTypeOf(sema)
    val slot = slots.getValue(nameLv.bindingSlot())
    val cur = builder.temp(ty)
    builder.emit(LowLoad(cur, slot, ty))
    // mut 是别名语义：变异直接改共享对象；var 按需 COW。
    // 身份 struct 恒共享:直改共享对象,永不 COW;值域 var 按需 COW。
    val rootIdentity = (nameLv.symbol?.type as? SemaType.Struct)?.name?.let { it in ctx.structIdentity } == true
    if (rootIdentity || skipCow(assign)) return cur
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
    val decl = ctx.structDecls.getValue(structName)
    return decl.fields.firstOrNull { it.name == field }?.sema
        ?: error("CoreToLow: struct $structName 没有字段 $field 或字段未解析")
}

/** 接收者是 move 的 owned 引用时，读取用毕即释放（字段 / 下标都是借用语义）。 */
internal fun CoreToLow.FunctionLowering.borrowReceiver(v: LV, sema: SemaType) {
    if (v.owned && isObj(sema)) release(v.value, ctx.lowTypeOf(sema))
}

/**
 * 聚合值的寻址：LowType.Result 是 first-class 值，取字段需要地址。
 * 统一经临时 alloca + store；绑定槽直连与消解留给后续优化。
 */
internal fun CoreToLow.FunctionLowering.addressOf(value: LowValue, type: LowType): LowValue {
    val slot = builder.alloca(type, "addr")
    builder.emit(LowStore(slot, value))
    return slot
}

/** 零值：嵌套 Result 递归构造 err 零值；struct 在 Low 层是指针，零值为 null。 */
internal fun CoreToLow.FunctionLowering.zeroValue(type: LowType): LowValue = when (type) {
    is LowType.Int -> LowConstInt(0L, type)
    is LowType.Float -> LowConstFloat(IeeeValue.zero(IeeeFormat.fromWidth(type.width)), type)
    is LowType.Result -> buildResult(type, ok = false, payload = null, payloadSema = null)
    else -> LowConstNull(type)
}

/**
 * Result 构造。载荷按值语义接管（owned 转移 / borrow 的对象载荷 retain 一份）。
 */
internal fun CoreToLow.FunctionLowering.buildResult(
    type: LowType.Result,
    ok: Boolean,
    payload: LV?,
    payloadSema: SemaType?,
): LowValue {
    val slot = builder.alloca(type, "result")
    val tagPtr = builder.temp(LowType.Ptr(LowI32))
    builder.emit(LowGep(tagPtr, slot, listOf(ctx.zeroI32)))
    builder.emit(LowStore(tagPtr, LowConstInt(if (ok) 1L else 0L, LowI32)))

    fun cell(index: Long, cellType: LowType, v: LowValue?) {
        val ptr = builder.temp(LowType.Ptr(cellType))
        builder.emit(LowGep(ptr, slot, listOf(LowConstInt(index, LowI32))))
        builder.emit(LowStore(ptr, v ?: zeroValue(cellType)))
    }

    val payloadType = if (ok) type.ok else type.err
    if (payload != null && payloadSema != null && !payload.owned) {
        // 对象载荷 retain；嵌套 Result 载荷按其 tag 递归 retain（否则 anf 临时
        // 释放后聚合槽内的引用悬垂）。
        if (isObj(payloadSema)) {
            retain(payload.value, payloadType)
        } else if (payloadSema is SemaType.Or && payloadType is LowType.Result) {
            retainResult(payload.value, payloadType, payloadSema)
        }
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

/**
 * 可失败操作的 Result 菱形:cond 为真以 [ok] 的载荷构造 ok 结果,否则以
 * [err] 的载荷构造 err 结果,两支写入同一 [slot] 后在 end 块汇合装载。
 *
 * ok/err 槽模式(parse / map 读 / as? 同款):[slot] 由调用方 alloca——
 * cond 求值期间的资源释放(release/borrow)必须先于分支 terminate;
 * 载荷构造侧的 release 由 lambda 自理。返回 owned 的 Result 值。
 */
internal fun CoreToLow.FunctionLowering.buildResultDiamond(
    slot: LowValue,
    resultType: LowType.Result,
    cond: LowValue,
    label: String,
    ok: () -> Pair<LV, SemaType>,
    err: () -> Pair<LV, SemaType>,
): LowValue {
    val okBB = builder.newLabel("$label.ok")
    val errBB = builder.newLabel("$label.err")
    val endBB = builder.newLabel("$label.end")
    builder.terminate(LowCondBr(cond, okBB, emptyList(), errBB, emptyList()))
    builder.position(okBB)
    val (okLV, okSema) = ok()
    builder.emit(LowStore(slot, buildResult(resultType, true, okLV, okSema)))
    builder.terminate(LowBr(endBB, emptyList()))
    builder.position(errBB)
    val (errLV, errSema) = err()
    builder.emit(LowStore(slot, buildResult(resultType, false, errLV, errSema)))
    builder.terminate(LowBr(endBB, emptyList()))
    builder.position(endBB)
    val result = builder.temp(resultType)
    builder.emit(LowLoad(result, slot, resultType))
    return result
}
