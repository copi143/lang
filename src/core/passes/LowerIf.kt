package lumos.core.passes

import lumos.ast.BindKind
import lumos.ast.LocalSymbol
import lumos.ast.SemaType
import lumos.ast.core.*

/**
 * 把表达式形式的 if 下降成语句 + 临时变量：
 *
 *   let tmp: T = zero
 *   if cond { ...; tmp = thenValue } else { ...; tmp = elseValue }
 *   ... tmp ...
 *
 * `CoreBlockExpr` 仍保留，因为它承载条件求值（&& / || 右侧、while 条件等）；
 * 后续 CFG 阶段再处理。
 */
class LowerIf(program: CoreProgram) : CoreRewrite(program) {
    private fun isAtomic(expr: CoreExpr): Boolean = when (expr) {
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit,
        is CoreZeroExpr, is CoreNameExpr, is CoreLambdaExpr -> true

        else -> false
    }

    private fun atomic(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> {
        val (pre, lowered) = rewriteExpr(expr)
        if (isAtomic(lowered)) return pre to lowered
        val name = freshName("__lc")
        val symbol = LocalSymbol(name, lowered.type, BindKind.Val)
        val bind = CoreBindStmt(BindKind.Val, name, lowered, lowered.span)
        return pre + bind to CoreNameExpr(name, symbol, lowered.type, move = false, span = lowered.span)
    }

    private fun assignTail(block: CoreBlock, name: String, symbol: LocalSymbol): CoreBlock {
        val last = block.stmts.lastOrNull() ?: return block
        if (last !is CoreExprStmt) return block
        val target = CoreNameLValue(name, symbol, last.span)
        return CoreBlock(
            block.stmts.dropLast(1) + CoreAssignStmt(target, last.expr, last.span),
            block.span,
        )
    }

    private fun lowerIfExpr(expr: CoreIfExpr): Pair<List<CoreStmt>, CoreExpr> {
        val (condPre, cond) = atomic(expr.cond)
        if (expr.type == SemaType.Unit) {
            val stmt = CoreMultiBranch(
                listOf(CoreBranch(cond, rewriteBlock(expr.thenBlock), expr.span)),
                expr.elseBlock?.let(::rewriteBlock),
                expr.span,
            )
            return condPre + stmt to CoreZeroExpr(SemaType.Unit, expr.span)
        }
        val name = freshName("__lc")
        val symbol = LocalSymbol(name, expr.type, BindKind.Var)
        val decl = CoreBindStmt(BindKind.Var, name, CoreZeroExpr(expr.type, expr.span), expr.span)
        val thenBlock = assignTail(rewriteBlock(expr.thenBlock), name, symbol)
        val elseBlock = expr.elseBlock?.let { assignTail(rewriteBlock(it), name, symbol) }
        val stmt = CoreMultiBranch(
            listOf(CoreBranch(cond, thenBlock, expr.span)),
            elseBlock,
            expr.span,
        )
        val ref = CoreNameExpr(name, symbol, expr.type, move = false, span = expr.span)
        return condPre + decl + stmt to ref
    }

    override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
        is CoreIfExpr -> lowerIfExpr(expr)
        else -> super.rewriteExpr(expr)
    }
}
