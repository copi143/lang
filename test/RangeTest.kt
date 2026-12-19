package lumos

import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.proof.range.Range
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RangeTest {
    @Test
    fun intersectionDetectsEmptyRange() {
        val a = Range.singleton(BigInteger.ONE)
        val b = Range.singleton(BigInteger.TWO)
        assertTrue(a.intersect(b).isEmpty)
        assertTrue(Range.EMPTY.isEmpty)
        assertFalse(a.isEmpty)
    }

    @Test
    fun signedAndUnsignedDomainsUseArbitraryPrecision() {
        val signed = Range.ofBits(SemaType.Bits(24, bitwise = true, shift = true, arith = NumArith.Signed))
        assertEquals(Range(BoundForTest.finite(-8388608), BoundForTest.finite(8388607)), signed)
        val unsigned = Range.ofBits(SemaType.Bits(72, bitwise = true, shift = true, arith = NumArith.Unsigned))
        assertEquals(BigInteger.ONE.shiftLeft(72).dec(), (unsigned.upper as lumos.proof.range.Bound.Finite).value)
    }

    @Test
    fun arithmeticAndSubsetChecksAreConservative() {
        val x = Range(BoundForTest.finite(10), BoundForTest.finite(20))
        val y = Range(BoundForTest.finite(-3), BoundForTest.finite(4))
        assertEquals(Range(BoundForTest.finite(7), BoundForTest.finite(24)), x.add(y))
        assertEquals(Range(BoundForTest.finite(6), BoundForTest.finite(23)), x.sub(y))
        assertEquals(Range(BoundForTest.finite(-60), BoundForTest.finite(80)), x.mul(y))
        assertTrue(Range.singleton(BigInteger.TEN).isSubsetOf(Range.ofBits(SemaType.I32)))
        assertFalse(Range.singleton(BigInteger.valueOf(Int.MAX_VALUE.toLong() + 1)).isSubsetOf(Range.ofBits(SemaType.I32)))
    }

    @Test
    fun violationModelUsesActualBoundary() {
        val range = Range.singleton(BigInteger.valueOf(Int.MAX_VALUE.toLong() + 1))
        assertEquals(BigInteger.valueOf(2147483648), range.firstViolationOf(SemaType.I32))
    }
}

private object BoundForTest {
    fun finite(value: Long): lumos.proof.range.Bound.Finite = lumos.proof.range.Bound.Finite(BigInteger.valueOf(value))
}
