package lumos.recast

/** DSL 解析出的程序：一组规则。 */
sealed class Rule {
    /** 普通规则：pattern [-> action] [where { ... }]。常见情况不写 where。 */
    data class Simple(
        val pattern: Pattern,
        val action: Action?,
        val conditions: List<Condition>,
    ) : Rule()

    /** 事实声明：fact pure(f) { status: proven, source: effect_analysis, ... }。 */
    data class Fact(
        val predicate: String,
        val args: List<String>,
        val status: FactStatus,
        val source: String,
        val evidence: String?,
        val scope: String?,
    ) : Rule()

    /** 算法重写：rewrite A -> B { match ... replace ... where ... preserve semantics ... }。罕见。 */
    data class Rewrite(
        val name: String,
        val target: String,
        val body: List<RewriteBodyItem>,
    ) : Rule()
}

/** 匹配模式。 */
sealed class Pattern {
    data class NodeType(val nodeType: String, val name: String? = null) : Pattern()
    data class StringLiteral(val value: String) : Pattern()
}

/** 动作。 */
sealed class Action {
    data class Replace(val code: String) : Action()
    object Delete : Action()
    data class Insert(val at: String, val text: String) : Action()
    data class Rename(val newName: String) : Action()
}

/** where 块内的条件。 */
sealed class Condition {
    data class File(val glob: String) : Condition()
    data class Kind(val kind: String) : Condition()
    data class Type(val type: String) : Condition()
    data class Visibility(val visibility: String) : Condition()
    object Handled : Condition()
    object NotHandled : Condition()
    data class Expr(val name: String, val op: String, val value: String) : Condition()
    /** where pure(f) / where terminates(g)：语义事实条件。 */
    data class FactCondition(val predicate: String, val args: List<String>) : Condition()
}

/** rewrite 块内的条目。 */
sealed class RewriteBodyItem {
    data class Match(val pattern: Pattern) : RewriteBodyItem()
    data class Replace(val pattern: Pattern) : RewriteBodyItem()
    data class Where(val conditions: List<Condition>) : RewriteBodyItem()
    data class Preserve(val value: String) : RewriteBodyItem()
    data class Verify(val value: String) : RewriteBodyItem()
    data class Cost(val value: String) : RewriteBodyItem()
}
