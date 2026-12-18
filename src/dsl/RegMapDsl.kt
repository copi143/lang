package lumos.dsl

/**
 * 内嵌示例处理器 `regmap`：寄存器块。
 *
 * 正文每行一个寄存器：`名字 偏移 访问`——偏移是十进制或 `0x` 起头的十六进制，访问是 `r` / `w` / `rw`；
 * 空行与 `#`、`//` 起头的行是注释。
 *
 * 产出（都是语法树，经 [DslContext] 解析）：
 * - 定义：本文件共享的 `RegmapReg` 类型（[DslContext.once]，每个文件只生成一次）与这个词专属的
 *   `Regmap_N` struct（[DslContext.fresh]），插在包含这个词的顶层声明之前；
 * - 表达式位：按行构造的 `Regmap_N` 值，每个寄存器一个 `RegmapReg`。
 *
 * 生成的代码逐行对齐正文：值表达式与 struct 的第 k 个字段行对应正文的第 k 行，诊断因此指回源码。
 */
object RegMapDsl : DslProcessor {
    override val names = setOf("regmap")

    private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val OFFSET = Regex("(?:0[xX][0-9A-Fa-f]+|[0-9]+)")
    private val ACCESS = setOf("r", "w", "rw")

    override fun expand(word: DslWord, ctx: DslContext): DslExpansion {
        // 每个正文行对应一行产出(非寄存器行为空行):逐行对齐。
        val fieldLines = mutableListOf<String>()
        val valueLines = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var bad = false
        word.value.split('\n').forEachIndexed { index, raw ->
            val line = word.line + index
            val indent = raw.takeWhile { it == ' ' || it == '\t' }
            val text = raw.trim()
            if (text.isEmpty() || text.startsWith("#") || text.startsWith("//")) {
                fieldLines += ""
                valueLines += ""
                return@forEachIndexed
            }
            val at = word.column + indent.length
            val parts = text.split(WHITESPACE)
            if (parts.size != 3) {
                ctx.error(line, at, "寄存器行应写作「名字 偏移 访问」，访问是 r、w 或 rw")
                fieldLines += ""
                valueLines += ""
                bad = true
                return@forEachIndexed
            }
            val (name, offset, access) = parts
            if (!NAME.matches(name)) {
                ctx.error(line, at, "寄存器名 `$name` 不是合法标识符")
                bad = true
            }
            val offsetAt = word.column + raw.indexOf(offset, indent.length)
            if (!OFFSET.matches(offset)) {
                ctx.error(line, offsetAt, "偏移 `$offset` 应为十进制或 0x 起头的十六进制")
                bad = true
            }
            if (access !in ACCESS) {
                ctx.error(line, word.column + raw.indexOf(access, indent.length), "访问 `$access` 应为 r、w 或 rw")
                bad = true
            }
            if (!seen.add(name)) {
                ctx.error(line, at, "寄存器 `$name` 重复")
                bad = true
            }
            fieldLines += "$name: RegmapReg,"
            valueLines += "$indent$name: RegmapReg#{ addr: ${literal(offset)}, readable: ${'r' in access}, writable: ${'w' in access} },"
        }
        if (seen.isEmpty()) {
            ctx.error(word.line, word.column, "寄存器块为空")
            bad = true
        }
        if (bad) ctx.giveUp()

        val type = ctx.fresh("Regmap")
        // 表头放在正文首行的上一行(开头行);正文从文件首行起时只能同行,行号差一。
        val headerLine = if (word.line > 1) word.line - 1 else word.line
        val shared = ctx.once("regmap/RegmapReg") {
            ctx.decls("struct RegmapReg { addr: u32, readable: bool, writable: bool }")
        }
        val struct = buildString {
            append("struct $type {")
            fieldLines.forEach { append('\n').append(it) }
            append("\n}")
        }
        val value = buildString {
            append("$type#{")
            valueLines.forEach { append('\n').append(it) }
            append("\n}")
        }
        return DslExpansion(
            expr = ctx.expr(value, headerLine, word.column),
            decls = shared + ctx.decls(struct, headerLine, word.column),
        )
    }

    /** 偏移的 lumos 字面量：十六进制写成 `h'..`，十进制原样。 */
    private fun literal(offset: String): String =
        if (offset.startsWith("0x", ignoreCase = true)) "h'" + offset.substring(2).uppercase() else offset

    private val WHITESPACE = Regex("\\s+")
}
