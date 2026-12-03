package lumos.ast.core

import lumos.shared.diag.Span

/**
 * 程序级调用事实（F2：IPO 决策基建——F3 版本化与 F4 代价模型的数据源）。
 * 由 BuildCallGraph pass（Stackify 之后）产出，纯分析无行为变化。
 *
 * v1 词汇边界：只覆盖直接具名调用（NameExpr callee）；间接调用（lambda/
 * 函数值）与变体构造不进调用图。实参的 UNIQ 形态不在此时收集——uniq
 * 分析在管线更后，F3 自行向 CoreOwnership 的 uniqueCalls 查询。
 */

/** 调用点的实参形态。 */
enum class ArgForm {
    /** 栈化名（stackSlot 绑定的引用，含 escapeBox 装箱位——F3 flat 版本的分派点）。 */
    STACKED,

    /** 常量字面量（整数/浮点/bool/char/字符串/零值——常量版本化的原料）。 */
    CONST,

    /** array(k) 构造（k 是字面量）——数组长度编译期可知，边界可信版本化
     *  （F3-D：被调该参数位的下标全部可证 < k 时生成免检查版本）的原料。 */
    LEN_CONST,

    /** 其余：逃逸构造/Obj 句柄/复合表达式。 */
    OBJ,
}

/** 函数参数在体内的使用归类（决定该参数在各 ABI 版本中的传法）。 */
enum class ParamUseForm {
    /** 仅字段读取（p.x）——flat 版本可按字段拆标量。 */
    FIELD_READ,

    /** tag/payload 读取（变体参数的拆解）。 */
    TAG_READ,

    /** `x[]` 读（mut 参数的读值）。 */
    DEREF_READ,

    /** 存入其它聚合/数组（逃逸——obj 语义不可拆）。 */
    STORED,

    /** 作为实参转发给其它调用。 */
    FORWARDED,

    /** 作为返回值。 */
    RETURNED,

    /** 纯丢弃（表达式语句）。 */
    DROPPED,

    /** 被间接调用（p(args) 的 callee 位）——函数值参数的"同帧回调"形态,
     *  lambda 栈化的白名单依据:被调在当前帧存活期内同步调用,不存储。 */
    CALL,

    /** 其它形态（比较/运算/下标/赋值 RHS/lambda 捕获…）。 */
    OTHER,
}

/** 一个调用点：调用方函数 → 被调名 + 逐实参形态。 */
data class CallSite(
    val caller: String,
    val callee: String,
    val args: List<ArgForm>,
    val span: Span,
)

/** 一个函数参数的使用画像。 */
data class ParamUses(val forms: Set<ParamUseForm>)

/** 程序级调用事实：调用点列表 + 各函数参数的使用归类。 */
data class CallFacts(
    val callSites: List<CallSite>,
    val paramUses: Map<String, List<ParamUses>>,
)
