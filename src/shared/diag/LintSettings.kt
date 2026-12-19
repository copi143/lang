package lumos.shared.diag

/** 效果风格诊断的开关级别(报错/警告/忽略)。 */
enum class LintLevel { Error, Warning, Ignore }

/**
 * 可调整诊断的开关集合(--lint <slug>=<level>):slug 对应注册表 [Diag] 条目,
 * 未覆盖的 slug 用注册表默认级别。大多数诊断可调整;Ignore = 不报告且不阻断
 * 编译(Error 级被下调时,被污染的类型经既有恢复通道继续)。
 */
data class LintSettings(val levels: Map<String, LintLevel> = emptyMap()) {
    /**
     * 生效级别:显式覆盖优先,否则注册表默认。
     * 管道是语句规则的受控例外:只能同等或更宽松,更严格的配置向语句级别收敛。
     */
    fun levelOf(diag: Diag): LintLevel {
        val configured = levels[diag.slug] ?: diag.default
        return if (diag == Diag.PipelineEffect) maxOf(configured, levelOf(Diag.StatementEffect)) else configured
    }

    /** --lint <slug>=<level>:未知 slug/级别返回 null(调用方报用法错误)。 */
    fun with(slug: String, level: LintLevel): LintSettings? {
        if (Diag.bySlug(slug) == null) return null
        return copy(levels = levels + (slug to level))
    }

    companion object {
        fun parseLevel(text: String): LintLevel? = when (text) {
            "error" -> LintLevel.Error
            "warning" -> LintLevel.Warning
            "ignore" -> LintLevel.Ignore
            else -> null
        }

        /**
         * `"规则=级别"` 规格(@lint 的实参形态)的拆分:规则与级别文本。等号之前没有规则
         * (没有等号,或等号在开头)时规则为空串,由调用方按非法形态处理。
         */
        fun splitSpec(spec: String): Pair<String, String> {
            val eq = spec.indexOf('=')
            return if (eq <= 0) "" to "" else spec.substring(0, eq) to spec.substring(eq + 1)
        }
    }
}
