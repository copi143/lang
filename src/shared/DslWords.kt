package lumos.shared

/**
 * DSL 词的统一解码器。
 *
 * 词法器只负责把从「名字 + 反引号」到闭合反引号的原文收进一个 DSTRING token
 * （未闭合时延伸到行尾或文件尾）；形态、开头行的合法性、是否闭合、名字与正文取值全部在这里解释，
 * 供语法诊断与（文法接入后的）AST 构建共用。
 *
 * 约定与词法器的扫描规则（LumosLexer 的 scanDslWord / scanDslWordLine）逐条对应，改一处必须改另一处：
 * - 单行形态：名字紧贴一个反引号，到同一行的下一个反引号为止是正文（不转义，正文里不能有反引号）；
 *   结束反引号不在同一行即未闭合；
 * - 多行形态：名字紧贴 N ≥ 3 个反引号，N 是开头反引号的个数；开头行上反引号之后只能有空白、
 *   行注释与在开头行内闭合的块注释；下一行起到闭合行为止是正文，闭合行 = 行首空白之后是一段
 *   不少于 N 个反引号，其后恢复普通词法；正文不转义、不去缩进，各行以 \n 连接（不含末尾换行），
 *   LF/CRLF/CR 归一为 LF；
 * - 两个反引号不是合法形态。
 */
object DslWords {
    data class Issue(val line: Int, val column: Int, val message: String)

    data class Parsed(
        /** 紧贴反引号的名字：选择处理器的标签。 */
        val name: String,
        /** 正文各行；未闭合时到文件尾。 */
        val value: String,
        /** 是否在文件尾之前闭合。 */
        val closed: Boolean,
        val issues: List<Issue>,
        /** 正文首字符在源码中的 1 基行、0 基码点列(多行形态即开头行的下一行行首)。 */
        val bodyLine: Int,
        val bodyColumn: Int,
    )

    /** DSL 词 token 原文里的名字(反引号之前的文本);报错措辞用。 */
    fun nameOf(raw: String): String = raw.substringBefore('`')

    /**
     * [startLine]/[startColumn] 是名字首字符在源码中的 1 基行、0 基码点列。
     * 即使输入残缺也返回尽力解码的值；所有问题由 [Parsed.issues] 显式交出。
     */
    fun parse(raw: String, startLine: Int, startColumn: Int): Parsed {
        val nameEnd = raw.indexOf('`')
        if (nameEnd <= 0) {
            return Parsed(
                "", "", false, listOf(Issue(startLine, startColumn, "DSL 词必须以名字紧贴反引号开始")),
                startLine, startColumn,
            )
        }
        val issues = mutableListOf<Issue>()
        val name = raw.substring(0, nameEnd)
        var fences = 0
        while (nameEnd + fences < raw.length && raw[nameEnd + fences] == '`') fences++
        if (fences < 3) {
            // 单行形态:一个反引号起头,同一行的下一个反引号闭合;未闭合时 token 到行尾/EOF。
            val bodyStart = nameEnd + 1
            val close = raw.indexOf('`', bodyStart)
            val closed = close >= 0
            if (fences == 2) {
                issues += Issue(startLine, startColumn, "DSL 词的反引号只能是一个（单行）或至少三个（多行）")
            }
            if (!closed) {
                issues += Issue(
                    startLine, startColumn,
                    "未闭合的单行 DSL 词：内容必须在同一行的结束反引号处结束（多行内容用三个反引号）",
                )
            }
            return Parsed(
                name, if (closed) raw.substring(bodyStart, close) else raw.substring(bodyStart), closed, issues,
                startLine, startColumn + raw.codePointCount(0, bodyStart),
            )
        }
        val headerStart = nameEnd + fences
        var headerEnd = headerStart
        while (headerEnd < raw.length && raw[headerEnd] != '\r' && raw[headerEnd] != '\n') headerEnd++
        checkHeader(raw, headerStart, headerEnd, startLine, startColumn, issues)
        if (headerEnd == raw.length) {
            // 开头行都没有写完（LSP 边输入边解析的残缺形态）：既没有正文也没有闭合。
            issues += Issue(startLine, startColumn, "未闭合的 DSL 词：缺少只含反引号的闭合行")
            return Parsed(name, "", false, issues, startLine, startColumn + raw.codePointCount(0, headerStart))
        }

        var pos = MultiLineStrings.afterNewline(raw, headerEnd)
        val lines = mutableListOf<String>()
        var closed = false
        while (pos < raw.length) {
            var lineEnd = pos
            while (lineEnd < raw.length && raw[lineEnd] != '\r' && raw[lineEnd] != '\n') lineEnd++
            val line = raw.substring(pos, lineEnd)
            pos = MultiLineStrings.afterNewline(raw, lineEnd)
            // 闭合优先：行首空白之后的反引号段不少于开头个数即是定界符。
            var indentEnd = 0
            while (indentEnd < line.length && (line[indentEnd] == ' ' || line[indentEnd] == '\t')) indentEnd++
            var run = indentEnd
            while (run < line.length && line[run] == '`') run++
            if (run - indentEnd >= fences) {
                closed = true
                break
            }
            lines += line
        }
        if (!closed) {
            issues += Issue(startLine, startColumn, "未闭合的 DSL 词：闭合行需要一段不少于 $fences 个反引号")
        }
        // LF/CRLF/CR 都归一为 LF；定界符自身不贡献首尾换行。
        return Parsed(name, lines.joinToString("\n"), closed, issues, startLine + 1, 0)
    }

    /** 开头行余下部分 [from], [to>) 只允许空白与注释；问题报在第一个违规字符处（0 基码点列）。 */
    private fun checkHeader(
        raw: String,
        from: Int,
        to: Int,
        startLine: Int,
        startColumn: Int,
        issues: MutableList<Issue>,
    ) {
        var i = from
        while (i < to) {
            when (raw[i]) {
                ' ', '\t' -> i++
                else -> {
                    // 行注释到行尾为止；块注释必须在开头行内闭合，其后还可以继续写空白或注释。
                    val close = when {
                        raw.startsWith("//", i) -> to
                        raw.startsWith("/*", i) -> raw.indexOf("*/", i + 2).takeIf { it >= 0 && it + 2 <= to } ?: -1
                        else -> -1
                    }
                    if (close < 0) {
                        issues += Issue(
                            startLine, startColumn + raw.codePointCount(0, i),
                            "三个反引号的 DSL 词必须多行：开始反引号之后只能有空白或注释，正文从下一行开始（单行内容写作 名字`内容`）",
                        )
                        return
                    }
                    i = if (close == to) to else close + 2
                }
            }
        }
    }
}
