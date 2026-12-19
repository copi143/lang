package lumos

import lumos.jvm.rt.Rt
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * JVM 运行时里与平台无关的辅助例程，逐项对照原生运行时：浮点的 `%g` 格式（输出与
 * lm_fmt_f64 逐字节一致）。
 *
 * 已知的原生偏差（不在对照集里，JVM 侧按 lm_fmt.c 写明的契约——glibc `%g`、half-even——实现）：
 * 平局舍入不一致（`1234565`、`1.015625`、`0.001953125` 的结果与 half-even 相反，而 `1234555`、`999999.5` 又不进位），
 * 以及进位超出 6 位有效数字时丢高位（`999999.6` 打出 `000000`、`9.999995` 打出 `0`）。
 */
class JvmRuntimeFormatTest : LumosTest() {

    @Test
    fun formatF64MatchesTheNativeRuntime() {
        // (lumos 表达式, 同一个 double 的 Kotlin 写法)
        val cases = listOf(
            "0.5" to 0.5, "2.5" to 2.5, "-1.0" to -1.0, "100.0" to 100.0, "0.1" to 0.1,
            "0.0001" to 0.0001, "0.00001" to 0.00001, "123456.0" to 123456.0, "1234567.0" to 1234567.0,
            "100000.0" to 100000.0, "1000000.0" to 1000000.0, "10000000.0" to 10000000.0,
            "123456.789" to 123456.789, "3.14159265358979" to 3.14159265358979,
            "1.0 / 3.0" to (1.0 / 3.0), "0.1 + 0.2" to (0.1 + 0.2),
            "1.5 / 1000000.0" to (1.5 / 1000000.0), "1.5 / 10000000000.0" to (1.5 / 10000000000.0),
            "1.0 / 4000000.0" to (1.0 / 4000000.0), "0.1 + 0.7" to (0.1 + 0.7),
            "1.1 + 2.2n17" to (1.1 + 2.2e-17), "3.14159265" to 3.14159265, "2.718281828459045" to 2.718281828459045,
            "1.41421356" to 1.41421356, "123.4565" to 123.4565, "100.25" to 100.25, "9.9999949" to 9.9999949, "2.5 * 1000000000.0" to (2.5 * 1000000000.0),
            "0.000001" to 0.000001, "0.0000001" to 0.0000001, "0.00000001" to 0.00000001,
            "1024.0" to 1024.0, "-2.75" to -2.75, "-1234567.5" to -1234567.5,
            "999999.0" to 999999.0, "0.0078125" to 0.0078125,
            "2.0 * 3.0" to (2.0 * 3.0),
        )
        val src = "act main -> i32 {\n" + cases.joinToString("") { "    print(${it.first})\n" } + "    return 0\n}\n"
        val native = LlvmTestSupport.jitRun(src).split('\n').dropLast(1)
        assertEquals(cases.size, native.size, native.toString())
        for ((i, c) in cases.withIndex()) {
            assertEquals(native[i], Rt.formatF64(c.second), "表达式 ${c.first}")
        }
    }

    @Test
    fun formatF64Specials() {
        assertEquals("0", Rt.formatF64(0.0))
        assertEquals("-0", Rt.formatF64(-0.0))
        assertEquals("inf", Rt.formatF64(Double.POSITIVE_INFINITY))
        assertEquals("-inf", Rt.formatF64(Double.NEGATIVE_INFINITY))
        assertEquals("nan", Rt.formatF64(Double.NaN))
        assertEquals("1e+21", Rt.formatF64(1e21))
        assertEquals("1.5e-07", Rt.formatF64(1.5e-7))
    }
}
