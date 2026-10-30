package lang.core

import lang.ast.*
import lang.diag.Span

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
class LowerMatch(private val program: CoreProgram) {
    private var counter = 0

    private val variantTags: Map<String, Int> =
        program.decls.filterIsInstance<EnumDecl>()
            .flatMap { it.variants.mapIndexed { index, variant -> variant.name to index } }
            .toMap()

    fun lower(): CoreProgram = program.copy(
        functions = program.functions.map { funDecl ->
            funDecl.copy(body = lowerBlock(funDecl.body))
        },
    )

    private fun freshName(prefix: String): String = prefix + "\$" + counter++

    private fun name(
        name: String,
        type: SemaType,
        kind: BindKind = BindKind.Var,
        span: Span = Span.none
    ): CoreNameExpr =
        CoreNameExpr(name, LocalSymbol(name, type, kind), type, move = false, span = span)

    private fun nameLValue(name: String, type: SemaType, span: Span): CoreNameLValue =
        CoreNameLValue(name, LocalSymbol(name, type, BindKind.Var), span)

    private fun intLit(value: Long, span: Span): CoreIntLit =
        CoreIntLit(value, "i32", SemaType.I32, span)

    private fun tagEq(tagName: String, tag: Long, span: Span): CoreBinaryExpr =
        CoreBinaryExpr(BinOp.Eq, name(tagName, SemaType.I32), intLit(tag, span), SemaType.Bool, span)

    private fun lowerBlock(block: CoreBlock): CoreBlock =
        CoreBlock(block.stmts.flatMap(::lowerStmt), block.span)

    private fun lowerStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreBindStmt -> {
            val (pre, value) = lowerExpr(stmt.value)
            pre + stmt.copy(value = value)
        }

        is CoreAssignStmt -> {
            val (targetPre, target) = lowerLValue(stmt.target)
            val (valuePre, value) = lowerExpr(stmt.value)
            targetPre + valuePre + stmt.copy(target = target, value = value)
        }

        is CoreExprStmt -> {
            val (pre, expr) = lowerExpr(stmt.expr)
            pre + stmt.copy(expr = expr)
        }

        is CoreIfStmt -> {
            val (pre, cond) = lowerExpr(stmt.cond)
            pre + stmt.copy(
                cond = cond,
                thenBlock = lowerBlock(stmt.thenBlock),
                elseBlock = stmt.elseBlock?.let(::lowerBlock)
            )
        }

        is CoreWhileStmt -> {
            val (pre, cond) = lowerExpr(stmt.cond)
            val condExpr = if (pre.isEmpty()) {
                cond
            } else {
                CoreBlockExpr(CoreBlock(pre + CoreExprStmt(cond, cond.span), cond.span), cond.type, cond.span)
            }
            listOf(stmt.copy(cond = condExpr, body = lowerBlock(stmt.body)))
        }

        is CoreForStmt -> error("LowerMatch: for 应已由 LowerFor 下降")

        is CoreReturnStmt -> {
            val (pre, value) = stmt.value?.let(::lowerExpr) ?: (emptyList<CoreStmt>() to null)
            pre + stmt.copy(value = value)
        }

        is CoreLeaveStmt -> {
            val (pre, value) = stmt.value?.let(::lowerExpr) ?: (emptyList<CoreStmt>() to null)
            pre + stmt.copy(value = value)
        }

        is CoreBreakStmt -> listOf(stmt)
        is CoreScopeStmt -> listOf(stmt.copy(block = lowerBlock(stmt.block)))
        is CoreMultiBranch -> listOf(
            stmt.copy(
                branches = stmt.branches.map { branch ->
                    val (pre, cond) = lowerExpr(branch.cond)
                    val condExpr = if (pre.isEmpty()) {
                        cond
                    } else {
                        CoreBlockExpr(CoreBlock(pre + CoreExprStmt(cond, cond.span), cond.span), cond.type, cond.span)
                    }
                    branch.copy(cond = condExpr, block = lowerBlock(branch.block))
                },
                elseBlock = stmt.elseBlock?.let(::lowerBlock),
            ),
        )
    }

    private fun lowerLValue(lvalue: CoreLValue): Pair<List<CoreStmt>, CoreLValue> = when (lvalue) {
        is CoreNameLValue -> emptyList<CoreStmt>() to lvalue
        is CoreFieldLValue -> {
            val (pre, receiver) = lowerLValue(lvalue.receiver)
            pre to CoreFieldLValue(receiver, lvalue.field, lvalue.span)
        }

        is CoreIndexLValue -> {
            val (receiverPre, receiver) = lowerLValue(lvalue.receiver)
            val (indexPre, index) = lowerExpr(lvalue.index)
            receiverPre + indexPre to CoreIndexLValue(receiver, index, lvalue.span)
        }

        is CoreDerefLValue -> {
            val (pre, expr) = lowerExpr(lvalue.expr)
            pre to CoreDerefLValue(expr, lvalue.span)
        }
    }

    private fun patternUsesTag(pattern: Pattern): Boolean = when (pattern) {
        is WildcardPattern -> false
        is IntPattern, is ResultPattern -> true
        is NamePattern -> variantTags[pattern.name] != null
    }

    private fun patternCond(pattern: Pattern, tagName: String?): CoreExpr = when (pattern) {
        is WildcardPattern -> CoreBoolLit(true, SemaType.Bool, pattern.span)
        is IntPattern -> tagEq(tagName!!, pattern.value, pattern.span)
        is ResultPattern -> tagEq(tagName!!, if (pattern.variant == "ok") 1 else 0, pattern.span)
        is NamePattern -> {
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
            is ResultPattern -> {
                val inner = pattern.inner as? NamePattern
                if (inner != null) {
                    val or = scrutType as SemaType.Or
                    val payloadType = if (pattern.variant == "ok") or.ok else or.err
                    out += CoreBindStmt(
                        BindKind.Val,
                        inner.name,
                        null,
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

            is NamePattern -> {
                val tag = variantTags[pattern.name]
                val inner = pattern.inner as? NamePattern
                if (tag != null && inner != null) {
                    out += CoreBindStmt(
                        BindKind.Val,
                        inner.name,
                        null,
                        CorePayloadExpr(name(scrutName, scrutType, BindKind.Val), null, SemaType.I32, pattern.span),
                        pattern.span,
                        owned = false,
                    )
                } else if (tag == null && pattern.inner == null) {
                    out += CoreBindStmt(
                        BindKind.Val,
                        pattern.name,
                        null,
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
        val (scrutPre, scrutExpr) = lowerExpr(expr.scrutinee)
        val scrutName = freshName("__match_s")
        val bindScrut = CoreBindStmt(BindKind.Val, scrutName, null, scrutExpr, span)
        val needsTag = expr.arms.any { patternUsesTag(it.pattern) }
        val tagName = if (needsTag) freshName("__match_tag") else null
        val bindTag = tagName?.let { tag ->
            CoreBindStmt(
                BindKind.Val,
                tag,
                null,
                CoreTagExpr(name(scrutName, scrutType, BindKind.Val), SemaType.I32, span),
                span,
            )
        }

        val resultName: String?
        val resultType = expr.type
        val prefix = mutableListOf<CoreStmt>()
        if (resultType != SemaType.Unit) {
            val name = freshName("__match_r")
            prefix += CoreBindStmt(BindKind.Var, name, null, CoreZeroExpr(resultType, span), span)
            resultName = name
        } else {
            resultName = null
        }

        val branches = expr.arms.map { arm ->
            val cond = patternCond(arm.pattern, tagName)
            val bindings = patternBindings(arm.pattern, scrutName, scrutType)
            val (armPre, armExpr) = lowerExpr(arm.result)
            val tail = if (resultName == null) {
                listOf(CoreExprStmt(armExpr, arm.span))
            } else {
                listOf(CoreAssignStmt(nameLValue(resultName, resultType, arm.span), armExpr, arm.span))
            }
            CoreBranch(cond, CoreBlock(bindings + armPre + tail, arm.span), arm.span)
        }
        val multi = CoreMultiBranch(branches, null, span)
        val scope = CoreScopeStmt(CoreBlock(listOfNotNull(bindScrut, bindTag, multi), span), span)

        return if (resultName == null) {
            scrutPre + scope to CoreZeroExpr(SemaType.Unit, span)
        } else {
            scrutPre + prefix + scope to name(resultName, resultType)
        }
    }

    private fun lowerExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
        is CoreMatchExpr -> lowerMatch(expr)

        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit,
        is CoreZeroExpr, is CoreNameExpr -> emptyList<CoreStmt>() to expr

        is CoreLambdaExpr -> {
            val body = lowerBlock(expr.body)
            val (tailPre, tail) = expr.tailExpr?.let(::lowerExpr) ?: (emptyList<CoreStmt>() to null)
            val fullBody = if (tailPre.isEmpty()) body else CoreBlock(body.stmts + tailPre, body.span)
            emptyList<CoreStmt>() to expr.copy(body = fullBody, tailExpr = tail)
        }

        is CoreTagExpr -> {
            val (pre, value) = lowerExpr(expr.value)
            pre to expr.copy(value = value)
        }

        is CorePayloadExpr -> {
            val (pre, value) = lowerExpr(expr.value)
            pre to expr.copy(value = value)
        }

        is CoreUnaryMinus -> {
            val (pre, inner) = lowerExpr(expr.inner)
            pre to expr.copy(inner = inner)
        }

        is CoreCastExpr -> {
            val (pre, inner) = lowerExpr(expr.inner)
            pre to expr.copy(inner = inner)
        }

        is CoreBinaryExpr -> {
            val (leftPre, left) = lowerExpr(expr.left)
            val (rightPre, right) = lowerExpr(expr.right)
            val rightExpr = if (rightPre.isEmpty()) {
                right
            } else {
                CoreBlockExpr(CoreBlock(rightPre + CoreExprStmt(right, right.span), right.span), right.type, right.span)
            }
            leftPre to expr.copy(left = left, right = rightExpr)
        }

        is CoreFieldExpr -> {
            val (pre, receiver) = lowerExpr(expr.receiver)
            pre to expr.copy(receiver = receiver)
        }

        is CoreIndexExpr -> {
            val (receiverPre, receiver) = lowerExpr(expr.receiver)
            val (indexPre, index) = lowerExpr(expr.index)
            receiverPre + indexPre to expr.copy(receiver = receiver, index = index)
        }

        is CoreCallExpr -> {
            val pre = mutableListOf<CoreStmt>()
            val callee = when (val c = expr.callee) {
                is CoreFieldExpr -> {
                    val (p, receiver) = lowerExpr(c.receiver)
                    pre += p
                    c.copy(receiver = receiver)
                }

                else -> {
                    val (p, atom) = lowerExpr(c)
                    pre += p
                    atom
                }
            }
            val args = expr.args.map { arg ->
                val (p, atom) = lowerExpr(arg)
                pre += p
                atom
            }
            pre to expr.copy(callee = callee, args = args)
        }

        is CoreNewExpr -> {
            val pre = mutableListOf<CoreStmt>()
            val fields = expr.fields.map { (n, v) ->
                val (p, atom) = lowerExpr(v)
                pre += p
                n to atom
            }
            pre to expr.copy(fields = fields)
        }

        is CoreResultExpr -> {
            val pre = mutableListOf<CoreStmt>()
            val args = expr.args.map { arg ->
                val (p, atom) = lowerExpr(arg)
                pre += p
                atom
            }
            pre to expr.copy(args = args)
        }

        is CoreIfExpr -> error("LowerMatch: CoreIfExpr 应已由 LowerIf 下降")

        is CoreCatchExpr -> {
            val (leftPre, left) = lowerExpr(expr.left)
            val (rightPre, right) = lowerExpr(expr.right)
            val rightExpr = if (rightPre.isEmpty()) {
                right
            } else {
                CoreBlockExpr(CoreBlock(rightPre + CoreExprStmt(right, right.span), right.span), right.type, right.span)
            }
            leftPre to expr.copy(left = left, right = rightExpr)
        }

        is CoreBlockExpr -> emptyList<CoreStmt>() to expr.copy(block = lowerBlock(expr.block))
        is CoreFailExpr -> {
            val value = expr.value
            if (value == null) {
                emptyList<CoreStmt>() to expr
            } else {
                val (pre, atom) = lowerExpr(value)
                pre to expr.copy(value = atom)
            }
        }
    }
}
