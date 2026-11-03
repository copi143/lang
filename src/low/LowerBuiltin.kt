package lang.low

/**
 * 内建函数下降（FunctionLowering 扩展）：print / len / array / chr / bytes 等
 * 到 rt_* 运行时函数（签名表见 CoreToLow.rtSigs）。程序级状态经 `ctx` 访问。
 */


import lang.ast.low.*
import lang.ast.SemaType
import lang.ast.NumArith
import lang.ast.core.*
import lang.ast.core.CoreCallExpr

/** 内建下降：按实参类型分派到运行时函数；`rt_*` 的声明由 LowToLlvm 负责。 */
internal fun CoreToLow.FunctionLowering.lowerBuiltin(name: String, args: List<CoreExpr>, call: CoreCallExpr): LV {
    when (name) {
        "print" -> {
            val arg = args.single()
            val lowered = lowerExpr(arg)
            // 窄整实参按符号性扩展到 i32、f32 经 FpExt 到 f64(rt print 的 ABI)。
            val argTy = arg.type
            var value = lowered.value
            if (argTy is SemaType.Bits && lowered.value is LowValue) {
                if (argTy.arith != NumArith.Float && argTy.width < 32) {
                    val wide = builder.temp(LowI32)
                    val kind = if (argTy.arith == NumArith.Unsigned) LowCastKind.ZExt else LowCastKind.SExt
                    builder.emit(LowCast(wide, lowered.value, LowI32, kind))
                    value = wide
                } else if (argTy.arith == NumArith.Float && argTy.width == 32) {
                    val wide = builder.temp(LowF64)
                    builder.emit(LowCast(wide, lowered.value, LowF64, LowCastKind.FpExt))
                    value = wide
                }
            }
            callRt(null, printTarget(arg.type), listOf(value))
            if (lowered.owned) release(lowered.value, ctx.lowTypeOf(arg.type))
            return LV(LowUnitValue, false)
        }

        "len" -> {
            val arg = args.single()
            val lowered = lowerExpr(arg)
            // string 的 len 是标量数（线性扫描），数组是元素个数（按元素尺寸换算）。
            val result = builder.temp(LowI32)
            if (arg.type == SemaType.Str) {
                builder.emit(
                    LowCall(result, LowFuncRef("rt_str_len", LowType.Func(listOf(LowType.Ptr(null)), LowI32)), listOf(lowered.value)),
                )
            } else {
                callRt(result, "rt_len_es", listOf(lowered.value, LowConstInt(ctx.arrayElemBytes((arg.type as SemaType.Array).elem).toLong(), LowI32)))
            }
            if (lowered.owned) release(lowered.value, ctx.lowTypeOf(arg.type))
            return LV(result, false)
        }

        "array" -> {
            val lowered = lowerExpr(args.single())
            // 元素类型经期望推断记在调用类型上（无期望时为 []i32）。
            val elem = (call.type as? SemaType.Array)?.elem ?: SemaType.I32
            val elemTy = ctx.lowTypeOf(elem)
            val result = builder.temp(LowType.Ptr(elemTy))
            callRt(result, "rt_new_array", listOf(lowered.value, LowConstInt(ctx.arrayElemBytes(elem).toLong(), LowI32)))
            if (lowered.owned) release(lowered.value, ctx.lowTypeOf(args.single().type))
            return LV(result, true)
        }

        // char 就是标量值；codepoint 直接透传，chr 经运行时校验构造。
        "codepoint" -> return lowerExpr(args.single())

        "chr" -> {
            val lowered = lowerExpr(args.single())
            val result = builder.temp(LowI32)
            callRt(result, "rt_chr", listOf(lowered.value))
            if (lowered.owned) release(lowered.value, ctx.lowTypeOf(args.single().type))
            return LV(result, false)
        }

        "is_ascii" -> {
            val c = lowerExpr(args.single())
            val result = builder.temp(LowI1)
            builder.emit(
                LowCmp(result, LowCmpPred.Ule, c.value, LowConstInt(0x7FL, LowI32)),
            )
            return LV(result, false)
        }

        "bytes" -> {
            val lowered = lowerExpr(args.single())
            val result = builder.temp(objPtr)
            callRt(result, "rt_bytes", listOf(lowered.value))
            if (lowered.owned) release(lowered.value, ctx.lowTypeOf(args.single().type))
            return LV(result, true)
        }

        "str" -> {
            // str(char) / str([]i32) / str(name)；char 与字节按运行时函数构造。
            val a = lowerExpr(args.single())
            val t = args.single().type
            val result = builder.temp(objPtr)
            when (t) {
                SemaType.Char -> callRt(
                    result, "rt_str_from_char",
                    listOf(a.value),
                )

                SemaType.Array(SemaType.I32) -> callRt(
                    result, "rt_str_from_bytes",
                    listOf(a.value),
                )

                SemaType.Name -> {
                    val bytes = builder.temp(objPtr)
                    callRt(bytes, "rt_str_from_cstr", listOf(a.value))
                    return LV(bytes, true)
                }

                else -> return lowerExpr(args.single())
            }
            if (a.owned) release(a.value, ctx.lowTypeOf(t))
            return LV(result, true)
        }

        else -> error("CoreToLow: 内建 $name 下降未实现")
    }
}


internal fun CoreToLow.FunctionLowering.printTarget(ty: SemaType): String = when {
    // 窄整已在实参侧提升;64 位(含 u64,超 i63 的打印精度是已知边界)走 i64 通道。
    ty is SemaType.Bits && ty.arith != NumArith.Float && ty.width <= 32 -> "rt_print_i32"
    ty is SemaType.Bits && ty.arith != NumArith.Float -> "rt_print_i64"
    ty is SemaType.Bits -> "rt_print_f64"
    ty == SemaType.Bool -> "rt_print_bool"
    ty == SemaType.Char -> "rt_print_char"
    ty == SemaType.Str -> "rt_print_str"
    ty == SemaType.Name -> "rt_print_cstr"
    else -> error("CoreToLow: print 不支持 ${ty}")
}


internal fun CoreToLow.FunctionLowering.callRt(result: LowTemp?, name: String, args: List<LowValue>): LowValue {
    builder.emit(LowCall(result, LowFuncRef(name, ctx.rtSigs.getValue(name)), args))
    return result ?: LowUnitValue
}
