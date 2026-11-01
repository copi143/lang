package lang.sema

import lang.ast.*
import lang.ast.standard.*

// 表示决策：哪些 struct 是 flat（C 值语义结构体，无堆无 rc），哪些保持 boxed（Obj*）。
// flat 条件：全标量字段、字段数不超预算、不被其它 struct 嵌套、不参与 mut 别名
//（mut 是真引用语义，值拷贝会破坏别名可见性）。
// 需要后置 Check（依赖表达式的类型标注）。
class Layout(private val program: Program) {

    val flat: Set<String> = compute().first

    val flatVariants: Set<String> = compute().second

    private fun compute(): Pair<Set<String>, Set<String>> {
        val structs = program.decls.filterIsInstance<StructDecl>()
        val names = structs.mapTo(mutableSetOf()) { it.name }
        val variantTypeNames = program.decls.filterIsInstance<VariantTypeDecl>().mapTo(mutableSetOf()) { it.name }
        variantTypeNames += program.decls.filterIsInstance<EnumDecl>().map { it.name }
        if (names.isEmpty() && variantTypeNames.isEmpty()) return emptySet<String>() to emptySet()

        val nested = mutableSetOf<String>()
        for (s in structs) {
            for (f in s.fields) {
                val n = (unwrapTypeAst(f.type) as? NamedType)?.name
                if (n != null && n in names) nested += n
            }
        }

        val mutTouched = mutableSetOf<String>()
        for (decl in program.decls) {
            if (decl !is FunDecl) continue
            for (p in decl.params) {
                if (p.kind == BindKind.Mut) {
                    val n = (unwrapTypeAst(p.type) as? NamedType)?.name
                    if (n != null) mutTouched += n
                }
            }
            walkBlock(decl.body) { stmt ->
                if (stmt.kind == BindKind.Mut) {
                    when (val ty = stmt.value.type) {
                        is SemaType.Struct -> mutTouched += ty.name
                        is SemaType.Variant -> mutTouched += ty.name
                        else -> Unit
                    }
                }
            }
        }

        val flatVariants = program.decls.filterIsInstance<VariantTypeDecl>()
            .filter { it.name !in mutTouched && it.variants.all { v -> v.payload == null } }
            .mapTo(linkedSetOf()) { it.name }
        // 表 enum 实例是行号（i32），一律 flat；mut 触碰的类型保持保守 boxed。
        flatVariants += program.decls.filterIsInstance<EnumDecl>()
            .filter { it.name !in mutTouched }
            .map { it.name }

        val flatStructs = structs.filter { s ->
            s.name !in nested &&
                    s.name !in mutTouched &&
                    s.fields.size in 1..MAX_FLAT_FIELDS &&
                    s.fields.all { isScalarAst(it.type) || isFlatVariantAst(it.type, flatVariants) }
        }.mapTo(linkedSetOf()) { it.name }

        return flatStructs to flatVariants
    }

    private fun isFlatVariantAst(ast: TypeAst?, flatVariants: Set<String>): Boolean {
        val n = (unwrapTypeAst(ast) as? NamedType)?.name ?: return false
        return n in flatVariants
    }

    private fun isScalarAst(ast: TypeAst?): Boolean = when (val t = unwrapTypeAst(ast)) {
        is BuiltinType -> t.name in scalarTypeNames
        is NamedType -> t.name in scalarTypeNames
        else -> false
    }

    private fun walkBlock(block: Block, onBind: (BindStmt) -> Unit) {
        for (stmt in block.stmts) walkStmt(stmt, onBind)
    }

    private fun walkStmt(stmt: Stmt, onBind: (BindStmt) -> Unit) {
        when (stmt) {
            is BindStmt -> {
                onBind(stmt)
                walkExpr(stmt.value, onBind)
            }

            is AssignStmt -> walkExpr(stmt.value, onBind)
            is IfStmt -> {
                walkExpr(stmt.cond, onBind)
                walkBlock(stmt.thenBlock, onBind)
                stmt.elseBlock?.let { walkBlock(it, onBind) }
            }

            is WhileStmt -> {
                walkExpr(stmt.cond, onBind)
                walkBlock(stmt.body, onBind)
            }

            is ForStmt -> {
                walkExpr(stmt.start, onBind)
                stmt.end?.let { walkExpr(it, onBind) }
                walkBlock(stmt.body, onBind)
            }

            is ReturnStmt -> stmt.value?.let { walkExpr(it, onBind) }
            is ExprStmt -> walkExpr(stmt.expr, onBind)
            else -> Unit
        }
    }

    private fun walkExpr(expr: Expr, onBind: (BindStmt) -> Unit) {
        when (expr) {
            is GroupExpr -> walkExpr(expr.inner, onBind)
            is WrapExpr -> walkExpr(expr.inner, onBind)
            is ResultExpr -> expr.args.forEach { walkExpr(it, onBind) }
            is CastExpr -> walkExpr(expr.inner, onBind)
            is UnaryMinus -> walkExpr(expr.inner, onBind)
            is BinaryExpr -> {
                walkExpr(expr.left, onBind)
                walkExpr(expr.right, onBind)
            }

            is FieldExpr -> walkExpr(expr.receiver, onBind)
            is IndexExpr -> {
                walkExpr(expr.receiver, onBind)
                walkExpr(expr.index, onBind)
            }

            is CallExpr -> {
                walkExpr(expr.callee, onBind)
                expr.args.forEach { walkExpr(it, onBind) }
            }

            is NewExpr -> expr.fields.forEach { walkExpr(it.second, onBind) }
            is MatchExpr -> {
                walkExpr(expr.scrutinee, onBind)
                expr.arms.forEach { walkExpr(it.result, onBind) }
            }

            is CatchExpr -> {
                walkExpr(expr.left, onBind)
                walkExpr(expr.right, onBind)
            }

            is IfExpr -> {
                walkExpr(expr.cond, onBind)
                walkBlock(expr.thenBlock, onBind)
                expr.elseBlock?.let { walkBlock(it, onBind) }
            }

            is BlockExpr -> walkBlock(expr.block, onBind)
            is FailExpr -> expr.value?.let { walkExpr(it, onBind) }
            is LambdaExpr -> {
                walkBlock(expr.body, onBind)
                expr.tailExpr?.let { walkExpr(it, onBind) }
            }

            else -> Unit
        }
    }

    companion object {
        const val MAX_FLAT_FIELDS = 8
    }
}
