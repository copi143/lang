package lumos

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import lumos.diag.CompileError

/**
 * 字面量期望自适应:无后缀整型/浮点字面量在期望位置(val 标注/函数实参/数组
 * 标注/return/def 参数)取期望类型,免后缀;二元算术与按位运算中无后缀字面量
 * 按对侧类型协同(a + 1、1 + a_i64)。有后缀 = 显式意图,不做改写;变量侧
 * 没有隐式提升;移位量恒 i32 不参与协同;值域越界点名报错。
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
                val big = 1_i64
                print((big + 1) to i32)
                print((1 + big) to i32)
                print((1 & 3_i64) to i32)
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
            Compiler().emitLlvm("act main -> i32 { val x: i64 = 10_i32 ; return 0 }")
        }
        assertTrue(err.diagnostics.any { it.message.contains("类型不匹配") })
    }

    @Test
    fun variablesDoNotWidenAndShiftAmountStaysI32() {
        assertDiagnostic(
            "act main -> i32 { val a = 1 ; val x = a + 1_i64 ; return 0 }",
            "运算两边必须是同一数值类型",
        )
        assertDiagnostic(
            "act main -> i32 { val x = 1_i64 << 2_i64 ; return 0 }",
            "类型不匹配",
        )
    }

    @Test
    fun negativeLiteralsNeedSuffix() {
        // 负号是独立一元节点,不参与自适应:u8 = -1 报错(写 -1_i8 需后缀)。
        assertDiagnostic(
            "act main -> i32 { val x: i8 = -1 ; return 0 }",
            "类型不匹配",
        )
        runs(
            "act main -> i32 { val x: i8 = -1_i8 ; print(x as i32) ; return 0 }",
            "-1\n",
        )
    }
}
