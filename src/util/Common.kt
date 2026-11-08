package lumos.util

/**
 * 数字字面量的统一解析（表达式字面量与 match 模式共用）。
 *
 * 文法（LumosLexer.g4）已限定进入解析的文本形态：
 *   INT   = DIGIT+ ('_' [iu] DIGIT+)?            如 123 / 42_i64 / 1_u8
 *   FLOAT = DIGIT+ '.' DIGIT+ ('_' 'f' DIGIT+)?  如 1.5 / 2.0_f64
 *
 * 这里负责把文本拆成「数值 + 类型后缀」并完成数值转换：
 * - `'_'` 作为后缀分隔符的约定收口在此，调用方不再各自 split；
 * - 溢出（超出 Long / Double 表示范围）与结构异常（空后缀、多 `_`）
 *   返回 [ParsedNumber.Invalid]，由调用方走 UnsupportedExpr 等既有通道报告，
 *   避免 toLong() / toDouble() 直接抛 NumberFormatException 炸掉编译器；
 * - 后缀到 SemaType 的映射不属于解析职责，仍由 Check 的
 *   intLitType / floatLitType 负责。
 */
sealed interface ParsedNumber<out T> {
    /** 解析成功：value 已完成数值转换；tag 为 '_' 之后的类型后缀（null = 未写）。 */
    data class Ok<out T>(val value: T, val tag: String?) : ParsedNumber<T>

    /** 文本不合法或数值不可表示；reason 面向使用者，可直接进入诊断。 */
    data class Invalid(val reason: String) : ParsedNumber<Nothing>
}

object NumberLiterals {
    /** 整数字面量：值装不进 i64 时报 Invalid（tag 只拆分不解释）。 */
    fun parseInt(raw: String): ParsedNumber<Long> {
        val (digits, tag) = splitSuffix(raw)
        shapeError(digits, tag)?.let { return invalid(raw, it) }
        val value = digits.toLongOrNull() ?: return invalid(raw, "整数超出 i64 表示范围")
        return ParsedNumber.Ok(value, tag)
    }

    /** 浮点字面量：值超出 f64 范围（toDouble 得到 Infinity）时报 Invalid。 */
    fun parseFloat(raw: String): ParsedNumber<Double> {
        val (digits, tag) = splitSuffix(raw)
        shapeError(digits, tag)?.let { return invalid(raw, it) }
        val value = digits.toDoubleOrNull() ?: return invalid(raw, "浮点数不合法")
        if (value.isInfinite()) return invalid(raw, "浮点数超出 f64 表示范围")
        return ParsedNumber.Ok(value, tag)
    }

    /**
     * 进制数字字面量：b'1010 / o'644 / h'e03，可选类型后缀（h'FF_i64）。
     *
     * 词法（RADIX_INT）只圈定形态，字符集合法性在此按进制校验——
     * 非法位（如 b'102 的 2）得到点名诊断，而不是被撕成 NAME+CHAR 后的意外语法错误。
     * 产出与十进制相同的 value+tag，后缀到类型的映射仍由 Check 负责。
     */
    fun parseRadix(raw: String): ParsedNumber<Long> {
        val (base, baseLabel) = when (raw.first()) {
            'b' -> 2 to "二进制"
            'o' -> 8 to "八进制"
            'h' -> 16 to "十六进制"
            else -> return invalid(raw, "未知进制前缀")
        }
        val (digits, tag) = splitSuffix(raw.substring(2))
        shapeError(digits, tag)?.let { return invalid(raw, it) }
        if (digits.any { Character.digit(it, base) < 0 }) {
            return invalid(raw, "存在非法${baseLabel}位")
        }
        val value = digits.toLongOrNull(base) ?: return invalid(raw, "整数超出 i64 表示范围")
        return ParsedNumber.Ok(value, tag)
    }

    /** "123_i64" -> ("123", "i64")；"123" -> ("123", null)。 */
    private fun splitSuffix(raw: String): Pair<String, String?> {
        val parts = raw.split('_', limit = 2)
        return parts[0] to parts.getOrNull(1)
    }

    /** 文法正常时不可达的结构异常兜底（如手写测试或未来文法放宽）。 */
    private fun shapeError(digits: String, tag: String?): String? = when {
        digits.isEmpty() -> "数字部分为空"
        tag == "" -> "'_' 之后缺少类型后缀"
        tag != null && '_' in tag -> "类型后缀不能包含 '_'"
        else -> null
    }

    private fun invalid(raw: String, why: String): ParsedNumber.Invalid =
        ParsedNumber.Invalid("$why: $raw")
}

/**
 * 字符字面量的统一解析（与 [NumberLiterals] 同构的两形态）：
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
        val value = raw.drop(2).toLongOrNull(16)
            ?: return ParsedNumber.Invalid("码点书写不合法: $raw")
        if (value > 0x10FFFFL) return ParsedNumber.Invalid("码点超出 Unicode 上限: $raw")
        if (value in 0xD800..0xDFFFL) return ParsedNumber.Invalid("码点位于代理区，不是标量值: $raw")
        return ParsedNumber.Ok(value.toInt(), null)
    }
}
