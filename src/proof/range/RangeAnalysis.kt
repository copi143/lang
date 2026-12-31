package lumos.proof.range

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.FunSymbol
import lumos.ast.LocalSymbol
import lumos.ast.SemaType
import lumos.ast.core.*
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
                    // 负长度在运行期直接终止(rt_new_array: negative array),构造之后的长度事实按非负记录。
                    callee?.name == "array" && expr.args.size == 1 ->
                        rangeOf(expr.args.single()).intersect(RangeEnvironment.fullNonnegative())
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
            is Predicate.InBounds -> {
                val length = arrayLengthOf(goal.receiver)
                BoundsProof.proveIndex(
                    goal.index,
                    goal.receiver,
                    rangeOf(goal.index),
                    (length.lower as? Bound.Finite)?.value ?: BigInteger.ZERO,
                    // 长度上界定长数组取自类型、动态数组取自长度事实:证出为假只认它。
                    (length.upper as? Bound.Finite)?.value,
                )
            }
            else -> ProofResult.Unknown("range-v1 只接受 InRange/InRangeOf/NotEqual/InBounds 目标")
        }
    }

    /**
     * 子集目标（InRange/InRangeOf）的公共证明形态：区间 ⊆ 目标域即成立；区间非空
     * 且与目标域完全不相交即证出为假；其余是未证明，附区间端点上的可能越界值。
     */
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
        if (!range.isEmpty && range.intersect(domain).isEmpty) {
            return ProofResult.Refuted(
                CounterexampleModel(
                    values = mapOf(
                        "computedRange" to range.describe(),
                        "targetDomain" to domain.describe(),
                    ),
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

    /**
     * 点值排除目标（NotEqual）：区间与排除值不相交即可证；区间恰为这个点即证出为假
     * （表达式必然取到被排除的值）；其余是未证明。
     */
    private fun proveNotEqual(request: ProofRequest, expression: CoreExpr, value: BigInteger): ProofResult {
        val range = rangeOf(expression)
        if (!range.isEmpty && range.lower == range.upper && value in range) {
            return ProofResult.Refuted(
                CounterexampleModel(
                    values = mapOf(
                        "computedRange" to range.describe(),
                        "excluded" to value.toString(),
                    ),
                ),
            )
        }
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
    /** 绑定/值版本:重绑、赋值、调用写回、影子声明都会换新 epoch。 */
    val epoch: Long = 0L,
    /** condition 记录时各引用名字的 epoch;任一名字 epoch 变化即条件事实失效。 */
    val conditionDeps: Map<String, Long> = emptyMap(),
)

internal class RangeEnvironment private constructor(
    private val facts: MutableMap<String, RangeFact>,
    private val nextEpoch: Long = 0L,
    /** 路径已被值域事实排除(不可达):空值域收窄、常量假条件或矛盾条件。 */
    val unreachable: Boolean = false,
) {
    operator fun get(name: String): RangeFact? = facts[name]
    fun names(): Set<String> = facts.keys

    /** 标记当前路径不可达;已不可达时保持原环境。 */
    fun markUnreachable(): RangeEnvironment =
        if (unreachable) this else RangeEnvironment(HashMap(facts), nextEpoch, true)

    /** 条件事实在当前环境仍有效时返回条件表达式;引用名字已换绑则返回 null。 */
    fun validCondition(name: String): CoreExpr? {
        val fact = facts[name] ?: return null
        val cond = fact.condition ?: return null
        for ((dep, epoch) in fact.conditionDeps) {
            if ((facts[dep]?.epoch ?: -1L) != epoch) return null
        }
        return cond
    }

    /** 有效条件事实的依赖快照;条件已失效返回空表。 */
    fun conditionDeps(name: String): Map<String, Long> =
        facts[name]?.takeIf { validCondition(name) != null }?.conditionDeps ?: emptyMap()

    fun with(
        name: String,
        type: SemaType,
        range: Range,
        condition: CoreExpr? = null,
        arrayLength: Range? = null,
        immutable: Boolean = false,
        /** true = 新绑定/新值(换 epoch,使引用该名字的旧条件事实失效)。 */
        fresh: Boolean = false,
        /** 从其他事实复制 condition 时沿用其依赖快照,避免按当前 epoch 重算。 */
        conditionDeps: Map<String, Long>? = null,
    ): RangeEnvironment {
        val existing = facts[name]
        val newBinding = fresh || existing == null
        val epoch = if (newBinding) nextEpoch else existing!!.epoch
        val nextCounter = if (newBinding) nextEpoch + 1 else nextEpoch
        val deps = if (condition == null) emptyMap() else conditionDeps ?: depsOf(condition, facts)
        val next = HashMap(facts)
        next[name] = RangeFact(type, range, condition, arrayLength, immutable, epoch, deps)
        return RangeEnvironment(next, nextCounter, unreachable || range.isEmpty)
    }

    fun widen(name: String): RangeEnvironment {
        val current = facts[name] ?: return this
        return with(name, current.type, fullRange(current.type), arrayLength = current.arrayLength, immutable = current.immutable)
    }

    /**
     * 全部值域事实宽化(循环迭代间 var 事实不覆盖后续轮次)。数组长度事实
     * 保留:长度随对象本身,赋值重绑有 [with] 覆盖,COW 副本长度不变;
     * 不可变绑定(val/参数)的值域事实同样保留,循环内不失效。
     * 循环域内被重绑的名字由调用方在宽化后单独清空长度/换 epoch。
     */
    fun widenAll(): RangeEnvironment {
        val next = HashMap<String, RangeFact>()
        for ((name, fact) in facts) {
            next[name] = if (fact.immutable) {
                fact
            } else {
                RangeFact(fact.type, fullRange(fact.type), arrayLength = fact.arrayLength, epoch = fact.epoch)
            }
        }
        return RangeEnvironment(next, nextEpoch, unreachable)
    }

    fun merge(other: RangeEnvironment): RangeEnvironment {
        // 不可达路径不参与合并:只有可达一侧的事实约束后续代码。
        if (unreachable && !other.unreachable) return other
        if (!unreachable && other.unreachable) return this
        val next = HashMap(facts)
        var counter = maxOf(nextEpoch, other.nextEpoch)
        for ((name, fact) in other.facts) {
            val existing = facts[name]
            next[name] = if (existing == null) {
                fact
            } else {
                val sameEpoch = existing.epoch == fact.epoch
                val epoch = if (sameEpoch) existing.epoch else counter++
                val length = when {
                    existing.arrayLength == null || fact.arrayLength == null -> null
                    else -> existing.arrayLength.union(fact.arrayLength)
                }
                val sameCondition = existing.condition == fact.condition && existing.conditionDeps == fact.conditionDeps
                RangeFact(
                    fact.type,
                    existing.range.union(fact.range),
                    if (sameCondition) existing.condition else null,
                    length,
                    existing.immutable && fact.immutable,
                    epoch,
                    if (sameCondition) existing.conditionDeps else emptyMap(),
                )
            }
        }
        for ((name, fact) in next.toList()) {
            if (fact.condition == null) continue
            val valid = fact.conditionDeps.all { (dep, epoch) -> (next[dep]?.epoch ?: -1L) == epoch }
            if (!valid) next[name] = fact.copy(condition = null, conditionDeps = emptyMap())
        }
        return RangeEnvironment(next, counter, unreachable)
    }

    fun restoreLocals(parent: RangeEnvironment): RangeEnvironment {
        val next = HashMap(facts)
        next.keys.retainAll(parent.names())
        return RangeEnvironment(next, maxOf(nextEpoch, parent.nextEpoch), unreachable || parent.unreachable)
    }

    /**
     * 作用域出口恢复:移除子树内新声明的局部名,并把被同名影子遮蔽的外层
     * 名字事实恢复为入口(parent)事实;未被影子声明遮蔽的外层名字保留
     * scope 内更新(赋值等)。恢复外层事实同时恢复其 epoch,使引用该名字的
     * 外层条件事实重新有效。
     */
    fun restoreScope(
        parent: RangeEnvironment,
        declared: Set<String>,
        shadowed: Map<String, RangeFact?> = emptyMap(),
    ): RangeEnvironment {
        val next = HashMap(facts)
        next.keys.retainAll(parent.names())
        for (name in declared) {
            val outer = if (name in shadowed) shadowed[name] else parent[name]
            if (outer != null) next[name] = outer else next.remove(name)
        }
        return RangeEnvironment(next, maxOf(nextEpoch, parent.nextEpoch), unreachable || parent.unreachable)
    }

    fun narrow(cond: CoreExpr, truth: Boolean): RangeEnvironment = narrowCondition(cond, truth, this)

    companion object {
        fun initial(function: CoreFunction): RangeEnvironment {
            val facts = HashMap<String, RangeFact>()
            var epoch = 0L
            for (param in function.params) {
                facts[param.name] = RangeFact(
                    param.type,
                    fullRange(param.type),
                    arrayLength = (param.type as? SemaType.Array)?.let { fullNonnegative() },
                    immutable = param.kind == BindKind.Val,
                    epoch = epoch++,
                )
            }
            return RangeEnvironment(facts, epoch)
        }

        fun fullNonnegative(): Range = Range(Bound.Finite(BigInteger.ZERO), Bound.PositiveInfinity)

        fun fullRange(type: SemaType): Range = (type as? SemaType.Bits)?.let(Range::ofBits) ?: Range.FULL
    }
}

private fun depsOf(condition: CoreExpr, facts: Map<String, RangeFact>): Map<String, Long> {
    val names = LinkedHashSet<String>()
    collectNames(condition, names)
    return names.associateWith { facts[it]?.epoch ?: -1L }
}

private fun collectNames(expr: CoreExpr, out: MutableSet<String>) {
    when (expr) {
        is CoreNameExpr -> out += expr.name
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit, is CoreTriboolLit,
        is CoreZeroExpr, is CoreFnAddrExpr, is CoreTrapExpr -> {}
        is CoreTagExpr -> collectNames(expr.value, out)
        is CorePayloadExpr -> collectNames(expr.value, out)
        is CoreUnaryMinus -> collectNames(expr.inner, out)
        is CoreCastExpr -> {
            collectNames(expr.inner, out)
            expr.dynBound?.let { collectNames(it, out) }
        }
        is CoreFieldExpr -> collectNames(expr.receiver, out)
        is CoreIndexExpr -> {
            collectNames(expr.receiver, out)
            collectNames(expr.index, out)
        }
        is CoreDerefExpr -> collectNames(expr.receiver, out)
        is CoreMutNewExpr -> collectNames(expr.value, out)
        is CoreBinaryExpr -> {
            collectNames(expr.left, out)
            collectNames(expr.right, out)
        }
        is CoreCallExpr -> {
            collectNames(expr.callee, out)
            expr.args.forEach { collectNames(it, out) }
        }
        is CoreDispatchCall -> expr.args.forEach { collectNames(it, out) }
        is CoreNewExpr -> expr.fields.forEach { collectNames(it.second, out) }
        is CoreMapLit -> expr.entries.forEach {
            collectNames(it.first, out)
            collectNames(it.second, out)
        }
        is CoreArrayLit -> expr.elements.forEach { collectNames(it, out) }
        is CoreResultExpr -> expr.args.forEach { collectNames(it, out) }
        is CoreMatchExpr -> {
            collectNames(expr.scrutinee, out)
            expr.arms.forEach { arm ->
                arm.guard?.let { collectNames(it, out) }
                collectNames(arm.result, out)
            }
        }
        is CoreCatchExpr -> {
            collectNames(expr.left, out)
            collectNames(expr.right, out)
        }
        is CoreIfExpr -> {
            collectNames(expr.cond, out)
            collectBlockNames(expr.thenBlock, out)
            expr.elseBlock?.let { collectBlockNames(it, out) }
        }
        is CoreBlockExpr -> collectBlockNames(expr.block, out)
        is CoreFailExpr -> expr.value?.let { collectNames(it, out) }
        is CoreLambdaExpr -> {
            collectBlockNames(expr.body, out)
            expr.tailExpr?.let { collectNames(it, out) }
        }
    }
}

private fun collectBlockNames(block: CoreBlock, out: MutableSet<String>) {
    for (stmt in block.stmts) {
        when (stmt) {
            is CoreBindStmt -> collectNames(stmt.value, out)
            is CoreAssignStmt -> {
                collectLValueNames(stmt.target, out)
                collectNames(stmt.value, out)
            }
            is CoreExprStmt -> collectNames(stmt.expr, out)
            is CoreExitStmt -> stmt.value?.let { collectNames(it, out) }
            is CoreMultiBranch -> {
                stmt.branches.forEach {
                    collectNames(it.cond, out)
                    collectBlockNames(it.block, out)
                }
                stmt.elseBlock?.let { collectBlockNames(it, out) }
            }
            is CoreWhileStmt -> {
                collectNames(stmt.cond, out)
                collectBlockNames(stmt.body, out)
                stmt.step?.let { collectBlockNames(it, out) }
            }
            is CoreForStmt -> {
                collectNames(stmt.start, out)
                stmt.end?.let { collectNames(it, out) }
                collectBlockNames(stmt.body, out)
            }
            is CoreScopeStmt -> collectBlockNames(stmt.block, out)
            is CoreBreakStmt, is CoreContinueStmt -> {}
        }
    }
}

private fun collectLValueNames(lv: CoreLValue, out: MutableSet<String>) {
    when (lv) {
        is CoreNameLValue -> out += lv.name
        is CoreFieldLValue -> collectLValueNames(lv.receiver, out)
        is CoreIndexLValue -> {
            collectLValueNames(lv.receiver, out)
            collectNames(lv.index, out)
        }
        is CoreDerefLValue -> collectNames(lv.expr, out)
    }
}

internal class RangeProofBackend(private val analysis: RangeAnalysis) : ProofBackend {
    override val name: String = "range-v1"
    override fun prove(request: ProofRequest): ProofResult = analysis.prove(request)
}

/** 条件求值是否可能改变变量事实:调用写回或赋值。 */
internal fun hasSideEffects(expr: CoreExpr): Boolean = when (expr) {
    is CoreCallExpr -> callMayWriteBack(expr) || hasSideEffects(expr.callee) || expr.args.any(::hasSideEffects)
    is CoreBinaryExpr -> hasSideEffects(expr.left) || hasSideEffects(expr.right)
    is CoreUnaryMinus -> hasSideEffects(expr.inner)
    is CoreCastExpr -> hasSideEffects(expr.inner) || (expr.dynBound?.let(::hasSideEffects) ?: false)
    is CoreFieldExpr -> hasSideEffects(expr.receiver)
    is CoreIndexExpr -> hasSideEffects(expr.receiver) || hasSideEffects(expr.index)
    is CoreDerefExpr -> hasSideEffects(expr.receiver)
    is CoreMutNewExpr -> hasSideEffects(expr.value)
    is CoreTagExpr -> hasSideEffects(expr.value)
    is CorePayloadExpr -> hasSideEffects(expr.value)
    is CoreArrayLit -> expr.elements.any(::hasSideEffects)
    is CoreMapLit -> expr.entries.any { hasSideEffects(it.first) || hasSideEffects(it.second) }
    is CoreNewExpr -> expr.fields.any { hasSideEffects(it.second) }
    is CoreResultExpr -> expr.args.any(::hasSideEffects)
    is CoreDispatchCall -> true
    is CoreIfExpr -> hasSideEffects(expr.cond) || blockHasSideEffects(expr.thenBlock) ||
        (expr.elseBlock?.let(::blockHasSideEffects) ?: false)
    is CoreBlockExpr -> blockHasSideEffects(expr.block)
    is CoreMatchExpr -> hasSideEffects(expr.scrutinee) || expr.arms.any {
        (it.guard?.let(::hasSideEffects) ?: false) || hasSideEffects(it.result)
    }
    is CoreCatchExpr -> hasSideEffects(expr.left) || hasSideEffects(expr.right)
    is CoreFailExpr -> expr.value?.let(::hasSideEffects) ?: false
    is CoreLambdaExpr -> false
    else -> false
}

private fun callMayWriteBack(expr: CoreCallExpr): Boolean {
    if (expr.args.isEmpty()) return false
    // mut 盒实参即使形参是 Val 也能被写盒内容(数组长度等事实可能变化)。
    if (expr.args.any { it.type is SemaType.Mut }) return true
    val callee = expr.callee as? CoreNameExpr
    return when (val sym = callee?.symbol) {
        is BuiltinSymbol -> false
        is FunSymbol -> sym.paramKinds.isEmpty() || sym.paramKinds.any { it == BindKind.Inout }
        else -> true
    }
}

private fun blockHasSideEffects(block: CoreBlock): Boolean = block.stmts.any(::stmtHasSideEffects)

private fun stmtHasSideEffects(stmt: CoreStmt): Boolean = when (stmt) {
    is CoreAssignStmt -> true
    is CoreBindStmt -> hasSideEffects(stmt.value)
    is CoreExprStmt -> hasSideEffects(stmt.expr)
    is CoreExitStmt -> stmt.value?.let(::hasSideEffects) ?: false
    is CoreMultiBranch -> stmt.branches.any { hasSideEffects(it.cond) || blockHasSideEffects(it.block) } ||
        (stmt.elseBlock?.let(::blockHasSideEffects) ?: false)
    is CoreWhileStmt -> hasSideEffects(stmt.cond) || blockHasSideEffects(stmt.body) ||
        (stmt.step?.let(::blockHasSideEffects) ?: false)
    is CoreForStmt -> hasSideEffects(stmt.start) || (stmt.end?.let(::hasSideEffects) ?: false) ||
        blockHasSideEffects(stmt.body)
    is CoreScopeStmt -> blockHasSideEffects(stmt.block)
    is CoreBreakStmt, is CoreContinueStmt -> false
}

private fun narrowCondition(cond: CoreExpr, truth: Boolean, env: RangeEnvironment): RangeEnvironment {
    if (env.unreachable) return env
    if (cond is CoreBoolLit) return if (cond.value == truth) env else env.markUnreachable()
    if (cond is lumos.ast.core.CoreBlockExpr) {
        val parent = env
        var scoped = env
        val shadows = HashMap<String, RangeFact?>()
        var last: CoreExpr? = null
        for (stmt in cond.block.stmts) {
            when (stmt) {
                is lumos.ast.core.CoreBindStmt -> {
                    val value = stmt.value
                    // 条件块内的调用写回/赋值会改变外层事实,不能按纯绑定收窄。
                    if (hasSideEffects(value)) return env
                    val condition = when (value) {
                        is CoreBinaryExpr -> value
                        is CoreNameExpr -> scoped.validCondition(value.name)
                        else -> null
                    }
                    val deps = if (condition != null && value is CoreNameExpr) scoped.conditionDeps(value.name) else null
                    if (stmt.name !in shadows) shadows[stmt.name] = scoped[stmt.name]
                    scoped = scoped.with(
                        stmt.name, value.type, RangeAnalysis(scoped).rangeOf(value), condition,
                        immutable = stmt.kind == BindKind.Val, fresh = true, conditionDeps = deps,
                    )
                }
                is lumos.ast.core.CoreExprStmt -> {
                    if (hasSideEffects(stmt.expr)) return env
                    last = stmt.expr
                }
                else -> return env
            }
        }
        val narrowed = last?.let { narrowCondition(it, truth, scoped) } ?: scoped
        val declared = cond.block.stmts.filterIsInstance<CoreBindStmt>().map { it.name }.toSet()
        return narrowed.restoreScope(parent, declared, shadows)
    }
    if (cond is CoreNameExpr) {
        val nested = env.validCondition(cond.name) ?: return env
        return narrowCondition(nested, truth, env)
    }
    if (cond !is CoreBinaryExpr) return env
    if (cond.op == BinOp.BoolAnd || cond.op == BinOp.BoolOr) {
        val refineBoth = (cond.op == BinOp.BoolAnd && truth) || (cond.op == BinOp.BoolOr && !truth)
        if (!refineBoth) return env
        val left = narrowCondition(cond.left, truth, env)
        return narrowCondition(cond.right, truth, left)
    }
    constantComparison(cond, env)?.let { result ->
        return if (result == truth) env else env.markUnreachable()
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

/** 两侧值域都是单点时直接求比较结果;无法精确求值返回 null。 */
private fun constantComparison(cond: CoreBinaryExpr, env: RangeEnvironment): Boolean? {
    val left = RangeAnalysis(env).rangeOf(cond.left)
    val right = RangeAnalysis(env).rangeOf(cond.right)
    val l = (left.lower as? Bound.Finite)?.value?.takeIf { left.lower == left.upper } ?: return null
    val r = (right.lower as? Bound.Finite)?.value?.takeIf { right.lower == right.upper } ?: return null
    return when (cond.op) {
        BinOp.Lt -> l < r
        BinOp.Le -> l <= r
        BinOp.Gt -> l > r
        BinOp.Ge -> l >= r
        BinOp.Eq -> l == r
        BinOp.Ne -> l != r
        else -> null
    }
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
