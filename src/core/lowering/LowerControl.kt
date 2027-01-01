package lumos.core.lowering

/**
 * 语句与控制流下降（FunctionLowering 扩展）：块 / 绑定 / 赋值 / while / 多分支、
 * LValue 寻址（字段与下标的槽地址）、本帧 return / fail 出口。非局部退出见
 * LowerNonLocal.kt。程序级状态经 `ctx` 访问。
 */

import lumos.ast.BuiltinSymbol
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.ast.low.*

internal fun CoreToLow.FunctionLowering.lowerBlock(block: CoreBlock, scoped: Boolean = true) {
    val depth = ownedScopes.size
    // 块级名字作用域：块内同名绑定（如 or e => e 的 arm 绑定遮蔽外层 e）
    // 不得外泄，退出块时恢复外层可见性。tailExpr 与 lambda body 同域的调用方
    // 传 scoped=false（tail 引用 body 内的 anf 临时）。
    val savedSlots = if (scoped) HashMap(slots) else null
    ownedScopes.addLast(mutableListOf())
    for (stmt in block.stmts) {
        if (builder.terminated()) break
        lowerStmt(stmt)
    }
    // 自己的帧仍在才由此处释放：break 的连锁释放可能已把本帧（连同更深的）弹掉，
    // 此时绝不能弹外层帧（否则循环体每轮误释放外层绑定）。
    if (!builder.terminated() && ownedScopes.size == depth + 1) {
        releaseFrame()
    }
    // 栈平衡：退出 / break 路径可能已释放并弹出更深的帧。
    while (ownedScopes.size > depth) ownedScopes.removeLast()
    if (savedSlots != null) {
        slots.clear()
        slots.putAll(savedSlots)
    }
}

internal fun CoreToLow.FunctionLowering.lowerStmt(stmt: CoreStmt) {
    when (stmt) {
        is CoreBindStmt -> lowerBindStmt(stmt)
        is CoreAssignStmt -> lowerAssignStmt(stmt)

        is CoreExprStmt -> {
            val v = lowerExpr(stmt.expr)
            dropOwnedTemp(v, stmt.expr.type)
        }

        is CoreMultiBranch -> lowerMulti(stmt)
        is CoreExitStmt -> lowerExit(stmt)
        is CoreScopeStmt -> lowerBlock(stmt.block)
        is CoreWhileStmt -> lowerWhile(stmt)

        is CoreBreakStmt -> {
            val frame = findLoop(stmt.label) ?: error("CoreToLow: break 不在循环中")
            frame.hasBreak = true
            // 只在本路径释放循环体内的 owned 绑定，不弹栈（其它路径仍要走到块尾）。
            releaseScopesDownTo(frame.depth)
            builder.terminate(LowBr(frame.end, emptyList()))
        }

        is CoreContinueStmt -> {
            val frame = findLoop(stmt.label) ?: error("CoreToLow: continue 不在循环中")
            releaseScopesDownTo(frame.depth)
            builder.terminate(LowBr(frame.cont, emptyList()))
        }

        is CoreForStmt -> error("CoreToLow: for 应已由 LowerFor 下降")
    }
}

/** 绑定语句:求值后按 owned/借用接管引用,槽存值;对象/Result 登记 releasing。 */
internal fun CoreToLow.FunctionLowering.lowerBindStmt(stmt: CoreBindStmt) {
    // 栈化绑定(P1a):Stackify pass 标记(决策在 Core 层)——无头 alloca 槽直存,
    // 无 malloc/rc 账目;槽即对象本体(lowerName 直接返回槽地址)。
    if (stmt.stackSlot) {
        lowerStackBind(stmt)
        return
    }
    // void 值也必须求值（调用副作用）；只是不需要槽位。
    val v = lowerExpr(stmt.value)
    if (!ctx.isVoidType(stmt.value.type)) {
        val sema = stmt.value.type
        // 无头对象指针的 Val 转名：指针值直存，不接管/retain（它没有 rc 头）。
        if (isHeaderless(v.value)) {
            val slot = builder.alloca(ctx.lowTypeOf(sema), stmt.name)
            defineSlot(stmt.slotId!!, slot)
            headerlessBindings += stmt.slotId!!
            builder.emit(LowStore(slot, v.value))
            return
        }
        if (sema is SemaType.FfiStruct) {
            // ffi struct 值语义:槽存指针;借用源复制到新 alloca,owned 构造直接接管指针。
            val ptrTy = ctx.lowTypeOf(sema)
            val structTy = (ptrTy as LowType.Ptr).pointee as LowType.Struct
            if (v.owned) {
                val slot = builder.alloca(ptrTy, stmt.name)
                defineSlot(stmt.slotId!!, slot)
                builder.emit(LowStore(slot, v.value))
            } else {
                val mem = builder.alloca(structTy, "${stmt.name}.mem")
                copyFfiBytes(structTy, v.value, mem)
                val slot = builder.alloca(ptrTy, stmt.name)
                defineSlot(stmt.slotId!!, slot)
                builder.emit(LowStore(slot, mem))
            }
            return
        }
        // 借用绑定（match 载荷等）不接管引用：直接存值，不参与释放。
        val value = if (stmt.owned) takeOwnership(v, sema) else v.value
        val slot = builder.alloca(ctx.lowTypeOf(sema), stmt.name)
        defineSlot(stmt.slotId!!, slot)
        if (stmt.owned && (isObj(sema) || sema is SemaType.Or)) {
            ownedScopes.last() += OwnedEntry.Binding(stmt.slotId!!, ctx.lowTypeOf(sema), sema)
        }
        builder.emit(LowStore(slot, value))
    }
}

/** 赋值语句:按目标形态(名字/下标/字段/解引用)分派,各有一套所有权纪律。 */
internal fun CoreToLow.FunctionLowering.lowerAssignStmt(stmt: CoreAssignStmt) {
    when (val t = stmt.target) {
        is CoreNameLValue -> assignName(t, stmt)
        is CoreIndexLValue -> assignIndex(t, stmt)
        is CoreFieldLValue -> assignField(t, stmt)
        is CoreDerefLValue -> assignDeref(t, stmt)
    }
    // 赋值重写了目标槽(可能恰好是刚被 move 清空的同名槽)——清 null
    // 事实,后续 release 照常(值语义覆盖后槽里确有值)。
    (stmt.target as? CoreNameLValue)?.let { t ->
        // 赋值重写目标槽:清掉该槽的 move 记录(按槽键——别名同槽同清)。
        slots[t.bindingSlot()]?.let { movedSlots.remove(it) }
    }
}

/** x = push(x, elem) 形态识别：目标与首实参是同一绑定，数组为动态数组。 */
private fun pushAssignArgs(t: CoreNameLValue, value: CoreExpr): List<CoreExpr>? {
    if (value !is CoreCallExpr) return null
    val args = when (val callee = value.callee) {
        is CoreNameExpr -> if (callee.name == "push" && callee.symbol is BuiltinSymbol && value.args.size == 2) {
            value.args
        } else {
            null
        }
        is CoreFieldExpr -> if (callee.field == "push" && value.args.size == 1) {
            listOf(callee.receiver) + value.args
        } else {
            null
        }
        else -> null
    } ?: return null
    val first = args[0] as? CoreNameExpr ?: return null
    if (first.slotId == null || first.slotId != t.slotId) return null
    val ty = value.type as? SemaType.Array ?: return null
    if (ty.size != null) return null
    return args
}

/** 名字赋值:对象是值语义覆盖(先 retain 新值再释放旧引用,自赋值安全);Result 逐臂释放/保留。 */
private fun CoreToLow.FunctionLowering.assignName(t: CoreNameLValue, stmt: CoreAssignStmt) {
    val slot = slots[t.bindingSlot()]
        ?: error("CoreToLow: 未知赋值目标 ${t.name}")
    // x = push(x, elem)：赋值立即覆盖 x，旧数组引用被消费，可走消费式追加
    // （唯一堆数组原地扩容；共享时克隆后释放旧引用，值语义不变）。
    val pushArgs = pushAssignArgs(t, stmt.value)
    if (pushArgs != null) {
        val result = lowerPush(pushArgs, consumeFirst = true)
        builder.emit(LowStore(slot, result.value))
        return
    }
    val v = lowerExpr(stmt.value)
    val sema = stmt.value.type
    if (sema is SemaType.FfiStruct) {
        // ffi struct 值语义:把新值字节复制进当前绑定指向的内存(槽存指针)。
        val ptrTy = ctx.lowTypeOf(sema)
        val structTy = (ptrTy as LowType.Ptr).pointee as LowType.Struct
        val ptr = builder.temp(ptrTy)
        builder.emit(LowLoad(ptr, slot, ptrTy))
        copyFfiBytes(structTy, v.value, ptr)
        return
    }
    if (isObj(sema)) {
        // 值语义覆盖：先 retain 新值再释放槽里的旧引用——自赋值(v = v)下
        // 新值与旧值同指针,先释放会 UAF(分配器复用后崩溃)。
        val ty = ctx.lowTypeOf(sema)
        val newVal = takeOwnership(v, sema)
        val old = builder.temp(ty)
        builder.emit(LowLoad(old, slot, ty))
        release(old, ty)
        builder.emit(LowStore(slot, newVal))
    } else if (sema is SemaType.Or && ctx.lowTypeOf(sema) is LowType.Result) {
        // 同样先 retain 新值再释放旧值(自赋值 r = r 时 payload 同指针)
        val ty = ctx.lowTypeOf(sema) as LowType.Result
        if (!v.owned) retainResult(v.value, ty, sema)
        val old = builder.temp(ty)
        builder.emit(LowLoad(old, slot, ty))
        releaseResult(old, ty, sema)
        builder.emit(LowStore(slot, v.value))
    } else {
        builder.emit(LowStore(slot, v.value))
    }
}

/** 数组元素写:变异点,先按需 COW;对象元素经 rt_obj_array_set(带越界检查,retain 新/释放旧),
 *  标量经 rt_array_slot 定址后类型化 store;已证明在界的下标(boundsProven /
 *  定长常量下标)跳过检查——对象元素退回 rt_set_slot_obj,标量经
 *  arraySlotUnchecked 直接定址(P1/P2)。 */
private fun CoreToLow.FunctionLowering.assignIndex(t: CoreIndexLValue, stmt: CoreAssignStmt) {
    val recvTy = lvalueSemaType(t.receiver)
    // 括号律选一写位:FFI 数组视图与身份盒内数组。
    if (recvTy is SemaType.Ptr && recvTy.elem !is SemaType.Array) {
        // 单元素 &T / Volatile[T] 的 p[0] ≡ p[](Check 已限定常量 0)。
        val addr = lvaluePointerAddr(t.receiver)
        val v = lowerExpr(stmt.value)
        builder.emit(LowStore(addr, v.value, volatile = recvTy.volatile))
        return
    }
    // pin 改写的单元素写:x[0] = v(x 声明是值类型,Check 层引用已改写为 [T])。
    // Core 层的 lvalueSemaType 取声明类型,此处按形态识别:绑定根 + 常量 0 下标
    // + 声明不是容器/句柄(那种情形上面与旧路径已处理)。
    val pinSingle = t.receiver is CoreNameLValue &&
            (t.index as? CoreIntLit)?.value?.toInt() == 0 &&
            t.receiver.let { r ->
                val st = r.symbol?.type
                st != null && st !is SemaType.Array && st !is SemaType.Map &&
                        st !is SemaType.Mut && st != SemaType.Str && st !is SemaType.Ptr
            }
    if (pinSingle) {
        val addr = lvaluePointerAddr(t.receiver)
        val v = lowerExpr(stmt.value)
        builder.emit(LowStore(addr, v.value))
        return
    }
    if (recvTy is SemaType.Ptr && recvTy.elem is SemaType.Array) {
        val arr = recvTy.elem as SemaType.Array
        val bytes = ctx.arrayElemBytes(arr.elem)
        val recv = lowerLValueValue(t.receiver)
        val idx = lowerExpr(t.index).value
        val v = lowerExpr(stmt.value)
        val (addr, len) = if (arr.dynBound != null) {
            // 动态界视图:界取胖值分量(运行期),rt_ptr_slot 内含越界 trap。
            dynViewParts(recv)
        } else {
            recv to LowConstInt(
                (arr.size ?: error("CoreToLow: 数组视图必须是定长或动态界")).toLong(), LowI32
            )
        }
        val slot = builder.temp(LowType.Ptr(null))
        callRt(slot, "rt_ptr_slot", listOf(addr, idx, len, LowConstInt(bytes.toLong(), LowI32)))
        builder.emit(LowStore(slot, v.value, volatile = recvTy.volatile))
        return
    }
    if (recvTy is SemaType.Mut && recvTy.elem is SemaType.Array) {
        // 盒内数组按位写:身份域原位(别名可见)。
        val arr = recvTy.elem
        val recv = lowerLValueValue(t.receiver)
        val idx = lowerExpr(t.index).value
        val arrObj = slotObjRead(recv, 0)
        val v = lowerExpr(stmt.value)
        // 已证明在界(结构性标记 / 定长常量下标)时跳过检查直接定址(P1)。
        val proven = t.boundsProven || constIndexProven(arr, t.index)
        if (ctx.isObjElem(arr.elem)) {
            // 对象数组动态下标写:未证明位走 rt_obj_array_set(带越界检查,P0 基线)。
            callRt(null, if (proven) "rt_set_slot_obj" else "rt_obj_array_set", listOf(arrObj, idx, v.value))
            if (v.owned) release(v.value, objPtr)
        } else {
            var stored = v.value
            if (arr.elem == SemaType.Bool) stored = widenBoolToI32(stored)
            val elemTy = if (arr.elem == SemaType.Bool) LowI32 else ctx.lowTypeOf(arr.elem)
            val slot = if (proven) {
                arraySlotUnchecked(arrObj, idx, ctx.arrayElemBytes(arr.elem))
            } else {
                builder.temp(LowType.Ptr(null)).also { s ->
                    callRt(
                        s,
                        "rt_array_slot",
                        listOf(arrObj, idx, LowConstInt(ctx.arrayElemBytes(arr.elem).toLong(), LowI32))
                    )
                }
            }
            builder.emit(LowStore(slot, stored))
        }
        return
    }
    if (recvTy is SemaType.Map) {
        // Map 写下标:插入或覆盖。v1 仅局部绑定根(Check 已限制);嵌套容器点名。
        val nameLv = t.receiver as? CoreNameLValue
            ?: error("CoreToLow: 容器下标写目标应已在 Check 限制为绑定")
        val slot = slots.getValue(nameLv.bindingSlot())
        val curMap = builder.temp(objPtr)
        builder.emit(LowLoad(curMap, slot, objPtr))
        val cowed = builder.temp(objPtr)
        callRt(cowed, "rt_map_cow", listOf(curMap))
        builder.emit(LowStore(slot, cowed))
        val keyObj = boxKey(lowerExpr(t.index), recvTy.key)
        val vLV = lowerExpr(stmt.value)
        val valueIsObj = ctx.isObjSema(recvTy.value)
        val cell = builder.alloca(ctx.lowTypeOf(recvTy.value), "map.v")
        builder.emit(LowStore(cell, vLV.value))
        val newMap = builder.temp(objPtr)
        callRt(newMap, "rt_map_slot", listOf(cowed, keyObj.value, cell))
        builder.emit(LowStore(slot, newMap))
        if (keyObj.owned) release(keyObj.value, objPtr)
        if (vLV.owned && valueIsObj) release(vLV.value, ctx.lowTypeOf(recvTy.value))
        return
    }
    val arr = mutationBase(t.receiver, stmt)
    val idx = lowerExpr(t.index).value
    val elem = arrayElemSemaOf(t.receiver)
    // 已证明在界(结构性标记 / 定长常量下标)时跳过检查直接定址(P1)。
    val recvArr = lvalueSemaType(t.receiver) as? SemaType.Array
    val proven = t.boundsProven || (recvArr != null && constIndexProven(recvArr, t.index))
    if (ctx.isObjElem(elem)) {
        val v = lowerExpr(stmt.value)
        // 对象数组动态下标写:未证明位走 rt_obj_array_set(带越界检查,P0 基线)。
        callRt(null, if (proven) "rt_set_slot_obj" else "rt_obj_array_set", listOf(arr, idx, v.value))
        if (v.owned) release(v.value, objPtr)
    } else {
        val elemTy = ctx.lowTypeOf(elem)
        val slot = if (proven) {
            arraySlotUnchecked(arr, idx, ctx.arrayElemBytes(elem))
        } else {
            builder.temp(LowType.Ptr(elemTy)).also { s ->
                callRt(
                    s,
                    "rt_array_slot",
                    listOf(arr, idx, LowConstInt(ctx.arrayElemBytes(elem).toLong(), LowI32))
                )
            }
        }
        val v = lowerExpr(stmt.value).value
        builder.emit(LowStore(slot, v))
    }
}

/** struct 字段写:ffi struct 接收者走 GEP(无 COW);托管 struct 的对象字段按
 *  8 字节槽序固定偏移内联读写(写展开 retain/release),ffi 字段逐字节复制,
 *  标量字段按布局偏移类型化 store。 */
private fun CoreToLow.FunctionLowering.assignField(t: CoreFieldLValue, stmt: CoreAssignStmt) {
    val recvSema = lvalueSemaType(t.receiver)
    if (recvSema is SemaType.FfiStruct) {
        val fieldSema = ctx.ffiStructDecls.getValue(recvSema.name).fields
            .firstOrNull { it.name == t.field }?.sema ?: SemaType.Error
        val structTy = ctx.ffiStructTypes.getValue(recvSema.name)
        val index = ctx.ffiStructDecls.getValue(recvSema.name).fields.indexOfFirst { it.name == t.field }
        val base = ffiReceiverAddr(t.receiver, structTy)
        val v = lowerExpr(stmt.value)
        storeFfiField(structTy, base, index, fieldSema, v.value)
        return
    }
    val fieldSema = fieldSemaOf(t.receiver, t.field)
    val structName = structNameOf(t.receiver)
        ?: error("CoreToLow: 字段接收者不是 struct")
    val obj = mutationBase(t.receiver, stmt)
    val slot = ctx.fieldSlot(structName, t.field)
    if (fieldSema is SemaType.FfiStruct) {
        // 内联 ffi 字段:字节复制进记录嵌入内存。
        val v = lowerExpr(stmt.value)
        val structTy = ctx.ffiStructTypes.getValue(fieldSema.name)
        val dst = recordFieldAddrAs(obj, slot.offset, structTy)
        copyFfiBytes(structTy, v.value, dst)
        return
    }
    if (isObj(fieldSema)) {
        val v = lowerExpr(stmt.value)
        slotObjSet(obj, slot.unit, v.value)
        // set_slot_obj 内部 retain 即接管；owned 临时归还多余一份。
        if (v.owned) release(v.value, ctx.lowTypeOf(fieldSema))
    } else {
        var v = lowerExpr(stmt.value).value
        // bool 字段按 i32 槽存储,与构造路径对称(pointee 为 i32)。
        if (fieldSema == SemaType.Bool) v = widenBoolToI32(v)
        // 布局透明化:按对象是否有头选择字段地址。
        val addr = fieldAddr(obj, structName, slot)
        builder.emit(LowStore(addr, v, align = slot.align))
    }
}

/** 解引用写:地址即槽,直接 store(指针语义,无所有权动作)。 */
private fun CoreToLow.FunctionLowering.assignDeref(t: CoreDerefLValue, stmt: CoreAssignStmt) {
    val recvTy = t.expr.type
    if (recvTy is SemaType.Mut) {
        // 身份盒写穿:单槽覆盖(obj 元素经 set_slot_obj 释放旧值并接管新值)。
        val box = lowerExpr(t.expr).value
        val elem = recvTy.elem
        if (ctx.isObjSema(elem)) {
            val v = lowerExpr(stmt.value)
            slotObjSet(box, 0, v.value)
            if (v.owned) release(v.value, ctx.lowTypeOf(elem))
        } else {
            var v = lowerExpr(stmt.value).value
            if (elem == SemaType.Bool) v = widenBoolToI32(v)
            // 盒单槽(BLOB record payload+0)内联定址。
            val addr = objFieldSlot(box, 0)
            builder.emit(LowStore(addr, v))
        }
        return
    }
    // Atomic 的括号律简写与 store(counter, value) 共用同一条 SeqCst 下降路径。
    if (recvTy is SemaType.Ptr && recvTy.atomic) {
        lowerAtomicStore(listOf(t.expr, stmt.value))
        return
    }
    val address = lowerExpr(t.expr).value
    val v = lowerExpr(stmt.value)
    if (recvTy is SemaType.Ptr && recvTy.elem is SemaType.Array) {
        val array = recvTy.elem as SemaType.Array
        if (recvTy.volatile) {
            lowerVolatileWholeWrite(address, v, array)
            return
        }
        // 括号律取全体写位:&[T, N] 整数组写 = 数组 payload 边界拷贝进 FFI 内存。
        callRt(null, "rt_mem_from_arr", listOf(address, v.value))
        if (v.owned) release(v.value, objPtr)
        return
    }
    builder.emit(LowStore(address, v.value, volatile = (recvTy as? SemaType.Ptr)?.volatile == true))
}

/** Volatile 整块写入：先克隆独立源快照，再按低地址到高地址写出。 */
private fun CoreToLow.FunctionLowering.lowerVolatileWholeWrite(
    address: LowValue,
    source: LV,
    array: SemaType.Array,
) {
    val arrayTy = ctx.lowTypeOf(array)
    val snapshot = builder.temp(arrayTy)
    builder.emit(LowClone(snapshot, source.value, arrayTy))
    // 克隆完成后源值与快照的所有权独立；目标写入不会改变后续读取内容。
    if (source.owned) release(source.value, arrayTy)

    val size = array.size ?: error("CoreToLow: Volatile 数组视图必须是定长")
    val elemBytes = ctx.arrayElemBytes(array.elem)
    var offset = 0
    for (chunkBytes in ctx.volatileChunkPlan(size * elemBytes)) {
        val chunkTy = LowType.Int(chunkBytes * 8)
        val chunk = builder.temp(chunkTy)
        builder.emit(LowLoad(chunk, objFieldSlot(snapshot, offset), chunkTy, align = 1))
        builder.emit(LowStore(rawByteOffset(address, offset), chunk, align = 1, volatile = true))
        offset += chunkBytes
    }
    release(snapshot, arrayTy)
}

/** 单元素指针写的目标地址:声明即指针 → load 槽;pin 改写的值绑定 → 槽地址即指针。 */
private fun CoreToLow.FunctionLowering.lvaluePointerAddr(lv: CoreLValue): LowValue = when (lv) {
    is CoreNameLValue -> {
        val slot = slots.getValue(lv.bindingSlot())
        val declared = lv.symbol?.type
        if (declared is SemaType.Ptr || declared is SemaType.Addr) {
            val t = builder.temp(objPtr)
            builder.emit(LowLoad(t, slot, objPtr))
            t
        } else {
            slot
        }
    }

    else -> error("CoreToLow: 指针写目标 v1 仅支持绑定根")
}

/** 由内到外找目标循环：无标签取最内层，有标签取最近的同名循环。 */
internal fun CoreToLow.FunctionLowering.findLoop(label: String?): LoopFrame? {
    if (label == null) return loopEnds.lastOrNull()
    for (i in loopEnds.indices.reversed()) if (loopEnds[i].label == label) return loopEnds[i]
    return null
}

internal fun CoreToLow.FunctionLowering.lowerWhile(stmt: CoreWhileStmt) {
    val condLabel = builder.newLabel("while.cond")
    val bodyLabel = builder.newLabel("while.body")
    val endLabel = builder.newLabel("while.end")
    val stepLabel = stmt.step?.let { builder.newLabel("while.step") }
    // continue 指向 step（for 的递增）或 cond。
    val contLabel = stepLabel ?: condLabel

    // 被跨 lambda 的 break/continue 指向的循环:进入前分配控制帧 {pending, kind} 并清零
    // (消费点同样清零,各轮入口恒为 0)。局部的 break/continue 不用它——仍是结构化跳转。
    val loopId = stmt.loopId
    val targeted = loopId != null && loopId in ctx.nlInfo.loopTargets
    var ctl: LowTemp? = null
    if (targeted) {
        val slot = builder.alloca(loopCtlType(), "loop.ctl")
        val pendingPtr = builder.temp(LowType.Ptr(LowI32))
        builder.emit(LowGep(pendingPtr, slot, listOf(ctx.zeroI32)))
        builder.emit(LowStore(pendingPtr, ctx.zeroI32))
        ctl = slot
    }

    builder.terminate(LowBr(condLabel, emptyList()))
    builder.position(condLabel)
    val cond = lowerExpr(stmt.cond)
    // 条件求值即发散(条件块内的 return/fail):循环体、步进与其后都不可达。
    if (builder.terminated()) return
    builder.terminate(LowCondBr(cond.value, bodyLabel, emptyList(), endLabel, emptyList()))

    builder.position(bodyLabel)
    val frame = LoopFrame(
        stmt.label, endLabel, contLabel, ownedScopes.size,
        // 跨 lambda 的 break 同样让出口块可达(恒真条件也不按静态死路收尾)。
        hasBreak = targeted && loopId in ctx.nlInfo.loopBreakTargets,
        id = loopId,
        ctl = ctl,
    )
    loopEnds.addLast(frame)
    lowerBlock(stmt.body)
    loopEnds.removeLast()
    if (!builder.terminated()) builder.terminate(LowBr(contLabel, emptyList()))

    if (stepLabel != null) {
        builder.position(stepLabel)
        lowerBlock(stmt.step)
        if (!builder.terminated()) builder.terminate(LowBr(condLabel, emptyList()))
    }

    builder.position(endLabel)
    // 恒真条件且体内没有 break:出口块没有可达前驱(`while true { }` 永不完成),
    // 其后是静态死路——与 Builder.finish 的可达性同判据,立即 unreachable 收尾,
    // 同块后续语句不再下降。
    if (isConstTrue(cond.value) && !frame.hasBreak) builder.terminate(LowUnreachable)
}

internal fun CoreToLow.FunctionLowering.lowerMulti(stmt: CoreMultiBranch) {
    val end = builder.newLabel("multi.end")
    var next = builder.currentLabel()
    // 是否有路径落到汇合块:未终结的分支块/else 块(跳到 end)。
    var reachesEnd = false
    // 落空边是否静态存在:前一分支的条件是常量真(LowerMatch 的链闭合末臂、
    // `if true`)时,其后的分支与 else 都不可达——与 Builder.finish 的可达性
    // 同判据,这里就不下降(LowCheck 只看语法可达,不可达块间的 temp 使用
    // 会被判支配违规)。
    var nextLive = true

    for (branch in stmt.branches) {
        // 落空边静态不存在(前一分支条件恒真):这个分支及其后的分支不可达,
        // 不下降(落空块在循环后统一占位收尾)。
        if (!nextLive) break
        builder.position(next)
        val cond = lowerExpr(branch.cond).value
        if (builder.terminated()) {
            // 条件求值即发散(条件块内的 return/fail):本分支的体与后续分支都
            // 不可达。此前已有路径落到汇合块时,汇合块仍是其后语句的落点。
            if (reachesEnd) builder.position(end)
            return
        }
        val body = builder.newLabel("multi.body")
        val cont = builder.newLabel("multi.next")
        builder.terminate(LowCondBr(cond, body, emptyList(), cont, emptyList()))
        nextLive = !isConstTrue(cond)
        builder.position(body)
        lowerBlock(branch.block)
        if (!builder.terminated()) {
            builder.terminate(LowBr(end, emptyList()))
            reachesEnd = true
        }
        next = cont
    }

    // 落空块是上一分支条件跳转的目标,必须存在:可达则下降 else / 直落 end;
    // 末分支条件恒真时它静态不可达——占位收尾。
    builder.position(next)
    if (nextLive) {
        stmt.elseBlock?.let(::lowerBlock)
        if (!builder.terminated()) {
            builder.terminate(LowBr(end, emptyList()))
            reachesEnd = true
        }
    } else {
        builder.terminate(LowUnreachable)
    }
    builder.position(end)
    // 没有路径落到汇合块(全部分支与 else 都已终结,或末臂条件恒真):其后是
    // 静态死路。立即以 unreachable 收尾——同块的后续语句不再下降(lowerBlock
    // 见终结即停)。此前死代码照常下降到不可达块,而 LowCheck 对不可达块间的
    // temp 使用一律判支配违规(不可达块的支配集为自身):`if c { return } else
    // { return }` 之后再写一个用到前面绑定的 if 即内部错误。
    if (!reachesEnd) builder.terminate(LowUnreachable)
}

/** 常量真条件(与 Builder.finish 的可达性判定同一判据)。 */
private fun isConstTrue(cond: LowValue): Boolean = cond is LowConstInt && cond.value != 0L

internal fun CoreToLow.FunctionLowering.lowerFieldAddr(lvalue: CoreFieldLValue): LowValue {
    val base = lowerLValueValue(lvalue.receiver)
    val fieldType = fieldTypeOf(lvalue)
    val index = fieldIndexOf(lvalue.receiver, lvalue.field)
    val ptr = builder.temp(LowType.Ptr(fieldType))
    builder.emit(LowGep(ptr, base, listOf(LowConstInt(index.toLong(), LowI32))))
    return ptr
}

internal fun CoreToLow.FunctionLowering.lowerIndexAddr(lvalue: CoreIndexLValue): LowValue {
    val base = lowerLValueValue(lvalue.receiver)
    val index = lowerExpr(lvalue.index).value
    val elemType = elemTypeOf(lvalue.receiver)
    val ptr = builder.temp(LowType.Ptr(elemType))
    builder.emit(LowGep(ptr, base, listOf(index)))
    return ptr
}

internal fun CoreToLow.FunctionLowering.lowerLValueValue(lvalue: CoreLValue): LowValue = when (lvalue) {
    is CoreNameLValue -> {
        val slot = slots[lvalue.bindingSlot()]
            ?: error("CoreToLow: 未知绑定 ${lvalue.name}")
        val type = lvalueType(lvalue)
        val loaded = builder.temp(type)
        builder.emit(LowLoad(loaded, slot, type))
        loaded
    }

    is CoreFieldLValue -> {
        val addr = lowerFieldAddr(lvalue)
        val type = fieldTypeOf(lvalue)
        val loaded = builder.temp(type)
        builder.emit(LowLoad(loaded, addr, type))
        loaded
    }

    is CoreDerefLValue -> lowerExpr(lvalue.expr).value

    is CoreIndexLValue -> lowerIndexAddr(lvalue)
}

internal fun CoreToLow.FunctionLowering.lvalueType(lvalue: CoreLValue): LowType = when (lvalue) {
    is CoreNameLValue -> lvalue.symbol?.type?.let { ctx.lowTypeOf(it) } ?: LowType.Ptr(null)
    is CoreFieldLValue -> fieldTypeOf(lvalue)
    is CoreDerefLValue -> LowType.Ptr(null)
    is CoreIndexLValue -> elemTypeOf(lvalue.receiver)
}

internal fun CoreToLow.FunctionLowering.fieldTypeOf(lvalue: CoreFieldLValue): LowType {
    val structName = structNameOf(lvalue.receiver) ?: error("CoreToLow: 字段接收者不是 struct")
    val index = ctx.structFieldIndex[structName]?.get(lvalue.field)
        ?: error("CoreToLow: struct $structName 没有字段 ${lvalue.field}")
    return ctx.structTypes.getValue(structName).fields[index]
}

internal fun CoreToLow.FunctionLowering.fieldIndexOf(receiver: CoreLValue, field: String): Int {
    val structName = structNameOf(receiver) ?: error("CoreToLow: 字段接收者不是 struct")
    return ctx.structFieldIndex[structName]?.get(field)
        ?: error("CoreToLow: struct $structName 没有字段 $field")
}

internal fun CoreToLow.FunctionLowering.structNameOf(lvalue: CoreLValue): String? = when (lvalue) {
    is CoreNameLValue -> (lvalue.symbol?.type as? SemaType.Struct)?.name
    // 嵌套字段链(o.i.v = 50 的 o.i):经字段表逐层解析接收者类型。
    else -> (lvalueSemaType(lvalue) as? SemaType.Struct)?.name
}

internal fun CoreToLow.FunctionLowering.elemTypeOf(receiver: CoreLValue): LowType = when (receiver) {
    is CoreNameLValue -> {
        val type = receiver.symbol?.type as? SemaType.Array
            ?: error("CoreToLow: 暂不支持该下标接收者")
        ctx.lowTypeOf(type.elem)
    }

    else -> error("CoreToLow: 暂不支持该下标接收者")
}

/** 下标写的元素类型：绑定或字段链（xs.buf[i] = v 的 buf 字段）上的数组元素。 */
internal fun CoreToLow.FunctionLowering.arrayElemSemaOf(receiver: CoreLValue): SemaType =
    when (receiver) {
        is CoreNameLValue -> receiver.symbol?.type as? SemaType.Array
        is CoreFieldLValue -> fieldSemaOf(receiver.receiver, receiver.field) as? SemaType.Array
        is CoreDerefLValue -> (receiver.expr.type as? SemaType.Mut)?.elem as? SemaType.Array
        else -> null
    }?.elem ?: error("CoreToLow: 下标接收者缺少数组类型（${receiver::class.simpleName}）")

internal fun CoreToLow.FunctionLowering.lowerExit(stmt: CoreExitStmt) {
    val target = stmt.target
    val isFunExit = target is CoreFrame.Function && coreFun != null && target.frameId == coreFun.frameId
    val isLambdaExit = target is CoreFrame.Lambda && lambdaCtx != null && target.frameId == lambdaCtx.expr.frameId
    if (!isFunExit && !isLambdaExit) {
        return lowerNonLocalExit(stmt, target)
    }
    val value = stmt.value
    val resultType = currentRet as? LowType.Result
    if (resultType != null) {
        val lv = if (value == null || ctx.isVoidType(value.type)) null else lowerExpr(value)
        // `return g()` 且 g 也返回同类型 Result 时，直接返回已有 Result；
        // 此时 inout 写回按 Result 实际 tag 决定（err 回滚），不是按语句效果。
        // (lv != null 蕴含 value != null,显式判空只为智能转换生效。)
        if (stmt.effect == ExitEffect.Success && lv != null && value != null && ctx.lowTypeOf(value.type) == resultType) {
            val orTy = value.type as? SemaType.Or
            if (!lv.owned && orTy != null) retainResult(lv.value, resultType, orTy)
            // 无 inout 参数时写回是空操作：保持直接返回（无 tag 拆装的透传形态）。
            if (inoutParams.isEmpty()) {
                releaseAllOwned()
                builder.terminate(LowReturn(lv.value))
                return
            }
            val addr = addressOf(lv.value, resultType)
            val tag = tagOf(addr)
            val cond = builder.temp(LowI1)
            builder.emit(LowCmp(cond, LowCmpPred.Eq, tag, ctx.oneI32))
            val okBB = builder.newLabel("exit.res.ok")
            val errBB = builder.newLabel("exit.res.err")
            builder.terminate(LowCondBr(cond, okBB, emptyList(), errBB, emptyList()))
            builder.position(okBB)
            commitInout(success = true)
            releaseAllOwned()
            builder.terminate(LowReturn(lv.value))
            builder.position(errBB)
            commitInout(success = false)
            releaseAllOwned()
            builder.terminate(LowReturn(lv.value))
            return
        }
        val ok = stmt.effect == ExitEffect.Success
        val payloadSema = if (value != null && !ctx.isVoidType(value.type)) value.type else null
        // 顺序：先接管（buildResult 对 borrow 载荷 retain）再释放本地帧，否则载荷 rc 归零。
        commitInout(ok)
        val result = buildResult(resultType, ok, lv, payloadSema)
        releaseAllOwned()
        builder.terminate(LowReturn(result))
        return
    }
    if (stmt.effect != ExitEffect.Success) {
        error("CoreToLow: 非 Result 函数不能 fail")
    }
    if (value == null || ctx.isVoidType(value.type)) {
        commitInout(success = true)
        releaseAllOwned()
        builder.terminate(LowReturn(null))
    } else {
        val lv = lowerExpr(value)
        // 返回 borrow 的对象值时拷贝一份；owned（move / 构造 / 调用）直接转移。
        if (!lv.owned && isObj(value.type)) retain(lv.value, ctx.lowTypeOf(value.type))
        commitInout(success = true)
        releaseAllOwned()
        builder.terminate(LowReturn(lv.value))
    }
}
