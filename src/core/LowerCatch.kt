package lumos.core

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.LocalSymbol
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.diag.Span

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
        val bindScrut = CoreBindStmt(BindKind.Val, scrutName, left, span)

        val resultType = expr.type
        val resultName: String?
        val prefix = leftPre.toMutableList()
        if (resultType != SemaType.Unit) {
            val name = freshName("__catch_r")
            prefix += CoreBindStmt(BindKind.Var, name, CoreZeroExpr(resultType, span), span)
            resultName = name
        } else {
            resultName = null
        }

        val errBlock = errBlockOf(expr, orTy, scrutName, resultName, resultType, span)
        val okBlock = okBlockOf(orTy, scrutName, resultName, resultType, span)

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


    /**
     * 失败臂:errBind(或裸 fail 的匿名绑定)绑定 err 载荷;裸 fail 直接重抛
     * (借用的 errName 在 emitter 中会保留一份所有权,随后 CoreScopeStmt
     * 退出时释放左侧 Result),否则求值右侧并存入结果槽。
     */
    private fun errBlockOf(
        expr: CoreCatchExpr,
        orTy: SemaType.Or,
        scrutName: String,
        resultName: String?,
        resultType: SemaType,
        span: Span,
    ): List<CoreStmt> {
        val block = mutableListOf<CoreStmt>()
        val bareFail = expr.errBind == null && isBareFail(expr.right)
        val errName = expr.errBind ?: if (bareFail) freshName("__catch_e") else null
        if (errName != null) {
            block += CoreBindStmt(
                BindKind.Val, errName,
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
            val fail = expr.right as CoreFailExpr
            val reused = requireNotNull(errName) { "LowerCatch: 裸 fail 缺少错误载荷绑定" }
            block += CoreExitStmt(
                target = fail.target,
                effect = ExitEffect.Fail,
                value = name(reused, orTy.err, BindKind.Val, span),
                span = span,
            )
        } else {
            val (rightPre, right) = rewriteExpr(expr.right)
            block += rightPre
            if (resultName != null) {
                block += CoreAssignStmt(
                    nameLValue(resultName, resultType, span),
                    right,
                    span,
                )
            } else {
                block += CoreExprStmt(right, span)
            }
        }
        return block
    }

    /**
     * 成功臂:结果类型仍是 Result(`f() or g()` 保 Result)时原样保留左侧,
     * 否则剥 ok 载荷存入结果槽;void 结果无臂体。
     */
    private fun okBlockOf(
        orTy: SemaType.Or,
        scrutName: String,
        resultName: String?,
        resultType: SemaType,
        span: Span,
    ): List<CoreStmt> {
        val block = mutableListOf<CoreStmt>()
        if (resultName != null) {
            val okValue = if (resultType == orTy) {
                name(scrutName, orTy, BindKind.Val, span)
            } else {
                val okName = freshName("__catch_ok")
                block += CoreBindStmt(
                    BindKind.Val, okName,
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
            block += CoreAssignStmt(
                nameLValue(resultName, resultType, span),
                okValue,
                span,
            )
        }
        return block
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
