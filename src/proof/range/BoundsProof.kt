package lumos.proof.range

import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreIntLit
import lumos.ast.core.CoreNode
import lumos.proof.Predicate
import lumos.proof.ProofCertificate
import lumos.proof.ProofRequest
import lumos.proof.ProofResult
import java.math.BigInteger

/**
 * 数组下标边界证明的共享内核。
 *
 * 所有消费者（BoundsProve / CheckedArithmetic）都把已有的下标区间与长度事实
 * 归约到这里；这里只判定 `0 ≤ index < length`，不再保留各自版本的判定式。
 */
internal object BoundsProof {
    fun proveIndex(
        index: CoreExpr,
        receiver: CoreNode,
        indexRange: Range,
        length: BigInteger,
    ): ProofResult {
        if (length.signum() <= 0 || indexRange.isEmpty) return notProven(indexRange, length)
        val lower = indexRange.lower
        val upper = indexRange.upper
        if (lower !is Bound.Finite || upper !is Bound.Finite) return notProven(indexRange, length)
        if (lower.value.signum() < 0 || upper.value >= length) return notProven(indexRange, length)

        val request = ProofRequest(
            goal = Predicate.InBounds(index, receiver),
            assumptions = listOf(
                Predicate.KnownRange(index, indexRange),
                Predicate.KnownRange(index, Range.singleton(length)),
            ),
            semantics = lumos.proof.SemanticsVersion.BoundsV1,
        )
        return ProofResult.Proven(
            ProofCertificate(
                id = "bounds-${index.hashCode().toString(16)}",
                request = request,
                backend = "bounds-v1",
                factsHash = request.assumptions.hashCode().toString(16),
                derivation = listOf(
                    "index range = $indexRange",
                    "array length = $length",
                    "0 ≤ index < length",
                ),
            ),
        )
    }

    private fun notProven(indexRange: Range, length: BigInteger): ProofResult = ProofResult.Counterexample(
        lumos.proof.CounterexampleModel(
            values = mapOf(
                "indexRange" to indexRange.toString(),
                "arrayLength" to length.toString(),
            ),
        ),
    )
}
