package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 错误处理：T or E 契约、or/fail 的运行结果与编译规则。 */
class ErrorHandlingTest : LumosTest() {
    @Test
    fun errorOrCatch() = this run """
    variant Err {boom}
    fun f(n: i32) -> i32 or Err {
        if n == 0 {
            fail boom
        }
        return n + 1
    }
    act main() -> i32 {
        print(f(0) or -1)
        print(f(2) or -1)
        return 0
    }
    """ expect "-1\n3\n"

    @Test
    fun actMustCatchError() {
        val src = """
            variant Err {boom}
            fun f() -> i32 or Err { fail boom }
            act main() -> i32 {
                print(f())
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("必须用 or 处理错误") })
    }

    @Test
    fun orOnBoolIsError() {
        this run """
        act main() -> i32 {
            val x = true or false
            return 0
        }
        """ compile "or 只能用于 T or E"
    }

    @Test
    fun orBindError() = this run """
    variant Err {boom, other}
    fun f(n: i32) -> i32 or Err {
        if n == 0 { fail boom }
        if n == 1 { fail other }
        return n
    }
    fun code(e: Err) -> i32 {
        return match e {
            boom => -1
            other => -2
        }
    }
    act main -> i32 {
        print(f(2) or code(e))
        print(f(0) or code(e))
        print(f(1) or code(e))
        return 0
    }
    """ expect "2\n-1\n-2\n"

    @Test
    fun orFailPropagates() = this run """
    variant Err {boom, other}
    fun f(n: i32) -> i32 or Err {
        if n == 0 { fail boom }
        return n
    }
    fun g(n: i32) -> i32 or Err {
        val x = f(n) or fail
        return x + 1
    }
    fun rethrow(n: i32) -> i32 or Err {
        val x = f(n) or fail other
        return x
    }
    act main -> i32 {
        print(g(2) or -1)
        print(g(0) or -1)
        print(f(2) or f(3) or -1)
        print(f(0) or f(3) or -1)
        print(f(0) or { -2 })
        print(rethrow(0) or -1)
        return 0
    }
    """ expect "3\n-1\n2\n3\n-2\n-1\n"

    @Test
    fun bareFailMustFollowOr() {
        val src = """
            variant Err {boom}
            fun f() -> i32 or Err { fail }
            act main -> i32 { return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("裸 fail") })
    }

    @Test
    fun resultConstructorRequiresContext() {
        val d = this run "act main -> i32 { val r = Result.ok(1) }" compileDiagnostic "Result 构造需要"
        assertEquals(Category.Result, d.category)
    }

    // fun 自动失败传播(签名即授权):非消费位 or 值自动 or fail;
    // return 位同样传播;显式 or/or e(隐式绑定) 不受影响。
    @Test
    fun autoFailPropagatesInFun() = this run """
    variant VmErr { Empty, BadOp }
    fun pop(n: i32) -> i32 or VmErr {
        if n < 0 { fail Empty }
        return n * 2
    }
    fun applyTwice(x: i32) -> i32 or VmErr {
        val y = pop(x)
        val z = pop(y) + 1
        return pop(z)
    }
    fun noReturn() -> i32 or VmErr {
        return pop(-3)
    }
    act main -> i32 {
        print(applyTwice(2) or -1)
        print(noReturn() or -9)
        print(applyTwice(2) or -7)
        return 0
    }
    """ expect "18\n-9\n18\n"

    @Test
    fun autoFailErrMismatchNamed() {
        val d = this run """
        variant A { A1 }
        variant B { B1 }
        fun f() -> i32 or A { fail A1 }
        fun g() -> i32 or B {
            val x = f()
            return x
        }
        act main -> i32 { print(g() or -1); return 0 }
        """ compileDiagnostic "错误类型不匹配"
        assertEquals(Category.Result, d.category)
    }

    @Test
    fun noAutoFailDisablesAutoPropagation() {
        val d = this run """
        variant A { A1 }
        fun f() -> i32 or A { fail A1 }
        @noautofail
        fun g() -> i32 or A {
            val x = f()
            return x
        }
        act main -> i32 { print(g() or -1); return 0 }
        """ compileDiagnostic "@noautofail 已禁用自动失败传播"
        assertEquals(Category.Result, d.category)
    }

    @Test
    fun noAutoFailOnActRejected() {
        val d = this run """
        variant A { A1 }
        @noautofail
        act g() -> i32 or A { fail A1 }
        act main -> i32 { print(g() or -1); return 0 }
        """ compileDiagnostic "@noautofail 仅对 fun 有意义"
        assertEquals(Category.Syntax, d.category)
    }

    // act 不享受自动传播:显式 or fail 照常,裸调用点名(维持现行显式纪律)。
    @Test
    fun actKeepsExplicitPropagation() {
        this run """
        variant A { A1 }
        fun f() -> i32 or A { fail A1 }
        act g() -> i32 or A {
            val x = f() or fail
            return x
        }
        act main -> i32 { print(g() or -1); return 0 }
        """ expect "-1\n"
        this run """
        variant A { A1 }
        fun f() -> i32 or A { fail A1 }
        act g() -> i32 or A {
            val x = f()
            return x
        }
        act main -> i32 { print(g() or -1); return 0 }
        """ compile "必须立即使用 or"
    }

    // lambda 边界不穿越:fun 的自动传播不进 lambda 体(显式参数避免期望推断干扰)。
    @Test
    fun lambdaBoundaryNotCrossed() {
        val d = this run """
        variant A { A1 }
        fun f(n: i32) -> i32 or A { fail A1 }
        fun g() -> i32 or A {
            val h = lambda { *n: i32 -> f(n) }
            return h(1)
        }
        act main -> i32 { print(g() or -1); return 0 }
        """ compileDiagnostic "必须立即使用 or"
        assertEquals(Category.Result, d.category)
    }

    // 旧显式绑定 `or name => expr` 已从文法移除:语法层即拒绝(错误绑定恒为隐式 e)。
    @Test
    fun oldExplicitBindIsRejected() {
        this run """
        variant Err { boom }
        fun f() -> i32 or Err { fail boom }
        act main -> i32 {
            print(f() or e => -1)
            return 0
        }
        """ compile "mismatched input '=>'"
    }

    // or 右侧为块:多语句错误处理器,隐式 e 在块作用域可见;块值 = 末语句。
    @Test
    fun orBlockRightHandSide() = this run """
    variant Err { boom }
    fun code(e: Err) -> i32 {
        if e == boom { return 42 }
        return 0
    }
    fun f(n: i32) -> i32 or Err {
        if n == 0 { fail boom }
        return n
    }
    act main -> i32 {
        print(f(0) or {
            val c = code(e)
            print(c)
            c + 1
        })
        print(f(5) or { 0 })
        return 0
    }
    """ expect "42\n43\n5\n"

    // 嵌套 catch 的隐式 e 指最内层:内层遮蔽外层,内层 catch 作用域结束后外层 e 恢复可见。
    @Test
    fun implicitENestedInnermost() = this run """
    variant E1 { x }
    variant E2 { y }
    fun f() -> i32 or E1 { fail x }
    fun g() -> i32 or E2 { fail y }
    fun tag1(e: E1) -> i32 = 10
    fun tag2(e: E2) -> i32 = 20
    act main -> i32 {
        print(f() or {
            val t = g() or tag2(e)
            tag1(e) + t
        })
        return 0
    }
    """ expect "30\n"

    // or fail e 用隐式绑定的 e 替换错误后传播。
    @Test
    fun orFailReplacesErrorWithImplicitE() = this run """
    variant Err { boom }
    variant Other { oops }
    fun f() -> i32 or Err { fail boom }
    fun g() -> i32 or Other {
        return f() or fail oops
    }
    act main -> i32 {
        print(g() or -1)
        return 0
    }
    """ expect "-1\n"

    // or 右侧的带参块给错误值显式命名(`{ *name -> … }`):级联的处理器都能拿到最初的错误
    // (平铺的 f() or g(e) or h(e) 里 e 恒指最内层 or 的错误)。
    @Test
    fun namedErrorBindingInHandlerBlock() = this run """
    variant E1 {one}
    variant E2 {two}
    act f(n: i32) -> i32 or E1 { print("f"); fail one }
    act g(e: E1) -> i32 or E2 { print("g"); fail two }
    act h(first: E1, second: E2) -> i32 { return -7 }
    act main -> i32 {
        print(f(0) or { *first -> g(first) or { *second -> h(first, second) } })
        print(f(0) or { *e -> g(e) or -5 })
        print(f(0) or { *err: E1 -> -6 })
        return 0
    }
    """ expect "f\ng\n-7\nf\ng\n-5\nf\n-6\n"

    // 带参块的纪律:只接受一个参数;类型标注须与错误类型一致;显式命名后不再隐式绑定 e。
    @Test
    fun namedErrorBindingRules() {
        this run """
        variant E1 {one}
        act f() -> i32 or E1 { fail one }
        act main -> i32 { print(f() or { *a, b -> 0 }); return 0 }
        """ compile "只接受一个参数"
        this run """
        variant E1 {one}
        variant E2 {two}
        act f() -> i32 or E1 { fail one }
        act main -> i32 { print(f() or { *err: E2 -> 0 }); return 0 }
        """ compile "不是当前错误类型"
        this run """
        variant E1 {one}
        act f() -> i32 or E1 { fail one }
        act main -> i32 { print(f() or { *err -> e }); return 0 }
        """ compile "未定义的名字 e"
    }

    // 过滤处理块:带类型标注的参数只处理这几种错误,其余重抛给右边的下一环;链的错误类型随处理收窄
    // (fun load 的返回类型只剩 Ps,无需兜底)。
    @Test
    fun typedHandlerBlocksFilterErrors() = this run """
    variant Io {eof}
    variant Ps {bad}
    fun fetch(n: i32) -> i32 or (Io | Ps) {
        if n == 0 { fail eof }
        if n < 0 { fail bad }
        return n
    }
    fun load(n: i32) -> i32 or Ps { return fetch(n) or { *e: Io -> -1 } }
    fun loadAll(n: i32) -> i32 { return fetch(n) or { *e: Io -> -1 } or { *e: Ps -> -2 } }
    act main -> i32 {
        // 末尾的兜底已不可达(两种错误都被处理):可调 lint(默认 Warning),结果照常。
        print(fetch(5) or { *e: Io -> -1 } or { *e: Ps -> -2 } or -3)
        print(fetch(0) or { *e: Io -> -1 } or { *e: Ps -> -2 } or -3)
        print(fetch(-1) or { *e: Io -> -1 } or { *e: Ps -> -2 } or -3)
        print(load(5) or -9)
        print(load(0) or -9)
        print(load(-1) or -9)
        print(loadAll(5))
        print(loadAll(0))
        print(loadAll(-1))
        return 0
    }
    """ expect "5\n-1\n-2\n5\n-1\n-9\n5\n-1\n-2\n"

    // 标注子联合一次处理几种;块内参数的类型是标注;重抛的是原来的错误值,余下的环照常可接。
    @Test
    fun typedHandlerWithUnionAnnotation() = this run """
    variant A {a1}
    variant B {b1}
    variant C {c1}
    fun f(n: i32) -> i32 or (A | B | C) {
        if n == 0 { fail a1 }
        if n == 1 { fail b1 }
        if n == 2 { fail c1 }
        return n
    }
    fun code(e: (A | B)) -> i32 {
        return match e {
            x: A => match x { a1 => -10 }
            y: B => match y { b1 => -20 }
        }
    }
    fun onlyC(n: i32) -> i32 or C { return f(n) or { *e: (A | B) -> code(e) } }
    act main -> i32 {
        print(onlyC(7) or -9)
        print(onlyC(0) or -9)
        print(onlyC(1) or -9)
        print(onlyC(2) or match e { c1 => -30 })
        print(f(0) or { *e: (B | C) -> -5 } or match e { a1 => -40 })
        // 只处理某几种、其余走兜底:兜底只在未处理的错误上生效。
        print(f(1) or { *e: (A | B) -> -5 } or -6)
        print(f(2) or { *e: (A | B) -> -5 } or -6)
        return 0
    }
    """ expect "7\n-10\n-20\n-30\n-40\n-5\n-6\n"

    // 过滤处理块的纪律:标注须是当前(到达本块的)错误类型的子集;错误已被全部处理后再接 or 是
    // 不可达的尾巴——可调 lint(TYP-004,默认 Warning),调到 Error 即拦截。
    @Test
    fun typedHandlerRules() {
        this run """
        variant Io {eof}
        variant Ps {bad}
        act f() -> i32 or Io { fail eof }
        act main -> i32 { print(f() or { *e: Ps -> 0 }); return 0 }
        """ compile "不是当前错误类型"
        this run """
        variant Io {eof}
        variant Ps {bad}
        act f() -> i32 or (Io | Ps) { fail eof }
        act main -> i32 { print(f() or { *e: Io -> 0 } or { *e: Io -> 1 }); return 0 }
        """ compile "不是当前错误类型"
        val dead = """
            variant Io {eof}
            variant Ps {bad}
            act f() -> i32 or (Io | Ps) { fail eof }
            act main -> i32 {
                print(f() or { *e: Io -> 0 } or { *e: Ps -> 1 } or -1)
                print(f() or { *e -> 2 } or -1)
                return 0
            }
        """.trimIndent()
        val warned = Compiler()
        warned.emitLlvm(dead)
        assertEquals(2, warned.warnings.count { it.code == "TYP-004" }, warned.warnings.joinToString { it.message })
        val strict = LintSettings(mapOf("unreachable-or-tail" to LintLevel.Error))
        val err = assertFailsWith<CompileError> { Compiler(lint = strict).emitLlvm(dead) }
        assertTrue(err.diagnostics.count { it.code == "TYP-004" } == 2, err.message)
        this run dead expect "0\n2\n"
    }

    // 长链:过滤块、链站(接住到此为止的错误并换成自己的错误)、再过滤、兜底——沿链一路向右。
    @Test
    fun longChainMixesFiltersStationsAndFallback() = this run """
    variant Io {eof}
    variant Ps {bad}
    variant Other {oops}
    fun fetch(n: i32) -> i32 or (Io | Ps | Other) {
        if n == 0 { fail eof }
        if n < 5 { fail bad }
        return n
    }
    fun retry(n: i32) -> i32 or (Ps | Other) {
        if n < 3 { fail oops }
        if n < 5 { fail bad }
        return n
    }
    fun handle(n: i32) -> i32 {
        return fetch(n) or { *e: Io -> -1 } or retry(n) or { *e: Ps -> -2 } or -3
    }
    act main -> i32 {
        print(handle(7))
        print(handle(0))
        print(handle(9))
        print(handle(4))
        print(handle(1))
        return 0
    }
    """ expect "7\n-1\n9\n-2\n-3\n"
}
