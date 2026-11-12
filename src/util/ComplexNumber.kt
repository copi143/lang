package lumos.util

import java.math.BigInteger

/**
 * 复数(a + bi,分量是精确有理数):加减乘除、共轭与模的平方。
 */
data class ComplexNumber(
    val re: RationalNumber,
    val im: RationalNumber,
) {
    val conjugate: ComplexNumber get() = ComplexNumber(re, -im)

    /** 模的平方(有理数域内精确，模本身可能无理)。 */
    val absSquared: RationalNumber get() = re * re + im * im

    operator fun unaryMinus(): ComplexNumber = ComplexNumber(-re, -im)

    operator fun plus(other: ComplexNumber): ComplexNumber = ComplexNumber(re + other.re, im + other.im)

    operator fun minus(other: ComplexNumber): ComplexNumber = ComplexNumber(re - other.re, im - other.im)

    operator fun times(other: ComplexNumber): ComplexNumber =
        ComplexNumber(re * other.re - im * other.im, re * other.im + im * other.re)

    /** 除法：乘以分母的共轭再除以模的平方(有理数域内精确)。 */
    operator fun div(other: ComplexNumber): ComplexNumber {
        val d = other.absSquared
        require(!d.isZero) { "complex division by zero" }
        val n = this * other.conjugate
        return ComplexNumber(n.re / d, n.im / d)
    }

    companion object {
        val ZERO = ComplexNumber(RationalNumber.ZERO, RationalNumber.ZERO)
        val ONE = ComplexNumber(RationalNumber.ONE, RationalNumber.ZERO)
        val I = ComplexNumber(RationalNumber.ZERO, RationalNumber.ONE)

        fun of(re: Long, im: Long): ComplexNumber = ComplexNumber(RationalNumber.of(re), RationalNumber.of(im))
    }
}
