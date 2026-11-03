package lang

import lang.ast.SemaType
import lang.ast.isNumeric
import lang.ast.isUnsignedInt
import lang.ast.promoteCompare
import lang.low.CoreToLow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * intN/uintN 类型基建冒烟：SemaType.Int(width, signed) 参数化后，
 * 将来开放新宽度（u16/i128…）时 Core 以下链路的映射行为在此锁定。
 * 语言前端的书写（字面量/类型名）仍限 i32/i64/u8。
 */
class IntNTypeTest {
    private val ctx = CoreToLow()

    @Test
    fun companionAliasesKeepExistingSemantics() {
        // companion val 与旧 data object 同名同值域：既有引用与相等比较语义不变。
        assertTrue(SemaType.I32 == SemaType.Int(32))
        assertTrue(SemaType.I64 == SemaType.Int(64))
        assertTrue(SemaType.U8 == SemaType.Int(8, signed = false))
        assertEquals(32, SemaType.I32.width)
        assertTrue(SemaType.I32.signed)
        assertTrue(!SemaType.U8.signed)
    }

    @Test
    fun arbitraryWidthsMapToLowType() {
        // 任意宽度直接映射存储形态；signedness 由 cast kind 显式携带。
        assertEquals(
            lang.ast.low.LowType.Int(16),
            ctx.lowTypeOf(SemaType.Int(16, signed = false)),
        )
        assertEquals(
            lang.ast.low.LowType.Int(128),
            ctx.lowTypeOf(SemaType.Int(128)),
        )
    }

    @Test
    fun arrayElemBytesCoversFutureWidths() {
        assertEquals(2, ctx.arrayElemBytes(SemaType.Int(16, signed = false)))
        assertEquals(8, ctx.arrayElemBytes(SemaType.Int(64)))
        assertEquals(16, ctx.arrayElemBytes(SemaType.Int(128)))
    }

    @Test
    fun signednessDrivesExtensionDecisions() {
        // 扩展方向按类型携带的 signed 选 ZExt/SExt,不再按类型名匹配。
        assertTrue(isUnsignedInt(SemaType.Int(16, signed = false)))
        assertTrue(!isUnsignedInt(SemaType.Int(16)))
        assertTrue(isNumeric(SemaType.Int(16, signed = false)))
    }

    @Test
    fun comparePromotionPrefersWiderThenSigned() {
        val u16 = SemaType.Int(16, signed = false)
        // 宽者优先;同宽混合符号对齐到有符号一侧(零扩展后在带符号域安全)。
        assertEquals(SemaType.I32, promoteCompare(u16, SemaType.I32))
        assertEquals(SemaType.Int(16), promoteCompare(u16, SemaType.Int(16)))
        assertEquals(SemaType.I32, promoteCompare(SemaType.Int(16), SemaType.I32))
        // 同型不提升(谓词侧按无符号性分派)。
        assertEquals(u16, promoteCompare(u16, u16))
    }
}
