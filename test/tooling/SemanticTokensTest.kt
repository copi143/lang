package lumos

import lumos.entry.lsp.SemanticHighlight
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 语义高亮：词法层(残缺代码可用)+ Check 成功时的语义覆盖(引用按 symbol 分类)。 */
class SemanticTokensTest {
    private data class Tok(val line: Int, val char: Int, val len: Int, val type: String, val mods: Int)

    private fun decode(data: List<Int>): List<Tok> {
        val out = mutableListOf<Tok>()
        var line = 0
        var char = 0
        var i = 0
        while (i < data.size) {
            line += data[i]
            char = if (data[i] == 0) char + data[i + 1] else data[i + 1]
            out += Tok(line, char, data[i + 2], SemanticHighlight.tokenTypes[data[i + 3]], data[i + 4])
            i += 5
        }
        return out
    }

    /** 在 `at` 子串 + `shift` 偏移处断言一个长为 `name.length` 的 token 及其语义类别与修饰位。 */
    private fun assertType(src: String, at: String, name: String, type: String, mods: Int = 0, shift: Int = 0) {
        val line1 = src.substringBefore(at).count { it == '\n' } + 1
        val lineText = src.split('\n')[line1 - 1]
        val expectChar = lineText.indexOf(at) + shift // Kotlin 下标即 UTF-16
        val toks = decode(SemanticHighlight.compute(src, "test.lm"))
        val hit = toks.firstOrNull { it.line == line1 - 1 && it.char == expectChar }
        assertEquals(Tok(line1 - 1, expectChar, name.length, type, mods), hit, "在 $line1:$expectChar 找 $name")
    }

    @Test
    fun lexicalClassesWorkOnBrokenCode() {
        val src = "act main -> i32 { // 备注\n    val x: i32x = \"s\"\n    return 0\n}"
        assertType(src, "act", "act", "keyword")
        assertType(src, "//", "// 备注", "comment")
        assertType(src, "\"s\"", "\"s\"", "string")
        assertType(src, "return", "return", "keyword")
        // i32x 是未知类型,Check 失败,但词法层把 val 后的 x 认作变量声明。
        assertType(src, "val", "val", "keyword")
    }

    @Test
    fun numbersAndCharLiteralsAreColored() {
        val src = "act main -> i32 {\n    val c: char = 'A\n    val n = 42\n    return 0\n}"
        assertType(src, "'A", "'A", "string")
        assertType(src, "42", "42", "number")
    }

    @Test
    fun functionDeclarationAndCallAreFunction() {
        val src = """
            fun add(a: i32, b: i32) -> i32 { return a + b }
            act main -> i32 {
                print(add(1, 2))
                return 0
            }
        """.trimIndent()
        assertType(src, "add(a", "add", "function", 1) // 声明位:词法层 fun 前驱规则
        assertType(src, "add(1", "add", "function") // 调用位:语义层 symbol
        assertType(src, "print(", "print", "function", 2) // 内建:function + builtin
        assertType(src, "a +", "a", "parameter") // 参数引用:symbol 精确分类
    }

    @Test
    fun localShadowsBuiltinAndStillClassified() {
        val src = """
            act main -> i32 {
                val len = 3
                print(len)
                return 0
            }
        """.trimIndent()
        assertType(src, "len =", "len", "variable", 1) // val 前驱规则
        assertType(src, "len)", "len", "variable") // 引用:symbol=Local,不是内建函数
    }

    @Test
    fun typeAnnotationsAndStructLiteralAreType() {
        val src = """
            struct Point { x: i32,
                name: string }
            act main -> i32 {
                val p = Point#{ x: 1, name: "a" }
                return p.x
            }
        """.trimIndent()
        assertType(src, "Point {", "Point", "type", 1) // struct 声明名
        assertType(src, "i32", "i32", "type") // 类型注解(NamedType)
        assertType(src, "p = Point", "Point", "type", shift = 4) // 构造点(NewExpr 起始)
    }

    @Test
    fun arrayLitAnnotationAndSharpBraceConstructsAreType() {
        val src = """
            struct Box {n: i32}
            act main -> i32 {
                val a = i32#[1, 2]
                val b = Box#{ n: a[0] }
                return b.n
            }
        """.trimIndent()
        // 词法层前驱规则:紧邻 #[ / #{ 的 NAME 着类型色(含显式元素标注)。
        assertType(src, "= i32#", "i32", "type", shift = 2)
        assertType(src, "= Box#", "Box", "type", shift = 2)
    }

    @Test
    fun variantsAndMatchPatternsAreEnumMembers() {
        val src = """
            variant Err {bad, timeout}
            act main -> i32 {
                val e = timeout
                return match e {
                    bad => 1
                    _ => 2
                }
            }
        """.trimIndent()
        assertType(src, "Err {", "Err", "type", 1)
        assertType(src, "= timeout", "timeout", "enumMember", shift = 2) // 引用:symbol=Variant
        assertType(src, "bad =>", "bad", "enumMember") // match 模式:全局变体名
    }

    @Test
    fun utf16ColumnsConvertOnLinesWithEmoji() {
        // 😀 占 2 个 UTF-16 码元、1 个码点:其后注释的 LSP character 应比码点列大 1。
        val src = "act main -> i32 { return 0 } // 😀 尾注"
        val toks = decode(SemanticHighlight.compute(src, "test.lm"))
        val comment = toks.first { it.type == "comment" }
        val expect = src.indexOf("//") // Kotlin 下标即 UTF-16
        assertEquals(expect, comment.char)
    }

    @Test
    fun multilineStringCommentsAndTextAreColoredSeparately() {
        val tq = "\"\"\""
        val src = """
            val x = $tq //
                | 😀 one // comment
                | 😀 two
            $tq
        """.trimIndent()
        val lines = src.split('\n')
        val tokens = decode(SemanticHighlight.compute(src, "test.lm"))
            .filter { it.type == "string" || it.type == "comment" }
        val openingCol = lines[0].indexOf(tq)
        val commentCol = lines[1].indexOf("//")
        assertEquals(
            listOf(
                Tok(0, openingCol, lines[0].length - openingCol, "string", 0),
                Tok(1, 0, commentCol, "string", 0),
                Tok(1, commentCol, lines[1].length - commentCol, "comment", 0),
                Tok(2, 0, lines[2].length, "string", 0),
                Tok(3, 0, lines[3].length, "string", 0),
            ),
            tokens,
        )
    }

    @Test
    fun deltaEncodingIsSortedAndWellFormed() {
        val src = "struct P {x: i32}\nfun f(a: P) -> P { return a }\n// c\n"
        val data = SemanticHighlight.compute(src, "test.lm")
        assertEquals(0, data.size % 5)
        var line = 0
        var char = 0
        var i = 0
        while (i < data.size) {
            line += data[i]
            char = if (data[i] == 0) char + data[i + 1] else data[i + 1]
            assertTrue(char >= 0)
            assertTrue(data[i + 2] > 0)
            assertTrue(data[i + 3] in SemanticHighlight.tokenTypes.indices)
            i += 5
        }
    }
}
