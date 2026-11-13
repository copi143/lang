package lumos.core

import lumos.ast.ConversionClassify
import lumos.ast.ConversionKind
import lumos.ast.FunDecl
import lumos.ast.LocalSymbol
import lumos.ast.SemaType
import lumos.ast.core.*
import java.util.*

/**
 * Core AST 的内部不变量检查。
 *
 * 用户可见的名字/类型/效果诊断仍由 surface Check 负责；这里只验证去糖后的结构
 * 仍然自洽，避免 emitter 在节点身份映射断裂或符号丢失时生成错误 IR。
 */
class CoreCheck(private val program: CoreProgram) {
    fun check() {
        check(program.decls.none { it is FunDecl }) {
            "CoreCheck: 顶层声明中仍包含 surface FunDecl"
        }
        val names = mutableSetOf<String>()
        for (funDecl in program.functions) {
            check(names.add(funDecl.name)) { "CoreCheck: 重复函数 ${funDecl.name}" }
            val collector = Collector()
            collector.walkBlock(funDecl.body)
            checkAnalysis(funDecl.name, "normal", funDecl.normal, collector.assigns, collector.calls)
            funDecl.unique?.let { checkAnalysis(funDecl.name, "unique", it, collector.assigns, collector.calls) }
        }
    }

    /**
     * 遍历骨架复用 CoreWalk（子节点结构的单一事实源）；
     * 这里只保留每类节点的校验与收集钩子。
     */
    private inner class Collector : CoreWalk() {
        val assigns = identitySet<CoreAssignStmt>()
        val calls = identitySet<CoreCallExpr>()

        override fun walkStmt(stmt: CoreStmt) {
            when (stmt) {
                is CoreAssignStmt -> assigns += stmt
                is CoreForStmt -> error("CoreCheck: CoreForStmt 应已由 LowerFor 下降")
                else -> Unit
            }
            super.walkStmt(stmt)
        }

        override fun walkLValue(lv: CoreLValue) {
            if (lv is CoreNameLValue) {
                check(lv.symbol != null) { "CoreCheck: 左值 ${lv.name} 没有解析符号" }
            }
            super.walkLValue(lv)
        }

        override fun walkExpr(expr: CoreExpr) {
            check(expr.type != SemaType.Error) { "CoreCheck: 表达式 ${expr::class.simpleName} 仍带 Error 类型" }
            when (expr) {
                is CoreNameExpr -> {
                    check(expr.symbol != null) { "CoreCheck: 名字 ${expr.name} 没有解析符号" }
                    if (expr.move) {
                        check(expr.symbol is LocalSymbol) { "CoreCheck: move 位点 ${expr.name} 不是本地绑定" }
                    }
                }

                is CoreCallExpr -> calls += expr
                is CoreCastExpr -> {
                    // 转换分类与类型对必须一致(Desugar 判定漂移即内部错误);
                    // 可失败转换的类型是 Or,按剥壳后的 ok 校验。
                    // 指针转换([T] <-> Addr<T> <-> i64/u64)只允许 bitcast,由 CheckExpr 严格校验,
                    // 这里只确保 kind 为 bitcast。
                    val target = if (expr.fallible) (expr.type as? SemaType.Or)?.ok else expr.type
                    val fromPtr = expr.inner.type is SemaType.Ptr || expr.inner.type is SemaType.Addr
                    val toPtr = target is SemaType.Ptr || target is SemaType.Addr
                    if (fromPtr || toPtr) {
                        check(expr.kind == ConversionKind.Reinterpretation) {
                            "CoreCheck: 指针转换 ${expr.inner.type} -> ${expr.type} 只能用 bitcast"
                        }
                    } else {
                        val expect = ConversionClassify.classify(expr.inner.type, target ?: expr.type)
                        check(expr.kind == expect) {
                            "CoreCheck: 转换 ${expr.inner.type} -> ${expr.type} 的分类是 ${expr.kind},应为 $expect"
                        }
                    }
                }

                is CoreMatchExpr -> error("CoreCheck: CoreMatchExpr 应已由 LowerMatch 下降")
                is CoreCatchExpr -> error("CoreCheck: CoreCatchExpr 应已由 LowerCatch 下降")
                is CoreIfExpr -> error("CoreCheck: CoreIfExpr 应已由 LowerIf 下降")
                is CoreFailExpr -> error("CoreCheck: CoreFailExpr 应已由 LowerCatch 下降")
                is CoreLambdaExpr -> check(expr.inferredFunType != null) { "CoreCheck: lambda 缺少推断后的函数类型" }
                else -> Unit
            }
            super.walkExpr(expr)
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

    private fun <T> identitySet(): MutableSet<T> = Collections.newSetFromMap(IdentityHashMap<T, Boolean>())
}
