package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * lambda 栈化（F1c，StackifyLambda 判定 + lowerStackBind 的 CoreLambdaExpr
 * 分支执行）：构造即被同帧调用的 lambda 走栈闭包（`[i128 伪头, fn, env,
 * drop]`，与堆闭包 Obj+payload 同布局——间接调用零改动，创建侧是唯一
 * 分派点）。零 rt_new_closure/calloc，零 rc 账目。同帧调用的两种形态：
 * - 本帧 callee 位直接调用（生存期安全的核心依据）；
 * - 实参传给 CALL 位被调（CallFacts 画像 ⊆ {CALL, DROPPED}——被调在
 *   当前帧存活期内同步调用，不存储/不转发）。
 */
class StackLambdaTest : LumosTest() {

    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    /** 主场景:CALL 位回调(被调只调用不存储) + 标量捕获。 */
    private val callbackCase = """
        fun each(xs: []i32, f: fun(i32) -> i32) -> i32 {
            var s = 0
            var i = 0
            while i < len(xs) { s = s + f(xs[i]) ; i = i + 1 }
            return s
        }
        @mem("region")
        fun sumScaled(xs: []i32, k: i32) -> i32 {
            val kk = k
            return each(xs) { n: i32 -> n * kk }
        }
        fun mk() -> []i32 {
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
            fun sumOffset(xs: []i32, base: i32) -> i32 {
                val b = base
                val f = lambda { n: i32 -> n + b }
                var s = 0
                var i = 0
                while i < len(xs) { s = s + f(xs[i]) ; i = i + 1 }
                return s
            }
            fun mk() -> []i32 {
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
            fun applyAll(fs: []fun(i32) -> i32, v: i32) -> i32 {
                var s = 0
                var i = 0
                while i < len(fs) { s = s + fs[i](v) ; i = i + 1 }
                return s
            }
            act main -> i32 {
                var fs: []fun(i32) -> i32 = array(2)
                fs[0] = lambda { n: i32 -> n + 1 }
                fs[1] = lambda { n: i32 -> n * 2 }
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
                return lambda { x: i32 -> h(x) }
            }
            fun install(rw store: []fun(i32) -> i32) {
                val cb = lambda { n: i32 -> n * 2 }
                store[0] = wrap(cb)
            }
            act main -> i32 {
                var store: []fun(i32) -> i32 = array(1)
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
                return lambda { x: i32 -> h(x) }
            }
            fun via(h: fun(i32) -> i32) -> fun(i32) -> i32 { return wrap(h) }
            fun install(rw store: []fun(i32) -> i32) {
                val cb = lambda { n: i32 -> n * 2 }
                store[0] = via(cb)
            }
            act main -> i32 {
                var store: []fun(i32) -> i32 = array(1)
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
            fun install(rw store: []fun(i32) -> i32) {
                store[0] = lambda { n: i32 -> n * 2 }
            }
            act main -> i32 {
                var store: []fun(i32) -> i32 = array(1)
                install(store)
                print(store[0](21))
                return 0
            }
        """.trimIndent()
        this runProc src expect "42\n"
    }
}
