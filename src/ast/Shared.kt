package lang.ast

import lang.ast.standard.Block
import lang.diag.Span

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

enum class Color { Def, Fun, Act }

enum class BindKind { Val, Var, Mut }

enum class BinOp {
    Or, And, Eq, Ne, Lt, Le, Gt, Ge, Add, Sub, Mul, Div
}

sealed interface SharedNode: Node

sealed interface TypeAst : SharedNode

data class NamedType(val name: String, val args: List<TypeAst> = emptyList(), override val span: Span) : TypeAst

data class BuiltinType(val name: String, override val span: Span) : TypeAst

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
     * 位宽 + 符号性的整数类型。I32/I64/U8 是常用宽度的伴生别名；将来开放
     * 更宽/更窄的书写（u16、u32、i128…）时 Core 与以下层无需再改——
     * 符号性由类型携带（扩展 ZExt / 截断 Sext 的决策不再按类型名匹配）。
     */
    data class Int(val width: kotlin.Int, val signed: Boolean = true) : SemaType
    data object F64 : SemaType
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
        val I32 = Int(32)
        val I64 = Int(64)
        val U8 = Int(8, signed = false)
    }
}

fun isNumeric(ty: SemaType) =
    ty is SemaType.Int || ty == SemaType.F64

/** 无符号整数（扩展/舍入选零扩展一侧）；char 是标量值，按非负处理。 */
fun isUnsignedInt(ty: SemaType): Boolean =
    (ty as? SemaType.Int)?.signed == false || ty == SemaType.Char

fun promoteCompare(a: SemaType, b: SemaType): SemaType? {
    if (a == b && isNumeric(a)) return a
    if (a == SemaType.Char && b == SemaType.Char) return a
    fun norm(t: SemaType) = if (t == SemaType.Char) SemaType.I32 else t
    val a2 = norm(a)
    val b2 = norm(b)
    if (!isNumeric(a2) || !isNumeric(b2)) return null
    if (a2 == SemaType.F64 || b2 == SemaType.F64) return null
    // 宽者优先;同宽混合符号时对齐到有符号一侧（零扩展后的无符号值在带符号域安全）。
    val ai = a2 as? SemaType.Int
    val bi = b2 as? SemaType.Int
    if (ai != null && bi != null) {
        return when {
            ai.width > bi.width -> a2
            ai.width < bi.width -> b2
            ai.signed -> a2
            else -> b2
        }
    }
    return if (ai != null) a2 else b2
}

sealed interface Symbol {
    val name: String
    val type: SemaType
}

data class LocalSymbol(
    override val name: String,
    override var type: SemaType,
    val kind: BindKind,
) : Symbol

data class ParamSymbol(
    override val name: String,
    override val type: SemaType,
    val kind: BindKind,
) : Symbol

data class FunSymbol(
    override val name: String,
    override val type: SemaType.Fun,
    val color: Color,
    val paramKinds: List<BindKind> = emptyList(),
) : Symbol

data class StructSymbol(
    override val name: String,
    val fields: List<FieldDecl>,
) : Symbol {
    override val type: SemaType = SemaType.Struct(name)
}

data class ConstSymbol(
    override val name: String,
    override val type: SemaType,
    val value: Expr,
) : Symbol

data class BuiltinSymbol(
    override val name: String,
    override val type: SemaType.Fun,
) : Symbol

data class VariantTypeSymbol(
    override val name: String,
    val variants: List<VariantSymbol>,
) : Symbol {
    override val type: SemaType = SemaType.Variant(name)
}

data class MarkSymbol(
    override val name: String,
) : Symbol {
    override val type: SemaType = SemaType.Mark(name)
}

data class VariantSymbol(
    override val name: String,
    val variantTypeName: String,
    val tag: Int,
    val payload: SemaType?,
) : Symbol {
    override val type: SemaType = SemaType.Variant(variantTypeName)
}


sealed interface SharedDecl : SharedNode, Decl

data class DefConstDecl(
    override val name: String,
    val type: TypeAst,
    val value: Expr,
    override val span: Span,
) : SharedDecl

data class FunDecl(
    val color: Color,
    override val name: String,
    val params: List<Param>,
    val returnType: TypeAst?,
    val body: Block,
    override val span: Span,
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
    data class Wildcard(override val span: Span) : Pattern
    data class Int(val value: Long, override val span: Span) : Pattern
    data class Name(val name: String, val inner: Pattern?, override val span: Span) : Pattern
    data class Result(val qualifier: String, val variant: String, val inner: Pattern, override val span: Span) : Pattern
}
