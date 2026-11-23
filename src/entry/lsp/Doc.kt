package lumos.entry.lsp

/**
 * 悬停文档块:受限 markdown 子集的结构化模型。
 *
 * 生产层(符号查询/所有权决策/未来的文档注释)只构造 [Doc] 块,
 * 渲染边界([render])拼装 markdown 字符串——markdown 拼接不散落各处。
 *
 * 子集刻意受限(每种块一种版式):
 * - [Doc.Code] 围栏代码块(language 标注)
 * - [Doc.Paragraph] 普通段落(内联 markdown 允许:粗体/斜体)
 * - [Doc.Bullet] 无序列表
 * - [Doc.KV] 术语行(加粗术语 + 冒号说明,悬停定义列表的常见形态)
 */
sealed interface Doc {
    data class Code(val language: String, val text: String) : Doc
    data class Paragraph(val text: String) : Doc
    data class Bullet(val items: List<String>) : Doc
    data class KV(val term: String, val description: String) : Doc
}

/** 块序列渲染为 markdown(块间空行分隔;代码块围栏独立成行)。 */
fun render(blocks: List<Doc>): String = blocks.joinToString("\n\n") { block ->
    when (block) {
        is Doc.Code -> "```" + block.language + "\n" + block.text + "\n```"
        is Doc.Paragraph -> block.text
        is Doc.Bullet -> block.items.joinToString("\n") { "- $it" }
        is Doc.KV -> "**${block.term}**: ${block.description}"
    }
}
