package lumos.standard.parse

import lumos.parse.LumosLexer
import lumos.parse.LumosParser
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Span
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.tree.TerminalNode

/**
 * 布局与分隔规范化(文法保持换行不敏感，这里用 token 行号与结构裁决):
 *
 * 1. 声明层逗号列表(variant 成员、enum 表头、enum 行):
 *    单行书写(区域与收括号同一行)禁止尾逗号；多行书写(区域出现任何换行,
 *    包括只是开/收括号另起一行)必须以尾逗号结束。
 *
 * 2. 语句分隔(block 与 lambda 体):相邻语句之间必须有分隔符——';'(显式)
 *    或换行(隐式)。';' 必须有效：后面还有语句(lambda 尾表达式视同语句),
 *    尾随/连续/打头的分号全部非法。
 */
object LayoutCheck {

    fun check(tree: ParserRuleContext, tokens: CommonTokenStream, diagnostics: DiagnosticBag) {
        walk(tree, tokens, diagnostics)
    }

    private fun walk(node: Any, tokens: CommonTokenStream, diagnostics: DiagnosticBag) {
        when (node) {
            is LumosParser.VariantTypeDeclContext -> {
                val open = node.children.filterIsInstance<TerminalNode>()
                    .firstOrNull { it.symbol.text == "{" }?.symbol
                if (node.variant().isNotEmpty()) {
                    checkRegion("variant 成员", open, node.stop, tokens, diagnostics)
                }
            }
            is LumosParser.EnumTableDeclContext -> {
                val header = node.tableHeader().firstOrNull()
                if (header != null) {
                    checkRegion("enum 表头", header.start, header.stop, tokens, diagnostics)
                }
                if (node.tableRow().isNotEmpty()) {
                    checkRegion("enum 行", header?.stop, node.stop, tokens, diagnostics)
                }
            }
            is LumosParser.BlockContext -> checkStmtSeparators(node, diagnostics)
            is LumosParser.LambdaExprContext -> node.lambdaBody()?.let { checkStmtSeparators(it, diagnostics) }
        }
        for (child in (node as? ParserRuleContext)?.children.orEmpty()) {
            walk(child, tokens, diagnostics)
        }
    }

    /**
     * 语句分隔规则(block 与 lambda 体共用):孩子序列 = 语句 / 尾表达式 / ';'。
     * ';' 是分隔符——前后都必须有语句或尾表达式(打头、尾随、连续均非法);
     * 相邻语句对之间没有 ';' 时必须换行——分隔符只有 ';' 与换行两种。
     */
    private fun checkStmtSeparators(owner: ParserRuleContext, diagnostics: DiagnosticBag) {
        val items = owner.children.orEmpty().filter { c ->
            c is LumosParser.StmtContext || c is LumosParser.ExprContext ||
                (c is TerminalNode && c.symbol.type == LumosLexer.SEMI)
        }
        fun isStmtLike(c: Any?) = c is LumosParser.StmtContext || c is LumosParser.ExprContext
        for (i in items.indices) {
            val cur = items[i]
            val prev = items.getOrNull(i - 1)
            val next = items.getOrNull(i + 1)
            when {
                cur is TerminalNode -> if (!isStmtLike(prev) || !isStmtLike(next)) {
                    diagnostics.error(
                        Category.Syntax,
                        Span(cur.symbol.line, cur.symbol.charPositionInLine, cur.symbol.charPositionInLine),
                        "无效的分号:分号前后都必须有语句",
                    )
                }

                next != null && next !is TerminalNode -> {
                    val a = cur as ParserRuleContext
                    val b = next as ParserRuleContext
                    if (a.stop!!.line >= b.start!!.line) {
                        diagnostics.error(
                            Category.Syntax,
                            Span(b.start!!.line, b.start!!.charPositionInLine, b.start!!.charPositionInLine),
                            "同一行的语句之间必须有分号(或换行分隔)",
                        )
                    }
                }
            }
        }
    }

    /** trailing-逗号语义：收括号前(跳过隐藏空白与 NL token)的最后一个显著 token 是否为 ','。 */
    private fun prevSignificant(tokens: CommonTokenStream, index: Int): Token? {
        var i = index - 1
        while (i >= 0) {
            val t = tokens.get(i)
            if (t.channel != Token.HIDDEN_CHANNEL && t.type != LumosLexer.NL) return t
            i--
        }
        return null
    }

    /**
     * 区域 = [open, close](含界符)。单行 ⇔ open 与 close 同处一行——区域出现任何换行
     * (包括只是开/收括号另起一行)都算多行。多行必须以尾逗号收束，单行禁止尾逗号。
     */
    private fun checkRegion(
        what: String,
        open: Token?,
        close: Token?,
        tokens: CommonTokenStream,
        diagnostics: DiagnosticBag,
    ) {
        if (open == null || close == null) return
        val prev = prevSignificant(tokens, close.tokenIndex) ?: return

        if (open.line == close.line) {
            if (prev.text == ",") {
                diagnostics.error(
                    Category.Syntax,
                    Span(prev.line, prev.charPositionInLine, prev.charPositionInLine),
                    "$what 单行书写时不能有尾逗号(多行书写才必须以逗号结尾)",
                )
            }
        } else if (prev.text != ",") {
            diagnostics.error(
                Category.Syntax,
                Span(close.line, close.charPositionInLine, close.charPositionInLine),
                "$what 多行书写时必须以尾逗号结束",
            )
        }
    }
}
