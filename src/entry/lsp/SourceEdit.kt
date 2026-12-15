package lumos.entry.lsp

import lumos.recast.Action
import lumos.recast.Rule
import lumos.shared.diag.Span

/** 基于 Span 的源码文本编辑器。所有 edit 按 span 从后往前排序应用，避免位移。 */
internal class SourceEdit(private val original: String) {

    private val lines: MutableList<String> = original.split('\n').toMutableList()
    private val edits = mutableListOf<Edit>()

    /** 记录一个 edit。 */
    internal fun add(span: Span, action: Action?) {
        when (action) {
            is Action.Replace -> edits += Edit(span, EditKind.Replace, action.code)
            Action.Delete -> edits += Edit(span, EditKind.Delete, null)
            is Action.Insert -> edits += Edit(span, EditKind.Insert, action.text, action.at)
            is Action.Rename -> edits += Edit(span, EditKind.Rename, action.newName)
            null -> {} // 只查找，不改动
        }
    }

    /** 应用所有 edit，返回修改后的文本。 */
    internal fun apply(): String {
        edits.sortedWith(compareByDescending<Edit>({ it.span.line }).thenByDescending({ it.span.left }))
            .forEach { applyEdit(it) }
        return lines.joinToString("\n")
    }

    private fun applyEdit(edit: Edit) {
        val lineIdx = edit.span.line - 1
        if (lineIdx < 0 || lineIdx >= lines.size) return
        val line = lines[lineIdx]
        val start = edit.span.left.coerceIn(0, line.length)
        val end = edit.span.right.coerceIn(start, line.length)
        when (edit.kind) {
            EditKind.Replace -> {
                lines[lineIdx] = line.substring(0, start) + edit.newText!! + line.substring(end)
            }
            EditKind.Delete -> {
                lines[lineIdx] = line.substring(0, start) + line.substring(end)
            }
            EditKind.Insert -> {
                val insertAt = edit.insertAt?.lowercase()
                val insertion = when (insertAt) {
                    "before" -> edit.newText!! + line.substring(start, end)
                    "after" -> line.substring(start, end) + edit.newText!!
                    else -> edit.newText!! + line.substring(start, end)
                }
                lines[lineIdx] = line.substring(0, start) + insertion + line.substring(end)
            }
            EditKind.Rename -> {
                lines[lineIdx] = line.substring(0, start) + edit.newText!! + line.substring(end)
            }
        }
    }

    private data class Edit(
        val span: Span,
        val kind: EditKind,
        val newText: String? = null,
        val insertAt: String? = null,
    )

    private enum class EditKind { Replace, Delete, Insert, Rename }
}

/** 把一条规则的所有 hits 应用到文本上。 */
internal fun applyRuleToText(text: String, rule: Rule.Simple, hits: List<MatchWalker.Hit>): String {
    val editor = SourceEdit(text)
    for (h in hits) {
        editor.add(h.span, h.action)
    }
    return editor.apply()
}
