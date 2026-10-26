package lang

import lang.diag.CompileError
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 类型与标量：字面量后缀、as 转换、比较提升与运算规则。 */
class TypeTest : LangTest() {
    @Test
    fun primitiveSuffixAndAs() {
        val src = """
            act main -> i32 {
                print(1_i64)
                print(1_i64 + 2_i64)
                print(3 as i64)
                print(1_u8)
                print(2.5)
                print(2.5_f64 + 0.5)
                val x: i64 = 4_i64
                print(x as i32)
                return 0
            }
        """.trimIndent()
        assertEquals("1\n3\n3\n1\n2.5\n3\n4\n", runProgram(src))
    }

    @Test
    fun comparePromotesInts() {
        val src = """
            act main -> i32 {
                print(if 1 == 1_i64 { 1 } else { 0 })
                print(if 1_u8 < 2 { 1 } else { 0 })
                print(if 1_i64 > 0 { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("1\n1\n1\n", runProgram(src))
    }

    @Test
    fun noImplicitWiden() {
        val src = """
            act main -> i32 {
                print(1 + 1_i64)
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("同一数值类型") })
    }

    @Test
    fun boolLogicAndIfExpr() {
        val src = """
            act main() -> i32 {
                val x = if true && false { 1 } else { 0 }
                val y = if true || false { 1 } else { 0 }
                print(x)
                print(y)
                print(if 1 == 1 { 7 } else { 8 })
                return 0
            }
        """.trimIndent()
        assertEquals("0\n1\n7\n", runProgram(src))
    }

    @Test
    fun structContentEq() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                val a = Point { x: 1, y: 2 }
                val b = Point { x: 1, y: 2 }
                val c = Point { x: 3, y: 2 }
                print(if a == b { 1 } else { 0 })
                print(if a == c { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("1\n0\n", runProgram(src))
    }



    @Test
    fun charNegationIsRejected() {
        assertDiagnostic("act main -> i32 { print(-'a') }", "该类型不能取负")
    }
}