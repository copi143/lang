package lumos.ast

/**
 * 声明(SharedDecl 族):跨层持有的声明形态;Check 解析结果经注入字段带给后端。
 */

import lumos.standard.ast.Block
import lumos.standard.ast.BoolLit
import lumos.standard.ast.BuiltinPathExpr
import lumos.standard.ast.StandardExpr
import lumos.standard.ast.StringLit
import lumos.shared.diag.Span

sealed interface SharedDecl : SharedNode, Decl

/**
 * 顶层声明的可见性(docs/name-system.md §8):
 * - [Private](`prv`):只有本文件可见;
 * - [Package](什么都不写,即默认):本包之内可见——包 = 清单所在的目录,没有任何清单
 *   覆盖的文件同属一个匿名包;
 * - [Public](`pub`):所有人可见,包括依赖方。
 * 名字经 use / 目录互见 / 转发到达别的文件时,不会变得比原来更开放。
 */
enum class Visibility { Private, Package, Public }

/**
 * 常量声明的公共面:顶层 val([DefConstDecl])与静态成员常量([StaticValDecl])。
 * 两者的初值检查、类型推导、注解字面化、链接期分级与导出登记走同一条管线
 * (检查语境的 currentConstDecl、前向引用判定、`@section`/`ffi val` 都按此接口),
 * 差别只在名字形态与归属——静态成员的符号名是 `<owner>.<成员>`。
 */
sealed interface ConstDecl : SharedDecl {
    /** null 表示省略了类型,由初值推导。 */
    val type: TypeAst?
    val value: Expr
    /** Check 回填的初值类型;Desugar 合成零参 def 函数时使用。 */
    var semaType: SemaType?
    val visibility: Visibility
    /** 声明前缀修饰;`@section(".seg")` 仅改段(须 ffi val);`@symbol` 改外部名(须 ffi val)。 */
    val modifiers: List<Modifier>
    /** `ffi val`:导出常量——实体化为外部符号并强制保留(llvm.used);
     *  引用点仍按编译期常量内联。false = 纯编译期常量,不进产物数据面。 */
    val isFfi: Boolean
    /** 链接期常量(初值含 `&f` 或引用其他链接期常量;Check 回填):
     *  编译期不可求值,实体化为全局,引用点 load。 */
    var linked: Boolean

    /** `@section` 的段名;Check 折常量并核对参数形态后此处恒可读
     *  (实参在 Check 就地字面化,见 [Modifier.values])。 */
    val section: String? get() = modifiers.firstOrNull { it.name == "section" }?.constString

    /** `@section(..., sealed = true)`:该注解站点封闭段,拒绝其他站点再贡献内容。 */
    val sectionSealed: Boolean
        get() = modifiers.firstOrNull { it.name == "section" }
            ?.named?.any { it.name == "sealed" && (it.value as? BoolLit)?.value == true } == true

    /** `@symbol("c_name")` 的外部符号名(仅 ffi val 合法,Check 点名);null = 用声明名。 */
    val externName: String? get() = modifiers.firstOrNull { it.name == "symbol" }?.constString
}

/** 常量的符号名:顶层 val 即声明名,静态成员是 `<owner>.<成员>`(owner 为内部名)——
 *  ConstSymbol.name、`def.const.<符号名>` 合成体、导出常量与链接期全局按它对账。 */
val ConstDecl.constName: String
    get() = when (this) {
        is DefConstDecl -> name
        is StaticValDecl -> "$owner.$name"
    }

data class DefConstDecl(
    override val name: String,
    /** null 表示顶层 val 省略了类型,由初值推导。 */
    override val type: TypeAst?,
    override val value: Expr,
    override val span: Span,
    /** Check 回填的初值类型;Desugar 合成零参 def 函数时使用。 */
    override var semaType: SemaType? = null,
    override val visibility: Visibility = Visibility.Package,
    /** 声明前缀修饰;`@section(".seg")` 仅改段(须 ffi val);`@symbol` 改外部名(须 ffi val)。 */
    override val modifiers: List<Modifier> = emptyList(),
    /** `ffi val`:导出常量——实体化为外部符号并强制保留(llvm.used);
     *  引用点仍按编译期常量内联。false = 纯编译期常量,不进产物数据面。 */
    override val isFfi: Boolean = false,
    /** 链接期常量(初值含 `&f` 或引用其他链接期常量;Check 回填):
     *  编译期不可求值,实体化为全局,引用点 load。 */
    override var linked: Boolean = false,
) : SharedDecl, ConstDecl

/** 声明修饰(注解)。名字用普通标识符承载,取值在 Check 校验。
 *  实参与调用实参同文法:值参(表达式,按序)在前、命名参在后;Check 折
 *  常量并按注解的种类核对(见 docs/system-programming.md §2.1)。
 *  `@env(t: T, ...)` 的绑定是形参声明不是值,单列。 */
data class Modifier(
    val name: String,
    /** `@env` 的绑定参数([val|var] name: Type);其余注解恒空。 */
    val args: List<EnvBind> = emptyList(),
    /** 值实参(表达式,按序);`@env` 恒空。Check 折常量后**就地字面化**
     *  (整表替换),此后各消费点按字面量直读。 */
    var values: List<Expr> = emptyList(),
    /** 命名实参(name = 表达式);无名参注解恒空。 */
    val named: List<lumos.standard.ast.NamedArgExpr> = emptyList(),
    /** 来源:null = 声明级注解;非 null = 能力域块头注解,取块的 span——
     *  同一块内声明共享同一 origin(块身份),sealed 以块为一次贡献。 */
    val origin: Span? = null,
    override val span: Span,
    /** 源码显式写了括号实参表(即使为空: `@env()`);裸 `@env` 为 false。 */
    val hasArgList: Boolean = false,
    /** 同一注解组内直接紧跟在前一个 `@env` 之后(供连续 `@env` lint)。 */
    val adjacentEnv: Boolean = false,
) : Node {
    /** 首个值实参折常量后的字符串(Check 就地字面化后恒可读;否则 null)。 */
    val constString: String? get() = (values.firstOrNull() as? StringLit)?.value

    /** 首个值实参折常量后的布尔。 */
    val constBool: Boolean? get() = (values.firstOrNull() as? BoolLit)?.value

    /** 首个值实参的 `%%` 路径段(@runtime(%%path) 形态)。 */
    val constPath: List<String>? get() = (values.firstOrNull() as? BuiltinPathExpr)?.segments
}

/** 能力域注解名(`runtime` 是运行时协议族,独立通道,不在此列)。 */
val CAPABILITY_DOMAINS: Set<String> = setOf("normal", "rawmem", "syscall")

/**
 * 批量作用域注解:可经块头(`@rawmem { ... }`)或文件头(`@file [ @rawmem, ]`)作用于其中全部声明的
 * 注解名。建树层按它决定文件头的哪些注解并入声明;Check 按它裁决块头的注解是否支持块形式。
 */
val BATCH_ANNOTATIONS: Set<String> = CAPABILITY_DOMAINS + setOf("mem", "when")

/**
 * 块头可用的注解:批量作用域注解之外还有 `@env`(功能域块,合并入块内 fun 的绑定)。
 * 文件头仍只接受 [BATCH_ANNOTATIONS]——`@env` 不支持文件形式。
 */
val BLOCK_ANNOTATIONS: Set<String> = BATCH_ANNOTATIONS + setOf("env")

/** 命名实参(`name = expr`):调用点与注解实参共用;节点在 standard.ast
 *  (StandardExpr 是 sealed),见 [lumos.standard.ast.NamedArgExpr]。
 *  引用处写全限定名——本包与 standard.ast 常被同文件通配导入,别名会歧义。 */

/** `@env([val|var] t: T)` 的绑定:t 是隐式参数名,T 必须是值类型且不含身份。
 *  kind 记录显式 val/var 前缀(省略默认 var);当前只记录不强制只读。 */
data class EnvBind(
    val name: String,
    val type: TypeAst,
    override val span: Span,
    val kind: BindKind = BindKind.Var,
) : Node

/**
 * env 依赖条目：类型→值注册表的一行。typeName 是类型键(struct 用类型名,
 * 其余值类型用规范显示名);bindName 为 null 表示推导所得
 * （源码不可指名，隐式参数名取 `$env$类型键`）；sema 由 Check 解析回填。
 */
data class EnvDep(
    val typeName: String,
    val bindName: String?,
    var sema: SemaType? = null,
    val kind: BindKind = BindKind.Var,
) {
    /** 隐式参数/槽名:声明位用绑定名,推断位用修饰名。 */
    val slotName: String get() = bindName ?: "\$env\$$typeName"
}

/** ffi 声明在 JVM 后端上的绑定形态:静态方法、实例方法(第一个参数是接收者)、构造器。 */
enum class JvmBindingKind { Static, Method, New }

/**
 * 无体 ffi 声明上的 `@jvmStatic` / `@jvmMethod` / `@jvmNew`:JVM 后端据此把这个 lumos 函数生成为对 Java
 * 方法的转发;原生后端不读它,照旧绑 C 符号(两个绑定可以写在同一个声明上)。Check 核对实参的形态,
 * 并把描述符与 lumos 签名逐项对上。
 *
 * @param owner 所属类的 JVM 内名(段之间是 `/`):@jvmStatic 与 @jvmNew 取自注解;@jvmMethod 取自接收者
 *             的类型(string 是 java/lang/String,不透明类型是它的外部名)
 * @param name Java 方法名;构造器绑定为 `<init>`
 * @param descriptor Java 方法的描述符:实例方法的不含接收者,构造器的以 `V` 结尾(JVM 的写法)
 * @param viaInterface @jvmMethod 的所属类是 Java 接口(发 invokeinterface)
 * @param paramDescs 描述符里的参数类型,与 lumos 的值形参逐个对齐(实例方法不含接收者):转发体据此
 *                   决定边界上的换算(描述符是 `C` 的 char 参数要查范围,是 `I` 的按码点原样传)
 */
data class JvmBinding(
    val kind: JvmBindingKind,
    val owner: String,
    val name: String,
    val descriptor: String,
    val viaInterface: Boolean = false,
    val paramDescs: List<String> = emptyList(),
)

/** Java 类的二进制名(`java.util.Map$Entry`,点分段)→ JVM 内名(`java/util/Map$Entry`,斜杠分段)。 */
fun String.jvmInternalName(): String = replace('.', '/')

data class FunDecl(
    val color: Color,
    override val name: String,
    val params: List<Param>,
    /** vararg 尾位(仅 ffi):null = 无;Some(type) = `...: T` 同型;Bare 裸 `...`。 */
    val variadic: VariadicSpec = VariadicSpec.None,
    /** @runtime:运行时协议函数(编译器特殊处理:符号直译供 callRt 直呼;不导出)。
     *  无体 = 协议声明;带体 = 协议实现;类型域为完整 lumos 域(内部 ABI 是 Obj*)。 */
    val isRuntime: Boolean = false,
    /**
     * `@runtime(%%path)`:内建路径绑定的普通函数——签名+实现+路径绑定的
     * 单一事实源(runtime/prelude 直连内建)。本体是完全普通的 Lumos 函数
     * (普通调用/可作值/可被用户同名 shadow);注解只承载符号面:
     * %%path 注册进内建树,预导入别名按路径末段派生。
     */
    val runtimePath: List<String>? = null,
    /** `@mem(local)`:L2 内存契约——参数可借堆上对象,函数内新产生的一切
     *  在栈上(分配可达性由 NoHeap pass 编译期验证;违反形态点名)。 */
    val memLocal: Boolean = false,
    /** `@mem(stack)`:L1 内存契约——纯栈值函数。参数按值(聚合强制 flat
     *  ABI,堆引用类型参数点名拒绝),返回限标量,函数体内零堆访问零分配
     *  ——flat 版是唯一产物(不产 Obj 版,函数值语境点名拒绝)。 */
    val memStack: Boolean = false,
    /** `@mem(region)`:L3 内存契约——函数域替代栈。进入时 bump region、
     *  退出整体释放(释放位置词法确定);体内分配(rt_alloc 族)自动进
     *  region;构造不得逃逸出函数(逃逸即悬垂——NoHeap 编译期验证)。 */
    val memRegion: Boolean = false,
    val returnType: TypeAst?,
    val body: Block,
    /** 源码显式携带函数体(函数族统一文法下体可选;区分"真无体"与显式空块,
     *  体必需性由 Check 裁决:仅 ffi 外部声明与 @runtime 协议函数可无体)。 */
    val hasBody: Boolean = true,
    override val span: Span,
    /** 声明前的前缀修饰,如 `@inline`。 */
    val annotations: List<Modifier> = emptyList(),
    /** 泛型类型参数名(fun/act;def 不泛型)。非空即泛型函数,走单态化通道。 */
    val genericParams: List<String> = emptyList(),
    /** 类型参数约束(参数名 → 契约名组合;需求集 = 各契约集合并集)。 */
    val genericParamConstraints: Map<String, List<String>> = emptyMap(),
    /** 约束位的类型 AST(带 span;LSP 悬停/跳转收集用,与上字段同步填充)。 */
    val genericConstraintTypes: Map<String, List<NamedType>> = emptyMap(),
    val visibility: Visibility = Visibility.Package,
    /** ffi 声明:外部 C 函数,名字直译 LLVM,不加 `fn_` 前缀。体可为空(外部声明)。 */
    val isFfi: Boolean = false,
    /** Check 解析的签名(去糖时注入 Core;mark 参数已滤)。 */
    var semaReturnType: SemaType? = null,
    var semaParams: List<SemaType>? = null,
    /** 契约实现的归属类型(Check 按身份的 Self 定位推导;Desugar 修饰名共用)。 */
    var implOwnerType: SemaType? = null,
    /** 返回位注解(逃逸标记 @own/@end/@borrow):仅 ffi 签名有意义,Check 点名。 */
    val retAnnotations: List<Modifier> = emptyList(),
    /** JVM 绑定(Check 在无体 ffi 声明上按 @jvmStatic/@jvmMethod/@jvmNew 解析并回填);其余声明恒 null。 */
    var jvmBinding: JvmBinding? = null,
    /** env 依赖集(Check 回填):声明位(@env)在先,推断位(传递闭包)在后按类型名排序。
     *  隐式 inout 参数按此序追加进 Core 签名;空 = 零成本(与无 env 完全一致)。 */
    var envDeps: List<EnvDep> = emptyList(),
    /** @requires 前置条件表达式(Check 按类型回填,仅 @checked 的 fun/act 非空):
     *  Desugar 下降进 CoreFunction.requires。 */
    var semaRequires: List<StandardExpr> = emptyList(),
    /** @ensures 后置条件表达式(Check 在 result:返回类型 作用域内回填,仅 @checked 非空):
     *  Desugar 下降进 CoreFunction.ensures。 */
    var semaEnsures: List<StandardExpr> = emptyList(),
) : SharedDecl {
    /** `@symbol("c_name")` 的外部符号名(仅 ffi 合法,Check 点名);null = 用声明名。 */
    val externName: String? get() = annotations.firstOrNull { it.name == "symbol" }?.constString
}

/** 契约声明:身份集合的命名视图(§15)。依赖双向写法::>(本契约是超集)/ <:(本契约是子集)。 */
data class ContractDecl(
    override val name: String,
    val supersets: List<String>,
    val subsets: List<String>,
    /** 依赖位的类型 AST(带 span;LSP 悬停/跳转用,与上两字段同步)。 */
    val depTypes: List<NamedType> = emptyList(),
    val sigs: List<ContractSig>,
    /** 显式默认行(声明序):需求集内同名多身份时,方法式调用走哪一个身份。 */
    val defaults: List<ContractDefault> = emptyList(),
    override val span: Span,
    val visibility: Visibility = Visibility.Package,
    val annotations: List<Modifier> = emptyList(),
) :  SharedDecl

/**
 * 契约显式默认行:`default 名字 = 契约.函数`。[path] 是右侧原样路径(v1 恰两段:铸造根
 * 与函数名),Check 对照成身份——必须是本契约需求集内该名字的身份之一。
 */
data class ContractDefault(
    val name: String,
    val path: List<String>,
    override val span: Span,
) : Node

/** 契约签名行:无体的函数形态;接收者 = 第一参数,类型位写 Self。 */
data class ContractSig(
    val name: String,
    val params: List<Param>,
    val returnType: TypeAst?,
    override val span: Span,
    /** Check 解析的签名(身份铸造用;首参数为 Self 占位)。 */
    var semaParams: List<SemaType>? = null,
    var semaRet: SemaType? = null,
) : Node

data class Param(
    val kind: BindKind,
    val name: String,
    val type: TypeAst,
    override val span: Span,
    /** 参数位注解(逃逸标记 @esc/@own/@borrow):仅 ffi 签名有意义,Check 点名。 */
    val annotations: List<Modifier> = emptyList(),
    /** 显式书写了 val 前缀(默认即 val,冗余),Check 阶段输出冗余警告。 */
    val explicitVal: Boolean = false,
    /** 参数可变性前缀文本("inout"/"var"/"val"/"ro"/"wo"),用于 Check 阶段报错。 */
    val paramPrefix: String? = null,
) : Node

data class StructDecl(
    override val name: String,
    val fields: List<FieldDecl>,
    override val span: Span,
    /** 泛型类型参数名(第一版未实现,声明位点名拒绝)。 */
    val genericParams: List<String> = emptyList(),
    /** 结构体泛型 v1 不支持约束(语法可写,Check 点名)。 */
    val genericParamConstraints: Map<String, List<String>> = emptyMap(),
    val visibility: Visibility = Visibility.Package,
    /** 身份类型:传递即共享唯一对象,内部修改全局可见,永不拷贝。 */
    val identity: Boolean = false,
    /** 声明注解;具体结构体注解语义由 Check 校验。 */
    val annotations: List<Modifier> = emptyList(),
) : SharedDecl

/** ffi struct:C 布局(声明序 + 自然对齐,顺序与布局有硬保证,不受运行时机制影响),
 *  字段域限 C 可表示类型;值是裸 C 内存(非托管对象),按值语义复制。 */
data class FfiStructDecl(
    override val name: String,
    val fields: List<FieldDecl>,
    override val span: Span,
    val visibility: Visibility = Visibility.Package,
    /** 声明注解;具体结构体注解语义由 Check 校验。 */
    val annotations: List<Modifier> = emptyList(),
) : SharedDecl

data class FieldDecl(
    val name: String,
    val type: TypeAst,
    override val span: Span,
    /** Check 解析的字段类型(后端直接消费)。 */
    var sema: SemaType? = null,
) : Node

data class VariantTypeDecl(
    override val name: String,
    val variants: List<VariantDecl>,
    override val span: Span,
    val visibility: Visibility = Visibility.Package,
    val annotations: List<Modifier> = emptyList(),
) :  SharedDecl

data class VariantDecl(
    val name: String,
    val payload: TypeAst?,
    override val span: Span,
    /** Check 回填的载荷 SemaType(LowerMatch 的模式绑定用)。 */
    var semaPayload: SemaType? = null,
) : Node

/**
 * 数据表 enum 声明:静态关联数据表,行即 variant;见 docs/enum-table.md。
 *
 * 类型在 sema 层复用 `SemaType.Variant`(值空间与无载荷 variant 同构,行号即 tag),
 * 列信息经 Check 的 `enumTables` 查询。
 */
data class EnumDecl(
    override val name: String,
    val columns: List<TableColumnDecl>,
    val rows: List<TableRowDecl>,
    override val span: Span,
    val visibility: Visibility = Visibility.Package,
    val annotations: List<Modifier> = emptyList(),
) :  SharedDecl

/** 数据列;`name` 主键列不入列,其拼写由文法强制为 `name: enum`。 */
data class TableColumnDecl(
    val name: String,
    val type: TypeAst,
    val repeatable: Boolean,
    val index: Boolean,
    override val span: Span,
    /** Check 解析的列类型。 */
    var sema: SemaType? = null,
) : Node

data class TableRowDecl(
    val name: String,
    val values: List<Expr>,
    override val span: Span,
) : Node

data class MarkDecl(
    override val name: String,
    override val span: Span,
    val visibility: Visibility = Visibility.Package,
    val annotations: List<Modifier> = emptyList(),
) :  Decl

/**
 * 不透明外部类型 `opaque Name = "外部名"`：表示由外部定义，lumos 看不到内部。值是句柄——
 * 只能从外部函数得到，传递即共享，只比同一性（`same`）；没有字段，不能构造。
 * [externName] 按后端解释：JVM 后端上是 Java 类名（`包.类`，用它作对象引用的类型），
 * 原生后端不需要它（值就是一个指针宽度的外来标记）。
 */
data class OpaqueDecl(
    override val name: String,
    override val span: Span,
    val externName: String? = null,
    val visibility: Visibility = Visibility.Package,
    /** 声明注解;具体语义由 Check 校验。 */
    val annotations: List<Modifier> = emptyList(),
) : SharedDecl

/**
 * 静态成员常量：`val A.a = 1` / `val B.b = 2`。owner 是已声明的 struct 或 mark 的内部名
 * （非入口文件带 `mN$` 前缀；泛型 struct 模板亦可），name 是成员名，type 可省略
 * （由 Check 按初值推导）。成员挂在 owner 的静态成员表上，与实例字段分表——
 * struct 照常按字段构造实例。检查/求值/导出与顶层 val 共用 [ConstDecl] 管线。
 */
data class StaticValDecl(
    val owner: String,
    override val name: String,
    /** null 表示省略了类型,由初值推导。 */
    override val type: TypeAst?,
    override val value: Expr,
    override val span: Span,
    /** Check 回填的初值类型;Desugar 合成零参 def 函数时使用。 */
    override var semaType: SemaType? = null,
    /** 可见性:pub 公开、prv 文件私有,未写 = 包内可见。 */
    override val visibility: Visibility = Visibility.Package,
    override val modifiers: List<Modifier> = emptyList(),
    /** `ffi val`:导出常量,外部符号名取成员名(`@symbol` 覆盖)。 */
    override val isFfi: Boolean = false,
    override var linked: Boolean = false,
) : SharedDecl, ConstDecl

/** ffi vararg 尾位形态:无 / 同型 `...: T` / 裸 `...`(C 默认实参提升白域)。 */
sealed interface VariadicSpec {
    object None : VariadicSpec
    /** 同型尾参:0..n 个,全部 T(字面量经期望物化)。 */
    data class Typed(val type: TypeAst) : VariadicSpec
    /** 裸尾参:实参须已是提升后形态(i32/i64/u32/u64/f64/指针;窄型与对象点名拒绝)。 */
    object Bare : VariadicSpec
}

/**
 * 顶层声明的可见性:接受 vis 的声明种类取自身的值;其余声明种类不参与导出(视同文件私有)。
 * `use` 的可见性是另一个意思(是否转发),见 UseDecl。
 */
val Decl.exportedVisibility: Visibility
    get() = when (this) {
        is FunDecl -> visibility
        is DefConstDecl -> visibility
        is StaticValDecl -> visibility
        is ContractDecl -> visibility
        is StructDecl -> visibility
        is FfiStructDecl -> visibility
        is VariantTypeDecl -> visibility
        is EnumDecl -> visibility
        is MarkDecl -> visibility
        is OpaqueDecl -> visibility
        else -> Visibility.Private
    }
