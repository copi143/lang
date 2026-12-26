package lumos

import lumos.entry.lsp.Completion
import lumos.entry.lsp.SemanticHighlight
import lumos.parse.LumosLexer
import lumos.shared.fs.InMemoryFileSystem
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * LSP 两张手工维护的关键字表与词法保留词表的同步锁：
 *
 * - 词法里的每个保留字都着 keyword 色；
 * - 文法使用的保留字都进补全，文法未使用的保留字（留给以后的 `and`/`by`）不进补全。
 *
 * 保留词取自 ANTLR 生成的词法词汇表，「文法是否使用」按解析器文法里的整词引用判定，
 * 两张表都不必再手工对照 `LumosLexer.g4`。
 */
class KeywordSyncTest {
    /** 词法保留字：记号名 → 字面量。只收全小写字母的字面量记号（运算字与 true/false 常量名不在内）。 */
    private fun reservedWords(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val vocabulary = LumosLexer.VOCABULARY
        for (type in 1..vocabulary.maxTokenType) {
            val literal = vocabulary.getLiteralName(type)?.removeSurrounding("'") ?: continue
            if (literal.isNotEmpty() && literal.all { it in 'a'..'z' }) {
                out += vocabulary.getSymbolicName(type)!! to literal
            }
        }
        return out
    }

    /** 解析器文法是否引用某记号：按整词匹配，注释不计。 */
    private fun usedByParser(symbolicName: String): Boolean {
        val grammar = File("src/antlr/LumosParser.g4").readText()
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .lineSequence().joinToString("\n") { it.substringBefore("//") }
        return Regex("(?<![A-Za-z0-9_])$symbolicName(?![A-Za-z0-9_])").containsMatchIn(grammar)
    }

    @Test
    fun everyReservedWordIsHighlightedAsKeyword() {
        val words = reservedWords()
        assertTrue(words.size >= 39, "词法保留词表读取异常:${words.map { it.second }}")
        val text = words.joinToString(" ") { it.second }
        val data = SemanticHighlight.compute(text, "test.lm", InMemoryFileSystem())
        val colored = HashMap<String, String>()
        var char = 0
        var i = 0
        while (i < data.size) {
            // 单行文本:行增量恒为 0,列偏移依次累加。
            char = if (data[i] == 0) char + data[i + 1] else data[i + 1]
            val length = data[i + 2]
            colored[text.substring(char, char + length)] = SemanticHighlight.tokenTypes[data[i + 3]]
            i += 5
        }
        val missing = words.filter { colored[it.second] != "keyword" }.map { it.second }
        assertEquals(emptyList(), missing, "词法保留词未被着 keyword 色")
    }

    @Test
    fun completionOffersExactlyTheReservedWordsTheParserUses() {
        val labels = Completion.complete("act main -> i32 { ", "test.lm", 0, 18, InMemoryFileSystem())
            .map { it.label }.toSet()
        val used = reservedWords().filter { usedByParser(it.first) }.map { it.second }
        val unused = reservedWords().filterNot { usedByParser(it.first) }.map { it.second }
        assertEquals(emptyList(), (used - labels).sorted(), "文法使用的保留字应进补全")
        assertEquals(emptyList(), (unused intersect labels).sorted(), "文法未使用的保留字不进补全")
    }
}
