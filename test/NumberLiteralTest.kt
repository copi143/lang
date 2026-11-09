package lumos

import lumos.diag.Category
import lumos.util.NumberLiterals
import lumos.util.ParsedNumber
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 数字字面量统一解析：后缀拆分、溢出防护与三处消费点（表达式 / 浮点 / match 模式）。 */
class NumberLiteralTest : LumosTest() {
    // ----- NumberLiterals.parseInt -----

    @Suppress("KotlinMisorderedAssertEqualsArguments")
    @Test
    fun intWithoutSuffix() {
        assertEquals(ParsedNumber.Ok(123L, null), NumberLiterals.parseInt("123"))
    }

    @Suppress("KotlinMisorderedAssertEqualsArguments")
    @Test
    fun intWithSuffix() {
        assertEquals(ParsedNumber.Ok(42L, "i64"), NumberLiterals.parseInt("42_i64"))
        assertEquals(ParsedNumber.Ok(1L, "u8"), NumberLiterals.parseInt("1_u8"))
    }

    @Test
    fun intOverflowReportedInsteadOfException() {
        val n = NumberLiterals.parseInt("9223372036854775808_i64") // Long.MAX_VALUE + 1
        assertTrue(n is ParsedNumber.Invalid && n.reason.contains("超出 i64"))
    }

    @Test
    fun intShapeErrors() {
        assertTrue(NumberLiterals.parseInt("1_") is ParsedNumber.Invalid)
        assertTrue(NumberLiterals.parseInt("_i64") is ParsedNumber.Invalid)
        assertTrue(NumberLiterals.parseInt("1__i64") is ParsedNumber.Invalid)
    }

    // ----- NumberLiterals.parseFloat -----

    @Suppress("KotlinMisorderedAssertEqualsArguments")
    @Test
    fun floatWithoutSuffix() {
        assertEquals(ParsedNumber.Ok(1.5, null), NumberLiterals.parseFloat("1.5"))
    }

    @Suppress("KotlinMisorderedAssertEqualsArguments")
    @Test
    fun floatWithSuffix() {
        assertEquals(ParsedNumber.Ok(2.0, "f64"), NumberLiterals.parseFloat("2.0_f64"))
    }

    @Test
    fun floatOverflowReportedInsteadOfInfinity() {
        val raw = "9".repeat(400) + ".0" // 约 1e400，超出 f64 范围
        val n = NumberLiterals.parseFloat(raw)
        assertTrue(n is ParsedNumber.Invalid && n.reason.contains("超出 f64"))
    }

    // ----- 编译期行为：表达式位置溢出走诊断，不再裸抛 NumberFormatException -----

    @Test
    fun intOverflowIsDiagnostic() {
        val d = assertDiagnostic(
            "act main -> i32 { val x = 99999999999999999999_i64; return 0 }",
            "超出 i64",
        )
        assertEquals(Category.Unimplemented, d.category)
    }

    @Test
    fun floatOverflowIsDiagnostic() {
        assertDiagnostic(
            "act main -> i32 { val x = " + "9".repeat(400) + ".0_f64 ; return 0 }",
            "超出 f64",
        )
    }

    @Test
    fun mismatchedSuffixesGetNamedDiagnosticsInsteadOfTearing() {
        // 词法统一放行 _i/_u/_f 形态:错配后缀由 Check 点名,
        // 而不是撕成 字面量+NAME 触发误导性的"同行必须分号"语法错误。
        assertDiagnostic("act main -> i32 { val x = 123_f32 ; return 0 }", "整数字面量后缀第一版支持")
        assertDiagnostic("act main -> i32 { val x = 1.5_i32 ; return 0 }", "浮点字面量后缀第一版支持")
        assertDiagnostic("act main -> i32 { val x = h'FF_f32 ; return 0 }", "整数字面量后缀第一版支持")
    }

    @Test
    fun suffixedLiteralsStillCompile() {
        // 后缀拆分回归：带后缀字面量正常通过全流程（emitLlvm 成功即止，不依赖 clang）。
        Compiler().emitLlvm(
            "fun f() -> i64 { return 42_i64 } act main -> i32 { val d = 1.5_f64; return 0 }",
        )
    }

    // ----- 编译期行为：match 模式字面量 -----

    @Test
    fun plainIntPatternStillWorks() {
        Compiler().emitLlvm("act main -> i32 { val x = match 1 { 1 => 1 _ => 0 }; return x }")
    }

    @Test
    fun suffixedPatternFailsFastWithClearMessage() {
        // 曾经是 AstBuilder 的 error() 崩溃;现在是携带原因的语法诊断(Invalid 模式)。
        val e = assertFailsWith<lumos.diag.CompileError> {
            Compiler().emitLlvm("act main -> i32 { val x = match 1 { 1_i64 => 1 _ => 0 }; return x }")
        }
        assertTrue(e.message.orEmpty().contains("不支持类型后缀 _i64"))
    }

    @Test
    fun overflowedPatternFailsFastWithClearMessage() {
        val e = assertFailsWith<lumos.diag.CompileError> {
            Compiler().emitLlvm(
                "act main -> i32 { val x = match 1 { 99999999999999999999 => 1 _ => 0 }; return x }",
            )
        }
        assertTrue(e.message.orEmpty().contains("超出 i64"))
    }

    // ----- 进制字面量：b'1010 / o'644 / h'e03 -----

    @Suppress("KotlinMisorderedAssertEqualsArguments")
    @Test
    fun radixLiteralValues() {
        assertEquals(ParsedNumber.Ok(10L, null), NumberLiterals.parseRadix("b'1010"))
        assertEquals(ParsedNumber.Ok(420L, null), NumberLiterals.parseRadix("o'644"))
        assertEquals(ParsedNumber.Ok(3587L, null), NumberLiterals.parseRadix("h'e03"))
        assertEquals(ParsedNumber.Ok(255L, null), NumberLiterals.parseRadix("h'FF"))
    }

    @Suppress("KotlinMisorderedAssertEqualsArguments")
    @Test
    fun radixLiteralWithSuffix() {
        assertEquals(ParsedNumber.Ok(255L, "i64"), NumberLiterals.parseRadix("h'FF_i64"))
        assertEquals(ParsedNumber.Ok(5L, "u8"), NumberLiterals.parseRadix("b'101_u8"))
    }

    @Test
    fun radixLiteralRejectsIllegalDigit() {
        assertTrue(NumberLiterals.parseRadix("b'102") is ParsedNumber.Invalid)
        assertTrue(NumberLiterals.parseRadix("o'648") is ParsedNumber.Invalid)
        assertTrue(NumberLiterals.parseRadix("h'g0") is ParsedNumber.Invalid)
    }

    @Test
    fun radixLiteralOverflow() {
        val n = NumberLiterals.parseRadix("b'" + "1".repeat(65)) // 65 位装不进 i64
        assertTrue(n is ParsedNumber.Invalid && n.reason.contains("超出 i64"))
    }

    @Test
    fun radixLiteralEndToEnd() {
        // 端到端：与十进制等值、类型后缀参与 Check、非法位得到诊断。
        assertDiagnostic("act main -> i32 { val x = b'102; return 0 }", "非法二进制位")
        assertDiagnostic("act main -> i32 { val x = h'1Z; return 0 }", "非法十六进制位")
        Compiler().emitLlvm(
            "fun f() -> i64 { return h'FF_i64 } act main -> i32 { val m = b'1010; val p = o'644;  return 0 }",
        )
    }

    // ----- 进制字面量在 match 模式位置 -----

    @Test
    fun radixLiteralInMatchPattern() {
        runs(
            """
            act main -> i32 {
                val a = match 10 { h'0A => 1 _ => 0 }
                val b = match 5 { b'101 => 1 _ => 0 }
                val c = match 420 { o'644 => 1 _ => 0 }
                print(a + b + c)
                return 0
            }
            """.trimIndent(),
            "3\n",
        )
    }

    @Test
    fun radixPatternRejectsSuffixAndIllegalDigit() {
        val e1 = assertFailsWith<lumos.diag.CompileError> {
            Compiler().emitLlvm("act main -> i32 { val x = match 1 { h'FF_i64 => 1 _ => 0 }; return x }")
        }
        assertTrue(e1.message.orEmpty().contains("不支持类型后缀 _i64"))

        val e2 = assertFailsWith<lumos.diag.CompileError> {
            Compiler().emitLlvm("act main -> i32 { val x = match 1 { b'102 => 1 _ => 0 }; return x }")
        }
        assertTrue(e2.message.orEmpty().contains("非法二进制位"))
    }
}
