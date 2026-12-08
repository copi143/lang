package lumos

import lumos.entry.Compiler
import lumos.shared.target.Target
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 浮点打印(纯 Lumos 实现):`rt_print_f64.lm` 的 %g 六位有效数字——逐字符
 * lm_putc,无 malloc/无 Ryu 大表,裸机通道全可用(print(f64) 不再引用
 * lm_fmt.c 的 malloc 链)。f32 经 FpExt 到 f64 复用同通道。
 * 精度:归一循环带 f64 累计舍入,末位可能差 1(与 glibc %g 的逐字节一致
 * 是 d2exp 精确化的后续目标)。
 */
class FloatPrintTest : LumosTest() {

    private val cases = listOf(
        "1.5" to "1.5",
        "0.1" to "0.1",
        "100000.0" to "100000",
        "1234567.0" to "1.23457e+06",
        "0.00001" to "1e-05",
        "-2.5" to "-2.5",
        "0.0" to "0",
        "1.0 / 3.0" to "0.333333",
        "100.0" to "100",
        "123456789.0" to "1.23457e+08",
    )

    @Test
    fun g6FormatViaLumos() {
        for ((expr, expected) in cases) {
            val src = "act main -> i32 { print($expr); return 0 }"
            val out = runProgram(src)
            assertTrue(out.contains(expected), "print($expr) 应含 $expected,实际:\n$out")
        }
    }

    @Test
    fun f32SharesF64Channel() {
        // f32 打印经 FpExt 提升到 f64 复用同通道。
        val src = "act main -> i32 { print(0.25'f32); return 0 }"
        val out = runProgram(src)
        assertTrue(out.contains("0.25"), "f32 打印复用 f64 通道,实际:\n$out")
    }

    @Test
    fun bareMetalFloatPrintLinksAndRuns() {
        // 裸机端到端:print(f64) 曾因 lm_fmt.c 的 malloc 链直接链失败;
        // lumos 版逐字符输出后全通道可用(qemu-system 或工具链缺席即跳过)。
        val src = """
            act main -> i32 {
                print(1.5)
                print(0.1)
                print(1234567.0)
                print(-2.5)
                return 0
            }
        """.trimIndent()
        val out = LlvmTestSupport.bareMetalRun(src, Target.byKey("thumbv7m")!!) ?: return
        for (expected in listOf("1.5", "0.1", "1.23457e+06", "-2.5")) {
            assertTrue(expected in out, "裸机 USART1 应输出 $expected,实际:\n$out")
        }
    }
}
