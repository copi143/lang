package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import kotlin.collections.*
import java.math.BigInteger

/**
 * 伪整型物化引擎（从 CheckExpr 迁出的自封闭子系统）。
 *
 * 未定宽整数字面量（'i 前缀可正可负、'u 非负）先以 PseudoInt 流动，
 * 由期望类型/同伴操作数决定物化目标；[settlePseudo] 与散布在
 * binary/cast/tuple/map/array/if/match 各检查点的调用共同完成凝固
 * （物化点清单见 expr() 主分派与各检查函数）。ladderOf 给出无期望时
 * 的缺省爬梯。类壳见 Check.kt。
 */
/**
 * 把(伪类型)表达式凝固为 target:字面量回写类型;名字沿 pending 递归
 * 物化其绑定树;已物化为其他宽度 → 点名冲突。节点自身类型一并回写
 * (expr() 在物化发生前可能已把它定为伪类型)。
 */
internal fun Check.materializeExpr(e: StandardExpr, target: SemaType.Bits) {
    // 显式符号不可跨界:'i 不进无符号、'u 不进有符号;未定可吸附任意。
    val p = e.type as? SemaType.PseudoInt
    if (p != null && target.arith != NumArith.Float) {
        val targetU = target.arith == NumArith.Unsigned
        val conflict = (p.sign == SemaType.PseudoSign.Signed && targetU) ||
                (p.sign == SemaType.PseudoSign.Unsigned && !targetU)
        if (conflict) {
            val kind = if (p.sign == SemaType.PseudoSign.Signed) "有符号('i)" else "无符号('u)"
            diagnostics.error(
                Category.Type, e.span,
                "整数值已显式声明为$kind,不能物化为 ${typeNameOf(target)}",
            )
        }
    }
    when (e) {
        is IntLit -> {
            if (!fitsInt(e.value, target)) {
                diagnostics.error(Category.Type, e.span, "字面量 ${e.value} 超出 ${typeNameOf(target)} 值域")
                e.type = SemaType.Error
            } else {
                e.type = target
            }
        }

        is GroupExpr -> {
            materializeExpr(e.inner, target)
            e.type = target
        }

        is NameExpr -> {
            e.symbol?.let { materializeSymbol(it, target) }
            e.type = target
        }

        is BinaryExpr -> {
            materializeExpr(e.left, target)
            materializeExpr(e.right, target)
            e.type = target
        }

        is UnaryMinus -> {
            materializeExpr(e.inner, target)
            e.type = target
        }

        is NotExpr -> {
            materializeExpr(e.inner, target)
            e.type = target
        }

        // 块表达式(match 臂结果块/or 右侧块等绑定块):凝固块尾表达式(尾即值)。
        is BlockExpr -> materializeBlockTail(e.block, e, target)
        // pin / with 块的值是尾表达式,与普通块同律——此前没有分支,`val v = pin x = 42 { 0 }`
        // 的块值停在伪整数,落进「该位置的整数值无法物化为」。
        is PinExpr -> materializeBlockTail(e.body, e, target)
        is WithEnvExpr -> materializeBlockTail(e.body, e, target)

        else -> diagnostics.error(
            Category.Type, e.span,
            "该位置的整数值无法物化为 ${typeNameOf(target)}",
        )
    }
}

/** 伪值树吸收为 Var:字面量与复合节点改挂 Var 类型(名字绑定不走此路,点名)。 */
internal fun Check.absorbPseudoIntoVar(e: StandardExpr, target: SemaType.Var) {
    when (e) {
        is IntLit -> e.type = target
        is GroupExpr -> {
            absorbPseudoIntoVar(e.inner, target); e.type = target
        }

        is BinaryExpr -> {
            absorbPseudoIntoVar(e.left, target); absorbPseudoIntoVar(e.right, target); e.type = target
        }

        is UnaryMinus -> {
            absorbPseudoIntoVar(e.inner, target); e.type = target
        }

        is NotExpr -> {
            absorbPseudoIntoVar(e.inner, target); e.type = target
        }

        else -> diagnostics.error(
            Category.Type, e.span,
            "泛型参数 ${target.name} 位置只能吸收字面量值,请使用具体类型的中间绑定",
        )
    }
}

internal fun Check.materializeSymbol(sym: Symbol, target: SemaType.Bits) {
    val cur = sym.type
    if (cur is SemaType.Bits) {
        if (cur != target) {
            diagnostics.error(
                Category.Type, sym.declSpan,
                "整数值已物化为 ${typeNameOf(cur)},不能再用作 ${typeNameOf(target)}",
            )
        }
        return
    }
    val pendingExpr = pendingInts.remove(sym)
    // 仅局部绑定可回写类型(Symbol.type 唯一的 var);伪类型也只在局部绑定上登记。
    (sym as? LocalSymbol)?.type = target
    val key = aliasKey(sym)
    if (!isIntBits(target)) {
        valueDomains.remove(key)
    } else {
        valueDomains[key]?.let { d ->
            val clamped = domainForType(d, target)
            if (clamped != null && isBounded(clamped)) valueDomains[key] = clamped else valueDomains.remove(key)
        }
    }
    // 捕获记录同步回写(Capture 建立于物化之前,持有的是伪类型快照)。
    capturesOf[sym]?.forEach { it.type = target }
    if (pendingExpr != null) materializeExpr(pendingExpr, target)
}

/** 函数体末尾兜底:仍未物化的绑定按值域梯子凝固(Core/Low 永不见伪类型)。 */
internal fun Check.materializePending() {
    // IdentityHashMap 的 entrySet 迭代器返回复用的活条目对象(JDK 怪癖),
    // 直接 toList 会拿到迭代结束后的空态;逐元素拷成 Pair 才是安全快照。
    val entries = pendingInts.entries.map { it.key to it.value }
    pendingInts.clear()
    for ((sym, e) in entries) {
        // 已被其他条目的物化穿过(其符号先定格)不能跳过:登记的表达式节点
        // (可能是 GroupExpr 包裹的字面量)仍需用最终类型回写,否则伪类型漏到 Core。
        val target = (sym.type as? SemaType.PseudoInt)?.let { p ->
            ladderOf(p.value, p.sign).also { (sym as? LocalSymbol)?.type = it }
        } ?: (sym.type as? SemaType.Bits) ?: continue
        materializeExpr(e, target)
    }
}

/** 块值(尾表达式)按 target 物化(BlockExpr / pin / with 共用);空块的值是 Unit,非伪类型——
 *  物化请求本身即内部不变量破坏。 */
internal fun Check.materializeBlockTail(b: Block, owner: StandardExpr, target: SemaType.Bits) {
    val tail = b.stmts.lastOrNull() as? ExprStmt
    if (tail != null) {
        materializeExpr(tail.expr, target)
        owner.type = target
    } else {
        diagnostics.error(
            Category.Type, owner.span,
            "该位置的整数值无法物化为 ${typeNameOf(target)}",
        )
    }
}

/** 把一个仍在待物化表里的绑定按值域梯子物化:需要具体宽度的位置提前调用,不等函数末尾。
 *  pin 已有的名字时用到——pin 内它被改写为 &T,解引用与指针写都要具体宽度;此前一路带到
 *  Desugar 才以内部错误现形(读 x[] 报「无法物化」)。返回物化后的类型;无需物化返回 null。 */
internal fun Check.settlePendingInt(sym: Symbol): SemaType? {
    val p = sym.type as? SemaType.PseudoInt ?: return null
    val e = pendingInts.remove(sym) ?: return null
    val target = ladderOf(p.value, p.sign)
    (sym as? LocalSymbol)?.type = target
    materializeExpr(e, target)
    return target
}

/** 块值(尾表达式)按 target 物化:if/match 的伪类型分支统一时用。 */
internal fun Check.materializeBlockValue(b: Block, target: SemaType.Bits) {
    val tail = b.stmts.lastOrNull() as? ExprStmt ?: return
    materializeExpr(tail.expr, target)
}

/** 伪类型定型辅助:伪 → 梯子物化(回调节点回写);非伪原样返回。 */
internal fun Check.settlePseudo(ty: SemaType, materializeNode: (SemaType.Bits) -> Unit): SemaType =
    if (ty is SemaType.PseudoInt) {
        val target = ladderOf(ty.value, ty.sign)
        materializeNode(target)
        target
    } else ty

// ---------------------------------------------------------------- 伪类型物化引擎(标记)

/** 值域梯子:能装下 value 的最窄默认宽度(i32 → i64;u 系同构留给 uint 产生源)。 */
/**
 * 值域梯子:自 32 位起**每次翻倍**直到值放下(i/u32 → 64 → 128 → 256 → …,无上限;
 * 解析层 65536 位上限兜底)。任意精度真值直读,无位模式歧义。
 */
internal fun ladderOf(
    value: BigInteger,
    sign: SemaType.PseudoSign = SemaType.PseudoSign.Undecided,
): SemaType.Bits {
    var width = 32
    if (sign == SemaType.PseudoSign.Unsigned) {
        while (value >= BigInteger.ONE.shiftLeft(width)) width *= 2
        return uBits(width)
    }
    while (true) {
        val half = BigInteger.ONE.shiftLeft(width - 1)
        if (value >= -half && value < half) break
        width *= 2
    }
    return SemaType.Bits(width, bitwise = true, shift = true, arith = NumArith.Signed)
}

private fun uBits(width: Int) = SemaType.Bits(width, bitwise = true, shift = true, arith = NumArith.Unsigned)

/** 双伪二元:算术/按位按无界值折叠继续传播;比较按值定型 Bool(两侧各自梯子物化,宽度不一致点名)。 */
internal fun Check.foldPseudo(expr: BinaryExpr, l: SemaType.PseudoInt, r: SemaType.PseudoInt): SemaType {
    // 折叠结果的符号性:同显式取该符号;未定吸附对方的显式符号。
    // 'i 与 'u 同现是显式冲突:运算在此点名;比较在下方比较分支用自己的措辞。
    val conflict = (l.sign == SemaType.PseudoSign.Signed && r.sign == SemaType.PseudoSign.Unsigned) ||
            (l.sign == SemaType.PseudoSign.Unsigned && r.sign == SemaType.PseudoSign.Signed)
    if (conflict && expr.op !in setOf(BinOp.Eq, BinOp.Ne, BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge)) {
        diagnostics.error(Category.Type, expr.span, "显式符号冲突:'i 与 'u 不能直接运算,请统一符号")
        return SemaType.Error
    }
    val sign = when {
        l.sign == r.sign -> l.sign
        l.sign == SemaType.PseudoSign.Undecided -> r.sign
        r.sign == SemaType.PseudoSign.Undecided -> l.sign
        else -> l.sign // 仅比较分支到达(已在上方/分支内点名)
    }
    val u = sign == SemaType.PseudoSign.Unsigned
    fun pseudo(v: BigInteger): SemaType = if (u && v.signum() < 0) {
        diagnostics.error(Category.Type, expr.span, "无符号整数值折叠出负数 $v,请改用有符号('i)")
        SemaType.Error
    } else SemaType.PseudoInt(v, sign)

    // 无界折叠(BigInteger):编译期没有溢出概念,物化时按目标域检查。
    return when (expr.op) {
        BinOp.Add -> pseudo(l.value + r.value)
        BinOp.Sub -> pseudo(l.value - r.value)
        BinOp.Mul -> pseudo(l.value * r.value)
        BinOp.Div -> if (r.value.signum() == 0) {
            diagnostics.error(Category.Type, expr.span, "编译期除零")
            SemaType.Error
        } else pseudo(l.value / r.value)

        BinOp.Mod -> if (r.value.signum() == 0) {
            diagnostics.error(Category.Type, expr.span, "编译期取模零")
            SemaType.Error
        } else pseudo(l.value % r.value)

        BinOp.BitAnd -> pseudo(l.value.and(r.value))
        BinOp.BitOr -> pseudo(l.value.or(r.value))
        BinOp.BitXor -> pseudo(l.value.xor(r.value))
        BinOp.Eq, BinOp.Ne, BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> {
            // 显式对显式('i vs 'u)与算术同样点名;未定侧吸附对侧的显式符号
            // (100'u == 100 在无符号比较);同符号各自梯子。
            if ((l.sign == SemaType.PseudoSign.Signed && r.sign == SemaType.PseudoSign.Unsigned) ||
                (l.sign == SemaType.PseudoSign.Unsigned && r.sign == SemaType.PseudoSign.Signed)
            ) {
                diagnostics.error(Category.Type, expr.span, "显式符号冲突:'i 与 'u 不能直接比较,请统一符号")
                return SemaType.Error
            }
            val lSign = if (l.sign == SemaType.PseudoSign.Undecided) r.sign else l.sign
            val rSign = if (r.sign == SemaType.PseudoSign.Undecided) l.sign else r.sign
            val tl = ladderOf(l.value, lSign)
            val tr = ladderOf(r.value, rSign)
            materializeExpr(expr.left, tl)
            materializeExpr(expr.right, tr)
            if (tl != tr) {
                diagnostics.error(
                    Category.Type, expr.span,
                    "比较两侧整数值的默认宽度不一致(${typeNameOf(tl)} 与 ${typeNameOf(tr)}),请显式后缀",
                )
                SemaType.Error
            } else SemaType.Bool
        }

        BinOp.Shl, BinOp.Shr -> {
            // 移位不折叠(无界语义未定):左按梯子物化,移位量已在上方定为 i32。
            val tl = ladderOf(l.value, l.sign)
            materializeExpr(expr.left, tl)
            tl
        }

        else -> {
            diagnostics.error(Category.Type, expr.span, "该运算不接受未定宽整数值,请先物化(显式类型或后缀)")
            SemaType.Error
        }
    }
}
