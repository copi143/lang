package lumos.core.passes

import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.recast.core.CoreRewriteRule
import lumos.recast.core.VerifiedCoreRules

/**
 * 单态化后的局部等价重写。只做一次自底向上遍历，不在首版引入不动点或跨函数改写。
 * 输入/输出均保持 CoreForm.Monomorphic，后续分析全部消费改写后的新树。
 */
internal class RecastOptimize(
    program: CoreProgram,
    private val rules: List<CoreRewriteRule> = VerifiedCoreRules.load(),
) : CoreRewrite(program) {
    private var changed = false

    override fun lower(): CoreProgram {
        if (!hasCandidate()) return program
        changed = false
        val lowered = super.lower()
        if (!changed) return program
        val originals = program.functions.associateBy(CoreFunction::name)
        return lowered.copy(
            functions = lowered.functions.map { function ->
                val original = originals[function.name]
                when {
                    function.checkedArithmetic -> checkNotNull(original)
                    original != null && original.body == function.body -> original
                    else -> function
                }
            },
        )
    }

    /** 先用无副作用匹配器探测；无候选时不为 CoreRewrite 的防御性重建分配任何节点。 */
    private fun hasCandidate(): Boolean {
        if (rules.isEmpty()) return false
        var found = false
        val walker = object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (!found && rules.any { rule -> rule.rewrite(expr) != null }) found = true
                super.walkExpr(expr)
            }
        }
        for (function in program.functions) {
            if (function.checkedArithmetic) continue
            if (found) break
            walker.walkBlock(function.body)
        }
        return found
    }

    override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> {
        val (pre, lowered) = super.rewriteExpr(expr)
        val replacement = rules.firstNotNullOfOrNull { rule -> rule.rewrite(lowered) }
        if (replacement != null) changed = true
        return pre to (replacement ?: lowered)
    }
}
