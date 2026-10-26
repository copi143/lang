package lang

import lang.diag.CompileError
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 绑定与别名：val/var/mut/COW 的语义运行结果与排他规则报错。 */
class BindTest : LangTest() {
    @Test
    fun cowSplitsOnWrite() {
        val src = javaClass.getResource("/cow.lang")?.readText() ?: java.io.File("examples/cow.lang").readText()
        val out = runProgram(src)
        assertEquals("1\n10\n", out)
    }

    @Test
    fun mutAliasesInPlace() {
        val out = runProgram(java.io.File("examples/mut.lang").readText())
        assertEquals("10\n10\n", out)
    }

    @Test
    fun mutCannotAliasWithLet() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                mut a = Point { x: 1, y: 2 }
                val b = a
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("mut 不能和 val/var 别名") })
    }

    @Test
    fun cowCannotBecomeMut() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                val a = Point { x: 1, y: 2 }
                mut b = a
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("不能把 COW 引用变成 mut") })
    }

    @Test
    fun valCannotWriteField() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                val a = Point { x: 1, y: 2 }
                a.x = 3
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("只读") })
    }

    @Test
    fun mutArrayAliases() {
        val src = """
            act main() -> i32 {
                mut a = array(1)
                a[0] = 1
                mut b = a
                b[0] = 5
                print(a[0])
                print(b[0])
                return 0
            }
        """.trimIndent()
        assertEquals("5\n5\n", runProgram(src))
    }

    @Test
    fun valCannotIndexAssign() {
        val src = """
            act main() -> i32 {
                val a = array(1)
                a[0] = 1
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("只读") })
    }

    @Test
    fun mutCannotShareArgWithVal() {
        val src = """
            struct Point { x: i32 y: i32 }
            act f(mut a: Point, b: Point) {}
            act main -> i32 {
                mut p = Point { x: 1, y: 2 }
                f(p, p)
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("mut 不能和 val/var 别名") })
    }

    @Test
    fun arrayCowOnWrite() {
        val src = """
            act main() -> i32 {
                var a = array(2)
                a[0] = 1
                a[1] = 2
                var b = a
                b[0] = 9
                print(a[0])
                print(b[0])
                print(len(a))
                return 0
            }
        """.trimIndent()
        assertEquals("1\n9\n2\n", runProgram(src))
    }

    @Test
    fun valAliasFlatCopies() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                var a = Point { x: 1, y: 2 }
                val b = a
                a.x = 3
                print(b.x)
                print(a.x)
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("rt_cow" !in c.substringAfter("int32_t fn_main"))
        assertTrue("v_a.x = 3;" in c)
        assertEquals("1\n3\n", runProgram(src))
    }

}
