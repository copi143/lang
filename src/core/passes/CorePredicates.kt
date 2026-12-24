package lumos.core.passes

import lumos.ast.core.*

/**
 * 跨 pass 共用的结构谓词(从各 pass 里逐字重复的匿名 CoreWalk 收敛出来):
 * 同一段遍历写多遍,各自演化就会各自腐化——`hasLambda` 曾在 Versionize 的
 * decideTrusted 与 flatCandidateIdxs 各写一份,v1 排除的注释只有一份提到
 * "与 flat 同纪律",另一份会悄无声息地掉队。
 */
internal fun CoreFunction.containsLambda(): Boolean {
    var found = false
    object : CoreWalk() {
        override fun walkExpr(expr: CoreExpr) {
            if (expr is CoreLambdaExpr) found = true
            super.walkExpr(expr)
        }
    }.walkBlock(body)
    return found
}

/** 函数体内栈化绑定（stackSlot）的名字集合。 */
internal fun stackNamesOf(fn: CoreFunction): Set<String> {
    val names = mutableSetOf<String>()
    object : CoreWalk() {
        override fun walkStmt(stmt: CoreStmt) {
            if (stmt is CoreBindStmt && stmt.stackSlot) names += stmt.name
            super.walkStmt(stmt)
        }
    }.walkBlock(fn.body)
    return names
}

/** 程序中下一个可用的 lambda 帧 id（函数帧与现有 lambda 帧的最大值 + 1）。 */
internal fun firstAvailableFrameId(program: CoreProgram): Int {
    var max = -1
    for (fn in program.functions) max = maxOf(max, fn.frameId)
    object : CoreWalk() {
        override fun walkExpr(expr: CoreExpr) {
            if (expr is CoreLambdaExpr) max = maxOf(max, expr.frameId)
            super.walkExpr(expr)
        }
    }.also { walker -> program.functions.forEach { walker.walkBlock(it.body) } }
    return max + 1
}
