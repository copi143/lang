package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Diag
import lumos.shared.diag.Span
import kotlin.collections.*

/**
 * 带类型的绑定(`n: T` / `_: T`)归一:按 scrutinee 的联合找到载荷类型为 T 的成员,改写为成员
 * 构造器模式([Pattern.Name] + resolvedVariant,内层是绑定名/通配)。归一之后绑定树遍历、
 * 值域分析与下降层只见标准形态——联合就是"构造器以类型命名"的 variant。只在分支顶层
 * (含顶层 or 模式的各分支)合法。
 */
private fun Check.normalizeTypedPatterns(arms: List<MatchArm>, scrut: SemaType) {
    for (arm in arms) arm.pattern = normalizeTyped(arm.pattern, scrut, top = true)
}

private fun Check.normalizeTyped(p: Pattern, scrut: SemaType, top: Boolean): Pattern = when {
    p is Pattern.Typed -> if (!top) {
        diagnostics.error(Category.Type, p.span, "带类型的绑定只能作为 match 分支的顶层模式")
        Pattern.Invalid("带类型的绑定出现在嵌套位置", p.span)
    } else {
        val union = scrut as? SemaType.Variant
        val t = resolveType(p.type)
        val member = union?.takeIf { Unions.isUnionName(it.name) }?.let { unionMember(it, t) }
        when {
            union == null || !Unions.isUnionName(union.name) -> {
                diagnostics.error(
                    Category.Type, p.span,
                    "带类型的绑定只能用于联合类型的值(这里是 ${TypeDisplay.type(scrut)})",
                )
                Pattern.Invalid("带类型的绑定用于非联合类型", p.span)
            }

            member == null -> {
                diagnostics.error(
                    Category.Type, p.span,
                    "联合 ${Unions.display(union.name)} 没有类型为 ${TypeDisplay.type(t)} 的成员",
                )
                Pattern.Invalid("带类型的绑定不是联合成员", p.span)
            }

            else -> {
                val inner = p.binder?.let { Pattern.Name(it, null, p.span) } ?: Pattern.Wildcard(p.span)
                Pattern.Name(member.name, inner, p.span).also { it.resolvedVariant = member }
            }
        }
    }

    // 顶层 or 模式:各分支分别归一(分支不得绑定,由既有规则点名)。
    top && p is Pattern.Or && p.alternatives.any { it is Pattern.Typed } ->
        Pattern.Or(p.alternatives.map { normalizeTyped(it, scrut, top = true) }, p.span)

    else -> p
}

/**
 * match 表达式与模式绑定检查（从 CheckExpr 迁出）：
 * 穷尽性判定（按 scrutinee 的静态可能性集合，见 MatchDomain）与 [bindPattern] 的模式绑定树
 * 遍历（变体/Result/struct/元组模式）。类壳见 Check.kt。
 */
/** 语法上可确定为 bool 字面量常量的表达式(用于 tribool match 臂的结果自适应)。 */
private fun Check.isBoolLiteralSyntax(e: StandardExpr): Boolean = when (val u = unwrapGroup(e)) {
    is BoolLit -> true
    is NameExpr -> {
        val s = lookupQuiet(u.name)
        s is ConstSymbol && s.type == SemaType.Bool && s.value is BoolLit
    }
    is NotExpr -> isBoolLiteralSyntax(u.inner)
    else -> false
}

internal fun Check.matchExpr(expr: MatchExpr, expected: SemaType?): SemaType {
    var scrut = expr(expr.scrutinee)
    // 伪类型 scrutinee 按梯子凝固后再走模式检查。
    scrut = settlePseudo(scrut) { materializeExpr(expr.scrutinee, it) }
    if (expr.arms.isEmpty()) {
        // 空 match 对 never(⊥) 与空 variant（无任何成员）合法：无值类型平凡穷尽。
        if (scrut == SemaType.Never || (scrut is SemaType.Variant && isEmpty(fullDomain(scrut)))) {
            expr.exhaustive = true
            return SemaType.Never
        }
        diagnostics.error(Category.Syntax, expr.span, "match 至少需要一个分支")
        return SemaType.Error
    }
    // 带类型的绑定(`n: T`)先归一成成员构造器模式,再走统一的绑定/值域/穷尽性流程。
    normalizeTypedPatterns(expr.arms, scrut)
    // 在各臂执行前立即捕获 scrutinee 的值域 / 字段域 / 载荷域与快照，避免臂体或守卫改写 var 后污染判定。
    val afterScrut = snapshotDomains()
    val scrutValid = scrut != SemaType.Error
    val scrutDom = if (scrutValid) scrutineeDomain(expr.scrutinee, scrut) else Domain.Open
    val scrutFields = exprFieldDomains[expr.scrutinee]
    val scrutPayload = exprPayloads[expr.scrutinee]
    val scrutTarget = if (scrutValid && kindOf(scrut) != null) refineTargetOf(expr.scrutinee) else null
    val scrutSymVer = scrutTarget?.let { domainVersion[it.rootSym] ?: 0 } ?: 0
    val scrutStartsNonEmpty = !isEmpty(scrutDom)

    var remaining = scrutDom
    var preArm = copyFlowState(afterScrut)
    val n = expr.arms.size
    val reachable = BooleanArray(n)
    val coveredBefore = BooleanArray(n)
    val armOuts = ArrayList<FlowState>()
    var valDomAcc: Domain? = Domain.Empty
    var valDomUnknown = false
    var fieldDomInit = false
    var fieldDomAcc: Map<String, Domain>? = null
    var payloadDomAcc: PayloadDomains? = PayloadDomains(Domain.Empty, Domain.Empty)
    var payloadDomUnknown = false
    val armTypes = mutableListOf<Triple<StandardExpr, SemaType, Span>>()

    expr.arms.forEachIndexed { i, arm ->
        push()
        bindPattern(arm.pattern, scrut)
        val m = if (scrutValid) matchedOf(arm.pattern, scrut) else Matched.ALL
        val armPossible = if (!scrutValid) Domain.Open else if (m.all) remaining else intersect(m.set, remaining)
        val isReachable = !scrutValid || !isEmpty(armPossible)
        reachable[i] = isReachable
        coveredBefore[i] = scrutValid && scrutStartsNonEmpty && isEmpty(remaining)

        restoreDomains(preArm)
        // 臂内细化：scrutinee 名字/字段（未被前面守卫改写）收窄到本臂命中的集合。
        if (scrutValid && scrutTarget != null && (domainVersion[scrutTarget.rootSym] ?: 0) == scrutSymVer &&
            (armPossible is Domain.Ctor || armPossible is Domain.Ints)
        ) {
            when (scrutTarget) {
                is RefineTarget.Var -> valueDomains[aliasKey(scrutTarget.sym)] = armPossible
                is RefineTarget.Field -> {
                    val key = aliasKey(scrutTarget.sym)
                    fieldDomains.getOrPut(key) { mutableMapOf() }[scrutTarget.field] = armPossible
                }
            }
        }
        // 模式绑定变量承接 scrutinee 的值域 / 字段域 / Result 载荷域。
        if (scrutValid) {
            when (val pat = arm.pattern) {
                is Pattern.Name -> if (pat.resolvedVariant == null && pat.inner == null) {
                    scopes.last()[pat.name]?.let { patSym ->
                        updateSymbolDomain(patSym, armPossible, mutated = false)
                        updateSymbolFields(patSym, scrutFields, mutated = false)
                        updateSymbolPayload(patSym, scrutPayload, mutated = false)
                    }
                }
                is Pattern.Result -> if (pat.qualifier == "Result") {
                    val inner = pat.inner as? Pattern.Name
                    if (inner != null && inner.resolvedVariant == null && inner.inner == null) {
                        scopes.last()[inner.name]?.let { innerSym ->
                            val payDom = if (pat.variant == "ok") scrutPayload?.ok else scrutPayload?.err
                            updateSymbolDomain(innerSym, payDom, mutated = false)
                        }
                    }
                }
                is Pattern.Struct -> if (scrutFields != null) {
                    for ((fname, sub) in pat.fields) {
                        if (sub is Pattern.Name && sub.resolvedVariant == null && sub.inner == null) {
                            scopes.last()[sub.name]?.let { subSym ->
                                updateSymbolDomain(subSym, scrutFields[fname], mutated = false)
                            }
                        }
                    }
                }
                is Pattern.Tuple -> if (scrutFields != null) {
                    pat.elements.forEachIndexed { idx, sub ->
                        if (sub is Pattern.Name && sub.resolvedVariant == null && sub.inner == null) {
                            scopes.last()[sub.name]?.let { subSym ->
                                updateSymbolDomain(subSym, scrutFields["v${idx + 1}"], mutated = false)
                            }
                        }
                    }
                }
                else -> Unit
            }
        }

        // 守卫在绑定之后求值(可用模式变量),必须是 bool。
        arm.guard?.let { g ->
            withStatementEffects(g.span, pipelineRoot = pipelineRoot(g)) {
                expect(g.span, SemaType.Bool, expr(g, expected = SemaType.Bool))
            }
            val afterGuard = snapshotDomains()
            val gc = condStates[g]
            val guardTrue = gc?.whenTrue ?: afterGuard
            val guardFalse = gc?.whenFalse ?: afterGuard
            // 守卫失败会继续试余下臂：失败路径上可能发生的副作用汇入后续臂的入口态。
            preArm = mergeDomains(preArm, guardFalse)
            restoreDomains(guardTrue)
        }

        val armExpected = expected ?: if (scrut == SemaType.Tribool && isBoolLiteralSyntax(arm.result)) {
            SemaType.Tribool
        } else null
        val t = withStatementEffects(
            arm.result.span,
            pipelineRoot = pipelineRoot(arm.result),
        ) { expr(arm.result, expected = armExpected) }
        val armExits = isDivergingType(t) || exprNeverFallsThrough(arm.result)
        armTypes += Triple(arm.result, t, arm.span)
        val armValDom = exprDomains[arm.result]
        val armFieldDom = exprFieldDomains[arm.result]
        val armPayDom = exprPayloads[arm.result]
        pop()
        val armOut = snapshotDomains()

        if (isReachable && !armExits) {
            armOuts += armOut
            if (!valDomUnknown) {
                if (armValDom == null) valDomUnknown = true
                else valDomAcc = union(valDomAcc!!, armValDom)
            }
            if (!fieldDomInit) {
                fieldDomAcc = armFieldDom
                fieldDomInit = true
            } else {
                fieldDomAcc = mergeFieldMaps(fieldDomAcc, armFieldDom)
            }
            if (!payloadDomUnknown) {
                if (armPayDom == null) payloadDomUnknown = true
                else payloadDomAcc = mergePayloads(payloadDomAcc, armPayDom)
            }
        }
        if (scrutValid && arm.guard == null) {
            remaining = if (m.all) Domain.Empty else subtract(remaining, m.set)
        }
    }

    // 全部臂检查结束后统一类型：阶段臂优先吸附伪整数字面量臂，避免臂顺序决定默认宽度。
    val phaseType = armTypes.firstNotNullOfOrNull { it.second as? SemaType.PhaseInt }
    var result: SemaType? = null
    for ((node, raw, span) in armTypes) {
        var t = raw
        val diverging = isDivergingType(t)
        val exits = diverging || exprNeverFallsThrough(node)
        if (exits && !diverging) {
            // 不可达尾字面量不是正常结果类型，但仍须完成默认物化，不能留下 PseudoInt。
            settlePseudo(t) { materializeExpr(node, it) }
            continue
        }
        if (!exits) {
            if (phaseType != null && t is SemaType.PseudoInt) {
                materializePhaseExpr(node, phaseType)
                t = phaseType
            } else {
                t = settlePseudo(t) { materializeExpr(node, it) }
            }
        }
        if (result == null) result = t
        else if (isDivergingType(result)) result = t
        else if (!exits) expect(span, result, t)
    }
    if (result == null && armTypes.isNotEmpty()) result = SemaType.Never

    val exhaustive = scrutValid && expr.arms.last().guard == null && isEmpty(remaining)
    expr.exhaustive = exhaustive
    if (scrutValid) {
        val coverage = MatchCoverage(exhaustive, describeMissing(remaining), reachable)
        checkMatchCoverage(expr, scrut, scrutDom, coverage, coveredBefore, result)
    }

    // match 之后的路径状态：汇合可达且未发散的臂；不穷尽时再汇入落空路径（带 remaining 细化）。
    val exitStates = ArrayList<FlowState>(armOuts.size + 1)
    exitStates.addAll(armOuts)
    if (!exhaustive) {
        val fallthrough = copyFlowState(preArm)
        if (scrutValid && scrutTarget != null && (domainVersion[scrutTarget.rootSym] ?: 0) == scrutSymVer &&
            (remaining is Domain.Ctor || remaining is Domain.Ints)
        ) {
            when (scrutTarget) {
                is RefineTarget.Var -> fallthrough.vars[aliasKey(scrutTarget.sym)] = remaining
                is RefineTarget.Field -> {
                    val key = aliasKey(scrutTarget.sym)
                    fallthrough.fields.getOrPut(key) { mutableMapOf() }[scrutTarget.field] = remaining
                }
            }
        }
        exitStates += fallthrough
    }
    if (exitStates.isEmpty()) {
        restoreDomains(afterScrut)
    } else {
        var merged = exitStates[0]
        for (k in 1 until exitStates.size) merged = mergeDomains(merged, exitStates[k])
        restoreDomains(merged)
    }

    if (exhaustive && !valDomUnknown && valDomAcc != null) exprDomains[expr] = valDomAcc
    else exprDomains.remove(expr)
    if (exhaustive && fieldDomAcc != null) exprFieldDomains[expr] = fieldDomAcc
    else exprFieldDomains.remove(expr)
    if (exhaustive && !payloadDomUnknown && payloadDomAcc != null) exprPayloads[expr] = payloadDomAcc
    else exprPayloads.remove(expr)

    return result ?: SemaType.Error
}

/**
 * 穷尽性诊断：任何位置（值位与语句位）的 match 都必须覆盖 scrutinee 的全部静态可能性。
 * 不打算处理剩余情况时在末尾显式写 `_ => ()`（语句位）或 `_ => 默认值`（值位）。不可达的臂给出警告。
 */
private fun Check.checkMatchCoverage(
    expr: MatchExpr,
    scrut: SemaType,
    scrutDom: Domain,
    coverage: MatchCoverage,
    coveredBefore: BooleanArray,
    result: SemaType?,
) {
    if (!coverage.exhaustive) {
        // 「未覆盖 m11」(西文前留空格)与「未覆盖其余取值」。
        val why = coverage.missing?.let { "未覆盖${if (it.first().code < 128) " " else ""}$it" } ?: "缺少兜底分支"
        when {
            scrut is SemaType.Or ->
                diagnostics.error(Category.Result, expr.span, "Result match 必须覆盖 ok 和 err:$why")
            scrut == SemaType.Bool ->
                diagnostics.error(Category.Type, expr.span, "bool match 必须覆盖 true 和 false:$why(或用 _ 兜底)")
            scrut == SemaType.Tribool ->
                diagnostics.error(Category.Type, expr.span, "tribool match 必须覆盖 true、false 和 unknown:$why(或用 _ 兜底)")
            result != SemaType.Error -> {
                val hint = if (result == null || result == SemaType.Unit || isDivergingType(result)) {
                    "补全分支或用 _ => () 兜底"
                } else {
                    "补全分支或用 _ 兜底"
                }
                diagnostics.error(Category.Type, expr.span, "match 表达式需要穷尽:$why($hint)")
            }
        }
    }
    // 不可达的臂:轮到它时已无剩余可能性(前面的分支覆盖了一切),或模式与可能性无交集。
    val possible = describePossible(scrutDom)
    expr.arms.forEachIndexed { i, arm ->
        if (coverage.reachable[i]) return@forEachIndexed
        arm.unreachable = true
        val why = when {
            coveredBefore[i] -> ":前面的分支已覆盖全部情况"
            possible != null -> ":scrutinee 只可能是 $possible"
            else -> ""
        }
        reportDiag(Diag.UnreachableMatchArm, arm.span, "match 分支不可达$why")
    }
}

internal fun Check.bindPattern(pattern: Pattern, scrut: SemaType, kind: BindKind = BindKind.Val) {
    when (pattern) {
        is Pattern.Invalid -> diagnostics.error(Category.Syntax, pattern.span, pattern.reason)
        // 带类型的绑定已在分支入口归一成成员构造器模式(嵌套位置的降级为 Invalid),不会到达这里。
        is Pattern.Typed -> Unit
        is Pattern.Result -> {
            if (pattern.qualifier == "Result") {
                if (scrut !is SemaType.Or || pattern.variant !in setOf("ok", "err")) {
                    diagnostics.error(
                        Category.Result, pattern.span, "Result 模式必须是 Result.ok 或 Result.err，并匹配 Result"
                    )
                } else if (pattern.inner !is Pattern.Wildcard && (pattern.inner !is Pattern.Name || pattern.inner.inner != null || pattern.inner.name in variants)) {
                    diagnostics.error(Category.Unimplemented, pattern.span, "Result 载荷模式暂只支持变量名或 _")
                } else bindPattern(pattern.inner, if (pattern.variant == "ok") scrut.ok else scrut.err)
            } else {
                // 限定变体模式:Color.circle(子模式)。限定名是跨类型同名成员的
                // 消歧权威(符号回填给 LowerMatch);载荷绑定与裸名模式同款。
                val v = variantOf(pattern.qualifier, pattern.variant)
                if (v == null) {
                    diagnostics.error(
                        Category.Name, pattern.span, "变体 ${pattern.qualifier} 没有成员 ${pattern.variant}"
                    )
                } else if (scrut !is SemaType.Variant || scrut.name != pattern.qualifier) {
                    expect(pattern.span, SemaType.Variant(pattern.qualifier), scrut)
                } else if (v.payload == null) {
                    if (pattern.inner !is Pattern.Wildcard) {
                        diagnostics.error(Category.Name, pattern.span, "${v.name} 没有载荷")
                    }
                    // 无载荷成员的限定模式(Opt.none,内层 Wildcard):等价裸名模式,直接命中。
                    pattern.resolvedVariant = v
                } else if (pattern.inner != null) {
                    pattern.resolvedVariant = v
                    bindPattern(pattern.inner, v.payload)
                } else {
                    diagnostics.error(Category.Type, pattern.span, "${v.name} 需要绑定载荷")
                }
            }
        }

        is Pattern.Tuple -> {
            if (!Tuples.isTuple(scrut)) {
                diagnostics.error(
                    Category.Type, pattern.span,
                    "元组模式匹配元组类型(得到 ${TypeDisplay.type(scrut)})",
                )
                return
            }
            val elems = Tuples.elements((scrut as SemaType.Struct).name) ?: return
            if (pattern.elements.size != elems.size) {
                diagnostics.error(
                    Category.Type, pattern.span,
                    "元组模式的位数(${pattern.elements.size})与元组元数(${elems.size})不一致",
                )
                return
            }
            pattern.elements.forEachIndexed { i, sub -> bindPattern(sub, elems[i]) }
        }

        is Pattern.Struct -> {
            val sym = structs[pattern.name]
            when {
                pattern.name in opaques -> diagnostics.error(
                    Category.Type, pattern.span,
                    "不透明类型 ${pattern.name.sourceName()} 没有字段,不能用 struct 模式拆解",
                )

                sym == null -> diagnostics.error(
                    Category.Name, pattern.span,
                    "struct 模式的 ${pattern.name} 不是已知 struct",
                )

                scrut !is SemaType.Struct || scrut.name != pattern.name -> expect(
                    pattern.span, SemaType.Struct(pattern.name), scrut,
                )

                else -> for ((fname, sub) in pattern.fields) {
                    val fty = sym.fields.firstOrNull { it.name == fname }?.sema
                    if (fty == null) {
                        diagnostics.error(
                            Category.Name, sub.span,
                            "struct ${pattern.name} 没有字段 ${fname}",
                        )
                    } else if (sub is Pattern.Result) {
                        diagnostics.error(
                            Category.Unimplemented, sub.span,
                            "struct 字段内的 Result 模式暂不支持",
                        )
                    } else {
                        bindPattern(sub, fty)
                    }
                }
            }
        }

        is Pattern.Wildcard -> Unit
        is Pattern.Int -> {
            if (isIntBits(scrut)) {
                val bits = scrut as SemaType.Bits
                if (!fitsInt(pattern.value, bits)) {
                    diagnostics.error(Category.Type, pattern.span, "模式字面量 ${pattern.value} 超出 ${typeNameOf(bits)} 值域")
                }
            } else {
                expect(pattern.span, SemaType.I32, scrut)
            }
        }

        is Pattern.Bool -> if (scrut != SemaType.Bool && scrut != SemaType.Tribool) {
            expect(pattern.span, SemaType.Bool, scrut)
        }
        is Pattern.TriboolLit -> if (scrut != SemaType.Tribool) {
            diagnostics.error(
                Category.Type, pattern.span,
                "tribool 模式 ${pattern.value.label} 只能匹配 tribool(这里是 ${TypeDisplay.type(scrut)})",
            )
        }
        is Pattern.Char -> expect(pattern.span, SemaType.Char, scrut)
        is Pattern.Range -> {
            if (pattern.lo >= pattern.hi) {
                diagnostics.error(Category.Syntax, pattern.span, "范围模式上界必须大于下界(上界开区间)")
            }
            if (isIntBits(scrut)) {
                val bits = scrut as SemaType.Bits
                val (minV, maxPlusOne) = intBoundsOf(bits)!!
                // 上界开区间允许等于 max + 1（如 u8 上的 128..256 覆盖 128..=255）。
                if (pattern.lo < minV || pattern.lo >= maxPlusOne || pattern.hi > maxPlusOne) {
                    diagnostics.error(
                        Category.Type,
                        pattern.span,
                        "模式范围端点超出 ${typeNameOf(bits)} 值域(${pattern.lo}..${pattern.hi})",
                    )
                }
            } else {
                expect(pattern.span, SemaType.I32, scrut)
            }
        }

        is Pattern.Or -> for (alt in pattern.alternatives) {
            // 绑定的存在性无法在各分支间对齐,or 分支只允许条件形态;
            // 载荷绑定同样拒绝(下降层 or 不产绑定,晚拒绝只会得到糊涂错误)。
            if (alt is Pattern.Name && alt.name !in variants) {
                diagnostics.error(Category.Syntax, alt.span, "or 模式分支不能绑定变量(只能是字面量/范围/无载荷变体)")
            }
            if ((alt is Pattern.Name && alt.inner is Pattern.Name) || (alt is Pattern.Result && alt.inner is Pattern.Name)) {
                diagnostics.error(Category.Syntax, alt.span, "or 模式分支不能绑定载荷(载荷请用 _)")
            }
            bindPattern(alt, scrut)
        }

        is Pattern.Name -> {
            // 裸名模式:scrutinee 类型已约束——优先按 scrut 类型解析(跨类型同名
            // 成员在模式位天然无歧义),scrut 非 variant 时退全局唯一表;
            // 解析结果回填符号(LowerMatch 的 tag/载荷权威)。
            val v = (scrut as? SemaType.Variant)?.let { variantOf(it.name, pattern.name) }
                ?: uniqueVariant(pattern.name)
            if (v != null) {
                pattern.resolvedVariant = v
                expect(pattern.span, SemaType.Variant(v.variantTypeName), scrut)
                if (pattern.inner != null) {
                    if (v.payload == null) diagnostics.error(Category.Name, pattern.span, "${v.name} 没有载荷")
                    else bindPattern(pattern.inner, v.payload)
                } else if (v.payload != null) {
                    diagnostics.error(Category.Type, pattern.span, "${v.name} 需要绑定载荷")
                }
            } else if (variants.containsKey(pattern.name)) {
                // 多值(跨类型同名)且 scrut 类型未消歧:点名限定名。
                diagnostics.error(
                    Category.Name, pattern.span,
                    "变体成员 ${pattern.name} 同名于多个类型,模式请用限定名:类型.${pattern.name}",
                )
            } else if (pattern.inner != null) {
                diagnostics.error(Category.Name, pattern.span, "未知变体 ${pattern.name}")
            } else {
                val sym = LocalSymbol(pattern.name, scrut, kind)
                define(sym, pattern.span)
                registerVarBinding(sym)
            }
        }
    }
}
