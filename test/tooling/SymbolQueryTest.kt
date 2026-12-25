package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import lumos.entry.lsp.SymbolQuery

/**
 * 符号查询(hover/definition):光标处名字 -> Check 回填的符号(遮蔽天然正确),
 * 声明位置经 declSpan/declFile 定位;Check 失败时不做猜测。
 */
class SymbolQueryTest {

    private val src = """
        val Limit: i32 = 100
        struct Point {
            x: i32,
            y: i32,
        }
        fun add(a: i32, b: i32) -> i32 {
            return a + b
        }
        act main -> i32 {
            val p = Point#{ x: 1, y: 2 }
            val total = add(p.x, Limit)
            print(total)
            return 0
        }
    """.trimIndent()

    /** 行(0 基)里名字首次出现的 UTF-16 列。 */
    private fun colOf(line: Int, name: String): Int {
        val l = src.split('\n')[line]
        return l.indexOf(name)
    }

    @Test
    fun hoverDocsStructuredBlocks() {
        // 悬停的结构化形态:代码块(签名)先行,渲染与 hover 字符串一致。
        val line = 2
        val blocks = SymbolQuery.hoverDocs(src, "t.lm", line, colOf(line, "i32"))
        assertNotNull(blocks)
        assertTrue(blocks.first() is lumos.entry.lsp.Doc.Code, "首块应为代码块:${blocks.map { it::class.simpleName }}")
        assertEquals(lumos.entry.lsp.render(blocks), SymbolQuery.hover(src, "t.lm", line, colOf(line, "i32")))
    }

    @Test
    fun hoversBuiltinType() {
        // 内建类型名走 BuiltinTypes 名录进符号表：悬停给出定义文档。
        // 行 2(0 基)是 struct 字段 `x: i32`。
        val h = SymbolQuery.hover(src, "t.lm", 2, colOf(2, "i32"))
        assertNotNull(h)
        assertTrue(h.contains("内建类型 i32"), h)
        assertTrue(h.contains("32 位有符号整数"), h)
        // 说明文字必须在 ```lumos 代码块之外，否则会被当代码渲染。
        assertTrue(h.contains("```\n32 位有符号整数"), h)
    }

    @Test
    fun hoversLocalParameterFunctionAndConstant() {
        // total(局部 val;悬停在引用处——声明名悬停本轮不做)
        val h1 = SymbolQuery.hover(src, "t.lm", 11, colOf(11, "total"))
        assertNotNull(h1)
        assertTrue(h1.contains("val total: i32"), h1)
        // add(函数签名)
        val h2 = SymbolQuery.hover(src, "t.lm", 10, colOf(10, "add"))
        assertNotNull(h2)
        assertTrue(h2.contains("fun add(i32, i32) -> i32"), h2)
        // a(参数)
        val h3 = SymbolQuery.hover(src, "t.lm", 6, colOf(6, "a"))
        assertNotNull(h3)
        assertTrue(h3.contains("param a: i32"), h3)
        // Limit(编译期常量)
        val h4 = SymbolQuery.hover(src, "t.lm", 10, colOf(10, "Limit"))
        assertNotNull(h4)
        assertTrue(h4.contains("val Limit: i32") && h4.contains("编译期常量"), h4)
    }

    @Test
    fun definitionPointsAtDeclaration() {
        val d = SymbolQuery.definition(src, "t.lm", 10, colOf(10, "add"))
        assertNotNull(d)
        assertTrue(d.first.endsWith("t.lm"), d.first)
        assertEquals(6, d.second.line) // fun add 在第 7 行(1 基)
        // total 的声明在 10 行,val 绑定名即声明位
        val d2 = SymbolQuery.definition(src, "t.lm", 11, colOf(11, "total"))
        assertNotNull(d2)
        assertEquals(11, d2.second.line)
    }

    @Test
    fun typeNameHoverAndDefinition() {
        // NewExpr 构造点(Point#{...}):struct 摘要悬停 + 跳声明。
        val line = 9
        val col = src.split('\n')[line].indexOf("Point")
        val h = SymbolQuery.hover(src, "t.lm", line, col)
        assertNotNull(h)
        assertTrue(h.contains("struct Point") && h.contains("x: i32"), h)
        val d = SymbolQuery.definition(src, "t.lm", line, col)
        assertNotNull(d)
        assertEquals(2, d.second.line) // struct Point 声明(1 基第 2 行)
        // 内建类型名(i32)不在类型表:悬停无结果。
        val h2 = SymbolQuery.hover(src, "t.lm", 6, src.split('\n')[6].indexOf("i32"))
        assertNull(h2)
    }

    @Test
    fun plainTextPositionReturnsNull() {
        assertNull(SymbolQuery.hover(src, "t.lm", 10, 0)) // 行首缩进
        assertNull(SymbolQuery.definition(src, "t.lm", 10, 0))
    }

    @Test
    fun brokenCodeHasNoGuesses() {
        val bad = "act main -> i32 { val x = ; return 0 }"
        assertNull(SymbolQuery.hover(bad, "t.lm", 0, 20))
        assertNull(SymbolQuery.definition(bad, "t.lm", 0, 20))
    }

    @Test
    fun shadowingResolvesInnermost() {
        val s = """
            act main -> i32 {
                val a = 1
                if true {
                    val a = 2
                    print(a)
                }
                return 0
            }
        """.trimIndent()
        // print(a)(0 基第 4 行)的 a 是内层(1 基第 4 行声明)
        val d = SymbolQuery.definition(s, "t.lm", 4, s.split('\n')[4].indexOf("a"))
        assertNotNull(d)
        assertEquals(4, d.second.line)
    }
}
