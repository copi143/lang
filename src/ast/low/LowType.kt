package lumos.ast.low

import lumos.ast.Signedness

sealed interface LowType {
    /**
     * 有效 bit 数：类型值本身需要多少位表示，不含 ABI 对齐和填充。
     *
     * - 标量取声明宽度；指针按当前后端的 64 位目标计；
     * - struct / array / vector 递归累加字段、元素；
     * - Result 按 `{ i32 tag, ok, err }` 布局累加；
     * - 函数类型不是可存储值，计 0；可伸缩向量按 vscale=1 计下界。
     */
    val effectiveBits: kotlin.Int
        get() = when (this) {
            is Int -> width
            is Float -> width
            is Ptr -> 64
            is Struct -> fields.sumOf { it.effectiveBits }
            is Array -> elem.effectiveBits * size
            is Func -> 0
            is Result -> 32 + ok.effectiveBits + err.effectiveBits
            is Vector -> elem.effectiveBits * lanes
        }

    /** 任意宽度标量整数；符号性在操作/比较/转换里。 */
    data class Int(val width: kotlin.Int) : LowType

    /** 任意宽度浮点。 */
    data class Float(val width: kotlin.Int) : LowType

    data class Ptr(val pointee: LowType? = null) : LowType

    data class Struct(val name: String, val fields: List<LowType>) : LowType
    data class Array(val elem: LowType, val size: kotlin.Int) : LowType
    /** vararg 位(仅 ffi declare/调用;实参照常列出,ABI 归 LLVM)。 */
    data class Func(val params: List<LowType>, val ret: LowType?, val vararg: Boolean = false) : LowType

    /** Result 的结构化表示：tag / ok / err 三个字段。 */
    data class Result(val ok: LowType, val err: LowType) : LowType

    /** 向量：iN*M 即 LowType.Vector(LowType.Int(N), M)。 */
    data class Vector(
        val elem: LowType,
        val lanes: kotlin.Int,
        /** 预留给 LLVM <vscale x M x T>。 */
        val scalable: Boolean = false,
    ) : LowType
}

val LowI1 = LowType.Int(1)
val LowI8 = LowType.Int(8)
val LowI32 = LowType.Int(32)
val LowI64 = LowType.Int(64)
val LowF32 = LowType.Float(32)
val LowF64 = LowType.Float(64)

data class LowIntLayout(val storageBytes: Int, val align: Int)

enum class LowBinOp {
    Add, Sub, Mul, SDiv, UDiv, SRem, URem, Shl, LShr, AShr, And, Or, Xor,
    /** 循环移位(LLVM fshl/fshr intrinsics):移位量 mod 宽度,超界安全。 */
    FShl, FShr,
}

enum class LowCmpPred {
    Eq, Ne, Slt, Sle, Sgt, Sge, Ult, Ule, Ugt, Uge;

    companion object {
        fun lt(signedness: Signedness) = if (signedness == Signedness.Signed) Slt else Ult
        fun le(signedness: Signedness) = if (signedness == Signedness.Signed) Sle else Ule
        fun gt(signedness: Signedness) = if (signedness == Signedness.Signed) Sgt else Ugt
        fun ge(signedness: Signedness) = if (signedness == Signedness.Signed) Sge else Uge
    }
}

enum class LowCastKind {
    /** 截断到指定宽度 */
    Trunc,
    /** 扩展到指定宽度，零扩展 */
    ZExt,
    /** 扩展到指定宽度，符号位扩展 */
    SExt,
    BitCast,
    PtrToInt,
    IntToPtr,
    SIToFP,
    UIToFP,
    FPToSI,
    FPToUI,
    FpExt,
    FpTrunc;

    companion object {
        /** 整数加宽的扩展方式，按源符号性选(无符号零扩展，有符号符号扩展)。 */
        fun ext(signedness: Signedness) = if (signedness == Signedness.Signed) SExt else ZExt
    }
}

enum class LowVectorReduceKind { Add, Mul, Min, Max, And, Or, Xor }
