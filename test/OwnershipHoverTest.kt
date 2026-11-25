package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import lumos.entry.lsp.Doc
import lumos.entry.lsp.SymbolQuery

/**
 * LSP hover 的所有权决策段:
 * - 函数局部绑定的悬停显示 move@末次使用 等决策(CoreOwnership 采集)
 * - 非局部(顶层常量/类型名)与无决策时不追加
 * - value 语义:move 之后读取照常(不引入 use-after-move 错误)
 */
class OwnershipHoverTest : LumosTest() {
    private val src = """
        struct Big {
            a: i32,
            b: i32,
        }
        fun consume(b: Big) -> i32 = b.a
        act main -> i32 {
            val s = Big#{ a: 1, b: 2 }
            val total = consume(s) + s.b
            print(total)
            return 0
        }
    """.trimIndent()

    @Test
    fun hoverShowsMoveDecision() {
        // s.b 的 s:末次使用位 → move 决策(consume(s) 在前,非末次)。
        // 结构化断言:块形态 = 代码块(签名) + KV(所有权) + Bullet(决策)。
        val line = src.lines().indexOfFirst { it.contains("consume(s) + s.b") }
        val col = src.lines()[line].indexOf("s.b")
        val blocks = SymbolQuery.hoverDocs(src, "t.lm", line, col)
        assertNotNull(blocks)
        assertEquals(3, blocks.size, "块序列:签名/所有权标题/决策列表:${blocks.map { it::class.simpleName }}")
        assertEquals("lumos", (blocks[0] as Doc.Code).language)
        val bullet = blocks[2] as Doc.Bullet
        assertTrue(bullet.items.any { it.contains("move") }, "决策列表应含 move:$bullet")
        // 渲染等价:hover 字符串 = 块渲染。
        val rendered = lumos.entry.lsp.render(blocks)
        assertEquals(rendered, SymbolQuery.hover(src, "t.lm", line, col))
    }

    @Test
    fun valueSemanticsReadingAfterMoveIsLegal() {
        // s.b 在 move 位之后仍合法(值语义:读取的是副本)——语言不变式锁定。
        val out = runProgram(src)
        assertEquals("3\n", out)
    }

    @Test
    fun funNameAtCallSiteHasNoOwnershipSection() {
        // 函数名调用位(非局部绑定):无所有权段。
        val line = src.lines().indexOfFirst { it.contains("consume(s) + s.b") }
        val col = src.lines()[line].indexOf("consume")
        val hover = SymbolQuery.hover(src, "t.lm", line, col)
        if (hover != null) assertTrue(!hover.contains("所有权"), "函数名不应有所有权段:$hover")
    }
}
