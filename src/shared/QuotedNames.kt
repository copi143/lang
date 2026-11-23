package lumos.shared

/**
 * 引号名字(`$"..."`)的 Kotlin 侧助手。
 *
 * 词法规则与展开语义见 LumosLexer.g4 的 QNAME:编译路径在词法层即改写为 NAME
 * (等价性由构造保证);本助手服务保留 QNAME 原貌的消费方(LSP 高亮/悬停)。
 */
object QuotedNames {

    /** `$"..."` → 内容解引:仅 `\"` 与 `\\` 是转义,其余反斜杠序列原样保留。
     *  与 LumosLexer.g4 的 unfoldQuotedName(Java)保持同一规则。 */
    fun unfold(raw: String): String {
        val body = raw.substring(2, raw.length - 1)
        if ('\\' !in body) return body
        val sb = StringBuilder(body.length)
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c == '\\' && i + 1 < body.length) {
                val n = body[i + 1]
                if (n == '"' || n == '\\') {
                    sb.append(n); i += 2; continue
                }
            }
            sb.append(c); i++
        }
        return sb.toString()
    }

    /** 行文本中从 start16(UTF-16 码元下标)起是 `$"` 时,返回整个引号名字的
     *  文本区间 [start16, end16)(含收引号);未闭合或起点不是 `$"` 返回 null。 */
    fun quotedSpanIn(line: String, start16: Int): IntRange? {
        if (!line.startsWith("$\"", start16)) return null
        var i = start16 + 2
        while (i < line.length) {
            when (line[i]) {
                '\\' -> i += 2 // 跳过转义对(\\\\ 与 \" 都不会误终结)
                '"' -> return start16 until (i + 1)
                else -> i++
            }
        }
        return null
    }
}
