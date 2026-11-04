package lumos.core

import lumos.ast.*
import lumos.ast.core.*
import lumos.diag.Span

/**
 * 把 for 下降成显式 while：
 *
 *   // for i in lo..hi
 *   { val lo' = lo; val hi' = hi; var i = lo'; while i < hi' { body; i = i + 1 } }
 *
 *   // for x in xs
 *   { val xs' = xs; val n = len(xs'); var i = 0
 *     while i < n { x = xs'[i]; body; i = i + 1 } }
 *
 * 循环变量和临时值放在 CoreScopeStmt 中，避免泄漏到外层作用域。
 */
class LowerFor(program: CoreProgram) : CoreRewrite(program) {
    override fun rewriteStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreForStmt -> listOf(lowerFor(stmt))
        else -> super.rewriteStmt(stmt)
    }

    private fun name(
        name: String,
        type: SemaType,
        kind: BindKind = BindKind.Var,
        span: Span = Span.none
    ): CoreNameExpr =
        CoreNameExpr(name, LocalSymbol(name, type, kind), type, move = false, span = span)

    private fun nameLValue(name: String, type: SemaType, span: Span): CoreNameLValue =
        CoreNameLValue(name, LocalSymbol(name, type, BindKind.Var), span)

    private fun lenCall(buffer: CoreExpr, bufferType: SemaType, span: Span): CoreCallExpr {
        val fnTy = SemaType.Fun(listOf(bufferType), SemaType.I32, Color.Fun)
        val callee = CoreNameExpr("len", BuiltinSymbol("len", fnTy), fnTy, move = false, span = span)
        return CoreCallExpr(callee, listOf(buffer), SemaType.I32, span)
    }

    private fun lowerFor(stmt: CoreForStmt): CoreScopeStmt {
        val i32 = SemaType.I32
        val span = stmt.span
        if (stmt.end != null) {
            val lo = freshName("__for_lo")
            val hi = freshName("__for_hi")
            val i = stmt.name
            val bindLo = CoreBindStmt(BindKind.Var, lo, stmt.start, span)
            val bindHi = CoreBindStmt(BindKind.Var, hi, stmt.end, span)
            val bindI = CoreBindStmt(BindKind.Var, i, name(lo, i32), span)
            val cond = CoreBinaryExpr(BinOp.Lt, name(i, i32), name(hi, i32), SemaType.Bool, span)
            val inc = CoreAssignStmt(
                nameLValue(i, i32, span),
                CoreBinaryExpr(BinOp.Add, name(i, i32), CoreIntLit(1, "i32", i32, span), i32, span),
                span,
            )
            // 步进放进 step：`continue` 跳到 step 后仍会递增，语义正确。
            val body = CoreBlock(rewriteBlock(stmt.body).stmts, span)
            val step = CoreBlock(listOf(inc), span)
            val loop = CoreWhileStmt(cond, body, span, step = step, label = stmt.label)
            return CoreScopeStmt(CoreBlock(listOf(bindLo, bindHi, bindI, loop), span), span)
        }

        val xsType = stmt.start.type
        val elemTy = when (xsType) {
            SemaType.Str -> SemaType.Char
            is SemaType.Array -> xsType.elem
            else -> SemaType.I32
        }
        val xs = freshName("__for_xs")
        val n = freshName("__for_n")
        val idx = freshName("__for_i")
        val bindXs = CoreBindStmt(BindKind.Val, xs, stmt.start, span)
        val bindN =
            CoreBindStmt(BindKind.Val, n, lenCall(name(xs, xsType, BindKind.Val, span), xsType, span), span)
        val bindIdx = CoreBindStmt(BindKind.Var, idx, CoreIntLit(0, "i32", i32, span), span)
        val bindElemVar = CoreBindStmt(BindKind.Var, stmt.name, CoreZeroExpr(elemTy, span), span)
        val elem = CoreIndexExpr(name(xs, xsType, BindKind.Val, span), name(idx, i32), elemTy, span)
        val bindElem = CoreAssignStmt(nameLValue(stmt.name, elemTy, span), elem, span)
        val inc = CoreAssignStmt(
            nameLValue(idx, i32, span),
            CoreBinaryExpr(BinOp.Add, name(idx, i32), CoreIntLit(1, "i32", i32, span), i32, span),
            span,
        )
        val body = CoreBlock(listOf(bindElem) + rewriteBlock(stmt.body).stmts, span)
        val step = CoreBlock(listOf(inc), span)
        val cond = CoreBinaryExpr(BinOp.Lt, name(idx, i32), name(n, i32), SemaType.Bool, span)
        val loop = CoreWhileStmt(cond, body, span, step = step, label = stmt.label)
        return CoreScopeStmt(CoreBlock(listOf(bindXs, bindN, bindIdx, bindElemVar, loop), span), span)
    }
}
