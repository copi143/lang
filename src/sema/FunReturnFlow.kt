package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import java.util.IdentityHashMap

/**
 * 跨函数的闭域返回值 / 错误集合分析（variant / bool / T or E / Result）。
 *
 * 在 `registerDecls` + `inferConstTypes` 完成之后、`checkDecls` 之前对程序内所有带函数体的
 * 非 ffi / 非 @runtime 函数运行最小不动点迭代：
 * - 不依赖函数声明顺序（前向调用、自递归、互递归均可收敛）；
 * - 追踪每个函数可能返回的变体成员子集（`ctor`），以及 `T or E` / `Result[T, E]` 的
 *   成功载荷变体子集（`okCtor`）与失败错误变体子集（`errCtor`）；
 * - 显式计入非局部 `return` / `fail`（lambda 体内）、`or fail` 与 `fun` 的自动失败传播
 *   （含 `as?`）；任何无法静态确定的路径一律保守扩到未知（null = 全集），绝不估小。
 */
internal class FunReturnSummary(
    /** 返回值的构造器子集（variant 成员 / bool / ok|err）；null 表示未知（全集）。 */
    val ctor: Domain.Ctor?,
    /** 返回 T or E / Result 且 T 为闭域时的 ok 载荷构造器子集；null 表示未知或非闭域。 */
    val okCtor: Domain.Ctor?,
    /** 返回 T or E / Result 且 E 为闭域时的 err 载荷构造器子集；null 表示未知或非闭域。 */
    val errCtor: Domain.Ctor?,
)

/** 单个可评估 Or 表达式的构造器 / ok / err 静态集合。 */
internal class OrEval(
    val ctor: Domain.Ctor?,
    val ok: Domain.Ctor?,
    val err: Domain.Ctor?,
)

private fun isClosedCtorType(ty: SemaType?): Boolean =
    ty is SemaType.Variant || ty == SemaType.Bool || ty == SemaType.Tribool || ty is SemaType.Or

private fun isSimpleClosedCtorType(ty: SemaType?): Boolean =
    ty is SemaType.Variant || ty == SemaType.Bool || ty == SemaType.Tribool

private fun unionCtor(a: Domain.Ctor?, b: Domain.Ctor?): Domain.Ctor? {
    if (a == null || b == null) return null
    val na = a.names ?: return null
    val nb = b.names ?: return null
    return Domain.Ctor(na + nb)
}

private fun sameCtor(a: Domain.Ctor?, b: Domain.Ctor?): Boolean = when {
    a === b -> true
    a == null || b == null -> false
    else -> a.names == b.names
}

/**
 * 全程序最小不动点：为每个返回闭域（variant / bool / T or E）的非 ffi 函数计算
 * [FunReturnSummary] 并写入 [Check.funReturnSummaries]。
 */
internal fun Check.computeFunReturnDomains(program: Program) {
    funReturnSummaries.clear()

    val savedFileKey = currentFileKey
    try {
        // 收集所有带体、非 ffi、非 @runtime 且返回闭域（不含泛型占位 Var）的函数声明。
        val targets = ArrayList<Pair<FunDecl, SemaType>>()
        val declSet = IdentityHashMap<FunDecl, SemaType>()
        for (d in program.decls) {
            if (d !is FunDecl || d.isFfi || d.isRuntime || !d.hasBody) continue
            val ret = d.semaReturnType ?: continue
            if (!isClosedCtorType(ret) || containsTypeVar(ret)) continue
            targets += d to ret
            declSet[d] = ret
        }
        if (targets.isEmpty()) return

        // 每个候选函数的当前迭代态：以空集为最小不动点起点。
        val ctorMap = IdentityHashMap<FunDecl, Domain.Ctor?>()
        val okMap = IdentityHashMap<FunDecl, Domain.Ctor?>()
        val errMap = IdentityHashMap<FunDecl, Domain.Ctor?>()
        val empty = Domain.Ctor(emptySet())
        for ((decl, ret) in targets) {
            ctorMap[decl] = empty
            if (ret is SemaType.Or) {
                okMap[decl] = if (isSimpleClosedCtorType(ret.ok)) empty else null
                errMap[decl] = if (isSimpleClosedCtorType(ret.err)) empty else null
            }
        }

        // 迭代求最小不动点（有限格，每步要么某集合严格增大，要么扩到 null）。
        var changed = true
        var iter = 0
        val maxIters = (targets.size * 8).coerceAtLeast(32)
        while (changed && iter < maxIters) {
            changed = false
            iter++
            for ((decl, ret) in targets) {
                currentFileKey = declFiles[decl]
                val next = analyzeFunDeclReturns(decl, ret, declSet, ctorMap, okMap, errMap)
                if (!sameCtor(ctorMap[decl], next.ctor)) {
                    ctorMap[decl] = next.ctor
                    changed = true
                }
                if (ret is SemaType.Or) {
                    if (isSimpleClosedCtorType(ret.ok) && !sameCtor(okMap[decl], next.okCtor)) {
                        okMap[decl] = next.okCtor
                        changed = true
                    }
                    if (isSimpleClosedCtorType(ret.err) && !sameCtor(errMap[decl], next.errCtor)) {
                        errMap[decl] = next.errCtor
                        changed = true
                    }
                }
            }
        }

        // 落盘结果：无限递归/空体（仍为空集）按未知处理，避免非 Or 函数误报全臂不可达；
        // 对 Or 函数，空 okCtor（恒 fail）或空 errCtor（恒 ok）保留空集以反映真实可达性。
        for ((decl, ret) in targets) {
            val c = ctorMap[decl]
            val cNames = c?.names
            if (cNames != null && cNames.isEmpty()) {
                // 函数从未正常 return 或 fail（无限递归 / 残缺体）：保守不给摘要。
                continue
            }
            val fullC = fullDomain(ret) as? Domain.Ctor
            val finalCtor = c?.names?.let { ns ->
                val clamped = fullC?.names?.let { ns intersect it } ?: ns
                Domain.Ctor(clamped)
            }
            val finalOk = if (ret is SemaType.Or && isSimpleClosedCtorType(ret.ok)) {
                val fullOk = fullDomain(ret.ok) as? Domain.Ctor
                okMap[decl]?.names?.let { ns -> Domain.Ctor(fullOk?.names?.let { ns intersect it } ?: ns) }
            } else null
            val finalErr = if (ret is SemaType.Or && isSimpleClosedCtorType(ret.err)) {
                val fullErr = fullDomain(ret.err) as? Domain.Ctor
                errMap[decl]?.names?.let { ns -> Domain.Ctor(fullErr?.names?.let { ns intersect it } ?: ns) }
            } else null
            if (finalCtor != null || finalOk != null || finalErr != null) {
                funReturnSummaries[decl] = FunReturnSummary(finalCtor, finalOk, finalErr)
            }
        }
    } finally {
        currentFileKey = savedFileKey
    }
}

private fun containsTypeVar(t: SemaType): Boolean = when (t) {
    is SemaType.Var -> true
    is SemaType.Or -> containsTypeVar(t.ok) || containsTypeVar(t.err)
    is SemaType.Array -> containsTypeVar(t.elem)
    is SemaType.Mut -> containsTypeVar(t.elem)
    is SemaType.Ptr -> containsTypeVar(t.elem)
    is SemaType.Addr -> containsTypeVar(t.elem)
    is SemaType.Fun -> t.params.any(::containsTypeVar) || containsTypeVar(t.ret)
    else -> false
}

/** 扫描单个函数体，结合当前全局迭代态计算该函数的新返回摘要。 */
private fun Check.analyzeFunDeclReturns(
    decl: FunDecl,
    ret: SemaType,
    declSet: IdentityHashMap<FunDecl, SemaType>,
    ctorMap: IdentityHashMap<FunDecl, Domain.Ctor?>,
    okMap: IdentityHashMap<FunDecl, Domain.Ctor?>,
    errMap: IdentityHashMap<FunDecl, Domain.Ctor?>,
): FunReturnSummary {
    val retOr = ret as? SemaType.Or
    val autoFailEnabled =
        decl.color == Color.Fun && decl.annotations.none { it.name == "noautofail" } && retOr != null

    // 第一步：统计函数内所有局部绑定名（防遮蔽）与可能经 rw / pin / 解构改写的名字。
    val bindCounts = HashMap<String, Int>()
    val paramNames = HashSet<String>()
    for (p in decl.params) {
        paramNames += p.name
        bindCounts[p.name] = (bindCounts[p.name] ?: 0) + 1
    }
    for (dep in decl.envDeps) dep.bindName?.let {
        paramNames += it
        bindCounts[it] = (bindCounts[it] ?: 0) + 1
    }
    val localExprs = HashMap<String, MutableList<StandardExpr>>()
    val taintedLocals = HashSet<String>(paramNames)

    fun notePatternNames(p: Pattern) {
        when (p) {
            is Pattern.Name -> {
                if (p.inner == null && p.name !in variants) {
                    bindCounts[p.name] = (bindCounts[p.name] ?: 0) + 1
                    taintedLocals += p.name
                }
                p.inner?.let(::notePatternNames)
            }
            is Pattern.Result -> notePatternNames(p.inner)
            is Pattern.Struct -> p.fields.forEach { notePatternNames(it.second) }
            is Pattern.Tuple -> p.elements.forEach(::notePatternNames)
            is Pattern.Or -> p.alternatives.forEach(::notePatternNames)
            else -> Unit
        }
    }

    val collector = object {
        fun walkBlock(b: Block) = b.stmts.forEach(::walkStmt)
        fun walkStmt(s: Stmt) {
            when (s) {
                is BindStmt -> {
                    if (s.names != null) {
                        s.names.forEach(::notePatternNames)
                    } else {
                        bindCounts[s.name] = (bindCounts[s.name] ?: 0) + 1
                        localExprs.getOrPut(s.name) { ArrayList() }.add(s.value)
                    }
                    walkExpr(s.value)
                }
                is AssignStmt -> {
                    when (val t = s.target) {
                        is NameLValue -> {
                            if (s.op != null) taintedLocals += t.name
                            else localExprs.getOrPut(t.name) { ArrayList() }.add(s.value)
                        }
                        is TupleLValue -> t.targets.forEach {
                            if (it is NameLValue) taintedLocals += it.name
                        }
                        is IndexLValue -> walkExpr(t.index)
                        is DerefLValue -> walkExpr(t.expr)
                        is FieldLValue -> Unit
                    }
                    walkExpr(s.value)
                }
                is ExprStmt -> walkExpr(s.expr)
                is AssertStmt -> walkExpr(s.cond)
                is UnsupportedStmt, is DeclStmt -> Unit
            }
        }
        fun walkExpr(e: StandardExpr) {
            when (e) {
                is GroupExpr -> walkExpr(e.inner)
                is UnaryMinus -> walkExpr(e.inner)
                is NotExpr -> walkExpr(e.inner)
                is CastExpr -> walkExpr(e.inner)
                is FieldExpr -> walkExpr(e.receiver)
                is DerefExpr -> walkExpr(e.receiver)
                is MutNewExpr -> walkExpr(e.value)
                is WrapExpr -> walkExpr(e.inner)
                is FnAddrExpr -> walkExpr(e.operand)
                is NamedArgExpr -> walkExpr(e.value)
                is BinaryExpr -> { walkExpr(e.left); walkExpr(e.right) }
                is IndexExpr -> { walkExpr(e.receiver); walkExpr(e.index) }
                is OrChain -> {
                    walkExpr(e.head)
                    e.links.forEach { walkExpr(it.expr) }
                }
                is ArrayLit -> e.elements.forEach(::walkExpr)
                is TupleExpr -> e.elements.forEach { walkExpr(it.expr) }
                is NewExpr -> e.fields.forEach { walkExpr(it.second) }
                is MapLit -> e.entries.forEach { (k, v) -> walkExpr(k); walkExpr(v) }
                is ResultExpr -> e.args.forEach(::walkExpr)
                is ReturnExpr -> e.value?.let(::walkExpr)
                is LeaveExpr -> e.value?.let(::walkExpr)
                is FailExpr -> e.value?.let(::walkExpr)
                is BlockExpr -> walkBlock(e.block)
                is PinExpr -> {
                    taintedLocals += e.name
                    walkBlock(e.body)
                }
                is WithEnvExpr -> {
                    walkExpr(e.value)
                    walkBlock(e.body)
                }
                is IfExpr -> {
                    walkExpr(e.cond)
                    walkBlock(e.thenBlock)
                    e.elseBlock?.let(::walkBlock)
                }
                is WhileExpr -> { walkExpr(e.cond); e.invariant?.let(::walkExpr); walkBlock(e.body) }
                is ForExpr -> {
                    bindCounts[e.name] = (bindCounts[e.name] ?: 0) + 1
                    taintedLocals += e.name
                    walkExpr(e.start)
                    e.end?.let(::walkExpr)
                    walkBlock(e.body)
                }
                is MatchExpr -> {
                    walkExpr(e.scrutinee)
                    for (arm in e.arms) {
                        notePatternNames(arm.pattern)
                        arm.guard?.let(::walkExpr)
                        walkExpr(arm.result)
                    }
                }
                is LambdaExpr -> {
                    e.params.forEach { (pn, _) ->
                        bindCounts[pn] = (bindCounts[pn] ?: 0) + 1
                        taintedLocals += pn
                    }
                    walkBlock(e.body)
                    e.tailExpr?.let(::walkExpr)
                }
                is CallExpr -> {
                    walkExpr(e.callee)
                    e.args.forEach(::walkExpr)
                    // 凡传给可能含 rw 形参函数的裸名实参一律标脏（保守）。
                    val calleeSym = resolveStaticCallee(e.callee)
                    val mayWrite = when (calleeSym) {
                        is BuiltinSymbol -> false
                        is FunSymbol -> calleeSym.paramKinds.any { it != BindKind.Val }
                        else -> true
                    }
                    if (mayWrite) {
                        (unwrapGroup(e.callee) as? FieldExpr)?.receiver?.let { r ->
                            (unwrapGroup(r) as? NameExpr)?.name?.let { taintedLocals += it }
                        }
                        for (a in e.args) {
                            val u = unwrapGroup(if (a is NamedArgExpr) a.value else a)
                            (u as? NameExpr)?.name?.let { taintedLocals += it }
                        }
                    }
                }
                else -> Unit
            }
        }
    }
    collector.walkBlock(decl.body)

    // 只有函数内唯一且未脏的局部名字才参与局部值域求不动点。
    val cleanLocals = localExprs.keys.filter { (bindCounts[it] ?: 0) == 1 && it !in taintedLocals }

    // 局部名字针对某目标类型的静态构造器集合（按需局部不动点，最多 2 轮即可收敛）。
    val lookupSummary: (FunDecl) -> FunReturnSummary? = { targetDecl ->
        if (targetDecl in declSet) FunReturnSummary(ctorMap[targetDecl], okMap[targetDecl], errMap[targetDecl]) else null
    }

    fun computeLocalCtor(targetTy: SemaType): Map<String, Domain.Ctor?> {
        if (!isSimpleClosedCtorType(targetTy)) return emptyMap()
        val m = HashMap<String, Domain.Ctor?>()
        // 把所有形参、脏局部与重名局部显式占坑为 null，防止被误当作同名变体成员构造器。
        for (n in taintedLocals) m[n] = null
        for ((n, c) in bindCounts) if (c > 1) m[n] = null
        if (cleanLocals.isEmpty()) return m
        val empty = Domain.Ctor(emptySet())
        for (n in cleanLocals) m[n] = empty
        var ch = true
        var k = 0
        while (ch && k < 16) {
            ch = false
            k++
            for (n in cleanLocals) {
                val cur = m[n] ?: continue
                var acc: Domain.Ctor? = empty
                for (rhs in localExprs.getValue(n)) {
                    val d = evalStaticCtor(rhs, targetTy, m, lookupSummary, 0)
                    acc = unionCtor(acc, d)
                    if (acc == null) break
                }
                if (!sameCtor(cur, acc)) {
                    m[n] = acc
                    ch = true
                }
            }
        }
        return m
    }

    val localForRet: Map<String, Domain.Ctor?> = when {
        isSimpleClosedCtorType(ret) -> computeLocalCtor(ret)
        else -> emptyMap()
    }
    val localForOk: Map<String, Domain.Ctor?> =
        if (ret is SemaType.Or && isSimpleClosedCtorType(ret.ok)) computeLocalCtor(ret.ok) else emptyMap()
    val localForErr: Map<String, Domain.Ctor?> =
        if (ret is SemaType.Or && isSimpleClosedCtorType(ret.err)) computeLocalCtor(ret.err) else emptyMap()

    // 局部 Result/Or 变量（val r = Result.ok(...) / val r = other() as Result）。
    val localOrs = HashMap<String, OrEval?>()
    if (ret is SemaType.Or && cleanLocals.isNotEmpty()) {
        val emptyOr = OrEval(
            Domain.Ctor(emptySet()),
            if (isSimpleClosedCtorType(ret.ok)) Domain.Ctor(emptySet()) else null,
            if (isSimpleClosedCtorType(ret.err)) Domain.Ctor(emptySet()) else null,
        )
        for (n in cleanLocals) localOrs[n] = emptyOr
        var ch = true
        var k = 0
        while (ch && k < 12) {
            ch = false
            k++
            for (n in cleanLocals) {
                val cur = localOrs[n] ?: continue
                var cAcc: Domain.Ctor? = Domain.Ctor(emptySet())
                var oAcc: Domain.Ctor? = if (isSimpleClosedCtorType(ret.ok)) Domain.Ctor(emptySet()) else null
                var eAcc: Domain.Ctor? = if (isSimpleClosedCtorType(ret.err)) Domain.Ctor(emptySet()) else null
                for (rhs in localExprs.getValue(n)) {
                    val ev = evalStaticOr(rhs, ret, localForOk, localForErr, localOrs, lookupSummary, 0)
                    if (ev == null) {
                        cAcc = null; oAcc = null; eAcc = null; break
                    }
                    cAcc = unionCtor(cAcc, ev.ctor)
                    if (isSimpleClosedCtorType(ret.ok)) oAcc = unionCtor(oAcc, ev.ok)
                    if (isSimpleClosedCtorType(ret.err)) eAcc = unionCtor(eAcc, ev.err)
                }
                val nextEv = if (cAcc == null && oAcc == null && eAcc == null) null else OrEval(cAcc, oAcc, eAcc)
                val diff = if (nextEv == null) true
                else !sameCtor(cur.ctor, nextEv.ctor) || !sameCtor(cur.ok, nextEv.ok) || !sameCtor(cur.err, nextEv.err)
                if (diff) {
                    localOrs[n] = nextEv
                    ch = true
                }
            }
        }
    }

    var retCtor: Domain.Ctor? = Domain.Ctor(emptySet())
    var retOk: Domain.Ctor? = if (ret is SemaType.Or && isSimpleClosedCtorType(ret.ok)) Domain.Ctor(emptySet()) else null
    var retErr: Domain.Ctor? = if (ret is SemaType.Or && isSimpleClosedCtorType(ret.err)) Domain.Ctor(emptySet()) else null

    fun addRetCtor(d: Domain.Ctor?) { retCtor = unionCtor(retCtor, d) }
    fun addRetOk(d: Domain.Ctor?) { if (ret is SemaType.Or && isSimpleClosedCtorType(ret.ok)) retOk = unionCtor(retOk, d) }
    fun addRetErr(d: Domain.Ctor?) { if (ret is SemaType.Or && isSimpleClosedCtorType(ret.err)) retErr = unionCtor(retErr, d) }
    fun addOrExit(ev: OrEval?) {
        if (ev == null) {
            retCtor = null; retOk = null; retErr = null
        } else {
            addRetCtor(ev.ctor)
            addRetOk(ev.ok)
            addRetErr(ev.err)
        }
    }
    fun addFailFromOr(ev: OrEval?) {
        if (ev == null) {
            addRetCtor(Domain.Ctor(setOf("err")))
            retErr = null
        } else {
            val canFail = ev.ctor == null || ev.ctor.names == null || "err" in ev.ctor.names
            if (canFail) {
                addRetCtor(Domain.Ctor(setOf("err")))
                addRetErr(ev.err)
            }
        }
    }

    // 第二步：遍历函数体（含嵌套 lambda 中的非局部 return/fail），汇总全部出口与自动失败传播。
    val exitWalker = object {
        fun walkBlock(b: Block, inLambda: Boolean) = b.stmts.forEach { walkStmt(it, inLambda) }
        fun walkStmt(s: Stmt, inLambda: Boolean) {
            when (s) {
                is BindStmt -> walkExpr(s.value, inLambda, caught = false)
                is AssignStmt -> {
                    if (s.target is IndexLValue) walkExpr(s.target.index, inLambda, caught = false)
                    else if (s.target is DerefLValue) walkExpr(s.target.expr, inLambda, caught = false)
                    walkExpr(s.value, inLambda, caught = false)
                }
                is ExprStmt -> walkExpr(s.expr, inLambda, caught = false)
                is AssertStmt -> walkExpr(s.cond, inLambda, caught = false)
                is UnsupportedStmt, is DeclStmt -> Unit
            }
        }

        fun walkExpr(e: StandardExpr, inLambda: Boolean, caught: Boolean) {
            when (e) {
                is GroupExpr -> walkExpr(e.inner, inLambda, caught)
                is WrapExpr -> walkExpr(e.inner, inLambda, caught = true)
                is ReturnExpr -> {
                    val v = e.value
                    if (v != null) {
                        walkExpr(v, inLambda, caught = false)
                        if (ret is SemaType.Or) {
                            // return x 在 T or E 函数里可能是返回 Or/Result，也可能是返回 T（自动包成 ok）。
                            val asOr = evalStaticOr(v, ret, localForOk, localForErr, localOrs, lookupSummary, 0)
                            if (asOr != null) {
                                addOrExit(asOr)
                            } else {
                                // 可能是 T（非 Or）；若不能确定是否可能是 Result/Or 表达式，须保守。
                                val okD = if (isSimpleClosedCtorType(ret.ok)) {
                                    evalStaticCtor(v, ret.ok, localForOk, lookupSummary, 0)
                                } else null
                                if (okD != null) {
                                    addRetCtor(Domain.Ctor(setOf("ok")))
                                    addRetOk(okD)
                                } else if (!couldBeOrExpr(v, ret)) {
                                    addRetCtor(Domain.Ctor(setOf("ok")))
                                    if (isSimpleClosedCtorType(ret.ok)) retOk = null
                                } else {
                                    addOrExit(null)
                                }
                            }
                        } else {
                            addRetCtor(evalStaticCtor(v, ret, localForRet, lookupSummary, 0))
                        }
                    }
                }
                is FailExpr -> {
                    val v = e.value
                    if (v != null) {
                        walkExpr(v, inLambda, caught = false)
                        if (ret is SemaType.Or) {
                            addRetCtor(Domain.Ctor(setOf("err")))
                            if (isSimpleClosedCtorType(ret.err)) {
                                addRetErr(evalStaticCtor(v, ret.err, localForErr, lookupSummary, 0))
                            }
                        }
                    }
                }
                is OrChain -> {
                    // 链首的失败交给处理链。逐环推进:未收束的环把自己的错误继续向右传(其中的调用
                    // 已被链接住,不参与自动失败传播),它的值是下一环的「到此为止的链值」;收束环的值
                    // 就是链的结果(其中的调用照常参与自动传播)。`… or fail` 把到此为止的链值的失败集
                    // 并入当前函数(其 ok 类型可与当前函数不同)。链收束后的环不可达,不走。
                    walkExpr(e.head, inLambda, caught = true)
                    var stage: StandardExpr = e.head
                    for (link in e.links) {
                        val le = link.expr
                        if (le is FailExpr && le.value == null) {
                            if (ret is SemaType.Or) {
                                val soFar = evalStaticOr(
                                    stage, ret, localForOk, localForErr, localOrs, lookupSummary, 0, requireOkMatch = false,
                                )
                                addFailFromOr(soFar)
                            }
                            break
                        }
                        val closes = le.type !is SemaType.Or
                        walkExpr(le, inLambda, caught = !closes)
                        if (closes) break
                        stage = le
                    }
                }
                is CastExpr -> {
                    walkExpr(e.inner, inLambda, caught = false)
                    if (e.op == CastOp.AsQ && autoFailEnabled && !inLambda && !caught) {
                        // `x as? T` 返回 T or Overflow：未捕获时可能触发自动失败传播。
                        addFailFromOr(null)
                    }
                }
                is CallExpr -> {
                    // `run { ... }` 是内联块（不在 lambda 帧内，仍参与自动失败传播）。
                    val calleeU = unwrapGroup(e.callee)
                    val isRun = calleeU is NameExpr &&
                        (lookupQuiet(calleeU.name) as? BuiltinSymbol)?.name == "run" &&
                        e.args.size == 1 && e.args[0] is LambdaExpr
                    if (isRun) {
                        val lam = e.args[0] as LambdaExpr
                        walkBlock(lam.body, inLambda)
                        lam.tailExpr?.let { walkExpr(it, inLambda, caught = false) }
                        return
                    }
                    walkExpr(e.callee, inLambda, caught = false)
                    e.args.forEach { walkExpr(it, inLambda, caught = false) }
                    if (autoFailEnabled && !inLambda && !caught && retOr != null) {
                        checkAutoFailCall(e, retOr, lookupSummary, ::addFailFromOr)
                    }
                }
                is LambdaExpr -> {
                    // lambda 内的非局部 return/fail 属于外层具名函数；lambda 不参与自动失败传播。
                    walkBlock(e.body, inLambda = true)
                    e.tailExpr?.let { walkExpr(it, inLambda = true, caught = false) }
                }
                is BlockExpr -> walkBlock(e.block, inLambda)
                is PinExpr -> walkBlock(e.body, inLambda)
                is WithEnvExpr -> {
                    walkExpr(e.value, inLambda, caught = false)
                    walkBlock(e.body, inLambda)
                }
                is IfExpr -> {
                    walkExpr(e.cond, inLambda, caught = false)
                    walkBlock(e.thenBlock, inLambda)
                    e.elseBlock?.let { walkBlock(it, inLambda) }
                }
                is WhileExpr -> {
                    walkExpr(e.cond, inLambda, caught = false)
                    e.invariant?.let { walkExpr(it, inLambda, caught = false) }
                    walkBlock(e.body, inLambda)
                }
                is ForExpr -> {
                    walkExpr(e.start, inLambda, caught = false)
                    e.end?.let { walkExpr(it, inLambda, caught = false) }
                    walkBlock(e.body, inLambda)
                }
                is MatchExpr -> {
                    walkExpr(e.scrutinee, inLambda, caught = false)
                    for (arm in e.arms) {
                        arm.guard?.let { walkExpr(it, inLambda, caught = false) }
                        walkExpr(arm.result, inLambda, caught = false)
                    }
                }
                is UnaryMinus -> walkExpr(e.inner, inLambda, caught = false)
                is NotExpr -> walkExpr(e.inner, inLambda, caught = false)
                is FieldExpr -> walkExpr(e.receiver, inLambda, caught = false)
                is DerefExpr -> walkExpr(e.receiver, inLambda, caught = false)
                is MutNewExpr -> walkExpr(e.value, inLambda, caught = false)
                is FnAddrExpr -> walkExpr(e.operand, inLambda, caught = false)
                is NamedArgExpr -> walkExpr(e.value, inLambda, caught = false)
                is BinaryExpr -> {
                    walkExpr(e.left, inLambda, caught = false)
                    walkExpr(e.right, inLambda, caught = false)
                }
                is IndexExpr -> {
                    walkExpr(e.receiver, inLambda, caught = false)
                    walkExpr(e.index, inLambda, caught = false)
                }
                is ArrayLit -> e.elements.forEach { walkExpr(it, inLambda, caught = false) }
                is TupleExpr -> e.elements.forEach { walkExpr(it.expr, inLambda, caught = false) }
                is NewExpr -> e.fields.forEach { walkExpr(it.second, inLambda, caught = false) }
                is MapLit -> e.entries.forEach { (k, v) -> walkExpr(k, inLambda, false); walkExpr(v, inLambda, false) }
                is ResultExpr -> e.args.forEach { walkExpr(it, inLambda, caught = false) }
                is LeaveExpr -> e.value?.let { walkExpr(it, inLambda, caught = false) }
                else -> Unit
            }
        }
    }
    exitWalker.walkBlock(decl.body, inLambda = false)
    return FunReturnSummary(retCtor, retOk, retErr)
}

/** 判别表达式是否可能产出一个 Or/Result 值（用于区分 `return T` 与 `return Result`）。 */
private fun Check.couldBeOrExpr(e: StandardExpr, ret: SemaType.Or): Boolean = when (val u = unwrapGroup(e)) {
    is IntLit, is FloatLit, is StringLit, is CharLit, is BoolLit, is TriboolLit, is NewExpr, is TupleExpr, is ArrayLit, is MapLit,
    is BinaryExpr, is UnaryMinus, is NotExpr, is LambdaExpr, is FnAddrExpr -> false
    is ResultExpr, is WrapExpr -> true
    is CallExpr -> {
        val callee = unwrapGroup(u.callee)
        if (callee is FieldExpr && (callee.receiver as? NameExpr)?.name == "Result") true
        else {
            val sym = resolveStaticCallee(u.callee)
            when (sym) {
                is VariantSymbol, is BuiltinSymbol -> false
                is FunSymbol -> sym.type.ret is SemaType.Or
                else -> true
            }
        }
    }
    else -> true
}

/** 检查一次未被 or / as Result 包裹的调用是否可能触发自动失败传播。 */
private fun Check.checkAutoFailCall(
    call: CallExpr,
    ret: SemaType.Or,
    lookupSummary: (FunDecl) -> FunReturnSummary?,
    addFail: (OrEval?) -> Unit,
) {
    val callee = unwrapGroup(call.callee)
    // Result.ok / Result.err / 变体构造器绝不触发自动失败传播。
    if (callee is FieldExpr) {
        val rn = (unwrapGroup(callee.receiver) as? NameExpr)?.name
        if (rn == "Result") return
        if (rn != null && lookupQuiet(rn) is VariantTypeSymbol) return
    }
    val sym = resolveStaticCallee(call.callee)
    when (sym) {
        is BuiltinSymbol, is VariantSymbol -> return
        is FunSymbol -> {
            val fnRet = sym.type.ret as? SemaType.Or ?: return
            if (!sym.type.immediate || fnRet.err != ret.err) return
            val targetDecl = sym.decl as? FunDecl
            val summary = targetDecl?.let(lookupSummary)
            if (summary != null) addFail(OrEval(summary.ctor, summary.okCtor, summary.errCtor))
            else addFail(null)
        }
        else -> {
            // 泛型函数直呼：看其模板返回类型是否可能是 T or E。
            val gDecl = (callee as? NameExpr)?.name?.let { genericFuns[it] }
                ?: (callee as? FieldExpr)?.field?.let { genericFuns[it] }
            if (gDecl != null) {
                val gr = gDecl.semaReturnType
                if (gr !is SemaType.Or) return
                if (gr.err !is SemaType.Var && gr.err != ret.err) return
                addFail(null)
            } else {
                // 未静态解析的调用（间接函数值 / 契约 / 未知限定调用）：保守视作可能自动失败。
                addFail(null)
            }
        }
    }
}

/** 静态解析被调符号（不改写 AST；支持裸名、模块别名限定、全局路径、UFCS 方法名）。 */
internal fun Check.resolveStaticCallee(callee: StandardExpr): Symbol? = when (val u = unwrapGroup(callee)) {
    is NameExpr -> u.symbol ?: lookupQuiet(u.name)
    is GlobalPathExpr -> globalResolve(u.segments)?.let { functions[it] }
    is FieldExpr -> {
        val rn = (unwrapGroup(u.receiver) as? NameExpr)?.name
        val modSym = if (rn != null && lookupQuiet(rn) == null) {
            fileImport(rn)?.let { target ->
                (moduleMember(target, u.field) as? ModuleMember.Visible)?.internal?.let { functions[it] }
            }
        } else null
        modSym ?: lookupQuiet(u.field)
    }
    else -> null
}

/** 解析限定或裸变体成员构造器（供 FunReturnFlow 与循环不动点共用，不改写 AST）。 */
internal fun Check.resolveStaticVariantCtor(e: StandardExpr, ty: SemaType.Variant, expectCall: Boolean): VariantSymbol? {
    fun lookupType(typeName: String): String? {
        val s = lookupQuiet(typeName) as? VariantTypeSymbol
        return s?.name ?: if (typeName in variantTypes) typeName else null
    }
    return when (val u = unwrapGroup(e)) {
        is NameExpr -> {
            val s = u.symbol as? VariantSymbol
                ?: variantOf(ty.name, u.name)
                ?: uniqueVariant(u.name)
            if (s != null && s.variantTypeName == ty.name && (expectCall || s.payload == null)) s else null
        }
        is FieldExpr -> {
            if (u.asNameRef) {
                val s = (u.receiver as? NameExpr)?.symbol as? VariantSymbol
                if (s != null && s.variantTypeName == ty.name && (expectCall || s.payload == null)) s else null
            } else {
                val rn = (unwrapGroup(u.receiver) as? NameExpr)?.name ?: return null
                // 被局部名字遮蔽时不按类型名解析。
                if (lookupQuiet(rn).let { it is LocalSymbol || it is ParamSymbol }) return null
                val internalType = lookupType(rn) ?: return null
                if (internalType != ty.name) return null
                val s = variantOf(internalType, u.field) ?: return null
                if (expectCall || s.payload == null) s else null
            }
        }
        else -> null
    }
}

/** 静态（预检阶段）评估表达式在闭域 [ty]（variant / bool）下的可能构造器集合；看不清返回 null。 */
internal fun Check.evalStaticCtor(
    e: StandardExpr,
    ty: SemaType,
    locals: Map<String, Domain.Ctor?>,
    lookupSummary: (FunDecl) -> FunReturnSummary?,
    depth: Int,
): Domain.Ctor? {
    if (depth > MAX_DOMAIN_DEPTH) return null
    fun single(name: String) = Domain.Ctor(setOf(name))
    // 联合加宽的值恰是该成员:节点已由 Check 定型到联合并标记成员(成员名即联合的构造器名),
    // 不能再按成员类型的构造器集合去算。子联合 → 超联合:域是源联合各成员在目标里的成员名。
    val widened = unwrapGroup(e)
    widened?.widen?.let { return Domain.Ctor(setOf(it.name)) }
    widened?.widenUnion?.let { (from, to) ->
        val fromMembers = Unions.members(from.name) ?: return null
        val names = variantTypes[to.name]?.variants?.filter { it.payload in fromMembers }?.mapTo(LinkedHashSet()) { it.name }
            ?: return null
        return Domain.Ctor(names)
    }
    return when (val u = unwrapGroup(e)) {
        is ReturnExpr, is FailExpr, is BreakExpr, is ContinueExpr, is LeaveExpr -> Domain.Ctor(emptySet())
        is BoolLit -> if (ty == SemaType.Bool || ty == SemaType.Tribool) single(if (u.value) "true" else "false") else null
        is TriboolLit -> if (ty == SemaType.Tribool) single(u.value.label) else null
        is NotExpr -> {
            if (ty != SemaType.Bool && ty != SemaType.Tribool) return null
            val inner = evalStaticCtor(u.inner, ty, locals, lookupSummary, depth + 1)?.names ?: return null
            Domain.Ctor(inner.mapNotNullTo(LinkedHashSet()) {
                when {
                    ty == SemaType.Tribool -> when (it) {
                        "true" -> "false"
                        "false" -> "true"
                        else -> "unknown"
                    }
                    it == "true" -> "false"
                    it == "false" -> "true"
                    else -> null
                }
            })
        }
        is NameExpr -> {
            if (u.name in locals) return locals[u.name]
            if (ty is SemaType.Variant) {
                resolveStaticVariantCtor(u, ty, expectCall = false)?.let { return single(it.name) }
            }
            when (val s = u.symbol ?: lookupQuiet(u.name)) {
                is ConstSymbol -> (s.value as? StandardExpr)?.let { constDomain(it, ty, 0) as? Domain.Ctor }
                else -> null
            }
        }
        is FieldExpr -> {
            if (ty is SemaType.Variant) {
                resolveStaticVariantCtor(u, ty, expectCall = false)?.let { return single(it.name) }
            }
            if (u.asNameRef) {
                val s = (u.receiver as? NameExpr)?.symbol as? ConstSymbol
                (s?.value as? StandardExpr)?.let { constDomain(it, ty, 0) as? Domain.Ctor }
            } else null
        }
        is GlobalPathExpr -> u.replacement?.let { constDomain(it, ty, 0) as? Domain.Ctor }
        is BuiltinPathExpr -> u.replacement?.let { constDomain(it, ty, 0) as? Domain.Ctor }
        is CallExpr -> {
            val callee = unwrapGroup(u.callee)
            if (ty is SemaType.Variant) {
                resolveStaticVariantCtor(callee, ty, expectCall = true)?.let { return single(it.name) }
            }
            // run { ... }
            if (callee is NameExpr && (lookupQuiet(callee.name) as? BuiltinSymbol)?.name == "run" &&
                u.args.size == 1 && u.args[0] is LambdaExpr
            ) {
                val lam = u.args[0] as LambdaExpr
                val block = lam.asInlineBlock()
                return evalStaticBlockCtor(block, ty, locals, lookupSummary, depth + 1)
            }
            val sym = resolveStaticCallee(u.callee) as? FunSymbol ?: return null
            val targetDecl = sym.decl as? FunDecl ?: return null
            val summary = lookupSummary(targetDecl) ?: return null
            when (val fnRet = sym.type.ret) {
                ty -> summary.ctor
                is SemaType.Or if fnRet.ok == ty -> summary.okCtor
                else -> null
            }
        }
        is IfExpr -> {
            val eb = u.elseBlock ?: return null
            val t = evalStaticBlockCtor(u.thenBlock, ty, locals, lookupSummary, depth + 1)
            val f = evalStaticBlockCtor(eb, ty, locals, lookupSummary, depth + 1)
            unionCtor(t, f)
        }
        is MatchExpr -> {
            if (u.arms.isEmpty()) return Domain.Ctor(emptySet())
            var acc: Domain.Ctor? = Domain.Ctor(emptySet())
            for (arm in u.arms) {
                val d = evalStaticCtor(arm.result, ty, locals, lookupSummary, depth + 1)
                acc = unionCtor(acc, d)
                if (acc == null) return null
            }
            acc
        }
        is BlockExpr -> evalStaticBlockCtor(u.block, ty, locals, lookupSummary, depth + 1)
        is OrChain -> {
            // 处理链产出 T（链收束）：成功值可能来自链首或任一未收束的环（它们的 ok 载荷域），
            // 或收束环的值——逐环合并（发散环不贡献）。
            var acc = evalStaticOkOfExpr(u.head, ty, lookupSummary, depth + 1)
            for (link in u.links) {
                val le = link.expr
                if (le.type is SemaType.Or) {
                    acc = unionCtor(acc, evalStaticOkOfExpr(le, ty, lookupSummary, depth + 1))
                } else {
                    val last = if (le is FailExpr && le.value == null) Domain.Ctor(emptySet())
                    else evalStaticCtor(le, ty, locals, lookupSummary, depth + 1)
                    acc = unionCtor(acc, last)
                    break
                }
            }
            acc
        }
        else -> null
    }
}

private fun Check.evalStaticBlockCtor(
    b: Block,
    ty: SemaType,
    locals: Map<String, Domain.Ctor?>,
    lookupSummary: (FunDecl) -> FunReturnSummary?,
    depth: Int,
): Domain.Ctor? {
    if (blockNeverFallsThrough(b)) return Domain.Ctor(emptySet())
    val last = b.stmts.lastOrNull() as? ExprStmt ?: return null
    return evalStaticCtor(last.expr, ty, locals, lookupSummary, depth + 1)
}

/** 静态评估 or 链首/链环的 ok 载荷域（供 OrChain 使用）。 */
private fun Check.evalStaticOkOfExpr(
    e: StandardExpr,
    okTy: SemaType,
    lookupSummary: (FunDecl) -> FunReturnSummary?,
    depth: Int,
): Domain.Ctor? {
    if (depth > MAX_DOMAIN_DEPTH) return null
    return when (val u = unwrapGroup(e)) {
        is WrapExpr -> evalStaticOkOfExpr(u.inner, okTy, lookupSummary, depth + 1)
        is ResultExpr -> if (u.variant == "ok") u.args.singleOrNull()?.let {
            evalStaticCtor(it, okTy, emptyMap(), lookupSummary, depth + 1)
        } else Domain.Ctor(emptySet())
        is CallExpr -> {
            val callee = unwrapGroup(u.callee)
            if (callee is FieldExpr && (unwrapGroup(callee.receiver) as? NameExpr)?.name == "Result") {
                return when (callee.field) {
                    "ok" -> u.args.singleOrNull()?.let { evalStaticCtor(it, okTy, emptyMap(), lookupSummary, depth + 1) }
                    "err" -> Domain.Ctor(emptySet())
                    else -> null
                }
            }
            val sym = resolveStaticCallee(u.callee) as? FunSymbol ?: return null
            val targetDecl = sym.decl as? FunDecl ?: return null
            val fnRet = sym.type.ret as? SemaType.Or ?: return null
            if (fnRet.ok != okTy) return null
            lookupSummary(targetDecl)?.okCtor
        }
        else -> null
    }
}

/** 静态评估一个产生 `SemaType.Or`（T or E / Result）的表达式；若不是 Or 表达式或看不清返回 null。 */
private fun Check.evalStaticOr(
    e: StandardExpr,
    ret: SemaType.Or,
    localOk: Map<String, Domain.Ctor?>,
    localErr: Map<String, Domain.Ctor?>,
    localOrs: Map<String, OrEval?>,
    lookupSummary: (FunDecl) -> FunReturnSummary?,
    depth: Int,
    requireOkMatch: Boolean = true,
): OrEval? {
    if (depth > MAX_DOMAIN_DEPTH) return null
    val okClosed = requireOkMatch && isSimpleClosedCtorType(ret.ok)
    val errClosed = isSimpleClosedCtorType(ret.err)
    val empty = Domain.Ctor(emptySet())
    fun mergeOr(a: OrEval?, b: OrEval?): OrEval? {
        if (a == null || b == null) return null
        return OrEval(
            unionCtor(a.ctor, b.ctor),
            if (okClosed) unionCtor(a.ok, b.ok) else null,
            if (errClosed) unionCtor(a.err, b.err) else null,
        )
    }

    return when (val u = unwrapGroup(e)) {
        is ReturnExpr, is FailExpr, is BreakExpr, is ContinueExpr, is LeaveExpr ->
            OrEval(empty, if (okClosed) empty else null, if (errClosed) empty else null)
        is WrapExpr -> evalStaticOr(u.inner, ret, localOk, localErr, localOrs, lookupSummary, depth + 1, requireOkMatch)
        is ResultExpr -> when (u.variant) {
            "ok" -> OrEval(
                Domain.Ctor(setOf("ok")),
                if (okClosed) u.args.singleOrNull()?.let { evalStaticCtor(it, ret.ok, localOk, lookupSummary, depth + 1) } else null,
                if (errClosed) empty else null,
            )
            "err" -> OrEval(
                Domain.Ctor(setOf("err")),
                if (okClosed) empty else null,
                if (errClosed) u.args.singleOrNull()?.let { evalStaticCtor(it, ret.err, localErr, lookupSummary, depth + 1) } else null,
            )
            else -> null
        }
        is NameExpr -> if (requireOkMatch && u.name in localOrs) localOrs[u.name] else null
        is CallExpr -> {
            val callee = unwrapGroup(u.callee)
            if (callee is FieldExpr && (unwrapGroup(callee.receiver) as? NameExpr)?.name == "Result") {
                return when (callee.field) {
                    "ok" -> OrEval(
                        Domain.Ctor(setOf("ok")),
                        if (okClosed) u.args.singleOrNull()?.let { evalStaticCtor(it, ret.ok, localOk, lookupSummary, depth + 1) } else null,
                        if (errClosed) empty else null,
                    )
                    "err" -> OrEval(
                        Domain.Ctor(setOf("err")),
                        if (okClosed) empty else null,
                        if (errClosed) u.args.singleOrNull()?.let { evalStaticCtor(it, ret.err, localErr, lookupSummary, depth + 1) } else null,
                    )
                    else -> null
                }
            }
            if (callee is NameExpr && (lookupQuiet(callee.name) as? BuiltinSymbol)?.name == "run" &&
                u.args.size == 1 && u.args[0] is LambdaExpr
            ) {
                val block = (u.args[0] as LambdaExpr).asInlineBlock()
                return evalStaticBlockOr(block, ret, localOk, localErr, localOrs, lookupSummary, depth + 1, requireOkMatch)
            }
            val sym = resolveStaticCallee(u.callee) as? FunSymbol ?: return null
            val fnRet = sym.type.ret as? SemaType.Or ?: return null
            if (fnRet.err != ret.err || (requireOkMatch && fnRet.ok != ret.ok)) return null
            val targetDecl = sym.decl as? FunDecl ?: return null
            val summary = lookupSummary(targetDecl) ?: return null
            OrEval(summary.ctor, if (okClosed) summary.okCtor else null, summary.errCtor)
        }
        is IfExpr -> {
            val eb = u.elseBlock ?: return null
            val t = evalStaticBlockOr(u.thenBlock, ret, localOk, localErr, localOrs, lookupSummary, depth + 1, requireOkMatch)
            val f = evalStaticBlockOr(eb, ret, localOk, localErr, localOrs, lookupSummary, depth + 1, requireOkMatch)
            mergeOr(t, f)
        }
        is MatchExpr -> {
            if (u.arms.isEmpty()) return OrEval(empty, if (okClosed) empty else null, if (errClosed) empty else null)
            var acc: OrEval? = OrEval(empty, if (okClosed) empty else null, if (errClosed) empty else null)
            for (arm in u.arms) {
                acc = mergeOr(acc, evalStaticOr(arm.result, ret, localOk, localErr, localOrs, lookupSummary, depth + 1, requireOkMatch))
                if (acc == null) return null
            }
            acc
        }
        is OrChain -> {
            // 处理链产出 Or（未收束）：ok 来自链首或任一环成功，err 仅来自最后一个环——它接住了
            // 到此为止的错误，自己的错误继续向外传。收束的链不是 Or 值。
            var acc = evalStaticOr(u.head, ret, localOk, localErr, localOrs, lookupSummary, depth + 1, requireOkMatch)
                ?: return null
            for (link in u.links) {
                if (link.expr.type !is SemaType.Or) return null
                val r = evalStaticOr(link.expr, ret, localOk, localErr, localOrs, lookupSummary, depth + 1, requireOkMatch)
                    ?: return null
                val canLeftOk = acc.ctor == null || acc.ctor.names == null || "ok" in acc.ctor.names
                val rNames = r.ctor?.names ?: return null
                val cNames = LinkedHashSet<String>()
                if (canLeftOk) cNames += "ok"
                cNames.addAll(rNames)
                val ok = if (okClosed) unionCtor(if (canLeftOk) acc.ok else empty, r.ok) else null
                acc = OrEval(Domain.Ctor(cNames), ok, r.err)
            }
            acc
        }
        is BlockExpr -> evalStaticBlockOr(u.block, ret, localOk, localErr, localOrs, lookupSummary, depth + 1, requireOkMatch)
        else -> null
    }
}

private fun Check.evalStaticBlockOr(
    b: Block,
    ret: SemaType.Or,
    localOk: Map<String, Domain.Ctor?>,
    localErr: Map<String, Domain.Ctor?>,
    localOrs: Map<String, OrEval?>,
    lookupSummary: (FunDecl) -> FunReturnSummary?,
    depth: Int,
    requireOkMatch: Boolean = true,
): OrEval? {
    val okClosed = requireOkMatch && isSimpleClosedCtorType(ret.ok)
    val errClosed = isSimpleClosedCtorType(ret.err)
    val empty = Domain.Ctor(emptySet())
    if (blockNeverFallsThrough(b)) return OrEval(empty, if (okClosed) empty else null, if (errClosed) empty else null)
    val last = b.stmts.lastOrNull() as? ExprStmt ?: return null
    return evalStaticOr(last.expr, ret, localOk, localErr, localOrs, lookupSummary, depth + 1, requireOkMatch)
}
