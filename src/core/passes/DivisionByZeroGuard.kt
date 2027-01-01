package lumos.core.passes

import lumos.ast.BinOp
import lumos.ast.Color
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.core.CoreBinaryExpr
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBranch
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreIntLit
import lumos.ast.core.CoreMultiBranch
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.ast.core.CoreTrapExpr
import lumos.ast.core.isAtomicAnf
import lumos.shared.diag.Span
import java.math.BigInteger

/** 条件成立即无条件 trap 的分支(无 else 块):检查插入的公共构件。 */
internal fun trapBranch(condition: CoreExpr, message: String, span: Span): CoreMultiBranch = CoreMultiBranch(
    listOf(CoreBranch(condition, CoreBlock(listOf(CoreExprStmt(CoreTrapExpr(message, span), span)), span), span)),
    elseBlock = null,
    span = span,
)

/**
 * 整数除法/取模的除零防护(作用于全部函数,不限 @checked)。
 *
 * 除零定义为 trap(docs/core-revision.md),JVM 后端照此报 `rt: division by zero`。原生此前没有
 * 显式检查,只靠硬件的除零故障——默认优化级别改为 -O2 后,优化器可证明除数为 0 的路径上
 * `sdiv`/`udiv` 是 poison,故障随之消失,程序带着任意值继续运行(`10 / 0` 打印 1、退出码 0)。
 *
 * 这里在除法之前显式拦截:除数为 0 即 `rt: division by zero`,与 JVM 后端同一消息、同一退出码。
 * - 左右操作数各求值一次(保持先左后右),再检查、再除;已是原子的操作数不再另绑;
 * - 除数是非零整数字面量时免检;
 * - 浮点除法不在此列(IEEE 的 inf/NaN 语义);
 * - `@checked` 函数的 MIN / -1 溢出仍由 CheckedArithmetic 负责,本防护只补除零。本防护须在
 *   CheckedArithmetic 之前运行:它的乘法溢出检测用「回除不还原」(`right != 0 && result / right != left`),
 *   那是自带短路保护的内部除法,不该再被插检查。
 */
internal class DivisionByZeroGuard(program: CoreProgram) : CoreRewrite(program) {

    override fun lower(): CoreProgram = program.copy(
        functions = program.functions.map { function ->
            // ffi 声明没有函数体;def 是编译期求值,除零由求值器点名。
            if (function.isFfi || function.color == Color.Def) function
            else function.copy(body = rewriteBlock(function.body))
        },
    )

    override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> {
        if (expr !is CoreBinaryExpr || (expr.op != BinOp.Div && expr.op != BinOp.Mod)) {
            return super.rewriteExpr(expr)
        }
        val type = expr.type as? SemaType.Bits ?: return super.rewriteExpr(expr)
        if (type.arith == NumArith.Float) return super.rewriteExpr(expr)
        val divisor = expr.right as? CoreIntLit
        if (divisor != null && divisor.value.signum() != 0) {
            // 除数是非零字面量:不可能除零。左操作数照常下降(子表达式里的除法仍要防护)。
            val (leftPre, left) = rewriteExpr(expr.left)
            return leftPre to CoreBinaryExpr(expr.op, left, expr.right, type, expr.span)
        }
        val (leftStmt, left) = share(expr.left, "div_dividend")
        val (rightStmt, right) = share(expr.right, "div_divisor")
        val zero = CoreIntLit(BigInteger.ZERO, null, type, expr.span)
        val isZero = CoreBinaryExpr(BinOp.Eq, right, zero, SemaType.Bool, expr.span)
        return listOfNotNull(leftStmt, rightStmt, trapBranch(isZero, "division by zero", expr.span)) to
            CoreBinaryExpr(expr.op, left, right, type, expr.span)
    }

    /** 原子操作数原样使用;否则先求值一次绑到临时名。 */
    private fun share(expr: CoreExpr, prefix: String): Pair<CoreStmt?, CoreExpr> {
        if (expr.isAtomicAnf()) return null to expr
        val (stmt, ref) = bindTemp(expr, prefix)
        return stmt to ref
    }
}
