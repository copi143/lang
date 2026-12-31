package lumos.core.passes

import lumos.ast.BindKind
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.sema.isObjType
import lumos.shared.identitySet

/**
 * lambda 栈化判定（F1c，独立 pass——在 CallGraph 之后：白名单的"被调同帧
 * 调用"证明需要 CallFacts 的 CALL 画像；执行在 CoreToLow 的 lowerStackBind
 * CoreLambdaExpr 分支，标记同 [CoreBindStmt.stackSlot]）。
 *
 * 语义前提（无头栈闭包 `[fn, env, drop]`，无 Obj 头/伪头）：本帧间接调用走
 * rt_closure_fn_raw/env_raw；传给用户函数时走被调的 f$raw 无头版本。
 * 生存期：栈闭包在函数帧内，lambda 必须在当前帧存活期内被同步调用——使用白名单：
 * - 纯丢弃（表达式语句）；
 * - Val 转名 bind（槽直通，转名成员一并入集——别名经名字集合传递，
 *   别名实参的使用点递归同白名单）；var 转名是违规——var 槽存句柄
 *   （接管 retain、覆写/离开作用域 release），栈闭包没有可计数的 rc 头；
 * - 作为实参传给直接具名函数，且被调有对应无头 fun 参数位（安全集只允许
 *   帧内同步调用/丢弃/转发给另一个无头 fun 参数位，不存储/不逃逸）。
 *   **lambda 捕获参数必须命中 STORED**（BuildCallGraph 显式检查
 *   CoreLambdaExpr.captures）——被调把回调装进自己创建的闭包时，回调
 *   经 env 逃出当前帧，捕获本身不产生任何使用点形态；漏了这个通道，
 *   "更长生命周期"会被误判成同帧 CALL，栈闭包帧返回后悬垂（实测段
 *   错误，`test/StackLambdaTest.kt` 锁定）。
 *
 * 白名单的两条边界与 [LocalUseRules] 同纪律——**rc 账目对栈闭包必须是
 * 零**（无对象头可读改写；捕获/inout/重绑路径按"绑定槽存指针"取值会读到
 * 无头闭包布局而错位）：
 * - 豁免仅在构造点的栈帧内有效：lambda 体（捕获后延迟执行）内的使用
 *   一律违规——捕获经 env 转移（对象捕获 retain + drop 释放，env 槽从
 *   绑定槽 load）；
 * - 块尾非 Unit 表达式语句是块值（转移出块），不走语句级丢弃豁免。
 *
 * 候选（构造侧）：Val 绑定（var 可重绑——重绑走指针槽的 store/release）、
 * 全标量捕获（对象捕获与 Result 捕获都带 rc/drop 语义）、无非局部退出
 * （自身与嵌套 lambda——env 的 nl/转发槽布局不进栈闭包 v1）。
 *
 * 判定按名字键（转名边与使用点归属）；名字键的精确性前提是闭包名在
 * 函数内唯一——被遮蔽（同名 bind/形参）即无法归属，该函数整体不栈化
 * （保守，与 [Stackify] 的"遮蔽跳过"同纪律）。
 */
class StackifyLambda(
    private val program: CoreProgram,
    /** 无头版本化开关（lang.opt.constver=false 时 Versionize 关闭，栈闭包不能
     *  作为无头实参传给被调，只允许本帧直接调用/丢弃）。 */
    allowRawVersions: Boolean = true,
) {
    private val rawInfo: IdentityRawAnalysis? = if (allowRawVersions) IdentityRawAnalysis(program) else null

    /** 判定集（纯读，CoreVerifier 契约的单一事实源；无 callFacts 时为空）。 */
    fun decide(): Set<CoreBindStmt> {
        val facts = program.callFacts ?: return emptySet()
        val marked = identitySet<CoreBindStmt>()

        for (fn in program.functions) {
            // 收集 lambda 构造 bind + 转名边(别名 bind → 源名;anf 保证 bind 序,
            // 单趟:别名入 names 后,它的别名在同一趟被收到)。
            val names = mutableSetOf<String>()
            val lambdaBinds = mutableListOf<CoreBindStmt>()
            val aliasEdges = mutableListOf<Pair<CoreBindStmt, String>>()
            object : CoreWalk() {
                override fun walkStmt(stmt: CoreStmt) {
                    if (stmt is CoreBindStmt) {
                        val v = stmt.value
                        if (v is CoreLambdaExpr) {
                            names += stmt.name
                            lambdaBinds += stmt
                        } else if (v is CoreNameExpr && v.name in names) {
                            names += stmt.name
                            aliasEdges += stmt to v.name
                        }
                    }
                    super.walkStmt(stmt)
                }
            }.walkBlock(fn.body)

            // 名字键判定(转名边与使用点的归属)只在闭包名函数内唯一时精确:
            // 被遮蔽则别名可能指向同名的外来绑定,槽直通会把它当栈闭包——
            // 整体不栈化(保守)。
            val nameCounts = nameCounts(fn)
            if (names.any { (nameCounts[it] ?: 0) != 1 }) continue

            for (bind in lambdaBinds) {
                val lam = bind.value as CoreLambdaExpr
                if (!isCandidate(lam)) continue
                // var 槽存句柄(可重绑):重绑是槽 store + 旧值 release,栈闭包
                // 既无指针槽也无 rc 头——不栈化(走堆闭包)。
                if (bind.kind != BindKind.Val) continue
                val violation = firstIllegalUse(fn, names, facts)
                if (violation == null) {
                    marked += bind
                    // 转名成员(经 Val 转名可达的别名):槽直通,零 rc 账目。
                    // 别名若是 var 转名已在 firstIllegalUse 判违规,到这里的
                    // 转名边恒为 Val。
                    val reach = mutableSetOf(bind.name)
                    var grew = true
                    while (grew) {
                        grew = false
                        for ((alias, src) in aliasEdges) {
                            if (src in reach && alias.name !in reach) {
                                reach += alias.name
                                grew = true
                            }
                        }
                    }
                    aliasEdges.forEach { (alias, _) -> if (alias.name in reach) marked += alias }
                }
            }
        }
        return marked
    }

    /** 函数内各名字的绑定数(bind 名 + 函数形参 + lambda 形参;遮蔽检测)。 */
    private fun nameCounts(fn: CoreFunction): Map<String, Int> {
        val counts = mutableMapOf<String, Int>()
        fun hit(name: String) { counts[name] = (counts[name] ?: 0) + 1 }
        fn.params.forEach { hit(it.name) }
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt) hit(stmt.name)
                super.walkStmt(stmt)
            }

            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) expr.params.forEach { hit(it.first) }
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)
        return counts
    }

    fun lower(): CoreProgram {
        decide().forEach { it.stackSlot = true }
        return program
    }

    /** 候选(构造侧):全标量捕获 + 自身与嵌套 lambda 均无非局部退出。 */
    private fun isCandidate(lam: CoreLambdaExpr): Boolean {
        if (lam.captures.any { it.type.isObjType || it.type is lumos.ast.SemaType.FfiStruct }) return false
        // 自身与嵌套 lambda 的非局部退出(env 的 nl/转发槽布局不进栈闭包 v1)——
        // 含跨 lambda 的 break/continue(forwardLoops 的循环控制帧指针槽)。
        if (lam.hasNonLocalExit || lam.forwardLoops.isNotEmpty()) return false
        // Result 捕获让 env 持有载荷引用(构造点按 tag retain、drop 释放),而栈闭包
        // 没有 drop 函数——走堆闭包。
        if (lam.captures.any { it.type is SemaType.Or }) return false
        var nestedNl = false
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr && (expr.hasNonLocalExit || expr.forwardLoops.isNotEmpty())) nestedNl = true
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
        val exempted = identitySet<CoreNameExpr>()
        var lambdaDepth = 0
        fun exempt(e: CoreExpr?) {
            // 豁免仅在构造点的栈帧内有效:lambda 体(捕获后延迟执行)内的使用
            // 一律违规——捕获经 env 转移(对象捕获 retain + drop 释放,env 槽
            // 从绑定槽 load),栈闭包两头都接不住;白名单形态也不豁免。
            if (lambdaDepth == 0 && e is CoreNameExpr && e.name in names) exempted += e
        }
        var violation: CoreNameExpr? = null
        fun blame(e: CoreNameExpr) {
            if (violation == null) violation = e
        }
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                when {
                    // 纯丢弃:构造值读完即弃,帧释放安全;非名字表达式照常递归。
                    // lambda 体内(延迟执行):丢弃也是一次捕获(名字进捕获表,env 槽
                    // 从绑定槽取值)——违规。这两个分支自己处理名字、不再递归,
                    // 只靠 exempt 拒绝登记的话使用点会被静默放过。
                    stmt is CoreExprStmt -> {
                        if (stmt.expr is CoreNameExpr && stmt.expr.name in names) {
                            if (lambdaDepth == 0) exempt(stmt.expr) else blame(stmt.expr)
                        } else {
                            super.walkStmt(stmt)
                        }
                    }

                    // 转名 bind:Val 转名槽直通(转名成员入集,零 rc 账目);
                    // var 转名是违规——var 槽存句柄(接管 retain、覆写/离开
                    // 作用域 release);lambda 体内的转名是捕获,同上违规。非转名
                    // bind 照常递归——value 内的实参逃逸要走到。
                    stmt is CoreBindStmt -> {
                        val v = stmt.value as? CoreNameExpr
                        if (v != null && v.name in names) {
                            when {
                                lambdaDepth > 0 -> blame(v)
                                stmt.kind == BindKind.Val -> exempt(v)
                                else -> blame(v)
                            }
                        } else {
                            super.walkStmt(stmt)
                        }
                    }

                    else -> super.walkStmt(stmt)
                }
            }

            override fun walkExpr(expr: CoreExpr) {
                when {
                    // lambda 体:延迟执行,深度内的使用一律不豁免(见 exempt)。
                    expr is CoreLambdaExpr -> {
                        lambdaDepth++
                        try {
                            super.walkExpr(expr)
                        } finally {
                            lambdaDepth--
                        }
                    }

                    // 块尾非 Unit 表达式语句是块值(转移出块):接收方按值语义
                    // 接管(retain),不走语句级丢弃豁免——按表达式位访问。
                    expr is CoreBlockExpr -> walkValueBlock(expr.block)

                    expr is CoreIfExpr -> {
                        walkExpr(expr.cond)
                        walkValueBlock(expr.thenBlock)
                        expr.elseBlock?.let { walkValueBlock(it) } ?: Unit
                    }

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

    /** 块值位置:块尾非 Unit 表达式语句按表达式位访问,其余语句照常。 */
    private fun CoreWalk.walkValueBlock(block: CoreBlock) {
        block.stmts.forEachIndexed { i, s ->
            val isTailValue = i == block.stmts.lastIndex &&
                    s is CoreExprStmt && s.expr.type != lumos.ast.SemaType.Unit
            if (isTailValue) walkExpr((s as CoreExprStmt).expr) else walkStmt(s)
        }
    }

    /** 被调 callee 的第 idx 位参数画像是否 ⊆ {CALL, DROPPED}(同帧回调)。 */
    private fun calleeCallOnly(callee: String, idx: Int, facts: lumos.ast.core.CallFacts): Boolean {
        // 无头闭包传给被调要求被调有对应的无头版本（fun 参数位）。
        val info = rawInfo ?: return false
        if (!info.isFunRawParam(callee, idx)) return false
        val uses = facts.paramUses[callee]?.getOrNull(idx) ?: return false
        return uses.forms.all {
            it == lumos.ast.core.ParamUseForm.CALL || it == lumos.ast.core.ParamUseForm.DROPPED ||
                it == lumos.ast.core.ParamUseForm.FORWARDED
        }
    }
}
