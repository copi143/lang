package lumos.shared

/**
 * 无转义多行字符串的统一解码器。
 *
 * 词法器只负责把从 `"""` 到「行首缩进后的下一个 `"""`」的原文收进一个 MSTRING token；
 * 头部、margin、注释标记、空行和换行归一化全部在这里解释，供语法诊断与 AST 构建共用。
 */
object MultiLineStrings {
    private const val DELIMITER = "\"\"\""

    data class Issue(val line: Int, val column: Int, val message: String)

    /** 自定义注释标记到物理行尾的原文范围；列为 0 基码点列，供 LSP 分带着色。 */
    data class Comment(val line: Int, val column: Int, val text: String)

    data class Parsed(
        val value: String,
        val issues: List<Issue>,
        val comments: List<Comment> = emptyList(),
    )

    /**
     * [startLine]/[startColumn] 是开始定界符在源码中的 1 基行、0 基码点列。
     * 即使输入残缺也返回尽力解码的值；所有问题由 [Parsed.issues] 显式交出。
     */
    fun parse(raw: String, startLine: Int, startColumn: Int): Parsed {
        val issues = mutableListOf<Issue>()
        if (!raw.startsWith(DELIMITER)) {
            return Parsed("", listOf(Issue(startLine, startColumn, "多行字符串必须以 \"\"\" 开始")))
        }

        // 头部到首个物理换行为止：空，或一个 [ \t] 后接非空注释标记。
        var headerEnd = DELIMITER.length
        while (headerEnd < raw.length && raw[headerEnd] != '\r' && raw[headerEnd] != '\n') headerEnd++
        if (headerEnd == raw.length) {
            return Parsed(
                "", listOf(
                    Issue(
                        startLine, startColumn,
                        "多行字符串的开始 \"\"\" 后必须换行，或写一个空格/tab 和注释标记后换行",
                    ),
                ),
            )
        }

        val header = raw.substring(DELIMITER.length, headerEnd)
        val marker: String
        when {
            header.isEmpty() -> marker = ""
            header[0] == ' ' || header[0] == '\t' -> {
                marker = header.substring(1)
                if (marker.isEmpty() || ' ' in marker || '\t' in marker || marker.contains(DELIMITER)) {
                    issues += Issue(
                        startLine, startColumn,
                        "多行字符串注释标记不能为空，且不能包含空格、tab、换行或 \"\"\"",
                    )
                    return Parsed("", issues)
                }
            }

            else -> {
                issues += Issue(
                    startLine, startColumn,
                    "多行字符串的开始 \"\"\" 后必须换行，或写一个空格/tab 和注释标记后换行",
                )
                return Parsed("", issues)
            }
        }

        var pos = afterNewline(raw, headerEnd)
        var lineNumber = startLine + 1
        var closed = false
        val contentLines = mutableListOf<String>()
        val comments = mutableListOf<Comment>()

        while (pos < raw.length) {
            val lineStart = pos
            var lineEnd = lineStart
            while (lineEnd < raw.length && raw[lineEnd] != '\r' && raw[lineEnd] != '\n') lineEnd++
            val line = raw.substring(lineStart, lineEnd)
            pos = afterNewline(raw, lineEnd)

            // 闭合优先于注释：只有三引号之前全是行首缩进时才是定界符。
            var indentEnd = 0
            while (indentEnd < line.length && (line[indentEnd] == ' ' || line[indentEnd] == '\t')) indentEnd++
            if (line.startsWith(DELIMITER, indentEnd)) {
                closed = true
                break
            }

            // 首个标记到行尾都是注释；标记左侧紧邻的 [ \t] 一并删除。
            var contentEnd = line.length
            if (marker.isNotEmpty()) {
                val markerAt = line.indexOf(marker)
                if (markerAt >= 0) {
                    comments += Comment(
                        lineNumber,
                        line.codePointCount(0, markerAt),
                        line.substring(markerAt),
                    )
                    contentEnd = markerAt
                    while (contentEnd > 0 && (line[contentEnd - 1] == ' ' || line[contentEnd - 1] == '\t')) contentEnd--
                }
            }
            val uncommented = line.substring(0, contentEnd)

            var first = 0
            while (first < uncommented.length && (uncommented[first] == ' ' || uncommented[first] == '\t')) first++
            if (first == uncommented.length) {
                // 无 | 的空行、纯空白行和整行注释都只是排版。
                lineNumber++
                continue
            }
            if (uncommented[first] != '|') {
                issues += Issue(
                    lineNumber, first,
                    "多行字符串的非空内容行必须以 '|' 开头（空行与纯注释行除外）",
                )
                lineNumber++
                continue
            }

            var contentStart = first + 1
            if (contentStart < uncommented.length &&
                (uncommented[contentStart] == ' ' || uncommented[contentStart] == '\t')
            ) {
                contentStart++
            }
            // 其余文本原样保留：不展开反斜杠，也不修剪后缀空白。
            contentLines += uncommented.substring(contentStart)
            lineNumber++
        }

        if (!closed) {
            issues += Issue(
                startLine, startColumn,
                "未闭合的多行字符串：结束 \"\"\" 前只能有行首缩进",
            )
        }
        // LF/CRLF/CR 都归一为 LF；定界符自身不贡献首尾换行，显式空行可产生尾换行。
        return Parsed(contentLines.joinToString("\n"), issues, comments)
    }

    /** [at] 是换行符下标或原文末尾；返回下一物理行起点。多行字符串与 DSL 词共用。 */
    internal fun afterNewline(raw: String, at: Int): Int = when {
        at >= raw.length -> raw.length
        raw[at] == '\r' && at + 1 < raw.length && raw[at + 1] == '\n' -> at + 2
        raw[at] == '\r' || raw[at] == '\n' -> at + 1
        else -> at
    }
}
