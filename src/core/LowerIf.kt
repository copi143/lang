package lang.core

import lang.ast.BinOp
import lang.ast.BindKind
import lang.ast.LocalSymbol
import lang.ast.SemaType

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
class LowerIf(private val program: CoreProgram) {
    private var counter = 0

    fun lower(): CoreProgram = program.copy(
        functions = program.functions.map { funDecl ->
            funDecl.copy(body = lowerBlock(funDecl.body))
        },
    )

    private fun freshName(): String = "__lc\$" + counter++

    private fun isAtomic(expr: CoreExpr): Boolean = when (expr) {
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit,
        is CoreZeroExpr, is CoreNameExpr, is CoreLambdaExpr -> true

        else -> false
    }

    private fun atomic(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> {
        val (pre, lowered) = lowerExpr(expr)
        if (isAtomic(lowered)) return pre to lowered
        val name = freshName()
        val symbol = LocalSymbol(name, lowered.type, BindKind.Val)
        val bind = CoreBindStmt(BindKind.Val, name, null, lowered, lowered.span)
        return pre + bind to CoreNameExpr(name, symbol, lowered.type, move = false, span = lowered.span)
    }

    private fun lowerBlock(block: CoreBlock): CoreBlock =
        CoreBlock(block.stmts.flatMap(::lowerStmt), block.span)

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
                listOf(CoreBranch(cond, lowerBlock(expr.thenBlock), expr.span)),
                expr.elseBlock?.let(::lowerBlock),
                expr.span,
            )
            return condPre + stmt to CoreZeroExpr(SemaType.Unit, expr.span)
        }
        val name = freshName()
        val symbol = LocalSymbol(name, expr.type, BindKind.Var)
        val decl = CoreBindStmt(BindKind.Var, name, null, CoreZeroExpr(expr.type, expr.span), expr.span)
        val thenBlock = assignTail(lowerBlock(expr.thenBlock), name, symbol)
        val elseBlock = expr.elseBlock?.let { assignTail(lowerBlock(it), name, symbol) }
        val stmt = CoreMultiBranch(
            listOf(CoreBranch(cond, thenBlock, expr.span)),
            elseBlock,
            expr.span,
        )
        val ref = CoreNameExpr(name, symbol, expr.type, move = false, span = expr.span)
        return condPre + decl + stmt to ref
    }

    private fun lowerStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreBindStmt -> {
            val (pre, value) = lowerExpr(stmt.value)
            pre + stmt.copy(value = value)
        }

        is CoreAssignStmt -> {
            val (targetPre, target) = lowerLValue(stmt.target)
            val (valuePre, value) = lowerExpr(stmt.value)
            targetPre + valuePre + CoreAssignStmt(target, value, stmt.span)
        }

        is CoreExprStmt -> {
            val (pre, expr) = lowerExpr(stmt.expr)
            pre + CoreExprStmt(expr, stmt.span)
        }

        is CoreWhileStmt -> {
            val (pre, cond) = lowerExpr(stmt.cond)
            val condExpr = if (pre.isEmpty()) {
                cond
            } else {
                CoreBlockExpr(
                    CoreBlock(pre + CoreExprStmt(cond, cond.span), cond.span),
                    cond.type,
                    cond.span,
                )
            }
            listOf(CoreWhileStmt(condExpr, lowerBlock(stmt.body), stmt.span))
        }

        is CoreForStmt -> {
            val (startPre, start) = lowerExpr(stmt.start)
            val (endPre, end) = stmt.end?.let(::lowerExpr) ?: (emptyList<CoreStmt>() to null)
            startPre + endPre + CoreForStmt(stmt.name, start, end, lowerBlock(stmt.body), stmt.span)
        }

        is CoreReturnStmt -> {
            val (pre, value) = stmt.value?.let(::lowerExpr) ?: (emptyList<CoreStmt>() to null)
            pre + CoreReturnStmt(value, stmt.span)
        }

        is CoreLeaveStmt -> {
            val (pre, value) = stmt.value?.let(::lowerExpr) ?: (emptyList<CoreStmt>() to null)
            pre + CoreLeaveStmt(value, stmt.span)
        }

        is CoreFailStmt -> error("LowerIf: CoreFailStmt 应只出现在 LowerCatch 之后")

        is CoreBreakStmt -> listOf(stmt)
        is CoreScopeStmt -> listOf(stmt.copy(block = lowerBlock(stmt.block)))
        is CoreMultiBranch -> {
            val (pre, lowered) = lowerBranches(stmt)
            pre + lowered
        }
    }

    private fun lowerBranches(
        stmt: CoreMultiBranch,
    ): Pair<List<CoreStmt>, CoreMultiBranch> {
        val pre = mutableListOf<CoreStmt>()
        val branches = mutableListOf<CoreBranch>()
        for ((index, branch) in stmt.branches.withIndex()) {
            val (condPre, cond) = lowerExpr(branch.cond)
            val loweredCond = if (index == 0) {
                pre += condPre
                cond
            } else if (condPre.isEmpty()) {
                cond
            } else {
                CoreBlockExpr(
                    CoreBlock(condPre + CoreExprStmt(cond, cond.span), cond.span),
                    cond.type,
                    cond.span,
                )
            }
            branches += branch.copy(cond = loweredCond, block = lowerBlock(branch.block))
        }
        return pre to stmt.copy(branches = branches, elseBlock = stmt.elseBlock?.let(::lowerBlock))
    }

    private fun lowerLValue(lvalue: CoreLValue): Pair<List<CoreStmt>, CoreLValue> = when (lvalue) {
        is CoreNameLValue -> emptyList<CoreStmt>() to lvalue
        is CoreFieldLValue -> {
            val (pre, receiver) = lowerLValue(lvalue.receiver)
            pre to CoreFieldLValue(receiver, lvalue.field, lvalue.span)
        }

        is CoreIndexLValue -> {
            val (receiverPre, receiver) = lowerLValue(lvalue.receiver)
            val (indexPre, index) = lowerExpr(lvalue.index)
            receiverPre + indexPre to CoreIndexLValue(receiver, index, lvalue.span)
        }

        is CoreDerefLValue -> {
            val (pre, expr) = lowerExpr(lvalue.expr)
            pre to CoreDerefLValue(expr, lvalue.span)
        }
    }

    private fun lowerExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
        is CoreIfExpr -> lowerIfExpr(expr)

        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit,
        is CoreZeroExpr, is CoreNameExpr, is CoreTagExpr, is CorePayloadExpr -> emptyList<CoreStmt>() to expr

        is CoreLambdaExpr -> {
            val body = lowerBlock(expr.body)
            val (tailPre, tail) = expr.tailExpr?.let(::lowerExpr) ?: (emptyList<CoreStmt>() to null)
            val fullBody = if (tailPre.isEmpty()) body else CoreBlock(body.stmts + tailPre, body.span)
            emptyList<CoreStmt>() to expr.copy(body = fullBody, tailExpr = tail)
        }

        is CoreUnaryMinus -> {
            val (pre, inner) = lowerExpr(expr.inner)
            pre to expr.copy(inner = inner)
        }

        is CoreCastExpr -> {
            val (pre, inner) = lowerExpr(expr.inner)
            pre to expr.copy(inner = inner)
        }

        is CoreBinaryExpr -> {
            val (leftPre, left) = lowerExpr(expr.left)
            val (rightPre, right) = lowerExpr(expr.right)
            val rightExpr = if ((expr.op == BinOp.And || expr.op == BinOp.Or) && rightPre.isNotEmpty()) {
                CoreBlockExpr(
                    CoreBlock(rightPre + CoreExprStmt(right, right.span), right.span),
                    right.type,
                    right.span,
                )
            } else {
                if (rightPre.isEmpty()) {
                    right
                } else {
                    // 非短路运算的右侧可以顺序求值，但为了保持表达式形式，包一层 block。
                    CoreBlockExpr(
                        CoreBlock(rightPre + CoreExprStmt(right, right.span), right.span),
                        right.type,
                        right.span,
                    )
                }
            }
            leftPre to expr.copy(left = left, right = rightExpr)
        }

        is CoreFieldExpr -> {
            val (pre, receiver) = lowerExpr(expr.receiver)
            pre to expr.copy(receiver = receiver)
        }

        is CoreIndexExpr -> {
            val (receiverPre, receiver) = lowerExpr(expr.receiver)
            val (indexPre, index) = lowerExpr(expr.index)
            receiverPre + indexPre to expr.copy(receiver = receiver, index = index)
        }

        is CoreCallExpr -> {
            val pre = mutableListOf<CoreStmt>()
            val callee: CoreExpr
            when (val c = expr.callee) {
                is CoreFieldExpr -> {
                    val (p, receiver) = lowerExpr(c.receiver)
                    pre += p
                    callee = c.copy(receiver = receiver)
                }

                else -> {
                    val (p, atom) = lowerExpr(c)
                    pre += p
                    callee = atom
                }
            }
            val args = expr.args.map { arg ->
                val (p, atom) = lowerExpr(arg)
                pre += p
                atom
            }
            pre to expr.copy(callee = callee, args = args)
        }

        is CoreNewExpr -> {
            val pre = mutableListOf<CoreStmt>()
            val fields = expr.fields.map { (name, value) ->
                val (p, atom) = lowerExpr(value)
                pre += p
                name to atom
            }
            pre to expr.copy(fields = fields)
        }

        is CoreResultExpr -> {
            val pre = mutableListOf<CoreStmt>()
            val args = expr.args.map { arg ->
                val (p, atom) = lowerExpr(arg)
                pre += p
                atom
            }
            pre to expr.copy(args = args)
        }

        is CoreMatchExpr -> {
            val (scrutPre, scrutinee) = lowerExpr(expr.scrutinee)
            val arms = expr.arms.map { arm ->
                val (armPre, result) = lowerExpr(arm.result)
                val wrapped = if (armPre.isEmpty()) {
                    result
                } else {
                    CoreBlockExpr(
                        CoreBlock(armPre + CoreExprStmt(result, result.span), result.span),
                        result.type,
                        result.span,
                    )
                }
                CoreMatchArm(arm.pattern, wrapped, arm.span)
            }
            scrutPre to expr.copy(scrutinee = scrutinee, arms = arms)
        }

        is CoreCatchExpr -> {
            val (leftPre, left) = lowerExpr(expr.left)
            val (rightPre, right) = lowerExpr(expr.right)
            val wrappedRight = if (rightPre.isEmpty()) {
                right
            } else {
                CoreBlockExpr(
                    CoreBlock(rightPre + CoreExprStmt(right, right.span), right.span),
                    right.type,
                    right.span,
                )
            }
            leftPre to expr.copy(left = left, right = wrappedRight)
        }

        is CoreBlockExpr -> emptyList<CoreStmt>() to expr.copy(block = lowerBlock(expr.block))

        is CoreFailExpr -> {
            val value = expr.value
            if (value == null) {
                emptyList<CoreStmt>() to expr
            } else {
                val (pre, atom) = lowerExpr(value)
                pre to expr.copy(value = atom)
            }
        }
    }
}
