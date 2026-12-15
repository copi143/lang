package lumos.recast

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream

fun parseRules(dslText: String): List<Rule> {
    val lexer = LumosRecastLexer(CharStreams.fromString(dslText))
    val tokens = CommonTokenStream(lexer)
    val parser = LumosRecastParser(tokens)
    val tree = parser.program()
    return DslVisitor().visitProgram(tree)
}

fun parseRulesFile(path: java.nio.file.Path): List<Rule> {
    val text = java.nio.file.Files.readString(path)
    return parseRules(text)
}
