// 语义类型(SemaType 族):Check 之后的类型表示,Core 与后端只消费这一层。
package lumos.ast

sealed interface SemaType {
    /**
     * N 位二进制数据 + 运算能力集（源码书写 i32/u8/f64… 在 resolveType 处映射为 Bits，
     * Core 与以下层只见能力，不再按类型名匹配运算规则）。
     *
     * 能力组合全部合法——不一定有对应的源码书写形态，是为将来数值类型
     * （仅按位的 flags、仅判等类型等）预留的表示接口；书写侧的宽度白名单
     * 与 arith 组合在 resolveType 校验（整数 {8,16,32,64}，浮点 {32,64}）。
     */
    data class Bits(
        val width: Int,
        /** 按位二进制运算（& | ^ ~）。 */
        val bitwise: Boolean,
        /** 移位运算（<< >>，LLVM 语义：同宽操作数，移位量超界 poison）。 */
        val shift: Boolean,
        /** 算术及数值比较；==/!= 不属于此（任何类型永远可判等，浮点走 oeq）。 */
        val arith: NumArith,
    ) : SemaType

    data object Bool : SemaType
    data object Char : SemaType
    data object Unit : SemaType
    data object Error : SemaType

    /** 元素平铺的托管数组（rt type_id 2，RT_BLOB）；第一版元素为标量。 */
    data class Array(val elem: SemaType) : SemaType
    data object Str : SemaType

    /** 静态字符串：NUL 结尾的只读字节，零分配、无所有权；见 docs/enum-table.md。 */
    data object Name : SemaType
    data class Mark(val name: String) : SemaType
    data class Struct(val name: String) : SemaType
    data class Variant(val name: String) : SemaType
    data class Or(val ok: SemaType, val err: SemaType) : SemaType
    data class Fun(
        val params: List<SemaType>, val ret: SemaType, val color: Color,
        val immediate: Boolean = false,
    ) : SemaType

    companion object {
        val I32 = Bits(32, bitwise = true, shift = true, arith = NumArith.Signed)
        val I64 = Bits(64, true, true, NumArith.Signed)
        val U8 = Bits(8, true, true, NumArith.Unsigned)
        val F64 = Bits(64, bitwise = false, shift = false, arith = NumArith.Float)
    }
}

/** 数值运算能力类别；None 为"仅按位/仅移位/仅判等"的将来类型预留。 */
enum class NumArith { None, Signed, Unsigned, Float }

/** 数值类型（Bits;arith 能力可为 None——仅按位类型也属于数值域）。 */
val SemaType.isNumeric: Boolean get() = this is SemaType.Bits

/** 无符号整数（扩展/舍入/比较/除法选零扩展一侧）；char 是标量值，按非负处理。 */
val SemaType.isUnsignedInt: Boolean get() = (this as? SemaType.Bits)?.arith == NumArith.Unsigned || this == SemaType.Char

val SemaType.signedness: Signedness get() = if (this.isUnsignedInt) Signedness.Unsigned else Signedness.Signed

/** 数值比较的提升对齐(返回比较应使用的公共类型;不可提升返回 null)。 */
fun promoteCompare(a: SemaType, b: SemaType): SemaType? {
    if (a == b && a.isNumeric) return a
    if (a == SemaType.Char && b == SemaType.Char) return a
    fun norm(t: SemaType) = if (t == SemaType.Char) SemaType.I32 else t
    val a2 = norm(a)
    val b2 = norm(b)
    if (!a2.isNumeric || !b2.isNumeric) return null
    val ab = a2 as SemaType.Bits
    val bb = b2 as SemaType.Bits
    // 浮点与整数互不提升（现状：跨域比较要求先显式 cast）。
    if (ab.arith == NumArith.Float || bb.arith == NumArith.Float) return null
    // 宽者优先;同宽混合符号时对齐到有符号一侧（零扩展后的无符号值在带符号域安全）。
    return when {
        ab.width > bb.width -> a2
        ab.width < bb.width -> b2
        ab.arith == NumArith.Signed -> a2
        else -> b2
    }
}
