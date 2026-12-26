package lumos

import lumos.ast.core.CoreIntLit
import lumos.proof.ProofResult
import lumos.proof.range.Bound
import lumos.proof.range.BoundsProof
import lumos.proof.range.Range
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertTrue

/** 共享数组下标证明内核的正反例测试。 */
class BoundsProofTest {
    private fun index(value: Long) = CoreIntLit(BigInteger.valueOf(value), null, lumos.ast.SemaType.I32, lumos.shared.diag.Span.none)

    @Test
    fun finiteRangeInsideLengthIsProven() {
        val proof = BoundsProof.proveIndex(index(0), index(0), Range(Bound.Finite(BigInteger.ZERO), Bound.Finite(BigInteger.TWO)), BigInteger.valueOf(3))
        assertTrue(proof is ProofResult.Proven)
    }

    @Test
    fun upperBoundaryIsRejected() {
        val proof = BoundsProof.proveIndex(index(3), index(3), Range(Bound.Finite(BigInteger.ZERO), Bound.Finite(BigInteger.valueOf(3))), BigInteger.valueOf(3))
        assertTrue(proof is ProofResult.Counterexample)
    }

    @Test
    fun negativeLowerBoundIsRejected() {
        val proof = BoundsProof.proveIndex(index(0), index(0), Range(Bound.Finite(BigInteger.ONE.negate()), Bound.Finite(BigInteger.ONE)), BigInteger.valueOf(3))
        assertTrue(proof is ProofResult.Counterexample)
    }

    @Test
    fun unknownOrInfiniteRangesAreRejected() {
        val proof = BoundsProof.proveIndex(index(0), index(0), Range.FULL, BigInteger.valueOf(3))
        assertTrue(proof is ProofResult.Counterexample)
        val empty = BoundsProof.proveIndex(index(0), index(0), Range.EMPTY, BigInteger.valueOf(3))
        assertTrue(empty is ProofResult.Counterexample)
    }

    @Test
    fun knownMaxLengthRefutesDisjointRange() {
        val four = BigInteger.valueOf(4)
        // 长度上界已知(定长数组):下标区间与 [0, 4) 完全不相交,证出为假
        val above = BoundsProof.proveIndex(index(7), index(7), Range.singleton(BigInteger.valueOf(7)), four, four)
        assertTrue(above is ProofResult.Refuted)
        val negative = BoundsProof.proveIndex(
            index(0), index(0),
            Range(Bound.Finite(BigInteger.valueOf(-2)), Bound.Finite(BigInteger.valueOf(-1))), four, four,
        )
        assertTrue(negative is ProofResult.Refuted)
        // 部分相交仍是未证明;长度上界未知(动态数组)不判定证出为假
        val overlap = BoundsProof.proveIndex(
            index(5), index(5),
            Range(Bound.Finite(BigInteger.TWO), Bound.Finite(BigInteger.valueOf(5))), four, four,
        )
        assertTrue(overlap is ProofResult.Counterexample)
        val unknownMax = BoundsProof.proveIndex(index(7), index(7), Range.singleton(BigInteger.valueOf(7)), four)
        assertTrue(unknownMax is ProofResult.Counterexample)
    }
}
