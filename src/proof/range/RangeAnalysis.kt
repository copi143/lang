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
            BinOp.Shl -> shiftRange(expr) { base, power -> base.mul(Range.singleton(power)) }
            BinOp.Shr -> shiftRange(expr) { base, power -> base.shr(power) }
            else -> RangeEnvironment.fullRange(expr.type)
        }
        is CoreZeroExpr -> RangeEnvironment.fullRange(expr.type)
        is lumos.ast.core.CoreCallExpr -> lenRangeOf(expr)
        is lumos.ast.core.CoreTrapExpr -> Range.EMPTY
        else -> RangeEnvironment.fullRange(expr.type)
    }

    /** `len(xs)` 内建调用的区间 = 实参数组长度的事实;其他调用保守回退全域。 */
    private fun lenRangeOf(expr: lumos.ast.core.CoreCallExpr): Range {
        val callee = expr.callee as? CoreNameExpr ?: return RangeEnvironment.fullRange(expr.type)
        if (callee.name != "len" || expr.args.size != 1) return RangeEnvironment.fullRange(expr.type)
        return arrayLengthOf(expr.args.single())
    }

    /**
     * 移位的区间：移位量是编译期常量且落在 `[0, width)` 内才给出精确结果
     * （左移 = 乘 2^k，右移 = 除以 2^k 向下取整）；否则保守回退到类型全域。
     */
    private fun shiftRange(expr: CoreBinaryExpr, combine: (Range, BigInteger) -> Range): Range {
        val type = expr.type as? SemaType.Bits ?: return RangeEnvironment.fullRange(expr.type)
        val amount = constantOf(expr.right) ?: return RangeEnvironment.fullRange(type)
        if (amount.signum() < 0 || amount >= BigInteger.valueOf(type.width.toLong())) {
            return RangeEnvironment.fullRange(type)
        }
        return combine(rangeOf(expr.left), BigInteger.ONE.shiftLeft(amount.toInt()))
    }

    /** 区间两端重合时的唯一值；无法精确求值返回 null。 */
    private fun constantOf(expr: CoreExpr): BigInteger? {
        val range = rangeOf(expr)
        val lower = range.lower as? Bound.Finite ?: return null
        val upper = range.upper as? Bound.Finite ?: return null
        return lower.value.takeIf { it == upper.value }
    }

    fun arrayLengthOf(expr: lumos.ast.core.CoreNode): Range {
        ((expr as? CoreExpr)?.type as? SemaType.Array)?.size?.let { return Range.singleton(BigInteger.valueOf(it.toLong())) }
        return when (expr) {
            is CoreNameExpr -> environment[expr.name]?.arrayLength ?: RangeEnvironment.fullNonnegative()
            is lumos.ast.core.CoreNameLValue -> environment[expr.name]?.arrayLength ?: RangeEnvironment.fullNonnegative()
            is lumos.ast.core.CoreArrayLit -> Range.singleton(BigInteger.valueOf(expr.elements.size.toLong()))
            is lumos.ast.core.CoreMutNewExpr -> arrayLengthOf(expr.value)
            is lumos.ast.core.CoreCallExpr -> {
                val callee = expr.callee as? CoreNameExpr
                when {
                    // len(xs) 的长度 = xs 的长度事实(外层调用 arrayLengthOf 递归取值)
                    callee?.name == "len" && expr.args.size == 1 -> arrayLengthOf(expr.args.single())
                    callee?.name == "array" && expr.args.size == 1 -> rangeOf(expr.args.single())
                    else -> RangeEnvironment.fullNonnegative()
                }
            }
            else -> RangeEnvironment.fullNonnegative()
        }
    }

    fun prove(request: ProofRequest): ProofResult {
        return when (val goal = request.goal) {
            is Predicate.InRange -> proveSubset(request, goal.expression, Range.ofBits(goal.type))
            is Predicate.InRangeOf -> proveSubset(request, goal.expression, goal.domain)
            is Predicate.NotEqual -> proveNotEqual(request, goal.expression, goal.value)
            is Predicate.InBounds -> BoundsProof.proveIndex(
                goal.index,
                goal.receiver,
                rangeOf(goal.index),
                arrayLengthOf(goal.receiver).lower.let { bound ->
                    (bound as? Bound.Finite)?.value ?: BigInteger.ZERO
                },
            )
            else -> ProofResult.Unknown("range-v1 只接受 InRange/InRangeOf/NotEqual/InBounds 目标")
        }
    }

    /** 子集目标（InRange/InRangeOf）的公共证明形态：区间 ⊆ 目标域，否则给出越界点反例。 */
    private fun proveSubset(request: ProofRequest, expression: CoreExpr, domain: Range): ProofResult {
        val range = rangeOf(expression)
        if (range.isSubsetOf(domain)) {
            return ProofResult.Proven(
                ProofCertificate(
                    id = "range-${expression.hashCode().toString(16)}",
                    request = request,
                    backend = "range-v1",
                    factsHash = request.assumptions.hashCode().toString(16),
                    derivation = listOf("expr range = $range", "target domain = $domain", "range ⊆ domain"),
                ),
            )
        }
        val violation = when {
            range.lower is Bound.Finite && domain.lower is Bound.Finite && range.lower.value < domain.lower.value -> range.lower.value
            range.upper is Bound.Finite && domain.upper is Bound.Finite && range.upper.value > domain.upper.value -> range.upper.value
            else -> null
        }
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

    /** 点值排除目标（NotEqual）：区间与排除值不相交即可证。 */
    private fun proveNotEqual(request: ProofRequest, expression: CoreExpr, value: BigInteger): ProofResult {
        val range = rangeOf(expression)
        if (value !in range) {
            return ProofResult.Proven(
                ProofCertificate(
                    id = "neq-${expression.hashCode().toString(16)}",
                    request = request,
                    backend = "range-v1",
                    factsHash = request.assumptions.hashCode().toString(16),
                    derivation = listOf("expr range = $range", "excluded value = $value", "value ∉ range"),
                ),
            )
        }
        return ProofResult.Counterexample(
            CounterexampleModel(
                values = mapOf(
                    "computedRange" to range.toString(),
                    "excluded" to value.toString(),
                    "example" to value.toString(),
                ),
            ),
        )
    }
}

internal data class RangeFact(
    val type: SemaType,
    val range: Range,
    val condition: CoreExpr? = null,
    val arrayLength: Range? = null,
    /**
     * 不可变绑定(val/参数):值域事实跨循环迭代稳定,宽化时保留——
     * 使 `assert i < limit` 等 val 边界的不变量可参与收窄。
     */
    val immutable: Boolean = false,
)

internal class RangeEnvironment private constructor(
    private val facts: MutableMap<String, RangeFact>,
) {
    operator fun get(name: String): RangeFact? = facts[name]
    fun names(): Set<String> = facts.keys

    fun with(
        name: String,
        type: SemaType,
        range: Range,
        condition: CoreExpr? = null,
        arrayLength: Range? = null,
        immutable: Boolean = false,
    ): RangeEnvironment {
        val next = HashMap(facts)
        next[name] = RangeFact(type, range, condition, arrayLength, immutable)
        return RangeEnvironment(next)
    }

    fun widen(name: String): RangeEnvironment {
        val current = facts[name] ?: return this
        return with(name, current.type, fullRange(current.type), arrayLength = current.arrayLength, immutable = current.immutable)
    }

    /**
     * 全部值域事实宽化(循环迭代间 var 事实不覆盖后续轮次)。数组长度事实
     * 保留:长度随对象本身,赋值重绑有 [with] 覆盖,COW 副本长度不变;
     * 不可变绑定(val/参数)的值域事实同样保留,循环内不失效。
     */
    fun widenAll(): RangeEnvironment {
        val next = HashMap<String, RangeFact>()
        for ((name, fact) in facts) {
            next[name] = if (fact.immutable) {
                fact
            } else {
                RangeFact(fact.type, fullRange(fact.type), arrayLength = fact.arrayLength)
            }
        }
        return RangeEnvironment(next)
    }

    fun merge(other: RangeEnvironment): RangeEnvironment {
        val next = HashMap(facts)
        for ((name, fact) in other.facts) {
            val existing = facts[name]
            next[name] = if (existing == null) {
                fact
            } else {
                val length = when {
                    existing.arrayLength == null -> fact.arrayLength
                    fact.arrayLength == null -> existing.arrayLength
                    else -> existing.arrayLength.union(fact.arrayLength)
                }
                RangeFact(fact.type, existing.range.union(fact.range), existing.condition?.takeIf { it == fact.condition }, length, existing.immutable && fact.immutable)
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
                facts[param.name] = RangeFact(
                    param.type,
                    fullRange(param.type),
                    arrayLength = (param.type as? SemaType.Array)?.let { fullNonnegative() },
                    immutable = param.kind == BindKind.Val,
                )
            }
            return RangeEnvironment(facts)
        }

        fun fullNonnegative(): Range = Range(Bound.Finite(BigInteger.ZERO), Bound.PositiveInfinity)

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
                    scoped = scoped.with(stmt.name, value.type, RangeAnalysis(scoped).rangeOf(value), condition, immutable = stmt.kind == BindKind.Val)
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
    return env.with(name, current.type, narrowed.clampTo(current.type as? SemaType.Bits ?: return env), arrayLength = current.arrayLength, immutable = current.immutable)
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
