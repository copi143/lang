package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import java.math.BigInteger

/**
 * 表达式层检查：表达式分派([expr])与各形态(名字/一元/转换/下标/二元/
 * 字面量定型/lambda/match/catch/if/块值)。类壳与相位驱动见 Check.kt。
 */

internal fun Check.expr(expr: StandardExpr, allowImmediate: Boolean = false, expected: SemaType? = null): SemaType {
    val ty = when (expr) {
        is TupleExpr -> tupleExpr(expr, expected)

        is MutNewExpr -> {
            // 构造是纯分配:fun/act 均可(写入才是效果)。
            // 盒边界是具体类型:无提示伪整型按值域梯子凝固。
            var elem = expr(expr.value)
            if (elem is SemaType.PseudoInt) {
                elem = settlePseudo(elem) { t -> materializeExpr(expr.value, t) }
            }
            if (elem is SemaType.Or) {
                diagnostics.error(Category.Type, expr.span, "mut(T) 的元素暂不支持 T or E")
                SemaType.Error
            } else {
                SemaType.Mut(elem)
            }
        }

        is IntLit -> intLitType(expr, expected)
        is BoolLit -> SemaType.Bool
        is FloatLit -> floatLitType(expr, expected)
        is StringLit -> SemaType.Str
        is CharLit -> SemaType.Char
        is NameExpr -> nameExpr(expr)
        is GlobalPathExpr -> {
            // 表达式位的常量访问(::lib.E);函数/类型仍需调用位/类型位。
            val internal = globalResolve(expr.segments)
            val sym = internal?.let { constants[it] }
            if (sym == null) {
                diagnostics.error(
                    Category.Name, expr.span,
                    ":: 路径只在类型位/调用位可用,或作为常量访问:${expr.segments.joinToString(".")}",
                )
                SemaType.Error
            } else {
                expr.replacement = NameExpr(internal, expr.span).also {
                    it.symbol = sym
                    it.type = sym.type
                }
                sym.type
            }
        }
        is BuiltinPathExpr -> {
            // 调用位由 [call] 拦截重写；独立出现的 %% 路径不是值。
            diagnostics.error(
                Category.Name, expr.span,
                "%% 路径只在类型位与调用位可用(内建函数不作值)",
            )
            SemaType.Error
        }

        is GroupExpr -> {
            warnRedundantParen(expr)
            expr(expr.inner, allowImmediate, expected)
        }
        is ResultExpr -> resultExpr(expr, expected)
        is WrapExpr -> wrapExpr(expr)

        is UnaryMinus -> unaryMinus(expr, expected)
        is NotExpr -> notExpr(expr)

        is BitNotExpr -> bitNot(expr)

        is CastExpr -> castExpr(expr)

        is BinaryExpr -> binary(expr)
        is FieldExpr -> {
            // 模块别名成员(表达式位):alias.E 常量访问(pub 面),重写为内部名。
            val recvName = (expr.receiver as? NameExpr)?.name
            if (recvName != null && lookupQuiet(recvName) == null && fileImport(recvName) != null) {
                val target = fileImport(recvName)!!
                val internal = target.exports[expr.field]
                if (internal == null) {
                    diagnostics.error(
                        Category.Name, expr.span,
                        "$recvName 未导出名称 ${expr.field}(非 pub 或不存在)",
                    )
                    SemaType.Error
                } else if (ownerFileOf(internal) == currentFileKey) {
                    diagnostics.error(Category.Name, expr.span, "名称 ${expr.field} 被屏蔽(循环导入)")
                    SemaType.Error
                } else {
                    val sym = constants[internal]
                    if (sym == null) {
                        diagnostics.error(Category.Name, expr.span, "$recvName.${expr.field} 不是常量")
                        SemaType.Error
                    } else {
                        // 重写为名字引用:receiver 承载内部名,Desugar 按名产出。
                        expr.receiver = NameExpr(internal, expr.fieldSpan ?: expr.span).also {
                            it.symbol = sym
                            it.type = sym.type
                        }
                        expr.asNameRef = true
                        sym.type
                    }
                }
            } else fieldType(expr(expr.receiver), expr.field, expr.span) ?: SemaType.Error
        }

        is IndexExpr -> indexExpr(expr)
        is DerefExpr -> derefExpr(expr)

        is CallExpr -> call(expr, allowImmediate, expected)
        is NewExpr -> newExpr(expr)
        is ArrayLit -> arrayLit(expr, expected)
        is MapLit -> mapLit(expr, expected)
        is MatchExpr -> matchExpr(expr, expected)
        is CatchExpr -> catchExpr(expr, expected)
        is IfExpr -> ifExpr(expr, expected)
        is BlockExpr -> blockValue(expr.block, expected)
        is FailExpr -> failExpr(expr)
        is LambdaExpr -> lambdaExpr(expr)
        is UnsupportedExpr -> {
            diagnostics.error(Category.Unimplemented, expr.span, expr.reason)
            SemaType.Error
        }
    }
    // 伪类型 × 具体期望:物化后返回期望类型(声明标注/实参/return/数组元素
    // 等所有传期望的位置都经此收口)。
    if (ty is SemaType.PseudoInt && expected is SemaType.Bits && expected.arith != NumArith.Float) {
        materializeExpr(expr, expected)
        expr.type = expected
        return expected
    }
    // 伪值 × 泛型参数:整棵字面量树吸收为 Var 类型(值域检查推迟到单态化替换)。
    if (ty is SemaType.PseudoInt && expected is SemaType.Var) {
        absorbPseudoIntoVar(expr, expected)
        expr.type = expected
        return expected
    }
    expr.type = ty
    return ty
}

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

        is BitNotExpr -> {
            materializeExpr(e.inner, target)
            e.type = target
        }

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

        is BitNotExpr -> {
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

/**
 * 名字引用:作用域查找、未用 Result 回记、lambda 捕获注记;函数名作值
 * 仅限全 val 参数且不带 mark 的 fun(其余尚不支持,Builtin 一律拒绝)。
 */
internal fun Check.nameExpr(expr: NameExpr): SemaType {
    val found = lookupScoped(expr.name, expr.span)
    val s = found?.first
    if (s != null) unusedResults.remove(s)
    if (s is LocalSymbol || s is ParamSymbol) argumentAccess.forEach { it.reads.add(s) }
    expr.symbol = s
    if (found != null) noteCapture(s!!, found.second, expr.span)
    if (s is VariantSymbol && s.payload != null) {
        diagnostics.error(Category.Type, expr.span, "${s.name} 需要参数")
    }
    return when (s) {
        is FunSymbol -> {
            if (s.isRuntime) {
                diagnostics.error(
                    Category.Unimplemented, expr.span,
                    "@runtime 协议函数只能直接调用,不能作为函数值(符号直译不走适配器)",
                )
                SemaType.Error
            } else if (s.isVariadic) {
                diagnostics.error(
                    Category.Unimplemented, expr.span,
                    "vararg ffi 函数只能直接调用,不能作为函数值(适配器是固定元数)",
                )
                SemaType.Error
            } else if (s.paramKinds.any { it != BindKind.Val }) {
                diagnostics.error(Category.Unimplemented, expr.span, "带 var 参数的函数不能作为函数值")
                SemaType.Error
            } else if (s.type.params.any { it is SemaType.Mark } || s.type.ret is SemaType.Mark) {
                diagnostics.error(Category.Unimplemented, expr.span, "带 mark 的函数不能作为函数值")
                SemaType.Error
            } else if (s.name in genericFuns || s.type.params.any { it is SemaType.Var } || s.type.ret is SemaType.Var) {
                diagnostics.error(Category.Unimplemented, expr.span, "泛型函数不能作为函数值(仅支持直接调用)")
                SemaType.Error
            } else s.type
        }

        is BuiltinSymbol -> {
            diagnostics.error(Category.Unimplemented, expr.span, "内建函数值尚未实现")
            SemaType.Error
        }

        else -> {
            val baseType = s?.type ?: SemaType.Error
            // pin 作用域内，pinned 变量直接视为 [T]（指针），可作为稳定地址传给 FFI。
            // 本地绑定与参数都有绑定槽（prologueParam 为全部参数建槽），均可给出稳定地址。
            if (s != null && s in pinned && (s is LocalSymbol || s is ParamSymbol) &&
                s.type !is SemaType.Addr && s.type !is SemaType.Ptr
            ) {
                SemaType.Ptr(s.type)
            } else if (expr.name in genericFuns) {
                // 泛型函数不能作为函数值
                diagnostics.error(Category.Unimplemented, expr.span, "泛型函数不能作为函数值(仅支持直接调用)")
                SemaType.Error
            } else {
                baseType
            }
        }
    }
}

/** wrap 只能包直接返回 T or E 的调用,防重复封装。 */
internal fun Check.wrapExpr(expr: WrapExpr): SemaType {
    val innerTy = expr(expr.inner, allowImmediate = true)
    return if (!immediateCall(expr.inner)) {
        diagnostics.error(
            Category.Result, expr.span, "wrap 只能用于返回 T or E 的调用，不能重复封装普通 Result"
        )
        SemaType.Error
    } else innerTy
}

internal fun Check.unaryMinus(expr: UnaryMinus, expected: SemaType?): SemaType {
    // 期望透传给内侧无后缀字面量(or -1 的 -1 适配 ok 类型);
    // 无符期望下取负仍由能力检查拒绝。
    val t = expr(expr.inner, expected = expected?.takeIf { e -> e is SemaType.Bits })
    // 元组逐元素取负。
    if (Tuples.isTuple(t)) {
        val elems = Tuples.elements((t as SemaType.Struct).name) ?: return SemaType.Error
        val tup = TupleExpr(
            null,
            elems.indices.map { i -> UnaryMinus(FieldExpr(expr.inner, "$i", expr.span), expr.span) },
            expr.span,
        )
        return expr(tup).also { expr.type = it }
    }
    // 伪值折叠取负(值已知,继续以伪类型传播)。
    if (t is SemaType.PseudoInt) {
        expr.type = SemaType.PseudoInt(t.value.negate(), t.sign)
        return expr.type as SemaType.PseudoInt
    }
    // 取负要求算术能力(浮点/有符号整数;无符号取负无值语义)。
    return if (t !is SemaType.Bits || (t.arith != NumArith.Float && t.arith != NumArith.Signed)) {
        diagnostics.error(Category.Type, expr.span, "该类型不能取负")
        SemaType.Error
    } else t
}

/** 冗余括号判定:包裹的是原子(或又一层括号)——去掉不改变任何结合。
 *  复合表达式(二元/if/match/or 等)不在此列:`(a * b) + c` 这类未改变
 *  运算顺序的书写性括号不算冗余,语法必需的包裹同样不警告。 */
internal fun parenWrapIsRedundant(inner: StandardExpr): Boolean = when (inner) {
    // BISECT-2b:仅字面量臂
    is GroupExpr -> true
    is IntLit, is FloatLit, is StringLit, is CharLit, is BoolLit -> true
    else -> false
}

/** 警告去重:同一位置(双遍解析:声明注册 + 函数体检查)只报一次。 */
internal fun Check.warnOnce(key: String, emit: () -> Unit) {
    if (parenWarned.add(key)) emit()
}

internal fun Check.warnRedundantParen(expr: GroupExpr) {
    val nested = expr.inner is GroupExpr
    if (nested || parenWrapIsRedundant(expr.inner)) {
        warnOnce(expr.span.toString() + (if (nested) "N" else "A")) {
            diagnostics.warning(
                Category.Syntax, expr.span,
                if (nested) "括号嵌套冗余:多层括号可直接折叠"
                else "冗余括号:括号内是原子,去掉不改变语义",
            )
        }
    }
}

/** 元组构造 (e1, ..., eN):元素即字段边界(伪整型按梯子凝固),合成匿名 struct。 */
internal fun Check.tupleExpr(expr: TupleExpr, expected: SemaType?): SemaType {
    val elemTys = expr.elements.map { el ->
        var t = expr(el)
        if (t is SemaType.PseudoInt) {
            t = settlePseudo(t) { target -> materializeExpr(el, target) }
            el.type = t
        }
        t
    }
    if (elemTys.any { it is SemaType.Or }) {
        diagnostics.error(Category.Type, expr.span, "元组元素暂不支持 T or E")
        return SemaType.Error
    }
    expected?.let { e ->
        if (e is SemaType.Struct && Tuples.isTupleName(e.name)) {
            expect(expr.span, e, SemaType.Struct(tupleStruct(elemTys, expr.span)))
        }
    }
    expr.typeName = tupleStruct(elemTys, expr.span)
    return SemaType.Struct(expr.typeName!!)
}

/** 取得(必要时合成)元组 struct:登记符号与注入声明(与泛型实例化同通道)。 */
internal fun Check.tupleStruct(elemTys: List<SemaType>, span: Span): String {
    val mangled = Tuples.name(elemTys)
    if (mangled !in structs) {
        val decl = Tuples.decl(mangled, elemTys, span)
        structInstantiations[mangled] = decl
        structs[mangled] = lumos.ast.StructSymbol(mangled, decl.fields).also { it.declSpan = span }
        Tuples.register(mangled, elemTys)
    }
    return mangled
}

/** 元组逐元素提升:算术/按位对称,移位只许元组左;标量广播。 */
internal fun Check.liftTupleBinary(
    expr: BinaryExpr,
    l: StandardExpr,
    r: StandardExpr,
    lTy: SemaType?,
    rTy: SemaType?,
): SemaType {
    val lt = Tuples.isTuple(lTy)
    val rt = Tuples.isTuple(rTy)
    val lElems = (lTy as? SemaType.Struct)?.name?.let { Tuples.elements(it) }
    val rElems = (rTy as? SemaType.Struct)?.name?.let { Tuples.elements(it) }
    val shift = expr.op == BinOp.Shl || expr.op == BinOp.Shr
    if (!lt && rt && shift) {
        diagnostics.error(Category.Type, expr.span, "移位量不能是元组(移位只支持元组左、标量右)")
        return SemaType.Error
    }
    val n = lElems?.size ?: rElems?.size ?: 0
    if (lt && rt && lElems!!.size != rElems!!.size) {
        diagnostics.error(
            Category.Type, expr.span,
            "元组逐元素运算的元数不一致:${TypeDisplay.type(lTy)} 与 ${TypeDisplay.type(rTy)}",
        )
        return SemaType.Error
    }
    val elements = (0 until n).map { i ->
        val li: StandardExpr = if (lt) FieldExpr(l, "$i", expr.span) else l
        val ri: StandardExpr = if (rt) FieldExpr(r, "$i", expr.span) else r
        BinaryExpr(expr.op, li, ri, expr.span)
    }
    val tup = TupleExpr(null, elements, expr.span)
    val t = expr(tup)
    expr.type = t
    return t
}

/** 逻辑非:操作数必须是 bool。 */
internal fun Check.notExpr(expr: NotExpr): SemaType {
    val t = expr(expr.inner)
    return if (t != SemaType.Bool) {
        diagnostics.error(Category.Type, expr.span, "逻辑非(!)只能作用于 bool")
        SemaType.Error
    } else SemaType.Bool
}

internal fun Check.bitNot(expr: BitNotExpr): SemaType {
    val t = expr(expr.inner)
    // 伪值折叠:~x = -x-1(补码恒等式,物化后与运行期一致)。
    if (t is SemaType.PseudoInt) {
        val folded = SemaType.PseudoInt(t.value.negate().subtract(BigInteger.ONE), t.sign)
        expr.type = folded
        return folded
    }
    // 按位非要求 bitwise 能力(整数开、浮点关)。
    return if (t !is SemaType.Bits || !t.bitwise) {
        diagnostics.error(Category.Type, expr.span, "该类型不支持按位运算")
        SemaType.Error
    } else t
}

/** 转换规则全集:char 目标拒绝(走 chr());as? 可失败;char 源按标量值;其余要求数值域。 */
internal fun Check.castExpr(expr: CastExpr): SemaType {
    // as 的目标作为期望穿给内侧:泛型调用据此绑定返回位的类型参数
    // (foo(x) as i32 即"约束 T 为 i32");非泛型内侧对期望不敏感。
    val innerIsGenericCall = when (val d = unwrapGroup(expr.inner)) {
        is CallExpr -> (d.callee as? NameExpr)?.name in genericFuns
        else -> false
    }
    lastGenericExpectBound = false
    val from0 = if (innerIsGenericCall) expr(expr.inner, expected = resolveType(expr.target)) else expr(expr.inner)
    var from = from0
    val to = resolveType(expr.target)
    // 同型 as 是合法恒等;记警告——除非它承担了实际工作:
    // 物化无后缀字面量(内侧原本是伪类型),或绑定了泛型返回位的类型参数。
    if (from == to && from != SemaType.Error) {
        val materializedLiteral = from0 is SemaType.PseudoInt
        val boundGeneric = innerIsGenericCall && lastGenericExpectBound
        if (!materializedLiteral && !boundGeneric) {
            diagnostics.warning(
                Category.Type, expr.span,
                "同型转换未承担约束或物化(值已是该类型),可直接省略",
            )
        }
        expr.type = from
        return from
    }
    // 伪源按值域梯子物化(不是转换目标!)——转换合法性由 cast 规则分类,
    // 例如 300 as u8 是 i32→u8 的域检查,而不是把 300 塞进 u8。
    if (from is SemaType.PseudoInt) {
        val srcTy = ladderOf(from.value, from.sign)
        materializeExpr(expr.inner, srcTy)
        from = srcTy
    }
    return when {
        to == SemaType.Char -> {
            diagnostics.error(Category.Char, expr.span, "构造 char 请用 chr()，标量值合法性由运行时检查")
            SemaType.Error
        }

        expr.op == CastOp.AsQ -> castFallible(expr, from, to)

        from == SemaType.Char && to.isNumeric -> {
            castOpMatches(expr, from, to)
            to
        }

        // 指针转换：[T] <-> Addr[T] <-> i64/u64，由 castOpMatches 做严格规则检查
        (from is SemaType.Ptr || from is SemaType.Addr || to is SemaType.Ptr || to is SemaType.Addr) -> {
            castOpMatches(expr, from, to)
            to
        }

        !from.isNumeric || !to.isNumeric -> {
            diagnostics.error(
                Category.Type, expr.span,
                "只能在数值类型之间转换(as/to/bitcast)；char 到数值代表其标量值",
            )
            SemaType.Error
        }

        else -> {
            castOpMatches(expr, from, to)
            to
        }
    }
}

internal fun Check.indexExpr(expr: IndexExpr): SemaType {
    val recv = expr(expr.receiver)
    // 括号律的 x[y]:指针域/身份域句柄上的选一。
    when (recv) {
        is SemaType.Ptr -> {
            val lit = (expr.index as? IntLit)?.value?.toInt()
            return when {
                // 单元素视图:[T] 的 p[0] ≡ p[](仅常量 0;需要下标请用 [[N]T] 视图)。
                recv.elem !is SemaType.Array && lit == 0 -> recv.elem
                recv.elem !is SemaType.Array -> {
                    diagnostics.error(
                        Category.Type, expr.span,
                        "单元素指针 [${TypeDisplay.type(recv.elem)}] 只接受 [0](≡ x[]);" +
                            "按下标访问请 bitcast 为 [[N]T] 数组视图",
                    )
                    SemaType.Error
                }

                // 数组视图 [[N]T]:q[y] 选一;常量越界编译期拒绝,变量运行期 trap。
                recv.elem is SemaType.Array -> {
                    val arr = recv.elem as SemaType.Array
                    val n = arr.size
                        ?: run {
                            diagnostics.error(
                                Category.Type, expr.span,
                                "数组视图必须是定长 [[N]T](动态数组的指针暂不支持选一)",
                            )
                            return SemaType.Error
                        }
                    if (lit != null && (lit < 0 || lit >= n)) {
                        diagnostics.error(
                            Category.Type, expr.span,
                            "下标 $lit 越界:数组视图 [[${n}${TypeDisplay.type(arr.elem)}]]",
                        )
                        return SemaType.Error
                    }
                    if (arr.elem.isObjType) {
                        diagnostics.error(
                            Category.Type, expr.span,
                            "FFI 数组视图暂只支持标量元素(对象元素的视图待后续)",
                        )
                        return SemaType.Error
                    }
                    expect(expr.index.span, SemaType.I32, expr(expr.index, expected = SemaType.I32))
                    arr.elem
                }

                else -> SemaType.Error
            }
        }

        is SemaType.Mut -> if (recv.elem is SemaType.Array) {
            // 盒内数组按位选一(身份域:读出共享,写原位、别名可见)。
            val arr = recv.elem as SemaType.Array
            expect(expr.index.span, SemaType.I32, expr(expr.index, expected = SemaType.I32))
            return arr.elem
        } else {
            diagnostics.error(
                Category.Type, expr.span,
                "mut(${TypeDisplay.type(recv.elem)}) 盒是单槽句柄,按位选一需要盒内是数组(直接用 x[])",
            )
            return SemaType.Error
        }

        else -> {}
    }
    if (recv is SemaType.Map) {
        // Map 读下标:返回 V or MapErr(缺失经 or 机制处理;键型期望)。
        val key = expr(expr.index, expected = recv.key)
        expect(expr.index.span, recv.key, key)
        return SemaType.Or(recv.value, SemaType.Variant("MapErr"))
    }
    expect(expr.index.span, SemaType.I32, expr(expr.index, expected = SemaType.I32))
    return if (recv !is SemaType.Array && recv != SemaType.Str) {
        diagnostics.error(Category.Type, expr.span, "只能对数组、string 或 Map 取下标")
        SemaType.Error
    } else elemType(recv)
}

/** 解引用 `ptr[]`:`[T]` 指针与 `mut(T)` 身份盒(读穿单槽)。 */
internal fun Check.derefExpr(expr: DerefExpr): SemaType {
    val recv = expr(expr.receiver)
    return when (recv) {
        is SemaType.Ptr -> recv.elem
        is SemaType.Mut -> recv.elem
        is SemaType.Addr -> {
            diagnostics.error(
                Category.Type, expr.span,
                "Addr[T] 不能直接解引用：先 bitcast 转为 [T]，再用 ptr[] 读取",
            )
            SemaType.Error
        }
        else -> {
            diagnostics.error(
                Category.Type, expr.span,
                "x[] 取全体只定义于句柄([T] 指针或 mut(T) 盒),实际类型：$recv" +
                    (if (recv is SemaType.Array || recv == SemaType.Str || recv is SemaType.Map) ";值本身就是全体,直接使用" else ""),
            )
            SemaType.Error
        }
    }
}

/** 无后缀数值字面量(协同判定用)。 */
internal fun Check.unsuffixedLiteral(e: StandardExpr): Boolean =
    (e is IntLit && e.tag == null) || (e is FloatLit && e.tag == null)

/** 把无后缀字面量重解释到目标类型(值域检查后回填 type);不适用则返回 null。 */
internal fun Check.adaptLiteral(e: StandardExpr, target: SemaType.Bits): SemaType? = when (e) {
    is IntLit if e.tag == null && target.arith != NumArith.Float -> if (fitsInt(e.value, target)) {
        e.type = target
        target
    } else {
        diagnostics.error(Category.Type, e.span, "字面量 ${e.value} 超出 ${typeNameOf(target)} 值域")
        SemaType.Error
    }

    is FloatLit if e.tag == null && target.arith == NumArith.Float -> {
        e.type = target
        target
    }

    else -> null
}

/** `==`/`!=` 按内容比较的类型域:bool 与对象(string/数组/struct/variant)
 *  加标量回退(数值对通常已走 promoteCompare,此处的标量是同型兜底)。 */
internal fun Check.comparableByContent(t: SemaType): Boolean =
    t is SemaType.Map ||
    t == SemaType.Bool || t == SemaType.Str ||
            (t is SemaType.Array && !identityType(t.elem) && comparableByContent(t.elem)) ||
            (t is SemaType.Struct && !hasIdentityField(t) && !identityType(t)) ||
            t is SemaType.Variant ||
            (t is SemaType.Bits && t.arith != NumArith.None) || t == SemaType.Char

/** struct 的字段序列里是否有身份类型(mut(T)/identity struct)。 */
internal fun Check.hasIdentityField(t: SemaType.Struct): Boolean =
    structs[t.name]?.fields?.any { identityType(it.sema) } == true

internal fun Check.binary(expr: BinaryExpr): SemaType {
    val l0 = expr(expr.left)
    // 双侧字面量协同:无后缀字面量按对侧数值类型适配(a + 1、1 + a_i64 同样工作)。
    // 仅算术与按位——移位量恒 i32、比较走自身的提升规则、逻辑是 bool,都不参与。
    val literalCoOp = expr.op in setOf(
        BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div, BinOp.Mod,
        BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor,
    )
    val rHint = (l0 as? SemaType.Bits)?.takeIf { literalCoOp && unsuffixedLiteral(expr.right) }
    var r = expr(expr.right, expected = rHint)
    var l = l0
    if (literalCoOp && l0 != r && unsuffixedLiteral(expr.left) && r is SemaType.Bits) {
        adaptLiteral(expr.left, r)?.let { l = it }
    }
    // 伪类型(int)归一:移位量恒 i32;一侧伪一侧具体 → 物化到具体侧;
    // 双伪的算术/按位折叠出新伪值(带值传播),比较按值定型 Bool。
    if ((expr.op == BinOp.Shl || expr.op == BinOp.Shr) && r is SemaType.PseudoInt) {
        materializeExpr(expr.right, SemaType.I32)
        r = SemaType.I32
    }
    val isCompare = expr.op in setOf(BinOp.Eq, BinOp.Ne, BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge)
    if (l is SemaType.PseudoInt && r is SemaType.Bits && r.arith != NumArith.Float) {
        // 比较走梯子+promoteCompare 提升;其余运算物化到对侧。
        val target = if (isCompare) ladderOf(l.value, l.sign) else r
        materializeExpr(expr.left, target)
        l = target
    }
    if (r is SemaType.PseudoInt && l is SemaType.Bits && l.arith != NumArith.Float) {
        val target = if (isCompare) ladderOf(r.value, r.sign) else l
        materializeExpr(expr.right, target)
        r = target
    }
    if (l is SemaType.PseudoInt && r is SemaType.PseudoInt) {
        return foldPseudo(expr, l, r)
    }
    // 元组逐元素提升:算术/按位/移位;比较不提升(==/!= 走内容相等,次序比较拒绝)。
    if (Tuples.isTuple(l) || Tuples.isTuple(r)) {
        if (expr.op in setOf(
                BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div, BinOp.Mod,
                BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor, BinOp.Shl, BinOp.Shr,
            )
        ) {
            return liftTupleBinary(expr, expr.left, expr.right, l, r)
        }
    }
    return when (expr.op) {
        BinOp.Add -> {
            if (l == SemaType.Str || r == SemaType.Str) {
                expect(expr.left.span, SemaType.Str, l)
                expect(expr.right.span, SemaType.Str, r)
                SemaType.Str
            } else {
                sameNumeric(expr, l, r)
            }
        }

        BinOp.Sub, BinOp.Mul, BinOp.Div -> sameNumeric(expr, l, r)
        BinOp.Mod -> {
            // 取模按补码余数语义;浮点无 % (Low 层只有 SRem/URem)。
            val t = sameNumeric(expr, l, r)
            if (t is SemaType.Bits && t.arith == NumArith.Float) {
                diagnostics.error(Category.Type, expr.span, "取模(%)仅支持整数,浮点请自行换算")
                SemaType.Error
            } else t
        }

        BinOp.Eq, BinOp.Ne -> {
            val nameCompare = (l == SemaType.Name && r == SemaType.Name) ||
                    (l == SemaType.Name && r == SemaType.Str) || (l == SemaType.Str && r == SemaType.Name)
            if (nameCompare) SemaType.Bool
            else if (promoteCompare(l, r) != null) SemaType.Bool
            else {
                // 数组的内容比较按运行时长度与元素(定长×动态字面量可比较;
                // 长度差异由 rt 深比较得出 false,不是类型错误)。
                if (l != r && !(l is SemaType.Array && r is SemaType.Array && l.elem == r.elem)) {
                    expect(expr.right.span, l, r)
                }
                // 数值/char 对在上方 promoteCompare 已走;此处是 bool 与
                // 按内容比较的对象域(与 low 层 eq 分派对应,深比较矩阵见
                // docs/object-model.md)。
                when {
                    identityType(l) || identityType(r) -> {
                        diagnostics.error(
                            Category.Type, expr.span,
                            "身份类型没有内容相等:用 same(a, b) 比较是否同一对象",
                        )
                        SemaType.Error
                    }

                    comparableByContent(l) -> SemaType.Bool
                    else -> {
                        diagnostics.error(Category.Type, expr.span, "该类型不能用 == 比较内容")
                        SemaType.Error
                    }
                }
            }
        }

        BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> {
            if (promoteCompare(l, r) == null) {
                diagnostics.error(Category.Type, expr.span, "比较两边必须是可提升的数值类型")
                SemaType.Error
            } else SemaType.Bool
        }

        BinOp.And, BinOp.Or -> {
            expect(expr.left.span, SemaType.Bool, l)
            expect(expr.right.span, SemaType.Bool, r)
            SemaType.Bool
        }

        BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor -> {
            // 按位:两边同一整数类型(bitwise 能力位已排除浮点)。
            if (l is SemaType.Bits && l.bitwise && l == r) l
            else {
                diagnostics.error(Category.Type, expr.span, "按位运算两边必须是同一支持按位的整数类型")
                SemaType.Error
            }
        }

        BinOp.Shl, BinOp.Shr -> {
            // 移位:左操作数需 shift 能力,移位量恒为 i32(与数组下标同约定)。
            if (l !is SemaType.Bits || !l.shift) {
                diagnostics.error(Category.Type, expr.left.span, "该类型不支持移位")
                SemaType.Error
            } else {
                expect(expr.right.span, SemaType.I32, r)
                l
            }
        }
    }
}

internal fun Check.newExpr(expr: NewExpr): SemaType {
    // 文件语境:别名限定(list.Point#{...})拆解到内部名;裸名经短名表。
    var typeName = expr.typeName
    if (typeName.contains('.')) {
        val dot = typeName.indexOf('.')
        val alias = typeName.substring(0, dot)
        val member = typeName.substring(dot + 1)
        val target = fileImport(alias)
        // 全局根路径(::lib.ns.P#{...} 构造位剥前缀后的点接名):按清单语境解析,全段导航。
        if (target == null && currentRoot().containsKey(alias)) {
            val internal = globalResolve(typeName.split('.'))
            if (internal == null) {
                diagnostics.error(Category.Name, expr.span, ":: 路径不可达:$typeName(别名/子模块/导出名不存在)")
                return SemaType.Error
            }
            typeName = internal
            expr.typeName = internal
        } else if (target == null) {
            diagnostics.error(Category.Name, expr.span, "未定义的导入别名 $alias")
            return SemaType.Error
        } else {
            val internal = target.exports[member]
            if (internal == null) {
                diagnostics.error(Category.Name, expr.span, "$alias 未导出结构体 $member")
                return SemaType.Error
            }
            typeName = internal
            expr.typeName = internal
        }
    } else {
        // 裸名构造:显式短名 → use :: 注入 → (structs 命中才改写)。
        val fm = currentFileKey?.let { fileModules[it] }
        val short = fm?.shortNames?.get(typeName)
            ?: fm?.globalUses?.get(typeName)?.let { globalResolve(it) }
        if (short != null && short in structs) {
            typeName = short
            expr.typeName = short
        }
    }
    // 泛型构造:Box[i32]#{…} 的实参先实例化,typeName 回填为修饰名。
    if (expr.typeArgs.isNotEmpty()) {
        val template = genericStructs[typeName]
        if (template == null) {
            diagnostics.error(Category.Name, expr.span, "未知泛型结构体 $typeName")
            return SemaType.Error
        }
        val inst = instantiateStructByAst(template, expr.typeArgs, expr.span)
        if (inst !is SemaType.Struct) return SemaType.Error
        expr.typeName = inst.name
        expr.typeArgs = emptyList()
        typeName = inst.name
    }
    val st = structs[typeName]
    if (st == null && typeName in ffiStructs) {
        // ffi struct 构造:字段域为 C 可表示类型,值为 C 布局裸内存。
        val decl = ffiStructs.getValue(typeName)
        val provided = expr.fields.map { it.first }.toSet()
        val expected = decl.fields.map { it.name }.toSet()
        if (provided != expected) {
            diagnostics.error(Category.Type, expr.span, "ffi struct ${expr.typeName} 字段不匹配")
        }
        for ((name, value) in expr.fields) {
            val field = decl.fields.find { it.name == name } ?: continue
            val ty = field.sema ?: resolveType(field.type)
            expect(value.span, ty, expr(value, expected = ty))
        }
        return SemaType.FfiStruct(typeName)
    }
    if (st == null) {
        diagnostics.error(Category.Name, expr.span, "未知结构体 $typeName")
        return SemaType.Error
    }
    val provided = expr.fields.map { it.first }.toSet()
    val expected = st.fields.map { it.name }.toSet()
    if (provided != expected) {
        diagnostics.error(Category.Type, expr.span, "结构体 ${expr.typeName} 字段不匹配")
    }
    for ((name, value) in expr.fields) {
        val field = st.fields.find { it.name == name } ?: continue
        // 泛型实例化字段用 Check 回填的 sema(TypeAst 是模板原文)。
        val ty = field.sema ?: resolveType(field.type)
        expect(value.span, ty, expr(value, expected = ty))
    }
    return SemaType.Struct(expr.typeName)
}

/** 数组字面量:元素类型按 显式标注 > 上下文期望 > 首元素 推断;空数组必须可推断。 */
internal fun Check.mapLit(expr: MapLit, expected: SemaType?): SemaType {
    val expectedMap = expected as? SemaType.Map
    val pairs = expr.entries.map { (k, v) ->
        // 期望传播仅取自标注的 Map 期望(键/值各自);字面量按期望协同。
        val kt0 = expr(k, expected = expectedMap?.key)
        val kt = if (kt0 is SemaType.PseudoInt) {
            settlePseudo(kt0) { t -> materializeExpr(k, t) }.also { k.type = it }
        } else kt0
        val vt0 = expr(v, expected = expectedMap?.value)
        val vt = if (vt0 is SemaType.PseudoInt) {
            settlePseudo(vt0) { t -> materializeExpr(v, t) }.also { v.type = it }
        } else vt0
        kt to vt
    }
    if (pairs.isEmpty()) {
        // 空表:有期望(标注/目标型)即按期望定型;无期望点名。
        if (expectedMap == null) {
            diagnostics.error(
                Category.Type, expr.span,
                "空 Map 字面量需要类型上下文(标注或期望)",
            )
            return SemaType.Error
        }
        return SemaType.Map(expectedMap.key, expectedMap.value)
    }
    val kt = pairs.first().first
    val vt = pairs.first().second
    // 同质约束:各键/值与首位一致(字面量已按首位协同,余者必须精确匹配)。
    for (i in 1 until pairs.size) {
        val kNode = expr.entries[i].first
        val vNode = expr.entries[i].second
        val kTy = pairs[i].first
        val vTy = pairs[i].second
        if (kTy != kt) {
            diagnostics.error(
                Category.Type, kNode.span,
                "Map 字面量的键类型不一致:${TypeDisplay.type(kt)} 与 ${TypeDisplay.type(kTy)}",
            )
            return SemaType.Error
        }
        if (vTy != vt) {
            diagnostics.error(
                Category.Type, vNode.span,
                "Map 字面量的值类型不一致:${TypeDisplay.type(vt)} 与 ${TypeDisplay.type(vTy)}",
            )
            return SemaType.Error
        }
    }
    if (!isMapKeySema(kt)) {
        diagnostics.error(
            Category.Type, expr.span,
            "Map 的键必须是标量或 string(得到 ${TypeDisplay.type(kt)};结构化键未支持)",
        )
        return SemaType.Error
    }
    if (!isMapValueSema(vt)) {
        diagnostics.error(
            Category.Type, expr.span,
            "Map 的值暂不支持 ${TypeDisplay.type(vt)}(≤64 位整型/string/对象;浮点与 i128 待 or 消费对齐)",
        )
        return SemaType.Error
    }
    return SemaType.Map(kt, vt)
}

internal fun Check.arrayLit(expr: ArrayLit, expected: SemaType?): SemaType {
    val annotated = expr.elemTypeName?.let { resolveType(NamedType(it, emptyList(), expr.span)) }
    if (annotated != null && annotated !is SemaType.Error && !annotated.isArrayElemAllowed) {
        diagnostics.error(
            Category.Unimplemented,
            expr.span,
            "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)"
        )
        return SemaType.Error
    }
    val expectedArray = expected as? SemaType.Array
    val expectedElem = expectedArray?.elem
    val elem: SemaType? = when {
        annotated != null -> annotated
        expectedElem != null && expectedElem.isArrayElemAllowed -> expectedElem
        else -> null
    }
    // 定长期望:元素数必须恰等于定长(构造位是定长不变量的唯一校验点)。
    val wantSize = expectedArray?.takeIf { it.isArrayElemAllowed }?.size
    if (wantSize != null && expr.elements.size != wantSize) {
        diagnostics.error(
            Category.Type, expr.span,
            "定长数组期望 ${wantSize} 个元素,字面量提供了 ${expr.elements.size} 个",
        )
        return SemaType.Error
    }
    // 元素类型未定且首元素是伪值:按首元素梯子凝固元素类型
    // (#[1, 2] 即 []i32;#[9999999999, 0] 即 []i64)。
    if (elem == null && expr.elements.isNotEmpty()) {
        val first = expr(expr.elements[0])
        if (first is SemaType.PseudoInt) {
            val target = ladderOf(first.value, first.sign)
            materializeExpr(expr.elements[0], target)
            return arrayLitElems(expr, target)
        }
    }
    // 若无法推断元素类型（无显式标注亦无上下文期望），空数组需报错。
    if (elem == null && expr.elements.isEmpty()) {
        diagnostics.error(
            Category.Type, expr.span, "空数组字面量无法推断元素类型:请显式标注(如 i32#[])或提供期望类型"
        )
        return SemaType.Array(SemaType.Error)
    }

    // 定长期望:结果类型携带长度(表示同构,长度是不变量)。
    if (elem != null) {
        val ty = arrayLitElems(expr, elem)
        return if (wantSize != null && ty is SemaType.Array) SemaType.Array(ty.elem, wantSize) else ty
    }

    // 首元素非伪但元素类型仍未定:按首元素定型(原推断路径)。
    val first0 = expr(expr.elements[0])
    if (first0 !is SemaType.Error && !first0.isArrayElemAllowed) {
        diagnostics.error(
            Category.Unimplemented,
            expr.elements[0].span,
            "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)"
        )
        return SemaType.Array(SemaType.Error)
    }
    return arrayLitElems(expr, first0)
}

/** 元素类型已定:逐元素按期望求值并对齐。 */
private fun Check.arrayLitElems(expr: ArrayLit, elem: SemaType): SemaType {
    expr.elements.forEach { e -> expect(e.span, elem, expr(e, expected = elem)) }
    return SemaType.Array(elem)
}

internal fun Check.catchExpr(expr: CatchExpr, expected: SemaType? = null): SemaType {
    // 期望透传给左侧调用(or 的成功类型):构造形态的契约调用按期望定位实现。
    val left = expr(expr.left, allowImmediate = true, expected = expected?.takeIf { it !is SemaType.Or })
    val orTy = left as? SemaType.Or
    if (orTy == null) {
        diagnostics.error(Category.Result, expr.span, "or 只能用于 T or E 调用或 Result")
        expr(expr.right)
        return SemaType.Error
    }
    if (expr.errBind != null) {
        push()
        define(LocalSymbol(expr.errBind, orTy.err, BindKind.Val), expr.span)
        val right = expr(expr.right, expected = orTy.ok)
        pop()
        expect(expr.right.span, orTy.ok, right)
        return orTy.ok
    }
    val fail = expr.right as? FailExpr
    if (fail != null && fail.value == null) {
        val ret = currentReturn as? SemaType.Or
        if (ret == null) {
            diagnostics.error(Category.Result, expr.span, "or fail 只能在返回 T or E 或 Result 的函数里")
            return SemaType.Error
        }
        if (ret.err != orTy.err) expect(expr.span, ret.err, orTy.err)
        fail.type = orTy.ok
        return orTy.ok
    }
    val right = expr(expr.right, expected = orTy.ok)
    return when {
        right == orTy.ok -> orTy.ok
        right is SemaType.Or -> {
            if (right.ok != orTy.ok || right.err != orTy.err) {
                diagnostics.error(Category.Result, expr.right.span, "or 两边的 T or E 必须相同")
                SemaType.Error
            } else right
        }

        else -> {
            expect(expr.right.span, orTy.ok, right)
            orTy.ok
        }
    }
}

internal fun Check.ifExpr(expr: IfExpr, expected: SemaType?): SemaType {
    expect(expr.cond.span, SemaType.Bool, expr(expr.cond))
    var thenTy = blockValue(expr.thenBlock, expected)
    if (expr.elseBlock == null) {
        if (thenTy != SemaType.Unit && thenTy != SemaType.Error) {
            diagnostics.error(Category.Syntax, expr.span, "if 表达式需要 else")
        }
        return SemaType.Unit
    }
    var elseTy = blockValue(expr.elseBlock, expected)
    // 伪类型分支按值域梯子即刻凝固(分支各自物化;宽度不一由下方 expect 点名)。
    thenTy = settlePseudo(thenTy) { materializeBlockValue(expr.thenBlock, it) }
    elseTy = settlePseudo(elseTy) { materializeBlockValue(expr.elseBlock, it) }
    expect(expr.span, thenTy, elseTy)
    return thenTy
}

internal fun Check.blockValue(block: Block, expected: SemaType? = null): SemaType {
    push()
    block.stmts.forEachIndexed { i, s ->
        val last = i == block.stmts.lastIndex
        stmt(s, resultValue = last, expected = if (last) expected else null)
    }
    val last = block.stmts.lastOrNull()
    val ty = if (last is ExprStmt) last.expr.type else SemaType.Unit
    pop()
    return ty
}

internal fun Check.lambdaExpr(expr: LambdaExpr): SemaType {
    validateAnnotations(expr.annotations)
    val parent = lambdaCtxs.lastOrNull()
    if (expr.label != null && lambdaCtxs.any { it.label == expr.label }) {
        diagnostics.error(Category.Syntax, expr.span, "标签 ${expr.label} 已在当前作用域内")
    }
    val ctx = LambdaCtx(expr, scopes.size, parent, expr.label)
    lambdaCtxs.addLast(ctx)
    val savedLoopDepth = loopDepth
    val savedLoopLabels = loopLabels.toList()
    loopDepth = 0
    loopLabels.clear()

    push()
    val paramTypes = expr.params.map { (name, typeAst) ->
        val paramTy = resolveType(typeAst)
        define(LocalSymbol(name, paramTy, BindKind.Val), Span.none)
        paramTy
    }

    for (stmt in expr.body.stmts) stmt(stmt, expected = null)
    expr.tailExpr?.let { tail ->
        var t = expr(tail)
        // 伪类型尾按梯子凝固(合并类型与尾节点都不能携带伪类型)。
        t = settlePseudo(t) { target -> materializeExpr(tail, target) }
        mergeLambdaExit(ctx, tail.span, t)
    }

    // 没有尾表达式且可能自然落到末尾时，Unit 也是一个出口。
    if (expr.tailExpr == null && !lambdaAlwaysExits(expr.body)) {
        mergeLambdaExit(ctx, expr.span, SemaType.Unit)
    }

    pop()
    loopDepth = savedLoopDepth
    loopLabels.clear()
    loopLabels.addAll(savedLoopLabels)
    lambdaCtxs.removeLast()

    val ret = (ctx.retType as? SemaType.PseudoInt)?.let { ladderOf(it.value, it.sign) } ?: ctx.retType ?: SemaType.Unit
    // lambda 返回的是普通值；即使值本身是 Result，也不继承具名函数的立即处理契约。
    val funTy = SemaType.Fun(paramTypes, ret, ctx.color, immediate = false)
    expr.inferredRetType = ret
    expr.inferredColor = ctx.color
    expr.inferredFunType = funTy
    expr.captures.clear()
    expr.captures.addAll(ctx.captures.values)
    expr.returnTarget = ctx.expr.returnTarget ?: currentFun
    expr.hasNonLocalExit = ctx.hasReturn || ctx.hasFail
    return funTy
}

internal fun Check.lambdaAlwaysExits(block: Block): Boolean {
    val last = block.stmts.lastOrNull() ?: return false
    return when (last) {
        is LeaveStmt, is ReturnStmt -> true
        is IfStmt -> {
            val elseBlock = last.elseBlock
            elseBlock != null && lambdaAlwaysExits(last.thenBlock) && lambdaAlwaysExits(elseBlock)
        }

        is ExprStmt -> when (val e = last.expr) {
            is FailExpr -> true
            is BlockExpr -> lambdaAlwaysExits(e.block)
            else -> false
        }

        else -> false
    }
}

internal fun Check.failExpr(expr: FailExpr): SemaType {
    if (expr.value == null) {
        diagnostics.error(Category.Result, expr.span, "裸 fail 只能写在 or 后面")
        return SemaType.Error
    }
    val ret = currentReturn as? SemaType.Or
    if (ret == null) {
        diagnostics.error(Category.Result, expr.span, "只有返回 T or E 或 Result 的函数才能 fail")
        expr(expr.value)
        return SemaType.Error
    }
    expect(expr.value.span, ret.err, expr(expr.value, expected = ret.err))
    lambdaCtxs.lastOrNull()?.let { ctx ->
        ctx.hasFail = true
        ctx.expr.returnTarget = currentFun
    }
    return ret.ok
}

internal fun Check.matchExpr(expr: MatchExpr, expected: SemaType?): SemaType {
    var scrut = expr(expr.scrutinee)
    // 伪类型 scrutinee 按梯子凝固后再走模式检查。
    scrut = settlePseudo(scrut) { materializeExpr(expr.scrutinee, it) }
    // or 模式的分支摊平后统一做覆盖性检查;穷尽性只计无守卫的兜底臂
    // (守卫可能失败,不构成覆盖)。
    val patterns = expr.arms.filter { it.guard == null }.flatMap { p ->
        if (p.pattern is Pattern.Or) p.pattern.alternatives else listOf(p.pattern)
    }
    if (scrut is SemaType.Or) {
        val catchAll =
            patterns.any { it is Pattern.Wildcard || (it is Pattern.Name && it.inner == null && it.name !in variants) }
        val cases =
            patterns.filterIsInstance<Pattern.Result>().filter { it.qualifier == "Result" }.map { it.variant }.toSet()
        if (!catchAll && !cases.containsAll(listOf("ok", "err"))) {
            diagnostics.error(Category.Result, expr.span, "Result match 必须覆盖 ok 和 err")
        }
    }
    if (scrut == SemaType.Bool) {
        val catchAll =
            patterns.any { it is Pattern.Wildcard || (it is Pattern.Name && it.inner == null && it.name !in variants) }
        val bools = patterns.filterIsInstance<Pattern.Bool>().map { it.value }.toSet()
        if (!catchAll && !bools.containsAll(listOf(true, false))) {
            diagnostics.error(Category.Type, expr.span, "bool match 必须覆盖 true 和 false(或用 _ 兜底)")
        }
    }
    if (expr.arms.isEmpty()) {
        diagnostics.error(Category.Syntax, expr.span, "match 至少需要一个分支")
        return SemaType.Error
    }
    var result: SemaType? = null
    for (arm in expr.arms) {
        push()
        bindPattern(arm.pattern, scrut)
        // 守卫在绑定之后求值(可用模式变量),必须是 bool。
        arm.guard?.let { g -> expect(g.span, SemaType.Bool, expr(g, expected = SemaType.Bool)) }
        var t = expr(arm.result, expected = expected)
        // 伪类型臂值按梯子即刻凝固(各臂不同值,不存在单一编译期值)。
        t = settlePseudo(t) { materializeExpr(arm.result, it) }
        if (result == null) result = t else expect(arm.span, result, t)
        pop()
    }
    return result ?: SemaType.Error
}

internal fun Check.bindPattern(pattern: Pattern, scrut: SemaType, kind: BindKind = BindKind.Val) {
    when (pattern) {
        is Pattern.Invalid -> diagnostics.error(Category.Syntax, pattern.span, pattern.reason)
        is Pattern.Result -> {
            if (scrut !is SemaType.Or || pattern.qualifier != "Result" || pattern.variant !in setOf("ok", "err")) {
                diagnostics.error(
                    Category.Result, pattern.span, "Result 模式必须是 Result::ok 或 Result::err，并匹配 Result"
                )
            } else if (pattern.inner !is Pattern.Wildcard && (pattern.inner !is Pattern.Name || pattern.inner.inner != null || pattern.inner.name in variants)) {
                diagnostics.error(Category.Unimplemented, pattern.span, "Result 载荷模式暂只支持变量名或 _")
            } else bindPattern(pattern.inner, if (pattern.variant == "ok") scrut.ok else scrut.err)
        }

        is Pattern.Tuple -> {
            if (!Tuples.isTuple(scrut)) {
                diagnostics.error(
                    Category.Type, pattern.span,
                    "元组模式匹配元组类型(得到 ${TypeDisplay.type(scrut)})",
                )
                return
            }
            val elems = Tuples.elements((scrut as SemaType.Struct).name) ?: return
            if (pattern.elements.size != elems.size) {
                diagnostics.error(
                    Category.Type, pattern.span,
                    "元组模式的位数(${pattern.elements.size})与元组元数(${elems.size})不一致",
                )
                return
            }
            pattern.elements.forEachIndexed { i, sub -> bindPattern(sub, elems[i]) }
        }

        is Pattern.Struct -> {
            val sym = structs[pattern.name]
            when {
                sym == null -> diagnostics.error(
                    Category.Name, pattern.span,
                    "struct 模式的 ${pattern.name} 不是已知 struct",
                )

                scrut !is SemaType.Struct || scrut.name != pattern.name -> expect(
                    pattern.span, SemaType.Struct(pattern.name), scrut,
                )

                else -> for ((fname, sub) in pattern.fields) {
                    val fty = sym.fields.firstOrNull { it.name == fname }?.sema
                    if (fty == null) {
                        diagnostics.error(
                            Category.Name, sub.span,
                            "struct ${pattern.name} 没有字段 ${fname}",
                        )
                    } else if (sub is Pattern.Result) {
                        diagnostics.error(
                            Category.Unimplemented, sub.span,
                            "struct 字段内的 Result 模式暂不支持",
                        )
                    } else {
                        bindPattern(sub, fty)
                    }
                }
            }
        }

        is Pattern.Wildcard -> Unit
        is Pattern.Int -> {
            expect(pattern.span, SemaType.I32, scrut)
            if (!fitsInt(pattern.value, SemaType.I32)) {
                diagnostics.error(Category.Type, pattern.span, "模式字面量 ${pattern.value} 超出 i32 值域")
            }
        }

        is Pattern.Bool -> expect(pattern.span, SemaType.Bool, scrut)
        is Pattern.Char -> expect(pattern.span, SemaType.Char, scrut)
        is Pattern.Range -> {
            expect(pattern.span, SemaType.I32, scrut)
            if (pattern.lo >= pattern.hi) {
                diagnostics.error(Category.Syntax, pattern.span, "范围模式上界必须大于下界(上界开区间)")
            }
            val i32 = SemaType.I32
            if (!fitsInt(pattern.lo, i32) || !fitsInt(pattern.hi, i32)) {
                diagnostics.error(
                    Category.Type,
                    pattern.span,
                    "模式范围端点超出 i32 值域(${pattern.lo}..${pattern.hi})"
                )
            }
        }

        is Pattern.Or -> for (alt in pattern.alternatives) {
            // 绑定的存在性无法在各分支间对齐,or 分支只允许条件形态;
            // 载荷绑定同样拒绝(下降层 or 不产绑定,晚拒绝只会得到糊涂错误)。
            if (alt is Pattern.Name && alt.name !in variants) {
                diagnostics.error(Category.Syntax, alt.span, "or 模式分支不能绑定变量(只能是字面量/范围/无载荷变体)")
            }
            if ((alt is Pattern.Name && alt.inner is Pattern.Name) || (alt is Pattern.Result && alt.inner is Pattern.Name)) {
                diagnostics.error(Category.Syntax, alt.span, "or 模式分支不能绑定载荷(载荷请用 _)")
            }
            bindPattern(alt, scrut)
        }

        is Pattern.Name -> {
            val v = variants[pattern.name]
            if (v != null) {
                expect(pattern.span, SemaType.Variant(v.variantTypeName), scrut)
                if (pattern.inner != null) {
                    if (v.payload == null) diagnostics.error(Category.Name, pattern.span, "${v.name} 没有载荷")
                    else bindPattern(pattern.inner, v.payload)
                } else if (v.payload != null) {
                    diagnostics.error(Category.Type, pattern.span, "${v.name} 需要绑定载荷")
                }
            } else if (pattern.inner != null) {
                diagnostics.error(Category.Name, pattern.span, "未知变体 ${pattern.name}")
            } else {
                define(LocalSymbol(pattern.name, scrut, kind), pattern.span)
            }
        }
    }
}

internal fun Check.resultExpr(e: ResultExpr, expected: SemaType?): SemaType {
    val result = expected as? SemaType.Or
    if (e.qualifier != "Result" || e.variant !in setOf("ok", "err")) {
        diagnostics.error(Category.Result, e.span, "结果构造器必须是 Result::ok 或 Result::err")
    }
    if (result == null) {
        diagnostics.error(Category.Result, e.span, "Result 构造需要 Result[T, E] 上下文，请标注变量、参数或返回类型")
    }
    if (e.args.size != 1) diagnostics.error(Category.Result, e.span, "Result 构造器需要 1 个载荷；Unit 请写 ()")
    val payload = result?.let { if (e.variant == "ok") it.ok else it.err }
    for (arg in e.args) {
        val actual = expr(arg, expected = payload)
        if (payload != null) expect(arg.span, payload, actual)
    }
    return result ?: SemaType.Error
}

internal fun Check.requireMarkVal(kind: BindKind, ty: SemaType, span: Span) {
    if (ty is SemaType.Mark && kind != BindKind.Val) {
        diagnostics.error(Category.Alias, span, "标记只能用 val 传递")
    }
}

internal fun Check.fieldType(recv: SemaType, name: String, span: Span): SemaType? {
    if (recv is SemaType.Variant && recv.name in enumTables) {
        if (name == "name") return SemaType.Name
        val col = enumTables.getValue(recv.name).columns.find { it.name == name }
        if (col == null) {
            diagnostics.error(Category.Name, span, "${recv.name} 没有列 $name")
            return null
        }
        return resolveType(col.type)
    }
    val st = recv as? SemaType.Struct
    if (st == null && recv !is SemaType.FfiStruct) {
        diagnostics.error(Category.Type, span, "只能对结构体取字段")
        return null
    }
    if (recv is SemaType.FfiStruct) {
        val field = ffiStructs[recv.name]?.fields?.find { it.name == name }
        if (field == null) {
            diagnostics.error(Category.Name, span, "ffi struct ${recv.name} 没有字段 $name")
            return null
        }
        return field.sema ?: resolveType(field.type)
    }
    val field = structs[st?.name]?.fields?.find { it.name == name }
    if (field == null) {
        diagnostics.error(Category.Name, span, "${st?.name} 没有字段 $name")
        return null
    }
    // 泛型实例化声明的字段 TypeAst 是模板原文(T),必须用 Check 回填的 sema。
    val ty = field.sema ?: resolveType(field.type)
    if (ty is SemaType.Mark) {
        diagnostics.error(Category.Alias, span, "标记不能做字段，请用 val 参数传递")
        return SemaType.Error
    }
    return ty
}

internal fun Check.elemType(recv: SemaType): SemaType = when (recv) {
    SemaType.Str -> SemaType.Char
    is SemaType.Array -> recv.elem
    else -> SemaType.I32
}

internal fun Check.sameNumeric(expr: BinaryExpr, l: SemaType, r: SemaType): SemaType {
    if (!l.isNumeric || l != r) {
        diagnostics.error(Category.Type, expr.span, "运算两边必须是同一数值类型")
        return SemaType.Error
    }
    return l
}

/** 无后缀整数字面量在期望位置自适应期望类型(带值域检查);无期望时默认 i32。 */
internal fun Check.intLitType(lit: IntLit, expected: SemaType? = null): SemaType {
    if (lit.tag == null) {
        val exp = expected as? SemaType.Bits
        if (exp != null && exp.arith != NumArith.Float) {
            if (!fitsInt(lit.value, exp)) {
                diagnostics.error(
                    Category.Type, lit.span,
                    "字面量 ${lit.value} 超出 ${typeNameOf(exp)} 值域",
                )
                return SemaType.Error
            }
            return exp
        }
        // 无约束:整型伪类型占位(int(value)),接触具体类型时物化,
        // 始终无约束则函数末尾按值域梯子凝固(见 materializePending)。
        return SemaType.PseudoInt(lit.value)
    }
    val t = lit.tag
    // 无宽度后缀 'i/'u:显式符号性、宽度仍待定;无后缀则是未定(可吸附任意符号)。
    if (t == "i") return SemaType.PseudoInt(lit.value, SemaType.PseudoSign.Signed)
    if (t == "u") return SemaType.PseudoInt(lit.value, SemaType.PseudoSign.Unsigned)
    val bits = bitsTypeOf(t)
    if (bits == null || bits.arith == NumArith.Float) {
        diagnostics.error(
            Category.Unimplemented, lit.span,
            "整数字面量后缀第一版支持 ${intSuffixes.joinToString("/")}",
        )
        return SemaType.Error
    }
    return bits
}

/** 无后缀浮点字面量在期望位置自适应(f32/f64);无期望时默认 f64。 */
internal fun Check.floatLitType(lit: FloatLit, expected: SemaType? = null): SemaType {
    if (lit.tag == null) {
        val exp = expected as? SemaType.Bits
        if (exp != null && exp.arith == NumArith.Float) return exp
        return SemaType.F64
    }
    val t = lit.tag
    val bits = bitsTypeOf(t)
    return if (bits != null && bits.arith == NumArith.Float) {
        bits
    } else {
        diagnostics.error(Category.Unimplemented, lit.span, "浮点字面量后缀第一版支持 f64/f32")
        SemaType.Error
    }
}

/**
 * `x as? T`:可失败值保持。成功条件是值域包含——整数收缩(域内值保持)与
 * 有符→无符扩展(非负值保持);失败构造 CastErr::overflow。总成功方向直接用 as。
 */
internal fun Check.castFallible(expr: CastExpr, from: SemaType, to: SemaType): SemaType {
    val f = from as? SemaType.Bits
    val t = to as? SemaType.Bits
    if (f == null || t == null || f.arith == NumArith.Float || t.arith == NumArith.Float) {
        diagnostics.error(
            Category.Unimplemented, expr.span,
            "as? 第一版只支持整数之间的可失败值保持(浮点暂不支持)",
        )
        return SemaType.Error
    }
    val fallible = when {
        f.width > t.width -> true                       // 收缩:域内成功,溢出失败
        f.width == t.width -> f.arith != t.arith        // 同宽异符号:非负/全负域受限
        f.arith == NumArith.Signed && t.arith == NumArith.Unsigned -> true  // 有符→无符扩展
        else -> false                                   // 总成功:请直接 as
    }
    if (!fallible) {
        diagnostics.error(
            Category.Type, expr.span,
            "该转换总会成功,请直接写 as",
        )
        return to
    }
    return SemaType.Or(to, SemaType.Variant("CastErr"))
}

/** as/to/bitcast 与转换语义分类的一致性:分类见 [ConversionClassify] 与 docs/conversions.md。 */
internal fun Check.castOpMatches(expr: CastExpr, from: SemaType, to: SemaType) {
    // 指针转换严格规则：
    // - [T] <-> Addr[U]：允许，必须用 bitcast
    // - Addr[T] <-> i64/u64：允许，必须用 bitcast
    // - [T] <-> i64/u64：禁止
    // - 嵌套指针（如 Addr[[T]]）：禁止
    if (from is SemaType.Ptr || from is SemaType.Addr || to is SemaType.Ptr || to is SemaType.Addr) {
        val nested = when {
            from is SemaType.Ptr && from.elem is SemaType.Ptr -> true
            from is SemaType.Ptr && from.elem is SemaType.Addr -> true
            from is SemaType.Addr && from.elem is SemaType.Ptr -> true
            from is SemaType.Addr && from.elem is SemaType.Addr -> true
            to is SemaType.Ptr && to.elem is SemaType.Ptr -> true
            to is SemaType.Ptr && to.elem is SemaType.Addr -> true
            to is SemaType.Addr && to.elem is SemaType.Ptr -> true
            to is SemaType.Addr && to.elem is SemaType.Addr -> true
            else -> false
        }
        if (nested) {
            diagnostics.error(Category.Type, expr.span, "禁止嵌套指针类型：$from -> $to")
            return
        }
        val is64Bits = { t: SemaType -> t is SemaType.Bits && t.width == 64 }
        val allowed = when {
            // Ptr <-> Addr
            (from is SemaType.Ptr && to is SemaType.Addr) ||
            (from is SemaType.Addr && to is SemaType.Ptr) -> true
            // Addr <-> i64/u64
            (from is SemaType.Addr && is64Bits(to)) ||
            (is64Bits(from) && to is SemaType.Addr) -> true
            else -> false
        }
        if (!allowed) {
            diagnostics.error(Category.Type, expr.span, "禁止的指针转换：$from -> $to")
            return
        }
        if (expr.op != CastOp.Bitcast) {
            val right = when (expr.op) {
                CastOp.As, CastOp.AsQ -> "as"
                CastOp.To -> "to"
                CastOp.Bitcast -> "bitcast"
            }
            diagnostics.error(
                Category.Type, expr.span,
                "指针转换只能用 bitcast；$from -> $to 请写 bitcast($from as $to) 的位重解释形式",
            )
            return
        }
        return
    }
    val kind = ConversionClassify.classify(from, to) ?: return // 同型:无转换
    val expected = when (expr.op) {
        CastOp.As, CastOp.AsQ -> ConversionKind.ValuePreserving // AsQ 由 castFallible 处理,不到达
        CastOp.To -> ConversionKind.Canonicalizing
        CastOp.Bitcast -> ConversionKind.Reinterpretation
    }
    if (kind != expected) {
        val right = when (kind) {
            ConversionKind.ValuePreserving -> "as"
            ConversionKind.Canonicalizing -> "to"
            ConversionKind.Reinterpretation -> "bitcast"
            else -> "into"
        }
        val noun = when (expr.op) {
            CastOp.As, CastOp.AsQ -> "as 只做值保持转换(源类型的所有值保持到目标)"
            CastOp.To -> "to 是规范化转换(值可能改变,来回稳定)"
            CastOp.Bitcast -> "bitcast 是重解释(位不变)"
        }
        diagnostics.error(
            Category.Type, expr.span,
            "$noun;$from -> $to 是${kind.label},请写 $right",
        )
    }
}
