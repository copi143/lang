package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.NumLit
import lumos.shared.NumberLiterals
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 数字字面量统一解析：后缀 '定界、分隔符、进制、无点浮点，与三处消费点(表达式/浮点/match 模式)。 */
class NumberLiteralTest : LumosTest() {
    // ----- NumberLiterals.parse:整数 -----

    @Test
    fun intWithoutSuffix() {
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(123L), null), NumberLiterals.parse("123"))
    }

    @Test
    fun intWithSuffix() {
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(42L), "i64"), NumberLiterals.parse("42'i64"))
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(1L), "u8"), NumberLiterals.parse("1'u8"))
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(10L), "usize"), NumberLiterals.parse("10'usize"))
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(5L), "isize"), NumberLiterals.parse("5'isize"))
    }

    @Test
    fun intOverflowReportedInsteadOfException() {
        // 契约翻转:解析层任意精度(>2^64-1 合法);带限后缀超域在 Check 点名。
        assertEquals(
            NumLit.Int(java.math.BigInteger("99999999999999999999"), null),
            NumberLiterals.parse("99999999999999999999"),
        )
        assertDiagnostic(
            "act main -> i32 { val x = 9223372036854775808'i64 ; return 0 }",
            "超出 i64 值域",
        )
    }

    @Test
    fun separatorShapeErrors() {
        // '_' 是纯分隔符,必须夹在位之间:首/尾/连续/后缀内都不合法。
        assertTrue(NumberLiterals.parse("1_") is NumLit.Bad)
        assertTrue(NumberLiterals.parse("_i64") is NumLit.Bad)
        assertTrue(NumberLiterals.parse("1__0") is NumLit.Bad)
        assertTrue(NumberLiterals.parse("123'_i64") is NumLit.Bad)
    }

    // ----- NumberLiterals.parse:浮点(带点 / 无点) -----

    @Test
    fun floatWithoutSuffix() {
        assertEquals(NumLit.Flt(1.5, null), NumberLiterals.parse("1.5"))
    }

    @Test
    fun floatWithSuffix() {
        assertEquals(NumLit.Flt(2.0, "f64"), NumberLiterals.parse("2.0'f64"))
    }

    @Test
    fun dotlessFloatLiterals() {
        // 无点浮点:f 后缀即浮点形态(456'f32 = 456.0f32),进制按值转(0xDEF = 3567.0)。
        assertEquals(NumLit.Flt(456.0, "f32"), NumberLiterals.parse("456'f32"))
        assertEquals(NumLit.Flt(3567.0, "f32"), NumberLiterals.parse("h'def'f32"))
    }

    @Test
    fun floatOverflowReportedInsteadOfInfinity() {
        val raw = "9".repeat(400) + ".0" // 约 1e400,超出 f64 范围
        val n = NumberLiterals.parse(raw)
        assertTrue(n is NumLit.Bad && n.reason.contains("超出 f64"))
    }

    // ----- 分隔符与最长匹配 -----

    @Test
    fun digitSeparatorsGroupDigits() {
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(1000000L), null), NumberLiterals.parse("1_000_000"))
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(170L), null), NumberLiterals.parse("b'1010_1010"))
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(233832242L), null), NumberLiterals.parse("h'deff_f32"))
        assertEquals(NumLit.Flt(1000.5, "f64"), NumberLiterals.parse("1_000.5'f64"))
    }

    @Test
    fun singleTokenNeverTears() {
        // ' 在位串内:双后缀是一个 token 进解析层,点名而非撕成两个字面量。
        val n = NumberLiterals.parse("123'i32'a")
        assertTrue(n is NumLit.Bad && n.reason.contains("后缀只能有一个"))
    }

    @Test
    fun oldUnderscoreSuffixGetsMigrationHint() {
        val n = NumberLiterals.parse("123_i32")
        assertTrue(n is NumLit.Bad && n.reason.contains("旧 _ 后缀已废除"))
    }

    // ----- 编译期行为:表达式位置溢出走诊断,不再裸抛 NumberFormatException -----

    @Test
    fun intOverflowIsDiagnostic() {
        // 1e20 装不进 i64:有限后缀按目标域点名(类型错误,不再是解析层的量级拒绝)。
        val d = assertDiagnostic(
            "act main -> i32 { val x = 99999999999999999999'i64; return 0 }",
            "超出 i64 值域",
        )
        assertEquals(Category.Type, d.category)
    }

    @Test
    fun floatOverflowIsDiagnostic() {
        assertDiagnostic(
            "act main -> i32 { val x = " + "9".repeat(400) + ".0'f64 ; return 0 }",
            "超出 f64",
        )
    }

    @Test
    fun mismatchedSuffixesGetNamedDiagnosticsInsteadOfTearing() {
        // 未知后缀/错配后缀由 Check 点名,而不是撕成 字面量+NAME 的意外语法错误。
        assertDiagnostic("act main -> i32 { val x = 123'x9 ; return 0 }", "整数字面量后缀第一版支持")
        assertDiagnostic("act main -> i32 { val x = 1.5'i32 ; return 0 }", "浮点字面量后缀第一版支持")
        assertDiagnostic("act main -> i32 { val x = 1.5_f32 ; return 0 }", "旧 _ 后缀已废除")
    }

    @Test
    fun uppercaseRadixPrefixRecognizedButRejected() {
        // 大写前缀整词识别(不撕裂)、按小写算出正常值,再点名要求小写写法。
        val n = NumberLiterals.parse("H'FF")
        assertTrue(n is NumLit.Bad && n.reason.contains("请用小写 h'") && n.reason.contains("255"))
        assertDiagnostic("act main -> i32 { val x = H'FF; return 0 }", "进制前缀请用小写")
    }

    @Test
    fun suffixedLiteralsStillCompile() {
        // 后缀拆分回归:带后缀字面量正常通过全流程(emitLlvm 成功即止,不依赖 clang)。
        Compiler().emitLlvm(
            "fun f() -> i64 { return 42'i64 } act main -> i32 { val d = 1.5'f64; return 0 }",
        )
        // usize/isize 后缀:词法提取 tag,Check 经 byName 解析为 SemaType.USIZE/ISIZE。
        Compiler().emitLlvm(
            "fun f() -> usize { return 42'usize } act main -> i32 { val x = 100'usize; val y = 5'isize; return 0 }",
        )
    }

    @Test
    fun separatorsAndDotlessFloatRunEndToEnd() {
        runs(
            """
            act main -> i32 {
                val a: i64 = 1_000_000
                val f = 456'f32
                val h = h'deff_f32
                val g = h'def'f32
                val b = b'1010_1010
                print(a); print(f); print(h); print(g); print(b)
                return 0
            }
            """.trimIndent(),
            "1000000\n456\n233832242\n3567\n170\n",
        )
    }

    // ----- 编译期行为:match 模式字面量 -----

    @Test
    fun plainIntPatternStillWorks() {
        Compiler().emitLlvm("act main -> i32 { val x = match 1 { 1 => 1 _ => 0 }; return x }")
    }

    @Test
    fun suffixedPatternFailsFastWithClearMessage() {
        // 曾经是 AstBuilder 的 error() 崩溃;现在是携带原因的语法诊断(Invalid 模式)。
        val e = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main -> i32 { val x = match 1 { 1'i64 => 1 _ => 0 }; return x }")
        }
        assertTrue(e.message.orEmpty().contains("不支持类型后缀 'i64"))
    }

    @Test
    fun overflowedPatternFailsFastWithClearMessage() {
        val e = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                "act main -> i32 { val x = match 1 { 99999999999999999999 => 1 _ => 0 }; return x }",
            )
        }
        assertTrue(e.message.orEmpty().contains("模式字面量 99999999999999999999 超出 i32 值域"))
    }

    // ----- 进制字面量:b'1010 / o'644 / h'e03 -----

    @Test
    fun radixLiteralValues() {
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(10L), null), NumberLiterals.parse("b'1010"))
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(420L), null), NumberLiterals.parse("o'644"))
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(3587L), null), NumberLiterals.parse("h'e03"))
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(255L), null), NumberLiterals.parse("h'FF"))
    }

    @Test
    fun radixLiteralWithSuffix() {
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(255L), "i64"), NumberLiterals.parse("h'FF'i64"))
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(5L), "u8"), NumberLiterals.parse("b'101'u8"))
    }

    @Test
    fun radixSeparatorIsNotSuffix() {
        // 用户示例:h'def_f32(分隔符,0xDEFF32)与 h'def'f32(后缀,3567.0)是两个不同的值。
        assertEquals(NumLit.Int(java.math.BigInteger.valueOf(14614322L), null), NumberLiterals.parse("h'def_f32"))
        assertEquals(NumLit.Flt(3567.0, "f32"), NumberLiterals.parse("h'def'f32"))
    }

    @Test
    fun radixLiteralRejectsIllegalDigit() {
        assertTrue(NumberLiterals.parse("b'102") is NumLit.Bad)
        assertTrue(NumberLiterals.parse("o'648") is NumLit.Bad)
        assertTrue(NumberLiterals.parse("h'g0") is NumLit.Bad)
    }

    @Test
    fun radixLiteralOverflow() {
        // 契约翻转:65 位二进制合法(任意精度);防线只剩 65536 位上限。
        assertEquals(
            java.math.BigInteger.ONE.shiftLeft(65) - java.math.BigInteger.ONE,
            (NumberLiterals.parse("b'" + "1".repeat(65)) as NumLit.Int).value,
        )
        val huge = NumberLiterals.parse("1" + "0".repeat(20000)) // >65536 位
        assertTrue(huge is NumLit.Bad && huge.reason.contains("65536"))
    }

    @Test
    fun radixLiteralEndToEnd() {
        // 端到端:与十进制等值、类型后缀参与 Check、非法位得到诊断。
        assertDiagnostic("act main -> i32 { val x = b'102; return 0 }", "非法二进制位")
        assertDiagnostic("act main -> i32 { val x = h'1Z; return 0 }", "非法十六进制位")
        Compiler().emitLlvm(
            "fun f() -> i64 { return h'FF'i64 } act main -> i32 { val m = b'1010; val p = o'644;  return 0 }",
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
        val e1 = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main -> i32 { val x = match 1 { h'FF'i64 => 1 _ => 0 }; return x }")
        }
        assertTrue(e1.message.orEmpty().contains("不支持类型后缀 'i64"))

        val e2 = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main -> i32 { val x = match 1 { b'102 => 1 _ => 0 }; return x }")
        }
        assertTrue(e2.message.orEmpty().contains("非法二进制位"))
    }
}
