package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * @mem(region)（L3 内存契约）：函数域替代栈——进入时 bump region、
 * 退出整体释放（释放位置词法确定）。体内一切 rt_alloc 族的堆分配自动
 * 进 region（rt 层 current region 分派，含 rt 内部构造 str_cat/push 等）；
 * region 对象的 rc 是哨兵（release no-op），逃逸即悬垂——NoHeap 编译期
 * 验证拦截（v1 无物化，逃逸直接点名）。
 */
class MemRegionTest : LumosTest() {

    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    private fun rejects(src: String, expect: String) {
        val e = assertFailsWith<CompileError> { ir(src) }
        assertTrue(
            e.diagnostics.any { expect in it.message },
            "诊断应含「$expect」,实际:${e.diagnostics.map { it.message }}"
        )
    }

    @Test
    fun regionFunctionAllocatesIntoRegion() {
        // 典型闭环:region 内构造数组 → 下标读写 → 求和 → 返回标量。
        val ir = ir(
            """
            @mem(region)
            fun sumBig(n: i32) -> i32 {
                var xs = array(n)
                var i = 0
                while i < n { xs[i] = i * 2 ; i = i + 1 }
                var s = 0
                i = 0
                while i < n { s = s + xs[i] ; i = i + 1 }
                return s
            }
            act main -> i32 {
                print(sumBig(1000))
                return 0
            }
            """
        )
        // prologue 装配 region(new + push);数组分配照常发 rt_new_array
        // (rt_alloc 见 current region 走 bump——rt 层分派,编译器零路由)。
        val body = ir.substringAfter("define i32 @\"fn_sumBig\"").substringBefore("\n}")
        assertTrue("rt_region_new" in body, "region 函数的 prologue 应装配 bump 区:$body")
        assertTrue("rt_region_push" in body, "region 函数的 prologue 应 push 为 current:$body")
    }

    @Test
    fun regionFunctionBehaves() {
        run(
            """
            @mem(region)
            fun sumBig(n: i32) -> i32 {
                var xs = array(n)
                var i = 0
                while i < n { xs[i] = i * 2 ; i = i + 1 }
                var s = 0
                i = 0
                while i < n { s = s + xs[i] ; i = i + 1 }
                return s
            }
            @mem(region)
            fun concatTag(name: string, n: i32) -> i32 {
                var s = ""
                var i = 0
                while i < n { s = s + name ; i = i + 1 }
                return len(s)
            }
            act main -> i32 {
                print(sumBig(1000))
                print(concatTag("ab", 5))
                return 0
            }
            """
        ) expect "999000\n10\n"
    }

    @Test
    fun regionRecursiveEachLayerOwnsRegion() {
        // 递归每层一个 region(prologue 各自 new/push,退出 pop/free 配对)。
        run(
            """
            @mem(region)
            fun build(n: i32) -> i32 {
                var xs = array(n)
                xs[0] = n
                if n <= 1 { return xs[0] }
                return xs[0] + build(n - 1)
            }
            act main -> i32 {
                print(build(10))
                return 0
            }
            """
        ) expect "55\n"
    }

    @Test
    fun regionConstructionMustNotEscape() {
        // region 对象返回 = 悬垂(对象生存期 = 函数域)——返回限标量。
        rejects(
            """
            @mem(region)
            fun make(n: i32) -> []i32 {
                return array(n)
            }
            act main -> i32 {
                print(len(make(4)))
                return 0
            }
            """,
            "返回类型必须标量",
        )
    }

    @Test
    fun regionConstructionPassedToFunIsRejected() {
        // 构造值传给语言函数 = 可能被存储(v1 无法证明被调只读)——保守点名。
        rejects(
            """
            fun take(a: []i32) -> i32 { return a[0] }
            @mem(region)
            fun f(n: i32) -> i32 {
                var xs = array(n)
                xs[0] = n
                return take(xs)
            }
            act main -> i32 {
                print(f(8))
                return 0
            }
            """,
            "逃逸出函数域",
        )
    }

    @Test
    fun regionArrayZeroInitialized() {
        // region 分配必须与堆路径的 calloc 同语义(零初始化):部分写/读
        // 未写槽——脏内存曾因用例全写满被掩盖(benchmark 驱动的发现)。
        run(
            """
            @mem(region)
            fun peek(n: i32) -> i32 {
                var a: []i32 = array(4)
                a[0] = 7
                return a[1] + a[2] + a[3]
            }
            act main -> i32 {
                print(peek(4))
                return 0
            }
            """
        ) expect "0\n"
    }

    @Test
    fun regionOnOffSameBehavior() {
        // 差分:@mem(region) 标注 vs 同逻辑无标注——可观察行为一致。
        val src = { anno: String ->
            """
            $anno
            fun sumBig(n: i32) -> i32 {
                var xs = array(n)
                var i = 0
                while i < n { xs[i] = i * 2 ; i = i + 1 }
                var s = 0
                i = 0
                while i < n { s = s + xs[i] ; i = i + 1 }
                return s
            }
            act main -> i32 {
                print(sumBig(1000))
                return 0
            }
            """.trimIndent()
        }
        assertEquals(
            runProgram(src("@mem(region)")),
            runProgram(src("")),
            "region 标注与无标注的可观察行为必须一致",
        )
    }
}
