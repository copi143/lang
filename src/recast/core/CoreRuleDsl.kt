package lumos.recast.core

import org.antlr.v4.runtime.BaseErrorListener
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.RecognitionException
import org.antlr.v4.runtime.Recognizer
import java.math.BigInteger
import java.nio.file.Path
import kotlin.io.path.readText

/** 等价 Core 规则的受限 DSL。这里没有任何源码文本替换能力。 */
internal data class EquivRuleDsl(
    val name: String,
    val match: RuleExpr,
    val guards: List<RuleGuard>,
    val replacement: RuleExpr,
    val proof: String,
    val source: String,
)

internal sealed interface RuleExpr {
    data class Meta(val name: String) : RuleExpr
    data class Literal(val value: BigInteger) : RuleExpr
    data class Unary(val operator: String, val argument: RuleExpr) : RuleExpr
    data class Binary(val operator: String, val left: RuleExpr, val right: RuleExpr) : RuleExpr
}

internal data class RuleGuard(val predicate: String, val argument: String)

/** 解析一个等价规则文件；任何词法或语法错误都直接使构建失败。 */
internal fun parseEquivRules(text: String, source: String): List<EquivRuleDsl> {
    val errors = CoreRuleErrorListener(source)
    val lexer = LumosRecastCoreLexer(CharStreams.fromString(text))
    lexer.removeErrorListeners()
    lexer.addErrorListener(errors)
    val parser = LumosRecastCoreParser(CommonTokenStream(lexer))
    parser.removeErrorListeners()
    parser.addErrorListener(errors)
    return parser.program().equivRule().map { ctx ->
        EquivRuleDsl(
            name = ctx.NAME().text,
            match = ctx.matchClause().expr().toRuleExpr(),
            guards = ctx.whereClause().guard().map { guard ->
                RuleGuard(guard.NAME().text, guard.META().text.removePrefix("?"))
            },
            replacement = ctx.replaceClause().expr().toRuleExpr(),
            proof = ctx.proofClause().NAME().text,
            source = source,
        )
    }
}

internal fun parseEquivRules(path: Path, source: String = path.toString()): List<EquivRuleDsl> =
    parseEquivRules(path.readText(), source)

private fun LumosRecastCoreParser.ExprContext.toRuleExpr(): RuleExpr = when {
    META() != null -> RuleExpr.Meta(META().text.removePrefix("?"))
    INT() != null -> RuleExpr.Literal(BigInteger(INT().text))
    expr().size == 1 -> RuleExpr.Unary(NAME().text, expr(0).toRuleExpr())
    else -> RuleExpr.Binary(NAME().text, expr(0).toRuleExpr(), expr(1).toRuleExpr())
}

private class CoreRuleErrorListener(private val source: String) : BaseErrorListener() {
    override fun syntaxError(
        recognizer: Recognizer<*, *>?,
        offendingSymbol: Any?,
        line: Int,
        charPositionInLine: Int,
        msg: String?,
        e: RecognitionException?,
    ): Nothing {
        throw IllegalArgumentException("$source:$line:${charPositionInLine + 1}: ${msg ?: "规则语法错误"}")
    }
}
