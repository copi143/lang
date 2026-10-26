package lang.sema

import lang.ast.*
import lang.diag.Category
import lang.diag.DiagnosticBag
import lang.diag.Span
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.collections.*
import kotlin.text.startsWith

class Check(private val diagnostics: DiagnosticBag) {
    private val structs = mutableMapOf<String, StructSymbol>()
    private val enums = mutableMapOf<String, EnumSymbol>()
    private val marks = mutableMapOf<String, MarkSymbol>()
    private val variants = mutableMapOf<String, VariantSymbol>()
    private val functions = mutableMapOf<String, Symbol>()
    private val constants = mutableMapOf<String, ConstSymbol>()
    private val scopes = ArrayDeque<MutableMap<String, Symbol>>()
    private var currentColor = Color.Fun
    private var currentReturn: SemaType = SemaType.Unit
    private var loopDepth = 0
    private val unusedResults = IdentityHashMap<Symbol, Span>()

    private class Access {
        val reads: MutableSet<Symbol> = Collections.newSetFromMap(IdentityHashMap())
        val writes: MutableSet<Symbol> = Collections.newSetFromMap(IdentityHashMap())
    }

    private val argumentAccess = ArrayDeque<Access>()

    fun check(program: Program) {
        functions["print"] = BuiltinSymbol(
            "print",
            SemaType.Fun(listOf(SemaType.I32), SemaType.Unit, Color.Act),
        )
        functions["array"] = BuiltinSymbol(
            "array",
            SemaType.Fun(listOf(SemaType.I32), SemaType.ArrayI32, Color.Fun),
        )
        functions["len"] = BuiltinSymbol(
            "len",
            SemaType.Fun(listOf(SemaType.ArrayI32), SemaType.I32, Color.Fun),
        )
        functions["codepoint"] = BuiltinSymbol(
            "codepoint",
            SemaType.Fun(listOf(SemaType.Char), SemaType.I32, Color.Fun),
        )
        functions["chr"] = BuiltinSymbol(
            "chr",
            SemaType.Fun(listOf(SemaType.I32), SemaType.Char, Color.Fun),
        )
        functions["bytes"] = BuiltinSymbol(
            "bytes",
            SemaType.Fun(listOf(SemaType.Str), SemaType.ArrayI32, Color.Fun),
        )
        functions["str"] = BuiltinSymbol(
            "str",
            SemaType.Fun(listOf(SemaType.Char), SemaType.Str, Color.Fun),
        )
        functions["is_ascii"] = BuiltinSymbol(
            "is_ascii",
            SemaType.Fun(listOf(SemaType.Char), SemaType.Bool, Color.Fun),
        )
        for (decl in program.decls) {
            when (decl) {
                is StructDecl -> {
                    if (decl.name in structs || decl.name in marks) diagnostics.error(Category.Name, 
                        decl.span, "重复的结构体 ${decl.name}"
                    )
                    structs[decl.name] = StructSymbol(decl.name, decl.fields)
                }

                is FunDecl -> {
                    if (decl.name in functions) diagnostics.error(Category.Name, decl.span, "重复的函数 ${decl.name}")
                    val params = decl.params.map { resolveType(it.type) }
                    val ret = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
                    functions[decl.name] = FunSymbol(
                        decl.name,
                        SemaType.Fun(params, ret, decl.color, unwrapTypeAst(decl.returnType) is OrType),
                        decl.color,
                        decl.params.map { it.kind },
                    )
                }

                is DefConstDecl -> {
                    val ty = resolveType(decl.type)
                    constants[decl.name] = ConstSymbol(decl.name, ty, decl.value)
                }

                is MarkDecl -> {
                    if (decl.name in marks || decl.name in structs || decl.name in enums) {
                        diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
                    }
                    marks[decl.name] = MarkSymbol(decl.name)
                }

                is EnumDecl -> {
                    if (decl.name in enums || decl.name in structs || decl.name in marks) diagnostics.error(Category.Name, 
                        decl.span, "重复的类型 ${decl.name}"
                    )
                    val vs = decl.variants.mapIndexed { i, v ->
                        if (v.name in variants) diagnostics.error(Category.Name, v.span, "重复的变体 ${v.name}")
                        val payload = v.payload?.let { resolveType(it) }
                        if (payload != null && payload != SemaType.I32 && payload != SemaType.Bool) {
                            diagnostics.error(Category.Unimplemented, v.span, "变体载荷第一版只支持 i32/bool")
                        }
                        VariantSymbol(v.name, decl.name, i, payload).also { variants[v.name] = it }
                    }
                    enums[decl.name] = EnumSymbol(decl.name, vs)
                }

                is UseDecl -> diagnostics.error(Category.Syntax, decl.span, "use 未展开")
                is UnsupportedDecl -> diagnostics.error(Category.Unimplemented, decl.span, decl.reason)
            }
        }
        for (decl in program.decls) {
            when (decl) {
                is StructDecl -> decl.fields.forEach {
                    if (resolveType(it.type) is SemaType.Or) {
                        diagnostics.error(Category.Unimplemented, it.span, "Result 字段布局尚未实现；请先使用局部变量或参数保存 Result")
                    }
                }

                is FunDecl -> checkFun(decl)
                is DefConstDecl -> {
                    val ty = expr(decl.value)
                    expect(decl.value.span, constants[decl.name]!!.type, ty)
                }

                else -> Unit
            }
        }
    }

    private fun checkFun(decl: FunDecl) {
        currentColor = decl.color
        currentReturn = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
        push()
        for (p in decl.params) {
            if (decl.color == Color.Fun && p.kind == BindKind.Mut) {
                diagnostics.error(Category.Effect, p.span, "fun 不能接收 mut")
            }
            val pty = resolveType(p.type)
            if (p.kind == BindKind.Mut && pty is SemaType.Or) diagnostics.error(Category.Result, p.span, "Result 不支持 mut 别名")
            requireMarkVal(p.kind, pty, p.span)
            define(ParamSymbol(p.name, pty, p.kind), p.span)
        }
        block(decl.body)
        pop()
    }

    private fun block(block: Block) {
        push()
        for (stmt in block.stmts) stmt(stmt)
        pop()
    }

    private fun stmt(stmt: Stmt, resultValue: Boolean = false, expected: SemaType? = null) {
        when (stmt) {
            is BindStmt -> {
                if (stmt.kind == BindKind.Mut && currentColor == Color.Fun) {
                    diagnostics.error(Category.Type, stmt.span, "fun 里不能使用 mut")
                }
                val declaredTy = stmt.type?.let { resolveType(it) }
                val valueTy = expr(stmt.value, expected = declaredTy)
                val ty = declaredTy ?: valueTy
                if (stmt.kind == BindKind.Mut && ty is SemaType.Or) diagnostics.error(Category.Result, 
                    stmt.span, "Result 不支持 mut 别名"
                )
                expect(stmt.value.span, ty, valueTy)
                requireMarkVal(stmt.kind, ty, stmt.span)
                checkAlias(stmt.kind, stmt.value, stmt.span)
                val symbol = LocalSymbol(stmt.name, ty, stmt.kind)
                define(symbol, stmt.span)
                if (ty is SemaType.Or) unusedResults[symbol] = stmt.span
            }

            is AssignStmt -> assign(stmt)
            is IfStmt -> {
                expect(stmt.cond.span, SemaType.Bool, expr(stmt.cond))
                block(stmt.thenBlock)
                stmt.elseBlock?.let { block(it) }
            }

            is WhileStmt -> {
                expect(stmt.cond.span, SemaType.Bool, expr(stmt.cond))
                loopDepth++
                block(stmt.body)
                loopDepth--
            }

            is ForStmt -> {
                if (stmt.end != null) {
                    expect(stmt.start.span, SemaType.I32, expr(stmt.start))
                    expect(stmt.end.span, SemaType.I32, expr(stmt.end))
                } else {
                    val t = expr(stmt.start)
                    if (t != SemaType.ArrayI32 && t != SemaType.Str) {
                        diagnostics.error(Category.Type, stmt.start.span, "for-in 只支持 []i32 或 string")
                    }
                    push()
                    define(LocalSymbol(stmt.name, elemType(t), BindKind.Var), stmt.span)
                    loopDepth++
                    block(stmt.body)
                    loopDepth--
                    pop()
                    return
                }
                push()
                define(LocalSymbol(stmt.name, SemaType.I32, BindKind.Var), stmt.span)
                loopDepth++
                block(stmt.body)
                loopDepth--
                pop()
            }

            is ReturnStmt -> {
                val ty = stmt.value?.let { expr(it, expected = currentReturn) } ?: SemaType.Unit
                expectReturn(stmt.span, ty)
            }

            is BreakStmt -> {
                if (loopDepth == 0) diagnostics.error(Category.Syntax, stmt.span, "break 只能用在循环里")
            }

            is ExprStmt -> {
                val ty = expr(stmt.expr, expected = expected)
                if (ty is SemaType.Or && !resultValue) diagnostics.error(Category.Result, 
                    stmt.span, "不能丢弃 Result，请使用 or 处理或保存结果"
                )
                // 纯表达式作为语句，若结果未被使用且无副作用，应拒绝。
                // resultValue 为 true 时，表达式作为块的末尾表达式，其结果会被使用。
                if (!resultValue) {
                    when (stmt.expr) {
                        is CallExpr -> {
                            val sym = when (val c = stmt.expr.callee) {
                                is NameExpr -> lookup(c.name, c.span)
                                else -> null
                            }
                            when (sym) {
                                is FunSymbol -> {
                                    if (sym.type.color != Color.Act && sym.paramKinds.all { it == BindKind.Val }) {
                                        diagnostics.error(Category.Effect, 
                                            stmt.expr.span, "函数调用结果未被使用：无副作用的操作不能作为语句"
                                        )
                                    }
                                }

                                is BuiltinSymbol -> {
                                    if (sym.type.color != Color.Act) {
                                        diagnostics.error(Category.Effect, 
                                            stmt.expr.span, "函数调用结果未被使用：无副作用的操作不能作为语句"
                                        )
                                    }
                                }

                                else -> Unit
                            }
                        }

                        is BinaryExpr -> {
                            diagnostics.error(Category.Effect, stmt.expr.span, "表达式结果未被使用：无副作用的操作不能作为语句")
                        }

                        else -> Unit
                    }
                }
            }

            is UnsupportedStmt -> diagnostics.error(Category.Unimplemented, stmt.span, stmt.reason)
        }
    }

    private fun assign(stmt: AssignStmt) {
        when (val t = stmt.target) {
            is NameLValue -> {
                val sym = lookup(t.name, t.span) ?: return
                t.symbol = sym
                when (sym) {
                    is LocalSymbol -> if (sym.kind == BindKind.Val) diagnostics.error(Category.Alias, t.span, "val 绑定不可重绑定")
                    is ParamSymbol -> if (sym.kind == BindKind.Val) diagnostics.error(Category.Alias, t.span, "val 参数不可重绑定")
                    else -> diagnostics.error(Category.Alias, t.span, "不能赋值给 ${t.name}")
                }
                val valueTy = expr(stmt.value, expected = sym.type)
                if (sym is LocalSymbol && sym.type is SemaType.Or) {
                    unusedResults.remove(sym)?.let { diagnostics.error(Category.Result, it, "不能覆盖未使用的 Result") }
                    unusedResults[sym] = stmt.span
                }
                expect(stmt.value.span, sym.type, valueTy)
                val kind = when (sym) {
                    is LocalSymbol -> sym.kind
                    is ParamSymbol -> sym.kind
                    else -> BindKind.Val
                }
                checkAlias(kind, stmt.value, stmt.value.span)
            }

            is FieldLValue -> {
                val recv = lvalueType(t.receiver) ?: return
                val fieldTy = fieldType(recv, t.field, t.span) ?: return
                if (!writable(t.receiver)) diagnostics.error(Category.Alias, t.span, "只读副本不能写字段")
                expect(stmt.value.span, fieldTy, expr(stmt.value, expected = fieldTy))
                if (fieldTy is SemaType.ArrayI32 || fieldTy is SemaType.Struct || fieldTy == SemaType.Str) {
                    val kind = if (writable(t.receiver)) BindKind.Var else BindKind.Val
                    checkAlias(kind, stmt.value, stmt.value.span)
                }
            }

            is IndexLValue -> {
                val recv = lvalueType(t.receiver) ?: return
                when {
                    recv == SemaType.Str -> {
                        expr(t.index)
                        expr(stmt.value, expected = SemaType.Char)
                        diagnostics.error(Category.Char, t.span, "string 不支持下标赋值；请用 bytes() 取副本修改")
                        return
                    }

                    recv != SemaType.ArrayI32 -> {
                        expr(t.index)
                        diagnostics.error(Category.Type, t.span, "只能对 []i32 下标赋值")
                        return
                    }
                }
                if (!writable(t.receiver)) diagnostics.error(Category.Alias, t.span, "只读副本不能写下标")
                expect(t.index.span, SemaType.I32, expr(t.index))
                expect(stmt.value.span, elemType(recv), expr(stmt.value))
            }

            is DerefLValue -> diagnostics.error(Category.Unimplemented, t.span, "该左值第一版未实现")
        }
        fun root(lv: LValue): NameLValue? = when (lv) {
            is NameLValue -> lv
            is FieldLValue -> root(lv.receiver)
            is IndexLValue -> root(lv.receiver)
            else -> null
        }
        root(stmt.target)?.symbol?.let { symbol -> argumentAccess.forEach { it.writes.add(symbol) } }
    }

    private fun writable(lv: LValue): Boolean = when (lv) {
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

    private fun lvalueType(lv: LValue): SemaType? = when (lv) {
        is NameLValue -> {
            val sym = lookup(lv.name, lv.span)
            lv.symbol = sym
            sym?.type
        }

        is FieldLValue -> lvalueType(lv.receiver)?.let { fieldType(it, lv.field, lv.span) }
        is IndexLValue -> {
            val recv = lvalueType(lv.receiver)
            if (recv != SemaType.ArrayI32 && recv != SemaType.Str) {
                diagnostics.error(Category.Type, lv.span, "只能对 []i32 或 string 取下标")
                null
            } else {
                expr(lv.index)
                elemType(recv)
            }
        }

        else -> {
            diagnostics.error(Category.Unimplemented, lv.span, "该左值第一版未实现")
            null
        }
    }

    private fun expr(expr: Expr, allowImmediate: Boolean = false, expected: SemaType? = null): SemaType {
        val ty = when (expr) {
            is IntLit -> intLitType(expr)
            is BoolLit -> SemaType.Bool
            is FloatLit -> floatLitType(expr)
            is StringLit -> SemaType.Str
            is CharLit -> SemaType.Char
            is NameExpr -> {
                val s = lookup(expr.name, expr.span)
                if (s != null) unusedResults.remove(s)
                if (s is LocalSymbol || s is ParamSymbol) argumentAccess.forEach { it.reads.add(s) }
                expr.symbol = s
                if (s is VariantSymbol && s.payload != null) {
                    diagnostics.error(Category.Type, expr.span, "${s.name} 需要参数")
                }
                if (s is FunSymbol) diagnostics.error(Category.Unimplemented, expr.span, "函数值尚未实现；请直接调用函数")
                s?.type ?: SemaType.Error
            }

            is GroupExpr -> expr(expr.inner, allowImmediate, expected)
            is ResultExpr -> resultExpr(expr, expected)
            is WrapExpr -> {
                val innerTy = expr(expr.inner, allowImmediate = true)
                var operand = expr.inner
                while (operand is GroupExpr) operand = operand.inner
                val call = operand as? CallExpr
                val name = call?.let { ufcs(it)?.first }
                val fn = name?.let { lookup(it, expr.span)?.type as? SemaType.Fun }
                if (call == null || fn?.immediate != true) {
                    diagnostics.error(Category.Result, expr.span, "wrap 只能用于返回 T or E 的调用，不能重复封装普通 Result")
                    SemaType.Error
                } else innerTy
            }

            is UnaryMinus -> {
                val t = expr(expr.inner)
                if (t != SemaType.I32 && t != SemaType.I64 && t != SemaType.F64) {
                    diagnostics.error(Category.Type, expr.span, "该类型不能取负")
                    SemaType.Error
                } else t
            }

            is CastExpr -> {
                val from = expr(expr.inner)
                val to = resolveType(expr.target)
                when {
                    to == SemaType.Char -> {
                        diagnostics.error(Category.Char, expr.span, "构造 char 请用 chr()，标量值合法性由运行时检查")
                        SemaType.Error
                    }

                    from == SemaType.Char && isNumeric(to) -> to
                    !isNumeric(from) || !isNumeric(to) -> {
                        diagnostics.error(Category.Type, expr.span, "只能在数值类型之间 as；char 到数值代表其标量值")
                        SemaType.Error
                    }

                    else -> to
                }
            }

            is BinaryExpr -> binary(expr)
            is FieldExpr -> fieldType(expr(expr.receiver), expr.field, expr.span) ?: SemaType.Error
            is IndexExpr -> {
                val recv = expr(expr.receiver)
                expect(expr.index.span, SemaType.I32, expr(expr.index))
                if (recv != SemaType.ArrayI32 && recv != SemaType.Str) {
                    diagnostics.error(Category.Type, expr.span, "只能对 []i32 或 string 取下标")
                    SemaType.Error
                } else elemType(recv)
            }

            is CallExpr -> call(expr, allowImmediate)
            is NewExpr -> newExpr(expr)
            is MatchExpr -> matchExpr(expr, expected)
            is CatchExpr -> catchExpr(expr)
            is IfExpr -> ifExpr(expr, expected)
            is BlockExpr -> blockValue(expr.block, expected)
            is FailExpr -> failExpr(expr)
            is UnsupportedExpr -> {
                diagnostics.error(Category.Unimplemented, expr.span, expr.reason)
                SemaType.Error
            }
        }
        expr.type = ty
        return ty
    }

    private fun binary(expr: BinaryExpr): SemaType {
        val l = expr(expr.left)
        val r = expr(expr.right)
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
            BinOp.Eq, BinOp.Ne -> {
                if (promoteCompare(l, r) != null) SemaType.Bool
                else {
                    if (l != r) expect(expr.right.span, l, r)
                    when (l) {
                        SemaType.I32, SemaType.I64, SemaType.U8, SemaType.F64, SemaType.Bool, SemaType.Char, SemaType.ArrayI32, SemaType.Str, is SemaType.Struct, is SemaType.Enum -> SemaType.Bool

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
        }
    }

    private fun call(expr: CallExpr, allowImmediate: Boolean): SemaType {
        val (name, args) = ufcs(expr) ?: return SemaType.Error
        val callee = expr.callee as? NameExpr
        val span = callee?.span ?: expr.span
        val sym = lookup(name, span) ?: return SemaType.Error
        if (callee != null) callee.symbol = sym
        if (name == "print") {
            if (currentColor == Color.Fun) {
                diagnostics.error(Category.Effect, expr.span, "fun 不能调用 act（print）")
            }
            if (args.size != 1) diagnostics.error(Category.Type, expr.span, "print 期望 1 个参数")
            else {
                val t = expr(args[0])
                when {
                    t is SemaType.Or -> diagnostics.error(Category.Result, args[0].span, "必须用 or 处理错误")
                    t != SemaType.I32 && t != SemaType.I64 && t != SemaType.U8 && t != SemaType.F64 && t != SemaType.Str && t != SemaType.Char && t != SemaType.Error -> diagnostics.error(Category.Type, 
                        expr.args[0].span, "print 不支持该类型"
                    )
                }
            }
            return SemaType.Unit
        }
        if (name == "codepoint") {
            if (args.size != 1) diagnostics.error(Category.Type, expr.span, "codepoint 期望 1 个参数")
            else expect(args[0].span, SemaType.Char, expr(args[0]))
            return SemaType.I32
        }
        if (name == "chr") {
            if (args.size != 1) diagnostics.error(Category.Type, expr.span, "chr 期望 1 个参数")
            else expect(args[0].span, SemaType.I32, expr(args[0]))
            return SemaType.Char
        }
        if (name == "bytes") {
            if (args.size != 1) diagnostics.error(Category.Type, expr.span, "bytes 期望 1 个参数")
            else expect(args[0].span, SemaType.Str, expr(args[0]))
            return SemaType.ArrayI32
        }
        if (name == "str") {
            if (args.size != 1) {
                diagnostics.error(Category.Type, expr.span, "str 期望 1 个参数")
            } else {
                val t = expr(args[0])
                if (t != SemaType.Char && t != SemaType.ArrayI32 && t != SemaType.Error) {
                    diagnostics.error(Category.Type, args[0].span, "str 只接受 char 或 []i32")
                }
            }
            return SemaType.Str
        }
        if (name == "len") {
            if (args.size != 1) diagnostics.error(Category.Type, expr.span, "len 期望 1 个参数")
            else {
                val t = expr(args[0])
                if (t != SemaType.ArrayI32 && t != SemaType.Str && t != SemaType.Error) {
                    diagnostics.error(Category.Type, args[0].span, "len 只支持 []i32 或 string")
                }
            }
            return SemaType.I32
        }
        if (sym is VariantSymbol) {
            if (expr.callee is FieldExpr) {
                diagnostics.error(Category.Name, expr.span, "$name 不是函数")
                return SemaType.Error
            }
            if (sym.payload == null) {
                diagnostics.error(Category.Name, expr.span, "${sym.name} 没有载荷")
                return SemaType.Error
            }
            if (args.size != 1) {
                diagnostics.error(Category.Type, expr.span, "${sym.name} 需要 1 个参数")
                return SemaType.Error
            }
            expect(args[0].span, sym.payload, expr(args[0]))
            return SemaType.Enum(sym.enumName)
        }
        val fn = when (sym) {
            is FunSymbol -> sym.type
            is BuiltinSymbol -> sym.type
            else -> {
                diagnostics.error(Category.Name, expr.span, "$name 不是函数")
                return SemaType.Error
            }
        }
        if (fn.color == Color.Act && currentColor == Color.Fun) {
            diagnostics.error(Category.Effect, expr.span, "fun 不能调用 act（$name）")
        }
        if (fn.immediate && !allowImmediate) {
            diagnostics.error(Category.Result, expr.span, "返回 T or E 的调用必须立即使用 or 或 wrap")
        }
        if (args.size != fn.params.size) {
            diagnostics.error(Category.Type, expr.span, "$name 期望 ${fn.params.size} 个参数")
        }
        val kinds = when (sym) {
            is FunSymbol -> sym.paramKinds
            else -> fn.params.map { BindKind.Val }
        }
        val mutNames = mutableSetOf<String>()
        val cowNames = mutableSetOf<String>()
        val previous = Access()
        args.zip(fn.params.zip(kinds)).forEach { (arg, pk) ->
            val (paramTy, paramKind) = pk
            val access = Access()
            argumentAccess.addLast(access)
            expect(arg.span, paramTy, expr(arg, expected = paramTy))
            argumentAccess.removeLast()
            checkAlias(paramKind, arg, arg.span)
            if (paramKind != BindKind.Val) {
                var name = arg
                while (name is GroupExpr) name = name.inner
                if (name !is NameExpr) diagnostics.error(Category.Alias, arg.span, "var/mut 参数必须是变量名")
                else {
                    val symbol = name.symbol
                    val writable = when (symbol) {
                        is LocalSymbol -> symbol.kind != BindKind.Val
                        is ParamSymbol -> symbol.kind != BindKind.Val
                        else -> false
                    }
                    if (!writable) diagnostics.error(Category.Alias, arg.span, "var/mut 实参必须是可写绑定，不能传入 val 或常量")
                    if (symbol != null) {
                        access.writes.add(symbol)
                        argumentAccess.forEach { it.writes.add(symbol) }
                    }
                }
            }
            if (access.reads.any { it in previous.writes } || access.writes.any { it in previous.reads || it in previous.writes }) {
                diagnostics.error(Category.Alias, arg.span, "调用实参存在重叠读写：同一绑定不能在多个实参中同时读写或写回")
            }
            previous.reads.addAll(access.reads)
            previous.writes.addAll(access.writes)
            val root = if (arg is GroupExpr) arg.inner else arg
            if (root is NameExpr) {
                when (paramKind) {
                    BindKind.Mut -> {
                        if (root.name in cowNames) diagnostics.error(Category.Alias, arg.span, "mut 不能和 val/var 别名")
                        mutNames += root.name
                    }

                    BindKind.Val, BindKind.Var -> {
                        if (root.name in mutNames) diagnostics.error(Category.Alias, arg.span, "mut 不能和 val/var 别名")
                        cowNames += root.name
                    }
                }
            }
        }
        return fn.ret
    }

    private fun ufcs(expr: CallExpr): Pair<String, List<Expr>>? = when (val c = expr.callee) {
        is NameExpr -> c.name to expr.args
        is FieldExpr -> c.field to (listOf(c.receiver) + expr.args)
        else -> {
            diagnostics.error(Category.Syntax, expr.span, "只能调用函数或 receiver.f(…)")
            expr.args.forEach { expr(it) }
            null
        }
    }

    private fun newExpr(expr: NewExpr): SemaType {
        val st = structs[expr.typeName]
        if (st == null) {
            diagnostics.error(Category.Name, expr.span, "未知结构体 ${expr.typeName}")
            return SemaType.Error
        }
        val provided = expr.fields.map { it.first }.toSet()
        val expected = st.fields.map { it.name }.toSet()
        if (provided != expected) {
            diagnostics.error(Category.Type, expr.span, "结构体 ${expr.typeName} 字段不匹配")
        }
        for ((name, value) in expr.fields) {
            val field = st.fields.find { it.name == name } ?: continue
            val ty = resolveType(field.type)
            expect(value.span, ty, expr(value, expected = ty))
        }
        return SemaType.Struct(expr.typeName)
    }

    private fun fieldType(recv: SemaType, name: String, span: Span): SemaType? {
        val st = recv as? SemaType.Struct
        if (st == null) {
            diagnostics.error(Category.Type, span, "只能对结构体取字段")
            return null
        }
        val field = structs[st.name]?.fields?.find { it.name == name }
        if (field == null) {
            diagnostics.error(Category.Name, span, "${st.name} 没有字段 $name")
            return null
        }
        val ty = resolveType(field.type)
        if (ty is SemaType.Mark) {
            diagnostics.error(Category.Alias, span, "标记不能做字段，请用 val 参数传递")
            return SemaType.Error
        }
        return ty
    }

    private fun resolveType(ast: TypeAst, returnPosition: Boolean = false): SemaType = when (ast) {
        is BuiltinType -> when {
            ast.name == "i32" -> SemaType.I32
            ast.name == "i64" -> SemaType.I64
            ast.name == "u8" -> SemaType.U8
            ast.name == "f64" -> SemaType.F64
            ast.name == "bool" -> SemaType.Bool
            ast.name == "char" -> SemaType.Char
            ast.name == "string" -> SemaType.Str
            ast.name.startsWith("i") || ast.name.startsWith("u") || ast.name.startsWith("f") -> {
                diagnostics.error(Category.Unimplemented, ast.span, "第一版只支持 i32/i64/u8/f64")
                SemaType.Error
            }

            else -> {
                diagnostics.error(Category.Unimplemented, ast.span, "第一版不支持 ${ast.name}")
                SemaType.Error
            }
        }

        is NamedType -> when {
            ast.name == "Unit" -> SemaType.Unit
            ast.name == "Result" -> {
                if (ast.args.size != 2) {
                    diagnostics.error(Category.Result, ast.span, "Result 必须有两个类型参数 Result<T, E>")
                    SemaType.Error
                } else {
                    val ok = resolveType(ast.args[0])
                    val err = resolveType(ast.args[1])
                    if (ok is SemaType.Mark || err is SemaType.Mark) {
                        diagnostics.error(Category.Result, ast.span, "标记不能出现在 Result 里")
                        SemaType.Error
                    } else SemaType.Or(ok, err)
                }
            }

            ast.name == "i32" -> SemaType.I32
            ast.name == "i64" -> SemaType.I64
            ast.name == "u8" -> SemaType.U8
            ast.name == "f64" -> SemaType.F64
            ast.name == "bool" -> SemaType.Bool
            ast.name == "char" -> SemaType.Char
            ast.name == "string" -> SemaType.Str
            ast.args.isNotEmpty() -> {
                diagnostics.error(Category.Unimplemented, ast.span, "泛型第一版未实现")
                SemaType.Error
            }

            ast.name in structs -> SemaType.Struct(ast.name)
            ast.name in enums -> SemaType.Enum(ast.name)
            ast.name in marks -> SemaType.Mark(ast.name)
            else -> {
                diagnostics.error(Category.Name, ast.span, "未知类型 ${ast.name}")
                SemaType.Error
            }
        }

        is SliceType -> {
            val inner = resolveType(ast.inner)
            if (inner != SemaType.I32) {
                diagnostics.error(Category.Unimplemented, ast.span, "第一版只支持 []i32")
                SemaType.Error
            } else SemaType.ArrayI32
        }

        is PtrType, is ArrayType, is AddrType -> {
            diagnostics.error(Category.Unimplemented, ast.span, "指针/切片/Addr 第一版未实现")
            SemaType.Error
        }

        is ParenType -> resolveType(ast.inner, returnPosition)
        is OrType -> {
            if (!returnPosition) diagnostics.error(Category.Result, ast.span, "T or E 只能用于函数返回位置；存储结果请使用 Result<T, E>")
            val ok = resolveType(ast.ok)
            val err = resolveType(ast.err)
            if (ok is SemaType.Mark || err is SemaType.Mark) {
                diagnostics.error(Category.Result, ast.span, "标记不能出现在 T or E 里")
                SemaType.Error
            } else SemaType.Or(ok, err)
        }
    }

    private fun catchExpr(expr: CatchExpr): SemaType {
        val left = expr(expr.left, allowImmediate = true)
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

    private fun ifExpr(expr: IfExpr, expected: SemaType?): SemaType {
        expect(expr.cond.span, SemaType.Bool, expr(expr.cond))
        val thenTy = blockValue(expr.thenBlock, expected)
        if (expr.elseBlock == null) {
            if (thenTy != SemaType.Unit && thenTy != SemaType.Error) {
                diagnostics.error(Category.Syntax, expr.span, "if 表达式需要 else")
            }
            return SemaType.Unit
        }
        val elseTy = blockValue(expr.elseBlock, expected)
        expect(expr.span, thenTy, elseTy)
        return thenTy
    }

    private fun blockValue(block: Block, expected: SemaType? = null): SemaType {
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

    private fun failExpr(expr: FailExpr): SemaType {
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
        return ret.ok
    }

    private fun expectReturn(span: Span, actual: SemaType) {
        val expected = currentReturn
        if (expected is SemaType.Or && actual == expected.ok) return
        expect(span, expected, actual)
    }

    private fun matchExpr(expr: MatchExpr, expected: SemaType?): SemaType {
        val scrut = expr(expr.scrutinee)
        if (scrut is SemaType.Or) {
            val patterns = expr.arms.map { it.pattern }
            val catchAll =
                patterns.any { it is WildcardPattern || (it is NamePattern && it.inner == null && it.name !in variants) }
            val cases =
                patterns.filterIsInstance<ResultPattern>().filter { it.qualifier == "Result" }.map { it.variant }
                    .toSet()
            if (!catchAll && !cases.containsAll(listOf("ok", "err"))) {
                diagnostics.error(Category.Result, expr.span, "Result match 必须覆盖 ok 和 err")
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
            val t = expr(arm.result, expected = expected)
            if (result == null) result = t else expect(arm.span, result, t)
            pop()
        }
        return result ?: SemaType.Error
    }

    private fun bindPattern(pattern: Pattern, scrut: SemaType) {
        when (pattern) {
            is ResultPattern -> {
                if (scrut !is SemaType.Or || pattern.qualifier != "Result" || pattern.variant !in setOf("ok", "err")) {
                    diagnostics.error(Category.Result, pattern.span, "Result 模式必须是 Result::ok 或 Result::err，并匹配 Result")
                } else if (pattern.inner !is WildcardPattern && (pattern.inner !is NamePattern || pattern.inner.inner != null || pattern.inner.name in variants)) {
                    diagnostics.error(Category.Unimplemented, pattern.span, "Result 载荷模式暂只支持变量名或 _")
                } else bindPattern(pattern.inner, if (pattern.variant == "ok") scrut.ok else scrut.err)
            }

            is WildcardPattern -> Unit
            is IntPattern -> expect(pattern.span, SemaType.I32, scrut)
            is NamePattern -> {
                val v = variants[pattern.name]
                if (v != null) {
                    expect(pattern.span, SemaType.Enum(v.enumName), scrut)
                    if (pattern.inner != null) {
                        if (v.payload == null) diagnostics.error(Category.Name, pattern.span, "${v.name} 没有载荷")
                        else bindPattern(pattern.inner, v.payload)
                    } else if (v.payload != null) {
                        diagnostics.error(Category.Type, pattern.span, "${v.name} 需要绑定载荷")
                    }
                } else if (pattern.inner != null) {
                    diagnostics.error(Category.Name, pattern.span, "未知变体 ${pattern.name}")
                } else {
                    define(LocalSymbol(pattern.name, scrut, BindKind.Val), pattern.span)
                }
            }
        }
    }

    private fun resultExpr(e: ResultExpr, expected: SemaType?): SemaType {
        val result = expected as? SemaType.Or
        if (e.qualifier != "Result" || e.variant !in setOf("ok", "err")) {
            diagnostics.error(Category.Result, e.span, "结果构造器必须是 Result::ok 或 Result::err")
        }
        if (result == null) diagnostics.error(Category.Result, e.span, "Result 构造需要 Result<T, E> 上下文，请标注变量、参数或返回类型")
        if (e.args.size != 1) diagnostics.error(Category.Result, e.span, "Result 构造器需要 1 个载荷；Unit 请写 ()")
        val payload = result?.let { if (e.variant == "ok") it.ok else it.err }
        for (arg in e.args) {
            val actual = expr(arg, expected = payload)
            if (payload != null) expect(arg.span, payload, actual)
            checkAlias(BindKind.Val, arg, arg.span)
        }
        return result ?: SemaType.Error
    }

    private fun sourceKind(expr: Expr): BindKind? {
        val e = if (expr is GroupExpr) expr.inner else expr
        return when (e) {
            is NewExpr -> null
            is StringLit -> null
            is FieldExpr -> sourceKind(e.receiver)
            is NameExpr -> when (val s = e.symbol) {
                is LocalSymbol -> s.kind
                is ParamSymbol -> s.kind
                is VariantSymbol -> null
                else -> BindKind.Val
            }

            is CallExpr -> {
                val c = e.callee
                when {
                    c is NameExpr && c.symbol is VariantSymbol -> null
                    c is NameExpr && c.name in setOf("array", "bytes", "str") -> null
                    else -> BindKind.Val
                }
            }

            else -> BindKind.Val
        }
    }

    private fun checkAlias(dst: BindKind, value: Expr, span: Span) {
        if (value.type !is SemaType.Struct && value.type !is SemaType.Enum && value.type != SemaType.ArrayI32 && value.type != SemaType.Str) return
        val src = sourceKind(value) ?: return
        if (dst == BindKind.Mut && src != BindKind.Mut) {
            diagnostics.error(Category.Alias, span, "不能把 COW 引用变成 mut")
        }
        if (dst != BindKind.Mut && src == BindKind.Mut) {
            diagnostics.error(Category.Alias, span, "mut 不能和 val/var 别名")
        }
    }

    private fun expect(span: Span, expected: SemaType, actual: SemaType) {
        if (expected == SemaType.Error || actual == SemaType.Error) return
        if (actual is SemaType.Or && expected !is SemaType.Or) {
            diagnostics.error(Category.Result, span, "必须用 or 处理错误")
            return
        }
        if (expected != actual) {
            diagnostics.error(Category.Type, span, "类型不匹配：期望 $expected，实际 $actual")
        }
    }

    private fun define(symbol: Symbol, span: Span) {
        val scope = scopes.last()
        if (symbol.name in scope) diagnostics.error(Category.Name, span, "重复的名字 ${symbol.name}")
        scope[symbol.name] = symbol
    }

    private fun lookup(name: String, span: Span): Symbol? {
        for (scope in scopes.asReversed()) {
            scope[name]?.let { return it }
        }
        functions[name]?.let { return it }
        constants[name]?.let { return it }
        variants[name]?.let { return it }
        marks[name]?.let { return it }
        structs[name]?.let { return it }
        enums[name]?.let { return it }
        diagnostics.error(Category.Name, span, "未定义的名字 $name")
        return null
    }

    private fun elemType(recv: SemaType): SemaType = when (recv) {
        SemaType.Str -> SemaType.Char
        SemaType.ArrayI32 -> SemaType.I32
        else -> SemaType.I32
    }

    private fun sameNumeric(expr: BinaryExpr, l: SemaType, r: SemaType): SemaType {
        if (!isNumeric(l) || l != r) {
            diagnostics.error(Category.Type, expr.span, "运算两边必须是同一数值类型")
            return SemaType.Error
        }
        return l
    }

    private fun intLitType(lit: IntLit): SemaType = when (lit.tag) {
        null, "i32" -> SemaType.I32
        "i64" -> SemaType.I64
        "u8" -> SemaType.U8
        else -> {
            diagnostics.error(Category.Unimplemented, lit.span, "第一版只支持 i32/i64/u8 字面量")
            SemaType.Error
        }
    }

    private fun floatLitType(lit: FloatLit): SemaType = when (lit.tag) {
        null, "f64" -> SemaType.F64
        else -> {
            diagnostics.error(Category.Unimplemented, lit.span, "第一版只支持 f64 字面量")
            SemaType.Error
        }
    }

    private fun requireMarkVal(kind: BindKind, ty: SemaType, span: Span) {
        if (ty is SemaType.Mark && kind != BindKind.Val) {
            diagnostics.error(Category.Alias, span, "标记只能用 val 传递")
        }
    }

    private fun push() = scopes.addLast(mutableMapOf())
    private fun pop() {
        for (symbol in scopes.removeLast().values) {
            unusedResults.remove(symbol)?.let { diagnostics.error(Category.Result, it, "未使用的 Result，请处理、返回或传递结果") }
        }
    }
}
