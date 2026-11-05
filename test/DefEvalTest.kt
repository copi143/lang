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
            val W: u8 = 255_u8 + 1_u8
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
    fun divisionByZeroIsReportedEvenWhenUnused() {
        // def 定义即求值:未被引用的 def 常量错误同样暴露。
        assertDiagnostic(
            "val X: i32 = 1 / 0\nact main -> i32 { return 0 }",
            "def 求值：编译期除零",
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
    fun nonConstantArgumentIsRejected() {
        assertDiagnostic(
            """
            def add(x: i32, y: i32) -> i32 { return x + y }
            act main -> i32 { val a = 1 ; print(add(a, 2)) ; return 0 }
            """.trimIndent(),
            "def 求值引用了非常量名字 a",
        )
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
    fun wideIntegerDomainsAreRejected() {
        assertDiagnostic(
            "val X: i128 = (5 as i128) * 2_i128\nact main -> i32 { print(X as i32) ; return 0 }",
            "def 求值第一版只支持不超过 64 位的整数宽度",
        )
    }
}
