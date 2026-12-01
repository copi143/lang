package lumos.shared

/**
 * 字符字面量的统一解析（与 [lumos.shared.num.NumberLiterals] 同构的两形态）：
 *
 *   CHAR      = '\'' ~[\r\n]               如 'A / '字 / '' / '\
 *   CHAR_CODE = '\\' '\'' HEX+             如 \'00 / \'1b / \'1F600
 *
 * - 直接形态按 code point 取值（词法保证恰一个码点，UTF-32 心智，无代理对特判）；
 * - 码点形态按十六进制标量解释，校验 Unicode 标量域（上限 U+10FFFF、代理区非法）；
 * - 与旧 `'x'` 形态不同：不存在"未知转义"（形态即语义），不再有静默兜底。
 */
object CharLiterals {
    /** 'A / '字 / ''：撇号后取一个码点。词法已保证形态，无失败路径。 */
    fun parseDirect(raw: String): Int = raw.codePointAt(1)

    /** \'00 / \'1F600：十六进制码点书写；tag 恒为 null（char 无类型后缀）。 */
    fun parseCode(raw: String): ParsedNumber<Int> {
        val value = raw.drop(2).toLongOrNull(16) ?: return ParsedNumber.Invalid("码点书写不合法: $raw")
        if (value > 0x10FFFFL) return ParsedNumber.Invalid("码点超出 Unicode 上限: $raw")
        if (value in 0xD800..0xDFFFL) return ParsedNumber.Invalid("码点位于代理区，不是标量值: $raw")
        return ParsedNumber.Ok(value.toInt())
    }
}
