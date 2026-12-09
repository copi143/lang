package lumos.standard.parse

import lumos.parse.LumosLexer
import lumos.parse.LumosParser
import lumos.standard.ast.Program
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Span
import org.antlr.v4.runtime.*
import org.antlr.v4.runtime.atn.PredictionMode
import org.antlr.v4.runtime.misc.ParseCancellationException

object Parse {

    /** 声明关键字:只在顶层(或能力域块)合法,不能开启块内语句。 */
    private val DECL_KEYWORDS = setOf(
        LumosLexer.USE, LumosLexer.DEF, LumosLexer.FUN, LumosLexer.FFI, LumosLexer.CONTRACT,
        LumosLexer.PUB, LumosLexer.ACT, LumosLexer.IDENTITY, LumosLexer.STRUCT, LumosLexer.VARIANT,
        LumosLexer.ENUM, LumosLexer.MARK,
    )

    /** 函数类声明关键字(提示 lambda 替代写法)。 */
    private val FUN_LIKE = setOf(LumosLexer.FUN, LumosLexer.ACT, LumosLexer.DEF)

    /** 语句起点的前一个显著 token:块开括号、lambda 箭头、分号、前一语句块的收括号、else。 */
    private val STATEMENT_STARTERS = setOf(
        LumosLexer.LBRACE, LumosLexer.ARROW, LumosLexer.SEMI, LumosLexer.RBRACE, LumosLexer.ELSE,
    )

    /** 报错 token 是声明关键字且落在语句起点(块内声明)。 */
    private fun isDeclInBlock(recognizer: Recognizer<*, *>?, token: Token): Boolean {
        if (token.type !in DECL_KEYWORDS) return false
        val stream = (recognizer as? Parser)?.tokenStream ?: return false
        var i = token.tokenIndex - 1
        while (i >= 0) {
            val t = stream.get(i)
            if (t.channel != Token.HIDDEN_CHANNEL && t.type != LumosLexer.NL) {
                return t.type in STATEMENT_STARTERS
            }
            i--
        }
        return false
    }

    /**
     * @param lenient 为 true 时不因诊断抛出:ANTLR 错误恢复仍产出(残缺)树,
     * 供 LSP 补全等需要容错消费方的场景；编译主路径保持失败即中止。
     */
    fun parse(
        source: String,
        fileName: String,
        diagnostics: DiagnosticBag,
        lenient: Boolean = false,
        lint: LintSettings = LintSettings(),
    ): Program {
        val lexer = LumosLexer(CharStreams.fromString(source, fileName))
        val tokens = CommonTokenStream(lexer)
        val parser = LumosParser(tokens)
        // 块内声明的已报位置:同一 token 上 ANTLR 可能连报两种错误(no viable
        // alternative + missing '}'),按位置去重。
        val declInBlockReported = mutableSetOf<Pair<Int, Int>>()
        val listener = object : BaseErrorListener() {
            override fun syntaxError(
                recognizer: Recognizer<*, *>?,
                offendingSymbol: Any?,
                line: Int,
                charPositionInLine: Int,
                msg: String,
                e: RecognitionException?,
            ) {
                val token = offendingSymbol as? Token
                val declKeyword = token?.takeIf { isDeclInBlock(recognizer, it) }
                if (declKeyword != null && !declInBlockReported.add(line to charPositionInLine)) return
                val message = when {
                    token?.text?.contains('\n') == true ->
                        "表达式在换行处被中断:括号外的换行结束语句,跨行表达式请用小括号包裹"

                    msg.startsWith("token recognition error at: '#") ->
                        // #[/#{ 是单记号(数组/struct 构造符),与 :: => 一样不容内部空格。
                        "游离的 '#':构造标记 #[ (数组)与 #{ (struct)中间不能有空格"

                    msg.startsWith("token recognition error at: '\$") ->
                        // $ 只出现在引号名字 $"...":未闭合(断行/缺收引号)或游离的 $。
                        "游离或未闭合的 '\$\"':引号名字写作 \$\"...\"(单行,收引号不可缺)"

                    declKeyword != null -> {
                        // 块内声明:声明关键字落在语句起点。文法没有嵌套函数/局部
                        // 类型,裸报是"no viable alternative at input '{ fun'"加一串
                        // 恢复级联——首条点名意图。
                        val hint = if (declKeyword.type in FUN_LIKE) {
                            "——局部函数请用 lambda 绑定(val helper = lambda { ... })"
                        } else {
                            ""
                        }
                        "声明不能出现在块内:'${declKeyword.text}' 只能在顶层(或 @rawmem/@normal 块)声明$hint"
                    }

                    else -> msg
                }
                diagnostics.error(
                    Category.Syntax,
                    Span(line, charPositionInLine, charPositionInLine),
                    message,
                    fileName,
                )
            }
        }
        lexer.removeErrorListeners()
        lexer.addErrorListener(listener)
        // 两段式解析:第一遍 SLL + Bail(快路径,语法正确时零错误处理开销,
        // 也不产生诊断);失败则倒带重跑 LL + 默认错误恢复——SLL 在歧义处
        // 可能误报,完整 LL 保证诊断与树形态和单遍解析一致。
        parser.removeErrorListeners()
        parser.interpreter.predictionMode = PredictionMode.SLL
        parser.errorHandler = BailErrorStrategy()
        val tree = try {
            parser.program()
        } catch (e: ParseCancellationException) {
            // parser.reset() 自带 input.seek(0),token 流倒带重放。
            parser.reset()
            parser.interpreter.predictionMode = PredictionMode.LL
            parser.errorHandler = DefaultErrorStrategy()
            parser.addErrorListener(listener)
            parser.program()
        }
        QuotedNameCheck.check(tokens, diagnostics)
        LayoutCheck.check(tree, tokens, diagnostics, lint)
        if (!lenient) diagnostics.check()
        return AstBuilder().build(tree)
    }
}
