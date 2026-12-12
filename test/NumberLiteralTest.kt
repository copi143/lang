package lumos

import lumos.entry.Compiler
import lumos.parse.LumosLexer
import lumos.shared.diag.Category
import lumos.shared.num.IeeeFormat
import lumos.shared.num.NumLit
import lumos.shared.num.NumberLiterals
import lumos.shared.num.RationalNumber
import lumos.shared.diag.CompileError
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.Token
import java.math.BigInteger
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 数字字面量统一解析：后缀 '定界、分隔符、进制、无点浮点，与三处消费点(表达式/浮点/match 模式)。 */
class NumberLiteralTest : LumosTest() {
    private fun lex(raw: String): List<Pair<Int, String>> {
        val lexer = LumosLexer(CharStreams.fromString(raw))
        val result = mutableListOf<Pair<Int, String>>()
        while (true) {
            val token = lexer.nextToken()
            if (token.type == Token.EOF) return result
            result += token.type to token.text
        }
    }

    // ----- NumberLiterals.parse:整数 -----

    @Test
    fun intWithoutSuffix() {
        assertEquals(NumLit.Int(BigInteger.valueOf(123L), null), NumberLiterals.parse("123"))
    }

    @Test
    fun intWithSuffix() {
        assertEquals(NumLit.Int(BigInteger.valueOf(42L), "i64"), NumberLiterals.parse("42'i64"))
        assertEquals(NumLit.Int(BigInteger.valueOf(1L), "u8"), NumberLiterals.parse("1'u8"))
        assertEquals(NumLit.Int(BigInteger.valueOf(10L), "usize"), NumberLiterals.parse("10'usize"))
        assertEquals(NumLit.Int(BigInteger.valueOf(5L), "isize"), NumberLiterals.parse("5'isize"))
    }

    @Test
    fun intOverflowReportedInsteadOfException() {
        // 契约翻转:解析层任意精度(>2^64-1 合法);带限后缀超域在 Check 点名。
        assertEquals(
            NumLit.Int(BigInteger("99999999999999999999"), null),
            NumberLiterals.parse("99999999999999999999"),
        )
        this run "act main -> i32 { val x = 9223372036854775808'i64 ; return 0 }" compile "超出 i64 值域"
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
        assertEquals(NumLit.Flt(RationalNumber.of(3, 2), null), NumberLiterals.parse("1.5"))
    }

    @Test
    fun floatWithSuffix() {
        assertEquals(NumLit.Flt(RationalNumber.of(2), "f64"), NumberLiterals.parse("2.0'f64"))
    }

    @Test
    fun dotlessFloatLiterals() {
        // 无点浮点:f 后缀即浮点形态(456'f32 = 456.0f32),进制按值转(0xDEF = 3567.0)。
        assertEquals(NumLit.Flt(RationalNumber.of(456), "f32"), NumberLiterals.parse("456'f32"))
        assertEquals(NumLit.Flt(RationalNumber.of(3567), "f32"), NumberLiterals.parse("h'def'f32"))
    }

    @Test
    fun floatLiteralRangeIsCheckedAtTargetMaterialization() {
        val raw = "9".repeat(400) + ".0" // 约 1e400：超出 f64，但在 f128 范围内
        val n = NumberLiterals.parse(raw)
        assertTrue(n is NumLit.Flt)
        val value = n.value
        assertTrue(value.materialize(IeeeFormat.F64).isInfinite)
        assertTrue(value.materialize(IeeeFormat.F128).isFinite)
    }

    // ----- 分隔符与最长匹配 -----

    @Test
    fun digitSeparatorsGroupDigits() {
        assertEquals(NumLit.Int(BigInteger.valueOf(1000000L), null), NumberLiterals.parse("1_000_000"))
        assertEquals(NumLit.Int(BigInteger.valueOf(170L), null), NumberLiterals.parse("b'1010_1010"))
        assertEquals(NumLit.Int(BigInteger.valueOf(233832242L), null), NumberLiterals.parse("h'deff_f32"))
        assertEquals(NumLit.Flt(RationalNumber.of(2001, 2), "f64"), NumberLiterals.parse("1_000.5'f64"))
    }

    @Test
    fun singleTokenNeverTears() {
        // ' 在位串内:双后缀是一个 token 进解析层,点名而非撕成两个字面量。
        val n = NumberLiterals.parse("123'i32'a")
        assertTrue(n is NumLit.Bad && n.reason.contains("后缀只能有一个"))
    }

    @Test
    fun malformedDottedDecimalsRemainSingleNumToken() {
        for (raw in listOf("1.2.3", "1.", "1.foo.bar")) {
            assertEquals(listOf(LumosLexer.NUM to raw), lex(raw))
        }
        this run "act main -> i32 { val x = 1.2.3; return 0 }" compile "小数点至多一个"
        this run "act main -> i32 { val x = 1.; return 0 }" compile "小数点后缺少数字"
    }

    @Test
    fun rangeOperatorIsNotAbsorbedIntoNum() {
        assertEquals(
            listOf(LumosLexer.NUM to "1", LumosLexer.DOTDOT to "..", LumosLexer.NUM to "5"),
            lex("1..5"),
        )
        assertEquals(
            listOf(LumosLexer.NUM to "0", LumosLexer.DOTDOT to "..", LumosLexer.NAME to "n"),
            lex("0..n"),
        )
        assertEquals(
            listOf(LumosLexer.NUM to "1.2", LumosLexer.DOTDOT to "..", LumosLexer.NUM to "5"),
            lex("1.2..5"),
        )
        assertEquals(
            listOf(LumosLexer.NUM to "h'1", LumosLexer.DOTDOT to "..", LumosLexer.NUM to "h'5"),
            lex("h'1..h'5"),
        )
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
        val d = this run "act main -> i32 { val x = 99999999999999999999'i64; return 0 }" compileDiagnostic "超出 i64 值域"
        assertEquals(Category.Type, d.category)
    }

    @Test
    fun floatOverflowIsDiagnostic() = this run "act main -> i32 { val x = " + "9".repeat(400) + ".0'f64 ; return 0 }" compile "超出 f64"

    @Test
    fun mismatchedSuffixesGetNamedDiagnosticsInsteadOfTearing() {
        this run "act main -> i32 { val x = 123'x9 ; return 0 }" compile "数值类型 宽度须在"
        this run "act main -> i32 { val x = 1.5'i32 ; return 0 }" compile "浮点字面量的后缀须是浮点类型(f 梯),i32 是整数后缀"
        this run "act main -> i32 { val x = 1.5_f32 ; return 0 }" compile "旧 _ 后缀已废除"
    }

    @Test
    fun uppercaseRadixPrefixRecognizedButRejected() {
        // 大写前缀整词识别(不撕裂)、按小写算出正常值,再点名要求小写写法。
        val n = NumberLiterals.parse("H'FF")
        assertTrue(n is NumLit.Bad && n.reason.contains("请用小写 h'") && n.reason.contains("255"))
        this run "act main -> i32 { val x = H'FF; return 0 }" compile "进制前缀请用小写"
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
    fun separatorsAndDotlessFloatRunEndToEnd() = this run """
    act main -> i32 {
        val a: i64 = 1_000_000
        val f = 456'f32
        val h = h'deff_f32
        val g = h'def'f32
        val b = b'1010_1010
        print(a); print(f); print(h); print(g); print(b)
        return 0
    }
    """ expect "1000000\n456\n233832242\n3567\n170\n"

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
        assertEquals(NumLit.Int(BigInteger.valueOf(10L), null), NumberLiterals.parse("b'1010"))
        assertEquals(NumLit.Int(BigInteger.valueOf(420L), null), NumberLiterals.parse("o'644"))
        assertEquals(NumLit.Int(BigInteger.valueOf(3587L), null), NumberLiterals.parse("h'e03"))
        assertEquals(NumLit.Int(BigInteger.valueOf(255L), null), NumberLiterals.parse("h'FF"))
    }

    @Test
    fun radixLiteralWithSuffix() {
        assertEquals(NumLit.Int(BigInteger.valueOf(255L), "i64"), NumberLiterals.parse("h'FF'i64"))
        assertEquals(NumLit.Int(BigInteger.valueOf(5L), "u8"), NumberLiterals.parse("b'101'u8"))
    }

    @Test
    fun radixSeparatorIsNotSuffix() {
        // 用户示例:h'def_f32(分隔符,0xDEFF32)与 h'def'f32(后缀,3567.0)是两个不同的值。
        assertEquals(NumLit.Int(BigInteger.valueOf(14614322L), null), NumberLiterals.parse("h'def_f32"))
        assertEquals(NumLit.Flt(RationalNumber.of(3567), "f32"), NumberLiterals.parse("h'def'f32"))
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
        this run "act main -> i32 { val x = b'102; return 0 }" compile "非法二进制位"
        this run "act main -> i32 { val x = h'1Z; return 0 }" compile "非法十六进制位"
        Compiler().emitLlvm(
            "fun f() -> i64 { return h'FF'i64 } act main -> i32 { val m = b'1010; val p = o'644;  return 0 }",
        )
    }

    // ----- 进制字面量在 match 模式位置 -----

    @Test
    fun radixLiteralInMatchPattern() = this run """
    act main -> i32 {
        val a = match 10 { h'0A => 1 _ => 0 }
        val b = match 5 { b'101 => 1 _ => 0 }
        val c = match 420 { o'644 => 1 _ => 0 }
        print(a + b + c)
        return 0
    }
    """ expect "3\n"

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

    // ----- 虚数/四元数字面量:仅解析，编译拒绝 -----

    @Test
    fun imaginaryLiteralParses() {
        assertEquals(NumLit.Imaginary('i', RationalNumber.ONE, null), NumberLiterals.parse("1i"))
        assertEquals(NumLit.Imaginary('j', RationalNumber.of(3, 2), null), NumberLiterals.parse("1.5j"))
        assertEquals(NumLit.Imaginary('k', RationalNumber.of(7), null), NumberLiterals.parse("7k"))
    }

    @Test
    fun imaginaryLiteralWithSuffixParses() {
        assertEquals(NumLit.Imaginary('i', RationalNumber.ONE, "i32"), NumberLiterals.parse("1i'i32"))
        assertEquals(NumLit.Imaginary('j', RationalNumber.of(2), "f64"), NumberLiterals.parse("2j'f64"))
        assertEquals(NumLit.Imaginary('k', RationalNumber.of(3), "u64"), NumberLiterals.parse("3k'u64"))
    }

    @Test
    fun imaginaryLiteralRejectedInCompile() {
        val e = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main -> i32 { val x = 1i; return 0 }")
        }
        assertTrue(e.message.orEmpty().contains("暂不支持虚数/四元数字面量"))
    }

    @Test
    fun imaginaryLiteralRejectedInPattern() {
        val e = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main -> i32 { val x = match 1 { 1i => 1 _ => 0 }; return x }")
        }
        assertTrue(e.message.orEmpty().contains("不支持虚数/四元数"))
    }

    // ----- 进制小数:h'123.456'f32 / b'1.1'f64 -----

    @Test
    fun radixFloatLiteralWithSuffix() {
        // 0x123 = 291, 0x456 = 1110, scale = 16^3 = 4096 -> 291.27099609375
        assertEquals(NumLit.Flt(RationalNumber.of(1193046, 4096), "f32"), NumberLiterals.parse("h'123.456'f32"))
        assertEquals(NumLit.Flt(RationalNumber.of(3, 2), "f64"), NumberLiterals.parse("b'1.1'f64"))
        assertEquals(NumLit.Flt(RationalNumber.of(1, 2), null), NumberLiterals.parse("h'0.8"))
    }

    @Test
    fun radixFloatLiteralRejectsInvalid() {
        assertTrue(NumberLiterals.parse("h'g.1'f32") is NumLit.Bad)
        assertTrue(NumberLiterals.parse("h'1.2.3'f32") is NumLit.Bad)
        assertTrue(NumberLiterals.parse("b'1.2'f64") is NumLit.Bad)
        assertTrue(NumberLiterals.parse("h'.'f32") is NumLit.Bad)
    }

    @Test
    fun radixFloatLiteralEndToEnd() {
        // f32 会被舍入，不检查精确打印值，只保证编译通过
        Compiler().emitLlvm("""
        act main -> i32 {
            val f = h'123.456'f32
            val b = b'1.1'f64
            print(f); print(b)
            return 0
        }
        """)
    }

    // ----- 循环小数 r 标记:0.1r6 → 1/6 -----

    @Test
    fun repeatingDecimalParses() {
        // 0.r3 = 3/9 = 1/3
        assertEquals(NumLit.Flt(RationalNumber.of(1, 3), null), NumberLiterals.parse("0.r3"))
        // 0.1r6 = (16-1)/(100-10) = 15/90 = 1/6
        assertEquals(NumLit.Flt(RationalNumber.of(1, 6), null), NumberLiterals.parse("0.1r6"))
        // 12.34r56 = 12 + (3456-34)/(10000-100) = 12 + 3422/9900
        assertEquals(NumLit.Flt(RationalNumber.of(122222, 9900), null), NumberLiterals.parse("12.34r56"))
    }

    @Test
    fun repeatingDecimalWithSuffix() {
        assertEquals(NumLit.Flt(RationalNumber.of(1, 3), "f64"), NumberLiterals.parse("0.r3'f64"))
        assertEquals(NumLit.Flt(RationalNumber.of(1, 6), "f32"), NumberLiterals.parse("0.1r6'f32"))
    }

    @Test
    fun repeatingDecimalRejectsInvalid() {
        assertTrue(NumberLiterals.parse("0.r") is NumLit.Bad)                              // 循环节为空
        assertTrue(NumberLiterals.parse("0.1ra") is NumLit.Bad)                              // 循环节含非法字符
        assertTrue(NumberLiterals.parse("b'1r1") is NumLit.Bad)                              // 进制下不支持循环小数
        assertTrue(NumberLiterals.parse("0.1r6'f32'f64") is NumLit.Bad)                      // 双后缀
    }

    @Test
    fun repeatingDecimalEndToEnd() {
        // 只保证编译通过，浮点打印精度不做断言
        Compiler().emitLlvm("""
        act main -> i32 {
            val x = 0.r3'f64
            val y = 0.1r6'f64
            print(x); print(y)
            return 0
        }
        """)
    }

    // 有符号类型的最小值:`-2^(w-1)` 的带后缀写法。取负的字面量恰好是 2^(w-1) 时去糖折叠成
    // 负字面量——此前留下 UnaryMinus(字面量 2^(w-1)),实例化的值域检查只看字面量本身,
    // `-2147483648'i32` 被拒(字面量 2147483648 超出 i32 值域)。不带负号的同一个字面量照旧越界。
    @Test
    fun signedMinimumLiteral() {
        this run """
            act main -> i32 {
                val a = -2147483648'i32
                val b: i8 = -128'i8
                val c = -9223372036854775808'i64
                print(a)
                print(b as i32)
                print(c)
                print(a - 1)
                return 0
            }
        """ expect "-2147483648\n-128\n-9223372036854775808\n2147483647\n"
        this run "act main -> i32 { val x = 2147483648'i32 ; return 0 }" compile "超出 i32 值域"
    }
}
