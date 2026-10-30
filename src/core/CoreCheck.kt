package lang.core

import lang.ast.LocalSymbol
import lang.ast.SemaType
import java.util.*

/**
 * Core AST 的内部不变量检查。
 *
 * 用户可见的名字/类型/效果诊断仍由 surface Check 负责；这里只验证去糖后的结构
 * 仍然自洽，避免 emitter 在节点身份映射断裂或符号丢失时生成错误 IR。
 */
class CoreCheck(private val program: CoreProgram) {
    fun check() {
        check(program.decls.none { it is lang.ast.FunDecl }) {
            "CoreCheck: 顶层声明中仍包含 surface FunDecl"
        }
        val names = mutableSetOf<String>()
        for (funDecl in program.functions) {
            check(names.add(funDecl.decl.name)) { "CoreCheck: 重复函数 ${funDecl.decl.name}" }
            val assigns = identitySet<CoreAssignStmt>()
            val calls = identitySet<CoreCallExpr>()
            collectBlock(funDecl.body, assigns, calls)
            checkAnalysis(funDecl.decl.name, "normal", funDecl.normal, assigns, calls)
            funDecl.unique?.let { checkAnalysis(funDecl.decl.name, "unique", it, assigns, calls) }
        }
    }

    private fun checkAnalysis(
        funName: String,
        variant: String,
        analysis: CoreFnAnalysis,
        assigns: Set<CoreAssignStmt>,
        calls: Set<CoreCallExpr>,
    ) {
        for (assign in analysis.skip) {
            check(assign in assigns) { "CoreCheck: $funName/$variant 的 skip 引用了函数体外的赋值节点" }
        }
        for (call in analysis.uniqueCalls) {
            check(call in calls) { "CoreCheck: $funName/$variant 的 uniqueCalls 引用了函数体外的调用节点" }
        }
    }

    private fun collectBlock(block: CoreBlock, assigns: MutableSet<CoreAssignStmt>, calls: MutableSet<CoreCallExpr>) {
        for (stmt in block.stmts) {
            when (stmt) {
                is CoreBindStmt -> collectExpr(stmt.value, assigns, calls)
                is CoreAssignStmt -> {
                    assigns += stmt
                    collectLValue(stmt.target, assigns, calls)
                    collectExpr(stmt.value, assigns, calls)
                }

                is CoreIfStmt -> error("CoreCheck: CoreIfStmt 应已由 FlattenBranches 合并")

                is CoreMultiBranch -> {
                    stmt.branches.forEach {
                        collectExpr(it.cond, assigns, calls); collectBlock(
                        it.block,
                        assigns,
                        calls
                    )
                    }
                    stmt.elseBlock?.let { collectBlock(it, assigns, calls) }
                }

                is CoreWhileStmt -> {
                    collectExpr(stmt.cond, assigns, calls)
                    collectBlock(stmt.body, assigns, calls)
                }

                is CoreForStmt -> error("CoreCheck: CoreForStmt 应已由 LowerFor 下降")

                is CoreReturnStmt -> stmt.value?.let { collectExpr(it, assigns, calls) }
                is CoreLeaveStmt -> stmt.value?.let { collectExpr(it, assigns, calls) }
                is CoreBreakStmt -> Unit
                is CoreExprStmt -> collectExpr(stmt.expr, assigns, calls)
                is CoreScopeStmt -> collectBlock(stmt.block, assigns, calls)
            }
        }
    }

    private fun collectLValue(
        lvalue: CoreLValue,
        assigns: MutableSet<CoreAssignStmt>,
        calls: MutableSet<CoreCallExpr>
    ) {
        when (lvalue) {
            is CoreNameLValue -> check(lvalue.symbol != null) { "CoreCheck: 左值 ${lvalue.name} 没有解析符号" }
            is CoreFieldLValue -> collectLValue(lvalue.receiver, assigns, calls)
            is CoreIndexLValue -> {
                collectLValue(lvalue.receiver, assigns, calls)
                collectExpr(lvalue.index, assigns, calls)
            }

            is CoreDerefLValue -> collectExpr(lvalue.expr, assigns, calls)
        }
    }

    private fun collectExpr(expr: CoreExpr, assigns: MutableSet<CoreAssignStmt>, calls: MutableSet<CoreCallExpr>) {
        check(expr.type != SemaType.Error) { "CoreCheck: 表达式 ${expr::class.simpleName} 仍带 Error 类型" }
        when (expr) {
            is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit,
            is CoreZeroExpr -> Unit

            is CoreTagExpr -> collectExpr(expr.value, assigns, calls)
            is CorePayloadExpr -> collectExpr(expr.value, assigns, calls)
            is CoreNameExpr -> {
                check(expr.symbol != null) { "CoreCheck: 名字 ${expr.name} 没有解析符号" }
                if (expr.move) {
                    check(expr.symbol is LocalSymbol) { "CoreCheck: move 位点 ${expr.name} 不是本地绑定" }
                }
            }

            is CoreBinaryExpr -> {
                collectExpr(expr.left, assigns, calls)
                collectExpr(expr.right, assigns, calls)
            }

            is CoreUnaryMinus -> collectExpr(expr.inner, assigns, calls)
            is CoreCastExpr -> collectExpr(expr.inner, assigns, calls)
            is CoreFieldExpr -> collectExpr(expr.receiver, assigns, calls)
            is CoreIndexExpr -> {
                collectExpr(expr.receiver, assigns, calls)
                collectExpr(expr.index, assigns, calls)
            }

            is CoreCallExpr -> {
                calls += expr
                collectExpr(expr.callee, assigns, calls)
                expr.args.forEach { collectExpr(it, assigns, calls) }
            }

            is CoreNewExpr -> expr.fields.forEach { collectExpr(it.second, assigns, calls) }
            is CoreMatchExpr -> error("CoreCheck: CoreMatchExpr 应已由 LowerMatch 下降")

            is CoreCatchExpr -> {
                collectExpr(expr.left, assigns, calls)
                collectExpr(expr.right, assigns, calls)
            }

            is CoreIfExpr -> error("CoreCheck: CoreIfExpr 应已由 LowerIf 下降")

            is CoreBlockExpr -> collectBlock(expr.block, assigns, calls)
            is CoreFailExpr -> expr.value?.let { collectExpr(it, assigns, calls) }
            is CoreLambdaExpr -> {
                check(expr.inferredFunType != null) { "CoreCheck: lambda 缺少推断后的函数类型" }
                collectBlock(expr.body, assigns, calls)
                expr.tailExpr?.let { collectExpr(it, assigns, calls) }
            }

            is CoreResultExpr -> expr.args.forEach { collectExpr(it, assigns, calls) }
        }
    }

    private fun <T> identitySet(): MutableSet<T> =
        Collections.newSetFromMap(IdentityHashMap<T, Boolean>())
}
