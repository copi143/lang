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
 * 联合类型 `(A | B | C)`:以类型为构造器的匿名 variant。必须带括号;成员唯一、嵌套自动展平、
 * 顺序无关;成员类型的值(及子联合的值)在期望联合处隐式加宽——编译期伪整型须有唯一物化
 * 路径;match 用带类型的绑定 `n: T` 按成员类型拆。表示同 variant,布局/所有权/穷尽性复用。
 */
class UnionTypeTest : LumosTest() {
    // (IoErr 是内建错误类型名,这里用 Io/Ps 避开。)
    private val src = """
        variant Io {eof, timeout}
        variant Ps {bad, trailing}
        fun read(n: i32) -> string or Io {
            if n < 0 { fail eof }
            return "text"
        }
        fun parse(s: string, n: i32) -> i32 or Ps {
            if n == 0 { fail bad }
            return n
        }
    """.trimIndent()

    // 成员值隐式加宽;match 按成员类型拆(绑定/通配),穷尽。
    @Test
    fun unionValuesWidenAndMatchByType() = this run """
    fun show(v: (i32 | string)) -> i32 {
        return match v {
            n: i32 => n * 10
            _: string => 1
        }
    }
    act main -> i32 {
        val a: (i32 | string) = 3
        val b: (i32 | string) = "hi"
        print(show(a))
        print(show(b))
        print(show(7))
        print(show("x"))
        return 0
    }
    """ expect "30\n1\n70\n1\n"

    // 顺序无关:(A | B) 与 (B | A) 同一类型;嵌套自动展平;子联合的值加宽到超联合。
    @Test
    fun orderInsensitiveFlattenedAndSubUnionWidens() = this run """
    act main -> i32 {
        val a: (i32 | string) = 3
        val b: (string | i32) = a
        val c: ((bool | i32) | string) = b
        val d: (bool | string | i32) = "s"
        print(match c {
            n: i32 => n
            _: string => 0
            _: bool => 0
        })
        print(match d {
            _: i32 => 0
            s: string => len(s)
            _: bool => 0
        })
        return 0
    }
    """ expect "3\n1\n"

    // 函数返回联合;return 位的值自动加宽。
    @Test
    fun functionsMayReturnUnions() = this run """
    fun pick(n: i32) -> (i32 | string) {
        if n > 0 { return n }
        return "none"
    }
    act main -> i32 {
        print(match pick(4) {
            n: i32 => n
            s: string => len(s)
        })
        print(match pick(-1) {
            n: i32 => n
            s: string => len(s)
        })
        return 0
    }
    """ expect "4\n4\n"

    // 伪整型:恰好一个整型成员时物化到该成员;整型成员不唯一时点名,并按值给出修正提示。
    @Test
    fun pseudoIntNeedsUniqueMaterializationPath() {
        this run """
        act main -> i32 {
            val a: (i32 | string) = 123
            print(match a {
                n: i32 => n
                _: string => 0
            })
            return 0
        }
        """ expect "123\n"
        val both = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main -> i32 { val a: (i32 | i64) = 123; return 0 }")
        }
        assertTrue(both.diagnostics.any { "没有唯一的物化路径" in it.message }, both.message)
        assertTrue(both.diagnostics.any { "按值域仍不唯一" in it.message }, both.message)
        val byValue = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main -> i32 { val a: (i8 | i64) = 300; return 0 }")
        }
        assertTrue(byValue.diagnostics.any { "按值只有 i64 放得下,可写 300'i64" in it.message }, byValue.message)
        val none = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main -> i32 { val a: (i8 | i16) = 70000; return 0 }")
        }
        assertTrue(none.diagnostics.any { "超出所有整型成员的值域" in it.message }, none.message)
        this run """
        act main -> i32 {
            val a: (i8 | i64) = 300'i64
            print(match a {
                n: i64 => n
                _: i8 => 0'i64
            })
            return 0
        }
        """ expect "300\n"
    }

    // 错误类型联合 + fun 自动传播:成员错误类型的调用直接传播,失败值加宽成联合成员。
    @Test
    fun autoPropagationWidensIntoErrorUnion() = this run """
    $src
    fun load(n: i32) -> i32 or (Io | Ps) {
        val s = read(n)
        return parse(s, n)
    }
    act main -> i32 {
        print(load(3) or -1)
        print(load(-3) or match e {
            x: Io => match x { eof => -2 timeout => -3 }
            y: Ps => match y { bad => -4 trailing => -5 }
        })
        print(load(0) or match e {
            _: Io => -2
            y: Ps => match y { bad => -4 trailing => -5 }
        })
        return 0
    }
    """ expect "3\n-2\n-4\n"

    // 显式 or fail / fail 值同样加宽。
    @Test
    fun orFailAndFailValueWiden() = this run """
    $src
    fun loadA(n: i32) -> i32 or (Io | Ps) {
        val s = read(n) or fail
        return parse(s, n) or fail
    }
    fun loadB(n: i32) -> i32 or (Io | Ps) {
        if n < 0 { fail timeout }
        return n
    }
    act main -> i32 {
        print(loadA(3) or -1)
        print(loadA(-3) or match e { x: Io => match x { eof => -2 timeout => -3 } _: Ps => -9 })
        print(loadA(0) or match e { _: Io => -9 y: Ps => match y { bad => -4 trailing => -5 } })
        print(loadB(-1) or match e { x: Io => match x { eof => -2 timeout => -3 } _: Ps => -9 })
        return 0
    }
    """ expect "3\n-2\n-4\n-3\n"

    // 链尾两站错误类型不同:结果是 T or (E1 | E2),未处理的错误继续向右(act 原样透传;
    // fun 里站的失败按自动传播规则加宽传出——殊途同归)。
    @Test
    fun chainTailWithDifferentErrorTypesYieldsUnion() = this run """
    variant E1 {one}
    variant E2 {two}
    fun a(n: i32) -> i32 or E1 {
        if n <= 0 { fail one }
        return n
    }
    fun b(n: i32) -> i32 or E2 {
        if n < 0 { fail two }
        return n + 10
    }
    fun inFun(n: i32) -> i32 or (E1 | E2) { return a(n) or b(n) }
    act inAct(n: i32) -> i32 or (E1 | E2) { return a(n) or b(n) }
    act main -> i32 {
        print(inFun(5) or -1)
        print(inFun(0) or -1)
        print(inFun(-5) or match e {
            _: E1 => -2
            y: E2 => match y { two => -4 }
        })
        print(inAct(5) or -1)
        print(inAct(0) or -1)
        print(inAct(-5) or match e {
            x: E1 => match x { one => -2 }
            _: E2 => -4
        })
        return 0
    }
    """ expect "5\n10\n-4\n5\n10\n-4\n"

    // lambda 字面量给联合:恰好一个函数类型成员时按它物化(多个则点名);期望返回联合时
    // leave 的成员值加宽(与具名函数的 return 同律)。
    @Test
    fun lambdasWidenIntoUnions() {
        this run """
        fun apply(v: (i32 | fun(i32) -> i32), n: i32) -> i32 {
            return match v {
                x: i32 => x
                f: fun(i32) -> i32 => f(n)
            }
        }
        act main -> i32 {
            print(apply(7, 0))
            print(apply(lambda { *n: i32 -> n * 2 }, 21))
            val h: fun(i32) -> (i32 | string) = lambda { *n: i32 ->
                if n > 0 { leave n }
                leave "neg"
            }
            print(match h(1) {
                n: i32 => n
                _: string => -1
            })
            print(match h(-1) {
                _: i32 => -1
                s: string => len(s)
            })
            return 0
        }
        """ expect "7\n42\n1\n3\n"
        this run """
        act main -> i32 {
            val f: (fun(i32) -> i32 | fun(i32) -> i64) = lambda { *n: i32 -> n }
            return 0
        }
        """ compile "lambda 的类型没有唯一的物化路径"
    }

    // 复合成员(数组/函数类型/struct)与跨函数同形联合同型;def 求值与泛型推断照常。
    @Test
    fun compoundMembersDefAndGenerics() = this run """
    struct P { x: i32 }
    def sign(v: (i32 | string)) -> i32 = match v {
        n: i32 => n
        _: string => 0
    }
    fun id[T](x: T) -> T { return x }
    fun f(v: (P | [i32] | fun(i32) -> i32)) -> i32 {
        return match v {
            _: P => 1
            xs: [i32] => xs[0]
            g: fun(i32) -> i32 => g(3)
        }
    }
    fun g(v: ([i32] | fun(i32) -> i32 | P)) -> i32 { return f(v) }
    act main -> i32 {
        print(sign(7))
        print(sign("x"))
        val a: (i32 | string) = 9
        print(match id(a) {
            n: i32 => n
            _: string => 0
        })
        print(g(P#{ x: 9 }))
        print(g(array(2)))
        print(g(lambda { *n: i32 -> n * 2 }))
        return 0
    }
    """ expect "7\n0\n9\n1\n0\n6\n"

    // 错误侧的子联合加宽:T or (A | B) 的失败值可以给 T or (A | B | C)——
    // 自动传播、or fail、显式链的返回位同律。
    @Test
    fun subUnionErrorsWiden() = this run """
    variant A {a1}
    variant B {b1}
    variant C {c1}
    fun ab(n: i32) -> i32 or (A | B) {
        if n == 0 { fail a1 }
        if n < 0 { fail b1 }
        return n
    }
    fun auto(n: i32) -> i32 or (A | B | C) {
        val x = ab(n)
        return x + 1
    }
    fun rethrow(n: i32) -> i32 or (A | B | C) { return ab(n) or fail }
    fun chain(n: i32) -> i32 or (A | B | C) { return ab(n) or ab(n + 1) }
    act main -> i32 {
        print(auto(5) or -1)
        print(auto(0) or match e {
            x: A => match x { a1 => -2 }
            _: B => -9
            _: C => -9
        })
        print(auto(-1) or match e {
            _: A => -9
            y: B => match y { b1 => -3 }
            _: C => -9
        })
        print(rethrow(5) or -1)
        print(rethrow(0) or match e {
            x: A => match x { a1 => -2 }
            _: B => -9
            _: C => -9
        })
        print(chain(5) or -1)
        print(chain(-2) or match e {
            _: A => -9
            y: B => match y { b1 => -3 }
            _: C => -9
        })
        return 0
    }
    """ expect "6\n-2\n-3\n5\n-2\n5\n-3\n"

    private fun lint(level: LintLevel) = LintSettings(mapOf("duplicate-union-member" to level))

    // 错误侧加宽:T or E1 的值在期望 T or (E1 | E2) 处直接合法——return 位,以及 as Result
    // (链值经 as Result 保存/传参时按期望加宽)。
    @Test
    fun errSideWidensAtExpectedPositions() = this run """
    variant E1 {one}
    variant E2 {two}
    fun a(n: i32) -> i32 or E1 {
        if n <= 0 { fail one }
        return n
    }
    fun chain(n: i32) -> i32 or (E1 | E2) { return a(n) or a(n + 1) }
    fun stored(n: i32) -> i32 or (E1 | E2) {
        val r = (a(n) or a(n + 1)) as Result
        return r
    }
    // 参数位按既有规则写 Result[T, E](E 可以是联合);T or E1 的实参自动加宽。
    fun take(r: Result[i32, (E1 | E2)]) -> i32 { return r or -7 }
    act main -> i32 {
        print(chain(5) or -1)
        print(chain(0) or -1)
        print(chain(-5) or match e {
            x: E1 => match x { one => -2 }
            _: E2 => -3
        })
        print(stored(5) or -1)
        print(stored(-5) or -1)
        print(take((a(5) or a(6)) as Result))
        print(take((a(-5) or a(-6)) as Result))
        return 0
    }
    """ expect "5\n1\n-2\n5\n-1\n5\n-7\n"

    // 联合值的存储与传递:参数、var 重赋值、数组元素、struct 字段。
    @Test
    fun unionsInStoragePositions() = this run """
    struct Box { v: (i32 | string) }
    fun twice(v: (i32 | string)) -> i32 {
        return match v {
            n: i32 => n * 2
            _: string => -1
        }
    }
    act main -> i32 {
        var u: (i32 | string) = 1
        print(twice(u))
        u = "swap"
        print(twice(u))
        val xs: [(i32 | string), 2] = #[5, "x"]
        print(twice(xs[0]))
        print(twice(xs[1]))
        val b = Box#{ v: 9 }
        print(twice(b.v))
        return 0
    }
    """ expect "2\n-1\n10\n-1\n18\n"

    // 顶层 or 模式里的带类型绑定(不绑定);守卫可用绑定。
    @Test
    fun typedBindersInOrPatternsAndGuards() = this run """
    fun kind(v: (i32 | string | bool)) -> i32 {
        return match v {
            n: i32 if n > 0 => 1
            _: i32 => 2
            _: string | _: bool => 3
        }
    }
    act main -> i32 {
        val xs: [(i32 | string | bool), 4] = #[5, -5, "x", true]
        print(kind(xs[0]))
        print(kind(xs[1]))
        print(kind(xs[2]))
        print(kind(xs[3]))
        return 0
    }
    """ expect "1\n2\n3\n3\n"

    // 重复成员:可调 lint(默认 Warning),去重后照常成立。
    @Test
    fun duplicateMembersAreLintedAndDeduped() {
        val c = Compiler(lint = lint(LintLevel.Warning))
        c.emitLlvm("act main -> i32 { val a: (i32 | string | i32) = 1; print(match a { n: i32 => n _: string => 0 }); return 0 }")
        assertEquals(1, c.warnings.count { it.code == "TYP-003" }, c.warnings.joinToString { it.message })
        val out = runProgram(
            "act main -> i32 { val a: ((i32 | string) | i32) = 1; print(match a { n: i32 => n _: string => 0 }); return 0 }",
            lint = lint(LintLevel.Ignore),
        )
        assertEquals("1\n", out)
        // (A | A):去重后不成联合,类型退化为 A。
        val single = Compiler(lint = lint(LintLevel.Warning))
        single.emitLlvm("act main -> i32 { val a: (i32 | i32) = 1; print(a + 1); return 0 }")
        assertEquals(
            1,
            single.warnings.count { it.code == "TYP-003" && "只剩一个成员" in it.message },
            single.warnings.joinToString { it.message },
        )
    }

    // match 必须覆盖联合的全部成员(scrutinee 的成员未知时)。
    @Test
    fun matchOnUnionMustBeExhaustive() {
        this run """
        fun show(v: (i32 | string)) -> i32 {
            return match v { n: i32 => n }
        }
        act main -> i32 { return 0 }
        """ compile "穷尽"
    }

    // as (A | B):第一版只保证能解析。
    @Test
    fun castToUnionIsParseOnly() {
        this run """
        act main -> i32 {
            val a = 1 as (i32 | string)
            return 0
        }
        """ compile "as 联合类型的转换第一版未实现"
    }

    // 成员限制:类型参数、Result 不在其中;成员里不出现 or;非联合 scrutinee 不接受带类型的绑定。
    @Test
    fun memberRestrictions() {
        this run """
        fun f[T](x: T) -> (T | i32) { return 1 }
        act main -> i32 { return 0 }
        """ compile "联合的成员不能是类型参数"
        this run """
        $src
        fun f() -> (Result[i32, Io] | string) { return "x" }
        act main -> i32 { return 0 }
        """ compile "联合成员不能是 Result"
        this run """
        act main -> i32 {
            val n = 3
            print(match n { x: i32 => x })
            return 0
        }
        """ compile "带类型的绑定只能用于联合类型的值"
        this run """
        act main -> i32 {
            val a: (i32 | string) = 1
            print(match a { x: bool => 0 })
            return 0
        }
        """ compile "没有类型为 bool 的成员"
        // 成员里不写 or:(i32 or Io | string) 是语法错误——or 只在返回位的 T or E 里。
        this run """
        $src
        fun f() -> (i32 or Io | string) { return "x" }
        act main -> i32 { return 0 }
        """ compile "mismatched input '|'"
    }
}
