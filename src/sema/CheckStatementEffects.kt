package lumos.sema

import lumos.shared.diag.Diag
import lumos.shared.diag.Span
import lumos.standard.ast.*
import java.util.IdentityHashMap

/** noteActEffect 记录的可观察效果；Atomic 另存读写类别与同目标读改写识别键。 */
internal enum class StatementEffectKind { Generic, AtomicRead, AtomicWrite, AtomicRmw }

internal data class StatementEffectEvent(
    val span: Span,
    val kind: StatementEffectKind,
    val atomicPlace: Any? = null,
    /** 产生效果的 AST 站点；用于重复检查幂等和线性数据流验证。 */
    val site: Any? = null,
)

internal class StatementEffectFrame(
    val span: Span,
    val eligible: Boolean,
    val report: Boolean,
    val pipelineRoot: Any?,
) {
    val events = mutableListOf<StatementEffectEvent>()
    var diagnosed = false
    var nonLinear = false
}

internal fun Check.recordStatementEffect(
    span: Span,
    kind: StatementEffectKind = StatementEffectKind.Generic,
    atomicPlace: Any? = null,
    site: Any? = null,
) {
    val frame = statementEffectFrames.lastOrNull() ?: return
    // Check 的少数定位路径会重查同一节点；同一站点的同类效果只记录一次。
    // 读/写类别不同，故 volatile 复合赋值的一对真实访问不会被合并。
    if (site != null && frame.events.any { it.site === site && it.kind == kind }) return
    frame.events += StatementEffectEvent(span, kind, atomicPlace, site)
}

/**
 * 每条顺序语句独立结算效果。嵌套语句压入新帧，其效果不重复计入外层；
 * match 臂、lambda 尾部和 or 右侧也通过该边界获得各自的路径语义。
 */
internal fun <T> Check.withStatementEffects(
    span: Span,
    report: Boolean = true,
    pipelineRoot: Any? = null,
    block: () -> T,
): T {
    val frame = StatementEffectFrame(span, actEffectsLegal, report, pipelineRoot)
    statementEffectFrames += frame
    try {
        return block()
    } finally {
        check(statementEffectFrames.removeAt(statementEffectFrames.lastIndex) === frame)
        finishStatementEffects(frame)
    }
}

private fun Check.finishStatementEffects(frame: StatementEffectFrame) {
    if (!frame.report || !frame.eligible || frame.events.size < 2) return
    val atomicReadModifyWrite = hasAtomicReadModifyWrite(frame.events)
    // Atomic 风险不能被 sibling/short-circuit 的优先诊断或管道豁免吞掉。
    if (frame.diagnosed && !atomicReadModifyWrite) return
    val diag = when {
        atomicReadModifyWrite -> Diag.StatementEffect
        frame.nonLinear -> Diag.StatementEffect
        isLinearPipeline(frame.pipelineRoot, frame.events) -> Diag.PipelineEffect
        else -> Diag.StatementEffect
    }
    val message = when {
        atomicReadModifyWrite ->
            "同一语句对同一 Atomic 目标执行了读取和写入（共 ${frame.events.size} 个副作用）；" +
                "读—修改—写不是一个原子 RMW，请用 fetch_add/fetch_sub 或拆成两个语句"

        diag == Diag.PipelineEffect ->
            "线性管道包含 ${frame.events.size} 个副作用；可拆成多个语句，或用 --lint pipeline-effect 调整此豁免"

        else ->
            "同一语句包含 ${frame.events.size} 个副作用，建议一个语句最多一个副作用：先 val 绑定再组合"
    }
    val key = "${currentFileKey ?: ""}:${frame.span}:${diag.code}"
    if (statementEffectWarned.add(key)) reportDiag(diag, frame.span, message)
}

private fun hasAtomicReadModifyWrite(events: List<StatementEffectEvent>): Boolean {
    val reads = events.filter { it.kind == StatementEffectKind.AtomicRead && it.atomicPlace != null }
    val writes = events.filter { it.kind == StatementEffectKind.AtomicWrite && it.atomicPlace != null }
    return reads.any { read -> writes.any { write -> read.atomicPlace === write.atomicPlace } }
}

/**
 * 直接调用链只是候选；所有效果站点还必须构成 AST 祖先链。
 * 因而 print(str(read())) 是管道，而多实参、数组元素和二元两侧并列不是。
 */
private fun isLinearPipeline(root: Any?, events: List<StatementEffectEvent>): Boolean {
    if (root == null || events.any { it.site == null }) return false
    val sites = events.map { it.site!! }
    val unique = IdentityHashMap<Any, Unit>()
    sites.forEach { unique[it] = Unit }
    if (unique.size != sites.size) return false

    val parents = IdentityHashMap<Any, Any?>()
    val visited = IdentityHashMap<Any, Unit>()
    parents[root] = null
    fun visit(node: Any) {
        if (visited.put(node, Unit) != null) return
        for (child in childrenOf(node)) {
            if (!parents.containsKey(child)) parents[child] = node
            visit(child)
        }
    }
    visit(root)
    if (sites.any { !parents.containsKey(it) }) return false

    fun isAncestor(ancestor: Any, node: Any): Boolean {
        var current: Any? = node
        while (current != null) {
            if (current === ancestor) return true
            current = parents[current]
        }
        return false
    }
    return sites.all { a ->
        sites.all { b -> isAncestor(a, b) || isAncestor(b, a) }
    }
}

private fun childrenOf(node: Any): List<Any> = when (node) {
    is Block -> node.stmts
    is BindStmt -> listOf(node.value)
    is AssignStmt -> listOf(node.target, node.value)
    is ExprStmt -> listOf(node.expr)

    is TupleLValue -> node.targets
    is FieldLValue -> listOf(node.receiver)
    is IndexLValue -> listOf(node.receiver, node.index)
    is DerefLValue -> listOf(node.expr)

    is TupleExpr -> node.elements.map { it.expr }
    is NamedArgExpr -> listOf(node.value)
    is MutNewExpr -> listOf(node.value)
    is GroupExpr -> listOf(node.inner)
    is ResultExpr -> node.args
    is WrapExpr -> listOf(node.inner)
    is UnaryMinus -> listOf(node.inner)
    is NotExpr -> listOf(node.inner)
    is CastExpr -> listOf(node.inner)
    is BinaryExpr -> listOf(node.left, node.right)
    is FieldExpr -> listOf(node.receiver)
    is IndexExpr -> listOf(node.receiver, node.index)
    is DerefExpr -> listOf(node.receiver)
    is CallExpr -> listOf(node.callee) + node.args
    is NewExpr -> node.fields.map { it.second }
    is ArrayLit -> node.elements
    is MapLit -> node.entries.flatMap { listOf(it.first, it.second) }
    is GlobalPathExpr -> listOfNotNull(node.replacement)
    is BuiltinPathExpr -> listOfNotNull(node.replacement)
    is MatchExpr -> buildList {
        add(node.scrutinee)
        node.arms.forEach { arm ->
            arm.guard?.let(::add)
            add(arm.result)
        }
    }
    is OrChain -> listOf(node.head) + node.links.map { it.expr }
    is IfExpr -> buildList {
        add(node.cond)
        add(node.thenBlock)
        node.elseBlock?.let(::add)
    }
    is BlockExpr -> listOf(node.block)
    is FailExpr -> listOfNotNull(node.value)
    is LambdaExpr -> buildList {
        add(node.body)
        node.tailExpr?.let(::add)
    }
    is FnAddrExpr -> listOf(node.operand)
    is ReturnExpr -> listOfNotNull(node.value)
    is LeaveExpr -> listOfNotNull(node.value)
    is WhileExpr -> buildList {
        add(node.cond)
        node.invariant?.let(::add)
        add(node.body)
    }
    is ForExpr -> buildList {
        add(node.start)
        node.end?.let(::add)
        add(node.body)
    }
    is PinExpr -> buildList {
        node.value?.let(::add)
        add(node.body)
        node.tailExpr?.let(::add)
    }
    is WithEnvExpr -> buildList {
        add(node.value)
        add(node.body)
        node.tailExpr?.let(::add)
    }
    else -> emptyList()
}

/** 赋值目标自身可能带写效果，不能仅因 RHS 是调用就当作纯数据流管道。 */
internal fun statementPipelineRoot(stmt: Stmt): Any? = when (stmt) {
    is BindStmt -> stmt.value.takeIf { pipelineExpression(it) }
    is ExprStmt -> stmt.takeIf { pipelineExpression(stmt.expr) }
    else -> null
}

internal fun pipelineRoot(expr: StandardExpr): StandardExpr? = expr.takeIf { pipelineExpression(it) }

internal fun pipelineExpression(expr: StandardExpr): Boolean = when (val inner = unwrapGroup(expr)) {
    is CallExpr -> unwrapGroup(inner.callee) !is CallExpr
    is CastExpr -> pipelineExpression(inner.inner)
    is WrapExpr -> pipelineExpression(inner.inner)
    is ReturnExpr -> inner.value?.let(::pipelineExpression) == true
    is LeaveExpr -> inner.value?.let(::pipelineExpression) == true
    is FailExpr -> inner.value?.let(::pipelineExpression) == true
    else -> false
}

/** Atomic 接收者的最佳努力同目标键；名字解析后同一绑定使用同一 Symbol。 */
internal fun atomicPlaceKey(expr: StandardExpr): Any? = when (val inner = unwrapGroup(expr)) {
    is NameExpr -> inner.symbol
    is CastExpr -> atomicPlaceKey(inner.inner)
    else -> null
}
