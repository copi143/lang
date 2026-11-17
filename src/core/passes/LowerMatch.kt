package lumos.core.passes

import lumos.ast.*
import lumos.ast.core.*
import lumos.shared.diag.Span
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

    private fun tagEq(tagName: String, tag: BigInteger, span: Span): CoreBinaryExpr =
        CoreBinaryExpr(BinOp.Eq, name(tagName, SemaType.I32), intLit(tag, span), SemaType.Bool, span)

    private fun patternUsesTag(pattern: Pattern): Boolean = when (pattern) {
        is Pattern.Invalid -> error("CoreToLow: 不合法的模式字面量应已在 Check 拒绝")
        is Pattern.Wildcard -> false
        is Pattern.Int, is Pattern.Result, is Pattern.Bool, is Pattern.Char, is Pattern.Range -> true
        is Pattern.Or -> pattern.alternatives.any(::patternUsesTag)
        is Pattern.Name -> variantTags[pattern.name] != null
    }

    private fun patternCond(pattern: Pattern, tagName: String?): CoreExpr = when (pattern) {
        is Pattern.Invalid -> error("CoreToLow: 不合法的模式字面量应已在 Check 拒绝")
        is Pattern.Wildcard -> CoreBoolLit(true, SemaType.Bool, pattern.span)
        is Pattern.Int -> tagEq(tagName!!, pattern.value, pattern.span)  // BigInteger 重载
        // bool/char 的 tag 由 lowerTag 统一为 i32 视图(bool 加宽 0/1,char 即码点)。
        is Pattern.Bool -> tagEq(tagName!!, if (pattern.value) 1 else 0, pattern.span)
        is Pattern.Char -> tagEq(tagName!!, pattern.value.toLong(), pattern.span)
        is Pattern.Range -> {
            // 上界开区间,与 for 的 start..end 一致:lo <= x && x < hi。
            val s = name(tagName!!, SemaType.I32)
            val ge = CoreBinaryExpr(BinOp.Ge, s, intLit(pattern.lo, pattern.span), SemaType.Bool, pattern.span)
            val lt = CoreBinaryExpr(BinOp.Lt, s, intLit(pattern.hi, pattern.span), SemaType.Bool, pattern.span)
            CoreBinaryExpr(BinOp.And, ge, lt, SemaType.Bool, pattern.span)
        }

        is Pattern.Or -> pattern.alternatives.map { patternCond(it, tagName) }
            .reduce { a, b -> CoreBinaryExpr(BinOp.Or, a, b, SemaType.Bool, pattern.span) }

        is Pattern.Result -> tagEq(tagName!!, if (pattern.variant == "ok") 1 else 0, pattern.span)
        is Pattern.Name -> {
            val tag = variantTags[pattern.name]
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
            is Pattern.Result -> {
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
                val tag = variantTags[pattern.name]
                val inner = pattern.inner as? Pattern.Name
                if (tag != null && inner != null) {
                    val payloadTy = variantPayloads[pattern.name] ?: SemaType.I32
                    // 对象载荷:读取 retain 了一份,绑定接管(出域释放),借用会在
                    // 臂值逃逸时悬垂;标量载荷是拷贝,维持借用。
                    val payloadOwned = payloadTy.isObjType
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

            else -> Unit
        }
        return out
    }

    private fun lowerMatch(expr: CoreMatchExpr): Pair<List<CoreStmt>, CoreExpr> {
        val span = expr.span
        val scrutType = expr.scrutinee.type
        val (scrutPre, scrutExpr) = rewriteExpr(expr.scrutinee)
        val scrutName = freshName("__match_s")
        val bindScrut = CoreBindStmt(BindKind.Val, scrutName, scrutExpr, span)
        val needsTag = expr.arms.any { patternUsesTag(it.pattern) }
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

        val branches = expr.arms.map { arm ->
            val cond = patternCond(arm.pattern, tagName)
            val bindings = patternBindings(arm.pattern, scrutName, scrutType)
            val (armPre, armExpr) = rewriteExpr(arm.result)
            val tail = if (resultName == null) {
                listOf(CoreExprStmt(armExpr, arm.span))
            } else {
                listOf(CoreAssignStmt(nameLValue(resultName, resultType, arm.span), armExpr, arm.span))
            }
            CoreBranch(cond, CoreBlock(arm.span) {
                addAll(bindings)
                addAll(armPre)
                addAll(tail)
            }, arm.span)
        }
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
