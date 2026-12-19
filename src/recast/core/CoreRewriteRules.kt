package lumos.recast.core

import lumos.ast.BinOp
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.core.CoreBinaryExpr
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreIntLit
import lumos.builtin.BuiltinTypes
import java.math.BigInteger

/** 运行期可执行的 Core 规则。证明信息已在构建期擦除，只保留低开销匹配所需内容。 */
internal interface CoreRewriteRule {
    val name: String
    val schema: CoreRuleSchema
    fun rewrite(expr: CoreExpr): CoreExpr?
}

private class IntegerIdentityRule(
    override val name: String,
    override val schema: CoreRuleSchema,
) : CoreRewriteRule {
    override fun rewrite(expr: CoreExpr): CoreExpr? {
        val binary = expr as? CoreBinaryExpr ?: return null
        if (binary.op != schema.operator) return null
        val literal = binary.right as? CoreIntLit ?: return null
        val expected = schema.literal ?: return null
        if (literal.value != expected) return null
        if (!ProofObligationChecker.matches(binary, schema.obligations)) return null
        return binary.left
    }
}

/** x*2 → x<<1：只对 schema 精确覆盖的常量做强度削减，不向其他常量暗中推广。 */
private class MultiplyTwoRule(
    override val name: String,
    override val schema: CoreRuleSchema,
) : CoreRewriteRule {
    override fun rewrite(expr: CoreExpr): CoreExpr? {
        val binary = expr as? CoreBinaryExpr ?: return null
        if (binary.op != BinOp.Mul) return null
        val literal = binary.right as? CoreIntLit ?: return null
        if (literal.value != BigInteger.TWO) return null
        val type = binary.integerOperandType() ?: return null
        if (!ProofObligationChecker.matches(binary, schema.obligations)) return null
        val shift = CoreIntLit(BigInteger.ONE, literal.tag, type, literal.span)
        return CoreBinaryExpr(BinOp.Shl, binary.left, shift, type, binary.span)
    }
}

/** 无符号 x/2 → x>>1：有符号除法的负数舍入规则不同，明确排除。 */
private class UnsignedDivideTwoRule(
    override val name: String,
    override val schema: CoreRuleSchema,
) : CoreRewriteRule {
    override fun rewrite(expr: CoreExpr): CoreExpr? {
        val binary = expr as? CoreBinaryExpr ?: return null
        if (binary.op != BinOp.Div) return null
        val literal = binary.right as? CoreIntLit ?: return null
        if (literal.value != BigInteger.TWO) return null
        val type = binary.integerOperandType() ?: return null
        if (!ProofObligationChecker.matches(binary, schema.obligations)) return null
        val shift = CoreIntLit(BigInteger.ONE, literal.tag, type, literal.span)
        return CoreBinaryExpr(BinOp.Shr, binary.left, shift, type, binary.span)
    }
}

/** 通用 2^k 强度削减：c>1 且 c 是 2 的幂，k=log2(c) 必须小于位宽。 */
private class PowerOfTwoRule(
    override val name: String,
    override val schema: CoreRuleSchema,
) : CoreRewriteRule {
    override fun rewrite(expr: CoreExpr): CoreExpr? {
        val binary = expr as? CoreBinaryExpr ?: return null
        if (binary.op != schema.operator) return null
        val literal = binary.right as? CoreIntLit ?: return null
        val type = binary.integerOperandType() ?: return null
        if (!ProofObligationChecker.matches(binary, schema.obligations)) return null
        val exponent = powerOfTwoExponent(literal.value) ?: return null
        if (exponent < 1 || exponent >= type.width) return null
        val operator = if (schema == CoreRuleSchema.INT_MUL_POW2_SHL) BinOp.Shl else BinOp.Shr
        val shift = CoreIntLit(BigInteger.valueOf(exponent.toLong()), literal.tag, type, literal.span)
        return CoreBinaryExpr(operator, binary.left, shift, type, binary.span)
    }
}

internal fun powerOfTwoExponent(value: BigInteger): Int? =
    if (value.signum() > 0 && value.bitCount() == 1) value.bitLength() - 1 else null

/** 三个类型位置必须同为具体整数域；这是所有整数 schema 共用的实例前提。 */
internal fun CoreBinaryExpr.integerOperandType(): SemaType.Bits? {
    val type = type as? SemaType.Bits ?: return null
    if (type.width !in 2..BuiltinTypes.MAX_INT_WIDTH) return null
    if (type.arith != NumArith.Signed && type.arith != NumArith.Unsigned) return null
    if (left.type != type || right.type != type) return null
    return type
}

/** 与证明证书相同的前提：字面量必须在对应 iN/uN 的数学值域内，不接受畸形 Core。 */
internal fun CoreIntLit.isRepresentableIn(type: SemaType.Bits): Boolean {
    if (this.type != type) return false
    return when (type.arith) {
        NumArith.Unsigned -> value.signum() >= 0 && value < BigInteger.ONE.shiftLeft(type.width)
        NumArith.Signed -> {
            val bound = BigInteger.ONE.shiftLeft(type.width - 1)
            value >= bound.negate() && value < bound
        }
        else -> false
    }
}

/** 只读构建产物中的已验证注册表；没有原始 .lr 回退，也没有运行期证明入口。 */
internal object VerifiedCoreRules {
    private val builtIns: List<CoreRewriteRule> by lazy {
        VerifiedRuleRegistry.loadBuiltIn().map { rule ->
            when (rule.schema) {
                CoreRuleSchema.INT_MUL_TWO_SHL_ONE -> MultiplyTwoRule(rule.name, rule.schema)
                CoreRuleSchema.UINT_DIV_TWO_SHR_ONE -> UnsignedDivideTwoRule(rule.name, rule.schema)
                CoreRuleSchema.INT_MUL_POW2_SHL,
                CoreRuleSchema.UINT_DIV_POW2_SHR,
                -> PowerOfTwoRule(rule.name, rule.schema)
                else -> IntegerIdentityRule(rule.name, rule.schema)
            }
        }
    }

    fun load(): List<CoreRewriteRule> = builtIns
}
