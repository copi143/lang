package lumos.core.passes

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.VariantSymbol
import lumos.ast.core.*
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.InternalCompilerError
import lumos.shared.diag.Severity
import lumos.shared.diag.Span

/**
 * `@mem(local)`（L2 内存契约）的编译期验证：**借入产栈**——参数可借堆上
 * 对象，函数内新产生的一切在栈上。
 *
 * 两条机制：
 * 1. **约束驱动版本化**：local 函数内"栈化实参的调用点"强制要求被调存在
 *    flat 版（与 Versionize 的收益驱动互补）——被调满足
 *    [Versionize.flatCandidateIdxs]（多聚合全拆）则并入 flatFuns 并标记
 *    调用点（装箱点变分派点）；不满足则违规（"无法改写为无堆分配版本"）。
 * 2. **分配可达性验证**（递归、带 visited）：local 函数体内每个分配形态
 *    逐一裁决——栈化构造✓、字符串字面量✓（静态 Obj 零分配）、flat 分派✓
 *    （递归验证被调体内）、escapeBox 装箱被 flat 消解✓/未消解✗、未栈化
 *    构造✗、数组/Map 字面量✗、分配类内建✗、闭包✗、var 对象参数（入口
 *    clone）✗。违规收集后一次抛出（CoreEval 的 bag 模式）。
 *
 * v1 裁决边界（保守）：local 函数对被调的普通（非 flat）调用要求被调自身
 * 也标注 @mem(local)——"未标注但整函数无堆"的静默证明通道留给后续
 * （需要无诊断的纯验证模式）。
 */
class NoHeap(private val program: CoreProgram) {

    fun lower(): CoreProgram {
        val locals = program.functions.filter { it.memLocal || it.memStack }
        // 注意:不可在此提前返回——@mem(region)(L3)的验证段在下方,
        // 只含 region 函数的程序也要走到它。
        if (locals.isEmpty() && program.functions.none { it.memRegion }) return program
        val facts = program.callFacts
            ?: throw InternalCompilerError(
                stage = "NoHeap", invariant = "call-facts-present",
                span = Span.none,
                detail = "@mem 契约需要 CallGraph 先行(管线顺序:CallGraph → Versionize → NoHeap)",
            )

        val violations = mutableListOf<Pair<Span, String>>()
        fun fail(span: Span, msg: String) {
            violations += span to msg
        }

        // @mem(stack)(L1)的签名契约:参数全标量或可拆聚合(多聚合全拆),
        // 返回限标量——flat ABI 是唯一产物,函数体内不知道堆。
        for (fn in locals.filter { it.memStack }) {
            val flatIdxs = program.flatFuns[fn.name] ?: emptyList()
            fn.params.forEachIndexed { i, p ->
                if (p.type.isObjTypeish && p.type !is SemaType.Struct) {
                    fail(fn.body.span, "@mem(stack):函数 ${fn.name} 的参数 ${p.name} 是堆上引用类型(L1 参数必须按值)")
                }
                if (p.type is SemaType.Struct && i !in flatIdxs) {
                    fail(fn.body.span, "@mem(stack):函数 ${fn.name} 的聚合参数 ${p.name} 无法拆值传递(含对象字段/含 lambda/写回参数)")
                }
            }
            val ret = fn.retType
            if (ret != null && ret.isObjTypeish) {
                fail(fn.body.span, "@mem(stack):函数 ${fn.name} 的返回类型必须标量(聚合返回的按值 ABI 未实施)")
            }
            // L1 函数不能作为函数值(flat 是唯一产物,无 Obj 版)。
            // 值位使用(非 callee 位)的 memStack 函数名点名。
            val calleeUses = mutableSetOf<CoreNameExpr>()
            for (caller in program.functions) {
                object : CoreWalk() {
                    override fun walkExpr(expr: CoreExpr) {
                        if (expr is CoreCallExpr && expr.callee is CoreNameExpr) {
                            calleeUses.add(expr.callee as CoreNameExpr)
                        }
                        super.walkExpr(expr)
                    }
                }.walkBlock(caller.body)
            }
            for (caller in program.functions) {
                object : CoreWalk() {
                    override fun walkExpr(expr: CoreExpr) {
                        if (expr is CoreNameExpr && expr.name == fn.name && expr !in calleeUses) {
                            fail(expr.span, "@mem(stack):函数 ${fn.name} 不能作为函数值(flat 是唯一 ABI 形态)")
                        }
                        super.walkExpr(expr)
                    }
                }.walkBlock(caller.body)
            }
        }

        val flatFuns = program.flatFuns.toMutableMap()

        // 1. 约束驱动 flat:local 函数的栈化实参调用点。
        for (fn in locals) {
            val stackNames = stackNamesOf(fn)
            object : CoreWalk() {
                override fun walkExpr(expr: CoreExpr) {
                    if (expr is CoreCallExpr) {
                        val callee = (expr.callee as? CoreNameExpr)?.symbol
                        if (callee is FunSymbol && flatArgIndex(callee.name, expr, stackNames) != null) {
                            if (callee.name in flatFuns) {
                                // 已在计划中:本调用点同样走 flat(装箱消解)。
                                expr.flatCallee = true
                            } else {
                                val candidates = program.functions
                                    .firstOrNull { it.name == callee.name }
                                    ?.let { Versionize(program).flatCandidateIdxs(it, facts) }
                                if (candidates != null && candidates.isNotEmpty()) {
                                    flatFuns[callee.name] = candidates
                                    expr.flatCallee = true
                                } else {
                                    fail(
                                        expr.span,
                                        "@mem(local):被调 ${callee.name} 无法改写为无堆分配版本" +
                                                "(struct 参数含存储/转发/值语义使用,或含 lambda)",
                                    )
                                }
                            }
                        }
                    }
                    super.walkExpr(expr)
                }
            }.walkBlock(fn.body)
        }

        // 2. 分配可达性验证(递归)。
        val visited = mutableSetOf<String>()
        for (fn in locals) verifyNoHeap(fn, flatFuns, visited) { span, msg -> fail(span, msg) }

        // 3. @mem(region)(L3)的验证:体内分配走 region(编译器装配,rt 层
        //    current region 分派),无需可达性验证;要拦的是**逃逸悬垂**——
        //    region 对象的 rc 是哨兵(release no-op),逃逸出函数后 region
        //    整体释放即悬垂。v1:返回限标量 + 体内分配类构造走
        //    LocalUseRules 白名单(逃逸物化是定稿语义,未实施)。
        for (fn in program.functions.filter { it.memRegion }) {
            verifyRegion(fn) { span, msg -> fail(span, msg) }
        }

        if (violations.isNotEmpty()) {
            throw CompileError(
                violations.map { (span, msg) ->
                    Diagnostic(span, msg, lumos.shared.diag.Severity.Error, Category.Alias)
                }
            )
        }

        return if (flatFuns.size != program.flatFuns.size) program.copy(flatFuns = flatFuns) else program
    }

    // ----- @mem(region) 的 L3 验证 -----

    /**
     * region 函数的逃逸验证(v1):region 对象的生存期 = 函数域,逃逸位
     * (返回/存储/转发)即悬垂——v1 无物化(定稿的"逃逸位物化成 heap"未
     * 实施),逃逸形态直接点名。
     *
     * 白名单(region 专属,不复用 LocalUseRules——数组/内建是 region 的
     * 主体形态):字段读、下标读、内建调用实参位(rt 层纯操作,push 到
     * 外部数组的悬垂是已知边界)、`==`/`!=` 深比较、纯丢弃、Val 转名。
     * 其余使用点(返回位/语言函数实参位/赋值 RHS/闭包捕获)点名。
     */
    private fun verifyRegion(fn: CoreFunction, fail: (Span, String) -> Unit) {
        val ret = fn.retType
        if (ret != null && ret.isObjTypeish) {
            fail(fn.body.span, "@mem(region):函数 ${fn.name} 的返回类型必须标量(region 对象不可逃逸,物化未实施)")
        }
        // 返回位的表达式构造(非 bind 形态:内建 array/数组字面量直返)同受
        // 逃逸约束——返回即把 region 对象带出函数域。
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreExitStmt && stmt.value != null && isAllocatingCtor(stmt.value!!)) {
                    fail(stmt.span, "@mem(region):构造值经返回逃逸出函数域(悬垂风险;物化未实施,v1 不可逃逸)")
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        // 体内分配类构造的 bind:收集名字(转名传递——bind x = 别名 时
        // x 是同一构造的别名,anf bind 序保证单趟传递)→ 白名单判定。
        val ctorNames = mutableSetOf<String>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt) {
                    if (isAllocatingCtor(stmt.value)) ctorNames += stmt.name
                    else if (stmt.value is CoreNameExpr && stmt.value.name in ctorNames) {
                        ctorNames += stmt.name
                    }
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        if (ctorNames.isEmpty()) return

        // 本地绑定名(非参数)——赋值目标根是本地名 = 帧内重绑(不逃逸);
        // 参数/全局/不可解析根 = 外部容器(逃逸)。参数即便与本地同名
        // (遮蔽)也按外部处理(保守)。
        val paramNames = fn.params.map { it.name }.toSet()
        val localNames = mutableSetOf<String>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.name !in paramNames) localNames += stmt.name
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)

        /** 赋值目标链的根名字(字段/下标接收者一路往下);解引用无根。 */
        fun rootName(lv: CoreLValue): String? = when (lv) {
            is CoreNameLValue -> lv.name
            is CoreFieldLValue -> rootName(lv.receiver)
            is CoreIndexLValue -> rootName(lv.receiver)
            is CoreDerefLValue -> null
        }

        // 豁免集(IdentityHashMap 语义):白名单位的使用点先登记,名字使用
        // 点最后查集裁决(豁免分支的 super 递归会再次到达同一使用点)。
        val exempted = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<CoreNameExpr, Boolean>()
        )
        fun exempt(e: CoreExpr?) {
            if (e is CoreNameExpr && e.name in ctorNames) exempted += e
        }
        val escapes = mutableListOf<CoreNameExpr>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                when {
                    // 纯丢弃(表达式语句):构造值读完即弃,region 释放安全;
                    // 非名字表达式(调用等)照常递归——实参位的逃逸要走到。
                    stmt is CoreExprStmt -> {
                        if (stmt.expr is CoreNameExpr && stmt.expr.name in ctorNames) {
                            exempt(stmt.expr)
                        } else {
                            super.walkStmt(stmt)
                        }
                    }

                    // 转名 bind(Val/var 皆可):句柄存本地槽——本地槽与
                    // region 同生命周期,别名不越出函数域;非转名 bind
                    // (构造/调用)照常递归——value 内的实参逃逸要走到。
                    stmt is CoreBindStmt -> {
                        if (stmt.value is CoreNameExpr && stmt.value.name in ctorNames) {
                            exempt(stmt.value)
                        } else {
                            super.walkStmt(stmt)
                        }
                    }

                    // 赋值 RHS 是构造名:目标是**本地绑定**(帧内重绑,如 s = s + name
                    // 的 ANF 临时)——传递构造性(该名后续使用仍按白名单
                    // 裁决);目标是参数/全局/外部容器的字段或下标——逃逸。
                    stmt is CoreAssignStmt && stmt.value is CoreNameExpr &&
                            stmt.value.name in ctorNames -> {
                        val root = rootName(stmt.target)
                        if (root != null && root in localNames) ctorNames += root
                        else escapes += stmt.value
                    }

                    else -> super.walkStmt(stmt)
                }
            }

            override fun walkExpr(expr: CoreExpr) {
                when {
                    expr is CoreFieldExpr -> {
                        exempt(expr.receiver)
                        super.walkExpr(expr)
                    }

                    expr is CoreIndexExpr -> {
                        exempt(expr.receiver)
                        super.walkExpr(expr)
                    }

                    expr is CoreDerefExpr -> {
                        exempt(expr.receiver)
                        super.walkExpr(expr)
                    }

                    // 内建调用的实参位:rt 层纯操作(push 到外部数组的悬垂
                    // 是 v1 已知边界——目标数组的存储类别追踪留待物化)。
                    expr is CoreCallExpr && (expr.callee as? CoreNameExpr)?.symbol is BuiltinSymbol -> {
                        expr.args.forEach { exempt(it) }
                        super.walkExpr(expr)
                    }

                    expr is CoreBinaryExpr -> {
                        exempt(expr.left)
                        exempt(expr.right)
                        super.walkExpr(expr)
                    }

                    expr is CoreNameExpr && expr.name in ctorNames && expr !in exempted -> {
                        escapes += expr
                    }

                    else -> super.walkExpr(expr)
                }
            }
        }.walkBlock(fn.body)
        for (e in escapes.distinctBy { it.name }) {
            fail(e.span, "@mem(region):构造 ${e.name} 逃逸出函数域(悬垂风险;物化未实施,v1 不可逃逸)")
        }
    }

    /** 分配类构造:堆对象产物(record/变体/数组字面量/分配类内建调用)。
     *  字符串 + 运算符(Str 操作数的 Add)同属分配类——rt 层 str_cat 的
     *  新鲜堆对象(与 concat 内建同性质;运算符形态不走内建调用节点,
     *  曾因漏识别让 region 字符串经赋值逃逸而未被点名)。 */
    private fun isAllocatingCtor(value: CoreExpr): Boolean = when (value) {
        is CoreNewExpr -> value.type !is SemaType.FfiStruct
        is CoreArrayLit -> true
        is CoreMapLit -> true
        is CoreBinaryExpr -> value.op == BinOp.Add && value.type is SemaType.Str
        is CoreCallExpr -> {
            val sym = (value.callee as? CoreNameExpr)?.symbol
            sym is VariantSymbol ||
                    (sym is BuiltinSymbol && (value.callee as? CoreNameExpr)?.name in ALLOCATING_BUILTINS)
        }
        is CoreNameExpr -> (value.symbol as? VariantSymbol)?.let {
            it.variantTypeName !in program.flatVariants
        } ?: false
        else -> false
    }

    // ----- 约束驱动 flat 的辅助 -----

    /** 调用点的 struct 实参位(实参是栈化名)——flat 的分派前提。 */
    private fun flatArgIndex(calleeName: String, expr: CoreCallExpr, stackNames: Set<String>): Int? {
        val callee = program.functions.firstOrNull { it.name == calleeName } ?: return null
        callee.params.forEachIndexed { i, p ->
            if (p.type is SemaType.Struct &&
                expr.args.getOrNull(i)?.let { it is CoreNameExpr && it.name in stackNames } == true
            ) return i
        }
        return null
    }

    private fun stackNamesOf(fn: CoreFunction): Set<String> {
        val names = mutableSetOf<String>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.stackSlot) names += stmt.name
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        return names
    }

    // ----- 分配可达性验证 -----

    private fun verifyNoHeap(
        fn: CoreFunction,
        flatFuns: Map<String, List<Int>>,
        visited: MutableSet<String>,
        fail: (Span, String) -> Unit,
    ) {
        if (!visited.add(fn.name)) return
        val at = if (fn.memLocal) "@mem(local):契约函数 ${fn.name} 内" else "@mem(local):被调 ${fn.name} 内"

        // 本函数内被 flat 分派消解的装箱名(flatCallee 调用的栈化名实参)。
        val resolvedBoxes = mutableSetOf<String>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreCallExpr && expr.flatCallee) {
                    expr.args.forEach { if (it is CoreNameExpr && it.escapeBox) resolvedBoxes += it.name }
                }
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)

        // 已栈化的 lambda bind(F1c):创建走栈闭包(零堆)——"闭包创建"
        // 的违规裁决放行这批节点(其余 lambda 仍点名)。
        val stackLambdas = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<CoreLambdaExpr, Boolean>()
        )
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.stackSlot && stmt.value is CoreLambdaExpr) {
                    stackLambdas += stmt.value as CoreLambdaExpr
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)

        // v1 契约形态边界:var 对象参数的入口 clone 是堆分配。
        fn.params.forEach { p ->
            if (p.kind != BindKind.Val && p.type.isObjTypeish) {
                fail(fn.body.span, "$at var/mut 对象参数 ${p.name}(入口克隆分配)")
            }
        }

        object : CoreWalk() {
            private fun isAllocatingCtor(value: CoreExpr): Boolean = when (value) {
                is CoreNewExpr -> value.type !is SemaType.FfiStruct
                is CoreCallExpr -> (value.callee as? CoreNameExpr)?.symbol is VariantSymbol
                is CoreNameExpr -> (value.symbol as? VariantSymbol)?.let {
                    it.variantTypeName !in program.flatVariants
                } ?: false
                else -> false
            }

            override fun walkStmt(stmt: CoreStmt) {
                when {
                    stmt is CoreBindStmt -> {
                        // 栈化✓;未栈化的构造形态 = 分配(逃逸走 Obj 路径)。
                        if (!stmt.stackSlot && isAllocatingCtor(stmt.value)) {
                            fail(stmt.span, "$at 构造无法栈化(存在逃逸使用)")
                        }
                    }

                    stmt is CoreAssignStmt -> {
                        when (val v = stmt.value) {
                            is CoreArrayLit -> fail(v.span, "$at 数组字面量分配")
                            is CoreMapLit -> fail(v.span, "$at map 字面量分配")
                            else -> Unit
                        }
                    }
                }
                super.walkStmt(stmt)
            }

            override fun walkExpr(expr: CoreExpr) {
                when {
                    // 闭包创建:已栈化的 lambda(F1c)走栈闭包零堆,放行;
                    // 其余(逃逸 lambda 的堆闭包)点名。
                    expr is CoreLambdaExpr && expr !in stackLambdas ->
                        fail(expr.span, "$at 闭包创建")

                    expr is CoreArrayLit -> fail(expr.span, "$at 数组字面量分配")

                    expr is CoreMapLit -> fail(expr.span, "$at map 字面量分配")

                    // 装箱分配位:escapeBox 的名字使用——被 flat 分派消解✓,
                    // 否则装箱执行(分配)✗。
                    expr is CoreNameExpr && expr.escapeBox && expr.name !in resolvedBoxes ->
                        fail(expr.span, "$at 逃逸装箱(构造转移上堆,未被 flat 分派消解)")

                    expr is CoreCallExpr -> {
                        val sym = (expr.callee as? CoreNameExpr)?.symbol
                        val name = (expr.callee as? CoreNameExpr)?.name
                        when {
                            sym is FunSymbol -> {
                                val target = program.functions.firstOrNull { it.name == sym.name }
                                when {
                                    expr.flatCallee && sym.name in flatFuns ->
                                        // flat 分派:递归验证被调体内。
                                        target?.let { verifyNoHeap(it, flatFuns, visited, fail) }

                                    target != null && target.memLocal ->
                                        // 被调同契约:递归验证。
                                        verifyNoHeap(target, flatFuns, visited, fail)

                                    target != null ->
                                        // v1 保守:普通调用要求被调同契约或 flat。
                                        fail(expr.span, "$at 调用 ${sym.name}(未标注 @mem(local),无法证明无堆)")

                                    else -> if (name != null && name in ALLOCATING_BUILTINS) {
                                        fail(expr.span, "$at 内建 $name 产生堆分配")
                                    }
                                }
                            }

                            sym is BuiltinSymbol && name != null && name in ALLOCATING_BUILTINS ->
                                fail(expr.span, "$at 内建 $name 产生堆分配")

                            else -> Unit
                        }
                    }
                }
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)
    }

    /** 标量判定(obj/ffi/mut 之外——含 Mut 盒/数组/Map 等;与 Versionize 同口径)。 */
    private val SemaType.isObjTypeish: Boolean
        get() = when (this) {
            is SemaType.Struct, is SemaType.Variant, is SemaType.Array, is SemaType.Map,
            is SemaType.Mut, is SemaType.Fun, SemaType.Str, SemaType.AnyObj,
            is SemaType.FfiStruct -> true
            else -> false
        }

    private companion object {
        /** 产生堆分配的内建名单(rt_new_* 族)。 */
        val ALLOCATING_BUILTINS = setOf(
            "array", "str", "concat", "slice", "substr", "upper", "lower", "trim",
            "push", "keys", "bytes",
        )
    }
}
