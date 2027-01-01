package lumos.sema

/**
 * 语句层检查：语句分派([stmt])与各形态；赋值目标可写性与类型;
 * lambda 退出的类型合并。类壳与相位驱动见 Check.kt。
 */

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Diag
import lumos.shared.diag.Span

internal fun Check.enterLoop(span: Span, label: String?): LoopCtx {
    if (label != null && loopCtxs.any { it.label == label }) {
        diagnostics.error(Category.Syntax, span, "标签 $label 已在当前作用域内")
    }
    val ctx = LoopCtx(label, nextLoopId++, lambdaCtxs.size)
    loopCtxs.addLast(ctx)
    return ctx
}

internal fun Check.exitLoop() {
    loopCtxs.removeLast()
}

internal fun Check.stmt(stmt: Stmt, resultValue: Boolean = false, expected: SemaType? = null): Unit =
    withStatementEffects(stmt.span, pipelineRoot = statementPipelineRoot(stmt)) {
        when (stmt) {
            is BindStmt -> bindStmt(stmt)
            is AssignStmt -> assign(stmt)

            is AssertStmt -> {
                // 断言:条件必须 Bool。运行时验证违反即 trap;@checked 的证明层
                // 把条件事实收窄进后续代码(循环体顶部的断言即循环不变量)。
                val type = expr(stmt.cond, expected = SemaType.Bool)
                if (type != SemaType.Bool && type != SemaType.Error) {
                    diagnostics.error(Category.Type, stmt.cond.span, "assert 的条件必须是 Bool,得到 $type")
                }
            }

            is ExprStmt -> when (val inner = stmt.expr) {
                // 控制流单形态的语句位:循环与跳转的检查直接调用(豁免
                // expr() 主分派的 Void 门控——合法位置不点名)。
                is WhileExpr -> whileExpr(inner)
                is ForExpr -> forExpr(inner)
                is ReturnExpr -> returnExpr(inner)
                is LeaveExpr -> leaveExpr(inner)
                // 与 return/leave 同路:跳转合法性检查之外还要给节点定型(VoidNever)——块尾的
                // 类型取自末表达式语句,只检查不定型的话块尾是默认的 Unit,值位 if 的这一臂
                // 不再被当作发散(`if c { continue } else { 1 }` 即"期望 Unit"被拒)。
                is BreakExpr -> breakExpr(inner)
                is ContinueExpr -> continueExpr(inner)
                else -> exprStmt(stmt, resultValue, expected)
            }
            is UnsupportedStmt -> diagnostics.error(Category.Unimplemented, stmt.span, stmt.reason)
            is DeclStmt -> {
                // 语句块里的函数声明:文法已开放,语义未实现。声明本身不合法时(如名字带根路径
                // 前缀)沿用声明的点名;体不检查(避免级联)。
                val decl = stmt.decl
                if (decl is UnsupportedDecl) {
                    diagnostics.error(Category.Unimplemented, decl.span, decl.reason)
                } else {
                    diagnostics.error(
                        Category.Unimplemented, stmt.span,
                        "块内函数尚未实现(语法已开放)——局部函数请先用 lambda 绑定(val helper = lambda { ... })",
                    )
                }
            }
        }
    }

/** 绑定语句：声明/推断类型、别名/mark 约束，定义符号并登记未处理 Result。 */
internal fun Check.bindStmt(stmt: BindStmt) {
    // 元组解构:目标必须是元组 struct,逐位定义元素符号("_" 跳过)。
    if (stmt.names != null) {
        val declaredTy = stmt.type?.let { resolveType(it) }
        val valueTy = expr(stmt.value, expected = declaredTy)
        val ty = declaredTy ?: valueTy
        if (ty !is SemaType.Struct || !Tuples.isTupleName(ty.name)) {
            diagnostics.error(
                Category.Type, stmt.span,
                "元组解构的目标必须是元组类型(得到 ${TypeDisplay.type(ty)})",
            )
            return
        }
        val elems = Tuples.elements(ty.name) ?: return
        if (stmt.names.size != elems.size) {
            diagnostics.error(
                Category.Type, stmt.span,
                "元组解构的位数(${stmt.names.size})与元组元数(${elems.size})不一致",
            )
            return
        }
        stmt.tupleOf = ty.name
        val tupExpr = unwrapGroup(stmt.value) as? TupleExpr
        val fieldSrc = exprFieldDomains[stmt.value]
        stmt.names.forEachIndexed { i, pos ->
            bindPattern(pos, elems[i], stmt.kind)
            if (pos is Pattern.Name && pos.resolvedVariant == null && pos.inner == null) {
                scopes.last()[pos.name]?.let { sym ->
                    val elExpr = tupExpr?.elements?.getOrNull(i)?.expr
                    val elDom = elExpr?.let { exprDomains[it] } ?: fieldSrc?.get("v${i + 1}")
                    updateSymbolDomain(sym, elDom, mutated = false)
                    elExpr?.let { e ->
                        updateSymbolFields(sym, exprFieldDomains[e], mutated = false)
                        updateSymbolPayload(sym, exprPayloads[e], mutated = false)
                    }
                }
            }
        }
        return
    }
    val declaredTy = stmt.type?.let {
        // 标注里手写 T or E:RES-001 可调(Error 维持拦截)。放行后等同 Result[T, E] 标注
        // (`val x: i32 or Err = (f(1) or f(2)) as Result`),未使用仍由 Result 规则点名。
        if (it is OrType) reportDiag(
            Diag.OrBindType, it.span,
            "val/var 绑定手动标注了 T or E 类型——T or E 只能用于函数返回位置;存储结果请使用 Result[T, E]," +
                "或让 or 处理链继续向右传播(--lint or-bind-type=warning|ignore 放行)",
        )
        resolveType(it, bindPosition = true)
    }
    val valueTy = expr(stmt.value, expected = declaredTy)
    val ty = declaredTy ?: valueTy
    validatePhaseBinding(ty, stmt.span)
    expect(stmt.value.span, ty, valueTy)
    requireMarkVal(stmt.kind, ty, stmt.span)
    val symbol = LocalSymbol(stmt.name, ty, stmt.kind)
    stmt.symbol = symbol
    define(symbol, stmt.span)
    registerVarBinding(symbol)
    // 不可变别名 `val y = x` 共享规范键（双向同步细化）；其余绑定记录自身初值域 / 字段域 / 载荷域。
    recordValAlias(symbol, stmt.value)
    if (stmt.kind == BindKind.Val) {
        val u = unwrapGroup(stmt.value)
        val lam = when {
            u is LambdaExpr -> u
            u is CallExpr && (unwrapGroup(u.callee) as? NameExpr)?.symbol.let { it is BuiltinSymbol && it.name == "lambda" } ->
                u.args.singleOrNull()?.let(::unwrapGroup) as? LambdaExpr
            u is NameExpr -> (u.symbol as? LocalSymbol)?.let { valLambdaRef[aliasKey(it)] }
            else -> null
        }
        if (lam != null) valLambdaRef[aliasKey(symbol)] = lam
    }
    if (symbol !in valAliases) {
        updateSymbolDomain(symbol, exprDomains[stmt.value], mutated = false)
        updateSymbolFields(symbol, exprFieldDomains[stmt.value], mutated = false)
        updateSymbolPayload(symbol, exprPayloads[stmt.value], mutated = false)
    }
    stmt.valueRange = provenIntRangeOf(stmt.value)
    // 伪类型绑定登记待物化：后续接触具体类型时回写字面量与符号。
    if (ty is SemaType.PseudoInt) pendingInts[symbol] = stmt.value
    if (ty is SemaType.Or) unusedResults[symbol] = stmt.span
}

/** for 语句:range 形态(start..end)元素为 i32;for-in 形态元素取自数组/string。 */
/**
 * 表达式语句:Result 不能被丢弃;纯表达式作为语句、结果未被使用且无副作用时拒绝。
 * resultValue 为 true 时是块的末尾表达式,结果会被使用,两检都豁免。
 */
internal fun Check.exprStmt(
    stmt: ExprStmt,
    resultValue: Boolean,
    expected: SemaType?,
    // 函数体尾(非 Unit 返回):不当返回值的点名由 funBody 的出口覆盖统一发出,
    // 纯叶子的未使用点名抑制(避免同位双条);Result 丢弃/调用未使用等效果
    // 检查照常——它们是独立语义。
    suppressPureLeafUnused: Boolean = false,
) {
    val ty = expr(stmt.expr, expected = expected)
    if (ty is SemaType.Or && !resultValue) diagnostics.error(
        Category.Result, stmt.span, "不能丢弃 Result，请使用 or 处理或保存结果"
    )
    if (!resultValue) {
        when (stmt.expr) {
            is CallExpr -> checkUnusedCall(stmt.expr)
            is BinaryExpr -> diagnostics.error(
                Category.Effect, stmt.expr.span, "表达式结果未被使用：无副作用的操作不能作为语句"
            )
            else -> Unit
        }
        // 语句位 run 的值丢弃检查:块产出非 Unit 值被丢弃即冗余——绑定或删除。
        // (run 是立即求值的块,checkUnusedCall 的颜色启发式看不到块内效果,故在此裁决。)
        // 发散(never/VoidNever:块以 return/leave 收尾)没有值可丢弃,同 Unit 豁免。
        if (stmt.expr is CallExpr && ty != SemaType.Unit && ty != SemaType.Never &&
            ty !is SemaType.VoidNever && ty != SemaType.Error
        ) {
            val callee = (stmt.expr as CallExpr).callee as? NameExpr
            if ((callee?.symbol as? BuiltinSymbol)?.name == "run") {
                diagnostics.error(
                    Category.Effect, stmt.expr.span,
                    "run 块的值被丢弃——用 val 绑定该值或删除该 run 语句",
                )
            }
        }
        // 纯无副作用表达式的语句位:与 BinaryExpr 同例点名(顺带堵住伪类型
        // 未凝固泄漏到后端的通道——裸字面量语句此前直达 CoreVerifier 崩溃)。
        if (!suppressPureLeafUnused &&
            ty != SemaType.Unit && ty != SemaType.Never && ty != SemaType.Error && pureLeaf(stmt.expr)
        ) {
            diagnostics.error(
                Category.Effect, stmt.expr.span, "表达式结果未被使用：无副作用的操作不能作为语句"
            )
        }
    }
}

/** 无副作用的纯叶子表达式:字面量/名字/分组/一元与转换(内部递归到纯叶子才算)。
 *  只用于语句位未使用值点名;保守集合,漏判不产生误导。 */
private fun pureLeaf(e: StandardExpr): Boolean = when (e) {
    is IntLit, is FloatLit, is StringLit, is CharLit, is BoolLit, is TriboolLit -> true
    is NameExpr -> true
    is GroupExpr -> pureLeaf(e.inner)
    is UnaryMinus -> pureLeaf(e.inner)
    is NotExpr -> pureLeaf(e.inner)
    is CastExpr -> pureLeaf(e.inner)
    else -> false
}

/**
 * 值若是（剥括号后的）pinned 变量名则点名拒绝：pin 块内禁止把 pinned 变量
 * 经 return/leave 传出作用域（地址必须保持稳定）。
 */
internal fun Check.rejectPinnedEscape(value: StandardExpr?, span: Span, verb: String) {
    var n = value ?: return
    while (n is GroupExpr) n = n.inner
    if (n !is NameExpr) return
    val sym = lookupQuiet(n.name) ?: return
    if (sym in pinned) {
        diagnostics.error(
            Category.Alias, span,
            "pin 作用域内禁止${verb}'${n.name}'：地址必须保持稳定",
        )
    }
}

/** `x[]` 的 x 是否为 pin 作用域内的名字——pin 的指针视图解引用(与 nameExpr/lvalueType 把 pinned
 *  名字改写为 &T 的判据是同一条)。ffi 指针、view 视图等别的 &T 来源不在此列。 */
internal fun Check.isPinViewDeref(receiver: StandardExpr?): Boolean {
    val n = unwrapGroup(receiver ?: return false) as? NameExpr ?: return false
    // 写位的左值在到达各分支时尚未求值(名字的符号字段为空),与 rejectPinnedEscape 同样现场解析。
    val s = n.symbol ?: lookupQuiet(n.name) ?: return false
    return s in pinned && (s is LocalSymbol || s is ParamSymbol) &&
        s.type !is SemaType.Addr && s.type !is SemaType.Ptr
}

/** pin 解引用的写位有下降实现的标量类型(整体写 `x[] = e`)。 */
private fun pinViewScalar(t: SemaType): Boolean = t is SemaType.Bits || t == SemaType.Bool || t == SemaType.Char

/**
 * 经 pin 解引用的写位只支持标量整体写。`x[].f = e` 与 `x[][i] = e`(含复合赋值)此前在下降层
 * 崩溃(「字段接收者不是 struct」「数组视图必须是定长」):Check 放行后,它们被当成盒内值元素
 * 续写(`val t = x[]; t.f = e; x[] = t`),最后那步对 pin 指针的 struct 整体写出事。这里点名,
 * 不让它们走到下降层。
 */
internal fun Check.rejectPinViewWriteThrough(receiver: LValue?, span: Span): Boolean {
    val d = receiver as? DerefLValue ?: return false
    if (!isPinViewDeref(d.expr)) return false
    diagnostics.error(
        Category.Unimplemented, span,
        "暂不支持经 pin 解引用写字段或数组元素：pin 的解引用目前只支持标量整体写（x[] = e）与读出 struct",
    )
    return true
}

/** 经 pin 解引用整体替换非标量(`x[] = P#{…}`):编译通过但静默不生效,同样点名。 */
internal fun Check.rejectPinViewBulkWrite(lv: DerefLValue, recv: SemaType): Boolean {
    if (!isPinViewDeref(lv.expr) || recv !is SemaType.Ptr || pinViewScalar(recv.elem)) return false
    diagnostics.error(
        Category.Unimplemented, lv.span,
        "暂不支持经 pin 解引用整体替换 ${TypeDisplay.type(recv.elem)}：pin 的解引用目前只支持标量整体写与读出 struct",
    )
    return true
}

/** 纯调用作为语句:仅当是 act、ffi fun 或带 inout 参数(写回有副作用)时放行。 */
internal fun Check.checkUnusedCall(call: CallExpr) {
    val sym = when (val c = call.callee) {
        // 泛型调用会把 callee 改写为带合成 FunSymbol 的名字；优先复用该符号，
        // 避免再次走普通函数名录查找而把合法泛型调用误报为未定义名字。
        is NameExpr -> c.symbol ?: lookup(c.name, c.span)
        else -> null
    }
    when (sym) {
        is FunSymbol -> {
            // ffi 外部函数忽略返回值是合理的(C 语言惯例)
            if (sym.isFfi) Unit
            else if (sym.type.color != Color.Act && sym.paramKinds.none { it == BindKind.Inout }) {
                diagnostics.error(
                    Category.Effect, call.span, "函数调用结果未被使用：无副作用的操作不能作为语句"
                )
            }
        }

        is BuiltinSymbol -> {
            // run 路由豁免:颜色启发式看不到块内效果;语句位的冗余(值被丢弃)
            // 由 exprStmt 的值丢弃检查点名,这里不重复。
            if (sym.name == "run") Unit
            else if (sym.type.color != Color.Act) {
                diagnostics.error(
                    Category.Effect, call.span, "函数调用结果未被使用：无副作用的操作不能作为语句"
                )
            }
        }

        else -> Unit
    }
}

/** 并行赋值的逐位目标校验:可写性/val 门/pin/元素型匹配(值不重查——RHS 只求值一次)。 */
internal fun Check.checkParallelTarget(target: LValue, elemTy: SemaType) {
    when (target) {
        is NameLValue -> {
            val found = lookupScoped(target.name, target.span) ?: return
            val sym = found.first
            target.symbol = sym
            // 赋值目标位与读取位同律登记 lambda 捕获:lambda 内对外层
            // 绑定赋值(含穿透写)必须走捕获通道——var 绑定由 noteCapture
            // 点名拒绝(干净诊断),否则 CoreToLow 的"未知赋值目标"会 ICE。
            noteCapture(sym, found.second, target.span)
            when (sym) {
                is LocalSymbol -> if (sym.kind == BindKind.Val) {
                    reportDiag(Diag.ValRebind, target.span, "val 绑定不可重绑定")
                }

                is ParamSymbol -> if (sym.kind == BindKind.Val) {
                    reportDiag(Diag.ValRebind, target.span, "val 参数不可重绑定")
                }

                else -> diagnostics.error(Category.Alias, target.span, "不能赋值给 ${target.name}")
            }
            if (sym in pinned) {
                reportDiag(Diag.PinAssign, target.span, "pin 作用域内禁止对 pinned 变量赋值")
            }
            expect(target.span, sym.type, elemTy)
        }

        is FieldLValue -> {
            if (rejectIndexUnderTail(target)) return
            if (rejectPinViewWriteThrough(target.receiver, target.span)) return
            val recv = lvalueType(target.receiver) ?: return
            val fieldTy = fieldType(recv, target.field, target.span) ?: return
            if (!writable(target.receiver)) {
                reportDiag(Diag.ReadonlyWrite, target.span, "只读副本不能写字段")
            }
            expect(target.span, fieldTy, elemTy)
        }

        is IndexLValue -> {
            if (rejectIndexUnderTail(target)) return
            if (rejectPinViewWriteThrough(target.receiver, target.span)) return
            val recv = lvalueType(target.receiver) ?: return
            if (recv is SemaType.Ptr && recv.volatile) {
                val targetType = volatileIndexType(recv, target.index, target.span, target)
                expect(target.span, targetType, elemTy)
                return
            }
            if (writesThroughIdentity(target.receiver)) {
                requireActForIdentityWrite(target.span, "身份链数组下标", site = target)
            } else if (!writable(target.receiver)) {
                reportDiag(Diag.ReadonlyWrite, target.span, "只读副本不能写下标")
            }
            expect(target.index.span, SemaType.I32, expr(target.index, expected = SemaType.I32))
            if (recv is SemaType.Array && recv.dynBound == null) {
                target.indexRange = provenIntRangeOf(target.index)
            }
            expect(target.span, elemType(recv), elemTy)
        }

        is TupleLValue -> diagnostics.error(Category.Type, target.span, "并行赋值的目标位不能再是元组")

        is DerefLValue -> diagnostics.error(
            Category.Unimplemented, target.span, "指针解引用赋值第一版未实现(mut[T] 盒除外)",
        )
    }
}

/** 目标链是否含下标环(下标取出的元素是临时值)。 */
private fun hasIndexLink(lv: LValue): Boolean = when (lv) {
    is IndexLValue -> true
    is FieldLValue -> hasIndexLink(lv.receiver)
    else -> false
}

/**
 * 目标链是否根于解引用读位(mut 盒的 `box[]`)。在「只读副本」拒绝点使用时
 * 接收者类型已非空(ptr 解引用读位定型为 null、调用点早已返回),故解引用
 * 根必是 mut 盒——用于给拒绝诊断追加盒写回指引(docs/pointer-safety.md §6)。
 */
private fun hasDerefRoot(lv: LValue): Boolean = when (lv) {
    is DerefLValue -> true
    is FieldLValue -> hasDerefRoot(lv.receiver)
    is IndexLValue -> hasDerefRoot(lv.receiver)
    else -> false
}

/**
 * 赋值目标的 v1 边界:下标只能在链的最外层(x[i] = e)。下标取出的元素是
 * 临时值,续写它的字段或下标(x[i].f = e、x[i][j] = e)的写回通道未实施
 * (下降按绑定槽/字段槽定址,接收者是下标表达式即内部错误)——点名并给出
 * 改写方式。与 Map 写下标的"嵌套容器暂不支持"同一条边界。
 */
internal fun Check.rejectIndexUnderTail(lv: LValue): Boolean {
    val inner = when (lv) {
        is FieldLValue -> lv.receiver
        is IndexLValue -> lv.receiver
        else -> return false
    }
    if (!hasIndexLink(inner)) return false
    diagnostics.error(
        Category.Unimplemented, lv.span,
        "下标取出的元素不能再续写字段/下标(嵌套元素写第一版未实现):先把元素绑定到局部变量,改完再整体写回 x[i] = e",
    )
    return true
}

internal fun Check.assign(stmt: AssignStmt) {
    if (stmt.splitCompoundOp) {
        diagnostics.error(Category.Syntax, stmt.span, "复合赋值运算符与 = 必须紧邻，不能用空白或注释拆开")
        return
    }
    // 赋值目标根绑定记为"被写"(var-never-written 警告的豁免依据;复合赋值改写前标记)。
    markLValueWritten(stmt.target)
    // 复合赋值 x op= e:就地展开为 x = x op e(读-改-写)。
    // Atomic 在类型确定后仍按原运算符拒绝普通读改写，不能经展开绕过 RMW。
    val compoundOp = stmt.op
    // 下标位防双求值:目标链上的下标表达式必须是纯的(无调用)。
    if (stmt.op != null) {
        if (stmt.op == BinOp.Select) {
            diagnostics.error(Category.Syntax, stmt.span, "选择/聚合运算符 ~> 不支持复合赋值")
            return
        }
        if (!compoundIndexesPure(stmt.target)) {
            diagnostics.error(
                Category.Alias, stmt.span,
                "复合赋值的下标含调用(读与写各求值一次):请先把下标绑定到名字",
            )
        }
        stmt.value = BinaryExpr(stmt.op!!, lvalueAsExpr(stmt.target), stmt.value, stmt.value.span)
        stmt.op = null
    }
    when (val t = stmt.target) {
        is TupleLValue -> {
            // 并行赋值:(t1, ..., tN) = e / op= e——复合形态已在上方展开,RHS 求值一次后逐位写。
            val vt = expr(stmt.value)
            val elems = (vt as? SemaType.Struct)?.name?.let { Tuples.elements(it) }
            if (elems == null) {
                diagnostics.error(
                    Category.Type, stmt.span,
                    "并行赋值的目标必须是元组(得到 ${TypeDisplay.type(vt)})",
                )
                return
            }
            if (t.targets.size != elems.size) {
                diagnostics.error(
                    Category.Type, stmt.span,
                    "并行赋值的位数(${t.targets.size})与元组元数(${elems.size})不一致",
                )
                return
            }
            val tupExpr = unwrapGroup(stmt.value) as? TupleExpr
            val fieldSrc = exprFieldDomains[stmt.value]
            t.targets.forEachIndexed { i, target ->
                checkParallelTarget(target, elems[i])
                if (target is NameLValue) {
                    target.symbol?.let { sym ->
                        val elExpr = tupExpr?.elements?.getOrNull(i)?.expr
                        val elDom = elExpr?.let { exprDomains[it] } ?: fieldSrc?.get("v${i + 1}")
                        updateSymbolDomain(sym, elDom, mutated = true)
                        updateSymbolFields(sym, elExpr?.let { exprFieldDomains[it] }, mutated = false)
                        updateSymbolPayload(sym, elExpr?.let { exprPayloads[it] }, mutated = false)
                    }
                } else if (target is FieldLValue) {
                    var root: LValue = target.receiver
                    while (root is FieldLValue) root = root.receiver
                    (root as? NameLValue)?.symbol?.let(::invalidateSymbolFlow)
                }
            }
        }

        is NameLValue -> {
            val found = lookupScoped(t.name, t.span) ?: return
            val sym = found.first
            t.symbol = sym
            // 赋值目标位与读取位同律登记 lambda 捕获:lambda 内对外层
            // 绑定赋值必须走捕获通道——var 绑定由 noteCapture 点名拒绝
            // (干净诊断),否则 CoreToLow 的"未知赋值目标"会 ICE。
            noteCapture(sym, found.second, t.span)
            // pin 作用域内禁止对 pinned 变量赋值
            if (sym in pinned) {
                diagnostics.error(
                    Category.Alias, t.span,
                    "pin 作用域内禁止对 '${t.name}' 赋值：地址必须保持稳定"
                )
                return
            }
            when (sym) {
                is LocalSymbol -> if (sym.kind == BindKind.Val) {
                    reportDiag(
                        Diag.ValRebind, t.span, "val 绑定不可重绑定"
                    )
                }

                is ParamSymbol -> if (sym.kind == BindKind.Val) {
                    reportDiag(
                        Diag.ValRebind, t.span, "val 参数不可重绑定"
                    )
                }

                else -> diagnostics.error(Category.Alias, t.span, "不能赋值给 ${t.name}")
            }
            var valueTy = expr(stmt.value, expected = sym.type)
            // 目标自身是待物化伪值:赋值让值不再可折叠,按右值梯子即刻凝固。
            if (sym.type is SemaType.PseudoInt) {
                valueTy = settlePseudo(valueTy) { t -> materializeExpr(stmt.value, t) }
                materializeSymbol(sym, valueTy as? SemaType.Bits ?: SemaType.I32)
            }
            if (sym is LocalSymbol && sym.type is SemaType.Or) {
                unusedResults.remove(sym)?.let { diagnostics.error(Category.Result, it, "不能覆盖未使用的 Result") }
                unusedResults[sym] = stmt.span
            }
            expect(stmt.value.span, sym.type, valueTy)
            stmt.valueRange = provenIntRangeOf(stmt.value)
            updateSymbolDomain(sym, exprDomains[stmt.value], mutated = true)
            updateSymbolFields(sym, exprFieldDomains[stmt.value], mutated = false)
            updateSymbolPayload(sym, exprPayloads[stmt.value], mutated = false)
        }

        is FieldLValue -> {
            if (rejectIndexUnderTail(t)) return
            if (rejectPinViewWriteThrough(t.receiver, t.span)) return
            val recv = lvalueType(t.receiver) ?: return
            val fieldTy = fieldType(recv, t.field, t.span) ?: return
            if (identityType(recv)) {
                // 身份 struct 的内部写入:绑定种类无关(val 只是冻结名字),
                // 但写入是外部可见的副作用——act 门。
                requireActForIdentityWrite(t.span, "${TypeDisplay.type(recv)}.${t.field}", site = t)
                expect(stmt.value.span, fieldTy, expr(stmt.value, expected = fieldTy))
                return
            }
            if (!writable(t.receiver)) {
                if (hasDerefRoot(t.receiver) && stmt.target !is DerefLValue) {
                    // 盒内值元素续写(路线 A,读改写下降):box[].x = e 由 Desugar
                    // 降为 val t = box[]; t.x = e; box[] = t——语义与整槽替换同构。
                    stmt.readModifyWrite = true
                } else {
                    val hint = if (hasDerefRoot(t.receiver)) "(盒内值元素续写):先把盒值绑定到局部变量,改完再整体写回 box[] = b" else ""
                    reportDiag(Diag.ReadonlyWrite, t.span, "只读副本不能写字段$hint")
                }
            }
            expect(stmt.value.span, fieldTy, expr(stmt.value, expected = fieldTy))
            if (t.receiver is NameLValue) {
                t.receiver.symbol?.let { sym ->
                    updateOneFieldDomain(sym, t.field, fieldTy, exprDomains[stmt.value])
                }
            } else {
                var root: LValue = t.receiver
                while (root is FieldLValue) root = root.receiver
                (root as? NameLValue)?.symbol?.let(::invalidateSymbolFlow)
            }
        }

        is IndexLValue -> {
            if (rejectIndexUnderTail(t)) return
            if (rejectPinViewWriteThrough(t.receiver, t.span)) return
            val recv = lvalueType(t.receiver) ?: return
            when (recv) {
                is SemaType.Ptr if recv.volatile -> {
                    val targetType = volatileIndexType(recv, t.index, t.span, t)
                    expect(stmt.value.span, targetType, expr(stmt.value, expected = targetType))
                    return
                }

                is SemaType.Ptr -> {
                    // 括号律写位:&[T, N] 数组视图选一 / [T] 单元素 p[0] ≡ p[];FFI 域原位写。
                    requireActForPtrWrite(t.span, t)
                    if (recv.elem !is SemaType.Array) {
                        val lit = (t.index as? IntLit)?.value?.toInt()
                        if (lit != 0) {
                            diagnostics.error(
                                Category.Type, t.span,
                                "单元素指针 [${TypeDisplay.type(recv.elem)}] 只接受 [0](≡ x[])",
                            )
                            return
                        }
                        expect(t.index.span, SemaType.I32, expr(t.index, expected = SemaType.I32))
                        expect(stmt.value.span, recv.elem, expr(stmt.value, expected = recv.elem))
                        return
                    }
                    val arr = recv.elem as SemaType.Array
                    if (arr.dynBound != null) {
                        // 动态界视图写位:可证明越界编译期点名,其余运行期 trap。
                        checkDynViewIndex(arr, t.index, t.span)
                    } else if (arr.size == null) {
                        diagnostics.error(
                            Category.Type, t.span,
                            "指针下标赋值的目标必须是定长数组视图 &[T, N]",
                        )
                        return
                    }
                    if (arr.elem.isObjType) {
                        diagnostics.error(
                            Category.Type, t.span,
                            "FFI 数组视图暂只支持标量元素(对象元素的视图待后续)",
                        )
                        return
                    }
                    expect(t.index.span, SemaType.I32, expr(t.index, expected = SemaType.I32))
                    expect(stmt.value.span, arr.elem, expr(stmt.value, expected = arr.elem))
                    return
                }

                is SemaType.Mut -> {
                    // 盒内数组按位写:身份域原位,别名可见 → act 门。
                    val arr = recv.elem as? SemaType.Array
                    if (arr == null) {
                        diagnostics.error(
                            Category.Type, t.span,
                            "mut[${TypeDisplay.type(recv.elem)}] 盒是单槽句柄,按位写需要盒内是数组(直接用 x[] = v)",
                        )
                        return
                    }
                    requireActForIdentityWrite(t.span, "身份链数组下标", site = t)
                    expect(t.index.span, SemaType.I32, expr(t.index, expected = SemaType.I32))
                    if (arr.dynBound == null) t.indexRange = provenIntRangeOf(t.index)
                    expect(stmt.value.span, arr.elem, expr(stmt.value, expected = arr.elem))
                    return
                }

                is SemaType.Map -> {
                    // Map 写下标:插入或覆盖(COW)。v1 仅局部绑定根(嵌套容器暂不支持)。
                    if (t.receiver !is NameLValue) {
                        diagnostics.error(
                            Category.Unimplemented, t.span,
                            "容器下标赋值的目标必须是局部绑定(嵌套容器暂不支持)",
                        )
                        return
                    }
                    if (!writable(t.receiver)) {
                        if (hasDerefRoot(t.receiver) && stmt.target !is DerefLValue) {
                            // 盒内值元素续写(路线 A,读改写下降):box[].arr[0] = e 由 Desugar 下降。
                            stmt.readModifyWrite = true
                        } else {
                            reportDiag(Diag.ReadonlyWrite, t.span, "只读副本不能写下标")
                        }
                    }
                    expect(t.index.span, recv.key, expr(t.index, expected = recv.key))
                    expect(stmt.value.span, recv.value, expr(stmt.value, expected = recv.value))
                    return
                }

                SemaType.Str -> {
                    expr(t.index)
                    expr(stmt.value, expected = SemaType.Char)
                    diagnostics.error(Category.Char, t.span, "string 不支持下标赋值；请用 bytes() 取副本修改")
                    return
                }

                !is SemaType.Array -> {
                    expr(t.index)
                    diagnostics.error(Category.Type, t.span, "只能对数组或 Map 下标赋值")
                    return
                }

                else -> {}
            }
            if (writesThroughIdentity(t.receiver)) {
                // 经身份对象的下标写:绑定种类无关,act 门。
                requireActForIdentityWrite(t.span, "身份链数组下标", site = t)
            } else if (!writable(t.receiver)) {
                if (hasDerefRoot(t.receiver) && stmt.target !is DerefLValue) {
                    // 盒内值元素续写(路线 A):box[].arr[0] = e 由 Desugar 读改写下降。
                    stmt.readModifyWrite = true
                } else {
                    val hint = if (hasDerefRoot(t.receiver)) "(盒内值元素续写):先把盒值绑定到局部变量,改完再整体写回 box[] = b" else ""
                    reportDiag(Diag.ReadonlyWrite, t.span, "只读副本不能写下标$hint")
                }
            }
            expect(t.index.span, SemaType.I32, expr(t.index, expected = SemaType.I32))
            if (recv is SemaType.Array && recv.dynBound == null) {
                t.indexRange = provenIntRangeOf(t.index)
            }
            expect(stmt.value.span, elemType(recv), expr(stmt.value, expected = elemType(recv)))
        }

        is DerefLValue -> {
            val recv = expr(t.expr)
            if (recv is SemaType.Mut) {
                // 身份盒写穿:x[] = e 改单槽,身份不变;局部盒放行(不逃逸即纯),
                // 共享盒 act 门。
                requireActForIdentityWrite(
                    t.span, "mut[${TypeDisplay.type(recv.elem)}][]",
                    localBox = recv.local,
                    site = t,
                )
                expect(stmt.value.span, recv.elem, expr(stmt.value, expected = recv.elem))
            } else if (recv is SemaType.Ptr) {
                if (rejectPinViewBulkWrite(t, recv)) return
                if (recv.atomic) {
                    if (compoundOp != null) {
                        diagnostics.error(
                            Category.Type, t.span,
                            "Atomic[T] 不使用普通复合赋值；加减请用 fetch_add/fetch_sub，其他读改写请拆成显式语句",
                        )
                        expr((stmt.value as BinaryExpr).right)
                        return
                    }
                    noteActEffect(
                        t.span,
                        "fun 不能执行 Atomic store（原子访问具有实际访问与同步效果）",
                        kind = StatementEffectKind.AtomicWrite,
                        atomicPlace = atomicPlaceKey(t.expr),
                        site = t,
                    )
                    expect(stmt.value.span, recv.elem, expr(stmt.value, expected = recv.elem))
                    return
                }
                // 括号律写位:FFI/Volatile 指针域原位写,共享可变 → act 门。
                if (recv.volatile) requireActForVolatileAccess(t.span, "写入", t)
                else requireActForPtrWrite(t.span, t)
                if (recv.elem is SemaType.Array) {
                    if (recv.volatile) requireRawmem(t.span, "Volatile 整块定长内存写入")
                    // &[T, N] 整数组写:值按边界拷贝出去;对象元素视图拒绝(与选一一致)。
                    val arr = recv.elem as SemaType.Array
                    if (arr.elem.isObjType) {
                        diagnostics.error(
                            Category.Type, t.span,
                            "FFI 数组视图暂只支持标量元素(对象元素的视图待后续)",
                        )
                        return
                    }
                    expect(stmt.value.span, recv.elem, expr(stmt.value, expected = recv.elem))
                } else {
                    expect(stmt.value.span, recv.elem, expr(stmt.value, expected = recv.elem))
                }
            } else {
                diagnostics.error(Category.Type, t.span, "x[] = v 的目标必须是指针 &T 或 mut[T] 盒")
            }
        }
    }
    fun root(lv: LValue): NameLValue? = when (lv) {
        is NameLValue -> lv
        is FieldLValue -> root(lv.receiver)
        is IndexLValue -> root(lv.receiver)
        else -> null
    }
    root(stmt.target)?.symbol?.let { symbol -> argumentAccess.forEach { it.writes.add(symbol) } }
}

/** 经身份对象的写:根绑定是身份类型(mut[T]/identity struct),或经 mut[T] 写穿。 */
internal fun Check.writesThroughIdentity(lv: LValue): Boolean = when (lv) {
    is DerefLValue -> true
    is IndexLValue -> writesThroughIdentity(lv.receiver)
    is FieldLValue -> identityType(lvalueType(lv.receiver))
    is NameLValue -> identityType(lv.symbol?.type)
    is TupleLValue -> lv.targets.any { writesThroughIdentity(it) }
}

/**
 * 标记左值根绑定为"被写":var 绑定只要有任一写路径(整体赋值/字段/下标/解引用写回)
 * 即豁免 var-never-written 警告。按身份记录,shadow 同名互不影响。
 */
internal fun Check.markLValueWritten(lv: LValue) {
    when (lv) {
        is NameLValue -> (lv.symbol ?: lookup(lv.name, lv.span))?.let { writtenSymbols += it }
        is FieldLValue -> markLValueWritten(lv.receiver)
        is IndexLValue -> markLValueWritten(lv.receiver)
        is TupleLValue -> lv.targets.forEach { markLValueWritten(it) }
        is DerefLValue -> markExprRootWritten(lv.expr)
    }
}

/** 解引用写目标的根名(剥括号后是名字则记写)。 */
private fun Check.markExprRootWritten(e: StandardExpr) {
    var n = e
    while (n is GroupExpr) n = n.inner
    if (n is NameExpr) (n.symbol ?: lookup(n.name, n.span))?.let { writtenSymbols += it }
}

/** 复合赋值的读侧重构:左值链回构为表达式(名字/字段/下标/解引用)。 */
internal fun lvalueAsExpr(lv: LValue): StandardExpr = when (lv) {
    is NameLValue -> NameExpr(lv.name, lv.span).also { it.symbol = lv.symbol }
    is FieldLValue -> FieldExpr(lvalueAsExpr(lv.receiver), lv.field, lv.span)
    is IndexLValue -> IndexExpr(lvalueAsExpr(lv.receiver), lv.index, lv.span)
    is DerefLValue -> DerefExpr(lv.expr, lv.span)
    is TupleLValue -> TupleExpr(null, lv.targets.map { TupleFieldExpr(null, lvalueAsExpr(it)) }, lv.span)
}

/** 目标链上的下标表达式全部纯(无调用):复合赋值读/写各求值一次的防双求值门。 */
internal fun Check.compoundIndexesPure(lv: LValue): Boolean = when (lv) {
    is NameLValue -> true
    is FieldLValue -> compoundIndexesPure(lv.receiver)
    is IndexLValue -> compoundIndexesPure(lv.receiver) && exprHasNoCall(lv.index)
    is DerefLValue -> true
    is TupleLValue -> lv.targets.all { compoundIndexesPure(it) }
}

/** 表达式里不含任何调用(保守:fun 纯也不放行,教导先绑定下标)。 */
internal fun exprHasNoCall(e: StandardExpr): Boolean = when (e) {
    is NameExpr, is IntLit, is FloatLit, is StringLit, is CharLit, is BoolLit, is TriboolLit -> true
    is GroupExpr -> exprHasNoCall(e.inner)
    is BinaryExpr -> exprHasNoCall(e.left) && exprHasNoCall(e.right)
    is UnaryMinus -> exprHasNoCall(e.inner)
    is NotExpr -> exprHasNoCall(e.inner)
    is FieldExpr -> exprHasNoCall(e.receiver)
    is IndexExpr -> exprHasNoCall(e.receiver) && exprHasNoCall(e.index)
    is DerefExpr -> exprHasNoCall(e.receiver)
    is CallExpr -> false
    else -> false
}

internal fun Check.writable(lv: LValue): Boolean = when (lv) {
    is NameLValue -> {
        val sym = lookup(lv.name, lv.span)
        lv.symbol = sym
        when (sym) {
            is LocalSymbol -> sym.kind != BindKind.Val
            is ParamSymbol -> sym.kind != BindKind.Val
            else -> false
        }
    }

    is FieldLValue -> writable(lv.receiver)
    is IndexLValue -> writable(lv.receiver)
    else -> false
}

internal fun Check.lvalueType(lv: LValue): SemaType? = when (lv) {
    is NameLValue -> {
        // 同 assign 的 NameLValue:写位(下标/字段接收者)也登记捕获,
        // lambda 内对外层绑定的穿透写走同一拒绝通道。
        val found = lookupScoped(lv.name, lv.span)
        val sym = found?.first
        if (found != null) noteCapture(sym!!, found.second, lv.span)
        lv.symbol = sym
        // pin 改写与 nameExpr 同律:pin 作用域内本地绑定视为 [T](稳定地址)。
        if (sym != null && sym in pinned && (sym is LocalSymbol || sym is ParamSymbol) &&
            sym.type !is SemaType.Addr && sym.type !is SemaType.Ptr
        ) {
            SemaType.Ptr(sym.type)
        } else {
            sym?.type
        }
    }

    is FieldLValue -> lvalueType(lv.receiver)?.let { fieldType(it, lv.field, lv.span) }
    is IndexLValue -> {
        val recv = lvalueType(lv.receiver)
        val ptrArr = (recv as? SemaType.Ptr)?.elem as? SemaType.Array
        if (recv is SemaType.Map) {
            expr(lv.index)
            recv.value
        } else if ((recv as? SemaType.Mut)?.elem is SemaType.Array) {
            expr(lv.index)
            (recv.elem as SemaType.Array).elem
        } else if (ptrArr != null) {
            expr(lv.index)
            ptrArr.elem
        } else if (recv is SemaType.Ptr) {
            expr(lv.index)
            recv.elem
        } else if (recv !is SemaType.Array && recv != SemaType.Str) {
            diagnostics.error(Category.Type, lv.span, "只能对 [i32]、string 或 Map 取下标")
            null
        } else {
            expr(lv.index)
            elemType(recv)
        }
    }

    is DerefLValue -> (expr(lv.expr) as? SemaType.Mut)?.elem

    else -> {
        diagnostics.error(Category.Unimplemented, lv.span, "该左值第一版未实现")
        null
    }
}

internal fun Check.mergeLambdaExit(ctx: LambdaCtx, span: Span, ty: SemaType, valueExpr: StandardExpr? = null) {
    // never 出口(return/fail 等发散尾)不进返回类型合并;全部出口皆发散时
    // retType 保持 null,按 Unit 出口补齐的路径由 blockAlwaysExits 排除。
    if (ty == SemaType.Error || ty == SemaType.Never || ty is SemaType.VoidNever) return
    // 出口值经由立即处理型值(未收束的 or 链等):lambda 的调用结果须就地处理。
    if (valueExpr != null && tailIsImmediate(valueExpr)) ctx.retImmediate = true
    val old = ctx.retType
    if (old == null || old == SemaType.Error) {
        ctx.retType = ty
    } else if (old != ty) {
        diagnostics.error(Category.Type, span, "lambda 所有出口的类型必须一致：$old 与 $ty")
    }
    if (!ctx.retDomainUnknown) {
        val d = valueExpr?.let { exprDomains[it] }
        if (d == null) ctx.retDomainUnknown = true
        else ctx.retDomain = union(ctx.retDomain!!, d)
    }
}
