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
        val listener = object : BaseErrorListener() {
            override fun syntaxError(
                recognizer: Recognizer<*, *>?,
                offendingSymbol: Any?,
                line: Int,
                charPositionInLine: Int,
                msg: String,
                e: RecognitionException?,
            ) {
                diagnostics.error(
                    Category.Syntax,
                    Span(line, charPositionInLine, charPositionInLine),
                    if ((offendingSymbol as? Token)?.text?.contains('\n') == true) {
                        "表达式在换行处被中断:括号外的换行结束语句,跨行表达式请用小括号包裹"
                    } else if (msg.startsWith("token recognition error at: '#")) {
                        // #[/#{ 是单记号(数组/struct 构造符),与 :: => 一样不容内部空格。
                        "游离的 '#':构造标记 #[ (数组)与 #{ (struct)中间不能有空格"
                    } else if (msg.startsWith("token recognition error at: '\$")) {
                        // $ 只出现在引号名字 $"...":未闭合(断行/缺收引号)或游离的 $。
                        "游离或未闭合的 '\$\"':引号名字写作 \$\"...\"(单行,收引号不可缺)"
                    } else {
                        msg
                    },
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
