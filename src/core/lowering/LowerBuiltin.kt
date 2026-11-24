package lumos.core.lowering

/**
 * 内建函数下降（FunctionLowering 扩展）：print / len / array / chr / bytes 等
 * 到 rt_* 运行时函数（签名表见 CoreToLow.rtSigs）。程序级状态经 `ctx` 访问。
 */

import lumos.ast.NumArith
import lumos.ast.signedness
import lumos.ast.SemaType
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreExpr
import lumos.ast.low.*

/** 内建下降：按实参类型分派到运行时函数；`rt_*` 的声明由 LowToLlvm 负责。 */
/**
 * 内建函数下降入口：纯分派表；各内建的实现是本文件的私有扩展
 * (lowerXxx 系列，与被取代前的内联分支一一对应)。
 */
internal fun CoreToLow.FunctionLowering.lowerBuiltin(name: String, args: List<CoreExpr>, call: CoreCallExpr): LV =
    when (name) {
        "print" -> lowerPrint(args.single())
        "same" -> lowerSame(args)
        "len" -> lowerLen(args.single())
        "keys" -> lowerKeys(args.single())
        "has" -> lowerHas(args)
        "array" -> lowerArrayNew(args.single(), call)
        "abs" -> lowerAbs(args.single())
        "min", "max" -> lowerMinMax(name, args)
        "substr" -> lowerSubstr(args)
        "concat" -> lowerConcat(args)
        "upper", "lower", "trim" -> lowerStrTransform(name, args.single())
        "starts_with", "ends_with" -> lowerStrPredicate(name, args)
        "push" -> lowerPush(args)
        "find", "contains" -> lowerFindContains(name, args)
        "slice" -> lowerSlice(args)
        "parse" -> lowerParseBuiltin(args.single(), call)
        // char 就是标量值;codepoint 直接透传,chr 经运行时校验构造。
        "codepoint" -> lowerExpr(args.single())
        "chr" -> lowerChr(args.single())
        "is_ascii" -> lowerIsAscii(args.single())
        "bytes" -> lowerBytes(args.single())
        "str" -> lowerStrBuiltin(args.single())
        else -> error("CoreToLow: 内建 $name 下降未实现")
    }

/** keys(m):键数组。标量键 → 平铺数组(盒 payload 拷出);string 键 → RT_REFS。 */
private fun CoreToLow.FunctionLowering.lowerKeys(arg: CoreExpr): LV {
    val lowered = lowerExpr(arg)
    val mapTy = arg.type as? SemaType.Map ?: error("CoreToLow: keys 的接收者不是 Map")
    val elemIsObj = mapTy.key == SemaType.Str
    val elemBytes = when (val k = mapTy.key) {
        is SemaType.Bits -> if (k.width <= 64) 8 else error("CoreToLow: 键宽 ≤64 已在 Check 限制")
        SemaType.Bool, SemaType.Char -> 4
        else -> 8
    }
    val t = builder.temp(objPtr)
    callRt(
        t, "rt_map_keys",
        listOf(lowered.value, LowConstInt(if (elemIsObj) 1L else 0L, LowI32), LowConstInt(elemBytes.toLong(), LowI32)),
    )
    if (lowered.owned) release(lowered.value, objPtr)
    return LV(t, true)
}

/** has(m, k):成员判定。 */
private fun CoreToLow.FunctionLowering.lowerHas(args: List<CoreExpr>): LV {
    val m = lowerExpr(args[0])
    val keyObj = boxKey(lowerExpr(args[1]), (args[0].type as? SemaType.Map ?: error("CoreToLow: has 接收者不是 Map")).key)
    val result = builder.temp(LowI32)
    callRt(result, "rt_map_has", listOf(m.value, keyObj.value))
    if (m.owned) release(m.value, objPtr)
    if (keyObj.owned) release(keyObj.value, objPtr)
    val b = builder.temp(LowI1)
    builder.emit(LowCmp(b, LowCmpPred.Ne, result, LowConstInt(0, LowI32)))
    return LV(b, false)
}

/** same(a, b):身份同一性 = 指针相等;纯读,实参借用不消费。 */
private fun CoreToLow.FunctionLowering.lowerSame(args: List<CoreExpr>): LV {
    val a = lowerExpr(args[0])
    val b = lowerExpr(args[1])
    val result = builder.temp(LowI1)
    builder.emit(LowCmp(result, LowCmpPred.Eq, a.value, b.value))
    return LV(result, false)
}

/** print:按打印宽度族换算后走 rt;实参归自己所有,印完释放。 */
private fun CoreToLow.FunctionLowering.lowerPrint(arg: CoreExpr): LV {
    val lowered = lowerExpr(arg)
    val value = widenedForPrint(lowered.value, arg.type)
    callPrint(value, arg.type)
    if (lowered.owned) release(lowered.value, ctx.lowTypeOf(arg.type))
    return LV(LowUnitValue, false)
}

/** abs:浮点走 rt_fabs;整数 x < 0 ? -x : x(符号性无碍,补码取负)。 */
private fun CoreToLow.FunctionLowering.lowerAbs(arg: CoreExpr): LV {
    val x = lowerExpr(arg)
    val t = arg.type as SemaType.Bits
    if (t.arith == NumArith.Float) {
        val r = builder.temp(ctx.lowTypeOf(t))
        callRt(r, "rt_fabs", listOf(x.value))
        return LV(r, false)
    }
    val ty = ctx.lowTypeOf(t)
    val neg = builder.temp(ty)
    builder.emit(LowBin(neg, LowBinOp.Sub, zeroValue(ty), x.value))
    val cond = builder.temp(LowI1)
    builder.emit(LowCmp(cond, LowCmpPred.lt(t.signedness), x.value, zeroValue(ty)))
    val r = builder.temp(ty)
    builder.emit(LowSelect(r, cond, neg, x.value))
    return LV(r, false)
}

/** min/max:统一比较 a < b,min 取 a 侧,max 取 b 侧(相等时任取,结果一致)。 */
private fun CoreToLow.FunctionLowering.lowerMinMax(name: String, args: List<CoreExpr>): LV {
    val a = lowerExpr(args[0])
    val b = lowerExpr(args[1])
    val t = args[0].type as SemaType.Bits
    val ty = ctx.lowTypeOf(t)
    val cond = builder.temp(LowI1)
    builder.emit(LowCmp(cond, LowCmpPred.lt(t.signedness), a.value, b.value))
    val r = builder.temp(ty)
    builder.emit(LowSelect(r, cond, if (name == "min") a.value else b.value, if (name == "min") b.value else a.value))
    return LV(r, false)
}

/** substr(s, start, len):rt 生成新串(owned),源串按所有权释放。 */
private fun CoreToLow.FunctionLowering.lowerSubstr(args: List<CoreExpr>): LV {
    val s = lowerExpr(args[0])
    val start = lowerExpr(args[1]).value
    val len = lowerExpr(args[2]).value
    val r = builder.temp(objPtr)
    callRt(r, "rt_sub_str", listOf(s.value, start, len))
    if (s.owned) release(s.value, objPtr)
    return LV(r, true)
}

/** upper/lower/trim:同族 rt 变换(upper_str/lower_str/trim_str),产新串。 */
private fun CoreToLow.FunctionLowering.lowerStrTransform(name: String, arg: CoreExpr): LV {
    val src = lowerExpr(arg)
    val r = builder.temp(objPtr)
    callRt(r, "rt_${name}_str", listOf(src.value))
    if (src.owned) release(src.value, objPtr)
    return LV(r, true)
}

/** starts_with/ends_with:rt 返回 i32 判定,转 bool。 */
private fun CoreToLow.FunctionLowering.lowerStrPredicate(name: String, args: List<CoreExpr>): LV {
    val a = lowerExpr(args[0])
    val b = lowerExpr(args[1])
    val raw = builder.temp(LowI32)
    callRt(raw, "rt_$name", listOf(a.value, b.value))
    if (a.owned) release(a.value, objPtr)
    if (b.owned) release(b.value, objPtr)
    val r = builder.temp(LowI1)
    builder.emit(LowCmp(r, LowCmpPred.Ne, raw, LowConstInt(0, LowI32)))
    return LV(r, false)
}

/** find/contains:rt_find_str 返回首个码点位置(未找到 -1);contains 即 pos >= 0。 */
private fun CoreToLow.FunctionLowering.lowerFindContains(name: String, args: List<CoreExpr>): LV {
    val a = lowerExpr(args[0])
    val b = lowerExpr(args[1])
    val pos = builder.temp(LowI32)
    callRt(pos, "rt_find_str", listOf(a.value, b.value))
    if (a.owned) release(a.value, objPtr)
    if (b.owned) release(b.value, objPtr)
    if (name == "find") return LV(pos, false)
    val r = builder.temp(LowI1)
    builder.emit(LowCmp(r, LowCmpPred.Sge, pos, LowConstInt(0, LowI32)))
    return LV(r, false)
}

/** chr:经运行时校验码点合法性后构造 char 标量值。 */
private fun CoreToLow.FunctionLowering.lowerChr(arg: CoreExpr): LV {
    val lowered = lowerExpr(arg)
    val result = builder.temp(LowI32)
    callRt(result, "rt_chr", listOf(lowered.value))
    if (lowered.owned) release(lowered.value, ctx.lowTypeOf(arg.type))
    return LV(result, false)
}

/** is_ascii:码点值 <= 0x7F。 */
private fun CoreToLow.FunctionLowering.lowerIsAscii(arg: CoreExpr): LV {
    val c = lowerExpr(arg)
    val result = builder.temp(LowI1)
    builder.emit(LowCmp(result, LowCmpPred.Ule, c.value, LowConstInt(0x7FL, LowI32)))
    return LV(result, false)
}

/** bytes:串转字节只读视图(rt_bytes),owned。 */
private fun CoreToLow.FunctionLowering.lowerBytes(arg: CoreExpr): LV {
    val lowered = lowerExpr(arg)
    val result = builder.temp(objPtr)
    callRt(result, "rt_bytes", listOf(lowered.value))
    if (lowered.owned) release(lowered.value, ctx.lowTypeOf(arg.type))
    return LV(result, true)
}

/** len:string 是标量数（线性扫描），数组是元素个数（按元素尺寸换算）。 */
private fun CoreToLow.FunctionLowering.lowerLen(arg: CoreExpr): LV {
    // 定长数组的 len 是编译期常量,直接折叠。
    (arg.type as? SemaType.Array)?.size?.let { n ->
        return LV(LowConstInt(n.toLong(), LowI32), false)
    }
    val lowered = lowerExpr(arg)
    val result = builder.temp(LowI32)
    if (arg.type is SemaType.Map) {
        callRt(result, "rt_map_len", listOf(lowered.value))
        if (lowered.owned) release(lowered.value, objPtr)
        return LV(result, false)
    }
    if (arg.type == SemaType.Str) {
        builder.emit(
            LowCall(
                result,
                LowFuncRef("rt_str_len", LowType.Func(listOf(LowType.Ptr(null)), LowI32)),
                listOf(lowered.value)
            ),
        )
    } else {
        callRt(
            result,
            "rt_len_es",
            listOf(
                lowered.value,
                LowConstInt(ctx.arrayElemBytes((arg.type as SemaType.Array).elem).toLong(), LowI32)
            )
        )
    }
    if (lowered.owned) release(lowered.value, ctx.lowTypeOf(arg.type))
    return LV(result, false)
}

/** array(n):元素类型经期望推断记在调用类型上（无期望时为 []i32）。 */
private fun CoreToLow.FunctionLowering.lowerArrayNew(arg: CoreExpr, call: CoreCallExpr): LV {
    val lowered = lowerExpr(arg)
    val elem = (call.type as? SemaType.Array)?.elem ?: SemaType.I32
    val elemTy = ctx.lowTypeOf(elem)
    val result = builder.temp(LowType.Ptr(elemTy))
    if (ctx.isObjElem(elem)) {
        // 对象元素:引用追踪的 Obj* 槽数组,零值槽为 NULL。
        callRt(result, "rt_new_obj_array", listOf(lowered.value))
    } else {
        callRt(result, "rt_new_array", listOf(lowered.value, LowConstInt(ctx.arrayElemBytes(elem).toLong(), LowI32)))
    }
    if (lowered.owned) release(lowered.value, ctx.lowTypeOf(arg.type))
    return LV(result, true)
}

/** concat(a, b):对象元素逐槽 retain,标量平铺拼接。 */
private fun CoreToLow.FunctionLowering.lowerConcat(args: List<CoreExpr>): LV {
    val a = lowerExpr(args[0])
    val b = lowerExpr(args[1])
    val elem = (args[0].type as SemaType.Array).elem
    val r = builder.temp(LowType.Ptr(ctx.lowTypeOf(elem)))
    if (ctx.isObjElem(elem)) {
        callRt(r, "rt_cat_obj_arrays", listOf(a.value, b.value))
    } else {
        callRt(r, "rt_cat_arrays", listOf(a.value, b.value, LowConstInt(ctx.arrayElemBytes(elem).toLong(), LowI32)))
    }
    if (a.owned) release(a.value, objPtr)
    if (b.owned) release(b.value, objPtr)
    return LV(r, true)
}

/** push(a, x):拷贝追加返回新数组;对象元素入槽 retain,标量暂存栈槽后整体拷入。 */
private fun CoreToLow.FunctionLowering.lowerPush(args: List<CoreExpr>): LV {
    val a = lowerExpr(args[0])
    val elem = (args[0].type as SemaType.Array).elem
    val elemTy = ctx.lowTypeOf(elem)
    val r = builder.temp(LowType.Ptr(elemTy))
    if (ctx.isObjElem(elem)) {
        val v = lowerExpr(args[1])
        callRt(r, "rt_push_obj", listOf(a.value, v.value))
        if (v.owned) release(v.value, objPtr)
    } else {
        val v = lowerExpr(args[1]).value
        val cell = builder.alloca(elemTy, "push.cell")
        builder.emit(LowStore(cell, v))
        callRt(r, "rt_push_scalar", listOf(a.value, cell, LowConstInt(ctx.arrayElemBytes(elem).toLong(), LowI32)))
    }
    if (a.owned) release(a.value, objPtr)
    return LV(r, true)
}

/** slice(a, start, len):拷贝切片,越界 trap;对象元素逐槽 retain。 */
private fun CoreToLow.FunctionLowering.lowerSlice(args: List<CoreExpr>): LV {
    val a = lowerExpr(args[0])
    val start = lowerExpr(args[1]).value
    val len = lowerExpr(args[2]).value
    val elem = (args[0].type as SemaType.Array).elem
    val r = builder.temp(LowType.Ptr(ctx.lowTypeOf(elem)))
    if (ctx.isObjElem(elem)) {
        callRt(r, "rt_slice_obj_arrays", listOf(a.value, start, len))
    } else {
        callRt(
            r, "rt_slice_arrays",
            listOf(a.value, start, len, LowConstInt(ctx.arrayElemBytes(elem).toLong(), LowI32))
        )
    }
    if (a.owned) release(a.value, objPtr)
    return LV(r, true)
}

/**
 * parse(s):严格十进制解析 → i32 or ParseErr。ok/err 槽模式(与 as? 同款):
 * alloca 前置、release 先于 terminate、i32 结果窄化为 i1 分支条件;
 * 失败构造 invalid(flat tag 0)。
 */
private fun CoreToLow.FunctionLowering.lowerParseBuiltin(arg: CoreExpr, call: CoreCallExpr): LV {
    val src = lowerExpr(arg)
    val resultType = ctx.lowTypeOf(call.type) as LowType.Result
    val outSlot = builder.alloca(LowI32, "parse.out")
    val slot = builder.alloca(resultType, "parse.result")
    val okRaw = builder.temp(LowI32)
    callRt(okRaw, "rt_parse_i32_str", listOf(src.value, outSlot))
    if (src.owned) release(src.value, objPtr)
    val ok = builder.temp(LowI1)
    builder.emit(LowCmp(ok, LowCmpPred.Ne, okRaw, LowConstInt(0, LowI32)))
    val okBB = builder.newLabel("parse.ok")
    val errBB = builder.newLabel("parse.err")
    val endBB = builder.newLabel("parse.end")
    builder.terminate(LowCondBr(ok, okBB, emptyList(), errBB, emptyList()))
    builder.position(okBB)
    val v = builder.temp(LowI32)
    builder.emit(LowLoad(v, outSlot, LowI32))
    val okRes = buildResult(resultType, true, LV(v, false), SemaType.I32)
    builder.emit(LowStore(slot, okRes))
    builder.terminate(LowBr(endBB, emptyList()))
    builder.position(errBB)
    val errRes = buildResult(
        resultType, false, LV(LowConstInt(0, LowI32), false), SemaType.Variant("ParseErr")
    )
    builder.emit(LowStore(slot, errRes))
    builder.terminate(LowBr(endBB, emptyList()))
    builder.position(endBB)
    val result = builder.temp(resultType)
    builder.emit(LowLoad(result, slot, resultType))
    return LV(result, true)
}

/** str(char) / str([]i32) / str(name)。 */
private fun CoreToLow.FunctionLowering.lowerStrBuiltin(arg: CoreExpr): LV {
    val a = lowerExpr(arg)
    val t = arg.type
    val result = builder.temp(objPtr)
    when (t) {
        SemaType.Char -> callRt(result, "rt_str_from_char", listOf(a.value))

        SemaType.Array(SemaType.I32) -> callRt(result, "rt_str_from_bytes", listOf(a.value))

        SemaType.Name -> {
            val bytes = builder.temp(objPtr)
            callRt(bytes, "rt_str_from_cstr", listOf(a.value))
            return LV(bytes, true)
        }

        else -> return lowerExpr(arg)
    }
    if (a.owned) release(a.value, ctx.lowTypeOf(t))
    return LV(result, true)
}

internal fun CoreToLow.FunctionLowering.printTarget(ty: SemaType): String = when {
    // 窄整已在实参侧提升;33..64 位有符号经 i64 通道;
    // u64 与 >64 位走编译器按需生成的 __print_bits 系列(u64 的 ≥2^63 值
    // 经 i64 通道会按补码误打印——曾经的已知边界,现已路由到生成器)。
    ty is SemaType.Bits && ty.arith != NumArith.Float && ty.width <= 32 -> "rt_print_i32"
    ty is SemaType.Bits && ty.arith == NumArith.Signed && ty.width <= 64 -> "rt_print_i64"
    ty is SemaType.Bits && ty.arith != NumArith.Float -> bitsPrintName(ty)
    ty is SemaType.Bits -> "rt_print_f64"
    ty == SemaType.Bool -> "rt_print_bool"
    ty == SemaType.Char -> "rt_print_char"
    ty == SemaType.Str -> "rt_print_str"
    ty == SemaType.Name -> "rt_print_cstr"
    else -> error("CoreToLow: print 不支持 $ty")
}

/** 宽整数打印函数名（emitter 扫描到此前缀时生成定义）：__print_bits{N}_{s|u}。 */
internal fun bitsPrintName(ty: SemaType.Bits): String =
    "__print_bits${ty.width}_${if (ty.arith == NumArith.Unsigned) "u" else "s"}"

/**
 * print 实参的通道适配：窄整(<=32)按 arith 扩展到 i32、f32 经 FpExt 到 f64、
 * 33..64 位整数扩展/透传到 i64(ABI 通道),>64 位保持原宽(由生成的打印函数接)。
 */
internal fun CoreToLow.FunctionLowering.widenedForPrint(v: LowValue, ty: SemaType): LowValue {
    // bool 不是 Bits:表示是 LowI1,入参前按 i32 加宽(与 struct 字段入槽同款)。
    if (ty == SemaType.Bool) return widenBoolToI32(v)
    val argTy = ty as? SemaType.Bits ?: return v
    return when {
        argTy.arith != NumArith.Float && argTy.width < 32 -> {
            val wide = builder.temp(LowI32)
            val kind = if (argTy.arith == NumArith.Unsigned) LowCastKind.ZExt else LowCastKind.SExt
            builder.emit(LowCast(wide, v, LowI32, kind))
            wide
        }

        argTy.arith != NumArith.Float && argTy.width > 32 && argTy.width < 64 -> {
            val wide = builder.temp(LowI64)
            val kind = if (argTy.arith == NumArith.Unsigned) LowCastKind.ZExt else LowCastKind.SExt
            builder.emit(LowCast(wide, v, LowI64, kind))
            wide
        }

        argTy.arith == NumArith.Float && argTy.width == 32 -> {
            val wide = builder.temp(LowF64)
            builder.emit(LowCast(wide, v, LowF64, LowCastKind.FpExt))
            wide
        }

        else -> v
    }
}

/** print 调用：生成函数带 iN 参数签名(rt 签名表之外的动态签名)。 */
internal fun CoreToLow.FunctionLowering.callPrint(v: LowValue, ty: SemaType) {
    val target = printTarget(ty)
    if (target.startsWith("__print_bits")) {
        val argTy = ty as SemaType.Bits
        val sig = LowType.Func(listOf(LowType.Int(argTy.width)), null)
        builder.emit(LowCall(null, LowFuncRef(target, sig), listOf(v)))
    } else {
        callRt(null, target, listOf(v))
    }
}

internal fun CoreToLow.FunctionLowering.callRt(result: LowTemp?, name: String, args: List<LowValue>): LowValue {
    builder.emit(LowCall(result, LowFuncRef(name, ctx.rtSigs.getValue(name)), args))
    return result ?: LowUnitValue
}
