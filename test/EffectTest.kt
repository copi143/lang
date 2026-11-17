package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 效果与颜色：fun/act 颜色约束与无副作用表达式不能作语句。 */
class EffectTest : LumosTest() {
    @Test
    fun funCannotCallPrint() {
        val src = """
            fun main() -> i32 {
                print(1)
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("fun 不能调用 act") })
    }

    @Test
    fun funCannotUseMut() {
        val src = """
            struct Point { x: i32 y: i32 }
            fun f() -> i32 {
                mut a = Point#{ x: 1, y: 2 }
                return a.x
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("fun 里不能使用 mut") })
    }

    @Test
    fun actCallAsStatementIsAllowed() {
        val src = """
            act foo() -> i32 {
                print(1)
                return 1
            }
            act main() -> i32 {
                foo()
                return 0
            }
        """.trimIndent()
        assertEquals("1\n", runProgram(src))
    }

    @Test
    fun funCallAsStatementIsRejected() {
        val src = """
            fun bar() -> i32 {
                return 1
            }
            act main() -> i32 {
                bar()
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("函数调用结果未被使用") })
    }

    @Test
    fun binaryExprAsStatementIsRejected() {
        val src = """
            act foo() -> i32 {
                print(1)
                return 1
            }
            act main() -> i32 {
                foo() + 1
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("表达式结果未被使用") })
    }

    @Test
    fun valAssignmentWithUnusedResultIsAllowed() {
        val src = """
            act foo() -> i32 {
                print(1)
                return 1
            }
            act main() -> i32 {
                val xxx = foo() + 1
                print(xxx)
                return 0
            }
        """.trimIndent()
        assertEquals("1\n2\n", runProgram(src))
    }

}
