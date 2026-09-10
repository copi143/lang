package lang.parse

import lang.ast.Program
import lang.diag.DiagnosticBag
import lang.diag.Span
import lang.parse.antlr.LangLexer
import lang.parse.antlr.LangParser
import org.antlr.v4.runtime.BaseErrorListener
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.RecognitionException
import org.antlr.v4.runtime.Recognizer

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
                diagnostics.error(Span(line, charPositionInLine), msg)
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
