package lumos.ast

/**
 * 解析符号(Symbol 族)与内建名录:Check 符号表的条目形态。
 */

import lumos.shared.diag.Span

sealed interface Symbol {
    val name: String
    val type: SemaType

    /** 声明位置(LSP 跳转定义用;define/登记处回填)。 */
    var declSpan: Span

    /** 声明来源文件(null = 入口/未知;use 依赖的声明在其自身文件)。 */
    var declFile: String?
}

/** 声明位置默认值(data class 主构造参数带默认,既有构造点零改动)。 */
internal val NoDeclSpan = Span.none

/** 内部名的用户可见形:非入口文件的单段顶层名带 `mN$` 前缀(装载层内部化),诊断与
 *  悬停显示原名;入口名、内建名原样。用户名字不能含 `$`(引号名字的保留边界)。 */
fun String.sourceName(): String = if (INTERNAL_PREFIX.matches(this)) substringAfter('$') else this

private val INTERNAL_PREFIX = Regex("^m\\d+\\$.+")

data class LocalSymbol(
    override val name: String,
    override var type: SemaType,
    val kind: BindKind,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol

data class ParamSymbol(
    override val name: String,
    override val type: SemaType,
    val kind: BindKind,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol

/** 契约符号:身份集合的命名视图。path 是段列表——命名空间预留(v1 单段)。 */
data class ContractSymbol(
    override val name: String,
    val path: List<String>,
    override val type: SemaType = SemaType.Unit,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol

data class FunSymbol(
    override val name: String,
    override val type: SemaType.Fun,
    val color: Color,
    val paramKinds: List<BindKind> = emptyList(),
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
    /**
     * Core/Low 层的内部名(prelude 直连函数用):与源名分裂——用户同名声明
     * (act find vs prelude fun find)在 Core 函数表里不撞名,调用点在 Check
     * 重写为内部名(与契约实现的 mangled 同款机制)。null = 与 [name] 一致。
     */
    val coreName: String? = null,
    /** ffi 外部函数:名字直译 LLVM,不加 `fn_` 前缀。 */
    val isFfi: Boolean = false,
    /** vararg 尾位(仅 ffi):同型 `...: T` 时为尾型;裸 `...` 时 isVariadic 且 tail=null。 */
    val isVariadic: Boolean = false,
    val variadicTail: SemaType? = null,
    /** @runtime 协议函数:只能直呼(callRt 直译符号),不能作为函数值。 */
    val isRuntime: Boolean = false,
    /** 能力域注解(@normal/@rawmem):ffi 声明=通道归类(强制表态),
     *  lumos 函数=能力授予。见 docs/language-design.md 能力域节。 */
    val domains: Set<String> = emptySet(),
    /** env 依赖集(注册位填声明的 @env,推导 pass 后填全量;见 EnvDep)。 */
    var envDeps: List<EnvDep> = emptyList(),
) : Symbol {
    /** 回指声明节点(用户声明注册时回填;调度器依赖边与按需求值定位)。
     *  类体属性:不参与 equals/hashCode——回指声明经 NameExpr.symbol 成环,
     *  data 哈希会栈溢出(同 declFiles 用 IdentityHashMap 的缘由)。
     *  内建/协议通道符号无源声明,保持 null。 */
    var decl: Decl? = null
}

data class StructSymbol(
    override val name: String,
    val fields: List<FieldDecl>,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
    /** 身份类型:共享语义(见 docs/language-design.md 身份类型节)。 */
    val identity: Boolean = false,
) : Symbol {
    override val type: SemaType = SemaType.Struct(name)
}

/** ffi struct 符号:名字解析与 LSP 用;布局/域校验在 Check。 */
data class FfiStructSymbol(
    override val name: String,
    val fields: List<FieldDecl>,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol {
    override val type: SemaType = SemaType.FfiStruct(name)
}

data class ConstSymbol(
    override val name: String,
    override val type: SemaType,
    val value: Expr,
    /** 链接期常量(初值含 `&f` 或引用其他链接期常量):编译期不可求值——
     *  实体化为全局,引用点 load;def 域点名拒绝。Check 回填。 */
    var linked: Boolean = false,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol {
    /** 回指声明节点(注册时回填;调度器依赖边与可达闭包定位)。
     *  类体属性:不参与 equals/hashCode(同 FunSymbol.decl 的环防)。 */
    var decl: Decl? = null
}

/** 内建类型条目(名录见 sema.BuiltinTypes);declSpan 恒 none,无定义可跳。 */
data class BuiltinTypeSymbol(
    override val name: String,
    override val type: SemaType,
    val doc: String,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol

data class BuiltinSymbol(
    override val name: String,
    override val type: SemaType.Fun,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol

/**
 * 内建函数名录(单一事实源):Check 注册完成后从符号表派生回填,
 * 供下降层 UFCS 分派(recv.f() 对任意内建生效)——新增内建无需再改名单。
 *
 * 进程级共享可变状态,LSP 里诊断线程与补全线程会并发跑 Check:
 * 读写下用同一把锁,避免 reset 的 clear/add 与快照读取竞态出空集。
 */
object BuiltinRegistry {
    private val names = LinkedHashSet<String>()
    private val lock = Any()

    fun reset(registered: Set<String>) = synchronized(lock) {
        names.clear()
        names += registered
    }

    /** 已登记名录(补全等消费方枚举用;快照副本)。 */
    val registered: Set<String> get() = synchronized(lock) { names.toSet() }

    fun contains(name: String): Boolean = synchronized(lock) { name in names }
}

data class VariantTypeSymbol(
    override val name: String,
    val variants: List<VariantSymbol>,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol {
    override val type: SemaType = SemaType.Variant(name)
}

data class MarkSymbol(
    override val name: String,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol {
    override val type: SemaType = SemaType.Mark(name)
}

/**
 * 不透明外部类型的符号(`opaque Name = "外部名"`):类型是 [SemaType.Opaque]——值是外来句柄,
 * 没有字段、不能构造;[externName] 按后端解释(JVM 后端上是 Java 类名),可为空。
 */
data class OpaqueSymbol(
    override val name: String,
    val externName: String? = null,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol {
    override val type: SemaType = SemaType.Opaque(name)

    /** 回指声明节点(类体属性:不参与 equals/hashCode,缘由同 ParamSymbol.decl)。 */
    var decl: Decl? = null
}

data class VariantSymbol(
    override val name: String,
    val variantTypeName: String,
    val tag: Int,
    val payload: SemaType?,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol {
    override val type: SemaType = SemaType.Variant(variantTypeName)
}

/** 契约函数身份:铸造契约路径 ⊕ 函数名 ⊕ 签名(参数与返回全类型;Self 为符号占位)。 */
data class ContractIdentity(
    val path: List<String>,
    val funName: String,
    val params: List<SemaType>,
    val ret: SemaType,
) {
    /** 展示形:铸造路径:函数名(参数) -> 返回。 */
    override fun toString(): String =
        "${path.joinToString(".")}:${funName}(${params.joinToString(", ") { typeName(it) }}) -> ${typeName(ret)}"

    private fun typeName(t: SemaType): String = when (t) {
        SemaType.Self -> "Self"
        is SemaType.Bits -> "${if (t.arith == lumos.ast.NumArith.Unsigned) "u" else "i"}${t.width}"
        SemaType.Str -> "string"
        SemaType.Bool -> "bool"
        SemaType.Tribool -> "tribool"
        SemaType.Char -> "char"
        is SemaType.Struct -> t.name
        is SemaType.Variant -> t.name
        is SemaType.Array -> "[]${typeName(t.elem)}"
        else -> t.toString()
    }
}

/** 通配导入同名冲突哨兵:使用点(带 span)见到即点名,请用限定式。 */
object GlobConflictSymbol : Symbol {
    override val name: String = "<glob-conflict>"
    override val type: SemaType = SemaType.Error
    override var declSpan: Span = Span.none
    override var declFile: String? = null
}
