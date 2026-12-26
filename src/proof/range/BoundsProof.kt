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
 * （调用方只在它可靠时给出：定长数组取自类型，动态数组取自长度事实——换绑与
 * 盒内容替换都会让事实失效）；给出后，下标区间与 `[0, maxLength)` 完全不相交
 * 即证出为假。长度上界未知时不判定证出为假。
 */
internal object BoundsProof {
    fun proveIndex(
        index: CoreExpr,
        receiver: CoreNode,
        indexRange: Range,
        length: BigInteger,
        maxLength: BigInteger? = null,
    ): ProofResult {
        val lower = indexRange.lower
        val upper = indexRange.upper
        if (indexRange.isEmpty || length.signum() < 0 || lower !is Bound.Finite || upper !is Bound.Finite) {
            return notProven(indexRange, length)
        }
        if (length.signum() > 0 && lower.value.signum() >= 0 && upper.value < length) {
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
        // 证出为假:长度上界可靠已知,且下标区间与合法范围 [0, maxLength) 完全不相交。
        // 长度下界未知(length = 0)时证明不了在界,上界已知时仍可判定必然越界。
        val max = maxLength
        val valid = max
            ?.takeIf { it >= length && it.signum() >= 0 }
            ?.let { Range(Bound.Finite(BigInteger.ZERO), Bound.Finite(it.dec())) }
            ?: return notProven(indexRange, length)
        if (!indexRange.intersect(valid).isEmpty) return notProven(indexRange, length)
        // 上界与下界重合即长度恰为 maxLength(含空数组);只有上界时说「至多」。
        val exact = max == length
        return ProofResult.Refuted(
            lumos.proof.CounterexampleModel(
                values = mapOf(
                    "computedRange" to indexRange.describe(),
                    "targetDomain" to if (valid.isEmpty) "不存在" else valid.describe(),
                    (if (exact) "arrayLength" else "arrayLengthAtMost") to max.toString(),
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
