package lumos.sema

import lumos.ast.BindKind
import lumos.ast.LocalSymbol
import lumos.ast.NamedType
import lumos.ast.OrType
import lumos.ast.SemaType
import lumos.ast.SliceType
import lumos.ast.TypeAst
import lumos.ast.UnionType
import lumos.ast.VariantDecl
import lumos.ast.VariantSymbol
import lumos.ast.VariantTypeDecl
import lumos.ast.VariantTypeSymbol
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Diag
import lumos.shared.diag.Span
import java.math.BigInteger

/**
 * 联合类型 `(A | B | C)` 的解析与去糖:成员唯一、嵌套自动展平、顺序无关;解析结果是匿名
 * variant(`SemaType.Variant`,规范名即人读形),成员符号与合成声明登记后交给既有的
 * variant 机制(布局/构造/匹配/穷尽性)。成员类型的值在期望联合处隐式加宽([widenExpr])。
 */

/** 类型位的联合:逐成员解析 → 展平 → 去重(lint) → 规范排序 → 登记。 */
internal fun Check.unionType(ast: UnionType): SemaType {
    val flat = ArrayList<Pair<SemaType, Span>>()
    var bad = false
    for (member in ast.members) {
        val t = resolveType(member)
        when {
            t == SemaType.Error -> bad = true

            // T or E / Result 不在载荷域里:T or E 标注的位置纪律已由 resolveType 点名,不重复;
            // Result[…] 形态这里点名。
            t is SemaType.Or -> {
                if (member !is OrType) diagnostics.error(
                    Category.Unimplemented, member.span,
                    "联合成员不能是 Result(与变体载荷同域):请先 match 拆开再并入",
                )
                bad = true
            }

            t is SemaType.Var -> {
                diagnostics.error(
                    Category.Type, member.span,
                    "联合的成员不能是类型参数(第一版;同泛型 variant):${TypeDisplay.type(t)}",
                )
                bad = true
            }

            // 载荷域与变体成员同域:数值标量/bool/char 或对象(string/数组/struct/variant/闭包)。
            // T or E、unit/never、mark、指针、身份盒都不在其中。
            !t.isArrayElemAllowed -> {
                diagnostics.error(
                    Category.Unimplemented, member.span,
                    "联合成员只支持数值标量(任意宽度)/bool/char 或对象(string/数组/struct/variant/闭包)" +
                        "(与变体载荷同域),得到 ${TypeDisplay.type(t)}",
                )
                bad = true
            }

            // 嵌套联合自动展平:((A | B) | C) ≡ (A | B | C)。
            t is SemaType.Variant && Unions.isUnionName(t.name) ->
                Unions.members(t.name)!!.forEach { flat += it to member.span }

            else -> flat += t to member.span
        }
    }
    if (bad) return SemaType.Error

    // 去重:成员是集合。重复写法点名后照常去重(TYP-003 可调 lint,默认 Warning)。
    val unique = LinkedHashMap<SemaType, Span>()
    for ((t, sp) in flat) {
        if (unique.containsKey(t)) {
            reportDiag(
                Diag.DuplicateUnionMember, sp,
                "联合成员重复:${TypeDisplay.type(t)} 已在联合里(成员是集合,重复项已去重;--lint duplicate-union-member=…)",
            )
        } else {
            unique[t] = sp
        }
    }
    val members = unique.keys.sortedBy { TypeDisplay.type(it) }
    if (members.size == 1) {
        // (A | A):去重后不成联合,类型退化为该成员。
        reportDiag(
            Diag.DuplicateUnionMember, ast.span,
            "联合去重后只剩一个成员 ${TypeDisplay.type(members[0])}:类型即该成员,联合括号可省略",
        )
        return members[0]
    }

    val name = Unions.name(members)
    Unions.register(name, members)
    registerUnion(name, members, ast.span)
    return SemaType.Variant(name)
}

/**
 * 登记联合的符号与合成声明(按规范名幂等)。成员符号的内部名全局唯一(见 [Unions.memberName]);
 * 合成声明的载荷 type 位是占位——下游只认 Check 回填的 semaPayload,具名标量成员写成
 * NamedType 以便 CoreToLow 选出与具名变体相同的槽形态。
 */
private fun Check.registerUnion(name: String, members: List<SemaType>, span: Span) {
    variantTypes[name]?.let { return }
    unionInstantiations[name] = VariantTypeDecl(
        name,
        members.map { m ->
            VariantDecl(Unions.memberName(name, m), unionPayloadAst(m, span), span).also { it.semaPayload = m }
        },
        span,
    )
    val symbols = members.mapIndexed { i, m ->
        VariantSymbol(Unions.memberName(name, m), name, i, m).also {
            it.declSpan = span
            it.declFile = currentFileKey
            // 按成员名索引的全局表:限定名解析/模式解析的唯一权威路径(variantOf)。
            // 内部名带联合后缀,不会与用户构造器名撞名。
            variants.getOrPut(it.name) { mutableListOf() }.add(it)
        }
    }
    variantTypes[name] = VariantTypeSymbol(name, symbols).also {
        it.declSpan = span
        it.declFile = currentFileKey
    }
}

private fun unionPayloadAst(m: SemaType, span: Span): TypeAst = when (m) {
    is SemaType.Struct -> NamedType(m.name, emptyList(), span)
    is SemaType.Variant -> NamedType(m.name, emptyList(), span)
    is SemaType.FfiStruct -> NamedType(m.name, emptyList(), span)
    is SemaType.Opaque -> NamedType(m.name, emptyList(), span)
    is SemaType.Bits -> NamedType(TypeDisplay.type(m), emptyList(), span)
    SemaType.Bool -> NamedType("bool", emptyList(), span)
    SemaType.Tribool -> NamedType("tribool", emptyList(), span)
    SemaType.Char -> NamedType("char", emptyList(), span)
    SemaType.Str -> NamedType("string", emptyList(), span)
    // 复合成员(数组/函数/地址):非 NamedType 即按 MIXED 槽形态处理,类型权威在 semaPayload。
    else -> SliceType(NamedType("unit", emptyList(), span), span)
}

/** 错误类型的成员集合:联合取其成员,单个类型即自身。 */
internal fun errorMembers(e: SemaType): List<SemaType> =
    if (e is SemaType.Variant && Unions.isUnionName(e.name)) Unions.members(e.name)!! else listOf(e)

/** 由成员集合重建错误类型(保持给出顺序;至少一个成员)。 */
internal fun Check.errorTypeOfMembers(members: List<SemaType>, span: Span): SemaType =
    members.reduce { acc, m -> unionOf(acc, m, span) }

/** 立即处理型值:返回 T or E 的立即处理型调用(门禁已登记或按被调函数类型可判),或括号透传。 */
internal fun Check.isImmediateSource(e: StandardExpr): Boolean = e in immediateNodes || immediateCall(e)

/** 块的尾表达式是否经由立即处理型值(if/match 臂、嵌套块的尾值递归)。 */
internal fun Check.tailIsImmediate(e: StandardExpr): Boolean {
    val u = unwrapGroup(e)
    if (isImmediateSource(u)) return true
    return when (u) {
        is IfExpr -> blockTailIsImmediate(u.thenBlock) || u.elseBlock?.let(::blockTailIsImmediate) == true
        is MatchExpr -> u.arms.any { tailIsImmediate(it.result) }
        is BlockExpr -> blockTailIsImmediate(u.block)
        else -> false
    }
}

private fun Check.blockTailIsImmediate(b: Block): Boolean {
    val last = b.stmts.lastOrNull() as? ExprStmt ?: return false
    return tailIsImmediate(last.expr)
}

/** 这一环的处理器块:环的表达式是带参块 `{ *name [: T] -> … }`(括号透明)。 */
internal fun handlerBlockOf(link: StandardExpr): BlockExpr? =
    (unwrapGroup(link) as? BlockExpr)?.takeIf { it.block.params.isNotEmpty() }

/**
 * or 处理链的错误绑定:隐式的 e;这一环是带参块 `{ *name [: T] -> … }` 时是参数名。
 *  - 无标注、或标注覆盖全部错误类型:完全处理(块类型是成功类型,必须是链的最后一环);
 *  - 标注是当前错误类型的真子集(某个成员,或子联合 `(E1 | E2)`):**过滤**——只处理这些错误,
 *    其余重抛给右边的下一环,块类型 = 成功类型 or 剩余错误(Check 回填 [OrFilter],Desugar
 *    据此合成对当前错误值的 match;块内参数的类型是标注)。
 * 参数个数不对/标注不是子集时点名并退回隐式的 e。带参块登记到 [orErrParamBlock](块位门放行)。
 */
internal fun Check.handlerBinding(right: StandardExpr, errTy: SemaType, span: Span): LocalSymbol {
    val implicit = LocalSymbol("e", errTy, BindKind.Val)
    val handler = handlerBlockOf(right) ?: return implicit
    val params = handler.block.params
    orErrParamBlock = handler.block
    handler.orFilter = null
    if (params.size != 1) {
        diagnostics.error(Category.Result, handler.span, "or 右侧的块只接受一个参数——它绑定本环的错误值")
        return implicit
    }
    val (name, typeAst) = params[0]
    if (typeAst == null) return LocalSymbol(name, errTy, BindKind.Val)
    val annot = resolveType(typeAst)
    if (annot == SemaType.Error) return LocalSymbol(name, SemaType.Error, BindKind.Val)
    val all = errorMembers(errTy)
    val covered = errorMembers(annot)
    if (covered.any { it !in all }) {
        diagnostics.error(
            Category.Result, typeAst.span,
            "or 处理块的参数类型 ${TypeDisplay.type(annot)} 不是当前错误类型 ${TypeDisplay.type(errTy)} 的子集" +
                "(只能从中挑选要处理的错误类型:某个成员,或子联合)",
        )
        return LocalSymbol(name, errTy, BindKind.Val)
    }
    if (covered.size < all.size) {
        val remaining = all.filter { it !in covered }
        handler.orFilter = OrFilter(
            errTy, covered, errorTypeOfMembers(remaining, handler.span),
            "<or-err@${handler.span}>",
        )
    }
    // 过滤块里参数的类型是标注(收窄后的视图);完全处理时就是当前错误类型。
    return LocalSymbol(name, if (handler.orFilter != null) annot else errTy, BindKind.Val)
}

/**
 * 把两个错误类型合成联合(过滤块重抛的剩余错误等由成员集合重建错误类型时用):已是最外层
 * 联合的成员并入(展平),规范登记同类型位;合成后只剩一个类型时就是它本身。
 */
internal fun Check.unionOf(a: SemaType, b: SemaType, span: Span): SemaType {
    val members = listOf(a, b)
        .flatMap { t -> if (t is SemaType.Variant && Unions.isUnionName(t.name)) Unions.members(t.name)!! else listOf(t) }
        .distinct()
        .sortedBy { TypeDisplay.type(it) }
    if (members.size == 1) return members[0]
    val name = Unions.name(members)
    Unions.register(name, members)
    registerUnion(name, members, span)
    return SemaType.Variant(name)
}

/**
 * 隐式加宽的目标成员:值类型恰是联合的某个成员时返回该成员符号(调用方合成构造)。
 * 不是联合、类型不是其成员、类型参数等情况返回 null。
 */
internal fun Check.unionMember(union: SemaType.Variant, value: SemaType): VariantSymbol? {
    if (!Unions.isUnionName(union.name) || value is SemaType.Error || value is SemaType.Var) return null
    if (Unions.members(union.name)?.contains(value) != true) return null
    return variantTypes[union.name]?.variants?.firstOrNull { it.payload == value }
}

/**
 * 错误类型的加宽关系:`inner` 的失败值可以直接作为 `outer` 类型的失败传出——两者相同、
 * `outer` 是包含 `inner` 的联合,或 `inner` 是 `outer` 的子联合(与值位的联合包含关系一致)。
 * fun 自动传播、`or fail`、链尾透传、错误侧加宽的类型裁决共用。
 */
internal fun Check.errWidensTo(inner: SemaType, outer: SemaType): Boolean {
    if (inner == outer) return true
    val union = outer as? SemaType.Variant ?: return false
    if (unionMember(union, inner) != null) return true
    return inner is SemaType.Variant && Unions.isUnionName(inner.name) &&
        Unions.members(inner.name)!!.all { unionMember(union, it) != null }
}

/**
 * 联合的隐式加宽(expr() 尾部的统一裁决):期望是联合、值类型是其成员时,在节点上打加宽标记
 * 并把节点类型定为联合——Desugar 据此合成成员构造器调用。值域精确到该成员(联合是闭域
 * 构造器类型,成员即构造器),后续 match 的可达性/穷尽性照常工作。
 *
 * 返回联合类型(已加宽)或 [SemaType.Error](已点名);不适用返回 null,调用方照常定型。
 * 不带期望的复查保持此前已定的加宽(同一源码出现处的静态类型不变)。
 */
internal fun Check.widenExpr(node: StandardExpr, expected: SemaType?, ty: SemaType): SemaType? {
    // 错误侧加宽:期望是 T or (E1 | E2) 而值是 T or E1(ok 相同、E1 是联合的成员)。
    if (expected is SemaType.Or && ty is SemaType.Or && ty != expected && ty.ok == expected.ok &&
        errWidensTo(ty.err, expected.err)
    ) {
        node.widen = null
        node.widenUnion = null
        node.widenOr = ty to expected
        // 错误载荷域是 E1 的构造器名,与联合的域不同名——不保留。
        exprPayloads.remove(node)
        return expected
    }
    node.widenOr?.let { (from, to) ->
        // 不带期望的复查保持此前已定的加宽(同一源码出现处的静态类型不变)。
        if (ty == from) return to
        node.widenOr = null
    }
    val union = expected as? SemaType.Variant
    if (union == null || !Unions.isUnionName(union.name)) {
        // 不带期望(或期望不是联合)的复查:节点此前已按联合定型时保持——同一源码出现处的静态类型不变。
        val prev = node.widen
        val prevUnion = node.widenUnion
        if (prev != null && ty == prev.payload) return SemaType.Variant(prev.variantTypeName)
        if (prevUnion != null && ty == prevUnion.first) return prevUnion.second
        node.widen = null
        node.widenUnion = null
        return null
    }
    node.widen = null
    node.widenUnion = null
    node.widenOr = null
    if (ty == union || ty == SemaType.Error || ty == SemaType.Never) return null
    var member = unionMember(union, ty)
    if (ty is SemaType.PseudoInt) {
        val target = materializePseudoIntoUnion(node, union) ?: return null
        if (target == SemaType.Error) return SemaType.Error
        materializeExpr(node, target as SemaType.Bits)
        member = unionMember(union, target)
    }
    val result = SemaType.Variant(member?.variantTypeName ?: union.name)
    when {
        member != null -> {
            node.widen = member
            exprDomains[node] = Domain.Ctor(setOf(member.name))
        }

        // 子联合 → 超联合:成员都是目标联合的成员(集合的包含关系),按成员重标记。
        ty is SemaType.Variant && Unions.isUnionName(ty.name) &&
            Unions.members(ty.name)!!.all { unionMember(union, it) != null } -> {
            node.widenUnion = ty to union
            val names = Unions.members(ty.name)!!.mapTo(LinkedHashSet()) { unionMember(union, it)!!.name }
            exprDomains[node] = Domain.Ctor(names)
        }

        else -> return null
    }
    // 值域精确到成员;成员类型下的条件/字段/载荷域对联合值不再适用。
    condStates.remove(node)
    exprFieldDomains.remove(node)
    exprPayloads.remove(node)
    return result
}

/**
 * 伪整型 × 联合期望的唯一物化路径——**按类型判定,与值域无关**:恰好一个整型成员才物化
 * (同一个字面量不会因为别的成员的值域而时合法时不合法)。多个整型成员点名;按值恰好只有
 * 一个成员放得下时在报错里提示修正写法(带后缀的字面量)。没有整型成员返回 null(由
 * expect 报类型不匹配)。
 */
private fun Check.materializePseudoIntoUnion(node: StandardExpr, union: SemaType.Variant): SemaType? {
    val intMembers = Unions.members(union.name)!!.filter(::isIntBits)
    if (intMembers.isEmpty()) return null
    if (intMembers.size == 1) return intMembers[0]
    val value = literalIntValue(node)
    val fits = value?.let { v -> intMembers.filter { intBoundsOf(it)!!.let { (lo, hi) -> v >= lo && v < hi } } }
    val hint = when {
        value == null -> "——请给字面量加类型后缀(如 123'i64)"
        fits == null -> ""
        fits.isEmpty() -> "——该值超出所有整型成员的值域;请给字面量加类型后缀"
        fits.size == 1 -> "——按值只有 ${TypeDisplay.type(fits[0])} 放得下,可写 $value'${TypeDisplay.type(fits[0])}"
        else -> "——按值域仍不唯一,可写 $value'${TypeDisplay.type(fits[0])}(或其它放得下的成员)"
    }
    diagnostics.error(
        Category.Type, node.span,
        "联合 ${Unions.display(union.name)} 有多个整型成员 ${Unions.name(intMembers)}:" +
            "无后缀整数字面量没有唯一的物化路径$hint",
    )
    return SemaType.Error
}

/**
 * lambda 字面量 × 联合期望:唯一物化路径 = 恰好一个函数类型成员——按它检查,随后由
 * [widenExpr] 加宽。没有函数成员返回原期望(照常报不匹配);多个函数成员点名并返回 null。
 */
internal fun Check.lambdaExpected(expected: SemaType?, node: StandardExpr): SemaType? {
    val union = expected as? SemaType.Variant ?: return expected
    if (!Unions.isUnionName(union.name)) return expected
    val funs = Unions.members(union.name)!!.filterIsInstance<SemaType.Fun>()
    if (funs.size == 1) return funs[0]
    if (funs.size > 1) {
        diagnostics.error(
            Category.Type, node.span,
            "联合 ${Unions.display(union.name)} 有多个函数类型成员:lambda 的类型没有唯一的物化路径" +
                "(请先绑定到具名类型,或给 lambda 标注确定的函数类型)",
        )
    }
    return null
}

/** 字面量整数值(IntLit 与其取负;带后缀/运算的不取)。 */
private fun literalIntValue(e: StandardExpr): BigInteger? = when (e) {
    is IntLit -> e.value
    is UnaryMinus -> (e.inner as? IntLit)?.value?.negate()
    else -> null
}
