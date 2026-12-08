package lumos.ast

/**
 * 数值域转换的语义分类(属性矩阵见 docs/conversions.md)。
 *
 * 判定规则(整数宽度 w 指有效位;char 按其 i32 标量语义参与):
 *  - 同类型：不产生转换(null);
 *  - 整→整扩展：无符源(值域映入目标)或有符→有符，值保持；有符→无符
 *    (负值按符号扩展后的位模式解释)是规范化——来回在低位上稳定;
 *  - 整→整收缩：规范化(截断；含符号组合，来回在保留位上稳定);
 *  - 同宽异符号：重解释(位不变，值可能变，如 u32 的最高位在 i32 是符号);
 *  - 整→浮：宽度在浮点精确界限内(f64 53 位 / f32 24 位)值保持，否则规范化;
 *  - 浮→整 / 浮收缩：规范化(舍入与越界);
 *  - 浮扩展：值保持;
 *  - char→数值：码点标量(i32 语义)按宽窄归类；数值→char 由 Check 拒绝(chr())。
 *
 * [View] 与 [Unrestricted] 在数值域没有生产者，为将来语法(切片视图、对象转换)预留。
 */
object ConversionClassify {

    /** f64 的尾数 52 + 隐含 1;f32 为 23 + 1。整数宽度不超过该界限时全部值可精确表示。 */
    private const val F64_EXACT_BITS = 53
    private const val F32_EXACT_BITS = 24

    /**
     * 同宽浮点↔整数:位重解释形态可用(浮点位模式搬运——浮点打印/位分解的
     * 基础通道,如 f64 bitcast u64 提指数/尾数)。与 to(取整/转浮)的值转换
     * 并存——数值语义按语法位(as/to/bitcast)分派,判定只认类型对。
     */
    fun isFloatIntBitcastPair(from: SemaType, to: SemaType): Boolean {
        val f = from as? SemaType.Bits ?: return false
        val t = to as? SemaType.Bits ?: return false
        return f.width == t.width && (f.arith == NumArith.Float) != (t.arith == NumArith.Float)
    }

    fun classify(from: SemaType, to: SemaType): ConversionKind? {
        if (from == to) return null
        val f = bitsOf(from) ?: return null
        val t = bitsOf(to) ?: return null
        return when {
            f.isFloat || t.isFloat -> floatSide(f, t)
            else -> intToInt(f, t)
        }
    }

    private class Bits(val width: Int, val unsigned: Boolean, val isFloat: Boolean, val isChar: Boolean)

    private fun bitsOf(ty: SemaType): Bits? = when (ty) {
        is SemaType.Bits -> Bits(ty.width, ty.arith == NumArith.Unsigned, ty.arith == NumArith.Float, false)
        SemaType.Char -> Bits(32, unsigned = false, isFloat = false, isChar = true)
        else -> null
    }

    private fun intToInt(f: Bits, t: Bits): ConversionKind = when {
        // char 是值域受限的标量(合法码点 0..0x10FFFF),不是任意位模式:
        // char -> 同宽数值,值域映入无损,是值保持而非重解释。
        // (数值 -> char 由 Check 拒绝,该方向归类不被使用。)
        f.width == t.width && f.isChar -> ConversionKind.ValuePreserving

        f.width == t.width -> ConversionKind.Reinterpretation

        f.width < t.width -> when {
            // 无符源:值域映入任何更宽目标(含混合符号),零扩展保持值。
            f.unsigned -> ConversionKind.ValuePreserving
            // 有符→有符:符号扩展保持值。
            !t.unsigned -> ConversionKind.ValuePreserving
            // 有符→无符:负值按符号扩展后的位模式重新解释,来回在低位上稳定。
            else -> ConversionKind.Canonicalizing
        }

        else -> ConversionKind.Canonicalizing
    }

    private fun floatSide(f: Bits, t: Bits): ConversionKind = when {
        // 整 → 浮:精确界限内全部整数值可精确表示,值保持;否则舍入,规范化。
        !f.isFloat && t.isFloat -> {
            val exact = if (t.width == 64) F64_EXACT_BITS else F32_EXACT_BITS
            if (f.width <= exact) ConversionKind.ValuePreserving else ConversionKind.Canonicalizing
        }

        // 浮 → 整:舍入并截断到目标值域,规范化。
        f.isFloat && !t.isFloat -> ConversionKind.Canonicalizing

        // 浮 → 浮:扩展保持值,收缩舍入。
        f.isFloat && t.isFloat ->
            if (f.width < t.width) ConversionKind.ValuePreserving else ConversionKind.Canonicalizing

        // 不可达(floatSide 只在浮侧调用);防御兜底。
        else -> ConversionKind.Unrestricted
    }
}
