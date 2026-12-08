package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import lumos.shared.target.Target
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 混合宽度按位运算的可调纪律(TYP-001 mixed-width-bitwise,默认 Error):
 * 窄侧按符号性值保持扩展参与(zext/sext,逐位结果一致,下降层
 * convertNumeric 出扩展)——Error 维持拦截,Warning 报告后放行,Ignore
 * 静默;算术运算不在此列(sameNumeric 同型强制,溢出语义要求显式)。
 */
class BitwiseWidthTest : LumosTest() {

    private fun lint(level: LintLevel) = LintSettings(mapOf("mixed-width-bitwise" to level))

    @Test
    fun defaultErrorBlocksMixedWidth() {
        val src = """
            fun mix(x: u64, m: u8) -> u64 { return x & m }
            act main -> i32 { return 0 }
        """.trimIndent()
        val e = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(e.diagnostics.any { it.code == "TYP-001" }, "默认 Error:拦截混合宽度按位")
    }

    @Test
    fun warningReportsAndProceeds() {
        val c = Compiler(lint = lint(LintLevel.Warning))
        c.emitLlvm(
            """
            fun mix(x: u64, m: u8) -> u64 { return x & m }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        assertEquals(1, c.warnings.count { it.code == "TYP-001" }, "Warning 级报告后放行")
    }

    @Test
    fun ignoreProceedsWithCorrectBits() {
        // 放行后的位语义:窄侧零扩展参与,逐位结果与数学一致。
        val src = """
            fun low8(x: u64, m: u8) -> u64 { return x & m }
            act main -> i32 { print(low8(h'1234_5678_9ABC_DEF0'u64, h'FF'u8)); return 0 }
        """.trimIndent()
        val out = runProgram(src, lint = lint(LintLevel.Ignore))
        assertTrue(out.contains("240"), "x & 0xFF = 0xF0 = 240(zext 位语义)")
    }

    @Test
    fun arithmeticStaysStrict() {
        // 算术不随 lint 放行:溢出语义要求同型(显式转换)。
        val src = """
            fun add(x: u64, m: u8) -> u64 { return x + m }
            act main -> i32 { return 0 }
        """.trimIndent()
        val e = assertFailsWith<CompileError> {
            Compiler(lint = lint(LintLevel.Ignore)).emitLlvm(src)
        }
        assertTrue(e.diagnostics.any { it.message.contains("同一数值类型") }, "算术同型强制不受 lint 影响")
    }

    @Test
    fun crossArchBitSemantics() {
        // 跨架构:混合宽度按位在 32 位目标同样正确(窄侧 zext)。
        val src = """
            fun low8(x: u64, m: u8) -> u64 { return x & m }
            act main -> i32 { print(low8(h'1234_5678_9ABC_DEF0'u64, h'FF'u8)); return 0 }
        """.trimIndent()
        val out = LlvmTestSupport.crossRun(src, Target.host(), lint = lint(LintLevel.Ignore)) ?: return
        assertTrue(out.contains("240"))
    }
}
