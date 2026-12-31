package lumos.sema

import lumos.ast.SemaType

/** 一个静态类型所代表的值图是否包含语言身份类型。 */
internal enum class IdentityFact {
    /** 已证明全部可达字段、元素和载荷都不含身份类型。 */
    Free,

    /** 已找到身份类型；[IdentityAnalysis.path] 给出一条到达路径。 */
    Contains,

    /** 信息不足，或存在闭包、外部内存等当前分析不能证明的值图。 */
    Unknown,
}

/**
 * 深层身份分析结果。
 *
 * [path] 是面向诊断的一条类型路径，例如 `Outer.w → Wrap.c → Cell`。
 * `Free` 的路径恒为空；`Contains` 与 `Unknown` 的路径以当前类型或具体字段位置开始。
 */
internal data class IdentityAnalysis(
    val fact: IdentityFact,
    val path: List<String> = emptyList(),
)

private val identityFree = IdentityAnalysis(IdentityFact.Free)

private fun identityContains(at: String) = IdentityAnalysis(IdentityFact.Contains, listOf(at))

private fun identityUnknown(at: String) = IdentityAnalysis(IdentityFact.Unknown, listOf(at))

private fun IdentityAnalysis.prepend(prefix: String): IdentityAnalysis =
    if (fact == IdentityFact.Free) this else copy(path = listOf(prefix) + path)

private fun combineIdentityAnalyses(results: Iterable<IdentityAnalysis>): IdentityAnalysis {
    var unknown: IdentityAnalysis? = null
    for (result in results) {
        when (result.fact) {
            IdentityFact.Contains -> return result
            IdentityFact.Unknown -> if (unknown == null) unknown = result
            IdentityFact.Free -> Unit
        }
    }
    // Contains 优先于 Unknown：任一分支确定含身份，整体就不能判为无身份或未知。
    return unknown ?: identityFree
}

/**
 * 分析 [type] 的值图。确定结果按顶层查询类型缓存；递归中间结果不缓存。
 *
 * 互递归类型的某个子查询可能暂时经回边到达根类型。如果缓存这种中间结果，
 * 根类型后续字段里的身份就会丢失，因此只有完整顶层分析才进入缓存。
 */
internal fun Check.identityAnalysis(type: SemaType): IdentityAnalysis {
    identityAnalysisCache[type]?.let { return it }
    val result = identityAnalysisUncached(type, linkedSetOf())
    if (result.fact != IdentityFact.Unknown) identityAnalysisCache[type] = result
    return result
}

internal fun Check.identityFact(type: SemaType): IdentityFact = identityAnalysis(type).fact

private fun Check.identityAnalysisUncached(
    type: SemaType,
    visiting: MutableSet<SemaType>,
): IdentityAnalysis {
    if (type is SemaType.Mut) return identityContains(TypeDisplay.type(type))
    if (type is SemaType.Struct && structs[type.name]?.identity == true) {
        return identityContains(TypeDisplay.type(type))
    }
    // 存在性查询遇回边时，这条边本身没有新增身份；其余字段仍继续展开。
    if (!visiting.add(type)) return identityFree
    try {
        return when (type) {
            is SemaType.Bits, is SemaType.PseudoInt, is SemaType.PhaseInt,
            SemaType.Bool, SemaType.Tribool, SemaType.Char, SemaType.Str,
            SemaType.Unit, SemaType.Never, is SemaType.Mark,
            -> identityFree

            // 不透明外部类型是身份句柄:传递即共享、只比同一性(identityType 同判)。
            is SemaType.Opaque -> identityContains(TypeDisplay.type(type))

            is SemaType.Mut -> identityContains(TypeDisplay.type(type))

            is SemaType.Struct -> {
                val symbol = structs[type.name] ?: return identityUnknown(TypeDisplay.type(type))
                if (symbol.identity) return identityContains(TypeDisplay.type(type))
                combineIdentityAnalyses(
                    symbol.fields.map { field ->
                        identityChild(
                            field.sema,
                            "${TypeDisplay.type(type)}.${field.name}",
                            visiting,
                        )
                    },
                )
            }

            is SemaType.Variant -> {
                val symbol = variantTypes[type.name]
                when {
                    symbol != null -> combineIdentityAnalyses(
                        symbol.variants.map { member ->
                            member.payload?.let {
                                identityChild(it, "${TypeDisplay.type(type)}.${member.name}", visiting)
                            } ?: identityFree
                        },
                    )

                    // 表 enum 实例是 flat 行号；关联列只允许编译期标量和 string。
                    type.name in enumTables -> identityFree
                    else -> identityUnknown(TypeDisplay.type(type))
                }
            }

            is SemaType.Array -> identityChild(
                type.elem,
                "${TypeDisplay.type(type)} 的元素",
                visiting,
            )

            is SemaType.Map -> combineIdentityAnalyses(
                listOf(
                    identityChild(type.key, "${TypeDisplay.type(type)} 的键", visiting),
                    identityChild(type.value, "${TypeDisplay.type(type)} 的值", visiting),
                ),
            )

            is SemaType.Or -> combineIdentityAnalyses(
                listOf(
                    identityChild(type.ok, "${TypeDisplay.type(type)}.ok", visiting),
                    identityChild(type.err, "${TypeDisplay.type(type)}.err", visiting),
                ),
            )

            // 泛型、对象擦除、错误恢复和契约占位没有足够具体的信息。
            is SemaType.Var, SemaType.Self, SemaType.AnyObj,
            SemaType.Error, SemaType.VoidUnit, SemaType.VoidNever,
            -> identityUnknown(TypeDisplay.type(type))

            // 函数签名不携带闭包环境；外部指针与非托管值也不证明目标值图。
            is SemaType.Fun, is SemaType.FfiStruct,
            is SemaType.Ptr, is SemaType.Addr,
            -> identityUnknown(TypeDisplay.type(type))
        }
    } finally {
        visiting.remove(type)
    }
}

private fun Check.identityChild(
    type: SemaType?,
    prefix: String,
    visiting: MutableSet<SemaType>,
): IdentityAnalysis =
    if (type == null) identityUnknown(prefix)
    else identityAnalysisUncached(type, visiting).prepend(prefix)
