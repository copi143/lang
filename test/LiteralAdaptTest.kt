package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import lumos.shared.diag.CompileError

/**
 * 字面量期望自适应：无后缀整型/浮点字面量在期望位置(val 标注/函数实参/数组
 * 标注/return/def 参数)取期望类型，免后缀；二元算术与按位运算中无后缀字面量
 * 按对侧类型协同(a + 1、1 + a_i64)。有后缀 = 显式意图，不做改写；变量侧
 * 没有隐式提升；移位量恒 i32 不参与协同；值域越界点名报错。
 */
class LiteralAdaptTest : LumosTest() {

    @Test
    fun expectationPositionsAdapt() {
        runs(
            """
            fun take(x: i64) -> i64 { return x }
            def scale(x: i64, k: i64) -> i64 { return x * k }
            fun f32ret() -> f32 { return 2.5 }
            act main -> i32 {
                val a: i64 = 10
                val b: u8 = 200
                val c: f32 = 1.5
                val d = i64#[10, 20]
                print((a + d[1]) to i32)
                print(b as i32)
                print(c to i32)
                print((take(5) + 1) to i32)
                print((scale(3, 4)) to i32)
                print(f32ret() to i32)
                return 0
            }
            """.trimIndent(),
            "30\n200\n1\n6\n12\n2\n",
        )
    }

    @Test
    fun binaryLiteralCoOpBothSides() {
        runs(
            """
            act main -> i32 {
                val big = 1'i64
                print((big + 1) to i32)
                print((1 + big) to i32)
                print((1 & 3'i64) to i32)
                print((big * 2) to i32)
                return 0
            }
            """.trimIndent(),
            "2\n2\n1\n2\n",
        )
    }

    @Test
    fun outOfRangeLiteralsAreNamed() {
        assertDiagnostic(
            "act main -> i32 { val x: u8 = 300 ; return 0 }",
            "字面量 300 超出 u8 值域",
        )
        assertDiagnostic(
            "act main -> i32 { val x: i8 = 200 ; return 0 }",
            "字面量 200 超出 i8 值域",
        )
    }

    @Test
    fun suffixedLiteralsStayExact() {
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main -> i32 { val x: i64 = 10'i32 ; return 0 }")
        }
        assertTrue(err.diagnostics.any { it.message.contains("类型不匹配") })
    }

    @Test
    fun variablesDoNotWidenAndShiftAmountStaysI32() {
        // 待物化伪值按对侧凝固(a 成为 i64,特性行为);具体类型变量侧仍拒绝。
        runs("act main -> i32 { val a = 1 ; val x = a + 1'i64 ; print(x) ; return 0 }", "2\n")
        assertDiagnostic(
            "act main -> i32 { val a: i32 = 1 ; val x = a + 1'i64 ; return 0 }",
            "运算两边必须是同一数值类型",
        )
        assertDiagnostic(
            "act main -> i32 { val x = 1'i64 << 2'i64 ; return 0 }",
            "类型不匹配",
        )
    }

    @Test
    fun negativeLiteralsFollowExpectation() {
        // 负号一元节点把期望透传给内侧无后缀字面量:i8 = -1 直接可用(or -1 同理);
        // 无符期望下取负仍被能力检查拒绝(-1 不是 u8 值)。
        runs(
            "act main -> i32 { val x: i8 = -1 ; print(x as i32) ; return 0 }",
            "-1\n",
        )
        assertDiagnostic(
            "act main -> i32 { val x: u8 = -1 ; return 0 }",
            "该类型不能取负",
        )
    }
}
