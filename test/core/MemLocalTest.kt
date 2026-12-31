package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * @mem("local") 的 L2 内存契约：借入产栈。
 * - 正例：契约函数全链零 rt_new_*(编译 IR 断言)——栈化构造 + flat 分派。
 * - 负例：每个违反形态的精确诊断(构造逃逸/数组字面量/闭包/未标注被调/
 *   逃逸装箱未消解/var 对象参数/无法改写的被调)。
 */
class MemLocalTest : LumosTest() {
    private fun ir(src: String): String =
        Compiler().emitLlvm(src.trimIndent(), "test.lm")

    private fun rejects(src: String, expect: String) {
        val e = assertFailsWith<CompileError> { ir(src) }
        assertTrue(
            e.diagnostics.any { expect in it.message },
            "诊断应含「$expect」,实际:${e.diagnostics.map { it.message }}"
        )
    }

    @Test
    fun localFunctionCompilesHeapFree() {
        // 全链:本地构造(栈化)+ 构造即传参(flat 分派)+ 字面量 + 返回标量。
        val ir = ir(
            """
            struct Point { x: i32, y: i32 }
            fun getx(p: Point) -> i32 { return p.x }
            @mem("local")
            fun compute(a: Point, b: Point) -> i32 {
                val s = Point#{ x: a.x + b.x, y: a.y + b.y }
                val t = getx(Point#{ x: 1, y: 2 })
                return getx(s) + s.y + t
            }
            act main -> i32 {
                print(compute(Point#{ x: 1, y: 2 }, Point#{ x: 3, y: 4 }))
                return 0
            }
            """
        )
        // 契约函数体内(含其 flat 链)不得出现任何 rt 分配族。
        val body = ir.substringAfter("define i32 @\"fn_compute\"").substringBefore("\n}")
        assertTrue(
            listOf("rt_new_record", "rt_new_mixed", "rt_new_array", "rt_new_str").none { it in body },
            "compute 的函数体不应含堆分配:$body",
        )
    }

    @Test
    fun multiAggregateCalleeRewrittenToFlat() {
        // F3-B 多聚合全拆:被调 dot(a, b) 两聚合参数都满足可拆条件——
        // 约束驱动改写进 flat 计划(全拆),local 函数内的栈化实参调用点
        // 分派 f$flat(零装箱);f$flat 签名 = 4 个 i32(两聚合字段展开)。
        val ir = ir(
            """
            struct Point { x: i32, y: i32 }
            fun dot(a: Point, b: Point) -> i32 { return a.x * b.x + a.y * b.y }
            @mem("local")
            fun norm(p: Point) -> i32 {
                val s = Point#{ x: p.x * 2, y: p.y * 2 }
                return dot(p, s)
            }
            act main -> i32 {
                print(norm(Point#{ x: 3, y: 4 }))
                return 0
            }
            """
        )
        val flatDefine = ir.lines().firstOrNull { "\$flat" in it && it.startsWith("define") }
        assertTrue(flatDefine != null, "IR 应含 f\$flat 版本:$ir")
        val params = flatDefine!!.substringAfter('(').substringBefore(')')
        assertEquals(4, occurrences(params, "i32"), "f\$flat 签名应为两聚合全拆的 4 个 i32:$flatDefine")
        // local 函数体内(含其 flat 链)零堆。
        val body = ir.substringAfter("define i32 @\"fn_norm\"").substringBefore("\n}")
        assertTrue(
            listOf("rt_new_record", "rt_new_mixed", "rt_new_array", "rt_new_str").none { it in body },
            "norm 的函数体不应含堆分配:$body",
        )
    }

    @Test
    fun localAcceptsBorrowedParams() {
        // 参数可借堆上对象(调用侧构造走 Obj 传参,函数内只读)——契约允许。
        val ir = ir(
            """
            struct Point { x: i32, y: i32 }
            @mem("local")
            fun sum(p: Point) -> i32 { return p.x + p.y }
            act main -> i32 {
                print(sum(Point#{ x: 1, y: 2 }))
                return 0
            }
            """
        )
        assertTrue("\"fn_sum\$flat\"" in ir || "fn_sum" in ir)
    }

    @Test
    fun arrayBuiltinRejected() {
        rejects(
            """
            @mem("local")
            fun f() -> i32 {
                val xs = array(2)
                return xs[0]
            }
            act main -> i32 { return 0 }
            """,
            "内建 array 产生堆分配",
        )
    }

    @Test
    fun closureRejected() {
        // 逃逸 lambda(返回位——白名单外)走堆闭包,创建上堆点名。
        // 本帧调用的 lambda 已由 F1c 栈化(零堆),L2 放行(见 StackLambdaTest)。
        rejects(
            """
            @mem("local")
            fun f(n: i32) -> fun(i32) -> i32 {
                return lambda { *x: i32 -> x + n }
            }
            act main -> i32 { return 0 }
            """,
            "闭包创建",
        )
    }

    @Test
    fun unannotatedCalleeRejected() {
        rejects(
            """
            fun allocs() -> i32 {
                val xs = array(2)
                return xs[0]
            }
            @mem("local")
            fun f() -> i32 { return allocs() }
            act main -> i32 { return 0 }
            """,
            "调用 allocs(未标注 @mem(\"local\"),无法证明无堆)",
        )
    }

    @Test
    fun storedParamCalleeNotFlatableRejected() {
        // store 的参数被存进 Box(画像 STORED)——无法改写为无堆版本。
        rejects(
            """
            struct Point { x: i32, y: i32 }
            struct Box { p: Point }
            fun store(p: Point) -> Box { return Box#{ p: p } }
            @mem("local")
            fun f() -> i32 {
                val s = Point#{ x: 1, y: 2 }
                return store(s).p.x
            }
            act main -> i32 { return 0 }
            """,
            "被调 store 无法改写为无堆分配版本",
        )
    }

    @Test
    fun unresolvedEscapeBoxRejected() {
        // 构造逃逸进另一构造的字段位(存储,非调用)——装箱分配位无法被 flat 消解。
        rejects(
            """
            struct Point { x: i32, y: i32 }
            struct Box { p: Point }
            @mem("local")
            fun f(a: Point, b: Point) -> i32 {
                val s = Point#{ x: a.x, y: b.y }
                val t = Box#{ p: s }
                return t.p.x
            }
            act main -> i32 { return 0 }
            """,
            "逃逸装箱",
        )
    }

    @Test
    fun varObjectParamRejected() {
        rejects(
            """
            struct Box { n: i32 }
            @mem("local")
            fun bump(inout b: Box) -> i32 { return b.n }
            act main -> i32 { return 0 }
            """,
            "inout/var 对象参数 b(入口克隆/COW 分配)",
        )
    }

    @Test
    fun unknownMemLevelRejected() {
        assertFailsWith<CompileError> {
            ir(
                """
                @mem("strict")
                fun f() -> i32 { return 0 }
                act main -> i32 { return 0 }
                """
            )
        }.let { e ->
            assertContains(e.diagnostics.map { it.message }.joinToString(), "未知的 @mem 级别")
        }
    }
}
