package lumos.diag

/**
 * 编译器内部不变量被破坏时抛出的错误。
 *
 * 这不是用户程序诊断：用户可见的问题仍由 DiagnosticBag / CompileError 报告。
 * 内部错误必须携带发生阶段、稳定的不变量名和源码位置，便于定位 pass 漂移。
 */
class InternalCompilerError(
    val stage: String,
    val invariant: String,
    val span: Span,
    val detail: String,
) : IllegalStateException(
    "内部编译错误 [$stage/$invariant] $span: $detail",
)
