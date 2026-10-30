package lang.core

/**
 * 把嵌套的多分支链合并成扁平的 CoreMultiBranch。
 *
 * `Desugar` / `LowerIf` 已经保证 `if` 使用 `CoreMultiBranch`；这里只做结构扁平化：
 *
 *   MultiBranch([c1 -> a], else = { MultiBranch([c2 -> b], else = c) })
 *   -> MultiBranch([c1 -> a, c2 -> b], else = c)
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
        is CoreMultiBranch -> listOf(flatten(stmt))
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
        is CoreFailStmt -> error("FlattenBranches: CoreFailStmt 应只出现在 LowerCatch 之后")
        is CoreBreakStmt -> listOf(stmt)
        is CoreScopeStmt -> listOf(stmt.copy(block = lowerBlock(stmt.block)))
    }

    private fun flatten(stmt: CoreMultiBranch): CoreMultiBranch {
        val branches = mutableListOf<CoreBranch>()
        for (branch in stmt.branches) {
            branches += CoreBranch(
                lowerExpr(branch.cond),
                lowerBlock(branch.block),
                branch.span,
            )
        }

        var elseBlock: CoreBlock? = stmt.elseBlock?.let(::lowerBlock)
        while (true) {
            val current = elseBlock ?: break
            val nested = current.stmts.lastOrNull() as? CoreMultiBranch ?: break
            if (nested.branches.isEmpty()) break

            // else 块中位于嵌套多分支之前的语句，只在首次进入该 else 时执行一次。
            val prefix = current.stmts.dropLast(1)
            // 如果前缀声明了用户可见的绑定，扁平化会把它的作用域缩进条件块，
            // 导致后续分支无法引用；此时保留嵌套结构。生成名含 '$'，源码标识符不允许。
            if (prefix.any { it is CoreBindStmt && '$' !in it.name }) break

            var first = true
            for (branch in nested.branches) {
                val cond = if (first && prefix.isNotEmpty()) {
                    val prefixBlock = lowerBlock(CoreBlock(prefix, current.span))
                    CoreBlockExpr(
                        CoreBlock(
                            prefixBlock.stmts + CoreExprStmt(lowerExpr(branch.cond), branch.cond.span),
                            current.span,
                        ),
                        branch.cond.type,
                        branch.cond.span,
                    )
                } else {
                    lowerExpr(branch.cond)
                }
                branches += CoreBranch(cond, lowerBlock(branch.block), branch.span)
                first = false
            }
            elseBlock = nested.elseBlock?.let(::lowerBlock)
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
