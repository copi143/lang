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
