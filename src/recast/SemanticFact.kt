package lumos.recast

/** 语义事实的可信度等级。 */
enum class FactStatus {
    /** 由证明器、可检查证明证书或可信分析规则确认。 */
    Proven,
    /** 由静态分析或规范化规则推导，强度取决于分析器保证。 */
    Derived,
    /** 来自用户契约、注解、配置或外部环境假设。 */
    Assumed,
    /** 没有足够信息判断真或假，不得当作 true。 */
    Unknown,
}

/** 单个语义事实记录。
 *
 * @param predicate 谓词名，如 "pure"、"terminates"、"no_negative_cycle"
 * @param args 谓词参数，如 ["f"]、"n - 1"
 * @param status 可信度
 * @param 来源：effect_analysis / user_contract / proof / ...
 * @param evidence 证据引用，如 "proof://effects/f"、"annotation://@pure"
 * @param scope 适用范围描述，可选
 */
data class SemanticFact(
    val predicate: String,
    val args: List<String>,
    val status: FactStatus,
    val source: String,
    val evidence: String? = null,
    val scope: String? = null,
) {
    /** 是否在匹配中可被当作 true（proven / derived / assumed 均可，unknown 不可）。 */
    fun isSatisfied(): Boolean = status != FactStatus.Unknown

    override fun toString(): String {
        val argsText = if (args.isEmpty()) "" else "(${args.joinToString(",")})"
        return "$predicate$argsText:${status.name.lowercase()} @$source"
    }
}
