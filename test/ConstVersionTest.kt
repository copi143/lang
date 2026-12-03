package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * F3-A 常量版本化：调用点常量实参（标量字面量）→ f$const&lt;k&gt; 版本——
 * 版本签名删常量参数位，常量在版本 prologue 直存参数槽（体零改写，
 * 折叠交给 SROA）。语义等价性由构造保证（beta 归约）；本测试验证
 * 行为等价（常量调用点 vs 非常量调用点同结果）、版本计划（值去重/
 * 参数位挑选/预算上限）与版本 ABI（签名删位）。
 */
class ConstVersionTest : LumosTest() {

    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    @Test
    fun constCallSitesBehave() {
        // k 位两种值 → 两个版本;同值调用点(10,2)/(7,2)共享 f$const0。
        run(
            """
            fun scale(n: i32, k: i32) -> i32 { return n * k }
            act main -> i32 {
                print(scale(10, 2))
                print(scale(10, 3))
                print(scale(7, 2))
                return 0
            }
            """
        ) expect "20\n30\n14\n"
    }

    @Test
    fun versionPicksDensestParamAndBudgetCaps() {
        // n 位只有值 1(1 种,最少)→ 版本挑 n 位;版本预算 2——但 n 位
        // 只有 1 种值,只产 1 版。全部调用点(任意 k)分派 n=1 版本。
        run(
            """
            fun add(n: i32, k: i32) -> i32 { return n + k }
            act main -> i32 {
                print(add(1, 10))
                print(add(1, 20))
                print(add(1, 30))
                print(add(1, 40))
                return 0
            }
            """
        ) expect "11\n21\n31\n41\n"
    }

    @Test
    fun budgetTruncatesExtraValuesToOriginal() {
        // 挑中的位有 3 种值 → 预算 2:前 2 个值产版本,第 3 个走原版。
        run(
            """
            fun mul(n: i32, k: i32) -> i32 { return n * k }
            act main -> i32 {
                print(mul(5, 2))
                print(mul(5, 3))
                print(mul(5, 4))
                return 0
            }
            """
        ) expect "10\n15\n20\n"
    }

    @Test
    fun versionSignatureDropsConstParam() {
        // 版本 ABI:add$const0 的签名删掉 n 位——只剩 k 一个 i32 参数;
        // 常量在版本 prologue 直存参数槽(体内引用零改写)。
        val ir = ir(
            """
            fun add(n: i32, k: i32) -> i32 { return n + k }
            act main -> i32 {
                print(add(1, 10))
                print(add(2, 20))
                return 0
            }
            """
        )
        val defineLine = ir.lines().firstOrNull { "\$const0" in it && it.startsWith("define") }
        assertTrue(defineLine != null, "IR 应含 f\$const0 版本的 define:$ir")
        val params = defineLine!!.substringAfter('(').substringBefore(')')
        assertTrue(
            occurrences(params, "i32") == 1,
            "版本签名应只含 1 个参数(常量位已删):$defineLine",
        )
    }

    @Test
    fun flatPlanExcludesConstVersions() {
        // flat 互斥:struct 参数的函数进 flat 计划(栈化实参触发)后,
        // 不再产常量版本——标量位常量实参走原版/flat,语义不变。
        run(
            """
            struct Pair { a: i32, b: i32 }
            fun mix(p: Pair, k: i32) -> i32 { return p.a * k + p.b }
            act main -> i32 {
                val p = Pair#{ a: 3, b: 4 }
                print(mix(p, 2))
                print(mix(Pair#{ a: 1, b: 1 }, 5))
                return 0
            }
            """
        ) expect "10\n6\n"
    }

    @Test
    fun nonLiteralArgsStayOriginal() {
        // 实参是表达式(非字面量)的调用点不进常量分派——走原版。
        run(
            """
            fun add(n: i32, k: i32) -> i32 { return n + k }
            act main -> i32 {
                var base = 1
                for i in 0..3 { base = add(base, 1) }
                print(add(base, base))
                return 0
            }
            """
        ) expect "8\n"
    }

    @Test
    fun constVersionInRecursionAndNestedCalls() {
        // 常量版本在递归与嵌套调用下行为等价(fact(5, 1) 阶乘)。
        run(
            """
            fun fact(n: i32, acc: i32) -> i32 {
                if n <= 1 { return acc }
                return fact(n - 1, acc * n)
            }
            act main -> i32 {
                print(fact(5, 1))
                print(fact(6, 1))
                return 0
            }
            """
        ) expect "120\n720\n"
    }

    // ----- 差分测试:开关两态(lang.opt.constver)行为必须一致 -----

    private val diffCases = listOf(
        // 常量调用点多版本 + 同值共享。
        "multi-value" to """
            fun scale(n: i32, k: i32) -> i32 { return n * k }
            act main -> i32 {
                print(scale(10, 2))
                print(scale(10, 3))
                print(scale(7, 2))
                return 0
            }
        """,
        // 混合调用点:常量走版本,表达式实参走原版。
        "mixed-call-sites" to """
            fun add(n: i32, k: i32) -> i32 { return n + k }
            act main -> i32 {
                var base = 1
                for i in 0..3 { base = add(base, 1) }
                print(add(base, base))
                print(add(base, 10))
                return 0
            }
        """,
        // 递归 + NL(lambda 非局部退出,常量版本体的 NL 通道)。
        "nl-and-recursion" to """
            fun fact(n: i32, acc: i32) -> i32 {
                if n <= 1 { return acc }
                return fact(n - 1, acc * n)
            }
            act each(xs: []i32, f: fun(i32) -> unit) {
                var i = 0
                while i < len(xs) { f(xs[i]) ; i = i + 1 }
            }
            act lookup(xs: []i32, want: i32) -> string {
                val msg = "hit"
                each(xs, { n: i32 ->
                    if n == want { return msg }
                })
                return "miss"
            }
            fun mk() -> []i32 {
                var a = array(2)
                a[0] = 3
                a[1] = 7
                return a
            }
            act main -> i32 {
                print(fact(5, 1))
                print(lookup(mk(), 7))
                print(lookup(mk(), 9))
                return 0
            }
        """,
    )

    @Test
    fun constVersionOnOffProduceSameBehavior() {
        for ((label, src) in diffCases) {
            val on = runProgram(src.trimIndent())
            // 开态必须真的产出版本函数(否则 on/off 一致是假阴性)。
            val onIr = Compiler().emitLlvm(src.trimIndent(), "on.lm")
            assertTrue(
                "\$const" in onIr,
                "$label: 开态 IR 应含常量版本函数(差分才有意义)",
            )
            System.setProperty("lang.opt.constver", "false")
            val (off, offIr) = try {
                runProgram(src.trimIndent()) to Compiler().emitLlvm(src.trimIndent(), "off.lm")
            } finally {
                System.clearProperty("lang.opt.constver")
            }
            assertEquals(on, off, "$label: 常量版本化开关两态的行为必须一致")
            assertTrue(
                "\$const" !in offIr,
                "$label: 关态 IR 不应含常量版本函数",
            )
        }
    }
}
