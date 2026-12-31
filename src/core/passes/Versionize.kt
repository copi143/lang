package lumos.core.passes

import lumos.ast.*
import lumos.ast.core.*
import lumos.proof.range.RangeEnvironment
import java.math.BigInteger
import lumos.shared.identitySet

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

    /** identity struct 名集（flat/无头版本互斥判定用）。 */
    private val identityStructs: Set<String> = program.decls
        .filterIsInstance<StructDecl>()
        .filter { it.identity }
        .mapTo(mutableSetOf()) { it.name }

    /** 每函数的常量版本数预算(F4 代价模型第一块:版本爆炸的硬上限)。 */
    internal val CONST_VERSION_BUDGET = 2

    fun lower(): CoreProgram {
        val facts = program.callFacts ?: return program
        val flatFuns = linkedMapOf<String, List<Int>>()
        val flatCalls = identitySet<CoreCallExpr>()
        val rawAnalysis = IdentityRawAnalysis(program)
        val rawFuns = decideRaw(rawAnalysis)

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
                            // 平版调用判定:同名函数 + 任一 struct 参数位是栈上名字。
                            val flatStructCall = callee is FunSymbol && callee.name == fn.name &&
                                structIdxs.any { i ->
                                    expr.args.getOrNull(i)?.let { isStackedName(it, stackNames) } == true
                                }
                            if (flatStructCall) {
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
        val constPlan = decideConst(flatFuns.keys + rawFuns.keys)
        constPlan.callVersions.forEach { (call, version) -> call.constCallee = version }

        // F3-D 边界可信版本化:与 flat/const 互斥的第三类版本(一函数一套)。
        val trustedPlan = decideTrusted(flatFuns.keys + constPlan.funs.keys + rawFuns.keys)
        trustedPlan.callVersions.forEach { (call, version) -> call.trustedCallee = version }
        if (flatFuns.isEmpty() && constPlan.funs.isEmpty() && trustedPlan.funs.isEmpty() && rawFuns.isEmpty()) return program
        var result = program.copy(flatFuns = flatFuns, constFuns = constPlan.funs, trustedFuns = trustedPlan.funs, rawFuns = rawFuns)
        if (trustedPlan.funs.isNotEmpty()) {
            // 版本函数(副本)并入 functions——同 ABI 签名,CoreToLow 照常
            // 降级(下标免检查——判定副本的 boundsProven 标记经 TrustedCopy
            // 搬运;frameId 取新值 + return/fail 退出目标同步改指)。
            val maxFrame = (result.functions.maxOfOrNull { it.frameId } ?: 0) + 1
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

    // ----- identity struct 无头版本（f$raw） -----

    /**
     * 无头版本计划（纯读）：只给「实际会被无头实参调用」的候选函数/参数子集
     * 产生 `f$raw` 版本。种子是各函数里传给候选函数安全参数位的栈化名
     * （identity struct 或栈闭包）；再沿每个已选无头版本的 raw 参数（含 Val
     * 别名）转发闭包传播。普通堆对象调用仍走原版，只有无头调用链产生无头版本；
     * 同一函数的多组无头参数子集各得一个版本，调用点按实参的无头集合匹配。
     */
    private fun decideRaw(analysis: IdentityRawAnalysis): Map<String, List<RawVersion>> {
        val candidates = analysis.safeRawParams()
        if (candidates.isEmpty()) return emptyMap()
        val fnByName = program.functions.associateBy { it.name }
        val needed = linkedMapOf<String, LinkedHashSet<List<Int>>>()
        var changed = true

        fun scan(fn: CoreFunction, names: Set<String>) {
            if (names.isEmpty()) return
            object : CoreWalk() {
                override fun walkExpr(expr: CoreExpr) {
                    if (expr is CoreCallExpr) {
                        val callee = expr.callee as? CoreNameExpr
                        val calleeName = (callee?.symbol as? FunSymbol)?.name
                        val safeIdxs = calleeName?.let { candidates[it] }
                        if (calleeName != null && safeIdxs != null) {
                            val mask = safeIdxs.filter { idx ->
                                val arg = expr.args.getOrNull(idx)
                                arg is CoreNameExpr && arg.name in names &&
                                    analysis.isHeaderlessType(arg.type)
                            }
                            if (mask.isNotEmpty()) {
                                val masks = needed.getOrPut(calleeName) { linkedSetOf() }
                                if (masks.add(mask)) changed = true
                            }
                        }
                    }
                    super.walkExpr(expr)
                }
            }.walkBlock(fn.body)
        }

        for (fn in program.functions) {
            scan(fn, stackNamesOf(fn))
        }
        while (changed) {
            changed = false
            val snapshot = needed.mapValues { it.value.toList() }
            for ((fnName, masks) in snapshot) {
                val fn = fnByName[fnName] ?: continue
                for (mask in masks) {
                    scan(fn, stackNamesOf(fn) + analysis.headerlessNames(fn, mask))
                }
            }
        }
        return needed.mapValues { (fnName, masks) ->
            val singleCandidate = candidates.getValue(fnName).size == 1
            masks.sortedBy { it.joinToString(",") }.map { mask ->
                val name = if (singleCandidate) "$fnName\$raw"
                else "$fnName\$raw" + mask.joinToString("_")
                RawVersion(mask, name)
            }
        }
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
     *
     * 调用方长度事实走 [LenFlow](结构化的前向数据流:分支合流取交集、
     * 循环回边不动点、inout 重绑失效、影子绑定不出作用域)——顺序遍历
     * 快照会在合流点保留后遍历分支的值/忽略回边,误证 → 免检越界。
     */
    /**
     * 测试入口:LenFlow 在 [caller] 体上逐语句的事实快照(事实层单测——
     * 分支合流取交集/循环回边不动点/inout 失效各自可断言,与
     * NoHeap.regionFacts 同款)。
     */
    internal fun lenFactsOf(caller: CoreFunction, target: CoreFunction): Map<Any, Map<String, BigInteger>> {
        val snapshots = mutableMapOf<Any, LenFacts>()
        LenFlow(program, target, snapshots) { _: CoreCallExpr, _: Int, _: BigInteger -> }.scan(caller.body)
        return snapshots
    }

    internal fun decideTrusted(excluded: Set<String>): TrustedPlan {
        val funs = linkedMapOf<String, List<TrustedVersion>>()
        val callVersions = java.util.IdentityHashMap<CoreCallExpr, Int>()

        for (fn in program.functions) {
            if (fn.isFfi || fn.memStack || fn.memLocal || fn.memRegion || '$' in fn.name) continue
            if (fn.name in excluded) continue
            // 函数体含 lambda 不候选:副本是逐节点拷贝,lambda 的 frameId
            // (NL 帧标识、CoreVerifier 的 core-unique-lambda-frame 不变量)
            // 原样保留 → 副本并入 program 后帧 id 重复(ICE);NL 连线也按
            // frameId 索引,remap 牵连大——v1 排除(与 flat 的"函数体无
            // lambda"同纪律,常量版本不拷体不受影响)。
            if (fn.containsLambda()) continue
            // 参数位 → 该位的 LEN_CONST 实参(值 k 去重、预算上限)。
            val lenConstCalls = mutableListOf<Triple<CoreCallExpr, Int, BigInteger>>()
            for (caller in program.functions) {
                LenFlow(program, fn) { call, i, k ->
                    lenConstCalls += Triple(call, i, k)
                }.scan(caller.body)
            }
            if (lenConstCalls.isEmpty()) continue

            // 按 (参数位, k) 聚合:每个组合生成一个版本(预算 2)。
            val byParam =
                lenConstCalls.groupBy { it.second }.mapValues { (_, calls) -> calls.groupBy { it.third }.toList() }
            val versions = mutableListOf<TrustedVersion>()
            for ((idx, byK) in byParam) {
                for ((k, calls) in byK) {
                    if (versions.size >= CONST_VERSION_BUDGET) break
                    val paramName = fn.params[idx].name
                    // 判定副本(结构拷贝;exit 目标保持原帧——不进树,自洽
                    // 无虑)——proveWith 在副本上打 boundsProven,原版树不动。
                    val judgeBody = TrustedCopy(program, null, null).rewriteBlock(fn.body)
                    // @requires 契约谓词的参数区间(如 i < len(xs) 配合 len = k
                    // 收出的下标区间)作为判定前提——运行时入口检查验证 requires
                    // 后区间成立,版本副本的下标免检查由此 sound。
                    val paramRanges = requiresRanges(fn, mapOf(paramName to k))
                    val nodes = BoundsProve(program).proveWith(
                        fn.copy(body = judgeBody), mapOf(paramName to k), paramRanges
                    )
                    if (nodes.isEmpty()) continue
                    val allProven = nodes.all { n ->
                        (n as? CoreIndexExpr)?.boundsProven == true || (n as? CoreIndexLValue)?.boundsProven == true
                    }
                    if (!allProven) continue
                    val v = TrustedVersion(idx, paramName, k, "${fn.name}\$trusted${versions.size}", fn, judgeBody)
                    versions += v
                    for (call in calls) callVersions[call.first] = versions.size - 1
                }
            }
            if (versions.isNotEmpty()) funs[fn.name] = versions
        }
        return TrustedPlan(funs, callVersions)
    }

    /**
     * @requires 契约谓词的参数区间:参数全域环境注入版本化的数组长度事实
     * (数组参数 → 调用方实参的 k),再逐条收窄 requires——两端有限的区间
     * 作为判定前提传给 BoundsProve.proveWith。运行时入口检查验证 requires
     * 后这些区间成立,版本副本的下标免检查由此 sound。
     */
    private fun requiresRanges(fn: CoreFunction, arrayLens: Map<String, BigInteger>): Map<String, Pair<BigInteger, BigInteger>> {
        if (fn.requires.isEmpty()) return emptyMap()
        var env = RangeEnvironment.initial(fn)
        for ((param, k) in arrayLens) {
            val fact = env[param] ?: continue
            env = env.with(param, fact.type, fact.range, arrayLength = lumos.proof.range.Range.singleton(k))
        }
        for (req in fn.requires) {
            env = env.narrow(req, truth = true)
        }
        val out = LinkedHashMap<String, Pair<BigInteger, BigInteger>>()
        for (name in env.names()) {
            val range = env[name]?.range ?: continue
            val lo = range.lower as? lumos.proof.range.Bound.Finite ?: continue
            val hi = range.upper as? lumos.proof.range.Bound.Finite ?: continue
            out[name] = lo.value to hi.value
        }
        return out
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
            // 退出目标改指:函数帧退出(非 loop 帧)且帧号是旧版本帧。
            val exitsOldFrame = newFrameId != null && s is CoreExitStmt &&
                s.target is CoreFrame.Function && s.target.frameId == oldFrameId
            if (exitsOldFrame) {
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
            // 全 Val(常量位 beta 归约的前提;inout 写回 / var 可变副本不参与)。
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
                                    if (constKey(arg) != null && !fn.params[i].type.isObjTypeish && fn.params[i].type != SemaType.Unit) {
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
            val (idx, values) = constArgs.entries.map { it.key to it.value.distinctBy(::constKey) }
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
        is CoreTriboolLit -> "t" to e.value
        is CoreCharLit -> "c" to e.value
        else -> null
    }

    /** 可拆聚合参数下标集(多聚合全拆——收益驱动与 @mem(stack)/NoHeap 约束驱动共用)。
     *  条件(每个聚合):全标量字段、非 identity、非 ffi、≤4 字段、
     *  使用画像 ⊆ {FIELD_READ, DROPPED}。函数级:全 Val 参数、
     *  非聚合参数全标量、无 lambda、非 ffi、非编译器生成名。 */
    internal fun flatCandidateIdxs(fn: CoreFunction, facts: CallFacts): List<Int> {
        if (fn.isFfi || '$' in fn.name) return emptyList()
        // identity struct 参数走无头版本（f$raw）或原版，不拆字段 flat（一函数一套版本机制）。
        if (fn.params.any { (it.type as? SemaType.Struct)?.name in identityStructs }) return emptyList()
        // @mem(region)(L3):体内分配走 region,版本化 v1 不叠加(与 memStack 同理)。
        if (fn.memRegion) return emptyList()
        // lambda 体(NL/捕获)v1 排除。
        if (fn.containsLambda()) return emptyList()

        // 全 Val(拆字段后无写回/可变副本通道)。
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
                .firstOrNull { it.name == (structParam.type as SemaType.Struct).name } ?: return emptyList()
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
            is SemaType.Struct, is SemaType.Variant, is SemaType.Array, is SemaType.Map, is SemaType.Mut, is SemaType.Fun, SemaType.Str, SemaType.AnyObj, is SemaType.FfiStruct -> true

            else -> false
        }

    private fun isStackedName(arg: CoreExpr, stackNames: Set<String>): Boolean =
        arg is CoreNameExpr && arg.name in stackNames

}

// ----- F3-D 调用方长度事实流 -----

/** 长度事实:名字 → 该名字**当前**的数组长度。只收"到达调用点的全部
 *  执行路径上都成立"的事实——合并取交集,不可证即无事实(不生成 =
 *  安全)。 */
private typealias LenFacts = Map<String, BigInteger>

/** 前向数据流的合并(交集):同名同值才保留,不同值即失效。 */
private fun meet(a: LenFacts?, b: LenFacts): LenFacts = a?.filter { (n, k) -> b[n] == k } ?: b

/** array(k) 构造的字面量长度(k);非 array 构造为 null。 */
private fun arrayConstLen(arg: CoreExpr): BigInteger? {
    val call = arg as? CoreCallExpr ?: return null
    val callee = call.callee as? CoreNameExpr ?: return null
    if (callee.name != "array" || callee.symbol !is BuiltinSymbol) return null
    return call.args.singleOrNull()?.let { (it as? CoreIntLit)?.value }
}

/** 绑定/赋值目标名的长度事实来源:array(k) 构造取 k;名字转名取源名的
 *  事实(源无事实 → null)。 */
private fun bindLen(value: CoreExpr, facts: LenFacts): BigInteger? =
    arrayConstLen(value) ?: (value as? CoreNameExpr)?.let { facts[it.name] }

/**
 * 调用方长度事实流(F3-D 判定侧的流安全):结构化的前向数据流,取代早期的
 * 顺序遍历快照(合流点保留后遍历分支的值、循环回边被忽略——两者都误证,
 * 生成免检版本 → 运行期越界无人拦)。Core 是结构化控制流,不需要 CFG:
 *
 * - **事实来源**:bind/assign 到 array(k) 构造;名字转名(源名带事实)。
 *   下标/字段写不动长度(数组长度不可变);
 * - **合并(交集)**:if/else-if 链、match 臂、作用域/块出口——同名同值
 *   才保留。两分支 4/2 → 失效;影子绑定(var 内层)不出作用域(出口与
 *   入口取交集,外层绑定的事实不被内层覆盖泄漏);
 * - **循环**:头状态取 entry∩体出∩步进 的**不动点**(回边合并);调用点
 *   记录用收敛后的状态(不动点轮次静默记录,防未收敛状态误证)。体内有
 *   break/continue 时退出状态整体失效——break/continue 的中间态无法
 *   静态合并,v1 保守(循环内调用仍正常记录);
 * - **调用副作用**:实参名位于被调 **inout 形参**位 → 该名字事实
 *   失效(被调可能重绑——实测 rebind 传播到调用方);未解析到本 program
 *   的被调(跨模块)与分发调用 → 全部名字实参失效;内置调用(print/len/
 *   array…)全 Val,无重绑通道,不失效;
 * - **lambda 体是独立根**(空事实进场):捕获只读(lambda 只能捕获 val
 *   绑定,对捕获 var 的赋值被 CoreToLow 拒绝),外层事实在闭包调用时
 *   未必成立,不继承;
 * - **for 循环变量**在体内遮蔽同名外层绑定(体内该名字无事实)。
 */
private class LenFlow(
    private val program: CoreProgram,
    private val target: CoreFunction,
    /** 事实快照表(测试入口才传):逐语句记录入口事实——合并规则错了在
     *  这里现形,不必构造"免检越界"的运行期形态。放在 recorder 之前,
     *  保持调用点的尾 lambda 语法(尾 lambda 绑定最后一个参数)。 */
    private val snapshots: MutableMap<Any, LenFacts>? = null,
    private val recorder: (CoreCallExpr, Int, BigInteger) -> Unit,
) : StructuredFlow<LenFacts>(maxRounds = 8) {
    /** 扫描入口:记录 target 的全部 LEN_CONST 调用点(带合流后的事实)。 */
    fun scan(body: CoreBlock) {
        flowBlock(body, emptyMap())
    }

    override fun flowBlock(block: CoreBlock, facts: LenFacts): LenFacts {
        var f = facts
        for (stmt in block.stmts) {
            if (snapshots != null && recording) snapshots[stmt] = f
            f = flowStmt(stmt, f)
        }
        return f
    }

    private fun flowStmt(stmt: CoreStmt, f: LenFacts): LenFacts = when (stmt) {
        is CoreBindStmt -> {
            val vf = flowExpr(stmt.value, f)
            val len = bindLen(stmt.value, vf)
            if (len != null) vf + (stmt.name to len) else vf - stmt.name
        }

        is CoreAssignStmt -> {
            val lf = flowLValue(stmt.target, f)
            val vf = flowExpr(stmt.value, lf)
            val name = (stmt.target as? CoreNameLValue)?.name
            if (name == null) vf
            else {
                val len = bindLen(stmt.value, vf)
                if (len != null) vf + (name to len) else vf - name
            }
        }

        is CoreMultiBranch -> {
            var acc: LenFacts? = null
            for (b in stmt.branches) {
                val cf = flowExpr(b.cond, f)
                acc = meet(acc, flowBlock(b.block, cf))
            }
            val ef = stmt.elseBlock?.let { flowBlock(it, f) } ?: f
            meet(acc, ef)
        }

        is CoreWhileStmt -> flowLoop(f, stmt.cond, stmt.body, stmt.step)

        is CoreForStmt -> {
            val sf = flowExpr(stmt.start, f)
            if (stmt.end != null) flowExpr(stmt.end, sf)
            // 循环变量遮蔽同名外层绑定(体内该名字不是数组)。
            flowLoop(sf - stmt.name, null, stmt.body, null)
        }

        is CoreScopeStmt -> {
            val bf = flowBlock(stmt.block, f)
            // 作用域出口:新鲜绑定消亡、影子绑定回归——与入口取交集。
            meet(bf, f)
        }

        is CoreExprStmt -> flowExpr(stmt.expr, f)

        is CoreExitStmt -> if (stmt.value != null) flowExpr(stmt.value, f) else f

        is CoreBreakStmt, is CoreContinueStmt -> f
    }

    /** 循环:驱动器见 [StructuredFlow.flowLoop];must 事实取交集,break 整体失效。 */
    private fun flowLoop(entry: LenFacts, cond: CoreExpr?, body: CoreBlock, step: CoreBlock?): LenFacts =
        super.flowLoop(entry, cond, body, step, { a, b -> meet(a, b) }) { header, bodyOut, stepOut ->
            // break/continue 的中间态无法并入退出状态——保守整体失效。
            if (hasBreakOrContinue(body)) emptyMap() else meet(header, stepOut)
        }

    override fun flowExpr(expr: CoreExpr, f: LenFacts): LenFacts = when (expr) {
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit, is CoreTriboolLit, is CoreZeroExpr, is CoreNameExpr, is CoreFnAddrExpr, is CoreTrapExpr -> f

        is CoreTagExpr -> flowExpr(expr.value, f)
        is CorePayloadExpr -> flowExpr(expr.value, f)
        is CoreMutNewExpr -> flowExpr(expr.value, f)

        is CoreMapLit -> {
            var s = f
            for ((k, v) in expr.entries) {
                s = flowExpr(k, s)
                s = flowExpr(v, s)
            }
            s
        }

        is CoreBinaryExpr -> flowExpr(expr.right, flowExpr(expr.left, f))
        is CoreUnaryMinus -> flowExpr(expr.inner, f)
        is CoreCastExpr -> if (expr.dynBound != null) flowExpr(expr.dynBound, flowExpr(expr.inner, f))
        else flowExpr(expr.inner, f)

        is CoreFieldExpr -> flowExpr(expr.receiver, f)
        is CoreIndexExpr -> flowExpr(expr.index, flowExpr(expr.receiver, f))
        is CoreDerefExpr -> flowExpr(expr.receiver, f)

        is CoreCallExpr -> {
            var s = flowExpr(expr.callee, f)
            for (a in expr.args) s = flowExpr(a, s)
            flowCallEffects(expr, s)
        }

        // 分发调用的实现形参种类未知——保守失效全部名字实参。
        is CoreDispatchCall -> {
            var s = f
            for (a in expr.args) s = flowExpr(a, s)
            killNames(expr.args, s)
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

        is CoreMatchExpr -> {
            var s = flowExpr(expr.scrutinee, f)
            for (arm in expr.arms) {
                val gf = arm.guard?.let { flowExpr(it, s) } ?: s
                s = meet(s, flowExpr(arm.result, gf))
            }
            s
        }

        is CoreCatchExpr -> flowExpr(expr.right, flowExpr(expr.left, f))

        is CoreIfExpr -> {
            val cf = flowExpr(expr.cond, f)
            val tf = flowBlock(expr.thenBlock, cf)
            val ef = if (expr.elseBlock != null) flowBlock(expr.elseBlock, cf) else cf
            meet(tf, ef)
        }

        is CoreBlockExpr -> {
            val bf = flowBlock(expr.block, f)
            meet(bf, f)
        }

        is CoreFailExpr -> if (expr.value != null) flowExpr(expr.value, f) else f

        is CoreResultExpr -> {
            var s = f
            for (a in expr.args) s = flowExpr(a, s)
            s
        }

        is CoreLambdaExpr -> {
            // 独立根:外层事实不继承(lambda 只能捕获 val 绑定,无重绑
            // 通道);体/尾表达式内的调用按体内事实记录。
            val bf = flowBlock(expr.body, emptyMap())
            if (expr.tailExpr != null) flowExpr(expr.tailExpr, bf)
            f
        }
    }

    private fun flowLValue(lv: CoreLValue, f: LenFacts): LenFacts = when (lv) {
        is CoreNameLValue -> f
        is CoreFieldLValue -> flowLValue(lv.receiver, f)
        is CoreIndexLValue -> flowExpr(lv.index, flowLValue(lv.receiver, f))
        is CoreDerefLValue -> flowExpr(lv.expr, f)
    }

    /** 调用的版本化副作用:LEN_CONST 实参记录 + inout 位失效。 */
    private fun flowCallEffects(call: CoreCallExpr, f: LenFacts): LenFacts {
        val sym = (call.callee as? CoreNameExpr)?.symbol
        // 1) 目标被调:数组参数位的名字事实/直接 array(k) 构造 → 记录。
        if (sym is FunSymbol && sym.name == target.name && recording) {
            call.args.forEachIndexed { i, arg ->
                if (i >= target.params.size) return@forEachIndexed
                if (target.params[i].type !is SemaType.Array) return@forEachIndexed
                val k = when (arg) {
                    is CoreNameExpr -> f[arg.name]
                    else -> arrayConstLen(arg)
                }
                if (k != null) recorder(call, i, k)
            }
        }
        // 2) inout 实参位 → 名字事实失效(被调可能重绑;实测传播)。
        val calleeFn = (sym as? FunSymbol)?.let { s -> program.functions.firstOrNull { it.name == s.name } }
        // 内置调用(print/len/array…)全 Val,无重绑通道。
        if (calleeFn == null && sym is BuiltinSymbol) return f
        var out = f
        call.args.forEachIndexed { i, arg ->
            val name = (arg as? CoreNameExpr)?.name ?: return@forEachIndexed
            // 未解析被调(跨模块)→ 该位一律按 inout 处理(保守)。
            val inout =
                calleeFn == null || calleeFn.params.getOrNull(i)?.kind == BindKind.Inout
            if (inout) out = out - name
        }
        return out
    }

    private fun killNames(args: List<CoreExpr>, f: LenFacts): LenFacts {
        var out = f
        for (a in args) {
            val name = (a as? CoreNameExpr)?.name ?: continue
            out = out - name
        }
        return out
    }

}
