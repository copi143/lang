package lumos.shared.diag

/** 效果风格诊断的开关级别(报错/警告/忽略)。 */
enum class LintLevel { Error, Warning, Ignore }

/**
 * 效果风格的可开关诊断(--lint <rule>=<level>,级别 error|warning|ignore):
 *
 * - shortCircuitEffect(默认 Error):`&&`/`||` 的右操作数含副作用——条件副作用
 *   可能被短路跳过,语义意外类;必须写成 if 形态(条件副作用显式化)。
 * - siblingEffect(默认 Warning):同一值运算里并列组合多个副作用(二元运算
 *   两侧/调用实参并列)——可读性类;建议一行一个效果,先 val 绑定再组合。
 *
 * 豁免(两规则都不覆盖):管道嵌套(print(do_a())——数据流即嵌套)、每路径
 * 单效果(if 分支互斥)、or 链(错误路径的条件性是契约中心)、纯调用组合。
 */
data class LintSettings(
    val shortCircuitEffect: LintLevel = LintLevel.Error,
    val siblingEffect: LintLevel = LintLevel.Warning,
) {
    /** --lint 规则名 → 字段;未知规则返回 null(调用方报用法错误)。 */
    fun with(rule: String, level: LintLevel): LintSettings? = when (rule) {
        "short-circuit-effects" -> copy(shortCircuitEffect = level)
        "sibling-effects" -> copy(siblingEffect = level)
        else -> null
    }

    companion object {
        fun parseLevel(text: String): LintLevel? = when (text) {
            "error" -> LintLevel.Error
            "warning" -> LintLevel.Warning
            "ignore" -> LintLevel.Ignore
            else -> null
        }
    }
}
