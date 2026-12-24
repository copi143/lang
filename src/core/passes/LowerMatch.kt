package lumos.core.passes

import lumos.ast.*
import lumos.ast.core.*
import lumos.shared.diag.Span
import lumos.sema.Tuples
import lumos.sema.intBoundsOf
import lumos.sema.isObjType
import java.math.BigInteger

/**
 * 把 match 下降成 CoreMultiBranch：
 *
 *   var result = zero
 *   {
 *     val scrut = ...
 *     val tag = tag(scrut)   // 仅在有 tag 模式时生成
 *     CoreMultiBranch([
 *       Branch(tag == variant, { bind payload; result = armResult }),
 *       ...
 *     ])
 *   }
 *   result
 *
 * 模式绑定使用 owned=false 的借用绑定；scrutinee 放在 CoreScopeStmt 中，退出时释放。
 */
class LowerMatch(program: CoreProgram) : CoreRewrite(program) {
    /** 模式绑定的 owned 判定(引用语义才需要接管/释放):flat variant 是纯值,
     *  排除在引用之外;flat struct 是 record 形态 rt 对象,仍是引用。 */
    private fun isRefType(ty: SemaType?): Boolean =
        ty != null && ty.isObjType && (ty as? SemaType.Variant)?.name !in program.flatVariants

    private val variantTags: Map<String, Int> =
        (program.decls.filterIsInstance<VariantTypeDecl>()
            .flatMap { it.variants.mapIndexed { index, variant -> variant.name to index } } +
                // 表 enum 的行即 variant，行号即 tag。
                program.decls.filterIsInstance<EnumDecl>()
                    .flatMap { t -> t.rows.mapIndexed { index, row -> row.name to index } }).toMap()

    /** 变体名 -> 载荷的 SemaType(Check 回填;无载荷/未知默认 i32 兼容旧行为)。 */
    private val variantPayloads: Map<String, SemaType> =
        program.decls.filterIsInstance<VariantTypeDecl>()
            .flatMap { d -> d.variants.mapNotNull { v -> v.semaPayload?.let { v.name to it } } }
            .toMap()

    private fun tagEq(tagName: String, tag: Long, span: Span): CoreBinaryExpr =
        CoreBinaryExpr(BinOp.Eq, name(tagName, SemaType.I32), intLit(tag, span), SemaType.Bool, span)

    /** 任意宽度整数的范围比较条件 lo <= x && x < hi；贴到类型极值端点时省去恒真一侧（避免 hi == max+1 字面量溢出）。 */
    private fun rangeCond(value: CoreExpr, lo: BigInteger, hi: BigInteger, span: Span): CoreExpr {
        val ty = value.type
        val bounds = intBoundsOf(ty)
        val needGe = bounds == null || lo > bounds.first
        val needLt = bounds == null || hi < bounds.second
        val ge = if (needGe) CoreBinaryExpr(BinOp.Ge, value, CoreIntLit(lo, null, ty, span), SemaType.Bool, span) else null
        val lt = if (needLt) CoreBinaryExpr(BinOp.Lt, value, CoreIntLit(hi, null, ty, span), SemaType.Bool, span) else null
        return when {
            ge != null && lt != null -> CoreBinaryExpr(BinOp.BoolAnd, ge, lt, SemaType.Bool, span)
            ge != null -> ge
            lt != null -> lt
            else -> CoreBoolLit(true, SemaType.Bool, span)
        }
    }

    private fun patternUsesTag(pattern: Pattern): Boolean = when (pattern) {
        is Pattern.Invalid -> error("CoreToLow: 不合法的模式字面量应已在 Check 拒绝")
        is Pattern.Typed -> error("LowerMatch: 带类型的绑定应已在 Check 归一为成员构造器模式")
        is Pattern.Wildcard, is Pattern.Struct, is Pattern.Tuple -> false
        is Pattern.Int, is Pattern.Result, is Pattern.Bool, is Pattern.TriboolLit, is Pattern.Char, is Pattern.Range -> true
        is Pattern.Or -> pattern.alternatives.any(::patternUsesTag)
        is Pattern.Name -> pattern.resolvedVariant != null || variantTags[pattern.name] != null
    }

    private fun patternCond(pattern: Pattern, tagName: String?, scrutRef: CoreExpr? = null): CoreExpr = when (pattern) {
        is Pattern.Typed -> error("LowerMatch: 带类型的绑定应已在 Check 归一为成员构造器模式")
        is Pattern.Struct, is Pattern.Tuple -> subPatternCond(pattern, scrutRef ?: name(tagName ?: "", SemaType.Error))
        is Pattern.Invalid -> error("CoreToLow: 不合法的模式字面量应已在 Check 拒绝")
        is Pattern.Wildcard -> CoreBoolLit(true, SemaType.Bool, pattern.span)
        is Pattern.Int -> {
            val target = if (tagName != null) name(tagName, SemaType.I32) else scrutRef!!
            CoreBinaryExpr(BinOp.Eq, target, CoreIntLit(pattern.value, null, target.type, pattern.span), SemaType.Bool, pattern.span)
        }
        // bool/char 的 tag 由 lowerTag 统一为 i32 视图(bool 加宽 0/1,char 即码点)。
        is Pattern.Bool -> tagEq(tagName!!, if (pattern.value) 1 else 0, pattern.span)
        is Pattern.TriboolLit -> tagEq(tagName!!, pattern.value.code.toLong(), pattern.span)
        is Pattern.Char -> tagEq(tagName!!, pattern.value.toLong(), pattern.span)
        is Pattern.Range -> {
            // 上界开区间,与 for 的 start..end 一致:lo <= x && x < hi。
            val target = if (tagName != null) name(tagName, SemaType.I32) else scrutRef!!
            rangeCond(target, pattern.lo, pattern.hi, pattern.span)
        }

        is Pattern.Or -> pattern.alternatives.map { patternCond(it, tagName, scrutRef) }
            .reduce { a, b -> CoreBinaryExpr(BinOp.BoolOr, a, b, SemaType.Bool, pattern.span) }

        is Pattern.Result -> if (pattern.qualifier == "Result") {
            tagEq(tagName!!, if (pattern.variant == "ok") 1 else 0, pattern.span)
        } else {
            // 限定变体模式:Check 已解析成员符号,归一化按裸名模式处理
            // (符号随行——跨类型同名成员的 tag 权威)。
            patternCond(
                Pattern.Name(pattern.variant, pattern.inner, pattern.span)
                    .also { it.resolvedVariant = pattern.resolvedVariant },
                tagName,
            )
        }
        is Pattern.Name -> {
            val tag = pattern.resolvedVariant?.tag ?: variantTags[pattern.name]
            if (tag != null) tagEq(tagName!!, tag.toLong(), pattern.span) else CoreBoolLit(
                true,
                SemaType.Bool,
                pattern.span
            )
        }
    }

    private fun patternBindings(
        pattern: Pattern,
        scrutName: String,
        scrutType: SemaType,
    ): List<CoreStmt> {
        val out = mutableListOf<CoreStmt>()
        when (pattern) {
            is Pattern.Result -> if (pattern.qualifier != "Result") {
                // 限定变体模式:归一化按裸名模式处理(符号随行,载荷权威)。
                out += patternBindings(
                    Pattern.Name(pattern.variant, pattern.inner, pattern.span)
                        .also { it.resolvedVariant = pattern.resolvedVariant },
                    scrutName, scrutType,
                )
            } else {
                val inner = pattern.inner as? Pattern.Name
                if (inner != null) {
                    val or = scrutType as SemaType.Or
                    val payloadType = if (pattern.variant == "ok") or.ok else or.err
                    out += CoreBindStmt(
                        BindKind.Val,
                        inner.name,
                        CorePayloadExpr(
                            name(scrutName, scrutType, BindKind.Val),
                            pattern.variant == "ok",
                            payloadType,
                            pattern.span
                        ),
                        pattern.span,
                        owned = false,
                    )
                }
            }

            is Pattern.Name -> {
                val sym = pattern.resolvedVariant
                val tag = sym?.tag ?: variantTags[pattern.name]
                val inner = pattern.inner as? Pattern.Name
                if (tag != null && inner != null) {
                    val payloadTy = sym?.payload ?: variantPayloads[pattern.name] ?: SemaType.I32
                    // 对象载荷:读取 retain 了一份,绑定接管(出域释放),借用会在
                    // 臂值逃逸时悬垂;标量/纯值载荷是拷贝,维持借用。
                    val payloadOwned = isRefType(payloadTy)
                    out += CoreBindStmt(
                        BindKind.Val,
                        inner.name,
                        CorePayloadExpr(
                            name(scrutName, scrutType, BindKind.Val),
                            null,
                            payloadTy,
                            pattern.span
                        ),
                        pattern.span,
                        owned = payloadOwned,
                    )
                } else if (tag == null && pattern.inner == null) {
                    out += CoreBindStmt(
                        BindKind.Val,
                        pattern.name,
                        name(scrutName, scrutType, BindKind.Val),
                        pattern.span,
                        owned = false,
                    )
                }
            }

            is Pattern.Struct, is Pattern.Tuple -> out += subPatternBindings(
                pattern,
                name(scrutName, scrutType, BindKind.Val),
                (scrutType as? SemaType.Struct)?.name ?: "",
            )

            else -> Unit
        }
        return out
    }

    private fun structDeclOf(name: String): StructDecl? =
        program.decls.filterIsInstance<StructDecl>().firstOrNull { it.name == name }

    /** struct 模式与字段子模式的条件(字段值直比;不经过 tag 视图)。 */
    private fun subPatternCond(pattern: Pattern, value: CoreExpr): CoreExpr = when (pattern) {
        is Pattern.Typed -> error("LowerMatch: 带类型的绑定应已在 Check 归一为成员构造器模式")
        is Pattern.Tuple -> {
            val elems = (value.type as? SemaType.Struct)?.name?.let { Tuples.elements(it) } ?: emptyList()
            pattern.elements.mapIndexed { i, sub ->
                subPatternCond(sub, CoreFieldExpr(value, "v${i + 1}", elems.getOrElse(i) { SemaType.Error }, pattern.span))
            }.reduceOrNull { a, b -> CoreBinaryExpr(BinOp.BoolAnd, a, b, SemaType.Bool, pattern.span) }
                ?: CoreBoolLit(true, SemaType.Bool, pattern.span)
        }

        is Pattern.Struct -> {
            val decl = structDeclOf(pattern.name)
            pattern.fields.map { (fname, sub) ->
                val fty = decl?.fields?.firstOrNull { it.name == fname }?.sema ?: SemaType.I32
                val read = CoreFieldExpr(value, fname, fty, pattern.span)
                subPatternCond(sub, read)
            }.reduceOrNull { a, b -> CoreBinaryExpr(BinOp.BoolAnd, a, b, SemaType.Bool, pattern.span) }
                ?: CoreBoolLit(true, SemaType.Bool, pattern.span)
        }

        is Pattern.Wildcard -> CoreBoolLit(true, SemaType.Bool, pattern.span)
        is Pattern.Int -> CoreBinaryExpr(
            BinOp.Eq, value, CoreIntLit(pattern.value, null, value.type, pattern.span), SemaType.Bool, pattern.span,
        )
        is Pattern.Bool -> if (value.type == SemaType.Tribool) {
            CoreBinaryExpr(
                BinOp.Eq, value, CoreTriboolLit(Tribool.fromBool(pattern.value), SemaType.Tribool, pattern.span),
                SemaType.Bool, pattern.span,
            )
        } else {
            CoreBinaryExpr(
                BinOp.Eq, value, CoreBoolLit(pattern.value, SemaType.Bool, pattern.span), SemaType.Bool, pattern.span,
            )
        }

        is Pattern.TriboolLit -> CoreBinaryExpr(
            BinOp.Eq, value, CoreTriboolLit(pattern.value, SemaType.Tribool, pattern.span), SemaType.Bool, pattern.span,
        )

        is Pattern.Char -> CoreBinaryExpr(
            BinOp.Eq, value, intLit(pattern.value.toLong(), pattern.span), SemaType.Bool, pattern.span,
        )

        is Pattern.Range -> rangeCond(value, pattern.lo, pattern.hi, pattern.span)

        is Pattern.Or -> pattern.alternatives.map { subPatternCond(it, value) }
            .reduce { a, b -> CoreBinaryExpr(BinOp.BoolOr, a, b, SemaType.Bool, pattern.span) }

        is Pattern.Name -> CoreBoolLit(true, SemaType.Bool, pattern.span)
        is Pattern.Invalid, is Pattern.Result -> error("CoreToLow: 该子模式形态应已在 Check 拒绝")
    }

    /** struct 字段子模式绑定:名字绑到字段读;嵌套 struct 递归。 */
    private fun subPatternBindings(pattern: Pattern, value: CoreExpr, structName: String): List<CoreStmt> {
        val out = mutableListOf<CoreStmt>()
        if (pattern is Pattern.Tuple) {
            val elems = (value.type as? SemaType.Struct)?.name?.let { Tuples.elements(it) } ?: emptyList()
            pattern.elements.forEachIndexed { i, sub ->
                val read = CoreFieldExpr(value, "v${i + 1}", elems.getOrElse(i) { SemaType.Error }, sub.span)
                when (sub) {
                    is Pattern.Name -> if (variantTags[sub.name] == null && sub.inner == null) {
                        out += CoreBindStmt(BindKind.Val, sub.name, read, sub.span, owned = isRefType(elems.getOrNull(i)))
                    }

                    is Pattern.Wildcard -> Unit
                    is Pattern.Tuple -> out += subPatternBindings(sub, read, structName)
                    else -> Unit
                }
            }
        }
        if (pattern is Pattern.Struct) {
            val decl = structDeclOf(structName) ?: return out
            for ((fname, sub) in pattern.fields) {
                val fty = decl.fields.firstOrNull { it.name == fname }?.sema ?: continue
                val fieldRead = CoreFieldExpr(value, fname, fty, pattern.span)
                when (sub) {
                    is Pattern.Name -> if (variantTags[sub.name] == null && sub.inner == null) {
                        out += CoreBindStmt(BindKind.Val, sub.name, fieldRead, sub.span, owned = isRefType(fty))
                    }

                    is Pattern.Struct -> out += subPatternBindings(sub, fieldRead, fty.let {
                        (it as? SemaType.Struct)?.name ?: structName
                    })

                    else -> Unit
                }
            }
        }
        return out
    }

    /** 发散臂:臂值类型 never(fail 出口)或 VoidNever(臂尾跳转 return/leave)。 */
    private fun isDivergingArm(armExpr: CoreExpr): Boolean =
        armExpr.type == SemaType.Never || armExpr.type is SemaType.VoidNever

    /**
     * 链闭合(控制流落不到 match 之后):取 Check 的穷尽性判定——末臂无守卫,且到此已
     * 覆盖 scrutinee 的全部可能性(模式不可驳,或按静态可能性集合判定已覆盖)。判定只有
     * Check 一处(它看得到值的来源),这里不重复推导;Check.matchAlwaysExits 用同一结论。
     */
    private fun closesChain(expr: CoreMatchExpr): Boolean = expr.exhaustive

    /**
     * 守卫臂"尾部双份"里嵌在臂内的那一份:结构拷贝 + lambda 帧重编号。同一个
     * lambda 帧在树里出现两次是验证器违规(core-unique-lambda-frame);拷贝里的
     * leave 目标随映射改指——先登记自身 lambda 帧,再下降其体(Monomorphize
     * 实例化同款)。函数帧(return/fail 的目标)原样保留。boundsProven 是 var
     * 标记、不在构造器,显式搬运。
     */
    private inner class FreshCopy : CoreRewrite(program) {
        private val lambdaFrames = HashMap<Int, Int>()

        private fun lambdaFrame(old: Int): Int = lambdaFrames.getOrPut(old) { nextFrameId++ }

        fun branches(list: List<CoreBranch>): List<CoreBranch> = list.map { b ->
            val (condPre, cond) = rewriteExpr(b.cond)
            CoreBranch(wrapPre(condPre, cond), rewriteBlock(b.block), b.span)
        }

        override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
            is CoreLambdaExpr -> {
                val frameId = lambdaFrame(expr.frameId)
                val body = rewriteBlock(expr.body)
                val (tailPre, tail) = expr.tailExpr?.let(::rewriteExpr) ?: (emptyList<CoreStmt>() to null)
                val fullBody = if (tailPre.isEmpty()) body else CoreBlock(body.stmts + tailPre, body.span)
                emptyList<CoreStmt>() to expr.copy(
                    body = fullBody,
                    tailExpr = tail,
                    frameId = frameId,
                )
            }
            is CoreIndexExpr -> {
                val (pre, lowered) = super.rewriteExpr(expr)
                val copy = lowered as CoreIndexExpr
                copy.boundsProven = expr.boundsProven
                pre to copy
            }
            else -> super.rewriteExpr(expr)
        }

        override fun rewriteStmt(stmt: CoreStmt): List<CoreStmt> = super.rewriteStmt(stmt).map { s ->
            // 只改指拷贝内部的 lambda 帧(本拷贝登记过的);指向拷贝之外 lambda 的
            // 跨层 leave 目标保持原帧。
            val target = (s as? CoreExitStmt)?.target as? CoreFrame.Lambda
            val mapped = target?.let { lambdaFrames[it.frameId] }
            if (target != null && mapped != null) s.copy(target = CoreFrame.Lambda(mapped)) else s
        }
    }

    /** 拷贝专用的新帧号:函数帧与 lambda 帧共用编号空间,从所有现有帧之后取号。 */
    private var nextFrameId: Int = firstAvailableFrameId()

    private fun firstAvailableFrameId(): Int {
        var max = -1
        for (fn in program.functions) max = maxOf(max, fn.frameId)
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) max = maxOf(max, expr.frameId)
                super.walkExpr(expr)
            }
        }.also { walker -> program.functions.forEach { walker.walkBlock(it.body) } }
        return max + 1
    }

    /**
     * 臂链下降:守卫臂的失败路径把余下臂折入本臂块内续试(嵌套展开)。
     * 守卫先绑定到临时名(条件位原子),且在模式绑定之后求值(可用模式变量)。
     */
    private fun buildArmBranches(
        arms: List<CoreMatchArm>,
        from: Int,
        tagName: String?,
        scrutName: String,
        scrutType: SemaType,
        resultName: String?,
        resultType: SemaType,
        span: Span,
        closes: Boolean,
    ): List<CoreBranch> {
        val out = mutableListOf<CoreBranch>()
        val scrutRef = name(scrutName, scrutType, BindKind.Val)
        var i = from
        while (i < arms.size) {
            val arm = arms[i]
            // 链闭合时末臂条件恒真:Check 的出口覆盖按同一判据认定"控制流落
            // 不到 match 之后",下降据此让落空边成为常量假边——全臂发散的
            // match 之后是静态死路(CoreToLow 的可达性对常量条件只走必然
            // 一侧,据此补 unreachable)。
            val cond = if (closes && i == arms.size - 1 && arm.guard == null) {
                CoreBoolLit(true, SemaType.Bool, arm.span)
            } else {
                patternCond(arm.pattern, tagName, scrutRef)
            }
            val bindings = patternBindings(arm.pattern, scrutName, scrutType)
            val (armPre, armExpr) = rewriteExpr(arm.result)
            // 发散臂(类型 never/VoidNever:fail 出口、臂尾跳转——出口语句已
            // 终结,结果槽不写)与无结果槽同路。
            val tail = if (resultName == null || isDivergingArm(armExpr)) {
                listOf(CoreExprStmt(armExpr, arm.span))
            } else {
                listOf(CoreAssignStmt(nameLValue(resultName, resultType, arm.span), armExpr, arm.span))
            }
            val guard = arm.guard
            if (guard == null) {
                out += CoreBranch(cond, CoreBlock(arm.span) {
                    addAll(bindings)
                    addAll(armPre)
                    addAll(tail)
                }, arm.span)
                i++
            } else {
                // 守卫臂:模式未中(外层链续试)与守卫失败(块内续试)两条路径
                // 都要余下臂——尾部双份。连续守卫指数膨胀,现实 1-3 个可接受。
                val gName = freshName("__match_g")
                val (gPre, gExpr) = rewriteExpr(guard)
                val rest = buildArmBranches(arms, i + 1, tagName, scrutName, scrutType, resultName, resultType, span, closes)
                // 嵌在臂内的那一份是结构拷贝(lambda 帧重编号)——同一个 lambda 节点
                // 在树里出现两次,其帧 id 即重复(core-unique-lambda-frame 违规)。
                val inner = CoreMultiBranch(
                    listOf(CoreBranch(name(gName, SemaType.Bool, BindKind.Val), CoreBlock(arm.span) {
                        addAll(armPre)
                        addAll(tail)
                    }, arm.span)) + FreshCopy().branches(rest),
                    null, arm.span,
                )
                out += CoreBranch(cond, CoreBlock(arm.span) {
                    addAll(bindings)
                    addAll(gPre)
                    add(CoreBindStmt(BindKind.Val, gName, gExpr, arm.span))
                    add(inner)
                }, arm.span)
                out += rest
                return out
            }
        }
        return out
    }

    private fun lowerMatch(expr: CoreMatchExpr): Pair<List<CoreStmt>, CoreExpr> {
        val span = expr.span
        val scrutType = expr.scrutinee.type
        val (scrutPre, scrutExpr) = rewriteExpr(expr.scrutinee)
        val scrutName = freshName("__match_s")
        val bindScrut = CoreBindStmt(BindKind.Val, scrutName, scrutExpr, span)
        // 任意宽度的整数（SemaType.Bits）直接与 scrutRef 比较，不再构造 i32 的 CoreTagExpr。
        val needsTag = scrutType !is SemaType.Bits && expr.arms.any { patternUsesTag(it.pattern) }
        val tagName = if (needsTag) freshName("__match_tag") else null
        val bindTag = tagName?.let { tag ->
            CoreBindStmt(
                BindKind.Val, tag,
                CoreTagExpr(name(scrutName, scrutType, BindKind.Val), SemaType.I32, span),
                span,
            )
        }

        val resultName: String?
        val resultType = expr.type
        val prefix = mutableListOf<CoreStmt>()
        if (resultType != SemaType.Unit) {
            val name = freshName("__match_r")
            prefix += CoreBindStmt(BindKind.Var, name, CoreZeroExpr(resultType, span), span)
            resultName = name
        } else {
            resultName = null
        }

        val branches = buildArmBranches(expr.arms, 0, tagName, scrutName, scrutType, resultName, resultType, span, closesChain(expr))
        val multi = CoreMultiBranch(branches, null, span)
        val scope = CoreScopeStmt(CoreBlock(listOfNotNull(bindScrut, bindTag, multi), span), span)

        return if (resultName == null) {
            scrutPre + scope to CoreZeroExpr(SemaType.Unit, span)
        } else {
            scrutPre + prefix + scope to name(resultName, resultType)
        }
    }

    override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
        is CoreMatchExpr -> lowerMatch(expr)
        else -> super.rewriteExpr(expr)
    }
}
