package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import java.math.BigInteger
import kotlin.collections.*

/**
 * match 的穷尽性判定与 scrutinee 的静态可能性集合。
 *
 * 穷尽按 scrutinee 的**可能性集合**判定，而不是类型的全部成员：值的来源或路径约束能静态看清时
 * 只需覆盖它真正可能的那些值；看不清时退回类型的全部成员。推断只可能把集合估大
 * （漏判只会多要分支），不会估小——下降层据此让末臂条件恒真，估小了会把不匹配的值
 * 送进错误的臂。
 *
 * 闭域（变体成员 / Result.ok|err / true|false）用集合表示，任意宽度的整数（i2..iN / u1..uN）
 * 与 char 码点用任意精度 [BigInteger] 半开区间表示；struct / 元组等没有可枚举可能性的域只认不可驳模式。
 *
 * 结论记在 [MatchExpr.exhaustive] 上：Check 的出口覆盖与下降层的链闭合（LowerMatch）
 * 共用这一处判定。
 */

/** 任意精度半开整数区间 [lo, hi)。 */
internal class Iv(val lo: BigInteger, val hi: BigInteger)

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

internal val I32_LO: BigInteger = BigInteger.valueOf(-0x80000000L)
internal val I32_HI: BigInteger = BigInteger.valueOf(0x80000000L)
internal val CHAR_HI: BigInteger = BigInteger.valueOf(0x110000L)
private val MAX_ENUMERABLE_SPAN: BigInteger = BigInteger.valueOf(64L)

/** 来源推断的递归上限：常量互引成环时按看不清处理。 */
internal const val MAX_DOMAIN_DEPTH = 64

/** 是否是带数值域的整数类型（任意宽度有符号 / 无符号整数；排除浮点与无算术位串）。 */
internal fun isIntBits(ty: SemaType): Boolean =
    ty is SemaType.Bits && (ty.arith == NumArith.Signed || ty.arith == NumArith.Unsigned)

/** 任意整数类型（iN / uN / char）的半开值域 [lo, hi)；非整数返回 null。 */
internal fun intBoundsOf(ty: SemaType): Pair<BigInteger, BigInteger>? = when {
    ty == SemaType.Char -> BigInteger.ZERO to CHAR_HI
    ty is SemaType.Bits && ty.arith == NumArith.Unsigned ->
        BigInteger.ZERO to BigInteger.ONE.shiftLeft(ty.width)
    ty is SemaType.Bits && ty.arith == NumArith.Signed -> {
        val half = BigInteger.ONE.shiftLeft(ty.width - 1)
        half.negate() to half
    }
    else -> null
}

// ---------------------------------------------------------------- 集合运算

internal fun union(a: Domain, b: Domain): Domain = when {
    a is Domain.Empty -> b
    b is Domain.Empty -> a
    a is Domain.Ctor && b is Domain.Ctor ->
        Domain.Ctor(if (a.names == null || b.names == null) null else a.names + b.names)
    a is Domain.Ints && b is Domain.Ints ->
        Domain.Ints(if (a.ranges == null || b.ranges == null) null else mergeRanges(a.ranges + b.ranges))
    else -> Domain.Open
}

internal fun intersect(a: Domain, b: Domain): Domain = when {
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

internal fun subtract(a: Domain, b: Domain): Domain = when {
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

internal fun isEmpty(d: Domain): Boolean = when (d) {
    is Domain.Empty -> true
    is Domain.Ctor -> d.names != null && d.names.isEmpty()
    is Domain.Ints -> d.ranges != null && d.ranges.isEmpty()
    else -> false
}

/** 归并为升序、互不相交的区间（相邻的也并起来）。 */
internal fun mergeRanges(ranges: List<Iv>): List<Iv> {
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
internal fun intersectRanges(xs: List<Iv>, ys: List<Iv>): List<Iv> {
    val out = ArrayList<Iv>()
    var i = 0
    var j = 0
    while (i < xs.size && j < ys.size) {
        val lo = xs[i].lo.max(ys[j].lo)
        val hi = xs[i].hi.min(ys[j].hi)
        if (lo < hi) out += Iv(lo, hi)
        if (xs[i].hi < ys[j].hi) i++ else j++
    }
    return out
}

/** 从升序、互不相交的 [xs] 里挖掉升序、互不相交的 [ys]。 */
internal fun subtractRanges(xs: List<Iv>, ys: List<Iv>): List<Iv> {
    val out = ArrayList<Iv>()
    for (a in xs) {
        var start = a.lo
        for (b in ys) {
            if (b.hi <= start) continue
            if (b.lo >= a.hi) break
            if (b.lo > start) out += Iv(start, b.lo.min(a.hi))
            start = start.max(b.hi)
            if (start >= a.hi) break
        }
        if (start < a.hi) out += Iv(start, a.hi)
    }
    return out
}

internal fun describeMissing(d: Domain): String? = when (d) {
    is Domain.Ctor -> d.names?.joinToString("、") { Unions.memberDisplay(it) }
    is Domain.Ints -> d.ranges?.let { ranges ->
        // 只有人读得过来的少量取值才逐个点名，其余统称「其余取值」。
        if (ranges.size <= 6 && ranges.all { it.hi - it.lo <= MAX_ENUMERABLE_SPAN }) {
            ranges.joinToString("、") {
                if (it.hi - it.lo == BigInteger.ONE) "${it.lo}" else "${it.lo}..${it.hi}"
            }
        } else {
            "其余取值"
        }
    }
    else -> null
}

/** 不可达分支提示用的 scrutinee 可能值描述（仅少量可读取值，其余返回 null）。 */
internal fun describePossible(d: Domain): String? = when (d) {
    is Domain.Ctor -> d.names?.takeIf { it.isNotEmpty() }?.joinToString("、") { Unions.memberDisplay(it) }
    is Domain.Ints -> d.ranges?.takeIf {
        it.isNotEmpty() && it.size <= 6 && it.all { r -> r.hi - r.lo <= MAX_ENUMERABLE_SPAN }
    }?.joinToString("、") {
        if (it.hi - it.lo == BigInteger.ONE) "${it.lo}" else "${it.lo}..${it.hi}"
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
    is Pattern.TriboolLit -> exact(p.value.label)
    is Pattern.Or -> orMatched(p, ::ctorMatched)
    // 整数字面量 / 范围 / 结构模式与 scrutinee 类型不符（Check 已点名）：什么都匹配不了。
    else -> Matched.NONE
}

/** 整数域（任意宽度 iN / uN 或 char 码点）上的模式。 */
private fun intsMatched(p: Pattern, scrut: SemaType): Matched {
    val isInt = isIntBits(scrut)
    val bounds = intBoundsOf(scrut) ?: return Matched.NONE
    val (minV, maxPlusOne) = bounds
    fun point(v: BigInteger) = Matched(false, Domain.Ints(listOf(Iv(v, v + BigInteger.ONE))))
    return when (p) {
        is Pattern.Wildcard -> Matched.ALL
        is Pattern.Name -> if (p.resolvedVariant == null && p.inner == null) Matched.ALL else Matched.NONE
        is Pattern.Int ->
            if (isInt && p.value >= minV && p.value < maxPlusOne) point(p.value) else Matched.NONE
        is Pattern.Char ->
            if (!isInt) point(BigInteger.valueOf(p.value.toLong())) else Matched.NONE
        is Pattern.Range ->
            // 上界开区间允许等于 max + 1（如 u8 上的 128..256 覆盖 128..=255）。
            if (isInt && p.lo >= minV && p.lo < p.hi && p.hi <= maxPlusOne) {
                Matched(false, Domain.Ints(listOf(Iv(p.lo, p.hi))))
            } else Matched.NONE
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
    val ctor = scrut is SemaType.Variant || scrut is SemaType.Or || scrut == SemaType.Bool || scrut == SemaType.Tribool
    if (ctor) return ctorMatched(p)
    if (isIntBits(scrut) || scrut == SemaType.Char) return intsMatched(p, scrut)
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
    val known = exprDomains[e] ?: constDomain(e, scrut, 0) ?: return full
    return when {
        full is Domain.Ctor && known is Domain.Ctor && known.names != null -> Domain.Ctor(known.names intersect full.names!!)
        full is Domain.Ints && known is Domain.Ints && known.ranges != null -> Domain.Ints(intersectRanges(known.ranges, full.ranges!!))
        known is Domain.Empty && (full is Domain.Ctor || full is Domain.Ints) -> known
        else -> full
    }
}

/** scrutinee 类型的全部可能性。 */
internal fun Check.fullDomain(scrut: SemaType): Domain = when {
    scrut is SemaType.Variant -> Domain.Ctor(
        variants.values.flatten().filter { it.variantTypeName == scrut.name }.map { it.name }.toSet(),
    )
    scrut is SemaType.Or -> Domain.Ctor(setOf("ok", "err"))
    scrut == SemaType.Bool -> Domain.Ctor(setOf("true", "false"))
    scrut == SemaType.Tribool -> Domain.Ctor(setOf("true", "false", "unknown"))
    else -> intBoundsOf(scrut)?.let { (lo, hi) -> Domain.Ints(listOf(Iv(lo, hi))) } ?: Domain.Open
}

internal enum class Kind { CTOR, INTS }

internal fun kindOf(ty: SemaType): Kind? = when {
    ty is SemaType.Variant || ty is SemaType.Or || ty == SemaType.Bool || ty == SemaType.Tribool -> Kind.CTOR
    isIntBits(ty) || ty is SemaType.PseudoInt || ty == SemaType.Char -> Kind.INTS
    else -> null
}

internal fun unionOrNull(a: Domain?, b: Domain?): Domain? = if (a == null || b == null) null else union(a, b)
