package lumos.low

import lumos.ast.DynBound
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.viewArray
import lumos.ast.core.CoreFunction
import lumos.ast.low.LowType
import lumos.core.lowering.CoreToLow

/**
 * ffi ABI 分类与展开计划。三个目标 ABI:
 *
 * **SysV x86-64**(amd64 与,暂时,arm64 复用):
 * - 结构 ≤16 字节:按 8 字节块分类,块内有整型叶子即 INTEGER,否则 SSE;
 * - INTEGER 单块结构 → i(8×结构字节数)({char×5} → i40,{int;char} size 8 → i64);
 * - 多块 → 逐块 i(8×块内叶子末端-块起点)({int,int,int} → (i64,i32));
 * - SSE 块:单 double → double;末块单 float → float;两 float 同块 → double(位等价
 *   于 <2 x float>,寄存器内容一致);
 * - >16 字节 → byval 内存传递;返回 >16 字节 → sret 隐藏指针;
 * - 返回 ≤16 字节:单块裸类型,两块字面结构体 {t0,t1}(rax/rdx、xmm0/xmm1)。
 *
 * **i386 cdecl**:所有聚合参数一律 byval(实参在栈上,调用方拷贝);
 * 返回 ≤4 字节 → eax(iN 裸返回);5–8 字节 → edx:eax(i64);>8 字节 → sret。
 *
 * **AAPCS soft(thumbv7m,无 FPU)**:≤4 字节聚合 → rN(Int(size*8) 裸值);
 * 5–8 字节 → rN:rN+1 偶数对(i64,bit 精确);>8 字节 → byval。
 * 返回对称:≤4 → r0,5–8 → r0:r1,>8 → sret。64 位标量入 r 对由 LLVM 自行对齐。
 */

/** ffi 八字节分类块。loadAsInt:载荷按 i64 读入再 BitCast 到 lowTy(两 float 同块的 double 形态)。 */
data class FfiChunk(val isInt: Boolean, val lowTy: LowType, val offset: Int, val loadAsInt: Boolean = false)

/** ffi 参数传递计划。viewOf 非空表示实参是普通 struct(托管 Obj*),需先物化 C 视图。
 *  dynViewBound 非空表示参数是动态界视图 [[n]T]:ABI 是瘦指针,实参取视图地址分量,
 *  界(值=n 号参数)与视图实际界的适配检查在调用边界发运行期 trap。 */
data class FfiArgPlan(
    val byval: Boolean,
    val chunks: List<FfiChunk>,
    val viewOf: String?,
    val dynViewBound: Int? = null,
) {
    internal companion object {
        val SCALAR = FfiArgPlan(byval = false, chunks = emptyList(), viewOf = null)
    }
}

/** ffi 返回计划。materializeOf 非空表示结果需物化回普通 struct(托管记录);
 *  ffiOf 非空表示返回的是 ffi struct(块需落入 C 内存并重解释为其指针);
 *  dynViewBound 非空表示返回动态界视图:ABI 返回瘦指针,界取 n 号参数在
 *  调用边界构造胖视图。 */
data class FfiRetPlan(
    val sret: Boolean,
    val chunks: List<FfiChunk>,
    val materializeOf: String?,
    val ffiOf: String? = null,
    val dynViewBound: Int? = null,
)

/** ffi 函数完整签名计划(与 Core 参数同序)。 */
data class FfiSigPlan(
    val args: List<FfiArgPlan>,
    val ret: FfiRetPlan,
)

/** C 布局扁平标量叶子(SysV 分类输入)。 */
data class FfiLeaf(val offset: Int, val size: Int, val isFloat: Boolean)

/** SysV 块化:≤16 字节结构 → 每块 (是否整型, 寄存器类型, 偏移);>16 字节 → null(MEMORY)。 */
fun CoreToLow.ffiClassifyChunks(size: Int, leaves: List<FfiLeaf>): List<FfiChunk>? {
    if (size !in 1..16) return null
    val nChunks = (size + 7) / 8
    val chunks = mutableListOf<FfiChunk>()
    for (c in 0 until nChunks) {
        val lo = c * 8
        val inChunk = leaves.filter { it.offset < lo + 8 && it.offset + it.size > lo }
        if (inChunk.isEmpty()) return null
        val isInt = inChunk.any { !it.isFloat }
        var loadAsInt = false
        val lowTy: LowType = if (isInt) {
            val used = if (nChunks == 1) size else (inChunk.maxOf { it.offset + it.size } - lo)
            LowType.Int(used * 8)
        } else {
            val floats = inChunk.filter { it.isFloat }
            when (floats.size) {
                1 if floats[0].size == 8 -> LowType.Float(64)
                1 if lo + 4 >= size -> LowType.Float(32)
                else -> {
                    // 两 float 同块:double 位等价于 <2 x float>(寄存器内容一致)。
                    loadAsInt = true
                    LowType.Float(64)
                }
            }
        }
        chunks += FfiChunk(isInt, lowTy, lo, loadAsInt)
    }
    return chunks
}

/** 聚合类型的扁平叶子(递归展开嵌套)。 */
fun CoreToLow.ffiLeavesOf(sema: SemaType, base: Int, out: MutableList<FfiLeaf>): Unit = when (sema) {
    SemaType.Bool -> out += FfiLeaf(base, 1, false)
    is SemaType.Bits if sema.arith == NumArith.Float -> out += FfiLeaf(base, sema.width / 8, true)
    is SemaType.Bits -> out += FfiLeaf(base, sema.width / 8, false)
    is SemaType.FfiStruct -> {
        val slots = ffiFieldLayouts.getValue(sema.name)
        val decl = ffiStructDecls.getValue(sema.name)
        decl.fields.forEachIndexed { i, f ->
            ffiLeavesOf(f.sema ?: SemaType.Error, base + slots[i].first, out)
        }
    }

    is SemaType.Struct -> {
        // 普通 struct 视图:扁平 C 字段按视图布局展开。
        var off = base
        for ((bytes, align, lowTy) in ffiViewFlatFields(sema.name)) {
            off = (off + align - 1) / align * align
            out += FfiLeaf(off, bytes, lowTy is LowType.Float)
            off += bytes
        }
    }

    else -> error("FfiAbi: 聚合参数域外的类型 $sema")
}

/** 聚合参数的 C 视图 Low 类型(物化 alloca 的类型)。 */
fun CoreToLow.ffiViewLowType(sema: SemaType): LowType = when (sema) {
    is SemaType.FfiStruct -> ffiStructTypes.getValue(sema.name)
    is SemaType.Struct -> {
        val flat = ffiViewFlatFields(sema.name)
        var cursor = 0
        var maxAlign = 1
        val lowFields = mutableListOf<LowType>()
        for ((bytes, align, lowTy) in flat) {
            cursor = (cursor + align - 1) / align * align
            lowFields += lowTy
            cursor += bytes
            if (align > maxAlign) maxAlign = align
        }
        LowType.Struct("${sema.name}.view", lowFields)
    }

    else -> error("FfiAbi: 聚合类型 $sema")
}

/** 聚合类型的 C 尺寸。 */
fun CoreToLow.ffiAggregateSize(sema: SemaType): Int = when (sema) {
    is SemaType.FfiStruct -> ffiStructSizes.getValue(sema.name)
    is SemaType.Struct -> {
        var cursor = 0
        var maxAlign = 1
        for ((bytes, align, _) in ffiViewFlatFields(sema.name)) {
            cursor = (cursor + align - 1) / align * align + bytes
            if (align > maxAlign) maxAlign = align
        }
        (cursor + maxAlign - 1) / maxAlign * maxAlign
    }

    else -> error("FfiAbi: 聚合类型 $sema")
}

private fun CoreToLow.ffiDynViewArg(param: lumos.ast.core.CoreParam): FfiArgPlan? {
    val sema = param.type
    val dynView = sema.viewArray?.dynBound as? DynBound.Ffi
    return dynView?.let { FfiArgPlan.SCALAR.copy(dynViewBound = it.index) }
}

private fun CoreToLow.ffiDynViewRet(retSema: SemaType?): FfiRetPlan? {
    val dynView = retSema?.viewArray?.dynBound as? DynBound.Ffi ?: return null
    return FfiRetPlan(sret = false, chunks = emptyList(), materializeOf = null, dynViewBound = dynView.index)
}

private fun CoreToLow.ffiRetNames(retSema: SemaType?): Pair<String?, String?> =
    (retSema as? SemaType.Struct)?.name to (retSema as? SemaType.FfiStruct)?.name

/** 为 ffi 函数计算展开计划:按目标 ABI 分派。 */
fun CoreToLow.ffiSigPlanOf(coreFun: CoreFunction): FfiSigPlan = when (arch) {
    lumos.shared.target.Arch.Ia32 -> ffiSigPlanI386(coreFun)
    lumos.shared.target.Arch.Thumbv7m -> ffiSigPlanAapcsSoft(coreFun)
    else -> ffiSigPlanSysV(coreFun)
}

/**
 * i386 cdecl:聚合参数一律 byval;标量直传(i64 由后端落 edx:eax 或栈);
 * 返回 ≤4B → Int(≤32),5–8B → Int(64),>8B → sret。
 */
internal fun CoreToLow.ffiSigPlanI386(coreFun: CoreFunction): FfiSigPlan {
    val args = coreFun.params.map { param ->
        val sema = param.type
        ffiDynViewArg(param)?.let { return@map it }
        if (!isFfiAggregate(sema)) return@map FfiArgPlan.SCALAR
        FfiArgPlan(byval = true, chunks = emptyList(), viewOf = viewNameOf(sema))
    }
    val retSema = coreFun.retType?.takeUnless { it == SemaType.Unit }
    ffiDynViewRet(retSema)?.let { return FfiSigPlan(args, it) }
    val ret = when {
        retSema == null || !isFfiAggregate(retSema) -> FfiRetPlan(
            sret = false, chunks = emptyList(), materializeOf = null,
        )
        else -> {
            val size = ffiAggregateSize(retSema)
            val (materializeOf, ffiOf) = ffiRetNames(retSema)
            when {
                size <= 4 -> FfiRetPlan(false, listOf(IntChunk(abiIntWidth(size * 8))), materializeOf, ffiOf)
                size <= 8 -> FfiRetPlan(false, listOf(IntChunk(64)), materializeOf, ffiOf)
                else -> FfiRetPlan(true, emptyList(), materializeOf, ffiOf)
            }
        }
    }
    return FfiSigPlan(args, ret)
}

/**
 * AAPCS soft(Cortex-M3 无 FPU):≤4B 聚合→Int(8/16/24/32) 单寄存器;
 * 5–8B→Int(64) 偶数寄存器对(LLVM 负责 rN:rN+1 的 even 对齐);>8B→byval。
 * 返回对称:≤4 → r0,5–8 → r0:r1(i64),>8 → sret。
 */
internal fun CoreToLow.ffiSigPlanAapcsSoft(coreFun: CoreFunction): FfiSigPlan {
    val args = coreFun.params.map { param ->
        val sema = param.type
        ffiDynViewArg(param)?.let { return@map it }
        if (!isFfiAggregate(sema)) return@map FfiArgPlan.SCALAR
        val size = ffiAggregateSize(sema)
        when {
            size <= 8 -> FfiArgPlan(
                byval = false,
                chunks = listOf(IntChunk(size * 8)),
                viewOf = viewNameOf(sema),
            )
            else -> FfiArgPlan(byval = true, chunks = emptyList(), viewOf = viewNameOf(sema))
        }
    }
    val retSema = coreFun.retType?.takeUnless { it == SemaType.Unit }
    ffiDynViewRet(retSema)?.let { return FfiSigPlan(args, it) }
    val ret = when {
        retSema == null || !isFfiAggregate(retSema) -> FfiRetPlan(
            sret = false, chunks = emptyList(), materializeOf = null,
        )
        else -> {
            val size = ffiAggregateSize(retSema)
            val (materializeOf, ffiOf) = ffiRetNames(retSema)
            when {
                size <= 8 -> FfiRetPlan(false, listOf(IntChunk(size * 8)), materializeOf, ffiOf)
                else -> FfiRetPlan(true, emptyList(), materializeOf, ffiOf)
            }
        }
    }
    return FfiSigPlan(args, ret)
}

private fun IntChunk(bits: Int) = FfiChunk(isInt = true, lowTy = LowType.Int(bits), offset = 0)

/**
 * x86-64 SysV 展开计划:参数逐个分配寄存器(INTEGER 6 个、SSE 8 个),
 * 放不下的结构整体转 byval;返回 ≤16 字节按块,>16 字节 sret。
 * 非聚合参数保持直传(标量寄存器溢出由 LLVM 后端按 C ABI 落栈)。
 */
internal fun CoreToLow.ffiSigPlanSysV(coreFun: CoreFunction): FfiSigPlan {
    var intRegs = 6
    var sseRegs = 8

    val args = coreFun.params.map { param ->
        val sema = param.type
        val dynView = sema.viewArray?.dynBound as? DynBound.Ffi
        when {
            dynView != null -> FfiArgPlan.SCALAR.copy(dynViewBound = dynView.index)
            !isFfiAggregate(sema) -> FfiArgPlan.SCALAR
            else -> {
                val size = ffiAggregateSize(sema)
                val leaves = buildList { ffiLeavesOf(sema, 0, this) }
                val chunks = ffiClassifyChunks(size, leaves) ?: return@map FfiArgPlan(
                    byval = true,
                    chunks = emptyList(),
                    viewOf = viewNameOf(sema),
                )
                val needInt = chunks.count { it.isInt }
                val needSse = chunks.count { !it.isInt }
                if (needInt > intRegs || needSse > sseRegs) {
                    return@map FfiArgPlan(byval = true, chunks = emptyList(), viewOf = viewNameOf(sema))
                }
                intRegs -= needInt
                sseRegs -= needSse
                FfiArgPlan(byval = false, chunks = chunks, viewOf = viewNameOf(sema))
            }
        }
    }

    val retSema = coreFun.retType?.takeUnless { it == SemaType.Unit }
    val retDynView = retSema?.viewArray?.dynBound as? DynBound.Ffi
    val ret = when {
        retDynView != null -> FfiRetPlan(
            sret = false,
            chunks = emptyList(),
            materializeOf = null,
            dynViewBound = retDynView.index,
        )

        retSema == null || !isFfiAggregate(retSema) -> FfiRetPlan(
            sret = false,
            chunks = emptyList(),
            materializeOf = null,
        )

        else -> {
            val size = ffiAggregateSize(retSema)
            val leaves = buildList { ffiLeavesOf(retSema, 0, this) }
            val chunks = ffiClassifyChunks(size, leaves)
            val materializeOf = (retSema as? SemaType.Struct)?.name
            val ffiOf = (retSema as? SemaType.FfiStruct)?.name
            when {
                chunks == null -> FfiRetPlan(
                    sret = true,
                    chunks = emptyList(),
                    materializeOf = materializeOf,
                    ffiOf = ffiOf,
                )

                else -> FfiRetPlan(sret = false, chunks = chunks, materializeOf = materializeOf, ffiOf = ffiOf)
            }
        }
    }
    return FfiSigPlan(args, ret)
}

fun CoreToLow.isFfiAggregate(sema: SemaType): Boolean = sema is SemaType.FfiStruct || sema is SemaType.Struct

private fun viewNameOf(sema: SemaType): String? = (sema as? SemaType.Struct)?.name
private fun materializeNameOf(sema: SemaType): String? = (sema as? SemaType.Struct)?.name

/** 展开后的 Sig.ret:单块裸类型 / 多块字面结构体 / sret 时 null(结果经首个指针参数)。 */
fun CoreToLow.ffiRetLowType(plan: FfiRetPlan, retSema: SemaType?): LowType? = when {
    plan.sret -> null
    // 动态界视图:ABI 返回瘦指针(界由签名内长度参数承载,边界构造胖视图)。
    plan.dynViewBound != null -> LowType.Ptr(null)
    plan.chunks.isEmpty() -> retSema?.takeUnless { it == SemaType.Unit }?.let { lowTypeOf(it) }
        ?.let { if (it is LowType.Int) LowType.Int(abiIntWidth(it.width)) else it }

    plan.chunks.size == 1 -> plan.chunks[0].lowTy
    else -> LowType.Struct("ffi.ret", plan.chunks.map { it.lowTy })
}
