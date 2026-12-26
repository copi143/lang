package lumos.proof

import lumos.ast.SemaType
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreNode
import lumos.proof.range.Range
import java.math.BigInteger

/** 证明语义版本；优化规则必须声明自己适用于哪一种算术语义。 */
internal data class SemanticsVersion(val id: String) {
    companion object {
        val WrapV1 = SemanticsVersion("wrap-v1")
        val CheckedArithmeticV1 = SemanticsVersion("checked-arithmetic-v1")
        val BoundsV1 = SemanticsVersion("bounds-v1")
    }
}

/** 编译器各子系统共享的证明谓词。Recast 的 ProofObligation 也实现此接口。 */
internal interface Predicate {
    data class InRange(val expression: CoreExpr, val type: SemaType.Bits) : Predicate

    /** [expression] 的区间包含于任意给定的 [domain]（移位量界、cast 目标域等非类型值域目标）。 */
    data class InRangeOf(val expression: CoreExpr, val domain: Range) : Predicate

    /** [expression] 的区间不含 [value]（除法 `MIN / -1`、一元负号 `MIN` 等点值排除）。 */
    data class NotEqual(val expression: CoreExpr, val value: BigInteger) : Predicate
    data class Equivalent(val left: CoreExpr, val right: CoreExpr) : Predicate
    data class InBounds(val index: CoreExpr, val receiver: CoreNode) : Predicate
    data class KnownRange(val expression: CoreExpr, val range: Range) : Predicate
}

internal data class ProofRequest(
    val goal: Predicate,
    val assumptions: List<Predicate>,
    val semantics: SemanticsVersion,
)

internal data class ProofCertificate(
    val id: String,
    val request: ProofRequest,
    val backend: String,
    val factsHash: String,
    val derivation: List<String>,
)

internal data class CounterexampleModel(
    val values: Map<String, String>,
    val path: List<String> = emptyList(),
)

/**
 * 证明结果的三态:成立 / 证出为假 / 未证明。
 *
 * - [Proven]:目标在全部前提下成立,检查可以消除;
 * - [Refuted]:目标必然不成立(表达式的值域非空且与目标域完全不相交),到达该点的每次执行都违反目标;
 * - [Counterexample] / [Unknown]:未能证明——目标可能成立也可能不成立,运行时检查必须保留。
 */
internal sealed interface ProofResult {
    data class Proven(val certificate: ProofCertificate) : ProofResult

    /** 证出为假;[model] 的 `computedRange` 与 `targetDomain` 给出互相排斥的两个值域。 */
    data class Refuted(val model: CounterexampleModel) : ProofResult

    /** 未证明;[model] 是值域里一个可能违反目标的见证值,不表示目标必然不成立。 */
    data class Counterexample(val model: CounterexampleModel) : ProofResult
    data class Unknown(val reason: String) : ProofResult
}

internal interface ProofBackend {
    val name: String
    fun prove(request: ProofRequest): ProofResult
}

/** 每次函数分析独立创建；没有跨编译的全局事实状态。 */
internal class ProofContext(
    val semantics: SemanticsVersion,
    private val backend: ProofBackend,
) {
    var epoch: Long = 0
        private set

    fun prove(request: ProofRequest): ProofResult = backend.prove(request)

    fun invalidate() {
        epoch++
    }
}

internal object ProgramProofEngine {
    fun prove(context: ProofContext, request: ProofRequest): ProofResult = context.prove(request)
}
