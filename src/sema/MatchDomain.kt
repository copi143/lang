package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import java.math.BigInteger
import kotlin.collections.*

/**
 * match 的穷尽性判定与 scrutinee 的静态可能性集合。
 *
 * 穷尽按 scrutinee 的**可能性集合**判定，而不是类型的全部成员：值的来源能静态看清时
 * （构造器字面量、由这类值初始化的不可变 val、if / match / 块的分支汇合、顶层常量），
 * 只需覆盖它真正可能的那些值；看不清时退回类型的全部成员。推断只可能把集合估大
 * （漏判只会多要分支），不会估小——下降层据此让末臂条件恒真，估小了会把不匹配的值
 * 送进错误的臂。
 *
 * 闭域（变体成员 / Result.ok|err / true|false）用集合表示，i32 / char 的码点用区间；
 * struct / 元组等没有可枚举可能性的域只认不可驳的模式。
 *
 * 结论记在 [MatchExpr.exhaustive] 上：Check 的出口覆盖与下降层的链闭合（LowerMatch）
 * 共用这一处判定。
 */

/** 半开整数区间 [lo, hi)。 */
internal class Iv(val lo: Long, val hi: Long)

/** 可能性集合；[names] / [ranges] 为 null 表示类型的全部成员 / 整个值域。 */
internal sealed class Domain {
    class Ctor(val names: Set<String>?) : Domain()
    class Ints(val ranges: List<Iv>?) : Domain()

    /** 没有可枚举可能性的域（struct / 元组 / 字符串……），或可驳的结构模式匹配到的那部分值。 */
    object Open : Domain()

    /** 空集：发散的分支不贡献任何可能值。 */
    object Empty : Domain()
}

/** 穷尽性判定的结论。 */
internal class MatchCoverage(
    /** 链闭合：末臂无守卫，且到此 scrutinee 的可能性已全部覆盖——控制流落不到 match 之后。 */
    val exhaustive: Boolean,
    /** 未覆盖的部分：能枚举时是构造器名 / 取值的描述（"m10、m11"、"3、5..9"、"其余取值"）；
     *  不能枚举时为 null（需要兜底分支）。 */
    val missing: String?,
    /** 各臂是否可达：模式与轮到它时剩余的可能性有交集。 */
    val reachable: BooleanArray,
)

private const val I32_LO = -0x80000000L
private const val I32_HI = 0x80000000L
private const val CHAR_HI = 0x110000L

/** 来源推断的递归上限：常量互引成环时按看不清处理。 */
private const val MAX_DOMAIN_DEPTH = 64

// ---------------------------------------------------------------- 集合运算

private fun union(a: Domain, b: Domain): Domain = when {
    a is Domain.Empty -> b
    b is Domain.Empty -> a
    a is Domain.Ctor && b is Domain.Ctor ->
        Domain.Ctor(if (a.names == null || b.names == null) null else a.names + b.names)
    a is Domain.Ints && b is Domain.Ints ->
        Domain.Ints(if (a.ranges == null || b.ranges == null) null else mergeRanges(a.ranges + b.ranges))
    else -> Domain.Open
}

private fun intersect(a: Domain, b: Domain): Domain = when {
    a is Domain.Empty || b is Domain.Empty -> Domain.Empty
    a is Domain.Open || b is Domain.Open -> Domain.Open
    a is Domain.Ctor && b is Domain.Ctor -> Domain.Ctor(
        when {
            a.names == null -> b.names
            b.names == null -> a.names
            else -> a.names intersect b.names
        },
    )
    a is Domain.Ints && b is Domain.Ints -> Domain.Ints(
        when {
            a.ranges == null -> b.ranges
            b.ranges == null -> a.ranges
            else -> intersectRanges(a.ranges, b.ranges)
        },
    )
    else -> Domain.Empty
}

private fun subtract(a: Domain, b: Domain): Domain = when {
    a is Domain.Empty -> a
    b is Domain.Empty -> a
    a is Domain.Open -> a // 取走一部分，剩下的仍是无法枚举的非空集
    a is Domain.Ctor && b is Domain.Ctor -> Domain.Ctor(
        when {
            b.names == null -> emptySet()
            a.names == null -> null // 全集减有限集：由调用方先把全集具体化
            else -> a.names - b.names
        },
    )
    a is Domain.Ints && b is Domain.Ints -> Domain.Ints(
        when {
            b.ranges == null -> emptyList()
            a.ranges == null -> null
            else -> subtractRanges(a.ranges, b.ranges)
        },
    )
    else -> a
}

private fun isEmpty(d: Domain): Boolean = when (d) {
    is Domain.Empty -> true
    is Domain.Ctor -> d.names != null && d.names.isEmpty()
    is Domain.Ints -> d.ranges != null && d.ranges.isEmpty()
    else -> false
}

/** 归并为升序、互不相交的区间（相邻的也并起来）。 */
private fun mergeRanges(ranges: List<Iv>): List<Iv> {
    val out = ArrayList<Iv>()
    for (r in ranges.sortedWith(compareBy({ it.lo }, { it.hi }))) {
        val last = out.lastOrNull()
        if (last != null && r.lo <= last.hi) {
            if (r.hi > last.hi) out[out.lastIndex] = Iv(last.lo, r.hi)
        } else {
            out += r
        }
    }
    return out
}

/** 两个升序、互不相交的区间表的交集。 */
private fun intersectRanges(xs: List<Iv>, ys: List<Iv>): List<Iv> {
    val out = ArrayList<Iv>()
    var i = 0
    var j = 0
    while (i < xs.size && j < ys.size) {
        val lo = maxOf(xs[i].lo, ys[j].lo)
        val hi = minOf(xs[i].hi, ys[j].hi)
        if (lo < hi) out += Iv(lo, hi)
        if (xs[i].hi < ys[j].hi) i++ else j++
    }
    return out
}

/** 从升序、互不相交的 [xs] 里挖掉升序、互不相交的 [ys]。 */
private fun subtractRanges(xs: List<Iv>, ys: List<Iv>): List<Iv> {
    val out = ArrayList<Iv>()
    for (a in xs) {
        var start = a.lo
        for (b in ys) {
            if (b.hi <= start) continue
            if (b.lo >= a.hi) break
            if (b.lo > start) out += Iv(start, minOf(b.lo, a.hi))
            start = maxOf(start, b.hi)
            if (start >= a.hi) break
        }
        if (start < a.hi) out += Iv(start, a.hi)
    }
    return out
}

private fun describeMissing(d: Domain): String? = when (d) {
    is Domain.Ctor -> d.names?.joinToString("、")
    is Domain.Ints -> d.ranges?.let { ranges ->
        // 只有人读得过来的少量取值才逐个点名，其余统称「其余取值」。
        if (ranges.size <= 6 && ranges.all { it.hi - it.lo <= 64 }) {
            ranges.joinToString("、") { if (it.hi - it.lo == 1L) "${it.lo}" else "${it.lo}..${it.hi}" }
        } else {
            "其余取值"
        }
    }
    else -> null
}

// ---------------------------------------------------------------- 模式匹配到的值

/** 一个模式匹配到的值集：[all] = 不可驳（匹配一切）；否则 [set] 是它匹配的值。 */
internal class Matched(val all: Boolean, val set: Domain) {
    companion object {
        val ALL = Matched(true, Domain.Open)
        val NONE = Matched(false, Domain.Empty)
    }
}

/** 不可驳：通配、捕获名，或各字段都是不可驳子模式的 struct / 元组模式。 */
private fun irrefutable(p: Pattern): Boolean = when (p) {
    is Pattern.Wildcard -> true
    is Pattern.Name -> p.resolvedVariant == null && p.inner == null
    is Pattern.Struct -> p.fields.all { irrefutable(it.second) }
    is Pattern.Tuple -> p.elements.all(::irrefutable)
    is Pattern.Or -> p.alternatives.any(::irrefutable)
    else -> false
}

private fun exact(name: String) = Matched(false, Domain.Ctor(setOf(name)))

/** 构造器闭域（变体成员 / Result.ok|err / true|false）上的模式。 */
private fun ctorMatched(p: Pattern): Matched = when (p) {
    is Pattern.Wildcard -> Matched.ALL
    is Pattern.Name -> p.resolvedVariant?.let { exact(it.name) } ?: if (p.inner == null) Matched.ALL else Matched.NONE
    is Pattern.Result ->
        if (p.qualifier == "Result") exact(p.variant) else p.resolvedVariant?.let { exact(it.name) } ?: Matched.NONE
    is Pattern.Bool -> exact(if (p.value) "true" else "false")
    is Pattern.Or -> orMatched(p, ::ctorMatched)
    // 整数字面量 / 范围 / 结构模式与 scrutinee 类型不符（Check 已点名）：什么都匹配不了。
    else -> Matched.NONE
}

/** 整数域（i32 / char 码点）上的模式。 */
private fun intsMatched(p: Pattern, scrut: SemaType): Matched {
    val isI32 = scrut == SemaType.I32
    fun point(v: Long) = Matched(false, Domain.Ints(listOf(Iv(v, v + 1))))
    // 落在 i32 值域内才有意义(越界的模式字面量 Check 已点名)。
    fun i32(v: BigInteger): Long? = if (v.bitLength() <= 31) v.toLong() else null
    return when (p) {
        is Pattern.Wildcard -> Matched.ALL
        is Pattern.Name -> if (p.resolvedVariant == null && p.inner == null) Matched.ALL else Matched.NONE
        is Pattern.Int -> if (isI32) i32(p.value)?.let { point(it) } ?: Matched.NONE else Matched.NONE
        is Pattern.Char -> if (!isI32) point(p.value.toLong()) else Matched.NONE
        is Pattern.Range ->
            if (isI32) i32(p.lo)?.let { lo -> i32(p.hi)?.let { hi -> Matched(false, Domain.Ints(listOf(Iv(lo, hi)))) } }
                ?: Matched.NONE else Matched.NONE
        is Pattern.Or -> orMatched(p) { intsMatched(it, scrut) }
        else -> Matched.NONE
    }
}

private fun orMatched(p: Pattern.Or, one: (Pattern) -> Matched): Matched {
    val sets = ArrayList<Domain>()
    for (alt in p.alternatives) {
        val m = one(alt)
        if (m.all) return Matched.ALL
        if (m.set is Domain.Ctor) sets += m.set
        if (m.set is Domain.Ints) sets += m.set
    }
    var acc: Domain = Domain.Empty
    for (s in sets) acc = union(acc, s)
    return Matched(false, acc)
}

internal fun matchedOf(p: Pattern, scrut: SemaType): Matched {
    val ctor = scrut is SemaType.Variant || scrut is SemaType.Or || scrut == SemaType.Bool
    if (ctor) return ctorMatched(p)
    if (scrut == SemaType.I32 || scrut == SemaType.Char) return intsMatched(p, scrut)
    // 其余类型：只有不可驳的模式才算覆盖；可驳的结构模式匹配到哪些值无法枚举。
    return if (irrefutable(p)) Matched.ALL else Matched(false, Domain.Open)
}

// ---------------------------------------------------------------- 穷尽性判定

/**
 * 一个 match 的覆盖情况。逐臂推进：臂可达 = 模式与轮到它时剩余的可能性有交集；无守卫的
 * 臂命中即取走它匹配的值（带守卫的臂失败后续试余下臂，不取走）。
 *
 * 链闭合 = 末臂无守卫，且到此 scrutinee 的可能性已全部覆盖。末臂带守卫不算——守卫
 * 可能失败，控制流仍会落到 match 之后（Check 的出口覆盖与下降层按同一结论）。
 */
internal fun Check.matchCoverage(expr: MatchExpr, scrut: SemaType): MatchCoverage {
    val n = expr.arms.size
    // scrutinee 已有类型错误：不再级联；各臂按可达处理。
    if (scrut == SemaType.Error) return MatchCoverage(false, null, BooleanArray(n) { true })

    val possible = scrutineeDomain(expr.scrutinee, scrut)
    var remaining = possible
    val reachable = BooleanArray(n)
    expr.arms.forEachIndexed { i, arm ->
        val m = matchedOf(arm.pattern, scrut)
        reachable[i] = !isEmpty(if (m.all) remaining else intersect(m.set, remaining))
        if (arm.guard == null) remaining = if (m.all) Domain.Empty else subtract(remaining, m.set)
    }
    val last = expr.arms.last()
    return MatchCoverage(
        exhaustive = last.guard == null && isEmpty(remaining),
        missing = describeMissing(remaining),
        reachable = reachable,
    )
}

/** match scrutinee 的可能性集合：值来源看得清时是具体集合，否则是类型的全部成员（不可枚举的域为 Open）。 */
internal fun Check.scrutineeDomain(e: StandardExpr, scrut: SemaType): Domain {
    val full = fullDomain(scrut)
    val known = valueDomain(e, scrut, 0) ?: return full
    // 推断结果须落在 scrutinee 的域里（形态不符时按看不清处理）。
    return when {
        full is Domain.Ctor && known is Domain.Ctor && known.names != null -> Domain.Ctor(known.names intersect full.names!!)
        full is Domain.Ints && known is Domain.Ints && known.ranges != null -> Domain.Ints(intersectRanges(known.ranges, full.ranges!!))
        known is Domain.Empty && (full is Domain.Ctor || full is Domain.Ints) -> known
        else -> full
    }
}

/** scrutinee 类型的全部可能性。 */
private fun Check.fullDomain(scrut: SemaType): Domain = when {
    scrut is SemaType.Variant -> Domain.Ctor(
        variants.values.flatten().filter { it.variantTypeName == scrut.name }.map { it.name }.toSet(),
    )
    scrut is SemaType.Or -> Domain.Ctor(setOf("ok", "err"))
    scrut == SemaType.Bool -> Domain.Ctor(setOf("true", "false"))
    scrut == SemaType.I32 -> Domain.Ints(listOf(Iv(I32_LO, I32_HI)))
    scrut == SemaType.Char -> Domain.Ints(listOf(Iv(0, CHAR_HI)))
    else -> Domain.Open
}

// ---------------------------------------------------------------- 值来源的静态推断

private enum class Kind { CTOR, INTS }

private fun kindOf(ty: SemaType): Kind? = when {
    ty is SemaType.Variant || ty is SemaType.Or || ty == SemaType.Bool -> Kind.CTOR
    // 伪类型整数(val k = 3):物化成哪种整型取值都不变,照样记下。
    ty == SemaType.I32 || ty is SemaType.PseudoInt || ty == SemaType.Char -> Kind.INTS
    else -> null
}

private fun unionOrNull(a: Domain?, b: Domain?): Domain? = if (a == null || b == null) null else union(a, b)

/**
 * 表达式的静态可能性集合——只对可枚举的域（变体 / Result / bool / i32 / char）。
 * 返回 null = 来源看不清，调用方按类型的全部成员处理。
 *
 * 只走值的**来源**：字面量与构造器、不可变绑定的初值（[Check.valueDomains]）、顶层常量的
 * 初值、分支汇合（if / 穷尽的 match / 块的尾值）。不进入一般子表达式——调用结果、字段
 * 读取、运算结果一律看不清；var 绑定与形参也不推断（可能被改写 / 来源在别处）。
 */
internal fun Check.valueDomain(e: StandardExpr, ty: SemaType, depth: Int): Domain? {
    if (depth > MAX_DOMAIN_DEPTH || kindOf(ty) == null) return null
    fun single(name: String) = Domain.Ctor(setOf(name))
    fun point(v: Long) = Domain.Ints(listOf(Iv(v, v + 1)))
    fun member(s: Symbol?): Domain? =
        if (s is VariantSymbol && ty is SemaType.Variant && s.variantTypeName == ty.name && s.payload == null) {
            single(s.name)
        } else {
            null
        }
    val d: Domain? = when (e) {
        is GroupExpr -> valueDomain(e.inner, ty, depth + 1)
        is IntLit ->
            if ((ty == SemaType.I32 || ty is SemaType.PseudoInt) && e.value.bitLength() <= 31) point(e.value.toLong()) else null
        is CharLit -> if (ty == SemaType.Char) point(e.value.toLong()) else null
        is BoolLit -> if (ty == SemaType.Bool) single(if (e.value) "true" else "false") else null
        is ResultExpr ->
            if (ty is SemaType.Or && (e.variant == "ok" || e.variant == "err")) single(e.variant) else null

        is NameExpr -> when (val s = e.symbol) {
            is VariantSymbol -> member(s)
            is LocalSymbol -> if (s.kind == BindKind.Val) valueDomains[s] else null
            is ConstSymbol -> (s.value as? StandardExpr)?.let { valueDomain(it, ty, depth + 1) }
            else -> null
        }
        // 类型成员的限定值引用（Color.red）：Check 重写为带 asNameRef 的字段式，receiver 承载成员符号。
        is FieldExpr -> if (e.asNameRef) member((e.receiver as? NameExpr)?.symbol) else null
        is CallExpr -> {
            val callee = unwrapGroup(e.callee)
            val calleeSym = when (callee) {
                is NameExpr -> callee.symbol
                is FieldExpr -> if (callee.asNameRef) (callee.receiver as? NameExpr)?.symbol else null
                else -> null
            }
            when {
                // Result 构造(Result.ok(…)):Check 用 resultCtor 标记承载,Desugar 才转成 CoreResultExpr。
                (e.resultCtor == "ok" || e.resultCtor == "err") && ty is SemaType.Or -> single(e.resultCtor!!)
                // 带载荷的构造器调用（Opt.some(…)）。
                calleeSym is VariantSymbol -> member(calleeSym)
                // run { … } 是内联块：值就是块的尾值。
                calleeSym is BuiltinSymbol && calleeSym.name == "run" && e.args.size == 1 && e.args[0] is LambdaExpr -> {
                    val block = e.args[0] as LambdaExpr
                    blockDomain(block.body, block.tailExpr, ty, depth)
                }
                else -> null
            }
        }
        is IfExpr -> {
            val elseBlock = e.elseBlock ?: return null
            unionOrNull(blockDomain(e.thenBlock, null, ty, depth), blockDomain(elseBlock, null, ty, depth))
        }
        is MatchExpr -> {
            // 不穷尽的 match 落空时不产值；穷尽的 match 取各臂值的并。
            if (!e.exhaustive) return null
            var acc: Domain? = Domain.Empty
            for (arm in e.arms) {
                val t = arm.result.type
                if (t != null && isDivergingType(t)) continue // 发散臂不贡献可能值
                acc = unionOrNull(acc, valueDomain(arm.result, ty, depth + 1))
            }
            acc
        }
        is BlockExpr -> blockDomain(e.block, null, ty, depth)
        else -> null
    }
    return when {
        d is Domain.Ctor -> d.names?.let { Domain.Ctor(it) }
        d is Domain.Ints -> d.ranges?.let { Domain.Ints(it) }
        else -> d
    }
}

/** 块作为值时的来源：必然发散的块不贡献可能值，否则是尾表达式（块尾 / lambda 尾）。 */
private fun Check.blockDomain(block: Block, tail: StandardExpr?, ty: SemaType, depth: Int): Domain? {
    if (blockAlwaysExits(block)) return Domain.Empty
    val last = block.stmts.lastOrNull() as? ExprStmt
    val value = last?.expr ?: tail ?: return null
    return valueDomain(value, ty, depth + 1)
}
