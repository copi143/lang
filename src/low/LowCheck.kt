package lumos.low

import lumos.ast.low.*

/**
 * Low-level AST 的内部不变量检查。
 *
 * 与 CoreCheck 同样定位：下降器产出的结构自洽性兜底，违反时以异常终止。
 * 当前覆盖：
 * - 每个函数有基本块，块标签唯一，终结符引用的块都存在，跳转参数个数匹配；
 * - SSA：每个 temp 恰好定义一次，每处 use 都有定义，且定义支配使用；
 * - 指令操作数类型一致（含 `LowType.Ptr(null)` 作为指针通配）；
 * - `LowReturn` 与函数签名一致；
 * - 所有权配对（retain/release 粗检）：release 只接受产出位或派生位的值，
 *   同一值不允许在同一路径上释放两次；携带未结引用的产出位不允许未经
 *   逃逸（存储、返回、传参、闭包捕获、环境写入）到达退出点。
 *
 * 所有权检查按 may 语义（汇合取并集）在 CFG 上做不动点：分支互斥的
 * 各自释放被判合法，合并后再次释放或退出时仍持引用被判违规。槽级
 * 计数（alloca 槽被多次排空）与精确到路径的分析属后续阶段，当前
 * 近似以牺牲部分检出率为代价保持零误报（docs/ownership.md §9 期 1）。
 */
class LowCheck(private val module: LowModule) {
    fun check() {
        for (fn in module.functions) checkFunction(fn)
    }

    private fun checkFunction(fn: LowFunction) {
        // ffi 外部函数仅有签名声明，无函数体，跳过基本块检查。
        if (fn.isFfi && fn.blocks.isEmpty()) return
        check(fn.blocks.isNotEmpty()) { "LowCheck: 函数 ${fn.name} 没有基本块" }
        val labels = mutableSetOf<String>()
        fn.blocks.forEach { b ->
            check(labels.add(b.label)) { "LowCheck: 重复的块标签 ${b.label}（${fn.name}）" }
        }
        val byLabel = fn.blocks.associateBy { it.label }

        // SSA 唯一定义。
        val defs = mutableMapOf<Int, LowType>()
        for (b in fn.blocks) {
            for (inst in b.instructions) {
                defOf(inst)?.let { d ->
                    check(dsPut(defs, d)) { "LowCheck: temp %${d.id} 在 ${fn.name} 被定义多次" }
                }
            }
        }

        for (b in fn.blocks) {
            val where = "${fn.name}@${b.label}"
            val used = mutableListOf<LowValue>()
            for (inst in b.instructions) {
                used += usesOf(inst)
                checkInst(inst, where)
            }
            used += usesOfTerminator(b.terminator)
            checkTerminator(b.terminator, byLabel, fn, where)
            for (v in used) {
                if (v is LowTemp) {
                    check(defs.containsKey(v.id)) { "LowCheck: $where 使用了未定义的 temp %${v.id}" }
                }
            }
        }

        checkDominance(fn, byLabel)
        checkOwnership(fn)
    }

    // ------------------------------------------------------------ 支配检查

    /** temp 定义位置：块内序号（块参数的引用形态见所有权边转移，不参与 temp 支配）。 */
    private fun defSites(fn: LowFunction): Map<Int, Pair<String, Int>> {
        val sites = HashMap<Int, Pair<String, Int>>()
        for (b in fn.blocks) {
            b.instructions.forEachIndexed { i, inst ->
                defOf(inst)?.let { d -> sites[d.id] = b.label to i }
            }
        }
        return sites
    }

    /**
     * 支配检查：每处 temp 使用必须被其定义支配（同块内定义先于使用）。
     * 入口块为首块；不可达块的支配集为自身，跨块使用自然被判违规。
     */
    private fun checkDominance(fn: LowFunction, byLabel: Map<String, LowBlock>) {
        val reachable = reachableBlocks(fn)
        val labels = fn.blocks.map { it.label }.filter { it in reachable }
        if (labels.isEmpty()) return
        val entry = labels.first()
        val preds = HashMap<String, MutableSet<String>>()
        labels.forEach { preds[it] = mutableSetOf() }
        for (b in fn.blocks.filter { it.label in reachable }) {
            for (s in succsOf(b.terminator).filter { it in reachable }) preds[s]?.add(b.label)
        }
        val all = labels.toSet()
        val dom = HashMap<String, Set<String>>()
        dom[entry] = setOf(entry)
        labels.filter { it != entry }.forEach { dom[it] = all }
        var changed = true
        while (changed) {
            changed = false
            for (l in labels) {
                if (l == entry) continue
                val ps = preds[l] ?: emptySet()
                val next = if (ps.isEmpty()) setOf(l) else {
                    var acc: Set<String>? = null
                    for (p in ps) {
                        val dp = dom[p] ?: all
                        acc = if (acc == null) dp else acc intersect dp
                    }
                    (acc ?: all) + l
                }
                if (next != dom[l]) {
                    dom[l] = next
                    changed = true
                }
            }
        }
        val sites = defSites(fn)
        val violations = mutableListOf<String>()
        for (b in fn.blocks) {
            val domHere = dom[b.label] ?: all
            val used = mutableListOf<Pair<LowValue, Int>>()
            b.instructions.forEachIndexed { i, inst ->
                usesOf(inst).forEach { used += it to i }
            }
            when (val t = b.terminator) {
                is LowBr -> t.args.forEach { used += it to b.instructions.size }
                is LowCondBr -> (t.thenArgs + t.elseArgs).forEach { used += it to b.instructions.size }
                else -> {}
            }
            for ((v, idx) in used) {
                if (v !is LowTemp) continue
                val site = sites[v.id] ?: continue
                val (defLabel, defIdx) = site
                val ok = if (defLabel == b.label) defIdx < idx else defLabel in domHere
                if (!ok) {
                    violations += "LowCheck: ${fn.name}@${b.label} 在序号 $idx 使用 temp %${v.id} 先于其定义（定义位于 $defLabel，不支配使用点）"
                }
            }
        }
        check(violations.isEmpty()) { violations.joinToString("\n") }
    }

    private fun succsOf(t: LowTerminator): List<String> = when (t) {
        is LowBr -> listOf(t.dest)
        is LowCondBr -> listOf(t.thenBlock, t.elseBlock)
        is LowSwitch -> t.cases.map { it.second } + t.default
        is LowReturn, is LowUnreachable -> emptyList()
    }

    /** 入口可达块集合：不可达块（下降器残留的死块）的出边不参与支配与所有权。 */
    private fun reachableBlocks(fn: LowFunction): Set<String> {
        if (fn.blocks.isEmpty()) return emptySet()
        val byLabel = fn.blocks.associateBy { it.label }
        val entry = fn.blocks.first().label
        val seen = mutableSetOf(entry)
        val queue = ArrayDeque(listOf(entry))
        while (queue.isNotEmpty()) {
            val label = queue.removeFirst()
            val block = byLabel[label] ?: continue
            for (s in succsOf(block.terminator)) if (seen.add(s)) queue.addLast(s)
        }
        return seen
    }

    // ---------------------------------------------------- 所有权配对（P1）

    /** 返回指针但不产出新引用的运行时函数（借用语义；ffi 函数同理）。 */
    private val borrowPtrRt: Set<String> = setOf(
        "rt_slot_obj", "rt_cow_slot", "rt_field_slot", "rt_closure_fn", "rt_closure_env", "rt_array_slot",
        "rt_slot_obj_raw", "rt_cow_slot_raw", "rt_closure_fn_raw", "rt_closure_env_raw",
        "rt_obj_array_get", "rt_map_get", "rt_ptr_slot",
    )

    /** 接管指针参数的 rt 函数(C 侧取得调用方引用的所有权:增长释放旧表/转移新表)。
     *  rt_region_free 同类:接管 region 句柄并整块释放(bump 区,rt_region_new
     *  的产出由此排空——pop/free 配对,free 是句柄的唯一消费点)。 */
    private val consumeArgsRt: Set<String> = setOf("rt_map_slot", "rt_map_cow", "rt_region_free")

    /** ffi 外部函数名集合（C 侧拥有返回指针，按借用处理）。 */
    private val ffiNames: Set<String> by lazy {
        module.functions.filter { it.isFfi }.map { it.name }.toSet()
    }

    /** may 语义所有权状态：汇合取并集。 */
    private class OwnState {
        /** 携带未结引用（rc 账目 +1 未 -1）的产出位；退出时未逃逸即泄漏。 */
        val produced = HashSet<String>()

        /** 本路径上已释放；再释放即双重释放。 */
        val released = HashSet<String>()

        /** 派生可释位：alloca/inout 槽 load、env load；引用账目在槽或环境侧。 */
        val derived = HashSet<String>()

        /** 已逃逸：存储、返回、传参、闭包捕获、环境写入。 */
        val escaped = HashSet<String>()
        fun mergeFrom(o: OwnState) {
            produced += o.produced
            released += o.released
            derived += o.derived
            escaped += o.escaped
        }

        fun kill(pos: String) {
            produced -= pos
            released -= pos
            derived -= pos
            escaped -= pos
        }

        fun sameAs(o: OwnState): Boolean =
            produced == o.produced && released == o.released && derived == o.derived && escaped == o.escaped
    }

    private fun posOf(v: LowValue): String? = when (v) {
        is LowTemp -> "t${v.id}"
        is LowParamRef -> "p${v.index}"
        else -> null
    }

    /** 槽寻址根：gep/cast/load 链归约到 alloca 槽或参数；基址无法归约的 gep
     *  视为对象字段地址（COW 结果、调用返回的对象句柄等），其槽内引用由对象持有。 */
    private sealed interface SlotRoot {
        data class Slot(val pos: String) : SlotRoot
        data object Param : SlotRoot
        data object Field : SlotRoot
        data object None : SlotRoot
    }

    private fun slotRootOf(v: LowValue, defInst: Map<Int, LowInst>): SlotRoot = when (v) {
        is LowTemp -> when (val d = defInst[v.id]) {
            is LowAlloca -> SlotRoot.Slot("t${v.id}")
            is LowGep -> when (val base = slotRootOf(d.base, defInst)) {
                SlotRoot.None -> SlotRoot.Field
                else -> base
            }
            is LowCast -> slotRootOf(d.value, defInst)
            // 槽内指针值再取字段/载荷地址（对象槽内联读写）：根的引用账目仍在槽侧。
            is LowLoad -> slotRootOf(d.ptr, defInst)
            else -> SlotRoot.None
        }

        is LowParamRef -> SlotRoot.Param
        else -> SlotRoot.None
    }

    /**
     * 所有权配对粗检（docs/ownership.md §9 期 1）。
     *
     * 产出位：`LowRetain` 目标、`LowClone`/`LowCow` 结果、返回指针/Result 的
     * 非借用调用（含间接调用）结果。派生位：alloca/inout 槽 load、env load、
     * 函数参数，以及从槽内指针值经固定偏移 load 出的字段引用（对象槽内联写）。
     * 逃逸：store、env store、闭包捕获、br 实参、返回值。
     *
     * 违规：release 无产出（借用释放）、同一路径二次释放、退出时仍有未逃逸
     * 产出位（泄漏）。槽级计数与支配树精确分析不在此范围。
     */
    private fun checkOwnership(fn: LowFunction) {
        if (fn.blocks.isEmpty()) return
        val reachable = reachableBlocks(fn)
        val byLabel = fn.blocks.associateBy { it.label }
        val defInst = HashMap<Int, LowInst>()
        fn.blocks.forEach { b -> b.instructions.forEach { defOf(it)?.let { d -> defInst[d.id] = it } } }
        val preds = HashMap<String, MutableSet<String>>()
        fn.blocks.forEach { preds[it.label] = mutableSetOf() }
        fn.blocks.forEach { b ->
            if (b.label in reachable) succsOf(b.terminator).forEach { s -> preds[s]?.add(b.label) }
        }

        // 入口状态：函数参数为派生位（借用进本函数，禁止直接 release 的宽松
        // 近似：此处仍放行，槽级与参数级账目在后续阶段收紧）。
        val entryState = OwnState()
        fn.params.indices.forEach { entryState.derived += "p$it" }

        val inState = HashMap<String, OwnState>()
        val outState = HashMap<String, OwnState>()
        val work = ArrayDeque(reachable)
        inState[fn.blocks.first().label] = entryState
        while (work.isNotEmpty()) {
            val label = work.removeFirst()
            val block = byLabel.getValue(label)
            val merged = OwnState()
            if (label == fn.blocks.first().label) merged.mergeFrom(entryState)
            for (p in preds[label] ?: emptyList()) {
                mergeEdge(outState[p], p, label, byLabel, merged)
            }
            if (inState[label]?.sameAs(merged) == true && outState.containsKey(label)) continue
            inState[label] = merged
            val out = transferBlock(fn, block, merged, defInst)
            val changed = outState[label]?.sameAs(out) != true
            outState[label] = out
            if (changed) work.addAll(succsOf(block.terminator))
        }

        // 验证遍：在收敛后的入口状态上重放，收集违规（不可达块不参与）。
        val violations = mutableListOf<String>()
        for (b in fn.blocks) {
            if (b.label !in reachable) continue
            transferBlock(fn, b, inState.getValue(b.label), defInst, violations, verify = true)
        }
        check(violations.isEmpty()) { violations.joinToString("\n") }
    }

    /** 边转移：br/cbr 实参中的产出位移动到目标块参数位。 */
    private fun mergeEdge(
        out: OwnState?,
        fromLabel: String,
        toLabel: String,
        byLabel: Map<String, LowBlock>,
        target: OwnState,
    ) {
        if (out == null) return
        val from = byLabel[fromLabel] ?: return
        val dest = byLabel[toLabel] ?: return
        fun pass(args: List<LowValue>, params: List<LowParam>) {
            args.forEachIndexed { i, arg ->
                val k = posOf(arg) ?: return@forEachIndexed
                if (k in out.produced) {
                    target.produced += "bp$toLabel:${params[i].name}"
                    target.derived += "bp$toLabel:${params[i].name}"
                }
            }
        }
        when (val t = from.terminator) {
            is LowBr -> if (t.dest == toLabel) pass(t.args, dest.params)
            is LowCondBr -> {
                if (t.thenBlock == toLabel) pass(t.thenArgs, dest.params)
                if (t.elseBlock == toLabel) pass(t.elseArgs, dest.params)
            }

            else -> {}
        }
        target.mergeFrom(out)
    }

    /** 块内顺序转移；verify 时把违规写入 violations（退出点的泄漏检查也在此）。 */
    private fun transferBlock(
        fn: LowFunction,
        block: LowBlock,
        inState: OwnState,
        defInst: Map<Int, LowInst>,
        violations: MutableList<String>? = null,
        verify: Boolean = false,
    ): OwnState {
        val s = OwnState().also { it.mergeFrom(inState) }
        block.params.forEach { p -> s.kill("bp${block.label}:${p.name}"); s.derived += "bp${block.label}:${p.name}" }

        fun escape(v: LowValue) {
            posOf(v)?.let { k -> s.produced -= k; s.escaped += k }
        }

        fun escapePos(k: String) {
            s.produced -= k
            s.escaped += k
        }

        fun produce(k: String) {
            s.produced += k
            s.derived += k
            s.released -= k
        }

        fun blame(msg: String) {
            if (verify) violations?.add("LowCheck: ${fn.name}@${block.label} $msg")
        }

        block.instructions.forEachIndexed { i, inst ->
            val where = "${fn.name}@${block.label}[$i]"
            defOf(inst)?.let { d -> s.kill("t${d.id}") }
            when (inst) {
                // retain 只让目标变为派生可释位：retain/release 的账目在对象级，
                // 经 Result 浅拷贝与槽别名后由别的临时排空（releaseResult 的
                // cell 释放、releaseBinding 的再次 load+release），temp 级
                // 计不住这对 +1/-1；漏 retain 仍由 release 合法性检出。
                is LowRetain -> posOf(inst.value)?.let { k -> s.produced -= k; s.derived += k }
                is LowClone -> produce("t${inst.result.id}")
                is LowCow -> produce("t${inst.result.id}")
                is LowRelease -> {
                    if (inst.value is LowGlobalRef) {
                        // 静态全局常量(字符串字面量的静态 Obj):生命周期与进程等同,
                        // release 在运行时是哨兵 no-op,所有权账目透明(不计产出/派生)。
                    } else {
                        val k = posOf(inst.value)
                        if (k == null) {
                            blame("$where release 的目标不是位置值")
                        } else when {
                            k in s.produced -> {
                                s.produced -= k
                                s.released += k
                            }

                            k in s.released -> blame("$where 同一值 %$k 被释放两次")
                            k in s.derived -> s.released += k
                            else -> blame("$where release 的目标 %$k 没有对应的引用产出（借用释放）")
                        }
                    }
                }

                is LowCall, is LowCallIndirect -> {
                    val result = when (inst) {
                        is LowCall -> inst.result
                        is LowCallIndirect -> inst.result
                        else -> null
                    }
                    val calleeName = (inst as? LowCall)?.callee as? LowFuncRef
                    val ffi = calleeName != null && ffiNames.contains(calleeName.name)
                    val borrow = calleeName != null && borrowPtrRt.contains(calleeName.name)
                    if (calleeName != null && calleeName.name == "rt_retain") {
                        // 调用形式的 retain（LowerExpr/LowerVariant 的读出接管）：
                        // 与 LowRetain 同等对待——只放行释放，不计 temp 级账目。
                        inst.args.firstOrNull()?.let { a -> posOf(a)?.let { p -> s.derived += p } }
                    }
                    if (calleeName != null && calleeName.name in consumeArgsRt) {
                        // C 侧接管参数引用:按已逃逸消费(增长释放旧表/转移新表,
                        // 调用方不得再释放)。
                        inst.args.forEach { a -> posOf(a)?.let { p -> escapePos(p) } }
                    }
                    if (result != null && !ffi && !borrow && calleeName?.name != "rt_retain") {
                        // 只有指针型结果计产出（Result 聚合的载荷账目在 cell 级，
                        // 由 releaseResult 的派生释放排空）。裸地址、不透明外部类型这类
                        // 非对象的指针值不持引用,下降层不会为它们发 release——按指令上的标志
                        // 与下降层同判,否则被非局部退出丢弃的这类结果会被误报成泄漏。
                        val owned = when (inst) {
                            is LowCall -> inst.resultOwned
                            is LowCallIndirect -> inst.resultOwned
                            else -> true
                        }
                        if (result.type is LowType.Ptr && owned) produce("t${result.id}")
                    }
                }

                is LowClosureCreate -> {
                    produce("t${inst.result.id}")
                    inst.captures.forEach { c -> posOf(c.value)?.let { k -> s.produced -= k; s.escaped += k } }
                }
                // env load 为派生位：捕获快照经 store 入本地槽（env 保留引用），
                // drop 函数可直接释放 env load。见 snapshotCaptures / runDrop。
                is LowEnvLoad -> s.derived += "t${inst.result.id}"
                is LowEnvStore -> escape(inst.value)
                is LowStore -> escape(inst.value)
                is LowLoad -> when (slotRootOf(inst.ptr, defInst)) {
                    is SlotRoot.Slot, is SlotRoot.Param, is SlotRoot.Field -> s.derived += "t${inst.result.id}"
                    SlotRoot.None -> {}
                }

                is LowCast -> {
                    val kv = posOf(inst.value)
                    val kr = "t${inst.result.id}"
                    if (typeOf(inst.result) == LowType.Ptr(null) && typeOf(inst.value) is LowType.Ptr) {
                        // 引用句柄 → opaque 指针的地址派生(bitcast 视图):不是新引用
                        // ——释放责任在原句柄的账目上(绑定的释放路径),
                        // 不继承 produced(布局透明化的 objFieldSlot 寻址走此)。
                    } else if (kv != null && kv in s.produced) {
                        s.produced -= kv
                        produce(kr)
                    } else if (kv != null && kv in s.derived) {
                        s.derived += kr
                    }
                }

                is LowSelect -> {
                    val arms = listOf(inst.thenValue, inst.elseValue).mapNotNull { posOf(it) }
                    if (arms.any { it in s.produced }) produce("t${inst.result.id}")
                    else if (arms.any { it in s.derived }) s.derived += "t${inst.result.id}"
                }

                else -> {}
            }
        }
        when (val t = block.terminator) {
            is LowReturn -> {
                t.value?.let { escape(it) }
                if (s.produced.isNotEmpty()) {
                    blame("退出点仍有未释放的引用：${s.produced.sorted().joinToString(", ") { "%$it" }}")
                }
            }

            is LowUnreachable -> if (s.produced.isNotEmpty()) {
                blame("终止点仍有未释放的引用：${s.produced.sorted().joinToString(", ") { "%$it" }}")
            }

            is LowBr -> t.args.forEach { escape(it) }
            is LowCondBr -> (t.thenArgs + t.elseArgs).forEach { escape(it) }
            is LowSwitch -> {}
        }
        return s
    }

    // ------------------------------------------------------------- defs/uses

    private fun dsPut(defs: MutableMap<Int, LowType>, t: LowTemp): Boolean = defs.put(t.id, t.type) == null

    /** 指令的结果定义；alloca 的结果是槽指针。 */
    private fun defOf(inst: LowInst): LowTemp? = when (inst) {
        is LowAlloca -> inst.result
        is LowLoad -> inst.result
        is LowAtomicRmw -> inst.result
        is LowGep -> inst.result
        is LowBin -> inst.result
        is LowFNeg -> inst.result
        is LowCmp -> inst.result
        is LowCast -> inst.result
        is LowSelect -> inst.result
        is LowCall -> inst.result
        is LowCallIndirect -> inst.result
        is LowClosureCreate -> inst.result
        is LowEnvLoad -> inst.result
        is LowClone -> inst.result
        is LowCow -> inst.result
        is LowVectorBin -> inst.result
        is LowVectorCmp -> inst.result
        is LowVectorSelect -> inst.result
        is LowVectorSplat -> inst.result
        is LowVectorExtract -> inst.result
        is LowVectorInsert -> inst.result
        is LowVectorShuffle -> inst.result
        is LowVectorReduce -> inst.result
        is LowVectorCast -> inst.result
        is LowSyscall -> inst.result
        // 无结果指令。
        is LowStore, is LowEnvStore, is LowRetain, is LowRelease -> null
    }

    private fun usesOf(inst: LowInst): List<LowValue> = when (inst) {
        is LowAlloca -> emptyList()
        is LowLoad -> listOf(inst.ptr)
        is LowAtomicRmw -> listOf(inst.ptr, inst.value)
        is LowStore -> listOfNotNull(inst.ptr, inst.value)
        is LowGep -> listOf(inst.base) + inst.indices
        is LowBin -> listOf(inst.left, inst.right)
        is LowFNeg -> listOf(inst.value)
        is LowCmp -> listOf(inst.left, inst.right)
        is LowCast -> listOf(inst.value)
        is LowSelect -> listOf(inst.cond, inst.thenValue, inst.elseValue)
        is LowCall -> listOf(inst.callee) + inst.args
        is LowCallIndirect -> listOfNotNull(inst.fn, inst.env) + inst.args
        is LowClosureCreate -> listOfNotNull(inst.fn, inst.dropFn) + inst.captures.map { it.value }
        is LowEnvLoad -> listOf(inst.env)
        is LowEnvStore -> listOf(inst.env, inst.value)
        is LowRetain -> listOf(inst.value)
        is LowRelease -> listOf(inst.value)
        is LowClone -> listOf(inst.value)
        is LowCow -> listOf(inst.ptr)
        is LowVectorBin -> listOf(inst.left, inst.right)
        is LowVectorCmp -> listOf(inst.left, inst.right)
        is LowVectorSelect -> listOf(inst.cond, inst.thenValue, inst.elseValue)
        is LowVectorSplat -> listOf(inst.scalar)
        is LowVectorExtract -> listOf(inst.vector)
        is LowVectorInsert -> listOf(inst.vector, inst.scalar)
        is LowVectorShuffle -> listOf(inst.left, inst.right)
        is LowVectorReduce -> listOf(inst.vector)
        is LowVectorCast -> listOf(inst.value)
        is LowSyscall -> inst.args
    }

    private fun usesOfTerminator(t: LowTerminator): List<LowValue> = when (t) {
        is LowBr -> t.args
        is LowCondBr -> listOf(t.cond) + t.thenArgs + t.elseArgs
        is LowSwitch -> listOf(t.value)
        is LowReturn -> listOfNotNull(t.value)
        is LowUnreachable -> emptyList()
    }

    // ------------------------------------------------------------ type rules

    /** 字符串与 unit 不自带类型(见 [selfType]):检查器语义为放行。 */
    private fun typeOf(v: LowValue): LowType? = v.selfType

    /**
     * 顶层类型兼容：`LowType.Ptr(null)` 是不透明指针（opaque pointer），与任何类型兼容
     * （字符串与 unit 这类值不自带类型，也走这里）。两边都是指针时继续比 pointee。
     */
    private fun compatible(expected: LowType?, actual: LowType?): Boolean = when {
        expected == null || actual == null -> true
        expected == actual -> true
        // 任意一边是 opaque 指针（pointee 为 null），与任何类型兼容
        (expected is LowType.Ptr && expected.pointee == null) || (actual is LowType.Ptr && actual.pointee == null) -> true
        expected is LowType.Ptr && actual is LowType.Ptr -> pointeeCompatible(expected.pointee, actual.pointee)
        else -> false
    }

    /**
     * 指针的 pointee 之间——Core 验证器「泛型对象域允许具体对象类型流入 AnyObj 槽」的
     * Low 层形态。无约束类型参数走对象域擦除：实例共享一份擦除后的代码（T → AnyObj，即
     * 不透明指针），调用点的实参保留具体类型——形参 [AnyObj] 是 Ptr(Ptr(null))，实参
     * [Pair] 是 Ptr(Ptr(Struct…))。两边都是指针、其中一边 pointee 未知即兼容（同布局）；
     * 但不透明指针不等于标量数组（[i32] 是 Ptr(Int)，与对象数组布局不同）。
     */
    private fun pointeeCompatible(expected: LowType?, actual: LowType?): Boolean = when {
        expected == actual -> true
        expected is LowType.Ptr && actual is LowType.Ptr ->
            expected.pointee == null || actual.pointee == null || pointeeCompatible(expected.pointee, actual.pointee)
        else -> false
    }

    private fun isNumeric(t: LowType?) = t is LowType.Int || t is LowType.Float

    private fun checkOperand(v: LowValue, expected: LowType?, where: String, what: String) {
        val actual = typeOf(v)
        check(compatible(expected, actual)) {
            "LowCheck: $where 的 $what 期望 $expected，实际 $actual"
        }
    }

    private fun checkSame(left: LowValue, right: LowValue, where: String, what: String) {
        val lt = typeOf(left)
        val rt = typeOf(right)
        check(compatible(lt, rt)) { "LowCheck: $where 的 $what 两侧类型不一致：$lt vs $rt" }
    }

    private fun checkInst(inst: LowInst, where: String) {
        when (inst) {
            is LowAlloca -> check(inst.result.type is LowType.Ptr) { "LowCheck: $where 的 alloca 结果必须是指针" }

            is LowLoad -> {
                check(typeOf(inst.ptr) is LowType.Ptr) { "LowCheck: $where 的 load 目标必须是指针" }
                check(inst.atomic == null || inst.volatile) { "LowCheck: $where 的 Atomic load 必须同时是 volatile" }
                check(inst.atomic == null || inst.type is LowType.Int) { "LowCheck: $where 的 Atomic load 元素必须是整数" }
                val pointee = (typeOf(inst.ptr) as? LowType.Ptr)?.pointee
                checkOperand(inst.ptr, null, where, "指针")
                check(compatible(pointee, inst.type)) {
                    "LowCheck: $where 的 load 类型 ${inst.type} 与指针 pointee $pointee 不一致"
                }
            }

            is LowStore -> {
                check(typeOf(inst.ptr) is LowType.Ptr) { "LowCheck: $where 的 store 目标必须是指针" }
                check(inst.atomic == null || inst.volatile) { "LowCheck: $where 的 Atomic store 必须同时是 volatile" }
                check(inst.atomic == null || typeOf(inst.value) is LowType.Int) {
                    "LowCheck: $where 的 Atomic store 元素必须是整数"
                }
                val pointee = (typeOf(inst.ptr) as? LowType.Ptr)?.pointee
                check(compatible(pointee, typeOf(inst.value))) {
                    "LowCheck: $where 的 store 值 ${typeOf(inst.value)} 与 pointee $pointee 不一致"
                }
            }

            is LowGep -> check(typeOf(inst.base) is LowType.Ptr) { "LowCheck: $where 的 gep 基址必须是指针" }

            is LowAtomicRmw -> {
                check(typeOf(inst.ptr) is LowType.Ptr) { "LowCheck: $where 的 Atomic RMW 目标必须是指针" }
                check(inst.volatile) { "LowCheck: $where 的 Atomic RMW 必须同时是 volatile" }
                check(inst.result.type is LowType.Int && typeOf(inst.value) == inst.result.type) {
                    "LowCheck: $where 的 Atomic RMW 结果与操作数必须是同一整数类型"
                }
                val pointee = (typeOf(inst.ptr) as? LowType.Ptr)?.pointee
                check(compatible(pointee, inst.result.type)) {
                    "LowCheck: $where 的 Atomic RMW 类型 ${inst.result.type} 与 pointee $pointee 不一致"
                }
            }

            is LowBin -> {
                checkSame(inst.left, inst.right, where, "二元运算")
                check(isNumeric(typeOf(inst.left))) { "LowCheck: $where 的二元运算操作数不是数值" }
                check(compatible(typeOf(inst.left), inst.result.type)) {
                    "LowCheck: $where 的二元运算结果类型与操作数不一致"
                }
            }

            is LowFNeg -> {
                check(typeOf(inst.value) is LowType.Float) { "LowCheck: $where 的 fneg 操作数必须是浮点" }
                check(compatible(typeOf(inst.value), inst.result.type)) {
                    "LowCheck: $where 的 fneg 结果类型与操作数不一致"
                }
            }

            is LowCmp -> {
                checkSame(inst.left, inst.right, where, "比较")
                check(inst.result.type == LowI1) { "LowCheck: $where 的比较结果必须是 i1" }
            }

            is LowCast -> check(isNumeric(inst.to) || inst.to is LowType.Ptr) {
                "LowCheck: $where 的 cast 目标必须是数值或指针"
            }

            is LowSelect -> {
                check(typeOf(inst.cond) == LowI1) {
                    "LowCheck: $where 的 select 条件必须是 i1"
                }
                checkSame(inst.thenValue, inst.elseValue, where, "select")
                check(compatible(typeOf(inst.thenValue), inst.result.type)) {
                    "LowCheck: $where 的 select 结果类型与分支不一致"
                }
            }

            is LowCall -> {
                val fn = typeOf(inst.callee) as? LowType.Func
                check(fn != null) { "LowCheck: $where 的被调者必须是函数引用" }
                if (fn != null) {
                    if (fn.vararg) {
                        check(inst.args.size >= fn.params.size) {
                            "LowCheck: $where 的 vararg 调用实参数 ${inst.args.size} 少于固定形参数 ${fn.params.size}"
                        }
                    } else {
                        check(fn.params.size == inst.args.size) {
                            "LowCheck: $where 的调用实参数 ${inst.args.size} 与形参数 ${fn.params.size} 不一致"
                        }
                    }
                    inst.args.forEachIndexed { i, a ->
                        if (i < fn.params.size) checkOperand(a, fn.params[i], where, "第 $i 个实参")
                    }
                    inst.result?.let { r ->
                        check(compatible(fn.ret, r.type)) {
                            "LowCheck: $where 的调用结果类型与签名不一致"
                        }
                    }
                }
            }

            is LowSyscall -> {
                // args[0] 是调用号,全部实参 64 位整型(Check 已收敛 u64)。
                check(inst.args.size in 1..7) { "LowCheck: $where 的 syscall 实参数 ${inst.args.size} 越界(1~7)" }
                inst.args.forEach { a ->
                    check(typeOf(a) == LowI64) { "LowCheck: $where 的 syscall 实参类型 ${typeOf(a)} 不是 i64" }
                }
                check(inst.result.type == LowI64) { "LowCheck: $where 的 syscall 结果必须是 i64" }
            }

            // 以下指令尚未由 CoreToLow 生成；规则随下降实现补充，这里只保证类型可查。
            is LowCallIndirect, is LowClosureCreate, is LowEnvLoad, is LowEnvStore, is LowRetain, is LowRelease, is LowClone, is LowCow, is LowVectorBin, is LowVectorCmp, is LowVectorSelect, is LowVectorSplat, is LowVectorExtract, is LowVectorInsert, is LowVectorShuffle, is LowVectorReduce, is LowVectorCast -> Unit
        }
    }

    private fun checkTerminator(
        term: LowTerminator,
        byLabel: Map<String, LowBlock>,
        fn: LowFunction,
        where: String,
    ) {
        fun target(label: String, args: List<LowValue>, what: String) {
            val dest = byLabel[label]
            check(dest != null) { "LowCheck: $where 的 $what 跳转到不存在的块 $label" }
            if (dest != null) {
                check(dest.params.size == args.size) {
                    "LowCheck: $where 跳转 $label 的参数个数 ${args.size} 与块参数 ${dest.params.size} 不一致"
                }
            }
        }

        when (term) {
            is LowBr -> target(term.dest, term.args, "br")
            is LowCondBr -> {
                check(typeOf(term.cond) == LowI1) { "LowCheck: $where 的条件跳转条件必须是 i1" }
                target(term.thenBlock, term.thenArgs, "then")
                target(term.elseBlock, term.elseArgs, "else")
            }

            is LowSwitch -> {
                check(isNumeric(typeOf(term.value))) { "LowCheck: $where 的 switch 值必须是数值" }
                term.cases.forEach { (tag, label) -> target(label, emptyList(), "case $tag") }
                target(term.default, emptyList(), "default")
            }

            is LowReturn -> {
                val v = term.value
                when {
                    fn.ret == null -> check(v == null || v === LowUnitValue || typeOf(v) == null) {
                        "LowCheck: $where 的 void 函数不能返回值"
                    }

                    // fn.ret 非 null(上一分支已消化 null):无值 return 恒违约,直接点名。
                    v == null -> error("LowCheck: $where 缺少返回值")

                    else -> checkOperand(v, fn.ret, where, "返回值")
                }
            }

            is LowUnreachable -> Unit
        }
    }
}
