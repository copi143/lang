package lumos.recast.core

import lumos.ast.BinOp
import java.math.BigInteger

/**
 * 已被证明内核接受的规则模式。
 *
 * 每个模式对语言开放位宽 N∈[2,65536]、任意有符号/无符号整数类型全称成立，采用与 Core 一致的模 2^width
 * 回绕语义。左侧元变量在等式两侧都只求值一次，右侧整数字面量无效果，因此这里的不变量
 * 不只是数值相等，也包括求值次数、效果、trap 与发散行为。
 */
internal enum class CoreRuleSchema(val id: String, val operator: BinOp, val literal: BigInteger?) {
    INT_ADD_ZERO("int_add_zero", BinOp.Add, BigInteger.ZERO),
    INT_SUB_ZERO("int_sub_zero", BinOp.Sub, BigInteger.ZERO),
    INT_MUL_ONE("int_mul_one", BinOp.Mul, BigInteger.ONE),
    INT_MUL_TWO_SHL_ONE("int_mul_two_shl_one", BinOp.Mul, BigInteger.TWO),
    UINT_DIV_TWO_SHR_ONE("uint_div_two_shr_one", BinOp.Div, BigInteger.TWO),
    INT_MUL_POW2_SHL("int_mul_pow2_shl", BinOp.Mul, null),
    UINT_DIV_POW2_SHR("uint_div_pow2_shr", BinOp.Div, null),
    ;

    val match: RuleExpr
        get() = when (this) {
            INT_MUL_POW2_SHL,
            UINT_DIV_POW2_SHR,
            -> RuleExpr.Binary(operator.name.lowercase(), RuleExpr.Meta("x"), RuleExpr.Meta("c"))
            else -> RuleExpr.Binary(operator.name.lowercase(), RuleExpr.Meta("x"), RuleExpr.Literal(checkNotNull(literal)))
        }
    val guards: List<RuleGuard>
        get() = when (this) {
            INT_MUL_POW2_SHL -> listOf(RuleGuard("integer", "x"), RuleGuard("pow2", "c"))
            UINT_DIV_POW2_SHR -> listOf(RuleGuard("unsigned", "x"), RuleGuard("pow2", "c"))
            UINT_DIV_TWO_SHR_ONE -> listOf(RuleGuard("unsigned", "x"))
            else -> listOf(RuleGuard("integer", "x"))
        }
    val replacement: RuleExpr
        get() = when (this) {
            INT_MUL_POW2_SHL -> RuleExpr.Binary("shl", RuleExpr.Meta("x"), RuleExpr.Unary("log2", RuleExpr.Meta("c")))
            UINT_DIV_POW2_SHR -> RuleExpr.Binary("shr", RuleExpr.Meta("x"), RuleExpr.Unary("log2", RuleExpr.Meta("c")))
            INT_MUL_TWO_SHL_ONE -> RuleExpr.Binary("shl", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.ONE))
            UINT_DIV_TWO_SHR_ONE -> RuleExpr.Binary("shr", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.ONE))
            else -> RuleExpr.Meta("x")
        }

    /** 与证明证书同源的运行时实例义务；计算描述符不执行证明。 */
    val obligations: List<ProofObligation> by lazy {
        ProofObligations.fromRule(match, replacement, guards)
    }

    companion object {
        private val byId = entries.associateBy(CoreRuleSchema::id)
        fun byId(id: String): CoreRuleSchema? = byId[id]
    }
}

/** 构建侧携带证明证书；运行期注册表只保留 name/schema/source，certificate 恒为 null。 */
internal data class ProvenCoreRule(
    val name: String,
    val schema: CoreRuleSchema,
    val source: String,
    /** 仅构建侧持有；注册表读取后恒为 null。 */
    val certificate: TheoremProof? = null,
)

internal object CoreRuleProver {
    fun prove(rule: EquivRuleDsl): ProvenCoreRule {
        val schema = CoreRuleSchema.byId(rule.proof)
            ?: fail(rule, "未知证明 schema `${rule.proof}`")
        if (rule.match != schema.match) {
            fail(rule, "match 与 ${schema.id} 的证明模板不一致，期望 ${schema.match}")
        }
        if (rule.guards != schema.guards) {
            fail(rule, "where 与 ${schema.id} 的证明前提不一致，期望 ${schema.guards}")
        }
        if (rule.replacement != schema.replacement) {
            fail(rule, "replace 与 ${schema.id} 的证明结论不一致，期望 ${schema.replacement}")
        }
        val certificate = try {
            SimpleTheoremProver.prove(schema)
        } catch (e: IllegalArgumentException) {
            fail(rule, e.message ?: "参数化语义证明失败")
        }
        return ProvenCoreRule(rule.name, schema, rule.source, certificate)
    }

    fun proveAll(rules: List<EquivRuleDsl>): List<ProvenCoreRule> {
        val names = mutableSetOf<String>()
        return rules.map { rule ->
            if (!names.add(rule.name)) fail(rule, "重复的规则名 `${rule.name}`")
            prove(rule)
        }
    }

    private fun fail(rule: EquivRuleDsl, message: String): Nothing =
        throw IllegalArgumentException("${rule.source}: 规则 `${rule.name}` 证明失败：$message")
}
