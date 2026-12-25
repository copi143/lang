package lumos

import lumos.shared.MultiLineStrings
import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 无转义多行字符串：margin、可选注释标记与行首缩进闭合。 */
class MultiLineStringTest : LumosTest() {
    private val tq = "\"\"\""

    @Test
    fun commentsBlankLinesAndTrailingSpaces() {
        // · 只是可见的测试占位，替换后分别代表三个后缀空格。
        this run """
            act main -> i32 {
                val x = $tq //
                // 无 | 的整行注释跳过
                | line 1   // 注释及其前面的空格删除
                | line 2···

                | // 有 | 的显式空行保留
                | line 3// 标记前可以没有空格
                $tq
                print(x)
                return 0
            }
        """.trimIndent().replace('·', ' ') expect "line 1\nline 2   \n\nline 3\n"
    }

    @Test
    fun rawTextAndInlineDelimiterArePreserved() {
        this run """
            act main -> i32 {
                val x = $tq
                | \n \t \\ // 无标记时只是正文
                | inline $tq text
                | $tq
                $tq
                print(x)
                return 0
            }
        """.trimIndent() expect "\\n \\t \\\\ // 无标记时只是正文\ninline $tq text\n$tq\n"
    }

    @Test
    fun decoderNormalizesNewlinesAndKeepsExplicitBlankLine() {
        // → 表示 tab，· 表示普通空格；覆盖头部分隔、| 后单字符与注释前空白三类 [ \t] 规则。
        val literal = """
            $tq→#
              |→one···→→# comment
            |  two··
            |
            $tq
        """.trimIndent().replace('→', '\t').replace('·', ' ')
        for (newline in listOf("\n", "\r\n", "\r")) {
            val parsed = MultiLineStrings.parse(
                literal.replace("\n", newline),
                startLine = 20,
                startColumn = 3,
            )
            assertTrue(parsed.issues.isEmpty(), parsed.issues.toString())
            assertEquals("one\n two  \n", parsed.value)
        }
    }

    @Test
    fun nonMarginContentLineIsSyntaxErrorAtItsOwnLine() {
        val d = this run """
            act main -> i32 {
                val x = $tq
                | ok
                broken
                $tq
                print(x)
                return 0
            }
        """.trimIndent() compileDiagnostic "必须以 '|' 开头"
        assertEquals(Category.Syntax, d.category)
        assertEquals(4, d.span.line, d.toString())
        assertEquals(4, d.span.left, d.toString())
    }

    @Test
    fun malformedHeaderAndMissingCloseAreDiagnosed() {
        this run """
            act main -> i32 {
                val x = $tq bad marker
                | x
                $tq
                print(x)
                return 0
            }
        """.trimIndent() compile "注释标记"

        this run """
            act main -> i32 {
                val x = $tq bad→marker
                | x
                $tq
                print(x)
                return 0
            }
        """.trimIndent().replace('→', '\t') compile "注释标记"

        this run """
            act main -> i32 {
                val x = $tq
                | x
        """.trimIndent() compileDiagnostic "未闭合的多行字符串"
    }
}
