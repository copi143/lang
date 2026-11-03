package lumos.parse

import lumos.ast.standard.Program
import lumos.diag.Category
import lumos.diag.DiagnosticBag
import lumos.diag.Span
import org.antlr.v4.runtime.*

object Parse {
    fun parse(source: String, fileName: String, diagnostics: DiagnosticBag): Program {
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
                diagnostics.error(Category.Syntax, Span(line, charPositionInLine), msg, fileName)
            }
        }
        lexer.removeErrorListeners()
        parser.removeErrorListeners()
        lexer.addErrorListener(listener)
        parser.addErrorListener(listener)
        val tree = parser.program()
        LayoutCheck.check(tree, tokens, diagnostics)
        diagnostics.check()
        return AstBuilder().build(tree)
    }
}
