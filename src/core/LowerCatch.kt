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
class LowerCatch(program: CoreProgram) : CoreRewrite(program) {
    override fun rewriteStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreBindStmt ->
            (stmt.value as? CoreFailExpr)?.let { lowerFailValue(it, stmt.span) }
                ?: super.rewriteStmt(stmt)

        is CoreExprStmt ->
            (stmt.expr as? CoreFailExpr)?.let { lowerFailValue(it, stmt.span) }
                ?: super.rewriteStmt(stmt)

        else -> super.rewriteStmt(stmt)
    }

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

    private fun lowerExit(stmt: CoreExitStmt): List<CoreStmt> {
        val fail = stmt.value as? CoreFailExpr
        if (fail != null) {
            val value = requireNotNull(fail.value) { "LowerCatch: 裸 fail 只能出现在 or 后面" }
            val (pre, lowered) = rewriteExpr(value)
            return pre + CoreExitStmt(fail.target, ExitEffect.Fail, lowered, stmt.span)
        }
        val (pre, value) = stmt.value?.let(::rewriteExpr) ?: (emptyList<CoreStmt>() to null)
        return pre + stmt.copy(value = value)
    }

    private fun lowerFailValue(fail: CoreFailExpr, span: Span): List<CoreStmt> {
        val value = requireNotNull(fail.value) { "LowerCatch: 裸 fail 只能由 or 下降处理" }
        val (pre, lowered) = rewriteExpr(value)
        return pre + CoreExitStmt(fail.target, ExitEffect.Fail, lowered, span)
    }

    private fun isBareFail(expr: CoreExpr): Boolean =
        expr is CoreFailExpr && expr.value == null

    private fun lowerCatch(expr: CoreCatchExpr): Pair<List<CoreStmt>, CoreExpr> {
        val span = expr.span
        val orTy = expr.left.type as? SemaType.Or
            ?: error("LowerCatch: or 左侧不是 Result")
        val (leftPre, left) = rewriteExpr(expr.left)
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
            val (rightPre, right) = rewriteExpr(expr.right)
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

    override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
        is CoreCatchExpr -> lowerCatch(expr)
        is CoreFailExpr -> {
            val target = expr.target
            val value = requireNotNull(expr.value) { "LowerCatch: 裸 fail 只能由 or 下降处理" }
            val (pre, lowered) = rewriteExpr(value)
            (pre + CoreExitStmt(target, ExitEffect.Fail, lowered, expr.span)) to
                CoreZeroExpr(expr.type, expr.span)
        }

        else -> super.rewriteExpr(expr)
    }
}
