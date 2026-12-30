package lumos.entry.lsp

import lumos.ast.*
import lumos.sema.Unions
import lumos.shared.diag.Span
import lumos.standard.ast.*

/**
 * 前端 AST 遍历骨架:SymbolQuery(悬停/跳转)、SemanticHighlight(语义高亮)、
 * Completion(补全)三个查询共用。骨架负责分派与递归，子类按需覆写叶子钩子
 * (名字引用/构造点/类型名/绑定)或个别复合节点(如补全的 BindStmt 不走类型、
 * LambdaExpr 绑参数名)。
 *
 * 此前三份同构遍历随节点演进各自漂移过(高亮缺 BitNot 与 Result 参数、跳转缺
 * ResultExpr、三者都不走 NewExpr 字段初值);合并后新节点只需在此补一处分派。
 */
internal abstract class StandardWalker {
    protected open fun type(t: TypeAst?): Unit = when (t) {
        is NamedType -> {
            onNamedType(t)
            t.args.forEach(::type)
        }

        is ParenType -> type(t.inner)
        is PtrType -> type(t.inner)
        is SliceType -> type(t.inner)
        is ArrayType -> {
            expr(t.size)
            type(t.inner)
        }
        is AddrType -> type(t.inner)
        is OrType -> {
            type(t.ok)
            type(t.err)
        }

        is UnionType -> t.members.forEach(::type)

        is FunType -> {
            t.params.forEach(::type)
            type(t.ret)
        }

        is lumos.ast.TupleType -> t.fields.map { it.type }.forEach(::type)
        is lumos.ast.MutType -> type(t.inner)
        else -> {}
    }

    protected open fun onNamedType(t: NamedType) {}

    fun block(b: Block) = b.stmts.forEach(::stmt)

    protected open fun stmt(s: Stmt): Unit = when (s) {
        is BindStmt -> bindStmt(s)

        is AssignStmt -> {
            lvalue(s.target)
            expr(s.value)
        }

        is ExprStmt -> expr(s.expr)

        // 语句块里的函数声明(Check 点名未实现):照常走声明,类型位与体仍有悬停/跳转。
        is DeclStmt -> decl(s.decl)

        else -> {}
    }

    /** 绑定语句：默认走声明类型与初值；补全覆写为收集绑定。 */
    protected open fun bindStmt(s: BindStmt) {
        type(s.type)
        expr(s.value)
    }

    protected open fun onForVar(name: String, span: Span) {}

    private fun lvalue(lv: LValue): Unit = when (lv) {
        is NameLValue -> onNameLValue(lv)
        is TupleLValue -> lv.targets.forEach(::lvalue)
        is FieldLValue -> lvalue(lv.receiver)
        is IndexLValue -> {
            lvalue(lv.receiver)
            expr(lv.index)
        }

        is DerefLValue -> expr(lv.expr)
    }

    protected open fun onNameLValue(lv: NameLValue) {}

    protected fun expr(e: Expr): Unit = when (val se = e as? StandardExpr ?: return) {
        is NameExpr -> onNameExpr(se)
        is BinaryExpr -> {
            expr(se.left)
            expr(se.right)
        }

        is UnaryMinus -> expr(se.inner)
        is NotExpr -> expr(se.inner)
        is CastExpr -> {
            expr(se.inner)
            type(se.target)
        }

        is FieldExpr -> expr(se.receiver)
        is IndexExpr -> {
            expr(se.receiver)
            expr(se.index)
        }

        is DerefExpr -> expr(se.receiver)

        is TupleExpr -> se.elements.map { it.expr }.forEach(::expr)

        is StringLit -> onStringLit(se)
        // DSL 词是叶子(正文不是 lumos 代码):展开层接入后处理器可以在这里提供正文内的语义。
        is DslWordExpr -> onDslWord(se)

        is CallExpr -> {
            onCallExpr(se)
            expr(se.callee)
            se.args.forEach(::expr)
        }

        is NewExpr -> {
            onNewExpr(se)
            se.fields.forEach { expr(it.second) }
        }

        is ArrayLit -> {
            se.elemType?.let(::type)
            se.elements.forEach(::expr)
        }
        is GroupExpr -> expr(se.inner)
        is WrapExpr -> expr(se.inner)
        is ResultExpr -> {
            onResultExpr(se)
            se.args.forEach(::expr)
        }

        is MatchExpr -> {
            expr(se.scrutinee)
            se.arms.forEach { arm ->
                pattern(arm.pattern)
                arm.guard?.let { expr(it) }
                expr(arm.result)
            }
        }

        is OrChain -> {
            expr(se.head)
            // 每一环都在错误值的作用域里:先登记隐式绑定 e,再走环的表达式。
            se.links.forEach { link ->
                onErrBind(se)
                expr(link.expr)
            }
        }

        is IfExpr -> {
            expr(se.cond)
            block(se.thenBlock)
            se.elseBlock?.let(::block) ?: Unit
        }

        is WhileExpr -> {
            expr(se.cond)
            block(se.body)
        }

        is ForExpr -> {
            expr(se.start)
            se.end?.let(::expr) ?: Unit
            onForVar(se.name, se.span)
            block(se.body)
        }

        is PinExpr -> {
            se.value?.let(::expr)
            block(se.body)
        }

        is WithEnvExpr -> {
            expr(se.value)
            block(se.body)
        }

        is ReturnExpr -> se.value?.let(::expr) ?: Unit
        is LeaveExpr -> se.value?.let(::expr) ?: Unit

        is BlockExpr -> block(se.block)
        is FailExpr -> se.value?.let(::expr) ?: Unit
        is LambdaExpr -> lambdaExpr(se)
        else -> {}
    }

    protected open fun onNameExpr(e: NameExpr) {}
    protected open fun onNewExpr(e: NewExpr) {}
    protected open fun onResultExpr(e: ResultExpr) {}
    protected open fun onCallExpr(e: CallExpr) {}
    protected open fun onStringLit(e: StringLit) {}
    protected open fun onDslWord(e: DslWordExpr) {}

    /** 声明钩子(默认无动作;MatchWalker 覆写用于模式匹配)。 */
    protected open fun onFunDecl(d: FunDecl) {}
    protected open fun onStructDecl(d: StructDecl) {}
    protected open fun onVariantTypeDecl(d: VariantTypeDecl) {}
    protected open fun onEnumDecl(d: EnumDecl) {}
    protected open fun onConstDecl(d: ConstDecl) {}
    protected open fun onContractDecl(d: ContractDecl) {}

    /** catch 的隐式错误绑定 e(在左右值之间进入 RHS 作用域);默认无动作。 */
    protected open fun onErrBind(e: StandardExpr) {}

    /** lambda:默认走参数类型 + 体 + 尾表达式；补全覆写为绑参数名。 */
    protected open fun lambdaExpr(e: LambdaExpr) {
        e.params.forEach { type(it.second) }
        block(e.body)
        e.tailExpr?.let(::expr)
    }

    /** match 模式；默认无动作(高亮/补全各自覆写)。 */
    protected open fun pattern(p: Pattern) {}

    /** 顶层声明：函数签名类型/体,struct/variant/表 enum 列类型与行值。 */
    fun decl(d: Decl) {
        when (d) {
            is FunDecl -> {
                onFunDecl(d)
                d.params.forEach { type(it.type) }
                type(d.returnType)
                d.genericConstraintTypes.values.flatten().forEach { type(it) }
                block(d.body)
            }

            is StructDecl -> {
                onStructDecl(d)
                d.fields.forEach { type(it.type) }
            }
            // 联合是合成声明(载荷 type 位是占位,span 是类型位的联合括号):不走声明遍历。
            is VariantTypeDecl -> if (!Unions.isUnionName(d.name)) {
                onVariantTypeDecl(d)
                d.variants.forEach { type(it.payload) }
            }
            is EnumDecl -> {
                onEnumDecl(d)
                d.columns.forEach { type(it.type) }
                d.rows.forEach { row -> row.values.forEach(::expr) }
            }

            is ConstDecl -> {
                onConstDecl(d)
                // 顶层 val 与静态成员常量:标注类型 + 初值。
                type(d.type); expr(d.value)
            }

            is ContractDecl -> {
                onContractDecl(d)
                d.depTypes.forEach { type(it) }
                d.sigs.forEach { sig ->
                    sig.params.forEach { type(it.type) }
                    type(sig.returnType)
                }
            }

            else -> {}
        }
    }
}
