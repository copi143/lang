package lumos.recast.core

import java.math.BigInteger

/** 构建期证明证书。只进入证明报告，不进入编译器运行期注册表。 */
internal data class TheoremProof(
    val engine: String,
    val obligations: List<ProofObligation>,
    val assumptions: List<String>,
    val steps: List<String>,
    val canonical: String,
)

/**
 * 参数化整数代数的简化定理证明器。
 *
 * N 不实例化：值是 N 位原始位模式，wrap 表示模 2^N，Pow2 表示 2^k，FloorDiv 表示
 * 非负整数域的向下整除。规则两侧分别编码并规范化，正规形式相同才给出证明。
 * 这不是通用 Core 等价证明器；调用、效果、内存和控制流不在其语义片段内。
 */
internal object SimpleTheoremProver {
    private const val ENGINE = "parametric-algebra-v1"

    fun prove(schema: CoreRuleSchema): TheoremProof = prove(schema.match, schema.replacement, schema.guards)

    fun prove(match: RuleExpr, replacement: RuleExpr, guard: RuleGuard): TheoremProof =
        prove(match, replacement, listOf(guard))

    fun prove(match: RuleExpr, replacement: RuleExpr, guards: List<RuleGuard>): TheoremProof {
        val typeGuards = guards.filter { it.predicate in setOf("integer", "unsigned") }
        if (typeGuards.size != 1) fail("必须且只能有一个 integer/unsigned 类型前提")
        val typeGuard = typeGuards.single()
        if (typeGuard.argument != "x") fail("简化证明器只接受单元变量 ?x")
        val unsupported = guards.filterNot { it == typeGuard || it.predicate == "pow2" }
        if (unsupported.isNotEmpty()) fail("暂不支持的 guards: $unsupported")
        val constants = guards.filter { it.predicate == "pow2" }.map { it.argument }.distinct()
        if ("x" in constants) fail("运行时值 ?x 不能同时声明为 pow2 常量")
        validatePartialOperations(match)
        validatePartialOperations(replacement)
        val encoder = Encoder(unsigned = typeGuard.predicate == "unsigned", constants = constants.toSet())
        val lhs = encoder.encode(match)
        val rhs = encoder.encode(replacement)
        val normalLhs = lhs.normalize()
        val normalRhs = rhs.normalize()
        if (normalLhs != normalRhs) {
            fail("正规形式不同：lhs=${normalLhs.render()}，rhs=${normalRhs.render()}")
        }
        val obligations = ProofObligations.fromRule(match, replacement, guards)
        return TheoremProof(
            engine = ENGINE,
            obligations = obligations,
            assumptions = obligations.map { with(ProofObligations) { it.assumption } },
            steps = listOf(
                "encode lhs  = ${lhs.render()}",
                "encode rhs  = ${rhs.render()}",
                "normal lhs  = ${normalLhs.render()}",
                "normal rhs  = ${normalRhs.render()}",
                "qed         = 正规形式完全相同",
            ),
            canonical = normalLhs.render(),
        )
    }

    /** 除法/右移只在根部建模，避免正规化把可能 trap 的子式当成可自由消除的总值。 */
    private fun validatePartialOperations(expr: RuleExpr) {
        when (expr) {
            is RuleExpr.Unary -> validatePartialOperations(expr.argument)
            is RuleExpr.Binary -> if (expr.operator in setOf("div", "shr")) {
                if (containsPartialOperation(expr.left) || containsPartialOperation(expr.right)) {
                    fail("div/shr 的操作数不得再包含 div/shr")
                }
            } else if (containsPartialOperation(expr)) {
                fail("div/shr 只允许位于表达式根部，避免改变 trap 与求值顺序")
            }
            else -> Unit
        }
    }

    private fun containsPartialOperation(expr: RuleExpr): Boolean = when (expr) {
        is RuleExpr.Unary -> containsPartialOperation(expr.argument)
        is RuleExpr.Binary -> expr.operator in setOf("div", "shr") ||
            containsPartialOperation(expr.left) || containsPartialOperation(expr.right)
        else -> false
    }

    private class Encoder(private val unsigned: Boolean, private val constants: Set<String>) {
        fun encode(expr: RuleExpr): Arith = when (expr) {
            is RuleExpr.Meta -> when (expr.name) {
                "x" -> Arith.Value(expr.name)
                in constants -> Arith.ConstMeta(expr.name)
                else -> fail("发现未受 guard 约束的元变量 ?${expr.name}")
            }
            is RuleExpr.Literal -> Arith.Const(expr.value)
            is RuleExpr.Unary -> {
                if (expr.operator != "log2") fail("简化证明器暂不支持的一元运算 `${expr.operator}`")
                val argument = encode(expr.argument)
                if (argument !is Arith.ConstMeta) fail("log2 目前只接受 pow2 常量元变量")
                Arith.Log2(argument)
            }
            is RuleExpr.Binary -> {
                val left = encode(expr.left)
                val right = encode(expr.right)
                when (expr.operator) {
                    "add" -> Arith.Wrap(Arith.Add(left, right))
                    "sub" -> Arith.Wrap(Arith.Sub(left, right))
                    "mul" -> Arith.Wrap(Arith.Mul(left, right))
                    "shl" -> Arith.Wrap(Arith.Mul(left, Arith.Pow2(right)))
                    "div" -> {
                        requireUnsigned("div")
                        Arith.FloorDiv(left, right)
                    }
                    "shr" -> {
                        requireUnsigned("shr")
                        Arith.FloorDiv(left, Arith.Pow2(right))
                    }
                    else -> fail("简化证明器暂不支持的运算 `${expr.operator}`")
                }
            }
        }

        private fun requireUnsigned(operator: String) {
            if (!unsigned) fail("$operator 目前只按无符号语义建模，拒绝把它套到有符号域")
        }
    }

    private fun fail(message: String): Nothing = throw IllegalArgumentException("简化定理证明器拒绝：$message")
}

private sealed interface Arith {
    data class Value(val name: String) : Arith
    data class Const(val value: BigInteger) : Arith
    data class ConstMeta(val name: String) : Arith
    data class Add(val left: Arith, val right: Arith) : Arith
    data class Sub(val left: Arith, val right: Arith) : Arith
    data class Mul(val left: Arith, val right: Arith) : Arith
    data class FloorDiv(val numerator: Arith, val denominator: Arith) : Arith
    data class Pow2(val exponent: Arith) : Arith
    data class Log2(val inner: Arith) : Arith
    data class Wrap(val inner: Arith) : Arith
}

private fun Arith.normalize(): Arith = when (this) {
    is Arith.Value, is Arith.Const, is Arith.ConstMeta -> this
    is Arith.Add -> {
        val left = left.normalize()
        val right = right.normalize()
        when {
            left is Arith.Const && right is Arith.Const -> Arith.Const(left.value + right.value)
            left.isZero() -> right
            right.isZero() -> left
            else -> commutative(Arith::Add, left, right)
        }
    }
    is Arith.Sub -> {
        val left = left.normalize()
        val right = right.normalize()
        when {
            left is Arith.Const && right is Arith.Const -> Arith.Const(left.value - right.value)
            right.isZero() -> left
            left == right -> Arith.Const(BigInteger.ZERO)
            else -> Arith.Sub(left, right)
        }
    }
    is Arith.Mul -> {
        val left = left.normalize()
        val right = right.normalize()
        when {
            left.isZero() || right.isZero() -> Arith.Const(BigInteger.ZERO)
            left.isOne() -> right
            right.isOne() -> left
            left is Arith.Const && right is Arith.Const -> Arith.Const(left.value * right.value)
            else -> commutative(Arith::Mul, left, right)
        }
    }
    is Arith.FloorDiv -> {
        val numerator = numerator.normalize()
        val denominator = denominator.normalize()
        when {
            denominator.isZero() -> throw IllegalArgumentException("简化定理证明器拒绝：显式除零")
            denominator.isOne() -> numerator
            numerator is Arith.Const && denominator is Arith.Const && numerator.value.signum() >= 0 ->
                Arith.Const(numerator.value / denominator.value)
            else -> Arith.FloorDiv(numerator, denominator)
        }
    }
    is Arith.Pow2 -> {
        val normalized = exponent.normalize()
        when {
            normalized is Arith.Log2 && normalized.inner is Arith.ConstMeta -> normalized.inner
            normalized is Arith.Const -> {
                val exponentValue = normalized.value
                if (exponentValue.signum() < 0 || exponentValue > BigInteger.valueOf(65536)) {
                    throw IllegalArgumentException("简化定理证明器拒绝：2 的指数超出可证明范围")
                }
                Arith.Const(BigInteger.ONE.shiftLeft(exponentValue.intValueExact()))
            }
            else -> Arith.Pow2(normalized)
        }
    }
    is Arith.Log2 -> when (val normalized = inner.normalize()) {
        is Arith.Pow2 -> normalized.exponent
        is Arith.Const -> {
            if (normalized.value.signum() <= 0 || normalized.value.bitCount() != 1) {
                throw IllegalArgumentException("简化定理证明器拒绝：log2 的实参不是 2 的幂")
            }
            Arith.Const(BigInteger.valueOf((normalized.value.bitLength() - 1).toLong()))
        }
        else -> Arith.Log2(normalized)
    }
    is Arith.Wrap -> when (val normalized = inner.normalize()) {
        // Value 已是合法 N 位位模式；Wrap 的幂等性来自模运算定义。
        is Arith.Value -> normalized
        is Arith.Wrap -> normalized
        else -> Arith.Wrap(normalized)
    }
}

private fun commutative(factory: (Arith, Arith) -> Arith, left: Arith, right: Arith): Arith =
    if (left.render() <= right.render()) factory(left, right) else factory(right, left)

private fun Arith.isZero(): Boolean = this is Arith.Const && value == BigInteger.ZERO
private fun Arith.isOne(): Boolean = this is Arith.Const && value == BigInteger.ONE

private fun Arith.render(): String = when (this) {
    is Arith.Value -> name
    is Arith.Const -> value.toString()
    is Arith.ConstMeta -> name
    is Arith.Add -> "(+ ${left.render()} ${right.render()})"
    is Arith.Sub -> "(- ${left.render()} ${right.render()})"
    is Arith.Mul -> "(* ${left.render()} ${right.render()})"
    is Arith.FloorDiv -> "(floor-div ${numerator.render()} ${denominator.render()})"
    is Arith.Pow2 -> "(pow2 ${exponent.render()})"
    is Arith.Log2 -> "(log2 ${inner.render()})"
    is Arith.Wrap -> "(wrap[N] ${inner.render()})"
}
