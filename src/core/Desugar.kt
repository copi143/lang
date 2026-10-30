package lang.core

import lang.ast.*

/**
 * Surface AST -> Core AST。
 *
 * 当前阶段的去糖边界：
 * - 去掉 GroupExpr / WrapExpr 等纯表达式包装；
 * - 把函数体从 surface AST 中分离出来并保留符号/类型/声明级信息；
 * - LastUse/Uniq/FailOrder 由 CoreLastUse、CoreUniq、CoreFailOrder 在 Core 上重新分析；
 * - for / if 表达式 / match / or / lambda 仍作为高层 Core 节点保留，
 *   后续可以继续下降为更小的控制流和错误传播形式。
 */
class Desugar(
    private val program: Program,
    private val flat: Set<String>,
    private val flatEnums: Set<String>,
) {
    fun lower(): CoreProgram {
        val functions = program.decls.filterIsInstance<FunDecl>().map { decl ->
            CoreFunction(
                decl = decl,
                body = block(decl.body),
            )
        }
        return CoreProgram(
            decls = program.decls.filterNot { it is FunDecl },
            functions = functions,
            flat = flat,
            flatEnums = flatEnums,
        )
    }

    private fun block(block: Block): CoreBlock =
        CoreBlock(block.stmts.map(::stmt), block.span)

    private fun stmt(stmt: Stmt): CoreStmt = when (stmt) {
        is BindStmt -> CoreBindStmt(stmt.kind, stmt.name, stmt.type, expr(stmt.value), stmt.span)
        is AssignStmt -> CoreAssignStmt(lvalue(stmt.target), expr(stmt.value), stmt.span)

        is IfStmt -> CoreMultiBranch(
            listOf(CoreBranch(expr(stmt.cond), block(stmt.thenBlock), stmt.span)),
            stmt.elseBlock?.let(::block),
            stmt.span,
        )

        is WhileStmt -> CoreWhileStmt(expr(stmt.cond), block(stmt.body), stmt.span)
        is ForStmt -> CoreForStmt(
            stmt.name,
            expr(stmt.start),
            stmt.end?.let(::expr),
            block(stmt.body),
            stmt.span,
        )

        is ReturnStmt -> CoreReturnStmt(stmt.value?.let(::expr), stmt.span)
        is LeaveStmt -> CoreLeaveStmt(stmt.value?.let(::expr), stmt.span)
        is BreakStmt -> CoreBreakStmt(stmt.span)
        is ExprStmt -> CoreExprStmt(expr(stmt.expr), stmt.span)
        is UnsupportedStmt -> error("去糖遇到未实现语句: ${stmt.reason}")
    }

    private fun lvalue(lvalue: LValue): CoreLValue = when (lvalue) {
        is NameLValue -> CoreNameLValue(lvalue.name, lvalue.symbol, lvalue.span)
        is FieldLValue -> CoreFieldLValue(this.lvalue(lvalue.receiver), lvalue.field, lvalue.span)
        is IndexLValue -> CoreIndexLValue(this.lvalue(lvalue.receiver), expr(lvalue.index), lvalue.span)
        is DerefLValue -> CoreDerefLValue(expr(lvalue.expr), lvalue.span)
    }

    private fun expr(expr: Expr): CoreExpr = when (expr) {
        is IntLit -> CoreIntLit(expr.value, expr.tag, expr.type, expr.span)
        is FloatLit -> CoreFloatLit(expr.value, expr.tag, expr.type, expr.span)
        is StringLit -> CoreStringLit(expr.value, expr.type, expr.span)
        is CharLit -> CoreCharLit(expr.value, expr.type, expr.span)
        is BoolLit -> CoreBoolLit(expr.value, expr.type, expr.span)
        is NameExpr -> CoreNameExpr(
            expr.name,
            expr.symbol,
            expr.type,
            span = expr.span,
        )

        is BinaryExpr -> CoreBinaryExpr(expr.op, expr(expr.left), expr(expr.right), expr.type, expr.span)
        is UnaryMinus -> CoreUnaryMinus(expr(expr.inner), expr.type, expr.span)
        is CastExpr -> CoreCastExpr(expr(expr.inner), expr.target, expr.type, expr.span)
        is FieldExpr -> CoreFieldExpr(expr(expr.receiver), expr.field, expr.type, expr.span)
        is IndexExpr -> CoreIndexExpr(expr(expr.receiver), expr(expr.index), expr.type, expr.span)
        is CallExpr -> CoreCallExpr(expr(expr.callee), expr.args.map(::expr), expr.type, expr.span)

        is NewExpr -> CoreNewExpr(
            expr.typeName,
            expr.fields.map { (name, value) -> name to expr(value) },
            expr.type,
            expr.span,
        )

        is MatchExpr -> CoreMatchExpr(
            expr(expr.scrutinee),
            expr.arms.map { CoreMatchArm(it.pattern, expr(it.result), it.span) },
            expr.type,
            expr.span,
        )

        is CatchExpr -> CoreCatchExpr(
            expr(expr.left),
            expr(expr.right),
            expr.type,
            expr.span,
            expr.errBind,
        )

        is IfExpr -> CoreIfExpr(
            expr(expr.cond),
            block(expr.thenBlock),
            expr.elseBlock?.let(::block),
            expr.type,
            expr.span,
        )

        is BlockExpr -> CoreBlockExpr(block(expr.block), expr.type, expr.span)
        is FailExpr -> CoreFailExpr(expr.value?.let(::expr), expr.type, expr.span)
        is LambdaExpr -> CoreLambdaExpr(
            params = expr.params,
            body = block(expr.body),
            tailExpr = expr.tailExpr?.let(::expr),
            type = expr.type,
            span = expr.span,
            inferredRetType = expr.inferredRetType,
            inferredColor = expr.inferredColor,
            inferredFunType = expr.inferredFunType,
            captures = expr.captures.toList(),
            returnTarget = expr.returnTarget,
            hasNonLocalExit = expr.hasNonLocalExit,
        )

        is ResultExpr -> CoreResultExpr(
            expr.qualifier,
            expr.variant,
            expr.args.map(::expr),
            expr.type,
            expr.span,
        )

        is GroupExpr -> expr(expr.inner)
        is WrapExpr -> expr(expr.inner)
        is UnsupportedExpr -> error("去糖遇到未实现表达式: ${expr.reason}")
    }
}
