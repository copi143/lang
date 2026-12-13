package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `&f` 函数取地址与链接期常量（docs/system-programming.md §7.4）：
 * - 类型对偶:`Addr[fun(...)]` 函数地址(无担保)/ `&fun(...)` 函数指针(bitcast 通道);
 * - `&f` 限 ffi 函数,免能力授予,def 域不可求值;
 * - 顶层 val 分级:初值含 `&f` ⇒ 链接期常量(实体化全局、引用点 load、def 不可用),
 *   可编译期求值 ⇒ 编译期常量(现状不变);
 * - 中断表形态:`@section` ffi val 定长地址数组,下标直达 GEP(裸布局无对象头)。
 */
class FnAddrTest : LumosTest() {
    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    private fun rejects(src: String, expect: String) {
        val e = kotlin.test.assertFailsWith<CompileError> { ir(src) }
        assertTrue(
            e.diagnostics.any { expect in it.message },
            "诊断应含「$expect」,实际:${e.diagnostics.map { it.message }}",
        )
    }

    private fun jit(src: String): String = LlvmTestSupport.jitRun(src.trimIndent(), "test.lm")

    // ---- 中断表(链接期 ffi val 地址数组) ----

    @Test
    fun vectorTablePlacedExportedRetained() {
        val ir = ir(
            """
            @normal ffi act reset_handler() { return }
            @normal ffi act timer_handler() { return }
            @section(".vectors", sealed = true) ffi val Vectors: [Addr[act()], 2] = #[&reset_handler, &timer_handler]
            act main -> i32 { return 0 }
            """
        )
        assertTrue(
            "@Vectors = constant [2 x ptr] [ptr @reset_handler, ptr @timer_handler], section \".vectors\"" in ir,
            "向量表应整体落段:\n$ir",
        )
        // 带体 ffi 与导出表分别保留。
        val used = ir.lineSequence().filter { it.contains("@llvm.used") }.toList()
        assertTrue(used.any { "@reset_handler" in it && "@timer_handler" in it }, "处理函数保留:$used")
        assertTrue(used.any { "@Vectors" in it }, "表保留:$used")
    }

    @Test
    fun symbolRenamedHandlerAddressed() {
        val ir = ir(
            """
            @normal @symbol("irq5_stub") ffi act handler() { return }
            ffi val Entry: Addr[act()] = &handler
            act main -> i32 { return 0 }
            """
        )
        assertTrue("@Entry = constant ptr @irq5_stub" in ir, "地址应用覆盖名:\n$ir")
    }

    @Test
    fun indexIntoTableIsDirectGep() {
        val ir = ir(
            """
            @normal ffi act h0() { return }
            @normal ffi act h1() { return }
            ffi val T: [Addr[act()], 2] = #[&h0, &h1]
            @rawmem act main -> i32 {
                print(T[1] bitcast u64 != 0)
                return 0
            }
            """
        )
        assertTrue(
            Regex("""load ptr, ptr getelementptr \(\[2 x ptr\], ptr @T, i32 0, i32 1\)""").containsMatchIn(ir),
            "下标应直达 GEP(裸布局):\n$ir",
        )
    }

    // ---- 链接期常量(分级) ----

    @Test
    fun linkedScalarLoadsAtUseSite() {
        val ir = ir(
            """
            @normal ffi act handler() { return }
            val H: Addr[act()] = &handler
            @rawmem act main -> i32 {
                print(H bitcast u64 != 0)
                return 0
            }
            """
        )
        assertTrue("@const.H = internal constant ptr @handler" in ir, "internal 常量全局:\n$ir")
        assertTrue("load ptr, ptr @const.H" in ir, "引用点应 load:\n$ir")
    }

    @Test
    fun linkedScalarRunsEndToEnd() {
        val out = jit(
            """
            @normal ffi act handler() { return }
            val H: Addr[act()] = &handler
            @rawmem act main -> i32 {
                print(H bitcast u64 != 0)
                return 0
            }
            """
        )
        assertEquals("1\n", out)
    }

    @Test
    fun tableIndexRunsEndToEnd() {
        val out = jit(
            """
            @normal ffi act h0() { return }
            @normal ffi act h1() { return }
            ffi val T: [Addr[act()], 2] = #[&h0, &h1]
            @rawmem act main -> i32 {
                print(T[0] bitcast u64 != 0)
                print(T[1] bitcast u64 != 0)
                print(T[0] bitcast u64 != T[1] bitcast u64)
                return 0
            }
            """
        )
        assertEquals("1\n1\n1\n", out)
    }

    @Test
    fun linkedPropagatesThroughConstRef() {
        // 引用链接期常量的 val 也是链接期常量(传播)。
        val out = jit(
            """
            @normal ffi act handler() { return }
            val A: Addr[act()] = &handler
            val B = A
            @rawmem act main -> i32 {
                print(B bitcast u64 != 0)
                return 0
            }
            """
        )
        assertEquals("1\n", out)
    }

    @Test
    fun funBodyAddressValueWorks() {
        // fun 体内 &f 是运行期值(链接期定死):可 bitcast、可比较。
        val out = jit(
            """
            @normal ffi act h0() { return }
            @normal ffi act h1() { return }
            @rawmem act main -> i32 {
                print((&h0) bitcast u64 != (&h1) bitcast u64)
                return 0
            }
            """
        )
        assertEquals("1\n", out)
    }

    // ---- 诊断 ----

    @Test
    fun defCannotUseLinkedConst() {
        rejects(
            """
            @normal ffi act handler() { return }
            val H: Addr[act()] = &handler
            def f() -> u64 { return H bitcast u64 }
            act main -> i32 { return 0 }
            """,
            "def 域不能引用",
        )
    }

    @Test
    fun defCannotTakeAddress() {
        rejects(
            """
            @normal ffi act handler() { return }
            def f() -> i32 {
                val a = &handler
                return 0
            }
            act main -> i32 { return 0 }
            """,
            "def 域不可求值",
        )
    }

    @Test
    fun plainFunAddressRejected() {
        rejects(
            """
            fun handler() { return }
            act main -> i32 {
                val a = &handler
                return 0
            }
            """,
            "只有 ffi 函数可取地址",
        )
    }

    @Test
    fun nonFunctionAddressRejected() {
        rejects(
            """
            val X: i32 = 1
            act main -> i32 {
                val a = &X
                return 0
            }
            """,
            "不是函数",
        )
    }

    @Test
    fun wholeTableReferenceRejected() {
        rejects(
            """
            @normal ffi act h0() { return }
            ffi val T: [Addr[act()], 1] = #[&h0]
            act main -> i32 {
                val t = T
                return 0
            }
            """,
            "只能按下标引用",
        )
    }

    @Test
    fun runtimeInitShapeRejected() {
        rejects(
            """
            @normal ffi act handler() { return }
            fun ident(a: Addr[act()]) -> Addr[act()] { return a }
            val H: Addr[act()] = ident(&handler)
            act main -> i32 { return 0 }
            """,
            "初值只支持 &函数地址、字面量与数组组合",
        )
    }
}
