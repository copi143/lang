package lang

import lang.diag.CompileError
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** examples/ 下全部示例的端到端运行结果。 */
class ExampleTest : LangTest() {
    @Test
    fun fibForVariantMatchDefConst() {
        val out = runProgram(java.io.File("examples/rich.lang").readText())
        assertEquals("45\n55\n7\n0\n1\n", out)
    }

    @Test
    fun sortExample() {
        val out = runProgram(java.io.File("examples/sort.lang").readText())
        assertEquals("1\n1\n3\n4\n5\n", out)
    }

    @Test
    fun statsExample() {
        val out = runProgram(java.io.File("examples/stats.lang").readText())
        assertEquals("2.5\n1\na\nc\n", out)
    }

    @Test
    fun caesarExample() {
        val out = runProgram(java.io.File("examples/caesar.lang").readText())
        assertEquals("uryyb\nB\n", out)
    }

    @Test
    fun stackExample() {
        val out = runProgram(java.io.File("examples/stack.lang"))
        assertEquals("3\n2\n1\n1\n", out)
    }

    @Test
    fun sieveExample() {
        val out = runProgram(java.io.File("examples/sieve.lang").readText())
        assertEquals("2\n3\n5\n7\n11\n13\n17\n19\n", out)
    }

    @Test
    fun searchExample() {
        val out = runProgram(java.io.File("examples/search.lang").readText())
        assertEquals("3\n0\n4\n-1\n", out)
    }

    @Test
    fun palExample() {
        val out = runProgram(java.io.File("examples/pal.lang").readText())
        assertEquals("1\n0\n1\n1\n0\n", out)
    }

    @Test
    fun infixExample() {
        val out = runProgram(java.io.File("examples/infix.lang").readText())
        assertEquals("11\n14\n7\n5\n3\n2\n-1\n-1\n7\n", out)
    }

    @Test
    fun vmExample() {
        val out = runProgram(java.io.File("examples/vm.lang"))
        assertEquals("14\n7\n-1\n-1\n", out)
    }

    @Test
    fun rpnExample() {
        val out = runProgram(java.io.File("examples/rpn.lang"))
        assertEquals("14\n18\n5\n6\n-1\n-1\n-1\n7\n", out)
    }

    @Test
    fun charsExample() {
        val out = runProgram(java.io.File("examples/chars.lang").readText())
        assertEquals("A\nz\n65\n122\n1\n1\n中\n0\n中\n1\n3\n20013\n", out)
    }

    @Test
    fun listI32InUserCode() {
        val out = runProgram(java.io.File("examples/list.lang").readText())
        assertEquals("3\n10\n20\n30\n3\n4\n40\n", out)
    }

    @Test
    fun forInArrayAndString() {
        val out = runProgram(java.io.File("examples/walk.lang").readText())
        assertEquals("10\n20\n30\n60\na\nb\n", out)
    }

    @Test
    fun enumTableExample() {
        val out = runProgram(java.io.File("examples/status.lang").readText())
        assertEquals("OK\n200\n404\nNot Found\nError\n1\n", out)
    }

}
