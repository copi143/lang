package lumos.shared.diag

data class Diagnostic(
    val span: Span,
    val message: String,
    val severity: Severity,
    val category: Category,
    /** 诊断来源文件(绝对路径);null 归属入口文件。语法错误由 Parse 标注,sema 错误暂归入口。 */
    val fileName: String? = null,
) {
    override fun toString(): String {
        val file = fileName?.substringAfterLast('/')?.let { "$it:" } ?: ""
        return when (severity) {
            Severity.Error -> "$file$span: ${category.label}: $message"
            Severity.Warning -> "$file$span: 警告(${category.label}): $message"
        }
    }
}
