package lumos.parse

import lumos.diag.Category
import lumos.diag.DiagnosticBag
import lumos.diag.Span
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.tree.TerminalNode

/**
 * 声明层逗号列表的布局规范化(文法保持换行不敏感,这里用 token 行号裁决):
 *
 * - 单行书写(全部成员与收括号同一行):不允许尾逗号;
 * - 多行书写(列表区域出现任何换行,包括只是收括号另起一行):必须以尾逗号结束。
 *
 * 适用:variant 成员、enum 表头、enum 数据行。struct 字段无逗号,表达式层列表
 * (调用参数等)不参与。每种排布只剩一种合法写法;诊断点名而非"不可行的输入"。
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
                val header = node.tableHeader()
                if (header != null) {
                    checkRegion("enum 表头", header.start, header.stop, tokens, diagnostics)
                }
                if (node.tableRow().isNotEmpty()) {
                    checkRegion("enum 行", header?.stop, node.stop, tokens, diagnostics)
                }
            }
        }
        for (child in (node as? ParserRuleContext)?.children.orEmpty()) {
            walk(child, tokens, diagnostics)
        }
    }

    /** trailing-逗号语义:收括号前(跳过隐藏空白)的最后一个显著 token 是否为 ','。 */
    private fun prevSignificant(tokens: CommonTokenStream, index: Int): Token? {
        var i = index - 1
        while (i >= 0) {
            val t = tokens.get(i)
            if (t.channel != Token.HIDDEN_CHANNEL) return t
            i--
        }
        return null
    }

    /**
     * 区域 = [open, close](含界符)。单行 ⇔ open 与 close 同处一行——区域出现任何换行
     * (包括只是开/收括号另起一行)都算多行。多行必须以尾逗号收束,单行禁止尾逗号。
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
                    Span(prev.line, prev.charPositionInLine),
                    "$what 单行书写时不能有尾逗号(多行书写才必须以逗号结尾)",
                )
            }
        } else if (prev.text != ",") {
            diagnostics.error(
                Category.Syntax,
                Span(close.line, close.charPositionInLine),
                "$what 多行书写时必须以尾逗号结束",
            )
        }
    }
}
