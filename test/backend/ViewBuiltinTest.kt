package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * view(xs, n):逻辑→物理的显式物化通道（array-semantics.md）。
 * - 正例:物化产 &[T, n] 视图(动态界胖视图/定长瘦指针),可指针算术;
 * - 负例:托管数组直接跨 FFI 被点名(存储中立纪律)。
 */
class ViewBuiltinTest : LumosTest() {
    private fun rejects(src: String, expect: String) {
        val e = kotlin.test.assertFailsWith<CompileError> { Compiler().emitLlvm(src.trimIndent(), "test.lm") }
        assertTrue(
            e.diagnostics.any { expect in it.message },
            "诊断应含「$expect」,实际:${e.diagnostics.map { it.message }}",
        )
    }

    @Test
    fun viewMaterializesToPhysicalView() {
        // 物化后可指针算术(视图下标)——物理层操作需要 @rawmem 域。
        val out = runProgram(
            """
            @rawmem act main -> i32 {
                var xs = array(4)
                xs[0] = 10
                xs[1] = 20
                xs[2] = 30
                xs[3] = 40
                val v = view(xs, 4)
                print(v[0])
                print(v[3])
                print(v[1] + v[2])
                return 0
            }
            """
        )
        assertEquals("10\n40\n50\n", out)
    }

    @Test
    fun viewBoundLongerThanSourceFails() {
        // 界超过源长度 → rt_view_of_arr 的运行期 trap;编译层通过(运行值由 LlvmEndToEnd 族)。
        val src = """
            @rawmem act main -> i32 {
                val xs = array(2)
                val v = view(xs, 5)
                print(v[0])
                return 0
            }
        """.trimIndent()
        Compiler().emitLlvm(src, "test.lm")
    }

    @Test
    fun viewOnlyAcceptsManagedArray() {
        rejects(
            """
            act main -> i32 {
                val v = view("hello", 3)
                return 0
            }
            """,
            "view 只接受托管数组",
        )
    }

    @Test
    fun managedArrayCannotCrossFfiDirectly() {
        rejects(
            """
            @rawmem ffi fun sum_ptr(p: &[i32, 4]) -> i32
            @rawmem fun sum(xs: [i32, 4]) -> i32 {
                return sum_ptr(xs)
            }
            act main -> i32 { return 0 }
            """,
            "不得直接跨 FFI",
        )
    }

    @Test
    fun viewRequiresRawmemDomain() {
        // 物化是物理层操作——@rawmem 能力域门禁(array-semantics.md §2)。
        rejects(
            """
            act main -> i32 {
                val xs = array(4)
                val v = view(xs, 4)
                return 0
            }
            """,
            "view 物化(进入物理连续契约) 属于 @rawmem 能力域",
        )
    }

    @Test
    fun viewSubscriptRequiresRawmemDomain() {
        // 视图下标是指针算术(物理连续契约)——@rawmem 域门禁。
        rejects(
            """
            act main -> i32 {
                val xs = array(4)
                val v = view(xs, 4)
                return v[0]
            }
            """,
            "数组视图下标(物理连续契约的指针算术) 属于 @rawmem 能力域",
        )
    }

    @Test
    fun viewCanCrossFfi() {
        // 物化后的视图可以跨 FFI——物理契约满足(编译通过即物化链路完整)。
        val src = """
            @rawmem ffi fun sum4(p: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                var xs = array(4)
                xs[0] = 1
                xs[1] = 2
                xs[2] = 3
                xs[3] = 4
                print(sum4(view(xs, 4)))
                return 0
            }
        """.trimIndent()
        Compiler().emitLlvm(src, "test.lm")
    }
}
