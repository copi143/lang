package lumos.shared.diag

class DiagnosticBag {
    val all: List<Diagnostic> field = mutableListOf<Diagnostic>()
    var hasErrors: Boolean = false; private set

    /** 当前检查声明的来源文件栈(sema 错误归声明所在文件；空栈归入口)。 */
    private val fileStack = ArrayDeque<String>()

    fun pushFile(fileName: String?) {
        if (fileName != null) fileStack.addLast(fileName)
    }

    fun popFile() {
        if (fileStack.isNotEmpty()) fileStack.removeLast()
    }

    private fun resolveFile(fileName: String?): String? = fileName ?: fileStack.lastOrNull()

    /** 按文件的诊断级别(`@file [ @lint(...) ]`):键是诊断来源文件;没有登记的文件用调用方给的基准级别。 */
    private val fileLints = HashMap<String, LintSettings>()

    fun setFileLint(fileName: String, settings: LintSettings) {
        fileLints[fileName] = settings
    }

    /** 生效的级别设置:诊断所在文件([fileName],缺省取当前文件栈顶)有自己的 @lint 时用它,否则 [base]。 */
    fun lintFor(base: LintSettings, fileName: String? = null): LintSettings = fileLints[resolveFile(fileName)] ?: base

    fun error(category: Category, span: Span, message: String, fileName: String? = null, code: String? = null) {
        all += Diagnostic(span, message, Severity.Error, category, resolveFile(fileName), code)
        hasErrors = true
    }

    fun warning(category: Category, span: Span, message: String, fileName: String? = null, code: String? = null) {
        all += Diagnostic(span, message, Severity.Warning, category, resolveFile(fileName), code)
    }

    fun check() {
        if (hasErrors) throw CompileError(all.toList())
    }
}
