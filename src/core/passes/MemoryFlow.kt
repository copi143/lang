package lumos.core.passes

import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.shared.diag.InternalCompilerError
import lumos.shared.diag.Span

/**
 * 盒初始化数据流验证(docs/pointer-safety.md §3.1 阶段 1)。
 *
 * 语言不变量:`mut[T]` 绑定恒由 `mut(v)` 构造或别名转移,`m[]` 读/写点处的
 * `m` 必然指向已初始化的盒。本通道把该不变量变成机器检查的契约——结构化
 * 前向数据流追踪「已初始化盒名」集合,每个 mut 盒的解引用点要求名字携带
 * 事实;不满足即编译期内部错误(fail-closed:语言不变量破坏是编译器 bug 级,
 * 不是用户错误,不静默放行)。
 *
 * 当前恒真——mut 绑定的声明形态(Check 强制初始化)使所有合法程序通过。
 * 产出是事实基础设施:后续内存证明阶段(别名陈述/FFI 权限)在此通道上
 * 叠加更强的谓词;语言演化若引入可未初始化的盒形态,本验证第一时间现形。
 *
 * 纪律与 [LenFlow] 同款:分支合流取交集(must——分支内构造不覆盖另一分支)、
 * 循环回边不动点、break/continue 的中间态整体失效、别名转移传递事实、
 * 非盒值重绑失效。验证范围仅 mut 盒(`SemaType.Mut` 的解引用);FFI 指针
 * (`Ptr/Addr`)属于权限契约阶段,不在本通道。
 */
internal class MemoryFlow(private val program: CoreProgram) : StructuredFlow<Set<String>>(maxRounds = 8) {

    fun verify() {
        for (fn in program.functions) {
            factsOf(fn)
        }
    }

    /** 单函数的出口事实快照(联合验证入口——与 AliasFlow 的 scan 同款形态)。 */
    fun factsOf(fn: CoreFunction): Set<String> {
        // mut[T] 参数恒已初始化(调用方必须传入构造好的盒)
        var entry = emptySet<String>()
        for (p in fn.params) {
            if (p.type is SemaType.Mut) entry += p.name
        }
        return flowBlock(fn.body, entry)
    }

    private fun fail(expr: CoreExpr, name: String): Nothing = throw InternalCompilerError(
        stage = "MemoryFlow",
        invariant = "mut-box-initialized",
        span = expr.span,
        detail = "名字 \"$name\" 在解引用点不携带已初始化事实(mut[T] 绑定恒由 mut(v) 构造或别名转移)——语言不变量被破坏,请上报该程序形状",
    )

    private fun requireInitialized(recv: CoreExpr, facts: Set<String>) {
        if ((recv.type as? SemaType.Mut) == null) return
        // 判定与初始化谓词同一实现:名字看事实,嵌套解引用递归(槽内容恒有值)
        if (!yieldsInitializedBox(recv, facts)) {
            val name = (recv as? CoreNameExpr)?.name ?: "<expr>"
            fail(recv, name)
        }
    }

    override fun flowBlock(block: CoreBlock, facts: Set<String>): Set<String> {
        var f = facts
        for (stmt in block.stmts) f = flowStmt(stmt, f)
        return f
    }

    private fun flowStmt(stmt: CoreStmt, f: Set<String>): Set<String> = when (stmt) {
        // 盒构造或别名转移携带事实;mut 类型绑定的其他初值形态不存在(Check 保证),
        // 非盒值重绑即事实消失(类型系统不允许,此处防御性失效)。
        is CoreBindStmt -> withBinding(stmt.name, stmt.value, f)
        is CoreAssignStmt -> {
            // 解引用/下标/字段写经 flowLValue 验证(mut 盒写要求已初始化事实);
            // 名字赋值是重绑,盒构造/别名转移携带事实、其他形态失效。
            val lf = flowLValue(stmt.target, f)
            withBinding((stmt.target as? CoreNameLValue)?.name, stmt.value, lf)
        }

        is CoreMultiBranch -> {
            var acc: Set<String>? = null
            var fallthrough = f
            // 分支块是词法作用域:新局部在出口消亡,同名影子恢复入口事实;
            // 条件求值本身可能有副作用,后续分支与 else 从条件后事实出发。
            for (b in stmt.branches) {
                val cf = flowExpr(b.cond, fallthrough)
                acc = meet(acc, flowScopedBlock(b.block, cf))
                fallthrough = cf
            }
            val ef = stmt.elseBlock?.let { flowScopedBlock(it, fallthrough) } ?: fallthrough
            meet(acc, ef)
        }

        is CoreWhileStmt -> flowLoopScoped(f, stmt.cond, stmt.body, stmt.step)

        // for 已过 LowerFor;防御性递归(链序变动时不静默漏扫)。
        is CoreForStmt -> {
            val sf = flowExpr(stmt.start, f)
            stmt.end?.let { flowExpr(it, sf) }
            flowLoopScoped(sf - stmt.name, null, stmt.body, null)
        }

        is CoreScopeStmt -> flowScopedBlock(stmt.block, f)

        is CoreExprStmt -> flowExpr(stmt.expr, f)
        is CoreExitStmt -> if (stmt.value != null) flowExpr(stmt.value, f) else f
        is CoreBreakStmt, is CoreContinueStmt -> f
    }

    private fun withBinding(name: String?, value: CoreExpr, f: Set<String>): Set<String> {
        if (name == null) return flowExpr(value, f)
        val initialized = yieldsInitializedBox(value, f)
        return flowExpr(value, if (initialized) f + name else f - name)
    }

    /**
     * 表达式的求值结果是否是已初始化的 mut 盒(所有成功路径;fail 等发散
     * 路径不产生值,不约束判定)。控制流形态(match 臂/if 双臂/or 成功臂)
     * 逐一覆盖:全部成功臂产生盒才算,guard 条件化臂保守不参与。
     *
     * `zero` 的 Mut 类型特例:用户侧 Check 拒绝 `zero: mut[T]`(mut 绑定恒
     * 初始化),能写出该形态的只有 match 的下降产物——结果槽 zero 初值 +
     * scope 内臂赋值收敛;穷尽 match(Check 保证)保证读点前臂赋值已完成,
     * 故按已初始化处理是 sound 的。语言演化若放开该限制,此处第一时间现形。
     */
    /**
     * 表达式的求值结果是否是已初始化的 mut 盒。
     * 名字走数据流事实(悬空名 fail-closed 拦截;val/var 参数与绑定均有事实);
     * 非名字形态走类型捷径——mut[T] 类型的值恒是已初始化盒(语言不变量:
     * mut 绑定只能由 mut(v) 构造或别名产生、函数返回的 mut[T] 是 act 域
     * 共享盒、match 结果槽的 zero 占位由穷尽 match 的臂赋值覆盖),构造、
     * 解引用、调用返回、cast 等全部形态由类型统一覆盖。
     */
    private fun yieldsInitializedBox(expr: CoreExpr, f: Set<String>): Boolean = when (expr) {
        is CoreNameExpr -> expr.name in f
        else -> expr.type is SemaType.Mut
    }

    /** 块的求值结果是否是已初始化盒:块内语句更新局部事实,尾表达式判定。 */
    private fun blockTailYields(block: CoreBlock, f: Set<String>): Boolean {
        var g = f
        val stmts = block.stmts
        for (idx in 0 until stmts.size - 1) {
            val stmt = stmts[idx]
            when (stmt) {
                is CoreBindStmt -> g = withBinding(stmt.name, stmt.value, g)
                is CoreAssignStmt -> {
                    val name = (stmt.target as? CoreNameLValue)?.name
                    if (name != null) {
                        g = withBinding(name, stmt.value, g)
                    }
                }
                is CoreExprStmt -> g = flowExpr(stmt.expr, g)
                else -> return false
            }
        }
        return when (val last = stmts.lastOrNull()) {
            is CoreExprStmt -> yieldsInitializedBox(last.expr, g)
            is CoreBindStmt -> yieldsInitializedBox(last.value, g)
            else -> false
        }
    }

    override fun flowExpr(expr: CoreExpr, f: Set<String>): Set<String> = when (expr) {
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit, is CoreTriboolLit,
        is CoreZeroExpr, is CoreNameExpr, is CoreFnAddrExpr, is CoreTrapExpr,
        -> f

        is CoreMutNewExpr -> flowExpr(expr.value, f)

        is CoreDerefExpr -> {
            // mut 盒读:receiver 必须携带已初始化事实;Ptr/Addr 解引用属 FFI 权限阶段。
            requireInitialized(expr.receiver, f)
            flowExpr(expr.receiver, f)
        }

        is CoreIndexExpr -> flowExpr(expr.index, flowExpr(expr.receiver, f))
        is CoreFieldExpr -> flowExpr(expr.receiver, f)
        is CoreBinaryExpr -> flowExpr(expr.right, flowExpr(expr.left, f))
        is CoreUnaryMinus -> flowExpr(expr.inner, f)
        is CoreCastExpr -> expr.dynBound?.let { flowExpr(it, flowExpr(expr.inner, f)) } ?: flowExpr(expr.inner, f)
        is CoreArrayLit -> {
            var s = f
            for (e in expr.elements) s = flowExpr(e, s)
            s
        }
        is CoreMapLit -> {
            var s = f
            for ((k, v) in expr.entries) {
                s = flowExpr(k, s)
                s = flowExpr(v, s)
            }
            s
        }
        is CoreNewExpr -> {
            var s = f
            for ((_, v) in expr.fields) s = flowExpr(v, s)
            s
        }
        is CoreCallExpr -> {
            var s = flowExpr(expr.callee, f)
            for (a in expr.args) s = flowExpr(a, s)
            s
        }
        is CoreLambdaExpr -> {
            // 捕获是值快照:捕获的盒已初始化,外层事实可继承(体内只读捕获盒,
            // 不能重绑外层绑定);lambda 形参遮蔽同名外层绑定,且 mut 形参按
            // 语言不变量恒已初始化。体内构造的初始化是局部的,出 lambda 消亡。
            var entry = f
            for ((pname, ptype) in expr.params) {
                entry = entry - pname
                if (ptype is SemaType.Mut) entry = entry + pname
            }
            val bf = flowBlock(expr.body, entry)
            if (expr.tailExpr != null) flowExpr(expr.tailExpr, bf)
            f
        }
        is CoreMatchExpr -> {
            var fallthrough = flowExpr(expr.scrutinee, f)
            var acc: Set<String>? = null
            for (arm in expr.arms) {
                val gf = arm.guard?.let { flowExpr(it, fallthrough) } ?: fallthrough
                acc = meet(acc, flowExpr(arm.result, gf))
                fallthrough = gf
            }
            acc ?: fallthrough
        }
        is CoreIfExpr -> {
            val cf = flowExpr(expr.cond, f)
            val tf = flowScopedBlock(expr.thenBlock, cf)
            val ef = expr.elseBlock?.let { flowScopedBlock(it, cf) } ?: cf
            meet(tf, ef)
        }
        is CoreBlockExpr -> flowScopedBlock(expr.block, f)
        is CoreFailExpr -> if (expr.value != null) flowExpr(expr.value, f) else f
        is CoreResultExpr -> {
            var s = f
            for (a in expr.args) s = flowExpr(a, s)
            s
        }
        is CoreCatchExpr -> meet(flowExpr(expr.left, f), flowExpr(expr.right, f))
        is CoreTagExpr -> flowExpr(expr.value, f)
        is CorePayloadExpr -> flowExpr(expr.value, f)
        is CoreDispatchCall -> {
            var s = f
            for (a in expr.args) s = flowExpr(a, s)
            s
        }
    }

    /** mut 盒写(LValue 解引用)与读同纪律:receiver 必须携带事实。 */
    private fun flowLValue(lv: CoreLValue, f: Set<String>): Set<String> = when (lv) {
        is CoreNameLValue -> f
        is CoreFieldLValue -> flowLValue(lv.receiver, f)
        is CoreIndexLValue -> flowExpr(lv.index, flowLValue(lv.receiver, f))
        is CoreDerefLValue -> {
            requireInitialized(lv.expr, f)
            flowExpr(lv.expr, f)
        }
    }

    /** 分支合流取交集(must):分支内构造不覆盖另一分支。 */
    private fun meet(a: Set<String>?, b: Set<String>): Set<String> = a?.intersect(b) ?: b

    /**
     * 作用域块流转:块内新声明的绑定在出口消亡;阴影名出口恢复入口(外层)事实;
     * 外层非阴影名的 scope 内更新保留(match 结果槽等臂赋值需存活)。
     *
     * 关键:内层声明某个名字后,该名字的内层状态(无论盒与否)不得泄漏成
     * 外层同名事实;内层真正重绑的是内层绑定,出口恢复入口事实。
     */
    private fun flowScopedBlock(block: CoreBlock, f: Set<String>): Set<String> {
        val declared = directDeclaredNames(block)
        val bf = flowBlock(block, f)
        return (bf - declared) + f.intersect(declared)
    }

    /**
     * 循环体也是作用域:直接声明的名字在出口恢复入口事实(影子)或消亡(新局部);
     * 外层盒的重绑由 withBinding 保持已初始化事实(类型系统保证 mut 重绑仍是盒),
     * 嵌套块内的影子由内层 flowScopedBlock 自行恢复,不能把外层事实一并抹掉。
     */
    private fun flowLoopScoped(entry: Set<String>, cond: CoreExpr?, body: CoreBlock, step: CoreBlock?): Set<String> {
        val declared = directDeclaredNames(body) + (step?.let(::directDeclaredNames) ?: emptySet())
        val out = super.flowLoop(entry, cond, body, step, { a, b -> a.intersect(b) }) { header, _, _ -> header }
        return (out - declared) + entry.intersect(declared)
    }

    /** 本块直接声明的绑定名(嵌套块由内层自己处理)。 */
    private fun directDeclaredNames(block: CoreBlock): Set<String> =
        block.stmts.filterIsInstance<CoreBindStmt>().map { it.name }.toSet()
}
