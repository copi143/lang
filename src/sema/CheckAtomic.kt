package lumos.sema

import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.shared.diag.Category
import lumos.standard.ast.CallExpr
import lumos.standard.ast.StandardExpr

/** Atomic[T] 默认 SeqCst 的 load/store/exchange/fetch_add/fetch_sub 检查。 */
internal fun Check.atomicCall(name: String, expr: CallExpr, args: List<StandardExpr>): SemaType {
    val effectMessage = "fun 不能执行 Atomic $name（原子访问具有实际访问与同步效果）"
    val arity = if (name == "load") 1 else 2
    if (args.size != arity) {
        noteActEffect(expr.span, effectMessage, site = expr)
        diagnostics.error(Category.Type, expr.span, "$name 期望 $arity 个参数，得到 ${args.size}")
        args.forEach { expr(it) }
        return SemaType.Error
    }

    val receiver = expr(args[0])
    val atomic = receiver as? SemaType.Ptr
    if (atomic == null || !atomic.atomic) {
        noteActEffect(expr.span, effectMessage, site = expr)
        diagnostics.error(
            Category.Type, args[0].span,
            "$name 的第一个参数必须是 Atomic[T]，实际为 ${TypeDisplay.type(receiver)}",
        )
        args.drop(1).forEach { expr(it) }
        return SemaType.Error
    }
    noteActEffect(
        expr.span,
        effectMessage,
        kind = when (name) {
            "load" -> StatementEffectKind.AtomicRead
            "store" -> StatementEffectKind.AtomicWrite
            else -> StatementEffectKind.AtomicRmw
        },
        atomicPlace = atomicPlaceKey(args[0]),
        site = expr,
    )
    val elem = atomic.elem
    return when (name) {
        "load" -> elem

        "store" -> {
            expect(args[1].span, elem, expr(args[1], expected = elem))
            SemaType.Unit
        }

        "exchange" -> {
            expect(args[1].span, elem, expr(args[1], expected = elem))
            elem
        }

        "fetch_add", "fetch_sub" -> {
            val bits = elem as? SemaType.Bits
            if (bits == null || (bits.arith != NumArith.Signed && bits.arith != NumArith.Unsigned)) {
                diagnostics.error(Category.Type, args[0].span, "$name 只支持有符号或无符号整数 Atomic[T]")
                expr(args[1])
                SemaType.Error
            } else {
                expect(args[1].span, elem, expr(args[1], expected = elem))
                elem
            }
        }

        else -> error("未知 Atomic 内建 $name")
    }
}
