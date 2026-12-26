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
 *
 * [length] 是数组长度的下界，只够用来证明在界。[maxLength] 是长度的上界
 * （调用方只在它可靠时给出，比如定长数组取自类型的长度）；给出后，下标区间
 * 与 `[0, maxLength)` 完全不相交即证出为假。长度上界未知时不判定证出为假：
 * 动态数组的真实长度可能长于事实里记录的值。
 */
internal object BoundsProof {
    fun proveIndex(
        index: CoreExpr,
        receiver: CoreNode,
        indexRange: Range,
        length: BigInteger,
        maxLength: BigInteger? = null,
    ): ProofResult {
        if (length.signum() <= 0 || indexRange.isEmpty) return notProven(indexRange, length)
        val lower = indexRange.lower
        val upper = indexRange.upper
        if (lower !is Bound.Finite || upper !is Bound.Finite) return notProven(indexRange, length)
        if (lower.value.signum() < 0 || upper.value >= length) {
            // 证出为假:长度上界可靠已知,且下标区间与合法范围 [0, maxLength) 完全不相交。
            val valid = maxLength
                ?.takeIf { it >= length }
                ?.let { Range(Bound.Finite(BigInteger.ZERO), Bound.Finite(it.dec())) }
            if (valid == null || !indexRange.intersect(valid).isEmpty) return notProven(indexRange, length)
            return ProofResult.Refuted(
                lumos.proof.CounterexampleModel(
                    values = mapOf(
                        "computedRange" to indexRange.describe(),
                        "targetDomain" to valid.describe(),
                        "arrayLength" to maxLength.toString(),
                    ),
                ),
            )
        }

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
