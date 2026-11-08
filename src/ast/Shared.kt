package lumos.ast

import lumos.ast.standard.Block
import lumos.diag.Span

/**
 * 前端语法中被 Core 及后端（emit / low）在去糖之后仍持有的词汇与声明：
 * 效果颜色 / 绑定与运算枚举、类型语法（TypeAst 族）、语义类型（SemaType）、
 * 解析符号（Symbol 族）、声明（FunDecl / StructDecl / variant / 表 enum / mark）。
 *
 * 这一层是受控的共享面：Core AST 引用其中的词汇（BindKind、Symbol 族、
 * SemaType）与声明（struct / variant / 表 enum / mark）。函数与字段的
 * Check 解析结果经注入字段（FunDecl.semaReturnType / semaParams、
 * FieldDecl.sema、TableColumnDecl.sema）带给后端，后端不再有第二份
 * TypeAst -> SemaType 解析。纯前端节点留在 Ast.kt。
 */

enum class Signedness { Signed, Unsigned }

enum class Color { Def, Fun, Act }

enum class BindKind { Val, Var, Mut }

enum class BinOp { Or, And, Eq, Ne, Lt, Le, Gt, Ge, Add, Sub, Mul, Div, BitAnd, BitOr, BitXor, Shl, Shr }

sealed interface SharedNode : Node

sealed interface TypeAst : SharedNode

data class NamedType(val name: String, val args: List<TypeAst> = emptyList(), override val span: Span) : TypeAst

data class PtrType(val inner: TypeAst, override val span: Span) : TypeAst

data class SliceType(val inner: TypeAst, override val span: Span) : TypeAst

data class ArrayType(val size: String, val inner: TypeAst, override val span: Span) : TypeAst

data class AddrType(val inner: TypeAst, override val span: Span) : TypeAst

data class OrType(val ok: TypeAst, val err: TypeAst, override val span: Span) : TypeAst

data class ParenType(val inner: TypeAst, override val span: Span) : TypeAst

data class FunType(val params: List<TypeAst>, val ret: TypeAst?, override val span: Span) : TypeAst

data class ActType(val params: List<TypeAst>, val ret: TypeAst?, override val span: Span) : TypeAst

sealed interface SemaType {
    /**
     * N 位二进制数据 + 运算能力集（源码书写 i32/u8/f64… 在 resolveType 处映射为 Bits，
     * Core 与以下层只见能力，不再按类型名匹配运算规则）。
     *
     * 能力组合全部合法——不一定有对应的源码书写形态，是为将来数值类型
     * （仅按位的 flags、仅判等类型等）预留的表示接口；书写侧的宽度白名单
     * 与 arith 组合在 resolveType 校验（整数 {8,16,32,64}，浮点 {32,64}）。
     */
    data class Bits(
        val width: Int,
        /** 按位二进制运算（& | ^ ~）。 */
        val bitwise: Boolean,
        /** 移位运算（<< >>，LLVM 语义：同宽操作数，移位量超界 poison）。 */
        val shift: Boolean,
        /** 算术及数值比较；==/!= 不属于此（任何类型永远可判等，浮点走 oeq）。 */
        val arith: NumArith,
    ) : SemaType

    data object Bool : SemaType
    data object Char : SemaType
    data object Unit : SemaType
    data object Error : SemaType

    /** 元素平铺的托管数组（rt type_id 2，RT_BLOB）；第一版元素为标量。 */
    data class Array(val elem: SemaType) : SemaType
    data object Str : SemaType

    /** 静态字符串：NUL 结尾的只读字节，零分配、无所有权；见 docs/enum-table.md。 */
    data object Name : SemaType
    data class Mark(val name: String) : SemaType
    data class Struct(val name: String) : SemaType
    data class Variant(val name: String) : SemaType
    data class Or(val ok: SemaType, val err: SemaType) : SemaType
    data class Fun(
        val params: List<SemaType>, val ret: SemaType, val color: Color,
        val immediate: Boolean = false,
    ) : SemaType

    companion object {
        val I32 = Bits(32, bitwise = true, shift = true, arith = NumArith.Signed)
        val I64 = Bits(64, true, true, NumArith.Signed)
        val U8 = Bits(8, true, true, NumArith.Unsigned)
        val F64 = Bits(64, bitwise = false, shift = false, arith = NumArith.Float)
    }
}

/** 数值运算能力类别；None 为"仅按位/仅移位/仅判等"的将来类型预留。 */
enum class NumArith { None, Signed, Unsigned, Float }

/** 数值类型（Bits;arith 能力可为 None——仅按位类型也属于数值域）。 */
val SemaType.isNumeric: Boolean get() = this is SemaType.Bits

/** 无符号整数（扩展/舍入/比较/除法选零扩展一侧）；char 是标量值，按非负处理。 */
val SemaType.isUnsignedInt: Boolean get() = (this as? SemaType.Bits)?.arith == NumArith.Unsigned || this == SemaType.Char

val SemaType.signedness: Signedness get() = if (this.isUnsignedInt) Signedness.Unsigned else Signedness.Signed

fun promoteCompare(a: SemaType, b: SemaType): SemaType? {
    if (a == b && a.isNumeric) return a
    if (a == SemaType.Char && b == SemaType.Char) return a
    fun norm(t: SemaType) = if (t == SemaType.Char) SemaType.I32 else t
    val a2 = norm(a)
    val b2 = norm(b)
    if (!a2.isNumeric || !b2.isNumeric) return null
    val ab = a2 as SemaType.Bits
    val bb = b2 as SemaType.Bits
    // 浮点与整数互不提升（现状：跨域比较要求先显式 cast）。
    if (ab.arith == NumArith.Float || bb.arith == NumArith.Float) return null
    // 宽者优先;同宽混合符号时对齐到有符号一侧（零扩展后的无符号值在带符号域安全）。
    return when {
        ab.width > bb.width -> a2
        ab.width < bb.width -> b2
        ab.arith == NumArith.Signed -> a2
        else -> b2
    }
}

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


sealed interface SharedDecl : SharedNode, Decl

data class DefConstDecl(
    override val name: String,
    /** null 表示顶层 val 省略了类型,由初值推导。 */
    val type: TypeAst?,
    val value: Expr,
    override val span: Span,
    /** Check 回填的初值类型;Desugar 合成零参 def 函数时使用。 */
    var semaType: SemaType? = null,
) : SharedDecl

/** 声明/lambda 修饰（注解）。名字用普通标识符承载，取值在 Check 校验。 */
data class Modifier(val name: String, override val span: Span) : Node

data class FunDecl(
    val color: Color,
    override val name: String,
    val params: List<Param>,
    val returnType: TypeAst?,
    val body: Block,
    override val span: Span,
    /** 声明前的前缀修饰，如 `@inline`。 */
    val annotations: List<Modifier> = emptyList(),
    /** Check 解析的签名(去糖时注入 Core;mark 参数已滤)。 */
    var semaReturnType: SemaType? = null,
    var semaParams: List<SemaType>? = null,
) : SharedDecl

data class Param(
    val kind: BindKind,
    val name: String,
    val type: TypeAst,
    override val span: Span,
) : Node

data class StructDecl(
    override val name: String,
    val fields: List<FieldDecl>,
    override val span: Span,
) : SharedDecl

data class FieldDecl(
    val name: String,
    val type: TypeAst,
    override val span: Span,
    /** Check 解析的字段类型（后端直接消费）。 */
    var sema: SemaType? = null,
) : Node

data class VariantTypeDecl(
    override val name: String,
    val variants: List<VariantDecl>,
    override val span: Span,
) : SharedDecl

data class VariantDecl(
    val name: String,
    val payload: TypeAst?,
    override val span: Span,
    /** Check 回填的载荷 SemaType(LowerMatch 的模式绑定用)。 */
    var semaPayload: SemaType? = null,
) : Node

/**
 * 数据表 enum 声明：静态关联数据表，行即 variant；见 docs/enum-table.md。
 *
 * 类型在 sema 层复用 `SemaType.Variant`（值空间与无载荷 variant 同构，行号即 tag），
 * 列信息经 Check 的 `enumTables` 查询。
 */
data class EnumDecl(
    override val name: String,
    val columns: List<TableColumnDecl>,
    val rows: List<TableRowDecl>,
    override val span: Span,
) : SharedDecl

/** 数据列；`name` 主键列不入列，其拼写由文法强制为 `name: enum`。 */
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
) : Decl

sealed interface Pattern : SharedNode {
    /** 词法/域不合法的模式字面量(AstBuilder 降级产出;Check 报诊断)。 */
    data class Invalid(val reason: String, override val span: Span) : Pattern
    data class Wildcard(override val span: Span) : Pattern
    data class Int(val value: Long, override val span: Span) : Pattern
    data class Name(val name: String, val inner: Pattern?, override val span: Span) : Pattern
    data class Result(val qualifier: String, val variant: String, val inner: Pattern, override val span: Span) : Pattern
}
