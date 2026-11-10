package lumos.util

/**
 * 数字字面量的统一解析(表达式字面量与 match 模式共用)。
 *
 * 文法(LumosLexer.g4)以单条 NUM 规则吃满最长匹配,进入解析的文本形态:
 *   十进制   = 数字位串,可带一个点(点后必须数字)  如 1_000 / 1.5 / 1.5'f64
 *   进制     = [bBoOhH]' + 位串                    如 b'1010 / h'deff_f32
 *   后缀     = 最后一个 ' 之后的类型名              如 123'i32 / 456'f32(无点浮点)
 *   分隔符   = 夹在位之间的 _(纯分组,解析时剥除)
 *
 * 职责边界:
 * - 后缀定界(')、分隔符校验、进制字符集、数值转换与溢出检查在此收口,
 *   错误返回 [NumLit.Bad],由调用方走 UnsupportedExpr 等既有通道点名报告
 *   (词法层永不撕裂,123'i32'a / 1_ / 1__0 / H'FF 都是一个 token 进来);
 * - 大写进制前缀整词识别并算出正常值,但按语言约定报错并建议小写写法;
 * - 后缀到 SemaType 的映射不属于解析职责,仍由 Check 的
 *   intLitType / floatLitType 负责(未知后缀原样透传,Check 点名)。
 */
/** 带失败通道的解析结果(字符字面量等仍用;数字字面量见 [NumLit])。 */
sealed interface ParsedNumber<out T> {
    data class Ok<out T>(val value: T) : ParsedNumber<T>
    data class Invalid(val reason: String) : ParsedNumber<Nothing>
}

sealed interface NumLit {
    /** 十进制/进制整数;tag 为 ' 后缀(null = 未写)。
     *  wide = 值经 ULong 兜底解析(真值在 [2^63, 2^64),位模式为负)——
     *  梯子按它区分"真负数折叠值"与"≥2^63 的正值"。 */
    data class Int(val value: Long, val tag: String?, val wide: Boolean = false) : NumLit

    /** 浮点(带点,或无点浮点后缀 456'f32 = 456.0)。 */
    data class Flt(val value: Double, val tag: String?) : NumLit

    /** 文本不合法或数值不可表示;reason 面向使用者,可直接进入诊断。 */
    data class Bad(val reason: String) : NumLit
}

object NumberLiterals {
    fun parse(raw: String): NumLit {
        // 进制前缀引号位(b'/o'/h' 的 '):后缀搜索必须跳过它,否则 h'deff_f32
        // 的前缀 ' 会被误认成后缀定界。
        val prefixQuote = if (raw.length >= 2 && raw[1] == '\'' && raw[0] in "bBfFoOhH") 1 else -1

        // ---- 后缀:前缀引号之后的最后一个 ';再往前不许有 '(双后缀整词点名) ----
        val q = raw.lastIndexOf('\'')
        var tag: String? = null
        if (q > prefixQuote) {
            val before = raw.substring(0, q)
            if ('\'' in before.drop(prefixQuote + 1)) return bad(raw, "后缀只能有一个('之后不能再有')")
            tag = raw.substring(q + 1)
            if (tag.isEmpty()) return bad(raw, "后缀 ' 之后缺少类型名")
            if ('_' in tag) return bad(raw, "类型后缀不能包含 '_'")
        }

        // ---- 进制:小写正式;大写整词识别、给值、点名建议小写 ----
        if (prefixQuote >= 0) {
            val prefix = raw[0]

            // f' 位形态浮点:位模式直译(0x3F800000 → 1.0),宽度由位数决定
            // (8 位十六进制 = f32,16 位 = f64);后缀冗余,拒。与值语义形态
            // (456'f32 / h'def'f32)互补——那两条路是数值转换,这条路是重解释。
            if (prefix == 'f' || prefix == 'F') {
                if (tag != null) return bad(raw, "f' 形态不接受类型后缀(宽度由位数决定)")
                val digits = stripSeparators(raw.substring(2))
                    ?: return bad(raw, "'_' 分隔符必须夹在数字位之间")
                if (digits.isEmpty() || digits.any { Character.digit(it, 16) < 0 }) {
                    return bad(raw, "存在非法十六进制位")
                }
                val width = when (digits.length) {
                    8 -> 32
                    16 -> 64
                    else -> return bad(raw, "f' 形态要求 8 位(f32)或 16 位(f64)十六进制位,得到 ${digits.length} 位")
                }
                // 位模式按无符号解释(0xC000… 的高位符号位是数据,不是符号)。
                val bits = digits.toULongOrNull(16)?.toLong() ?: return bad(raw, "位模式超出表示范围")
                val v = if (width == 32) Float.fromBits(bits.toInt()).toDouble() else Double.fromBits(bits)
                if (prefix == 'F') return bad(raw, "前缀请用小写 f'(已识别为 $v)")
                return NumLit.Flt(v, if (width == 32) "f32" else "f64")
            }

            val (base, label) = when (prefix.lowercaseChar()) {
                'b' -> 2 to "二进制"
                'o' -> 8 to "八进制"
                else -> 16 to "十六进制"
            }
            val digitEnd = if (tag == null) raw.length else raw.length - tag.length - 1
            val stripped = stripSeparators(raw.substring(2, digitEnd))
                ?: return bad(raw, "'_' 分隔符必须夹在数字位之间")
            if (stripped.isEmpty()) return bad(raw, "进制位部分为空")
            if (stripped.any { Character.digit(it, base) < 0 }) return bad(raw, "存在非法${label}位")
            // Long 先行,ULong 兜底(正字面量可到 2^64-1,由梯子物化到 i128/u64);
            // 更大的值等 BigInteger 化(独立相位)。兜底成功 = wide(位模式为负)。
            val direct = stripped.toLongOrNull(base)
            if (direct == null) {
                val u = stripped.toULongOrNull(base)
                    ?: return bad(raw, "整数超出 2^64-1 表示范围(更大的字面量待 BigInteger 支持)")
                if (prefix.isUpperCase()) {
                    return bad(raw, "进制前缀请用小写 ${prefix.lowercaseChar()}'(已识别为 ${u})")
                }
                return lit(u.toLong(), tag, wide = true)
            }
            val value = direct
            if (prefix.isUpperCase()) {
                return bad(raw, "进制前缀请用小写 ${prefix.lowercaseChar()}'(已识别为 $value)")
            }
            return lit(value, tag)
        }

        // ---- 十进制:至多一个点(词法已保证点后是数字);f 后缀/指数段 = 浮点 ----
        var body = if (tag == null) raw else raw.substring(0, q)
        val dot = body.count { it == '.' }
        if (dot > 1) return bad(raw, "小数点至多一个")
        // 分隔符剥除只动 '_':点与指数符号必须保留给浮点值解析(1_000.5 → 1000.5)。
        val sepBody = stripSeparators(body) ?: return bad(raw, "'_' 分隔符必须夹在数字位之间")
        // 指数:p(正)/n(负)即指数标记,其后全是数字;凡有指数即浮点。
        // +/- 在字面量内无任何特判(恒为运算符),符号信息编码在标记字母里。
        val mIdx = sepBody.indexOfFirst { it == 'p' || it == 'n' || it == 'P' || it == 'N' }
        if (mIdx >= 0) {
            val marker = sepBody[mIdx]
            val expDigits = sepBody.substring(mIdx + 1)
            if (expDigits.isEmpty() || expDigits.any { it !in '0'..'9' }) {
                return bad(raw, "指数 ${marker} 之后必须是数字")
            }
            val mantissa = sepBody.substring(0, mIdx)
            if (mantissa.isEmpty() || mantissa.any { it !in '0'..'9' && it != '.' }) {
                return bad(raw, "指数前必须是(可带点的)数字尾数")
            }
            // 值经 e 形态重建后交给 toDouble(10 的幂由标准库精确处理)。
            val rebuilt = mantissa + "e" + (if (marker == 'n' || marker == 'N') "-" else "") + expDigits
            val v = rebuilt.toDoubleOrNull() ?: return bad(raw, "浮点数不合法")
            if (v.isInfinite()) return bad(raw, "浮点数超出 f64 表示范围")
            if (marker == 'P' || marker == 'N') {
                return bad(raw, "指数请用小写 ${marker.lowercaseChar()}(已识别为 $v)")
            }
            return NumLit.Flt(v, tag)
        }
        val floatShape = dot == 1 || (tag != null && tag.first() == 'f')
        val strippedAll = sepBody.replace(".", "")
        if (strippedAll.any { it !in '0'..'9' }) {
            val c = strippedAll.first { it !in '0'..'9' }
            // 旧 _ 后缀写法的迁移提示:位串剥分隔符后形如 123i32
            return if (c in "iuf") bad(raw, "类型后缀请用 ' 形态(如 123'$c 开头的后缀):旧 _ 后缀已废除")
            else if (c == 'e' || c == 'E') bad(raw, "指数请用 p/n 形态(如 1.5p3 / 1.5n3)")
            else bad(raw, "非法十进制位 '$c'(进制请用 b'/o'/h' 前缀)")
        }
        if (floatShape) {
            val v = sepBody.toDoubleOrNull() ?: return bad(raw, "浮点数不合法")
            if (v.isInfinite()) return bad(raw, "浮点数超出 f64 表示范围")
            return NumLit.Flt(v, tag)
        }
        val direct = strippedAll.toLongOrNull()
        if (direct != null) return NumLit.Int(direct, tag)
        val u = strippedAll.toULongOrNull()
            ?: return bad(raw, "整数超出 2^64-1 表示范围(更大的字面量待 BigInteger 支持)")
        return NumLit.Int(u.toLong(), tag, wide = true)
    }

    /** 分隔符剥除与校验:_ 必须夹在位之间(不许首/尾/连续)。非法返回 null。 */
    private fun stripSeparators(s: String): String? {
        if ('_' !in s) return s
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '_') {
                val prev = s.getOrNull(i - 1)
                val next = s.getOrNull(i + 1)
                if (prev == null || next == null || !prev.isLetterOrDigit() || !next.isLetterOrDigit()) return null
                i++
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun bad(raw: String, why: String): NumLit = NumLit.Bad("$why: $raw")

    /** 整数值按后缀族分派:f 族 → 无点浮点(值转 Double);其余透传,Check 定型。 */
    private fun lit(value: Long, tag: String?, wide: Boolean = false): NumLit =
        if (tag != null && tag.first() == 'f') NumLit.Flt(value.toDouble(), tag) else NumLit.Int(value, tag, wide)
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
        return ParsedNumber.Ok(value.toInt())
    }
}
