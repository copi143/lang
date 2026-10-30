package lang.core

import lang.ast.BinOp
import lang.ast.BindKind
import lang.ast.BuiltinSymbol
import lang.ast.Color
import lang.ast.LocalSymbol
import lang.ast.SemaType
import lang.diag.Span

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
class LowerFor(private val program: CoreProgram) {
    private var counter = 0

    fun lower(): CoreProgram = program.copy(
        functions = program.functions.map { funDecl ->
            funDecl.copy(body = lowerBlock(funDecl.body))
        },
    )

    private fun freshName(prefix: String): String = prefix + "\$" + counter++

    private fun name(name: String, type: SemaType, kind: BindKind = BindKind.Var, span: Span = Span.none): CoreNameExpr =
        CoreNameExpr(name, LocalSymbol(name, type, kind), type, move = false, span = span)

    private fun nameLValue(name: String, type: SemaType, span: Span): CoreNameLValue =
        CoreNameLValue(name, LocalSymbol(name, type, BindKind.Var), span)

    private fun lenCall(buffer: CoreExpr, bufferType: SemaType, span: Span): CoreCallExpr {
        val fnTy = SemaType.Fun(listOf(bufferType), SemaType.I32, Color.Fun)
        val callee = CoreNameExpr("len", BuiltinSymbol("len", fnTy), fnTy, move = false, span = span)
        return CoreCallExpr(callee, listOf(buffer), SemaType.I32, span)
    }

    private fun lowerBlock(block: CoreBlock): CoreBlock =
        CoreBlock(block.stmts.flatMap(::lowerStmt), block.span)

    private fun lowerStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreForStmt -> listOf(lowerFor(stmt))

        is CoreBindStmt -> listOf(stmt.copy(value = lowerExpr(stmt.value)))
        is CoreAssignStmt -> listOf(
            stmt.copy(target = lowerLValue(stmt.target), value = lowerExpr(stmt.value)),
        )

        is CoreExprStmt -> listOf(stmt.copy(expr = lowerExpr(stmt.expr)))
        is CoreIfStmt -> listOf(
            stmt.copy(
                cond = lowerExpr(stmt.cond),
                thenBlock = lowerBlock(stmt.thenBlock),
                elseBlock = stmt.elseBlock?.let(::lowerBlock),
            ),
        )

        is CoreWhileStmt -> listOf(stmt.copy(cond = lowerExpr(stmt.cond), body = lowerBlock(stmt.body)))
        is CoreReturnStmt -> listOf(stmt.copy(value = stmt.value?.let(::lowerExpr)))
        is CoreLeaveStmt -> listOf(stmt.copy(value = stmt.value?.let(::lowerExpr)))
        is CoreBreakStmt -> listOf(stmt)
        is CoreScopeStmt -> listOf(stmt.copy(block = lowerBlock(stmt.block)))
        is CoreMultiBranch -> listOf(
            stmt.copy(
                branches = stmt.branches.map { it.copy(cond = lowerExpr(it.cond), block = lowerBlock(it.block)) },
                elseBlock = stmt.elseBlock?.let(::lowerBlock),
            ),
        )
    }

    private fun lowerFor(stmt: CoreForStmt): CoreScopeStmt {
        val i32 = SemaType.I32
        val span = stmt.span
        if (stmt.end != null) {
            val lo = freshName("__for_lo")
            val hi = freshName("__for_hi")
            val i = stmt.name
            val bindLo = CoreBindStmt(BindKind.Var, lo, null, stmt.start, span)
            val bindHi = CoreBindStmt(BindKind.Var, hi, null, stmt.end, span)
            val bindI = CoreBindStmt(BindKind.Var, i, null, name(lo, i32), span)
            val cond = CoreBinaryExpr(BinOp.Lt, name(i, i32), name(hi, i32), SemaType.Bool, span)
            val inc = CoreAssignStmt(
                nameLValue(i, i32, span),
                CoreBinaryExpr(BinOp.Add, name(i, i32), CoreIntLit(1, "i32", i32, span), i32, span),
                span,
            )
            val body = CoreBlock(lowerBlock(stmt.body).stmts + inc, span)
            val loop = CoreWhileStmt(cond, body, span)
            return CoreScopeStmt(CoreBlock(listOf(bindLo, bindHi, bindI, loop), span), span)
        }

        val xsType = stmt.start.type
        val elemTy = if (xsType == SemaType.Str) SemaType.Char else SemaType.I32
        val xs = freshName("__for_xs")
        val n = freshName("__for_n")
        val idx = freshName("__for_i")
        val bindXs = CoreBindStmt(BindKind.Val, xs, null, stmt.start, span)
        val bindN = CoreBindStmt(BindKind.Val, n, null, lenCall(name(xs, xsType, BindKind.Val, span), xsType, span), span)
        val bindIdx = CoreBindStmt(BindKind.Var, idx, null, CoreIntLit(0, "i32", i32, span), span)
        val bindElemVar = CoreBindStmt(BindKind.Var, stmt.name, null, CoreZeroExpr(elemTy, span), span)
        val elem = CoreIndexExpr(name(xs, xsType, BindKind.Val, span), name(idx, i32), elemTy, span)
        val bindElem = CoreAssignStmt(nameLValue(stmt.name, elemTy, span), elem, span)
        val inc = CoreAssignStmt(
            nameLValue(idx, i32, span),
            CoreBinaryExpr(BinOp.Add, name(idx, i32), CoreIntLit(1, "i32", i32, span), i32, span),
            span,
        )
        val body = CoreBlock(listOf(bindElem) + lowerBlock(stmt.body).stmts + inc, span)
        val cond = CoreBinaryExpr(BinOp.Lt, name(idx, i32), name(n, i32), SemaType.Bool, span)
        val loop = CoreWhileStmt(cond, body, span)
        return CoreScopeStmt(CoreBlock(listOf(bindXs, bindN, bindIdx, bindElemVar, loop), span), span)
    }

    private fun lowerLValue(lvalue: CoreLValue): CoreLValue = when (lvalue) {
        is CoreNameLValue -> lvalue
        is CoreFieldLValue -> CoreFieldLValue(lowerLValue(lvalue.receiver), lvalue.field, lvalue.span)
        is CoreIndexLValue -> CoreIndexLValue(lowerLValue(lvalue.receiver), lowerExpr(lvalue.index), lvalue.span)
        is CoreDerefLValue -> CoreDerefLValue(lowerExpr(lvalue.expr), lvalue.span)
    }

    private fun lowerExpr(expr: CoreExpr): CoreExpr = when (expr) {
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit,
        is CoreZeroExpr, is CoreNameExpr, is CoreTagExpr, is CorePayloadExpr -> expr

        is CoreUnaryMinus -> expr.copy(inner = lowerExpr(expr.inner))
        is CoreCastExpr -> expr.copy(inner = lowerExpr(expr.inner))
        is CoreBinaryExpr -> expr.copy(left = lowerExpr(expr.left), right = lowerExpr(expr.right))
        is CoreFieldExpr -> expr.copy(receiver = lowerExpr(expr.receiver))
        is CoreIndexExpr -> expr.copy(receiver = lowerExpr(expr.receiver), index = lowerExpr(expr.index))
        is CoreCallExpr -> {
            val callee = when (val c = expr.callee) {
                is CoreFieldExpr -> c.copy(receiver = lowerExpr(c.receiver))
                else -> lowerExpr(c)
            }
            expr.copy(callee = callee, args = expr.args.map(::lowerExpr))
        }

        is CoreNewExpr -> expr.copy(fields = expr.fields.map { (n, v) -> n to lowerExpr(v) })
        is CoreResultExpr -> expr.copy(args = expr.args.map(::lowerExpr))
        is CoreIfExpr -> expr.copy(
            cond = lowerExpr(expr.cond),
            thenBlock = lowerBlock(expr.thenBlock),
            elseBlock = expr.elseBlock?.let(::lowerBlock),
        )

        is CoreMatchExpr -> expr.copy(
            scrutinee = lowerExpr(expr.scrutinee),
            arms = expr.arms.map { it.copy(result = lowerExpr(it.result)) },
        )

        is CoreCatchExpr -> expr.copy(left = lowerExpr(expr.left), right = lowerExpr(expr.right))
        is CoreBlockExpr -> expr.copy(block = lowerBlock(expr.block))
        is CoreFailExpr -> expr.copy(value = expr.value?.let(::lowerExpr))
        is CoreLambdaExpr -> expr.copy(
            body = lowerBlock(expr.body),
            tailExpr = expr.tailExpr?.let(::lowerExpr),
        )
    }
}
