package lumos.shared.parse

/**
 * 迷你 TOML 子集解析器(项目清单专用;docs/manifest.md 规范的语法面)。
 *
 * 支持的形态(超出即点名"清单不支持"):
 * - 注释(#)、表头([name],一层)
 * - 键值:字符串值("…")、字符串数组(["…", …])、内联表({ k = "…" },一层,仅字符串值)
 * - 键:裸字(标识符/连字符)
 *
 * 产物:表名 → (键 → 值);顶层键在空表名下。行号诊断。
 */
object MiniToml {

    sealed interface Value {
        data class Str(val text: String) : Value
        data class StrList(val items: List<String>) : Value
        data class Table(val entries: Map<String, String>) : Value
    }

    data class Document(val tables: Map<String, Map<String, Value>>) {
        /** 顶层键(无表头区域)。 */
        val root: Map<String, Value> get() = tables[""] ?: emptyMap()
    }

    class TomlException(val line: Int, message: String) : Exception("$line: $message")

    fun parse(text: String): Document {
        val tables = LinkedHashMap<String, MutableMap<String, Value>>()
        var current = tables.getOrPut("") { LinkedHashMap() }
        var currentTable = ""
        var tableSeen = false
        text.lineSequence().forEachIndexed { idx, rawLine ->
            val line = stripComment(rawLine).trim()
            val no = idx + 1
            when {
                line.isEmpty() -> {}
                line.startsWith("[") -> {
                    if (!line.endsWith("]")) throw TomlException(no, "表头未闭合")
                    val name = line.substring(1, line.length - 1).trim()
                    if (name.isEmpty() || name.contains('[')) {
                        throw TomlException(no, "清单只支持一层表头:$name")
                    }
                    if (name.count { it == '.' } > 1) {
                        throw TomlException(no, "表头最多一段点号(如 prelude.errors):$name")
                    }
                    if (tables.containsKey(name)) throw TomlException(no, "重复的表 [$name]")
                    current = tables.getOrPut(name) { LinkedHashMap() }
                    currentTable = name
                    tableSeen = true
                }

                else -> {
                    val eq = line.indexOf('=')
                    if (eq <= 0) throw TomlException(no, "期望 键 = 值")
                    val key = line.substring(0, eq).trim()
                    // 键:裸字;[prelude.errors] 的正则键(/…/)为唯一例外。
                    val isBare = key.all { it.isLetterOrDigit() || it == '_' || it == '-' }
                    val isRegexKey = currentTable == "prelude.errors" &&
                        key.startsWith("/") && key.endsWith("/") && key.length >= 2
                    val isPreludePlus = currentTable == "prelude" && key == "+"
                    if (key.isEmpty() || (!isBare && !isRegexKey && !isPreludePlus)) {
                        throw TomlException(no, "键必须是裸字(或 [prelude] + / [prelude.errors] 的 /正则/):$key")
                    }
                    if (key in current) throw TomlException(no, "重复的键 $key")
                    val valueText = line.substring(eq + 1).trim()
                    if (tableSeen && tables[""]?.containsKey(key) == true) {
                        throw TomlException(no, "顶层键必须在任何表头之前:$key")
                    }
                    current[key] = parseValue(valueText, no)
                }
            }
        }
        return Document(tables)
    }

    /** 值:字符串 / 字符串数组 / 单层内联表。 */
    private fun parseValue(text: String, line: Int): Value = when {
        text.startsWith("\"") -> Value.Str(parseString(text, line))
        text.startsWith("[") -> {
            if (!text.endsWith("]")) throw TomlException(line, "数组未闭合")
            val inner = text.substring(1, text.length - 1).trim()
            if (inner.isEmpty()) return Value.StrList(emptyList())
            Value.StrList(splitTop(inner).map { parseString(it, line) })
        }

        text.startsWith("{") -> {
            if (!text.endsWith("}")) throw TomlException(line, "内联表未闭合")
            val inner = text.substring(1, text.length - 1).trim()
            val entries = LinkedHashMap<String, String>()
            if (inner.isNotEmpty()) {
                for (part in splitTop(inner)) {
                    val eq = part.indexOf('=')
                    if (eq <= 0) throw TomlException(line, "内联表期望 k = \"v\"")
                    val k = part.substring(0, eq).trim()
                    val v = part.substring(eq + 1).trim()
                    if (k.isEmpty() || k in entries) throw TomlException(line, "内联表键非法或重复:$k")
                    entries[k] = parseString(v, line)
                }
            }
            Value.Table(entries)
        }

        else -> throw TomlException(line, "不支持的值形态(清单只支持字符串/字符串数组/内联表):$text")
    }

    /** 顶层逗号分割(数组与内联表共用;引号内的逗号不切;当前值形态无嵌套,无需递归)。 */
    private fun splitTop(text: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var inStr = false
        for (c in text) {
            when {
                c == '"' -> inStr = !inStr
                c == ',' && !inStr -> {
                    out += sb.toString().trim(); sb.clear(); continue
                }
            }
            sb.append(c)
        }
        if (sb.isNotBlank()) out += sb.toString().trim()
        return out
    }

    /** 字符串值:必须整体是一个带引号的串(前导/尾随注释已剥)。 */
    private fun parseString(text: String, line: Int): String {
        val t = text.trim()
        if (!t.startsWith("\"") || !t.endsWith("\"") || t.length < 2) {
            throw TomlException(line, "期望字符串:\"$text\"")
        }
        return t.substring(1, t.length - 1)
    }

    /** 剥注释:字符串外的 # 起到行尾。 */
    private fun stripComment(line: String): String {
        val sb = StringBuilder()
        var inStr = false
        for (c in line) {
            if (c == '"') inStr = !inStr
            if (c == '#' && !inStr) break
            sb.append(c)
        }
        return sb.toString()
    }
}
