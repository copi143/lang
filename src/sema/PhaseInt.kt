package lumos.sema

import lumos.ast.BinOp
import lumos.ast.Color
import lumos.ast.FunDecl
import lumos.ast.LocalSymbol
import lumos.ast.SemaType
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import lumos.standard.ast.BinaryExpr
import lumos.standard.ast.Block
import lumos.standard.ast.BlockExpr
import lumos.standard.ast.ExprStmt
import lumos.standard.ast.GroupExpr
import lumos.standard.ast.IntLit
import lumos.standard.ast.NameExpr
import lumos.standard.ast.NotExpr
import lumos.standard.ast.StandardExpr
import lumos.standard.ast.UnaryMinus
import java.math.BigInteger

/** 当前函数是否由公开签名明确标记为编译期专用。 */
internal fun Check.currentFunctionIsPhaseOnly(): Boolean =
    currentColor == Color.Def && currentFun?.let { decl ->
        currentReturn is SemaType.PhaseInt || decl.semaParams.orEmpty().any { it is SemaType.PhaseInt }
    } == true

/** 阶段整数只允许直接出现在非泛型 def 的参数/返回位；其它签名没有运行时表示。 */
internal fun Check.validatePhaseSignature(decl: FunDecl, params: List<SemaType>, ret: SemaType) {
    val hasPhase = ret is SemaType.PhaseInt || params.any { it is SemaType.PhaseInt }
    if (!hasPhase) return
    when {
        decl.color != Color.Def || decl.isFfi || decl.isRuntime -> diagnostics.error(
            Category.Type, decl.span,
            "编译期整数 int/sint/uint 只能用于 def 签名，不能进入 ${decl.color.label}/FFI 运行时 ABI",
        )

        decl.genericParams.isNotEmpty() -> diagnostics.error(
            Category.Unimplemented, decl.span,
            "编译期整数第一版不支持泛型 def",
        )
    }
}

/** 局部阶段值只能存在于签名已标记的编译期专用 def 中。 */
internal fun Check.validatePhaseBinding(type: SemaType, span: Span) {
    if (type is SemaType.PhaseInt && !currentFunctionIsPhaseOnly()) {
        diagnostics.error(
            Category.Type, span,
            "编译期整数 ${TypeDisplay.type(type)} 不能存入运行时/普通双模式 def 的局部绑定；" +
                "请在编译期专用 def 中使用，或显式 as/to 物化为定宽整数",
        )
    }
}

internal fun phaseSignCompatible(source: SemaType.PseudoSign, target: SemaType.PhaseInt): Boolean = when {
    source == SemaType.PseudoSign.Undecided -> true
    target.sign == SemaType.PseudoSign.Undecided -> true
    else -> source == target.sign
}

internal fun Check.validatePhaseValue(span: Span, value: BigInteger, target: SemaType.PhaseInt): Boolean {
    if (target.sign == SemaType.PseudoSign.Unsigned && value.signum() < 0) {
        diagnostics.error(Category.Type, span, "uint 不能保存负数 $value，请改用 sint/int")
        return false
    }
    return true
}

/** 把已知值的伪整数树吸附为阶段类型，不经过定宽梯子。 */
internal fun Check.materializePhaseExpr(e: StandardExpr, target: SemaType.PhaseInt) {
    val p = e.type as? SemaType.PseudoInt
    if (p != null) {
        if (!phaseSignCompatible(p.sign, target)) {
            diagnostics.error(
                Category.Type, e.span,
                "整数值的显式符号 ${p.sign} 与 ${TypeDisplay.type(target)} 冲突",
            )
        }
        validatePhaseValue(e.span, p.value, target)
    }
    when (e) {
        is IntLit -> {
            if (validatePhaseValue(e.span, e.value, target)) e.type = target else e.type = SemaType.Error
        }

        is GroupExpr -> {
            materializePhaseExpr(e.inner, target)
            e.type = target
        }

        is NameExpr -> {
            val sym = e.symbol
            if (sym is LocalSymbol) {
                sym.type = target
                pendingInts.remove(sym)?.let { materializePhaseExpr(it, target) }
            }
            e.type = target
        }

        is BinaryExpr -> {
            materializePhaseExpr(e.left, target)
            materializePhaseExpr(e.right, target)
            e.type = target
        }

        is UnaryMinus -> {
            materializePhaseExpr(e.inner, target)
            e.type = target
        }

        is NotExpr -> {
            materializePhaseExpr(e.inner, target)
            e.type = target
        }

        is BlockExpr -> {
            val tail = e.block.stmts.lastOrNull() as? ExprStmt
            if (tail != null) {
                materializePhaseExpr(tail.expr, target)
                e.type = target
            } else {
                diagnostics.error(Category.Type, e.span, "空块不能提供编译期整数值")
            }
        }

        else -> diagnostics.error(Category.Type, e.span, "该整数值无法吸附为 ${TypeDisplay.type(target)}")
    }
}

internal fun Check.materializePhaseBlockValue(block: Block, target: SemaType.PhaseInt) {
    val tail = block.stmts.lastOrNull() as? ExprStmt ?: return
    materializePhaseExpr(tail.expr, target)
}

/** 阶段整数二元运算；返回 null 表示与阶段类型无关，继续普通数值路径。 */
internal fun Check.phaseBinary(expr: BinaryExpr, l0: SemaType, r0: SemaType): SemaType? {
    if (expr.op == BinOp.Select) return null
    if (l0 !is SemaType.PhaseInt && r0 !is SemaType.PhaseInt) return null
    if (l0 == SemaType.Error || r0 == SemaType.Error) return SemaType.Error
    var l = l0
    var r = r0
    if (l is SemaType.PhaseInt && r is SemaType.PseudoInt) {
        materializePhaseExpr(expr.right, l)
        r = l
    } else if (r is SemaType.PhaseInt && l is SemaType.PseudoInt) {
        materializePhaseExpr(expr.left, r)
        l = r
    }
    if (l !is SemaType.PhaseInt || r !is SemaType.PhaseInt || l != r) {
        diagnostics.error(
            Category.Type, expr.span,
            "编译期整数运算两侧必须是同一 int/sint/uint 类型；sint/uint 请显式统一",
        )
        return SemaType.Error
    }
    val result = l
    return when (expr.op) {
        BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div, BinOp.Mod,
        BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor,
        -> result

        BinOp.Eq, BinOp.Ne, BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> SemaType.Bool

        BinOp.Shl, BinOp.Shr, BinOp.Rol, BinOp.Ror -> {
            diagnostics.error(Category.Unimplemented, expr.span, "任意精度编译期整数第一版不支持移位，请先物化为定宽整数")
            SemaType.Error
        }

        else -> {
            diagnostics.error(Category.Type, expr.span, "该运算不接受编译期整数")
            SemaType.Error
        }
    }
}
