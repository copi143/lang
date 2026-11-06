package lumos.diag

data class Span(val line: Int, val col: Int) {
    companion object {
        val none: Span = Span(0, 0)
    }

    override fun toString(): String = "$line:${col + 1}"
}

/** 诊断严重级别。第一版只产生 Error；Warning 为后续引入 lint 预留的通道。 */
enum class Severity(val label: String) {
    Error("错误"), Warning("警告"),
}

/**
 * 诊断类别。类别是面向使用者的稳定归类，不等于内部检查阶段；
 * 同一文件、同一阶段可能报告多种类别。
 */
enum class Category(val label: String) {
    /** 语句与表达式的结构规则、模块装载与语法错误。 */
    Syntax("语法"),

    /** 名字的定义、解析与可见性。 */
    Name("名称"),

    /** 类型不匹配、运算与转换的合法性、内建调用签名。 */
    Type("类型"),

    /** fun/act 颜色与副作用约束。 */
    Effect("效果"),

    /** T or E 返回契约、Result、or/fail/wrap/match。 */
    Result("错误处理"),

    /** val/var/mut 绑定种类、别名排他与 COW、标记、写回实参。 */
    Alias("别名"),

    /** char/string 的标量模型与构造校验。 */
    Char("字符"),

    /** 核心子集尚未覆盖的能力限制。 */
    Unimplemented("未实现"),
}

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

class DiagnosticBag {
    val all: List<Diagnostic> field = mutableListOf<Diagnostic>()
    var hasErrors: Boolean = false; private set

    /** 当前检查声明的来源文件栈(sema 错误归声明所在文件;空栈归入口)。 */
    private val fileStack = ArrayDeque<String>()

    fun pushFile(fileName: String?) {
        if (fileName != null) fileStack.addLast(fileName)
    }

    fun popFile() {
        if (fileStack.isNotEmpty()) fileStack.removeLast()
    }

    private fun resolveFile(fileName: String?): String? = fileName ?: fileStack.lastOrNull()

    fun error(category: Category, span: Span, message: String, fileName: String? = null) {
        all += Diagnostic(span, message, Severity.Error, category, resolveFile(fileName))
        hasErrors = true
    }

    fun warning(category: Category, span: Span, message: String, fileName: String? = null) {
        all += Diagnostic(span, message, Severity.Warning, category, resolveFile(fileName))
    }

    fun check() {
        if (hasErrors) throw CompileError(all.toList())
    }
}

class CompileError(val diagnostics: List<Diagnostic>) : RuntimeException(
    diagnostics.joinToString("\n"),
)
