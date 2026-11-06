package lumos.low

import lumos.ast.*
import lumos.ast.core.*
import lumos.ast.low.*
import lumos.sema.isObjType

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
        if (argSema is SemaType.Bits && argSema.arith == lumos.ast.NumArith.Float) {
            val slotTy = if (argSema.width == 64) LowI64 else LowI32
            val bits = builder.temp(slotTy)
            builder.emit(LowCast(bits, pv, slotTy, LowCastKind.BitCast))
            pv = bits
        } else if ((argSema is SemaType.Bits && argSema.width <= 32) || argSema == SemaType.Bool) {
            val kind = if (argSema == SemaType.Bool || (argSema as? SemaType.Bits)?.arith == lumos.ast.NumArith.Unsigned) {
                LowCastKind.ZExt
            } else {
                LowCastKind.SExt
            }
            val w = builder.temp(LowI32)
            builder.emit(LowCast(w, pv, LowI32, kind))
            pv = w
        }
        if (arg.owned && isObjType(argSema)) {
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

/** tag 读取：Result 读结构体字段 0；flat variant（含表 enum）的值本身就是 tag，直接透传。 */
internal fun CoreToLow.FunctionLowering.lowerTag(expr: CoreTagExpr): LV {
    val scrutType = expr.value.type
    if (scrutType is SemaType.Or) {
        val value = lowerExpr(expr.value)
        val resultType = ctx.lowTypeOf(scrutType)
        val addr = addressOf(value.value, resultType)
        val tagPtr = builder.temp(LowType.Ptr(LowI32))
        builder.emit(LowGep(tagPtr, addr, listOf(ctx.zeroI32)))
        val tag = builder.temp(LowI32)
        builder.emit(LowLoad(tag, tagPtr, LowI32))
        if (value.owned) releaseResult(value.value, resultType as LowType.Result, scrutType)
        return LV(tag, false)
    }
    if (scrutType is SemaType.Variant && scrutType.name in ctx.flatVariants) {
        return lowerExpr(expr.value)
    }
    if (scrutType is SemaType.Variant) {
        // boxed variant:tag 在槽 0(MIXED 形态经 rt_slot_i32,record 形态 rt_i32_field)。
        val v = lowerExpr(expr.value)
        val t = builder.temp(LowI32)
        if (scrutType.name in ctx.variantMixed) {
            callRt(t, "rt_slot_i32", listOf(v.value, ctx.zeroI32))
        } else {
            callRt(t, "rt_i32_field", listOf(v.value, ctx.zeroI32))
        }
        borrowReceiver(v, scrutType)
        return LV(t, false)
    }
    // 其余（i32 等 match scrut）：tag 就是值本身。
    return lowerExpr(expr.value)
}


/** 载荷读取：Result 按 ok（字段 1）/ err（字段 2）取值；boxed variant 的载荷在槽 1。 */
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
        if (scrutType.name in ctx.variantMixed) {
            // MIXED 形态:槽 1 的 8 字节按载荷类型解释(窄低 4 位/宽全 8/对象 Obj*)。
            return when {
                isObjType(expr.type) -> {
                    val loaded = builder.temp(objPtr)
                    callRt(loaded, "rt_slot_obj", listOf(v.value, ctx.oneI32))
                    callRt(null, "rt_retain", listOf(loaded))
                    borrowReceiver(v, scrutType)
                    LV(loaded, true)
                }

                expr.type is SemaType.Bits && expr.type.width > 32 -> {
                    val w = builder.temp(LowI64)
                    callRt(w, "rt_slot_i64", listOf(v.value, ctx.oneI32))
                    borrowReceiver(v, scrutType)
                    val r = builder.temp(ctx.lowTypeOf(expr.type))
                    val kind = if (expr.type.arith == lumos.ast.NumArith.Float) LowCastKind.BitCast else LowCastKind.Trunc
                    builder.emit(LowCast(r, w, ctx.lowTypeOf(expr.type), kind))
                    LV(r, false)
                }

                expr.type is SemaType.Bits && expr.type.arith == lumos.ast.NumArith.Float -> {
                    // f32 载荷:位模式在槽低 4 字节,BitCast 还原。
                    val raw = builder.temp(LowI32)
                    callRt(raw, "rt_slot_i32", listOf(v.value, ctx.oneI32))
                    borrowReceiver(v, scrutType)
                    val r = builder.temp(ctx.lowTypeOf(expr.type))
                    builder.emit(LowCast(r, raw, ctx.lowTypeOf(expr.type), LowCastKind.BitCast))
                    LV(r, false)
                }

                else -> {
                    val raw = builder.temp(LowI32)
                    callRt(raw, "rt_slot_i32", listOf(v.value, ctx.oneI32))
                    borrowReceiver(v, scrutType)
                    when {
                        expr.type == SemaType.Bool -> {
                            val b = builder.temp(LowI1)
                            builder.emit(LowCast(b, raw, LowI1, LowCastKind.Trunc))
                            LV(b, false)
                        }

                        expr.type is SemaType.Bits && expr.type.width < 32 -> {
                            val r = builder.temp(ctx.lowTypeOf(expr.type))
                            builder.emit(LowCast(r, raw, ctx.lowTypeOf(expr.type), LowCastKind.Trunc))
                            LV(r, false)
                        }

                        else -> LV(raw, false)
                    }
                }
            }
        }
        // record 形态：载荷在槽 1，按 i32 读，bool 载荷截到 i1。
        val raw = builder.temp(LowI32)
        callRt(
            raw, "rt_i32_field",
            listOf(v.value, ctx.oneI32),
        )
        borrowReceiver(v, scrutType)
        if (expr.type == SemaType.Bool) {
            val b = builder.temp(LowI1)
            builder.emit(LowCast(b, raw, LowI1, LowCastKind.Trunc))
            return LV(b, false)
        }
        return LV(raw, false)
    }
    error("CoreToLow: 暂不支持该载荷读取")
}
