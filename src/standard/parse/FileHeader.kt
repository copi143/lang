package lumos.standard.parse

import lumos.ast.Modifier
import lumos.parse.LumosLexer
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Span
import lumos.standard.ast.StringLit
import org.antlr.v4.runtime.Token

/**
 * 文件头注解列表（`@file [ @注解, … ]`）在语法分析之前的核对与读取。
 *
 * 文法只认 `@ 名字 [`。头部的名字、列表是否为空在这里点名，注解的名字与实参是否合法由 Check 点名。
 * 列表没有闭合时，词法会把其后的换行全部吞掉（方括号内的换行被忽略），整份文件跟着错位——所以
 * 在这里判定，并给出应当补 `]` 的源码位置：调用方补上后重新词法分析，只报这一条，文件的其余
 * 部分照常解析。
 */
internal object FileHeader {
    /** 只能是一条顶层声明开头的记号：列表里出现它们，说明列表在此之前就结束了。 */
    private val DECL_START = setOf(
        LumosLexer.USE, LumosLexer.FFI, LumosLexer.DEF, LumosLexer.FUN, LumosLexer.ACT,
        LumosLexer.VAL, LumosLexer.VAR, LumosLexer.CONTRACT, LumosLexer.IDENTITY, LumosLexer.STRUCT,
        LumosLexer.VARIANT, LumosLexer.ENUM, LumosLexer.MARK, LumosLexer.OPAQUE, LumosLexer.IMPL,
        LumosLexer.PUB, LumosLexer.PRV,
    )

    /**
     * 核对文件头。文件不以 `@ 名字 [` 开头时什么都不做。
     * 返回应当补 `]` 的源码下标；列表已闭合（或文件没有文件头）返回 null。
     */
    fun check(source: String, tokens: List<Token>, diagnostics: DiagnosticBag, fileName: String): Int? {
        // 只看默认通道:空白与注释在隐藏通道里,会夹在 `@`、`file`、`[` 之间。
        val tokens = tokens.filter { it.channel == Token.DEFAULT_CHANNEL }
        var i = 0
        while (i < tokens.size && tokens[i].type == LumosLexer.NL) i++
        if (i + 2 >= tokens.size) return null
        if (tokens[i].type != LumosLexer.AT || tokens[i + 1].type != LumosLexer.NAME || tokens[i + 2].type != LumosLexer.LBRACK) return null
        fun error(token: Token, message: String) =
            diagnostics.error(Category.Syntax, span(token), message, fileName)

        if (tokens[i + 1].text != "file") {
            error(tokens[i + 1], "文件注解列表的头部是 @file(写作 @file [ @注解, … ])")
        }
        // 列表项是 `@名字(…)`:实参在圆括号里,方括号按嵌套计;直接位于列表里的只有注解与逗号。
        var brackets = 0
        var parens = 0
        var items = 0
        var closed = false
        var firstDecl: Token? = null
        for (j in i + 2 until tokens.size) {
            val t = tokens[j]
            when (t.type) {
                LumosLexer.LBRACK, LumosLexer.LSHARPBRACK -> brackets++
                LumosLexer.RBRACK -> {
                    brackets--
                    if (brackets == 0) {
                        closed = true
                        break
                    }
                }
                LumosLexer.LPAREN, LumosLexer.LSHARPLPAREN -> parens++
                LumosLexer.RPAREN -> if (parens > 0) parens--
                LumosLexer.AT -> if (brackets == 1 && parens == 0) items++
            }
            if (brackets == 1 && parens == 0 && t.type in DECL_START) {
                firstDecl = t
                break
            }
        }
        if (!closed) {
            error(
                tokens[i + 2],
                "文件注解列表没有闭合:列表以 @file [ 开始,必须在第一条声明之前以 ] 结束",
            )
            return firstDecl?.startIndex ?: source.length
        }
        if (items == 0) error(tokens[i + 2], "文件注解列表为空(去掉它,或至少写一条 @注解)")
        return null
    }

    private fun span(t: Token) = Span(t.line, t.charPositionInLine, t.charPositionInLine + (t.text?.length ?: 0))
}

/**
 * 文件头 `@lint` 里 `"规则=级别"` 形态的规格。只收字符串字面量;别的形态、未知的规则与级别在
 * 这里原样跳过,由 Check 点名——语法层的可调诊断先于 Check 报出,能用的级别先用上。
 */
internal fun lintOf(annotations: List<Modifier>, base: LintSettings): LintSettings {
    var acc = base
    for (a in annotations) {
        if (a.name != "lint") continue
        for (v in a.values) {
            val (slug, levelText) = LintSettings.splitSpec((v as? StringLit)?.value ?: continue)
            acc = LintSettings.parseLevel(levelText)?.let { acc.with(slug, it) ?: acc } ?: acc
        }
    }
    return acc
}
