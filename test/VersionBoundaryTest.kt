package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * F3 版本化家族的边界组合（P1 覆盖）：各机制单独有测试，这里锁定
 * **组合形态**——多聚合 × 堆实参混合、flat × 递归混合 ABI、trusted
 * 多数组参数独立判定、array(0)/(1) 可证边界、栈 lambda 捕获栈化对象的
 * 排除、泛型实例的版本排除。行为断言 + IR 结构断言双轨。
 */
class VersionBoundaryTest : LumosTest() {

    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    /** 抽 IR 里某个函数 define 的函数体(define 行到下一个 define 前)。
     *  名字 quoting 不一致(无 $ 名常无引号,含 $ 名带引号),两种都认。 */
    private fun fnBody(text: String, name: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst {
            it.startsWith("define") && (it.contains("@\"$name\"(") || it.contains("@$name("))
        }
        check(start >= 0) { "IR 不含 $name 的 define" }
        val end = ((start + 1) until lines.size).firstOrNull { lines[it].startsWith("define") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    // ----- flat:多聚合 × 堆实参混合 -----

    /**
     * dot 双 Point 参数:第一位是栈化名(benefit-driven flat 的触发器),
     * 第二位是函数返回的**堆实参**(mk() 逃逸出来的对象)。flat 版全拆后,
     * 堆实参由调用侧读字段传值;栈化名 escapeBox 移除(零装箱)。
     */
    @Test
    fun flatMultiAggregateWithHeapArg() {
        val src = """
            struct Point { x: i32, y: i32 }
            fun dot(a: Point, b: Point) -> i32 { return a.x * b.x + a.y * b.y }
            fun mk() -> Point { return Point#{ x: 5, y: 6 } }
            act main -> i32 {
                val s = Point#{ x: 1, y: 2 }
                print(dot(s, mk()))
                return 0
            }
        """.trimIndent()
        val text = ir(src)
        assertTrue("fn_dot\$flat" in text, "应生成 flat 版(一位实参是栈化名):$text")
        val main = text.substringAfter("fn_main").substringBefore("\ndefine ")
        assertTrue("fn_dot\$flat" in main, "调用点应分派 flat 版:$main")
        run(src) expect "17\n"
    }

    // ----- flat × 递归:flat 分派点 + 递归体走原版的混合 ABI -----

    /**
     * combine 递归:main 的调用点实参是栈化名 → 分派 combine$flat;
     * 递归调用点的实参 a 是**参数**(非栈化 bind) → 走原版。flat 体内
     * 组装栈槽后以 Obj 指针调原版——混合 ABI 必须行为正确。
     */
    @Test
    fun flatDispatchWithRecursiveBody() {
        // 混合 ABI:main 的调用点实参是栈化名 → 分派 rec$flat;递归调用的
        // 实参是 fresh(n) 的**堆**结果(逃逸对象,非栈化名)→ 走原版,
        // flat 体内组装栈槽后以 Obj 指针调原版。(注:直接把参数 a 转手
        // 给递归会命中 FORWARDED 画像,benefit-driven flat 整体不候选——
        // 保守且安全,那是另一种形态。)
        val src = """
            struct Acc { total: i32 }
            fun fresh(n: i32) -> Acc { return Acc#{ total: n } }
            fun rec(a: Acc, n: i32) -> i32 {
                if n <= 0 { return a.total }
                return a.total + rec(fresh(n), n - 1)
            }
            act main -> i32 {
                val acc = Acc#{ total: 1 }
                print(rec(acc, 3))
                return 0
            }
        """.trimIndent()
        val text = ir(src)
        assertTrue("fn_rec\$flat" in text, "应有 flat 版:$text")
        val flat = fnBody(text, "fn_rec\$flat")
        assertTrue(Regex("""call i32 @"?fn_rec"?\(""").containsMatchIn(flat),
            "flat 体内的递归调用应走原版(堆实参非栈化名):$flat")
        run(src) expect "7\n"
    }

    // ----- trusted:多数组参数独立判定 -----

    /**
     * pick(a, b, n):a 位下标全是固定下标(array(2) 事实可证),b 位下标
     * 是 bound=n 的循环(不可证)。按参数位独立判定:a 位生成 trusted,
     * b 位保留运行期检查——版本体混合"免检 + 带检"。
     */
    @Test
    fun trustedMultiArrayParamsIndependent() {
        // 注:循环上界必须是**变量**(非字面量)——字面量实参会先被常量版本
        // 认领(一函数一套版本机制,const 与 trusted 互斥),那就只剩常量版本。
        val src = """
            fun pick(a: [i32], b: [i32], n: i32) -> i32 {
                var s = a[0] + a[1]
                var i = 0
                while i < n { s = s + b[i] ; i = i + 1 }
                return s
            }
            act main -> i32 {
                var a = array(2)
                a[0] = 1 ; a[1] = 2
                var b = array(4)
                b[0] = 10 ; b[1] = 20 ; b[2] = 30 ; b[3] = 40
                var m = 4
                print(pick(a, b, m))
                return 0
            }
        """.trimIndent()
        val text = ir(src)
        assertTrue("fn_pick\$trusted" in text, "a 位可证应生成 trusted:$text")
        val trusted = fnBody(text, "fn_pick\$trusted0")
        val orig = fnBody(text, "fn_pick")
        val trustedSlots = Regex("@rt_array_slot").findAll(trusted).count()
        val origSlots = Regex("@rt_array_slot").findAll(orig).count()
        assertTrue(
            trustedSlots == 1 && origSlots == 3,
            "trusted 版应只留 b 位 1 个检查(原版 3 个):trusted=$trustedSlots orig=$origSlots",
        )
        run(src) expect "103\n"
    }

    // ----- trusted:array(1) 可证边界与 array(0) 不可证边界 -----

    @Test
    fun trustedAtLengthOneIsProvable() {
        // k=1:xs[0] < 1 可证 → trusted 生成,免检。
        val src = """
            fun head(xs: [i32]) -> i32 { return xs[0] }
            act main -> i32 {
                var xs = array(1)
                xs[0] = 7
                print(head(xs))
                return 0
            }
        """.trimIndent()
        val text = ir(src)
        assertTrue("fn_head\$trusted" in text, "array(1) + xs[0] 应可证:$text")
        run(src) expect "7\n"
    }

    @Test
    fun trustedAtLengthZeroIsNotProvable() {
        // k=0:xs[0] < 0 不可证 → 不生成 trusted,运行期检查拦下(trap)。
        val src = """
            fun head(xs: [i32]) -> i32 { return xs[0] }
            act main -> i32 {
                var xs = array(0)
                print(head(xs))
                return 0
            }
        """.trimIndent()
        val text = ir(src)
        assertTrue("fn_head\$trusted" !in text, "array(0) 不可证,不得生成 trusted:$text")
        this runProc src trap "index out of bounds"
    }

    // ----- 栈 lambda 捕获栈化对象:排除生效 -----

    /**
     * lambda 捕获栈化 Point( Struct = obj-ish):isCandidate 排除对象
     * 捕获(rc/drop 语义复杂)→ 走堆闭包。env 持栈槽指针但闭包同帧调用
     * 同帧消亡,行为正确;断言堆闭包存在(未栈化)。
     */
    @Test
    fun stackLambdaCapturingStackedObjectStaysHeap() {
        val src = """
            struct Point { x: i32, y: i32 }
            fun usePoint() -> i32 {
                val p = Point#{ x: 3, y: 4 }
                val f = lambda { -> p.x + p.y }
                return f()
            }
            act main -> i32 {
                print(usePoint())
                return 0
            }
        """.trimIndent()
        val text = ir(src)
        val body = text.substringAfter("fn_usePoint").substringBefore("\ndefine ")
        assertTrue("rt_new_closure" in body, "对象捕获的 lambda 不应栈化(堆闭包):$body")
        run(src) expect "7\n"
    }

    // ----- 泛型实例 + F3 排除 -----

    /**
     * 泛型单态化实例名含 '$' → flat/const/trusted 三家族统一排除
     * (编译器中转名不版本化)。pick[i32](10, 20) 的 10 是字面量,若
     * 不排除会出 const 版本;实例走原版,行为不变。
     */
    @Test
    fun genericInstanceExcludedFromVersions() {
        val src = """
            fun pick[T](a: T, b: T) -> T { return a }
            act main -> i32 {
                print(pick(10'i32, 20'i32))
                return 0
            }
        """.trimIndent()
        val text = ir(src)
        assertTrue("\$const" !in text, "泛型实例(名含 \$)不应产常量版本:$text")
        assertTrue("\$flat" !in text, "泛型实例不应产 flat 版本:$text")
        assertTrue("\$trusted" !in text, "泛型实例不应产 trusted 版本:$text")
        run(src) expect "10\n"
    }

    // ----- 差分:边界组合的开关两态行为一致 -----

    @Test
    fun boundaryCombosOnOffSameBehavior() {
        val cases = listOf(
            "flat-heap-arg" to """
                struct Point { x: i32, y: i32 }
                fun dot(a: Point, b: Point) -> i32 { return a.x * b.x + a.y * b.y }
                fun mk() -> Point { return Point#{ x: 5, y: 6 } }
                act main -> i32 {
                    val s = Point#{ x: 1, y: 2 }
                    print(dot(s, mk()))
                    print(dot(mk(), s))
                    return 0
                }
            """,
            "flat-recursive" to """
                struct Acc { total: i32 }
                fun combine(a: Acc, n: i32) -> i32 {
                    if n <= 0 { return a.total }
                    return a.total + combine(a, n - 1)
                }
                act main -> i32 {
                    val acc = Acc#{ total: 10 }
                    print(combine(acc, 3))
                    return 0
                }
            """,
            "trusted-multi-array" to """
                fun pick(a: [i32], b: [i32], n: i32) -> i32 {
                    var s = a[0] + a[1]
                    var i = 0
                    while i < n { s = s + b[i] ; i = i + 1 }
                    return s
                }
                act main -> i32 {
                    var a = array(2)
                    a[0] = 1 ; a[1] = 2
                    var b = array(4)
                    b[0] = 10 ; b[1] = 20 ; b[2] = 30 ; b[3] = 40
                    var m = 4
                    print(pick(a, b, m))
                    return 0
                }
            """,
        )
        for ((label, src) in cases) {
            val text = src.trimIndent()
            val on = runProgram(text)
            System.setProperty("lang.opt.constver", "false")
            val off = try {
                runProgram(text)
            } finally {
                System.clearProperty("lang.opt.constver")
            }
            assertEquals(on, off, "$label: 版本化开关两态行为必须一致")
        }
    }
}
