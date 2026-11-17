package lumos

import lumos.entry.lsp.SymbolQuery
import kotlin.test.Test
import kotlin.test.assertTrue

/** int/uint 编译期伪类型：无后缀整数字面量延迟物化(值已知，宽度待定)。 */
class PseudoIntTest : LumosTest() {
    @Test
    fun userExampleMaterializesAcrossBindings() {
        // 用户示例:a、b 相加后转换为 i64,再和 3'i64 相加。
        runs(
            """
            act main -> i32 {
                val a = 1
                val b = 2
                val c = a + b + 3'i64
                print(c)
                return 0
            }
            """.trimIndent(),
            "6\n",
        )
    }

    @Test
    fun rangeLadderPromotesWhenUnconstrained() {
        // 无约束时按值域选最窄:小值 i32,超 i32 的值 i64。
        runs(
            """
            act main -> i32 {
                val a = 1
                val big = 9999999999
                print(a); print(big)
                return 0
            }
            """.trimIndent(),
            "1\n9999999999\n",
        )
    }

    @Test
    fun pendingValueFoldsThroughArithmetic() {
        // 双伪算术按无界值折叠继续传播;a * b - 10 = -8。
        runs(
            """
            act main -> i32 {
                val a = 1
                val b = 2
                val d = a * b - 10
                print(d)
                return 0
            }
            """.trimIndent(),
            "-8\n",
        )
    }

    @Test
    fun comparisonWithBothPendingFoldsAndMaterializes() {
        // 双伪比较按值定型 Bool;两侧按各自梯子物化(宽度须一致)。
        runs(
            """
            act main -> i32 {
                val a = 1
                val b = 2
                print(if a > b { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "0\n",
        )
    }

    @Test
    fun comparisonAlignsToConcreteSide() {
        runs(
            """
            act main -> i32 {
                val a = 100
                val u = 7'u8
                print(if u > a { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "0\n",
        )
    }

    @Test
    fun captureMaterializesThroughLambda() {
        // 捕获记录随物化回写:lambda 内接触具体类型,x 凝固为 i32。
        runs(
            """
            act main -> i32 {
                val x = 10
                val f = { y: i32 -> x + y }
                print(f(5))
                return 0
            }
            """.trimIndent(),
            "15\n",
        )
    }

    @Test
    fun annotationsAndArgumentsMaterialize() {
        runs(
            """
            fun add(a: i64, b: i64) -> i64 { return a + b }
            act main -> i32 {
                val x: i64 = 5
                print(add(x, 7))
                return 0
            }
            """.trimIndent(),
            "12\n",
        )
    }

    @Test
    fun arrayLiteralsLadderFromFirstElement() {
        runs(
            """
            act main -> i32 {
                val a = #[1, 2, 3]
                val big = #[9999999999, 1]
                print(len(a)); print(big[0])
                return 0
            }
            """.trimIndent(),
            "3\n9999999999\n",
        )
    }

    @Test
    fun firstMaterializationWinsAndConflictsAreNamed() {
        // 首次物化即定格:先 i64 再当 i32 用 → 点名冲突。
        assertDiagnostic(
            """
            act main -> i32 {
                val a = 1
                val x = a + 1'i64
                val y: i32 = a
                return 0
            }
            """.trimIndent(),
            "类型不匹配",
        )
    }

    @Test
    fun divisionByZeroFoldsAtCheckTime() {
        assertDiagnostic(
            "act main -> i32 { val a = 1 ; val b = a / 0 ; return 0 }",
            "编译期除零",
        )
    }

    @Test
    fun shiftsMaterializeLeftByLadder() {
        runs(
            """
            act main -> i32 {
                val a = 1
                print(a << 4)
                return 0
            }
            """.trimIndent(),
            "16\n",
        )
    }

    @Test
    fun ifAndMatchBranchesSettleIndependently() {
        runs(
            """
            act main -> i32 {
                val a = 1
                print(if a == 1 { 10 } else { 20 })
                print(match a { 1 => 100 _ => 200 })
                return 0
            }
            """.trimIndent(),
            "10\n100\n",
        )
    }

    @Test
    fun assignmentMaterializesPendingTarget() {
        runs(
            """
            act main -> i32 {
                var a = 1
                a = 42
                print(a)
                return 0
            }
            """.trimIndent(),
            "42\n",
        )
    }

    @Test
    fun concreteVariablesStillDoNotWiden() {
        // 契约边界:具体类型变量侧没有隐式提升。
        assertDiagnostic(
            "act main -> i32 { val a: i32 = 1 ; val x = a + 1'i64 ; return 0 }",
            "运算两边必须是同一数值类型",
        )
    }

    @Test
    fun widthlessSuffixesIMatchesDefaultAndUProducesUint() {
        // 'i 同无后缀(默认 int);'u 是 uint 的产生源,梯子 u32 → u64。
        runs(
            """
            act main -> i32 {
                val a = 123'i
                val b = 123'u
                val big = 9999999999'u
                print(a); print(b); print(big)
                return 0
            }
            """.trimIndent(),
            "123\n123\n9999999999\n",
        )
    }

    @Test
    fun unsignedPseudoFoldsAndMixedCompareUsesSignedCommonLadder() {
        runs(
            """
            act main -> i32 {
                val s = 1'u + 2
                print(s)
                print(if 100'u == 100 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "3\n1\n",
        )
    }

    @Test
    fun unsignedPseudoRejectsNegativeFoldAtMaterialization() {
        // 无符号伪值折叠出负数:折叠时点名(运行期回绕会静默得到巨数)。
        assertDiagnostic(
            "act main -> i32 { val a = 0'u - 1 ; print(a) ; return 0 }",
            "无符号整数值折叠出负数 -1",
        )
    }

    @Test
    fun radixWidthlessSuffix() {
        runs(
            "act main -> i32 { val h = h'FF'u ; print(h) ; return 0 }",
            "255\n",
        )
    }

    @Test
    fun signThreeStateRules() {
        // 未定(无后缀)吸附任意显式符号;显式 'i/'u 只配同符号。
        runs(
            """
            act main -> i32 {
                print(1'i32 + 1)
                print(1'u32 + 1)
                print(1'i32 + 1'i)
                print(1'u32 + 1'u)
                return 0
            }
            """.trimIndent(),
            "2\n2\n2\n2\n",
        )
    }

    @Test
    fun explicitSignDoesNotCross() {
        assertDiagnostic("act main -> i32 { val x = 1'i32 + 1'u ; return 0 }", "已显式声明为无符号('u),不能物化为 i32")
        assertDiagnostic("act main -> i32 { val x = 1'u32 + 1'i ; return 0 }", "已显式声明为有符号('i),不能物化为 u32")
    }

    @Test
    fun explicitSignConflictNamedAtFold() {
        assertDiagnostic("act main -> i32 { val x = 1'i + 1'u ; return 0 }", "显式符号冲突:'i 与 'u 不能直接运算")
        assertDiagnostic("act main -> i32 { val b = 1'i == 1'u ; return 0 }", "显式符号冲突:'i 与 'u 不能直接比较")
    }

    @Test
    fun undecidedSideAbsorbsExplicitSignInComparison() {
        // 100'u == 100:未定侧吸附无符号,在无符号域比较。
        runs(
            """
            act main -> i32 {
                print(if 100'u == 100 { 1 } else { 0 })
                print(if 100'i == 100 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "1\n1\n",
        )
    }

    @Test
    fun foldIsUnboundedNeverOverflow() {
        // 契约翻转:折叠 BigInteger 无界(曾经的"溢出 i64 点名"不再存在);
        // 梯子按值翻倍物化,9999999999²(≈1e20 > i63)落 i128。
        runs(
            "act main -> i32 { val x = 9999999999 * 9999999999 ; print(x) ; return 0 }",
            "99999999980000000001\n",
        )
        runs("act main -> i32 { val x = 100000 * 100000 ; print(x) ; return 0 }", "10000000000\n")
    }

    @Test
    fun unaryMinusAndComparisonsNowAdapt() {
        // 伪类型带来的顺带改良(旧契约是"需写 -1'i8"/"不参与自适应",已废止):
        // 负号折叠参与期望自适应;比较中的无后缀字面量吸附对侧符号。
        runs("act main -> i32 { val x: i8 = -1 ; print(x) ; return 0 }", "-1\n")
        runs(
            """
            act main -> i32 {
                val u = 7'u8
                print(if u > 1 { 1 } else { 0 })
                val a: i64 = 5
                print(a + -1)
                return 0
            }
            """.trimIndent(),
            "1\n4\n",
        )
        // 移位量仍恒 i32(不参与自适应的仅剩这一条)。
        assertDiagnostic("act main -> i32 { val a = 1 ; print(a << 3'u8) ; return 0 }", "类型不匹配")
    }

    @Test
    fun hoverShowsPendingBeforeSweepAsMaterialized() {
        // 悬停走完整 Check(含兜底物化),显示的是凝固后的具体类型。
        val src = "act main -> i32 {\n    val a = 1\n    print(a)\n    return 0\n}"
        // 悬停引用处(声明名悬停本轮不支持,见 SymbolQueryTest 契约)。
        val h = SymbolQuery.hover(src, "t.lm", 2, 10)
        assertTrue(h != null && h.contains("val a: i32"), h ?: "")
    }
}
