// 解析符号(Symbol 族)与内建名录:Check 符号表的条目形态。
package lumos.ast

import lumos.diag.Span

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

data class FunSymbol(
    override val name: String,
    override val type: SemaType.Fun,
    val color: Color,
    val paramKinds: List<BindKind> = emptyList(),
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol

data class StructSymbol(
    override val name: String,
    val fields: List<FieldDecl>,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol {
    override val type: SemaType = SemaType.Struct(name)
}

data class ConstSymbol(
    override val name: String,
    override val type: SemaType,
    val value: Expr,
    override var declSpan: Span = NoDeclSpan,
    override var declFile: String? = null,
) : Symbol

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
