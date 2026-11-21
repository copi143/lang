package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/** examples/ 下全部示例的端到端运行结果。 */
class ExampleTest : LumosTest() {
    @Test
    fun contractsExample() {
        val out = runProgram(java.io.File("examples/contracts.lm").readText())
        assertEquals("vec\nvec\nvec\n4\n0\n", out)
    }

    @Test
    fun genericsExample() {
        val out = runProgram(java.io.File("examples/generics.lm").readText())
        assertEquals("5\n2\nhey\n7\n42\n9\n", out)
    }

    @Test
    fun compiletimeExample() {
        val out = runProgram(java.io.File("examples/compiletime.lm").readText())
        assertEquals("100\nhello, world\n45\nHEY!\n3\n7\n", out)
    }

    @Test
    fun bigintExample() {
        val out = runProgram(java.io.File("examples/bigint.lm").readText())
        assertEquals(
            "1267650600228229401496703205376\n2535301200456458802993406410752\n" +
                "9999999999\n1\n170141183460469231731687303715884105727\n",
            out,
        )
    }

    @Test
    fun patternsExample() {
        val out = runProgram(java.io.File("examples/patterns.lm").readText())
        assertEquals("0\n10\n20\n30\nyes\nno\n7\n8\n9\npos-even\npos-odd\nnon-pos\nhead\nlong-head\nempty\nmid\n5\n", out)
    }

    @Test
    fun errorsExample() {
        val out = runProgram(java.io.File("examples/errors.lm").readText())
        assertEquals("0.5\n-1\n100\n42\n-1\n", out)
    }

    @Test
    fun ffiExample() {
        val out = runProgram(java.io.File("examples/ffi.lm").readText())
        assertEquals("7\n2.5\n", out)
    }

    @Test
    fun builtinRootExample() {
        val out = runProgram(java.io.File("examples/builtinroot.lm").readText())
        assertEquals("77\n3\n9\n5\n1000000000000000000000\n", out)
    }

    @Test
    fun fibForVariantMatchDefConst() {
        val out = runProgram(java.io.File("examples/rich.lm").readText())
        assertEquals("45\n55\n7\n0\n1\n", out)
    }

    @Test
    fun sortExample() {
        val out = runProgram(java.io.File("examples/sort.lm").readText())
        assertEquals("1\n1\n3\n4\n5\n", out)
    }

    @Test
    fun statsExample() {
        val out = runProgram(java.io.File("examples/stats.lm").readText())
        assertEquals("2.5\n1\na\nc\n", out)
    }

    @Test
    fun caesarExample() {
        val out = runProgram(java.io.File("examples/caesar.lm").readText())
        assertEquals("uryyb\nB\n", out)
    }

    @Test
    fun stackExample() {
        val out = runProgram(java.io.File("examples/stack.lm"))
        assertEquals("3\n2\n1\n1\n", out)
    }

    @Test
    fun sieveExample() {
        val out = runProgram(java.io.File("examples/sieve.lm").readText())
        assertEquals("2\n3\n5\n7\n11\n13\n17\n19\n", out)
    }

    @Test
    fun searchExample() {
        val out = runProgram(java.io.File("examples/search.lm").readText())
        assertEquals("3\n0\n4\n-1\n", out)
    }

    @Test
    fun palExample() {
        val out = runProgram(java.io.File("examples/pal.lm").readText())
        assertEquals("1\n0\n1\n1\n0\n", out)
    }

    @Test
    fun infixExample() {
        val out = runProgram(java.io.File("examples/infix.lm").readText())
        assertEquals("11\n14\n7\n5\n3\n2\n-1\n-1\n7\n", out)
    }

    @Test
    fun vmExample() {
        val out = runProgram(java.io.File("examples/vm.lm"))
        assertEquals("14\n7\n-1\n-1\n", out)
    }

    @Test
    fun rpnExample() {
        val out = runProgram(java.io.File("examples/rpn.lm"))
        assertEquals("14\n18\n5\n6\n-1\n-1\n-1\n7\n", out)
    }

    @Test
    fun charsExample() {
        val out = runProgram(java.io.File("examples/chars.lm").readText())
        assertEquals("A\nz\n65\n122\n1\n1\n中\n0\n中\n1\n3\n20013\n", out)
    }

    @Test
    fun listI32InUserCode() {
        val out = runProgram(java.io.File("examples/list.lm").readText())
        assertEquals("3\n10\n20\n30\n3\n4\n40\n", out)
    }

    @Test
    fun forInArrayAndString() {
        val out = runProgram(java.io.File("examples/walk.lm").readText())
        assertEquals("10\n20\n30\n60\na\nb\n", out)
    }

    @Test
    fun enumTableExample() {
        val out = runProgram(java.io.File("examples/status.lm").readText())
        assertEquals("OK\n200\n404\nNot Found\nError\n1\n", out)
    }

}
