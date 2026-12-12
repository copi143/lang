package lumos.shared.num

import java.math.BigInteger

sealed interface NumLit {
    /** 十进制/进制整数;tag 为 ' 后缀(null = 未写);值任意精度。 */
    data class Int(val value: BigInteger, val tag: String?) : NumLit

    /** 浮点字面量：有限值精确保留，f' 位形态直接保存 IEEE bits；目标类型确定后才舍入。 */
    data class Flt(val value: FloatLiteral, val tag: String?) : NumLit {
        constructor(value: RationalNumber, tag: String?) : this(FloatLiteral.Finite(value), tag)
    }

    /** 虚数/四元数字面量(仅解析，编译期拒绝):kind 为 i/j/k，value 精确为有理数。 */
    data class Imaginary(val kind: Char, val value: RationalNumber, val tag: String?) : NumLit

    /** 文本不合法或数值不可表示;reason 面向使用者，可直接进入诊断。 */
    data class Bad(val reason: String) : NumLit
}
