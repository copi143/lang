package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import kotlin.collections.*

/**
 * 非局部 return/fail 的位置检查（从 CheckDecl 迁出的自封闭分析）。
 *
 * return/fail 要跳出 lambda 帧，目标帧必须存活。实现上只接受两种位置：
 * 直接作为具名高阶函数实参，且该形参在函数体内只被同步调用（不存储、
 * 不返回、不逃逸，[EscapeScan] 判定）。其余位置一律拒绝，避免 lambda
 * 被保存后跳到已失效的外层帧。类壳见 Check.kt。
 */
// ----- 非局部 return/fail 的位置检查 -----
//
// return/fail 要跳出 lambda 帧，目标帧必须存活。实现上只接受两种位置：
// 直接作为具名高阶函数实参，且该形参在函数体内只被同步调用（不存储、不返回、不逃逸）。
// 其余位置一律拒绝，避免 lambda 被保存后跳到已失效的外层帧。

internal fun Check.validateNonLocalReturns(program: Program) {
    funDeclsByName = program.decls.filterIsInstance<FunDecl>().associateBy { it.name }
    for (decl in program.decls) {
        diagnostics.pushFile(program.declFiles[decl])
        val savedFileKey = currentFileKey
        currentFileKey = program.declFiles[decl]
        try {
            if (decl is FunDecl) validateBlock(decl.body, parentSafe = true)
        } finally {
            currentFileKey = savedFileKey
            diagnostics.popFile()
        }
    }
}

internal fun Check.validateBlock(block: Block, parentSafe: Boolean) {
    for (stmt in block.stmts) validateStmt(stmt, parentSafe)
}

internal fun Check.validateStmt(stmt: Stmt, parentSafe: Boolean) {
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
        is PinStmt -> validateBlock(stmt.body, parentSafe)
        is WithEnvStmt -> {
            validateExpr(stmt.value, parentSafe, safePosition = false)
            validateBlock(stmt.body, parentSafe)
        }
        is BreakStmt, is ContinueStmt, is UnsupportedStmt -> Unit
    }
}

internal fun Check.validateLValue(lv: LValue, parentSafe: Boolean) {
    when (lv) {
        is NameLValue -> Unit
        is TupleLValue -> lv.targets.forEach { validateLValue(it, parentSafe) }
        is FieldLValue -> validateLValue(lv.receiver, parentSafe)
        is IndexLValue -> {
            validateLValue(lv.receiver, parentSafe)
            validateExpr(lv.index, parentSafe, safePosition = false)
        }

        is DerefLValue -> validateExpr(lv.expr, parentSafe, safePosition = false)
    }
}

internal fun Check.validateExpr(expr: Expr, parentSafe: Boolean, safePosition: Boolean) {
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

        is WhileExpr -> {
            validateExpr(expr.cond, parentSafe, safePosition = false)
            validateBlock(expr.body, parentSafe)
        }

        is ForExpr -> {
            validateExpr(expr.start, parentSafe, safePosition = false)
            expr.end?.let { validateExpr(it, parentSafe, safePosition = false) }
            validateBlock(expr.body, parentSafe)
        }

        is BlockExpr -> validateBlock(expr.block, parentSafe)
        is FailExpr, is NameExpr, is IntLit, is FloatLit, is BoolLit, is CharLit, is StringLit, is UnsupportedExpr -> Unit
    }
}

internal fun Check.validateCall(expr: CallExpr, parentSafe: Boolean) {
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
internal fun Check.paramEscapes(decl: FunDecl, index: Int, visiting: MutableSet<String>): Boolean {
    val p = decl.params.getOrNull(index) ?: return true
    if (p.kind != BindKind.Val) return true
    if (!visiting.add(decl.name)) return true
    val esc = EscapeScan(decl.params[index].name)
    esc.scanBlock(decl.body)
    visiting.remove(decl.name)
    return esc.escaped
}

/** 形参逃逸扫描:定位参数名在嵌套 lambda/赋值中的逃逸。 */
private class EscapeScan(private val paramName: String) {
    var escaped = false
    private var paramDepth = 0

    private fun isParam(e: Expr): Boolean {
        val n = (e as? StandardExpr)?.let(::unwrapGroup) ?: return false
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
            is PinStmt -> scanBlock(stmt.body)
            is WithEnvStmt -> {
                scanExpr(stmt.value)
                scanBlock(stmt.body)
            }
            is BreakStmt, is ContinueStmt, is UnsupportedStmt -> Unit
        }
    }

    private fun scanLValue(lv: LValue) {
        if (escaped) return
        when (lv) {
            is NameLValue -> Unit
            is TupleLValue -> lv.targets.forEach(::scanLValue)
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

            is WhileExpr -> {
                scanExpr(expr.cond)
                scanBlock(expr.body)
            }

            is ForExpr -> {
                scanExpr(expr.start)
                expr.end?.let { scanExpr(it) }
                scanBlock(expr.body)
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
