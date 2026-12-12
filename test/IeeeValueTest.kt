package lumos

import lumos.shared.num.FloatLiteral
import lumos.shared.num.IeeeFormat
import lumos.shared.num.IeeeValue
import lumos.shared.num.RationalNumber
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IeeeValueTest {
    private fun bits(hex: String) = BigInteger(hex, 16)
    private fun pow2(n: Int) = BigInteger.ONE.shiftLeft(n)
    private fun rational(num: BigInteger, den: BigInteger) = RationalNumber.of(num, den)

    @Test
    fun literalsRoundDirectlyToEveryFormat() {
        assertEquals(bits("3c00"), IeeeValue.fromInteger(IeeeFormat.F16, BigInteger.ONE).bits)
        assertEquals(bits("6800"), IeeeValue.fromInteger(IeeeFormat.F16, BigInteger.valueOf(2049)).bits)
        assertEquals(bits("3eaaaaab"), IeeeValue.fromRational(IeeeFormat.F32, RationalNumber.of(1, 3)).bits)
        assertEquals(bits("3fd5555555555555"), IeeeValue.fromRational(IeeeFormat.F64, RationalNumber.of(1, 3)).bits)
        assertEquals(
            bits("3ffd5555555555555555555555555555"),
            IeeeValue.fromRational(IeeeFormat.F128, RationalNumber.of(1, 3)).bits,
        )
        assertEquals(
            bits("3fff0000000000000000000000000000"),
            IeeeValue.fromInteger(IeeeFormat.F128, BigInteger.ONE).bits,
        )
        // 1p400 在 binary128 内，不能先经 Double 判为 Inf。
        assertTrue(IeeeValue.fromRational(IeeeFormat.F128, RationalNumber.of(BigInteger.TEN.pow(400))).isFinite)
    }

    @Test
    fun tiesToEvenAndSubnormalBoundaries() {
        for (format in IeeeFormat.entries) {
            val one = IeeeValue.fromInteger(format, BigInteger.ONE)
            val midpoint = rational(pow2(format.precision) + BigInteger.ONE, pow2(format.precision))
            assertEquals(one.bits, IeeeValue.fromRational(format, midpoint).bits, format.name)
            val oddMidpoint = rational(pow2(format.precision) + BigInteger.valueOf(3), pow2(format.precision))
            assertEquals(one.bits + BigInteger.TWO, IeeeValue.fromRational(format, oddMidpoint).bits, format.name)

            val halfMinSub = RationalNumber.of(BigInteger.ONE, pow2(format.subnormalShift + 1))
            assertEquals(BigInteger.ZERO, IeeeValue.fromRational(format, halfMinSub).bits, format.name)
            assertEquals(format.signMask, IeeeValue.fromRational(format, -halfMinSub).bits, format.name)
            assertEquals(
                BigInteger.TWO,
                IeeeValue.fromRational(format, RationalNumber.of(BigInteger.valueOf(3), pow2(format.subnormalShift + 1))).bits,
                format.name,
            )
        }

        // 先经 f64 会落到中点并错误回到 1；直接舍入必须得到下一个 f32。
        val noDoubleRounding = rational(pow2(56) + pow2(32) + BigInteger.ONE, pow2(56))
        assertEquals(bits("3f800001"), IeeeValue.fromRational(IeeeFormat.F32, noDoubleRounding).bits)
        assertEquals(bits("7bff"), IeeeValue.fromInteger(IeeeFormat.F16, BigInteger.valueOf(65519)).bits)
        assertEquals(bits("7c00"), IeeeValue.fromInteger(IeeeFormat.F16, BigInteger.valueOf(65520)).bits)
    }

    @Test
    fun finiteBitsDecodeExactly() {
        val third16 = IeeeValue.fromRational(IeeeFormat.F16, RationalNumber.of(1, 3))
        assertEquals(bits("3555"), third16.bits)
        assertEquals(RationalNumber.of(1365, 4096), third16.toRational())
        assertEquals(RationalNumber.of(BigInteger.ONE, pow2(24)), IeeeValue.fromBits(IeeeFormat.F16, BigInteger.ONE).toRational())
        assertEquals(RationalNumber.of(BigInteger.ONE, pow2(16494)), IeeeValue.fromBits(IeeeFormat.F128, BigInteger.ONE).toRational())
        assertNull(IeeeValue.infinity(IeeeFormat.F64).toRational())
        assertNull(IeeeValue.quietNaN(IeeeFormat.F64).toRational())
    }

    @Test
    fun arithmeticRoundsAfterEachOperation() {
        val a = IeeeValue.fromInteger(IeeeFormat.F16, BigInteger.valueOf(2048))
        val b = IeeeValue.fromInteger(IeeeFormat.F16, BigInteger.ONE)
        assertEquals(bits("6800"), (a + b).bits)

        val small = IeeeValue.fromRational(IeeeFormat.F128, RationalNumber.of(BigInteger.ONE, pow2(60)))
        val sum = IeeeValue.fromInteger(IeeeFormat.F128, BigInteger.ONE) + small
        assertEquals(RationalNumber.ONE + small.toRational()!!, sum.toRational())
    }

    @Test
    fun specialValuesFollowIeeeNotHostDataClassEquality() {
        val posZero = IeeeValue.zero(IeeeFormat.F32)
        val negZero = IeeeValue.zero(IeeeFormat.F32, negative = true)
        val nan = IeeeValue.quietNaN(IeeeFormat.F32)
        val inf = IeeeValue.infinity(IeeeFormat.F32)
        assertTrue(posZero.numericEquals(negZero))
        assertFalse(nan.numericEquals(nan))
        assertNull(nan.orderedCompare(posZero))
        assertEquals(negZero.bits, (-posZero).bits)
        assertEquals(posZero.bits, (posZero + negZero).bits)
        assertEquals(negZero.bits, (negZero + negZero).bits)
        assertEquals(negZero.bits, (posZero * IeeeValue.fromInteger(IeeeFormat.F32, BigInteger.ONE.negate())).bits)
        assertEquals(inf.bits, (IeeeValue.fromInteger(IeeeFormat.F32, BigInteger.ONE) / posZero).bits)
        assertTrue((inf - inf).isNaN)
        assertTrue((posZero / posZero).isNaN)
        assertTrue((posZero * inf).isNaN)
    }

    @Test
    fun integerConversionTruncatesAndSaturates() {
        fun f64(v: Long) = IeeeValue.fromInteger(IeeeFormat.F64, BigInteger.valueOf(v))
        assertEquals(BigInteger.valueOf(127), f64(128).toIntegerSaturated(8, unsigned = false))
        assertEquals(BigInteger.valueOf(-128), f64(-129).toIntegerSaturated(8, unsigned = false))
        assertEquals(BigInteger.ZERO, f64(-1).toIntegerSaturated(8, unsigned = true))
        assertEquals(BigInteger.valueOf(255), f64(256).toIntegerSaturated(8, unsigned = true))
        assertEquals(BigInteger.ZERO, IeeeValue.quietNaN(IeeeFormat.F64).toIntegerSaturated(8, unsigned = false))
        assertEquals(BigInteger.valueOf(127), IeeeValue.infinity(IeeeFormat.F64).toIntegerSaturated(8, unsigned = false))
        assertEquals(BigInteger.valueOf(-128), IeeeValue.infinity(IeeeFormat.F64, negative = true).toIntegerSaturated(8, unsigned = false))
    }

    @Test
    fun literalPayloadDelaysRoundingUntilMaterialization() {
        val literal = FloatLiteral.Finite(RationalNumber.of(1, 3))
        assertEquals(bits("3555"), literal.materialize(IeeeFormat.F16).bits)
        assertEquals(bits("3eaaaaab"), literal.materialize(IeeeFormat.F32).bits)
        val raw = FloatLiteral.Raw(IeeeValue.quietNaN(IeeeFormat.F32))
        assertEquals(raw.value.bits, raw.materialize(IeeeFormat.F32).bits)
    }
}
