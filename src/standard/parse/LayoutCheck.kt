package lumos.standard.parse

import lumos.parse.LumosLexer
import lumos.parse.LumosParser
import lumos.shared.diag.Diag
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.LintSettings
import lumos.shared.diag.report
import lumos.shared.diag.Span
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.tree.TerminalNode

/**
 * 布局与分隔规范化(文法保持换行不敏感，这里用 token 行号与结构裁决):
 *
 * 1. 声明层逗号列表(struct 字段、variant 成员、enum 表头、enum 行):
 *    成员之间必须用逗号分隔;闭合括号与最后内容同行(单行书写或收尾不换
 *    行)禁止尾逗号,闭合括号独立一行则必须以尾逗号收束。
 *
 * 2. 语句分隔(block 与 lambda 体):相邻语句之间必须有分隔符——';'(显式)
 *    或换行(隐式)。';' 必须有效：后面还有语句(lambda 尾表达式视同语句),
 *    尾随/连续/打头的分号全部非法。
 */
object LayoutCheck {

    fun check(
        tree: ParserRuleContext,
        tokens: CommonTokenStream,
        diagnostics: DiagnosticBag,
        lint: LintSettings = LintSettings(),
    ) {
        walk(tree, tokens, diagnostics, lint)
    }

    private fun walk(node: Any, tokens: CommonTokenStream, diagnostics: DiagnosticBag, lint: LintSettings) {
        when (node) {
            is LumosParser.StructDeclContext -> {
                val open = node.children.filterIsInstance<TerminalNode>()
                    .firstOrNull { it.symbol.text == "{" }?.symbol
                if (node.field().isNotEmpty()) {
                    checkRegion("struct 字段", open, node.stop, tokens, diagnostics, lint)
                    checkMemberSeparators("struct 字段", node.field(), tokens, diagnostics, lint)
                }
            }
            is LumosParser.FfiStructDeclContext -> {
                val open = node.children.filterIsInstance<TerminalNode>()
                    .firstOrNull { it.symbol.text == "{" }?.symbol
                if (node.field().isNotEmpty()) {
                    checkRegion("ffi struct 字段", open, node.stop, tokens, diagnostics, lint)
                    checkMemberSeparators("ffi struct 字段", node.field(), tokens, diagnostics, lint)
                }
            }
            is LumosParser.VariantTypeDeclContext -> {
                val open = node.children.filterIsInstance<TerminalNode>()
                    .firstOrNull { it.symbol.text == "{" }?.symbol
                if (node.variant().isNotEmpty()) {
                    checkRegion("variant 成员", open, node.stop, tokens, diagnostics, lint)
                    checkMemberSeparators("variant 成员", node.variant(), tokens, diagnostics, lint)
                }
            }
            is LumosParser.EnumTableDeclContext -> {
                val header = node.tableHeader().firstOrNull()
                if (header != null) {
                    checkRegion("enum 表头", header.start, header.stop, tokens, diagnostics, lint)
                    // 表头内部也是声明层逗号列表:列与列之间必须用逗号分隔
                    checkMemberSeparators("enum 表头", header.children.filterIsInstance<ParserRuleContext>(), tokens, diagnostics, lint)
                }
                if (node.tableRow().isNotEmpty()) {
                    checkRegion("enum 行", header?.stop, node.stop, tokens, diagnostics, lint)
                    checkMemberSeparators("enum 行", node.tableRow(), tokens, diagnostics, lint)
                }
            }
            is LumosParser.BlockContext -> checkStmtSeparators(node, diagnostics, lint)
            is LumosParser.LambdaExprContext -> node.lambdaBody()?.let { checkStmtSeparators(it, diagnostics, lint) }
        }
        for (child in (node as? ParserRuleContext)?.children.orEmpty()) {
            walk(child, tokens, diagnostics, lint)
        }
    }

    /**
     * 语句分隔规则(block 与 lambda 体共用):孩子序列 = 语句 / 尾表达式 / ';'。
     * ';' 是分隔符——前后都必须有语句或尾表达式(打头、尾随、连续均非法);
     * 相邻语句对之间没有 ';' 时必须换行——分隔符只有 ';' 与换行两种。
     */
    private fun checkStmtSeparators(owner: ParserRuleContext, diagnostics: DiagnosticBag, lint: LintSettings) {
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
                    diagnostics.report(
                        Diag.LayoutStmtSeparator,
                        Span(cur.symbol.line, cur.symbol.charPositionInLine, cur.symbol.charPositionInLine),
                        "无效的分号:分号前后都必须有语句", lint,
                    )
                }

                next != null && next !is TerminalNode -> {
                    val a = cur as ParserRuleContext
                    val b = next as ParserRuleContext
                    if (a.stop!!.line >= b.start!!.line) {
                        diagnostics.report(
                            Diag.LayoutStmtSeparator,
                            Span(b.start!!.line, b.start!!.charPositionInLine, b.start!!.charPositionInLine),
                            "同一行的语句之间必须有分号(或换行分隔)", lint,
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
     * 逗号纪律(声明层逗号列表统一):相邻成员之间必须有逗号——分隔符只有
     * 逗号一种,换行只是排版自由。
     */
    private fun checkMemberSeparators(
        what: String,
        members: List<ParserRuleContext>,
        tokens: CommonTokenStream,
        diagnostics: DiagnosticBag,
        lint: LintSettings,
    ) {
        for (i in 1 until members.size) {
            val a = members[i - 1]
            val b = members[i]
            val hasComma = sequence {
                for (t in (a.stop!!.tokenIndex + 1) until b.start!!.tokenIndex) {
                    yield(tokens.get(t))
                }
            }.any { it.type == LumosLexer.COMMA }
            if (!hasComma) {
                diagnostics.report(
                    Diag.LayoutMemberSeparator,
                    Span(b.start!!.line, b.start!!.charPositionInLine, b.start!!.charPositionInLine),
                    "$what 之间必须用逗号分隔(换行不是分隔符)", lint,
                )
            }
        }
    }

    /**
     * 尾逗号纪律(声明层逗号列表统一):闭合括号与最后内容同行(单行书写或
     * 收尾不换行)禁止尾逗号;闭合括号独立一行则必须以尾逗号收束。
     * 区域 = [open, close](含界符);prev 为收括号前最后一个显著 token。
     */
    private fun checkRegion(
        what: String,
        open: Token?,
        close: Token?,
        tokens: CommonTokenStream,
        diagnostics: DiagnosticBag,
        lint: LintSettings,
    ) {
        if (open == null || close == null) return
        val prev = prevSignificant(tokens, close.tokenIndex) ?: return

        if (prev.line == close.line) {
            if (prev.text == ",") {
                diagnostics.report(
                    Diag.LayoutTrailingComma,
                    Span(prev.line, prev.charPositionInLine, prev.charPositionInLine),
                    "$what 的收括号与内容同行,不能有尾逗号(闭合括号独立一行才必须以逗号结尾)", lint,
                )
            }
        } else if (prev.text != ",") {
            diagnostics.report(
                Diag.LayoutTrailingComma,
                Span(close.line, close.charPositionInLine, close.charPositionInLine),
                "$what 的闭合括号独立一行时,必须以尾逗号结束", lint,
            )
        }
    }
}
