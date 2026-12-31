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
import lumos.shared.identitySet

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
 *    构造✗、数组/Map 字面量✗、分配类内建✗、闭包✗、inout/var 对象参数（入口
 *    clone/COW）✗。违规收集后一次抛出（CoreEval 的 bag 模式）。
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

        /** L3 region 逃逸物化:需在堆上复制的 CoreExpr 引用集。
         *  按引用身份匹配:CoreOwnershipLastUse 之后会改写 CoreNameExpr.move 等字段,
         *  data class 的 hashCode 随之变化,普通 HashSet 的 contains 会失效。 */
        val materializePositions: MutableSet<CoreExpr> =
            identitySet()

        /** 类型是否可安全浅拷贝:标量直接拷贝;数组仅当元素为标量时逐槽拷贝安全
         *  (嵌套数组/对象元素数组的槽里是指针,memcpy 后仍指向 region 内部,悬垂)。 */
        fun isShallowCopySafe(t: SemaType?): Boolean = when (t) {
            null -> false
            is SemaType.Array -> !t.elem.isObjTypeish
            else -> !t.isObjTypeish
        }

        fun modelDesc(e: CoreExpr): String = when (e) {
            is CoreNameExpr -> "构造 ${e.name}"
            is CoreIndexExpr -> "构造(数组元素读出)"
            is CoreFieldExpr -> "构造(字段 ${e.field} 读出)"
            is CoreDerefExpr -> "构造(解引用读出)"
            is CorePayloadExpr -> "构造(载荷读出)"
            is CoreCastExpr -> "构造(转型值)"
            else -> "构造值"
        }

        /** 记录表达式需物化(不再点名失败)。仅当该类型可安全做浅拷贝(标量或仅含标量元素的数组)时记录;对象元素的容器仍拒绝。 */
        fun materialize(e: CoreExpr) {
            if (isShallowCopySafe(e.type)) materializePositions.add(e)
            else fail(e.span, "@mem(region):${modelDesc(e)} 逃逸出函数域(含对象元素,浅拷贝不安全,v1 仍不可逃逸)")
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
                                        "@mem(\"local\"):被调 ${callee.name} 无法改写为无堆分配版本(struct 参数含存储/转发/值语义使用,或含 lambda)",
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
        //    整体释放即悬垂。逃逸位不再点名失败,改记录为需物化位置,
        //    由 CoreToLow 在降下时插入 rt_region_materialize 调用。
        for (fn in program.functions.filter { it.memRegion }) {
            verifyRegion(
                fn = fn,
                fail = { span: Span, msg: String -> fail(span, msg) },
                materialize = { e: lumos.ast.core.CoreExpr -> materialize(e) },
            )
        }

        if (violations.isNotEmpty()) {
            throw CompileError(
                violations.map { (span, msg) ->
                    Diagnostic(span, msg, lumos.shared.diag.Severity.Error, Category.Alias)
                }
            )
        }

        return program.copy(
            flatFuns = if (flatFuns.size != program.flatFuns.size) flatFuns else program.flatFuns,
            regionMaterializePositions = java.util.Collections.unmodifiableSet(materializePositions),
        )
    }

    /**
     * 测试入口:region 函数的 may-region 事实表(事实/判定拆分的可单测面)。
     * 判定侧([RegionEscapeCheck])依赖的每一条事实都在这里逐节点快照——
     * 循环回边漏检这类错在事实层就该暴露(不必构造出静默损坏才能抓)。
     */
    internal fun regionFacts(program: CoreProgram, fn: CoreFunction): Map<kotlin.Any, RegionModel.Facts> {
        val model = RegionModel(program, fn, ::isAllocatingCtor) { _, _ -> }
        return RegionFactsFlow(model).compute(fn.body)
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
    private fun verifyRegion(
        fn: CoreFunction,
        fail: (Span, String) -> Unit,
        materialize: (CoreExpr) -> Unit,
    ) {
        val ret = fn.retType
        if (ret != null && ret.isObjTypeish) {
            fail(fn.body.span, "@mem(region):函数 ${fn.name} 的返回类型必须标量(region 对象不可逃逸,物化未实施)")
        }
        // 逃逸判定两段式:RegionFactsFlow 计算 may-region 事实表(结构化
        // 前向数据流:合流并集、循环回边不动点、收敛后快照),RegionEscapeCheck
        // 查表在逃逸位不再点名失败,改记录为需物化位置,由 CoreToLow 在降下时
        // 插入 rt_region_materialize 调用。
        val model = RegionModel(program, fn, ::isAllocatingCtor) { span, msg -> fail(span, msg) }
        val table = RegionFactsFlow(model).compute(fn.body)
        RegionEscapeCheck(model, table, materialize).run(fn.body)
    }

/**
 * region 逃逸验证的 may-region 前向数据流(v1 无物化,逃逸即悬垂):
 *
 * 事实按**名字**流(值槽层面):
 * - be:该名当前值可能是指向 region 对象的指针;
 * - hold:该名当前值可能是持有 region 指针的容器。
 *
 * 事实来源:构造绑定/赋值(取自值表达式的事实)、元素/字段写穿透(taint
 * hold——只增不清,写入对绑定真实发生);绑定/赋值为非 region 值 → 同名
 * 事实清空(重新武装)。
 *
 * 合并纪律(危险是 may 语义,保守方向为**并集**):
 * - 分支/matched 臂合流:并集(任一路径可能 → 逃逸位要拦);
 * - 循环:头状态不动点(回边合并),逃逸判定在收敛后的记录遍落诊断
 *   (不动点轮次静默——未收敛状态可能漏,与 LenFlow 同纪律);体内有
 *   break/continue 时退出态并入"体内曾构"名字集(break 的中间态无法
 *   静态合并,v1 保守);
 * - 作用域/块出口:be 与入口取交集(影子重绑不外泄),hold 取并集(穿透
 *   污染不可随出口擦除)。
 *
 * 白名单使用位(只读不死,不涉案):容器字段/下标/解引用的**接收者**读、
 * 内建调用实参位(rt 纯操作,push 到外部数组的悬垂是 v1 已知边界)、二元
 * 运算操作数、纯丢弃、构造器组件位(region 容器装 region 值,同生共死)。
 * 逃逸位:返回/失败值、语言函数(含未解析/分发)实参、赋值 RHS 写入外部
 * 容器根(参数/全局/解引用根)、闭包捕获。
 *
 * 与早期实现(顺序遍历 + 增量 ctorNames + 名字制分析)的差别正是两批实测
 * 静默损坏的根因:循环回边上使用点先于重绑被访问 → 漏检(chunk 复用覆写);
 * 数组元素/字段读出不是名字 → 整个值家族够不着(同样的覆写)。
 */
/**
 * region 逃逸验证的模型(事实谓词 + 结构谓词 + 诊断出口)——事实计算
 * ([RegionFactsFlow])与逃逸判定([RegionEscapeCheck])共享,两侧都不持有
 * 对方的逻辑:合并规则错了只暴露在事实表,逃逸位漏了只暴露在诊断。
 *
 * may-region 前向数据流(v1 无物化,逃逸即悬垂)的设计见各子类 KDoc;与
 * 早期实现(顺序遍历 + 增量 ctorNames + 名字制分析)的差别正是两批实测
 * 静默损坏的根因:循环回边上使用点先于重绑被访问 → 漏检(chunk 复用
 * 覆写);数组元素/字段读出不是名字 → 整个值家族够不着(同样的覆写)。
 */
/**
 * region 逃逸验证的模型(事实谓词 + 结构谓词 + 诊断出口)——事实计算
 * ([RegionFactsFlow])与逃逸判定([RegionEscapeCheck])共享,两侧都不持有
 * 对方的逻辑:合并规则错了只暴露在事实表,逃逸位漏了只暴露在诊断。
 *
 * may-region 前向数据流(v1 无物化,逃逸即悬垂)的设计见各子类 KDoc;与
 * 早期实现(顺序遍历 + 增量 ctorNames + 名字制分析)的差别正是两批实测
 * 静默损坏的根因:循环回边上使用点先于重绑被访问 → 漏检(chunk 复用
 * 覆写);数组元素/字段读出不是名字 → 整个值家族够不着(同样的覆写)。
 *
 * 事实按 **slotId**(SlotResolve 的绑定身份)键——不是名字:影子绑定
 * (同名不同槽)因此天然分离,不再需要块出口恢复补丁,穿透写污染也不会
 * 漏进同块内的影子绑定。
 */
internal class RegionModel(
    private val program: CoreProgram,
    private val fn: CoreFunction,
    private val isCtor: (CoreExpr) -> Boolean,
    val fail: (Span, String) -> Unit,
) {
    /**
     * 绑定的三事实(按 slotId 键):
     * - be:值可能是指向 region 对象的指针;
     * - holdBind:值可能是持有 region 指针的容器(**绑定/赋值**来源);
     * - holdTaint:值可能持有 region 指针(**元素/字段写穿透**来源)。
     */
    data class Facts(val be: Set<Int>, val holdBind: Set<Int>, val holdTaint: Set<Int>) {
        companion object {
            val EMPTY = Facts(emptySet(), emptySet(), emptySet())
        }
    }

    /** 本地绑定(非参数)的 slotId 集——赋值目标根落在其中 = 帧内重绑/存储。 */
    val localSlots: Set<Int> = run {
        val params = fn.params.mapNotNull { it.slotId }.toSet()
        val locals = mutableSetOf<Int>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.slotId != null && stmt.slotId !in params) {
                    locals += stmt.slotId!!
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        locals
    }

    // ---- 事实谓词(两侧共享:事实计算定 gen/kill,判定侧查逃逸位) ----

    /** 分支合流/循环回边:并集(may 语义,漏 = 悬垂)。 */
    fun join(a: Facts, b: Facts) =
        Facts(a.be + b.be, a.holdBind + b.holdBind, a.holdTaint + b.holdTaint)

    /** 名字使用点是否可能持有 region 指针(绑定来源 ∪ 穿透写来源)。 */
    fun holdsRegion(f: Facts, slot: Int) = slot in f.holdBind || slot in f.holdTaint

    /** 接收者(容器本体)可能承载 region 值——元素/字段读出的前提。 */
    fun receiverMay(e: CoreExpr, f: Facts) = mayBe(e, f) || mayHold(e, f)

    /** 表达式的值可能是指向 region 对象的指针。 */
    fun mayBe(e: CoreExpr, f: Facts): Boolean = when (e) {
        // 非值名字(函数/内建/常量/变体/mark 参数)slotId 为 null → 无事实。
        is CoreNameExpr -> e.slotId != null && e.slotId in f.be
        is CoreIndexExpr -> receiverMay(e.receiver, f) && isObjVal(e.type)
        is CoreFieldExpr -> receiverMay(e.receiver, f) && isObjVal(e.type)
        is CoreDerefExpr -> receiverMay(e.receiver, f) && isObjVal(e.type)
        is CoreMutNewExpr -> true
        is CoreBinaryExpr -> e.op == BinOp.Add && e.type is SemaType.Str
        is CorePayloadExpr -> mayBe(e.value, f) && isObjVal(e.type)
        is CoreCastExpr -> mayBe(e.inner, f) && isObjVal(e.type)
        is CoreResultExpr -> e.args.any { mayBe(it, f) }
        is CoreArrayLit, is CoreMapLit, is CoreNewExpr -> isCtor(e)
        is CoreCallExpr -> isCtor(e)
        else -> false
    }

    /** 表达式的值可能是持有 region 指针的容器。 */
    fun mayHold(e: CoreExpr, f: Facts): Boolean = when (e) {
        is CoreNameExpr -> e.slotId != null && holdsRegion(f, e.slotId!!)
        is CoreArrayLit, is CoreMapLit, is CoreNewExpr -> holdsObjPtr(e.type)
        is CoreCallExpr -> isCtor(e) && holdsObjPtr(e.type)
        is CoreMutNewExpr -> holdsObjPtr(e.type)
        is CoreIndexExpr -> receiverMay(e.receiver, f) && holdsObjPtr(e.type)
        is CoreFieldExpr -> receiverMay(e.receiver, f) && holdsObjPtr(e.type)
        is CoreDerefExpr -> receiverMay(e.receiver, f) && holdsObjPtr(e.type)
        is CorePayloadExpr -> mayHold(e.value, f) && holdsObjPtr(e.type)
        is CoreCastExpr -> mayHold(e.inner, f) && holdsObjPtr(e.type)
        is CoreResultExpr -> e.args.any { mayHold(it, f) }
        else -> false
    }

    /** 对象值(指针)判定;flat 变体是内联值,不是 region 对象。 */
    private fun isObjVal(type: SemaType): Boolean = when (type) {
        is SemaType.Str, is SemaType.Array, is SemaType.Map, is SemaType.Struct,
        is SemaType.Mut, is SemaType.Fun -> true
        is SemaType.Variant -> type.name !in program.flatVariants
        SemaType.AnyObj -> true
        else -> false
    }

    /** 容器类型可能持有对象指针(浅层递归,深层保守为是)。 */
    private fun holdsObjPtr(type: SemaType, depth: Int = 0): Boolean {
        if (depth > 2) return true
        return when (type) {
            is SemaType.Array -> isObjVal(type.elem) || holdsObjPtr(type.elem, depth + 1)
            is SemaType.Map ->
                isObjVal(type.key) || holdsObjPtr(type.key, depth + 1) ||
                    isObjVal(type.value) || holdsObjPtr(type.value, depth + 1)
            // Struct/Variant 只带名字(SemaType 无字段信息)——保守为是:
            // region 内构造的它们本就是 region 对象(逃逸位已由 be 拦),
            // 这里的 hold 只服务"外部容器被写入 region 值后外传"的污染。
            is SemaType.Struct, is SemaType.Variant -> true
            is SemaType.Mut -> isObjVal(type.elem) || holdsObjPtr(type.elem, depth + 1)
            is SemaType.Fun -> true // 闭包 env 持捕获值——保守
            else -> false
        }
    }

    // ---- 结构谓词 ----

    /**
     * 赋值目标链根绑定的 slotId(字段/下标接收者一路往下);解引用无根
     * (外部容器语义),mark 参数等非值名字也无根。
     */
    fun rootSlot(lv: CoreLValue): Int? = when (lv) {
        is CoreNameLValue -> lv.slotId
        is CoreFieldLValue -> rootSlot(lv.receiver)
        is CoreIndexLValue -> rootSlot(lv.receiver)
        is CoreDerefLValue -> null
    }

    fun descOf(e: CoreExpr): String = when (e) {
        is CoreNameExpr -> "构造 ${e.name}"
        is CoreIndexExpr -> "构造(数组元素读出)"
        is CoreFieldExpr -> "构造(字段 ${e.field} 读出)"
        is CoreDerefExpr -> "构造(解引用读出)"
        is CorePayloadExpr -> "构造(载荷读出)"
        is CoreCastExpr -> "构造(转型值)"
        else -> "构造值"
    }

    // ---- 诊断 ----

    /** 逃逸位诊断的统一文案(名字/元素读出的 desc 走 descOf)。 */
    fun failAt(e: CoreExpr, desc: String) {
        fail(e.span, "@mem(region):$desc 逃逸出函数域(悬垂风险;物化未实施,v1 不可逃逸)")
    }
}

/**
 * 事实计算(纯读):结构化 may-flow 跑一遍,**逐语句/逐表达式**快照入口
 * 事实(IdentityHashMap 键),不动点与快照的时机由 [StructuredFlow] 驱动
 * (迭代期静默,收敛后的记录遍才快照——未收敛状态可能漏)。
 *
 * 快照粒度为"语句/表达式的入口事实":表达式求值不改变事实(rebind/taint
 * 只发生在绑定/赋值语句的收尾),故每一条语句内所有值位置共享同一条事实;
 * 循环 cond/for 的 start/end 在收敛态单独求值,各自有自己的快照。
 */
internal class RegionFactsFlow(private val model: RegionModel) :
    StructuredFlow<RegionModel.Facts>(maxRounds = 16) {

    /** 节点(语句/表达式) → 入口事实。 */
    private val table = java.util.IdentityHashMap<kotlin.Any, RegionModel.Facts>()

    /** 体内 break/continue 的"曾构"slot 累积栈(每层循环一份,退出态保守并入)。 */
    private val everBe = ArrayDeque<MutableSet<Int>>()
    private val everHold = ArrayDeque<MutableSet<Int>>()

    fun compute(body: CoreBlock): Map<kotlin.Any, RegionModel.Facts> {
        flowBlock(body, RegionModel.Facts.EMPTY)
        return table
    }

    private fun snap(node: kotlin.Any, f: RegionModel.Facts) {
        if (recording) table[node] = f
    }

    override fun flowBlock(block: CoreBlock, f: RegionModel.Facts): RegionModel.Facts {
        var cur = f
        for (stmt in block.stmts) {
            snap(stmt, cur)
            cur = flowStmt(stmt, cur)
        }
        return cur
    }

    private fun flowStmt(stmt: CoreStmt, f: RegionModel.Facts): RegionModel.Facts = when (stmt) {
        is CoreBindStmt ->
            rebind(stmt.slotId, stmt.value, flowExpr(stmt.value, f))

        is CoreAssignStmt -> {
            val lf = flowLValue(stmt.target, f)
            val vf = flowExpr(stmt.value, lf)
            val target = stmt.target
            val root = model.rootSlot(target)
            when {
                target is CoreNameLValue -> rebind(target.slotId, stmt.value, vf)
                root != null && (model.mayBe(stmt.value, vf) || model.mayHold(stmt.value, vf)) ->
                    taint(root, vf)
                else -> vf
            }
        }

        is CoreMultiBranch -> {
            var acc: RegionModel.Facts? = null
            for (b in stmt.branches) {
                val cf = flowExpr(b.cond, f)
                val out = flowBlock(b.block, cf)
                acc = if (acc == null) out else model.join(acc, out)
            }
            val ef = stmt.elseBlock?.let { flowBlock(it, f) } ?: f
            if (acc == null) ef else model.join(acc, ef)
        }

        is CoreWhileStmt -> flowLoop(f, stmt.cond, stmt.body, stmt.step)

        is CoreForStmt -> {
            val sf = flowExpr(stmt.start, f)
            if (stmt.end != null) flowExpr(stmt.end, sf)
            // 循环变量遮蔽同名外层绑定(体内该名字是 i32,不是容器)——按
            // slotId 移除(影子绑定天然分离,不需要出口恢复)。
            val varSlot = stmt.loopVarSlotId
            flowLoop(
                if (varSlot != null) {
                    RegionModel.Facts(
                        sf.be - varSlot,
                        sf.holdBind - varSlot,
                        sf.holdTaint - varSlot,
                    )
                } else {
                    sf
                },
                null,
                stmt.body,
                null,
            )
        }

        is CoreScopeStmt -> flowBlock(stmt.block, f)

        is CoreExprStmt -> flowExpr(stmt.expr, f)

        is CoreExitStmt ->
            if (stmt.value != null) flowExpr(stmt.value, f) else f

        is CoreBreakStmt, is CoreContinueStmt -> f
    }

    /**
     * 循环:驱动器见 [StructuredFlow.flowLoop]。本 wrapper 只做 may 语义
     * 特有的事:ever slot 栈的入/出(break/continue 的中间态保守并入)、
     * 并集合并(危险是 may 语义,漏 = 悬垂)。
     */
    private fun flowLoop(
        entry: RegionModel.Facts,
        cond: CoreExpr?,
        body: CoreBlock,
        step: CoreBlock?,
    ): RegionModel.Facts {
        val loopEverBe = mutableSetOf<Int>()
        val loopEverHold = mutableSetOf<Int>()
        everBe.addLast(loopEverBe)
        everHold.addLast(loopEverHold)
        val exit = super.flowLoop(entry, cond, body, step, model::join) { header, bodyOut, stepOut ->
            val joined = model.join(model.join(header, bodyOut), stepOut)
            // break/continue 的中间态无法并入退出状态——体内曾构的 slot 保守保留。
            if (hasBreakOrContinue(body)) {
                RegionModel.Facts(joined.be + loopEverBe, joined.holdBind, joined.holdTaint + loopEverHold)
            } else {
                joined
            }
        }
        everBe.removeLast()
        everHold.removeLast()
        return exit
    }

    override fun flowExpr(expr: CoreExpr, f: RegionModel.Facts): RegionModel.Facts {
        snap(expr, f)
        return when (expr) {
            is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit, is CoreTriboolLit,
            is CoreZeroExpr, is CoreNameExpr, is CoreTagExpr, is CoreFnAddrExpr, is CoreTrapExpr -> f

            is CorePayloadExpr -> flowExpr(expr.value, f)
            is CoreUnaryMinus -> flowExpr(expr.inner, f)
            is CoreCastExpr ->
                if (expr.dynBound != null) flowExpr(expr.dynBound, flowExpr(expr.inner, f))
                else flowExpr(expr.inner, f)

            is CoreMapLit -> {
                var s = f
                for ((k, v) in expr.entries) {
                    s = flowExpr(k, s)
                    s = flowExpr(v, s)
                }
                s
            }

            is CoreBinaryExpr -> flowExpr(expr.right, flowExpr(expr.left, f))

            is CoreMutNewExpr -> flowExpr(expr.value, f)

            is CoreIndexExpr -> flowExpr(expr.index, flowExpr(expr.receiver, f))
            is CoreFieldExpr -> flowExpr(expr.receiver, f)
            is CoreDerefExpr -> flowExpr(expr.receiver, f)

            is CoreCallExpr -> {
                var s = flowExpr(expr.callee, f)
                for (a in expr.args) s = flowExpr(a, s)
                s
            }

            is CoreDispatchCall -> {
                var s = f
                for (a in expr.args) s = flowExpr(a, s)
                s
            }

            is CoreNewExpr -> {
                var s = f
                for ((_, v) in expr.fields) s = flowExpr(v, s)
                s
            }

            is CoreArrayLit -> {
                var s = f
                for (e in expr.elements) s = flowExpr(e, s)
                s
            }

            is CoreResultExpr -> {
                var s = f
                for (a in expr.args) s = flowExpr(a, s)
                s
            }

            is CoreCatchExpr -> flowExpr(expr.right, flowExpr(expr.left, f))

            is CoreFailExpr ->
                if (expr.value != null) flowExpr(expr.value, f) else f

            is CoreIfExpr -> {
                val cf = flowExpr(expr.cond, f)
                val tf = flowBlock(expr.thenBlock, cf)
                val ef = if (expr.elseBlock != null) flowBlock(expr.elseBlock, cf) else cf
                model.join(tf, ef)
            }

            is CoreMatchExpr -> {
                val s = flowExpr(expr.scrutinee, f)
                var acc: RegionModel.Facts? = null
                for (arm in expr.arms) {
                    val gf = arm.guard?.let { flowExpr(it, s) } ?: s
                    val out = flowExpr(arm.result, gf)
                    acc = if (acc == null) out else model.join(acc, out)
                }
                if (acc == null) s else model.join(s, acc)
            }

            is CoreBlockExpr -> flowBlock(expr.block, f)

            is CoreLambdaExpr -> {
                // 体独立根:形参无事实;捕获名经词法作用域解析到外层 id,事实随
                // 外层绑定(只读快照)——不需要额外的"∩ 捕获名"集合。
                val capIds = expr.captures.mapNotNull { it.slotId }.toSet()
                val bodyFacts = RegionModel.Facts(
                    f.be intersect capIds,
                    f.holdBind intersect capIds,
                    f.holdTaint intersect capIds,
                )
                val bf = flowBlock(expr.body, bodyFacts)
                if (expr.tailExpr != null) flowExpr(expr.tailExpr, bf)
                // lambda 值是堆闭包,不是 region 对象——外层事实不变。
                f
            }
        }
    }

    private fun flowLValue(lv: CoreLValue, f: RegionModel.Facts): RegionModel.Facts = when (lv) {
        is CoreNameLValue -> f
        is CoreFieldLValue -> flowLValue(lv.receiver, f)
        is CoreIndexLValue -> flowExpr(lv.index, flowLValue(lv.receiver, f))
        is CoreDerefLValue -> flowExpr(lv.expr, f)
    }

    /** 绑定/赋值整槽替换:事实取自新值(非 region 值即清空——重新武装)。 */
    private fun rebind(slot: Int?, value: CoreExpr, f: RegionModel.Facts): RegionModel.Facts {
        if (slot == null) return f
        val be = if (model.mayBe(value, f)) f.be + slot else f.be - slot
        val hold = if (model.mayHold(value, f)) f.holdBind + slot else f.holdBind - slot
        everBe.forEach { if (slot in be) it.add(slot) }
        everHold.forEach { if (slot in be || slot in hold) it.add(slot) }
        // 注意参数序:hold 是**新的 holdBind**,holdTaint(穿透写)原样保留。
        return RegionModel.Facts(be, hold, f.holdTaint)
    }

    /** 元素/字段写穿透:目标容器污染(不可擦除——写入对绑定真实发生)。 */
    private fun taint(slot: Int, f: RegionModel.Facts): RegionModel.Facts {
        everHold.forEach { it.add(slot) }
        return RegionModel.Facts(f.be, f.holdBind, f.holdTaint + slot)
    }
}

/**
 * 逃逸判定(纯读):查 [RegionFactsFlow] 的事实表,按位置分类在逃逸位
 * 点名——**不含任何流逻辑**(合并/不动点都在事实计算侧),位置分类与旧
 * 实现逐条对齐:
 *
 * 逃逸位:返回/失败值、语言函数(含未解析/分发)实参、赋值 RHS 写入外部
 * 容器根(参数/全局/解引用根——本地绑定根是帧内重绑/存储,不逃逸)、
 * 闭包捕获(env 生命周期超过 region 帧)。
 *
 * 白名单使用位(只读不死,不涉案):容器字段/下标/解引用的**接收者**读、
 * 内建调用实参位(rt 纯操作,push 到外部数组的悬垂是 v1 已知边界)、二元
 * 运算操作数、纯丢弃、构造器组件位(region 容器装 region 值,同生共死)。
 */
private class RegionEscapeCheck(
    private val model: RegionModel,
    private val table: Map<kotlin.Any, RegionModel.Facts>,
    private val materialize: (CoreExpr) -> Unit,
) {
    fun run(body: CoreBlock) {
        checkBlock(body, RegionModel.Facts.EMPTY)
    }

    private fun checkBlock(block: CoreBlock, fallback: RegionModel.Facts) {
        for (stmt in block.stmts) checkStmt(stmt, table[stmt] ?: fallback)
    }

    private fun checkStmt(stmt: CoreStmt, f: RegionModel.Facts) {
        when (stmt) {
            is CoreBindStmt -> checkExpr(stmt.value, f)
            is CoreAssignStmt -> {
                val value = stmt.value
                if (model.mayBe(value, f) || model.mayHold(value, f)) {
                    val root = model.rootSlot(stmt.target)
                    // 目标是本地绑定 = 帧内重绑/帧内容器存储(不逃逸);参数/全局/
                    // 解引用根 = 外部容器(逃逸):记录为需物化位置,由 CoreToLow
                    // 在降下时插入 rt_region_materialize 调用。
                    if (root == null || root !in model.localSlots) materialize(value)
                }
                checkLValue(stmt.target, f)
                checkExpr(value, f)
            }

            is CoreMultiBranch -> {
                for (b in stmt.branches) {
                    checkExpr(b.cond, table[b.cond] ?: f)
                    checkBlock(b.block, f)
                }
                stmt.elseBlock?.let { checkBlock(it, f) }
            }

            is CoreWhileStmt -> {
                // 循环 cond 在收敛态单独求值——事实表有它自己的快照。
                checkExpr(stmt.cond, table[stmt.cond] ?: f)
                checkBlock(stmt.body, f)
                stmt.step?.let { checkBlock(it, f) }
            }

            is CoreForStmt -> {
                checkExpr(stmt.start, table[stmt.start] ?: f)
                stmt.end?.let { checkExpr(it, table[it] ?: f) }
                checkBlock(stmt.body, f)
            }

            is CoreScopeStmt -> checkBlock(stmt.block, f)

            is CoreExprStmt -> checkExpr(stmt.expr, f)

            is CoreExitStmt ->
                // 返回/失败位 = 逃逸位:记录为需物化位置。
                stmt.value?.let { v ->
                    checkExpr(v, f)
                    if (model.mayBe(v, f) || model.mayHold(v, f)) {
                        materialize(v)
                    }
                }

            is CoreBreakStmt, is CoreContinueStmt -> Unit
        }
    }

    private fun checkLValue(lv: CoreLValue, f: RegionModel.Facts) {
        when (lv) {
            is CoreNameLValue -> Unit
            is CoreFieldLValue -> checkLValue(lv.receiver, f)
            is CoreIndexLValue -> {
                checkLValue(lv.receiver, f)
                checkExpr(lv.index, f)
            }
            is CoreDerefLValue -> checkExpr(lv.expr, f)
        }
    }

    private fun checkExpr(expr: CoreExpr, f: RegionModel.Facts) {
        when (expr) {
            is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit, is CoreTriboolLit,
            is CoreZeroExpr, is CoreNameExpr, is CoreTagExpr, is CoreFnAddrExpr, is CoreTrapExpr -> Unit

            is CorePayloadExpr -> checkExpr(expr.value, f)
            is CoreUnaryMinus -> checkExpr(expr.inner, f)
            is CoreCastExpr -> {
                checkExpr(expr.inner, f)
                expr.dynBound?.let { checkExpr(it, f) }
            }

            is CoreMapLit -> expr.entries.forEach { (k, v) ->
                checkExpr(k, f)
                checkExpr(v, f)
            }

            is CoreBinaryExpr -> {
                checkExpr(expr.left, f)
                checkExpr(expr.right, f)
            }

            is CoreMutNewExpr -> checkExpr(expr.value, f)

            is CoreIndexExpr -> {
                checkExpr(expr.receiver, f)
                checkExpr(expr.index, f)
            }

            is CoreFieldExpr -> checkExpr(expr.receiver, f)
            is CoreDerefExpr -> checkExpr(expr.receiver, f)

            is CoreCallExpr -> {
                val builtin = (expr.callee as? CoreNameExpr)?.symbol is BuiltinSymbol
                checkExpr(expr.callee, f)
                for (a in expr.args) {
                    // 语言函数(及未解析)实参位 = 逃逸位;内建实参位是白名单(纯操作)。
                    if (!builtin && (model.mayBe(a, f) || model.mayHold(a, f))) {
                        materialize(a)
                    }
                    checkExpr(a, f)
                }
            }

            // 分发调用的实现形参种类未知——实参位一律按逃逸位(保守)。
            is CoreDispatchCall ->
                expr.args.forEach { a ->
                    if (model.mayBe(a, f) || model.mayHold(a, f)) materialize(a)
                    checkExpr(a, f)
                }

            is CoreNewExpr -> expr.fields.forEach { (_, v) -> checkExpr(v, f) }
            is CoreArrayLit -> expr.elements.forEach { checkExpr(it, f) }
            is CoreResultExpr -> expr.args.forEach { checkExpr(it, f) }
            is CoreCatchExpr -> {
                checkExpr(expr.left, f)
                checkExpr(expr.right, f)
            }

            // 失败值位 = 逃逸位:记录为需物化位置。
            is CoreFailExpr ->
                expr.value?.let { v ->
                    checkExpr(v, f)
                    if (model.mayBe(v, f) || model.mayHold(v, f)) {
                        materialize(v)
                    }
                }

            is CoreIfExpr -> {
                checkExpr(expr.cond, f)
                checkBlock(expr.thenBlock, f)
                expr.elseBlock?.let { checkBlock(it, f) }
            }

            is CoreMatchExpr -> {
                checkExpr(expr.scrutinee, f)
                expr.arms.forEach { arm ->
                    arm.guard?.let { checkExpr(it, f) }
                    checkExpr(arm.result, f)
                }
            }

            is CoreBlockExpr -> checkBlock(expr.block, f)

            is CoreLambdaExpr -> {
                // 捕获位是逃逸位:env 的生命周期超过 region 帧(闭包值可被继续
                // 传递/存储——RT_CLOSURE 恒走堆,不受 region 生存期约束)。
                for (cap in expr.captures) {
                    val slot = cap.slotId
                    if (slot != null && (slot in f.be || model.holdsRegion(f, slot))) {
                        materialize(expr)
                    }
                }
                checkBlock(expr.body, f)
                expr.tailExpr?.let { checkExpr(it, f) }
            }
        }
    }
}

    /** 分配类构造(L3 region 逃逸判定口径):**全部**堆对象产物(record/数组
     *  字面量/Map 字面量/变体/分配类内建调用)。字符串 `+` 运算符(Str 操作数
     *  的 Add)同属分配类——rt 层 str_cat 的新鲜堆对象(与 concat 内建同性
     *  质;运算符形态不走内建调用节点,曾因漏识别让 region 字符串经赋值逃逸
     *  而被未点名)。与 L2 的 isAllocatingCtor(verifyNoHeap 内,**故意**只认
     *  结构/变体构造——数组/字符串另有栈化通道)范围不同,合并前先读两边
     *  的口径注释,别"去重"成错的。 */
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

    // ----- 分配可达性验证 -----

    private fun verifyNoHeap(
        fn: CoreFunction,
        flatFuns: Map<String, List<Int>>,
        visited: MutableSet<String>,
        fail: (Span, String) -> Unit,
    ) {
        if (!visited.add(fn.name)) return
        val at = if (fn.memLocal) "@mem(\"local\"):契约函数 ${fn.name} 内" else "@mem(\"local\"):被调 ${fn.name} 内"

        // 本函数内可作为无头实参的名字：栈化名 + f$raw 参数（及 Val 别名）。
        val rawAnalysis = IdentityRawAnalysis(program)
        val rawHeaderlessNames = mutableSetOf<String>().apply { addAll(stackNamesOf(fn)) }
        val ownRawIdxs = program.rawFuns[fn.name]?.flatMap { it.indices }?.distinct().orEmpty()
        if (ownRawIdxs.isNotEmpty()) rawHeaderlessNames.addAll(rawAnalysis.headerlessNames(fn, ownRawIdxs))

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
        val stackLambdas = identitySet<CoreLambdaExpr>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.stackSlot && stmt.value is CoreLambdaExpr) {
                    stackLambdas += stmt.value as CoreLambdaExpr
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)

        // v1 契约形态边界:inout/var 对象参数需要入口克隆/COW 分配。
        fn.params.forEach { p ->
            if (p.kind != BindKind.Val && p.type.isObjTypeish) {
                fail(fn.body.span, "$at inout/var 对象参数 ${p.name}(入口克隆/COW 分配)")
            }
        }

        object : CoreWalk() {
            // L2 口径(与 RegionModel 的 L3 全量分配类判定**故意**不同):
            // 只有结构/变体构造进"无法栈化"——数组/字符串有栈化通道,其余
            // 分配类(数组字面量/Map/str_cat 族)不在此判定内。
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
                                val rawVersions = program.rawFuns[sym.name]
                                val rawHeaderlessMask = rawVersions?.flatMap { it.indices }?.distinct()
                                    ?.filter { idx ->
                                        expr.args.getOrNull(idx)?.let {
                                            it is CoreNameExpr && it.name in rawHeaderlessNames &&
                                                rawAnalysis.isHeaderlessType(it.type)
                                        } == true
                                    }?.toSet().orEmpty()
                                val rawCall = rawVersions != null && rawHeaderlessMask.isNotEmpty() &&
                                    rawVersions.any { it.indices.toSet() == rawHeaderlessMask }
                                when {
                                    expr.flatCallee && sym.name in flatFuns ->
                                        // flat 分派:递归验证被调体内。
                                        target?.let { verifyNoHeap(it, flatFuns, visited, fail) }

                                    rawCall && target != null ->
                                        // 无头分派:递归验证无头版本体内。
                                        verifyNoHeap(target, flatFuns, visited, fail)

                                    target != null && target.memLocal ->
                                        // 被调同契约:递归验证。
                                        verifyNoHeap(target, flatFuns, visited, fail)

                                    target != null ->
                                        // v1 保守:普通调用要求被调同契约或 flat。
                                        fail(expr.span, "$at 调用 ${sym.name}(未标注 @mem(\"local\"),无法证明无堆)")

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
            "push", "keys", "bytes", "gather",
        )
    }
}
