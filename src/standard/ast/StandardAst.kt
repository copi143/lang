package lumos.standard.ast

/** 纯前端语法节点：仅 parse 构造、Check / Desugar 消费（之后由 Core 接管）。 */

import java.math.BigInteger

import lumos.ast.*
import lumos.shared.num.FloatLiteral
import lumos.shared.diag.Span

sealed interface StandardNode : Node

data class Program(
    val decls: List<Decl>,
    override val span: Span = Span.none,
    /** 文件头 `@file [ … ]` 里描述文件自身的注解(批量类在建树时已并入各声明,不在此列)。
     *  单文件解析结果上是本文件的;装载后的整程序经 [fileModules] 的 FileModule.annotations 按文件取。 */
    val fileAnnotations: List<lumos.ast.Modifier> = emptyList(),
    /** 声明 -> 来源文件(Load 装载时回填；身份语义,LSP 跳转与诊断归属用)。 */
    val declFiles: MutableMap<Decl, String> = java.util.IdentityHashMap(),
    /** 类型名 -> 符号(Check 登记后填充;LSP 类型名悬停/跳转用)。 */
    val typeSymbols: MutableMap<String, Symbol> = mutableMapOf(),
    /** 文件根装载产物(文件键 → 模块信息;Check 的文件语境解析用)。多文件为非空。 */
    val fileModules: Map<String, lumos.standard.parse.FileModule>? = null,
    /** 全局根(清单键 → 别名 → 模块键;`::` 前缀路径解析用;期 3a-2)。 */
    val globalRoots: Map<String, Map<String, String>> = emptyMap(),
    /** 文件的清单归属(文件键 → 清单键;库文件体内的 :: 按其清单解析)。 */
    val fileManifest: Map<String, String> = emptyMap(),
    /** per-manifest 预导入配置(清单键 → 配置;期 4)。Any = lumos.entry.Manifest.Prelude。 */
    val manifestPreludes: Map<String, Any?> = emptyMap(),
    /** per-manifest 错误规则(清单键 → 规则表;期 4)。Any = List<lumos.entry.Manifest.PreludeError>。 */
    val manifestPreludeErrors: Map<String, Any?> = emptyMap(),
) : StandardNode

data class UseDecl(
    val path: String,
    override val span: Span,
    /** 左别名;null = 省略(文件 stem,- 格式化为 _)。 */
    val alias: String? = null,
    /** `pub use`([Visibility.Public]):导入并转发,目标的可见面按原级别并入本文件;
     *  普通 `use`(默认)只导入给本文件。没有"只转发给同包"的第三态——转发不提升可见性,
     *  包内可见的名字经 `pub use` 仍是包内可见。 */
    val visibility: Visibility = Visibility.Private,
    /** `use` 前/后的注解列表(文法中两组 `annotations?` 合并)。Check 按名点名裁决。 */
    val annotations: List<Modifier> = emptyList(),
) : Decl {
    override val name: String get() = alias ?: path
}

data class UnsupportedDecl(
    override val name: String,
    val reason: String,
    override val span: Span,
) : Decl

/** 统一绑定块:lambda 与 block 的语法合并——花括号的唯一语法形态,语义由
 *  绑定结构决定(Check):params 在块位(if/while/for/函数体/or/match 臂)必须
 *  为空,非空统一点名"块不接受参数";hasArrow && params 为空是冗余箭头 lint。 */
data class Block(
    val stmts: List<Stmt>,
    override val span: Span,
    /** 参数哨兵(lambda 参数;块位必须为空,Check 拒绝)。 */
    val params: List<Pair<String, TypeAst?>> = emptyList(),
    /** 显式 -> 哨兵存在(冗余箭头 lint:params 为空且 hasArrow 时点名)。 */
    val hasArrow: Boolean = false,
) : StandardNode

sealed interface Stmt : StandardNode

data class BindStmt(
    val kind: BindKind,
    val name: String,
    val type: TypeAst?,
    val value: StandardExpr,
    override val span: Span,
    /** 元组解构形(val (a, _, (b, c)) = e):各位置模式(名字/通配/嵌套元组);null = 普通绑定。 */
    val names: List<Pattern>? = null,
    /** Check 回填:解构目标的合成元组 struct 名。 */
    var tupleOf: String? = null,
) : Stmt {
    /** Check 回填:普通绑定(非解构)的符号——非局部退出的本地逃逸扫描按身份找使用点。 */
    var symbol: LocalSymbol? = null
    /** Check 回填:作用域内从未被写入的 var 绑定,Desugar 降级为 BindKind.Val 供 Core 优化（Stackify/BoundsProve/NoHeap）。 */
    var effectivelyVal: Boolean = false
    /** Check 回填:ValueFlow 证明的初值非空整数半开区间 [lo, hi)，供 BoundsProve 消费。 */
    var valueRange: Pair<BigInteger, BigInteger>? = null
}

/** 赋值;[op] 非空为复合赋值(Check 就地展开为读-改-写后置空)。 */
data class AssignStmt(
    val target: LValue,
    var value: StandardExpr,
    override val span: Span,
    var op: BinOp? = null,
    /** 源码中二元运算符与 = 被空白或注释拆开;由 Check 点名拒绝。 */
    val splitCompoundOp: Boolean = false,
) : Stmt {
    /** Check 回填:ValueFlow 证明的右值非空整数半开区间 [lo, hi)，供 BoundsProve 消费。 */
    var valueRange: Pair<BigInteger, BigInteger>? = null

    /**
     * Check 回填:值元素续写(路线 A,读改写下降)——box[].x = e / box[].arr[0] = e
     * 的根解引用非身份元素时置位,Desugar 据此降为 val t = box[]; t.x = e; box[] = t。
     * 裸整槽写(box[] = e)、身份元素字段直改、盒内数组按位写(box[][0])不置位。
     */
    var readModifyWrite: Boolean = false
}

/** 控制流统一形态(braceBlock 统一模型的收尾):if/while/for 单一节点,
 *  语句位经 ExprStmt 包装(循环产出 Void,值位门控在 expr() 主分派收口;
 *  语句位由 ExprStmt 特判绕开——循环不产值不点名)。标签绑定 break@name/
 *  continue@name。 */

data class WhileExpr(
    val cond: StandardExpr,
    val body: Block,
    val label: String? = null,
    /** 循环不变量条件(专用语法:`while cond invariant(cond) { body }`)。
     *  Desugar 下降为循环体顶部的 assert,CheckedArithmetic 把其事实 narrow 进循环体环境。 */
    val invariant: StandardExpr? = null,
    override val span: Span,
) : StandardExpr() {
    /** Check 回填:循环帧 id——跨 lambda 的 break/continue 据此定位目标(局部的仍按标签/结构定位)。 */
    var loopId: Int = -1
}

data class ForExpr(
    val name: String,
    val start: StandardExpr,
    val end: StandardExpr?,
    val body: Block,
    val label: String? = null,
    override val span: Span,
) : StandardExpr() {
    /** Check 回填:同 [WhileExpr.loopId]。 */
    var loopId: Int = -1
    /** Check 回填:范围 for 起止表达式在 ValueFlow 中证明的半开区间 [lo, hi)。 */
    var startRange: Pair<BigInteger, BigInteger>? = null
    var endRange: Pair<BigInteger, BigInteger>? = null
}

/** 跳转表达式(return/leave/break/continue):产出 VoidNever(永不产出值)。
 *  合法位置 = 块尾表达式与独立语句(ExprStmt 包装,经 blockValue/CheckStmt
 *  特判豁免点名);表达式中间直接消费点名。 */

data class ReturnExpr(
    val value: StandardExpr?,
    override val span: Span,
    /** `return@name`：指定的具名函数（名字即标签）；null 表示最近的具名函数。 */
    val label: String? = null,
) : StandardExpr()

data class LeaveExpr(
    val value: StandardExpr?,
    override val span: Span,
    /** `leave@name`：要退出的外层 lambda 标签；null 表示当前 lambda。 */
    val label: String? = null,
) : StandardExpr()

data class BreakExpr(val label: String?, override val span: Span) : StandardExpr() {
    /** Check 回填:目标循环帧 id;跨 lambda 边界时下降为带 CoreFrame.Loop 目标的退出语句
     *  (局部的仍是结构化跳转 CoreBreakStmt)。 */
    var targetLoopId: Int = -1
    var crossesLambda: Boolean = false
}

data class ContinueExpr(val label: String?, override val span: Span) : StandardExpr() {
    /** Check 回填:同 [BreakExpr.targetLoopId] / [BreakExpr.crossesLambda]。 */
    var targetLoopId: Int = -1
    var crossesLambda: Boolean = false
}

/** `with pin x { ... }`：x 在块内冻结，禁止 mut 赋值/移动/释放/传给 mut 函数/返回。
 * `&x.field` 产生 `[U]`，仅在 pin 块内有效，不可逃逸。
 * 表达式值 = 块最后一条表达式语句的值（tailExpr），无则为 Unit。 */
data class PinExpr(
    val name: String,
    val body: Block,
    override val span: Span,
    /** 块末尾表达式语句的值(表达式位取该值;语句位经 ExprStmt 包装后值被丢弃)。 */
    val tailExpr: StandardExpr? = null,
) : StandardExpr()

/** `with RngEnv#{seed: 42} { ... }`：env 遮蔽——value 的 struct 类型决定遮蔽的
 *  env 槽,值在外层语境求值;槽是块级新局部,块内更新不外泄;遮蔽点即测试的种子注入点。
 * 表达式值 = 块最后一条表达式语句的值（tailExpr），无则为 Unit。 */
data class WithEnvExpr(
    val value: StandardExpr,
    val body: Block,
    override val span: Span,
    /** Check 回填的 env 类型名(遮蔽哪条注册表槽位)。 */
    var typeName: String? = null,
    /** Check 回填的遮蔽槽名(帧内唯一,Desugar 据此发绑定)。 */
    var slotName: String? = null,
    /** 块末尾表达式语句的值(表达式位取该值;语句位经 ExprStmt 包装后值被丢弃)。 */
    val tailExpr: StandardExpr? = null,
) : StandardExpr()

data class ExprStmt(val expr: StandardExpr, override val span: Span) : Stmt

/**
 * `assert cond` 断言语句：运行时验证（违反即 trap），证明层把条件事实收窄进
 * 后续代码——循环体顶部的断言即用户可标注的循环不变量。
 */
data class AssertStmt(val cond: StandardExpr, override val span: Span) : Stmt

data class UnsupportedStmt(val reason: String, override val span: Span) : Stmt

/**
 * 语句块里的函数声明(嵌套函数):文法已开放(语法树完整),语义尚未实现——Check 报未实现。
 * 实现时只需补 sema(局部作用域、捕获),文法与构建器不再动。
 */
data class DeclStmt(val decl: Decl, override val span: Span) : Stmt

sealed interface LValue : StandardNode

/** 并行赋值目标 (a, b) = e:RHS 求值一次后逐位写。 */
data class TupleLValue(val targets: List<LValue>, override val span: Span) : LValue

data class NameLValue(val name: String, override val span: Span) : LValue {
    var symbol: Symbol? = null
}

data class FieldLValue(val receiver: LValue, val field: String, override val span: Span) : LValue

data class IndexLValue(val receiver: LValue, val index: StandardExpr, override val span: Span) : LValue {
    /** Check 回填:ValueFlow 证明的下标非空半开区间 [lo, hi)（仅托管数组下标写入，供 BoundsProve 消费）。 */
    var indexRange: Pair<BigInteger, BigInteger>? = null
}

data class DerefLValue(val expr: StandardExpr, override val span: Span) : LValue

sealed class StandardExpr : StandardNode, Expr() {
    /**
     * 联合的隐式加宽(Check 回填):本节点的值是 [lumos.ast.VariantSymbol.payload] 类型的成员,
     * 使用处期望它所在的联合——节点类型定为该联合,Desugar 合成成员构造器调用
     * (与显式 `some(v)` 同形状;所有权/移动规则与显式构造一致)。null = 未加宽。
     */
    var widen: lumos.ast.VariantSymbol? = null

    /**
     * 子联合 → 超联合的隐式加宽(Check 回填,与 [widen] 互斥):from 联合的值使用在期望 to
     * 联合处——节点类型定为 to,Desugar 合成按成员重标记的 match。
     */
    var widenUnion: Pair<SemaType.Variant, SemaType.Variant>? = null

    /**
     * 错误侧加宽(Check 回填,与 [widen]/[widenUnion] 互斥):from = `T or E1` 的值使用在期望
     * to = `T or (E1 | E2)` 处——节点类型定为 to,Desugar 合成 ok 重包、err 侧包成联合成员的 match。
     */
    var widenOr: Pair<SemaType.Or, SemaType.Or>? = null
}

data class IntLit(
    val value: BigInteger,
    val tag: String? = null,
    override val span: Span,
) : StandardExpr()

data class FloatLit(val value: FloatLiteral, val tag: String? = null, override val span: Span) : StandardExpr()

data class StringLit(val value: String, override val span: Span) : StandardExpr()

data class CharLit(val value: Int, override val span: Span) : StandardExpr()

data class BoolLit(val value: Boolean, override val span: Span) : StandardExpr()

data class TriboolLit(val value: Tribool, override val span: Span) : StandardExpr()

data class NameExpr(val name: String, override val span: Span) : StandardExpr() {
    var symbol: Symbol? = null
}

data class BinaryExpr(val op: BinOp, val left: StandardExpr, val right: StandardExpr, override val span: Span) :
    StandardExpr()

data class UnaryMinus(val inner: StandardExpr, override val span: Span) : StandardExpr()

/** 逻辑非 / 按位非（`!x`）：操作数为 bool 时去糖为 `x == false`，为整数时按补码去糖为 `x ^ 全 1`。 */
data class NotExpr(val inner: StandardExpr, override val span: Span) : StandardExpr()

/** 转换运算的语法形态:as 只准值保持,to 是规范化,bitcast 是重解释(见 docs/conversions.md)。 */
enum class CastOp { As, AsQ, To, Bitcast }

data class CastExpr(
    val inner: StandardExpr,
    val target: TypeAst,
    val op: CastOp = CastOp.As,
    override val span: Span,
) : StandardExpr()

data class FieldExpr(
    var receiver: StandardExpr,
    var field: String,
    override val span: Span,
    /** 字段名自身的位置(调用点重写后 callee 的悬停/跳转位；缺省用整段)。 */
    val fieldSpan: Span? = null,
    /** Check 重写为名字引用(模块常量限定访问);Desugar 按名产出，不走字段。 */
    var asNameRef: Boolean = false,
) : StandardExpr()

data class IndexExpr(val receiver: StandardExpr, val index: StandardExpr, override val span: Span) : StandardExpr() {
    /** Check 回填:ValueFlow 证明的下标非空半开区间 [lo, hi)（仅托管数组下标读取，供 BoundsProve 消费）。 */
    var indexRange: Pair<BigInteger, BigInteger>? = null
}

/** 指针解引用 `ptr[]`：读取指针指向的值。仅 `&T` 允许，`*T` 必须先 bitcast 转为 `&T`。 */
data class DerefExpr(val receiver: StandardExpr, override val span: Span) : StandardExpr()

/** 身份盒构造 mut(v):新分配一个 mut[T] 单槽盒并装入 v。 */
data class MutNewExpr(val value: StandardExpr, override val span: Span) : StandardExpr()

/** Map 字面量 #{k: v, ...}(键值映射门面;空表 #{}):值语义 COW 哈希表;Check 定键值型。 */
data class MapLit(
    val entries: List<Pair<StandardExpr, StandardExpr>>,
    override val span: Span,
) : StandardExpr()

/** 元组构造字段:label 为 null 表示匿名位置,非 null 表示命名字段。 */
data class TupleFieldExpr(val label: String?, val expr: StandardExpr)

/** 元组构造 (e1, e2, ...) / (x: e1, y: e2, ...):Check 回填合成 struct 名([typeName])。 */
data class TupleExpr(
    var typeName: String?,
    val elements: List<TupleFieldExpr>,
    override val span: Span,
) : StandardExpr()

/** 位置表达式列表(向后兼容,匿名元组用)。 */
internal fun TupleExpr.args(): List<StandardExpr> = elements.map { it.expr }

/** 带标签的字段列表。 */
internal fun TupleExpr.fieldList(): List<TupleFieldExpr> = elements

/** 命名实参(`name = expr`):调用点与注解实参共用;Check 的调用绑定在
 *  核对后按形参序重写实参表,故下降层只见纯位置实参。注解通道的值在
 *  Check 折常量后就地替换(值位可写)。 */
data class NamedArgExpr(
    val name: String,
    var value: StandardExpr,
    override val span: Span,
) : StandardExpr()

data class CallExpr(
    /** 泛型调用在 Check 重写为裸名字(单态化通道解析);UFCS 合并实参也在此写回。 */
    var callee: StandardExpr,
    var args: List<StandardExpr>,
    override val span: Span,
    /** 泛型调用点由 Check 回填的类型实参(单态化消费；非泛型调用为 null)。 */
    var instantiation: List<SemaType>? = null,
    /** 契约身份分派(泛型体内的能力调用;Desugar → CoreDispatchCall)。 */
    var dispatch: lumos.ast.ContractIdentity? = null,
    /** Result.ok/.err 限定构造(Check 的类型成员限定式回填;Desugar → CoreResultExpr)。 */
    var resultCtor: String? = null,
    /** env 线程化实参(Check 推导 pass 后回填:(提供方槽名, 类型),按被调方
     *  envDeps 序;Desugar 追加进 CoreCallExpr 尾部)。 */
    var envArgs: List<Pair<String, SemaType>>? = null,
    /** 自动失败传播(fun 作用域,Check 标记):非消费位的 T or E 调用自动补 or fail,
     *  值=调用原本的 or 类型;Desugar 包 CoreCatchExpr(CoreCall 保持 or 类型)。
     *  null = 未触发(or 消费位/act/lambda/@noautofail/err 不匹配)。 */
    var autoFail: SemaType.Or? = null,
) : StandardExpr()

data class NewExpr(
    /** 泛型构造时为模板名;Check 解析后回填为实例化修饰名(Box[i32]#{…} → Box$i32)。 */
    var typeName: String,
    val fields: List<Pair<String, StandardExpr>>,
    override val span: Span,
    /** 构造位书写的类型实参(Box[i32]#{…} 的 [i32]);Check 消费后清空。 */
    var typeArgs: List<TypeAst> = emptyList(),
) : StandardExpr()

/** 数组字面量 `#[e, ...]`;elemType 是可选的显式元素类型标注(`i32#[1, 2]`)。 */
data class ArrayLit(
    val elemType: TypeAst?,
    val elements: List<StandardExpr>,
    override val span: Span,
) : StandardExpr()

data class GroupExpr(val inner: StandardExpr, override val span: Span) : StandardExpr()

/** 全局根路径表达式(::lib.f):类型/调用/常量位,按清单语境解析;常量位重写为名字引用。 */
data class GlobalPathExpr(
    val segments: List<String>,
    override val span: Span,
    /** Check 常量解析的重写产物;Desugar 按名产出。 */
    var replacement: StandardExpr? = null,
) : StandardExpr()

/**
 * 内建根路径表达式(%%text.len/%%logic.true):类型位/调用位/值位(常量直译)。
 * 值路径的解析目标是内建常量名录(%%logic.*):Check 填 [replacement](字面量
 * 直译体,同 [GlobalPathExpr] 机制);内建函数不作值(需运行时实体),Check 点名。
 */
data class BuiltinPathExpr(
    val segments: List<String>,
    override val span: Span,
    /** Check 填的直译体(值路径:内建常量 → 字面量;Desugar 展开)。 */
    var replacement: StandardExpr? = null,
) : StandardExpr()

data class WrapExpr(val inner: StandardExpr, override val span: Span) : StandardExpr()

data class ResultExpr(
    val qualifier: String, val variant: String, val args: List<StandardExpr>, override val span: Span,
) : StandardExpr()

data class MatchExpr(val scrutinee: StandardExpr, val arms: List<MatchArm>, override val span: Span) : StandardExpr() {
    /** Check 回填:链闭合——末臂无守卫,且到此已覆盖 scrutinee 的全部可能性,控制流落不到
     *  match 之后。判定见 MatchDomain;出口覆盖(matchAlwaysExits)与下降层的链闭合
     *  (LowerMatch)共用这一处结论。 */
    var exhaustive: Boolean = false
}

/** or 处理链的一环:环的表达式与 or 记号的位置。 */
class OrLink(val expr: StandardExpr, val span: Span)

/**
 * `head or link1 or link2 …`:一条处理链(列表,没有结合律——括号是显式分组的子链)。链首是
 * T or E 的调用/Result 值/子链;从左到右依次尝试,每一环在到此为止的链失败时求值(错误值在该环的
 * 作用域里,默认隐式绑定 e,带参块可显式命名/过滤)。兜底值与完全处理的块让链收束为 T,过滤块与
 * 返回 T or E' 的表达式(链站调用、存下的 Result、括号子链)把未处理的错误继续向右传。
 */
data class OrChain(
    val head: StandardExpr,
    val links: List<OrLink>,
    override val span: Span,
) : StandardExpr() {
    /** Check 回填:前多少环可达——链收束后其后的环是死尾巴(不可达),不下降。 */
    internal var liveLinks: Int = links.size

    /** Check 回填:未收束且最后一级的值是立即处理型(T or E 值必须就地处理,不能落变量)。 */
    internal var immediateValue: Boolean = false
}

data class IfExpr(
    val cond: StandardExpr,
    val thenBlock: Block,
    val elseBlock: Block?,
    override val span: Span,
) : StandardExpr()

/** 裸块表达式:统一模型要求花括号必须绑定到语法结构——bare=true(裸 `{ ... }`)
 *  由 Check 点名拒绝;bare=false 是 unit 字面量 `()` 的既有编码(合法)。 */
data class BlockExpr(val block: Block, override val span: Span, val bare: Boolean = false) : StandardExpr() {
    /**
     * or 的过滤处理块(Check 回填):`a or { *e: E1 -> … } or …` 只处理标注的错误类型,其余重抛给
     * 右边的下一环——块类型是 成功类型 or 剩余错误,Desugar 据此合成对当前错误值的 match。
     * null = 普通块 / 完全处理的处理器块。
     */
    internal var orFilter: lumos.sema.OrFilter? = null
}

data class FailExpr(
    val value: StandardExpr?,
    override val span: Span,
    /** `fail@name`：失败穿透到标记的外层 lambda 边界；null 表示向外冒泡到最近的具名函数。 */
    val label: String? = null,
) : StandardExpr()

data class LambdaExpr(
    val params: List<Pair<String, TypeAst?>>,
    val body: Block,
    val tailExpr: StandardExpr?,
    override val span: Span,
    var inferredRetType: SemaType = SemaType.Unit,
    var inferredColor: Color = Color.Fun,
    var inferredFunType: SemaType.Fun? = null,
    val captures: MutableList<Capture> = mutableListOf(),
    /** 词法外层具名函数；lambda 内的 return/fail 非局部跳转到它。 */
    var returnTarget: FunDecl? = null,
    /** lambda 内含 return 或 fail，需要非局部退出通道。 */
    var hasNonLocalExit: Boolean = false,
    /** lambda 子树内含跨 lambda 的 `leave@outer`：本 lambda 也不得逃逸。 */
    var hasLambdaExit: Boolean = false,
    /** lambda 标签（`name@{ ... }`）；`leave@name` 据此定位。 */
    val label: String? = null,
    /** lambda 前缀修饰，如 `@inline { -> ... }`。 */
    val annotations: List<Modifier> = emptyList(),
    /** 隐式参数绑定:空参数表 lambda 从期望函数类型取得的参数类型(Check 回填);
     *  非 null 时 `it` 可用——元数 1 即参数本身,元数 ≥2 为参数打包的元组。 */
    var implicitParamTypes: List<SemaType>? = null,
    /** `it` 在体内被引用过(Desugar 据此决定是否为元数 ≥2 合成元组绑定)。 */
    var itUsed: Boolean = false,
    /** lambda 子树内有跨 lambda 的 break/continue:需要经 env 转发的目标循环帧 id
     *  (有序,插入序即 env 槽位序)。非空的 lambda 自身不得逃逸(目标循环须存活)。 */
    val forwardLoops: MutableSet<Int> = linkedSetOf(),
    /** 显式 -> 哨兵存在(冗余箭头 lint:params 为空且 hasArrow 时点名)。 */
    val hasArrow: Boolean = false,
) : StandardExpr() {
    /** 内联块视图:把尾随 lambda 的 (body, tailExpr) 重组为普通 Block。
     *  统一模型——内联 lambda 与块在编译器内部是同一表示(同一 blockValue
     *  检查路径、同一 block→CoreBlock 下降路径);表层的 `->` 有无区分保留
     *  (lambda 与块的裁决在文法里完成:尾随 lambda 是后缀运算符,花括号绑定到哪
     *  由位置静态决定,带参写法以 `*` 起头)。 */
    fun asInlineBlock(): Block {
        val stmts = body.stmts + (tailExpr?.let { listOf(ExprStmt(it, it.span)) } ?: emptyList())
        // hasArrow 透传:run { -> } 的空参数哨兵经块位的冗余箭头 lint 统一点名。
        return Block(stmts, body.span, hasArrow = hasArrow)
    }
}

data class UnsupportedExpr(val reason: String, override val span: Span) : StandardExpr()

/**
 * DSL 词:名字紧贴反引号的原始正文,单行形态(一个反引号)或多行形态(三个以上反引号)。
 * 词法与文法已接入;它由展开层在建树时换成语法树(见下)。
 * [value] 是正文原文(不转义;多行形态各行以 \n 连接,不含末尾换行),由名字对应的处理器解释。
 * [bodyLine]/[bodyColumn] 是正文首字符在源码中的 1 基行、0 基码点列,供处理器换算诊断位置。
 *
 * 展开层(见 lumos.dsl.DslProcessor):有处理器的词在建树时就换成了处理器产出的表达式,树里
 * 不再出现本节点;留在树里的只有两种——没有处理器的([failed] 为 false,Check 点名)与处理器
 * 点名后放弃的([failed] 为 true,诊断已由处理器报出,Check 不重复报,只把类型凝固为 Error)。
 */
data class DslWordExpr(
    val name: String,
    val value: String,
    val bodyLine: Int,
    val bodyColumn: Int,
    override val span: Span,
    /** 处理器已就这个词报过诊断(或放弃展开):Check 不再重复点名。 */
    var failed: Boolean = false,
) : StandardExpr()

/** `&f` 函数取地址:操作数限 ffi 函数名(Check 点名);类型 `*fn 签名`,
 *  链接期常量——def 域不可求值,顶层 val 右侧触发链接期分级(见 CheckDecl)。 */
data class FnAddrExpr(val operand: StandardExpr, override val span: Span) : StandardExpr()

data class MatchArm(
    /** 分支模式。Check 归一回填:带类型的绑定(`n: T`)在分支入口改写为成员构造器模式。 */
    var pattern: Pattern,
    val result: StandardExpr,
    override val span: Span,
    /** 守卫:模式命中且守卫为真才进臂(绑定先于守卫可见)。 */
    val guard: StandardExpr? = null,
) : StandardNode {
    /** Check 回填:模式与轮到它时 scrutinee 剩余的可能性无交集(不可达臂)——不参与出口覆盖。 */
    var unreachable: Boolean = false
}

data class Capture(
    val name: String,
    /** 捕获类型：整型伪值物化时回写(见 Check.materializeSymbol)。 */
    var type: SemaType,
    val isMutable: Boolean,
    val symbol: Symbol? = null,
    override val span: Span = Span.none,
) : StandardNode
