package lumos.shared.diag

class CompileError(val diagnostics: List<Diagnostic>) : RuntimeException(diagnostics.joinToString("\n"))
