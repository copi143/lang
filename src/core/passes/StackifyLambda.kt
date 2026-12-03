package lumos.core.passes

import lumos.ast.core.*
import lumos.sema.isObjType

/**
 * lambda 栈化判定（F1c，独立 pass——在 CallGraph 之后：白名单的"被调同帧
 * 调用"证明需要 CallFacts 的 CALL 画像；执行在 CoreToLow 的 lowerStackBind
 * CoreLambdaExpr 分支，标记同 [CoreBindStmt.stackSlot]）。
 *
 * 语义前提（栈闭包 `[i128 伪头, fn, env, drop]` 与堆闭包 Obj+payload 同
 * 布局）：间接调用（rt_closure_fn/env）与 lambda 体调用对栈闭包指针原样
 * 工作——创建侧是唯一的分派点。生存期：栈闭包在函数帧内，lambda 必须
 * 在当前帧存活期内被同步调用——使用白名单：
 * - 纯丢弃（表达式语句）；
 * - 转名 bind（Val/var——句柄存本地槽，与 region 同生命周期；别名经
 *   名字集合传递，别名实参的使用点递归同白名单）；
 * - 作为实参传给直接具名函数，且被调该参数位的使用画像 ⊆ {CALL, DROPPED}
 *   （[CallFacts]——被调在帧内同步调用，不存储/不转发/不逃逸）。
 *   **lambda 捕获参数必须命中 STORED**（BuildCallGraph 显式检查
 *   CoreLambdaExpr.captures）——被调把回调装进自己创建的闭包时，回调
 *   经 env 逃出当前帧，捕获本身不产生任何使用点形态；漏了这个通道，
 *   "更长生命周期"会被误判成同帧 CALL，栈闭包帧返回后悬垂（实测段
 *   错误，`test/StackLambdaTest.kt` 锁定）。
 *
 * 候选（构造侧）：全标量捕获（对象捕获的 rc/drop 语义复杂）、无非局部
 * 退出（自身与嵌套 lambda——env 的 nl/转发槽布局不进栈闭包 v1）。
 */
class StackifyLambda(private val program: CoreProgram) {

    /** 判定集（纯读，CoreVerifier 契约的单一事实源；无 callFacts 时为空）。 */
    fun decide(): Set<CoreBindStmt> {
        val facts = program.callFacts ?: return emptySet()
        val marked = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<CoreBindStmt, Boolean>()
        )

        for (fn in program.functions) {
            // 收集 lambda 构造 bind + 转名传播(anf bind 序保证单趟)。
            val names = mutableSetOf<String>()
            val lambdaBinds = mutableListOf<CoreBindStmt>()
            object : CoreWalk() {
                override fun walkStmt(stmt: CoreStmt) {
                    if (stmt is CoreBindStmt) {
                        if (stmt.value is CoreLambdaExpr) {
                            names += stmt.name
                            lambdaBinds += stmt
                        } else if (stmt.value is CoreNameExpr && stmt.value.name in names) {
                            names += stmt.name
                        }
                    }
                    super.walkStmt(stmt)
                }
            }.walkBlock(fn.body)

            for (bind in lambdaBinds) {
                val lam = bind.value as CoreLambdaExpr
                if (!isCandidate(lam)) continue
                val violation = firstIllegalUse(fn, names, facts)
                if (violation == null) marked += bind
            }
        }
        return marked
    }

    fun lower(): CoreProgram {
        decide().forEach { it.stackSlot = true }
        return program
    }

    /** 候选(构造侧):全标量捕获 + 自身与嵌套 lambda 均无非局部退出。 */
    private fun isCandidate(lam: CoreLambdaExpr): Boolean {
        if (lam.captures.any { it.type.isObjType || it.type is lumos.ast.SemaType.FfiStruct }) return false
        // 自身与嵌套 lambda 的非局部退出(env 的 nl/转发槽布局不进栈闭包 v1)。
        if (lam.hasNonLocalExit) return false
        var nestedNl = false
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr && expr.hasNonLocalExit) nestedNl = true
                super.walkExpr(expr)
            }
        }.walkBlock(lam.body)
        return !nestedNl
    }

    /**
     * 名字集合的使用白名单:返回第一个违规使用点(null = 全白名单)。
     * 豁免位用 exempted 集登记(豁免分支的 super 递归会再次到达同一使用点)。
     */
    private fun firstIllegalUse(
        fn: lumos.ast.core.CoreFunction,
        names: Set<String>,
        facts: lumos.ast.core.CallFacts,
    ): CoreNameExpr? {
        val exempted = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<CoreNameExpr, Boolean>()
        )
        fun exempt(e: CoreExpr?) {
            if (e is CoreNameExpr && e.name in names) exempted += e
        }
        var violation: CoreNameExpr? = null
        fun blame(e: CoreNameExpr) {
            if (violation == null) violation = e
        }
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                when {
                    // 纯丢弃:构造值读完即弃,帧释放安全;非名字表达式照常递归。
                    stmt is CoreExprStmt -> {
                        if (stmt.expr is CoreNameExpr && stmt.expr.name in names) {
                            exempt(stmt.expr)
                        } else {
                            super.walkStmt(stmt)
                        }
                    }

                    // 转名 bind:句柄存本地槽(同生命周期);非转名 bind 照常
                    // 递归——value 内的实参逃逸要走到。
                    stmt is CoreBindStmt -> {
                        if (stmt.value is CoreNameExpr && stmt.value.name in names) {
                            exempt(stmt.value)
                        } else {
                            super.walkStmt(stmt)
                        }
                    }

                    else -> super.walkStmt(stmt)
                }
            }

            override fun walkExpr(expr: CoreExpr) {
                when {
                    // callee 位(names 里的名字被间接调用):lambda 在当前帧
                    // 被同步调用——最直接的同帧形态(生存期安全的核心依据)。
                    expr is CoreCallExpr && expr.callee is CoreNameExpr &&
                            expr.callee.name in names -> {
                        exempt(expr.callee)
                        super.walkExpr(expr)
                    }

                    // 直接具名调用的实参位:names 里的实参要求被调该参数位
                    // 的使用画像 ⊆ {CALL, DROPPED}(同帧回调,不存储)。
                    expr is CoreCallExpr && expr.callee is CoreNameExpr &&
                            expr.callee.symbol is lumos.ast.FunSymbol -> {
                        expr.args.forEachIndexed { i, arg ->
                            if (arg is CoreNameExpr && arg.name in names) {
                                if (calleeCallOnly(expr.callee.name, i, facts)) exempt(arg)
                                else blame(arg)
                            }
                        }
                        super.walkExpr(expr)
                    }

                    expr is CoreNameExpr && expr.name in names && expr !in exempted -> blame(expr)

                    else -> super.walkExpr(expr)
                }
            }
        }.walkBlock(fn.body)
        return violation
    }

    /** 被调 callee 的第 idx 位参数画像是否 ⊆ {CALL, DROPPED}(同帧回调)。 */
    private fun calleeCallOnly(callee: String, idx: Int, facts: lumos.ast.core.CallFacts): Boolean {
        val uses = facts.paramUses[callee]?.getOrNull(idx) ?: return false
        return uses.forms.all {
            it == lumos.ast.core.ParamUseForm.CALL || it == lumos.ast.core.ParamUseForm.DROPPED
        }
    }
}
