package lang.core

/**
 * 把连续的 if / else if / else 链合并成 CoreMultiBranch。
 *
 * 例如：
 *   if c1 { a } else if c2 { b } else { c }
 * 变成：
 *   CoreMultiBranch([Branch(c1, a), Branch(c2, b)], else = c)
 */
class FlattenBranches(private val program: CoreProgram) {
    fun lower(): CoreProgram = program.copy(
        functions = program.functions.map { funDecl ->
            funDecl.copy(body = lowerBlock(funDecl.body))
        },
    )

    private fun lowerBlock(block: CoreBlock): CoreBlock =
        CoreBlock(block.stmts.flatMap(::lowerStmt), block.span)

    private fun lowerStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreIfStmt -> listOf(flattenChain(stmt))
        is CoreBindStmt -> listOf(stmt.copy(value = lowerExpr(stmt.value)))
        is CoreAssignStmt -> listOf(
            stmt.copy(target = lowerLValue(stmt.target), value = lowerExpr(stmt.value)),
        )

        is CoreExprStmt -> listOf(stmt.copy(expr = lowerExpr(stmt.expr)))
        is CoreWhileStmt -> listOf(stmt.copy(cond = lowerExpr(stmt.cond), body = lowerBlock(stmt.body)))
        is CoreForStmt -> listOf(
            stmt.copy(
                start = lowerExpr(stmt.start),
                end = stmt.end?.let(::lowerExpr),
                body = lowerBlock(stmt.body),
            ),
        )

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

    private fun flattenChain(stmt: CoreIfStmt): CoreMultiBranch {
        val branches = mutableListOf<CoreBranch>()
        var elseBlock: CoreBlock? = null
        var current: CoreIfStmt? = stmt
        var nextCond: CoreExpr? = null
        while (current != null) {
            val cond = nextCond ?: lowerExpr(current.cond)
            branches += CoreBranch(cond, lowerBlock(current.thenBlock), current.span)
            nextCond = null
            val e = current.elseBlock ?: break
            val last = e.stmts.lastOrNull()
            if (last is CoreIfStmt) {
                // ANF 可能在 else 块中先放入条件临时绑定；它们必须和下一条件一起条件执行。
                val prefix = e.stmts.dropLast(1)
                nextCond = if (prefix.isEmpty()) {
                    lowerExpr(last.cond)
                } else {
                    val prefixBlock = lowerBlock(CoreBlock(prefix, e.span))
                    CoreBlockExpr(
                        CoreBlock(prefixBlock.stmts + CoreExprStmt(lowerExpr(last.cond), last.cond.span), e.span),
                        last.cond.type,
                        e.span,
                    )
                }
                current = last
            } else {
                elseBlock = lowerBlock(e)
                current = null
            }
        }
        return CoreMultiBranch(branches, elseBlock, stmt.span)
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
