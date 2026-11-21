package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 冗余括号警告:
 * - `(x)`/`((x))`/`(T)`/`((T))` 警告;嵌套折叠各有提示
 * - `(a * b) + c` 这类未改变运算顺序的书写性括号**不算冗余**(不警告)
 * - 语法必需的包裹(二元/if/match/or 类型)不警告
 */
class ParenWarningTest : LumosTest() {
    private fun warnings(src: String): List<lumos.shared.diag.Diagnostic> {
        val c = Compiler()
        c.emitLlvm(src)
        return c.warnings
    }

    @Test
    fun atomWrapsAndNestingWarn() {
        val w = warnings(
            """
            act main() -> i32 {
                val a = (5)
                val b = ((6))
                val c = (a + 1)
                print(a + b + c)
                return 0
            }
            """.trimIndent(),
        )
        assertEquals(3, w.size, "警告应为 3 条((5)、((6)) 嵌套、(6) 内层):${w.map { it.message }}")
        assertTrue(w.any { it.message.contains("冗余括号") }, "${w.map { it.message }}")
        assertTrue(w.any { it.message.contains("括号嵌套冗余") }, "${w.map { it.message }}")
    }

    @Test
    fun orderPreservingParensAreNotRedundant() {
        // (a * b) + c、-(a + 1):书写性括号不警告。
        val w = warnings(
            """
            act main() -> i32 {
                val a = 1
                val d = (a * 2) + 1
                val e = -(a + 1)
                print(d + e)
                return 0
            }
            """.trimIndent(),
        )
        assertEquals(0, w.size, "不应有警告:$w")
    }

    @Test
    fun typeParensWarn() {
        val w = warnings(
            """
            fun g(x: (i32)) -> ((i32)) = x
            act main() -> i32 {
                val v: (i32) = 3
                print(g(v))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals(4, w.size, "((i32)) 嵌套+内层 + (i32) 参数与标注:${w.map { it.message }}")
    }

    @Test
    fun noDuplicateWarnings() {
        // 返回类型解析两遍:同位置只报一次。
        val w = warnings(
            "fun g(x: (i32)) -> ((i32)) = x\nact main() -> i32 { print(g(1)) ; return 0 }",
        )
        // 同位置只报一次(返回类型解析两遍也不重复)。
        val keys = w.map { it.span.toString() + it.message }
        assertEquals(keys.size, keys.toSet().size, "警告不得重复:$w")
    }
}
