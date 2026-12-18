package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * or 处理链:链在构建器右折叠(`a or b or c` ≡ `a or (b or c)`),a 的失败交给整条余链——
 * 从左到右依次尝试,首个成功即止。右侧是返回同一 T or E 的调用时,它是链的下一站而不是
 * 兜底值:本环不处理错误,未处理的错误继续向右(被更外层的 or 接住、经 return 传出函数,
 * 或存入绑定稍后处理)。fun / act / lambda 同律,链站不合成 or fail。
 * val/var 手动标注 `T or E` 由 RES-001(or-bind-type)裁决:默认 Error 维持拦截,
 * Warning 报告后放行,Ignore 静默;放行后与 `Result[T, E]` 同型。
 */
class OrChainTest : LumosTest() {
    private val src = """
        variant Err {boom}
        fun f(n: i32) -> i32 or Err {
            if n <= 0 { fail boom }
            return n
        }
    """.trimIndent()

    // 带兜底的链依次尝试:首个成功即止(其后的站不求值),全失败落到兜底。
    @Test
    fun chainTriesStationsLeftToRightThenFallback() = this run """
    variant Err {boom}
    act attempt(n: i32) -> i32 or Err {
        print(n)
        if n <= 0 { fail boom }
        return n
    }
    act main -> i32 {
        print(attempt(2) or attempt(3) or -1)
        print(attempt(0) or attempt(3) or -1)
        print(attempt(0) or attempt(0) or -1)
        return 0
    }
    """ expect "2\n2\n0\n3\n3\n0\n0\n-1\n"

    // 链尾没有兜底:未处理的错误随链继续向右,经 return 传出 T or E 函数——act 与 fun 同律。
    @Test
    fun unhandledErrorsFlowOutOfTheFunction() = this run """
    $src
    fun inFun(n: i32) -> i32 or Err { return f(n) or f(n + 1) }
    act inAct(n: i32) -> i32 or Err { return f(n) or f(n + 1) }
    act main -> i32 {
        print(inFun(0) or -1)
        print(inFun(-3) or -1)
        print(inAct(0) or -1)
        print(inAct(-3) or -1)
        return 0
    }
    """ expect "1\n-1\n1\n-1\n"

    // 未收束的链不能直接落变量:要保存须显式 as Result(存下的是 Result,之后 r or … 接着处理;
    // 两个颜色同律,不被自动传播强行传出函数)。
    @Test
    fun unhandledChainsAreStoredOnlyViaAsResult() = this run """
    $src
    fun inFun(n: i32) -> i32 or Err {
        val x = (f(n) or f(n + 1)) as Result
        return x or -7
    }
    act inAct(n: i32) -> i32 or Err {
        val x = (f(n) or f(n + 1)) as Result
        return x or -7
    }
    act main -> i32 {
        print(inFun(0) or -1)
        print(inFun(-3) or -1)
        print(inAct(0) or -1)
        print(inAct(-3) or -1)
        return 0
    }
    """ expect "1\n-7\n1\n-7\n"

    // T or E 值的纪律:未收束的链不能直接绑定、当实参或当语句丢弃——继续接 or、return 传出或 as Result。
    // 纪律跟着值走:Result 值起头的链过了链站之后,末级的值又是立即处理型,同样受约束。
    @Test
    fun unhandledImmediateValuesMustBeHandledInPlace() {
        for (body in listOf(
            "val x = f(0) or f(1)",
            "print(match f(0) or f(1) { Result.ok(x) => x Result.err(_) => -1 })",
            "take((f(0) or f(1)))",
            "f(0) or f(1)",
            "val b = if true { f(0) or f(1) } else { 0 }",
            "val r = f(1) as Result; val s = r or f(2)",
        )) {
            this run """
            $src
            fun take(r: Result[i32, Err]) -> i32 { return r or -1 }
            act main -> i32 { $body; return 0 }
            """ compile "必须就地处理"
        }
        // 由 Result 值起头、末级也是 Result 值的链是可存储的值:不受约束。
        this run """
        $src
        fun take(r: Result[i32, Err]) -> i32 { return r or -1 }
        act main -> i32 {
            val r = f(1) as Result
            val s = r or -9
            print(take(r))
            print(s)
            return 0
        }
        """ expect "1\n1\n"
    }

    // lambda 尾链同律:链站透传,lambda 的值是 T or E,由调用方接住。
    @Test
    fun lambdaTailChainPassesStationsThrough() = this run """
    $src
    act main -> i32 {
        val h = lambda { *n: i32 -> f(n) or f(n + 1) }
        print(h(0) or -1)
        print(h(-3) or -1)
        return 0
    }
    """ expect "1\n-1\n"

    // 存下的 Result 当链首:照旧按 T or E 处理(过滤、收窄、兜底都成立)——as Result 出、x or … 进。
    @Test
    fun storedResultsResumeTheChain() = this run """
    variant Io {eof}
    variant Ps {bad}
    fun fetch(n: i32) -> i32 or (Io | Ps) {
        if n == 0 { fail eof }
        if n < 0 { fail bad }
        return n
    }
    fun handle(r: Result[i32, (Io | Ps)]) -> i32 {
        return r or { *e: Io -> -1 } or { *e: Ps -> -2 }
    }
    fun load(n: i32) -> i32 or Ps {
        val r = (fetch(n) or { *e: Io -> -1 }) as Result
        return r
    }
    act main -> i32 {
        print(handle(fetch(7) as Result))
        print(handle(fetch(0) as Result))
        print(handle(fetch(-1) as Result))
        print(load(7) or -9)
        print(load(0) or -9)
        print(load(-1) or -9)
        return 0
    }
    """ expect "7\n-1\n-2\n7\n-1\n-9\n"

    // lambda 尾链未收束:lambda 是立即处理型——调用结果同样必须就地处理;出口值是 Result
    // (经 as Result)的 lambda 不受约束。
    @Test
    fun lambdasReturningUnhandledChainsAreImmediate() {
        this run """
        $src
        act main -> i32 {
            val h = lambda { *n: i32 -> f(n) or f(n + 1) }
            print(h(0) or -1)
            print(h(-3) or -1)
            val g = lambda { *n: i32 -> (f(n) or f(n + 1)) as Result }
            val r = g(-3)
            print(r or -2)
            return 0
        }
        """ expect "1\n-1\n-2\n"
        this run """
        $src
        act main -> i32 {
            val h = lambda { *n: i32 -> f(n) or f(n + 1) }
            val v = h(-3)
            print(v or -1)
            return 0
        }
        """ compile "必须立即使用 or 或 as Result"
    }

    // 括号显式分组的透传链:内层链留下的错误由外层 or 接住(与扁平写法等价)。
    @Test
    fun parenthesizedPassThroughChainsBehaveTheSame() = this run """
    $src
    act main -> i32 {
        print((f(0) or f(0)) or -1)
        print(f(0) or (f(0) or -1))
        print(f(1) or (f(0) or -1))
        print((f(0) or f(2)) or -1)
        return 0
    }
    """ expect "-1\n-1\n1\n2\n"

    // 链尾的站与链首错误类型不同:这一环接住了链首的错误,剩余错误换成它自己的(未处理的错误
    // 继续向右;
    // 返回位的错误类型须覆盖它——只报一条类型不匹配,不叠加调用位的点名。
    @Test
    fun tailStationWithOtherErrorTypeContinuesTheChain() {
        this run """
        variant A {a1}
        variant B {b1}
        fun f(n: i32) -> i32 or A {
            if n <= 0 { fail a1 }
            return n
        }
        fun g(n: i32) -> i32 or B {
            if n < 0 { fail b1 }
            return n + 10
        }
        fun h(n: i32) -> i32 or (A | B) { return f(n) or g(n) }
        act k(n: i32) -> i32 or (A | B) { return f(n) or g(n) }
        act main -> i32 {
            print(h(5) or -1)
            print(h(0) or -1)
            print(h(-5) or match e {
                x: A => match x { a1 => -2 }
                _: B => -3
            })
            print(k(5) or -1)
            print(k(0) or -1)
            print(k(-5) or match e {
                x: A => match x { a1 => -2 }
                _: B => -3
            })
            return 0
        }
        """ expect "5\n10\n-3\n5\n10\n-3\n"
        for (owner in listOf("fun h() -> i32 or A", "act h() -> i32 or A")) {
            val err = assertFailsWith<CompileError> {
                Compiler().emitLlvm(
                    """
                    variant A {a1}
                    variant B {b1}
                    fun f(n: i32) -> i32 or A { fail a1 }
                    fun g(n: i32) -> i32 or B { fail b1 }
                    $owner { return f(1) or g(2) }
                    act main -> i32 { print(h() or -1); return 0 }
                    """.trimIndent(),
                )
            }
            val messages = err.diagnostics.map { it.message }
            assertEquals(1, messages.count { "类型不匹配" in it }, err.message)
            assertTrue(
                messages.none { "必须立即使用" in it || "自动失败传播" in it || "错误类型不匹配" in it },
                err.message,
            )
        }
    }

    // 列表表示(没有结合律):括号是显式分组——子链既可以当链首,也可以当一环。
    @Test
    fun chainsAreListsWithExplicitGrouping() = this run """
    $src
    act main -> i32 {
        print((f(0) or f(0)) or -1)
        print((f(0) or f(2)) or -1)
        print(f(0) or (f(0) or f(3)) or -1)
        print(f(0) or (f(0) or f(0)) or -1)
        return 0
    }
    """ expect "-1\n2\n3\n-1\n"

    // 链中间的站错误类型不同、其后仍有兜底:合法——这一站接住了到此为止的错误,换成自己的。
    @Test
    fun midChainStationsMayHaveOtherErrorTypes() = this run """
    variant A {a1}
    variant B {b1}
    fun f(n: i32) -> i32 or A {
        if n <= 0 { fail a1 }
        return n
    }
    fun g(n: i32) -> i32 or B {
        if n < 0 { fail b1 }
        return n + 10
    }
    fun inFun(n: i32) -> i32 { return f(n) or g(n) or -7 }
    act inAct(n: i32) -> i32 { return f(n) or g(n) or -7 }
    act main -> i32 {
        print(inFun(5))
        print(inFun(0))
        print(inFun(-1))
        print(inAct(5))
        print(inAct(0))
        print(inAct(-1))
        return 0
    }
    """ expect "5\n10\n-7\n5\n10\n-7\n"

    // 既有自动传播规则不受影响:链尾的站错误类型与左侧不同、但与外层 fun 的返回 E 相同,
    // 该调用的失败自动传播出 fun。
    @Test
    fun tailStationWithOuterErrorTypeStillAutoPropagates() = this run """
    variant A {a1}
    variant B {b1}
    fun f(n: i32) -> i32 or A {
        if n <= 0 { fail a1 }
        return n
    }
    fun g(n: i32) -> i32 or B {
        if n < 0 { fail b1 }
        return n + 10
    }
    fun h(n: i32) -> i32 or B { return f(n) or g(n) }
    act main -> i32 {
        print(h(5) or -1)
        print(h(0) or -1)
        print(h(-1) or -1)
        return 0
    }
    """ expect "5\n10\n-1\n"

    // 链上未处理的错误不能当语句丢弃:act 与 fun 同律(fun 里此前被自动传播掩盖)。
    @Test
    fun unhandledChainCannotBeDiscarded() {
        for (color in listOf("act", "fun")) {
            this run """
            $src
            $color g(n: i32) -> i32 or Err { f(n) or f(n + 1); return 0 }
            act main -> i32 { print(g(0) or -1); return 0 }
            """ compile "必须就地处理"
        }
    }

    // 实参里的调用不是链站:仍按普通调用位裁决(act 必须显式处理;fun 自动传播照旧)。
    @Test
    fun argumentCallsAreNotStations() {
        this run """
        $src
        fun id(x: i32) -> i32 { return x }
        fun g(n: i32) -> i32 or Err { return f(n) or id(f(n + 5)) }
        act main -> i32 {
            print(g(0) or -1)
            print(g(-9) or -1)
            return 0
        }
        """ expect "5\n-1\n"
        this run """
        $src
        fun id(x: i32) -> i32 { return x }
        act g(n: i32) -> i32 or Err { return f(n) or id(f(n)) }
        act main -> i32 { print(g(0) or -1); return 0 }
        """ compile "必须立即使用 or 或 as Result"
    }

    private fun lint(level: LintLevel) = LintSettings(mapOf("or-bind-type" to level))

    private val bindProgram = """
        $src
        fun pick(n: i32) -> i32 or Err {
            val r: i32 or Err = (f(n) or f(n + 1)) as Result
            return r or -7
        }
        act main -> i32 {
            print(pick(0) or -1)
            print(pick(-9) or -1)
            var saved: i32 or Err = (f(1) or f(2)) as Result
            print(saved or -1)
            saved = (f(0) or f(0)) as Result
            print(saved or -1)
            return 0
        }
    """.trimIndent()

    // 默认 Error:维持拦截(RES-001),消息保留位置纪律的说明。
    @Test
    fun manualOrBindIsRejectedByDefault() {
        for (decl in listOf("val", "var")) {
            val err = assertFailsWith<CompileError> {
                Compiler().emitLlvm(
                    """
                    $src
                    act main -> i32 {
                        $decl r: i32 or Err = (f(1) or f(2)) as Result
                        print(r or -1)
                        return 0
                    }
                    """.trimIndent(),
                )
            }
            val hit = err.diagnostics.filter { it.code == "RES-001" }
            assertEquals(1, hit.size, err.message)
            assertTrue(hit[0].message.contains("只能用于函数返回位置"), err.message)
        }
    }

    // Warning:报告后放行——绑定与 Result[T, E] 同型,存的是链上未处理的错误。
    @Test
    fun warningReportsAndProceeds() {
        val c = Compiler(lint = lint(LintLevel.Warning))
        c.emitLlvm(bindProgram)
        assertEquals(2, c.warnings.count { it.code == "RES-001" }, "val 与 var 各一条")
    }

    // Ignore:静默放行;存下的错误稍后由 or 处理。
    @Test
    fun ignoreProceedsSilently() {
        assertEquals("1\n-7\n1\n-1\n", runProgram(bindProgram, lint = lint(LintLevel.Ignore)))
    }

    // 经 as Result 得到的绑定(推断或 Result 标注)不在 lint 之列(纪律只针对手动的 T or E 标注)。
    @Test
    fun inferredOrResultNotationIsNotLinted() {
        val c = Compiler()
        c.emitLlvm(
            """
            $src
            fun pick(n: i32) -> i32 or Err {
                val a = (f(n) or f(n + 1)) as Result
                val b: Result[i32, Err] = (f(n + 2) or f(n + 3)) as Result
                return a or (b or -7)
            }
            act main -> i32 { print(pick(0) or -1); print(pick(-9) or -1); return 0 }
            """.trimIndent(),
        )
        assertTrue(c.warnings.none { it.code == "RES-001" }, c.warnings.joinToString { it.message })
    }
}
