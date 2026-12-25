package lumos

import lumos.entry.lsp.SymbolQuery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 新特性 LSP 覆盖锁定(完整性体检转正):
 * 契约(声明/依赖/约束/实现/分派)、任意宽度、定长数组内层类型、泛型调用点。
 * 声明处名字不做悬停是既有契约(SymbolQueryTest 注释),本文件只锁引用位。
 */
class ContractLspTest {
    private val src = """
        contract Show {
            show(a: Self) -> string
        }
        contract Named :> Show {
            name(a: Self) -> string
        }
        struct Point { x: i32, y: i32 }
        fun Show.show(a: Point) -> string = "pt"
        fun announce[T: Show](v: T) -> string = v.show()
        fun widen(z: i72) -> i72 = z
        val Nums: [i32, 3] = #[1, 2, 3]
        act main() -> i32 {
            val p = Point#{ x: 1, y: 2 }
            print(announce(p))
            print(Show.show(p))
            return 0
        }
    """.trimIndent()

    private fun col(line: Int, name: String): Int {
        val l = src.split('\n')[line]
        val c = l.indexOf(name)
        assertTrue(c >= 0, "未找到 $name @ line $line: $l")
        return c
    }

    private fun hover(line: Int, name: String) =
        assertNotNull(SymbolQuery.hover(src, "t.lm", line, col(line, name)), "悬停为空:$name@line${line + 1}")

    @Test
    fun contractReferenceSitesHover() {
        // Self 占位：契约签名里的接收者(专用符号)。
        assertTrue(hover(1, "Self").contains("契约签名的接收者占位"), "Self 悬停")
        // 依赖位(:> 后的契约名)与约束位([T: Show])→ 契约符号。
        assertTrue(hover(3, "Show").contains("contract Show"), hover(3, "Show"))
        assertTrue(hover(8, "Show").contains("contract Show"), "约束位契约悬停")
    }

    @Test
    fun dispatchSiteHoversAndJumpsToSignature() {
        // 泛型体内分派点 v.show():悬停显示签名,跳转直达契约签名行(第 2 行)。
        val h = hover(8, "show(")
        assertTrue(h.contains("Show.show"), h)
        val d = assertNotNull(SymbolQuery.definition(src, "t.lm", 8, col(8, "show(")))
        assertEquals(2, d.second.line) // show(a: Self) 行(1 基)
    }

    @Test
    fun qualifiedImplCallSiteHover() {
        // 具体调用点的实现悬停:限定式 Show.show(p) → 实现符号(跳实现声明)。
        val h = hover(14, "show(")
        assertTrue(h.contains("pt") || h.contains("Show.show") || h.contains("fun"), h)
    }

    @Test
    fun widthAndFixedArrayInnerTypes() {
        // 任意宽度 i72:按名即时生成符号(静态表只含收录族)。
        assertTrue(hover(9, "i72").contains("72 位"), "i72 悬停")
        // 定长数组 [i32, 3] 的内层 i32:Collector.type 漏 super 曾使数组元素位全空。
        assertTrue(hover(10, "i32").contains("i32"), "定长数组内层悬停")
    }

    @Test
    fun genericCallSiteHover() {
        // 泛型调用点 announce(p):模板签名合成符号(曾无 symbol 悬停为空)。
        val h = hover(13, "announce")
        assertTrue(h.contains("announce") && h.contains("T"), h)
    }
}
