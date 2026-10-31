package lang.ast

import lang.diag.Span

enum class Color { Def, Fun, Act }

enum class BindKind { Val, Var, Mut }

enum class BinOp {
    Or, And, Eq, Ne, Lt, Le, Gt, Ge, Add, Sub, Mul, Div
}

sealed interface Node {
    val span: Span
}

data class Program(val decls: List<Decl>, override val span: Span = Span.none) : Node

sealed interface Decl : Node {
    val name: String
}

data class DefConstDecl(
    override val name: String,
    val type: TypeAst,
    val value: Expr,
    override val span: Span,
) : Decl

data class FunDecl(
    val color: Color,
    override val name: String,
    val params: List<Param>,
    val returnType: TypeAst?,
    val body: Block,
    override val span: Span,
) : Decl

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
) : Decl

data class FieldDecl(
    val name: String,
    val type: TypeAst,
    override val span: Span,
) : Node

data class VariantTypeDecl(
    override val name: String,
    val variants: List<VariantDecl>,
    override val span: Span,
) : Decl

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
) : Decl

/** 数据列；`name` 主键列不入列，其拼写由文法强制为 `name: enum`。 */
data class TableColumnDecl(
    val name: String,
    val type: TypeAst,
    val repeatable: Boolean,
    val index: Boolean,
    override val span: Span,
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

data class UseDecl(
    val path: String,
    override val span: Span,
) : Decl {
    override val name: String get() = path
}

data class UnsupportedDecl(
    override val name: String,
    val reason: String,
    override val span: Span,
) : Decl

data class Block(val stmts: List<Stmt>, override val span: Span) : Node

sealed interface Stmt : Node

data class BindStmt(
    val kind: BindKind,
    val name: String,
    val type: TypeAst?,
    val value: Expr,
    override val span: Span,
) : Stmt

data class AssignStmt(val target: LValue, val value: Expr, override val span: Span) : Stmt

data class IfStmt(
    val cond: Expr,
    val thenBlock: Block,
    val elseBlock: Block?,
    override val span: Span,
) : Stmt

data class WhileStmt(val cond: Expr, val body: Block, override val span: Span) : Stmt

data class ForStmt(
    val name: String,
    val start: Expr,
    val end: Expr?,
    val body: Block,
    override val span: Span,
) : Stmt

data class ReturnStmt(val value: Expr?, override val span: Span) : Stmt
data class LeaveStmt(val value: Expr?, override val span: Span) : Stmt
data class BreakStmt(override val span: Span) : Stmt

data class ExprStmt(val expr: Expr, override val span: Span) : Stmt

data class UnsupportedStmt(val reason: String, override val span: Span) : Stmt

sealed interface LValue : Node

data class NameLValue(val name: String, override val span: Span) : LValue {
    var symbol: Symbol? = null
}

data class FieldLValue(val receiver: LValue, val field: String, override val span: Span) : LValue

data class IndexLValue(val receiver: LValue, val index: Expr, override val span: Span) : LValue

data class DerefLValue(val expr: Expr, override val span: Span) : LValue

sealed class Expr : Node {
    abstract override val span: Span
    var type: SemaType = SemaType.Unit
}

data class IntLit(val value: Long, val tag: String? = null, override val span: Span) : Expr()
data class FloatLit(val value: Double, val tag: String? = null, override val span: Span) : Expr()
data class StringLit(val value: String, override val span: Span) : Expr()
data class CharLit(val value: Int, override val span: Span) : Expr()
data class BoolLit(val value: Boolean, override val span: Span) : Expr()
data class NameExpr(val name: String, override val span: Span) : Expr() {
    var symbol: Symbol? = null
}

data class BinaryExpr(val op: BinOp, val left: Expr, val right: Expr, override val span: Span) : Expr()
data class UnaryMinus(val inner: Expr, override val span: Span) : Expr()
data class CastExpr(val inner: Expr, val target: TypeAst, override val span: Span) : Expr()
data class FieldExpr(val receiver: Expr, val field: String, override val span: Span) : Expr()
data class IndexExpr(val receiver: Expr, val index: Expr, override val span: Span) : Expr()
data class CallExpr(val callee: Expr, val args: List<Expr>, override val span: Span) : Expr()
data class NewExpr(
    val typeName: String,
    val fields: List<Pair<String, Expr>>,
    override val span: Span,
) : Expr()

data class GroupExpr(val inner: Expr, override val span: Span) : Expr()
data class WrapExpr(val inner: Expr, override val span: Span) : Expr()
data class ResultExpr(
    val qualifier: String, val variant: String, val args: List<Expr>, override val span: Span,
) : Expr()

data class MatchExpr(val scrutinee: Expr, val arms: List<MatchArm>, override val span: Span) : Expr()
data class CatchExpr(
    val left: Expr,
    val right: Expr,
    override val span: Span,
    val errBind: String? = null,
) : Expr()

data class IfExpr(
    val cond: Expr,
    val thenBlock: Block,
    val elseBlock: Block?,
    override val span: Span,
) : Expr()

data class BlockExpr(val block: Block, override val span: Span) : Expr()
data class FailExpr(val value: Expr?, override val span: Span) : Expr()
data class LambdaExpr(
    val params: List<Pair<String, TypeAst>>,
    val body: Block,
    val tailExpr: Expr?,
    override val span: Span,
    var inferredRetType: SemaType = SemaType.Unit,
    var inferredColor: Color = Color.Fun,
    var inferredFunType: SemaType.Fun? = null,
    val captures: MutableList<Capture> = mutableListOf(),
    /** 词法外层具名函数；lambda 内的 return/fail 非局部跳转到它。 */
    var returnTarget: FunDecl? = null,
    /** lambda 内含 return 或 fail，需要非局部退出通道。 */
    var hasNonLocalExit: Boolean = false,
) : Expr()

data class UnsupportedExpr(val reason: String, override val span: Span) : Expr()

data class MatchArm(val pattern: Pattern, val result: Expr, override val span: Span) : Node

sealed interface Pattern : Node

data class WildcardPattern(override val span: Span) : Pattern
data class IntPattern(val value: Long, override val span: Span) : Pattern
data class NamePattern(val name: String, val inner: Pattern?, override val span: Span) : Pattern
data class ResultPattern(val qualifier: String, val variant: String, val inner: Pattern, override val span: Span) :
    Pattern

sealed interface TypeAst : Node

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

data class Capture(
    val name: String,
    val type: SemaType,
    val isMutable: Boolean,
    val symbol: Symbol? = null,
    override val span: Span = Span.none,
) : Node

sealed interface SemaType {
    data object I32 : SemaType
    data object I64 : SemaType
    data object U8 : SemaType
    data object F64 : SemaType
    data object Bool : SemaType
    data object Char : SemaType
    data object Unit : SemaType
    data object Error : SemaType
    data object ArrayI32 : SemaType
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
}

fun isNumeric(ty: SemaType) =
    ty == SemaType.I32 || ty == SemaType.I64 || ty == SemaType.U8 || ty == SemaType.F64

fun promoteCompare(a: SemaType, b: SemaType): SemaType? {
    if (a == b && isNumeric(a)) return a
    if (a == SemaType.Char && b == SemaType.Char) return a
    fun norm(t: SemaType) = if (t == SemaType.Char) SemaType.I32 else t
    val a2 = norm(a)
    val b2 = norm(b)
    if (!isNumeric(a2) || !isNumeric(b2)) return null
    if (a2 == SemaType.F64 || b2 == SemaType.F64) return null
    fun rank(t: SemaType) = when (t) {
        SemaType.U8 -> 0
        SemaType.I32 -> 1
        SemaType.I64 -> 2
        else -> -1
    }

    val ra = rank(a2)
    val rb = rank(b2)
    if (ra < 0 || rb < 0) return null
    return if (ra >= rb) a2 else b2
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
