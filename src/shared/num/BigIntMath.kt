package lumos.shared.num

import java.math.BigInteger

/** 比较 n/d 与 2^exponent（d > 0）。 */
internal fun compareToPowerOfTwo(n: BigInteger, d: BigInteger, exponent: Int): Int =
    if (exponent >= 0) n.compareTo(d.shiftLeft(exponent)) else n.shiftLeft(-exponent).compareTo(d)

/** 把 n/d 缩放 2^shift 倍，返回新的分子/分母。 */
internal fun scaleByPowerOfTwo(n: BigInteger, d: BigInteger, shift: Int): Pair<BigInteger, BigInteger> =
    if (shift >= 0) n.shiftLeft(shift) to d else n to d.shiftLeft(-shift)

/** 非负整数除法，恰好半值时取偶数。 */
internal fun divideAndRound(n: BigInteger, d: BigInteger): BigInteger {
    val (quotient, remainder) = n.divideAndRemainder(d)
    if (remainder.signum() == 0) return quotient
    val cmp = remainder.shiftLeft(1).compareTo(d)
    return when {
        cmp < 0 -> quotient
        cmp > 0 -> quotient + BigInteger.ONE
        quotient.testBit(0) -> quotient + BigInteger.ONE
        else -> quotient
    }
}
