package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import java.math.BigInteger
import java.util.IdentityHashMap
import kotlin.math.abs

/**
 * 路径敏感的值域细化与 var 直线版本追踪（自动 val 化）。
 *
 * 与 [MatchDomain] 的静态可能性集合共用同一套 [Domain] 代数，把「只记 val 初值」推进到：
 * 1. **隐式版本细化**：`if` / `&&` / `||` / `!` / `while` 条件与 `match` 模式/守卫之后，
 *    当前路径上各绑定的可能性集合按比较结果与模式交集收窄（不新建符号、无运行期拷贝）；
 *    分支汇合时对未发散路径取并集。
 * 2. **var 自动 val 化**：在无循环的直线与分支流里，每次赋值（含复合赋值展开后的算术/位运算）
 *    都把 `var` 的当前版本推进到新值域；进入循环前保守扫描循环体与条件，凡可能在循环内被写
 *    （赋值、rw 实参、pin）的绑定在入循环前即失效，未被循环改写的绑定照常保持已知值域。
 * 3. **即时快照（[Check.exprDomains]）**：每个表达式求值结束那一刻记下它的值域，避免同一
 *    表达式或 match 臂内的后续副作用改写 `valueDomains` 后读到错版本。
 *
 * 保守纪律（永不估小，只可能估大）：
 * - 溢出 / 除零 / 未知运算 / 混合宽度比较 / pin 中的绑定 / 载荷变体的 `!=` 一律不缩窄；
 * - 表达式内发生改写时，用写入版本号 [Check.domainVersion] 检测并放弃失效的比较事实。
 */

internal typealias DomainMap = IdentityHashMap<Symbol, Domain>

/** 布尔表达式求值结束时，为真 / 为假两条路径上的 [Check.valueDomains] 快照。 */
internal class CondStates(
    val whenTrue: DomainMap,
    val whenFalse: DomainMap,
)

/** 区间二元运算的最大笛卡尔对数；超过时退回各自的外包络区间（保守过近似）。 */
private const val MAX_INTERVAL_PAIRS = 32

// ---------------------------------------------------------------- 状态快照 / 汇合 / 细化

internal fun copyDomainMap(src: DomainMap): DomainMap = DomainMap().also { it.putAll(src) }

internal fun Check.snapshotDomains(): DomainMap = copyDomainMap(valueDomains)

internal fun Check.restoreDomains(state: DomainMap) {
    valueDomains.clear()
    valueDomains.putAll(state)
}

/** 仅保留有限（非 Open / 非全集占位 null）的域进入映射；缺席即表示未知（全集）。 */
private fun isBounded(d: Domain): Boolean = when (d) {
    is Domain.Empty -> true
    is Domain.Ctor -> d.names != null
    is Domain.Ints -> d.ranges != null
    Domain.Open -> false
}

/** 两条可达路径的汇合：只在两边都已知时取并集；任一边缺席（未知）则汇合为未知。 */
internal fun mergeDomains(a: DomainMap, b: DomainMap): DomainMap {
    val out = DomainMap()
    if (a.isEmpty() || b.isEmpty()) return out
    for ((sym, da) in a) {
        val db = b[sym] ?: continue
        val u = union(da, db)
        if (isBounded(u)) out[sym] = u
    }
    return out
}

/** 递增符号的写入版本号：用于检测同一表达式或 match 守卫期间是否被改写。 */
internal fun Check.markDomainMutated(sym: Symbol) {
    domainVersion[sym] = (domainVersion[sym] ?: 0) + 1
}

/** 把域约束按 [ty] 校验并收口到合法域内；类型不可枚举或域形态不符返回 null。 */
internal fun Check.domainForType(d: Domain?, ty: SemaType): Domain? {
    if (d == null || kindOf(ty) == null) return null
    if (ty is SemaType.PseudoInt) {
        return when (d) {
            is Domain.Empty -> d
            is Domain.Ints -> d.ranges?.takeIf { rs -> rs.all { it.lo >= I32_LO && it.hi <= I32_HI } }
                ?.let { Domain.Ints(it) }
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
    if (sym in pinned) {
        valueDomains.remove(sym)
        return
    }
    val d = domainForType(domain, sym.type)
    if (d != null && isBounded(d)) valueDomains[sym] = d else valueDomains.remove(sym)
}

/** 在 [map] 中就地把 [sym] 的域与 [constraint] 求交；返回是否写入了有界域。 */
internal fun Check.refineInPlace(map: DomainMap, sym: Symbol, ty: SemaType, constraint: Domain): Boolean {
    if (sym in pinned) return false
    val base = map[sym] ?: fullDomain(ty)
    if (base is Domain.Open) return false
    val narrowed = intersect(base, constraint)
    return if (isBounded(narrowed)) {
        map[sym] = narrowed
        true
    } else false
}

/** 剥括号后若是指向可追踪局部/形参的裸名字（且未 pin），返回该符号；否则 null。 */
internal fun Check.bareTrackedSym(e: StandardExpr): Symbol? {
    val inner = unwrapGroup(e)
    val sym = (inner as? NameExpr)?.symbol ?: return null
    if (sym !is LocalSymbol && sym !is ParamSymbol) return null
    if (sym in pinned) return null
    return sym
}

/** 进入 lambda 体前移除所有外层非 val 绑定（lambda 不能捕获 var，且外层 var 版本不属其语境）。 */
internal fun Check.dropMutableDomains() {
    val toRemove = ArrayList<Symbol>()
    for ((sym, _) in valueDomains) {
        val kind = when (sym) {
            is LocalSymbol -> sym.kind
            is ParamSymbol -> sym.kind
            else -> null
        }
        if (kind != BindKind.Val) toRemove += sym
    }
    for (sym in toRemove) valueDomains.remove(sym)
}

// ---------------------------------------------------------------- 块 / 表达式值域快照

/** 块作为值时的域：必然不落尾的块不贡献可能值（Empty），否则取尾表达式已记录的值域。 */
internal fun Check.blockValueDomain(block: Block): Domain? {
    if (blockNeverFallsThrough(block)) return Domain.Empty
    val last = block.stmts.lastOrNull() as? ExprStmt ?: return null
    return exprDomains[last.expr]
}

/**
 * 在 [Check.expr] 收口时记录 [expr] 的静态可能性集合（以及布尔名字 / `!` / 括号的条件状态）。
 * 控制流组合式（IfExpr / MatchExpr / BlockExpr / run 调用）已在各自检查点写入 [exprDomains]，
 * 这里只按最终类型（含伪类型物化结果）做校验收口。
 */
internal fun Check.recordExprDomain(expr: StandardExpr, ty: SemaType) {
    if (expr is IfExpr || expr is MatchExpr || expr is BlockExpr || isRunCall(expr)) {
        val clamped = domainForType(exprDomains[expr], ty)
        if (clamped != null && isBounded(clamped)) exprDomains[expr] = clamped else exprDomains.remove(expr)
        return
    }
    if (expr is GroupExpr) {
        val innerCond = condStates[expr.inner]
        if (innerCond != null) condStates[expr] = innerCond else condStates.remove(expr)
    } else if (expr is NotExpr) {
        recordNotCond(expr)
    }

    if (kindOf(ty) == null) {
        exprDomains.remove(expr)
        if (expr !is GroupExpr && expr !is NotExpr && expr !is BinaryExpr) condStates.remove(expr)
        return
    }
    val d = computeExprDomain(expr, ty)
    val clamped = domainForType(d, ty)
    if (clamped != null && isBounded(clamped)) exprDomains[expr] = clamped else exprDomains.remove(expr)
}

private fun isRunCall(expr: StandardExpr): Boolean {
    if (expr !is CallExpr) return false
    val callee = unwrapGroup(expr.callee) as? NameExpr ?: return false
    return (callee.symbol as? BuiltinSymbol)?.name == "run" && expr.args.size == 1 && expr.args[0] is LambdaExpr
}

private fun Check.computeExprDomain(e: StandardExpr, ty: SemaType): Domain? {
    fun single(name: String) = Domain.Ctor(setOf(name))
    fun point(v: Long) = Domain.Ints(listOf(Iv(v, v + 1)))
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
        is IntLit ->
            if ((ty == SemaType.I32 || ty is SemaType.PseudoInt) && e.value.bitLength() <= 31) point(e.value.toLong()) else null
        is CharLit -> if (ty == SemaType.Char) point(e.value.toLong()) else null
        is BoolLit -> if (ty == SemaType.Bool) single(if (e.value) "true" else "false") else null
        is ResultExpr ->
            if (ty is SemaType.Or && (e.variant == "ok" || e.variant == "err")) single(e.variant) else null
        is UnaryMinus -> {
            if (ty != SemaType.I32 && ty !is SemaType.PseudoInt) return null
            // 特判 -2147483648：内侧字面量 2147483648 超出 i32 上界但取负后恰是 I32_LO。
            val lit = unwrapGroup(e.inner) as? IntLit
            if (lit != null) {
                val neg = lit.value.negate()
                return if (neg.bitLength() <= 31) point(neg.toLong()) else null
            }
            val inner = exprDomains[e.inner] as? Domain.Ints ?: return null
            negateInts(inner)
        }
        is BitNotExpr -> {
            if (ty != SemaType.I32) return null
            val inner = exprDomains[e.inner] as? Domain.Ints ?: return null
            bitNotInts(inner)
        }
        is NotExpr -> {
            if (ty != SemaType.Bool) return null
            val inner = exprDomains[e.inner] as? Domain.Ctor ?: return null
            val names = inner.names ?: return null
            Domain.Ctor(names.mapNotNullTo(LinkedHashSet()) { if (it == "true") "false" else if (it == "false") "true" else null })
        }
        is BinaryExpr -> {
            if (ty == SemaType.I32 || ty is SemaType.PseudoInt) {
                computeBinaryIntExprDomain(e, ty)
            } else null
        }
        is NameExpr -> when (val s = e.symbol) {
            is VariantSymbol -> unitMember(s)
            is LocalSymbol, is ParamSymbol -> {
                if (ty == SemaType.Bool && s !in pinned) recordBoolNameCond(e, s)
                if (s in pinned) null else valueDomains[s]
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
        } else null
        is GlobalPathExpr -> e.replacement?.let { exprDomains[it] ?: constDomain(it, ty, 0) }
        is BuiltinPathExpr -> e.replacement?.let { exprDomains[it] ?: constDomain(it, ty, 0) }
        is CallExpr -> {
            val callee = unwrapGroup(e.callee)
            val calleeSym = when (callee) {
                is NameExpr -> callee.symbol
                is FieldExpr -> if (callee.asNameRef) (callee.receiver as? NameExpr)?.symbol else null
                else -> null
            }
            when {
                (e.resultCtor == "ok" || e.resultCtor == "err") && ty is SemaType.Or -> single(e.resultCtor!!)
                calleeSym is VariantSymbol -> anyMember(calleeSym)
                calleeSym is BuiltinSymbol && ty == SemaType.I32 -> builtinIntDomain(calleeSym.name, e.args)
                else -> null
            }
        }
        else -> null
    }
}

/** 常量初值 AST 的静态值域兜底（供未走 expr() 的内建常量字面量或尚未求值完的常量互引使用）。 */
internal fun Check.constDomain(e: StandardExpr, ty: SemaType, depth: Int): Domain? {
    if (depth > MAX_DOMAIN_DEPTH || kindOf(ty) == null) return null
    exprDomains[e]?.let { return domainForType(it, ty) }
    fun single(name: String) = Domain.Ctor(setOf(name))
    fun point(v: Long) = Domain.Ints(listOf(Iv(v, v + 1)))
    return when (e) {
        is GroupExpr -> constDomain(e.inner, ty, depth + 1)
        is IntLit ->
            if ((ty == SemaType.I32 || ty is SemaType.PseudoInt) && e.value.bitLength() <= 31) point(e.value.toLong()) else null
        is CharLit -> if (ty == SemaType.Char) point(e.value.toLong()) else null
        is BoolLit -> if (ty == SemaType.Bool) single(if (e.value) "true" else "false") else null
        is UnaryMinus -> {
            val lit = unwrapGroup(e.inner) as? IntLit
            if (lit != null && (ty == SemaType.I32 || ty is SemaType.PseudoInt)) {
                val neg = lit.value.negate()
                if (neg.bitLength() <= 31) point(neg.toLong()) else null
            } else {
                (constDomain(e.inner, ty, depth + 1) as? Domain.Ints)?.let(::negateInts)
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

// ---------------------------------------------------------------- 整数区间算术

private fun Check.computeBinaryIntExprDomain(e: BinaryExpr, ty: SemaType): Domain.Ints? {
    val lRaw = exprDomains[e.left] as? Domain.Ints
    val rRaw = exprDomains[e.right] as? Domain.Ints
    // 取模与按位与在另一侧未知（全 i32）时依然能推出有界区间（如 x % 2 -> -1..2、x & 3 -> 0..4）。
    val fullI32 = Domain.Ints(listOf(Iv(I32_LO, I32_HI)))
    val a = lRaw ?: if ((e.op == BinOp.Mod || e.op == BinOp.BitAnd) && e.left.type == SemaType.I32) fullI32 else return null
    val b = rRaw ?: if ((e.op == BinOp.Mod || e.op == BinOp.BitAnd) && e.right.type == SemaType.I32) fullI32 else return null
    return binaryIntDomain(e.op, a, b, ty)
}

private fun negateInts(d: Domain.Ints): Domain.Ints? {
    val rs = d.ranges ?: return null
    if (rs.isEmpty()) return Domain.Ints(emptyList())
    val out = ArrayList<Iv>(rs.size)
    for (iv in rs) {
        val lo = 1L - iv.hi
        val hi = 1L - iv.lo
        // -I32_LO 溢出 i32（+2147483648）：保守放弃。
        if (lo < I32_LO || hi > I32_HI) return null
        out += Iv(lo, hi)
    }
    return Domain.Ints(mergeRanges(out))
}

private fun bitNotInts(d: Domain.Ints): Domain.Ints? {
    val rs = d.ranges ?: return null
    if (rs.isEmpty()) return Domain.Ints(emptyList())
    if (rs.size == 1 && rs[0].hi - rs[0].lo == 1L) {
        val v = rs[0].lo.toInt().inv().toLong()
        return Domain.Ints(listOf(Iv(v, v + 1L)))
    }
    return null
}

private fun singletonOf(rs: List<Iv>): Long? =
    if (rs.size == 1 && rs[0].hi - rs[0].lo == 1L) rs[0].lo else null

private fun bbox(rs: List<Iv>): List<Iv> =
    if (rs.size <= 1) rs else listOf(Iv(rs.first().lo, rs.last().hi))

private fun binaryIntDomain(op: BinOp, a: Domain.Ints, b: Domain.Ints, ty: SemaType): Domain.Ints? {
    val ra0 = a.ranges ?: return null
    val rb0 = b.ranges ?: return null
    if (ra0.isEmpty() || rb0.isEmpty()) return Domain.Ints(emptyList())

    val sa = singletonOf(ra0)
    val sb = singletonOf(rb0)

    // 按位与 / 或 / 异或 / 移位：先处理单点精确计算与非负掩码上界。
    when (op) {
        BinOp.BitAnd -> {
            if (sa != null && sb != null) {
                // 伪类型负值宽度未定，仅在具体 i32 或双非负时折单点。
                if (ty == SemaType.I32 || (sa >= 0L && sb >= 0L)) {
                    val v = (sa.toInt() and sb.toInt()).toLong()
                    return Domain.Ints(listOf(Iv(v, v + 1L)))
                }
                return null
            }
            // 任意 32 位整数与非负掩码 y（0 <= y <= m）按位与，结果恒在 [0, m]。
            val aNonNeg = ra0.first().lo >= 0L
            val bNonNeg = rb0.first().lo >= 0L
            val maxBound = when {
                aNonNeg && bNonNeg -> minOf(ra0.last().hi - 1L, rb0.last().hi - 1L)
                aNonNeg -> ra0.last().hi - 1L
                bNonNeg -> rb0.last().hi - 1L
                else -> return null
            }
            return Domain.Ints(listOf(Iv(0L, maxBound + 1L)))
        }
        BinOp.BitOr -> {
            if (sa != null && sb != null && (ty == SemaType.I32 || (sa >= 0L && sb >= 0L))) {
                val v = (sa.toInt() or sb.toInt()).toLong()
                return Domain.Ints(listOf(Iv(v, v + 1L)))
            }
            return null
        }
        BinOp.BitXor -> {
            if (sa != null && sb != null && (ty == SemaType.I32 || (sa >= 0L && sb >= 0L))) {
                val v = (sa.toInt() xor sb.toInt()).toLong()
                return Domain.Ints(listOf(Iv(v, v + 1L)))
            }
            return null
        }
        BinOp.Shl -> {
            if (sa != null && sb != null && sb in 0L..31L) {
                val shifted = sa shl sb.toInt()
                if (shifted in I32_LO until I32_HI) return Domain.Ints(listOf(Iv(shifted, shifted + 1L)))
            }
            return null
        }
        BinOp.Shr -> {
            if (sa != null && sb != null && sb in 0L..31L && (ty == SemaType.I32 || sa >= 0L)) {
                val shifted = (sa.toInt() shr sb.toInt()).toLong()
                return Domain.Ints(listOf(Iv(shifted, shifted + 1L)))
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
        val a2 = x.hi - 1L
        for (y in rb) {
            val b1 = y.lo
            val b2 = y.hi - 1L
            when (op) {
                BinOp.Add -> {
                    val lo = a1 + b1
                    val hi = a2 + b2 + 1L
                    if (lo < I32_LO || hi > I32_HI) return null
                    out += Iv(lo, hi)
                }
                BinOp.Sub -> {
                    val lo = a1 - b2
                    val hi = a2 - b1 + 1L
                    if (lo < I32_LO || hi > I32_HI) return null
                    out += Iv(lo, hi)
                }
                BinOp.Mul -> {
                    val p1 = a1 * b1
                    val p2 = a1 * b2
                    val p3 = a2 * b1
                    val p4 = a2 * b2
                    val minP = minOf(p1, p2, p3, p4)
                    val maxP = maxOf(p1, p2, p3, p4)
                    if (minP < I32_LO || maxP >= I32_HI) return null
                    out += Iv(minP, maxP + 1L)
                }
                BinOp.Div -> {
                    if (b1 <= 0L && b2 >= 0L) return null
                    if (a1 == I32_LO && b1 <= -1L && b2 >= -1L) return null
                    val q1 = a1 / b1
                    val q2 = a1 / b2
                    val q3 = a2 / b1
                    val q4 = a2 / b2
                    val minQ = minOf(q1, q2, q3, q4)
                    val maxQ = maxOf(q1, q2, q3, q4)
                    if (minQ < I32_LO || maxQ >= I32_HI) return null
                    out += Iv(minQ, maxQ + 1L)
                }
                BinOp.Mod -> {
                    if (b1 <= 0L && b2 >= 0L) return null
                    if (a1 == I32_LO && b1 <= -1L && b2 >= -1L) return null
                    if (a1 == a2 && b1 == b2) {
                        val r = a1 % b1
                        out += Iv(r, r + 1L)
                    } else {
                        // 截断余数（LLVM srem）：符号同被除数，绝对值严格小于 |除数| 且不超过 |被除数|。
                        val m = maxOf(abs(b1), abs(b2))
                        val lo = if (a1 >= 0L) 0L else maxOf(-(m - 1L), a1)
                        val hi = (if (a2 <= 0L) 0L else minOf(m - 1L, a2)) + 1L
                        if (lo < I32_LO || hi > I32_HI || lo >= hi) return null
                        out += Iv(lo, hi)
                    }
                }
                else -> return null
            }
        }
    }
    return Domain.Ints(mergeRanges(out))
}

/** 常用整数内建的值域：len 恒非负，abs / min / max 沿区间传播。 */
private fun Check.builtinIntDomain(name: String, args: List<StandardExpr>): Domain.Ints? = when (name) {
    "len" -> Domain.Ints(listOf(Iv(0L, I32_HI)))
    "abs" -> {
        val rs = (args.singleOrNull()?.let { exprDomains[it] } as? Domain.Ints)?.ranges ?: return null
        if (rs.isEmpty()) return Domain.Ints(emptyList())
        val out = ArrayList<Iv>(rs.size)
        for (iv in rs) {
            val a1 = iv.lo
            val a2 = iv.hi - 1L
            if (a1 == I32_LO) return null // abs(INT_MIN) 溢出
            out += when {
                a1 >= 0L -> Iv(a1, a2 + 1L)
                a2 <= 0L -> Iv(-a2, -a1 + 1L)
                else -> Iv(0L, maxOf(-a1, a2) + 1L)
            }
        }
        Domain.Ints(mergeRanges(out))
    }
    "min", "max" -> {
        if (args.size != 2) return null
        val ra = (exprDomains[args[0]] as? Domain.Ints)?.ranges ?: return null
        val rb = (exprDomains[args[1]] as? Domain.Ints)?.ranges ?: return null
        if (ra.isEmpty() || rb.isEmpty()) return Domain.Ints(emptyList())
        val a1 = ra.first().lo
        val a2 = ra.last().hi - 1L
        val b1 = rb.first().lo
        val b2 = rb.last().hi - 1L
        val (lo, hi) = if (name == "min") minOf(a1, b1) to (minOf(a2, b2) + 1L) else maxOf(a1, b1) to (maxOf(a2, b2) + 1L)
        Domain.Ints(listOf(Iv(lo, hi)))
    }
    else -> null
}

// ---------------------------------------------------------------- 条件细化（if / && / || / ! / 守卫）

private fun Check.recordBoolNameCond(expr: NameExpr, sym: Symbol) {
    val base = snapshotDomains()
    val t = copyDomainMap(base)
    val f = copyDomainMap(base)
    refineInPlace(t, sym, SemaType.Bool, Domain.Ctor(setOf("true")))
    refineInPlace(f, sym, SemaType.Bool, Domain.Ctor(setOf("false")))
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

/** 整数 / char 域上 `x op y`（已知 y 的区间表 [other]）在条件为真 / 为假时对 x 成立的约束区间。 */
private fun compareIntConstraints(
    op: BinOp,
    other: List<Iv>,
    fullLo: Long,
    fullHi: Long,
): Pair<Domain.Ints?, Domain.Ints?> {
    if (other.isEmpty()) return null to null
    val oMin = other.first().lo
    val oMax = other.last().hi - 1L
    val isSingle = other.size == 1 && other[0].hi - other[0].lo == 1L
    fun rng(lo: Long, hi: Long) = if (lo < hi) Domain.Ints(listOf(Iv(lo, hi))) else Domain.Ints(emptyList())
    fun complement() = Domain.Ints(subtractRanges(listOf(Iv(fullLo, fullHi)), other))
    return when (op) {
        BinOp.Lt -> rng(fullLo, oMax) to rng(oMin, fullHi)
        BinOp.Le -> rng(fullLo, oMax + 1L) to rng(oMin + 1L, fullHi)
        BinOp.Gt -> rng(oMin + 1L, fullHi) to rng(fullLo, oMax + 1L)
        BinOp.Ge -> rng(oMin, fullHi) to rng(fullLo, oMax)
        BinOp.Eq -> Domain.Ints(other) to (if (isSingle) complement() else null)
        BinOp.Ne -> (if (isSingle) complement() else null) to Domain.Ints(other)
        else -> null to null
    }
}

/**
 * 闭域（bool / variant / Result）上 `x != c` 能否从 x 中排除构造器 c：
 * 只有单值且无载荷时才行——带载荷变体 `o != Opt.some(1)` 仍可能是 `Opt.some(2)`，不能排除 `some`。
 */
private fun Check.canSubtractCtor(ty: SemaType, names: Set<String>): Boolean {
    if (names.size != 1) return false
    return when (ty) {
        SemaType.Bool -> true
        is SemaType.Variant -> variantOf(ty.name, names.first())?.payload == null
        else -> false
    }
}

/**
 * 比较表达式（== / != / < / <= / > / >=）的条件细化。
 *
 * 仅在两边最终类型一致且落在可枚举域内时细化（混合宽度比较如 i32 < i64 不细化）；
 * 若左侧名字在右操作数求值期间被改写（`domainVersion` 变化），放弃左侧细化。
 */
internal fun Check.recordCompareCond(
    expr: BinaryExpr,
    lTy: SemaType,
    rTy: SemaType,
    leftSym: Symbol?,
    leftVerBeforeRight: Int,
) {
    condStates.remove(expr)
    if (lTy != rTy || kindOf(lTy) == null || lTy is SemaType.PseudoInt) return
    val leftValid = leftSym != null && leftSym !in pinned && (domainVersion[leftSym] ?: 0) == leftVerBeforeRight
    val rightSym = bareTrackedSym(expr.right)
    if (!leftValid && rightSym == null) return
    if (leftValid && rightSym != null && leftSym === rightSym) return

    val full = fullDomain(lTy)
    val lDom = domainForType(exprDomains[expr.left], lTy) ?: full
    val rDom = domainForType(exprDomains[expr.right], rTy) ?: full

    val base = snapshotDomains()
    val t = copyDomainMap(base)
    val f = copyDomainMap(base)
    var changed = false

    fun applyPair(sym: Symbol, pair: Pair<Domain?, Domain?>) {
        pair.first?.let { if (refineInPlace(t, sym, lTy, it)) changed = true }
        pair.second?.let { if (refineInPlace(f, sym, lTy, it)) changed = true }
    }

    if ((lTy == SemaType.I32 || lTy == SemaType.Char) && lDom is Domain.Ints && rDom is Domain.Ints) {
        val fullLo = if (lTy == SemaType.I32) I32_LO else 0L
        val fullHi = if (lTy == SemaType.I32) I32_HI else CHAR_HI
        if (leftValid && leftSym != null) applyPair(leftSym, compareIntConstraints(expr.op, rDom.ranges!!, fullLo, fullHi))
        if (rightSym != null) applyPair(rightSym, compareIntConstraints(flipCompare(expr.op), lDom.ranges!!, fullLo, fullHi))
    } else if (lDom is Domain.Ctor && rDom is Domain.Ctor && (expr.op == BinOp.Eq || expr.op == BinOp.Ne)) {
        fun ctorPair(other: Domain.Ctor): Pair<Domain?, Domain?> {
            val eqTrue: Domain = other
            val eqFalse: Domain? = if (canSubtractCtor(lTy, other.names!!)) subtract(full, other) else null
            return if (expr.op == BinOp.Eq) eqTrue to eqFalse else eqFalse to eqTrue
        }
        if (leftValid && leftSym != null) applyPair(leftSym, ctorPair(rDom))
        if (rightSym != null) applyPair(rightSym, ctorPair(lDom))
    }

    if (changed) condStates[expr] = CondStates(t, f)
}

// ---------------------------------------------------------------- 循环写扫描与 for 范围

/** 循环（条件 + 循环体）内可能被写入或 pin 的变量名集合（保守过近似）。 */
internal class LoopWrites(
    val writtenNames: Set<String>,
    val pinnedNames: Set<String>,
)

/** 进循环前扫描所有可能的写点：赋值目标、pin、含非 val 形参的调用实参（含 UFCS 接收者）。 */
internal fun Check.collectLoopWrites(cond: StandardExpr?, body: Block): LoopWrites {
    val written = HashSet<String>()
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

    val scanner = object {
        fun scanLValueSubExprs(lv: LValue) {
            when (lv) {
                is NameLValue -> Unit
                is TupleLValue -> lv.targets.forEach(::scanLValueSubExprs)
                is FieldLValue -> scanLValueSubExprs(lv.receiver)
                is IndexLValue -> {
                    scanLValueSubExprs(lv.receiver)
                    scanExpr(lv.index)
                }
                is DerefLValue -> scanExpr(lv.expr)
            }
        }

        fun scanLValue(lv: LValue) {
            when (lv) {
                is NameLValue -> written += lv.name
                is TupleLValue -> lv.targets.forEach(::scanLValue)
                is FieldLValue -> scanLValueSubExprs(lv.receiver)
                is IndexLValue -> {
                    scanLValueSubExprs(lv.receiver)
                    scanExpr(lv.index)
                }
                is DerefLValue -> scanExpr(lv.expr)
            }
        }

        fun scanBlock(b: Block) {
            for (s in b.stmts) scanStmt(s)
        }

        fun scanStmt(s: Stmt) {
            when (s) {
                is BindStmt -> scanExpr(s.value)
                is AssignStmt -> {
                    scanLValue(s.target)
                    scanExpr(s.value)
                }
                is ExprStmt -> scanExpr(s.expr)
                is PinStmt -> {
                    pinnedNames += s.name
                    written += s.name
                    scanBlock(s.body)
                }
                is WithEnvStmt -> {
                    scanExpr(s.value)
                    scanBlock(s.body)
                }
                is UnsupportedStmt -> Unit
            }
        }

        fun scanCallWrites(call: CallExpr) {
            val callee = unwrapGroup(call.callee)
            when (callee) {
                is NameExpr -> {
                    val sym = lookupQuiet(callee.name)
                    when {
                        sym is BuiltinSymbol -> Unit // 所有内建均为全 val 形参
                        sym is FunSymbol -> {
                            if (sym.paramKinds.any { it != BindKind.Val }) {
                                val hasNamed = call.args.any { it is NamedArgExpr }
                                if (hasNamed) {
                                    call.args.forEach { bareName(it)?.let(written::add) }
                                } else {
                                    call.args.forEachIndexed { i, arg ->
                                        if (sym.paramKinds.getOrNull(i) != BindKind.Val) bareName(arg)?.let(written::add)
                                    }
                                }
                            }
                        }
                        callee.name in genericFuns -> {
                            val decl = genericFuns[callee.name]!!
                            if (decl.params.any { it.kind != BindKind.Val }) {
                                call.args.forEach { bareName(it)?.let(written::add) }
                            }
                        }
                        else -> call.args.forEach { bareName(it)?.let(written::add) }
                    }
                }
                is FieldExpr -> {
                    // 可能是 UFCS（x.bump()）或模块限定调用（mod.bump(x)）：保守检查函数签名。
                    val sym = lookupQuiet(callee.field)
                    val allVal = when {
                        sym is BuiltinSymbol -> true
                        sym is FunSymbol -> sym.paramKinds.all { it == BindKind.Val }
                        callee.field in genericFuns -> genericFuns[callee.field]!!.params.all { it.kind == BindKind.Val }
                        else -> false
                    }
                    if (!allVal) {
                        bareName(callee.receiver)?.let(written::add)
                        call.args.forEach { bareName(it)?.let(written::add) }
                    }
                }
                is BuiltinPathExpr -> Unit
                else -> call.args.forEach { bareName(it)?.let(written::add) }
            }
        }

        fun scanExpr(e: StandardExpr) {
            when (e) {
                is IntLit, is FloatLit, is StringLit, is CharLit, is BoolLit,
                is NameExpr, is GlobalPathExpr, is BuiltinPathExpr,
                is BreakExpr, is ContinueExpr, is UnsupportedExpr -> Unit
                is GroupExpr -> scanExpr(e.inner)
                is UnaryMinus -> scanExpr(e.inner)
                is NotExpr -> scanExpr(e.inner)
                is BitNotExpr -> scanExpr(e.inner)
                is CastExpr -> scanExpr(e.inner)
                is FieldExpr -> scanExpr(e.receiver)
                is DerefExpr -> scanExpr(e.receiver)
                is MutNewExpr -> scanExpr(e.value)
                is WrapExpr -> scanExpr(e.inner)
                is FnAddrExpr -> scanExpr(e.operand)
                is NamedArgExpr -> scanExpr(e.value)
                is BinaryExpr -> {
                    scanExpr(e.left)
                    scanExpr(e.right)
                }
                is IndexExpr -> {
                    scanExpr(e.receiver)
                    scanExpr(e.index)
                }
                is CatchExpr -> {
                    scanExpr(e.left)
                    scanExpr(e.right)
                }
                is ArrayLit -> e.elements.forEach(::scanExpr)
                is TupleExpr -> e.elements.forEach { scanExpr(it.expr) }
                is NewExpr -> e.fields.forEach { scanExpr(it.second) }
                is MapLit -> e.entries.forEach { (k, v) -> scanExpr(k); scanExpr(v) }
                is ResultExpr -> e.args.forEach(::scanExpr)
                is ReturnExpr -> e.value?.let(::scanExpr)
                is LeaveExpr -> e.value?.let(::scanExpr)
                is FailExpr -> e.value?.let(::scanExpr)
                is BlockExpr -> scanBlock(e.block)
                is IfExpr -> {
                    scanExpr(e.cond)
                    scanBlock(e.thenBlock)
                    e.elseBlock?.let(::scanBlock)
                }
                is WhileExpr -> {
                    scanExpr(e.cond)
                    scanBlock(e.body)
                }
                is ForExpr -> {
                    scanExpr(e.start)
                    e.end?.let(::scanExpr)
                    scanBlock(e.body)
                }
                is MatchExpr -> {
                    scanExpr(e.scrutinee)
                    for (arm in e.arms) {
                        arm.guard?.let(::scanExpr)
                        scanExpr(arm.result)
                    }
                }
                is LambdaExpr -> {
                    scanBlock(e.body)
                    e.tailExpr?.let(::scanExpr)
                }
                is CallExpr -> {
                    scanExpr(e.callee)
                    e.args.forEach(::scanExpr)
                    scanCallWrites(e)
                }
            }
        }
    }

    cond?.let(scanner::scanExpr)
    scanner.scanBlock(body)
    return LoopWrites(written, pinnedNames)
}

/** 入循环前令所有可能在循环内被改写的非 val 绑定（以及被 pin 的任何绑定）失效。 */
internal fun Check.invalidateLoopWrites(writes: LoopWrites) {
    if (writes.writtenNames.isEmpty() && writes.pinnedNames.isEmpty()) return
    val toRemove = ArrayList<Symbol>()
    for ((sym, _) in valueDomains) {
        val kind = when (sym) {
            is LocalSymbol -> sym.kind
            is ParamSymbol -> sym.kind
            else -> null
        }
        val hit = sym.name in writes.pinnedNames || (kind != BindKind.Val && sym.name in writes.writtenNames)
        if (hit) toRemove += sym
    }
    for (sym in toRemove) {
        markDomainMutated(sym)
        valueDomains.remove(sym)
    }
}

/** 兜底防线：离开循环时剔除在循环检查期间版本号确实增长过的外层绑定。 */
internal fun Check.dropMutatedSince(state: DomainMap, versionsBefore: IdentityHashMap<Symbol, Int>): DomainMap {
    val out = DomainMap()
    for ((sym, dom) in state) {
        if ((domainVersion[sym] ?: 0) == (versionsBefore[sym] ?: 0)) out[sym] = dom
    }
    return out
}

internal fun Check.snapshotVersions(map: DomainMap): IdentityHashMap<Symbol, Int> {
    val out = IdentityHashMap<Symbol, Int>()
    for ((sym, _) in map) out[sym] = domainVersion[sym] ?: 0
    return out
}

/** `for i in start..end`（体内未写 i）的循环变量范围：[min(start), max(end))。 */
internal fun Check.forRangeDomain(start: StandardExpr, end: StandardExpr): Domain.Ints? {
    val sRanges = (exprDomains[start] as? Domain.Ints)?.ranges
    val eRanges = (exprDomains[end] as? Domain.Ints)?.ranges
    if (sRanges == null && eRanges == null) return null
    if ((sRanges != null && sRanges.isEmpty()) || (eRanges != null && eRanges.isEmpty())) return null
    val lo = sRanges?.first()?.lo ?: I32_LO
    // i < end 且 end <= max(end)，因此 i 的半开上界恰为 max(end)；end 未知时至多 I32_HI - 1。
    val hi = eRanges?.last()?.let { it.hi - 1L } ?: (I32_HI - 1L)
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

/**
 * 块是否绝不自然落到块尾（控制流一定被 return / leave / fail / break / continue 带走）。
 * 与 [Check.blockAlwaysExits] 区分：后者服务函数/lambda 出口覆盖（break/continue 不算退出函数），
 * 本函数服务路径细化（`if x < 5 { break }` 或 `continue` 之后，同一循环体内 x >= 5 同样成立）。
 */
internal fun Check.blockNeverFallsThrough(block: Block): Boolean =
    block.stmts.any { stmtNeverFallsThrough(it) }

private fun Check.stmtNeverFallsThrough(stmt: Stmt): Boolean = when (stmt) {
    is PinStmt -> blockNeverFallsThrough(stmt.body)
    is WithEnvStmt -> blockNeverFallsThrough(stmt.body)
    is ExprStmt -> exprNeverFallsThrough(stmt.expr)
    else -> false
}

internal fun Check.exprNeverFallsThrough(e: StandardExpr): Boolean = when (e) {
    is ReturnExpr, is LeaveExpr, is BreakExpr, is ContinueExpr -> true
    is FailExpr -> e.value != null
    is GroupExpr -> exprNeverFallsThrough(e.inner)
    is IfExpr -> e.elseBlock != null && blockNeverFallsThrough(e.thenBlock) && blockNeverFallsThrough(e.elseBlock)
    is BlockExpr -> blockNeverFallsThrough(e.block)
    is MatchExpr -> e.arms.isNotEmpty() && e.exhaustive && e.arms.all { it.unreachable || exprNeverFallsThrough(it.result) }
    is CallExpr -> {
        val callee = unwrapGroup(e.callee) as? NameExpr
        if ((callee?.symbol as? BuiltinSymbol)?.name == "run" && e.args.size == 1 && e.args[0] is LambdaExpr) {
            blockNeverFallsThrough((e.args[0] as LambdaExpr).asInlineBlock())
        } else false
    }
    else -> false
}
