package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Diag
import lumos.shared.diag.Span
import kotlin.collections.*

/**
 * match 表达式与模式绑定检查（从 CheckExpr 迁出）：
 * 穷尽性判定（按 scrutinee 的静态可能性集合，见 MatchDomain）与 [bindPattern] 的模式绑定树
 * 遍历（变体/Result/struct/元组模式）。类壳见 Check.kt。
 */
internal fun Check.matchExpr(expr: MatchExpr, expected: SemaType?): SemaType {
    var scrut = expr(expr.scrutinee)
    // 伪类型 scrutinee 按梯子凝固后再走模式检查。
    scrut = settlePseudo(scrut) { materializeExpr(expr.scrutinee, it) }
    if (expr.arms.isEmpty()) {
        // 空 match 仅对 never(⊥)合法:无值类型平凡穷尽,任何臂集都覆盖。
        if (scrut == SemaType.Never) return SemaType.Never
        diagnostics.error(Category.Syntax, expr.span, "match 至少需要一个分支")
        return SemaType.Error
    }
    var result: SemaType? = null
    for (arm in expr.arms) {
        push()
        bindPattern(arm.pattern, scrut)
        // 守卫在绑定之后求值(可用模式变量),必须是 bool。
        arm.guard?.let { g -> expect(g.span, SemaType.Bool, expr(g, expected = SemaType.Bool)) }
        var t = expr(arm.result, expected = expected)
        // 伪类型臂值按梯子即刻凝固(各臂不同值,不存在单一编译期值)。
        t = settlePseudo(t) { materializeExpr(arm.result, it) }
        // 发散臂不参与统一:match 的类型取其余臂(⊥ ∪ T = T)。发散 = never
        // (fail 出口/空 match)与 VoidNever(臂尾跳转 return/leave——if 的
        // 分支统一同例)。
        if (result == null) result = t
        else if (isDivergingType(result)) result = t
        else if (!isDivergingType(t)) expect(arm.span, result, t)
        pop()
    }
    // 各臂检查完再判覆盖:变体成员的符号在 bindPattern 里解析(resolvedVariant)。
    checkMatchCoverage(expr, scrut, result)
    return result ?: SemaType.Error
}

/**
 * 穷尽性诊断。Result / bool 的 match 沿用既有纪律：任何位置都必须穷尽。其余类型不穷尽的
 * match 不能产出值（臂必须是 Unit 或发散）——与「if 缺 else」是同一条规则：落空的 match
 * 会带着未初始化的结果继续执行。不可达的臂给出警告。
 */
private fun Check.checkMatchCoverage(expr: MatchExpr, scrut: SemaType, result: SemaType?) {
    // scrutinee 已有类型错误：不再级联。
    if (scrut == SemaType.Error) return
    val coverage = matchCoverage(expr, scrut)
    expr.exhaustive = coverage.exhaustive
    if (!coverage.exhaustive) {
        // 「未覆盖 m11」(西文前留空格)与「未覆盖其余取值」。
        val why = coverage.missing?.let { "未覆盖${if (it.first().code < 128) " " else ""}$it" } ?: "缺少兜底分支"
        when {
            scrut is SemaType.Or ->
                diagnostics.error(Category.Result, expr.span, "Result match 必须覆盖 ok 和 err:$why")
            scrut == SemaType.Bool ->
                diagnostics.error(Category.Type, expr.span, "bool match 必须覆盖 true 和 false:$why(或用 _ 兜底)")
            result != null && result != SemaType.Unit && result != SemaType.Error && !isDivergingType(result) ->
                diagnostics.error(
                    Category.Type, expr.span,
                    "match 表达式需要穷尽:$why(补全分支、用 _ 兜底,或让臂只做语句)",
                )
        }
    }
    // 不可达的臂:轮到它时已无剩余可能性(前面的分支覆盖了一切),或模式与可能性无交集。
    val possible = (scrutineeDomain(expr.scrutinee, scrut) as? Domain.Ctor)?.names?.joinToString("、")
    var coveredByEarlier = false
    expr.arms.forEachIndexed { i, arm ->
        if (coverage.reachable[i]) {
            if (arm.guard == null && matchedOf(arm.pattern, scrut).all) coveredByEarlier = true
            return@forEachIndexed
        }
        arm.unreachable = true
        val why = when {
            coveredByEarlier -> ":前面的分支已覆盖全部情况"
            possible != null -> ":scrutinee 只可能是 $possible"
            else -> ""
        }
        reportDiag(Diag.UnreachableMatchArm, arm.span, "match 分支不可达$why")
    }
}

internal fun Check.bindPattern(pattern: Pattern, scrut: SemaType, kind: BindKind = BindKind.Val) {
    when (pattern) {
        is Pattern.Invalid -> diagnostics.error(Category.Syntax, pattern.span, pattern.reason)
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
            expect(pattern.span, SemaType.I32, scrut)
            if (!fitsInt(pattern.value, SemaType.I32)) {
                diagnostics.error(Category.Type, pattern.span, "模式字面量 ${pattern.value} 超出 i32 值域")
            }
        }

        is Pattern.Bool -> expect(pattern.span, SemaType.Bool, scrut)
        is Pattern.Char -> expect(pattern.span, SemaType.Char, scrut)
        is Pattern.Range -> {
            expect(pattern.span, SemaType.I32, scrut)
            if (pattern.lo >= pattern.hi) {
                diagnostics.error(Category.Syntax, pattern.span, "范围模式上界必须大于下界(上界开区间)")
            }
            val i32 = SemaType.I32
            if (!fitsInt(pattern.lo, i32) || !fitsInt(pattern.hi, i32)) {
                diagnostics.error(
                    Category.Type,
                    pattern.span,
                    "模式范围端点超出 i32 值域(${pattern.lo}..${pattern.hi})"
                )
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
