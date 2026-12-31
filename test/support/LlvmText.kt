package lumos

/**
 * LLVM 文本 IR 的结构化查询（测试断言基建）。
 *
 * 为什么需要它：各测试的 IR 断言原先是"正则 + substringAfter"手写提取，
 * 被咬过两次——`while.body` 的首个字样出现在 cond 块的 br 指令里，
 * `substringAfter` 截到的是**标签行之前**的内容，断言宽泛成立（vacuous
 * pass）："循环体应只剩 2 次 rc" 这种锁实际在数空字符串。标签行还可能带
 * 尾随注释，`^label:` 锚点是唯一可靠边界。
 *
 * 规则（写新锁时遵守）：
 * - 函数体按 **define 行**定位（下一个顶层 `define`/`declare` 或 EOF 收尾），不做
 *   substringAfter（函数名 quoting 不一致：无 `$` 常无引号、含 `$` 带引号）；
 * - 块按**标签行**锚定（`^label:` 到下一个 `^label:` 或函数尾 `^}`）；
 * - 计数断言给精确值（"剩 2 次"），不给存在性（"有 release"）。
 */
object LlvmText {

    /** 函数定义体（define 行到下一个顶层 define/declare 或文本尾;含 define 行本身）。 */
    fun function(text: String, name: String): String {
        val start = text.indexOf("define ")
        if (start < 0) error("IR 无 define:$text")
        var cursor = start
        while (cursor >= 0) {
            val end = nextDefine(text, cursor + 1)
            val chunk = if (end < 0) text.substring(cursor) else text.substring(cursor, end)
            if (isFunctionSignature(chunk, name)) return chunk
            cursor = end
        }
        error("IR 未找到函数 $name")
    }

    /** 按标签前缀取基本块（`^label:` 到下一个标签行或函数尾 `^}`）。 */
    fun block(body: String, labelPrefix: String): String {
        val lines = body.lines()
        val re = Regex("""(?m)^${Regex.escape(labelPrefix)}[^:]*:(.*)$""")
        val first = lines.indexOfFirst { re.matches(it) }
        if (first < 0) error("未找到标签行 $labelPrefix:\n$body")
        val sb = StringBuilder()
        // 标签行本身带上（尾随注释也在）——它是块的唯一边界证据。
        sb.append(lines[first]).append('\n')
        var i = first + 1
        val labelRe = Regex("""^[A-Za-z0-9_.$]+:""")
        while (i < lines.size && !labelRe.containsMatchIn(lines[i])) {
            sb.append(lines[i]).append('\n')
            i++
        }
        return sb.toString()
    }

    /** 文本中 `rt_xxx(...)` 调用的次数集合（键 = 完整 rt 函数名如 `rt_release`）。 */
    fun rtCalls(text: String): Map<String, Int> {
        val re = Regex("""@(rt_[a-z_0-9]+)\(""")
        return re.findAll(text)
            .groupBy { it.groupValues[1] }
            .mapValues { (_, v) -> v.count() }
    }

    /** retain/release 对数的便捷计数（傻点审查锁的常用断言）。 */
    fun rcPairs(text: String): Int {
        val calls = rtCalls(text)
        return (calls["rt_retain"] ?: 0) + (calls["rt_release"] ?: 0)
    }

    /** nextTopLevel:从 from 起找下一个顶层 define/declare 行;\-1 表示没有。 */
    private fun nextDefine(text: String, from: Int): Int {
        val define = text.indexOf("\ndefine ", from - 1)
        val declare = text.indexOf("\ndeclare ", from - 1)
        val i = listOf(define, declare).filter { it >= 0 }.minOrNull() ?: return -1
        return i + 1
    }

    /**
     * 判断一段 define 文本是否是目标函数。LLVM 符号 quoting 不一致
     * （lumos 侧无 `$` 的函数常无引号、含 `$` 带引号），三种形态都认:
     * `@fn_main`、`@"fn_mk$1"`;名字本身含 `$` 时匹配限定形式防前缀误中。
     */
    private fun isFunctionSignature(chunk: String, name: String): Boolean {
        val at = chunk.indexOf('@')
        if (at < 0) return false
        val rest = chunk.substring(at + 1)
        val quoted = rest.startsWith("\"")
        val symbol = if (quoted) rest.substring(1, rest.indexOf('"', 1)) else rest.takeWhile { it != '(' && it != ' ' }
        return symbol == name
    }
}
