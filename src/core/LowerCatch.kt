package lang.core

import lang.ast.*
import lang.ast.core.*
import lang.diag.Span

/**
 * 把 `or` / `fail` 下降成显式 Result 检查和失败出口：
 *
 *   var result = zero
 *   {
 *     val scrut = left
 *     CoreMultiBranch(
 *       Branch(tag(scrut) == err, { bind errPayload; right / CoreExitStmt(Fail) }),
 *       elseBlock = { bind okPayload; result = okPayload }
 *     )
 *   }
 *   result
 *
 * return / leave / fail 已经由 Desugar 统一成带目标帧的 CoreExitStmt；
 * LowerCatch 只负责把表达式形式的 fail 转成语句级 CoreExitStmt(Fail)。
 */
class LowerCatch(private val program: CoreProgram) {
    private var counter = 0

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
        span: Span = Span.none,
    ): CoreNameExpr =
        CoreNameExpr(name, LocalSymbol(name, type, kind), type, move = false, span = span)

    private fun nameLValue(name: String, type: SemaType, span: Span): CoreNameLValue =
        CoreNameLValue(name, LocalSymbol(name, type, BindKind.Var), span)

    private fun intLit(value: Long, span: Span): CoreIntLit =
        CoreIntLit(value, "i32", SemaType.I32, span)

    private fun errCond(scrutName: String, orTy: SemaType.Or, span: Span): CoreBinaryExpr =
        CoreBinaryExpr(
            BinOp.Eq,
            CoreTagExpr(name(scrutName, orTy, BindKind.Val, span), SemaType.I32, span),
            intLit(0, span),
            SemaType.Bool,
            span,
        )

    private fun lowerBlock(block: CoreBlock): CoreBlock =
        CoreBlock(block.stmts.flatMap(::lowerStmt), block.span)

    private fun lowerExit(stmt: CoreExitStmt): List<CoreStmt> {
        val fail = stmt.value as? CoreFailExpr
        if (fail != null) {
            val value = requireNotNull(fail.value) { "LowerCatch: 裸 fail 只能出现在 or 后面" }
            val (pre, lowered) = lowerExpr(value)
            return pre + CoreExitStmt(fail.target, ExitEffect.Fail, lowered, stmt.span)
        }
        val (pre, value) = stmt.value?.let(::lowerExpr) ?: (emptyList<CoreStmt>() to null)
        return pre + stmt.copy(value = value)
    }

    private fun lowerFailValue(fail: CoreFailExpr, span: Span): List<CoreStmt> {
        val value = requireNotNull(fail.value) { "LowerCatch: 裸 fail 只能由 or 下降处理" }
        val (pre, lowered) = lowerExpr(value)
        return pre + CoreExitStmt(fail.target, ExitEffect.Fail, lowered, span)
    }

    private fun lowerStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreBindStmt -> {
            val value = stmt.value
            if (value is CoreFailExpr) {
                lowerFailValue(value, stmt.span)
            } else {
                val (pre, lowered) = lowerExpr(value)
                pre + stmt.copy(value = lowered)
            }
        }

        is CoreAssignStmt -> {
            val (targetPre, target) = lowerLValue(stmt.target)
            val (valuePre, value) = lowerExpr(stmt.value)
            targetPre + valuePre + stmt.copy(target = target, value = value)
        }

        is CoreExprStmt -> {
            val expr = stmt.expr
            if (expr is CoreFailExpr) {
                lowerFailValue(expr, stmt.span)
            } else {
                val (pre, lowered) = lowerExpr(expr)
                pre + stmt.copy(expr = lowered)
            }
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

        is CoreForStmt -> error("LowerCatch: for 应已由 LowerFor 下降")

        is CoreExitStmt -> lowerExit(stmt)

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

    private fun isBareFail(expr: CoreExpr): Boolean =
        expr is CoreFailExpr && expr.value == null

    private fun lowerCatch(expr: CoreCatchExpr): Pair<List<CoreStmt>, CoreExpr> {
        val span = expr.span
        val orTy = expr.left.type as? SemaType.Or
            ?: error("LowerCatch: or 左侧不是 Result")
        val (leftPre, left) = lowerExpr(expr.left)
        val scrutName = freshName("__catch_s")
        val bindScrut = CoreBindStmt(BindKind.Val, scrutName, null, left, span)

        val resultType = expr.type
        val resultName: String?
        val prefix = leftPre.toMutableList()
        if (resultType != SemaType.Unit) {
            val name = freshName("__catch_r")
            prefix += CoreBindStmt(BindKind.Var, name, null, CoreZeroExpr(resultType, span), span)
            resultName = name
        } else {
            resultName = null
        }

        val errBlock = mutableListOf<CoreStmt>()
        val bareFail = expr.errBind == null && isBareFail(expr.right)
        val errName = expr.errBind ?: if (bareFail) freshName("__catch_e") else null
        if (errName != null) {
            errBlock += CoreBindStmt(
                BindKind.Val,
                errName,
                null,
                CorePayloadExpr(
                    name(scrutName, orTy, BindKind.Val, span),
                    ok = false,
                    type = orTy.err,
                    span = span,
                ),
                span,
                owned = false,
            )
        }

        if (bareFail) {
            // 裸 fail：直接重抛左侧的 err 载荷。借用的 errName 在 emitter 中会保留一份
            // 所有权，随后 CoreScopeStmt 退出时释放左侧 Result。
            val fail = expr.right as CoreFailExpr
            val reused = requireNotNull(errName) { "LowerCatch: 裸 fail 缺少错误载荷绑定" }
            errBlock += CoreExitStmt(
                target = fail.target,
                effect = ExitEffect.Fail,
                value = name(reused, orTy.err, BindKind.Val, span),
                span = span,
            )
        } else {
            val (rightPre, right) = lowerExpr(expr.right)
            errBlock += rightPre
            if (resultName != null) {
                errBlock += CoreAssignStmt(
                    nameLValue(resultName, resultType, span),
                    right,
                    span,
                )
            } else {
                errBlock += CoreExprStmt(right, span)
            }
        }

        val okBlock = mutableListOf<CoreStmt>()
        if (resultName != null) {
            val okValue = if (resultType == orTy) {
                // `f() or g()` 的结果类型仍是 Result：ok 时原样保留左侧 Result。
                name(scrutName, orTy, BindKind.Val, span)
            } else {
                val okName = freshName("__catch_ok")
                okBlock += CoreBindStmt(
                    BindKind.Val,
                    okName,
                    null,
                    CorePayloadExpr(
                        name(scrutName, orTy, BindKind.Val, span),
                        ok = true,
                        type = orTy.ok,
                        span = span,
                    ),
                    span,
                    owned = false,
                )
                name(okName, orTy.ok, BindKind.Val, span)
            }
            okBlock += CoreAssignStmt(
                nameLValue(resultName, resultType, span),
                okValue,
                span,
            )
        }

        val multi = CoreMultiBranch(
            branches = listOf(
                CoreBranch(
                    errCond(scrutName, orTy, span),
                    CoreBlock(errBlock, span),
                    span,
                ),
            ),
            elseBlock = CoreBlock(okBlock, span),
            span = span,
        )
        val scope = CoreScopeStmt(
            CoreBlock(listOf(bindScrut, multi), span),
            span,
        )

        return if (resultName == null) {
            prefix + scope to CoreZeroExpr(SemaType.Unit, span)
        } else {
            prefix + scope to name(resultName, resultType, BindKind.Var, span)
        }
    }

    private fun lowerExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
        is CoreCatchExpr -> lowerCatch(expr)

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

        is CoreIfExpr -> error("LowerCatch: CoreIfExpr 应已由 LowerIf 下降")
        is CoreMatchExpr -> error("LowerCatch: CoreMatchExpr 应已由 LowerMatch 下降")

        is CoreBlockExpr -> emptyList<CoreStmt>() to expr.copy(block = lowerBlock(expr.block))

        is CoreFailExpr -> {
            val target = expr.target
            val value = requireNotNull(expr.value) { "LowerCatch: 裸 fail 只能由 or 下降处理" }
            val (pre, lowered) = lowerExpr(value)
            (pre + CoreExitStmt(target, ExitEffect.Fail, lowered, expr.span)) to
                    CoreZeroExpr(expr.type, expr.span)
        }
    }
}
