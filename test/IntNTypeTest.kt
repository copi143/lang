package lumos

import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.isNumeric
import lumos.ast.isUnsignedInt
import lumos.ast.promoteCompare
import lumos.low.CoreToLow
import lumos.ast.low.LowType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 数值类型基建冒烟：SemaType.Bits(width, bitwise, shift, arith) 能力集表示下，
 * 将来开放新宽度（u16/f32…）时 Core 以下链路的映射行为在此锁定。
 * 源码书写的宽度白名单与能力组合在 resolveType 校验（整数 {8,16,32,64}，浮点 {32,64}）；
 * Bits 本身允许任意组合，为将来类型（仅按位 flags 等）预留表示。
 */
class IntNTypeTest {
    private val ctx = CoreToLow()

    @Test
    fun companionAliasesKeepExistingSemantics() {
        // companion val 与旧单例同名同值域：既有引用与相等比较语义不变。
        assertTrue(SemaType.I32 == SemaType.Bits(32, bitwise = true, shift = true, arith = NumArith.Signed))
        assertTrue(SemaType.I64 == SemaType.Bits(64, true, true, NumArith.Signed))
        assertTrue(SemaType.U8 == SemaType.Bits(8, true, true, NumArith.Unsigned))
        assertTrue(SemaType.F64 == SemaType.Bits(64, bitwise = false, shift = false, arith = NumArith.Float))
        assertEquals(32, SemaType.I32.width)
        assertEquals(NumArith.Signed, SemaType.I32.arith)
        assertEquals(NumArith.Unsigned, SemaType.U8.arith)
        assertEquals(NumArith.Float, SemaType.F64.arith)
    }

    @Test
    fun arbitraryWidthsMapToLowType() {
        // 整数按 Int(width)、浮点按 Float(width) 映射存储形态;
        // 能力由 cast kind / 谓词显式携带(LowType 只描述存储)。
        assertEquals(LowType.Int(16), ctx.lowTypeOf(SemaType.Bits(16, true, true, NumArith.Unsigned)))
        assertEquals(LowType.Float(32), ctx.lowTypeOf(SemaType.Bits(32, false, false, NumArith.Float)))
        assertEquals(LowType.Float(64), ctx.lowTypeOf(SemaType.F64))
        // 非常规组合(预留接口)也能表示与映射。
        assertEquals(LowType.Int(8), ctx.lowTypeOf(SemaType.Bits(8, true, true, NumArith.None)))
    }

    @Test
    fun arrayElemBytesCoversFutureWidths() {
        assertEquals(2, ctx.arrayElemBytes(SemaType.Bits(16, true, true, NumArith.Unsigned)))
        assertEquals(8, ctx.arrayElemBytes(SemaType.I64))
        assertEquals(8, ctx.arrayElemBytes(SemaType.F64))
    }

    @Test
    fun signednessDrivesExtensionDecisions() {
        // 扩展方向按类型携带的 arith 选 ZExt/SExt,不再按类型名匹配。
        assertTrue(isUnsignedInt(SemaType.Bits(16, true, true, NumArith.Unsigned)))
        assertTrue(!isUnsignedInt(SemaType.Bits(16, true, true, NumArith.Signed)))
        assertTrue(isNumeric(SemaType.Bits(16, true, true, NumArith.None)))
        assertTrue(isNumeric(SemaType.F64))
    }

    @Test
    fun comparePromotionPrefersWiderThenSigned() {
        val u16 = SemaType.Bits(16, true, true, NumArith.Unsigned)
        // 宽者优先;同宽混合符号对齐到有符号一侧(零扩展后在带符号域安全)。
        assertEquals(SemaType.I32, promoteCompare(u16, SemaType.I32))
        assertEquals(SemaType.Bits(16, true, true, NumArith.Signed), promoteCompare(u16, SemaType.Bits(16, true, true, NumArith.Signed)))
        // 浮点与整数互不提升(跨域比较要求显式 cast)。
        assertEquals(null, promoteCompare(SemaType.F64, SemaType.I32))
        assertEquals(SemaType.F64, promoteCompare(SemaType.F64, SemaType.F64))
        // 同型不提升(谓词侧按无符号性分派)。
        assertEquals(u16, promoteCompare(u16, u16))
    }
}
