package lumos

import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIndexExpr
import lumos.ast.core.CoreIndexLValue
import lumos.core.passes.CoreWalk
import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CheckedBoundsTest : LumosTest() {
    private val safeSource = """
        @checked
        fun safeFixed(a: [i32, 3]) -> i32 { return a[0] }
        @checked
        fun safeDynamic() -> i32 {
            val a = array(3)
            return a[0]
        }
        @checked
        fun safeWrite(a: [i32, 3]) -> i32 {
            var b = a
            b[0] = 7
            return b[0]
        }
        @checked
        fun sum(a: [i32, 3]) -> i32 {
            var total = 0
            for x in a {
                total = total + x
            }
            return total
        }
        act main -> i32 {
            print(safeFixed(#[1, 2, 3]))
            print(safeDynamic())
            print(safeWrite(#[1, 2, 3]))
            print(sum(#[1, 2, 3]))
            return 0
        }
    """.trimIndent()

    @Test
    fun fixedAndDynamicLengthsProveBoundsOnBothBackends() {
        assertEquals("1\n0\n7\n6\n", runProgram(safeSource))
        assertEquals("1\n0\n7\n6\n", JvmTestSupport.run(safeSource))
        val core = Compiler().lowerToCore(safeSource)
        for (name in listOf("safeFixed", "safeDynamic", "safeWrite", "sum")) {
            val flags = indexFlags(core.functions.single { it.name == name })
            assertTrue(flags.isNotEmpty(), "$name should contain indexed operations")
            assertTrue(flags.all { it }, "$name bounds not proven: $flags")
        }
    }

    @Test
    fun unknownIndexKeepsRuntimeBoundsCheck() {
        val src = """
            @checked
            fun unsafe(a: [i32, 3], i: i32) -> i32 { return a[i] }
            act main -> i32 { print(unsafe(#[1, 2, 3], 3)); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        assertFalse(indexFlags(core.functions.single { it.name == "unsafe" }).all { it })
        this runProc src trap "index out of bounds"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0)
        assertTrue("index out of bounds" in jvm.merged)
    }

    private fun indexFlags(function: CoreFunction): List<Boolean> {
        val flags = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is CoreIndexExpr) flags += expr.boundsProven
                super.walkExpr(expr)
            }

            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is CoreIndexLValue) flags += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(function.body)
        return flags
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(3)
}
