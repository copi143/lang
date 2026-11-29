package lumos.shared.diag

/**
 * 诊断编号注册表——细分与编号的单一事实源(docs/diagnostics.md 为其文档镜像)。
 *
 * - **大类**:编号按 [Category] 分段,前缀即大类助记(SYN/NAM/TYP/EFF/RES/ALI/CHR/LIM);
 *   431 个发射点的类别归属已 100% 存在(发射位携带 Category),大类划分 = 类别集合本身。
 * - **编号**:`大类前缀-段内三位序号`(EFF-001),**只增、不改、不复用**;消息文案可改、
 *   类别可精化,编号恒定。严重度与编号解耦——大多数诊断可调整
 *   (`--lint <slug>=<level>`),显示的 错误/警告 标签随生效级别走。
 * - **可调整性**:默认全部可调整(--lint 按 slug 开关);个别不可调整的条目
 *   (若出现)以 `adjustable = false` 显式标记。
 * - **同步纪律**:registry ↔ docs/diagnostics.md 由锁测试对照,漂移即红。
 */
enum class Diag(
    val category: Category,
    val seq: Int,
    val slug: String,
    val default: LintLevel,
    val doc: String,
) {
    // ---- 效果(EFF) ----
    ShortCircuitEffect(
        Category.Effect, 1, "short-circuit-effect", LintLevel.Error,
        "&&/|| 的右操作数含副作用,可能被短路跳过;条件副作用应写成 if 形态",
    ),
    SiblingEffect(
        Category.Effect, 2, "sibling-effect", LintLevel.Warning,
        "同一值运算并列组合了多个副作用;建议一行一个,先 val 绑定各效果再组合",
    ),
    ;

    /** 显示编号:大类助记-三位序号(严重度中性——可调整诊断的级别随 --lint 走)。 */
    val code: String get() = "${category.prefix}-${seq.toString().padStart(3, '0')}"

    companion object {
        /** slug → 条目(--lint 开关名与注册表的对照点)。 */
        fun bySlug(slug: String): Diag? = entries.firstOrNull { it.slug == slug }
    }
}
