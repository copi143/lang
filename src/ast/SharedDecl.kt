package lumos.ast

/**
 * 声明(SharedDecl 族):跨层持有的声明形态;Check 解析结果经注入字段带给后端。
 */

import lumos.standard.ast.Block
import lumos.shared.diag.Span

sealed interface SharedDecl : SharedNode, Decl

data class DefConstDecl(
    override val name: String,
    /** null 表示顶层 val 省略了类型,由初值推导。 */
    val type: TypeAst?,
    val value: Expr,
    override val span: Span,
    /** Check 回填的初值类型;Desugar 合成零参 def 函数时使用。 */
    var semaType: SemaType? = null,
    /** pub 声明:进入文件导出面;默认私有。 */
    val pub: Boolean = false,
    /** 声明前缀修饰;`@section(".seg")` 仅改段(须 ffi val);`@symbol` 改外部名(须 ffi val)。 */
    val modifiers: List<Modifier> = emptyList(),
    /** `ffi val`:导出常量——实体化为外部符号并强制保留(llvm.used);
     *  引用点仍按编译期常量内联。false = 纯编译期常量,不进产物数据面。 */
    val isFfi: Boolean = false,
) : SharedDecl {
    /** `@section` 的段名;Check 校验唯一性与参数形态后此处恒可读。 */
    val section: String? get() = modifiers.firstOrNull { it.name == "section" }?.stringArg

    /** `@section(..., sealed = true)`:该注解站点封闭段,拒绝其他站点再贡献内容。 */
    val sectionSealed: Boolean
        get() = modifiers.firstOrNull { it.name == "section" }
            ?.namedArgs?.any { it.name == "sealed" && it.value == "true" } == true

    /** `@symbol("c_name")` 的外部符号名(仅 ffi val 合法,Check 点名);null = 用声明名。 */
    val externName: String? get() = modifiers.firstOrNull { it.name == "symbol" }?.stringArg

    /** 链接期常量(初值含 `&f` 或引用其他链接期常量;Check 回填):
     *  编译期不可求值,实体化为全局,引用点 load。 */
    var linked: Boolean = false
}

/** 注解的命名参数:`@section(".boot", sealed = true)` 的 `sealed = true`。 */
data class NamedArg(
    val name: String,
    /** 字符串参数已去引号;裸名参数(如 true)取名字文本。 */
    val value: String,
    override val span: Span,
) : Node

/** 声明修饰(注解)。名字用普通标识符承载,取值在 Check 校验。
 *  `@env(t: T, ...)` 携带 env 绑定参数(其余注解带参由 Check 点名)。 */
data class Modifier(
    val name: String,
    /** `@env` 的绑定参数;其余注解恒空。 */
    val args: List<EnvBind> = emptyList(),
    /** `@runtime(%%path)` 的路径绑定参数;其余注解恒 null。 */
    val runtimePath: List<String>? = null,
    /** `@mem(local)` 的级别名(裸名参数);其余注解恒 null。 */
    val memMode: String? = null,
    /** `@section(".seg")` 的字符串参数(已去引号);其余注解恒 null。 */
    val stringArg: String? = null,
    /** `@when(条件)` 的条件表达式;其余注解恒 null。 */
    val whenCond: WhenCond? = null,
    /** 命名参数(`sealed = true`);无名参注解恒空。 */
    val namedArgs: List<NamedArg> = emptyList(),
    /** 来源:null = 声明级注解;非 null = 能力域块头注解,取块的 span——
     *  同一块内声明共享同一 origin(块身份),sealed 以块为一次贡献。 */
    val origin: Span? = null,
    override val span: Span,
) : Node

/**
 * `@when(条件)` 的判据(docs/system-programming.md §2):清单根路径
 * (%%manifest.arch/env)与字符串字面量的等值比较,`&&`/`||` 组合。
 * 判据封闭于登记事实——目标在编译期固定,条件在 Check 入口求值,
 * 未选中的分支整体剪除(不参与后续任何检查,其中诊断不报)。
 */
sealed interface WhenCond : Node

/** 比较的两侧原子:清单根路径、字符串字面量,或裸名(Check 点名)。 */
sealed interface WhenAtom : Node

/** `%%manifest.field` 形态的路径;Check 校验根与字段。 */
data class WhenPath(val segments: List<String>, override val span: Span) : WhenAtom

/** 裸名(如 `arch`):不做自动导入,Check 点名须写完整路径。 */
data class WhenBare(val name: String, override val span: Span) : WhenAtom

/** 字符串字面量(已去引号)。 */
data class WhenStr(val value: String, override val span: Span) : WhenAtom

/** 单比较:两侧原子(路径/字符串),`==` 或 `!=`。 */
data class WhenCmp(
    val left: WhenAtom,
    /** true = `!=`,false = `==`。 */
    val negated: Boolean,
    val right: WhenAtom,
    override val span: Span,
) : WhenCond

data class WhenAnd(val parts: List<WhenCond>, override val span: Span) : WhenCond

data class WhenOr(val parts: List<WhenCond>, override val span: Span) : WhenCond

/** `@env(t: T)` 的绑定:t 是隐式可变参数名,T 必须是 struct(env 类型→值注册表)。 */
data class EnvBind(val name: String, val type: TypeAst, override val span: Span) : Node

/**
 * env 依赖条目：类型→值注册表的一行。bindName 为 null 表示推导所得
 * （源码不可指名，隐式参数名取 `$env$类型名`）；sema 由 Check 解析回填。
 */
data class EnvDep(
    val typeName: String,
    val bindName: String?,
    var sema: SemaType? = null,
) {
    /** 隐式参数/槽名:声明位用绑定名,推断位用修饰名。 */
    val slotName: String get() = bindName ?: "\$env\$$typeName"
}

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
    override val span: Span,
    /** 声明前的前缀修饰,如 `@inline`。 */
    val annotations: List<Modifier> = emptyList(),
    /** 泛型类型参数名(fun/act;def 不泛型)。非空即泛型函数,走单态化通道。 */
    val genericParams: List<String> = emptyList(),
    /** 类型参数约束(参数名 → 契约名组合;需求集 = 各契约集合并集)。 */
    val genericParamConstraints: Map<String, List<String>> = emptyMap(),
    /** 约束位的类型 AST(带 span;LSP 悬停/跳转收集用,与上字段同步填充)。 */
    val genericConstraintTypes: Map<String, List<NamedType>> = emptyMap(),
    /** pub 声明:进入文件导出面;默认私有(仅本文件可见)。 */
    val pub: Boolean = false,
    /** ffi 声明:外部 C 函数,名字直译 LLVM,不加 `fn_` 前缀。体可为空(外部声明)。 */
    val isFfi: Boolean = false,
    /** Check 解析的签名(去糖时注入 Core;mark 参数已滤)。 */
    var semaReturnType: SemaType? = null,
    var semaParams: List<SemaType>? = null,
    /** 契约实现的归属类型(Check 按身份的 Self 定位推导;Desugar 修饰名共用)。 */
    var implOwnerType: SemaType? = null,
    /** 返回位注解(逃逸标记 @own/@end/@borrow):仅 ffi 签名有意义,Check 点名。 */
    val retAnnotations: List<Modifier> = emptyList(),
    /** env 依赖集(Check 回填):声明位(@env)在先,推断位(传递闭包)在后按类型名排序。
     *  隐式 var 参数按此序追加进 Core 签名;空 = 零成本(与无 env 完全一致)。 */
    var envDeps: List<EnvDep> = emptyList(),
) : SharedDecl {
    /** `@symbol("c_name")` 的外部符号名(仅 ffi 合法,Check 点名);null = 用声明名。 */
    val externName: String? get() = annotations.firstOrNull { it.name == "symbol" }?.stringArg
}

/** 契约声明:身份集合的命名视图(§15)。依赖双向写法::>(本契约是超集)/ <:(本契约是子集)。 */
data class ContractDecl(
    override val name: String,
    val supersets: List<String>,
    val subsets: List<String>,
    /** 依赖位的类型 AST(带 span;LSP 悬停/跳转用,与上两字段同步)。 */
    val depTypes: List<NamedType> = emptyList(),
    val sigs: List<ContractSig>,
    override val span: Span,    /** pub 声明:进入文件导出面;默认私有。 */
    val pub: Boolean = false,
) :  SharedDecl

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
    /** 参数可变性前缀文本("rw"/"var"/"val"/"ro"/"wo"),用于 Check 阶段报错。 */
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
    /** pub 声明:进入文件导出面;默认私有。 */
    val pub: Boolean = false,
    /** 身份类型:传递即共享唯一对象,内部修改全局可见,永不拷贝。 */
    val identity: Boolean = false,
) : SharedDecl

/** ffi struct:C 布局(声明序 + 自然对齐,顺序与布局有硬保证,不受运行时机制影响),
 *  字段域限 C 可表示类型;值是裸 C 内存(非托管对象),按值语义复制。 */
data class FfiStructDecl(
    override val name: String,
    val fields: List<FieldDecl>,
    override val span: Span,
    val pub: Boolean = false,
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
    override val span: Span,    /** pub 声明:进入文件导出面;默认私有。 */
    val pub: Boolean = false,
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
    override val span: Span,    /** pub 声明:进入文件导出面;默认私有。 */
    val pub: Boolean = false,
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
    override val span: Span,    /** pub 声明:进入文件导出面;默认私有。 */
    val pub: Boolean = false,
) :  Decl

/** ffi vararg 尾位形态:无 / 同型 `...: T` / 裸 `...`(C 默认实参提升白域)。 */
sealed interface VariadicSpec {
    object None : VariadicSpec
    /** 同型尾参:0..n 个,全部 T(字面量经期望物化)。 */
    data class Typed(val type: TypeAst) : VariadicSpec
    /** 裸尾参:实参须已是提升后形态(i32/i64/u32/u64/f64/指针;窄型与对象点名拒绝)。 */
    object Bare : VariadicSpec
}
