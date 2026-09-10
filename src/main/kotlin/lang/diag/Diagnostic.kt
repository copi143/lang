package lang.diag

data class Span(val line: Int, val col: Int) {
    companion object {
        val none: Span = Span(0, 0)
    }

    override fun toString(): String = "$line:${col + 1}"
}

data class Diagnostic(val span: Span, val message: String) {
    override fun toString(): String = "$span: $message"
}

class DiagnosticBag {
    private val items = mutableListOf<Diagnostic>()

    val all: List<Diagnostic> get() = items
    val hasErrors: Boolean get() = items.isNotEmpty()

    fun error(span: Span, message: String) {
        items += Diagnostic(span, message)
    }

    fun check() {
        if (hasErrors) throw CompileError(items.toList())
    }
}

class CompileError(val diagnostics: List<Diagnostic>) : RuntimeException(
    diagnostics.joinToString("\n"),
)
