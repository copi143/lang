package lumos.ast.core

import java.math.BigInteger

import lumos.ast.*
import lumos.shared.num.FloatLiteral
import lumos.shared.diag.Span

/**
 * 去糖后的核心 AST。
 *
 * 顶层声明仍复用 surface AST 的声明节点；函数体统一转换成这里的 CoreBlock。
 * for / if 表达式 / match / or / fail 会在后续下降阶段消除；lambda 仍作为高层节点保留。
 */
data class CoreProgram(
    val decls: List<Decl>,
    val functions: List<CoreFunction>,
    /** `ffi val` 导出常量(外部符号 + 强制保留;`@section` 仅改段):
     *  Desugar 登记,CoreEval 回填 [ExportedConst.init] 为求值后的字面量
     *  (链接期档为含 [CoreFnAddrExpr] 的常量表达式),CoreToLow 落成
     *  LowGlobal。编译期档引用点内联;链接期档引用点 load。 */
    val exportedConsts: List<ExportedConst> = emptyList(),
    /** 链接期常量(初值含 `&f`,非 ffi val):internal 全局,引用点 load,
     *  def 域不可用。Desugar 登记,CoreEval 回填 [LinkedConst.init] 为原体
     *  表达式(常量表达式:字面量 + 函数地址 + 聚合),CoreToLow 落 LowGlobal。 */
    val linkedConsts: List<LinkedConst> = emptyList(),
    val flat: Set<String> = emptySet(),
    val flatVariants: Set<String> = emptySet(),
    /** 免装箱小对象的构造点 span 集合(EscapeAnalysis 填充):栈上 alloca 平铺,
     *  免 rt_new_record/rc——值对象编译器决定最紧凑结构。 */
    val stackPlaced: Set<Span> = emptySet(),
    /** 所有权决策(LSP hover/调试用;CoreOwnership 填充)。 */
    val ownershipDecisions: List<OwnershipDecision> = emptyList(),
    /** 程序级调用事实(F2 IPO 基建;BuildCallGraph pass 填充,F3/F4 消费)。 */
    val callFacts: CallFacts? = null,
    /**
     * flat 版本计划(F3,Versionize pass 填充):函数名 → struct 参数下标集
     * (收益驱动恒单元素;@mem(stack) 的 L1 语义允许多聚合全拆)。CoreToLow
     * 为这些函数额外产生 f$flat 版本(聚合参数拆字段传递);
     * flatCallee 标记的调用点分派到 flat 版。
     */
    val flatFuns: Map<String, List<Int>> = emptyMap(),
    /**
     * 常量版本计划(F3-A,Versionize pass 填充):函数名 → 版本列表(按值去重,
     * 每函数有版本预算)。CoreToLow 为每个版本产生 f$const<k> 版本(签名删
     * 常量参数位,常量在版本 prologue 直存参数槽——体零改写,常量折叠交给
     * SROA);constCallee 标记的调用点跳过常量实参分派到对应版本。
     */
    val constFuns: Map<String, List<ConstVersion>> = emptyMap(),
    /** SlotResolve 已跑:全部值名字绑定/使用点已带 slotId(CoreVerifier 契约)。 */
    val slotsResolved: Boolean = false,

    /** L3 region 逃逸物化:需在堆上复制的 CoreExpr 引用集(NoHeap 记录,CoreToLow
     *  在降下该表达式时插入 rt_region_materialize 调用)。按引用身份匹配——
     *  CoreOwnershipLastUse 会改写 CoreNameExpr.move 等字段,不能用 data class 哈希。 */
    val regionMaterializePositions: Set<CoreExpr> = emptySet(),
    /**
     * 边界可信版本计划(F3-D,Versionize pass 填充):函数名 → 版本列表。
     * 每个版本是**被调函数体的副本**(idx 参数位带调用方带入的长度事实
     * k——BoundsProve 在副本上把该参数的全部下标打 boundsProven,原版
     * 树不动),同 ABI 签名(flatFuns/constFuns 之外的第三类版本,不叠加);
     * CoreToLow 对副本照常产生 f$trusted(下标免检查——内联 GEP);
     * trustedCallee 标记的调用点(实参是 array(k) 构造且该位下标全可证)
     * 分派到版本。
     */
    val trustedFuns: Map<String, List<TrustedVersion>> = emptyMap(),
    /**
     * 无头版本计划(identity struct / fun 闭包栈化配套;Versionize pass 填充):
     * 函数名 → 无头版本列表（每个版本记录哪些参数按无头布局传入）。CoreToLow
     * 为每个版本产生 `f$raw` 形态的函数(无头参数传裸 payload/闭包指针;函数体内
     * 字段访问、闭包拆解与相关运行时调用走无头通道)。调用点由 lowerNamedCall
     * 按实参的无头集合匹配对应版本。
     */
    val rawFuns: Map<String, List<RawVersion>> = emptyMap(),
)

/**
 * 一个无头版本：被调函数的 [indices] 号参数按无头布局传入（裸指针，无对象头），
 * 版本函数名为 [name]。v1 为实际被无头实参调用的参数子集各生成一个版本。
 */
data class RawVersion(
    val indices: List<Int>,
    val name: String,
)

/**
 * 一个 `ffi val` 导出常量:名为 [name] 的编译期常量要求在产物中实体化为
 * 外部符号([externName] 覆盖名 ?: [name])并强制保留(llvm.used);
 * [section] 非 null 时放置到该段(纯放置,不含保留)。[init] 由 CoreEval
 * 回填为求值后的字面量(标量/定长数组);null = 尚未求值。
 */
data class ExportedConst(
    val name: String,
    val type: SemaType,
    val externName: String?,
    val section: String?,
    val span: Span,
    /** 链接期档(初值含 `&f`):init 为原体常量表达式,引用点 load;
     *  false = 编译期档,init 为求值字面量,引用点内联。 */
    val linked: Boolean = false,
    val init: CoreExpr? = null,
)

/**
 * 一个链接期常量实体(internal):名为 [name] 的顶层 val 初值含 `&f`,
 * 编译期不可求值,实体化为 internal 全局([init] 为常量表达式),
 * 引用点 load,def 域不可用。
 */
data class LinkedConst(
    val name: String,
    val type: SemaType,
    val span: Span,
    val init: CoreExpr? = null,
)

/**
 * 一个常量版本(F3-A):被调函数的第 [idx] 个参数在本版本中固化为字面量
 * [value](标量字面量,值键去重)——版本函数名 [name](fn$const<k>)。
 * 语义等价性由构造保证:常量进参数槽 = 实参进参数槽(beta 归约的降层形态)。
 */
data class ConstVersion(
    val idx: Int,
    val value: CoreExpr,
    val name: String,
)

/**
 * 一个边界可信版本(F3-D):被调函数的第 [idx] 个(数组)参数在调用点带入
 * 长度事实 [len](实参是 array(k) 构造),[source] 是被调函数的原节点,
 * [body] 是**函数体副本**(该参数下标已全部打 boundsProven——
 * BoundsProve.proveWith 在副本上判定+打标,原版树不动;[param] 是参数
 * 名)——版本函数名 [name](fn$trusted)。等价性由构造保证:下标在编译期
 * 已证 < len,运行期检查是同一命题的重言式。
 */
data class TrustedVersion(
    val idx: Int,
    val param: String,
    val len: BigInteger,
    val name: String,
    val source: CoreFunction,
    val body: CoreBlock,
)

/** 所有权决策记录:hover 显示与 -Xdump-ownership 的数据源。 */
data class OwnershipDecision(
    val stage: String,
    val kind: String,
    val name: String,
    val reason: String,
    val spanText: String,
)

/** 去糖后的函数参数：类型已是 Check 解析的 SemaType（mark 参数已滤）。 */
data class CoreParam(
    val name: String,
    val type: SemaType,
    val kind: BindKind,
) {
    /** SlotResolve 分配的参数绑定身份(与 CoreBindStmt.slotId 同一命名空间)。 */
    var slotId: Int? = null
}

data class CoreFunction(
    val name: String,
    val color: Color,
    /** 运行时形参；mark 参数已滤。 */
    val params: List<CoreParam>,
    /**
     * 源级形参；保留 mark 参数的位置，供调用实参投影到运行时形参。
     * 默认与 [params] 相同（无擦除参数的普通函数）。
     */
    val sourceParams: List<CoreParam> = params,
    /** Check 解析的返回类型；null 表示 Unit。 */
    val retType: SemaType?,
    /** `T or E` 的立即处理契约；与可存储的普通 Result 返回形态不同。 */
    val immediate: Boolean = false,
    val body: CoreBlock,
    /** 稳定帧标识；用于 CoreExitStmt 的 CoreFrame.Function 目标。 */
    val frameId: Int,
    /** `@inline` 等来源的强制内联策略；默认 Normal。 */
    val inlinePolicy: InlinePolicy = InlinePolicy.Normal,
    /** 泛型类型参数名；非空即模板(单态化通道深拷贝替换后按修饰名生成)。 */
    val genericParams: List<String> = emptyList(),
    /** 带契约约束的泛型参数名(域归约豁免：实例键保持具体类型——身份分派
     *  依赖定位实参的具体类型,AnyObj 共享体会丢失分派信息)。 */
    val genericConstraints: Set<String> = emptySet(),
    /** 由 CoreOwnership 的 Uniq 投影在 Core 上填充；默认空表示无优化点，是否已执行由 analysisState 判定。 */
    val normal: CoreFnAnalysis = CoreFnAnalysis(emptySet(), emptySet()),
    val unique: CoreFnAnalysis? = null,
    /** Core 分析 pass 的显式完成状态；空结果不能替代完成标记。 */
    val analysisState: CoreAnalysisState = CoreAnalysisState(),
    /** CoreOwnership 失败回滚计划的 violation；null 表示不适用，是否已分析由 analysisState 判定。 */
    val failPlanViolation: Boolean? = null,
    /** ffi 外部函数:由后端生成 LLVM 外部声明,不加 `fn_` 前缀。 */
    val isFfi: Boolean = false,
    /** `@symbol("c_name")` 的外部符号名(仅 ffi;Desugar 从 FunDecl 穿入)。 */
    val externName: String? = null,
    /** ffi 签名的参数逃逸标记(Desugar 从参数注解穿入,与 params 对齐;
     *  esc/own 开逃逸窗口,borrow 显式默认)。非 ffi 恒空。 */
    val paramEscapes: List<String?> = emptyList(),
    /** ffi 签名的参数权限注解集合(Desugar 从参数注解穿入,与 params 对齐;
     *  readable/writable/notAlias 可并存;FfiPermissionCheck pass 按 AliasFlow
     *  别名事实检查 notAlias 实参,@writable 实参匹配在 sema)。非 ffi 恒空。 */
    val paramPermissions: List<Set<String>> = emptyList(),
    /** ffi 签名的返回位逃逸标记(own=记录已逃逸;end=关闭逃逸窗口;
     *  borrow=显式默认)。非 ffi 恒 null。 */
    val retEscape: String? = null,
    /** JVM 绑定(无体 ffi 声明上的 @jvmStatic/@jvmMethod/@jvmNew,Desugar 从 FunDecl 穿入):
     *  JVM 后端据此生成转发;原生后端不读。 */
    val jvmBinding: JvmBinding? = null,
    /** vararg 尾位(仅 ffi;Desugar 从 FunDecl 穿入,下降据此发 vararg 函数类型)。 */
    val isVariadic: Boolean = false,
    /** @runtime 协议函数:符号直译(不加 fn_ 前缀),签名走普通 ABI。 */
    val isRuntime: Boolean = false,
    /** @mem(local) 的 L2 内存契约(Desugar 从 FunDecl 穿入;NoHeap pass 验证)。 */
    val memLocal: Boolean = false,
    /** @mem(stack) 的 L1 内存契约(Desugar 从 FunDecl 穿入;签名强制 flat,
     *  无 Obj 版;NoHeap pass 验证签名与体内)。 */
    val memStack: Boolean = false,
    /** @mem(region) 的 L3 内存契约(Desugar 从 FunDecl 穿入;进入时 bump
     *  region、退出整体释放——CoreToLow 注入 prologue/收尾,rt_alloc 见
     *  current region 走 region 分配;NoHeap pass 验证构造不逃逸)。 */
    val memRegion: Boolean = false,
    /** env 依赖集(Desugar 从 FunDecl 穿入;参数已含 env 尾参,本字段供
     *  单态化给实例调用符号回填 envDeps、调用点域推断剥 env 尾参)。 */
    val envDeps: List<lumos.ast.EnvDep> = emptyList(),
    /** @checked：对函数内 add/sub/mul 做值域证明，未证明的运算保留运行时 overflow 检查。 */
    val checkedArithmetic: Boolean = false,
    /**
     * @requires 前置条件（Desugar 从 FunDecl 穿入，仅 @checked 函数非空）：
     * 函数体内证明把它们收窄进初始值域环境，入口处插运行时检查——违反即 trap，
     * 使体内证明的前提在运行时成立。泛型函数暂不支持（Check 点名拒绝）。
     */
    val requires: List<CoreExpr> = emptyList(),
    /**
     * @ensures 后置条件（Desugar 从 FunDecl 穿入，仅 @checked 函数非空）：
     * 条件里的 `result` 名字指返回值；每个成功 return 出口插运行时检查（违反即
     * trap），@checked 调用点把契约收窄进返回值事实。泛型函数暂不支持。
     */
    val ensures: List<CoreExpr> = emptyList(),
)

/** CoreEval 后必须消去的编译期专用 def；普通双模式 def 不受影响。 */
val CoreFunction.phaseOnly: Boolean
    get() = color == Color.Def &&
        (retType is SemaType.PhaseInt || sourceParams.any { it.type is SemaType.PhaseInt })

/** Core 分析 pass 的完成状态；每个标记只由对应 pass 写入。 */
data class CoreAnalysisState(
    val lastUseComplete: Boolean = false,
    val failOrderComplete: Boolean = false,
    val uniqComplete: Boolean = false,
)

/** skip/uniqueCalls 使用 IdentityHashMap 语义的集合，节点身份必须来自同一棵 CoreBlock。 */
data class CoreFnAnalysis(
    val skip: Set<CoreAssignStmt>,
    val uniqueCalls: Set<CoreCallExpr>,
)

sealed interface CoreNode : Node

data class CoreBlock(val stmts: List<CoreStmt>, override val span: Span) : CoreNode {
    constructor(span: Span, builderAction: MutableList<CoreStmt>.() -> Unit) : this(buildList(builderAction), span)
}

sealed interface CoreStmt : CoreNode

data class CoreBindStmt(
    val kind: BindKind,
    val name: String,
    val value: CoreExpr,
    override val span: Span,
    /** false 表示绑定是借用的（例如 match 载荷），不参与释放。 */
    val owned: Boolean = true,
    /** Check/ValueFlow 证明的初值非空整数半开区间 [lo, hi)（BoundsProve 消费）。 */
    val provenRange: Pair<BigInteger, BigInteger>? = null,
) : CoreStmt {
    /**
     * Stackify pass(P1a,决策在 Core 层)的栈化标记:绑定的对象本体落在
     * Low 层的 alloca 栈槽(执行见 CoreToLow.lowerStackBind)。标记语义
     * 契约由 CoreVerifier 验证:该绑定名的全部使用都在逃逸白名单内
     * (字段读/tag·payload 读/match scrutinee/struct 的 ==/纯丢弃/
     * Val 转名)——白名单判定是 Stackify 与 Verifier 共享的同一实现。
     */
    var stackSlot: Boolean = false

    /**
     * SlotResolve 分配的绑定身份(函数内唯一)。事实/表按它键——名字会被
     * 影子绑定复用(同名不同槽),按名字键的分析(旧 RegionEscapeFlow/
     * CoreToLow 的 slots 表)因此分不清内外层绑定,要靠块出口恢复等补丁;
     * 槽身份让影子绑定天然分离。
     */
    var slotId: Int? = null
}

data class CoreAssignStmt(
    val target: CoreLValue,
    val value: CoreExpr,
    override val span: Span,
    /** Check/ValueFlow 证明的右值非空整数半开区间 [lo, hi)（BoundsProve 消费）。 */
    val provenRange: Pair<BigInteger, BigInteger>? = null,
) : CoreStmt

data class CoreBranch(
    val cond: CoreExpr,
    val block: CoreBlock,
    override val span: Span,
) : CoreNode

/** 统一的多分支：if / else-if 链和 match 都使用这个节点。 */
data class CoreMultiBranch(
    val branches: List<CoreBranch>,
    val elseBlock: CoreBlock?,
    override val span: Span,
) : CoreStmt

data class CoreWhileStmt(
    val cond: CoreExpr,
    val body: CoreBlock,
    override val span: Span,
    /** for 下降后的每轮步进；`continue` 跳到 step（无 step 则跳 cond）。 */
    val step: CoreBlock? = null,
    /** 循环标签；`break@label` / `continue@label` 据此定位目标循环。 */
    val label: String? = null,
    /** 循环帧 id(跨 lambda 的 break/continue 的目标;程序内唯一,Desugar 自 WhileExpr.loopId 重编号)。 */
    val loopId: Int? = null,
    /** 循环不变量条件(专用语法 `while cond invariant(inv)` 的下降);CheckedArithmetic
     *  做归纳验证(入口保持 + 体执行保持),证明通过则消除体首运行时 assert。 */
    val invariant: CoreExpr? = null,
) : CoreStmt

data class CoreForStmt(
    val name: String,
    val start: CoreExpr,
    val end: CoreExpr?,
    val body: CoreBlock,
    override val span: Span,
    val label: String? = null,
    /** 循环帧 id(程序内唯一;LowerFor 下降时带入生成的 [CoreWhileStmt.loopId])。 */
    val loopId: Int? = null,
    /** Check/ValueFlow 证明的范围 for 起止半开区间 [lo, hi)（LowerFor 透传到 __for_lo / __for_hi）。 */
    val startRange: Pair<BigInteger, BigInteger>? = null,
    val endRange: Pair<BigInteger, BigInteger>? = null,
) : CoreStmt {
    /**
     * SlotResolve 分配的循环变量绑定位(LowerFor 通常已把 for 消解成 while +
     * bind,此为防御性分配;LowerFor 未消解的形态靠它保持身份唯一)。
     */
    var loopVarSlotId: Int? = null
}

/** 退出目标帧：具名函数和 lambda 都用稳定 frameId。 */
sealed interface CoreFrame {
    data class Function(val frameId: Int) : CoreFrame
    data class Lambda(val frameId: Int) : CoreFrame

    /** 跨 lambda 的 break/continue 的目标循环帧:[loopId] 是程序内唯一的循环帧 id
     *  (即 [CoreWhileStmt.loopId];Desugar 按函数体重编号 Check 的循环 id 得到)。
     *  循环所在的帧(具名函数或外层 lambda)持有控制帧,中间 lambda 经 env 转发它的指针。 */
    data class Loop(val loopId: Int) : CoreFrame
}

enum class ExitEffect(val label: String) {
    Success("success"), Fail("fail"),

    /** 跨 lambda 的 break / continue:目标恒为 [CoreFrame.Loop],不带值。 */
    Break("break"), Continue("continue");

    companion object {
        fun label(label: String): ExitEffect? = when (label) {
            "success" -> Success
            "fail" -> Fail
            "break" -> Break
            "continue" -> Continue
            else -> null
        }
    }
}

/** 显式捕捉绑定；Core 层不再依赖 surface 的 Symbol。 */
enum class CaptureMode { Shared }

data class CoreCapture(
    val name: String,
    val type: SemaType,
    val mode: CaptureMode = CaptureMode.Shared,
    val span: Span = Span.none,
) {
    /**
     * SlotResolve 解析到的**外层**绑定身份(捕获是外层绑定的只读快照)。
     * lambda 体内对捕获名的引用经词法作用域解析到同一 id——事实继承与
     * 捕获位逃逸查问都用它。
     */
    var slotId: Int? = null
}

/** lambda 内联策略；surface 语法之后接入。 */
enum class InlinePolicy { Normal, ForceInline }

/**
 * 统一的退出语句。
 *
 * return / leave / fail 都归到这里，差别只在目标帧和成功/失败效果；
 * 以后支持跨多层退出时只需扩展 target，不需要再新增 CoreStmt 子类。
 */
data class CoreExitStmt(
    val target: CoreFrame,
    val effect: ExitEffect,
    val value: CoreExpr?,
    override val span: Span,
) : CoreStmt

data class CoreBreakStmt(override val span: Span, val label: String? = null) : CoreStmt

data class CoreContinueStmt(override val span: Span, val label: String? = null) : CoreStmt

data class CoreExprStmt(val expr: CoreExpr, override val span: Span) : CoreStmt

/** 引入新的词法作用域；用于 for 循环变量等需要限制作用域的场景。 */
data class CoreScopeStmt(val block: CoreBlock, override val span: Span) : CoreStmt

sealed interface CoreLValue : CoreNode

data class CoreNameLValue(
    val name: String,
    val symbol: Symbol?,
    override val span: Span,
    /** SlotResolve 解析到的写入目标绑定身份(与 CoreNameExpr.slotId 同源)。 */
    var slotId: Int? = null,
) : CoreLValue

data class CoreFieldLValue(
    val receiver: CoreLValue,
    val field: String,
    override val span: Span,
) : CoreLValue

data class CoreIndexLValue(
    val receiver: CoreLValue,
    val index: CoreExpr,
    override val span: Span,
    /** 边界已在 Core 层证明(0 <= index < len),lowering 跳过检查直接定址。
     *  信任标记:由 LowerFor(for-in 结构性下标)与 BoundsProve(归纳变量/ValueFlow 区间)
     *  置位;打错即编译器 bug,未打标位保持 rt 检查(语义不变)。 */
    var boundsProven: Boolean = false,
    /** Check/ValueFlow 证明的下标非空半开区间 [lo, hi)（BoundsProve / F3-D 消费）。 */
    val indexRange: Pair<BigInteger, BigInteger>? = null,
) : CoreLValue

data class CoreDerefLValue(val expr: CoreExpr, override val span: Span) : CoreLValue

sealed class CoreExpr : CoreNode {
    abstract val type: SemaType
}

/** 契约身份分派调用(泛型体内符号化的能力调用；定位位由身份的 Self 位置决定,
 * 单态化时按定位实参的具体类型解析为具体实现调用)。 */
data class CoreDispatchCall(
    val identity: ContractIdentity,
    val args: List<CoreExpr>,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreIntLit(
    val value: BigInteger,
    val tag: String?,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreFloatLit(
    val value: FloatLiteral,
    val tag: String?,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreStringLit(
    val value: String,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreCharLit(
    val value: Int,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreBoolLit(
    val value: Boolean,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreTriboolLit(
    val value: Tribool,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

/** 未初始化的临时槽位，用于 if/block 下降时先声明再在分支中赋值。 */
data class CoreZeroExpr(
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

/** 多分支/模式匹配的 tag：Result 取 ok 标志，boxed enum 取运行时字段，flat enum 直接用值。 */
data class CoreTagExpr(
    val value: CoreExpr,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

/** 模式匹配的载荷：Result 取 ok/err 字段，boxed variant 取运行时字段。owned=false 绑定使用。 */
data class CorePayloadExpr(
    val value: CoreExpr,
    /** Result: true=ok, false=err；variant: null。 */
    val ok: Boolean?,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

/** `&f` 函数取地址(fn 是 ffi 函数的 lumos 名;符号在 LowToLlvm 经
 *  llvmFns 解析,externName 覆盖已在声明处生效)。链接期常量:编译期
 *  不可求值,常量表达式位原样保留,运行期位即函数符号指针。 */
data class CoreFnAddrExpr(
    val fnName: String,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreNameExpr(
    val name: String,
    val symbol: Symbol?,
    override val type: SemaType,
    /** CoreLastUse 判定该使用点可以移走对象；只对 Obj 表示有意义。 */
    var move: Boolean = false,
    override val span: Span,
    /** SlotResolve 解析到的绑定身份(null = 非值名字:函数/内建/常量/变体)。 */
    var slotId: Int? = null,
) : CoreExpr() {
    /**
     * 单逃逸装箱标记(F1b,Stackify pass 设置):本使用点是栈化绑定的唯一
     * 逃逸位(值拷贝语义——传参/存储),lowerName 按此把栈槽装箱成 rt 对象
     * (字段拷贝;Val 不可变保证两份不分叉)。Addr/Ptr 改写位(pin)不装箱
     * ——地址语义直接给槽内元素地址。
     */
    var escapeBox: Boolean = false
}

data class CoreBinaryExpr(
    val op: BinOp,
    val left: CoreExpr,
    val right: CoreExpr,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreUnaryMinus(
    val inner: CoreExpr,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreCastExpr(
    val inner: CoreExpr,
    /** 转换的语义分类(Desugar 时由 classifyConversion 判定,CoreCheck 校验一致)。 */
    val kind: ConversionKind,
    /** 可失败维度(将来语法层 as?/to? 等的映射位；数值域现恒 false)。 */
    val fallible: Boolean = false,
    override val type: SemaType,
    override val span: Span,
    /** 动态界视图的界值(仅 Addr → &[T, N] 构造位):构造一刻按值冻结进胖视图。 */
    val dynBound: CoreExpr? = null,
) : CoreExpr()

data class CoreFieldExpr(
    val receiver: CoreExpr,
    val field: String,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreIndexExpr(
    val receiver: CoreExpr,
    val index: CoreExpr,
    override val type: SemaType,
    override val span: Span,
    /** 边界已在 Core 层证明(0 <= index < len),lowering 跳过检查直接定址。
     *  信任标记:由 LowerFor(for-in 结构性下标)与 BoundsProve(归纳变量/ValueFlow 区间)
     *  置位;打错即编译器 bug,未打标位保持 rt 检查(语义不变)。 */
    var boundsProven: Boolean = false,
    /** Check/ValueFlow 证明的下标非空半开区间 [lo, hi)（BoundsProve / F3-D 消费）。 */
    val indexRange: Pair<BigInteger, BigInteger>? = null,
) : CoreExpr()

/** 指针解引用 `ptr[]`：读取指针指向的值。 */
data class CoreDerefExpr(
    val receiver: CoreExpr,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

/** 身份盒构造 mut(v)。 */
data class CoreMutNewExpr(
    val value: CoreExpr,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreCallExpr(
    val callee: CoreExpr,
    val args: List<CoreExpr>,
    override val type: SemaType,
    override val span: Span,
    /** 泛型调用点的类型实参(Check 回填,Desugar 转录；单态化消费)。 */
    val instantiation: List<SemaType>? = null,
) : CoreExpr() {
    /**
     * flat 版本绑定(F3,Versionize pass 设置):本调用点调被调函数的
     * f$flat 版本(struct 实参拆字段传递,零装箱)。Versionize 只对
     * "实参是栈化名"的调用点设置;lowerCall 分派优先于 escapeBox 装箱。
     */
    var flatCallee: Boolean = false

    /**
     * 常量版本绑定(F3-A,Versionize pass 设置):本调用点调被调函数的
     * f$const<k> 版本(版本序号;constFuns[name] 的下标)——实参位 const
     * 参数被跳过(不传,版本签名已删该位;常量固化进版本 prologue)。
     * -1 = 非常量分派。Versionize 只对"该位实参是标量字面量且值匹配某
     * 版本"的调用点设置;与 flatCallee 互斥(决策时被调已在 flat 计划
     * 则不做常量版本)。
     */
    var constCallee: Int = -1

    /**
     * 边界可信版本绑定(F3-D,Versionize pass 设置):本调用点调被调函数的
     * f$trusted 版本(版本序号;trustedFuns[name] 的下标)——实参是
     * array(k) 构造,被调该参数位的下标全部可证 < k,免运行期检查。
     * -1 = 非可信分派。与 flatCallee/constCallee 互斥(决策时一函数
     * 一套版本机制)。
     */
    var trustedCallee: Int = -1
}

data class CoreNewExpr(
    val typeName: String,
    val fields: List<Pair<String, CoreExpr>>,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

/** Map 字面量 #{k: v, ...};type 是 SemaType.Map,键值型在 Check 已定。 */
data class CoreMapLit(
    val entries: List<Pair<CoreExpr, CoreExpr>>,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

/** 数组字面量;type 是 SemaType.Array,元素类型在 Check 已定。 */
data class CoreArrayLit(
    val elements: List<CoreExpr>,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreMatchExpr(
    val scrutinee: CoreExpr,
    val arms: List<CoreMatchArm>,
    override val type: SemaType,
    override val span: Span,
    /** 链闭合(Check 的穷尽性判定,见 MatchDomain):末臂无守卫且已覆盖全部可能性,
     *  LowerMatch 据此让末臂条件恒真。 */
    val exhaustive: Boolean = false,
) : CoreExpr()

data class CoreMatchArm(
    val pattern: Pattern,
    val result: CoreExpr,
    override val span: Span,
    /** 守卫:模式命中且为真才进臂;失败回退到后续臂(LowerMatch 嵌套展开)。 */
    val guard: CoreExpr? = null,
) : CoreNode

data class CoreCatchExpr(
    val left: CoreExpr,
    val right: CoreExpr,
    override val type: SemaType,
    override val span: Span,
    /** 错误载荷绑定名(隐式 e);null = 裸 fail 重抛(右支不消费错误值)。 */
    val errBind: String? = null,
) : CoreExpr() {
    /** SlotResolve 分配的错误绑定位(errBind 非空时)。 */
    var errBindSlotId: Int? = null
}

data class CoreIfExpr(
    val cond: CoreExpr,
    val thenBlock: CoreBlock,
    val elseBlock: CoreBlock?,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreBlockExpr(
    val block: CoreBlock,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

data class CoreFailExpr(
    val value: CoreExpr?,
    val target: CoreFrame,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

/** 编译器内部的无条件 trap；由 checked 转换生成，不对应用户函数调用。 */
data class CoreTrapExpr(
    val message: String,
    override val span: Span,
) : CoreExpr() {
    override val type: SemaType get() = SemaType.Never
}

data class CoreLambdaExpr(
    val params: List<Pair<String, SemaType>>,
    val body: CoreBlock,
    val tailExpr: CoreExpr?,
    override val type: SemaType,
    override val span: Span,
    /** 稳定帧标识；用于 CoreExitStmt 的 CoreFrame.Lambda 目标。 */
    val frameId: Int,
    val inferredRetType: SemaType,
    val inferredColor: Color,
    val inferredFunType: SemaType.Fun?,
    val captures: List<CoreCapture>,
    /** 非局部 return / fail 的目标具名函数帧；null 表示没有非局部出口。 */
    val exitTarget: CoreFrame.Function?,
    val hasNonLocalExit: Boolean,
    val inlinePolicy: InlinePolicy = InlinePolicy.Normal,
    /** lambda 标签（`name@{ ... }`）；`leave@name` 的目标解析依据。 */
    val label: String? = null,
    /** 跨 lambda 的 break/continue:子树里需要经本 lambda 的 env 转发的目标循环帧 id
     *  (有序,插入序即 env 槽位序;含本 lambda 自身的跳转与非局部 return/fail 的
     *  [hasNonLocalExit] 分属两组 env 槽)。非空则目标循环须存活——lambda 不得逃逸。 */
    val forwardLoops: List<Int> = emptyList(),
) : CoreExpr() {
    /**
     * SlotResolve 分配的形参绑定身份,与 [params] 按下标一一对应(形参是
     * Pair 类型没处放 id;并行表由解析 pass 填、CoreToLow/分析侧消费)。
     */
    var lambdaParamSlotIds: List<Int>? = null
}

data class CoreResultExpr(
    val qualifier: String,
    val variant: String,
    val args: List<CoreExpr>,
    override val type: SemaType,
    override val span: Span,
) : CoreExpr()

/**
 * ANF 原子表达式谓词(唯一真源,Anf / LowerIf / CoreVerifier 共用):
 * 字面量 / 名字 / lambda 恒为原子;tag/payload 读取在 LowerMatch 之后才可能
 * 出现——时序早于 LowerMatch 的 pass(如 LowerIf)传 [includeTagPayload] = false
 * 做防御性分派;验证器与 Anf 用全量口径。
 */
fun CoreExpr.isAtomicAnf(includeTagPayload: Boolean = true): Boolean = when (this) {
    is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit, is CoreTriboolLit,
    is CoreZeroExpr, is CoreNameExpr, is CoreLambdaExpr -> true

    is CoreTagExpr, is CorePayloadExpr -> includeTagPayload
    else -> false
}

/** 编译器生成的绑定名含 '$'(源码标识符不允许),用户可见性判定共用此谓词。 */
fun isCompilerGeneratedName(name: String): Boolean = '$' in name
