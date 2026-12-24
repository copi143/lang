package lumos.ast

/**
 * 匹配模式(Pattern 族):match 臂的左值形态;Check 校验并绑定变量。
 */

import java.math.BigInteger

import lumos.shared.diag.Span

sealed interface Pattern : SharedNode {
    /** 词法/域不合法的模式字面量(AstBuilder 降级产出;Check 报诊断)。 */
    data class Invalid(val reason: String, override val span: Span) : Pattern
    data class Wildcard(override val span: Span) : Pattern
    data class Int(val value: BigInteger, override val span: Span) : Pattern
    data class Bool(val value: Boolean, override val span: Span) : Pattern
    data class TriboolLit(val value: Tribool, override val span: Span) : Pattern
    data class Char(val value: kotlin.Int, override val span: Span) : Pattern

    /** 范围模式 lo..hi:上界开区间,与 for 的 start..end 语义一致。 */
    data class Range(val lo: BigInteger, val hi: BigInteger, override val span: Span) : Pattern

    /** or 模式:任一分支命中即中;分支不得绑定(Check 强制)。 */
    data class Or(val alternatives: List<Pattern>, override val span: Span) : Pattern
    data class Name(val name: String, val inner: Pattern?, override val span: Span) : Pattern {
        /** Check 回填:解析到的变体符号(裸名按 scrutinee 类型/限定名消歧后)。
         *  LowerMatch 按符号取 tag/载荷——成员跨类型同名时按名查找会歧义,
         *  符号是唯一权威。null = 非变体绑定(捕获名)。 */
        var resolvedVariant: VariantSymbol? = null
    }

    data class Result(val qualifier: String, val variant: String, val inner: Pattern, override val span: Span) : Pattern {
        /** Check 回填:限定变体模式解析到的成员符号(LowerMatch 归一化时带过去)。 */
        var resolvedVariant: VariantSymbol? = null
    }

    /**
     * 带类型的绑定 `n: T` / `_: T`(联合按成员类型拆)。只在 match 分支的顶层合法:Check 在
     * 分支入口把它归一成成员构造器模式([Name] + resolvedVariant,内层是绑定名/通配)——
     * 归一之后绑定树遍历、值域分析与下降层只见到标准形态,本节点不进入 Core。
     */
    data class Typed(val binder: String?, val type: TypeAst, override val span: Span) : Pattern

    /** 元组模式 (p1, p2):arity >= 2;(p) 分组归一为 p。 */
    data class Tuple(val elements: List<Pattern>, override val span: Span) : Pattern

    /** struct 模式 P#{ x: 子模式 }:未列字段按通配处理(忽略)。 */
    data class Struct(
        val name: String,
        val fields: List<Pair<String, Pattern>>,
        override val span: Span,
    ) : Pattern
}
