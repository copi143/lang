package lumos.core.lowering

/**
 * 表达式下降（FunctionLowering 扩展）：字面量 / 名字 / 算术比较 / 字段与下标 /
 * 调用分派（内建、变体构造、UFCS、直调、闭包间接调用）/ 类型转换 / struct 相等。
 * 变体构造与 tag/载荷读写在 LowerVariant.kt，表 enum 列访问在 LowerTable.kt，
 * 所有权工具见 LowerOwnership.kt，内建见 LowerBuiltin.kt。
 */

import lumos.ast.*
import lumos.ast.core.*
import lumos.ast.low.*
import lumos.standard.ast.BoolLit
import lumos.standard.ast.TriboolLit
import lumos.shared.num.IeeeFormat
import lumos.standard.ast.IntLit

internal fun CoreToLow.FunctionLowering.lowerExpr(expr: CoreExpr): LV {
    // L3 region 逃逸物化:表达式若在逃逸位(返回/参数/存储/闭包捕获/失败),
    // 先按常规降下,再用 rt_region_materialize 把 region 对象拷贝到堆,
    // 返回 rc=1 的堆副本,生存期独立于 region 帧。
    if (ctx.regionMaterializePositions.contains(expr)) {
        val lv = lowerExprMaterializeInner(expr)
        val mat = builder.temp(LowType.Ptr(null))
        callRt(mat, "rt_region_materialize", listOf(lv.value))
        return LV(mat, true)
    }
    return lowerExprMaterializeInner(expr)
}

private fun CoreToLow.FunctionLowering.lowerExprMaterializeInner(expr: CoreExpr): LV = when (expr) {
    // ≤64 位:Long 位模式(负值补码/≥2^63 正值经包装，发射零扩展即正确模式);
    // 更宽:LowConstWide(发射层按小端 limb 拼装)。
    is CoreIntLit -> LV(
        if (expr.value.bitLength() <= 64) LowConstInt(expr.value.toLong(), ctx.requireInt(expr.type))
        else LowConstWide(expr.value, ctx.requireInt(expr.type)),
        false,
    )
    is CoreFloatLit -> {
        val type = ctx.requireFloat(expr.type)
        LV(LowConstFloat(expr.value.materialize(IeeeFormat.fromWidth(type.width)), type), false)
    }
    is CoreBoolLit -> if (expr.type == SemaType.Tribool) {
        LV(LowConstInt(if (expr.value) 1L else 0L, LowI32), false)
    } else {
        LV(LowConstInt(if (expr.value) 1L else 0L, LowI1), false)
    }
    is CoreTriboolLit -> LV(LowConstInt(expr.value.code.toLong(), LowI32), false)
    is CoreCharLit -> LV(LowConstInt(expr.value.toLong(), ctx.requireInt(expr.type)), false)

    is CoreZeroExpr -> LV(zeroValue(ctx.lowTypeOf(expr.type)), false)

    is CoreNameExpr -> lowerName(expr)

    // &f 运行期位:函数符号指针(声明处已按 externName 命名,llvmFns 解析;
    // type 是 rt 兜底的签名,ffi 函数必在 llvmFns,占位即可)。
    is CoreFnAddrExpr -> LV(LowFuncRef(expr.fnName, LowType.Func(emptyList(), null)), false)

    is CoreUnaryMinus -> {
        val inner = lowerExpr(expr.inner)
        val type = ctx.lowTypeOf(expr.type)
        val result = builder.temp(type)
        if (type is LowType.Float) {
            builder.emit(LowFNeg(result, inner.value))
        } else {
            builder.emit(LowBin(result, LowBinOp.Sub, zeroValue(type), inner.value))
        }
        LV(result, false)
    }

    is CoreBinaryExpr -> lowerBinary(expr)
    is CoreBlockExpr -> lowerBlockValue(expr)
    is CoreFieldExpr -> lowerField(expr)
    is CoreDerefExpr -> lowerDeref(expr)
    is CoreMutNewExpr -> lowerMutNew(expr)
    is CoreMapLit -> lowerMapLit(expr)
    is CoreIndexExpr -> lowerIndex(expr)
    is CoreCallExpr -> lowerCall(expr)
    is CoreNewExpr -> lowerNew(expr)
    is CoreArrayLit -> lowerArrayLit(expr)
    is CoreLambdaExpr -> lowerLambdaCreate(expr)
    is CoreStringLit -> lowerStringLit(expr)
    is CoreTrapExpr -> lowerTrap(expr)
    is CoreCastExpr -> lowerCast(expr)
    is CoreTagExpr -> lowerTag(expr)
    is CorePayloadExpr -> lowerPayload(expr)
    is CoreResultExpr -> lowerResult(expr)

    else -> error("CoreToLow: 暂不支持表达式 ${expr::class.simpleName}")
}

/** 运行时对象的构造：`CoreNewExpr`（struct / ffi struct）。字段语义直接取字段表达式类型。 */
internal fun CoreToLow.FunctionLowering.lowerNew(expr: CoreNewExpr): LV {
    if (expr.type is SemaType.FfiStruct) return lowerFfiNew(expr)
    val decl = ctx.structDecls.getValue(expr.typeName)
    val fieldSema = expr.fields.associate { (name, e) -> name to e.type }
    // 求值全部字段；obj 字段按值语义接管（owned 转移 / borrow retain）。
    val values = LinkedHashMap<String, LowValue>()
    val ownedFields = HashMap<String, Boolean>()
    for ((name, e) in expr.fields) {
        val v = lowerExpr(e)
        values[name] = v.value
        ownedFields[name] = v.owned && isObj(fieldSema.getValue(name))
        // 不在此 retain：对象字段经 set_slot_obj 内部 retain 完成接管。
    }
    val id = ctx.structIds.getValue(expr.typeName)
    val slots = ctx.structFieldSlots.getValue(expr.typeName)
    val payloadSize = ctx.structPayloadSizes.getValue(expr.typeName)
    val hasObj = decl.fields.any { isObj(fieldSema[it.name] ?: SemaType.Unit) }
    val obj: LowValue = if (!hasObj) {
        val t = builder.temp(objPtr)
        callRt(
            t, "rt_new_record",
            listOf(
                LowConstInt(id.toLong(), LowI32),
                LowConstInt(payloadSize.toLong(), LowI32),
            ),
        )
    } else {
        // MIXED：掩码按 8 字节单元标记对象槽（clone/深比较按单元遍历）。
        val mask = mixedMask(expr.typeName, fieldSema)
        val t = builder.temp(objPtr)
        callRt(
            t, "rt_new_mixed",
            listOf(
                LowConstInt(id.toLong(), LowI32),
                LowConstInt(((payloadSize - 8) / 8).toLong(), LowI32),
                LowConstInt(mask.toLong(), LowI32),
            ),
        )
    }
    decl.fields.forEachIndexed { i, f ->
        var v = values[f.name] ?: zeroValue(LowI32)
        val fs = fieldSema[f.name] ?: SemaType.Unit
        val slot = slots[i]
        // bool 字段沿用 i32 槽约定。
        if (fs == SemaType.Bool) v = widenBoolToI32(v)
        if (isObj(fs)) {
            // set_slot_obj 内部 retain 新值即完成接管；
            // owned 临时（构造 / move）转移后归还多余的一份。
            callRt(null, "rt_set_slot_obj", listOf(obj, LowConstInt(slot.unit.toLong(), LowI32), v))
            if (ownedFields[f.name] == true) release(v, objPtr)
        } else {
            // 标量字段：按布局偏移取字段地址，类型化 store（真实宽度，无适配）。
            // bool 沿用 i32 槽约定(上文已加宽),pointee 为 i32。
            if (fs is SemaType.FfiStruct) {
                // 内联 ffi 字段:值是指针,逐字节复制进记录嵌入内存。
                val structTy = ctx.ffiStructTypes.getValue(fs.name)
                val dst = recordFieldAddrAs(obj, slot.offset, structTy)
                copyFfiBytes(structTy, v, dst)
                return@forEachIndexed
            }
            // 布局透明化:字段地址 = Obj 头 + 编译期 offset(替代 rt_field_slot)。
            val addr = objFieldSlot(obj, slot.offset)
            builder.emit(LowStore(addr, v, align = slot.align))
        }
    }
    return LV(obj, true)
}

/** MIXED 记录的对象槽掩码:按 8 字节单元标记对象槽（clone/深比较按单元遍历）。
 *  堆路径(rt_new_mixed 的实参)与栈上记录(payload 头)共用,两处写入的掩码不会分叉。 */
internal fun CoreToLow.FunctionLowering.mixedMask(typeName: String, fieldSema: Map<String, SemaType>): Int {
    val decl = ctx.structDecls.getValue(typeName)
    val slots = ctx.structFieldSlots.getValue(typeName)
    var mask = 0
    slots.forEachIndexed { i, s ->
        if (isObj(fieldSema[decl.fields[i].name] ?: SemaType.Unit)) mask = mask or (1 shl s.unit)
    }
    return mask
}

/** 数组字面量下降：先按书写顺序求值全部元素（标量 copy），后分配并逐槽写入——
 *  元素求值失败时数组尚未分配，失败路径零泄漏。 */
internal fun CoreToLow.FunctionLowering.lowerArrayLit(expr: CoreArrayLit): LV {
    val elem = (expr.type as? SemaType.Array)?.elem ?: SemaType.I32
    val elemTy = ctx.lowTypeOf(elem)
    val elemBytes = ctx.arrayElemBytes(elem).toLong()
    return if (ctx.isObjElem(elem)) lowerObjArrayLit(expr, elem) else {
        val values = expr.elements.map { lowerExpr(it).value }
        val arr = builder.temp(LowType.Ptr(elemTy))
        callRt(
            arr, "rt_new_array",
            listOf(LowConstInt(expr.elements.size.toLong(), LowI32), LowConstInt(elemBytes, LowI32)),
        )
        values.forEachIndexed { i, v ->
            val slot = builder.temp(LowType.Ptr(elemTy))
            callRt(
                slot, "rt_array_slot",
                listOf(arr, LowConstInt(i.toLong(), LowI32), LowConstInt(elemBytes, LowI32)),
            )
            builder.emit(LowStore(slot, v))
        }
        LV(arr, true)
    }
}

/** 对象元素数组:rt_new_obj_array 分配,元素经 rt_set_slot_obj 入槽(retain 进槽,
 *  owned 临时归还多余一份),读出即拥有独立引用。 */
internal fun CoreToLow.FunctionLowering.lowerObjArrayLit(expr: CoreArrayLit, elem: SemaType): LV {
    val elemTy = ctx.lowTypeOf(elem)
    val lowered = expr.elements.map { lowerExpr(it) }
    val arr = builder.temp(LowType.Ptr(elemTy))
    callRt(arr, "rt_new_obj_array", listOf(LowConstInt(expr.elements.size.toLong(), LowI32)))
    lowered.forEachIndexed { i, lv ->
        callRt(null, "rt_set_slot_obj", listOf(arr, LowConstInt(i.toLong(), LowI32), lv.value))
        if (lv.owned) release(lv.value, objPtr)
    }
    return LV(arr, true)
}

internal fun CoreToLow.FunctionLowering.lowerBlockValue(expr: CoreBlockExpr): LV {
    // 块值绑定（如短路右侧的 anf）只在求值路径执行，使用独立帧，
    // 避免把未初始化的登记留到外层帧尾释放。
    val depth = ownedScopes.size
    ownedScopes.addLast(mutableListOf())
    val stmts = expr.block.stmts
    var result: LV = LV(LowUnitValue, false)
    for ((i, stmt) in stmts.withIndex()) {
        if (builder.terminated()) {
            result = LV(LowUnitValue, false)
            break
        }
        val isTailValue = i == stmts.lastIndex && stmt is CoreExprStmt && stmt.expr.type != SemaType.Unit
        if (isTailValue) {
            // 只有最后一条非 Unit 表达式语句是块值。块尾帧即将释放局部绑定，
            // borrow 的尾值必须先接管一份引用才能存活出块（owned 转移给外层）。
            val tail = lowerExpr(stmt.expr)
            result = LV(takeOwnership(tail, stmt.expr.type), true)
        } else if (stmt is CoreExprStmt) {
            dropOwnedTemp(lowerExpr(stmt.expr), stmt.expr.type)
        } else {
            lowerStmt(stmt)
        }
    }
    if (!builder.terminated()) {
        releaseFrame()
    } else {
        // 块内语句已经终结(return/fail/静态死路):块值永不出现,消费方(绑定的
        // 槽与写回……)对结果的余下使用全部不可达——进入发散吞没态。
        builder.enterDead()
    }
    while (ownedScopes.size > depth) ownedScopes.removeLast()
    return result
}

internal fun CoreToLow.FunctionLowering.lowerField(expr: CoreFieldExpr): LV {
    val recvTy = expr.receiver.type
    if (recvTy is SemaType.Variant && recvTy.name in ctx.enumTables) {
        return lowerTableColumn(expr, recvTy.name)
    }
    if (recvTy is SemaType.Variant && expr.field == "name") {
        // variant 的 .name:变体名静态后备(与表 enum 的 name 列同通道)。
        return lowerVariantName(expr, recvTy.name)
    }
    if (recvTy is SemaType.FfiStruct) {
        // ffi struct 字段:GEP 寻址;嵌套 ffi struct 返回内联地址(借用)。
        // 接收者是解引用(*ffi)时直接在指针上寻址,不物化聚合。
        val structTy = ctx.ffiStructTypes.getValue(recvTy.name)
        val base = if (expr.receiver is CoreDerefExpr) {
            val raw = lowerExpr(expr.receiver.receiver).value
            val typed = builder.temp(LowType.Ptr(structTy))
            builder.emit(LowCast(typed, raw, LowType.Ptr(structTy), LowCastKind.BitCast))
            typed
        } else {
            lowerExpr(expr.receiver).value
        }
        val index = ctx.ffiStructDecls.getValue(recvTy.name).fields.indexOfFirst { it.name == expr.field }
        return lowerFfiField(structTy, base, index, expr.type)
    }
    val structName = (recvTy as? SemaType.Struct)?.name ?: error("CoreToLow: 字段接收者不是 struct")
    val recv = lowerExpr(expr.receiver)
    val slot = ctx.fieldSlot(structName, expr.field)
    val out = if (expr.type is SemaType.FfiStruct) {
        // 内联 ffi 字段:返回嵌入地址(借用,重解释为该 ffi struct 指针),字节复制发生在绑定/赋值处。
        val structTy = ctx.ffiStructTypes.getValue(expr.type.name)
        val raw = recordFieldAddr(recv.value, slot.offset)
        val typed = builder.temp(LowType.Ptr(structTy))
        builder.emit(LowCast(typed, raw, LowType.Ptr(structTy), LowCastKind.BitCast))
        LV(typed, false)
    } else if (isObj(expr.type)) {
        // obj 字段读取是借用；无头/堆 MIXED 槽均内联 load。
        LV(slotObjRead(recv.value, slot.unit), false)
    } else {
        // 标量字段：按布局偏移取字段地址，类型化 load（真实宽度，无适配）。
        // bool 沿用 i32 槽约定：pointee 为 i32，读出截到 i1。
        // 布局透明化:按对象是否有头选择字段地址。
        val fieldTy = if (expr.type == SemaType.Bool) LowI32 else ctx.lowTypeOf(expr.type)
        val raw = builder.temp(fieldTy)
        val addr = fieldAddr(recv.value, structName, slot)
        builder.emit(LowLoad(raw, addr, fieldTy, align = slot.align))
        when {
            // bool 字段按 i32 槽存储,读出截到 i1。
            expr.type == SemaType.Bool -> LV(truncI32ToBool(raw), false)
            else -> LV(raw, false)
        }
    }
    borrowReceiver(recv, expr.receiver.type)
    return out
}

/** 键盒 kind 编码:与 resources/runtime/rt.c 的 rt_map_box_i 协议一一对应。 */
private const val BOX_KIND_BOOL = 0L
private const val BOX_KIND_CHAR = 1L
private const val BOX_KIND_INT = 2L
private const val BOX_KIND_UINT = 3L

/** 键盒化:标量按 kind/width 进盒(i64 位型传递);string 装引用。浮点键已在 Check 拒绝。 */
internal fun CoreToLow.FunctionLowering.boxKey(lv: LV, keySema: SemaType): LV {
    val owned = lv.owned
    val box: LV = when (keySema) {
        is SemaType.Bits -> {
            val kind = if (keySema.arith == NumArith.Unsigned) BOX_KIND_UINT else BOX_KIND_INT
            val w64 = when {
                keySema.width == 64 -> lv.value
                keySema.arith == NumArith.Unsigned -> {
                    val z = builder.temp(LowI64)
                    builder.emit(LowCast(z, lv.value, LowI64, LowCastKind.ZExt))
                    z
                }

                else -> {
                    val sx = builder.temp(LowI64)
                    builder.emit(LowCast(sx, lv.value, LowI64, LowCastKind.SExt))
                    sx
                }
            }
            val t = builder.temp(objPtr)
            callRt(t, "rt_map_box_i", listOf(LowConstInt(kind, LowI32), LowConstInt(keySema.width.toLong(), LowI32), w64))
            LV(t, true)
        }

        SemaType.Bool, SemaType.Tribool -> {
            val b64 = builder.temp(LowI64)
            builder.emit(LowCast(b64, lv.value, LowI64, LowCastKind.ZExt))
            val t = builder.temp(objPtr)
            callRt(t, "rt_map_box_i", listOf(LowConstInt(BOX_KIND_BOOL, LowI32), LowConstInt(8L, LowI32), b64))
            LV(t, true)
        }

        SemaType.Char -> {
            val c64 = builder.temp(LowI64)
            builder.emit(LowCast(c64, lv.value, LowI64, LowCastKind.ZExt))
            val t = builder.temp(objPtr)
            callRt(t, "rt_map_box_i", listOf(LowConstInt(BOX_KIND_CHAR, LowI32), LowConstInt(32L, LowI32), c64))
            LV(t, true)
        }

        SemaType.Str -> {
            val t = builder.temp(objPtr)
            callRt(t, "rt_map_box_str", listOf(lv.value))
            LV(t, true)
        }

        else -> error("CoreToLow: 该键型应已在 Check 拒绝")
    }
    // 标量键:值经 i64 参数拷入盒(无引用);string 键:盒持引用——源引用转交(释放)。
    when (keySema) {
        SemaType.Str -> if (owned) release(lv.value, objPtr)
        is SemaType.Bits, SemaType.Bool, SemaType.Tribool, SemaType.Char -> Unit
    }
    return box
}

/** Map 值字节宽(从低层表示推导:Bool=1/Char=4/Bits=width/8/对象=8)。 */
internal fun CoreToLow.FunctionLowering.mapValueBytes(t: SemaType): Int = when (val lt = ctx.lowTypeOf(t)) {
    is LowType.Int -> maxOf(1, lt.width / 8)
    is LowType.Float -> lt.width / 8
    else -> 8
}

/** Map 字面量:rt_map_new + 逐条 slot(值经 16 字节临时槽;增长返回新表即时写回)。 */
internal fun CoreToLow.FunctionLowering.lowerMapLit(expr: CoreMapLit): LV {
    val mapTy = expr.type as? SemaType.Map ?: error("CoreToLow: Map 字面量缺 Map 类型")
    val valueIsObj = ctx.isObjSema(mapTy.value)
    val valueBytes = mapValueBytes(mapTy.value)
    var cur = builder.temp(objPtr)
    callRt(cur, "rt_map_new", listOf(LowConstInt(if (valueIsObj) 1L else 0L, LowI32), LowConstInt(valueBytes.toLong(), LowI32)))
    for ((k, v) in expr.entries) {
        val keyObj = boxKey(lowerExpr(k), mapTy.key)
        val vLV = lowerExpr(v)
        // 值槽按值型的低层表示分配(标量=标量宽;对象=指针槽);C 侧条目 16 字节,
        // 只读/写前 value_bytes 字节(多余字节垃圾但 eq/get 按 value_bytes 取)。
        val cell = builder.alloca(ctx.lowTypeOf(mapTy.value), "map.v")
        builder.emit(LowStore(cell, vLV.value))
        val next = builder.temp(objPtr)
        callRt(next, "rt_map_slot", listOf(cur, keyObj.value, cell))
        cur = next
        if (keyObj.owned) release(keyObj.value, objPtr)
        if (vLV.owned && valueIsObj) release(vLV.value, ctx.lowTypeOf(mapTy.value))
    }
    return LV(cur, true)
}

/** 下标读取：数组走 rt_array_slot（边界检查）+ 类型化 load，string 走 rt_str_at（标量序）。 */
internal fun CoreToLow.FunctionLowering.lowerIndex(expr: CoreIndexExpr): LV {
    val recvTy = expr.receiver.type
    // 括号律选一:指针域与身份域句柄。
    when (recvTy) {
        is SemaType.Ptr -> {
            val recv = lowerExpr(expr.receiver)
            if (recvTy.elem is SemaType.Array) {
                // &[T, N] 数组视图:rt_ptr_slot 定址(内含越界 trap),标量单元素读。
                // 动态界视图的界取胖值分量(运行期),静态界编译期常量。
                val arr = recvTy.elem as SemaType.Array
                val bytes = ctx.arrayElemBytes(arr.elem)
                val idx = lowerExpr(expr.index).value
                val (addr, len) = if (arr.dynBound != null) {
                    dynViewParts(recv.value)
                } else {
                    recv.value to LowConstInt(
                        (arr.size ?: error("CoreToLow: 数组视图必须是定长或动态界")).toLong(), LowI32
                    )
                }
                val slot = builder.temp(LowType.Ptr(null))
                callRt(slot, "rt_ptr_slot", listOf(addr, idx, len, LowConstInt(bytes.toLong(), LowI32)))
                val elemTy = ctx.lowTypeOf(arr.elem)
                val t = builder.temp(elemTy)
                builder.emit(LowLoad(t, slot, elemTy, volatile = recvTy.volatile))
                borrowReceiver(recv, recvTy)
                return LV(t, false)
            }
            // 单元素 &T / Volatile[T]:p[0] ≡ p[](Check 已限定常量 0)。
            val elemTy = ctx.lowTypeOf(recvTy.elem)
            val t = builder.temp(elemTy)
            builder.emit(LowLoad(t, recv.value, elemTy, volatile = recvTy.volatile))
            borrowReceiver(recv, recvTy)
            return LV(t, false)
        }

        is SemaType.Mut -> if (recvTy.elem is SemaType.Array) {
            // 盒内数组按位:读出盒槽的数组对象(借用),走数组元素读。
            val arr = recvTy.elem as SemaType.Array
            val recv = lowerExpr(expr.receiver)
            val idx = lowerExpr(expr.index).value
            val elemTy = ctx.lowTypeOf(arr.elem)
            // 已证明在界(for-in 结构性标记 / 定长常量下标)时跳过检查直接定址。
            val proven = expr.boundsProven || constIndexProven(arr, expr.index)
            val arrObj = slotObjRead(recv.value, 0)
            if (ctx.isObjElem(arr.elem)) {
                val loaded = builder.temp(objPtr)
                if (proven) {
                    callRt(loaded, "rt_slot_obj", listOf(arrObj, idx))
                } else {
                    // 对象数组动态下标:rt_obj_array_get 带越界检查(P0 安全基线)。
                    callRt(loaded, "rt_obj_array_get", listOf(arrObj, idx))
                }
                callRt(null, "rt_retain", listOf(loaded))
                borrowReceiver(recv, recvTy)
                return LV(loaded, true)
            }
            val bytes = ctx.arrayElemBytes(arr.elem)
            val slot = if (proven) {
                arraySlotUnchecked(arrObj, idx, bytes)
            } else {
                builder.temp(LowType.Ptr(null)).also { s ->
                    callRt(s, "rt_array_slot", listOf(arrObj, idx, LowConstInt(bytes.toLong(), LowI32)))
                }
            }
            val t = builder.temp(elemTy)
            builder.emit(LowLoad(t, slot, elemTy))
            borrowReceiver(recv, recvTy)
            return LV(t, false)
        }

        else -> {}
    }
    if (recvTy is SemaType.Map) {
        // Map 读下标:rt_map_get 写 out 槽,Result 菱形构造 Or(parse 同款模式)。
        val map = lowerExpr(expr.receiver)
        val keyLV = lowerExpr(expr.index)
        val keyObj = boxKey(keyLV, recvTy.key)
        val resultType = ctx.lowTypeOf(expr.type) as LowType.Result
        val okTy = ctx.lowTypeOf(recvTy.value)
        val okBytes = mapValueBytes(recvTy.value)
        val okIsObj = if (ctx.isObjSema(recvTy.value)) 1 else 0
        val outSlot = builder.alloca(okTy, "map.out")
        val slot = builder.alloca(resultType, "map.result")
        val okRaw = builder.temp(LowI32)
        callRt(okRaw, "rt_map_get", listOf(map.value, keyObj.value, outSlot, LowConstInt(okBytes.toLong(), LowI32), LowConstInt(okIsObj.toLong(), LowI32)))
        release(keyObj.value, objPtr)
        borrowReceiver(map, recvTy)
        val ok = builder.temp(LowI1)
        builder.emit(LowCmp(ok, LowCmpPred.Ne, okRaw, LowConstInt(0, LowI32)))
        val result = buildResultDiamond(slot, resultType, ok, "map",
            ok = {
                val v = builder.temp(okTy)
                builder.emit(LowLoad(v, outSlot, okTy))
                LV(v, false) to recvTy.value
            },
            err = { LV(LowConstInt(0, LowI32), false) to SemaType.Variant(lumos.builtin.BuiltinErrors.MAP) },
        )
        return LV(result, true)
    }
    if (recvTy !is SemaType.Array && recvTy != SemaType.Str) {
        error("CoreToLow: 暂不支持该下标表达式")
    }
    // 链接期数组常量:裸 [N x T] 布局全局(无对象头),下标直达 GEP 元素——
    // 与托管数组的对象头寻址是两条通道(Check 限定此类常量只能按下标引用)。
    val linkedSym = (expr.receiver as? CoreNameExpr)?.symbol as? ConstSymbol
    if (recvTy is SemaType.Array && linkedSym?.linked == true) {
        val gname = ctx.constGlobalNames[linkedSym.name]
            ?: error("CoreToLow: 链接期常量 ${linkedSym.name} 没有实体化全局")
        val elemTy = ctx.lowTypeOf(recvTy.elem)
        val arrLow = LowType.Array(elemTy, recvTy.size!!)
        val index = lowerExpr(expr.index).value
        val slot = builder.temp(LowType.Ptr(elemTy))
        builder.emit(
            LowGep(
                slot, LowGlobalRef(gname, LowType.Ptr(arrLow)),
                listOf(LowConstInt(0L, LowI32), index), byteIndexed = true,
            ),
        )
        val t = builder.temp(elemTy)
        builder.emit(LowLoad(t, slot, elemTy))
        return LV(t, false)
    }
    val recv = lowerExpr(expr.receiver)
    val index = lowerExpr(expr.index).value
    if (recvTy is SemaType.Array) {
        val elem = recvTy.elem
        val elemTy = ctx.lowTypeOf(elem)
        // 已证明在界(for-in 结构性标记 / 定长常量下标)时跳过检查直接定址(P1)。
        val proven = expr.boundsProven || constIndexProven(recvTy, expr.index)
        // 对象元素:槽读出 Obj*,retain 一份作为独立引用(数组仍持有)。
        // 未证明的动态下标走 rt_obj_array_get(带越界检查,P0 安全基线)。
        if (ctx.isObjElem(elem)) {
            val loaded = builder.temp(LowType.Ptr(null))
            if (proven) {
                callRt(loaded, "rt_slot_obj", listOf(recv.value, index))
            } else {
                callRt(loaded, "rt_obj_array_get", listOf(recv.value, index))
            }
            callRt(null, "rt_retain", listOf(loaded))
            borrowReceiver(recv, recvTy)
            return LV(loaded, true)
        }
        val bytes = ctx.arrayElemBytes(elem)
        val slot = if (proven) {
            arraySlotUnchecked(recv.value, index, bytes)
        } else {
            builder.temp(LowType.Ptr(elemTy)).also { s ->
                callRt(s, "rt_array_slot", listOf(recv.value, index, LowConstInt(bytes.toLong(), LowI32)))
            }
        }
        val t = builder.temp(elemTy)
        builder.emit(LowLoad(t, slot, elemTy))
        borrowReceiver(recv, recvTy)
        return LV(t, false)
    }
    val t = builder.temp(LowI32)
    callRt(t, "rt_str_at", listOf(recv.value, index))
    borrowReceiver(recv, recvTy)
    return LV(t, false)
}

internal fun CoreToLow.FunctionLowering.lowerDeref(expr: CoreDerefExpr): LV {
    val recvTy = expr.receiver.type
    if (recvTy is SemaType.Mut) {
        // 身份盒读穿:单槽借用(标量按偏移取槽,obj 槽内联 load)。
        return boxSlotRead(lowerExpr(expr.receiver).value, recvTy.elem)
    }
    val ptrTy = recvTy as? SemaType.Ptr ?: error("CoreToLow: x[] 的接收者应已在 Check 限定为句柄")
    // Atomic 的括号律简写与 load(counter) 共用同一条 SeqCst 下降路径。
    if (ptrTy.atomic) return lowerAtomicLoad(expr.receiver)
    // 括号律取全体:&[T, N] 整数组读 = 边界拷贝构造 lumos 数组(标量视图)。
    if (ptrTy.elem is SemaType.Array) {
        val arr = ptrTy.elem as SemaType.Array
        val n = arr.size ?: error("CoreToLow: 数组视图必须是定长")
        val recv = lowerExpr(expr.receiver)
        val bytes = ctx.arrayElemBytes(arr.elem)
        if (ptrTy.volatile) {
            val result = lowerVolatileWholeRead(recv.value, arr, n, bytes)
            borrowReceiver(recv, ptrTy)
            return result
        }
        val t = builder.temp(objPtr)
        callRt(t, "rt_arr_from_mem", listOf(recv.value, LowConstInt(n.toLong(), LowI32), LowConstInt(bytes.toLong(), LowI32)))
        borrowReceiver(recv, recvTy)
        return LV(t, true)
    }
    val ptrElemTy = ptrTy.elem
    val elemTy = ctx.lowTypeOf(ptrElemTy)
    val recv = lowerExpr(expr.receiver)
    val ptr = recv.value
    val t = builder.temp(elemTy)
    builder.emit(LowLoad(t, ptr, elemTy, volatile = ptrTy.volatile))
    return LV(t, false)
}

/**
 * Volatile 整块读取：所有源访问按分块计划完成后，托管数组才作为值返回。
 * 分块先写普通托管快照，后续赋值/传参只接触该快照。
 */
private fun CoreToLow.FunctionLowering.lowerVolatileWholeRead(
    source: LowValue,
    array: SemaType.Array,
    size: Int,
    elemBytes: Int,
): LV {
    val arrayTy = ctx.lowTypeOf(array)
    val snapshot = builder.temp(arrayTy)
    callRt(
        snapshot, "rt_new_array",
        listOf(LowConstInt(size.toLong(), LowI32), LowConstInt(elemBytes.toLong(), LowI32)),
    )
    var offset = 0
    for (chunkBytes in ctx.volatileChunkPlan(size * elemBytes)) {
        val chunkTy = LowType.Int(chunkBytes * 8)
        val sourceAddr = rawByteOffset(source, offset)
        val chunk = builder.temp(chunkTy)
        builder.emit(LowLoad(chunk, sourceAddr, chunkTy, align = 1, volatile = true))
        // 普通写入只作用于新分配的托管快照，不与源端 volatile 内存混用。
        builder.emit(LowStore(objFieldSlot(snapshot, offset), chunk, align = 1))
        offset += chunkBytes
    }
    return LV(snapshot, true)
}

/** mut(v):新分配单槽身份盒并装值。obj 元素走 MIXED(释放/共享随头部掩码),
 *  标量元素走 record(按元素尺寸对齐的 payload,偏移 0 定址)。 */
internal fun CoreToLow.FunctionLowering.lowerMutNew(expr: CoreMutNewExpr): LV {
    val elem = (expr.type as? SemaType.Mut)?.elem ?: SemaType.Error
    val v = lowerExpr(expr.value)
    if (ctx.isObjSema(elem)) {
        val box = builder.temp(objPtr)
        callRt(
            box, "rt_new_mixed",
            listOf(LowConstInt(MUT_BOX_TYPE_ID.toLong(), LowI32), LowConstInt(1L, LowI32), LowConstInt(1L, LowI32)),
        )
        callRt(null, "rt_set_slot_obj", listOf(box, ctx.zeroI32, v.value))
        // set_slot_obj 内部 retain 即接管;owned 临时(构造/move)归还多余一份。
        if (v.owned) release(v.value, ctx.lowTypeOf(elem))
        return LV(box, true)
    }
    var value = v.value
    if (elem == SemaType.Bool) value = widenBoolToI32(value)
    val bytes = ((ctx.arrayElemBytes(elem) + 7) / 8) * 8
    val box = builder.temp(objPtr)
    callRt(box, "rt_new_record", listOf(LowConstInt(MUT_BOX_TYPE_ID.toLong(), LowI32), LowConstInt(bytes.toLong(), LowI32)))
    // 盒单槽(BLOB record payload+0)内联定址。
    val addr = objFieldSlot(box, 0)
    builder.emit(LowStore(addr, value))
    return LV(box, true)
}

/** 身份盒的保留 type_id:语义层拒绝 ==/深比较,rt 侧无消费者,仅作辨识。 */
internal const val MUT_BOX_TYPE_ID: Int = 6

/** mut[T] 盒单槽读:槽 0。obj 元素是借用(不拥有)。 */
internal fun CoreToLow.FunctionLowering.boxSlotRead(box: LowValue, elem: SemaType): LV {
    if (ctx.isObjSema(elem)) {
        return LV(slotObjRead(box, 0), false)
    }
    val fieldTy = if (elem == SemaType.Bool) LowI32 else ctx.lowTypeOf(elem)
    // 盒单槽(BLOB record payload+0)内联定址。
    val addr = objFieldSlot(box, 0)
    val raw = builder.temp(fieldTy)
    builder.emit(LowLoad(raw, addr, fieldTy))
    return if (elem == SemaType.Bool) LV(truncI32ToBool(raw), false) else LV(raw, false)
}

internal fun CoreToLow.FunctionLowering.lowerName(expr: CoreNameExpr): LV {
    val symbol: Symbol? = expr.symbol
    if (symbol is FunSymbol) {
        // 值上下文的具名函数：经适配器闭包统一到 (env, params...) ABI。
        val adapter = adapterFor(expr.name)
        val t = builder.temp(LowType.Ptr(null))
        builder.emit(LowClosureCreate(t, adapter, emptyList(), null))
        return LV(t, true)
    }
    if (symbol is BuiltinSymbol) {
        error("CoreToLow: 内建函数 ${expr.name} 只能出现在调用位置")
    }
    if (symbol is VariantSymbol) {
        // flat variant（含表 enum 行）的值就是行号 tag；boxed 是 rt record 对象。
        if (symbol.variantTypeName in ctx.flatVariants) {
            return LV(LowConstInt(symbol.tag.toLong(), LowI32), false)
        }
        return LV(boxedVariant(symbol.variantTypeName, symbol.tag, payload = null), true)
    }
    if (symbol is ConstSymbol && symbol.linked) {
        // 链接期常量:引用点生成全局 load(CoreEval 不折叠此类引用)。
        val gname = ctx.constGlobalNames[symbol.name]
            ?: error("CoreToLow: 链接期常量 ${expr.name} 没有实体化全局")
        val ty = ctx.lowTypeOf(symbol.type)
        val t = builder.temp(ty)
        builder.emit(LowLoad(t, LowGlobalRef(gname, LowType.Ptr(ty)), ty))
        return LV(t, false)
    }
    if (symbol is ConstSymbol) {
        // def 常量：整型字面量直接折叠;bool 字面量(内建 true/false,以及值恰为
        // bool 字面量的常量)按 i1 常量折叠。
        val v = symbol.value
        if (v is IntLit) {
            val t = ctx.lowTypeOf(symbol.type) as? LowType.Int ?: LowI32
            return LV(
                if (v.value.bitLength() <= 64) LowConstInt(v.value.toLong(), t)
                else LowConstWide(v.value, t),
                false,
            )
        }
        if (v is BoolLit) {
            return if (symbol.type == SemaType.Tribool) {
                LV(LowConstInt(if (v.value) 1L else 0L, LowI32), false)
            } else {
                LV(LowConstInt(if (v.value) 1L else 0L, LowI1), false)
            }
        }
        if (v is TriboolLit) {
            return LV(LowConstInt(v.value.code.toLong(), LowI32), false)
        }
        error("CoreToLow: def 常量 ${expr.name} 的值暂只支持整型/bool/tribool 字面量")
    }
    // 非值名字(mark/函数名等)没有绑定身份(slotId 为 null)——与旧名字键
    // 实现的"查不到槽"同路:void 类型走 Unit 值,其余才是未知绑定违宪。
    val slot = expr.slotId?.let { slots[it] }
    if (slot == null) {
        // void 绑定不建槽；引用它的表达式类型也是 Unit（CoreCheck 已保证自洽）。
        if (ctx.isVoidType(expr.type)) return LV(LowUnitValue, false)
        error("CoreToLow: 未知绑定 ${expr.name}")
    }
    // 栈化绑定(P1a,Stackify 标记):槽即对象本体(无头布局的 alloca),
    // 直接返回槽地址——不 load;owned=false,所有 rc 路径天然 no-op。
    // 唯一逃逸位(F1b,escapeBox 标记):装箱成 rt 对象(字段拷贝;Val 不可变
    // 保证栈原值与副本不分叉),消费方按 Obj 接管。
    if (expr.slotId != null && expr.slotId in stackSlots) {
        val slot = slots.getValue(expr.bindingSlot())
        if (expr.escapeBox) return LV(boxStackSlot(slot, expr.type), true)
        return LV(markHeaderless(slot), false)
    }
    val type = ctx.lowTypeOf(expr.type)
    // pin 块内（Check 把 pinned 绑定的引用类型改写为 [T]），名字即绑定槽地址，不加载。
    // 判据按声明类型：真正的指针绑定（声明即 &T 或 *T）必须 load 出指针值，
    // 否则指针的复制/传参/比较都会拿到槽地址而非指针值；
    // 只有"声明不是指针、引用类型却是指针"的改写形态才返回槽地址。
    val declared = symbol?.type
    val declaredIsPtr = declared is SemaType.Addr || declared is SemaType.Ptr
    if (symbol != null && !declaredIsPtr && (expr.type is SemaType.Addr || expr.type is SemaType.Ptr)) {
        return LV(slot, false)
    }
    val result = builder.temp(type)
    builder.emit(LowLoad(result, slot, type))
    if (expr.slotId != null && expr.slotId in headerlessBindings) {
        markHeaderless(result)
        // 无头绑定(raw 参数及其 Val 别名)是借来的裸 payload 指针:绑定时未接管、未 retain,
        // 不能以 owned 身份流出——否则调用点把它当自有引用,调用后 rt_release 的是调用方的
        // 栈槽(`val d = c; b(d)` 此前把调用方的字段当引用计数减一)。末次使用仍清空源槽。
        if (expr.move) {
            builder.emit(LowStore(slot, LowConstNull(type)))
            movedSlots[slot] = builder.currentLabel()
        }
        return LV(result, false)
    }
    if (expr.move) {
        // 末次使用：源槽清空，引用随之转移。
        builder.emit(LowStore(slot, LowConstNull(type)))
        // 登记"本块内该名字的槽恒 null"——releaseBinding 同块即跳过
        // (块内位置即支配;跨块不跳,汇合路径可能留着值)。
        movedSlots[slot] = builder.currentLabel()
        return LV(result, true)
    }
    return LV(result, false)
}

internal fun CoreToLow.FunctionLowering.lowerBinary(expr: CoreBinaryExpr): LV = when (expr.op) {
    BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div, BinOp.Mod,
    BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor, BinOp.Shl, BinOp.Shr,
    BinOp.Rol, BinOp.Ror,
        -> lowerArithBitShift(expr)

    BinOp.Eq, BinOp.Ne -> lowerEquality(expr)
    BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> lowerRelational(expr)
    BinOp.BoolAnd, BinOp.BoolOr -> lowerShortCircuit(expr)
    BinOp.Select -> error("CoreToLow: ~> 选择/聚合运算符应已在 Desugar 下降为逐车道表达式或 gather 内建调用")
}

/**
 * 数值低层表示间的 cast 指令选择(唯一真源):Int↔Int 按宽度扩/截,
 * Int↔Float 按源/目标符号性选 S/U,Float↔Float 按宽度扩/舍。
 * 同型(含同宽整数——LowType 不带符号)不在此分派,调用方须先判 fromTy == toTy;
 * 同宽异符号整数的位模式直译见 [plainCastKind](as? 通道)。
 */
internal fun numericCastKind(fromSema: SemaType, toSema: SemaType, fromTy: LowType, toTy: LowType): LowCastKind? = when {
    fromTy is LowType.Int && toTy is LowType.Int ->
        if (fromTy.width < toTy.width) LowCastKind.ext(fromSema.signedness) else LowCastKind.Trunc

    fromTy is LowType.Int && toTy is LowType.Float ->
        if (fromSema.isUnsignedInt) LowCastKind.UIToFP else LowCastKind.SIToFP

    fromTy is LowType.Float && toTy is LowType.Int ->
        if (toSema.isUnsignedInt) LowCastKind.FPToUI else LowCastKind.FPToSI

    fromTy is LowType.Float && toTy is LowType.Float ->
        if (fromTy.width < toTy.width) LowCastKind.FpExt else LowCastKind.FpTrunc

    else -> null
}

/** 数值操作数按比较提升类型对齐（共享的 promoteCompare 决定目标；u8 无符号 zext）。 */
internal fun CoreToLow.FunctionLowering.convertNumeric(
    v: LowValue,
    from: SemaType,
    to: SemaType,
): LowValue {
    if (from == to) return v
    val toTy = ctx.lowTypeOf(to)
    val fromTy = ctx.lowTypeOf(from)
    if (fromTy == toTy) return v
    val kind = numericCastKind(from, to, fromTy, toTy)
        ?: error("CoreToLow: 不支持的比较提升 $from -> $to")
    val result = builder.temp(toTy)
    builder.emit(LowCast(result, v, toTy, kind))
    return result
}

/** struct 内容相等：逐字段比较——obj 槽递归 rt_deep_eq（深比较矩阵见 docs/object-model.md），
 *  标量字段按布局类型化 load 后 icmp，按位与聚合。 */
internal fun CoreToLow.FunctionLowering.structEq(
    l: LowValue,
    r: LowValue,
    structName: String,
): LowValue {
    val decl = ctx.structDecls.getValue(structName)
    val slots = ctx.structFieldSlots.getValue(structName)
    var acc: LowValue? = null
    decl.fields.forEachIndexed { i, field ->
        val fSema = field.sema
        val isObjField = fSema != null && isObj(fSema)
        val slot = slots[i]
        val one: LowValue = if (isObjField) {
            val ls = slotObjRead(l, slot.unit)
            val rs = slotObjRead(r, slot.unit)
            val eq = builder.temp(LowI32)
            // 深比较:字段可能是 string(BLOB memcmp)/对象数组(逐槽递归)/
            // MIXED struct/variant(按掩码递归)/闭包(身份)——rt_deep_eq 统一分派。
            // 不能用 rt_array_eq:那是对 payload 的平铺 memcmp,含指针槽的类型
            // 会退化成指针比较,内容相等的不同对象被误判不等。
            callRt(eq, "rt_deep_eq", listOf(ls, rs))
            eq
        } else {
            // bool 字段按 i32 槽约定;布局透明化:两侧字段地址内联定址。
            val fieldTy = when {
                fSema == SemaType.Bool -> LowI32
                fSema != null -> ctx.lowTypeOf(fSema)
                else -> LowI32
            }
            val la = fieldAddr(l, structName, slot)
            val ls = builder.temp(fieldTy)
            builder.emit(LowLoad(ls, la, fieldTy, align = slot.align))
            val ra = fieldAddr(r, structName, slot)
            val rs = builder.temp(fieldTy)
            builder.emit(LowLoad(rs, ra, fieldTy, align = slot.align))
            val b = builder.temp(LowI1)
            builder.emit(LowCmp(b, LowCmpPred.Eq, ls, rs))
            val w = builder.temp(LowI32)
            builder.emit(LowCast(w, b, LowI32, LowCastKind.ZExt))
            w
        }
        acc = if (acc == null) one else {
            val and = builder.temp(LowI32)
            builder.emit(LowBin(and, LowBinOp.And, acc, one))
            and
        }
    }
    return acc ?: ctx.oneI32
}

/**
 * 算术/按位/移位。string 的 + 走拼接；移位量恒 i32,按左操作数宽度
 * Trunc/ZExt/SExt 对齐(LLVM 要求移位量与操作数同宽;越界移位量是底层
 * poison,与除零同为未防护项)。
 */
internal fun CoreToLow.FunctionLowering.lowerArithBitShift(expr: CoreBinaryExpr): LV {
    if (expr.type == SemaType.Str) {
        // 字符串拼接（仅 +）。
        if (expr.op != BinOp.Add) error("CoreToLow: string 只支持 + 拼接")
        val a = lowerExpr(expr.left)
        val b = lowerExpr(expr.right)
        val t = builder.temp(objPtr)
        callRt(t, "rt_str_cat", listOf(a.value, b.value))
        if (a.owned) release(a.value, objPtr)
        if (b.owned) release(b.value, objPtr)
        return LV(t, true)
    }
    val type = ctx.lowTypeOf(expr.type)
    if (expr.op == BinOp.Shl || expr.op == BinOp.Shr) {
        val raw = lowerExpr(expr.right).value
        val width = (type as LowType.Int).width
        val amount = when {
            width == 32 -> raw
            width < 32 -> builder.temp(type).also {
                builder.emit(LowCast(it, raw, type, LowCastKind.Trunc))
            }

            expr.type.isUnsignedInt -> builder.temp(type).also {
                builder.emit(LowCast(it, raw, type, LowCastKind.ZExt))
            }

            else -> builder.temp(type).also {
                builder.emit(LowCast(it, raw, type, LowCastKind.SExt))
            }
        }
        val op = when {
            expr.op == BinOp.Shl -> LowBinOp.Shl
            expr.type.isUnsignedInt -> LowBinOp.LShr
            else -> LowBinOp.AShr
        }
        val result = builder.temp(type)
        builder.emit(LowBin(result, op, lowerExpr(expr.left).value, amount))
        return LV(result, false)
    }
    val op = when (expr.op) {
        BinOp.Add -> LowBinOp.Add
        BinOp.Sub -> LowBinOp.Sub
        BinOp.Mul -> LowBinOp.Mul
        // 除法按操作数符号性:无符号整型(如 u8)必须 UDiv,否则按补码解释出错误商。
        BinOp.Div -> if (expr.type.isUnsignedInt) LowBinOp.UDiv else LowBinOp.SDiv
        // 余数符号性跟随除法:无符号整型必须 URem,否则按补码解释出错值。
        BinOp.Mod -> if (expr.type.isUnsignedInt) LowBinOp.URem else LowBinOp.SRem
        BinOp.BitAnd -> LowBinOp.And
        BinOp.BitOr -> LowBinOp.Or
        BinOp.BitXor -> LowBinOp.Xor
        // 循环移位:fshl(x, x, n)=rotl / fshr(x, x, n)=rotr(LLVM intrinsics,
        // 移位量 mod 宽度——超界安全;与 << >> 的 poison 语义区分)。
        BinOp.Rol -> LowBinOp.FShl
        BinOp.Ror -> LowBinOp.FShr
        else -> error("CoreToLow: 未知二元运算 ${expr.op}")
    }
    val result = builder.temp(type)
    // 混合宽度按位(lint 放行后 Core 侧类型不同):窄侧按符号性值保持扩展
    // 到结果类型;同型时 convertNumeric 为 no-op,算术路径零影响。
    val lv = convertNumeric(lowerExpr(expr.left).value, expr.left.type, expr.type)
    val rv = convertNumeric(lowerExpr(expr.right).value, expr.right.type, expr.type)
    builder.emit(LowBin(result, op, lv, rv))
    return LV(result, false)
}

/**
 * `==` / `!=`:对象类型(string/数组/boxed variant/struct)按内容分派到 rt
 * 比较(深比较矩阵见 docs/object-model.md);其余数值走比较提升后 icmp。
 */
internal fun CoreToLow.FunctionLowering.lowerEquality(expr: CoreBinaryExpr): LV {
    val lt = expr.left.type
    val rt = expr.right.type
    // 对象内容比较（string / 数组 / boxed variant）走运行时逐字节比较。
    val objCmp =
        lt == SemaType.Str || lt is SemaType.Array || (lt is SemaType.Variant && lt.name !in ctx.flatVariants) || lt is SemaType.Struct || lt is SemaType.Map
    if (objCmp) {
        val a = lowerExpr(expr.left)
        val b = lowerExpr(expr.right)
        val eq: LowValue = when {
            lt is SemaType.Struct -> structEq(a.value, b.value, lt.name)

            lt is SemaType.Map -> callRt(
                builder.temp(LowI32), "rt_map_eq", listOf(a.value, b.value)
            )

            lt is SemaType.Array && ctx.isObjElem(lt.elem) -> callRt(
                builder.temp(LowI32), "rt_obj_array_eq", listOf(a.value, b.value)
            )

            lt is SemaType.Variant && lt.name in ctx.variantMixed -> callRt(
                builder.temp(LowI32), "rt_deep_eq", listOf(a.value, b.value)
            )

            else -> callRt(builder.temp(LowI32), "rt_array_eq", listOf(a.value, b.value))
        }
        // 用毕释放（owned 临时在比较完成后归还）。
        if (a.owned) release(a.value, ctx.lowTypeOf(lt))
        if (b.owned) release(b.value, ctx.lowTypeOf(rt))
        val result = builder.temp(LowI1)
        val pred = if (expr.op == BinOp.Eq) LowCmpPred.Ne else LowCmpPred.Eq
        builder.emit(LowCmp(result, pred, eq, ctx.zeroI32))
        return LV(result, false)
    }
    return lowerNumericCompare(expr)
}

/** 关系比较:数值按 [promoteCompare] 提升对齐后按提升类型符号性选谓词。 */
internal fun CoreToLow.FunctionLowering.lowerRelational(expr: CoreBinaryExpr): LV = lowerNumericCompare(expr)

/** 数值比较公共路径:按 [promoteCompare] 提升对齐(Eq/Ne 用 Eq/Ne 谓词,符号无关)。 */
internal fun CoreToLow.FunctionLowering.lowerNumericCompare(expr: CoreBinaryExpr): LV {
    val a = lowerExpr(expr.left)
    val b = lowerExpr(expr.right)
    val promo = promoteCompare(expr.left.type, expr.right.type)
    val lv = promo?.let { convertNumeric(a.value, expr.left.type, it) } ?: a.value
    val rv = promo?.let { convertNumeric(b.value, expr.right.type, it) } ?: b.value
    // 符号性取提升类型(关系比较表达式本身定型为 Bool,不能作依据);
    // promo 为空是已报诊断的兜底路径,按有符号回退。
    val signedness = promo?.signedness ?: Signedness.Signed
    val pred = when (expr.op) {
        BinOp.Eq -> LowCmpPred.Eq
        BinOp.Ne -> LowCmpPred.Ne
        BinOp.Lt -> LowCmpPred.lt(signedness)
        BinOp.Le -> LowCmpPred.le(signedness)
        BinOp.Gt -> LowCmpPred.gt(signedness)
        else -> LowCmpPred.ge(signedness)
    }
    val result = builder.temp(LowI1)
    builder.emit(LowCmp(result, pred, lv, rv))
    return LV(result, false)
}

/** && / || 短路：结果经 alloca 槽跨块传递；左假（and）/左真（or）跳过右求值。 */
internal fun CoreToLow.FunctionLowering.lowerShortCircuit(expr: CoreBinaryExpr): LV {
    val isAnd = expr.op == BinOp.BoolAnd
    val slot = builder.alloca(LowI1, "short")
    builder.emit(LowStore(slot, LowConstInt(if (isAnd) 0L else 1L, LowI1)))
    val evalRight = builder.newLabel(if (isAnd) "and.right" else "or.right")
    val end = builder.newLabel("short.end")
    val left = lowerExpr(expr.left)
    if (isAnd) {
        builder.terminate(LowCondBr(left.value, evalRight, emptyList(), end, emptyList()))
    } else {
        builder.terminate(LowCondBr(left.value, end, emptyList(), evalRight, emptyList()))
    }
    builder.position(evalRight)
    val right = lowerExpr(expr.right)
    builder.emit(LowStore(slot, right.value))
    builder.terminate(LowBr(end, emptyList()))
    builder.position(end)
    val result = builder.temp(LowI1)
    builder.emit(LowLoad(result, slot, LowI1))
    return LV(result, false)
}

internal fun CoreToLow.FunctionLowering.lowerCall(expr: CoreCallExpr): LV {
    val callee = expr.callee as? CoreNameExpr
    if (callee != null && callee.symbol is BuiltinSymbol) {
        return lowerBuiltin(callee.name, expr.args, expr)
    }
    if (callee != null && callee.symbol is VariantSymbol) {
        return lowerVariantConstruct(callee.symbol, expr)
    }
    // F3 flat 版本分派:栈化实参的调用点走 f$flat(struct 参数拆字段直传,
    // 零装箱——分派优先于实参的 escapeBox 装箱,装箱点即版本分派点)。
    if (callee != null && expr.flatCallee && callee.name in ctx.flatFuns) {
        return lowerFlatCall(callee.name, expr)
    }
    // F3-A 常量版本分派:常量实参的调用点走 f$const<k>(实参位跳过不传,
    // 版本签名已删该位;常量固化进版本 prologue——分派在 flat 之后、
    // lowerNamedCall 之前,决策已保证与 flatCallee 互斥)。
    if (callee != null && expr.constCallee >= 0 && callee.name in ctx.constFuns) {
        return lowerConstCall(callee.name, expr, expr.constCallee)
    }
    // F3-D 边界可信版本分派:实参是 array(k) 构造且被调该参数位下标全部
    // 可证 < k 的调用点走 f$trusted(同 ABI 签名——实参照常传,被调体内
    // 该参数的下标免检查)。
    if (callee != null && expr.trustedCallee >= 0 && callee.name in ctx.trustedFuns) {
        return lowerTrustedCall(callee.name, expr, expr.trustedCallee)
    }
    // UFCS：recv.f(a) = f(recv, a)，callee 是字段表达式且字段名命中具名函数或内建。
    if (expr.callee is CoreFieldExpr) {
        val field = expr.callee
        if (BuiltinRegistry.contains(field.field)) {
            return lowerBuiltin(field.field, listOf(field.receiver) + expr.args, expr)
        }
        if (sigs.containsKey(field.field)) {
            return lowerUfcsCall(field.field, expr)
        }
    }
    if (callee != null && callee.symbol is FunSymbol && sigs.containsKey(callee.name)) {
        return lowerNamedCall(callee.name, expr.args)
    }
    return lowerIndirectCall(expr)
}

/** UFCS 具名调用：inout 首参直接取绑定槽地址，绝不求值接收者（move 会清空槽）。
 *  值语义的接收者只求值一次,完整 LV(含 owned)交给 lowerNamedCall 做 pend 登记——
 *  历史上这里先求值取 .value、lowerNamedCall 内又二次求值同一表达式:
 *  副作用双执行,且第一次求值的 owned 临时丢失(泄漏)。 */
internal fun CoreToLow.FunctionLowering.lowerUfcsCall(fnName: String, expr: CoreCallExpr): LV {
    val field = expr.callee as CoreFieldExpr
    val first = sigs.getValue(fnName).params.firstOrNull()
    val recv = if (first != null && first.ownership == Ownership.Inout) {
        val recv = field.receiver as? CoreNameExpr ?: error("CoreToLow: inout 接收者必须是绑定")
        LV(slots.getValue(recv.bindingSlot()), false)
    } else {
        lowerExpr(field.receiver)
    }
    return lowerNamedCall(fnName, listOf(field.receiver) + expr.args, recv)
}

/**
 * flat 版本调用(F3):struct 实参(栈化名或任意堆/表达式形态——L1 的
 * 任意上下文调用)从值/对象统一经 objFieldSlot 拆字段直传 f$flat——零
 * 分配零装箱;其余标量实参照常求值。堆实参按读字段传值(borrow,读后
 * dropOwnedTemp 归还 owned 临时)。
 */
internal fun CoreToLow.FunctionLowering.lowerFlatCall(fnName: String, expr: CoreCallExpr): LV {
    val flatIdxs = ctx.flatFuns.getValue(fnName).toSet()
    val coreFun = ctx.funByName.getValue(fnName)
    val flatSig = ctx.flatSigs.getValue(fnName)
    val args = expr.args.filterNot { it.type is SemaType.Mark }

    val argValues = mutableListOf<LowValue>()
    args.forEachIndexed { i, arg ->
        if (i in flatIdxs) {
            // struct 位(可能多个):统一经 lowerExpr(栈名→栈槽/堆句柄/表达式)
            // 拆字段传值。
            val structSema = coreFun.params[i].type as SemaType.Struct
            val decl = ctx.structDecls.getValue(structSema.name)
            val fieldSlots = ctx.structFieldSlots.getValue(structSema.name)
            val v = lowerExpr(arg)
            decl.fields.forEachIndexed { fi, f ->
                val ty = ctx.lowTypeOf(f.sema ?: SemaType.Unit)
                val fv = builder.temp(ty)
                builder.emit(LowLoad(fv, fieldAddr(v.value, structSema.name, fieldSlots[fi]), ty, align = fieldSlots[fi].align))
                argValues += fv
            }
            // 堆实参(borrow 读字段)的 owned 临时归还;栈名 owned=false 无动作。
            dropOwnedTemp(v, arg.type)
        } else {
            argValues += lowerExpr(arg).value
        }
    }
    val result = flatSig.ret?.let { builder.temp(it) }
    val fnTy = LowType.Func(flatSig.params.map { it.type }, flatSig.ret)
    builder.emit(
        LowCall(
            result, LowFuncRef("$fnName\$flat", fnTy), argValues,
            resultOwned = coreFun.retType?.let { isObj(it) } ?: true,
        ),
    )
    return result?.let { LV(it, false) } ?: LV(LowUnitValue, false)
}

/**
 * 常量版本调用(F3-A):常量实参位跳过(不传——版本签名已删该位,常量
 * 固化在被调 prologue 的参数槽里),其余实参照常求值,按版本名直接调用。
 * 版本签名已并入 sigs(lower() 装配),lowerNamedCall 对版本名照常查表。
 */
internal fun CoreToLow.FunctionLowering.lowerConstCall(fnName: String, expr: CoreCallExpr, version: Int): LV {
    val plan = ctx.constFuns.getValue(fnName)
    val v = plan[version]
    val args = expr.args.filterIndexed { i, _ -> i != v.idx }
    return lowerNamedCall(v.name, args)
}

/**
 * 边界可信版本调用(F3-D):版本与原版同 ABI 签名(实参形态不变),实参照常
 * 求值后按版本名调用(被调体内该参数的下标免检查——Core 层在副本上打
 * boundsProven,本层机械执行;等价性由编译期证明保证)。
 */
internal fun CoreToLow.FunctionLowering.lowerTrustedCall(fnName: String, expr: CoreCallExpr, version: Int): LV {
    val plan = ctx.trustedFuns.getValue(fnName)
    val v = plan[version]
    return lowerNamedCall(v.name, expr.args)
}

/** 函数值调用：闭包对象按布局内联拆出 fn / env 后间接调用（无头栈闭包偏移 0/ptrBytes，
 *  堆闭包在 Obj 头 16B 后的 payload 内，objFieldSlot 统一处理头偏移）。 */
internal fun CoreToLow.FunctionLowering.lowerIndirectCall(expr: CoreCallExpr): LV {
    val fnSema = expr.callee.type as? SemaType.Fun ?: error("CoreToLow: 被调者不是函数：${expr.callee.type}")
    val closure = lowerExpr(expr.callee)
    val argVs = expr.args.map { lowerExpr(it) }
    val fnT = builder.temp(LowType.Ptr(null))
    builder.emit(LowLoad(fnT, objFieldSlot(closure.value, 0), LowType.Ptr(null), align = ctx.ptrBytes))
    val envT = builder.temp(LowType.Ptr(null))
    builder.emit(LowLoad(envT, objFieldSlot(closure.value, ctx.ptrBytes), LowType.Ptr(null), align = ctx.ptrBytes))
    val retTy = ctx.lowTypeOf(fnSema.ret).takeUnless { it == LowI32 && fnSema.ret == SemaType.Unit }
    val result = retTy?.let { builder.temp(it) }
    builder.emit(
        LowCallIndirect(
            result = result,
            fn = fnT,
            env = envT,
            args = argVs.map { it.value },
            resultOwned = isObj(fnSema.ret),
        ),
    )
    val pend = argVs.zip(expr.args.map { it.type }).filter { it.first.owned && !ctx.isVoidType(it.second) }
        .map { it.first.value to it.second }
    // 传播路径上被丢弃的所有权临时：调用结果与 owned 闭包（正常路径
    // 的释放在下方继续按原样执行）。
    val abandoned = mutableListOf<Pair<LowValue, SemaType>>()
    if (result != null && !ctx.isVoidType(fnSema.ret)) abandoned += result to fnSema.ret
    if (closure.owned && isObj(expr.callee.type)) {
        abandoned += closure.value to expr.callee.type
    }
    propagationCheck(pend, abandoned)
    for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
    if (closure.owned) {
        release(closure.value, LowType.Ptr(null))
    }
    return LV(result ?: LowUnitValue, result != null)
}

/**
 * 具名函数调用（含 UFCS）。inout 位传绑定槽地址（不求值）；val/var 位按值
 * （borrow ABI）求值，owned 临时在调用完成后释放（Result 走分支释放）。
 * `recv` 为 UFCS 预求值的接收者（完整 LV,pend 登记以它为准,不再二次求值实参表达式）。
 */
internal fun CoreToLow.FunctionLowering.lowerNamedCall(
    fnName: String,
    args: List<CoreExpr>,
    recv: LV? = null,
): LV {
    val sig = sigs.getValue(fnName)
    val pend = mutableListOf<Pair<LowValue, SemaType>>()
    // mark 实参编译期擦除（签名已滤，实参同步滤）。
    val args = args.filterNot { it.type is SemaType.Mark }
    val argValues = args.mapIndexed { i, arg ->
        if (i == 0 && recv != null) {
            if (recv.owned && !ctx.isVoidType(arg.type)) pend += recv.value to arg.type
            recv.value
        } else {
            val p = sig.params.getOrNull(i)
            if (p != null && p.ownership == Ownership.Inout) {
                val nameExpr = arg as? CoreNameExpr ?: error("CoreToLow: inout 实参必须是绑定")
                slots[nameExpr.bindingSlot()] ?: error("CoreToLow: 未知绑定 ${nameExpr.name}")
            } else {
                val v = lowerExpr(arg)
                if (v.owned && !ctx.isVoidType(arg.type)) pend += v.value to arg.type
                v.value
            }
        }
    }
    // 无头版本分派：实参中哪些无头类型位拿到了无头句柄（栈槽/raw 参数），
    // 就匹配对应参数子集的 f$raw 版本（该子集换成 opaque 指针）；无则走原版。
    val rawVersions = ctx.rawFuns[fnName]
    val headerlessArgs = argValues.indices.filterTo(linkedSetOf()) { i ->
        ctx.isHeaderlessSema(args.getOrNull(i)?.type) && isHeaderless(argValues[i])
    }
    val rawVersion = if (headerlessArgs.isEmpty()) null else
        rawVersions?.firstOrNull { it.indices.toSet() == headerlessArgs }
    if (headerlessArgs.isNotEmpty() && rawVersion == null) {
        error(
            "CoreToLow: 调用 $fnName 的无头实参 $headerlessArgs 缺少匹配的无头版本" +
                "（已有版本:${rawVersions?.map { it.indices }}）"
        )
    }
    val callSig = if (rawVersion != null) ctx.rawSigs.getValue(rawVersion.name) else sig
    val calleeName = rawVersion?.name ?: fnName
    val result = sig.ret?.let { builder.temp(it) }
    // ffi 视图参数(&[T, n]/&[T, N]/*[T, n]):ABI 是瘦指针——实参是胖视图
    // (动态界/view 物化产物)时取地址分量;静态界实参已是瘦指针直通。
    // 动态界参数另做界与长度参数的适配(边界运行期 trap;两端编译期
    // 可证的违约已由 Check 点名)。
    val abiValues = if (sig.ffiPlan == null) {
        argValues
    } else {
        argValues.mapIndexed { i, v ->
            val boundIdx = sig.ffiPlan.args.getOrNull(i)?.dynViewBound
            val argArr = args.getOrNull(i)?.type?.viewArray ?: return@mapIndexed v
            val (addr, bound) = if (argArr.dynBound != null) {
                // 胖视图(动态界/view):取地址分量。
                dynViewParts(v)
            } else {
                v to LowConstInt(
                    (argArr.size ?: error("CoreToLow: ffi 视图实参必须是定长或动态界视图")).toLong(), LowI32
                )
            }
            if (boundIdx != null) {
                val nValue = argValues[boundIdx]
                if (bound !is LowConstInt || nValue !is LowConstInt) {
                    callRt(null, "rt_view_fit_check", listOf(bound, nValue))
                }
            }
            addr
        }
    }
    val expanded: List<LowValue>
    var sretBuf: LowValue? = null
    if (sig.ffiPlan == null) {
        expanded = abiValues
    } else {
        val (args2, buf) = expandFfiArgs(sig.ffiPlan, abiValues)
        expanded = args2
        sretBuf = buf
    }
    builder.emit(
        LowCall(
            result = result,
            callee = LowFuncRef(calleeName, LowType.Func(callSig.params.map { it.type }, callSig.ret, callSig.isVariadic)),
            args = expanded,
            resultOwned = ctx.funByName[fnName]?.retType?.let { isObj(it) } ?: true,
        ),
    )
    // 传播路径上被丢弃的调用结果（ffi 调用的结果为块内存/标量，不可能
    // 触发非局部退出，也不持 rt 引用，不列入）。
    val abandoned = if (result != null && sig.ffiPlan == null) {
        ctx.funByName[fnName]?.retType
            ?.takeIf { !ctx.isVoidType(it) }
            ?.let { listOf(result to it) }
            ?: emptyList()
    } else {
        emptyList()
    }
    propagationCheck(pend, abandoned)
    for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
    // ffi 动态界视图返回 &[T, n]:ABI 返回瘦指针,界取 n 号实参在边界构造
    // 胖视图(负界 trap);之后访问按视图的运行期边界检查保护。
    val retDynIdx = sig.ffiPlan?.ret?.dynViewBound
    if (retDynIdx != null) {
        val len = argValues[retDynIdx]
        val addr = result ?: error("CoreToLow: ffi 动态界视图返回缺值")
        return LV(dynViewBuild(addr, len), false)
    }
    // ffi 聚合返回物化:块/内存 → 普通 struct 记录 或 ffi struct C 内存指针。
    val plan = sig.ffiPlan
    if (plan != null && (plan.ret.materializeOf != null || plan.ret.ffiOf != null)) {
        val viewPtr = when {
            plan.ret.sret -> sretBuf ?: error("CoreToLow: sret 结果缺失 $fnName")
            else -> {
                // 块返回:存入块结构内存,按 C 布局重解释。
                val chunkTy = sig.ret ?: error("CoreToLow: ffi 返回类型缺失")
                val mem = builder.alloca(chunkTy, "ffi.ret")
                builder.emit(LowStore(mem, result ?: error("CoreToLow: ffi 返回值缺失")))
                val aggName = plan.ret.ffiOf ?: plan.ret.materializeOf ?: error("CoreToLow: ffi 返回缺类型名")
                val memTy = if (plan.ret.ffiOf != null) ctx.ffiStructTypes.getValue(aggName)
                else ctx.ffiViewStructType(aggName)
                val vp = builder.temp(LowType.Ptr(memTy))
                builder.emit(LowCast(vp, mem, LowType.Ptr(memTy), LowCastKind.BitCast))
                vp
            }
        }
        if (plan.ret.ffiOf != null) return LV(viewPtr, false)
        val record = materializeStructFromView(plan.ret.materializeOf!!, viewPtr)
        return LV(record, true)
    }
    return LV(result ?: LowUnitValue, result != null)
}

/** 数值转换；同宽同型直接透传,扩展/舍入按类型的 arith 能力分派。 */
internal fun CoreToLow.FunctionLowering.lowerCast(expr: CoreCastExpr): LV {
    if (expr.fallible) return lowerFallibleCast(expr)
    val inner = lowerExpr(expr.inner)
    val to = ctx.lowTypeOf(expr.type)
    val fromSema = expr.inner.type
    val toSema = expr.type
    // 动态界通道:胖视图值(Ptr/Addr 包裹 dynBound Array)的构造与升降级。
    val toArr = toSema.viewArray
    val fromArr = fromSema.viewArray
    if (fromArr?.dynBound != null || toArr?.dynBound != null) {
        return when {
            // 胖↔胖(&[T, n] ↔ *[T, n]):同一表示,语义升降级 no-op。
            fromArr?.dynBound != null && toArr?.dynBound != null -> LV(inner.value, false)
            // 胖→瘦(&[T, n] → [T] 或 *T):降级取地址分量。
            fromArr?.dynBound != null -> LV(dynViewParts(inner.value).first, false)
            // 瘦→胖(构造位):界值按值冻结进胖视图(构造门禁:负界 trap)。
            else -> {
                val bound = expr.dynBound ?: error("CoreToLow: 动态界视图构造缺界表达式")
                LV(dynViewBuild(inner.value, lowerExpr(bound).value), false)
            }
        }
    }
    // 指针转换：都是 opaque pointer (64 位)
    if (fromSema is SemaType.Ptr || fromSema is SemaType.Addr || toSema is SemaType.Ptr || toSema is SemaType.Addr) {
        val result = builder.temp(to)
        val fromIsPtr = fromSema is SemaType.Ptr || fromSema is SemaType.Addr
        val toIsPtr = toSema is SemaType.Ptr || toSema is SemaType.Addr
        val fromIsI64 = (ctx.lowTypeOf(fromSema) as? LowType.Int)?.width == 64
        val kind = when {
            fromIsPtr && (to as? LowType.Int)?.width == 64 -> LowCastKind.PtrToInt
            fromIsI64 && toIsPtr -> LowCastKind.IntToPtr
            else -> LowCastKind.BitCast
        }
        builder.emit(LowCast(result, inner.value, to, kind))
        return LV(result, false)
    }
    val from = ctx.lowTypeOf(fromSema)
    if (from == to) return inner
    // 位重解释(同宽浮点↔整数/同宽整数异符号的 bitcast 形态):位模式搬运,
    // 不走取整/扩展的值语义(语义分类由 Desugar 按 Check 判定穿入)。
    if (expr.kind == ConversionKind.Reinterpretation) {
        val result = builder.temp(to)
        builder.emit(LowCast(result, inner.value, to, LowCastKind.BitCast))
        return LV(result, false)
    }
    val kind = numericCastKind(fromSema, toSema, from, to)
        ?: error("CoreToLow: 不支持的转换 $fromSema -> $toSema")
    val result = builder.temp(to)
    builder.emit(LowCast(result, inner.value, to, kind))
    return LV(result, false)
}

/** 值域(数学值,Long 表示;宽度 ≤64 由 Check 与字面量域保证)。 */
private data class IntRange_(val min: Long, val max: Long)

private fun rangeOf(width: Int, unsigned: Boolean): IntRange_ = when {
    unsigned -> IntRange_(0L, if (width >= 64) -1L /* 全 1 位模式 */ else (1L shl width) - 1)
    width == 64 -> IntRange_(Long.MIN_VALUE, Long.MAX_VALUE)
    else -> IntRange_(-(1L shl (width - 1)), (1L shl (width - 1)) - 1)
}

/**
 * `x as? T`(可失败值保持):值域检查 + 成功路径转换 + 失败路径构造 `T or CastErr`
 * 的错误值(CastErr 是 flat 单变体,载荷即 tag 常量)。检查在源宽度类型下比较
 * (可失败当量必是收缩或符号受限扩展,目标域数学值落在源域内);结果经槽汇合。
 */
internal fun CoreToLow.FunctionLowering.lowerFallibleCast(expr: CoreCastExpr): LV {
    val okSema = (expr.type as? SemaType.Or)?.ok ?: error("CoreToLow: as? 的类型不是 Or: ${expr.type}")
    val srcSema = expr.inner.type as? SemaType.Bits ?: error("CoreToLow: as? 源不是整数: ${expr.inner.type}")
    val dstSema = okSema as? SemaType.Bits ?: error("CoreToLow: as? 目标不是整数: $okSema")
    val srcTy = ctx.lowTypeOf(srcSema) as LowType.Int
    val dstTy = ctx.lowTypeOf(dstSema)
    val srcUnsigned = srcSema.arith == NumArith.Unsigned
    val srcRange = rangeOf(srcSema.width, srcUnsigned)
    val range = rangeOf(dstSema.width, dstSema.arith == NumArith.Unsigned)
    val maxV = if (dstSema.width >= 64 && range.max == -1L) -1L else range.max

    val v = lowerExpr(expr.inner).value
    val resultType = ctx.lowTypeOf(expr.type) as LowType.Result

    // 域检查(按源符号性选比较)。目标边界若超出源类型可表示域,该侧检查永真
    // 直接跳过——否则边界常量按源位模式表示会出错(如 u8 上界 255 在 i8 是 -1)。
    val pred = if (srcUnsigned) LowCmpPred.Ule else LowCmpPred.Sle
    val checks = mutableListOf<LowTemp>()
    if (range.min > srcRange.min) {
        val lo = builder.temp(LowI1)
        builder.emit(LowCmp(lo, pred, LowConstInt(range.min, srcTy), v))
        checks += lo
    }
    if (maxV < srcRange.max) {
        val hi = builder.temp(LowI1)
        builder.emit(LowCmp(hi, pred, v, LowConstInt(maxV, srcTy)))
        checks += hi
    }
    val inRange = when (checks.size) {
        0 -> LowConstInt(1, LowI1)
        1 -> checks[0]
        else -> builder.temp(LowI1).also { builder.emit(LowBin(it, LowBinOp.And, checks[0], checks[1])) }
    }

    val slot = builder.alloca(resultType, "asq.result")
    val result = buildResultDiamond(slot, resultType, inRange, "asq",
        ok = {
            val conv = builder.temp(dstTy)
            builder.emit(LowCast(conv, v, dstTy, plainCastKind(srcSema, dstSema)))
            LV(conv, false) to dstSema
        },
        // CastErr 是 flat 单变体:错误载荷即行号常量 0(overflow)。
        err = { LV(LowConstInt(0, LowI32), false) to SemaType.Variant(lumos.builtin.BuiltinErrors.CAST) },
    )
    return LV(result, true)
}

/** 不可失败转换的指令选择(宽度与符号;同宽整数位模式直译 BitCast。
 *  与 [numericCastKind] 的差异仅在同宽分支——那里见不到同宽(LowType 相等即早退)。 */
internal fun plainCastKind(src: SemaType.Bits, dst: SemaType.Bits): LowCastKind = when {
    src.width < dst.width -> LowCastKind.ext(src.signedness)

    src.width > dst.width -> LowCastKind.Trunc
    else -> LowCastKind.BitCast
}

/** 无条件 trap：直接落到平台 panic 出口，并把当前低层块终结为不可达。 */
internal fun CoreToLow.FunctionLowering.lowerTrap(expr: CoreTrapExpr): LV {
    val globalName = ctx.stringGlobals.getOrPut(expr.message) { ".str.${ctx.stringCounter++}" }
    val signature = LowType.Func(listOf(LowType.Ptr(null)), null)
    builder.emit(
        LowCall(
            null,
            LowFuncRef("lm_panic", signature),
            listOf(LowGlobalRef(globalName, LowType.Ptr(null))),
        ),
    )
    builder.terminate(LowUnreachable)
    return LV(LowUnitValue, false)
}

/** 字符串字面量：静态 Obj 全局（rc 哨兵）直接引用——零分配共享,
 *  生命周期与进程等同;所有权层照旧按 owned 处理,retain/release 经哨兵 no-op。 */
internal fun CoreToLow.FunctionLowering.lowerStringLit(expr: CoreStringLit): LV {
    val globalName = ctx.stringObjGlobals.getOrPut(expr.value) { ".str.obj.${ctx.stringCounter++}" }
    return LV(LowGlobalRef(globalName, LowType.Ptr(null)), true)
}

/** `Result.ok(v)` / `Result.err(e)` 构造；复用 fail 出口的 buildResult。 */
internal fun CoreToLow.FunctionLowering.lowerResult(expr: CoreResultExpr): LV {
    if (expr.qualifier != "Result" || expr.args.size != 1) {
        error("CoreToLow: 暂不支持构造器 ${expr.qualifier}::${expr.variant}")
    }
    val resultType = ctx.lowTypeOf(expr.type) as? LowType.Result
        ?: error("CoreToLow: Result 构造器的类型不是 LowType.Result: ${expr.type}")
    val payload = expr.args.single()
    val lv = if (ctx.isVoidType(payload.type)) null else lowerExpr(payload)
    val result = buildResult(resultType, expr.variant == "ok", lv, payload.type)
    // 构造出的 Result 拥有载荷引用（转移或 retain 的一份），交给消费方。
    return LV(result, true)
}

/**
 * boxed variant 构造：`rt_new_record(id, n)` + 槽 0 写 tag、槽 1 写载荷
 * （载荷恒按 i32 槽存储）。
 */
internal fun CoreToLow.FunctionLowering.boxedVariant(
    typeName: String,
    tag: Int,
    payload: LowValue?,
    payloadType: SemaType? = null,
): LowValue {
    val id = ctx.structIds[typeName] ?: error("CoreToLow: 未知 variant 类型 $typeName")
    // MIXED 形态:槽 0 tag、槽 1..k 载荷(对象/≤64 位标量占 1 单元,>64 位标量按 8 字节栅格多单元;
    // 释放/克隆/深比较走 MIXED 机制)。引用判定走 isObjSema:flat variant 载荷是纯值
    // (tag 即 i32),走标量槽,不进对象掩码。
    if (typeName in ctx.variantMixed) {
        val hasObj = payloadType != null && ctx.isObjSema(payloadType)
        val payloadUnits = ctx.variantPayloadUnits(payloadType)
        val obj = builder.temp(objPtr)
        callRt(
            obj,
            "rt_new_mixed",
            listOf(
                LowConstInt(id.toLong(), LowI32),
                LowConstInt((1 + payloadUnits).toLong(), LowI32),
                LowConstInt(if (hasObj) 2 else 0, LowI32),
            )
        )
        // 布局透明化:tag 写槽 0(MIXED 头后 8B 栅格)内联定址。
        inlineI32Store(mixedSlotAddr(obj, 0), LowConstInt(tag.toLong(), LowI32))
        if (payload != null && payloadType != null) {
            when {
                hasObj -> callRt(null, "rt_set_slot_obj", listOf(obj, ctx.oneI32, payload))
                // 指针宽度的非对象载荷(裸地址 *T):按目标指针宽度整值入槽
                // (窄标量的 4 字节通道会截掉高位)。
                ctx.lowTypeOf(payloadType) is LowType.Ptr ->
                    builder.emit(LowStore(mixedSlotAddr(obj, 1), payload, align = ctx.ptrBytes))

                payloadType is SemaType.Bits && payloadType.width > 64 -> {
                    // 宽标量载荷：槽 1 起(槽 0 是 tag)，地址 + 类型化 store（真实宽度，无适配）。
                    val payloadTy = ctx.lowTypeOf(payloadType)
                    val addr = mixedSlotAddr(obj, 1)
                    builder.emit(LowStore(addr, payload, align = 8))
                }
                payloadType is SemaType.Bits && payloadType.width > 32 ->
                    inlineI64Store(mixedSlotAddr(obj, 1), payload)

                else -> inlineI32Store(mixedSlotAddr(obj, 1), payload)
            }
        }
        return obj
    }
    val slots = ctx.variantSlotCount.getValue(typeName)
    val obj = builder.temp(objPtr)
    callRt(
        obj, "rt_new_record",
        // record 形式变体:tag/payload 均为 i32 槽,字节数 = 槽数 * 4。
        listOf(LowConstInt(id.toLong(), LowI32), LowConstInt((slots * 4).toLong(), LowI32)),
    )
    // 布局透明化:tag/payload 是 payload 内 i32 槽,内联定址。
    inlineI32Store(recordI32Slot(obj, 0), LowConstInt(tag.toLong(), LowI32))
    if (payload != null) {
        inlineI32Store(recordI32Slot(obj, 1), payload)
    }
    return obj
}

/** struct 是否含对象槽（决定槽读写的 rt 函数族）。 */
internal fun CoreToLow.FunctionLowering.structIsMixed(name: String): Boolean = structMixedCache.getOrPut(name) {
    val decl = ctx.structDecls.getValue(name)
    decl.fields.any { f -> f.sema?.let { isObj(it) } == true }
}

/** bool 值统一到 i32 槽宽度:常量重定型,临时 zext。 */
internal fun CoreToLow.FunctionLowering.widenBoolToI32(v: LowValue): LowValue =
    if (v is LowConstInt) LowConstInt(v.value, LowI32) else {
        val w = builder.temp(LowI32)
        builder.emit(LowCast(w, v, LowI32, LowCastKind.ZExt))
        w
    }

/** i32 槽读出截到 i1。 */
internal fun CoreToLow.FunctionLowering.truncI32ToBool(raw: LowValue): LowTemp {
    val b = builder.temp(LowI1)
    builder.emit(LowCast(b, raw, LowI1, LowCastKind.Trunc))
    return b
}
