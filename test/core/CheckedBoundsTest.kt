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
    fun runBlockRebindsInvalidateGuardAndLengthFacts() {
        // run 块内对外层变量/数组的赋值必须更新外层绑定:assert 守卫与 array(k) 长度事实都不能沿用旧值。
        val src = """
            fun indexRebind() -> i32 {
                var a = array(5)
                var i = 1
                assert i >= 0 && i < len(a)
                run { -> i = 100 }
                return a[i]
            }
            fun arrayRebind() -> i32 {
                var a = array(5)
                var i = 4
                assert i >= 0 && i < len(a)
                run { -> a = array(2) }
                return a[i]
            }
            fun lengthFact() -> i32 {
                var a = array(5)
                run { -> a = array(2) }
                return a[4]
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        for (name in listOf("indexRebind", "arrayRebind", "lengthFact")) {
            assertEquals(listOf(false), indexFlags(core.functions.single { it.name == name }), name)
        }
    }

    @Test
    fun rebindAndShadowingInvalidateLenSnapshotsAndLoopProofs() {
        // len 快照与循环证明按绑定实例关联。下面三条路径上,证明曾按名字套到另一个数组或
        // 另一个变量上,边界检查被消除:必须不再命中,运行期 trap。
        for ((fn, body) in listOf(
            // 换成长度已知的数组:别的名字里 len(a) 的旧快照不得当作新数组的长度
            "knownLen" to """
                var a = array(5)
                val n = len(a)
                a = array(2)
                var i = 0
                while i < n {
                    a[i] = 7
                    i = i + 1
                }
                return len(a)
            """,
            // 同名数组遮蔽:外层的 len(a) 快照不得用于内层的短数组
            "shadowedArray" to """
                var a = array(5)
                val n = len(a)
                run {
                    var a = array(2)
                    var i = 0
                    while i < n {
                        a[i] = 7
                        i = i + 1
                    }
                }
                return n
            """,
            // 同名下标遮蔽(手写 while):循环证明不得套到内层那个值为 100 的变量上
            "shadowedIndex" to """
                var a = array(5)
                var i = 0
                while i < 5 {
                    run {
                        val i = 100
                        a[i] = 7
                    }
                    i = i + 1
                }
                return i
            """,
            // 同名下标遮蔽(for 循环下降后的同一形态)
            "shadowedIndexFor" to """
                var a = array(5)
                for i in 0..5 {
                    if i == 2 {
                        run {
                            val i = 100
                            a[i] = 7
                        }
                    }
                }
                return 0
            """,
        )) {
            val src = "fun f() -> i32 {\n$body\n}\nact main -> i32 { print(f()); return 0 }"
            assertEquals(listOf(false), indexFlags(Compiler().lowerToCore(src).functions.single { it.name == "f" }), fn)
            this runProc src trap "index out of bounds"
        }
    }

    @Test
    fun loopProofsStillHitWhenBindingsAreUnchanged() {
        // 对照:下标与数组在证明区间内还是原来的绑定,循环证明照常成立,检查消除
        val src = """
            fun uptoLen() -> i32 {
                var a = array(5)
                val n = len(a)
                var i = 0
                var s = 0
                while i < n {
                    a[i] = i
                    s = s + a[i]
                    i = i + 1
                }
                return s
            }
            fun uptoConst() -> i32 {
                var a = array(5)
                for i in 0..5 { a[i] = i }
                return a[4]
            }
            fun guarded(xs: [i32], i: i32) -> i32 {
                if i >= 0 && i < len(xs) { return xs[i] }
                return 0
            }
            fun lenSnapshotOfVal(xs: [i32]) -> i32 {
                val n = len(xs)
                var i = 0
                var s = 0
                while i < n {
                    s = s + xs[i]
                    i = i + 1
                }
                return s
            }
            act main -> i32 {
                print(uptoLen())
                print(uptoConst())
                print(guarded(#[1, 2, 3], 1))
                print(lenSnapshotOfVal(#[4, 5, 6]))
                return 0
            }
        """.trimIndent()
        val expected = "10\n4\n2\n15\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
        val core = Compiler().lowerToCore(src)
        assertEquals(listOf(true, true), indexFlags(core.functions.single { it.name == "uptoLen" }))
        assertEquals(listOf(true, true), indexFlags(core.functions.single { it.name == "uptoConst" }))
        assertEquals(listOf(true), indexFlags(core.functions.single { it.name == "guarded" }))
        assertEquals(listOf(true), indexFlags(core.functions.single { it.name == "lenSnapshotOfVal" }))
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(8)
}
