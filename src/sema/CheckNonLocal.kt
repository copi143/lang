package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import java.util.IdentityHashMap
import kotlin.collections.*
import lumos.shared.identitySet

/**
 * 非局部退出的位置检查（从 CheckDecl 迁出的自封闭分析）。
 *
 * 跳出 lambda 帧的退出——return/fail 飞向具名函数、跨 lambda 的 leave、跨 lambda 的
 * break/continue——要求目标帧在跳转时刻存活：lambda 必须只在创建它的动态范围内被
 * 同步调用。实现上只接受两种位置：
 * 1. 直接作为具名高阶函数实参，且该形参在函数体内只被同步调用——不存储、不返回、
 *    不逃逸；原样转交给另一个具名函数的形参是可以的，条件是那个形参同样满足本条
 *    （[paramEscapes] 沿转交图判定，[EscapeScan] 收集每个形参的使用事实）；
 * 2. 绑定到局部 val（初值经内建 `lambda { … }` 值化），且该名字的每一处使用都是
 *    直接调用——在绑定所在帧的非 lambda 代码里，或在其间的嵌套 lambda 都处于
 *    安全位置时。
 * 其余位置一律拒绝，避免 lambda 被保存后跳到已失效的外层帧。类壳见 Check.kt。
 *
 * 三类退出对祖先链的要求不同：return/fail 飞向具名函数，途经的每个 lambda 帧都
 * 必须存活（parentSafe）；leave 与循环跳转的目标是某个外层 lambda / 循环，途经的
 * 每个 lambda 自身也带标记（[LambdaExpr.hasLambdaExit] / [LambdaExpr.forwardLoops]），
 * 各在自己的位置单独受检——目标更外层的 lambda 是否逃逸无关紧要（例如存下来的
 * 事件处理器内部有循环，循环里的回调跳转完全安全）。
 */

internal fun Check.validateNonLocalReturns(program: Program) {
    funDeclsByName = program.decls.filterIsInstance<FunDecl>().associateBy { it.name }
    escapeFacts.clear()
    paramEscapesMemo.clear()
    for (decl in program.decls) {
        diagnostics.pushFile(program.declFiles[decl])
        val savedFileKey = currentFileKey
        currentFileKey = program.declFiles[decl]
        try {
            if (decl is FunDecl) validateNonLocalExits(decl)
        } finally {
            currentFileKey = savedFileKey
            diagnostics.popFile()
        }
    }
}

/**
 * 一个函数体内的裁决：位置扫描先行（局部 val 的使用点可以晚于 lambda 出现，
 * 判定需要全量使用点），再按访问序逐个 lambda 检查——诊断顺序与旧的单遍下钻一致。
 */
internal fun Check.validateNonLocalExits(decl: FunDecl) {
    val scan = LambdaPositionScan(this, decl.body)
    for ((lambda, enclosing) in scan.lambdas) {
        val safePosition = scan.invokedSync(lambda)
        // return/fail 飞向具名函数：整条祖先链都必须存活（parentSafe）。
        val parentSafe = enclosing.all(scan::invokedSync)
        var reported = false
        fun reject(kind: String) {
            diagnostics.error(
                Category.Unimplemented,
                lambda.span,
                "带$kind 的 lambda 只能直接传给不会保存该回调的具名函数，或绑定到只被直接调用的局部 val",
            )
            if (reported) return
            reported = true
            // 绑定到局部 val 而这个名字另有逃逸性使用：点名那处使用（它才是原因所在）。
            val bind = scan.valBindOf(lambda) ?: return
            scan.firstEscapingUse(bind)?.let { use ->
                diagnostics.error(
                    Category.Unimplemented,
                    use.span,
                    "绑定到局部 val ${bind.name} 的 lambda 带$kind：这个名字只能被直接调用，且调用点须与绑定同帧，或位于同样不会逃逸的嵌套 lambda 内",
                )
            }
        }
        // leave / 循环跳转只依赖各自目标存活：只要本 lambda 被同步调用即可；
        // 中间 lambda 也会被标记并在各自位置单独检查。
        if (lambda.hasNonLocalExit && !(parentSafe && safePosition)) reject("非局部 return/fail")
        if (lambda.hasLambdaExit && !safePosition) reject("跨 lambda leave")
        if (lambda.forwardLoops.isNotEmpty() && !safePosition) reject("跨 lambda break/continue")
    }
}

/** lambda 表达式所处的位置：位置纪律的判定输入。 */
private sealed interface LambdaPos {
    /** 被调方的第 [index] 个实参；[decl] 为 null 表示被调方不是具名函数（内建 / 间接调用）。 */
    class Arg(val decl: FunDecl?, val index: Int) : LambdaPos

    /** 局部 val 绑定的直接初值（经内建 `lambda { … }` 值化）。 */
    class ValBind(val bind: BindStmt) : LambdaPos

    /** 其余位置：被存储、传给会保存它的被调方、参与运算、字面量立即调用…… */
    object Other : LambdaPos
}

/**
 * 一个函数体内的位置扫描。按 StandardExpr / Stmt / LValue 密封类穷尽分派（新增
 * 节点类型时编译器点名，不静默漏扫）：记录每个 lambda 的位置与词法祖先链（由外
 * 到内）、每个初值是 lambda 的局部 val，以及这些名字的全部使用点。内建
 * `lambda { … }`（恒等值化）与括号对位置透明；`run { … }` 是内联块（与外层同帧），
 * 不构成 lambda 链层。
 */
private class LambdaPositionScan(private val check: Check, root: Block) {
    /** 候选名字的一处使用：[directCall] 为真表示它是调用的被调方；[chain] 是使用点的 lambda 链。 */
    class Use(val span: Span, val directCall: Boolean, val chain: List<LambdaExpr>)

    /** 访问序的 lambda 及其词法祖先链（由外到内）。 */
    val lambdas = ArrayList<Pair<LambdaExpr, List<LambdaExpr>>>()

    private val posOf = IdentityHashMap<LambdaExpr, LambdaPos>()
    private val chain = ArrayList<LambdaExpr>()
    private val bindChains = IdentityHashMap<BindStmt, List<LambdaExpr>>()
    private val candidateSymbols = identitySet<LocalSymbol>()
    private val uses = IdentityHashMap<LocalSymbol, MutableList<Use>>()
    private val syncMemo = IdentityHashMap<LambdaExpr, Boolean>()
    private val evaluating = identitySet<LambdaExpr>()

    init {
        scanBlock(root)
    }

    /** lambda 是否只在创建它的动态范围内被同步调用（位置安全）；按 lambda 记忆化。 */
    fun invokedSync(lambda: LambdaExpr): Boolean {
        syncMemo[lambda]?.let { return it }
        // 依赖成环时保守判不安全（名字只能引用更早的绑定，正常不会发生）。
        if (!evaluating.add(lambda)) return false
        val safe = try {
            when (val pos = posOf[lambda] ?: return false) {
                is LambdaPos.Arg -> pos.decl != null && !check.paramEscapes(pos.decl, pos.index)
                is LambdaPos.ValBind -> firstEscapingUse(pos.bind) == null
                LambdaPos.Other -> false
            }
        } finally {
            evaluating.remove(lambda)
        }
        syncMemo[lambda] = safe
        return safe
    }

    /** lambda 是某个局部 val 的初值时返回该绑定。 */
    fun valBindOf(lambda: LambdaExpr): BindStmt? = (posOf[lambda] as? LambdaPos.ValBind)?.bind

    /**
     * 第一处会让绑定到 [bind] 的 lambda 逃逸的使用；没有则 null。安全的使用是
     * `f(…)` 且使用点与绑定同帧，或其间的嵌套 lambda 都同步调用。
     */
    fun firstEscapingUse(bind: BindStmt): Use? {
        val symbol = bind.symbol ?: return null
        val bindChain = bindChains.getValue(bind)
        return uses[symbol].orEmpty().firstOrNull { use ->
            val between = use.chain.drop(bindChain.size)
            !use.directCall ||
                !encloses(bindChain, use.chain) ||
                between.any { !invokedSync(it) }
        }
    }

    private fun encloses(outer: List<LambdaExpr>, inner: List<LambdaExpr>): Boolean =
        inner.size >= outer.size && outer.indices.all { outer[it] === inner[it] }

    private fun recordUse(symbol: Symbol?, directCall: Boolean, span: Span) {
        val local = symbol as? LocalSymbol ?: return
        // 候选名字的绑定先于它的任何使用出现（作用域自绑定起）。
        if (local !in candidateSymbols) return
        uses.getOrPut(local) { mutableListOf() } += Use(span, directCall, chain.toList())
    }

    private fun visitLambda(e: LambdaExpr, pos: LambdaPos) {
        posOf[e] = pos
        val enclosing = chain.toList()
        lambdas += e to enclosing
        if (pos is LambdaPos.ValBind) {
            bindChains[pos.bind] = enclosing
            pos.bind.symbol?.let { candidateSymbols += it }
        }
        chain.addLast(e)
        try {
            scanBlock(e.body)
            e.tailExpr?.let { scanExpr(it, LambdaPos.Other) }
        } finally {
            chain.removeLast()
        }
    }

    private fun scanBlock(block: Block) = block.stmts.forEach(::scanStmt)

    private fun scanStmt(stmt: Stmt) {
        when (stmt) {
            // 普通的 val 绑定：初值里的 lambda 字面量是「只被直接调用的局部 val」候选。
            is BindStmt -> scanExpr(
                stmt.value,
                if (stmt.names == null && stmt.kind == BindKind.Val) LambdaPos.ValBind(stmt) else LambdaPos.Other,
            )
            is AssertStmt -> scanExpr(stmt.cond, LambdaPos.Other)
            is AssignStmt -> {
                scanLValue(stmt.target)
                scanExpr(stmt.value, LambdaPos.Other)
            }

            is ExprStmt -> scanExpr(stmt.expr, LambdaPos.Other)
            is UnsupportedStmt, is DeclStmt -> Unit
        }
    }

    private fun scanLValue(lv: LValue) {
        when (lv) {
            is NameLValue -> recordUse(lv.symbol, directCall = false, lv.span)
            is TupleLValue -> lv.targets.forEach(::scanLValue)
            is FieldLValue -> scanLValue(lv.receiver)
            is IndexLValue -> {
                scanLValue(lv.receiver)
                scanExpr(lv.index, LambdaPos.Other)
            }

            is DerefLValue -> scanExpr(lv.expr, LambdaPos.Other)
        }
    }

    private fun scanExpr(e: StandardExpr, pos: LambdaPos) {
        val other = LambdaPos.Other
        when (e) {
            is LambdaExpr -> visitLambda(e, pos)
            is CallExpr -> scanCall(e, pos)
            // 括号透明。
            is GroupExpr -> scanExpr(e.inner, pos)
            is NameExpr -> recordUse(e.symbol, directCall = false, e.span)

            is ReturnExpr -> e.value?.let { scanExpr(it, other) }
            is LeaveExpr -> e.value?.let { scanExpr(it, other) }
            is FailExpr -> e.value?.let { scanExpr(it, other) }
            is BreakExpr, is ContinueExpr -> Unit

            is BinaryExpr -> {
                scanExpr(e.left, other)
                scanExpr(e.right, other)
            }
            is UnaryMinus -> scanExpr(e.inner, other)
            is NotExpr -> scanExpr(e.inner, other)
            is CastExpr -> scanExpr(e.inner, other)
            is WrapExpr -> scanExpr(e.inner, other)
            is FieldExpr -> scanExpr(e.receiver, other)
            is DerefExpr -> scanExpr(e.receiver, other)
            is IndexExpr -> {
                scanExpr(e.receiver, other)
                scanExpr(e.index, other)
            }
            is MutNewExpr -> scanExpr(e.value, other)
            is MapLit -> e.entries.forEach { (k, v) ->
                scanExpr(k, other)
                scanExpr(v, other)
            }
            is TupleExpr -> e.elements.forEach { scanExpr(it.expr, other) }
            is NamedArgExpr -> scanExpr(e.value, other)
            is NewExpr -> e.fields.forEach { scanExpr(it.second, other) }
            is ArrayLit -> e.elements.forEach { scanExpr(it, other) }
            is GlobalPathExpr -> e.replacement?.let { scanExpr(it, other) }
            is BuiltinPathExpr -> e.replacement?.let { scanExpr(it, other) }
            is ResultExpr -> e.args.forEach { scanExpr(it, other) }
            is MatchExpr -> {
                scanExpr(e.scrutinee, other)
                e.arms.forEach { arm ->
                    arm.guard?.let { scanExpr(it, other) }
                    scanExpr(arm.result, other)
                }
            }
            is OrChain -> {
                scanExpr(e.head, other)
                e.links.forEach { scanExpr(it.expr, other) }
            }
            is IfExpr -> {
                scanExpr(e.cond, other)
                scanBlock(e.thenBlock)
                e.elseBlock?.let(::scanBlock)
            }
            is WhileExpr -> {
                scanExpr(e.cond, other)
                e.invariant?.let { scanExpr(it, other) }
                scanBlock(e.body)
            }
            is ForExpr -> {
                scanExpr(e.start, other)
                e.end?.let { scanExpr(it, other) }
                scanBlock(e.body)
            }
            is BlockExpr -> scanBlock(e.block)
            is PinExpr -> {
                e.value?.let { scanExpr(it, other) }
                scanBlock(e.body)
            }
            is WithEnvExpr -> {
                scanExpr(e.value, other)
                scanBlock(e.body)
            }
            is FnAddrExpr -> scanExpr(e.operand, other)
            is IntLit, is FloatLit, is BoolLit, is TriboolLit, is CharLit, is StringLit, is UnsupportedExpr,
            is DslWordExpr -> Unit
        }
    }

    private fun isBuiltinCall(e: CallExpr, name: String): Boolean {
        val sym = (e.callee as? NameExpr)?.symbol
        return sym is BuiltinSymbol && sym.name == name
    }

    private fun scanCall(e: CallExpr, pos: LambdaPos) {
        // run { … }：内联块通道，体与外层同帧——不构成 lambda 链层，体内位置沿用本调用的位置。
        val inline = if (isBuiltinCall(e, "run")) e.args.singleOrNull() as? LambdaExpr else null
        if (inline != null) {
            scanBlock(inline.body)
            inline.tailExpr?.let { scanExpr(it, LambdaPos.Other) }
            return
        }
        // 内建 lambda { … }：恒等值化通道，实参 lambda 继承本调用所处的位置。
        if (isBuiltinCall(e, "lambda") && e.args.size == 1) {
            scanExpr(e.args[0], pos)
            return
        }
        val callee = unwrapGroup(e.callee)
        val decl = ((callee as? NameExpr)?.symbol as? FunSymbol)?.let { check.funDeclsByName[it.name] }
        if (callee is NameExpr) {
            // 被调方是名字：作为候选名字的「直接调用」使用。
            recordUse(callee.symbol, directCall = true, callee.span)
        } else {
            scanExpr(e.callee, LambdaPos.Other)
        }
        e.args.forEachIndexed { i, arg -> scanExpr(arg, LambdaPos.Arg(decl, i)) }
    }
}

/** 形参逃逸分析的一个结点:某函数的某个形参位(按函数名——与 [Check.funDeclsByName] 同键)。 */
internal data class ParamKey(val name: String, val index: Int)

/** 形参在函数体内的使用事实:[direct] = 有直接逃逸形态;[forwards] = 被原样转交过去的形参位。 */
internal class EscapeFacts(val direct: Boolean, val forwards: Set<ParamKey>)

/**
 * 该函数是否可能在返回后仍持有第 index 个形参——存储、返回、捕获、传给间接被调方,
 * 或转交给一个自己就会保存它的形参。
 *
 * 形参原样转交给另一个具名函数的形参是否安全,取决于接收形参自己是否逃逸:沿「转交图」
 * 求最小不动点——直接逃逸形态是起点,沿转交边传播。自递归 / 互递归的转交只要没有直接
 * 逃逸就判安全(按「在栈上成环即逃逸」判会把它们误拒)。按函数名 + 形参位记忆结论,
 * 转交图按需展开:只看从查询结点出发可达、尚无结论的部分。
 */
internal fun Check.paramEscapes(decl: FunDecl, index: Int): Boolean {
    if (decl.params.getOrNull(index)?.kind != BindKind.Val) return true
    val start = ParamKey(decl.name, index)
    paramEscapesMemo[start]?.let { return it }

    val reached = linkedSetOf<ParamKey>()
    val queue = ArrayDeque<ParamKey>()
    queue.addLast(start)
    while (queue.isNotEmpty()) {
        val key = queue.removeFirst()
        if (!reached.add(key)) continue
        escapeFacts.getOrPut(key) { escapeFactsOf(key) }.forwards.forEach { target ->
            if (target !in reached && target !in paramEscapesMemo) queue.addLast(target)
        }
    }

    // 起点:直接逃逸,或转交给一个已判定逃逸的外部结点;再沿转交边传播到不动点。
    val escaping = HashSet<ParamKey>()
    reached.forEach { key ->
        val facts = escapeFacts.getValue(key)
        if (facts.direct || facts.forwards.any { paramEscapesMemo[it] == true }) escaping += key
    }
    var changed = true
    while (changed) {
        changed = false
        for (key in reached) {
            if (key !in escaping && escapeFacts.getValue(key).forwards.any { it in escaping }) {
                escaping += key
                changed = true
            }
        }
    }
    reached.forEach { paramEscapesMemo[it] = it in escaping }
    return start in escaping
}

private fun Check.escapeFactsOf(key: ParamKey): EscapeFacts {
    val param = funDeclsByName[key.name]?.params?.getOrNull(key.index)
    // 非 val 形参(var 局部副本 / inout 写回)可能被重绑:按直接逃逸处理(保守)。
    if (param == null || param.kind != BindKind.Val) return EscapeFacts(direct = true, forwards = emptySet())
    val scan = EscapeScan(this, param.name)
    scan.scanBlock(funDeclsByName.getValue(key.name).body)
    return EscapeFacts(scan.escaped, scan.forwards)
}

/**
 * 形参转交的目标:被调方是具名函数且实参位与形参位一一对齐时返回其声明,否则 null
 * (间接被调、内建、实参数与形参数不符——都按逃逸处理)。检查后实参表已按形参序归位
 * (命名实参、UFCS 接收者、尾随 lambda),所以下标即形参位。
 */
private fun Check.forwardTarget(callee: StandardExpr, argCount: Int): FunDecl? {
    val sym = (callee as? NameExpr)?.symbol as? FunSymbol ?: return null
    val decl = funDeclsByName[sym.name] ?: return null
    return decl.takeIf { it.params.size == argCount }
}

/** 形参逃逸扫描:定位参数名在嵌套 lambda/赋值中的直接逃逸形态,并记下原样转交给具名函数的边。 */
private class EscapeScan(private val check: Check, private val paramName: String) {
    var escaped = false

    /** 形参作实参转交出去的 (被调函数名, 形参位)。 */
    val forwards = linkedSetOf<ParamKey>()
    private var paramDepth = 0

    private fun isParam(e: Expr): Boolean {
        val n = (e as? StandardExpr)?.let(::unwrapGroup) ?: return false
        return n is NameExpr && n.name == paramName && (n.symbol is ParamSymbol)
    }

    fun scanBlock(block: Block) {
        block.stmts.forEach(::scanStmt)
    }

    private fun scanStmt(stmt: Stmt) {
        if (escaped) return
        when (stmt) {
            is BindStmt -> if (containsParam(stmt.value)) escaped = true else scanExpr(stmt.value)
            is AssignStmt -> {
                if (containsParam(stmt.value)) escaped = true else scanExpr(stmt.value)
                scanLValue(stmt.target)
            }

            is ExprStmt -> scanExpr(stmt.expr)
            is AssertStmt -> if (containsParam(stmt.cond)) escaped = true else scanExpr(stmt.cond)
            is UnsupportedStmt, is DeclStmt -> Unit
        }
    }

    private fun scanLValue(lv: LValue) {
        if (escaped) return
        when (lv) {
            is NameLValue -> Unit
            is TupleLValue -> lv.targets.forEach(::scanLValue)
            is FieldLValue -> scanLValue(lv.receiver)
            is IndexLValue -> {
                scanLValue(lv.receiver)
                scanExpr(lv.index)
            }

            is DerefLValue -> scanExpr(lv.expr)
        }
    }

    /** 按 StandardExpr 密封类穷尽分派:新增节点类型时编译器点名,不静默放行。 */
    private fun scanExpr(expr: StandardExpr) {
        if (escaped) return
        when (expr) {
            is CallExpr -> {
                val callee = unwrapGroup(expr.callee)
                if (isParam(callee)) {
                    // 直接调用回调是安全用法。
                } else {
                    scanExpr(callee)
                }
                // 形参作实参:被调方是具名函数且实参位与形参位对齐时记一条转交边——是否
                // 逃逸取决于接收形参自己(paramEscapes 沿转交图判定);其余一律按逃逸。
                val forwardTo = check.forwardTarget(callee, expr.args.size)
                expr.args.forEachIndexed { i, arg ->
                    if (isParam(arg)) {
                        if (forwardTo == null) escaped = true else forwards += ParamKey(forwardTo.name, i)
                    } else {
                        scanExpr(arg)
                    }
                }
            }

            is FieldExpr -> if (isParam(expr.receiver)) escaped = true else scanExpr(expr.receiver)
            is IndexExpr -> {
                if (isParam(expr.receiver)) escaped = true else scanExpr(expr.receiver)
                scanExpr(expr.index)
            }

            is NewExpr -> expr.fields.forEach { (_, v) -> if (containsParam(v)) escaped = true else scanExpr(v) }
            is ArrayLit -> expr.elements.forEach { if (containsParam(it)) escaped = true else scanExpr(it) }
            is LambdaExpr -> if (containsParamBlock(expr.body) || expr.tailExpr?.let { containsParam(it) } == true) {
                escaped = true
            }

            is GroupExpr -> scanExpr(expr.inner)
            is WrapExpr -> scanExpr(expr.inner)
            is ResultExpr -> expr.args.forEach { if (containsParam(it)) escaped = true else scanExpr(it) }
            is UnaryMinus -> scanExpr(expr.inner)
            is CastExpr -> scanExpr(expr.inner)
            is BinaryExpr -> {
                if (containsParam(expr.left) || containsParam(expr.right)) escaped = true
                scanExpr(expr.left)
                scanExpr(expr.right)
            }

            is MatchExpr -> {
                if (containsParam(expr.scrutinee)) escaped = true
                scanExpr(expr.scrutinee)
                expr.arms.forEach { scanExpr(it.result) }
            }

            is OrChain -> {
                scanExpr(expr.head)
                expr.links.forEach { scanExpr(it.expr) }
            }

            is IfExpr -> {
                scanExpr(expr.cond)
                scanBlock(expr.thenBlock)
                expr.elseBlock?.let { scanBlock(it) }
            }

            is WhileExpr -> {
                scanExpr(expr.cond)
                expr.invariant?.let { scanExpr(it) }
                scanBlock(expr.body)
            }

            is ForExpr -> {
                scanExpr(expr.start)
                expr.end?.let { scanExpr(it) }
                scanBlock(expr.body)
            }

            is BlockExpr -> scanBlock(expr.block)
            is PinExpr -> {
                expr.value?.let { scanExpr(it) }
                scanBlock(expr.body)
            }
            is WithEnvExpr -> {
                scanExpr(expr.value)
                scanBlock(expr.body)
            }
            is FailExpr -> expr.value?.let { escapeIfUsed(it) }

            // 回调经返回值离开本函数,或进入表 / 元组 / 命名实参 / 身份盒 / 函数地址:逃逸。
            is ReturnExpr -> expr.value?.let { escapeIfUsed(it) }
            is LeaveExpr -> expr.value?.let { escapeIfUsed(it) }
            is MapLit -> expr.entries.forEach { (k, v) ->
                escapeIfUsed(k)
                escapeIfUsed(v)
            }
            is TupleExpr -> expr.elements.forEach { escapeIfUsed(it.expr) }
            is NamedArgExpr -> escapeIfUsed(expr.value)
            is MutNewExpr -> escapeIfUsed(expr.value)
            is FnAddrExpr -> escapeIfUsed(expr.operand)

            is NotExpr -> scanExpr(expr.inner)
            is DerefExpr -> if (isParam(expr.receiver)) escaped = true else scanExpr(expr.receiver)
            is GlobalPathExpr -> expr.replacement?.let { scanExpr(it) }
            is BuiltinPathExpr -> expr.replacement?.let { scanExpr(it) }
            is NameExpr -> if (isParam(expr)) escaped = true
            is BreakExpr, is ContinueExpr, is IntLit, is FloatLit, is BoolLit, is TriboolLit, is CharLit, is StringLit,
            is UnsupportedExpr, is DslWordExpr -> Unit
        }
    }

    /** 值位出现形参(直接调用以外的任何用法)即逃逸;否则继续向下扫描。 */
    private fun escapeIfUsed(expr: StandardExpr) {
        if (containsParam(expr)) escaped = true else scanExpr(expr)
    }

    private fun containsParamBlock(block: Block): Boolean {
        val old = escaped
        escaped = false
        val before = paramDepth
        paramDepth++
        scanBlock(block)
        val found = escaped
        paramDepth = before
        escaped = old
        return found
    }

    private fun containsParam(expr: StandardExpr): Boolean {
        val old = escaped
        escaped = false
        scanExpr(expr)
        val found = escaped
        escaped = old
        return found
    }
}
