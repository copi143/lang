package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import java.math.BigInteger
import java.util.IdentityHashMap

/**
 * 路径敏感的值域细化、var 自动 val 化、以及 variant 的全链路可能性集合追踪。
 *
 * 与 [MatchDomain] 和 [FunReturnFlow] 共用同一套 [Domain] 代数，覆盖：
 * 1. **隐式版本细化**：`if` / `&&` / `||` / `!` / `while` 条件比较（支持变量与非身份 struct/元组字段）、
 *    `match` 模式/守卫之后收窄当前路径状态（不新建符号、无运行期拷贝）；分支汇合取并集。
 * 2. **val 别名同步**：`val y = x`（双 val、同型、未 pin）共享同一规范键，收窄任一侧另一侧同步生效。
 * 3. **非身份 struct / 元组字段域与 Result 载荷域**：构造器 / `Result.ok` / `Result.err` /
 *    函数返回摘要的字段与载荷子集沿绑定、字段读、解构、`or`、模式匹配传递；身份 struct 绝不追踪。
 * 4. **var 自动 val 化与循环有限集不动点**：直线与分支流推进 `var` 版本；进入循环前对闭域构造器
 *    `var`（variant / bool / Result）按循环内全部赋值求有限集不动点，其余循环写点保守失效。
 * 5. **即时快照（[Check.exprDomains] / [Check.exprFieldDomains] / [Check.exprPayloads]）**：
 *    在表达式求值完成瞬间记下结果域，避免后续副作用或守卫改写污染判定。
 */

internal typealias DomainMap = IdentityHashMap<Symbol, Domain>
internal typealias FieldDomainMap = IdentityHashMap<Symbol, MutableMap<String, Domain>>
internal typealias PayloadDomainMap = IdentityHashMap<Symbol, PayloadDomains>

/** Result / T or E 表达式或绑定的 ok / err 载荷静态可能性集合（null = 未知/非可枚举）。 */
internal class PayloadDomains(val ok: Domain?, val err: Domain?)

/** 某条控制流路径上全部值域事实的快照（变量域 + 非身份聚合字段域 + Result 载荷域）。 */
internal class FlowState(
    val vars: DomainMap,
    val fields: FieldDomainMap,
    val payloads: PayloadDomainMap,
)

/** 布尔表达式求值结束时，为真 / 为假两条路径上的 [FlowState] 快照。 */
internal class CondStates(
    val whenTrue: FlowState,
    val whenFalse: FlowState,
)

/** 区间二元运算的最大笛卡尔对数；超过时退回各自的外包络区间（保守过近似）。 */
private const val MAX_INTERVAL_PAIRS = 32

// ---------------------------------------------------------------- 状态快照 / 汇合 / 别名

internal fun Check.aliasKey(sym: Symbol): Symbol = valAliases[sym] ?: sym

internal fun copyDomainMap(src: DomainMap): DomainMap = DomainMap().also { it.putAll(src) }

private fun copyFieldMap(src: FieldDomainMap): FieldDomainMap {
    val out = FieldDomainMap()
    for ((k, v) in src) if (v.isNotEmpty()) out[k] = v.toMutableMap()
    return out
}

private fun copyPayloadMap(src: PayloadDomainMap): PayloadDomainMap =
    PayloadDomainMap().also { it.putAll(src) }

internal fun copyFlowState(src: FlowState): FlowState = FlowState(
    copyDomainMap(src.vars),
    copyFieldMap(src.fields),
    copyPayloadMap(src.payloads),
)

internal fun Check.snapshotDomains(): FlowState = FlowState(
    copyDomainMap(valueDomains),
    copyFieldMap(fieldDomains),
    copyPayloadMap(payloadDomains),
)

internal fun Check.restoreDomains(state: FlowState) {
    valueDomains.clear()
    valueDomains.putAll(state.vars)
    fieldDomains.clear()
    for ((k, v) in state.fields) if (v.isNotEmpty()) fieldDomains[k] = v.toMutableMap()
    payloadDomains.clear()
    payloadDomains.putAll(state.payloads)
}

/** 函数 / 常量边界的整套流态快照（含 val 别名表与 val lambda 引用表）。 */
internal class ScopeFlowSnapshot(
    val state: FlowState,
    val aliases: IdentityHashMap<Symbol, Symbol>,
    val lambdas: IdentityHashMap<Symbol, LambdaExpr>,
)

internal fun Check.enterIsolatedFlow(): ScopeFlowSnapshot {
    val snap = ScopeFlowSnapshot(
        snapshotDomains(),
        IdentityHashMap<Symbol, Symbol>().also { it.putAll(valAliases) },
        IdentityHashMap<Symbol, LambdaExpr>().also { it.putAll(valLambdaRef) },
    )
    valueDomains.clear()
    fieldDomains.clear()
    payloadDomains.clear()
    valAliases.clear()
    valLambdaRef.clear()
    return snap
}

internal fun Check.exitIsolatedFlow(snap: ScopeFlowSnapshot) {
    restoreDomains(snap.state)
    valAliases.clear()
    valAliases.putAll(snap.aliases)
    valLambdaRef.clear()
    valLambdaRef.putAll(snap.lambdas)
}

/** 仅保留有限（非 Open / 非全集占位 null）的域进入映射；缺席即表示未知（全集）。 */
internal fun isBounded(d: Domain): Boolean = when (d) {
    is Domain.Empty -> true
    is Domain.Ctor -> d.names != null
    is Domain.Ints -> d.ranges != null
    Domain.Open -> false
}

/** 两个字段映射的汇合：只在两边都已知该字段时取并集。 */
internal fun mergeFieldMaps(a: Map<String, Domain>?, b: Map<String, Domain>?): MutableMap<String, Domain>? {
    if (a == null || b == null || a.isEmpty() || b.isEmpty()) return null
    val out = mutableMapOf<String, Domain>()
    for ((f, da) in a) {
        val db = b[f] ?: continue
        val u = union(da, db)
        if (isBounded(u)) out[f] = u
    }
    return out.takeIf { it.isNotEmpty() }
}

/** 两个 Result 载荷域的汇合：ok 与 err 各自按并集汇合（任一侧未知则该侧未知）。 */
internal fun mergePayloads(a: PayloadDomains?, b: PayloadDomains?): PayloadDomains? {
    if (a == null || b == null) return null
    val ok = unionOrNull(a.ok, b.ok)?.takeIf(::isBounded)
    val err = unionOrNull(a.err, b.err)?.takeIf(::isBounded)
    return if (ok == null && err == null) null else PayloadDomains(ok, err)
}

/** 两条可达路径的汇合：只在两边都已知时取并集；任一边缺席（未知）则汇合为未知。 */
internal fun mergeDomains(a: FlowState, b: FlowState): FlowState {
    val vars = DomainMap()
    if (a.vars.isNotEmpty() && b.vars.isNotEmpty()) {
        for ((sym, da) in a.vars) {
            val db = b.vars[sym] ?: continue
            val u = union(da, db)
            if (isBounded(u)) vars[sym] = u
        }
    }
    val fields = FieldDomainMap()
    if (a.fields.isNotEmpty() && b.fields.isNotEmpty()) {
        for ((sym, fa) in a.fields) {
            val fb = b.fields[sym] ?: continue
            mergeFieldMaps(fa, fb)?.let { fields[sym] = it }
        }
    }
    val payloads = PayloadDomainMap()
    if (a.payloads.isNotEmpty() && b.payloads.isNotEmpty()) {
        for ((sym, pa) in a.payloads) {
            val pb = b.payloads[sym] ?: continue
            mergePayloads(pa, pb)?.let { payloads[sym] = it }
        }
    }
    return FlowState(vars, fields, payloads)
}

/** 递增符号的写入版本号：用于检测同一表达式或 match 守卫期间是否被改写。 */
internal fun Check.markDomainMutated(sym: Symbol) {
    domainVersion[sym] = (domainVersion[sym] ?: 0) + 1
}

/** 记录不可变别名 `val y = x`（双 val、同型、未 pin）：共享规范键以便双向同步细化。 */
internal fun Check.recordValAlias(dst: LocalSymbol, rhs: StandardExpr) {
    if (dst.kind != BindKind.Val) return
    val src = (unwrapGroup(rhs) as? NameExpr)?.symbol ?: return
    val srcIsVal = when (src) {
        is LocalSymbol -> src.kind == BindKind.Val
        is ParamSymbol -> src.kind == BindKind.Val
        else -> false
    }
    if (!srcIsVal || src in pinned || dst.type != src.type) return
    valAliases[dst] = aliasKey(src)
}

/** pin 作用域入口：断开指向或出自 [sym] 的别名关系并失效其全部流态。 */
internal fun Check.invalidatePinnedSymbol(sym: Symbol) {
    markDomainMutated(sym)
    valAliases.remove(sym)
    val toBreak = ArrayList<Symbol>()
    for ((k, v) in valAliases) if (v === sym) toBreak += k
    for (k in toBreak) valAliases.remove(k)
    valueDomains.remove(sym)
    fieldDomains.remove(sym)
    payloadDomains.remove(sym)
}

/** 把域约束按 [ty] 校验并收口到合法域内；类型不可枚举或域形态不符返回 null。 */
internal fun Check.domainForType(d: Domain?, ty: SemaType): Domain? {
    if (d == null || kindOf(ty) == null) return null
    if (ty is SemaType.PseudoInt) {
        return when (d) {
            is Domain.Empty -> d
            is Domain.Ints -> d.ranges?.let { Domain.Ints(it) }
            else -> null
        }
    }
    val full = fullDomain(ty)
    return when {
        full is Domain.Ctor && d is Domain.Ctor && d.names != null -> Domain.Ctor(d.names intersect full.names!!)
        full is Domain.Ints && d is Domain.Ints && d.ranges != null -> Domain.Ints(intersectRanges(d.ranges, full.ranges!!))
        d is Domain.Empty && (full is Domain.Ctor || full is Domain.Ints) -> d
        else -> null
    }
}

/** 赋值 / 绑定时更新符号在当前路径上的值域；pinned 绑定绝不追踪（可能经指针别名改写）。 */
internal fun Check.updateSymbolDomain(sym: Symbol, domain: Domain?, mutated: Boolean) {
    if (mutated) markDomainMutated(sym)
    if (sym !is LocalSymbol && sym !is ParamSymbol) return
    val key = aliasKey(sym)
    if (sym in pinned || key in pinned) {
        valueDomains.remove(key)
        return
    }
    val d = domainForType(domain, sym.type)
    if (d != null && isBounded(d)) valueDomains[key] = d else valueDomains.remove(key)
}

/** 绑定 / 整体赋值时更新非身份 struct / 元组的字段域映射。 */
internal fun Check.updateSymbolFields(sym: Symbol, fields: Map<String, Domain>?, mutated: Boolean) {
    if (mutated) markDomainMutated(sym)
    if (sym !is LocalSymbol && sym !is ParamSymbol) return
    val key = aliasKey(sym)
    if (sym in pinned || key in pinned || identityType(sym.type)) {
        fieldDomains.remove(key)
        return
    }
    if (fields != null && fields.isNotEmpty()) fieldDomains[key] = fields.toMutableMap()
    else fieldDomains.remove(key)
}

/** 单字段赋值 `b.c = e`（非身份 struct）：只更新该字段域，保留其他字段不变。 */
internal fun Check.updateOneFieldDomain(sym: Symbol, field: String, fieldTy: SemaType, domain: Domain?) {
    markDomainMutated(sym)
    if (sym !is LocalSymbol && sym !is ParamSymbol) return
    val key = aliasKey(sym)
    if (sym in pinned || key in pinned || identityType(sym.type)) {
        fieldDomains.remove(key)
        return
    }
    val d = domainForType(domain, fieldTy)
    if (d != null && isBounded(d)) {
        fieldDomains.getOrPut(key) { mutableMapOf() }[field] = d
    } else {
        fieldDomains[key]?.remove(field)
    }
}

/** 绑定 / 整体赋值时更新 Result / T or E 的载荷域。 */
internal fun Check.updateSymbolPayload(sym: Symbol, payload: PayloadDomains?, mutated: Boolean) {
    if (mutated) markDomainMutated(sym)
    if (sym !is LocalSymbol && sym !is ParamSymbol) return
    val key = aliasKey(sym)
    if (sym in pinned || key in pinned || sym.type !is SemaType.Or) {
        payloadDomains.remove(key)
        return
    }
    val orTy = sym.type as SemaType.Or
    val ok = domainForType(payload?.ok, orTy.ok)?.takeIf(::isBounded)
    val err = domainForType(payload?.err, orTy.err)?.takeIf(::isBounded)
    if (ok != null || err != null) payloadDomains[key] = PayloadDomains(ok, err)
    else payloadDomains.remove(key)
}

/** 失效一个符号的全部域（用于 rw 实参 / 未知整体写入）。 */
internal fun Check.invalidateSymbolFlow(sym: Symbol) {
    markDomainMutated(sym)
    val key = aliasKey(sym)
    valueDomains.remove(key)
    fieldDomains.remove(key)
    payloadDomains.remove(key)
}

/** 在 [state] 中就地把 [sym] 的域与 [constraint] 求交；返回是否写入了有界域。 */
internal fun Check.refineInPlace(state: FlowState, sym: Symbol, ty: SemaType, constraint: Domain): Boolean {
    val key = aliasKey(sym)
    if (sym in pinned || key in pinned) return false
    val base = state.vars[key] ?: fullDomain(ty)
    if (base is Domain.Open) return false
    val narrowed = intersect(base, constraint)
    return if (isBounded(narrowed)) {
        state.vars[key] = narrowed
        true
    } else false
}

/** 在 [state] 中就地细化非身份 struct / 元组的单个字段域。 */
internal fun Check.refineFieldInPlace(
    state: FlowState,
    sym: Symbol,
    field: String,
    fieldTy: SemaType,
    constraint: Domain,
): Boolean {
    val key = aliasKey(sym)
    if (sym in pinned || key in pinned || identityType(sym.type)) return false
    val base = state.fields[key]?.get(field) ?: fullDomain(fieldTy)
    if (base is Domain.Open) return false
    val narrowed = intersect(base, constraint)
    return if (isBounded(narrowed)) {
        state.fields.getOrPut(key) { mutableMapOf() }[field] = narrowed
        true
    } else false
}

/** 剥括号后若是指向可追踪局部/形参的裸名字（且未 pin），返回该符号；否则 null。 */
internal fun Check.bareTrackedSym(e: StandardExpr): Symbol? {
    val inner = unwrapGroup(e)
    val sym = (inner as? NameExpr)?.symbol ?: return null
    if (sym !is LocalSymbol && sym !is ParamSymbol) return null
    if (sym in pinned || aliasKey(sym) in pinned) return null
    return sym
}

/** 剥括号后若是非身份 struct / 元组局部或形参的单层字段读 `b.c`，返回 `(b, "c")`。 */
internal fun Check.bareTrackedField(e: StandardExpr): Pair<Symbol, String>? {
    val inner = unwrapGroup(e) as? FieldExpr ?: return null
    if (inner.asNameRef) return null
    val sym = bareTrackedSym(inner.receiver) ?: return null
    if (identityType(sym.type)) return null
    return sym to inner.field
}

/** 进入 lambda 体前移除所有外层非 val 绑定（lambda 不能捕获 var，且外层 var 版本不属其语境）。 */
internal fun Check.dropMutableDomains() {
    fun isMutable(sym: Symbol): Boolean = when (sym) {
        is LocalSymbol -> sym.kind != BindKind.Val
        is ParamSymbol -> sym.kind != BindKind.Val
        else -> true
    }
    fun prune(map: IdentityHashMap<Symbol, *>) {
        val toRemove = ArrayList<Symbol>()
        for ((sym, _) in map) if (isMutable(sym)) toRemove += sym
        for (sym in toRemove) map.remove(sym)
    }
    prune(valueDomains)
    prune(fieldDomains)
    prune(payloadDomains)
}

// ---------------------------------------------------------------- 块 / 表达式值域快照

/** 块作为值时的域：必然不落尾的块不贡献可能值（Empty），否则取尾表达式已记录的值域。 */
internal fun Check.blockValueDomain(block: Block): Domain? {
    if (blockNeverFallsThrough(block)) return Domain.Empty
    val last = block.stmts.lastOrNull() as? ExprStmt ?: return null
    return exprDomains[last.expr]
}

internal fun Check.blockFieldDomain(block: Block): Map<String, Domain>? {
    if (blockNeverFallsThrough(block)) return null
    val last = block.stmts.lastOrNull() as? ExprStmt ?: return null
    return exprFieldDomains[last.expr]
}

internal fun Check.blockPayloadDomain(block: Block): PayloadDomains? {
    if (blockNeverFallsThrough(block)) return PayloadDomains(Domain.Empty, Domain.Empty)
    val last = block.stmts.lastOrNull() as? ExprStmt ?: return null
    return exprPayloads[last.expr]
}

/**
 * 在 [Check.expr] 收口时记录 [expr] 的静态可能性集合（及字段域、Result 载荷域、条件快照）。
 * 控制流组合式（IfExpr / MatchExpr / BlockExpr / OrChain / run 调用）已在各自检查点写入结果域，
 * 这里只按最终类型（含伪类型物化结果）做校验收口。
 */
internal fun Check.recordExprDomain(expr: StandardExpr, ty: SemaType) {
    if (expr is IfExpr || expr is MatchExpr || expr is BlockExpr || expr is OrChain || isRunCall(expr)) {
        val clamped = domainForType(exprDomains[expr], ty)
        if (clamped != null && isBounded(clamped)) exprDomains[expr] = clamped else exprDomains.remove(expr)
        if (ty !is SemaType.Or) exprPayloads.remove(expr)
        if (ty !is SemaType.Struct || identityType(ty)) exprFieldDomains.remove(expr)
        return
    }
    if (expr is GroupExpr) {
        val innerCond = condStates[expr.inner]
        if (innerCond != null) condStates[expr] = innerCond else condStates.remove(expr)
        val innerFields = exprFieldDomains[expr.inner]
        if (innerFields != null) exprFieldDomains[expr] = innerFields else exprFieldDomains.remove(expr)
        val innerPayload = exprPayloads[expr.inner]
        if (innerPayload != null) exprPayloads[expr] = innerPayload else exprPayloads.remove(expr)
    } else if (expr is NotExpr) {
        if (ty == SemaType.Bool) recordNotCond(expr) else condStates.remove(expr)
    }

    // 非身份 struct / 元组字段域记录（不依赖 kindOf(ty)）。
    recordAggregateFieldDomains(expr, ty)

    // Result / T or E 载荷域记录。
    recordResultPayloadDomains(expr, ty)

    if (kindOf(ty) == null) {
        exprDomains.remove(expr)
        if (expr !is GroupExpr && expr !is NotExpr && expr !is BinaryExpr) condStates.remove(expr)
        return
    }
    val d = computeExprDomain(expr, ty)
    val clamped = domainForType(d, ty)
    if (clamped != null && isBounded(clamped)) exprDomains[expr] = clamped else exprDomains.remove(expr)
}

private fun Check.recordAggregateFieldDomains(expr: StandardExpr, ty: SemaType) {
    if (expr is GroupExpr) return
    if (ty !is SemaType.Struct || identityType(ty)) {
        exprFieldDomains.remove(expr)
        return
    }
    val fields: Map<String, Domain>? = when (expr) {
        is NewExpr -> {
            val out = HashMap<String, Domain>()
            for ((fname, fexpr) in expr.fields) {
                exprDomains[fexpr]?.takeIf(::isBounded)?.let { out[fname] = it }
            }
            out.takeIf { it.isNotEmpty() }
        }
        is TupleExpr -> {
            val out = HashMap<String, Domain>()
            expr.elements.forEachIndexed { i, tf ->
                exprDomains[tf.expr]?.takeIf(::isBounded)?.let { d ->
                    out["v${i + 1}"] = d
                    tf.label?.let { lbl -> out[lbl] = d }
                }
            }
            out.takeIf { it.isNotEmpty() }
        }
        is NameExpr -> when (val s = expr.symbol) {
            is LocalSymbol, is ParamSymbol ->
                if (s !in pinned && aliasKey(s) !in pinned) fieldDomains[aliasKey(s)]?.toMutableMap() else null
            else -> null
        }
        else -> null
    }
    if (fields != null && fields.isNotEmpty()) exprFieldDomains[expr] = fields
    else exprFieldDomains.remove(expr)
}

private fun Check.recordResultPayloadDomains(expr: StandardExpr, ty: SemaType) {
    if (expr is GroupExpr) return
    if (ty !is SemaType.Or) {
        exprPayloads.remove(expr)
        return
    }
    val p: PayloadDomains? = when (expr) {
        is WrapExpr -> exprPayloads[expr.inner]
        is CastExpr -> if (expr.op == CastOp.AsQ && isIntBits(ty.ok)) {
            val innerTy = expr.inner.type
            val innerDom = exprDomains[expr.inner]
                ?: if (isIntBits(innerTy) || innerTy == SemaType.Char) fullDomain(innerTy) else null
            val okDom = domainForType(innerDom ?: fullDomain(ty.ok), ty.ok)
            val errDom = fullDomain(ty.err).takeIf { it is Domain.Ctor }
            PayloadDomains(okDom, errDom)
        } else null
        is ResultExpr -> when (expr.variant) {
            "ok" -> PayloadDomains(expr.args.singleOrNull()?.let { domainForType(exprDomains[it], ty.ok) }, Domain.Empty)
            "err" -> PayloadDomains(Domain.Empty, expr.args.singleOrNull()?.let { domainForType(exprDomains[it], ty.err) })
            else -> null
        }
        is NameExpr -> when (val s = expr.symbol) {
            is LocalSymbol, is ParamSymbol ->
                if (s !in pinned && aliasKey(s) !in pinned) payloadDomains[aliasKey(s)] else null
            else -> null
        }
        is CallExpr -> when (expr.resultCtor) {
            "ok" -> PayloadDomains(expr.args.singleOrNull()?.let { domainForType(exprDomains[it], ty.ok) }, Domain.Empty)
            "err" -> PayloadDomains(Domain.Empty, expr.args.singleOrNull()?.let { domainForType(exprDomains[it], ty.err) })
            else -> {
                val calleeSym = directCalleeSymbol(expr) as? FunSymbol
                val summary = (calleeSym?.decl as? FunDecl)?.let { funReturnSummaries[it] }
                if (summary != null && (summary.okCtor != null || summary.errCtor != null)) {
                    PayloadDomains(
                        domainForType(summary.okCtor, ty.ok),
                        domainForType(summary.errCtor, ty.err),
                    )
                } else null
            }
        }
        else -> null
    }
    val ok = p?.ok?.takeIf(::isBounded)
    val err = p?.err?.takeIf(::isBounded)
    if (ok != null || err != null) exprPayloads[expr] = PayloadDomains(ok, err)
    else exprPayloads.remove(expr)
}

private fun directCalleeSymbol(expr: CallExpr): Symbol? = when (val callee = unwrapGroup(expr.callee)) {
    is NameExpr -> callee.symbol
    is FieldExpr -> if (callee.asNameRef) (callee.receiver as? NameExpr)?.symbol else null
    else -> null
}

private fun isRunCall(expr: StandardExpr): Boolean {
    if (expr !is CallExpr) return false
    val callee = unwrapGroup(expr.callee) as? NameExpr ?: return false
    return (callee.symbol as? BuiltinSymbol)?.name == "run" && expr.args.size == 1 && expr.args[0] is LambdaExpr
}

private fun Check.computeExprDomain(e: StandardExpr, ty: SemaType): Domain? {
    fun single(name: String) = Domain.Ctor(setOf(name))
    fun point(v: BigInteger) = Domain.Ints(listOf(Iv(v, v + BigInteger.ONE)))
    fun unitMember(s: Symbol?): Domain? =
        if (s is VariantSymbol && ty is SemaType.Variant && s.variantTypeName == ty.name && s.payload == null) {
            single(s.name)
        } else null
    fun anyMember(s: Symbol?): Domain? =
        if (s is VariantSymbol && ty is SemaType.Variant && s.variantTypeName == ty.name) {
            single(s.name)
        } else null

    return when (e) {
        is GroupExpr -> exprDomains[e.inner]
        is WrapExpr -> exprDomains[e.inner]
        is IntLit -> when {
            ty is SemaType.PseudoInt -> point(e.value)
            isIntBits(ty) && fitsBigIntInBits(e.value, ty as SemaType.Bits) -> point(e.value)
            else -> null
        }
        is CharLit -> if (ty == SemaType.Char) point(BigInteger.valueOf(e.value.toLong())) else null
        is BoolLit -> if (ty == SemaType.Bool || ty == SemaType.Tribool) single(if (e.value) "true" else "false") else null
        is TriboolLit -> if (ty == SemaType.Tribool) single(e.value.label) else null
        is ResultExpr ->
            if (ty is SemaType.Or && (e.variant == "ok" || e.variant == "err")) single(e.variant) else null
        is UnaryMinus -> {
            if (!isIntBits(ty) && ty !is SemaType.PseudoInt) return null
            val lit = unwrapGroup(e.inner) as? IntLit
            if (lit != null) {
                val neg = lit.value.negate()
                return when {
                    ty is SemaType.PseudoInt -> point(neg)
                    isIntBits(ty) && fitsBigIntInBits(neg, ty as SemaType.Bits) -> point(neg)
                    else -> null
                }
            }
            val inner = exprDomains[e.inner] as? Domain.Ints ?: return null
            negateInts(inner, ty)
        }
        is CastExpr -> computeCastDomain(e, ty)
        is NotExpr -> when {
            ty == SemaType.Bool -> {
                val inner = exprDomains[e.inner] as? Domain.Ctor ?: return null
                val names = inner.names ?: return null
                Domain.Ctor(names.mapNotNullTo(LinkedHashSet()) { if (it == "true") "false" else if (it == "false") "true" else null })
            }
            ty == SemaType.Tribool -> {
                val inner = exprDomains[e.inner] as? Domain.Ctor ?: return null
                val names = inner.names ?: return null
                Domain.Ctor(names.mapTo(LinkedHashSet()) {
                    when (it) {
                        "true" -> "false"
                        "false" -> "true"
                        else -> "unknown"
                    }
                })
            }
            isIntBits(ty) -> {
                val inner = exprDomains[e.inner] as? Domain.Ints ?: return null
                bitNotInts(inner, ty as SemaType.Bits)
            }
            ty is SemaType.PseudoInt -> {
                val inner = exprDomains[e.inner] as? Domain.Ints ?: return null
                val rs = inner.ranges ?: return null
                if (rs.isEmpty()) Domain.Ints(emptyList())
                else Domain.Ints(mergeRanges(rs.map { iv ->
                    val a1 = iv.lo
                    val a2 = iv.hi - BigInteger.ONE
                    Iv(a2.negate() - BigInteger.ONE, a1.negate())
                }))
            }
            else -> null
        }
        is BinaryExpr -> {
            if (isIntBits(ty) || ty is SemaType.PseudoInt) {
                computeBinaryIntExprDomain(e, ty)
            } else null
        }
        is NameExpr -> when (val s = e.symbol) {
            is VariantSymbol -> unitMember(s)
            is LocalSymbol, is ParamSymbol -> {
                val key = aliasKey(s)
                if (ty == SemaType.Bool && s !in pinned && key !in pinned) recordBoolNameCond(e, s)
                if (s in pinned || key in pinned) null else valueDomains[key]
            }
            is ConstSymbol -> (s.value as? StandardExpr)?.let { exprDomains[it] ?: constDomain(it, ty, 0) }
            else -> null
        }
        is FieldExpr -> if (e.asNameRef) {
            when (val s = (e.receiver as? NameExpr)?.symbol) {
                is VariantSymbol -> unitMember(s)
                is ConstSymbol -> (s.value as? StandardExpr)?.let { exprDomains[it] ?: constDomain(it, ty, 0) }
                else -> null
            }
        } else {
            // 非身份 struct / 元组字段读：取接收者在求值瞬间捕获的字段域。
            if (ty == SemaType.Bool) {
                bareTrackedField(e)?.let { (sym, field) -> recordBoolFieldCond(e, sym, field) }
            }
            exprFieldDomains[e.receiver]?.get(e.field)
        }
        is GlobalPathExpr -> e.replacement?.let { exprDomains[it] ?: constDomain(it, ty, 0) }
        is BuiltinPathExpr -> e.replacement?.let { exprDomains[it] ?: constDomain(it, ty, 0) }
        is CallExpr -> {
            val calleeSym = directCalleeSymbol(e)
            when {
                (e.resultCtor == "ok" || e.resultCtor == "err") && ty is SemaType.Or -> single(e.resultCtor!!)
                calleeSym is VariantSymbol -> anyMember(calleeSym)
                calleeSym is BuiltinSymbol && isIntBits(ty) -> builtinIntDomain(calleeSym.name, e.args, ty as SemaType.Bits)
                calleeSym is FunSymbol -> {
                    val summary = (calleeSym.decl as? FunDecl)?.let { funReturnSummaries[it] }
                    when {
                        summary == null -> null
                        e.autoFail != null -> summary.okCtor
                        else -> summary.ctor
                    }
                }
                calleeSym is LocalSymbol -> {
                    val lam = valLambdaRef[aliasKey(calleeSym)]
                    lam?.let { lambdaReturnDomains[it] }
                }
                else -> null
            }
        }
        else -> null
    }
}

/** 整数类型转换（as / to）的值域传播：as 保值直接透传；to 仅在源区间完全落入目标值域内时透传，否则退回目标全集。 */
private fun Check.computeCastDomain(e: CastExpr, ty: SemaType): Domain? {
    if (!isIntBits(ty)) return null
    val srcTy = e.inner.type
    if (!isIntBits(srcTy) && srcTy != SemaType.Char) return null
    val srcDom = (exprDomains[e.inner] ?: fullDomain(srcTy)) as? Domain.Ints ?: return null
    val srcRanges = srcDom.ranges ?: return null
    val (dstLo, dstHi) = intBoundsOf(ty) ?: return null
    return when (e.op) {
        CastOp.As -> srcDom
        CastOp.To -> if (srcRanges.all { it.lo >= dstLo && it.hi <= dstHi }) srcDom else null
        else -> null
    }
}

/** 常量初值 AST 的静态值域兜底（供未走 expr() 的内建常量字面量或尚未求值完的常量互引使用）。 */
internal fun Check.constDomain(e: StandardExpr, ty: SemaType, depth: Int): Domain? {
    if (depth > MAX_DOMAIN_DEPTH || kindOf(ty) == null) return null
    exprDomains[e]?.let { return domainForType(it, ty) }
    fun single(name: String) = Domain.Ctor(setOf(name))
    fun point(v: BigInteger) = Domain.Ints(listOf(Iv(v, v + BigInteger.ONE)))
    return when (e) {
        is GroupExpr -> constDomain(e.inner, ty, depth + 1)
        is IntLit -> when {
            ty is SemaType.PseudoInt -> point(e.value)
            isIntBits(ty) && fitsBigIntInBits(e.value, ty as SemaType.Bits) -> point(e.value)
            else -> null
        }
        is CharLit -> if (ty == SemaType.Char) point(BigInteger.valueOf(e.value.toLong())) else null
        is BoolLit -> if (ty == SemaType.Bool || ty == SemaType.Tribool) single(if (e.value) "true" else "false") else null
        is TriboolLit -> if (ty == SemaType.Tribool) single(e.value.label) else null
        is UnaryMinus -> {
            val lit = unwrapGroup(e.inner) as? IntLit
            if (lit != null && (isIntBits(ty) || ty is SemaType.PseudoInt)) {
                val neg = lit.value.negate()
                when {
                    ty is SemaType.PseudoInt -> point(neg)
                    isIntBits(ty) && fitsBigIntInBits(neg, ty as SemaType.Bits) -> point(neg)
                    else -> null
                }
            } else {
                (constDomain(e.inner, ty, depth + 1) as? Domain.Ints)?.let { negateInts(it, ty) }
            }
        }
        is NameExpr -> when (val s = e.symbol) {
            is VariantSymbol ->
                if (ty is SemaType.Variant && s.variantTypeName == ty.name && s.payload == null) single(s.name) else null
            is ConstSymbol -> (s.value as? StandardExpr)?.let { constDomain(it, ty, depth + 1) }
            else -> null
        }
        is FieldExpr -> if (e.asNameRef) {
            when (val s = (e.receiver as? NameExpr)?.symbol) {
                is VariantSymbol ->
                    if (ty is SemaType.Variant && s.variantTypeName == ty.name && s.payload == null) single(s.name) else null
                is ConstSymbol -> (s.value as? StandardExpr)?.let { constDomain(it, ty, depth + 1) }
                else -> null
            }
        } else null
        is GlobalPathExpr -> e.replacement?.let { constDomain(it, ty, depth + 1) }
        is BuiltinPathExpr -> e.replacement?.let { constDomain(it, ty, depth + 1) }
        else -> null
    }
}

// ---------------------------------------------------------------- 整数区间算术（任意宽度有符号 / 无符号）

private fun Check.computeBinaryIntExprDomain(e: BinaryExpr, ty: SemaType): Domain.Ints? {
    val lRaw = exprDomains[e.left] as? Domain.Ints
    val rRaw = exprDomains[e.right] as? Domain.Ints
    // 取模、按位与、右移在左操作数（或按位与任一侧）未知时依然能利用源类型的完整值域推出有界区间
    // （如 u8 % 3 -> 0..3、i8 >> 6 -> -2..2、u64 & 3 -> 0..4）。
    val fullLeft = if (isIntBits(e.left.type)) fullDomain(e.left.type) as? Domain.Ints else null
    val fullRight = if (isIntBits(e.right.type)) fullDomain(e.right.type) as? Domain.Ints else null
    val a = lRaw ?: if (e.op == BinOp.Mod || e.op == BinOp.BitAnd || e.op == BinOp.Shr) fullLeft ?: return null else return null
    val b = rRaw ?: if (e.op == BinOp.Mod || e.op == BinOp.BitAnd) fullRight ?: return null else return null
    return binaryIntDomain(e.op, a, b, ty)
}

private fun negateInts(d: Domain.Ints, ty: SemaType): Domain.Ints? {
    val rs = d.ranges ?: return null
    if (rs.isEmpty()) return Domain.Ints(emptyList())
    val bounds = intBoundsOf(ty)
    val out = ArrayList<Iv>(rs.size)
    for (iv in rs) {
        val lo = BigInteger.ONE - iv.hi
        val hi = BigInteger.ONE - iv.lo
        if (bounds != null && (lo < bounds.first || hi > bounds.second)) return null
        out += Iv(lo, hi)
    }
    return Domain.Ints(mergeRanges(out))
}

private fun bitNotInts(d: Domain.Ints, bits: SemaType.Bits): Domain.Ints? {
    val rs = d.ranges ?: return null
    if (rs.isEmpty()) return Domain.Ints(emptyList())
    val out = ArrayList<Iv>(rs.size)
    if (bits.arith == NumArith.Signed) {
        // 有符号补码 ~x = -x - 1：严格单调递减且绝不溢出 [-2^(w-1), 2^(w-1))。
        for (iv in rs) {
            val a1 = iv.lo
            val a2 = iv.hi - BigInteger.ONE
            out += Iv(a2.negate() - BigInteger.ONE, a1.negate())
        }
    } else {
        // 无符号 ~x = (2^w - 1) - x：严格单调递减且绝不溢出 [0, 2^w)。
        val maxVal = BigInteger.ONE.shiftLeft(bits.width) - BigInteger.ONE
        for (iv in rs) {
            val a1 = iv.lo
            val a2 = iv.hi - BigInteger.ONE
            out += Iv(maxVal - a2, maxVal - a1 + BigInteger.ONE)
        }
    }
    return Domain.Ints(mergeRanges(out))
}

private fun singletonOf(rs: List<Iv>): BigInteger? =
    if (rs.size == 1 && rs[0].hi - rs[0].lo == BigInteger.ONE) rs[0].lo else null

private fun bbox(rs: List<Iv>): List<Iv> =
    if (rs.size <= 1) rs else listOf(Iv(rs.first().lo, rs.last().hi))

private fun binaryIntDomain(op: BinOp, a: Domain.Ints, b: Domain.Ints, ty: SemaType): Domain.Ints? {
    val ra0 = a.ranges ?: return null
    val rb0 = b.ranges ?: return null
    if (ra0.isEmpty() || rb0.isEmpty()) return Domain.Ints(emptyList())

    val bounds = intBoundsOf(ty) // null = 伪类型（无界任意精度）
    val bits = ty as? SemaType.Bits
    val sa = singletonOf(ra0)
    val sb = singletonOf(rb0)
    val zero = BigInteger.ZERO
    val one = BigInteger.ONE
    val negOne = BigInteger.ONE.negate()

    when (op) {
        BinOp.BitAnd -> {
            if (sa != null && sb != null) {
                if (bits != null || (sa >= zero && sb >= zero)) {
                    val v = sa.and(sb)
                    if (bounds == null || (v >= bounds.first && v < bounds.second)) {
                        return Domain.Ints(listOf(Iv(v, v + one)))
                    }
                }
                return null
            }
            val aNonNeg = ra0.first().lo >= zero
            val bNonNeg = rb0.first().lo >= zero
            val maxBound = when {
                aNonNeg && bNonNeg -> (ra0.last().hi - one).min(rb0.last().hi - one)
                aNonNeg -> ra0.last().hi - one
                bNonNeg -> rb0.last().hi - one
                else -> return null
            }
            return Domain.Ints(listOf(Iv(zero, maxBound + one)))
        }
        BinOp.BitOr -> {
            if (sa != null && sb != null && (bits != null || (sa >= zero && sb >= zero))) {
                val v = sa.or(sb)
                if (bounds == null || (v >= bounds.first && v < bounds.second)) {
                    return Domain.Ints(listOf(Iv(v, v + one)))
                }
            }
            return null
        }
        BinOp.BitXor -> {
            if (sa != null && sb != null && (bits != null || (sa >= zero && sb >= zero))) {
                val v = sa.xor(sb)
                if (bounds == null || (v >= bounds.first && v < bounds.second)) {
                    return Domain.Ints(listOf(Iv(v, v + one)))
                }
            }
            return null
        }
        BinOp.Shl -> {
            val maxShift = bits?.width ?: 256
            if (sa != null && sb != null && sb >= zero && sb < BigInteger.valueOf(maxShift.toLong())) {
                val shifted = sa.shiftLeft(sb.toInt())
                if (bounds == null || (shifted >= bounds.first && shifted < bounds.second)) {
                    return Domain.Ints(listOf(Iv(shifted, shifted + one)))
                }
            }
            return null
        }
        BinOp.Shr -> {
            val maxShift = bits?.width ?: 256
            if (sb != null && sb >= zero && sb < BigInteger.valueOf(maxShift.toLong()) && (bits != null || ra0.first().lo >= zero)) {
                // 算术右移（有符号）与逻辑右移（无符号，a >= 0）均对区间单调非减，且与 BigInteger.shiftRight 一致。
                val shift = sb.toInt()
                val out = ArrayList<Iv>(ra0.size)
                for (iv in ra0) {
                    val a1 = iv.lo
                    val a2 = iv.hi - one
                    out += Iv(a1.shiftRight(shift), a2.shiftRight(shift) + one)
                }
                return Domain.Ints(mergeRanges(out))
            }
            return null
        }
        else -> Unit
    }

    val ra = if (ra0.size * rb0.size > MAX_INTERVAL_PAIRS) bbox(ra0) else ra0
    val rb = if (ra0.size * rb0.size > MAX_INTERVAL_PAIRS) bbox(rb0) else rb0
    val out = ArrayList<Iv>(ra.size * rb.size)

    for (x in ra) {
        val a1 = x.lo
        val a2 = x.hi - one
        for (y in rb) {
            val b1 = y.lo
            val b2 = y.hi - one
            when (op) {
                BinOp.Add -> {
                    val lo = a1 + b1
                    val hi = a2 + b2 + one
                    if (bounds != null && (lo < bounds.first || hi > bounds.second)) return null
                    out += Iv(lo, hi)
                }
                BinOp.Sub -> {
                    val lo = a1 - b2
                    val hi = a2 - b1 + one
                    if (bounds != null && (lo < bounds.first || hi > bounds.second)) return null
                    out += Iv(lo, hi)
                }
                BinOp.Mul -> {
                    val p1 = a1 * b1
                    val p2 = a1 * b2
                    val p3 = a2 * b1
                    val p4 = a2 * b2
                    val minP = p1.min(p2).min(p3).min(p4)
                    val maxP = p1.max(p2).max(p3).max(p4)
                    if (bounds != null && (minP < bounds.first || maxP >= bounds.second)) return null
                    out += Iv(minP, maxP + one)
                }
                BinOp.Div -> {
                    if (b1 <= zero && b2 >= zero) return null
                    if (bits != null && bits.arith == NumArith.Signed && a1 == bounds!!.first && b1 <= negOne && b2 >= negOne) return null
                    val q1 = a1.divide(b1)
                    val q2 = a1.divide(b2)
                    val q3 = a2.divide(b1)
                    val q4 = a2.divide(b2)
                    val minQ = q1.min(q2).min(q3).min(q4)
                    val maxQ = q1.max(q2).max(q3).max(q4)
                    if (bounds != null && (minQ < bounds.first || maxQ >= bounds.second)) return null
                    out += Iv(minQ, maxQ + one)
                }
                BinOp.Mod -> {
                    if (b1 <= zero && b2 >= zero) return null
                    if (bits != null && bits.arith == NumArith.Signed && a1 == bounds!!.first && b1 <= negOne && b2 >= negOne) return null
                    if (a1 == a2 && b1 == b2) {
                        val r = a1.remainder(b1)
                        out += Iv(r, r + one)
                    } else {
                        val m = b1.abs().max(b2.abs())
                        val lo = if (a1 >= zero) zero else (m - one).negate().max(a1)
                        val hi = (if (a2 <= zero) zero else (m - one).min(a2)) + one
                        if (bounds != null && (lo < bounds.first || hi > bounds.second)) return null
                        if (lo >= hi) return null
                        out += Iv(lo, hi)
                    }
                }
                else -> return null
            }
        }
    }
    return Domain.Ints(mergeRanges(out))
}

private fun Check.builtinIntDomain(name: String, args: List<StandardExpr>, ty: SemaType.Bits): Domain.Ints? = when (name) {
    "len" -> Domain.Ints(listOf(Iv(BigInteger.ZERO, I32_HI)))
    "abs" -> {
        val rs = (args.singleOrNull()?.let { exprDomains[it] } as? Domain.Ints)?.ranges ?: return null
        if (rs.isEmpty()) return Domain.Ints(emptyList())
        val bounds = intBoundsOf(ty) ?: return null
        val zero = BigInteger.ZERO
        val one = BigInteger.ONE
        val out = ArrayList<Iv>(rs.size)
        for (iv in rs) {
            val a1 = iv.lo
            val a2 = iv.hi - one
            if (ty.arith == NumArith.Signed && a1 == bounds.first) return null
            out += when {
                a1 >= zero -> Iv(a1, a2 + one)
                a2 <= zero -> Iv(a2.negate(), a1.negate() + one)
                else -> Iv(zero, a1.negate().max(a2) + one)
            }
        }
        Domain.Ints(mergeRanges(out))
    }
    "min", "max" -> {
        if (args.size != 2) return null
        val ra = (exprDomains[args[0]] as? Domain.Ints)?.ranges ?: return null
        val rb = (exprDomains[args[1]] as? Domain.Ints)?.ranges ?: return null
        if (ra.isEmpty() || rb.isEmpty()) return Domain.Ints(emptyList())
        val one = BigInteger.ONE
        val a1 = ra.first().lo
        val a2 = ra.last().hi - one
        val b1 = rb.first().lo
        val b2 = rb.last().hi - one
        val (lo, hi) = if (name == "min") a1.min(b1) to (a2.min(b2) + one) else a1.max(b1) to (a2.max(b2) + one)
        Domain.Ints(listOf(Iv(lo, hi)))
    }
    else -> null
}

// ---------------------------------------------------------------- 条件细化（变量 + 非身份字段）

/** 条件可细化的目标：裸绑定符号或非身份 struct / 元组的单层字段读。 */
internal sealed class RefineTarget {
    abstract val rootSym: Symbol
    class Var(val sym: Symbol) : RefineTarget() { override val rootSym: Symbol get() = sym }
    class Field(val sym: Symbol, val field: String) : RefineTarget() { override val rootSym: Symbol get() = sym }
}

internal fun Check.refineTargetOf(e: StandardExpr): RefineTarget? =
    bareTrackedSym(e)?.let { RefineTarget.Var(it) }
        ?: bareTrackedField(e)?.let { (sym, f) -> RefineTarget.Field(sym, f) }

private fun Check.recordBoolNameCond(expr: NameExpr, sym: Symbol) {
    val base = snapshotDomains()
    val t = copyFlowState(base)
    val f = copyFlowState(base)
    refineInPlace(t, sym, SemaType.Bool, Domain.Ctor(setOf("true")))
    refineInPlace(f, sym, SemaType.Bool, Domain.Ctor(setOf("false")))
    condStates[expr] = CondStates(t, f)
}

private fun Check.recordBoolFieldCond(expr: FieldExpr, sym: Symbol, field: String) {
    val base = snapshotDomains()
    val t = copyFlowState(base)
    val f = copyFlowState(base)
    refineFieldInPlace(t, sym, field, SemaType.Bool, Domain.Ctor(setOf("true")))
    refineFieldInPlace(f, sym, field, SemaType.Bool, Domain.Ctor(setOf("false")))
    condStates[expr] = CondStates(t, f)
}

private fun Check.recordNotCond(expr: NotExpr) {
    val inner = condStates[expr.inner]
    if (inner != null) condStates[expr] = CondStates(inner.whenFalse, inner.whenTrue)
    else condStates.remove(expr)
}

private fun flipCompare(op: BinOp): BinOp = when (op) {
    BinOp.Lt -> BinOp.Gt
    BinOp.Le -> BinOp.Ge
    BinOp.Gt -> BinOp.Lt
    BinOp.Ge -> BinOp.Le
    else -> op
}

private fun compareIntConstraints(
    op: BinOp,
    other: List<Iv>,
    fullLo: BigInteger,
    fullHi: BigInteger,
): Pair<Domain.Ints?, Domain.Ints?> {
    if (other.isEmpty()) return null to null
    val one = BigInteger.ONE
    val oMin = other.first().lo
    val oMax = other.last().hi - one
    val isSingle = other.size == 1 && other[0].hi - other[0].lo == one
    val fullRange = listOf(Iv(fullLo, fullHi))
    fun rng(lo: BigInteger, hi: BigInteger): Domain.Ints {
        val cLo = lo.max(fullLo)
        val cHi = hi.min(fullHi)
        return if (cLo < cHi) Domain.Ints(listOf(Iv(cLo, cHi))) else Domain.Ints(emptyList())
    }
    fun eqDom() = Domain.Ints(intersectRanges(fullRange, other))
    fun complement() = Domain.Ints(subtractRanges(fullRange, other))
    return when (op) {
        BinOp.Lt -> rng(fullLo, oMax) to rng(oMin, fullHi)
        BinOp.Le -> rng(fullLo, oMax + one) to rng(oMin + one, fullHi)
        BinOp.Gt -> rng(oMin + one, fullHi) to rng(fullLo, oMax + one)
        BinOp.Ge -> rng(oMin, fullHi) to rng(fullLo, oMax)
        BinOp.Eq -> eqDom() to (if (isSingle) complement() else null)
        BinOp.Ne -> (if (isSingle) complement() else null) to eqDom()
        else -> null to null
    }
}

private fun Check.canSubtractCtor(ty: SemaType, names: Set<String>): Boolean {
    if (names.size != 1) return false
    return when (ty) {
        SemaType.Bool, SemaType.Tribool -> true
        is SemaType.Variant -> variantOf(ty.name, names.first())?.payload == null
        else -> false
    }
}

/**
 * 比较表达式（== / != / < / <= / > / >=）的条件细化（支持任意整数宽度、char、bool、变体与非身份字段）。
 *
 * 跨宽度整数比较（如 `x: u8 < 5`、其中 `5` 物化为 `i32`）按 [promoteCompare] 的实际提升类型校验保值性：
 * 仅当两侧已知值域全部落在提升类型值域内（无符号位重解释）时细化；同宽异号（如 `i32 < u32`）或
 * 负数与无符号比较（`u64 < -1`）保守放弃。
 */
internal fun Check.recordCompareCond(
    expr: BinaryExpr,
    lTy: SemaType,
    rTy: SemaType,
    leftTarget: RefineTarget?,
    leftVerBeforeRight: Int,
) {
    condStates.remove(expr)
    if (kindOf(lTy) == null || kindOf(rTy) == null || lTy is SemaType.PseudoInt || rTy is SemaType.PseudoInt) return
    val bothIntLike = (isIntBits(lTy) || lTy == SemaType.Char) && (isIntBits(rTy) || rTy == SemaType.Char)
    if (!bothIntLike && lTy != rTy) return

    val leftValid = leftTarget != null &&
        leftTarget.rootSym !in pinned &&
        aliasKey(leftTarget.rootSym) !in pinned &&
        (domainVersion[leftTarget.rootSym] ?: 0) == leftVerBeforeRight
    val rightTarget = refineTargetOf(expr.right)
    if (!leftValid && rightTarget == null) return
    if (leftValid && rightTarget != null) {
        val same = when {
            leftTarget is RefineTarget.Var && rightTarget is RefineTarget.Var ->
                aliasKey(leftTarget.sym) === aliasKey(rightTarget.sym)
            leftTarget is RefineTarget.Field && rightTarget is RefineTarget.Field ->
                aliasKey(leftTarget.sym) === aliasKey(rightTarget.sym) && leftTarget.field == rightTarget.field
            else -> false
        }
        if (same) return
    }

    val lFull = fullDomain(lTy)
    val rFull = fullDomain(rTy)
    val lDom = domainForType(exprDomains[expr.left], lTy) ?: lFull
    val rDom = domainForType(exprDomains[expr.right], rTy) ?: rFull

    val base = snapshotDomains()
    val t = copyFlowState(base)
    val f = copyFlowState(base)
    var changed = false

    fun applyTarget(target: RefineTarget, targetTy: SemaType, pair: Pair<Domain?, Domain?>) {
        fun one(state: FlowState, d: Domain?) {
            if (d == null) return
            val ok = when (target) {
                is RefineTarget.Var -> refineInPlace(state, target.sym, targetTy, d)
                is RefineTarget.Field -> refineFieldInPlace(state, target.sym, target.field, targetTy, d)
            }
            if (ok) changed = true
        }
        one(t, pair.first)
        one(f, pair.second)
    }

    if (bothIntLike && lDom is Domain.Ints && rDom is Domain.Ints) {
        val lRanges = lDom.ranges ?: return
        val rRanges = rDom.ranges ?: return
        if (lTy != rTy) {
            val promo = promoteCompare(lTy, rTy) ?: return
            val (pLo, pHi) = intBoundsOf(promo) ?: return
            // 仅当两侧当前区间全部落在提升类型值域内（扩展完全保值，不发生符号位重解释）才细化。
            if (lRanges.any { it.lo < pLo || it.hi > pHi } || rRanges.any { it.lo < pLo || it.hi > pHi }) return
        }
        val (lLo, lHi) = intBoundsOf(lTy) ?: return
        val (rLo, rHi) = intBoundsOf(rTy) ?: return
        if (leftValid) {
            applyTarget(leftTarget, lTy, compareIntConstraints(expr.op, rRanges, lLo, lHi))
        }
        if (rightTarget != null) {
            applyTarget(rightTarget, rTy, compareIntConstraints(flipCompare(expr.op), lRanges, rLo, rHi))
        }
    } else if (lTy == rTy && lDom is Domain.Ctor && rDom is Domain.Ctor && (expr.op == BinOp.Eq || expr.op == BinOp.Ne)) {
        fun ctorPair(other: Domain.Ctor): Pair<Domain?, Domain?> {
            val eqTrue: Domain = other
            val eqFalse: Domain? = if (canSubtractCtor(lTy, other.names!!)) subtract(lFull, other) else null
            return if (expr.op == BinOp.Eq) eqTrue to eqFalse else eqFalse to eqTrue
        }
        if (leftValid) applyTarget(leftTarget, lTy, ctorPair(rDom))
        if (rightTarget != null) applyTarget(rightTarget, rTy, ctorPair(lDom))
    }

    if (changed) condStates[expr] = CondStates(t, f)
}

// ---------------------------------------------------------------- 循环写扫描与有限集不动点

/** 循环内对外层变量的单条普通赋值（携带该点可见的内层局部遮蔽映射）。 */
internal class LoopAssign(
    val rhs: StandardExpr,
    val localVals: Map<String, StandardExpr?>,
)

/** 循环内可能的写点分类：普通赋值（可求闭域不动点）、硬写（rw / 并行 / 复合 / pin）、字段写、pin。 */
internal class LoopWrites(
    val simpleAssigns: Map<String, List<LoopAssign>>,
    val hardWrites: Set<String>,
    val fieldWrites: Set<String>,
    val pinnedNames: Set<String>,
) {
    val allWrittenNames: Set<String> get() = simpleAssigns.keys + hardWrites + pinnedNames
}

/** 进循环前扫描所有可能的写点：区分普通整变量赋值与 rw / pin / 复合 / 并行 / 字段写。 */
internal fun Check.collectLoopWrites(cond: StandardExpr?, body: Block, invariant: StandardExpr? = null): LoopWrites {
    val simpleAssigns = HashMap<String, MutableList<LoopAssign>>()
    val hardWrites = HashSet<String>()
    val fieldWrites = HashSet<String>()
    val pinnedNames = HashSet<String>()

    fun bareName(e: StandardExpr): String? {
        var cur = e
        while (true) {
            cur = when (cur) {
                is GroupExpr -> cur.inner
                is NamedArgExpr -> cur.value
                else -> break
            }
        }
        return (cur as? NameExpr)?.name
    }

    fun rootNameOfLValue(lv: LValue): String? = when (lv) {
        is NameLValue -> lv.name
        is FieldLValue -> rootNameOfLValue(lv.receiver)
        is IndexLValue -> rootNameOfLValue(lv.receiver)
        else -> null
    }

    fun notePatternShadows(p: Pattern, locals: MutableMap<String, StandardExpr?>) {
        when (p) {
            is Pattern.Name -> {
                if (p.inner == null && p.name !in variants) locals[p.name] = null
                p.inner?.let { notePatternShadows(it, locals) }
            }
            is Pattern.Result -> notePatternShadows(p.inner, locals)
            is Pattern.Struct -> p.fields.forEach { notePatternShadows(it.second, locals) }
            is Pattern.Tuple -> p.elements.forEach { notePatternShadows(it, locals) }
            is Pattern.Or -> p.alternatives.forEach { notePatternShadows(it, locals) }
            else -> Unit
        }
    }

    val scanner = object {
        fun scanLValueSubExprs(lv: LValue, locals: MutableMap<String, StandardExpr?>) {
            when (lv) {
                is NameLValue -> Unit
                is TupleLValue -> lv.targets.forEach { scanLValueSubExprs(it, locals) }
                is FieldLValue -> scanLValueSubExprs(lv.receiver, locals)
                is IndexLValue -> {
                    scanLValueSubExprs(lv.receiver, locals)
                    scanExpr(lv.index, locals)
                }
                is DerefLValue -> scanExpr(lv.expr, locals)
            }
        }

        fun scanBlock(b: Block, parentLocals: Map<String, StandardExpr?>) {
            val locals = HashMap(parentLocals)
            for (s in b.stmts) scanStmt(s, locals)
        }

        fun scanStmt(s: Stmt, locals: MutableMap<String, StandardExpr?>) {
            when (s) {
                is BindStmt -> {
                    scanExpr(s.value, locals)
                    if (s.names != null) {
                        s.names.forEach { notePatternShadows(it, locals) }
                    } else {
                        locals[s.name] = if (s.kind == BindKind.Val) s.value else null
                    }
                }
                is AssignStmt -> {
                    when (val t = s.target) {
                        is NameLValue -> {
                            if (t.name !in locals) {
                                if (s.op == null) {
                                    simpleAssigns.getOrPut(t.name) { ArrayList() }
                                        .add(LoopAssign(s.value, HashMap(locals)))
                                } else {
                                    hardWrites += t.name
                                }
                            }
                        }
                        is TupleLValue -> {
                            for (sub in t.targets) {
                                if (sub is NameLValue && sub.name !in locals) hardWrites += sub.name
                                else if (sub is FieldLValue) rootNameOfLValue(sub)?.let {
                                    if (it !in locals) fieldWrites += it
                                }
                                scanLValueSubExprs(sub, locals)
                            }
                        }
                        is FieldLValue -> {
                            rootNameOfLValue(t)?.let { if (it !in locals) fieldWrites += it }
                            scanLValueSubExprs(t.receiver, locals)
                        }
                        is IndexLValue -> {
                            scanLValueSubExprs(t.receiver, locals)
                            scanExpr(t.index, locals)
                        }
                        is DerefLValue -> scanExpr(t.expr, locals)
                    }
                    scanExpr(s.value, locals)
                }
                is ExprStmt -> scanExpr(s.expr, locals)
                is AssertStmt -> scanExpr(s.cond, locals)
                is UnsupportedStmt, is DeclStmt -> Unit
            }
        }

        fun markArgWrite(arg: StandardExpr, locals: Map<String, StandardExpr?>) {
            bareName(arg)?.let { n -> if (n !in locals) hardWrites += n }
        }

        fun scanCallWrites(call: CallExpr, locals: Map<String, StandardExpr?>) {
            val callee = unwrapGroup(call.callee)
            when (callee) {
                is NameExpr -> {
                    val sym = lookupQuiet(callee.name)
                    when {
                        sym is BuiltinSymbol -> Unit
                        sym is FunSymbol -> {
                            if (sym.paramKinds.any { it != BindKind.Val }) {
                                val hasNamed = call.args.any { it is NamedArgExpr }
                                if (hasNamed) {
                                    call.args.forEach { markArgWrite(it, locals) }
                                } else {
                                    call.args.forEachIndexed { i, arg ->
                                        if (sym.paramKinds.getOrNull(i) != BindKind.Val) markArgWrite(arg, locals)
                                    }
                                }
                            }
                        }
                        callee.name in genericFuns -> {
                            val decl = genericFuns[callee.name]!!
                            if (decl.params.any { it.kind != BindKind.Val }) {
                                call.args.forEach { markArgWrite(it, locals) }
                            }
                        }
                        else -> call.args.forEach { markArgWrite(it, locals) }
                    }
                }
                is FieldExpr -> {
                    val sym = lookupQuiet(callee.field)
                    val allVal = when {
                        sym is BuiltinSymbol -> true
                        sym is FunSymbol -> sym.paramKinds.all { it == BindKind.Val }
                        callee.field in genericFuns -> genericFuns[callee.field]!!.params.all { it.kind == BindKind.Val }
                        else -> false
                    }
                    if (!allVal) {
                        markArgWrite(callee.receiver, locals)
                        call.args.forEach { markArgWrite(it, locals) }
                    }
                }
                is BuiltinPathExpr -> Unit
                else -> call.args.forEach { markArgWrite(it, locals) }
            }
        }

        fun scanExpr(e: StandardExpr, locals: MutableMap<String, StandardExpr?>) {
            when (e) {
                is IntLit, is FloatLit, is StringLit, is CharLit, is BoolLit, is TriboolLit,
                is NameExpr, is GlobalPathExpr, is BuiltinPathExpr,
                is BreakExpr, is ContinueExpr, is UnsupportedExpr, is DslWordExpr -> Unit
                is GroupExpr -> scanExpr(e.inner, locals)
                is UnaryMinus -> scanExpr(e.inner, locals)
                is NotExpr -> scanExpr(e.inner, locals)
                is CastExpr -> scanExpr(e.inner, locals)
                is FieldExpr -> scanExpr(e.receiver, locals)
                is DerefExpr -> scanExpr(e.receiver, locals)
                is MutNewExpr -> scanExpr(e.value, locals)
                is WrapExpr -> scanExpr(e.inner, locals)
                is FnAddrExpr -> scanExpr(e.operand, locals)
                is NamedArgExpr -> scanExpr(e.value, locals)
                is BinaryExpr -> { scanExpr(e.left, locals); scanExpr(e.right, locals) }
                is IndexExpr -> { scanExpr(e.receiver, locals); scanExpr(e.index, locals) }
                is OrChain -> {
                    scanExpr(e.head, locals)
                    e.links.forEach { scanExpr(it.expr, locals) }
                }
                is ArrayLit -> e.elements.forEach { scanExpr(it, locals) }
                is TupleExpr -> e.elements.forEach { scanExpr(it.expr, locals) }
                is NewExpr -> e.fields.forEach { scanExpr(it.second, locals) }
                is MapLit -> e.entries.forEach { (k, v) -> scanExpr(k, locals); scanExpr(v, locals) }
                is ResultExpr -> e.args.forEach { scanExpr(it, locals) }
                is ReturnExpr -> e.value?.let { scanExpr(it, locals) }
                is LeaveExpr -> e.value?.let { scanExpr(it, locals) }
                is FailExpr -> e.value?.let { scanExpr(it, locals) }
                is BlockExpr -> scanBlock(e.block, locals)
                is PinExpr -> {
                    if (e.name !in locals) {
                        pinnedNames += e.name
                        hardWrites += e.name
                    }
                    scanBlock(e.body, locals)
                }
                is WithEnvExpr -> {
                    scanExpr(e.value, locals)
                    scanBlock(e.body, locals)
                }
                is IfExpr -> {
                    scanExpr(e.cond, locals)
                    scanBlock(e.thenBlock, locals)
                    e.elseBlock?.let { scanBlock(it, locals) }
                }
                is WhileExpr -> {
                    scanExpr(e.cond, locals)
                    e.invariant?.let { scanExpr(it, locals) }
                    scanBlock(e.body, locals)
                }
                is ForExpr -> {
                    scanExpr(e.start, locals)
                    e.end?.let { scanExpr(it, locals) }
                    val inner = HashMap(locals)
                    inner[e.name] = null
                    scanBlock(e.body, inner)
                }
                is MatchExpr -> {
                    scanExpr(e.scrutinee, locals)
                    for (arm in e.arms) {
                        val armLocals = HashMap(locals)
                        notePatternShadows(arm.pattern, armLocals)
                        arm.guard?.let { scanExpr(it, armLocals) }
                        scanExpr(arm.result, armLocals)
                    }
                }
                is LambdaExpr -> {
                    val lamLocals = HashMap(locals)
                    e.params.forEach { (pn, _) -> lamLocals[pn] = null }
                    scanBlock(e.body, lamLocals)
                    e.tailExpr?.let { scanExpr(it, lamLocals) }
                }
                is CallExpr -> {
                    scanExpr(e.callee, locals)
                    e.args.forEach { scanExpr(it, locals) }
                    scanCallWrites(e, locals)
                }
            }
        }
    }

    val topLocals = HashMap<String, StandardExpr?>()
    cond?.let { scanner.scanExpr(it, topLocals) }
    invariant?.let { scanner.scanExpr(it, topLocals) }
    scanner.scanBlock(body, topLocals)
    return LoopWrites(simpleAssigns, hardWrites, fieldWrites, pinnedNames)
}

/**
 * 入循环前处理循环写点：
 * - 对仅经普通赋值改写的闭域构造器 var（variant / bool / Result），求「初值 ∪ 循环内全部赋值」的
 *   有限集不动点并保持在 [valueDomains] 中（同时返回不变量映射供离开循环后保留）；
 * - 其余可能被改写的非 val 绑定、被 pin 的绑定、字段域与载荷域按保守纪律失效。
 */
internal fun Check.invalidateLoopWrites(writes: LoopWrites): IdentityHashMap<Symbol, Domain.Ctor> {
    val invariants = IdentityHashMap<Symbol, Domain.Ctor>()
    fun isMutable(sym: Symbol): Boolean = when (sym) {
        is LocalSymbol -> sym.kind != BindKind.Val
        is ParamSymbol -> sym.kind != BindKind.Val
        else -> false
    }

    // 1. 先清理受影响的非 val 字段域与载荷域（以及被 pin 的任何绑定）。
    val fieldDrop = ArrayList<Symbol>()
    for ((sym, _) in fieldDomains) {
        val hit = sym.name in writes.pinnedNames ||
            (isMutable(sym) && (sym.name in writes.fieldWrites || sym.name in writes.allWrittenNames))
        if (hit) fieldDrop += sym
    }
    for (sym in fieldDrop) {
        markDomainMutated(sym)
        fieldDomains.remove(sym)
    }

    val payloadDrop = ArrayList<Symbol>()
    for ((sym, _) in payloadDomains) {
        val hit = sym.name in writes.pinnedNames || (isMutable(sym) && sym.name in writes.allWrittenNames)
        if (hit) payloadDrop += sym
    }
    for (sym in payloadDrop) {
        markDomainMutated(sym)
        payloadDomains.remove(sym)
    }

    // 2. 分拣 valueDomains 中被循环改写的符号：闭域普通赋值 var 进入不动点候选，其余直接失效。
    val ctorVars = ArrayList<Symbol>()
    val cur = IdentityHashMap<Symbol, Domain.Ctor?>()
    val hardDrop = ArrayList<Symbol>()
    for ((sym, dom) in valueDomains) {
        if (sym.name in writes.pinnedNames) {
            hardDrop += sym
            continue
        }
        if (!isMutable(sym)) continue
        if (sym.name in writes.hardWrites) {
            hardDrop += sym
            continue
        }
        if (sym.name !in writes.simpleAssigns) continue
        val closedType = sym.type is SemaType.Variant || sym.type == SemaType.Bool || sym.type == SemaType.Tribool
        if (closedType && dom is Domain.Ctor && dom.names != null) {
            ctorVars += sym
            cur[sym] = dom
        } else {
            hardDrop += sym
        }
    }
    for (sym in hardDrop) {
        markDomainMutated(sym)
        valueDomains.remove(sym)
    }

    // 3. 闭域 var 有限集不动点迭代：初值 ∪ 循环内每次赋值的构造器集合。
    if (ctorVars.isNotEmpty()) {
        val summaryLookup: (FunDecl) -> FunReturnSummary? = { funReturnSummaries[it] }
        fun buildLocalMap(localVals: Map<String, StandardExpr?>, targetTy: SemaType): Map<String, Domain.Ctor?> {
            // 先把外层全部在作用域内的局部/形参名占坑为 null（防同名形参/局部被误当成变体构造器），
            // 再回填已知的外层值域与正在迭代的 cur。
            val m = HashMap<String, Domain.Ctor?>()
            for (scope in scopes) {
                for ((n, s) in scope) {
                    if (s !is LocalSymbol && s !is ParamSymbol) continue
                    val key = aliasKey(s)
                    m[n] = when {
                        s in pinned || key in pinned -> null
                        s in cur -> if (s.type == targetTy) cur[s] else null
                        s.type == targetTy -> valueDomains[key] as? Domain.Ctor
                        else -> null
                    }
                }
            }
            // 内层局部遮蔽优先：val 展开求值，var/形参/模式绑定置 null。
            for ((n, rhs) in localVals) {
                m[n] = rhs?.let { evalStaticCtor(it, targetTy, m, summaryLookup, 0) }
            }
            return m
        }

        var changed = true
        var iter = 0
        while (changed && iter < 32) {
            changed = false
            iter++
            for (sym in ctorVars) {
                val prev = cur[sym] ?: continue
                var acc: Domain.Ctor? = prev
                for (assign in writes.simpleAssigns[sym.name].orEmpty()) {
                    val locals = buildLocalMap(assign.localVals, sym.type)
                    val rhsDom = evalStaticCtor(assign.rhs, sym.type, locals, summaryLookup, 0)
                    if (rhsDom == null || rhsDom.names == null) {
                        acc = null
                        break
                    }
                    val merged = union(acc!!, rhsDom) as? Domain.Ctor
                    if (merged == null || merged.names == null) {
                        acc = null
                        break
                    }
                    acc = merged
                }
                val same = if (acc == null) false else acc.names == prev.names
                if (!same) {
                    cur[sym] = acc
                    changed = true
                }
            }
        }

        for (sym in ctorVars) {
            markDomainMutated(sym)
            val finalDom = cur[sym]?.let { domainForType(it, sym.type) as? Domain.Ctor }
            if (finalDom != null && isBounded(finalDom)) {
                valueDomains[sym] = finalDom
                invariants[sym] = finalDom
            } else {
                valueDomains.remove(sym)
            }
        }
    }
    return invariants
}

/** 兜底防线：离开循环时剔除循环检查期间版本号确实增长过的外层绑定（已证循环不变量的闭域 var 保留）。 */
internal fun Check.dropMutatedSince(
    state: FlowState,
    versionsBefore: IdentityHashMap<Symbol, Int>,
    loopInvariants: IdentityHashMap<Symbol, Domain.Ctor> = IdentityHashMap(),
): FlowState {
    val vars = DomainMap()
    for ((sym, dom) in state.vars) {
        if ((domainVersion[sym] ?: 0) == (versionsBefore[sym] ?: 0)) {
            vars[sym] = dom
        } else {
            loopInvariants[sym]?.let { vars[sym] = it }
        }
    }
    val fields = FieldDomainMap()
    for ((sym, fmap) in state.fields) {
        if ((domainVersion[sym] ?: 0) == (versionsBefore[sym] ?: 0)) fields[sym] = fmap.toMutableMap()
    }
    val payloads = PayloadDomainMap()
    for ((sym, p) in state.payloads) {
        if ((domainVersion[sym] ?: 0) == (versionsBefore[sym] ?: 0)) payloads[sym] = p
    }
    return FlowState(vars, fields, payloads)
}

internal fun Check.snapshotVersions(state: FlowState): IdentityHashMap<Symbol, Int> {
    val out = IdentityHashMap<Symbol, Int>()
    for ((sym, _) in state.vars) out[sym] = domainVersion[sym] ?: 0
    for ((sym, _) in state.fields) out[sym] = domainVersion[sym] ?: 0
    for ((sym, _) in state.payloads) out[sym] = domainVersion[sym] ?: 0
    return out
}

/** `for i in start..end`（体内未写 i）的循环变量范围：[min(start), max(end))。 */
internal fun Check.forRangeDomain(start: StandardExpr, end: StandardExpr): Domain.Ints? {
    val sRanges = (exprDomains[start] as? Domain.Ints)?.ranges
    val eRanges = (exprDomains[end] as? Domain.Ints)?.ranges
    if (sRanges == null && eRanges == null) return null
    if ((sRanges != null && sRanges.isEmpty()) || (eRanges != null && eRanges.isEmpty())) return null
    val one = BigInteger.ONE
    val lo = sRanges?.first()?.lo ?: I32_LO
    val hi = eRanges?.last()?.let { it.hi - one } ?: (I32_HI - one)
    if (lo >= hi) return null
    return Domain.Ints(listOf(Iv(lo, hi)))
}

/** `for x in #[e1, e2, ...]`（体内未写 x）的循环变量域：各元素值域的并集。 */
internal fun Check.forArrayLitDomain(start: StandardExpr, elemTy: SemaType): Domain? {
    if (kindOf(elemTy) == null) return null
    val lit = unwrapGroup(start) as? ArrayLit ?: return null
    if (lit.elements.isEmpty()) return null
    var acc: Domain = Domain.Empty
    for (el in lit.elements) {
        val d = domainForType(exprDomains[el], elemTy) ?: return null
        acc = union(acc, d)
    }
    return if (isBounded(acc)) acc else null
}

// ---------------------------------------------------------------- 控制流落尾判定（含 break / continue）

internal fun Check.blockNeverFallsThrough(block: Block): Boolean =
    block.stmts.any { stmtNeverFallsThrough(it) }

private fun Check.stmtNeverFallsThrough(stmt: Stmt): Boolean = when (stmt) {
    // pin/with 块透明:体内不落尾即整体不落尾(经 ExprStmt 进入 exprNeverFallsThrough)。
    is ExprStmt -> exprNeverFallsThrough(stmt.expr)
    else -> false
}

internal fun Check.exprNeverFallsThrough(e: StandardExpr): Boolean = when (e) {
    is ReturnExpr, is LeaveExpr, is BreakExpr, is ContinueExpr -> true
    is FailExpr -> e.value != null
    is GroupExpr -> exprNeverFallsThrough(e.inner)
    is IfExpr -> e.elseBlock != null && blockNeverFallsThrough(e.thenBlock) && blockNeverFallsThrough(e.elseBlock)
    is BlockExpr -> blockNeverFallsThrough(e.block)
    is PinExpr -> blockNeverFallsThrough(e.body)
    is WithEnvExpr -> blockNeverFallsThrough(e.body)
    is MatchExpr -> e.arms.isNotEmpty() && e.exhaustive && e.arms.all { it.unreachable || exprNeverFallsThrough(it.result) }
    is CallExpr -> {
        val callee = unwrapGroup(e.callee) as? NameExpr
        if ((callee?.symbol as? BuiltinSymbol)?.name == "run" && e.args.size == 1 && e.args[0] is LambdaExpr) {
            blockNeverFallsThrough((e.args[0] as LambdaExpr).asInlineBlock())
        } else false
    }
    else -> false
}

// ---------------------------------------------------------------- Core 优化桥接（BoundsProve / 未写 var 降级）

/** 若 [e] 在 ValueFlow 中具有非空整数区间，返回外包络半开区间 [lo, hi)；否则 null。 */
internal fun Check.provenIntRangeOf(e: StandardExpr): Pair<BigInteger, BigInteger>? {
    val rs = (exprDomains[e] as? Domain.Ints)?.ranges?.takeIf { it.isNotEmpty() } ?: return null
    return rs.first().lo to rs.last().hi
}

/**
 * 把作用域内从未被写入（无赋值、无 rw 实参、无 pin）的普通 `var` 绑定标记为 [BindStmt.effectivelyVal]，
 * Desugar 据此产出 `BindKind.Val`，让 Stackify / StackifyLambda / BoundsProve / NoHeap 直接受益。
 * 必须在全部函数体与常量检查结束后调用（确保 [Check.writtenSymbols] 完整）。
 */
internal fun Check.markUnwrittenVarsEffectivelyVal(program: Program) {
    val walker = object {
        fun walkBlock(b: Block) = b.stmts.forEach(::walkStmt)
        fun walkStmt(s: Stmt) {
            when (s) {
                is BindStmt -> {
                    val sym = s.symbol
                    if (s.names == null && s.kind == BindKind.Var && sym != null && sym !in writtenSymbols) {
                        s.effectivelyVal = true
                    }
                    walkExpr(s.value)
                }
                is AssignStmt -> {
                    walkLValue(s.target)
                    walkExpr(s.value)
                }
                is ExprStmt -> walkExpr(s.expr)
                is AssertStmt -> walkExpr(s.cond)
                is UnsupportedStmt, is DeclStmt -> Unit
            }
        }
        fun walkLValue(lv: LValue) {
            when (lv) {
                is NameLValue -> Unit
                is TupleLValue -> lv.targets.forEach(::walkLValue)
                is FieldLValue -> walkLValue(lv.receiver)
                is IndexLValue -> { walkLValue(lv.receiver); walkExpr(lv.index) }
                is DerefLValue -> walkExpr(lv.expr)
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
                is IfExpr -> {
                    walkExpr(e.cond)
                    walkBlock(e.thenBlock)
                    e.elseBlock?.let(::walkBlock)
                }
                is WhileExpr -> { walkExpr(e.cond); e.invariant?.let(::walkExpr); walkBlock(e.body) }
                is ForExpr -> {
                    walkExpr(e.start)
                    e.end?.let(::walkExpr)
                    walkBlock(e.body)
                }
                is MatchExpr -> {
                    walkExpr(e.scrutinee)
                    for (arm in e.arms) {
                        arm.guard?.let(::walkExpr)
                        walkExpr(arm.result)
                    }
                }
                is LambdaExpr -> {
                    walkBlock(e.body)
                    e.tailExpr?.let(::walkExpr)
                }
                is CallExpr -> {
                    walkExpr(e.callee)
                    e.args.forEach(::walkExpr)
                }
                else -> Unit
            }
        }
    }
    for (d in program.decls) {
        when (d) {
            is FunDecl -> if (!d.isFfi && d.hasBody) walker.walkBlock(d.body)
            is ConstDecl -> (d.value as? StandardExpr)?.let(walker::walkExpr)
            else -> Unit
        }
    }
}
