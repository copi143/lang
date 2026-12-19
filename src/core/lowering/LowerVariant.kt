package lumos.core.lowering

import lumos.ast.*
import lumos.ast.core.*
import lumos.ast.low.*

/**
 * 变体相关下降（FunctionLowering 扩展）：带载荷构造、tag 与载荷读取、
 *  boxed 构造（record 与 MIXED 两形态；形态判定与槽布局见 docs/object-model.md）。
 */

/**
 * 带载荷的 variant 构造：`some(v)`。载荷域见 Check（≤64 位标量/bool/char/对象）。
 * MIXED 形态的 8 字节槽按载荷类型解释——浮点按位模式入槽（f64→i64 全槽、
 * f32→i32 低半），窄整数/bool 提升到存储宽度；record 形态载荷恒为 i32 槽。
 */
internal fun CoreToLow.FunctionLowering.lowerVariantConstruct(
    sym: VariantSymbol,
    expr: CoreCallExpr,
): LV {
    if (sym.variantTypeName in ctx.flatVariants) {
        error("CoreToLow: flat variant 不接受载荷调用")
    }
    if (expr.args.size != 1) {
        error("CoreToLow: variant 构造期望 1 个载荷，实际 ${expr.args.size}")
    }
    val argSema = expr.args.single().type
    val arg = lowerExpr(expr.args.single())
    var pv = arg.value
    if (sym.variantTypeName in ctx.variantMixed) {
        if (argSema is SemaType.Bits && argSema.arith == NumArith.Float) {
            val slotTy = if (argSema.width == 64) LowI64 else LowI32
            val bits = builder.temp(slotTy)
            builder.emit(LowCast(bits, pv, slotTy, LowCastKind.BitCast))
            pv = bits
        } else if ((argSema is SemaType.Bits && argSema.width <= 32) || argSema == SemaType.Bool) {
            val kind = if (argSema == SemaType.Bool || (argSema as? SemaType.Bits)?.arith == NumArith.Unsigned) {
                LowCastKind.ZExt
            } else {
                LowCastKind.SExt
            }
            val w = builder.temp(LowI32)
            builder.emit(LowCast(w, pv, LowI32, kind))
            pv = w
        } else if (argSema is SemaType.Bits && argSema.width in 33..64) {
            // i64 槽通道：33..64 位标量按符号性扩展到 i64 入槽(读出截回)。
            val kind = if (argSema.arith == NumArith.Unsigned) LowCastKind.ZExt else LowCastKind.SExt
            val w = builder.temp(LowI64)
            builder.emit(LowCast(w, pv, LowI64, kind))
            pv = w
        }
        // >64 位标量保持原宽,由 boxedVariant 经 rt_field_slot 类型化 store。
        // flat variant 载荷是纯值:无引用可转移,不走 owned 归还。
        if (arg.owned && ctx.isObjSema(argSema)) {
            // owned 临时转移进槽(set_slot_obj retain 一份),归还多余的一份。
            return LV(boxedVariant(sym.variantTypeName, sym.tag, pv, argSema).also { release(pv, objPtr) }, true)
        }
        return LV(boxedVariant(sym.variantTypeName, sym.tag, pv, argSema), true)
    }
    if (argSema == SemaType.Bool) {
        pv = widenBoolToI32(pv)
    }
    return LV(boxedVariant(sym.variantTypeName, sym.tag, pv), true)
}

/**
 * variant 的 `.name`：变体名是静态字符串 Obj（零分配共享，与表 enum 的
 * name 列/字符串字面量同一通道）。tag 取值：flat 值本身，boxed 槽 0
 * （MIXED 头后栅格 / record 的 i32 槽），按 LowSwitch 分派到变体名。
 */
internal fun CoreToLow.FunctionLowering.lowerVariantName(expr: CoreFieldExpr, variantName: String): LV {
    val decl = ctx.variantDecls.getValue(variantName)
    val recv = lowerExpr(expr.receiver)
    val tag = when (variantName) {
        in ctx.flatVariants -> recv.value
        in ctx.variantMixed -> inlineI32Load(mixedSlotAddr(recv.value, 0))
        else -> inlineI32Load(recordI32Slot(recv.value, 0))
    }
    borrowReceiver(recv, expr.receiver.type)
    val slot = builder.alloca(objPtr, "vname")
    val end = builder.newLabel("vname.end")
    // default 块写零值：非法 tag（如空 variant）不读未初始化槽。
    val fallback = builder.newLabel("vname.default")
    val caseLabels = List(decl.variants.size) { i -> i.toLong() to builder.newLabel("vname.$i") }
    builder.terminate(LowSwitch(tag, caseLabels, fallback))
    builder.position(fallback)
    builder.emit(LowStore(slot, zeroValue(objPtr)))
    builder.terminate(LowBr(end, emptyList()))
    decl.variants.forEachIndexed { i, v ->
        builder.position(caseLabels[i].second)
        // 变体名：静态字符串 Obj（rc 哨兵），与字符串字面量同一通道。
        val g = ctx.stringObjGlobals.getOrPut(v.name) { ".str.obj.${ctx.stringCounter++}" }
        builder.emit(LowStore(slot, LowGlobalRef(g, LowType.Ptr(null))))
        builder.terminate(LowBr(end, emptyList()))
    }
    builder.position(end)
    val t = builder.temp(objPtr)
    builder.emit(LowLoad(t, slot, objPtr))
    return LV(t, true)
}

/** tag 读取：Result 读结构体字段 0；flat variant（含表 enum）的值本身就是 tag，直接透传。 */
internal fun CoreToLow.FunctionLowering.lowerTag(expr: CoreTagExpr): LV {
    val scrutType = expr.value.type
    if (scrutType is SemaType.Or) {
        val value = lowerExpr(expr.value)
        val resultType = ctx.lowTypeOf(scrutType)
        val addr = addressOf(value.value, resultType)
        val tag = tagOf(addr)
        if (value.owned) releaseResult(value.value, resultType as LowType.Result, scrutType)
        return LV(tag, false)
    }
    if (scrutType is SemaType.Variant && scrutType.name in ctx.flatVariants) {
        return lowerExpr(expr.value)
    }
    if (scrutType is SemaType.Variant) {
        // boxed variant:tag 在槽 0(布局透明化——MIXED 头后栅格 / record 的 i32 槽)。
        val v = lowerExpr(expr.value)
        val t = if (scrutType.name in ctx.variantMixed) {
            inlineI32Load(mixedSlotAddr(v.value, 0))
        } else {
            inlineI32Load(recordI32Slot(v.value, 0))
        }
        borrowReceiver(v, scrutType)
        return LV(t, false)
    }
    // bool 的 tag 是加宽后的 0/1(模式比较统一 i32 视图);char 本身即码点。
    if (scrutType == SemaType.Bool) {
        val v = lowerExpr(expr.value)
        return LV(widenBoolToI32(v.value), false)
    }
    // 其余（i32 等 match scrut）：tag 就是值本身。
    return lowerExpr(expr.value)
}

/**
 * 载荷读取：Result 按 ok（字段 1）/ err（字段 2）取值；boxed variant 的载荷
 * 在槽 1——MIXED 按 [readMixedPayload] 三形态解释,record 恒 i32 槽。
 */
internal fun CoreToLow.FunctionLowering.lowerPayload(expr: CorePayloadExpr): LV {
    val scrutType = expr.value.type
    if (scrutType is SemaType.Or && expr.ok != null) {
        val value = lowerExpr(expr.value)
        val resultType = ctx.lowTypeOf(scrutType)
        val addr = addressOf(value.value, resultType)
        val fieldTy = ctx.lowTypeOf(expr.type)
        val fieldIndex = if (expr.ok) 1L else 2L
        val fieldPtr = builder.temp(LowType.Ptr(fieldTy))
        builder.emit(LowGep(fieldPtr, addr, listOf(LowConstInt(fieldIndex, LowI32))))
        val payload = builder.temp(fieldTy)
        builder.emit(LowLoad(payload, fieldPtr, fieldTy))
        if (value.owned) releaseResult(value.value, resultType as LowType.Result, scrutType)
        return LV(payload, false)
    }
    if (scrutType is SemaType.Variant && expr.ok == null && scrutType.name !in ctx.flatVariants) {
        val v = lowerExpr(expr.value)
        if (scrutType.name in ctx.variantMixed) return readMixedPayload(v, scrutType, expr.type)
        // record 形态：载荷在 i32 槽 1(内联定址)，bool 载荷截到 i1。
        val raw = inlineI32Load(recordI32Slot(v.value, 1))
        borrowReceiver(v, scrutType)
        if (expr.type == SemaType.Bool) return LV(truncI32ToBool(raw), false)
        return LV(raw, false)
    }
    error("CoreToLow: 暂不支持该载荷读取")
}

/**
 * MIXED 载荷槽(槽 1,8 字节)按载荷类型解释——对象为 Obj*(读出 retain 成
 * 独立引用)、宽标量 i64/f64 全 8 字节(f64 BitCast 还原)、窄标量/bool/f32
 * 低 4 字节(f32 是位模式)。与构造侧(lowerVariantConstruct)对称。
 */
internal fun CoreToLow.FunctionLowering.readMixedPayload(
    v: LV,
    scrutType: SemaType.Variant,
    payloadType: SemaType,
): LV = when {
    // 引用判定走 isObjSema:flat variant 载荷是纯值,按标量槽读(下方分支)。
    ctx.isObjSema(payloadType) -> {
        val loaded = builder.temp(objPtr)
        callRt(loaded, "rt_slot_obj", listOf(v.value, ctx.oneI32))
        callRt(null, "rt_retain", listOf(loaded))
        borrowReceiver(v, scrutType)
        LV(loaded, true)
    }

    // 指针宽度的非对象载荷(裸地址 *T):槽 1 整值读出,与构造侧对称。
    ctx.lowTypeOf(payloadType) is LowType.Ptr -> {
        val payloadTy = ctx.lowTypeOf(payloadType)
        val r = builder.temp(payloadTy)
        builder.emit(LowLoad(r, mixedSlotAddr(v.value, 1), payloadTy, align = ctx.ptrBytes))
        borrowReceiver(v, scrutType)
        LV(r, false)
    }

    payloadType is SemaType.Bits && payloadType.width > 64 -> {
        // 宽标量载荷(>64 位)：槽 1 起(槽 0 是 tag)，地址 + 类型化 load（真实宽度，无适配）。
        val payloadTy = ctx.lowTypeOf(payloadType)
        val addr = mixedSlotAddr(v.value, 1)
        val r = builder.temp(payloadTy)
        builder.emit(LowLoad(r, addr, payloadTy, align = 8))
        borrowReceiver(v, scrutType)
        LV(r, false)
    }

    payloadType is SemaType.Bits && payloadType.width > 32 -> {
        val w = inlineI64Load(mixedSlotAddr(v.value, 1))
        borrowReceiver(v, scrutType)
        val r = builder.temp(ctx.lowTypeOf(payloadType))
        val kind = if (payloadType.arith == NumArith.Float) LowCastKind.BitCast else LowCastKind.Trunc
        builder.emit(LowCast(r, w, ctx.lowTypeOf(payloadType), kind))
        LV(r, false)
    }

    payloadType is SemaType.Bits && payloadType.arith == NumArith.Float -> {
        // f32 载荷:位模式在槽低 4 字节,BitCast 还原。
        val raw = inlineI32Load(mixedSlotAddr(v.value, 1))
        borrowReceiver(v, scrutType)
        val r = builder.temp(ctx.lowTypeOf(payloadType))
        builder.emit(LowCast(r, raw, ctx.lowTypeOf(payloadType), LowCastKind.BitCast))
        LV(r, false)
    }

    else -> {
        val raw = inlineI32Load(mixedSlotAddr(v.value, 1))
        borrowReceiver(v, scrutType)
        when (payloadType) {
            SemaType.Bool -> LV(truncI32ToBool(raw), false)
            is SemaType.Bits if payloadType.width < 32 -> {
                val r = builder.temp(ctx.lowTypeOf(payloadType))
                builder.emit(LowCast(r, raw, ctx.lowTypeOf(payloadType), LowCastKind.Trunc))
                LV(r, false)
            }

            else -> LV(raw, false)
        }
    }
}
