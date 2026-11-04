package lumos.core

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.LocalSymbol
import lumos.ast.core.*
import lumos.diag.Span

/**
 * A-normal form / let 规范化。
 *
 * 目标：把复合表达式拆成显式的临时绑定，使函数调用实参、二元/一元运算数、
 * 字段/下标基址都变成“原子”表达式（字面量、名字或 lambda）。控制流表达式
 * （if / match / or / block / fail）暂时保留在绑定右值或语句位置，等待后续
 * 的 CFG 下降。
 *
 * 该 pass 不改变语义，只让求值顺序和值流显式化，为后续 SSA/CFG 做准备。
 */
class Anf(program: CoreProgram) : CoreRewrite(program) {
    private fun freshName(): String = "__anf\$" + counter++

    private fun bind(value: CoreExpr, span: Span): Pair<List<CoreStmt>, CoreExpr> {
        val name = freshName()
        val symbol = LocalSymbol(name, value.type, BindKind.Val)
        val stmt = CoreBindStmt(BindKind.Val, name, value, span)
        val ref = CoreNameExpr(name, symbol, value.type, move = false, span = span)
        return listOf(stmt) to ref
    }

    private fun isAtomic(expr: CoreExpr): Boolean = when (expr) {
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit,
        is CoreZeroExpr, is CoreNameExpr, is CoreLambdaExpr, is CoreTagExpr, is CorePayloadExpr -> true

        else -> false
    }

    /** 把表达式降到原子形式；如果本身不是原子，就引入临时绑定。 */
    private fun atomic(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> {
        val (pre, lowered) = rewriteExpr(expr)
        if (isAtomic(lowered)) return pre to lowered
        val (bindStmts, ref) = bind(lowered, lowered.span)
        return pre + bindStmts to ref
    }

    override fun rewriteStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreForStmt -> {
            val (startPre, start) = atomic(stmt.start)
            val (endPre, end) = stmt.end?.let(::atomic) ?: (emptyList<CoreStmt>() to null)
            startPre + endPre + CoreForStmt(stmt.name, start, end, rewriteBlock(stmt.body), stmt.span, stmt.label)
        }

        is CoreExitStmt -> {
            val (pre, value) = stmt.value?.let(::atomic) ?: (emptyList<CoreStmt>() to null)
            pre + stmt.copy(value = value)
        }

        is CoreMultiBranch -> {
            val (pre, lowered) = lowerBranches(stmt)
            pre + lowered
        }

        else -> super.rewriteStmt(stmt)
    }

    /**
     * 第一个分支的条件一定会求值，其临时绑定可以直接提到多分支之前；
     * 后续分支的条件只在前面分支失败时求值，必须包进 BlockExpr。
     */
    private fun lowerBranches(
        stmt: CoreMultiBranch,
    ): Pair<List<CoreStmt>, CoreMultiBranch> {
        val pre = mutableListOf<CoreStmt>()
        val branches = mutableListOf<CoreBranch>()
        for ((index, branch) in stmt.branches.withIndex()) {
            val (condPre, cond) = atomic(branch.cond)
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
            branches += branch.copy(cond = loweredCond, block = rewriteBlock(branch.block))
        }
        return pre to stmt.copy(branches = branches, elseBlock = stmt.elseBlock?.let(::rewriteBlock))
    }

    override fun rewriteLValue(lvalue: CoreLValue): Pair<List<CoreStmt>, CoreLValue> = when (lvalue) {
        is CoreIndexLValue -> {
            val (receiverPre, receiver) = rewriteLValue(lvalue.receiver)
            val (indexPre, index) = atomic(lvalue.index)
            receiverPre + indexPre to CoreIndexLValue(receiver, index, lvalue.span)
        }

        is CoreDerefLValue -> {
            val (pre, expr) = atomic(lvalue.expr)
            pre to CoreDerefLValue(expr, lvalue.span)
        }

        else -> super.rewriteLValue(lvalue)
    }

    override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
        is CoreUnaryMinus -> {
            val (pre, inner) = atomic(expr.inner)
            val (bindStmts, ref) = bind(expr.copy(inner = inner), expr.span)
            pre + bindStmts to ref
        }

        is CoreCastExpr -> {
            val (pre, inner) = atomic(expr.inner)
            val (bindStmts, ref) = bind(expr.copy(inner = inner), expr.span)
            pre + bindStmts to ref
        }

        is CoreBinaryExpr -> {
            val (leftPre, left) = atomic(expr.left)
            if (expr.op == BinOp.And || expr.op == BinOp.Or) {
                // && / || 右侧必须按短路求值，不能把它的临时绑定提到左侧之前。
                val (rightPre, right) = rewriteExpr(expr.right)
                val rightExpr = if (rightPre.isEmpty()) {
                    right
                } else {
                    CoreBlockExpr(
                        CoreBlock(rightPre + CoreExprStmt(right, right.span), right.span),
                        right.type,
                        right.span,
                    )
                }
                val (bindStmts, ref) = bind(expr.copy(left = left, right = rightExpr), expr.span)
                leftPre + bindStmts to ref
            } else {
                val (rightPre, right) = atomic(expr.right)
                val (bindStmts, ref) = bind(expr.copy(left = left, right = right), expr.span)
                leftPre + rightPre + bindStmts to ref
            }
        }

        is CoreFieldExpr -> {
            val (pre, receiver) = atomic(expr.receiver)
            val (bindStmts, ref) = bind(expr.copy(receiver = receiver), expr.span)
            pre + bindStmts to ref
        }

        is CoreIndexExpr -> {
            val (receiverPre, receiver) = atomic(expr.receiver)
            val (indexPre, index) = atomic(expr.index)
            val (bindStmts, ref) = bind(expr.copy(receiver = receiver, index = index), expr.span)
            receiverPre + indexPre + bindStmts to ref
        }

        is CoreCallExpr -> {
            val calleePre: List<CoreStmt>
            val callee: CoreExpr
            when (val c = expr.callee) {
                is CoreFieldExpr -> {
                    val (pre, receiver) = atomic(c.receiver)
                    calleePre = pre
                    callee = CoreFieldExpr(receiver, c.field, c.type, c.span)
                }

                else -> {
                    val (pre, atom) = atomic(c)
                    calleePre = pre
                    callee = atom
                }
            }
            val argsPre = mutableListOf<CoreStmt>()
            val args = expr.args.map { arg ->
                val (pre, atom) = atomic(arg)
                argsPre += pre
                atom
            }
            val (bindStmts, ref) = bind(expr.copy(callee = callee, args = args), expr.span)
            calleePre + argsPre + bindStmts to ref
        }

        is CoreNewExpr -> {
            val fieldsPre = mutableListOf<CoreStmt>()
            val fields = expr.fields.map { (name, value) ->
                val (pre, atom) = atomic(value)
                fieldsPre += pre
                name to atom
            }
            val (bindStmts, ref) = bind(expr.copy(fields = fields), expr.span)
            fieldsPre + bindStmts to ref
        }

        is CoreArrayLit -> {
            val elemsPre = mutableListOf<CoreStmt>()
            val elements = expr.elements.map { e ->
                val (pre, atom) = atomic(e)
                elemsPre += pre
                atom
            }
            val (bindStmts, ref) = bind(expr.copy(elements = elements), expr.span)
            elemsPre + bindStmts to ref
        }

        is CoreResultExpr -> {
            val argsPre = mutableListOf<CoreStmt>()
            val args = expr.args.map { arg ->
                val (pre, atom) = atomic(arg)
                argsPre += pre
                atom
            }
            val (bindStmts, ref) = bind(expr.copy(args = args), expr.span)
            argsPre + bindStmts to ref
        }

        is CoreIfExpr -> {
            val (pre, cond) = atomic(expr.cond)
            val (bindStmts, ref) = bind(
                expr.copy(
                    cond = cond,
                    thenBlock = rewriteBlock(expr.thenBlock),
                    elseBlock = expr.elseBlock?.let(::rewriteBlock),
                ),
                expr.span,
            )
            pre + bindStmts to ref
        }

        is CoreMatchExpr -> {
            val (scrutPre, scrutinee) = atomic(expr.scrutinee)
            val arms = expr.arms.map { arm ->
                val (armPre, result) = rewriteExpr(arm.result)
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
            val (bindStmts, ref) = bind(expr.copy(scrutinee = scrutinee, arms = arms), expr.span)
            scrutPre + bindStmts to ref
        }

        is CoreCatchExpr -> {
            val (leftPre, left) = atomic(expr.left)
            val (rightPre, right) = rewriteExpr(expr.right)
            val wrappedRight = if (rightPre.isEmpty()) {
                right
            } else {
                CoreBlockExpr(
                    CoreBlock(rightPre + CoreExprStmt(right, right.span), right.span),
                    right.type,
                    right.span,
                )
            }
            val (bindStmts, ref) = bind(expr.copy(left = left, right = wrappedRight), expr.span)
            leftPre + bindStmts to ref
        }

        is CoreBlockExpr -> emptyList<CoreStmt>() to expr.copy(block = rewriteBlock(expr.block))

        is CoreFailExpr -> {
            val value = expr.value
            if (value == null) {
                emptyList<CoreStmt>() to expr
            } else {
                val (pre, atom) = atomic(value)
                pre to expr.copy(value = atom)
            }
        }

        else -> super.rewriteExpr(expr)
    }
}
