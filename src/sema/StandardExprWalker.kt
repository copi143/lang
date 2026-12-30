package lumos.sema

import lumos.standard.ast.*

/**
 * Standard AST 的开放递归遍历基类：默认按求值顺序访问子节点，子类 override
 * 感兴趣的节点（需要默认子节点访问时调用 super）。
 */
internal open class StandardExprWalker {
    open fun walkBlock(b: Block) {
        b.stmts.forEach(::walkStmt)
    }

    open fun walkStmt(s: Stmt) {
        when (s) {
            is BindStmt -> walkExpr(s.value)
            is AssignStmt -> {
                walkLValue(s.target)
                walkExpr(s.value)
            }
            is ExprStmt -> walkExpr(s.expr)
            is AssertStmt -> walkExpr(s.cond)
            is UnsupportedStmt, is DeclStmt -> Unit
        }
    }

    open fun walkLValue(lv: LValue) {
        when (lv) {
            is NameLValue -> Unit
            is TupleLValue -> lv.targets.forEach(::walkLValue)
            is FieldLValue -> walkLValue(lv.receiver)
            is IndexLValue -> {
                walkLValue(lv.receiver)
                walkExpr(lv.index)
            }
            is DerefLValue -> walkExpr(lv.expr)
        }
    }

    open fun walkExpr(e: StandardExpr) {
        when (e) {
            is GroupExpr -> walkExpr(e.inner)
            is UnaryMinus -> walkExpr(e.inner)
            is NotExpr -> walkExpr(e.inner)
            is CastExpr -> walkExpr(e.inner)
            is FieldExpr -> walkExpr(e.receiver)
            is DerefExpr -> walkExpr(e.receiver)
            is MutNewExpr -> walkExpr(e.value)
            is WrapExpr -> walkExpr(e.inner)
            is FnAddrExpr -> walkExpr(e.operand)
            is NamedArgExpr -> walkExpr(e.value)
            is BinaryExpr -> {
                walkExpr(e.left)
                walkExpr(e.right)
            }
            is IndexExpr -> {
                walkExpr(e.receiver)
                walkExpr(e.index)
            }
            is OrChain -> {
                walkExpr(e.head)
                e.links.forEach { walkExpr(it.expr) }
            }
            is ArrayLit -> e.elements.forEach(::walkExpr)
            is TupleExpr -> e.elements.forEach { walkExpr(it.expr) }
            is NewExpr -> e.fields.forEach { walkExpr(it.second) }
            is MapLit -> e.entries.forEach { (k, v) -> walkExpr(k); walkExpr(v) }
            is ResultExpr -> e.args.forEach(::walkExpr)
            is ReturnExpr -> e.value?.let(::walkExpr)
            is LeaveExpr -> e.value?.let(::walkExpr)
            is FailExpr -> e.value?.let(::walkExpr)
            is BlockExpr -> walkBlock(e.block)
            is PinExpr -> {
                e.value?.let(::walkExpr)
                walkBlock(e.body)
            }
            is WithEnvExpr -> {
                walkExpr(e.value)
                walkBlock(e.body)
            }
            is IfExpr -> {
                walkExpr(e.cond)
                walkBlock(e.thenBlock)
                e.elseBlock?.let(::walkBlock)
            }
            is WhileExpr -> {
                walkExpr(e.cond)
                e.invariant?.let(::walkExpr)
                walkBlock(e.body)
            }
            is ForExpr -> {
                walkExpr(e.start)
                e.end?.let(::walkExpr)
                walkBlock(e.body)
            }
            is MatchExpr -> {
                walkExpr(e.scrutinee)
                for (arm in e.arms) {
                    arm.guard?.let(::walkExpr)
                    walkExpr(arm.result)
                }
            }
            is LambdaExpr -> {
                walkBlock(e.body)
                e.tailExpr?.let(::walkExpr)
            }
            is CallExpr -> {
                walkExpr(e.callee)
                e.args.forEach(::walkExpr)
            }
            else -> Unit
        }
    }
}
