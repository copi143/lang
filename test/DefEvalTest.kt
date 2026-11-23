package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * def 的完整编译期求值(Core 层 CoreEval):
 * 常量表达式/常量链/def 函数(含递归与 if)在编译期解释执行，调用点与引用点
 * 替换为字面量；失败(除零/递归过深/非常量引用/宽度越界)转带位置的诊断;
 * def 定义即求值(eager),未引用的 def 错误不被掩盖。
 */
class DefEvalTest : LumosTest() {

    @Test
    fun unsignedWraparoundComparesLikeRuntime() {
        // 回归:u64 回绕值以 Long 位模式承载，编译期比较必须按无符号序,
        // 与运行时 Ugt 一致(否则 def 折叠出与运行时相反的 bool)。
        runs(
            """
            def big() -> bool { return (5'u64 - 10'u64) > 1'u64 }
            def small() -> bool { return 1'u64 < 5'u64 }
            val X = big()
            val Y = small()
            act main -> i32 {
                print(if X { 1 } else { 0 })
                print(if Y { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "1\n1\n",
        )
    }

    @Test
    fun defStringLengthIsCodepointBased() {
        // 编译期 len 与运行时 rt_str_len 同为码点计数(非 UTF-16 单位数)。
        runs(
            """
            val N = len("😀中")
            val M = len("abc")
            act main -> i32 {
                print(N)
                print(M)
                return 0
            }
            """.trimIndent(),
            "2\n3\n",
        )
    }

    @Test
    fun constExpressionsAndChainsFold() {
        runs(
            """
            val N: i32 = 2 + 3 * 4
            val M: i32 = N * 2
            val B: bool = 3 > 2 && 1 <= 1
            act main -> i32 {
                print(N)
                print(M)
                print(if B { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "14\n28\n1\n",
        )
    }

    @Test
    fun defFunctionsFoldAtCallSites() {
        runs(
            """
            def add(x: i32, y: i32) -> i32 { return x + y }
            def twice(x: i32) -> i32 { return add(x, x) }
            def fib(n: i32) -> i32 {
                if n < 2 { return n }
                return fib(n - 1) + fib(n - 2)
            }
            act main -> i32 {
                print(add(3, 4))
                print(twice(21))
                print(fib(10))
                return 0
            }
            """.trimIndent(),
            "7\n42\n55\n",
        )
    }

    @Test
    fun bitwiseShiftAndWrapSemantics() {
        runs(
            """
            val A: i32 = (7 & 3) | 8 ^ 2
            val S: i32 = 1 << 4
            val W: u8 = 255'u8 + 1'u8
            act main -> i32 {
                print(A)
                print(S)
                print(W as i32)
                return 0
            }
            """.trimIndent(),
            "11\n16\n0\n",
        )
    }

    @Test
    fun noRuntimeCodeIsEmittedForDef() {
        // def 函数与 def 常量都不发射:LLVM 里没有 def 函数体,只剩折叠后的常量。
        val ir = Compiler().emitLlvm(
            """
            val N: i32 = 6 * 7
            def f(x: i32) -> i32 { return x + 1 }
            act main -> i32 { print(N) ; print(f(1)) ; return 0 }
            """.trimIndent(),
        )
        assertTrue(!ir.contains("def \"f") && !ir.contains("def.const"), ir)
    }

    @Test
    fun topLevelValInfersTypeAndChainsInOrder() {
        runs(
            """
            val A = 10
            val B = A * 3
            val C = 2.5
            def double(x: i32) -> i32 { return x * 2 }
            val D = double(B)
            act main -> i32 {
                print(A)
                print(B)
                print(C)
                print(D)
                return 0
            }
            """.trimIndent(),
            "10\n30\n2.5\n60\n",
        )
    }

    @Test
    fun topLevelVarAndDefConstantFormsAreRejected() {
        // 顶层只有 val 是编译期常量;var/mut 与旧 def 常量形式都是语法错误。
        assertDiagnostic(
            "var X: i32 = 1\nact main -> i32 { print(X) ; return 0 }",
            "mismatched input 'var'",
        )
        assertDiagnostic(
            "def N: i32 = 1\nact main -> i32 { print(N) ; return 0 }",
            "mismatched input ':'",
        )
    }

    @Test
    fun whileLoopsWithBreakAndContinueFold() {
        runs(
            """
            def sumTo(n: i32) -> i32 {
                var t = 0
                var i = 1
                while i <= n {
                    if i == 3 { i = i + 1 ; continue }
                    if i > 90 { break }
                    t = t + i
                    i = i + 1
                }
                return t
            }
            act main -> i32 { print(sumTo(100)) ; return 0 }
            """.trimIndent(),
            // 1..90 求和(4095)去掉 3(continue),>90 break:4092
            "4092\n",
        )
    }

    @Test
    fun matchExpressionsFold() {
        runs(
            """
            def classify(n: i32) -> string {
                return match n {
                    0 => "zero"
                    1 => "one"
                    _ => "many"
                }
            }
            act main -> i32 {
                print(classify(0))
                print(classify(7))
                return 0
            }
            """.trimIndent(),
            "zero\nmany\n",
        )
    }

    @Test
    fun stringAndArrayValuesFold() {
        runs(
            """
            def table() -> []i32 { return #[1 + 1, 2 * 3, 10 - 3] }
            val GREET = "hello" + ", " + "world"
            act main -> i32 {
                print(len(table()))
                print(table()[2])
                print(table()[0] + table()[1])
                print(GREET)
                print(len(GREET))
                return 0
            }
            """.trimIndent(),
            "3\n7\n8\nhello, world\n12\n",
        )
    }

    @Test
    fun runawayWhileIsBounded() {
        assertDiagnostic(
            "def spin() -> i32 {\n    var i = 0\n    while true { i = i + 1 }\n    return i\n}\nact main -> i32 { print(spin()) ; return 0 }",
            "def 求值循环超过",
        )
    }

    @Test
    fun unmatchedMatchArmIsReported() {
        assertDiagnostic(
            """
            def pick(n: i32) -> i32 {
                return match n {
                    1 => 10
                }
            }
            act main -> i32 { print(pick(2)) ; return 0 }
            """.trimIndent(),
            "def 求值：match 无匹配分支",
        )
    }

    @Test
    fun divisionByZeroIsReportedEvenWhenUnused() {
        // def 定义即求值:未被引用的 def 常量错误同样暴露。
        // 整型伪值在 Check 折叠层即报除零(早于 def 求值)。
        assertDiagnostic(
            "val X: i32 = 1 / 0\nact main -> i32 { return 0 }",
            "编译期除零",
        )
    }

    @Test
    fun excessiveRecursionIsBounded() {
        assertDiagnostic(
            "def f(n: i32) -> i32 { return f(n) }\nact main -> i32 { print(f(1)) ; return 0 }",
            "def 求值递归过深",
        )
    }

    @Test
    fun defCallsWithRuntimeArgumentsFallBackToRuntime() {
        // 双模式:常量实参编译期折叠;含运行时值的调用(fun/lambda/体内)按普通
        // 纯函数运行时调用——def 的纯度(只调 def、无副作用)由 Check 保证。
        runs(
            """
            val base: i32 = 100
            def scale(x: i32, k: i32) -> i32 { return x * k + base }
            fun pure(n: i32) -> i32 { return scale(n, 3) }
            act main -> i32 {
                val f = { n: i32 -> scale(n, 5) }
                print(pure(7))
                print(f(7))
                print(scale(2, 10))
                return 0
            }
            """.trimIndent(),
            "121\n135\n120\n",
        )
    }

    @Test
    fun referencedDefsAreEmittedAndUnreferencedAreDropped() {
        val ir = Compiler().emitLlvm(
            """
            def used(x: i32) -> i32 { return x + 1 }
            def unused(x: i32) -> i32 { return x * 100 }
            act main -> i32 { var a = 1 ; print(used(a)) ; return 0 }
            """.trimIndent(),
        )
        assertTrue(ir.contains("fn_used"), "被运行时引用的 def 应发射")
        assertTrue(!ir.contains("fn_unused"), "只被编译期消费的 def 不应发射")
    }

    @Test
    fun callingFunFromDefIsRejected() {
        assertDiagnostic(
            """
            fun g(x: i32) -> i32 { return x }
            def h() -> i32 { return g(1) }
            act main -> i32 { print(h()) ; return 0 }
            """.trimIndent(),
            "def 只能调用 def 函数",
        )
    }

    // ----- L1:for-in 与内建纯函数表(def 域与运行时逐对对照) -----

    @Test
    fun forInAllThreeForms() {
        // range 开区间计数 / 数组元素序 / string 标量序,def 折叠输出。
        runs(
            """
            def sumRange(n: i32) -> i32 { var s = 0 ; for i in 0..n { s = s + i } ; return s }
            def sumArr(xs: []i32) -> i32 { var s = 0 ; for x in xs { s = s + x } ; return s }
            def countVowel(s: string) -> i32 {
                var n = 0
                for c in s { if c == 'a || c == 'e { n = n + 1 } }
                return n
            }
            act main -> i32 {
                print(sumRange(5))
                print(sumArr(#[10, 20, 30]))
                print(countVowel("héllo wörld"))
                return 0
            }
            """.trimIndent(),
            "10\n60\n0\n",
        )
    }

    @Test
    fun scalarBuiltinsDefMatchesRuntime() {
        // abs/min/max:def 折叠值与运行时路径逐对相同(每行两遍)。
        runs(
            """
            fun rtAbs(x: i32) -> i32 { return abs(x) }
            fun rtAbsF(x: f64) -> f64 { return abs(x) }
            fun rtMin(a: i32, b: i32) -> i32 { return min(a, b) }
            fun rtMax(a: i32, b: i32) -> i32 { return max(a, b) }
            def dAbs(x: i32) -> i32 { return abs(x) }
            def dAbsF(x: f64) -> f64 { return abs(x) }
            def dMin(a: i32, b: i32) -> i32 { return min(a, b) }
            def dMax(a: i32, b: i32) -> i32 { return max(a, b) }
            act main -> i32 {
                print(dAbs(-42)) ; print(rtAbs(-42))
                print(dMin(3, 7)) ; print(rtMin(3, 7))
                print(dMax(-2, 9)) ; print(rtMax(-2, 9))
                print(dAbsF(-5.5) == 5.5) ; print(rtAbsF(-5.5) == 5.5)
                return 0
            }
""".trimIndent(),
            "42\n42\n3\n3\n9\n9\n1\n1\n",
        )
    }

    @Test
    fun stringBuiltinsDefMatchesRuntime() {
        // find(码点序返回)/contains/starts_with/ends_with/upper/lower/trim/substr(字节偏移):
        // def 与运行时同输入同输出;多字节串验证 find 的码点换算。
        runs(
            """
            fun rt() -> i32 { return find("héllo world", "world") }
            def df() -> i32 { return find("héllo world", "world") }
            fun rtSub() -> string { return substr("hello world", 6, 5) }
            def dSub() -> string { return substr("hello world", 6, 5) }
            act main -> i32 {
                print(df()) ; print(rt())
                print(dSub()) ; print(rtSub())
                print(upper("aéz")) ; print(lower("AéZ")) ; print(trim("  hi  "))
                print(contains("abc", "bd")) ; print(starts_with("abc", "ab")) ; print(ends_with("abc", "bc"))
                return 0
            }
            """.trimIndent(),
            "6\n6\nworld\nworld\nAéZ\naéz\nhi\n0\n1\n1\n",
        )
    }

    @Test
    fun arrayAndCharBuiltinsDefMatchesRuntime() {
        runs(
            """
            fun rtSum(xs: []i32) -> i32 { var s = 0 ; for x in xs { s = s + x } ; return s }
            def dSum(xs: []i32) -> i32 { var s = 0 ; for x in xs { s = s + x } ; return s }
            def dParts() -> i32 { return dSum(concat(slice(#[1, 2, 3, 4], 1, 2), #[9])) }
            fun rtParts() -> i32 { return rtSum(concat(slice(#[1, 2, 3, 4], 1, 2), #[9])) }
            act main -> i32 {
                print(dParts()) ; print(rtParts())
                print(codepoint('A)) ; print(is_ascii('é)) ; print(is_ascii('a))
                print(str('h)) ; print(len(str('i)))
                print(chr(233))
                return 0
            }
            """.trimIndent(),
            "14\n14\n65\n0\n1\nh\n1\né\n",
        )
    }

    @Test
    fun defBuiltinsNameObstacles() {
        // 越界/代理区/非法 UTF-8:def 域点名(比 rt 的 trap 更早、带位置)。
        assertDiagnostic(
            "def f() -> string { return substr(\"abc\", 0, 4) }\nact main -> i32 { print(f()) ; return 0 }",
            "substr 越界",
        )
        assertDiagnostic(
            "def f() -> i32 { return slice(#[1], 5, 2)[0] }\nact main -> i32 { print(f()) ; return 0 }",
            "slice 越界",
        )
        assertDiagnostic(
            "def f() -> char { return chr(h'D800) }\nact main -> i32 { print(f()) ; return 0 }",
            "不是合法标量值",
        )
        assertDiagnostic(
            "def f() -> string { return str(#[h'FF, h'FE]) }\nact main -> i32 { print(f()) ; return 0 }",
            "不是合法 UTF-8",
        )
    }

    @Test
    fun matchLiteralPatternFamiliesInDef() {
        // 四件套锁定:int/bool/char 字面量、范围(开区间)、or —— def 域 match 全部可折叠。
        runs(
            """
            def cls(n: i32) -> i32 { return match n { 1 | 2 => 10  3..6 => 20  _ => 30 } }
            def fb(b: bool) -> i32 { return match b { true => 1 _ => 0 } }
            def cc(c: char) -> i32 { return match c { 'a => 7 'b | 'c => 8 _ => 9 } }
            act main -> i32 {
                print(cls(2)) ; print(cls(5)) ; print(cls(9))
                print(fb(true)) ; print(fb(false))
                print(cc('a)) ; print(cc('c)) ; print(cc('z))
                return 0
            }
            """.trimIndent(),
            "10\n20\n30\n1\n0\n7\n8\n9\n",
        )
    }

    @Test
    fun wideIntegerDomainsFoldEndToEnd() {
        // 契约翻转:>64 位 def 域求值已支持(CVal BigInteger 化)。
        runs(
            "val X: i128 = (5 as i128) * 2'i128\nact main -> i32 { print(X to i32) ; return 0 }",
            "10\n",
        )
        // 2^100 在 def 域折叠并打印(生成打印机与 def 折叠一致)。
        runs(
            "def big() -> i128 { return 1267650600228229401496703205376 * 2 }\n" +
                "act main -> i32 { print(big()) ; return 0 }",
            "2535301200456458802993406410752\n",
        )
    }

    // ----- def 域限制与运行期相关求值失败(显式点名而非静默错求值) -----

    @Test
    fun matchGuardInDefIsRejected() {
        assertDiagnostic(
            """
            def pick(n: i32) -> i32 {
                return match n {
                    v if v > 0 => 1
                    _ => 0
                }
            }
            act main -> i32 { print(pick(5)) ; return 0 }
            """.trimIndent(),
            "def 求值暂不支持 match 守卫",
        )
    }

    @Test
    fun labeledControlFlowInDefIsRejected() {
        // 带标签循环在循环入口即被拒绝(break@/continue@ 的标签目标必先是有标签循环)。
        assertDiagnostic(
            """
            def f() -> i32 {
                var i = 0
                outer@while true {
                    while true { break@outer }
                    i = i + 1
                }
                return i
            }
            act main -> i32 { print(f()) ; return 0 }
            """.trimIndent(),
            "def 求值暂不支持带标签循环",
        )
        assertDiagnostic(
            """
            def f() -> i32 {
                var i = 0
                lp@for x in 0..5 {
                    continue@lp
                }
                return i
            }
            act main -> i32 { print(f()) ; return 0 }
            """.trimIndent(),
            "def 求值暂不支持带标签循环",
        )
    }

    @Test
    fun failInDefIsRejected() {
        assertDiagnostic(
            """
            variant E { bad }
            def f() -> i32 or E {
                fail bad
            }
            act main -> i32 { print(f() or 0) ; return 0 }
            """.trimIndent(),
            "def 求值暂不支持",
        )
    }

    @Test
    fun indexOutOfBoundsIsReported() {
        assertDiagnostic(
            "def f() -> i32 { return #[1, 2, 3][5] }\nact main -> i32 { print(f()) ; return 0 }",
            "def 求值：下标越界 5",
        )
        assertDiagnostic(
            "def f() -> i32 { return codepoint(\"abc\"[3]) }\nact main -> i32 { print(f()) ; return 0 }",
            "def 求值：下标越界 3",
        )
    }

    @Test
    fun shiftOutOfRangeIsReported() {
        assertDiagnostic(
            "def f() -> i32 { return 1 << 32 }\nact main -> i32 { print(f()) ; return 0 }",
            "def 求值：移位量 32 越界",
        )
    }

    @Test
    fun sliceAndSubstrBoundsAreReported() {
        assertDiagnostic(
            "def f() -> i32 { return len(slice(#[1, 2], 1, 5)) }\nact main -> i32 { print(f()) ; return 0 }",
            "def 求值：slice 越界",
        )
        assertDiagnostic(
            "def f() -> string { return substr(\"中\", 1, 1) }\nact main -> i32 { print(f()) ; return 0 }",
            "def 求值：substr 切在了多字节码点中间",
        )
    }

    @Test
    fun chrRejectsInvalidScalar() {
        assertDiagnostic(
            "def f() -> char { return chr(55296) }\nact main -> i32 { print(codepoint(f())) ; return 0 }",
            "def 求值：chr 的 55296 不是合法标量值",
        )
    }

    @Test
    fun strRejectsInvalidUtf8Bytes() {
        assertDiagnostic(
            "def f() -> string { return str(#[255, 254]) }\nact main -> i32 { print(f()) ; return 0 }",
            "def 求值：str 的字节序列不是合法 UTF-8",
        )
        assertDiagnostic(
            "def f() -> string { return str(#[256]) }\nact main -> i32 { print(f()) ; return 0 }",
            "def 求值：str 的字节值必须在 0..255",
        )
    }

    @Test
    fun infiniteFloatToIntIsReported() {
        assertDiagnostic(
            "def f() -> i32 { return (1.0 / 0.0) to i32 }\nact main -> i32 { print(f()) ; return 0 }",
            "def 求值：浮点转整数越界",
        )
    }
}
