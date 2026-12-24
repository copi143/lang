package lumos.core.passes

import lumos.ast.core.*

/**
 * Core AST 的开放递归遍历基类：子节点结构的单一事实源。
 *
 * 默认实现按求值顺序访问子节点；分析类 pass 继承后 override 感兴趣的节点
 * （需要默认子节点访问时调用 super）。新增 Core 节点只需补这里的分派，
 * 各分析 pass 自动覆盖，不必再各写一份全节点遍历。
 *
 * 约定：
 *  - 已降级节点（For / Match / Catch / If / Fail）在链末端不应存在
 *   （CoreCheck 断言），此处仍防御性访问其子节点，链序变动时不静默漏扫；
 *  - 表达式先访问自身语义再走子节点由 override 控制，默认只递归子节点；
 *  - 变换 pass（Anf / LowerIf / FlattenBranches 等重建节点）与顺序敏感的
 *    分析（CoreOwnership 各投影的顺序合并、作用域解析）不适用本基类。
 */
open class CoreWalk {
    open fun walkBlock(block: CoreBlock): Unit = block.stmts.forEach(::walkStmt)

    open fun walkStmt(stmt: CoreStmt): Unit = when (stmt) {
        is CoreBindStmt -> walkExpr(stmt.value)
        is CoreAssignStmt -> {
            walkLValue(stmt.target)
            walkExpr(stmt.value)
        }

        is CoreMultiBranch -> {
            for (b in stmt.branches) {
                walkExpr(b.cond)
                walkBlock(b.block)
            }
            stmt.elseBlock?.let(::walkBlock) ?: Unit
        }

        is CoreWhileStmt -> {
            walkExpr(stmt.cond)
            walkBlock(stmt.body)
            stmt.step?.let(::walkBlock) ?: Unit
        }

        is CoreForStmt -> {
            walkExpr(stmt.start)
            stmt.end?.let(::walkExpr) ?: Unit
            walkBlock(stmt.body)
        }

        is CoreExitStmt -> stmt.value?.let(::walkExpr) ?: Unit
        is CoreBreakStmt -> Unit
        is CoreContinueStmt -> Unit
        is CoreExprStmt -> walkExpr(stmt.expr)
        is CoreScopeStmt -> walkBlock(stmt.block)
    }

    open fun walkLValue(lv: CoreLValue): Unit = when (lv) {
        is CoreNameLValue -> Unit
        is CoreFieldLValue -> walkLValue(lv.receiver)
        is CoreIndexLValue -> {
            walkLValue(lv.receiver)
            walkExpr(lv.index)
        }

        is CoreDerefLValue -> walkExpr(lv.expr)
    }

    open fun walkExpr(expr: CoreExpr): Unit = when (expr) {
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit, is CoreTriboolLit, is CoreZeroExpr, is CoreNameExpr, is CoreFnAddrExpr -> Unit

        is CoreTagExpr -> walkExpr(expr.value)
        is CorePayloadExpr -> walkExpr(expr.value)
        is CoreMutNewExpr -> walkExpr(expr.value)
        is CoreMapLit -> expr.entries.forEach { walkExpr(it.first); walkExpr(it.second) }
        is CoreBinaryExpr -> {
            walkExpr(expr.left)
            walkExpr(expr.right)
        }

        is CoreUnaryMinus -> walkExpr(expr.inner)
        is CoreCastExpr -> {
            walkExpr(expr.inner)
            expr.dynBound?.let(::walkExpr) ?: Unit
        }
        is CoreFieldExpr -> walkExpr(expr.receiver)
        is CoreIndexExpr -> {
            walkExpr(expr.receiver)
            walkExpr(expr.index)
        }

        is CoreDerefExpr -> walkExpr(expr.receiver)

        is CoreCallExpr -> {
            walkExpr(expr.callee)
            expr.args.forEach(::walkExpr)
        }

        is CoreDispatchCall -> expr.args.forEach(::walkExpr)

        is CoreNewExpr -> expr.fields.forEach { walkExpr(it.second) }
        is CoreArrayLit -> expr.elements.forEach { walkExpr(it) }
        is CoreMatchExpr -> {
            walkExpr(expr.scrutinee)
            expr.arms.forEach {
                it.guard?.let(::walkExpr)
                walkExpr(it.result)
            }
        }

        is CoreCatchExpr -> {
            walkExpr(expr.left)
            walkExpr(expr.right)
        }

        is CoreIfExpr -> {
            walkExpr(expr.cond)
            walkBlock(expr.thenBlock)
            expr.elseBlock?.let(::walkBlock) ?: Unit
        }

        is CoreBlockExpr -> walkBlock(expr.block)
        is CoreTrapExpr -> Unit
        is CoreFailExpr -> expr.value?.let(::walkExpr) ?: Unit
        is CoreResultExpr -> expr.args.forEach(::walkExpr)
        is CoreLambdaExpr -> {
            walkBlock(expr.body)
            expr.tailExpr?.let(::walkExpr) ?: Unit
        }
    }
}
