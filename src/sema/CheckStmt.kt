package lumos.sema

/**
 * 语句层检查：语句分派([stmt])与各形态；赋值目标可写性与类型;
 * lambda 退出的类型合并。类壳与相位驱动见 Check.kt。
 */

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Span

internal fun Check.enterLoop(span: Span, label: String?) {
    if (label != null && label in loopLabels) {
        diagnostics.error(Category.Syntax, span, "标签 $label 已在当前作用域内")
    }
    loopLabels.addLast(label)
    loopDepth++
}

internal fun Check.exitLoop() {
    loopLabels.removeLast()
    loopDepth--
}

/** break / continue 的标签检查：无标签要求处于循环内，有标签要求能解析到外层循环。 */
internal fun Check.checkJump(span: Span, keyword: String, label: String?) {
    if (label == null) {
        if (loopDepth == 0) diagnostics.error(Category.Syntax, span, "$keyword 只能用在循环里")
        return
    }
    if (label !in loopLabels) {
        diagnostics.error(Category.Syntax, span, "找不到可跳转的循环标签 $label（$keyword）")
    }
}

internal fun Check.stmt(stmt: Stmt, resultValue: Boolean = false, expected: SemaType? = null) {
    when (stmt) {
        is BindStmt -> bindStmt(stmt)
        is AssignStmt -> assign(stmt)

        is IfStmt -> {
            expect(stmt.cond.span, SemaType.Bool, expr(stmt.cond))
            block(stmt.thenBlock)
            stmt.elseBlock?.let { block(it) }
        }

        is WhileStmt -> {
            expect(stmt.cond.span, SemaType.Bool, expr(stmt.cond))
            enterLoop(stmt.span, stmt.label)
            block(stmt.body)
            exitLoop()
        }

        is ForStmt -> forStmt(stmt)
        is ReturnStmt -> returnStmt(stmt)
        is LeaveStmt -> leaveStmt(stmt)
        is BreakStmt -> checkJump(stmt.span, "break", stmt.label)
        is ContinueStmt -> checkJump(stmt.span, "continue", stmt.label)
        is ExprStmt -> exprStmt(stmt, resultValue, expected)
        is PinStmt -> pinStmt(stmt)
        is WithEnvStmt -> withEnvStmt(stmt)
        is UnsupportedStmt -> diagnostics.error(Category.Unimplemented, stmt.span, stmt.reason)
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
        stmt.names.forEachIndexed { i, pos -> bindPattern(pos, elems[i], stmt.kind) }
        return
    }
    val declaredTy = stmt.type?.let { resolveType(it) }
    val valueTy = expr(stmt.value, expected = declaredTy)
    val ty = declaredTy ?: valueTy
    expect(stmt.value.span, ty, valueTy)
    requireMarkVal(stmt.kind, ty, stmt.span)
    val symbol = LocalSymbol(stmt.name, ty, stmt.kind)
    define(symbol, stmt.span)
    registerVarBinding(symbol)
    // 伪类型绑定登记待物化：后续接触具体类型时回写字面量与符号。
    if (ty is SemaType.PseudoInt) pendingInts[symbol] = stmt.value
    if (ty is SemaType.Or) unusedResults[symbol] = stmt.span
}

/** for 语句:range 形态(start..end)元素为 i32;for-in 形态元素取自数组/string。 */
internal fun Check.forStmt(stmt: ForStmt) {
    val elemTy = if (stmt.end != null) {
        expect(stmt.start.span, SemaType.I32, expr(stmt.start, expected = SemaType.I32))
        expect(stmt.end.span, SemaType.I32, expr(stmt.end, expected = SemaType.I32))
        SemaType.I32
    } else {
        val t = expr(stmt.start)
        if (t !is SemaType.Array && t != SemaType.Str) {
            diagnostics.error(Category.Type, stmt.start.span, "for-in 只支持数组或 string")
        }
        elemType(t)
    }
    push()
    define(LocalSymbol(stmt.name, elemTy, BindKind.Var), stmt.span)
    enterLoop(stmt.span, stmt.label)
    block(stmt.body)
    exitLoop()
    pop()
}

/** return 语句:标签校验、值对齐返回类型,并把 lambda 上下文标记为有非局部返回。 */
internal fun Check.returnStmt(stmt: ReturnStmt) {
    if (stmt.label != null && stmt.label != currentFun?.name) {
        diagnostics.error(
            Category.Syntax, stmt.span,
            "return@${stmt.label} 只能指向当前具名函数（跨具名函数暂不支持）",
        )
    }
    // pin 作用域内禁止返回 pinned 变量
    rejectPinnedEscape(stmt.value, stmt.span, "返回 ")
    // Or 返回函数的 return x 即 Ok(x)。期望仍穿完整 Or(Result 构造需要上下文),
    // 整型伪值在此后置沉淀:按 ok 侧物化。
    var ty = stmt.value?.let { expr(it, expected = currentReturn) } ?: SemaType.Unit
    if (ty is SemaType.FfiStruct) {
        // ffi struct 值是帧内存指针,不能跨函数边界返回(v1);C 结构返回经 ffi fun 物化。
        diagnostics.error(
            Category.Unimplemented, stmt.span,
            "ffi struct 值不能作为普通函数返回值（值是帧内存指针）；请经由 C 接口或 Addr/指针传递",
        )
    }
    ty = settlePseudo(ty) { t ->
        val ok = (currentReturn as? SemaType.Or)?.ok as? SemaType.Bits
        val target = ok ?: t
        stmt.value?.let { materializeExpr(it, target) }
    }
    if (ty is SemaType.Bits && currentReturn is SemaType.Or) ty = currentReturn
    expectReturn(stmt.span, ty)
    lambdaCtxs.lastOrNull()?.let { ctx ->
        ctx.hasReturn = true
        ctx.expr.returnTarget = currentFun
    }
}

/** leave 语句:定位目标 lambda 上下文,跨层退出时标记沿途帧,合并退出类型。 */
internal fun Check.leaveStmt(stmt: LeaveStmt) {
    val explicit = stmt.label?.let { name -> lambdaCtxs.lastOrNull { it.label == name } }
    if (stmt.label != null && explicit == null) {
        diagnostics.error(Category.Syntax, stmt.span, "找不到可跳转的 lambda 标签 ${stmt.label}（leave）")
        stmt.value?.let { expr(it) }
        return
    }
    val ctx = explicit ?: lambdaCtxs.lastOrNull()
    if (ctx == null) {
        diagnostics.error(Category.Syntax, stmt.span, "leave 只能用在 lambda 里")
        stmt.value?.let { expr(it) }
        return
    }
    // pin 作用域内禁止经非局部退出把 pinned 变量带出作用域
    rejectPinnedEscape(stmt.value, stmt.span, "经 leave 传出 ")
    if (ctx !== lambdaCtxs.last()) {
        // 跨 lambda 退出：当前 lambda 到目标 lambda（不含目标）之间的 lambda
        // 都会把控制流经目标帧带走，因此都不得逃逸（目标帧须存活）。
        for (i in lambdaCtxs.size - 1 downTo 0) {
            if (lambdaCtxs[i] === ctx) break
            lambdaCtxs[i].expr.hasLambdaExit = true
        }
    }
    var ty = stmt.value?.let { expr(it) } ?: SemaType.Unit
    // 伪类型退出值按梯子凝固(合并类型里不能携带伪类型)。
    ty = settlePseudo(ty) { t -> stmt.value?.let { materializeExpr(it, t) } }
    mergeLambdaExit(ctx, stmt.span, ty)
}

/**
 * 表达式语句:Result 不能被丢弃;纯表达式作为语句、结果未被使用且无副作用时拒绝。
 * resultValue 为 true 时是块的末尾表达式,结果会被使用,两检都豁免。
 */
internal fun Check.exprStmt(stmt: ExprStmt, resultValue: Boolean, expected: SemaType?) {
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
        if (stmt.expr is CallExpr && ty != SemaType.Unit && ty != SemaType.Never && ty != SemaType.Error) {
            val callee = (stmt.expr as CallExpr).callee as? NameExpr
            if ((callee?.symbol as? BuiltinSymbol)?.name == "run") {
                diagnostics.error(
                    Category.Effect, stmt.expr.span,
                    "run 块的值被丢弃——用 val 绑定该值或删除该 run 语句",
                )
            }
        }
    }
}

/** `with pin x { ... }`：x 在块内冻结，禁止 mut 赋值/移动/释放/传给 mut 函数/返回。 */
internal fun Check.pinStmt(stmt: PinStmt) {
    val sym = lookup(stmt.name, stmt.span) ?: return
    // 检查 x 是否可被 pin：只允许 val/var 绑定的本地变量或参数
    when (sym) {
        is LocalSymbol, is ParamSymbol -> Unit
        else -> {
            diagnostics.error(Category.Type, stmt.span, "只能 pin 本地变量或参数，实际：$sym")
            return
        }
    }
    // 进入 pin 作用域：标记 x 为 pinned，检查块体
    pinned += sym
    // pin 即取址(&x.field 可经指针写):保守记为"被写",豁免 var-never-written 误报
    writtenSymbols += sym
    block(stmt.body)
    pinned -= sym
}

/**
 * 值若是（剥括号后的）pinned 变量名则点名拒绝：pin 块内禁止把 pinned 变量
 * 经 return/leave 传出作用域（地址必须保持稳定）。
 */
private fun Check.rejectPinnedEscape(value: StandardExpr?, span: Span, verb: String) {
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

/** 纯调用作为语句:仅当是 act、ffi fun 或带非 val 参数( inout 有副作用)时放行。 */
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
            else if (sym.type.color != Color.Act && sym.paramKinds.all { it == BindKind.Val }) {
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
                    diagnostics.error(Category.Alias, target.span, "val 绑定不可重绑定")
                }

                is ParamSymbol -> if (sym.kind == BindKind.Val) {
                    diagnostics.error(Category.Alias, target.span, "val 参数不可重绑定")
                }

                else -> diagnostics.error(Category.Alias, target.span, "不能赋值给 ${target.name}")
            }
            if (sym in pinned) {
                diagnostics.error(Category.Alias, target.span, "pin 作用域内禁止对 pinned 变量赋值")
            }
            expect(target.span, sym.type, elemTy)
        }

        is FieldLValue -> {
            val recv = lvalueType(target.receiver) ?: return
            val fieldTy = fieldType(recv, target.field, target.span) ?: return
            if (!writable(target.receiver)) {
                diagnostics.error(Category.Alias, target.span, "只读副本不能写字段")
            }
            expect(target.span, fieldTy, elemTy)
        }

        is IndexLValue -> {
            val recv = lvalueType(target.receiver) ?: return
            if (writesThroughIdentity(target.receiver)) {
                requireActForIdentityWrite(target.span, "身份链数组下标")
            } else if (!writable(target.receiver)) {
                diagnostics.error(Category.Alias, target.span, "只读副本不能写下标")
            }
            expect(target.index.span, SemaType.I32, expr(target.index, expected = SemaType.I32))
            expect(target.span, elemType(recv), elemTy)
        }

        is TupleLValue -> diagnostics.error(Category.Type, target.span, "并行赋值的目标位不能再是元组")

        is DerefLValue -> diagnostics.error(
            Category.Unimplemented, target.span, "指针解引用赋值第一版未实现(mut[T] 盒除外)",
        )
    }
}

internal fun Check.assign(stmt: AssignStmt) {
    // 赋值目标根绑定记为"被写"(var-never-written 警告的豁免依据;复合赋值改写前标记)。
    markLValueWritten(stmt.target)
    // 复合赋值 x op= e:就地展开为 x = x op e(读-改-写)。
    // 下标位防双求值:目标链上的下标表达式必须是纯的(无调用)。
    if (stmt.op != null) {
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
            // 并行赋值:(t1, ..., tN) = e——RHS 求值一次(必须是元组),逐位写。
            if (stmt.op != null) {
                diagnostics.error(Category.Syntax, stmt.span, "并行赋值不支持复合形态")
                return
            }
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
            t.targets.forEachIndexed { i, target -> checkParallelTarget(target, elems[i]) }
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
                    diagnostics.error(
                        Category.Alias, t.span, "val 绑定不可重绑定"
                    )
                }

                is ParamSymbol -> if (sym.kind == BindKind.Val) {
                    diagnostics.error(
                        Category.Alias, t.span, "val 参数不可重绑定"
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
        }

        is FieldLValue -> {
            val recv = lvalueType(t.receiver) ?: return
            val fieldTy = fieldType(recv, t.field, t.span) ?: return
            if (identityType(recv)) {
                // 身份 struct 的内部写入:绑定种类无关(val 只是冻结名字),
                // 但写入是外部可见的副作用——act 门。
                requireActForIdentityWrite(t.span, "${TypeDisplay.type(recv)}.${t.field}")
                expect(stmt.value.span, fieldTy, expr(stmt.value, expected = fieldTy))
                return
            }
            if (!writable(t.receiver)) diagnostics.error(Category.Alias, t.span, "只读副本不能写字段")
            expect(stmt.value.span, fieldTy, expr(stmt.value, expected = fieldTy))
        }

        is IndexLValue -> {
            val recv = lvalueType(t.receiver) ?: return
            when (recv) {
                is SemaType.Ptr -> {
                    // 括号律写位:[[N]T] 数组视图选一 / [T] 单元素 p[0] ≡ p[];FFI 域原位写。
                    requireActForPtrWrite(t.span)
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
                            "指针下标赋值的目标必须是定长数组视图 [[N]T]",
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
                    requireActForIdentityWrite(t.span, "身份链数组下标")
                    expect(t.index.span, SemaType.I32, expr(t.index, expected = SemaType.I32))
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
                        diagnostics.error(Category.Alias, t.span, "只读副本不能写下标")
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
                requireActForIdentityWrite(t.span, "身份链数组下标")
            } else if (!writable(t.receiver)) {
                diagnostics.error(Category.Alias, t.span, "只读副本不能写下标")
            }
            expect(t.index.span, SemaType.I32, expr(t.index, expected = SemaType.I32))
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
                )
                expect(stmt.value.span, recv.elem, expr(stmt.value, expected = recv.elem))
            } else if (recv is SemaType.Ptr) {
                // 括号律写位:FFI 指针域原位写,共享可变 → act 门。
                requireActForPtrWrite(t.span)
                if (recv.elem is SemaType.Array) {
                    // [[N]T] 整数组写:值按边界拷贝出去;对象元素视图拒绝(与选一一致)。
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
                diagnostics.error(Category.Type, t.span, "x[] = v 的目标必须是指针 [T] 或 mut[T] 盒")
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
    is NameExpr, is IntLit, is FloatLit, is StringLit, is CharLit, is BoolLit -> true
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
            diagnostics.error(Category.Type, lv.span, "只能对 []i32、string 或 Map 取下标")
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

internal fun Check.mergeLambdaExit(ctx: LambdaCtx, span: Span, ty: SemaType) {
    // never 出口(return/fail 等发散尾)不进返回类型合并;全部出口皆发散时
    // retType 保持 null,按 Unit 出口补齐的路径由 lambdaAlwaysExits 排除。
    if (ty == SemaType.Error || ty == SemaType.Never) return
    val old = ctx.retType
    if (old == null || old == SemaType.Error) {
        ctx.retType = ty
    } else if (old != ty) {
        diagnostics.error(Category.Type, span, "lambda 所有出口的类型必须一致：$old 与 $ty")
    }
}
