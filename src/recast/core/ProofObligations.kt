package lumos.recast.core

import lumos.ast.NumArith
import lumos.ast.core.CoreBinaryExpr
import lumos.ast.core.CoreIntLit
import lumos.proof.Predicate
import java.math.BigInteger

/** 证明与运行时共享的实例义务；不是证明本身，因此运行时可以低成本检查而无需重跑证明器。 */
internal sealed interface ProofObligation : Predicate {
    data object WidthRange : ProofObligation
    data object RawValueDomain : ProofObligation
    data object LiteralsInRange : ProofObligation
    data class UnsignedValue(val meta: String) : ProofObligation
    data class PowerOfTwoConstant(val meta: String) : ProofObligation
    data class ShiftBound(val amount: ShiftAmount) : ProofObligation
}

internal sealed interface ShiftAmount {
    data class Literal(val value: BigInteger) : ShiftAmount
    data class Log2(val meta: String) : ShiftAmount
}

/** 从规则结构提取义务，证明证书和 CoreRuleSchema/运行时 guard 共用这一入口。 */
internal object ProofObligations {
    fun fromRule(match: RuleExpr, replacement: RuleExpr, guards: List<RuleGuard>): List<ProofObligation> = buildList {
        add(ProofObligation.WidthRange)
        add(ProofObligation.RawValueDomain)
        add(ProofObligation.LiteralsInRange)
        val typeGuard = guards.singleOrNull { it.predicate in setOf("integer", "unsigned") }
        if (typeGuard?.predicate == "unsigned") add(ProofObligation.UnsignedValue(typeGuard.argument))
        val constants = guards.filter { it.predicate == "pow2" }.map { it.argument }.distinct()
        constants.forEach { add(ProofObligation.PowerOfTwoConstant(it)) }
        val shifts = shiftAmounts(match, constants.toSet()) + shiftAmounts(replacement, constants.toSet())
        shifts.distinctBy { it.display }.sortedBy { it.display }.forEach { add(ProofObligation.ShiftBound(it)) }
    }

    val ProofObligation.assumption: String
        get() = when (this) {
            ProofObligation.WidthRange -> "N ∈ [2, 65536]"
            ProofObligation.RawValueDomain -> "x 是 N 位原始位模式，0 ≤ x < 2^N"
            ProofObligation.LiteralsInRange -> "规则字面量均在对应 iN/uN 的数学值域内"
            is ProofObligation.UnsignedValue -> "$meta 按无符号整数解释"
            is ProofObligation.PowerOfTwoConstant -> "$meta = 2^k（k = log2($meta)）"
            is ProofObligation.ShiftBound -> "移位量 ${amount.display} 满足 ${amount.display} < N，不属于 poison"
        }

    private val ShiftAmount.display: String
        get() = when (this) {
            is ShiftAmount.Literal -> value.toString()
            is ShiftAmount.Log2 -> "log2($meta)"
        }

    private fun shiftAmounts(expr: RuleExpr, constants: Set<String>): List<ShiftAmount> = when (expr) {
        is RuleExpr.Unary -> shiftAmounts(expr.argument, constants)
        is RuleExpr.Binary -> buildList {
            if (expr.operator in setOf("shl", "shr")) {
                when (val right = expr.right) {
                    is RuleExpr.Literal -> {
                        if (right.value.signum() < 0) {
                            throw IllegalArgumentException("简化定理证明器拒绝：移位量不能为负数")
                        }
                        add(ShiftAmount.Literal(right.value))
                    }
                    is RuleExpr.Unary -> {
                        val meta = right.argument as? RuleExpr.Meta
                        if (right.operator != "log2" || meta == null || meta.name !in constants) {
                            throw IllegalArgumentException("简化定理证明器拒绝：移位量必须是整数字面量或 pow2 常量的 log2")
                        }
                        add(ShiftAmount.Log2(meta.name))
                    }
                    else -> throw IllegalArgumentException("简化定理证明器拒绝：移位量必须是整数字面量或 pow2 常量的 log2")
                }
            }
            addAll(shiftAmounts(expr.left, constants))
            addAll(shiftAmounts(expr.right, constants))
        }
        else -> emptyList()
    }
}

/** 运行时只解释义务，不重新生成或证明定理。 */
internal object ProofObligationChecker {
    fun matches(binary: CoreBinaryExpr, obligations: List<ProofObligation>): Boolean {
        val literal = binary.right as? CoreIntLit ?: return false
        val type = binary.integerOperandType() ?: return false
        return obligations.all { obligation ->
            when (obligation) {
                // integerOperandType 已检查 N 范围、整数算术域和三个类型位置一致。
                ProofObligation.WidthRange,
                ProofObligation.RawValueDomain,
                -> true

                ProofObligation.LiteralsInRange -> literal.isRepresentableIn(type)
                is ProofObligation.UnsignedValue -> type.arith == NumArith.Unsigned
                is ProofObligation.PowerOfTwoConstant -> powerOfTwoExponent(literal.value) != null
                is ProofObligation.ShiftBound -> {
                    val amount = when (val value = obligation.amount) {
                        is ShiftAmount.Literal -> value.value.shiftAmountToInt()
                        is ShiftAmount.Log2 -> powerOfTwoExponent(literal.value)
                    }
                    type.shift && amount != null && amount >= 0 && amount < type.width
                }
            }
        }
    }
}

private fun BigInteger.shiftAmountToInt(): Int? =
    if (signum() >= 0 && this <= BigInteger.valueOf(Int.MAX_VALUE.toLong())) toInt() else null
