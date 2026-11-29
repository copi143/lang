package lumos.shared.diag

data class Diagnostic(
    val span: Span,
    val message: String,
    val severity: Severity,
    val category: Category,
    /** 诊断来源文件(绝对路径);null 归属入口文件。语法错误由 Parse 标注,sema 错误暂归入口。 */
    val fileName: String? = null,
    /** 诊断编号(注册表 Diag 的 EFF-001 式形态);null = 尚未编号的发射位。 */
    val code: String? = null,
) {
    override fun toString(): String {
        val file = fileName?.substringAfterLast('/')?.let { "$it:" } ?: ""
        val codePart = code?.let { "[$it] " } ?: ""
        return when (severity) {
            Severity.Error -> "$file$span: ${codePart}${category.label}: $message"
            Severity.Warning -> "$file$span: ${codePart}警告(${category.label}): $message"
        }
    }
}
