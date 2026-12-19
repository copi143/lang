package lumos.proof.range

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.LocalSymbol
import lumos.ast.SemaType
import lumos.ast.core.CoreBinaryExpr
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIntLit
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreUnaryMinus
import lumos.ast.core.CoreZeroExpr
import lumos.proof.CounterexampleModel
import lumos.proof.Predicate
import lumos.proof.ProofBackend
import lumos.proof.ProofCertificate
import lumos.proof.ProofRequest
import lumos.proof.ProofResult
import lumos.shared.diag.Span
import java.math.BigInteger

/** 局部表达式值域求值；无法精确求值时一律回退到该类型的全域。 */
internal class RangeAnalysis(private val environment: RangeEnvironment) {
    fun rangeOf(expr: CoreExpr): Range = when (expr) {
        is CoreIntLit -> Range.singleton(expr.value)
        is CoreNameExpr -> environment[expr.name]?.range ?: RangeEnvironment.fullRange(expr.type)
        is CoreUnaryMinus -> rangeOf(expr.inner).negate()
        is CoreBinaryExpr -> when (expr.op) {
            BinOp.Add -> rangeOf(expr.left).add(rangeOf(expr.right))
            BinOp.Sub -> rangeOf(expr.left).sub(rangeOf(expr.right))
            BinOp.Mul -> rangeOf(expr.left).mul(rangeOf(expr.right))
            else -> RangeEnvironment.fullRange(expr.type)
        }
        is CoreZeroExpr -> RangeEnvironment.fullRange(expr.type)
        is lumos.ast.core.CoreTrapExpr -> Range.EMPTY
        else -> RangeEnvironment.fullRange(expr.type)
    }

    fun prove(request: ProofRequest): ProofResult {
        val goal = request.goal as? Predicate.InRange ?: return ProofResult.Unknown("range-v1 只接受 InRange 目标")
        val range = rangeOf(goal.expression)
        val domain = Range.ofBits(goal.type)
        if (range.isSubsetOf(domain)) {
            return ProofResult.Proven(
                ProofCertificate(
                    id = "range-${goal.expression.hashCode().toString(16)}",
                    request = request,
                    backend = "range-v1",
                    factsHash = request.assumptions.hashCode().toString(16),
                    derivation = listOf("expr range = $range", "target domain = $domain", "range ⊆ domain"),
                ),
            )
        }
        val violation = range.firstViolationOf(goal.type)
        return ProofResult.Counterexample(
            CounterexampleModel(
                values = mapOf(
                    "computedRange" to range.toString(),
                    "targetDomain" to domain.toString(),
                    "example" to (violation?.toString() ?: "unknown"),
                ),
            ),
        )
    }
}

internal data class RangeFact(val type: SemaType, val range: Range, val condition: CoreExpr? = null)

internal class RangeEnvironment private constructor(
    private val facts: MutableMap<String, RangeFact>,
) {
    operator fun get(name: String): RangeFact? = facts[name]
    fun names(): Set<String> = facts.keys

    fun with(name: String, type: SemaType, range: Range, condition: CoreExpr? = null): RangeEnvironment {
        val next = HashMap(facts)
        next[name] = RangeFact(type, range, condition)
        return RangeEnvironment(next)
    }

    fun widen(name: String): RangeEnvironment {
        val current = facts[name] ?: return this
        return with(name, current.type, fullRange(current.type))
    }

    fun widenAll(): RangeEnvironment {
        val next = HashMap<String, RangeFact>()
        for ((name, fact) in facts) next[name] = RangeFact(fact.type, fullRange(fact.type))
        return RangeEnvironment(next)
    }

    fun merge(other: RangeEnvironment): RangeEnvironment {
        val next = HashMap(facts)
        for ((name, fact) in other.facts) {
            val existing = facts[name]
            next[name] = if (existing == null) {
                fact
            } else {
                RangeFact(fact.type, existing.range.union(fact.range), existing.condition?.takeIf { it == fact.condition })
            }
        }
        return RangeEnvironment(next)
    }

    fun restoreLocals(parent: RangeEnvironment): RangeEnvironment {
        val next = HashMap(facts)
        next.keys.retainAll(parent.names())
        return RangeEnvironment(next)
    }

    fun narrow(cond: CoreExpr, truth: Boolean): RangeEnvironment = narrowCondition(cond, truth, this)

    companion object {
        fun initial(function: CoreFunction): RangeEnvironment {
            val facts = HashMap<String, RangeFact>()
            for (param in function.params) {
                facts[param.name] = RangeFact(param.type, fullRange(param.type))
            }
            return RangeEnvironment(facts)
        }

        fun fullRange(type: SemaType): Range = (type as? SemaType.Bits)?.let(Range::ofBits) ?: Range.FULL
    }
}

internal class RangeProofBackend(private val analysis: RangeAnalysis) : ProofBackend {
    override val name: String = "range-v1"
    override fun prove(request: ProofRequest): ProofResult = analysis.prove(request)
}

private fun narrowCondition(cond: CoreExpr, truth: Boolean, env: RangeEnvironment): RangeEnvironment {
    if (cond is lumos.ast.core.CoreBlockExpr) {
        var scoped = env
        var last: CoreExpr? = null
        for (stmt in cond.block.stmts) {
            when (stmt) {
                is lumos.ast.core.CoreBindStmt -> {
                    val value = stmt.value
                    val condition = when (value) {
                        is CoreBinaryExpr -> value
                        is CoreNameExpr -> scoped[value.name]?.condition
                        else -> null
                    }
                    scoped = scoped.with(stmt.name, value.type, RangeAnalysis(scoped).rangeOf(value), condition)
                }
                is lumos.ast.core.CoreExprStmt -> last = stmt.expr
                else -> return env
            }
        }
        return last?.let { narrowCondition(it, truth, scoped) } ?: env
    }
    if (cond is CoreNameExpr) {
        val nested = env[cond.name]?.condition ?: return env
        return narrowCondition(nested, truth, env)
    }
    if (cond !is CoreBinaryExpr) return env
    if (cond.op == BinOp.BoolAnd || cond.op == BinOp.BoolOr) {
        val refineBoth = (cond.op == BinOp.BoolAnd && truth) || (cond.op == BinOp.BoolOr && !truth)
        if (!refineBoth) return env
        val left = narrowCondition(cond.left, truth, env)
        return narrowCondition(cond.right, truth, left)
    }
    val operation = if (truth) cond.op else cond.op.inverted() ?: return env
    val name = (cond.left as? CoreNameExpr)?.name ?: return env
    val current = env[name] ?: return env
    val other = RangeAnalysis(env).rangeOf(cond.right)
    if (other.lower !is lumos.proof.range.Bound.Finite || other.upper !is lumos.proof.range.Bound.Finite) return env
    val lower = other.lower.value
    val upper = other.upper.value
    val narrowed = when (operation) {
        BinOp.Lt -> Range(current.range.lower, minFinite(current.range.upper, upper.dec()))
        BinOp.Le -> Range(current.range.lower, minFinite(current.range.upper, upper))
        BinOp.Gt -> Range(maxFinite(current.range.lower, lower.inc()), current.range.upper)
        BinOp.Ge -> Range(maxFinite(current.range.lower, lower), current.range.upper)
        BinOp.Eq -> if (lower == upper) Range.singleton(lower).intersect(current.range) else current.range
        BinOp.Ne -> if (lower == upper && current.range.lower == current.range.upper &&
            current.range.lower is lumos.proof.range.Bound.Finite &&
            (current.range.lower as lumos.proof.range.Bound.Finite).value == lower
        ) Range.EMPTY else current.range
        else -> current.range
    }
    return env.with(name, current.type, narrowed.clampTo(current.type as? SemaType.Bits ?: return env))
}

private fun BinOp.inverted(): BinOp? = when (this) {
    BinOp.Lt -> BinOp.Ge
    BinOp.Le -> BinOp.Gt
    BinOp.Gt -> BinOp.Le
    BinOp.Ge -> BinOp.Lt
    BinOp.Eq -> BinOp.Ne
    BinOp.Ne -> BinOp.Eq
    else -> null
}

private fun minFinite(a: lumos.proof.range.Bound, b: BigInteger): lumos.proof.range.Bound =
    if (a is lumos.proof.range.Bound.Finite && a.value < b) a else lumos.proof.range.Bound.Finite(b)

private fun maxFinite(a: lumos.proof.range.Bound, b: BigInteger): lumos.proof.range.Bound =
    if (a is lumos.proof.range.Bound.Finite && a.value > b) a else lumos.proof.range.Bound.Finite(b)
