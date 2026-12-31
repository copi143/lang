package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * lambda 栈化（F1c，StackifyLambda 判定 + lowerStackBind 的 CoreLambdaExpr
 * 分支执行）：构造即被同帧调用的 lambda 走无头栈闭包（`[fn, env, drop]`，
 * 无对象头/伪头——间接调用按固定偏移内联拆出 fn/env，传给函数走 f$raw 无头版本）。
 * 零 rt_new_closure/calloc，零 rc 账目。同帧调用的两种形态：
 * - 本帧 callee 位直接调用（生存期安全的核心依据）；
 * - 实参传给 CALL 位被调（CallFacts 画像 ⊆ {CALL, DROPPED}——被调在
 *   当前帧存活期内同步调用，不存储/不转发）。
 */
class StackLambdaTest : LumosTest() {

    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    /** 主场景:CALL 位回调(被调只调用不存储) + 标量捕获。 */
    private val callbackCase = """
        fun each(xs: [i32], f: fun(i32) -> i32) -> i32 {
            var s = 0
            var i = 0
            while i < len(xs) { s = s + f(xs[i]) ; i = i + 1 }
            return s
        }
        @mem("region")
        fun sumScaled(xs: [i32], k: i32) -> i32 {
            val kk = k
            return each(xs) { *n: i32 -> n * kk }
        }
        fun mk() -> [i32] {
            var a = array(3)
            a[0] = 1 ; a[1] = 2 ; a[2] = 3
            return a
        }
        act main -> i32 {
            print(sumScaled(mk(), 10))
            return 0
        }
    """

    @Test
    fun callbackLambdaCreatesNoClosureObject() {
        // CALL 位回调 lambda:栈化——创建侧零 rt_new_closure/calloc
        // (闭包对象不分配;env 是栈上的捕获槽数组)。
        val ir = ir(callbackCase)
        val body = ir.substringAfter("define i32 @\"fn_sumScaled\"").substringBefore("\n}")
        assertTrue(
            "rt_new_closure" !in body && "calloc" !in body,
            "CALL 位回调 lambda 的创建不应分配闭包对象:$body",
        )
        // lambda 体函数照常产生(被调经栈闭包指针同步调用;体函数是
        // 独立 LowFunction,查全 IR)。
        assertTrue("lambda." in ir, "栈化 lambda 应生成体函数:$ir")
    }

    @Test
    fun callbackLambdaBehaves() {
        run(callbackCase) expect "60\n"
    }

    @Test
    fun stackifyOnOffSameBehavior() {
        val on = runProgram(callbackCase.trimIndent())
        System.setProperty("lang.opt.stackify", "false")
        val off = try {
            runProgram(callbackCase.trimIndent())
        } finally {
            System.clearProperty("lang.opt.stackify")
        }
        assertEquals(on, off, "lambda 栈化开关两态的行为必须一致")
    }

    @Test
    fun localCallLambdaUsesStackClosure() {
        // 本帧 callee 位调用:lambda bind 后在当前帧循环内同步调用——
        // 栈化(零闭包分配)。
        val src = """
            @mem("region")
            fun sumOffset(xs: [i32], base: i32) -> i32 {
                val b = base
                val f = lambda { *n: i32 -> n + b }
                var s = 0
                var i = 0
                while i < len(xs) { s = s + f(xs[i]) ; i = i + 1 }
                return s
            }
            fun mk() -> [i32] {
                var a = array(3)
                a[0] = 1 ; a[1] = 2 ; a[2] = 3
                return a
            }
            act main -> i32 {
                print(sumOffset(mk(), 100))
                return 0
            }
        """
        val ir = ir(src)
        val body = ir.substringAfter("define i32 @\"fn_sumOffset\"").substringBefore("\n}")
        assertTrue(
            "rt_new_closure" !in body && "calloc" !in body,
            "本帧调用的 lambda 不应分配闭包对象:$body",
        )
        run(src) expect "306\n"
    }

    @Test
    fun escapedLambdaStaysHeap() {
        // 逃逸形态(lambda 存进数组——白名单外):走堆闭包,行为正常。
        run(
            """
            fun applyAll(fs: [fun(i32) -> i32], v: i32) -> i32 {
                var s = 0
                var i = 0
                while i < len(fs) { s = s + fs[i](v) ; i = i + 1 }
                return s
            }
            act main -> i32 {
                var fs: [fun(i32) -> i32] = array(2)
                fs[0] = lambda { *n: i32 -> n + 1 }
                fs[1] = lambda { *n: i32 -> n * 2 }
                print(applyAll(fs, 5))
                return 0
            }
            """
        ) expect "16\n"
    }

    @Test
    fun callbackCapturedByCalleeClosureMustNotDangle() {
        // P0-4 漏报形态(实测段错误锁定):被调 wrap 把回调参数 h **捕获进
        // 自己返回的闭包**(回调经 env 逃出 install 帧)——wrap 体内只有
        // lambda 里的间接调用 h(x)(画像 CALL),捕获通道原本无任何形态
        // 命中 → cb 被误判"同帧回调"而栈化 → install 返回后栈闭包悬垂,
        // store[0](21) 段错误(exit 139)。修复:BuildCallGraph 对 lambda
        // 捕获参数命中 STORED(非白名单)→ 走堆闭包。注:lambda 须先 bind
        // 再传参——直接作实参是 ANF 原子,不进栈化判定的名字集合。
        val src = """
            fun wrap(h: fun(i32) -> i32) -> fun(i32) -> i32 {
                return lambda { *x: i32 -> h(x) }
            }
            fun install(inout store: [fun(i32) -> i32]) {
                val cb = lambda { *n: i32 -> n * 2 }
                store[0] = wrap(cb)
            }
            act main -> i32 {
                var store: [fun(i32) -> i32] = array(1)
                install(store)
                print(store[0](21))
                return 0
            }
        """.trimIndent()
        this runProc src expect "42\n"
        val on = runProgram(src)
        System.setProperty("lang.opt.stackify", "false")
        val off = try {
            runProgram(src)
        } finally {
            System.clearProperty("lang.opt.stackify")
        }
        assertEquals(on, off, "回调经被调闭包逃逸时,栈化开关两态行为必须一致")
    }

    @Test
    fun callbackForwardedTwoLevelsStaysSafe() {
        // P0-4 对照:h 被原样转发给 wrap(画像 FORWARDED,非白名单)——
        // 不栈化,行为与差分两态一致。
        val src = """
            fun wrap(h: fun(i32) -> i32) -> fun(i32) -> i32 {
                return lambda { *x: i32 -> h(x) }
            }
            fun via(h: fun(i32) -> i32) -> fun(i32) -> i32 { return wrap(h) }
            fun install(inout store: [fun(i32) -> i32]) {
                val cb = lambda { *n: i32 -> n * 2 }
                store[0] = via(cb)
            }
            act main -> i32 {
                var store: [fun(i32) -> i32] = array(1)
                install(store)
                print(store[0](21))
                return 0
            }
        """.trimIndent()
        this runProc src expect "42\n"
        val on = runProgram(src)
        System.setProperty("lang.opt.stackify", "false")
        val off = try {
            runProgram(src)
        } finally {
            System.clearProperty("lang.opt.stackify")
        }
        assertEquals(on, off, "两层转发回调,栈化开关两态行为必须一致")
    }

    @Test
    fun trustedVersionSkipsFunctionsWithLambdas() {
        // P0-4 伴生 ICE(同批发现):被调有数组参数 + array(k) 实参 + 体内
        // 有 lambda 时,trusted 判定会拷贝函数体——lambda 的 frameId 原样
        // 保留 → 副本并入后帧 id 重复(core-unique-lambda-frame ICE)。
        // 修复:decideTrusted 排除含 lambda 的函数(与 flat 同纪律);
        // 行为不变、无 ICE。
        val src = """
            fun install(inout store: [fun(i32) -> i32]) {
                store[0] = lambda { *n: i32 -> n * 2 }
            }
            act main -> i32 {
                var store: [fun(i32) -> i32] = array(1)
                install(store)
                print(store[0](21))
                return 0
            }
        """.trimIndent()
        this runProc src expect "42\n"
    }

    // ----- 白名单边界:rc 账目对栈闭包恒零 -----
    //
    // 栈闭包没有对象头、绑定"槽"即对象本体——按"堆对象/指针槽"写的
    // 路径(retain/release、捕获的槽 load、inout 的调用方槽地址、重绑的槽
    // store)都接不住它。以下形态此前被误判同帧回调而栈化:val 转名
    // SIGILL、var 转名覆写 SIGILL(LlvmSanitizerTest.closureOwnership…)、
    // var 重绑静默算错(应得 6 实得 4)、同级 lambda 捕获 null closure、
    // 块尾值 SIGILL。纪律与 struct 栈化(LocalUseRules)一致。

    /** 无头栈闭包块([fn, env, drop])的 alloca 标记。 */
    private val stackClosureAlloca = "alloca { ptr, ptr, ptr }"

    /** 函数体 IR(define 行之后到函数收尾;函数名加引号与否均可)。 */
    private fun bodyOf(text: String, fn: String): String {
        val escaped = Regex.escape(fn)
        val m = Regex("define [^\\n]*@\"fn_$escaped\"\\(").find(text)
            ?: Regex("define [^\\n]*@fn_$escaped\\(").find(text)
        assertTrue(m != null, "IR 缺少函数 fn_$fn:\n$text")
        return text.substring(m!!.range.first).substringBefore("\n}")
    }

    private fun fnBody(src: String, fn: String): String = bodyOf(ir(src), fn)

    /** 栈闭包不进函数体:lambda 走堆闭包(rt_new_closure),无栈闭包块。 */
    private fun assertLambdaStaysHeap(body: String) {
        assertTrue(stackClosureAlloca !in body, "lambda 不得栈化(栈闭包会流入 rc 路径):$body")
        assertTrue("rt_new_closure" in body, "lambda 应走堆闭包:$body")
    }

    /** 栈化开关两态的行为差分:白名单收紧只改分配位置,不改语义。 */
    private fun assertStackifyOnOffSame(src: String) {
        val on = runProgram(src)
        System.setProperty("lang.opt.stackify", "false")
        val off = try {
            runProgram(src)
        } finally {
            System.clearProperty("lang.opt.stackify")
        }
        assertEquals(on, off, "栈化开关两态的行为必须一致")
    }

    @Test
    fun valAliasOfStackClosureStaysStackWithZeroRc() {
        // Val 转名(槽直通):别名与源共享栈闭包,转名成员一并入集——接管与
        // 离开作用域零 rc 账目。此前别名走堆语义:接管 retain、作用域末
        // release 读改写未初始化的对象头,rc 恰为 0 时把栈地址送进 lm_free。
        val src = """
            fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
            act main -> i32 {
                val f = lambda { *n: i32 -> n + 1 }
                val g = f
                print(g(1))
                print(twice(5, g))
                print(f(2))
                return 0
            }
        """
        val body = fnBody(src, "main")
        assertTrue(stackClosureAlloca in body, "Val 转名的 lambda 仍应栈化(转名成员槽直通):$body")
        assertTrue(
            "rt_retain" !in body && "rt_release" !in body && "rt_new_closure" !in body,
            "栈闭包及其 Val 转名不得产生 rc 账目:$body",
        )
        this runProc src expect "2\n7\n3\n"
        assertStackifyOnOffSame(src)
    }

    @Test
    fun varAliasOfStackClosureStaysHeap() {
        // var 转名:句柄存 var 槽(接管 retain、覆写 release 旧值)——栈闭包
        // 没有 rc 头,整体走堆闭包。程序即 ASan 用例 closureOwnership…
        // (var 别名与覆写 + failable 的 inout 克隆 + as Result)。
        val src = """
            variant Err {bad}
            fun pick(inout g: fun (i32) -> i32, x: i32) -> i32 or Err {
                if x < 0 { fail Err.bad }
                return g(x)
            }
            act main -> i32 {
                val k = 5
                var g = lambda { *x: i32 -> x + k }
                var h = g
                h = lambda { *x: i32 -> x * k }
                print(h(5))
                print(pick(g, 3) or -1)
                val r = pick(g, -1) as Result
                print(r or -2)
                print(g(1))
                return 0
            }
        """.trimIndent()
        assertLambdaStaysHeap(fnBody(src, "main"))
        this runProc src expect "25\n8\n-2\n6\n"
        assertStackifyOnOffSame(src)
    }

    @Test
    fun rebindableLambdaBindStaysHeap() {
        // var 直接绑定 lambda 后重绑:重绑是指针槽的 store + 旧值 release,
        // 栈闭包既无指针槽也无 rc 头——写入落在无头闭包块,旧闭包照常被调用
        // (此前静默算错:f(3) 应得 6 实得 4)。
        val src = """
            act main -> i32 {
                var f = lambda { *n: i32 -> n + 1 }
                f = lambda { *n: i32 -> n * 2 }
                print(f(3))
                return 0
            }
        """
        assertLambdaStaysHeap(fnBody(src, "main"))
        this runProc src expect "6\n"
        assertStackifyOnOffSame(src)
    }

    @Test
    fun lambdaCapturedBySiblingLambdaStaysHeap() {
        // 同级 lambda 捕获它:捕获经 env 转移(对象捕获 retain + drop 释放,
        // env 槽从绑定槽 load)——lambda 体内的使用(哪怕是最白的 callee 位)
        // 一律不算同帧豁免。此前栈闭包被捕获:env 槽 load 到错位内存,
        // 调用时 rt: null closure。
        val src = """
            fun main2() -> i32 {
                val f = lambda { *a: i32 -> a + 1 }
                val g = lambda { *b: i32 -> f(b) * 2 }
                return g(1)
            }
            act main -> i32 {
                print(main2())
                return 0
            }
        """
        assertLambdaStaysHeap(fnBody(src, "main2"))
        this runProc src expect "4\n"
        assertStackifyOnOffSame(src)
    }

    @Test
    fun blockTailClosureValueStaysHeap() {
        // 块尾非 Unit 表达式语句是块值(转移出块),接收方按值语义接管
        // (retain)——不算语句级丢弃豁免。
        val src = """
            act main -> i32 {
                val f = lambda { *n: i32 -> n + 1 }
                val g = run { f }
                print(g(3))
                print(f(1))
                return 0
            }
        """
        assertLambdaStaysHeap(fnBody(src, "main"))
        this runProc src expect "4\n2\n"
        assertStackifyOnOffSame(src)
    }

    @Test
    fun shadowedClosureNameStaysHeap() {
        // 判定按名字键:闭包名在函数内被遮蔽(内层同名 bind 指向形参回调)
        // 时转名边无法按名字归属——别名若被当栈闭包槽直通,取到的是外来
        // 绑定的槽地址。保守不栈化,行为不变。
        val src = """
            fun each(g: fun(i32) -> i32) -> i32 { return g(1) }
            act wrap(cb: fun(i32) -> i32) -> i32 {
                val f = lambda { *n: i32 -> n + 1 }
                print(f(1))
                if true {
                    val f = cb
                    val g = f
                    return each(g)
                }
                return 0
            }
            act main -> i32 {
                print(wrap(lambda { *n: i32 -> n * 10 }))
                return 0
            }
        """
        assertLambdaStaysHeap(fnBody(src, "wrap"))
        this runProc src expect "2\n10\n"
        assertStackifyOnOffSame(src)
    }

    // 栈化的全标量 struct 被 lambda 捕获(且只此一处使用):捕获源槽里是对象本体而不是对象
    // 指针——捕获点须装箱成 rt 对象存入 env(引用移交闭包的 drop)。此前一律 load,load
    // 类型与栈槽的 pointee 对不上,LowCheck 即拒(内部错误),这类程序整个编不过。lambda
    // 逃出创建它的函数:被捕获的是装箱的快照,不依赖已经弹出的栈帧。
    @Test
    fun stackifiedStructCapturedByLambdaIsBoxed() = this run """
        struct P { x: i32, y: i32 }
        fun run(f: fun(i32) -> i32) -> i32 { return f(1) }
        fun make(k: i32) -> fun(i32) -> i32 {
            val p = P#{ x: k, y: 2 }
            return lambda { *n: i32 -> n + p.x }
        }
        fun direct(k: i32) -> i32 {
            val p = P#{ x: k, y: 2 }
            val g = lambda { *n: i32 -> n + p.x }
            return g(10)
        }
        fun whole(k: i32) -> i32 {
            val p = P#{ x: k, y: 2 }
            val g = lambda { *n: i32 ->
                val q = p
                n + q.x
            }
            return g(100)
        }
        act main -> i32 {
            val f = make(3)
            val g = make(4)
            print(run(f))
            print(run(g))
            print(direct(5))
            print(whole(6))
            return 0
        }
    """ expect "4\n5\n15\n106\n"

    // lambda 体内的 Val 转名/纯丢弃是一次捕获(名字进捕获表,值经 env 转移,延迟执行):
    // 闭包若在内层 lambda 里被转名,不能栈化。此前这两个白名单分支在 lambda 体内只是
    // "不登记豁免"而不判违规(也不递归),名字被静默放过——闭包进了栈槽又被内层 lambda
    // 捕获,捕获源按"槽存指针"取值,取到的是栈闭包的无头布局。
    @Test
    fun lambdaAliasedInsideNestedLambdaStaysHeap() {
        val src = """
            act main -> i32 {
                val g = lambda { *n: i32 -> n + 1 }
                val x = g(1)
                val h = lambda { *m: i32 ->
                    val k = g
                    m
                }
                print(h(4))
                print(x)
                return 0
            }
        """
        assertLambdaStaysHeap(fnBody(src, "main"))
        this run src expect "4\n2\n"
        assertStackifyOnOffSame(src)
    }

    @Test
    fun stackClosureForwardedThroughHeaderlessChain() {
        val src = """
            fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }
            fun run(f: fun(i32) -> i32, x: i32) -> i32 { return apply(f, x) }
            act main() -> i32 {
                val g = lambda { *x: i32 -> x + 1 }
                print(run(g, 5))
                return 0
            }
        """.trimIndent()
        val ir = ir(src)
        val main = bodyOf(ir, "main")
        assertTrue("rt_new_closure" !in main && "i128" !in main, main)
        assertTrue("fn_run\$raw" in main, main)
        val run = bodyOf(ir, "run\$raw")
        assertTrue("fn_apply\$raw" in run, run)
        val apply = bodyOf(ir, "apply\$raw")
        assertTrue("@rt_closure_fn" !in apply && "@rt_closure_env" !in apply, "闭包拆解应内联为固定偏移 load:$apply")
        assertTrue("getelementptr" in apply, apply)
        this run src expect "6\n"
    }
}
