package lumos.core

/**
 * Core 层内仍可继续细分的“正常形态”。
 *
 * Core AST 的节点集合不随 pass 改变；形态只描述同一棵 Core AST 在某个阶段
 * 必须满足的结构约束。形态按流水线逐步收紧：
 *
 * ```
 * Surface -> ForLowered -> Anf -> IfLowered -> FlatBranches
 *         -> MatchLowered -> Structured -> Monomorphic -> Analyzed
 * ```
 *
 * - [forbiddenFeatures]：当前形态不得再出现的语言级节点；
 * - [requiredProperties]：当前形态必须已经满足的结构性质。
 *
 * 这些约束由 [CoreVerifier] 在每个 pass 前后执行，避免 pass 顺序只存在于
 * 注释和调用者经验中。
 */
data class CoreForm(
    val name: String,
    val forbiddenFeatures: Set<CoreFeature> = emptySet(),
    val requiredProperties: Set<CoreProperty> = emptySet(),
) {
    fun forbidding(feature: CoreFeature): CoreForm =
        copy(forbiddenFeatures = forbiddenFeatures + feature)

    fun requiring(property: CoreProperty): CoreForm =
        copy(requiredProperties = requiredProperties + property)

    fun without(property: CoreProperty): CoreForm =
        copy(requiredProperties = requiredProperties - property)

    companion object {
        /** Desugar/CoreEval 后的形态：仍可含 for、if 表达式、match、or/fail。 */
        val Surface = CoreForm("surface")

        /** LowerFor 后：for 已全部下降为显式 while。 */
        val ForLowered = Surface.forbidding(CoreFeature.FOR)

        /** Anf 后：普通复合表达式已原子化；高层控制结构仍待下降。 */
        val Anf = ForLowered.requiring(CoreProperty.ANF)

        /** LowerIf 后：表达式形式的 if 已下降为多分支。 */
        val IfLowered = Anf.forbidding(CoreFeature.IF_EXPR)

        /** FlattenBranches 后：else 尾部的多分支链已扁平化。 */
        val FlatBranches = IfLowered.requiring(CoreProperty.FLAT_BRANCHES)

        /** LowerMatch 后：match 已下降为多分支。模式条件由本 pass 生成，
         *  因而不再继承 ANF 的“所有操作数原子”保证。 */
        val MatchLowered = FlatBranches
            .forbidding(CoreFeature.MATCH)
            .without(CoreProperty.ANF)

        /** LowerCatch 后：只剩 Core 层的结构化控制流与显式退出。 */
        val Structured = MatchLowered
            .forbidding(CoreFeature.CATCH)
            .forbidding(CoreFeature.FAIL)

        /**
         * Monomorphize 后：可执行函数及其 Core 表达式中的泛型占位类型已全部替换。
         * 泛型 struct 模板仍可能作为声明留在 program.decls，不属于执行体契约范围。
         */
        val Monomorphic = Structured.requiring(CoreProperty.MONOMORPHIC)

        /** Core 分析完成后：三个分析 pass 均显式完成，结果完整且引用有效。 */
        val Analyzed = Monomorphic.requiring(CoreProperty.ANALYZED)
    }
}

/** 可在 Core pass 过程中被逐步消除的语言级结构。 */
enum class CoreFeature {
    FOR,
    IF_EXPR,
    MATCH,
    CATCH,
    FAIL,
}

/** Core 层内随 pass 逐步建立的结构性质。 */
enum class CoreProperty {
    /** 普通复合表达式已由显式绑定拆成原子形式。 */
    ANF,

    /** 多分支的 else 尾部不再嵌套另一条多分支链。 */
    FLAT_BRANCHES,

    /** 不再含泛型变量、契约 Self 或编译期伪整数。 */
    MONOMORPHIC,

    /** 数据流分析 pass 已显式完成，结果完整且只引用当前函数体中的节点。 */
    ANALYZED,
}
