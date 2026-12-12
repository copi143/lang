package lumos.core.passes

import java.math.BigInteger

import lumos.ast.*
import lumos.ast.core.*
import lumos.shared.diag.Span

/**
 * 把 for 下降成显式 while：
 *
 *   // for i in lo..hi
 *   { val lo' = lo; val hi' = hi; var i = lo'; while i < hi' { body; i = i + 1 } }
 *
 *   // for x in xs
 *   { val xs' = xs; val n = len(xs'); var i = 0
 *     while i < n { x = xs'[i]; body; i = i + 1 } }
 *
 * 循环变量和临时值放在 CoreScopeStmt 中，避免泄漏到外层作用域。
 */
class LowerFor(program: CoreProgram) : CoreRewrite(program) {
    override fun rewriteStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreForStmt -> listOf(lowerFor(stmt))
        else -> super.rewriteStmt(stmt)
    }

    private fun lenCall(buffer: CoreExpr, bufferType: SemaType, span: Span): CoreCallExpr {
        val fnTy = SemaType.Fun(listOf(bufferType), SemaType.I32, Color.Fun)
        val callee = CoreNameExpr("len", BuiltinSymbol("len", fnTy), fnTy, move = false, span = span)
        return CoreCallExpr(callee, listOf(buffer), SemaType.I32, span)
    }

    private fun lowerFor(stmt: CoreForStmt): CoreScopeStmt {
        val i32 = SemaType.I32
        val span = stmt.span
        if (stmt.end != null) {
            val lo = freshName("__for_lo")
            val hi = freshName("__for_hi")
            val i = stmt.name
            // lo/hi 是界的一次性快照:val 绑定(语义即不可变;BoundsProve 的
            // val 事实链据此把 while i < hi 的 hi 追到 len(xs)/常量)。
            val bindLo = CoreBindStmt(BindKind.Val, lo, stmt.start, span, provenRange = stmt.startRange)
            val bindHi = CoreBindStmt(BindKind.Val, hi, stmt.end, span, provenRange = stmt.endRange)
            val bindI = CoreBindStmt(BindKind.Var, i, name(lo, i32), span)
            val cond = CoreBinaryExpr(BinOp.Lt, name(i, i32), name(hi, i32), SemaType.Bool, span)
            val inc = CoreAssignStmt(
                nameLValue(i, i32, span),
                CoreBinaryExpr(BinOp.Add, name(i, i32), CoreIntLit(BigInteger.ONE, "i32", i32, span), i32, span),
                span,
            )
            // 步进放进 step：`continue` 跳到 step 后仍会递增，语义正确。
            val body = CoreBlock(rewriteBlock(stmt.body).stmts, span)
            val step = CoreBlock(listOf(inc), span)
            val loop = CoreWhileStmt(cond, body, span, step = step, label = stmt.label, loopId = stmt.loopId)
            return CoreScopeStmt(CoreBlock(listOf(bindLo, bindHi, bindI, loop), span), span)
        }

        val xsType = stmt.start.type
        val elemTy = when (xsType) {
            SemaType.Str -> SemaType.Char
            is SemaType.Array -> xsType.elem
            else -> SemaType.I32
        }
        val xs = freshName("__for_xs")
        val n = freshName("__for_n")
        val idx = freshName("__for_i")
        val bindXs = CoreBindStmt(BindKind.Val, xs, stmt.start, span)
        val bindN =
            CoreBindStmt(BindKind.Val, n, lenCall(name(xs, xsType, BindKind.Val, span), xsType, span), span)
        val bindIdx = CoreBindStmt(BindKind.Var, idx, CoreIntLit(BigInteger.ZERO, "i32", i32, span), span)
        val bindElemVar = CoreBindStmt(BindKind.Var, stmt.name, CoreZeroExpr(elemTy, span), span)
        // for-in 的元素下标结构性安全:i 自 0 起、step +1,body 执行时循环条件
        // i < n 已成立,且 n = len(xs')、xs' 与 n 都是 val;freshName 含 '$'
        // (用户标识符不可书写),body 无法改写 i;对 xs' 的下标写是 COW,
        // 不改变长度。打 boundsProven,lowering 跳过冗余的边界检查(P1)。
        // string 迭代同形,Str 分支不消费该标记(rt_str_at 按码点序,保持原样)。
        val elem = CoreIndexExpr(
            name(xs, xsType, BindKind.Val, span), name(idx, i32), elemTy, span,
            boundsProven = xsType is SemaType.Array,
        )
        val bindElem = CoreAssignStmt(nameLValue(stmt.name, elemTy, span), elem, span)
        val inc = CoreAssignStmt(
            nameLValue(idx, i32, span),
            CoreBinaryExpr(BinOp.Add, name(idx, i32), CoreIntLit(BigInteger.ONE, "i32", i32, span), i32, span),
            span,
        )
        val body = CoreBlock(listOf(bindElem) + rewriteBlock(stmt.body).stmts, span)
        val step = CoreBlock(listOf(inc), span)
        val cond = CoreBinaryExpr(BinOp.Lt, name(idx, i32), name(n, i32), SemaType.Bool, span)
        val loop = CoreWhileStmt(cond, body, span, step = step, label = stmt.label, loopId = stmt.loopId)
        return CoreScopeStmt(CoreBlock(listOf(bindXs, bindN, bindIdx, bindElemVar, loop), span), span)
    }
}
