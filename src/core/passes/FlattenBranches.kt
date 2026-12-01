package lumos.core.passes

import lumos.ast.core.*

/**
 * 把嵌套的多分支链合并成扁平的 CoreMultiBranch。
 *
 * `Desugar` / `LowerIf` 已经保证 `if` 使用 `CoreMultiBranch`；这里只做结构扁平化：
 *
 *   MultiBranch([c1 -> a], else = { MultiBranch([c2 -> b], else = c) })
 *   -> MultiBranch([c1 -> a, c2 -> b], else = c)
 */
class FlattenBranches(program: CoreProgram) : CoreRewrite(program) {
    override fun rewriteStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreMultiBranch -> listOf(flatten(stmt))
        else -> super.rewriteStmt(stmt)
    }

    private fun flatten(stmt: CoreMultiBranch): CoreMultiBranch {
        val branches = mutableListOf<CoreBranch>()
        for (branch in stmt.branches) {
            branches += CoreBranch(
                rewriteExpr(branch.cond).second,
                rewriteBlock(branch.block),
                branch.span,
            )
        }

        var elseBlock: CoreBlock? = stmt.elseBlock?.let(::rewriteBlock)
        while (true) {
            val current = elseBlock ?: break
            val nested = current.stmts.lastOrNull() as? CoreMultiBranch ?: break
            if (nested.branches.isEmpty()) break

            // else 块中位于嵌套多分支之前的语句，只在首次进入该 else 时执行一次。
            val prefix = current.stmts.dropLast(1)
            // 如果前缀声明了用户可见的绑定，扁平化会把它的作用域缩进条件块，
            // 导致后续分支无法引用；此时保留嵌套结构。生成名含 '$'，源码标识符不允许。
            if (prefix.any { it is CoreBindStmt && !isCompilerGeneratedName(it.name) }) break

            var first = true
            for (branch in nested.branches) {
                val cond = if (first && prefix.isNotEmpty()) {
                    val prefixBlock = rewriteBlock(CoreBlock(prefix, current.span))
                    CoreBlockExpr(
                        CoreBlock(
                            prefixBlock.stmts + CoreExprStmt(rewriteExpr(branch.cond).second, branch.cond.span),
                            current.span,
                        ),
                        branch.cond.type,
                        branch.cond.span,
                    )
                } else {
                    rewriteExpr(branch.cond).second
                }
                branches += CoreBranch(cond, rewriteBlock(branch.block), branch.span)
                first = false
            }
            elseBlock = nested.elseBlock?.let(::rewriteBlock)
        }

        return CoreMultiBranch(branches, elseBlock, stmt.span)
    }
}
