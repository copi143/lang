package lumos.core.passes

import lumos.ast.core.*

/**
 * 结构化前向数据流的公共骨架（LenFlow / RegionEscapeFlow 及后续分析 pass
 * 共用）：Core 是结构化控制流，不需要 CFG——以下是各 pass 各自长出来后
 * 收敛出的共同件，也是逐个坑踩出来的纪律：
 *
 * - **循环不动点**：回边合并用调用方的 [merge]（交集 = must 事实，并集 =
 *   may 事实——方向由事实语义决定，搞反就是误证/漏检）；
 * - **不动点期间不落记录**（[recording] = false）：未收敛状态可能误证，
 *   调用点记录/逃逸诊断只在收敛后的记录遍落钉；
 * - **记录遍是同一条遍历的确定性复现**：入口状态即上一迭代起点，每个
 *   使用点看到的活性都是收敛值（CoreOwnershipLastUse 的循环内两遍法
 *   同理）；
 * - **break/continue 的中间态**无法静态并入退出状态——出口处置由调用方
 *   的 [loopExit] 按自己的保守方向表达（LenFlow 整体失效；may 语义并入
 *   "体内曾构"名字集）；
 * - [maxRounds] 是防御病态体的常数：**命中即 ICE**（不静默降级）——
 *   事实格有限且合并单调，正常函数体一二轮即收敛；走不完只有病态体
 *   （如十余层嵌套循环各带回边重绑），此时"用未收敛态当事实"两种方向
 *   都错（must 侧误证/may 侧漏检），宁肯拒绝编译并上报。
 *
 * 迁移等价由既有锁保证：TrustedFlowSafetyTest（LenFlow 十用例）与
 * MemRegionTest（RegionEscapeFlow 六例）在迁移前后必须全绿。
 */
abstract class StructuredFlow<F>(private val maxRounds: Int = 16) {

    /** >0 时调用点/逃逸位不落记录（不动点未收敛的状态可能误证）。 */
    private var silent = 0

    /** 记录遍开关：只有收敛后的记录遍才允许落诊断/记录调用点。 */
    protected val recording: Boolean get() = silent == 0

    protected abstract fun flowBlock(block: CoreBlock, f: F): F

    protected abstract fun flowExpr(expr: CoreExpr, f: F): F

    /**
     * 循环驱动：不动点（silent 期间只推进事实）+ 收敛后记录一遍。
     *
     * @param merge   回边/步进的合并（must 取交集，may 取并集）。
     * @param loopExit 出口事实处置（(头状态, 体出, 步进出) -> 退出态）；
     *                 break/continue 的保守化在此表达。
     */
    protected fun flowLoop(
        entry: F,
        cond: CoreExpr?,
        body: CoreBlock,
        step: CoreBlock?,
        merge: (F, F) -> F,
        loopExit: (header: F, bodyOut: F, stepOut: F) -> F,
    ): F {
        var header = entry
        silent++
        try {
            var round = 0
            while (true) {
                val bodyOut = flowBlock(body, header)
                val stepOut = step?.let { flowBlock(it, bodyOut) } ?: bodyOut
                val next = merge(merge(entry, bodyOut), stepOut)
                val converged = next == header
                header = next
                if (converged) break
                round++
                if (round > maxRounds) {
                    error(
                        "StructuredFlow: 不动点 $maxRounds 轮未收敛(事实格有限且合并单调," +
                            "正常函数体一二轮收敛;超限即病态体)——fail-closed 拒绝编译,请上报该形状",
                    )
                }
            }
        } finally {
            silent--
        }
        // 收敛后正式记录一遍（cond/body/step 内的调用点/逃逸位）。
        if (cond != null) flowExpr(cond, header)
        val bodyOut = flowBlock(body, header)
        val stepOut = step?.let { flowBlock(it, bodyOut) } ?: bodyOut
        return loopExit(header, bodyOut, stepOut)
    }

    /** 块内（含嵌套块）是否存在 break/continue。 */
    protected fun hasBreakOrContinue(block: CoreBlock): Boolean {
        var found = false
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBreakStmt || stmt is CoreContinueStmt) found = true
                super.walkStmt(stmt)
            }
        }.walkBlock(block)
        return found
    }
}