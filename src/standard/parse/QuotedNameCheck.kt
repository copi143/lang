package lumos.standard.parse

import lumos.parse.LumosLexer
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Span
import org.antlr.v4.runtime.CommonTokenStream

/**
 * 引号名字($"...")的内容边界(词法保持完整 token,内容域在解析层点名):
 *
 * - `$` 是内部修饰名分隔符(元组 TupN$…、泛型实例 f$T、struct 实例 Box$T),
 *   「用户不可书写 $」是这些名字不撞车的不变量,引号名同样不能开口;
 * - `.` 是限定路径分隔符(契约实现 A.f、别名限定 alias.T、:: 全局路径均按 . 切分),
 *   名字内的点会被误读成路径;
 * - NUL 不可表示(LLVM 侧名字经 C API 以 NUL 结尾字符串传递)。
 *
 * 展开后这些字符只会来自引号名(裸 NAME 的字符域不含它们),按 token 文本点名即可。
 */
object QuotedNameCheck {

    fun check(tokens: CommonTokenStream, diagnostics: DiagnosticBag) {
        for (t in tokens.tokens.orEmpty()) {
            if (t.type != LumosLexer.NAME) continue
            val text = t.text ?: continue
            val span = Span(t.line, t.charPositionInLine, t.charPositionInLine + (t.text?.length ?: 0))
            if ('$' in text) {
                diagnostics.error(
                    Category.Syntax, span,
                    "名字含保留字符 \$($ 是内部修饰名分隔符,不可书写;引号名也不例外)",
                )
            } else if ('.' in text) {
                diagnostics.error(
                    Category.Syntax, span,
                    "名字含保留字符 .(. 是限定路径分隔符——契约实现/别名限定/全局路径按它切分,不可书写;引号名也不例外)",
                )
            } else if ('\u0000' in text) {
                diagnostics.error(Category.Syntax, span, "名字不能含 NUL 字符")
            }
        }
    }
}
