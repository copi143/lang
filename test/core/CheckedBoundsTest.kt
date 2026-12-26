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
    fun lenGuardProvesBoundsInAllFunctions() {
        // 分支守卫 i >= 0 && i < len(a)(翻向、i <= len(a) - 1、assert 形态同构):所有函数里
        // 守卫块内的下标读写都证明在界,两个后端都免掉边界检查。
        val src = """
            fun guarded(a: [i32], i: i32) -> i32 {
                if i >= 0 && i < len(a) { return a[i] }
                return 0
            }
            fun flipped(a: [i32], i: i32) -> i32 {
                if len(a) > i && i >= 0 { return a[i] }
                return 0
            }
            fun halfOpen(a: [i32], i: i32) -> i32 {
                if i >= 0 && i <= len(a) - 1 { return a[i] }
                return 0
            }
            fun asserted(a: [i32], i: i32) -> i32 {
                assert i >= 0 && i < len(a)
                return a[i]
            }
            fun writes(i: i32) -> i32 {
                var a = array(3)
                if i >= 0 && i < len(a) { a[i] = 7 }
                return a[i]
            }
            act main -> i32 {
                print(guarded(#[1, 2, 3], 1))
                print(guarded(#[1, 2, 3], 5))
                print(flipped(#[1, 2, 3], 2))
                print(halfOpen(#[1, 2, 3], 0))
                print(asserted(#[1, 2, 3], 2))
                print(writes(1))
                return 0
            }
        """.trimIndent()
        val expected = "2\n0\n3\n1\n3\n7\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
        val core = Compiler().lowerToCore(src)
        for (name in listOf("guarded", "flipped", "halfOpen", "asserted")) {
            assertEquals(listOf(true), indexFlags(core.functions.single { it.name == name }), name)
        }
        // 写在守卫内证明在界;守卫块之后的读没有非负保证,保留检查
        assertEquals(listOf(true, false), indexFlags(core.functions.single { it.name == "writes" }))
    }

    @Test
    fun unsoundLenGuardsKeepRuntimeBoundsCheck() {
        // 这些形态不蕴含在界,一律保留运行时检查
        for ((src, expected) in listOf(
            // 有符号下标只有 i < len(a):非负未知
            """
            fun f(a: [i32], i: i32) -> i32 {
                if i < len(a) { return a[i] }
                return 0
            }
            """ to listOf(false),
            // i <= len(a):i == len 即越界
            """
            fun f(a: [i32], i: i32) -> i32 {
                if i >= 0 && i <= len(a) { return a[i] }
                return 0
            }
            """ to listOf(false),
            // 守卫块内重绑数组
            """
            fun f(i: i32) -> i32 {
                var a = array(3)
                if i >= 0 && i < len(a) {
                    a = array(0)
                    return a[i]
                }
                return 0
            }
            """ to listOf(false),
            // 分支里的 assert 不带出分支
            """
            fun f(a: [i32], i: i32, c: bool) -> i32 {
                if c { assert i >= 0 && i < len(a) }
                return a[i]
            }
            """ to listOf(false),
            // assert 之后重绑下标
            """
            fun f(a: [i32], i: i32) -> i32 {
                var j = i
                assert j >= 0 && j < len(a)
                j = j + 1
                return a[j]
            }
            """ to listOf(false),
            // 守卫的是另一个数组
            """
            fun f(a: [i32], b: [i32], i: i32) -> i32 {
                if i >= 0 && i < len(b) { return a[i] }
                return 0
            }
            """ to listOf(false),
        )) {
            val core = Compiler().lowerToCore(src.trimIndent())
            assertEquals(expected, indexFlags(core.functions.single { it.name == "f" }), src)
        }
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(5)
}
