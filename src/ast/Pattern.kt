// 匹配模式(Pattern 族):match 臂的左值形态;Check 校验并绑定变量。
package lumos.ast

import lumos.diag.Span

sealed interface Pattern : SharedNode {
    /** 词法/域不合法的模式字面量(AstBuilder 降级产出;Check 报诊断)。 */
    data class Invalid(val reason: String, override val span: Span) : Pattern
    data class Wildcard(override val span: Span) : Pattern
    data class Int(val value: Long, override val span: Span) : Pattern
    data class Name(val name: String, val inner: Pattern?, override val span: Span) : Pattern
    data class Result(val qualifier: String, val variant: String, val inner: Pattern, override val span: Span) : Pattern
}
