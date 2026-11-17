package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 错误处理：T or E 契约、or/fail 的运行结果与编译规则。 */
class ErrorHandlingTest : LumosTest() {
    @Test
    fun errorOrCatch() {
        val src = """
            variant Err { boom }
            fun f(n: i32) -> i32 or Err {
                if n == 0 {
                    fail boom
                }
                return n + 1
            }
            act main() -> i32 {
                print(f(0) or -1)
                print(f(2) or -1)
                return 0
            }
        """.trimIndent()
        assertEquals("-1\n3\n", runProgram(src))
    }

    @Test
    fun actMustCatchError() {
        val src = """
            variant Err { boom }
            fun f() -> i32 or Err { fail boom }
            act main() -> i32 {
                print(f())
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("必须用 or 处理错误") })
    }

    @Test
    fun orOnBoolIsError() {
        val src = """
            act main() -> i32 {
                val x = true or false
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("or 只能用于 T or E") })
    }

    @Test
    fun orBindError() {
        val src = """
            variant Err { boom, other }
            fun f(n: i32) -> i32 or Err {
                if n == 0 { fail boom }
                if n == 1 { fail other }
                return n
            }
            fun code(e: Err) -> i32 {
                return match e {
                    boom => -1
                    other => -2
                }
            }
            act main -> i32 {
                print(f(2) or e => code(e))
                print(f(0) or e => code(e))
                print(f(1) or e => code(e))
                return 0
            }
        """.trimIndent()
        assertEquals("2\n-1\n-2\n", runProgram(src))
    }

    @Test
    fun orFailPropagates() {
        val src = """
            variant Err { boom, other }
            fun f(n: i32) -> i32 or Err {
                if n == 0 { fail boom }
                return n
            }
            fun g(n: i32) -> i32 or Err {
                val x = f(n) or fail
                return x + 1
            }
            fun rethrow(n: i32) -> i32 or Err {
                val x = f(n) or fail other
                return x
            }
            act main -> i32 {
                print(g(2) or -1)
                print(g(0) or -1)
                print(f(2) or f(3) or -1)
                print(f(0) or f(3) or -1)
                print(f(0) or { -2 })
                print(rethrow(0) or -1)
                return 0
            }
        """.trimIndent()
        assertEquals("3\n-1\n2\n3\n-2\n-1\n", runProgram(src))
    }

    @Test
    fun bareFailMustFollowOr() {
        val src = """
            variant Err { boom }
            fun f() -> i32 or Err { fail }
            act main -> i32 { return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("裸 fail") })
    }

    @Test
    fun resultConstructorRequiresContext() {
        val d = assertDiagnostic("act main -> i32 { val r = Result::ok(1) }", "Result 构造需要")
        assertEquals(Category.Result, d.category)
    }
}
