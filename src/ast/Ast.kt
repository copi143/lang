package lang.ast

import lang.diag.Span

/** 纯前端语法节点：仅 parse 构造、Check / Desugar 消费（之后由 Core 接管）。 */

sealed interface Node {
    val span: Span
}

data class Program(val decls: List<Decl>, override val span: Span = Span.none) : Node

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

data class Capture(
    val name: String,
    val type: SemaType,
    val isMutable: Boolean,
    val symbol: Symbol? = null,
    override val span: Span = Span.none,
) : Node
