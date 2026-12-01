package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.Tag

/**
 * def 双路径差分测试：同一 def 函数、同一输入——
 * 常量实参 → CoreEval 编译期解释折叠；
 * 经 fun id[T] 转手的实参 → 非常量，调用保留，def 走 LLVM 编译后运行时执行。
 * 两条路径的输出必须逐对相等：解释器与代码生成任一边算错都会暴露。
 * 给定期望值的用例同时锚定「一致且正确」，防止两边同错。
 */
@Tag("heavy") // 重型:默认 test 排除,由 heavyTest 目标执行
class DefDifferentialTest : LumosTest() {

    /** (常量调用, 运行时调用, 可选期望值)。 */
    private data class Case(val constCall: String, val runtimeCall: String, val expect: String? = null)

    private fun diff(defs: String, vararg cases: Case) {
        val body = cases.joinToString("\n") { c ->
            "print(${c.constCall})\nprint(${c.runtimeCall})"
        }
        val src = """
            |$defs
            |fun id[T](x: T) -> T = x
            |act main() -> i32 {
            |$body
            |    return 0
            |}
        """.trimMargin()
        val lines = runProgram(src).split("\n")
        cases.forEachIndexed { i, c ->
            val ct = lines[2 * i]
            val rt = lines[2 * i + 1]
            assertEquals(ct, rt, "路径分叉：${c.constCall} vs ${c.runtimeCall}")
            c.expect?.let { assertEquals(it, ct, "与期望不符：${c.constCall}") }
        }
    }

    /** bool 结果的便捷构造：以 1/0 输出。 */
    private fun boolCase(constCall: String, runtimeCall: String, expect: String) =
        Case("if $constCall { 1 } else { 0 }", "if $runtimeCall { 1 } else { 0 }", expect)

    @Test
    fun intArithAndWraparound() {
        diff(
            """
            def add8(x: i8, y: i8) -> i8 { return x + y }
            def subU8(x: u8, y: u8) -> u8 { return x - y }
            def add16(x: i16, y: i16) -> i16 { return x + y }
            def mul64(x: i64, y: i64) -> i64 { return x * y }
            def div32(x: i32, y: i32) -> i32 { return x / y }
            def mod32(x: i32, y: i32) -> i32 { return x % y }
            def divU8(x: u8, y: u8) -> u8 { return x / y }
            """.trimIndent(),
            Case("add8(100'i8, 100'i8)", "add8(id(100'i8), id(100'i8))", "-56"),
            Case("subU8(0'u8, 1'u8)", "subU8(id(0'u8), id(1'u8))", "255"),
            Case("add16(30000'i16, 30000'i16)", "add16(id(30000'i16), id(30000'i16))", "-5536"),
            Case("mul64(1000000000'i64, 1000000000'i64)", "mul64(id(1000000000'i64), id(1000000000'i64))", "1000000000000000000"),
            Case("div32(0 - 7, 2)", "div32(id(0) - id(7), id(2))", "-3"),
            Case("div32(7, 0 - 2)", "div32(id(7), id(0) - id(2))", "-3"),
            Case("mod32(0 - 7, 2)", "mod32(id(0) - id(7), id(2))", "-1"),
            Case("mod32(7, 0 - 2)", "mod32(id(7), id(0) - id(2))", "1"),
            Case("divU8(255'u8, 2'u8)", "divU8(id(255'u8), id(2'u8))", "127"),
        )
    }

    @Test
    fun bitwiseAndShift() {
        diff(
            """
            def band(x: u8, y: u8) -> u8 { return x & y }
            def bor(x: u8, y: u8) -> u8 { return x | y }
            def bxor(x: u8, y: u8) -> u8 { return x ^ y }
            def shl64(x: i64, n: i32) -> i64 { return x << n }
            def shrS(x: i32, n: i32) -> i32 { return x >> n }
            def shrU(x: u8, n: i32) -> u8 { return x >> n }
            """.trimIndent(),
            Case("band(12'u8, 10'u8)", "band(id(12'u8), id(10'u8))", "8"),
            Case("bor(12'u8, 10'u8)", "bor(id(12'u8), id(10'u8))", "14"),
            Case("bxor(12'u8, 10'u8)", "bxor(id(12'u8), id(10'u8))", "6"),
            Case("shl64(1'i64, 40)", "shl64(id(1'i64), id(40))", "1099511627776"),
            Case("shrS(0 - 16, 2)", "shrS(id(0) - id(16), id(2))", "-4"),
            Case("shrU(240'u8, 2)", "shrU(id(240'u8), id(2))", "60"),
        )
    }

    @Test
    fun comparisonsAcrossTypes() {
        diff(
            """
            def ltS(x: i32, y: i32) -> bool { return x < y }
            def ltU(x: u64, y: u64) -> bool { return x < y }
            def geF(x: f64, y: f64) -> bool { return x >= y }
            def eqC(x: char, y: char) -> bool { return x == y }
            def neB(x: bool, y: bool) -> bool { return x != y }
            """.trimIndent(),
            // 无符号序:回绕后的 u64 大值 > 小值(回归点,见 DefEvalTest)
            boolCase("ltU(5'u64 - 10'u64, 1'u64)", "ltU(id(5'u64) - id(10'u64), id(1'u64))", "0"),
            boolCase("ltS(0 - 1, 1)", "ltS(id(0) - id(1), id(1))", "1"),
            // 相等边界:严格/非严格比较的分界点(曾变异体 Lt->c<=0 在此形态下可逃过)
            boolCase("ltS(5, 5)", "ltS(id(5), id(5))", "0"),
            boolCase("geF(2.5, 2.5)", "geF(id(2.5), id(2.5))", "1"),
            boolCase("geF(1.5, 2.5)", "geF(id(1.5), id(2.5))", "0"),
            boolCase("eqC('中, '中)", "eqC(id('中), id('中))", "1"),
            boolCase("eqC('a, 'b)", "eqC(id('a), id('b))", "0"),
            boolCase("neB(true, false)", "neB(id(true), id(false))", "1"),
        )
    }

    @Test
    fun floatOps() {
        diff(
            """
            def fadd(x: f64, y: f64) -> f64 { return x + y }
            def fdiv(x: f64, y: f64) -> f64 { return x / y }
            def fneg(x: f64) -> f64 { return 0.0 - x }
            def fmix(x: f64) -> f64 { return (x * 2.0 + 1.0) / 4.0 }
            """.trimIndent(),
            Case("fadd(0.1, 0.2)", "fadd(id(0.1), id(0.2))"),
            Case("fdiv(7.0, 2.0)", "fdiv(id(7.0), id(2.0))", "3.5"),
            Case("fneg(2.5)", "fneg(id(2.5))", "-2.5"),
            Case("fmix(5.0)", "fmix(id(5.0))", "2.75"),
        )
    }

    @Test
    fun casts() {
        diff(
            """
            def narrow(x: i32) -> i8 { return x to i8 }
            def widen(x: u8) -> i64 { return x as i64 }
            def toF(x: i32) -> f64 { return x as f64 }
            def toI(x: f64) -> i32 { return x to i32 }
            """.trimIndent(),
            Case("narrow(300)", "narrow(id(300))", "44"),
            Case("narrow(0 - 1)", "narrow(id(0) - id(1))", "-1"),
            Case("widen(255'u8)", "widen(id(255'u8))", "255"),
            Case("toF(42)", "toF(id(42))", "42"),
            Case("toI(2.75)", "toI(id(2.75))", "2"),
            Case("toI(0.0 - 2.75)", "toI(id(0.0) - id(2.75))", "-2"),
        )
    }

    @Test
    fun stringBuiltins() {
        diff(
            """
            def cat(a: string, b: string) -> string { return a + b }
            def length(s: string) -> i32 { return len(s) }
            def findAt(s: string, sub: string) -> i32 { return find(s, sub) }
            def has(s: string, sub: string) -> bool { return contains(s, sub) }
            def sw(s: string, p: string) -> bool { return starts_with(s, p) }
            def ew(s: string, p: string) -> bool { return ends_with(s, p) }
            def up(s: string) -> string { return upper(s) }
            def lo(s: string) -> string { return lower(s) }
            def tr(s: string) -> string { return trim(s) }
            def sub(s: string, start: i32, n: i32) -> string { return substr(s, start, n) }
            """.trimIndent(),
            Case("""cat("hello, ", "world")""", """cat(id("hello, "), id("world"))""", "hello, world"),
            Case("""length("😀中")""", """length(id("😀中"))""", "2"),
            Case("""find("hello", "llo")""", """find(id("hello"), id("llo"))""", "2"),
            Case("""find("😀中abc", "中a")""", """find(id("😀中abc"), id("中a"))""", "1"),
            boolCase("""has("hello", "ell")""", """has(id("hello"), id("ell"))""", "1"),
            boolCase("""has("hello", "xyz")""", """has(id("hello"), id("xyz"))""", "0"),
            boolCase("""sw("hello", "he")""", """sw(id("hello"), id("he"))""", "1"),
            boolCase("""ew("hello", "lo")""", """ew(id("hello"), id("lo"))""", "1"),
            Case("""up("Hey1中")""", """up(id("Hey1中"))""", "HEY1中"),
            Case("""lo("HeY1中")""", """lo(id("HeY1中"))""", "hey1中"),
            Case("""tr("  ab  ")""", """tr(id("  ab  "))""", "ab"),
            Case("""sub("hello", 1, 3)""", """sub(id("hello"), id(1), id(3))""", "ell"),
        )
    }

    @Test
    fun charBuiltinsAndStringIndex() {
        diff(
            """
            def cp(c: char) -> i32 { return codepoint(c) }
            def mk(n: i32) -> char { return chr(n) }
            def ascii(c: char) -> bool { return is_ascii(c) }
            def show(c: char) -> string { return str(c) }
            def at(s: string, i: i32) -> char { return s[i] }
            """.trimIndent(),
            Case("cp('A)", "cp(id('A))", "65"),
            Case("cp('中)", "cp(id('中))", "20013"),
            Case("mk(20013)", "mk(id(20013))", "中"),
            boolCase("ascii('中)", "ascii(id('中))", "0"),
            boolCase("ascii('z)", "ascii(id('z))", "1"),
            Case("show('中)", "show(id('中))", "中"),
            // 码点序下标(与 rt_str_at 一致;非码点字符是分歧高发点)
            Case("""at("😀中x", 0)""", """at(id("😀中x"), id(0))""", "😀"),
            Case("""at("😀中x", 1)""", """at(id("😀中x"), id(1))""", "中"),
            Case("""at("😀中x", 2)""", """at(id("😀中x"), id(2))""", "x"),
        )
    }

    @Test
    fun arrayOps() {
        diff(
            """
            def pick(xs: []i32, i: i32) -> i32 { return xs[i] }
            def count(xs: []i32) -> i32 { return len(xs) }
            def join(a: []i32, b: []i32) -> i32 { return len(concat(a, b)) }
            def cut(xs: []i32, start: i32, n: i32) -> i32 { return slice(xs, start, n)[0] }
            def sum3(xs: []i32) -> i32 { return xs[0] + xs[1] + xs[2] }
            """.trimIndent(),
            Case("pick(#[7, 8, 9], 1)", "pick(id(#[7, 8, 9]), id(1))", "8"),
            Case("count(#[1, 2, 3, 4])", "count(id(#[1, 2, 3, 4]))", "4"),
            Case("join(#[1, 2], #[3, 4, 5])", "join(id(#[1, 2]), id(#[3, 4, 5]))", "5"),
            Case("cut(#[10, 20, 30, 40], 1, 2)", "cut(id(#[10, 20, 30, 40]), id(1), id(2))", "20"),
            Case("sum3(#[1, 2, 3])", "sum3(id(#[1, 2, 3]))", "6"),
        )
    }

    @Test
    fun controlFlow() {
        diff(
            """
            def classify(n: i32) -> i32 {
                if n < 0 { return 0 - 1 }
                if n == 0 { return 0 }
                return 1
            }
            def sumTo(n: i32) -> i32 {
                var s = 0
                for i in 0..n { s = s + i }
                return s
            }
            def sumSkip(n: i32) -> i32 {
                var s = 0
                var i = 0
                while i < n {
                    i = i + 1
                    if i % 2 == 0 { continue }
                    if i > 7 { break }
                    s = s + i
                }
                return s
            }
            def sumArr(xs: []i32) -> i32 {
                var s = 0
                for x in xs { s = s + x }
                return s
            }
            def countStr(s: string) -> i32 {
                var n = 0
                for ch in s { n = n + 1 }
                return n
            }
            def fib(n: i32) -> i32 {
                if n < 2 { return n }
                return fib(n - 1) + fib(n - 2)
            }
            """.trimIndent(),
            Case("classify(0 - 5)", "classify(id(0) - id(5))", "-1"),
            Case("classify(0)", "classify(id(0))", "0"),
            Case("classify(9)", "classify(id(9))", "1"),
            Case("sumTo(100)", "sumTo(id(100))", "4950"),
            Case("sumSkip(10)", "sumSkip(id(10))", "16"),
            Case("sumArr(#[3, 1, 4, 1, 5])", "sumArr(id(#[3, 1, 4, 1, 5]))", "14"),
            Case("""countStr("😀中abc")""", """countStr(id("😀中abc"))""", "5"),
            Case("fib(15)", "fib(id(15))", "610"),
        )
    }

    @Test
    fun matchPatterns() {
        diff(
            """
            def cls(n: i32) -> i32 = match n {
                0 => 0
                1 | 2 => 10
                3..6 => 20
                _ => 30
            }
            def flag(b: bool) -> string = match b {
                true => "yes"
                _ => "no"
            }
            def grade(c: char) -> i32 = match c {
                'a => 7
                'b | 'c => 8
                _ => 9
            }
            """.trimIndent(),
            Case("cls(0)", "cls(id(0))", "0"),
            Case("cls(2)", "cls(id(2))", "10"),
            Case("cls(4)", "cls(id(4))", "20"),
            Case("cls(99)", "cls(id(99))", "30"),
            Case("flag(true)", "flag(id(true))", "yes"),
            Case("flag(false)", "flag(id(false))", "no"),
            Case("grade('a)", "grade(id('a))", "7"),
            Case("grade('c)", "grade(id('c))", "8"),
            Case("grade('z)", "grade(id('z))", "9"),
        )
    }

    @Test
    fun scopingAssignmentAndDefChains() {
        diff(
            """
            val Base: i32 = 40
            def inner(x: i32) -> i32 {
                val x2 = x * 2
                var acc = Base
                acc = acc + x2
                return acc
            }
            def outer(x: i32) -> i32 { return inner(x) + inner(x + 1) }
            def shadowed(x: i32) -> i32 {
                val y = 1
                if x > 0 {
                    val y = 2
                    return y
                }
                return y
            }
            """.trimIndent(),
            Case("inner(1)", "inner(id(1))", "42"),
            Case("outer(1)", "outer(id(1))", "86"),
            Case("shadowed(5)", "shadowed(id(5))", "2"),
            Case("shadowed(0 - 5)", "shadowed(id(0) - id(5))", "1"),
        )
    }
}
