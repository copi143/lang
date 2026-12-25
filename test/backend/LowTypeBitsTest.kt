package lumos

import lumos.ast.low.*
import kotlin.test.Test
import kotlin.test.assertEquals

/** LowType.effectiveBits：有效 bit 数统计（不含 ABI 对齐/填充）。 */
class LowTypeBitsTest {
    @Test
    fun scalarWidthsAreEffectiveBits() {
        assertEquals(1, LowI1.effectiveBits)
        assertEquals(8, LowI8.effectiveBits)
        assertEquals(16, LowType.Int(16).effectiveBits)
        assertEquals(128, LowType.Int(128).effectiveBits)
        assertEquals(32, LowF32.effectiveBits)
        assertEquals(64, LowType.Float(64).effectiveBits)
    }

    @Test
    fun pointerCountsTargetPointerWidth() {
        assertEquals(64, LowType.Ptr(null).effectiveBits)
        assertEquals(64, LowType.Ptr(LowI8).effectiveBits)
    }

    @Test
    fun aggregatesSumWithoutPadding() {
        val s = LowType.Struct("S", listOf(LowI1, LowI8, LowType.Int(3)))
        assertEquals(12, s.effectiveBits)
        assertEquals(96, LowType.Array(LowI8, 12).effectiveBits)
        assertEquals(64, LowType.Vector(LowType.Int(16), 4).effectiveBits)
        assertEquals(4, LowType.Vector(LowI1, 4).effectiveBits)
    }

    @Test
    fun resultIncludesTagAndBothPayloads() {
        val r = LowType.Result(LowI32, LowI8)
        assertEquals(32 + 32 + 8, r.effectiveBits)

        // 嵌套 Result 逐层累加（内层 tag 也计入）。
        val nested = LowType.Result(LowType.Result(LowI8, LowI8), LowI1)
        assertEquals(32 + (32 + 8 + 8) + 1, nested.effectiveBits)
    }

    @Test
    fun functionTypeHasNoStoredBits() {
        assertEquals(0, LowType.Func(listOf(LowI32), LowI32).effectiveBits)
        assertEquals(0, LowType.Func(emptyList(), null).effectiveBits)
    }

    @Test
    fun scalableVectorUsesVscaleLowerBound() {
        val v = LowType.Vector(LowType.Int(16), 8, scalable = true)
        assertEquals(16 * 8, v.effectiveBits)
    }
}
