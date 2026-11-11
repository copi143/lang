package lumos

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * def 的完整编译期求值(Core 层 CoreEval):
 * 常量表达式/常量链/def 函数(含递归与 if)在编译期解释执行,调用点与引用点
 * 替换为字面量;失败(除零/递归过深/非常量引用/宽度越界)转带位置的诊断;
 * def 定义即求值(eager),未引用的 def 错误不被掩盖。
 */
class DefEvalTest : LumosTest() {

    @Test
    fun unsignedWraparoundComparesLikeRuntime() {
        // 回归:u64 回绕值以 Long 位模式承载,编译期比较必须按无符号序,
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
}
