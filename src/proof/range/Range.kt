package lumos.proof.range

import lumos.ast.NumArith
import lumos.ast.SemaType
import java.math.BigInteger

/** 任意精度区间的端点；正负无穷只用于保守分析，不对应 Lumos 运行时值。 */
internal sealed interface Bound {
    data object NegativeInfinity : Bound
    data object PositiveInfinity : Bound
    data class Finite(val value: BigInteger) : Bound
}

internal data class Range(val lower: Bound, val upper: Bound) {
    val isEmpty: Boolean
        get() = lower == Bound.PositiveInfinity || upper == Bound.NegativeInfinity ||
            (lower is Bound.Finite && upper is Bound.Finite && lower.value > upper.value)

    fun intersect(other: Range): Range {
        if (isEmpty || other.isEmpty) return EMPTY
        val lower = maxBound(lower, other.lower)
        val upper = minBound(upper, other.upper)
        return Range(lower, upper).let { if (it.isEmpty) EMPTY else it }
    }

    fun union(other: Range): Range = when {
        isEmpty -> other
        other.isEmpty -> this
        else -> Range(minBound(lower, other.lower), maxBound(upper, other.upper))
    }

    fun clampTo(type: SemaType.Bits): Range = intersect(ofBits(type))
    fun isSubsetOf(other: Range): Boolean = !isEmpty && intersect(other) == this

    fun add(other: Range): Range = binary(other) { a, b -> a + b }
    fun sub(other: Range): Range = when {
        isEmpty || other.isEmpty -> EMPTY
        lower is Bound.Finite && upper is Bound.Finite &&
            other.lower is Bound.Finite && other.upper is Bound.Finite ->
            Range(Bound.Finite(lower.value - other.upper.value), Bound.Finite(upper.value - other.lower.value))
        else -> FULL
    }

    fun mul(other: Range): Range = when {
        isEmpty || other.isEmpty -> EMPTY
        this == ZERO || other == ZERO -> ZERO
        lower is Bound.Finite && upper is Bound.Finite &&
            other.lower is Bound.Finite && other.upper is Bound.Finite -> {
            val values = listOf(
                lower.value * other.lower.value,
                lower.value * other.upper.value,
                upper.value * other.lower.value,
                upper.value * other.upper.value,
            )
            Range(Bound.Finite(values.min()), Bound.Finite(values.max()))
        }
        else -> FULL
    }

    fun negate(): Range = when {
        isEmpty -> EMPTY
        lower is Bound.Finite && upper is Bound.Finite -> Range(Bound.Finite(-upper.value), Bound.Finite(-lower.value))
        else -> FULL
    }

    /**
     * 算术右移的数学语义：除以 2^[k] 并向下取整（有符号 AShr 与非负值上的 LShr 一致）。
     * [divisor] 必须是 2 的幂且为正；结果不可能越出原区间，右移没有溢出形态。
     */
    fun shr(divisor: BigInteger): Range = when {
        isEmpty || divisor.signum() <= 0 -> EMPTY
        lower is Bound.Finite && upper is Bound.Finite ->
            Range(Bound.Finite(floorDiv(lower.value, divisor)), Bound.Finite(floorDiv(upper.value, divisor)))
        else -> FULL
    }

    /** 点值是否可能落在本区间内；开区间端点不存在，故按可能集判定。 */
    operator fun contains(value: BigInteger): Boolean = when {
        isEmpty -> false
        lower is Bound.Finite && lower.value > value -> false
        upper is Bound.Finite && value > upper.value -> false
        else -> true
    }

    /** 一个能证明本区间越出 [type] 的值；无法给出时返回 null。 */
    fun firstViolationOf(type: SemaType.Bits): BigInteger? {
        if (isEmpty) return null
        val domain = ofBits(type)
        if (lower is Bound.Finite && domain.lower is Bound.Finite && lower.value < domain.lower.value) {
            return lower.value
        }
        if (upper is Bound.Finite && domain.upper is Bound.Finite && upper.value > domain.upper.value) {
            return upper.value
        }
        return null
    }

    /** 诊断用文本:`[下界, 上界]`;无穷端点写作 `-inf` / `+inf`,空区间写作 `空`。 */
    fun describe(): String {
        if (isEmpty) return "空"
        val low = (lower as? Bound.Finite)?.value?.toString() ?: "-inf"
        val high = (upper as? Bound.Finite)?.value?.toString() ?: "+inf"
        return "[$low, $high]"
    }

    private fun binary(other: Range, operation: (BigInteger, BigInteger) -> BigInteger): Range = when {
        isEmpty || other.isEmpty -> EMPTY
        lower is Bound.Finite && upper is Bound.Finite &&
            other.lower is Bound.Finite && other.upper is Bound.Finite ->
            Range(Bound.Finite(operation(lower.value, other.lower.value)), Bound.Finite(operation(upper.value, other.upper.value)))
        else -> FULL
    }

    companion object {
        val EMPTY = Range(Bound.PositiveInfinity, Bound.NegativeInfinity)
        val FULL = Range(Bound.NegativeInfinity, Bound.PositiveInfinity)
        val ZERO = singleton(BigInteger.ZERO)

        fun singleton(value: BigInteger) = Range(Bound.Finite(value), Bound.Finite(value))

        fun ofBits(type: SemaType.Bits): Range = when (type.arith) {
            NumArith.Unsigned -> Range(Bound.Finite(BigInteger.ZERO), Bound.Finite(BigInteger.ONE.shiftLeft(type.width).dec()))
            NumArith.Signed -> {
                val bound = BigInteger.ONE.shiftLeft(type.width - 1)
                Range(Bound.Finite(bound.negate()), Bound.Finite(bound.dec()))
            }
            else -> FULL
        }
    }
}

/** 向下取整除法（BigInteger 的 divide 是向零截断，与 AShr 语义不同）。 */
private fun floorDiv(a: BigInteger, d: BigInteger): BigInteger {
    val (quotient, remainder) = a.divideAndRemainder(d)
    return if (remainder.signum() < 0) quotient - BigInteger.ONE else quotient
}

private fun minBound(a: Bound, b: Bound): Bound = when {
    a == Bound.NegativeInfinity || b == Bound.NegativeInfinity -> Bound.NegativeInfinity
    a == Bound.PositiveInfinity -> b
    b == Bound.PositiveInfinity -> a
    a is Bound.Finite && b is Bound.Finite -> Bound.Finite(a.value.min(b.value))
    else -> error("unreachable")
}

private fun maxBound(a: Bound, b: Bound): Bound = when {
    a == Bound.PositiveInfinity || b == Bound.PositiveInfinity -> Bound.PositiveInfinity
    a == Bound.NegativeInfinity -> b
    b == Bound.NegativeInfinity -> a
    a is Bound.Finite && b is Bound.Finite -> Bound.Finite(a.value.max(b.value))
    else -> error("unreachable")
}
