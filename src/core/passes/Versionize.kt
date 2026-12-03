package lumos.core.passes

import java.math.BigInteger

import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.StructDecl
import lumos.ast.core.*
import lumos.shared.diag.Span

/**
 * 函数版本化决策（F3 v1：flat 版本——同签名函数按调用上下文分裂 ABI）。
 *
 * 对满足条件的函数产生 f$flat 版本（struct 参数拆字段传递）：
 * - 可拆 struct 参数（全标量字段、非 identity/ffi——栈化候选同款），
 *   多聚合全拆（F3-B；签名膨胀由每聚合 ≤4 字段控制），其余参数
 *   全标量、全 Val（inout 不拆）；
 * - 该参数的使用画像 ⊆ {FIELD_READ, DROPPED}（CallFacts——体内只字段读/
 *   丢弃，无存储/转发/逃逸形态）；
 * - 存在至少一个调用点的该实参位是栈化名（Versionize 树判——实参是
 *   CoreNameExpr 且其名字在调用方的 stackSlot 绑定中）；
 * - 函数体无 lambda（NL/捕获通道 v1 排除）、非 ffi、非编译器生成名
 *   （泛型实例/闭包 thunk 不拆）。
 *
 * 产物（无结构变化，标记型）：
 * - CoreProgram.flatFuns：函数名 → struct 参数下标（CoreToLow 产生版本）；
 * - 调用点 CoreCallExpr.flatCallee = true（lowerCall 分派到 f$flat，
 *   优先于实参的 escapeBox 装箱——装箱点变分派点）。
 *
 * F3-A 常量版本化（同 pass 的第二类版本决策）：调用点实参是标量字面量
 * （CallFacts.ArgForm.CONST 的原料）→ 按值生成 f$const<k> 版本（签名删
 * 常量参数位，常量在版本 prologue 直存参数槽——体零改写，折叠交给 SROA）。
 * 每函数只挑一个参数位（不同值种类数最少——同值合并收益最大），版本数
 * 有预算（[CONST_VERSION_BUDGET]，F4 代价模型的第一块）；与 flat 计划
 * 互斥（一个函数一套版本机制，v1 不叠加）。判定纯读（[decideConst]，
 * CoreVerifier 契约的单一事实源），lower 只落地标记。
 *
 * 边界不变量（与设计定稿一致）：原版 f 保留（OBJ 调用点/递归边走原版）；
 * flat 版与原版语义等价——参数栈槽组装是字段值拷贝，Val 借用无写回；
 * const 版与原版语义等价——常量进参数槽 = 实参进参数槽（beta 归约）。
 */
class Versionize(private val program: CoreProgram) {

    /** 每函数的常量版本数预算(F4 代价模型第一块:版本爆炸的硬上限)。 */
    internal val CONST_VERSION_BUDGET = 2

    fun lower(): CoreProgram {
        val facts = program.callFacts ?: return program
        val flatFuns = linkedMapOf<String, List<Int>>()
        val flatCalls = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<CoreCallExpr, Boolean>()
        )

        for (fn in program.functions) {
            val idxs = flatCandidateIdxs(fn, facts)
            // @mem(stack)(L1):签名强制 flat——无条件进计划(多聚合全拆),
            // 所有调用点(任意实参形态)走 flat;堆实参由调用侧拆字段传值。
            if (fn.memStack && idxs.isNotEmpty()) {
                flatFuns[fn.name] = idxs
                for (caller in program.functions) {
                    object : CoreWalk() {
                        override fun walkExpr(expr: CoreExpr) {
                            if (expr is CoreCallExpr) {
                                val callee = (expr.callee as? CoreNameExpr)?.symbol
                                if (callee is FunSymbol && callee.name == fn.name) {
                                    flatCalls.add(expr)
                                }
                            }
                            super.walkExpr(expr)
                        }
                    }.walkBlock(caller.body)
                }
                continue
            }
            // 收益驱动:多聚合全拆(F3-B 放宽——每聚合位独立满足候选条件,
            // 签名膨胀由每聚合 ≤4 字段控制)。分派条件:任一可拆位实参是
            // 栈化名——消除该位的 escapeBox 装箱是硬收益;其余位的"读字段
            // 传值"与原版"传句柄+被调内读字段"成本持平。
            val structIdxs = idxs
            // 扫描全部函数体内的调用点:任一可拆位的实参是栈化名 → flat。
            var anyFlat = false
            for (caller in program.functions) {
                val stackNames = stackNamesOf(caller)
                object : CoreWalk() {
                    override fun walkExpr(expr: CoreExpr) {
                        if (expr is CoreCallExpr) {
                            val callee = (expr.callee as? CoreNameExpr)?.symbol
                            if (callee is FunSymbol && callee.name == fn.name &&
                                structIdxs.any { i ->
                                    expr.args.getOrNull(i)?.let { isStackedName(it, stackNames) } == true
                                }
                            ) {
                                flatCalls.add(expr)
                                anyFlat = true
                            }
                        }
                        super.walkExpr(expr)
                    }
                }.walkBlock(caller.body)
            }
            if (anyFlat) flatFuns[fn.name] = structIdxs
        }

        flatCalls.forEach {
            it.flatCallee = true
            // 装箱点变分派点的完整实现:flat 分派零装箱——栈化名实参的
            // escapeBox 移除(lowerName 返回栈槽地址,lowerFlatCall 经
            // objFieldSlot 直接从栈槽拆字段;不移除则装箱成堆对象再拆
            // 字段,rt_new_record 白做——benchmark 的 flat-dispatch 场景
            // 实测每轮仍有 rt_new_record 的根因)。
            it.args.forEach { a -> if (a is CoreNameExpr) a.escapeBox = false }
        }

        // F3-A 常量版本化:与 flat 互斥(已在 flat 计划的函数不再产生常量版本)。
        val constPlan = decideConst(flatFuns.keys)
        constPlan.callVersions.forEach { (call, version) -> call.constCallee = version }

        // F3-D 边界可信版本化:与 flat/const 互斥的第三类版本(一函数一套)。
        val trustedPlan = decideTrusted(flatFuns.keys + constPlan.funs.keys)
        trustedPlan.callVersions.forEach { (call, version) -> call.trustedCallee = version }
        if (flatFuns.isEmpty() && constPlan.funs.isEmpty() && trustedPlan.funs.isEmpty()) return program
        var result = program.copy(flatFuns = flatFuns, constFuns = constPlan.funs, trustedFuns = trustedPlan.funs)
        if (trustedPlan.funs.isNotEmpty()) {
            // 版本函数(副本)并入 functions——同 ABI 签名,CoreToLow 照常
            // 降级(下标免检查——判定副本的 boundsProven 标记经 TrustedCopy
            // 搬运;frameId 取新值 + return/fail 退出目标同步改指)。
            val maxFrame = (result.functions.mapNotNull { it.frameId }.maxOrNull() ?: 0) + 1
            var fid = maxFrame
            val extraFns = trustedPlan.funs.values.flatMap { versions ->
                versions.map { v ->
                    val fresh = fid++
                    val body = TrustedCopy(program, fresh, v.source.frameId).rewriteBlock(v.body)
                    v.source.copy(name = v.name, body = body, frameId = fresh)
                }
            }
            result = result.copy(functions = result.functions + extraFns)
        }
        return result
    }

    // ----- F3-D 边界可信版本化 -----

    /** 边界可信计划(纯读):funs + 逐调用点的版本序号。 */
    data class TrustedPlan(
        val funs: Map<String, List<TrustedVersion>>,
        val callVersions: Map<CoreCallExpr, Int>,
    )

    /**
     * 边界可信判定(纯读;excluded 是已进 flat/常量计划的函数名——互斥):
     * 对每个候选被调,扫描调用点的 LEN_CONST 实参(array(k))于数组参数位;
     * **在函数体副本上**跑 BoundsProve.proveWith(带入 param→k 的长度事实,
     * 副本的 Index 节点就地打标),该参数全部下标可证 → 版本(副本保留,
     * 已带 boundsProven);按 k 去重、预算上限同常量版本。
     */
    internal fun decideTrusted(excluded: Set<String>): TrustedPlan {
        val funs = linkedMapOf<String, List<TrustedVersion>>()
        val callVersions = java.util.IdentityHashMap<CoreCallExpr, Int>()

        for (fn in program.functions) {
            if (fn.isFfi || fn.memStack || fn.memLocal || fn.memRegion || '$' in fn.name) continue
            if (fn.name in excluded) continue
            // 参数位 → 该位的 LEN_CONST 实参(值 k 去重、预算上限)。
            val lenConstCalls = mutableListOf<Triple<CoreCallExpr, Int, BigInteger>>()
            for (caller in program.functions) {
                // 调用方顺序流追踪名字的当前长度事实:bind/assign 到
                // array(k) → k;转名 → 源名的事实;其余(含不可证)→ null
                // ——实参经 ANF 转名后是名字,array(k) 构造在 bind 位。
                val lenOf = mutableMapOf<String, BigInteger?>()
                val w = object : CoreWalk() {
                    override fun walkStmt(stmt: CoreStmt) {
                        when (stmt) {
                            is CoreBindStmt ->
                                lenOf[stmt.name] = arrayConstLen(stmt.value)
                                    ?: (stmt.value as? CoreNameExpr)?.let { lenOf[it.name] }

                            is CoreAssignStmt ->
                                (stmt.target as? CoreNameLValue)?.name?.let {
                                    lenOf[it] = arrayConstLen(stmt.value)
                                }

                            else -> Unit
                        }
                        super.walkStmt(stmt)
                    }

                    override fun walkExpr(expr: CoreExpr) {
                        if (expr is CoreCallExpr) {
                            val callee = (expr.callee as? CoreNameExpr)?.symbol
                            if (callee is FunSymbol && callee.name == fn.name) {
                                expr.args.forEachIndexed { i, arg ->
                                    if (i >= fn.params.size) return@forEachIndexed
                                    if (fn.params[i].type !is SemaType.Array) return@forEachIndexed
                                    val k = when (arg) {
                                        is CoreNameExpr -> lenOf[arg.name]
                                        else -> arrayConstLen(arg)
                                    }
                                    if (k != null) lenConstCalls += Triple(expr, i, k)
                                }
                            }
                        }
                        super.walkExpr(expr)
                    }
                }
                w.walkBlock(caller.body)
            }
            if (lenConstCalls.isEmpty()) continue

            // 按 (参数位, k) 聚合:每个组合生成一个版本(预算 2)。
            val byParam = lenConstCalls.groupBy { it.second }
                .mapValues { (_, calls) -> calls.groupBy { it.third }.toList() }
            val versions = mutableListOf<TrustedVersion>()
            for ((idx, byK) in byParam) {
                for ((k, calls) in byK) {
                    if (versions.size >= CONST_VERSION_BUDGET) break
                    val paramName = fn.params[idx].name
                    // 判定副本(结构拷贝;exit 目标保持原帧——不进树,自洽
                    // 无虑)——proveWith 在副本上打 boundsProven,原版树不动。
                    val judgeBody = TrustedCopy(program, null, null).rewriteBlock(fn.body)
                    val nodes = BoundsProve(program).proveWith(
                        fn.copy(body = judgeBody), mapOf(paramName to k)
                    )
                    if (nodes.isEmpty()) continue
                    if (!nodes.all { n ->
                            (n as? CoreIndexExpr)?.boundsProven == true ||
                                    (n as? CoreIndexLValue)?.boundsProven == true
                        }
                    ) continue
                    val v = TrustedVersion(idx, paramName, k, "${fn.name}\$trusted${versions.size}", fn, judgeBody)
                    versions += v
                    for (call in calls) callVersions[call.first] = versions.size - 1
                }
            }
            if (versions.isNotEmpty()) funs[fn.name] = versions
        }
        return TrustedPlan(funs, callVersions)
    }

    /** array(k) 构造的字面量长度(k);非 array 构造为 null。 */
    private fun arrayConstLen(arg: CoreExpr): BigInteger? {
        val call = arg as? CoreCallExpr ?: return null
        val callee = call.callee as? CoreNameExpr ?: return null
        if (callee.name != "array" || callee.symbol !is lumos.ast.BuiltinSymbol) return null
        return call.args.singleOrNull()?.let { (it as? CoreIntLit)?.value }
    }

    /** 函数体的结构拷贝(F3-D 的判定/落地载体):CoreRewrite 的默认重建 +
     *  两个定制——[newFrameId] 非空时把 return/fail 的退出目标帧改指
     *  它(落地副本获得 fresh frameId,与自身自洽;判定时传 null 保持原帧),
     *  且拷贝**保留 Index 节点的 boundsProven 标记**(proveWith 判定副本
     *  的打标经此传到落地副本;var 标记不在构造器,须显式搬运)。 */
    private class TrustedCopy(
        program: CoreProgram,
        private val newFrameId: Int?,
        private val oldFrameId: Int?,
    ) : CoreRewrite(program) {
        override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> {
            val result = super.rewriteExpr(expr)
            val e = result.second
            return if (expr is CoreIndexExpr && e is CoreIndexExpr) {
                val c = e.copy()
                c.boundsProven = expr.boundsProven
                result.first to c
            } else {
                result
            }
        }

        override fun rewriteLValue(lvalue: CoreLValue): Pair<List<CoreStmt>, CoreLValue> {
            val result = super.rewriteLValue(lvalue)
            val lv = result.second
            return if (lvalue is CoreIndexLValue && lv is CoreIndexLValue) {
                val c = lv.copy()
                c.boundsProven = lvalue.boundsProven
                result.first to c
            } else {
                result
            }
        }

        override fun rewriteStmt(stmt: CoreStmt): List<CoreStmt> = super.rewriteStmt(stmt).map { s ->
            if (newFrameId != null && s is CoreExitStmt &&
                s.target is CoreFrame.Function && s.target.frameId == oldFrameId
            ) {
                s.copy(target = CoreFrame.Function(newFrameId))
            } else {
                s
            }
        }
    }

    // ----- F3-A 常量版本化 -----

    /** 常量版本计划(纯读,funs + 逐调用点的版本序号)。 */
    data class ConstPlan(
        val funs: Map<String, List<ConstVersion>>,
        val callVersions: Map<CoreCallExpr, Int>,
    )

    /**
     * 常量版本判定(纯读):对每个候选函数挑一个常量实参位(不同值种类数
     * 最少),按值生成版本(预算上限),匹配的调用点绑定版本序号。
     * flatNames:互斥集(已进 flat 计划的函数跳过)。
     */
    internal fun decideConst(flatNames: Set<String> = program.flatFuns.keys): ConstPlan {
        val funs = linkedMapOf<String, List<ConstVersion>>()
        val callVersions = java.util.IdentityHashMap<CoreCallExpr, Int>()

        for (fn in program.functions) {
            if (fn.isFfi || fn.memStack || fn.memLocal || fn.memRegion || '$' in fn.name) continue
            if (fn.name in flatNames) continue
            // 全 Val(常量位 beta 归约的前提;var 位有回写/克隆语义不参与)。
            if (fn.params.any { it.kind != BindKind.Val }) continue

            // 收集该函数全部调用点的常量实参(参数位 → 字面量列表)。
            val constArgs = linkedMapOf<Int, MutableList<CoreExpr>>()
            for (caller in program.functions) {
                object : CoreWalk() {
                    override fun walkExpr(expr: CoreExpr) {
                        if (expr is CoreCallExpr) {
                            val callee = (expr.callee as? CoreNameExpr)?.symbol
                            if (callee is FunSymbol && callee.name == fn.name) {
                                expr.args.forEachIndexed { i, arg ->
                                    if (i >= fn.params.size) return@forEachIndexed
                                    if (constKey(arg) != null && !fn.params[i].type.isObjTypeish &&
                                        fn.params[i].type != SemaType.Unit
                                    ) {
                                        constArgs.getOrPut(i) { mutableListOf() } += arg
                                    }
                                }
                            }
                        }
                        super.walkExpr(expr)
                    }
                }.walkBlock(caller.body)
            }
            if (constArgs.isEmpty()) continue

            // 挑一个参数位:不同值种类数最少(同值合并收益最大);平局取序前。
            val (idx, values) = constArgs.entries
                .map { it.key to it.value.distinctBy(::constKey) }
                .minWithOrNull(compareBy({ it.second.size }, { it.first })) ?: continue

            // 版本预算:值种类超限截断(超出预算的调用点走原版)。
            val budgeted = values.take(CONST_VERSION_BUDGET)
            val versions = budgeted.mapIndexed { k, v ->
                ConstVersion(idx, v, "${fn.name}\$const$k")
            }
            funs[fn.name] = versions

            // 匹配调用点 → 版本序号。
            for (caller in program.functions) {
                object : CoreWalk() {
                    override fun walkExpr(expr: CoreExpr) {
                        if (expr is CoreCallExpr) {
                            val callee = (expr.callee as? CoreNameExpr)?.symbol
                            if (callee is FunSymbol && callee.name == fn.name) {
                                val arg = expr.args.getOrNull(idx)
                                if (arg != null) {
                                    versions.forEachIndexed { k, ver ->
                                        if (constKey(arg) == constKey(ver.value)) {
                                            callVersions[expr] = k
                                        }
                                    }
                                }
                            }
                        }
                        super.walkExpr(expr)
                    }
                }.walkBlock(caller.body)
            }
        }
        return ConstPlan(funs, callVersions)
    }

    /**
     * 标量字面量的值键(版本去重与调用点匹配;忽略 span——同值不同位置
     * 是同一版本)。字符串字面量排除(rc/静态 Obj 语义,标量 beta 归约
     * 不覆盖);ZeroExpr 排除(未初始化语义)。
     */
    private fun constKey(e: CoreExpr): Any? = when (e) {
        is CoreIntLit -> "i" to (e.value to e.tag)
        is CoreFloatLit -> "f" to e.value
        is CoreBoolLit -> "b" to e.value
        is CoreCharLit -> "c" to e.value
        else -> null
    }

    /** 可拆聚合参数下标集(多聚合全拆——收益驱动与 @mem(stack)/NoHeap 约束驱动共用)。
     *  条件(每个聚合):全标量字段、非 identity、非 ffi、≤4 字段、
     *  使用画像 ⊆ {FIELD_READ, DROPPED}。函数级:全 Val 参数、
     *  非聚合参数全标量、无 lambda、非 ffi、非编译器生成名。 */
    internal fun flatCandidateIdxs(fn: CoreFunction, facts: CallFacts): List<Int> {
        if (fn.isFfi || '$' in fn.name) return emptyList()
        // @mem(region)(L3):体内分配走 region,版本化 v1 不叠加(与 memStack 同理)。
        if (fn.memRegion) return emptyList()
        // lambda 体(NL/捕获)v1 排除。
        var hasLambda = false
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) hasLambda = true
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)
        if (hasLambda) return emptyList()

        // 全 Val(拆字段后无写回通道)。
        if (fn.params.any { it.kind != BindKind.Val }) return emptyList()
        // 聚合参数与标量参数的分界。
        val idxs = mutableListOf<Int>()
        fn.params.forEachIndexed { i, p ->
            if (p.type is SemaType.Struct) idxs += i
            else if (p.type.isObjTypeish) return emptyList()
        }
        if (idxs.isEmpty()) return emptyList()

        for (idx in idxs) {
            val structParam = fn.params[idx]
            // struct 可拆:全标量字段、非 identity、非 ffi。
            val decl = program.decls.filterIsInstance<StructDecl>()
                .firstOrNull { it.name == (structParam.type as SemaType.Struct).name }
                ?: return emptyList()
            if (decl.fields.isEmpty() || decl.fields.any { f ->
                    val s = f.sema ?: SemaType.Unit
                    s.isObjTypeish || s is SemaType.FfiStruct
                }) return emptyList()
            // v1 flat 版字段数上限(签名膨胀控制)。
            if (decl.fields.size > 4) return emptyList()
            // 使用画像:全 FIELD_READ/DROPPED。
            val uses = facts.paramUses[fn.name]?.getOrNull(idx) ?: return emptyList()
            if (uses.forms.any { it != ParamUseForm.FIELD_READ && it != ParamUseForm.DROPPED }) return emptyList()
        }
        return idxs
    }

    /** 标量判定(obj/ffi/mut 之外——含 Mut 盒/数组/Map 等)。 */
    private val SemaType.isObjTypeish: Boolean
        get() = when (this) {
            is SemaType.Struct, is SemaType.Variant, is SemaType.Array, is SemaType.Map,
            is SemaType.Mut, is SemaType.Fun, SemaType.Str, SemaType.AnyObj,
            is SemaType.FfiStruct -> true
            else -> false
        }

    private fun isStackedName(arg: CoreExpr, stackNames: Set<String>): Boolean =
        arg is CoreNameExpr && arg.name in stackNames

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
}

/** 调用点来源(span 供诊断/审计)。 */
private fun Span.human(): String = "$line:$left"
