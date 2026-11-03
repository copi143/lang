package lang.parse

import lang.ast.standard.Program
import lang.diag.Category
import lang.diag.DiagnosticBag
import lang.diag.Span
import org.antlr.v4.runtime.*

object Parse {
    fun parse(source: String, fileName: String, diagnostics: DiagnosticBag): Program {
        val lexer = LangLexer(CharStreams.fromString(source, fileName))
        val parser = LangParser(CommonTokenStream(lexer))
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
        diagnostics.check()
        return AstBuilder().build(tree)
    }
}
