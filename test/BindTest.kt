package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 绑定与别名：val/var/mut/COW 的语义运行结果与排他规则报错。 */
class BindTest : LumosTest() {
    @Test
    fun cowSplitsOnWrite() {
        val src = javaClass.getResource("/cow.lm")?.readText() ?: java.io.File("examples/cow.lm").readText()
        val out = runProgram(src)
        assertEquals("1\n10\n", out)
    }

    @Test
    fun mutAliasesInPlace() {
        val out = runProgram(java.io.File("examples/mut.lm").readText())
        assertEquals("10\n10\n", out)
    }

    @Test
    fun compoundAssignmentFamily() {
        // 复合赋值全家:算术/位/移位 + 盒与数组的深层目标。
        runs(
            """
            act main() -> i32 {
                var n = 10
                n += 5
                n -= 3
                n *= 2
                n /= 4
                n %= 5
                print(n)
                var b = h'0F
                b &= h'03
                b |= h'40
                b ^= h'FF
                print(b)
                var s = 1
                s <<= 4
                s >>= 2
                print(s)
                val box = mut(41)
                box[] += 1
                print(box[])
                var arr = array(3)
                arr[1] += 7
                print(arr[1])
                var m = 2.5
                m *= 2.0
                print(m)
                return 0
            }
            """.trimIndent(),
            "1\n188\n4\n42\n7\n5\n",
        )
    }

    @Test
    fun compoundAssignmentGuards() {
        // 下标含调用:防双求值拒绝;fun 里的盒复合写:效果门。
        assertDiagnostic(
            """
            act idx() -> i32 { return 1 }
            act main() -> i32 {
                var arr = array(3)
                arr[idx()] += 5
                return 0
            }
            """.trimIndent(),
            "复合赋值的下标含调用",
        )
        assertDiagnostic(
            """
            fun bad() -> i32 {
                val n = mut(1)
                n[] += 1
                return n[]
            }
            act main() -> i32 { return 0 }
            """.trimIndent(),
            "fun 不能写身份对象",
        )
    }

    @Test
    fun mutBindingIsRetired() {
        // mut 绑定退役:mut 只剩 mut(T) 类型与 mut(v) 构造(要求括号)。
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main -> i32 { mut a = 1 ; return 0 }")
        }
        assertTrue(err.diagnostics.any { it.message.contains("missing '(' at 'a'") })
    }

    @Test
    fun valCannotWriteField() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                val a = Point#{ x: 1, y: 2 }
                a.x = 3
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("只读") })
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
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("只读") })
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
                var a = Point#{ x: 1, y: 2 }
                val b = a
                a.x = 3
                print(b.x)
                print(a.x)
                return 0
            }
        """.trimIndent()
        assertEquals("1\n3\n", runProgram(src))
    }

}
