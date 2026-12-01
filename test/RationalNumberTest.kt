package lumos

import lumos.shared.num.ComplexNumber
import lumos.shared.num.QuaternionNumber
import lumos.shared.num.RationalNumber
import java.math.BigInteger
import kotlin.test.*

/** 有理数：归一化、四则、比较、精确转换与浮点舍入。 */
class RationalNumberTest {
    @Suppress("KotlinMisorderedAssertEqualsArguments")
    @Test
    fun normalizationMakesEqualValuesIdentical() {
        assertEquals(RationalNumber.ONE, RationalNumber.of(1, 1))
        assertEquals(RationalNumber.ZERO, RationalNumber.of(0, -5))
        assertEquals(RationalNumber.of(1, 2), RationalNumber.of(2, 4))
        assertEquals(RationalNumber.of(1, 2), RationalNumber.of(-2, -4))
        assertEquals(RationalNumber.of(-1, 2), RationalNumber.of(2, -4))
        assertEquals(RationalNumber.of(1, 2).hashCode(), RationalNumber.of(2, 4).hashCode())
    }

    @Test
    fun denominatorIsAlwaysPositiveAndReduced() {
        val r = RationalNumber.of(6, 8)
        assertEquals(BigInteger.valueOf(3), r.num)
        assertEquals(BigInteger.valueOf(4), r.den)
        assertEquals("3/4", r.toString())
        assertEquals("7", RationalNumber.of(7).toString())
    }

    @Test
    fun zeroDenominatorRejected() {
        assertFailsWith<IllegalArgumentException> { RationalNumber.of(1, 0) }
    }

    @Test
    fun arithmetic() {
        val half = RationalNumber.of(1, 2)
        val third = RationalNumber.of(1, 3)

        assertEquals(RationalNumber.of(5, 6), half + third)
        assertEquals(RationalNumber.of(1, 6), half - third)
        assertEquals(RationalNumber.of(1, 6), half * third)
        assertEquals(RationalNumber.of(3, 2), half / third)
        assertEquals(RationalNumber.of(-1, 2), -half)
        assertEquals(RationalNumber.of(1, 4), half / RationalNumber.of(2))
        assertEquals(RationalNumber.of(1, 2), RationalNumber.of(-1, 2).abs())
        assertEquals(RationalNumber.of(2, 3), RationalNumber.of(3, 2).reciprocal())
    }

    @Test
    fun divisionByZeroRejected() {
        assertFailsWith<IllegalArgumentException> { RationalNumber.ONE / RationalNumber.ZERO }
        assertFailsWith<IllegalArgumentException> { RationalNumber.ZERO.reciprocal() }
    }

    @Test
    fun comparison() {
        assertTrue(RationalNumber.of(1, 2) < RationalNumber.of(2, 3))
        assertTrue(RationalNumber.of(-1, 2) < RationalNumber.ZERO)
        assertTrue(RationalNumber.of(1, 2) <= RationalNumber.of(1, 2))
        assertEquals(0, RationalNumber.of(1, 2).compareTo(RationalNumber.of(2, 4)))
        assertEquals(0, RationalNumber.of(3).compareTo(RationalNumber.of(6, 2)))
    }

    @Test
    fun properties() {
        assertTrue(RationalNumber.ZERO.isZero)
        assertTrue(RationalNumber.of(2).isInteger)
        assertFalse(RationalNumber.of(1, 2).isInteger)
        assertEquals(0, RationalNumber.ZERO.signum)
        assertEquals(1, RationalNumber.of(1, 2).signum)
        assertEquals(-1, RationalNumber.of(-1, 2).signum)
    }

    @Test
    fun exactIntegerConversions() {
        assertEquals(BigInteger.valueOf(2), RationalNumber.of(6, 3).toBigIntegerExact())
        assertEquals(2L, RationalNumber.of(6, 3).toLongExact())
        assertEquals(2, RationalNumber.of(6, 3).toIntExact())

        assertFailsWith<ArithmeticException> { RationalNumber.of(1, 2).toBigIntegerExact() }
        assertFailsWith<ArithmeticException> { RationalNumber.of(1, 2).toLongExact() }
        assertFailsWith<ArithmeticException> {
            RationalNumber.of(BigInteger.ONE.shiftLeft(100)).toLongExact()
        }
    }

    @Test
    fun doubleConversionRoundsAndAvoidsIntermediateOverflow() {
        assertEquals(0.5, RationalNumber.of(1, 2).toDouble())
        assertEquals(1.0 / 3.0, RationalNumber.of(1, 3).toDouble())
        assertEquals(-0.5, RationalNumber.of(-1, 2).toDouble())

        // 分子、分母各自转 double 都会溢出，但商是普通值。
        val huge = BigInteger.TEN.pow(400)
        val hugeRatio = RationalNumber.of(huge.add(BigInteger.ONE), BigInteger.TEN.pow(399))
        assertEquals(10.0, hugeRatio.toDouble())

        assertEquals(0.0, RationalNumber.of(BigInteger.ONE, huge).toDouble())
    }

    @Test
    fun parseDecimalExactly() {
        assertEquals(RationalNumber.of(1, 10), RationalNumber.parse("0.1"))
        assertEquals(RationalNumber.of(7, 2), RationalNumber.parse("3.5"))
        assertEquals(RationalNumber.of(-1, 400), RationalNumber.parse("-2.5e-3"))
        assertEquals(RationalNumber.of(1000), RationalNumber.parse("1e3"))
        assertEquals(RationalNumber.ONE, RationalNumber.parse("1.0"))
        assertEquals(RationalNumber.of(123), RationalNumber.parse("+123"))
    }

    @Test
    fun parseRejectsInvalidText() {
        assertFailsWith<NumberFormatException> { RationalNumber.parse("") }
        assertFailsWith<NumberFormatException> { RationalNumber.parse("abc") }
        assertNull(RationalNumber.parseOrNull("1/3"))
    }

    @Test
    fun ieeeToRationalIsExact() {
        assertEquals(RationalNumber.of(1, 2), RationalNumber.fromDouble(0.5))
        assertEquals(RationalNumber.of(3602879701896397L, 36028797018963968L), RationalNumber.fromDouble(0.1))
        assertEquals(RationalNumber.of(13421773, 134217728), RationalNumber.fromFloat(0.1f))
        assertEquals(RationalNumber.ZERO, RationalNumber.fromDouble(-0.0))
        assertEquals(RationalNumber.ZERO, RationalNumber.fromFloat(-0.0f))

        assertFailsWith<IllegalArgumentException> { RationalNumber.fromDouble(Double.NaN) }
        assertFailsWith<IllegalArgumentException> { RationalNumber.fromDouble(Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { RationalNumber.fromFloat(Float.NaN) }
    }

    @Test
    fun ieeeRoundTrip() {
        assertEquals(0.1, RationalNumber.fromDouble(0.1).toDouble())
        assertEquals(0.1f, RationalNumber.fromFloat(0.1f).toFloat())
        assertEquals(0.5f, RationalNumber.of(1, 2).toFloat())
        assertEquals(1.0f / 3.0f, RationalNumber.of(1, 3).toFloat())
    }

    @Test
    fun ieeeRoundingEdges() {
        val two = BigInteger.TWO
        assertEquals(
            Double.MAX_VALUE,
            RationalNumber.of((BigInteger.ONE.shiftLeft(53) - BigInteger.ONE).shiftLeft(971)).toDouble()
        )
        assertEquals(Double.POSITIVE_INFINITY, RationalNumber.of(BigInteger.ONE.shiftLeft(1024)).toDouble())
        assertEquals(Double.NEGATIVE_INFINITY, RationalNumber.of(BigInteger.ONE.shiftLeft(1024).negate()).toDouble())
        assertEquals(Math.scalb(1.0, -1022), RationalNumber.of(BigInteger.ONE, two.pow(1022)).toDouble())
        assertEquals(Double.MIN_VALUE, RationalNumber.of(BigInteger.ONE, two.pow(1074)).toDouble())
        assertEquals(0.0, RationalNumber.of(BigInteger.ONE, two.pow(1075)).toDouble())
        assertEquals(2.0 * Double.MIN_VALUE, RationalNumber.of(BigInteger.valueOf(3), two.pow(1075)).toDouble())
        assertEquals(
            (-0.0).toRawBits(),
            RationalNumber.of(BigInteger.ONE.negate(), two.pow(1075)).toDouble().toRawBits()
        )

        assertEquals(
            Float.MAX_VALUE,
            RationalNumber.of((BigInteger.ONE.shiftLeft(24) - BigInteger.ONE).shiftLeft(104)).toFloat()
        )
        assertEquals(Float.POSITIVE_INFINITY, RationalNumber.of(BigInteger.ONE.shiftLeft(128)).toFloat())
        assertEquals(Math.scalb(1.0f, -126), RationalNumber.of(BigInteger.ONE, two.pow(126)).toFloat())
        assertEquals(Float.MIN_VALUE, RationalNumber.of(BigInteger.ONE, two.pow(149)).toFloat())
        assertEquals(0.0f, RationalNumber.of(BigInteger.ONE, two.pow(150)).toFloat())
        assertEquals(2.0f * Float.MIN_VALUE, RationalNumber.of(BigInteger.valueOf(3), two.pow(150)).toFloat())

        // 1 + 2^-53 恰好位于 1 和下一个 double 之间，ties-to-even 回到 1。
        assertEquals(1.0, RationalNumber.of(two.pow(53).add(BigInteger.ONE), two.pow(53)).toDouble())
    }

    @Test
    fun integerPowers() {
        assertEquals(RationalNumber.of(4, 9), RationalNumber.of(2, 3).pow(2))
        assertEquals(RationalNumber.of(9, 4), RationalNumber.of(2, 3).pow(-2))
        assertEquals(RationalNumber.ONE, RationalNumber.of(2, 3).pow(0))
        assertEquals(RationalNumber.ONE, RationalNumber.ZERO.pow(0))
        assertFailsWith<IllegalArgumentException> { RationalNumber.ZERO.pow(-1) }
    }

    @Test
    fun integerRoundingModes() {
        assertEquals(BigInteger.valueOf(3), RationalNumber.of(7, 2).truncate())
        assertEquals(BigInteger.valueOf(3), RationalNumber.of(7, 2).floor())
        assertEquals(BigInteger.valueOf(4), RationalNumber.of(7, 2).ceil())
        assertEquals(BigInteger.valueOf(4), RationalNumber.of(7, 2).roundHalfEven())

        assertEquals(BigInteger.valueOf(-3), RationalNumber.of(-7, 2).truncate())
        assertEquals(BigInteger.valueOf(-4), RationalNumber.of(-7, 2).floor())
        assertEquals(BigInteger.valueOf(-3), RationalNumber.of(-7, 2).ceil())
        assertEquals(BigInteger.valueOf(-4), RationalNumber.of(-7, 2).roundHalfEven())

        assertEquals(BigInteger.valueOf(2), RationalNumber.of(5, 2).roundHalfEven())
        assertEquals(BigInteger.valueOf(-2), RationalNumber.of(-5, 2).roundHalfEven())

        assertEquals(BigInteger.valueOf(2), RationalNumber.of(7, 3).truncate())
        assertEquals(BigInteger.valueOf(2), RationalNumber.of(7, 3).floor())
        assertEquals(BigInteger.valueOf(3), RationalNumber.of(7, 3).ceil())
        assertEquals(BigInteger.valueOf(2), RationalNumber.of(7, 3).roundHalfEven())

        assertEquals(BigInteger.valueOf(-2), RationalNumber.of(-7, 3).truncate())
        assertEquals(BigInteger.valueOf(-3), RationalNumber.of(-7, 3).floor())
        assertEquals(BigInteger.valueOf(-2), RationalNumber.of(-7, 3).ceil())
        assertEquals(BigInteger.valueOf(-2), RationalNumber.of(-7, 3).roundHalfEven())
    }
}

class ComplexNumberTest {
    @Test
    fun arithmetic() {
        val a = ComplexNumber.of(1, 2)
        val b = ComplexNumber.of(3, -1)
        assertEquals(ComplexNumber.of(4, 1), a + b)
        assertEquals(ComplexNumber.of(-2, 3), a - b)
        assertEquals(ComplexNumber.of(5, 5), a * b)          // (1+2i)(3-i) = 5+5i
        assertEquals(ComplexNumber.ONE, a / a)
        assertEquals(ComplexNumber.of(1, -2), a.conjugate)
        assertEquals(RationalNumber.of(5), a.absSquared)     // 1+4
    }

    @Test
    fun iSquaredIsMinusOne() {
        assertEquals(ComplexNumber.of(-1, 0), ComplexNumber.I * ComplexNumber.I)
    }
}

class QuaternionNumberTest {
    @Test
    fun hamiltonProductUnits() {
        val i = QuaternionNumber.unit('i')
        val j = QuaternionNumber.unit('j')
        val k = QuaternionNumber.unit('k')
        assertEquals(QuaternionNumber.ofComponents(-1, 0, 0, 0), i * i)
        assertEquals(k, i * j)
        assertEquals(-k, j * i)
        assertEquals(QuaternionNumber.ofComponents(-1, 0, 0, 0), j * j)
        assertEquals(QuaternionNumber.ofComponents(-1, 0, 0, 0), k * k)
        assertEquals(i, j * k)
        assertEquals(QuaternionNumber.of(2, 3), QuaternionNumber.of(1, 1) + QuaternionNumber.of(1, 2))
    }
}
