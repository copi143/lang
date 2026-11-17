package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 语句与控制流：while/break/match 的行为与结构规则。 */
class StatementTest : LumosTest() {
    @Test
    fun breakInWhile() {
        val src = """
            act main -> i32 {
                var i = 0
                while i < 10 {
                    if i == 3 { break }
                    i = i + 1
                }
                print(i)
                return 0
            }
        """.trimIndent()
        assertEquals("3\n", runProgram(src))
    }

    @Test
    fun breakOutsideLoop() {
        val src = """
            act main -> i32 {
                break
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("break 只能用在循环里") })
    }

    @Test
    fun matchI32() {
        val src = """
            fun f(n: i32) -> i32 {
                return match n {
                    0 => 1
                    _ => n
                }
            }
            act main() -> i32 {
                print(f(0))
                print(f(3))
                return 0
            }
        """.trimIndent()
        assertEquals("1\n3\n", runProgram(src))
    }

    @Test
    fun matchWithoutTagPatterns() {
        val src = """
            struct Pair { first: i32 second: i32 }
            act main -> i32 {
                val p = Pair#{ first: 1, second: 2 }
                val n = match p { q => q.first + q.second }
                val s = match "hi" { x => x }
                print(n)
                print(s)
                return 0
            }
        """.trimIndent()
        assertEquals("3\nhi\n", runProgram(src))
    }

    @Test
    fun loweredNamesDoNotShadowUserBindings() {
        val src = """
            act main -> i32 {
                val __match_s0 = 42
                val __lc_0 = 7
                val x = match 0 { _ => __match_s0 }
                val y = if true { __lc_0 } else { 0 }
                print(x)
                print(y)
                return 0
            }
        """.trimIndent()
        assertEquals("42\n7\n", runProgram(src))
    }

    @Test
    fun ifExprRequiresElse() {
        assertDiagnostic("act main -> i32 { val x = if true { 1 } }", "if 表达式需要 else")
    }

    @Test
    fun matchNeedsAtLeastOneBranch() {
        assertDiagnostic(
            "fun f(n: i32) -> i32 { return match n { } }\nact main -> i32 { print(f(1)) }",
            "match 至少需要一个分支",
        )
    }
}
