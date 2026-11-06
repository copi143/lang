package lumos.sema

import lumos.ast.*
import lumos.ast.core.ConversionKind
import lumos.ast.standard.*
import lumos.diag.Category
import lumos.diag.DiagnosticBag
import lumos.diag.Span
import java.util.*
import kotlin.collections.*

class Check(private val diagnostics: DiagnosticBag) {
    private val structs = mutableMapOf<String, StructSymbol>()
    private val variantTypes = mutableMapOf<String, VariantTypeSymbol>()
    private val enumTables = mutableMapOf<String, EnumDecl>()
    private val marks = mutableMapOf<String, MarkSymbol>()
    private val variants = mutableMapOf<String, VariantSymbol>()
    private val functions = mutableMapOf<String, Symbol>()
    private val constants = mutableMapOf<String, ConstSymbol>()
    private val scopes = ArrayDeque<MutableMap<String, Symbol>>()
    private var currentColor = Color.Fun
    private var currentFun: FunDecl? = null
    private var currentReturn: SemaType = SemaType.Unit
    private var loopDepth = 0

    /** 当前函数/lambda 内处于作用域的循环标签（与 loopDepth 同层，未命名循环为 null）。 */
    private val loopLabels = ArrayDeque<String?>()
    private val unusedResults = IdentityHashMap<Symbol, Span>()

    private class LambdaCtx(
        val expr: LambdaExpr,
        val baseScopeDepth: Int,
        val parent: LambdaCtx?,
        /** lambda 标签（`name@{ ... }`）；`leave@name` 据此定位。 */
        val label: String? = null,
        var color: Color = Color.Fun,
        var retType: SemaType? = null,
        var hasReturn: Boolean = false,
        var hasFail: Boolean = false,
        val captures: MutableMap<Symbol, Capture> = IdentityHashMap(),
    )

    private val lambdaCtxs = ArrayDeque<LambdaCtx>()

    private class Access {
        val reads: MutableSet<Symbol> = Collections.newSetFromMap(IdentityHashMap())
        val writes: MutableSet<Symbol> = Collections.newSetFromMap(IdentityHashMap())
    }

    private val argumentAccess = ArrayDeque<Access>()

    fun check(p: Program): Program {
        // 注入 CastErr(as? 的错误类型;保留名,用户同名声明会被重复检查拦截)。
        val program = p.copy(
            decls = listOf<Decl>(
                VariantTypeDecl(
                    "CastErr",
                    listOf(VariantDecl("overflow", null, Span.none)),
                    Span.none
                ),
                VariantTypeDecl(
                    "ParseErr",
                    listOf(VariantDecl("invalid", null, Span.none)),
                    Span.none
                ),
            ) + p.decls
        )
        functions["print"] = BuiltinSymbol(
            "print",
            SemaType.Fun(listOf(SemaType.I32), SemaType.Unit, Color.Act),
        )
        functions["array"] = BuiltinSymbol(
            "array",
            SemaType.Fun(listOf(SemaType.I32), SemaType.Array(SemaType.I32), Color.Fun),
        )
        functions["len"] = BuiltinSymbol(
            "len",
            SemaType.Fun(listOf(SemaType.Array(SemaType.I32)), SemaType.I32, Color.Fun),
        )
        functions["codepoint"] = BuiltinSymbol(
            "codepoint",
            SemaType.Fun(listOf(SemaType.Char), SemaType.I32, Color.Fun),
        )
        functions["chr"] = BuiltinSymbol(
            "chr",
            SemaType.Fun(listOf(SemaType.I32), SemaType.Char, Color.Fun),
        )
        for ((n, sig) in listOf(
            "abs" to SemaType.Fun(listOf(SemaType.I32), SemaType.I32, Color.Fun),
            "min" to SemaType.Fun(listOf(SemaType.I32, SemaType.I32), SemaType.I32, Color.Fun),
            "max" to SemaType.Fun(listOf(SemaType.I32, SemaType.I32), SemaType.I32, Color.Fun),
            "substr" to SemaType.Fun(listOf(SemaType.Str, SemaType.I32, SemaType.I32), SemaType.Str, Color.Fun),
            "upper" to SemaType.Fun(listOf(SemaType.Str), SemaType.Str, Color.Fun),
            "lower" to SemaType.Fun(listOf(SemaType.Str), SemaType.Str, Color.Fun),
            "trim" to SemaType.Fun(listOf(SemaType.Str), SemaType.Str, Color.Fun),
            "starts_with" to SemaType.Fun(listOf(SemaType.Str, SemaType.Str), SemaType.Bool, Color.Fun),
            "ends_with" to SemaType.Fun(listOf(SemaType.Str, SemaType.Str), SemaType.Bool, Color.Fun),
            "push" to SemaType.Fun(
                listOf(SemaType.Array(SemaType.I32), SemaType.I32),
                SemaType.Array(SemaType.I32), Color.Fun,
            ),
            "find" to SemaType.Fun(listOf(SemaType.Str, SemaType.Str), SemaType.I32, Color.Fun),
            "contains" to SemaType.Fun(listOf(SemaType.Str, SemaType.Str), SemaType.Bool, Color.Fun),
            "slice" to SemaType.Fun(
                listOf(SemaType.Array(SemaType.I32), SemaType.I32, SemaType.I32),
                SemaType.Array(SemaType.I32), Color.Fun,
            ),
            "parse" to SemaType.Fun(listOf(SemaType.Str), SemaType.I32, Color.Fun),
            "concat" to SemaType.Fun(
                listOf(SemaType.Array(SemaType.I32), SemaType.Array(SemaType.I32)),
                SemaType.Array(SemaType.I32), Color.Fun,
            ),
        )) {
            functions[n] = BuiltinSymbol(n, sig as SemaType.Fun)
        }
        functions["bytes"] = BuiltinSymbol(
            "bytes",
            SemaType.Fun(listOf(SemaType.Str), SemaType.Array(SemaType.I32), Color.Fun),
        )
        functions["str"] = BuiltinSymbol(
            "str",
            SemaType.Fun(listOf(SemaType.Char), SemaType.Str, Color.Fun),
        )
        functions["is_ascii"] = BuiltinSymbol(
            "is_ascii",
            SemaType.Fun(listOf(SemaType.Char), SemaType.Bool, Color.Fun),
        )
        // as? 的内建错误类型(保留名):注入为普通 variant,走全部既有管道
        // (flat 判定、or/fail/match、Result 下降)。
        for (decl in program.decls) {
            diagnostics.pushFile(program.declFiles[decl])
            try {
                when (decl) {
                    is StructDecl -> {
                        if (decl.name in structs || decl.name in marks) {
                            diagnostics.error(Category.Name, decl.span, "重复的结构体 ${decl.name}")
                        }
                        structs[decl.name] = StructSymbol(decl.name, decl.fields).also {
                            it.declSpan = decl.span; it.declFile = program.declFiles[decl]
                        }
                    }

                    is FunDecl -> {
                        if (decl.name in functions) {
                            diagnostics.error(Category.Name, decl.span, "重复的函数 ${decl.name}")
                        }
                        val params = decl.params.map { resolveType(it.type) }
                        val ret = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
                        decl.semaReturnType = ret
                        decl.semaParams = params
                        functions[decl.name] = FunSymbol(
                            decl.name,
                            SemaType.Fun(params, ret, decl.color, unwrapTypeAst(decl.returnType) is OrType),
                            decl.color,
                            decl.params.map { it.kind },
                        ).also { it.declSpan = decl.span; it.declFile = program.declFiles[decl] }
                    }

                    is DefConstDecl -> {
                        // 带类型:直接登记。省略类型(顶层 val):先占位,登记遍结束后
                        // 按声明序推导回填——常量之间的引用必须先声明。
                        val ty = decl.type?.let { resolveType(it) } ?: SemaType.Error
                        constants[decl.name] = ConstSymbol(decl.name, ty, decl.value).also {
                            it.declSpan = decl.span; it.declFile = program.declFiles[decl]
                        }
                    }

                    is MarkDecl -> {
                        if (decl.name in marks || decl.name in structs || decl.name in variantTypes) {
                            diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
                        }
                        marks[decl.name] = MarkSymbol(decl.name)
                    }

                    is VariantTypeDecl -> {
                        if (decl.name in variantTypes || decl.name in structs || decl.name in marks) {
                            diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
                        }
                        val vs = decl.variants.mapIndexed { i, v ->
                            if (v.name in variants) diagnostics.error(Category.Name, v.span, "重复的变体 ${v.name}")
                            val payload = v.payload?.let { resolveType(it) }
                            // 载荷域:≤64 位数值标量/bool/char,或对象(string/数组/struct/variant/闭包)。
                            if (payload != null && payload !is SemaType.Error && !isArrayElemAllowed(payload)) {
                                diagnostics.error(
                                    Category.Unimplemented, v.span,
                                    "变体载荷只支持数值标量(≤64 位)/bool/char 或对象(string/数组/struct/variant/闭包)",
                                )
                            }
                            if (payload is SemaType.Bits && payload.width > 64) {
                                diagnostics.error(Category.Unimplemented, v.span, "变体载荷第一版不支持超过 64 位的宽度")
                            }
                            v.semaPayload = payload
                            VariantSymbol(v.name, decl.name, i, payload).also {
                                it.declSpan = v.span; it.declFile = program.declFiles[decl]; variants[v.name] = it
                            }
                        }
                        variantTypes[decl.name] = VariantTypeSymbol(decl.name, vs).also {
                            it.declSpan = decl.span; it.declFile = program.declFiles[decl]
                        }
                    }

                    is EnumDecl -> {
                        if (decl.name in variantTypes || decl.name in structs || decl.name in marks) {
                            diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
                        }
                        checkEnumTable(decl)
                    }

                    is UseDecl -> diagnostics.error(Category.Syntax, decl.span, "use 未展开")
                    is UnsupportedDecl -> diagnostics.error(Category.Unimplemented, decl.span, decl.reason)
                }
            } finally {
                diagnostics.popFile()
            }
        }
        // 顶层 val 省略类型:按声明序推导回填(后声明的常量可引用先声明的)。
        for (decl in program.decls.filterIsInstance<DefConstDecl>()) {
            diagnostics.pushFile(program.declFiles[decl])
            try {
                if (decl.type == null) {
                    val savedColor = currentColor
                    currentColor = Color.Def
                    val inferred = expr(decl.value as? StandardExpr ?: continue)
                    currentColor = savedColor
                    decl.semaType = inferred
                    constants[decl.name] = ConstSymbol(decl.name, inferred, decl.value).also {
                        it.declSpan = decl.span; it.declFile = program.declFiles[decl]
                    }
                } else {
                    decl.semaType = constants[decl.name]?.type
                }
            } finally {
                diagnostics.popFile()
            }
        }
        for (decl in program.decls) {
            diagnostics.pushFile(program.declFiles[decl])
            try {
                when (decl) {
                    is StructDecl -> decl.fields.forEach {
                        val t = resolveType(it.type)
                        it.sema = t
                        if (t is SemaType.Or) {
                            diagnostics.error(
                                Category.Unimplemented,
                                it.span,
                                "Result 字段布局尚未实现；请先使用局部变量或参数保存 Result"
                            )
                        }
                        if (t == SemaType.Name) {
                            diagnostics.error(
                                Category.Unimplemented, it.span, "name 字段布局尚未实现；请先使用局部变量或参数保存 name"
                            )
                        }
                        // 标量字段域:record/MIXED 槽当前只支持 4 字节标量(i32/char/bool);
                        // 其余宽度与浮点字段在下降层没有对应存储路径,在此点名拒绝,
                        // 避免放过后以编译器内部错误(LowCheck)收场。
                        val scalarFieldOk = t == SemaType.Char || t == SemaType.Bool ||
                            (t is SemaType.Bits && t.width == 32 && t.arith != NumArith.Float)
                        if (!scalarFieldOk && !isObjType(t) && t !is SemaType.Error &&
                            t !is SemaType.Or && t != SemaType.Name
                        ) {
                            diagnostics.error(
                                Category.Unimplemented, it.span,
                                "struct 标量字段当前仅支持 i32/char/bool（对象字段不受限）",
                            )
                        }
                    }

                    is FunDecl -> checkFun(decl)
                    is DefConstDecl -> {
                        val savedColor = currentColor
                        currentColor = Color.Def
                        val ty = expr(decl.value as? StandardExpr ?: throw IllegalStateException())
                        currentColor = savedColor
                        decl.semaType = constants[decl.name]!!.type
                        expect(decl.value.span, constants[decl.name]!!.type, ty)
                    }

                    else -> Unit
                }
            } finally {
                diagnostics.popFile()
            }
        }
        validateNonLocalReturns(program)
        // 类型表暴露给消费方(LSP 类型名悬停/跳转)。
        program.typeSymbols.putAll(structs)
        program.typeSymbols.putAll(variantTypes)
        program.typeSymbols.putAll(marks)
        return program
    }

    // ----- 非局部 return/fail 的位置检查 -----
    //
    // return/fail 要跳出 lambda 帧，目标帧必须存活。实现上只接受两种位置：
    // 直接作为具名高阶函数实参，且该形参在函数体内只被同步调用（不存储、不返回、不逃逸）。
    // 其余位置一律拒绝，避免 lambda 被保存后跳到已失效的外层帧。

    private lateinit var funDeclsByName: Map<String, FunDecl>

    private fun validateNonLocalReturns(program: Program) {
        funDeclsByName = program.decls.filterIsInstance<FunDecl>().associateBy { it.name }
        for (decl in program.decls) {
            diagnostics.pushFile(program.declFiles[decl])
            try {
                if (decl is FunDecl) validateBlock(decl.body, parentSafe = true)
            } finally {
                diagnostics.popFile()
            }
        }
    }

    private fun validateBlock(block: Block, parentSafe: Boolean) {
        for (stmt in block.stmts) validateStmt(stmt, parentSafe)
    }

    private fun validateStmt(stmt: Stmt, parentSafe: Boolean) {
        when (stmt) {
            is BindStmt -> validateExpr(stmt.value, parentSafe, safePosition = false)
            is AssignStmt -> {
                validateLValue(stmt.target, parentSafe)
                validateExpr(stmt.value, parentSafe, safePosition = false)
            }

            is IfStmt -> {
                validateExpr(stmt.cond, parentSafe, safePosition = false)
                validateBlock(stmt.thenBlock, parentSafe)
                stmt.elseBlock?.let { validateBlock(it, parentSafe) }
            }

            is WhileStmt -> {
                validateExpr(stmt.cond, parentSafe, safePosition = false)
                validateBlock(stmt.body, parentSafe)
            }

            is ForStmt -> {
                validateExpr(stmt.start, parentSafe, safePosition = false)
                stmt.end?.let { validateExpr(it, parentSafe, safePosition = false) }
                validateBlock(stmt.body, parentSafe)
            }

            is ReturnStmt -> stmt.value?.let { validateExpr(it, parentSafe, safePosition = false) }
            is LeaveStmt -> stmt.value?.let { validateExpr(it, parentSafe, safePosition = false) }
            is ExprStmt -> validateExpr(stmt.expr, parentSafe, safePosition = false)
            is BreakStmt, is ContinueStmt, is UnsupportedStmt -> Unit
        }
    }

    private fun validateLValue(lv: LValue, parentSafe: Boolean) {
        when (lv) {
            is NameLValue -> Unit
            is FieldLValue -> validateLValue(lv.receiver, parentSafe)
            is IndexLValue -> {
                validateLValue(lv.receiver, parentSafe)
                validateExpr(lv.index, parentSafe, safePosition = false)
            }

            is DerefLValue -> validateExpr(lv.expr, parentSafe, safePosition = false)
        }
    }

    private fun validateExpr(expr: Expr, parentSafe: Boolean, safePosition: Boolean) {
        when (expr) {
            is LambdaExpr -> {
                val safe = parentSafe && safePosition
                // return/fail 飞向具名函数：整条祖先链都必须存活（parentSafe）。
                if (expr.hasNonLocalExit && !safe) {
                    diagnostics.error(
                        Category.Unimplemented,
                        expr.span,
                        "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数",
                    )
                }
                // leave@outer 只依赖目标 lambda 存活：只要本 lambda 被同步调用即可；
                // 中间 lambda 也会被标记并在各自位置单独检查。
                if (expr.hasLambdaExit && !safePosition) {
                    diagnostics.error(
                        Category.Unimplemented,
                        expr.span,
                        "带跨 lambda leave 的 lambda 只能直接传给不会保存该回调的具名函数",
                    )
                }
                validateBlock(expr.body, safe)
                expr.tailExpr?.let { validateExpr(it, safe, safePosition = false) }
            }

            is GroupExpr -> validateExpr(expr.inner, parentSafe, safePosition)
            is WrapExpr -> validateExpr(expr.inner, parentSafe, safePosition = false)
            is ResultExpr -> expr.args.forEach { validateExpr(it, parentSafe, safePosition = false) }
            is UnaryMinus -> validateExpr(expr.inner, parentSafe, safePosition = false)
            is BitNotExpr -> validateExpr(expr.inner, parentSafe, safePosition = false)
            is CastExpr -> validateExpr(expr.inner, parentSafe, safePosition = false)
            is BinaryExpr -> {
                validateExpr(expr.left, parentSafe, safePosition = false)
                validateExpr(expr.right, parentSafe, safePosition = false)
            }

            is FieldExpr -> validateExpr(expr.receiver, parentSafe, safePosition = false)
            is IndexExpr -> {
                validateExpr(expr.receiver, parentSafe, safePosition = false)
                validateExpr(expr.index, parentSafe, safePosition = false)
            }

            is CallExpr -> validateCall(expr, parentSafe)
            is NewExpr -> expr.fields.forEach { validateExpr(it.second, parentSafe, safePosition = false) }
            is ArrayLit -> expr.elements.forEach { validateExpr(it, parentSafe, safePosition = false) }
            is MatchExpr -> {
                validateExpr(expr.scrutinee, parentSafe, safePosition = false)
                expr.arms.forEach { validateExpr(it.result, parentSafe, safePosition = false) }
            }

            is CatchExpr -> {
                validateExpr(expr.left, parentSafe, safePosition = false)
                validateExpr(expr.right, parentSafe, safePosition = false)
            }

            is IfExpr -> {
                validateExpr(expr.cond, parentSafe, safePosition = false)
                validateBlock(expr.thenBlock, parentSafe)
                expr.elseBlock?.let { validateBlock(it, parentSafe) }
            }

            is BlockExpr -> validateBlock(expr.block, parentSafe)
            is FailExpr, is NameExpr, is IntLit, is FloatLit, is BoolLit, is CharLit, is StringLit, is UnsupportedExpr -> Unit
        }
    }

    private fun validateCall(expr: CallExpr, parentSafe: Boolean) {
        val callee = unwrapGroup(expr.callee)
        val fn = when (callee) {
            is NameExpr -> callee.symbol as? FunSymbol
            else -> null
        }
        validateExpr(callee, parentSafe, safePosition = false)
        val decl = fn?.let { funDeclsByName[it.name] }
        expr.args.forEachIndexed { i, arg ->
            val paramSafe = decl != null && !paramEscapes(decl, i, mutableSetOf())
            validateExpr(arg, parentSafe, safePosition = paramSafe)
        }
    }

    /** 该函数是否可能在返回后仍持有第 index 个形参（存储、返回、捕获或传给未知函数）。 */
    private fun paramEscapes(decl: FunDecl, index: Int, visiting: MutableSet<String>): Boolean {
        val p = decl.params.getOrNull(index) ?: return true
        if (p.kind != BindKind.Val) return true
        if (!visiting.add(decl.name)) return true
        val esc = EscapeScan(decl.params[index].name)
        esc.scanBlock(decl.body)
        visiting.remove(decl.name)
        return esc.escaped
    }

    private inner class EscapeScan(private val paramName: String) {
        var escaped = false
        private var paramDepth = 0

        private fun isParam(e: Expr): Boolean {
            val n = unwrapGroup(e as? StandardExpr ?: throw IllegalStateException())
            return n is NameExpr && n.name == paramName && (n.symbol is ParamSymbol)
        }

        fun scanBlock(block: Block) {
            block.stmts.forEach(::scanStmt)
        }

        private fun scanStmt(stmt: Stmt) {
            if (escaped) return
            when (stmt) {
                is BindStmt -> if (containsParam(stmt.value)) escaped = true else scanExpr(stmt.value)
                is AssignStmt -> {
                    if (containsParam(stmt.value)) escaped = true else scanExpr(stmt.value)
                    scanLValue(stmt.target)
                }

                is IfStmt -> {
                    scanExpr(stmt.cond)
                    scanBlock(stmt.thenBlock)
                    stmt.elseBlock?.let { scanBlock(it) }
                }

                is WhileStmt -> {
                    scanExpr(stmt.cond)
                    scanBlock(stmt.body)
                }

                is ForStmt -> {
                    scanExpr(stmt.start)
                    stmt.end?.let(::scanExpr)
                    scanBlock(stmt.body)
                }

                is ReturnStmt -> if (stmt.value != null && containsParam(stmt.value)) {
                    escaped = true
                } else {
                    stmt.value?.let(::scanExpr)
                }

                is LeaveStmt -> if (stmt.value != null && containsParam(stmt.value)) {
                    escaped = true
                } else {
                    stmt.value?.let(::scanExpr)
                }

                is ExprStmt -> scanExpr(stmt.expr)
                is BreakStmt, is ContinueStmt, is UnsupportedStmt -> Unit
            }
        }

        private fun scanLValue(lv: LValue) {
            if (escaped) return
            when (lv) {
                is NameLValue -> Unit
                is FieldLValue -> scanLValue(lv.receiver)
                is IndexLValue -> {
                    scanLValue(lv.receiver)
                    scanExpr(lv.index)
                }

                is DerefLValue -> scanExpr(lv.expr)
            }
        }

        private fun scanExpr(expr: Expr) {
            if (escaped) return
            when (expr) {
                is CallExpr -> {
                    val callee = unwrapGroup(expr.callee)
                    if (isParam(callee)) {
                        // 直接调用回调是安全用法。
                    } else {
                        scanExpr(callee)
                    }
                    expr.args.forEach { arg ->
                        if (isParam(arg)) escaped = true else scanExpr(arg)
                    }
                }

                is FieldExpr -> if (isParam(expr.receiver)) escaped = true else scanExpr(expr.receiver)
                is IndexExpr -> {
                    if (isParam(expr.receiver)) escaped = true else scanExpr(expr.receiver)
                    scanExpr(expr.index)
                }

                is NewExpr -> expr.fields.forEach { (_, v) -> if (containsParam(v)) escaped = true else scanExpr(v) }
                is ArrayLit -> expr.elements.forEach { if (containsParam(it)) escaped = true else scanExpr(it) }
                is LambdaExpr -> if (containsParamBlock(expr.body) || expr.tailExpr?.let { containsParam(it) } == true) {
                    escaped = true
                }

                is GroupExpr -> scanExpr(expr.inner)
                is WrapExpr -> scanExpr(expr.inner)
                is ResultExpr -> expr.args.forEach { if (containsParam(it)) escaped = true else scanExpr(it) }
                is UnaryMinus -> scanExpr(expr.inner)
                is BitNotExpr -> scanExpr(expr.inner)
                is CastExpr -> scanExpr(expr.inner)
                is BinaryExpr -> {
                    if (containsParam(expr.left) || containsParam(expr.right)) escaped = true
                    scanExpr(expr.left)
                    scanExpr(expr.right)
                }

                is MatchExpr -> {
                    if (containsParam(expr.scrutinee)) escaped = true
                    scanExpr(expr.scrutinee)
                    expr.arms.forEach { scanExpr(it.result) }
                }

                is CatchExpr -> {
                    scanExpr(expr.left)
                    scanExpr(expr.right)
                }

                is IfExpr -> {
                    scanExpr(expr.cond)
                    scanBlock(expr.thenBlock)
                    expr.elseBlock?.let { scanBlock(it) }
                }

                is BlockExpr -> scanBlock(expr.block)
                is FailExpr -> expr.value?.let { if (containsParam(it)) escaped = true else scanExpr(it) }
                is NameExpr -> if (isParam(expr)) escaped = true
                is IntLit, is FloatLit, is BoolLit, is CharLit, is StringLit, is UnsupportedExpr -> Unit
            }
        }

        private fun containsParamBlock(block: Block): Boolean {
            val old = escaped
            escaped = false
            val before = paramDepth
            paramDepth++
            scanBlock(block)
            val found = escaped
            paramDepth = before
            escaped = old
            return found
        }

        private fun containsParam(expr: Expr): Boolean {
            val old = escaped
            escaped = false
            scanExpr(expr)
            val found = escaped
            escaped = old
            return found
        }
    }

    /** 校验声明 / lambda 的前缀修饰：未知报错，`inline` 记录策略但暂未实现，给出警告。 */
    private fun validateAnnotations(annotations: List<Modifier>) {
        for (a in annotations) {
            when (a.name) {
                "inline" -> diagnostics.warning(
                    Category.Unimplemented, a.span,
                    "@inline 已记为强制内联策略；强制内联尚未实现，本次未内联",
                )

                else -> diagnostics.error(Category.Syntax, a.span, "未知的修饰 @${a.name}")
            }
        }
    }

    private fun checkFun(decl: FunDecl) {
        validateAnnotations(decl.annotations)
        currentColor = decl.color
        currentFun = decl
        currentReturn = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
        push()
        for (p in decl.params) {
            if (decl.color == Color.Fun && p.kind == BindKind.Mut) {
                diagnostics.error(Category.Effect, p.span, "fun 不能接收 mut")
            }
            if (decl.color == Color.Def && p.kind != BindKind.Val) {
                diagnostics.error(Category.Effect, p.span, "def 只接受 val 参数")
            }
            val pty = resolveType(p.type)
            if (p.kind == BindKind.Mut && pty is SemaType.Or) {
                diagnostics.error(Category.Result, p.span, "Result 不支持 mut 别名")
            }
            requireMarkVal(p.kind, pty, p.span)
            define(ParamSymbol(p.name, pty, p.kind), p.span)
        }
        block(decl.body)
        pop()
        currentFun = null
    }

    private fun block(block: Block) {
        push()
        for (stmt in block.stmts) stmt(stmt)
        pop()
    }

    private fun enterLoop(span: Span, label: String?) {
        if (label != null && label in loopLabels) {
            diagnostics.error(Category.Syntax, span, "标签 $label 已在当前作用域内")
        }
        loopLabels.addLast(label)
        loopDepth++
    }

    private fun exitLoop() {
        loopLabels.removeLast()
        loopDepth--
    }

    /** break / continue 的标签检查：无标签要求处于循环内，有标签要求能解析到外层循环。 */
    private fun checkJump(span: Span, keyword: String, label: String?) {
        if (label == null) {
            if (loopDepth == 0) diagnostics.error(Category.Syntax, span, "$keyword 只能用在循环里")
            return
        }
        if (label !in loopLabels) {
            diagnostics.error(Category.Syntax, span, "找不到可跳转的循环标签 $label（$keyword）")
        }
    }

    private fun stmt(stmt: Stmt, resultValue: Boolean = false, expected: SemaType? = null) {
        when (stmt) {
            is BindStmt -> {
                if (stmt.kind == BindKind.Mut) noteActEffect(stmt.span, "fun 里不能使用 mut")
                val declaredTy = stmt.type?.let { resolveType(it) }
                val valueTy = expr(stmt.value, expected = declaredTy)
                val ty = declaredTy ?: valueTy
                if (stmt.kind == BindKind.Mut && ty is SemaType.Or) {
                    diagnostics.error(Category.Result, stmt.span, "Result 不支持 mut 别名")
                }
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
                enterLoop(stmt.span, stmt.label)
                block(stmt.body)
                exitLoop()
            }

            is ForStmt -> {
                if (stmt.end != null) {
                    expect(stmt.start.span, SemaType.I32, expr(stmt.start))
                    expect(stmt.end.span, SemaType.I32, expr(stmt.end))
                } else {
                    val t = expr(stmt.start)
                    if (t !is SemaType.Array && t != SemaType.Str) {
                        diagnostics.error(Category.Type, stmt.start.span, "for-in 只支持数组或 string")
                    }
                    push()
                    define(LocalSymbol(stmt.name, elemType(t), BindKind.Var), stmt.span)
                    enterLoop(stmt.span, stmt.label)
                    block(stmt.body)
                    exitLoop()
                    pop()
                    return
                }
                push()
                define(LocalSymbol(stmt.name, SemaType.I32, BindKind.Var), stmt.span)
                enterLoop(stmt.span, stmt.label)
                block(stmt.body)
                exitLoop()
                pop()
            }

            is ReturnStmt -> {
                if (stmt.label != null && stmt.label != currentFun?.name) {
                    diagnostics.error(
                        Category.Syntax, stmt.span,
                        "return@${stmt.label} 只能指向当前具名函数（跨具名函数暂不支持）",
                    )
                }
                val ty = stmt.value?.let { expr(it, expected = currentReturn) } ?: SemaType.Unit
                expectReturn(stmt.span, ty)
                lambdaCtxs.lastOrNull()?.let { ctx ->
                    ctx.hasReturn = true
                    ctx.expr.returnTarget = currentFun
                }
            }

            is LeaveStmt -> {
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
                if (ctx !== lambdaCtxs.last()) {
                    // 跨 lambda 退出：当前 lambda 到目标 lambda（不含目标）之间的 lambda
                    // 都会把控制流经目标帧带走，因此都不得逃逸（目标帧须存活）。
                    for (i in lambdaCtxs.size - 1 downTo 0) {
                        if (lambdaCtxs[i] === ctx) break
                        lambdaCtxs[i].expr.hasLambdaExit = true
                    }
                }
                val ty = stmt.value?.let { expr(it) } ?: SemaType.Unit
                mergeLambdaExit(ctx, stmt.span, ty)
            }

            is BreakStmt -> checkJump(stmt.span, "break", stmt.label)

            is ContinueStmt -> checkJump(stmt.span, "continue", stmt.label)

            is ExprStmt -> {
                val ty = expr(stmt.expr, expected = expected)
                if (ty is SemaType.Or && !resultValue) diagnostics.error(
                    Category.Result, stmt.span, "不能丢弃 Result，请使用 or 处理或保存结果"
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
                                        diagnostics.error(
                                            Category.Effect,
                                            stmt.expr.span,
                                            "函数调用结果未被使用：无副作用的操作不能作为语句"
                                        )
                                    }
                                }

                                is BuiltinSymbol -> {
                                    if (sym.type.color != Color.Act) {
                                        diagnostics.error(
                                            Category.Effect,
                                            stmt.expr.span,
                                            "函数调用结果未被使用：无副作用的操作不能作为语句"
                                        )
                                    }
                                }

                                else -> Unit
                            }
                        }

                        is BinaryExpr -> {
                            diagnostics.error(
                                Category.Effect, stmt.expr.span, "表达式结果未被使用：无副作用的操作不能作为语句"
                            )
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
                if (fieldTy is SemaType.Array || fieldTy is SemaType.Struct || fieldTy == SemaType.Str) {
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

                    recv !is SemaType.Array -> {
                        expr(t.index)
                        diagnostics.error(Category.Type, t.span, "只能对数组下标赋值")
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
            if (recv !is SemaType.Array && recv != SemaType.Str) {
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

    private fun expr(expr: StandardExpr, allowImmediate: Boolean = false, expected: SemaType? = null): SemaType {
        val ty = when (expr) {
            is IntLit -> intLitType(expr, expected)
            is BoolLit -> SemaType.Bool
            is FloatLit -> floatLitType(expr, expected)
            is StringLit -> SemaType.Str
            is CharLit -> SemaType.Char
            is NameExpr -> {
                val found = lookupScoped(expr.name, expr.span)
                val s = found?.first
                if (s != null) unusedResults.remove(s)
                if (s is LocalSymbol || s is ParamSymbol) argumentAccess.forEach { it.reads.add(s) }
                expr.symbol = s
                if (found != null) noteCapture(s!!, found.second, expr.span)
                if (s is VariantSymbol && s.payload != null) {
                    diagnostics.error(Category.Type, expr.span, "${s.name} 需要参数")
                }
                when (s) {
                    is FunSymbol -> {
                        if (s.paramKinds.any { it != BindKind.Val }) {
                            diagnostics.error(Category.Unimplemented, expr.span, "带 var/mut 参数的函数不能作为函数值")
                            SemaType.Error
                        } else if (s.type.params.any { it is SemaType.Mark } || s.type.ret is SemaType.Mark) {
                            diagnostics.error(Category.Unimplemented, expr.span, "带 mark 的函数不能作为函数值")
                            SemaType.Error
                        } else s.type
                    }

                    is BuiltinSymbol -> {
                        diagnostics.error(Category.Unimplemented, expr.span, "内建函数值尚未实现")
                        SemaType.Error
                    }

                    else -> s?.type ?: SemaType.Error
                }
            }

            is GroupExpr -> expr(expr.inner, allowImmediate, expected)
            is ResultExpr -> resultExpr(expr, expected)
            is WrapExpr -> {
                val innerTy = expr(expr.inner, allowImmediate = true)
                if (!immediateCall(expr.inner)) {
                    diagnostics.error(
                        Category.Result, expr.span, "wrap 只能用于返回 T or E 的调用，不能重复封装普通 Result"
                    )
                    SemaType.Error
                } else innerTy
            }

            is UnaryMinus -> {
                // 期望透传给内侧无后缀字面量(or -1 的 -1 适配 ok 类型);
                // 无符期望下取负仍由能力检查拒绝。
                val t = expr(expr.inner, expected = expected?.takeIf { e -> e is SemaType.Bits })
                // 取负要求算术能力(浮点/有符号整数;无符号取负无值语义)。
                val ok = t is SemaType.Bits && (t.arith == NumArith.Float || t.arith == NumArith.Signed)
                if (!ok) {
                    diagnostics.error(Category.Type, expr.span, "该类型不能取负")
                    SemaType.Error
                } else t
            }

            is BitNotExpr -> {
                val t = expr(expr.inner)
                // 按位非要求 bitwise 能力(整数开、浮点关)。
                val ok = t is SemaType.Bits && t.bitwise
                if (!ok) {
                    diagnostics.error(Category.Type, expr.span, "该类型不支持按位运算")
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

                    expr.op == CastOp.AsQ -> castFallible(expr, from, to)

                    from == SemaType.Char && isNumeric(to) -> {
                        castOpMatches(expr, from, to)
                        to
                    }

                    !isNumeric(from) || !isNumeric(to) -> {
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

            is BinaryExpr -> binary(expr)
            is FieldExpr -> fieldType(expr(expr.receiver), expr.field, expr.span) ?: SemaType.Error
            is IndexExpr -> {
                val recv = expr(expr.receiver)
                expect(expr.index.span, SemaType.I32, expr(expr.index))
                if (recv !is SemaType.Array && recv != SemaType.Str) {
                    diagnostics.error(Category.Type, expr.span, "只能对数组或 string 取下标")
                    SemaType.Error
                } else elemType(recv)
            }

            is CallExpr -> call(expr, allowImmediate, expected)
            is NewExpr -> newExpr(expr)
            is ArrayLit -> arrayLit(expr, expected)
            is MatchExpr -> matchExpr(expr, expected)
            is CatchExpr -> catchExpr(expr)
            is IfExpr -> ifExpr(expr, expected)
            is BlockExpr -> blockValue(expr.block, expected)
            is FailExpr -> failExpr(expr)
            is LambdaExpr -> lambdaExpr(expr)
            is UnsupportedExpr -> {
                diagnostics.error(Category.Unimplemented, expr.span, expr.reason)
                SemaType.Error
            }
        }
        expr.type = ty
        return ty
    }

    /** 无后缀数值字面量(协同判定用)。 */
    private fun unsuffixedLiteral(e: StandardExpr): Boolean =
        (e is IntLit && e.tag == null) || (e is FloatLit && e.tag == null)

    /** 把无后缀字面量重解释到目标类型(值域检查后回填 type);不适用则返回 null。 */
    private fun adaptLiteral(e: StandardExpr, target: SemaType.Bits): SemaType? = when {
        e is IntLit && e.tag == null && target.arith != NumArith.Float ->
            if (fitsInt(e.value, target)) {
                e.type = target
                target
            } else {
                diagnostics.error(Category.Type, e.span, "字面量 ${e.value} 超出 ${typeNameOf(target)} 值域")
                SemaType.Error
            }

        e is FloatLit && e.tag == null && target.arith == NumArith.Float -> {
            e.type = target
            target
        }

        else -> null
    }

    private fun binary(expr: BinaryExpr): SemaType {
        val l0 = expr(expr.left)
        // 双侧字面量协同:无后缀字面量按对侧数值类型适配(a + 1、1 + a_i64 同样工作)。
        // 仅算术与按位——移位量恒 i32、比较走自身的提升规则、逻辑是 bool,都不参与。
        val literalCoOp = expr.op in setOf(
            BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div,
            BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor,
        )
        val rHint = (l0 as? SemaType.Bits)?.takeIf { literalCoOp && unsuffixedLiteral(expr.right) }
        val r = expr(expr.right, expected = rHint)
        var l = l0
        if (literalCoOp && l0 != r && unsuffixedLiteral(expr.left) && r is SemaType.Bits) {
            adaptLiteral(expr.left, r)?.let { l = it }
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
            BinOp.Eq, BinOp.Ne -> {
                val nameCompare = (l == SemaType.Name && r == SemaType.Name) ||
                    (l == SemaType.Name && r == SemaType.Str) || (l == SemaType.Str && r == SemaType.Name)
                if (nameCompare) SemaType.Bool
                else if (promoteCompare(l, r) != null) SemaType.Bool
                else {
                    if (l != r) expect(expr.right.span, l, r)
                    when (l) {
                        SemaType.I32, SemaType.I64, SemaType.U8, SemaType.F64, SemaType.Bool, SemaType.Char,
                        is SemaType.Array, SemaType.Str, is SemaType.Struct, is SemaType.Variant -> SemaType.Bool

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

    private fun call(expr: CallExpr, allowImmediate: Boolean, expected: SemaType? = null): SemaType {
        val direct = unwrapGroup(expr.callee)
        if (direct is NameExpr) {
            val sym = lookup(direct.name, direct.span) ?: run {
                expr.args.forEach { expr(it) }
                return SemaType.Error
            }
            direct.symbol = sym
            return when (sym) {
                is BuiltinSymbol -> builtinCall(sym.name, expr, expr.args, expected)
                is VariantSymbol -> variantCall(sym, expr, expr.args)
                is FunSymbol -> directCall(sym.name, sym, expr, expr.args, allowImmediate)
                is LocalSymbol, is ParamSymbol -> {
                    val ty = expr(direct)
                    if (ty is SemaType.Fun) functionValueCall(expr, ty, expr.args, allowImmediate)
                    else {
                        diagnostics.error(Category.Name, expr.span, "${sym.name} 不是函数")
                        expr.args.forEach { expr(it) }
                        SemaType.Error
                    }
                }

                else -> {
                    diagnostics.error(Category.Name, expr.span, "${direct.name} 不是函数")
                    expr.args.forEach { expr(it) }
                    SemaType.Error
                }
            }
        }
        if (direct is FieldExpr) {
            // 成员调用仍是 UFCS 语法糖；函数值字段留待成员/字段调用规则明确。
            val sym = lookupQuiet(direct.field)
            if (sym is FunSymbol) {
                return directCall(sym.name, sym, expr, listOf(direct.receiver) + expr.args, allowImmediate)
            }
            if (sym is BuiltinSymbol) {
                return builtinCall(sym.name, expr, listOf(direct.receiver) + expr.args, expected)
            }
            if (sym != null) {
                diagnostics.error(Category.Name, expr.span, "${direct.field} 不是函数")
                expr(direct.receiver)
                expr.args.forEach { expr(it) }
                return SemaType.Error
            }
            // f 不是全局名字：receiver.f(…) 的 f 可能是函数值字段（闭包），
            // 按函数值调用；否则维持“未定义的名字”。
            val calleeTy = expr(direct)
            expr.args.forEach { expr(it) }
            if (calleeTy is SemaType.Fun) {
                return functionValueCall(expr, calleeTy, expr.args, allowImmediate)
            }
            if (calleeTy != SemaType.Error) {
                diagnostics.error(Category.Name, expr.span, "${direct.field} 不是函数")
            }
            return SemaType.Error
        }
        val calleeTy = expr(expr.callee)
        if (calleeTy is SemaType.Fun) return functionValueCall(expr, calleeTy, expr.args, allowImmediate)
        diagnostics.error(Category.Syntax, expr.span, "只能调用函数、函数值或 receiver.f(…)")
        expr.args.forEach { expr(it) }
        return SemaType.Error
    }

    private fun builtinCall(
        name: String,
        expr: CallExpr,
        args: List<StandardExpr>,
        expected: SemaType? = null
    ): SemaType {
        if (name == "print") {
            noteActEffect(expr.span, "fun 不能调用 act（print）")
            if (args.size != 1) diagnostics.error(Category.Type, expr.span, "print 期望 1 个参数")
            else {
                val t = expr(args[0])
                when {
                    t is SemaType.Or -> diagnostics.error(Category.Result, args[0].span, "必须用 or 处理错误")
                    t is SemaType.Bits && t.arith == NumArith.None ->
                        diagnostics.error(Category.Type, args[0].span, "仅按位类型没有值语义,不能 print")

                    t !is SemaType.Bits && t != SemaType.Str && t != SemaType.Char &&
                    t != SemaType.Name && t != SemaType.Error && t != SemaType.Bool ->
                        diagnostics.error(Category.Type, expr.args[0].span, "print 不支持该类型")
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
        if (name == "is_ascii") {
            if (args.size != 1) diagnostics.error(Category.Type, expr.span, "is_ascii 期望 1 个参数")
            else expect(args[0].span, SemaType.Char, expr(args[0]))
            return SemaType.Bool
        }
        if (name == "array") {
            if (args.size != 1) diagnostics.error(Category.Type, expr.span, "array 期望 1 个参数")
            else expect(args[0].span, SemaType.I32, expr(args[0]))
            // 期望类型是数组时按期望元素零值分配；无期望时默认 []i32（兼容既有代码）。
            val elem = (expected as? SemaType.Array)?.elem?.takeIf(::isArrayElemAllowed) ?: SemaType.I32
            return SemaType.Array(elem)
        }
        if (name == "abs" || name == "min" || name == "max") {
            if (args.size != if (name == "abs") 1 else 2) {
                diagnostics.error(Category.Type, expr.span, "$name 期望 ${if (name == "abs") 1 else 2} 个参数")
                args.forEach { expr(it) }
                return SemaType.Error
            }
            val ts = args.map { expr(it, expected = (expected as? SemaType.Bits)) }
            val t0 = ts[0]
            if (t0 !is SemaType.Bits || t0.arith == NumArith.None) {
                diagnostics.error(Category.Type, args[0].span, "$name 只支持数值类型")
                return SemaType.Error
            }
            if (ts.size == 2 && ts[1] != t0) {
                diagnostics.error(Category.Type, args[1].span, "$name 两边必须是同一数值类型（$t0 与 ${ts[1]}）")
            }
            return t0
        }
        if (name == "substr") {
            if (args.size != 3) {
                diagnostics.error(Category.Type, expr.span, "substr 期望 3 个参数（string, start, len）")
                args.forEach { expr(it) }
                return SemaType.Error
            }
            expect(args[0].span, SemaType.Str, expr(args[0], expected = SemaType.Str))
            expect(args[1].span, SemaType.I32, expr(args[1], expected = SemaType.I32))
            expect(args[2].span, SemaType.I32, expr(args[2], expected = SemaType.I32))
            return SemaType.Str
        }
        if (name == "concat") {
            if (args.size != 2) {
                diagnostics.error(Category.Type, expr.span, "concat 期望 2 个参数")
                args.forEach { expr(it) }
                return SemaType.Error
            }
            val l = expr(args[0])
            val r = expr(args[1])
            val le = (l as? SemaType.Array)?.elem
            if (l !is SemaType.Array || r !is SemaType.Array || le == null || (r as SemaType.Array).elem != le) {
                diagnostics.error(Category.Type, expr.span, "concat 两边必须是同一元素类型的数组")
                return SemaType.Error
            }
            return SemaType.Array(le)
        }
        if (name == "upper" || name == "lower" || name == "trim") {
            if (args.size != 1) {
                diagnostics.error(Category.Type, expr.span, "$name 期望 1 个参数")
                args.forEach { expr(it) }
                return SemaType.Error
            }
            expect(args[0].span, SemaType.Str, expr(args[0], expected = SemaType.Str))
            return SemaType.Str
        }
        if (name == "starts_with" || name == "ends_with") {
            if (args.size != 2) {
                diagnostics.error(Category.Type, expr.span, "$name 期望 2 个参数（string, string）")
                args.forEach { expr(it) }
                return SemaType.Error
            }
            expect(args[0].span, SemaType.Str, expr(args[0], expected = SemaType.Str))
            expect(args[1].span, SemaType.Str, expr(args[1], expected = SemaType.Str))
            return SemaType.Bool
        }
        if (name == "push") {
            if (args.size != 2) {
                diagnostics.error(Category.Type, expr.span, "push 期望 2 个参数（数组, 元素）")
                args.forEach { expr(it) }
                return SemaType.Error
            }
            val l = expr(args[0])
            if (l !is SemaType.Array) {
                diagnostics.error(Category.Type, args[0].span, "push 第一参数必须是数组")
                return SemaType.Error
            }
            expect(args[1].span, l.elem, expr(args[1], expected = l.elem))
            return SemaType.Array(l.elem)
        }
        if (name == "find" || name == "contains") {
            if (args.size != 2) {
                diagnostics.error(Category.Type, expr.span, "$name 期望 2 个参数（string, string）")
                args.forEach { expr(it) }
                return SemaType.Error
            }
            expect(args[0].span, SemaType.Str, expr(args[0], expected = SemaType.Str))
            expect(args[1].span, SemaType.Str, expr(args[1], expected = SemaType.Str))
            return if (name == "find") SemaType.I32 else SemaType.Bool
        }
        if (name == "slice") {
            if (args.size != 3) {
                diagnostics.error(Category.Type, expr.span, "slice 期望 3 个参数（数组, start, len）")
                args.forEach { expr(it) }
                return SemaType.Error
            }
            val l = expr(args[0])
            if (l !is SemaType.Array) {
                diagnostics.error(Category.Type, args[0].span, "slice 第一参数必须是数组")
                return SemaType.Error
            }
            expect(args[1].span, SemaType.I32, expr(args[1], expected = SemaType.I32))
            expect(args[2].span, SemaType.I32, expr(args[2], expected = SemaType.I32))
            return SemaType.Array(l.elem)
        }
        if (name == "parse") {
            if (args.size != 1) {
                diagnostics.error(Category.Type, expr.span, "parse 期望 1 个参数")
                args.forEach { expr(it) }
                return SemaType.Error
            }
            expect(args[0].span, SemaType.Str, expr(args[0], expected = SemaType.Str))
            return SemaType.Or(SemaType.I32, SemaType.Variant("ParseErr"))
        }
        if (name == "bytes") {
            if (args.size != 1) diagnostics.error(Category.Type, expr.span, "bytes 期望 1 个参数")
            else expect(args[0].span, SemaType.Str, expr(args[0]))
            return SemaType.Array(SemaType.I32)
        }
        if (name == "str") {
            if (args.size != 1) {
                diagnostics.error(Category.Type, expr.span, "str 期望 1 个参数")
            } else {
                val t = expr(args[0])
                if (t != SemaType.Char && t != SemaType.Array(SemaType.I32) && t != SemaType.Name && t != SemaType.Error) {
                    diagnostics.error(Category.Type, args[0].span, "str 只接受 char、[]i32 或 name")
                }
            }
            return SemaType.Str
        }
        if (name == "len") {
            if (args.size != 1) diagnostics.error(Category.Type, expr.span, "len 期望 1 个参数")
            else {
                val t = expr(args[0])
                if (t !is SemaType.Array && t != SemaType.Str && t != SemaType.Error) {
                    diagnostics.error(Category.Type, args[0].span, "len 只支持数组或 string")
                }
            }
            return SemaType.I32
        }
        args.forEach { expr(it) }
        return SemaType.Error
    }

    private fun variantCall(sym: VariantSymbol, expr: CallExpr, args: List<StandardExpr>): SemaType {
        if (expr.callee is FieldExpr) {
            diagnostics.error(Category.Name, expr.span, "${sym.name} 不是函数")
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
        expect(args[0].span, sym.payload, expr(args[0], expected = sym.payload))
        return SemaType.Variant(sym.variantTypeName)
    }

    private fun directCall(
        name: String,
        sym: FunSymbol,
        expr: CallExpr,
        args: List<StandardExpr>,
        allowImmediate: Boolean,
    ): SemaType {
        val fn = sym.type
        if (fn.color == Color.Act) noteActEffect(expr.span, "fun 不能调用 act（$name）")
        if (currentColor == Color.Def && fn.color != Color.Def) {
            diagnostics.error(Category.Effect, expr.span, "def 只能调用 def 函数（$name 是 ${labelOf(fn.color)}）")
        }
        if (fn.immediate && !allowImmediate) {
            diagnostics.error(Category.Result, expr.span, "返回 T or E 的调用必须立即使用 or 或 wrap")
        }
        if (args.size != fn.params.size) {
            diagnostics.error(Category.Type, expr.span, "$name 期望 ${fn.params.size} 个参数")
        }
        val kinds = sym.paramKinds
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
                    if (!writable) diagnostics.error(
                        Category.Alias, arg.span, "var/mut 实参必须是可写绑定，不能传入 val 或常量"
                    )
                    if (symbol != null) {
                        access.writes.add(symbol)
                        argumentAccess.forEach { it.writes.add(symbol) }
                    }
                }
            }
            if (access.reads.any { it in previous.writes } || access.writes.any { it in previous.reads || it in previous.writes }) {
                diagnostics.error(
                    Category.Alias, arg.span, "调用实参存在重叠读写：同一绑定不能在多个实参中同时读写或写回"
                )
            }
            previous.reads.addAll(access.reads)
            previous.writes.addAll(access.writes)
            val root = if (arg is GroupExpr) arg.inner else arg
            if (root is NameExpr) {
                when (paramKind) {
                    BindKind.Mut -> {
                        if (root.name in cowNames) diagnostics.error(
                            Category.Alias, arg.span, "mut 不能和 val/var 别名"
                        )
                        mutNames += root.name
                    }

                    BindKind.Val, BindKind.Var -> {
                        if (root.name in mutNames) diagnostics.error(
                            Category.Alias, arg.span, "mut 不能和 val/var 别名"
                        )
                        cowNames += root.name
                    }
                }
            }
        }
        return fn.ret
    }

    private fun functionValueCall(
        expr: CallExpr, fn: SemaType.Fun, args: List<StandardExpr>, allowImmediate: Boolean
    ): SemaType {
        if (fn.color == Color.Act) noteActEffect(expr.span, "fun 不能调用 act（函数值）")
        if (fn.immediate && !allowImmediate) {
            diagnostics.error(Category.Result, expr.span, "返回 T or E 的调用必须立即使用 or 或 wrap")
        }
        if (args.size != fn.params.size) {
            diagnostics.error(Category.Type, expr.span, "函数值期望 ${fn.params.size} 个参数")
        }
        args.zip(fn.params).forEach { (arg, paramTy) ->
            expect(arg.span, paramTy, expr(arg, expected = paramTy))
            checkAlias(BindKind.Val, arg, arg.span)
        }
        return fn.ret
    }

    private fun unwrapGroup(expr: StandardExpr): StandardExpr = if (expr is GroupExpr) unwrapGroup(expr.inner) else expr

    /** 仅供 wrap 判断操作数是否真的是立即处理型调用。 */
    private fun immediateCall(expr: StandardExpr): Boolean {
        val call = unwrapGroup(expr) as? CallExpr ?: return false
        val fnTy = when (val callee = unwrapGroup(call.callee)) {
            is NameExpr -> lookupQuiet(callee.name)?.type as? SemaType.Fun
            is FieldExpr -> lookupQuiet(callee.field)?.type as? SemaType.Fun
            else -> null
        }
        return fnTy?.immediate == true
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

    /** 数组字面量:元素类型按 显式标注 > 上下文期望 > 首元素 推断;空数组必须可推断。 */
    private fun arrayLit(expr: ArrayLit, expected: SemaType?): SemaType {
        val annotated = expr.elemTypeName?.let { resolveType(NamedType(it, emptyList(), expr.span)) }
        if (annotated != null && annotated !is SemaType.Error && !isArrayElemAllowed(annotated)) {
            diagnostics.error(Category.Unimplemented, expr.span, "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)")
            return SemaType.Error
        }
        val expectedElem = (expected as? SemaType.Array)?.elem
        val elem: SemaType? = when {
            annotated != null -> annotated
            expectedElem != null && isArrayElemAllowed(expectedElem) -> expectedElem
            else -> null
        }
        if (elem == null && expr.elements.isEmpty()) {
            diagnostics.error(
                Category.Type,
                expr.span,
                "空数组字面量无法推断元素类型:请显式标注(如 i32#[])或提供期望类型"
            )
            return SemaType.Array(SemaType.Error)
        }
        val types = expr.elements.mapIndexed { i, e ->
            val t = if (i == 0 && elem == null) expr(e) else expr(e, expected = elem)
            if (i == 0 && elem == null) {
                if (t !is SemaType.Error && !isArrayElemAllowed(t)) {
                    diagnostics.error(Category.Unimplemented, e.span, "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)")
                    SemaType.Error
                } else t
            } else t
        }
        val finalElem = elem ?: types.first()
        expr.elements.zip(types).drop(1).forEach { (e, t) -> expect(e.span, finalElem, t) }
        return SemaType.Array(finalElem)
    }

    /** 表 enum 的合法列类型；name 类型随列访问一起实现。 */
    private val tableColumnTypes = setOf(
        SemaType.I32, SemaType.I64, SemaType.U8, SemaType.F64,
        SemaType.Bool, SemaType.Char, SemaType.Str,
    )

    /** 表 enum 声明检查；行注册为无载荷 VariantSymbol，tag 即行号，复用 flat variant 通道。 */
    private fun checkEnumTable(decl: EnumDecl) {
        if (decl.columns.any { it.name == "name" }) {
            diagnostics.error(Category.Name, decl.span, "name 列由 variant 名称保留")
        }
        val seenColumns = mutableSetOf<String>()
        for (col in decl.columns) {
            if (!seenColumns.add(col.name)) {
                diagnostics.error(Category.Name, col.span, "重复的列 ${col.name}")
            }
            if (col.index && col.repeatable) {
                diagnostics.error(Category.Name, col.span, "index 列必须唯一")
            }
            val colSema = resolveType(col.type)
            col.sema = colSema
            if (colSema !in tableColumnTypes) {
                diagnostics.error(Category.Unimplemented, col.span, "列类型第一版只支持标量和 string")
            }
        }
        decl.rows.forEachIndexed { i, row ->
            if (row.name in variants) diagnostics.error(Category.Name, row.span, "重复的变体 ${row.name}")
            variants[row.name] = VariantSymbol(row.name, decl.name, i, payload = null)
            if (row.values.size != decl.columns.size) {
                diagnostics.error(Category.Type, row.span, "行 ${row.name} 的列数与表头不一致")
                return@forEachIndexed
            }
            decl.columns.indices.forEach { j -> checkColumnValue(row, decl.columns[j], row.values[j]) }
        }
        checkColumnUniqueness(decl)
        enumTables[decl.name] = decl
    }

    private fun checkColumnValue(row: TableRowDecl, col: TableColumnDecl, value: Expr) {
        val ty = resolveType(col.type)
        val ok = when (value) {
            is IntLit -> ty == SemaType.I32 || ty == SemaType.I64 || ty == SemaType.U8
            is FloatLit -> ty == SemaType.F64
            is BoolLit -> ty == SemaType.Bool
            is CharLit -> ty == SemaType.Char
            is StringLit -> ty == SemaType.Str
            else -> false
        }
        if (!ok) {
            diagnostics.error(Category.Type, value.span, "列 ${col.name} 的值必须是匹配类型的编译期字面量")
        }
    }

    /** 默认唯一的列在行间查重；repeatable 列跳过。 */
    private fun checkColumnUniqueness(decl: EnumDecl) {
        for ((j, col) in decl.columns.withIndex()) {
            if (col.repeatable) continue
            val seen = mutableMapOf<Any, Span>()
            for (row in decl.rows) {
                if (row.values.size != decl.columns.size) continue
                val key = literalKey(row.values[j]) ?: continue
                if (seen.put(key, row.span) != null) {
                    diagnostics.error(Category.Type, row.span, "列 ${col.name} 默认唯一：行 ${row.name} 与前面的行重复")
                }
            }
        }
    }

    private fun literalKey(value: Expr): Any? = when (value) {
        is IntLit -> value.value
        is FloatLit -> value.value
        is BoolLit -> value.value
        is CharLit -> value.value
        is StringLit -> value.value
        else -> null
    }

    private fun fieldType(recv: SemaType, name: String, span: Span): SemaType? {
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
        is FunType -> {
            val params = ast.params.map { resolveType(it) }
            val ret = ast.ret?.let { resolveType(it) } ?: SemaType.Unit
            SemaType.Fun(params, ret, Color.Fun, ret is SemaType.Or)
        }

        is ActType -> {
            val params = ast.params.map { resolveType(it) }
            val ret = ast.ret?.let { resolveType(it) } ?: SemaType.Unit
            SemaType.Fun(params, ret, Color.Act, ret is SemaType.Or)
        }

        is NamedType -> {
            // 类型名统一从标识符解析（词法不再有类型专词）：数值书写(i8/u16/f32…)按宽度白名单映射。
            bitsTypeOf(ast.name)?.let { return it }
            when {
                ast.name == "bool" -> SemaType.Bool
                ast.name == "Unit" -> SemaType.Unit
                ast.name == "name" -> SemaType.Name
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

                ast.name == "char" -> SemaType.Char
                ast.name == "string" -> SemaType.Str
                ast.name.firstOrNull() in setOf('i', 'u', 'f') && ast.args.isEmpty() -> {
                    diagnostics.error(Category.Unimplemented, ast.span, numericWidthError(ast.name))
                    SemaType.Error
                }

                ast.args.isNotEmpty() -> {
                    diagnostics.error(Category.Unimplemented, ast.span, "泛型第一版未实现")
                    SemaType.Error
                }

                ast.name in structs -> SemaType.Struct(ast.name)
                ast.name in variantTypes -> SemaType.Variant(ast.name)
                ast.name in enumTables -> SemaType.Variant(ast.name)
                ast.name in marks -> SemaType.Mark(ast.name)
                else -> {
                    diagnostics.error(Category.Name, ast.span, "未知类型 ${ast.name}")
                    SemaType.Error
                }
            }
        }

        is SliceType -> {
            val inner = resolveType(ast.inner)
            if (inner !is SemaType.Error && !isArrayElemAllowed(inner)) {
                diagnostics.error(Category.Unimplemented, ast.span, "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)")
                SemaType.Error
            } else {
                SemaType.Array(if (inner is SemaType.Error) SemaType.I32 else inner)
            }
        }

        is PtrType, is ArrayType, is AddrType -> {
            diagnostics.error(Category.Unimplemented, ast.span, "指针/切片/Addr 第一版未实现")
            SemaType.Error
        }

        is ParenType -> resolveType(ast.inner, returnPosition)
        is OrType -> {
            if (!returnPosition) diagnostics.error(
                Category.Result, ast.span, "T or E 只能用于函数返回位置；存储结果请使用 Result<T, E>"
            )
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

    private fun lambdaExpr(expr: LambdaExpr): SemaType {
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
        expr.tailExpr?.let { tail -> mergeLambdaExit(ctx, tail.span, expr(tail)) }

        // 没有尾表达式且可能自然落到末尾时，Unit 也是一个出口。
        if (expr.tailExpr == null && !lambdaAlwaysExits(expr.body)) {
            mergeLambdaExit(ctx, expr.span, SemaType.Unit)
        }

        pop()
        loopDepth = savedLoopDepth
        loopLabels.clear()
        loopLabels.addAll(savedLoopLabels)
        lambdaCtxs.removeLast()

        val ret = ctx.retType ?: SemaType.Unit
        val funTy = SemaType.Fun(paramTypes, ret, ctx.color, immediate = ret is SemaType.Or)
        expr.inferredRetType = ret
        expr.inferredColor = ctx.color
        expr.inferredFunType = funTy
        expr.captures.clear()
        expr.captures.addAll(ctx.captures.values)
        expr.returnTarget = ctx.expr.returnTarget ?: currentFun
        expr.hasNonLocalExit = ctx.hasReturn || ctx.hasFail
        return funTy
    }

    private fun lambdaAlwaysExits(block: Block): Boolean {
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
        lambdaCtxs.lastOrNull()?.let { ctx ->
            ctx.hasFail = true
            ctx.expr.returnTarget = currentFun
        }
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
                patterns.any { it is Pattern.Wildcard || (it is Pattern.Name && it.inner == null && it.name !in variants) }
            val cases =
                patterns.filterIsInstance<Pattern.Result>().filter { it.qualifier == "Result" }.map { it.variant }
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
            is Pattern.Result -> {
                if (scrut !is SemaType.Or || pattern.qualifier != "Result" || pattern.variant !in setOf("ok", "err")) {
                    diagnostics.error(
                        Category.Result, pattern.span, "Result 模式必须是 Result::ok 或 Result::err，并匹配 Result"
                    )
                } else if (pattern.inner !is Pattern.Wildcard &&
                    (pattern.inner !is Pattern.Name || pattern.inner.inner != null || pattern.inner.name in variants)
                ) {
                    diagnostics.error(Category.Unimplemented, pattern.span, "Result 载荷模式暂只支持变量名或 _")
                } else bindPattern(pattern.inner, if (pattern.variant == "ok") scrut.ok else scrut.err)
            }

            is Pattern.Wildcard -> Unit
            is Pattern.Int -> expect(pattern.span, SemaType.I32, scrut)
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
        if (result == null) {
            diagnostics.error(Category.Result, e.span, "Result 构造需要 Result<T, E> 上下文，请标注变量、参数或返回类型")
        }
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

            is CallExpr -> when (val c = e.callee) {
                is NameExpr if c.symbol is VariantSymbol -> null
                is NameExpr if c.name in setOf("array", "bytes", "str") -> null
                else -> BindKind.Val
            }

            else -> BindKind.Val
        }
    }

    private fun checkAlias(dst: BindKind, value: Expr, span: Span) {
        if (value.type !is SemaType.Struct && value.type !is SemaType.Variant &&
            value.type !is SemaType.Array && value.type != SemaType.Str
        ) return
        val src = sourceKind(value) ?: return
        if (dst == BindKind.Mut && src != BindKind.Mut) {
            diagnostics.error(Category.Alias, span, "不能把 COW 引用变成 mut")
        }
        if (dst != BindKind.Mut && src == BindKind.Mut) {
            diagnostics.error(Category.Alias, span, "mut 不能和 val/var 别名")
        }
    }

    /**
     * act 效果的统一入口：在 lambda 体内只把该 lambda 提升为 act；
     * 在具名 fun 体内仍按颜色规则报错。
     */
    private fun noteActEffect(span: Span, message: String) {
        val ctx = lambdaCtxs.lastOrNull()
        if (ctx != null) ctx.color = Color.Act
        else if (currentColor != Color.Act) diagnostics.error(Category.Effect, span, message)
    }

    private fun labelOf(color: Color): String = when (color) {
        Color.Def -> "def"
        Color.Fun -> "fun"
        Color.Act -> "act"
    }

    private fun noteCapture(sym: Symbol, scopeIndex: Int, span: Span) {
        if (sym !is LocalSymbol && sym !is ParamSymbol) return
        val innermost = lambdaCtxs.lastOrNull() ?: return
        if (scopeIndex >= innermost.baseScopeDepth) return
        val kind = if (sym is LocalSymbol) sym.kind else (sym as ParamSymbol).kind
        if (kind != BindKind.Val) {
            if (innermost.captures.values.none { it.symbol === sym }) {
                diagnostics.error(Category.Unimplemented, span, "lambda 只能捕获 val 绑定")
            }
            return
        }
        // 内层 lambda 捕获的绑定也必须沿所有外层 lambda 传递，否则闭包构造时拿不到值。
        for (ctx in lambdaCtxs) {
            if (scopeIndex < ctx.baseScopeDepth && ctx.captures.values.none { it.symbol === sym }) {
                ctx.captures[sym] = Capture(sym.name, sym.type, false, sym, span)
            }
        }
    }

    private fun mergeLambdaExit(ctx: LambdaCtx, span: Span, ty: SemaType) {
        if (ty == SemaType.Error) return
        val old = ctx.retType
        if (old == null || old == SemaType.Error) {
            ctx.retType = ty
        } else if (old != ty) {
            diagnostics.error(Category.Type, span, "lambda 所有出口的类型必须一致：$old 与 $ty")
        }
    }

    private fun expect(span: Span, expected: SemaType, actual: SemaType) {
        if (expected == SemaType.Error || actual == SemaType.Error) return
        if (actual is SemaType.Or && expected !is SemaType.Or) {
            diagnostics.error(Category.Result, span, "必须用 or 处理错误")
            return
        }
        if (expected == actual) return
        if (expected is SemaType.Fun && actual is SemaType.Fun) {
            if (expected.params == actual.params && expected.ret == actual.ret && expected.immediate == actual.immediate) {
                if (expected.color == Color.Act && actual.color == Color.Fun) return
                if (expected.color == Color.Fun && actual.color == Color.Act) {
                    diagnostics.error(Category.Effect, span, "fun 不能调用 act：act 函数值不能用于 fun 位置")
                    return
                }
            }
            diagnostics.error(Category.Type, span, "函数类型不匹配：期望 $expected，实际 $actual")
            return
        }
        diagnostics.error(Category.Type, span, "类型不匹配：期望 $expected，实际 $actual")
    }

    private fun define(symbol: Symbol, span: Span) {
        symbol.declSpan = span
        val scope = scopes.last()
        if (symbol.name in scope) diagnostics.error(Category.Name, span, "重复的名字 ${symbol.name}")
        scope[symbol.name] = symbol
    }

    /** 数值类型书写 -> Bits;整数宽度 {8,16,32,64,128}(i/u 两系;>64 位打印走生成的 __print_bits),浮点 {32,64}。 */
    private val intWidths = setOf(8, 16, 32, 64, 128)
    private val intSuffixes = listOf("i8", "i16", "i32", "i64", "i128", "u8", "u16", "u32", "u64", "u128")

    private fun bitsTypeOf(name: String): SemaType.Bits? {
        if (name.length < 2 || name.drop(1).any { !it.isDigit() }) return null
        val width = name.drop(1).toIntOrNull() ?: return null
        val arith = when (name.first()) {
            'i' -> NumArith.Signed
            'u' -> NumArith.Unsigned
            'f' -> NumArith.Float
            else -> return null
        }
        val legal = if (arith == NumArith.Float) width == 32 || width == 64 else width in intWidths
        if (!legal) return null
        return if (arith == NumArith.Float) {
            SemaType.Bits(width, bitwise = false, shift = false, arith = arith)
        } else {
            SemaType.Bits(width, bitwise = true, shift = true, arith = arith)
        }
    }

    private fun numericWidthError(name: String): String {
        val kind = when (name.firstOrNull()) {
            'f' -> "浮点"
            'i' -> "有符号整数"
            'u' -> "无符号整数"
            else -> "数值类型"
        }
        val legal = if (name.firstOrNull() == 'f') "f32/f64" else intSuffixes.joinToString("/")
        return "第一版${kind}宽度只支持 $legal：$name"
    }

    private fun fitsInt(v: Long, bits: SemaType.Bits): Boolean = bits.width > 64 || when (bits.arith) {
        NumArith.Unsigned -> v >= 0 && (bits.width == 64 || v < (1L shl bits.width))
        NumArith.Signed -> when (bits.width) {
            64 -> true
            else -> v in (-(1L shl (bits.width - 1))..(1L shl (bits.width - 1)) - 1)
        }

        else -> true
    }

    private fun typeNameOf(bits: SemaType.Bits): String =
        (if (bits.arith == NumArith.Unsigned) "u" else "i") + bits.width

    /**
     * `x as? T`:可失败值保持。成功条件是值域包含——整数收缩(域内值保持)与
     * 有符→无符扩展(非负值保持);失败构造 CastErr::overflow。总成功方向直接用 as。
     */
    private fun castFallible(expr: CastExpr, from: SemaType, to: SemaType): SemaType {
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
    private fun castOpMatches(expr: CastExpr, from: SemaType, to: SemaType) {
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
                "$noun;$from -> $to 是${ConversionClassify.labelOf(kind)},请写 $right",
            )
        }
    }

    private fun lookup(name: String, span: Span): Symbol? {
        val found = lookupScoped(name, span) ?: return null
        return found.first
    }

    private fun lookupQuiet(name: String): Symbol? {
        for (scope in scopes.asReversed()) scope[name]?.let { return it }
        return functions[name] ?: constants[name] ?: variants[name] ?: marks[name] ?: structs[name]
        ?: variantTypes[name]
    }

    /** 同时返回找到符号的作用域层数（0 = 最外层）；用于识别 lambda 捕获。 */
    private fun lookupScoped(name: String, span: Span): Pair<Symbol, Int>? {
        val indices = scopes.indices.reversed()
        for (i in indices) {
            scopes[i][name]?.let { return it to i }
        }
        functions[name]?.let { return it to -1 }
        constants[name]?.let { return it to -1 }
        variants[name]?.let { return it to -1 }
        marks[name]?.let { return it to -1 }
        structs[name]?.let { return it to -1 }
        variantTypes[name]?.let { return it to -1 }
        diagnostics.error(Category.Name, span, "未定义的名字 $name")
        return null
    }

    private fun elemType(recv: SemaType): SemaType = when (recv) {
        SemaType.Str -> SemaType.Char
        is SemaType.Array -> recv.elem
        else -> SemaType.I32
    }

    private fun sameNumeric(expr: BinaryExpr, l: SemaType, r: SemaType): SemaType {
        if (!isNumeric(l) || l != r) {
            diagnostics.error(Category.Type, expr.span, "运算两边必须是同一数值类型")
            return SemaType.Error
        }
        return l
    }

    /** 无后缀整数字面量在期望位置自适应期望类型(带值域检查);无期望时默认 i32。 */
    private fun intLitType(lit: IntLit, expected: SemaType? = null): SemaType {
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
            return SemaType.I32
        }
        val t = lit.tag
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
    private fun floatLitType(lit: FloatLit, expected: SemaType? = null): SemaType {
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

    private fun requireMarkVal(kind: BindKind, ty: SemaType, span: Span) {
        if (ty is SemaType.Mark && kind != BindKind.Val) {
            diagnostics.error(Category.Alias, span, "标记只能用 val 传递")
        }
    }

    private fun push() = scopes.addLast(mutableMapOf())
    private fun pop() {
        for (symbol in scopes.removeLast().values) {
            unusedResults.remove(symbol)?.let {
                diagnostics.error(Category.Result, it, "未使用的 Result，请处理、返回或传递结果")
            }
        }
    }
}
