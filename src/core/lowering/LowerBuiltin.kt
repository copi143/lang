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
        "view" -> lowerView(args)
        "load" -> lowerAtomicLoad(args.single())
        "store" -> lowerAtomicStore(args)
        "exchange" -> lowerAtomicRmw(args, LowAtomicRmwOp.Xchg)
        "fetch_add" -> lowerAtomicRmw(args, LowAtomicRmwOp.Add)
        "fetch_sub" -> lowerAtomicRmw(args, LowAtomicRmwOp.Sub)
        "len" -> lowerLen(args.single())
        "keys" -> lowerKeys(args.single())
        "has" -> lowerHas(args)
        "array" -> lowerArrayNew(args.single(), call)
        "abs" -> lowerAbs(args.single())
        "min", "max" -> lowerMinMax(name, args)
        "substr" -> lowerSubstr(args)
        "concat" -> lowerConcat(args)
        "push" -> lowerPush(args)
        "slice" -> lowerSlice(args)
        "gather" -> lowerGather(args)
        "parse" -> lowerParseBuiltin(args.single(), call)
        // lambda(f):恒等通道。正常路径在 Desugar 已透明展开(实参直通 Core),
        // 这里是兜底——闭包实参原值直通(所有权随 LV 传递)。
        "lambda" -> lowerExpr(args.single())
        // char 就是标量值;codepoint 直接透传,chr 经运行时校验构造。
        "codepoint" -> lowerExpr(args.single())
        "chr" -> lowerChr(args.single())
        "is_ascii" -> lowerIsAscii(args.single())
        "bytes" -> lowerBytes(args.single())
        "str" -> lowerStrBuiltin(args.single())
        "syscall" -> lowerSyscall(args)
        else -> error("CoreToLow: 内建 $name 下降未实现")
    }

private fun CoreToLow.FunctionLowering.atomicTarget(arg: CoreExpr): Pair<LV, LowType.Int> {
    val atomic = arg.type as? SemaType.Ptr ?: error("CoreToLow: Atomic 接收者不是指针视图")
    check(atomic.atomic && atomic.volatile) { "CoreToLow: Atomic 必须同时携带 atomic/volatile" }
    val elemTy = ctx.lowTypeOf(atomic.elem) as? LowType.Int
        ?: error("CoreToLow: Atomic 第一版元素必须是整数")
    return lowerExpr(arg) to elemTy
}

internal fun CoreToLow.FunctionLowering.lowerAtomicLoad(arg: CoreExpr): LV {
    val (pointer, elemTy) = atomicTarget(arg)
    val result = builder.temp(elemTy)
    builder.emit(
        LowLoad(
            result, pointer.value, elemTy,
            volatile = true, atomic = LowAtomicOrdering.SeqCst,
        ),
    )
    return LV(result, false)
}

internal fun CoreToLow.FunctionLowering.lowerAtomicStore(args: List<CoreExpr>): LV {
    val (pointer, _) = atomicTarget(args[0])
    val value = lowerExpr(args[1])
    builder.emit(
        LowStore(
            pointer.value, value.value,
            volatile = true, atomic = LowAtomicOrdering.SeqCst,
        ),
    )
    return LV(LowUnitValue, false)
}

private fun CoreToLow.FunctionLowering.lowerAtomicRmw(args: List<CoreExpr>, op: LowAtomicRmwOp): LV {
    val (pointer, elemTy) = atomicTarget(args[0])
    val value = lowerExpr(args[1])
    val result = builder.temp(elemTy)
    builder.emit(
        LowAtomicRmw(
            result, op, pointer.value, value.value,
            ordering = LowAtomicOrdering.SeqCst, volatile = true,
        ),
    )
    return LV(result, false)
}

/** syscall(n, a0..a5):实参全部是 u64(Check 已收敛),直降为 LowSyscall。 */
private fun CoreToLow.FunctionLowering.lowerSyscall(args: List<CoreExpr>): LV {
    val operands = args.map { lowerExpr(it).value }
    val r = builder.temp(LowI64)
    builder.emit(LowSyscall(r, operands))
    return LV(r, false)
}

/** keys(m):键数组。标量键 → 平铺数组(盒 payload 拷出);string 键 → RT_REFS。 */
private fun CoreToLow.FunctionLowering.lowerKeys(arg: CoreExpr): LV {
    val lowered = lowerExpr(arg)
    val mapTy = arg.type as? SemaType.Map ?: error("CoreToLow: keys 的接收者不是 Map")
    val elemIsObj = mapTy.key == SemaType.Str
    val elemBytes = when (val k = mapTy.key) {
        is SemaType.Bits -> if (k.width <= 64) 8 else error("CoreToLow: 键宽 ≤64 已在 Check 限制")
        SemaType.Bool, SemaType.Tribool, SemaType.Char -> 4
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

/** same(a, b):身份同一性 = 指针相等;纯读,实参借用不消费。
 *  两侧先洗成 opaque 指针再比较:栈化绑定给出的是栈槽句柄(pointee 带 $stk 名),堆对象是
 *  Ptr(T)——类型名不同,直接送进比较会被 LowCheck 判为两侧类型不一致(此前是内部错误)。 */
private fun CoreToLow.FunctionLowering.lowerSame(args: List<CoreExpr>): LV {
    val a = lowerExpr(args[0])
    val b = lowerExpr(args[1])
    val result = builder.temp(LowI1)
    builder.emit(LowCmp(result, LowCmpPred.Eq, asOpaquePtr(a.value), asOpaquePtr(b.value)))
    return LV(result, false)
}

/** 指针值 BitCast 到 opaque(与 LowerInlineAccess 的句柄寻址同一惯例);非指针值原样返回。 */
private fun CoreToLow.FunctionLowering.asOpaquePtr(v: LowValue): LowValue {
    if (v.selfType !is LowType.Ptr) return v
    val opaque = builder.temp(LowType.Ptr(null))
    builder.emit(LowCast(opaque, v, LowType.Ptr(null), LowCastKind.BitCast))
    return opaque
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
        callRt(result, "rt_str_len", listOf(lowered.value))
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

/** array(n):元素类型经期望推断记在调用类型上（无期望时为 [i32]）。 */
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

/**
 * view(xs, n):逻辑→物理的显式物化(array-semantics.md 的唯一通道)。
 * 标量元素:连续缓冲分配 + payload 整体拷出(rtm(rt_view_of_arr)),
 * 界按实参 n 冻结;动态数组产动态界胖视图,定长产静态界瘦指针。
 * 对象元素数组:物化通道 v1 点名(对象槽的连续拷贝涉及 retain 账目)。
 */
private fun CoreToLow.FunctionLowering.lowerView(args: List<CoreExpr>): LV {
    val srcTy = args[0].type as? SemaType.Array
        ?: error("CoreToLow: view 的接收者不是数组")
    if (ctx.isObjElem(srcTy.elem)) {
        error("CoreToLow: view 暂只支持标量元素数组(对象元素的物化涉及 retain 账目,v1 点名)")
    }
    val src = lowerExpr(args[0])
    val n = lowerExpr(args[1])
    val bytes = ctx.arrayElemBytes(srcTy.elem)
    val buf = builder.temp(LowType.Ptr(null))
    callRt(buf, "rt_view_of_arr", listOf(src.value, n.value, LowConstInt(bytes.toLong(), LowI32)))
    dropOwnedTemp(src, args[0].type)
    return if (srcTy.size != null) {
        // 定长:静态界瘦指针。
        LV(buf, true)
    } else {
        // 动态:界冻结进胖视图(构造门禁:负界 trap)。
        LV(dynViewBuild(buf, n.value), true)
    }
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

/** push(a, x):拷贝追加返回新数组;对象元素入槽 retain,标量暂存栈槽后整体拷入。
 *  a 是 owned（临时/末次使用）或调用方确认旧数组随赋值覆盖不再被观察时走消费版
 *  （rt_*_push_consume）：唯一堆数组原地几何扩容，共享时克隆并释放旧引用。 */
internal fun CoreToLow.FunctionLowering.lowerPush(args: List<CoreExpr>, consumeFirst: Boolean = false): LV {
    val a = lowerExpr(args[0])
    val elem = (args[0].type as SemaType.Array).elem
    val elemTy = ctx.lowTypeOf(elem)
    val r = builder.temp(LowType.Ptr(elemTy))
    val consume = consumeFirst || a.owned
    if (ctx.isObjElem(elem)) {
        val v = lowerExpr(args[1])
        callRt(r, if (consume) "rt_push_obj_consume" else "rt_push_obj", listOf(a.value, v.value))
        if (v.owned) release(v.value, objPtr)
    } else {
        val v = lowerExpr(args[1]).value
        val cell = builder.alloca(elemTy, "push.cell")
        builder.emit(LowStore(cell, v))
        callRt(
            r,
            if (consume) "rt_push_scalar_consume" else "rt_push_scalar",
            listOf(a.value, cell, LowConstInt(ctx.arrayElemBytes(elem).toLong(), LowI32)),
        )
    }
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

/** gather(索引 ~> 数据):数组索引选择,结果长度随索引数组,越界 trap;对象元素逐槽 retain。 */
private fun CoreToLow.FunctionLowering.lowerGather(args: List<CoreExpr>): LV {
    val idx = lowerExpr(args[0])
    val data = lowerExpr(args[1])
    val elem = (args[1].type as SemaType.Array).elem
    val r = builder.temp(LowType.Ptr(ctx.lowTypeOf(elem)))
    if (ctx.isObjElem(elem)) {
        callRt(r, "rt_gather_obj_arrays", listOf(data.value, idx.value))
    } else {
        callRt(
            r, "rt_gather_arrays",
            listOf(data.value, idx.value, LowConstInt(ctx.arrayElemBytes(elem).toLong(), LowI32))
        )
    }
    if (idx.owned) release(idx.value, objPtr)
    if (data.owned) release(data.value, objPtr)
    return LV(r, true)
}

/**
 * parse(s):严格十进制解析 → i32 or ParseErr;Result 菱形见
 * [buildResultDiamond]。失败构造 invalid(flat tag 0)。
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
    val result = buildResultDiamond(slot, resultType, ok, "parse",
        ok = {
            val v = builder.temp(LowI32)
            builder.emit(LowLoad(v, outSlot, LowI32))
            LV(v, false) to SemaType.I32
        },
        // 失败构造 invalid(flat tag 0)。
        err = { LV(LowConstInt(0, LowI32), false) to SemaType.Variant(lumos.builtin.BuiltinErrors.PARSE) },
    )
    return LV(result, true)
}

/** str(char) / str([i32]);string 恒等直通(else 分支)。 */
private fun CoreToLow.FunctionLowering.lowerStrBuiltin(arg: CoreExpr): LV {
    val a = lowerExpr(arg)
    val t = arg.type
    val result = builder.temp(objPtr)
    when (t) {
        SemaType.Char -> callRt(result, "rt_str_from_char", listOf(a.value))

        SemaType.Array(SemaType.I32) -> callRt(result, "rt_str_from_bytes", listOf(a.value))

        else -> return lowerExpr(arg)
    }
    if (a.owned) release(a.value, ctx.lowTypeOf(t))
    return LV(result, true)
}

internal fun CoreToLow.FunctionLowering.printTarget(ty: SemaType): String = when {
    // 目标函数的参数类型必须与 widenedForPrint 实际送出的宽度一致:
    // - 窄整(<32)在实参侧按符号性扩展到 i32,不论符号都走 i32 通道(无符号零扩展后 < 2^31);
    // - i32 同上;
    // - 33..63 位在实参侧扩展到 i64,不论符号都走 i64 通道——无符号零扩展后必然 < 2^63,
    //   按有符号打印也是对的。此前无符号的 48 位被选到期望 i48 的 __print_bits48_u,
    //   调用处 LowCheck 内部错误(期望 Int(48),实际 Int(64));
    // - i64 原宽即 i64,同走 i64 通道;
    // - u32 此前落进「<= 32」的 i32 通道,4294967295 打印成 -1;u64 与 >64 位、u32 走
    //   编译器按需生成的 __print_bits 系列(u64 的 ≥2^63 值经 i64 通道会按补码误打印——
    //   曾经的已知边界,现已路由到生成器)。
    ty is SemaType.Bits && ty.arith != NumArith.Float &&
        (ty.width < 32 || (ty.width == 32 && ty.arith == NumArith.Signed)) -> "rt_print_i32"
    ty is SemaType.Bits && ty.arith != NumArith.Float &&
        (ty.width in 33..63 || (ty.width == 64 && ty.arith == NumArith.Signed)) -> "rt_print_i64"
    ty is SemaType.Bits && ty.arith != NumArith.Float -> bitsPrintName(ty)
    ty is SemaType.Bits -> "lm_f64_g6"
    ty == SemaType.Bool -> "rt_print_bool"
    ty == SemaType.Tribool -> "rt_print_tribool"
    ty == SemaType.Char -> "rt_print_char"
    ty == SemaType.Str -> "rt_print_str"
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

        // 浮点打印统一 f64 通道:f16/f32 扩展、f128 截断(打印按 f64 精度,
        // printf 无 half/fp128 格式支持)。
        argTy.arith == NumArith.Float && argTy.width != 64 -> {
            val wide = builder.temp(LowF64)
            val kind = if (argTy.width < 64) LowCastKind.FpExt else LowCastKind.FpTrunc
            builder.emit(LowCast(wide, v, LowF64, kind))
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
