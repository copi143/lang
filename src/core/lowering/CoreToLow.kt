package lumos.core.lowering

import lumos.ast.*
import lumos.ast.core.*
import lumos.ast.low.*
import lumos.core.passes.CoreWalk
import lumos.core.passes.isManagedObj
import lumos.low.FfiArgPlan
import lumos.low.FfiSigPlan
import lumos.low.ffiSigPlanOf
import lumos.low.ffiViewLowType
import lumos.low.ffiViewShape
import lumos.shared.diag.Span
import lumos.shared.target.Arch
import lumos.shared.num.IeeeFormat
import lumos.shared.identitySet

/**
 * Core AST -> Low-level AST 的入口。
 *
 * 职责：程序级状态（类型表 / rt 签名表 / 变体形态判定 / 非局部扫描）、
 * FunctionLowering 壳与工厂、Builder、类型工具。表达式/所有权/内建等下降
 * 在 LowerExpr / LowerOwnership / LowerBuiltin 等扩展文件。
 *
 * 已覆盖：全部 Core 表达式与语句（含闭包、间接调用、`&&` / `||`、任意元素
 * 数组的 load/store、boxed variant 的 tag 与载荷、MIXED 载荷三形态——对象 /
 * 宽标量 / 窄标量）。运行时对象模型与槽布局见 docs/object-model.md；
 * 文件职责划分见 docs/low-level-ast.md。
 */
/** 非局部退出的模块级 pending 标志全局名(声明位与所有引用位的单一事实源)。 */
internal const val NL_PENDING_NAME = "rt_nl_pending"

/** 名字读位的绑定身份(未解析 = SlotResolve 漏岗,编译期违宪而非静默丢槽)。 */
internal fun CoreNameExpr.bindingSlot(): Int =
    slotId ?: error("CoreToLow: 读位 $name 未解析绑定身份(SlotResolve 应已跑)")

/** 名字写位的绑定身份(与读位同源)。 */
internal fun CoreNameLValue.bindingSlot(): Int =
    slotId ?: error("CoreToLow: 写位 $name 未解析绑定身份(SlotResolve 应已跑)")

class CoreToLow(val arch: Arch = lumos.shared.target.Target.host().arch) {
    /** 目标指针宽度:引用槽/Addr 槽字节数(托管堆布局唯一随目标变化的量)。 */
    val ptrBytes: Int = arch.pointerBytes

    internal var tempId = 0
    internal var labelId = 0

    internal var structDecls: Map<String, StructDecl> = emptyMap()
    internal var structTypes: Map<String, LowType.Struct> = emptyMap()
    internal var structFieldIndex: Map<String, Map<String, Int>> = emptyMap()

    /** ffi struct 声明与 C 布局：字段 (offset,size) 按声明序 + 自然对齐（C 规则）。 */
    internal var ffiStructDecls: Map<String, FfiStructDecl> = emptyMap()
    internal var ffiStructTypes: Map<String, LowType.Struct> = emptyMap()
    internal var ffiFieldLayouts: Map<String, List<Pair<Int, Int>>> = emptyMap()
    internal var ffiStructSizes: Map<String, Int> = emptyMap()
    internal var ffiStructAligns: Map<String, Int> = emptyMap()

    /** 普通 struct 视图布局缓存。 */
    internal var ffiViewLayoutCache: MutableMap<String, FfiViewLayout> = mutableMapOf()

    /** struct 字段槽布局（与 decl.fields 同序）：C 风格声明序 + 自然对齐。
     *  offset 相对 payload；对象字段为 8 字节槽（unit = 槽序，掩码按单元标记），
     *  标量字段为真实宽度（任意 2..65536 位），访问经 rt_field_slot 类型化读写。 */
    internal var structFieldSlots: Map<String, List<FieldSlot>> = emptyMap()

    /** rt_new_record / rt_new_mixed 的 payload_size（字节）。 */
    internal var structPayloadSizes: Map<String, Int> = emptyMap()

    /** struct 是否含对象字段（MIXED 布局，payload 带 8 字节掩码头）。 */
    internal var structMixed: Map<String, Boolean> = emptyMap()
    internal var flatVariants: Set<String> = emptySet()

    /** 不逃逸小对象构造点 span(EscapeAnalysis 填充):Stackify 的 MIXED 栈化候选据此判定,
     *  执行见 LowerStackify.lowerStackMixedRecord。 */
    internal var stackPlaced: Set<Span> = emptySet()
    internal var flatStructs: Set<String> = emptySet()
    internal var structIds: Map<String, Int> = emptyMap()

    /** 身份 struct 名集:写入直改共享对象,不做 COW。 */
    internal var structIdentity: Set<String> = emptySet()

    /** L3 region 逃逸物化:需在堆上复制的 CoreExpr 引用集(NoHeap 填充,lowerExpr 处消费)。 */
    internal var regionMaterializePositions: Set<CoreExpr> = emptySet()

    /** 下降层的身份类型判定(`mut[T]` 盒或 identity struct)。 */
    internal fun isIdentitySema(t: SemaType?): Boolean = when (t) {
        is SemaType.Mut -> true
        is SemaType.Struct -> t.name in structIdentity
        else -> false
    }

    /** 可作为无头实参传递的类型（identity struct / fun 闭包）。 */
    internal fun isHeaderlessSema(t: SemaType?): Boolean =
        isIdentitySema(t) || t is SemaType.Fun

    internal var variantDecls: Map<String, VariantTypeDecl> = emptyMap()

    /** 表 enum 声明（列访问下降用）。 */
    internal var enumTables: Map<String, EnumDecl> = emptyMap()

    /** 常用常量与模块级全局引用（不可变 LowValue 可安全共享）。 */
    internal val zeroI32: LowConstInt = LowConstInt(0L, LowI32)
    internal val oneI32: LowConstInt = LowConstInt(1L, LowI32)
    internal val nlPendingGlobal: LowGlobalRef = LowGlobalRef(NL_PENDING_NAME, LowType.Ptr(LowI32))

    /** rt 函数签名表：callRt 按名查表，签名用 DSL 字符串声明并解析（与 resources/runtime/rt.c 对照）。
     *  DSL 格式：每行 `<ret> <name>(<param1>, <param2>, ...)`，类型：i32/i64/f32/f64/ptr/ptr(T)/void。
     */
    private val RT_SIGS_DSL = """
        ptr rt_new_record(i32, i32)
        ptr rt_new_mixed(i32, i32, i32)
        ptr rt_new_array(i32, i32)
        ptr rt_new_obj_array(i32)
        ptr rt_view_of_arr(ptr, i32, i32)
        ptr rt_retain(ptr)
        ptr rt_map_new(i32, i32)
        ptr rt_map_cow(ptr)
        ptr rt_map_slot(ptr, ptr, ptr)
        i32 rt_map_get(ptr, ptr, ptr, i32, i32)
        i32 rt_map_len(ptr)
        i32 rt_map_has(ptr, ptr)
        ptr rt_map_keys(ptr, i32, i32)
        ptr rt_map_box_i(i32, i32, i64)
        ptr rt_map_box_str(ptr)
        i32 rt_map_eq(ptr, ptr)
        ptr rt_ptr_slot(ptr, i32, i32, i32)
        void rt_view_len_check(i32)
        void rt_view_fit_check(i32, i32)
        ptr rt_arr_from_mem(ptr, i32, i32)
        void rt_mem_from_arr(ptr, ptr)
        f64 rt_fabs(f64)
        ptr rt_sub_str(ptr, i32, i32)
        ptr rt_cat_arrays(ptr, ptr, i32)
        ptr rt_cat_obj_arrays(ptr, ptr)
        ptr rt_push_obj(ptr, ptr)
        ptr rt_push_scalar(ptr, ptr, i32)
        ptr rt_push_obj_consume(ptr, ptr)
        ptr rt_push_scalar_consume(ptr, ptr, i32)
        i32 rt_parse_i32_str(ptr, ptr(i32))
        ptr rt_slice_arrays(ptr, i32, i32, i32)
        ptr rt_slice_obj_arrays(ptr, i32, i32)
        ptr rt_gather_arrays(ptr, ptr, i32)
        ptr rt_gather_obj_arrays(ptr, ptr)
        i32 rt_obj_array_eq(ptr, ptr)
        ptr rt_obj_array_get(ptr, i32)
        void rt_obj_array_set(ptr, i32, ptr)
        i32 rt_deep_eq(ptr, ptr)
        i32 rt_len_es(ptr, i32)
        ptr rt_array_slot(ptr, i32, i32)
        i32 rt_array_eq(ptr, ptr)
        void rt_set_slot_obj(ptr, i32, ptr)
        ptr rt_slot_obj(ptr, i32)
        ptr rt_cow_slot(ptr, i32)
        ptr rt_field_slot(ptr, i32)
        void rt_set_slot_obj_raw(ptr, i32, ptr)
        ptr rt_slot_obj_raw(ptr, i32)
        ptr rt_cow_slot_raw(ptr, i32)
        i32 rt_str_at(ptr, i32)
        ptr rt_str_cat(ptr, ptr)
        ptr rt_str_from_cstr(ptr)
        ptr rt_str_from_char(i32)
        ptr rt_str_from_bytes(ptr)
        i32 rt_str_len(ptr)
        ptr rt_closure_fn(ptr)
        ptr rt_closure_env(ptr)
        ptr rt_closure_fn_raw(ptr)
        ptr rt_closure_env_raw(ptr)
        ptr rt_region_new()
        void rt_region_push(ptr)
        void rt_region_pop(ptr)
        void rt_region_free(ptr)
        ptr rt_region_materialize(ptr)
        i32 rt_chr(i32)
        ptr rt_bytes(ptr)
        void rt_print_i32(i32)
        void rt_print_i64(i64)
        void lm_f64_g6(f64)
        void rt_print_bool(i32)
        void rt_print_tribool(i32)
        void rt_print_char(i32)
        void rt_print_str(ptr)
    """.trimIndent()

    /** 将 DSL 字符串解析为 rt 签名表。每行 `<ret> <name>(<params>)`。 */
    private fun parseRtSigs(dsl: String): Map<String, LowType.Func> =
        dsl.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }.associate { line ->
                val (retDecl, rest) = line.split(' ', limit = 2)
                val name = rest.substringBefore('(').trim()
                val paramsDecl = rest.substringAfter('(').substringBeforeLast(')').trim()
                val ret = lowTypeOf(retDecl)
                val params =
                    if (paramsDecl.isEmpty()) emptyList() else paramsDecl.split(',').mapNotNull { lowTypeOf(it.trim()) }
                name to LowType.Func(params, ret)
            }

    /** C 形态字符串 → LowType：i32/i64/f32/f64/ptr/ptr(T)/void。 */
    private fun lowTypeOf(t: String): LowType? = when (t) {
        "i32" -> LowI32
        "i64" -> LowI64
        "f32" -> LowF32
        "f64" -> LowF64
        "ptr" -> LowType.Ptr(null)
        "void" -> null
        else -> when {
            t.startsWith("ptr(") && t.endsWith(")") -> {
                val inner = t.substringAfter('(').substringBefore(')').trim()
                LowType.Ptr(lowTypeOf(inner))
            }

            else -> error("rtSigs DSL: 未知类型 $t")
        }
    }

    /** rt 函数签名表：callRt 按名查表，签名集中一处维护（与 resources/runtime/rt.c 对照）。 */
    internal val rtSigs: Map<String, LowType.Func> = parseRtSigs(RT_SIGS_DSL)

    /** 非局部退出的程序级预计算（lower 入口一次扫描）。 */
    internal lateinit var nlInfo: NlScan

    /**
     * 非局部退出的程序级预计算（单遍扫描，下降期只查表）：
     * [any] 存在带非局部退出的 lambda（决定 pending 全局与调用点检查）；
     * [targets] 被指向的目标函数帧；[needsSlot] 需要 env[0] 存 nl 指针的 lambda
     * （自身带非局部退出，或嵌套了这样的 lambda 而需沿 env 链传递）。
     */
    internal class NlScan(program: CoreProgram) : CoreWalk() {
        var any = false; private set

        /** 被非局部 return/fail 指向的具名函数帧。 */
        val targets = mutableSetOf<Int>()

        /** 需要 env 槽存具名函数帧指针的 lambda（自身或子树带非局部 return/fail）。 */
        val needsSlot = mutableSetOf<Int>()

        /** 被 `leave@outer` 指向的 lambda 帧（跨 lambda 退出的目标）。 */
        val lambdaTargets = mutableSetOf<Int>()

        /** 被跨 lambda 的 break/continue 指向的循环帧 id:循环所在帧分配控制帧 LoopCtl,
         *  本帧内的调用点接力检查消费它(跳到循环出口/步进)。转发槽由 Check 标注的
         *  CoreLambdaExpr.forwardLoops 决定,不在此推导。 */
        val loopTargets = mutableSetOf<Int>()

        /** 其中有 break 指向的循环:出口块可达(恒真条件也不按静态死路收尾)。 */
        val loopBreakTargets = mutableSetOf<Int>()

        /** 需要 env 槽转发「目标 lambda 退出帧指针」的 lambda。 */
        val lambdaNeedsSlot = mutableSetOf<Int>()

        /** lambda 帧 -> 其子树需要转发的目标 lambda 帧 id 列表（有序；env 槽位即列表下标）。 */
        val lambdaForward = mutableMapOf<Int, List<Int>>()

        /** 当前 lambda 子树内（含更深层嵌套）是否存在需要 nl 槽的 lambda。 */
        internal var subtreeNeeds = false

        /** 词法嵌套的 lambda 帧栈，用于把 CoreExitStmt 归属到最内层 lambda。 */
        private val lambdaStack = ArrayDeque<Int>()

        /** 每个活动 lambda 的子树 lambda 目标集合。 */
        private val targetSetStack = ArrayDeque<MutableSet<Int>>()

        init {
            program.functions.forEach { walkBlock(it.body) }
        }

        override fun walkStmt(stmt: CoreStmt) {
            if (stmt is CoreExitStmt) {
                val t = stmt.target
                if (t is CoreFrame.Lambda) {
                    any = true
                    lambdaTargets += t.frameId
                    // 归属到最内层 lambda；自身帧是本层退出，不算子树目标。
                    if (lambdaStack.lastOrNull() != t.frameId && targetSetStack.isNotEmpty()) {
                        targetSetStack.last().add(t.frameId)
                    }
                }
                if (t is CoreFrame.Loop) {
                    any = true
                    loopTargets += t.loopId
                    if (stmt.effect == ExitEffect.Break) loopBreakTargets += t.loopId
                }
            }
            super.walkStmt(stmt)
        }

        override fun walkExpr(expr: CoreExpr) {
            if (expr !is CoreLambdaExpr) {
                super.walkExpr(expr)
                return
            }
            if (expr.hasNonLocalExit) {
                any = true
                expr.exitTarget?.let { targets += it.frameId }
            }
            val saved = subtreeNeeds
            subtreeNeeds = false
            lambdaStack.addLast(expr.frameId)
            val childTargets = LinkedHashSet<Int>()
            targetSetStack.addLast(childTargets)
            super.walkExpr(expr)
            targetSetStack.removeLast()
            lambdaStack.removeLast()
            closeLambda(expr, childTargets, saved)
        }

        /**
         * 离开一个 lambda 的收尾簿记：把子树里「属于外层 lambda」的退出目标
         * 登记为转发（env 为每个目标留一槽，插入序即槽位序），并向父层上报。
         * 上报父层的必须是过滤后的集合：本层自身是目标时不需要任何转发，
         * 原样上传会让更外层误以为要转发该帧（而它不可达）。
         */
        private fun closeLambda(e: CoreLambdaExpr, childTargets: Set<Int>, savedSubtreeNeeds: Boolean) {
            val forwarded = childTargets.filter { it != e.frameId }
            if (forwarded.isNotEmpty()) {
                lambdaNeedsSlot += e.frameId
                lambdaForward[e.frameId] = forwarded
            }
            targetSetStack.lastOrNull()?.addAll(forwarded)

            val needs = e.hasNonLocalExit || subtreeNeeds
            if (needs) needsSlot += e.frameId
            subtreeNeeds = savedSubtreeNeeds || needs
        }
    }

    /** boxed variant 的 rt 槽位数：有载荷 2（tag + payload），无载荷 1。 */
    internal var variantSlotCount: Map<String, Int> = emptyMap()

    /** MIXED 存储形态的变体类型(载荷含非 i32/bool)。 */
    internal var variantMixed: Set<String> = emptySet()

    /** lambda / drop / adapter 等下降期生成的附属函数。 */
    internal val extraFns = mutableListOf<LowFunction>()
    internal var funByName: Map<String, CoreFunction> = emptyMap()

    /** F3 flat 版本计划(函数名 → struct 参数下标;Versionize 决策,lower() 接收)。 */
    internal var flatFuns: Map<String, List<Int>> = emptyMap()

    /** 无头版本计划(函数名 → 版本列表;Versionize 决策)。 */
    internal var rawFuns: Map<String, List<RawVersion>> = emptyMap()

    /** 无头版本的 Low 签名(版本名 → Sig;无头参数换成 opaque 指针)。 */
    internal val rawSigs = mutableMapOf<String, Sig>()

    /** flat 版本的 Low 签名(函数名 → Sig;lower() 按 flatSignature 构建)。 */
    internal val flatSigs = mutableMapOf<String, Sig>()

    /** F3-A 常量版本计划(函数名 → 版本列表;Versionize 决策,lower() 接收)。 */
    internal var constFuns: Map<String, List<ConstVersion>> = emptyMap()

    /** F3-D 边界可信版本计划(函数名 → 版本列表;版本函数体已并入
     *  program.functions(同 ABI),本字段供 lowerTrustedCall 的分派查询)。 */
    internal var trustedFuns: Map<String, List<TrustedVersion>> = emptyMap()

    /** 常量版本的 Low 签名(版本名 → Sig;原签名删常量参数位)。 */
    internal val constSigs = mutableMapOf<String, Sig>()

    /** lambda 帧 id -> 返回类型（跨 lambda leave 的目标帧布局与消费用）。 */
    internal var lambdaRetById: Map<Int, LowType?> = emptyMap()
    internal var lambdaCounter = 0
    internal var adapterCounter = 0

    /** 字符串字节全局（值 -> 全局名）；`LowModule.globals` 的内容来源之一。 */
    internal val stringGlobals = linkedMapOf<String, String>()

    /** 静态字符串 Obj 全局（值 -> 全局名）：字面量零分配共享(rc 哨兵)。 */
    internal val stringObjGlobals = linkedMapOf<String, String>()

    /**
     * 已知静态 Obj 全局(字符串 Obj 后备,rc 哨兵 RT_RC_STATIC——生存期与进程
     * 等同,retain/release 在 C 侧是 no-op):编译期直接消除发射。判定保守,
     * 只有 LowGlobalRef 直指字符串 Obj 全局才成立(temp/槽值不追)。
     */
    internal fun isStaticObjGlobal(value: LowValue): Boolean =
        value is LowGlobalRef && value.name in stringObjGlobals.values

    internal var stringCounter = 0

    fun lower(program: CoreProgram): LowModule {
        // def 函数:只被编译期消费的已被 CoreEval 删除;含运行时调用点的
        // def(常量实参折叠、运行时实参照常调用)保留在此,与 fun/act 同路发射。
        resetCounters()
        // L3 region 逃逸物化:NoHeap 在 program 上记录的需物化表达式集合——
        // 这里必须显式接收,否则 region 对象逃逸位(返回/实参/存储/闭包捕获)
        // 不会插入 rt_region_materialize,region 释放后即悬垂。
        // 按引用身份建集合:CoreOwnershipLastUse 会改写 CoreNameExpr.move 等字段,
        // data class 的 hashCode 不再稳定,普通 Set.contains 会漏掉物化位点。
        regionMaterializePositions = identitySet<CoreExpr>().apply { addAll(program.regionMaterializePositions) }
        // 常量全局名预登记(函数体 lower 的引用点 load 先于全局生成查名)。
        program.exportedConsts.forEach { constGlobalNames[it.name] = it.externName ?: it.name }
        program.linkedConsts.forEach { constGlobalNames[it.name] = "const.${it.name}" }
        linkedConstInit = { n ->
            program.exportedConsts.firstOrNull { it.name == n }?.init
                ?: program.linkedConsts.firstOrNull { it.name == n }?.init
        }
        val baseFuns = program.functions.associateBy { it.name }
        funByName = baseFuns +
                // F3-A 常量版本名映射到被调本体(lowerNamedCall 的 abandoned
                // 判定按 funByName 查 retType——版本名缺席会让 NL 上抛路径
                // 漏释放调用结果;其余用途按原名查/frameId 遍历,不受影响)。
                program.constFuns.flatMap { (name, versions) ->
                    val core = baseFuns.getValue(name)
                    versions.map { v -> v.name to core }
                }.toMap()
        nlInfo = NlScan(program)
        buildTypeTables(program)
        lambdaRetById = collectLambdaReturns(program)
        val baseSigs = program.functions.associate { it.name to signature(it) }
        // F3 flat 版本:Versionize 计划的函数额外产生 f$flat(签名与 prologue
        // 在 lowerFunctionFlat;调用点由 lowerCall 的 flatCallee 分派)。
        flatFuns = program.flatFuns
        flatSigs.clear()
        program.flatFuns.keys.forEach { name ->
            flatSigs[name] = flatSignature(funByName.getValue(name), program.flatFuns.getValue(name))
        }
        // F3-A 常量版本:每个 ConstVersion 产生 f$const<k>(签名删常量参数
        // 位;版本签名并入 sigs——lowerNamedCall 对版本名照常查签名)。
        constFuns = program.constFuns
        trustedFuns = program.trustedFuns
        constSigs.clear()
        program.constFuns.forEach { (name, versions) ->
            val base = baseSigs.getValue(name)
            versions.forEach { v -> constSigs[v.name] = constSignature(base, v.idx) }
        }
        rawFuns = program.rawFuns
        rawSigs.clear()
        program.rawFuns.forEach { (name, versions) ->
            val base = baseSigs.getValue(name)
            versions.forEach { v -> rawSigs[v.name] = rawSignature(base, v.indices) }
        }
        val sigs = baseSigs + constSigs
        val functions = buildList {
            program.functions.mapNotNullTo(this) { fn ->
                // @mem(stack)(L1):flat 是唯一 ABI 形态——不产 Obj 版
                // (签名与体内零堆已由 NoHeap 验证;函数值语境被点名拒绝)。
                if (fn.memStack) null else this@CoreToLow.lowerFunction(fn, sigs)
            }
            program.flatFuns.keys.mapTo(this) { name ->
                this@CoreToLow.lowerFunctionFlat(this@CoreToLow.funByName.getValue(name), sigs)
            }
            program.constFuns.flatMapTo(this) { (name, versions) ->
                versions.map { v ->
                    this@CoreToLow.lowerFunctionConst(
                        this@CoreToLow.funByName.getValue(name), sigs, v
                    )
                }
            }
            program.rawFuns.flatMapTo(this) { (name, versions) ->
                versions.map { v ->
                    this@CoreToLow.lowerFunctionRaw(
                        this@CoreToLow.funByName.getValue(name), sigs, rawSigs.getValue(v.name), v
                    )
                }
            }
        }
        val globals = mutableListOf<LowGlobal>()
        globals += stringGlobals.map { (value, name) ->
            LowGlobal(name, LowType.Ptr(null), LowConstString(value))
        }
        globals += stringObjGlobals.map { (value, name) ->
            LowGlobal(name, LowType.Ptr(null), LowConstStrObj(value))
        }
        if (nlInfo.any) {
            globals += LowGlobal(NL_PENDING_NAME, LowI32, zeroI32)
        }
        // ffi val 导出常量:外部符号(exact 名)并强制保留(LowToLlvm 登记
        // llvm.used);@section 仅改段;编译期档引用点内联,链接期档引用点 load。
        program.exportedConsts.mapTo(globals) { exportedConstGlobal(it) }
        // 链接期常量(初值含 &f,非 ffi):internal 全局,引用点 load。
        program.linkedConsts.mapTo(globals) { linkedConstGlobal(it) }
        return LowModule(globals = globals, functions = functions + extraFns)
    }

    /** 常量名 → 实体化全局名(ffi 外部名或 `const.<名>`);引用点 load 查名用。 */
    internal val constGlobalNames = mutableMapOf<String, String>()

    /** 链接期常量名 → init(常量表达式);`val B = A` 别名展开用。 */
    private var linkedConstInit: (String) -> CoreExpr? = { null }

    /** 链接期常量 → LowGlobal(init 是 CoreEval 回填的常量表达式)。 */
    private fun linkedConstGlobal(lc: LinkedConst): LowGlobal {
        val init = lc.init ?: error("CoreToLow: 链接期常量 ${lc.name} 未经 CoreEval 回填(CoreEval 应先跑)")
        val (lowTy, lowInit) = constInitOf(lc.type, init, lc.name)
        val name = "const.${lc.name}"
        constGlobalNames[lc.name] = name
        return LowGlobal(name, lowTy, lowInit, constant = true)
    }

    /** `ffi val` 导出常量 → LowGlobal(init 是 CoreEval 求值回填的字面量)。 */
    private fun exportedConstGlobal(ec: ExportedConst): LowGlobal {
        val init = ec.init ?: error("CoreToLow: ffi val 常量 ${ec.name} 未经 CoreEval 求值(CoreEval 应先跑)")
        val (lowTy, lowInit) = constInitOf(ec.type, init, ec.name)
        val name = ec.externName ?: ec.name
        constGlobalNames[ec.name] = name
        return LowGlobal(name, lowTy, lowInit, section = ec.section, exported = true)
    }

    /** 常量字面量 → (LowType, LowValue);定长数组递归(尺寸取字面量元素数)。 */
    private fun constInitOf(ty: SemaType, lit: CoreExpr, name: String): Pair<LowType, LowValue> = when {
        // 函数地址(&f):符号引用,LowToLlvm 经 llvmFns 落成符号常量。
        lit is CoreFnAddrExpr -> LowType.Ptr(null) to
            LowFuncRef(lit.fnName, LowType.Func(emptyList(), null))
        // 链接期常量引用(val B = A):值即被引常量的 init(同一链接期值)。
        lit is CoreNameExpr && (lit.symbol as? ConstSymbol)?.linked == true -> {
            val target = linkedConstInit((lit.symbol as ConstSymbol).name)
                ?: error("CoreToLow: 链接期常量 $name 引用的 ${lit.name} 没有 init")
            constInitOf(ty, target, name)
        }
        lit is CoreArrayLit && ty is SemaType.Array -> {
            val elems = lit.elements.map { constInitOf(ty.elem, it, name) }
            val elemTy = elems.firstOrNull()?.first
                ?: error("CoreToLow: @section 常量 $name 是空数组,无法确定元素类型")
            LowType.Array(elemTy, elems.size) to LowConstArray(elems.map { it.second })
        }
        lit is CoreIntLit -> {
            val t = lowTypeOf(ty) as? LowType.Int ?: LowI32
            t to if (lit.value.bitLength() <= 64) LowConstInt(lit.value.toLong(), t) else LowConstWide(lit.value, t)
        }
        lit is CoreFloatLit -> {
            val t = lowTypeOf(ty)
            check(t is LowType.Float) { "CoreToLow: @section 浮点常量 $name 的低层类型不是 Float: $t" }
            t to LowConstFloat(lit.value.materialize(IeeeFormat.fromWidth(t.width)), t)
        }
        lit is CoreBoolLit -> if (ty == SemaType.Tribool) {
            LowI32 to LowConstInt(if (lit.value) 1L else 0L, LowI32)
        } else {
            LowI1 to LowConstInt(if (lit.value) 1L else 0L, LowI1)
        }
        lit is CoreTriboolLit -> LowI32 to LowConstInt(lit.value.code.toLong(), LowI32)
        lit is CoreCharLit -> LowI32 to LowConstInt(lit.value.toLong(), LowI32)
        lit is CoreStringLit -> LowType.Ptr(null) to LowConstStrObj(lit.value)
        else -> error("CoreToLow: @section 常量 $name 的初始化式不是字面量: ${lit::class.simpleName}")
    }

    private fun resetCounters() {
        tempId = 0
        labelId = 0
        stringCounter = 0
        stringGlobals.clear()
        stringObjGlobals.clear()
        lambdaCounter = 0
        adapterCounter = 0
        extraFns.clear()
        // ffi 布局缓存同属程序级状态:不清则同一实例二次 lower() 会把上一程序的
        // 布局(按名命中)带给同名不同字段的 ffi struct,静默生成错误布局。
        ffiLayoutsM.clear()
        ffiSizesM.clear()
        ffiAlignsM.clear()
        ffiTypesM.clear()
        ffiViewLayoutCache.clear()
    }

    /**
     * 声明级类型表（形态判定规则见 docs/object-model.md「变体的两种形态」）：
     * - 声明索引（struct/variant 共享 rt 类型 id 空间,按声明顺序编号）；
     * - 变体存储形态：全部载荷为 null/i32/bool 走旧 record 布局(零改动),
     *   否则统一 MIXED 两槽(槽 0 tag,槽 1 载荷 8 字节——窄标量低 4 位、
     *   宽标量全 8、对象为 Obj*);判定看 AST 载荷书写形态(ParenType 包裹
     *   也判 MIXED,存储更宽但语义一致);
     * - record 形态槽位数(有载荷 2,无载荷 1)与 struct 的 Low 类型/字段下标。
     */
    private fun buildTypeTables(program: CoreProgram) {
        flatVariants = program.flatVariants
        flatStructs = program.flat
        stackPlaced = program.stackPlaced
        structDecls =
            program.decls.filterIsInstance<StructDecl>().filter { it.genericParams.isEmpty() }.associateBy { it.name }
        variantDecls = program.decls.filterIsInstance<VariantTypeDecl>().associateBy { it.name }
        enumTables = program.decls.filterIsInstance<EnumDecl>().associateBy { it.name }
        structIds = buildMap {
            var id = 0
            for (d in program.decls) {
                when (d) {
                    is StructDecl, is VariantTypeDecl -> put(d.name, id++)
                    else -> Unit
                }
            }
        }
        // 身份 struct 集(mutationBase 跳过 COW 用);实例化的 mangled 声明同样携带 identity。
        structIdentity =
            program.decls.filterIsInstance<StructDecl>().filter { it.identity }.mapTo(mutableSetOf()) { it.name }
        variantMixed = variantDecls.filterValues { d ->
            d.variants.any { v ->
                val p = v.payload ?: return@any false
                val n = (p as? NamedType)?.name ?: return@any true
                // flat variant 载荷是纯值(i32 tag):record 形态的 i32 槽即可,
                // 无需 MIXED 的引用槽机制。
                n != "i32" && n != "bool" && n != "tribool" && n !in flatVariants
            }
        }.keys
        variantSlotCount = variantDecls.mapValues { (_, d) ->
            if (d.variants.any { it.payload != null }) 2 else 1
        }
        structTypes = structDecls.mapValues { (name, decl) ->
            LowType.Struct(
                name,
                decl.fields.map { f -> lowTypeOf(f.sema ?: error("CoreToLow: struct $name 字段 ${f.name} 未解析")) })
        }
        structFieldIndex = structDecls.mapValues { (_, decl) ->
            decl.fields.mapIndexed { index, field -> field.name to index }.toMap()
        }
        ffiStructDecls = program.decls.filterIsInstance<FfiStructDecl>().associateBy { it.name }
        buildFfiStructLayouts()
        buildStructLayouts()
    }

    /** ffi struct 的 C 布局：声明序 + 自然对齐；嵌套（ffi struct / 普通struct 视图）内联展开。
     *  LLVM 非打包字面结构体与 C 规则一致，GEP 字段寻址即 C 字段寻址。 */
    private fun buildFfiStructLayouts() {
        for (name in ffiStructDecls.keys) buildFfiStructLayout(name)
        ffiFieldLayouts = ffiLayoutsM
        ffiStructSizes = ffiSizesM
        ffiStructAligns = ffiAlignsM
        ffiStructTypes = ffiTypesM
    }

    // 布局构建期的可变工作区:buildFfiStructLayout 与 ffiFieldShape/ffiViewFlatFields 共享,
    // 嵌套 ffi struct 时按需递归构建单个结构,而非整批重建(相互递归会爆栈)。
    private val ffiLayoutsM = mutableMapOf<String, List<Pair<Int, Int>>>()
    private val ffiSizesM = mutableMapOf<String, Int>()
    private val ffiAlignsM = mutableMapOf<String, Int>()
    private val ffiTypesM = mutableMapOf<String, LowType.Struct>()

    /** 按需构建单个 ffi struct 的 C 布局（幂等；嵌套字段经 ffiFieldShape 递归到此）。 */
    private fun buildFfiStructLayout(name: String) {
        if (name in ffiLayoutsM) return
        // 防环占位（sema 已拒绝自嵌套，保险）。
        ffiLayoutsM[name] = emptyList()
        val decl = ffiStructDecls.getValue(name)
        var cursor = 0
        var maxAlign = 1
        val slots = mutableListOf<Pair<Int, Int>>()
        val lowFields = mutableListOf<LowType>()
        for (f in decl.fields) {
            val sema = f.sema ?: SemaType.Error
            val (bytes, align, lowTy) = ffiFieldShape(sema)
            cursor = (cursor + align - 1) / align * align
            slots += cursor to bytes
            lowFields += lowTy
            cursor += bytes
            if (align > maxAlign) maxAlign = align
        }
        val total = (cursor + maxAlign - 1) / maxAlign * maxAlign
        ffiLayoutsM[name] = slots
        ffiSizesM[name] = total
        ffiAlignsM[name] = maxAlign
        ffiTypesM[name] = LowType.Struct(name, lowFields)
    }

    /** ffi 字段的 (字节数, 对齐, Low 类型)。嵌套结构内联(递归取其布局聚合)。 */
    private fun ffiFieldShape(sema: SemaType): Triple<Int, Int, LowType> = when {
        sema == SemaType.Bool -> Triple(1, 1, LowI8)
        sema is SemaType.Bits && sema.arith == NumArith.Float -> Triple(
            sema.width / 8,
            sema.width / 8,
            LowType.Float(sema.width)
        )

        sema is SemaType.Bits -> Triple(sema.width / 8, sema.width / 8, LowType.Int(sema.width))
        sema is SemaType.FfiStruct -> {
            buildFfiStructLayout(sema.name)
            Triple(ffiSizesM.getValue(sema.name), ffiAlignsM.getValue(sema.name), ffiTypesM.getValue(sema.name))
        }

        // 普通 struct 的隐式视图：C 形态内联展开(bool=1 字节,整数=C 宽度)。
        sema is SemaType.Struct -> ffiViewShape(sema)

        // 不透明外部类型在 C 视图里是指针(`Name *`):指针宽度、指针对齐。
        sema is SemaType.Opaque -> Triple(ptrBytes, ptrBytes, LowType.Ptr(null))

        else -> error("CoreToLow: ffi 字段域外的类型 $sema")
    }

    /** 普通struct 视图的扁平 C 字段 (字节, 对齐, Low类型)——递归展开嵌套视图。 */
    internal fun ffiViewFlatFields(name: String): List<Triple<Int, Int, LowType>> {
        val decl = structDecls[name] ?: error("CoreToLow: 未知 struct $name(泛型实例暂不支持 ffi 视图)")
        val out = mutableListOf<Triple<Int, Int, LowType>>()
        for (f in decl.fields) {
            val sema = f.sema ?: SemaType.Error
            when {
                sema is SemaType.Struct -> out += ffiViewFlatFields(sema.name)
                else -> out += when {
                    sema == SemaType.Bool -> Triple(1, 1, LowI8)
                    sema is SemaType.Bits && sema.arith == NumArith.Float -> Triple(
                        sema.width / 8,
                        sema.width / 8,
                        LowType.Float(sema.width)
                    )

                    sema is SemaType.Bits -> Triple(sema.width / 8, sema.width / 8, LowType.Int(sema.width))
                    sema is SemaType.FfiStruct -> {
                        buildFfiStructLayout(sema.name)
                        Triple(
                            ffiSizesM.getValue(sema.name), ffiAlignsM.getValue(sema.name),
                            ffiTypesM.getValue(sema.name),
                        )
                    }

                    // 不透明外部类型:C 视图里是 `Name *`。
                    sema is SemaType.Opaque -> Triple(ptrBytes, ptrBytes, LowType.Ptr(null))

                    else -> error("CoreToLow: ffi 视图字段域外的类型 $sema")
                }
            }
        }
        return out
    }

    /** struct 字段槽布局：声明序 + 自然对齐（C 风格）。
     *  - 对象字段：8 字节槽，槽序(unit)即掩码位序，槽内地址 payload+8+unit*8（MIXED 头 8 字节）;
     *  - 标量字段：真实宽度（任意 2..65536 位整型、f32/f64、char、bool 按 i32 约定），
     *    align = min(2 的幂对齐, 8)，访问经 rt_field_slot + 显式对齐的类型化 load/store;
     *  - 含对象字段的 struct（MIXED）payload 以 8 字节头开始并按 8 字节取整（单元栅格），
     *    纯标量 record 不留头、大小精确到字段排布（calloc 零填充保证 padding 确定性，
     *    深比较 memcmp / 克隆 memcpy 均不感知布局）。 */
    private fun buildStructLayouts() {
        val slotsOf = mutableMapOf<String, List<FieldSlot>>()
        val sizeOf = mutableMapOf<String, Int>()
        val mixedOf = mutableMapOf<String, Boolean>()
        for ((name, decl) in structDecls) {
            val mixed = decl.fields.any { f -> f.sema?.let { isObjSema(it) } == true }
            mixedOf[name] = mixed
            var cursor = if (mixed) 8 else 0
            val slots = mutableListOf<FieldSlot>()
            for (f in decl.fields) {
                val sema = f.sema ?: SemaType.Error
                if (isObjSema(sema)) {
                    cursor = roundUp(cursor, 8)
                    // rt.c 的槽定址是 payload + 8 + i*8：unit 为去头后的槽序号。
                    slots += FieldSlot(offset = cursor, size = 8, align = 8, unit = (cursor - 8) / 8)
                    cursor += 8
                } else {
                    val (bytes, align) = scalarSlotShape(sema)
                    cursor = roundUp(cursor, align)
                    slots += FieldSlot(offset = cursor, size = bytes, align = align, unit = -1)
                    cursor += bytes
                }
            }
            val total = if (mixed) roundUp(cursor, 8) else cursor
            slotsOf[name] = slots
            sizeOf[name] = total
        }
        structFieldSlots = slotsOf
        structPayloadSizes = sizeOf
        structMixed = mixedOf
    }

    /** 无头栈布局下字段相对对象基址的字节偏移：MIXED 堆 payload 的 8 字节掩码头
     *  在无头布局里不存在（字段整体前移 8），纯标量 BLOB 不变。 */
    internal fun stackFieldOffset(structName: String, slot: FieldSlot): Int =
        if (structMixed[structName] == true) slot.offset - 8 else slot.offset

    /** 单个标量槽的形状（大小/对齐），供无头栈槽按真实布局排布。 */
    internal fun scalarSlotOf(sema: SemaType): FieldSlot {
        val (bytes, align) = scalarSlotShape(sema)
        return FieldSlot(offset = 0, size = bytes, align = align, unit = -1)
    }

    /** 标量字段的 (字节数, 对齐)。bool 沿用 i32 槽约定(4/4);ffi struct 内联 C 字节;
     *  flat variant 是纯值(tag 即 i32),字段按 i32 槽排布。 */
    private fun scalarSlotShape(sema: SemaType): Pair<Int, Int> = when {
        sema == SemaType.Bool || sema == SemaType.Tribool || sema == SemaType.Char -> 4 to 4
        sema is SemaType.Variant && sema.name in flatVariants -> 4 to 4
        sema is SemaType.Bits -> {
            val bytes = (sema.width + 7) / 8
            var pow2 = 1
            while (pow2 < bytes && pow2 < 8) pow2 *= 2
            bytes to pow2
        }

        sema is SemaType.FfiStruct -> {
            buildFfiStructLayouts()
            ffiStructSizes.getValue(sema.name) to maxOf(ffiStructAligns.getValue(sema.name), 1)
        }

        // 不透明外部类型:指针宽度的外来标记,按目标指针宽度对齐。
        sema is SemaType.Opaque -> ptrBytes to ptrBytes

        else -> error("CoreToLow: 非标量字段 $sema 不应有槽形")
    }

    private fun roundUp(v: Int, align: Int): Int = (v + align - 1) / align * align

    /** 托管对象类型判定（CoreToLow 级；FunctionLowering.isObj 委托到此）。
     *  判据本体是 [isManagedObj]——与 Stackify 的 MIXED 栈化判定共用同一份(含 Mut
     *  身份盒、按 flatVariants 排除 flat variant;与 sema 的 isObjType 在这两者上
     *  结论相反,不可互换)。
     * **表示决策的唯一入口**:类型→「引用 or 纯值」的判定都应走这里
     *  (isObjElem/boxedVariant.hasObj/readMixedPayload/scalarSlotShape/
     *  variantMixed/variantPayloadUnits 均由此分派)。将来的装箱清理 pass
     *  (把无引用语义的聚合降级)只需改本判定及其 flat 输入。 */
    internal fun isObjSema(type: SemaType): Boolean = isManagedObj(type, flatVariants)

    /** 字段槽（按字段名）。 */
    internal fun fieldSlot(structName: String, field: String): FieldSlot =
        structFieldSlots.getValue(structName)[structFieldIndex.getValue(structName).getValue(field)]

    /** 对象字段在其 8 字节槽栅格中的槽序（掩码位序；COW 与内联槽访问共用）。 */
    internal fun fieldUnitOf(structName: String, field: String): Int = fieldSlot(structName, field).unit

    /** MIXED 变体载荷占用的 8 字节单元数：对象 1；≤64 位标量 1；>64 位标量按 8 字节栅格取整。 */
    internal fun variantPayloadUnits(payloadType: SemaType?): Int = when {
        payloadType == null -> 0
        isObjSema(payloadType) -> 1
        payloadType is SemaType.Bits && payloadType.width > 64 -> {
            val bytes = (payloadType.width + 7) / 8
            ((bytes + 7) / 8)
        }

        else -> 1
    }

    /** 普通 struct 隐式视图的直接字段 Low 类型(嵌套视图为聚合;LLVM 非打包布局与 C 一致)。 */
    internal fun ffiViewStructType(name: String): LowType.Struct {
        val decl = structDecls.getValue(name)
        val fields = decl.fields.map { f ->
            when (val sema = f.sema ?: SemaType.Error) {
                SemaType.Bool -> LowI8
                is SemaType.Bits if sema.arith == NumArith.Float -> LowType.Float(sema.width)
                is SemaType.Bits -> LowType.Int(sema.width)
                is SemaType.FfiStruct -> ffiStructTypes.getValue(sema.name)
                is SemaType.Struct -> ffiViewStructType(sema.name)
                is SemaType.Opaque -> LowType.Ptr(null) // C 视图里是 `Name *`
                else -> error("CoreToLow: ffi 视图字段域外的类型 $sema")
            }
        }
        return LowType.Struct("$name.view", fields)
    }

    /** 视图/ffi struct 的字段级 (offset, size)（按声明序,C 自然对齐——与 LLVM 非打包布局一致）。 */
    internal fun ffiViewFieldOffsets(name: String): List<Pair<Int, Int>> = ffiViewLayout(name).fields

    /** 普通struct 视图布局：字段 (offset,size) + 总对齐 + 总大小(递归;嵌套视图内联展开)。 */
    internal fun ffiViewLayout(name: String): FfiViewLayout {
        ffiViewLayoutCache[name]?.let { return it }
        val decl = structDecls.getValue(name)
        var cursor = 0
        var maxAlign = 1
        val fields = mutableListOf<Pair<Int, Int>>()
        for (f in decl.fields) {
            val (bytes, align) = when (val sema = f.sema ?: SemaType.Error) {
                SemaType.Bool -> 1 to 1
                is SemaType.Bits -> sema.width / 8 to sema.width / 8
                is SemaType.FfiStruct -> {
                    buildFfiStructLayouts()
                    ffiStructSizes.getValue(sema.name) to ffiStructAligns.getValue(sema.name)
                }

                is SemaType.Struct -> {
                    val sub = ffiViewLayout(sema.name)
                    sub.size to sub.align
                }

                // 不透明外部类型:C 视图里是 `Name *`。
                is SemaType.Opaque -> ptrBytes to ptrBytes

                else -> error("CoreToLow: ffi 视图字段域外的类型 $sema")
            }
            cursor = (cursor + align - 1) / align * align
            fields += cursor to bytes
            cursor += bytes
            if (align > maxAlign) maxAlign = align
        }
        val total = (cursor + maxAlign - 1) / maxAlign * maxAlign
        val layout = FfiViewLayout(fields, maxAlign, total)
        ffiViewLayoutCache[name] = layout
        return layout
    }

    /** lambda 帧 id -> 返回类型（跨 lambda leave 的目标帧布局与消费用）。 */
    private fun collectLambdaReturns(program: CoreProgram): Map<Int, LowType?> {
        val lambdaRet = HashMap<Int, LowType?>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) {
                    lambdaRet[expr.frameId] =
                        if (isVoidType(expr.inferredRetType)) null else lowTypeOf(expr.inferredRetType)
                }
                super.walkExpr(expr)
            }
        }.also { w -> program.functions.forEach { w.walkBlock(it.body) } }
        return lambdaRet
    }

    internal fun signature(coreFun: CoreFunction): Sig {
        if (coreFun.isFfi) return ffiSignature(coreFun)
        return Sig(
            params = coreFun.params.map { param ->
                val ty = lowTypeOf(param.type)
                // inout 参数传绑定槽地址（inout ABI：本地副本 + 条件回写）；
                // var 是函数内局部副本，按普通值 ABI 传入。
                val effective = if (param.kind == BindKind.Inout) LowType.Ptr(ty) else ty
                LowParam(
                    name = param.name,
                    type = effective,
                    ownership = ownershipOf(param.kind),
                )
            },
            ret = coreFun.retType?.takeUnless { isVoidType(it) }?.let(::lowTypeOf),
        )
    }

    /** ffi 签名：标量按 C ABI 宽度对齐;聚合参数/返回按 SysV 展开成寄存器块或 byval/sret。 */
    private fun ffiSignature(coreFun: CoreFunction): Sig {
        val plan = ffiSigPlanOf(coreFun)
        val params = mutableListOf<LowParam>()
        val argPlans = mutableListOf<FfiArgPlan>()
        if (plan.ret.sret) {
            // sret:隐藏首参指向调用方结果内存(ffi struct 用其 C 类型;普通 struct 用视图)。
            val retSema = coreFun.retType ?: SemaType.Unit
            val retMemTy = when (retSema) {
                is SemaType.FfiStruct -> ffiStructTypes.getValue(retSema.name)
                else -> ffiViewLowType(retSema)
            }
            params += LowParam(
                name = "${coreFun.name}.sret",
                type = LowType.Ptr(retMemTy),
                ownership = Ownership.Borrowed,
                sret = true,
            )
        }
        coreFun.params.forEachIndexed { i, param ->
            val p = plan.args[i]
            when {
                !p.byval && p.chunks.isEmpty() -> {
                    // 标量直传(按 C ABI 宽度对齐);动态界视图是瘦指针(界走独立参数)。
                    val ty = if (p.dynViewBound != null) LowType.Ptr(null) else lowTypeOf(param.type)
                    val abiTy = if (ty is LowType.Int) LowType.Int(abiIntWidth(ty.width)) else ty
                    params += LowParam(param.name, abiTy, ownershipOf(param.kind))
                    argPlans += p
                }

                p.byval -> {
                    // 内存传递:指针参数 + byval 属性(实体为 C 视图/ffi struct 布局)。
                    val ty = ffiViewLowType(param.type)
                    params += LowParam(param.name, LowType.Ptr(ty), ownershipOf(param.kind), byval = true)
                    argPlans += p
                }

                else -> {
                    // 按块展开进寄存器。
                    p.chunks.forEachIndexed { c, chunk ->
                        params += LowParam("${param.name}.c$c", chunk.lowTy, Ownership.Borrowed)
                    }
                    argPlans += p
                }
            }
        }
        // sret 返回无 LLVM 返回值(结果经隐藏指针);动态界视图 ABI 是瘦指针;
        // 标量返回保持 ABI 宽度;聚合块返回字面结构体。
        val retLow: LowType? = when {
            plan.ret.sret -> null
            plan.ret.dynViewBound != null -> LowType.Ptr(null)
            plan.ret.chunks.isEmpty() -> coreFun.retType?.takeUnless { it == SemaType.Unit }?.let(::lowTypeOf)
                ?.let { if (it is LowType.Int) LowType.Int(abiIntWidth(it.width)) else it }

            plan.ret.chunks.size == 1 -> plan.ret.chunks[0].lowTy
            else -> LowType.Struct("ffi.ret", plan.ret.chunks.map { it.lowTy })
        }
        return Sig(
            params = params,
            ret = retLow,
            ffiPlan = FfiSigPlan(args = argPlans, ret = plan.ret),
            isVariadic = coreFun.isVariadic,
        )
    }

    /** FFI ABI 对齐宽度：i1~i7→i8, i9~i15→i16, i17~i31→i32, i33~i63→i64。i8/i16/i32/i64 不变。 */
    internal fun abiIntWidth(width: Int): Int = when {
        width <= 8 -> 8
        width <= 16 -> 16
        width <= 32 -> 32
        width <= 64 -> 64
        else -> error("CoreToLow: ffi 宽度 ${width} 超过 64 位")
    }

    internal fun lowerFunction(coreFun: CoreFunction, sigs: Map<String, Sig>): LowFunction {
        val sig = sigs.getValue(coreFun.name)
        val lowering = FunctionLowering(coreFun, sigs)
        return lowering.run(sig)
    }

    /** 常量版本签名:原签名删常量参数位(调用点跳过该实参——省 ABI)。 */
    private fun constSignature(base: Sig, idx: Int): Sig = Sig(
        params = base.params.filterIndexed { i, _ -> i != idx },
        ret = base.ret,
    )

    /** 常量版本的下降(f$const<k>;Versionize 决策,lower() 装配)。 */
    private fun lowerFunctionConst(coreFun: CoreFunction, sigs: Map<String, Sig>, version: ConstVersion): LowFunction {
        val lowering = FunctionLowering(coreFun, sigs)
        return lowering.runConst(constSigs.getValue(version.name), version)
    }

    /** 无头版本签名:无头参数换成 opaque 指针（调用方传无头槽/裸闭包地址）。 */
    private fun rawSignature(base: Sig, rawIdxs: Collection<Int>): Sig {
        val idxs = rawIdxs.toSet()
        return base.copy(
            params = base.params.mapIndexed { i, p ->
                if (i in idxs) p.copy(type = LowType.Ptr(null)) else p
            },
        )
    }

    /** 无头版本的下降(f$raw;Versionize 决策,lower() 装配)。 */
    private fun lowerFunctionRaw(coreFun: CoreFunction, sigs: Map<String, Sig>, sig: Sig, version: RawVersion): LowFunction {
        val lowering = FunctionLowering(coreFun, sigs)
        return lowering.runRaw(sig, version.indices, version.name)
    }

    /** flat 签名:struct 参数(index)展开为字段标量参数,其余照常。 */
    private fun flatSignature(coreFun: CoreFunction, structIdxs: List<Int>): Sig {
        val params = mutableListOf<LowParam>()
        coreFun.params.forEachIndexed { i, param ->
            if (i in structIdxs) {
                val decl = structDecls.getValue((param.type as SemaType.Struct).name)
                decl.fields.forEachIndexed { fi, f ->
                    params += LowParam(
                        name = "${param.name}.$fi",
                        type = lowTypeOf(f.sema ?: SemaType.Unit),
                        ownership = Ownership.Borrowed,
                    )
                }
            } else {
                params += LowParam(
                    name = param.name,
                    type = lowTypeOf(param.type),
                    ownership = ownershipOf(param.kind),
                )
            }
        }
        return Sig(
            params = params,
            ret = coreFun.retType?.takeUnless { isVoidType(it) }?.let(::lowTypeOf),
        )
    }

    /**
     * flat 版本的下降(f$flat):prologue 把展开的字段参数组装成 struct 参数的
     * **无头栈化栈槽**(无对象头/伪头——P1a/P2 机制整体复用:体内的 p.x 读
     * 走 lowerName 栈分支 + GEP),其余参数常规 alloca。函数体下降与原版
     * 完全一致(零体改写)——flat 版与原版的语义等价性由此构造(字段值拷贝)。
     * 多聚合参数(@mem(stack) 的 L1 语义)全拆。
     */
    private fun lowerFunctionFlat(coreFun: CoreFunction, sigs: Map<String, Sig>): LowFunction {
        val structIdxs = flatFuns.getValue(coreFun.name)
        val sig = flatSigs.getValue(coreFun.name)
        val lowering = FunctionLowering(coreFun, sigs)
        return lowering.runFlat(sig, structIdxs)
    }

    internal inner class FunctionLowering(
        internal val coreFun: CoreFunction?,
        internal val sigs: Map<String, Sig>,
        internal val lambdaCtx: LambdaCtx? = null,
    ) {

        /**
         * 绑定身份 → 发射槽(SlotResolve 的 slotId 键,不是名字——影子绑定
         * 同名不同槽,按名字键会把内外层混成一张槽)。块级词法作用域由
         * lowerBlock 的 savedSlots 快照/恢复保证(与旧名字键的块语义一致)。
         */
        internal val slots = mutableMapOf<Int, LowTemp>()

        /**
         * move 清空过的名字 → 发生 move 的块标签（LastUse 的 move 位在
         * lowerName 执行：槽清 null、引用转移）。releaseBinding 查到"同一
         * 块内"即跳过——块内位置就是支配关系，槽在该点恒 null；跨块不跳
         * （汇合路径可能留着值，跳过会泄漏）。bind/assign 重写槽时清除
         * （重新武装）。
         */
        /**
         * move 清槽记录:**按发射槽**(LowTemp 身份)键,不是按绑定身份——
         * 转名别名(`val u = t`)与源绑定共享同一个 alloca,按绑定键时源的
         * move 记录管不到别名的 release(别名照发 rt_release(null) 的 no-op;
         * 不泄漏,但是不透明调用)。按槽键后别名与源共享同一条 move 事实。
         */
        internal val movedSlots = mutableMapOf<LowTemp, String>()

        /** 定义/重定义绑定的槽（同时清除 move 清空记录——新槽无 null 事实）。 */
        internal fun defineSlot(slotId: Int, slot: LowTemp) {
            slots[slotId] = slot
            movedSlots.remove(slot)
        }

        /**
         * 栈化名集合（执行层的机械索引）：CoreBindStmt.stackSlot（Stackify
         * pass 的决策标记）在下降时登记——bind 序先于使用，lowerName 查询。
         * 决策在 Core 层（判定与契约见 Stackify/LocalUseRules），这里纯执行。
         */
        internal val stackSlots = mutableSetOf<Int>()

        /** 无头栈对象/无头参数值的 temp 集合（LowTemp.id）。字段寻址、槽读写与
         *  闭包拆解按它分派无头版本（无 Obj 头、MIXED 无掩码头）。 */
        internal val headerlessTemps = mutableSetOf<Int>()

        /** 其值是无头对象指针的绑定身份（f$raw 的 raw 参数、从无头值拷贝的局部）。 */
        internal val headerlessBindings = mutableSetOf<Int>()

        internal fun markHeaderless(v: LowValue): LowValue {
            if (v is LowTemp) headerlessTemps += v.id
            return v
        }

        internal fun isHeaderless(v: LowValue): Boolean = v is LowTemp && v.id in headerlessTemps

        /** 当前正在下降的版本函数中，签名里按无头布局传入的参数下标（identity/fun）。 */
        internal var rawParamIndices: Set<Int> = emptySet()

        /** 活动循环栈（break / continue 跳转与循环体内的 owned 释放）。 */
        /** ffi 动态界长度参数的绑定身份(形参按名字找,槽按身份取)。 */
        private fun ffiLenParamSlot(name: String): Int = coreFun?.params?.firstOrNull { it.name == name }?.slotId
            ?: error("CoreToLow: ffi 长度参数 $name 无绑定身份")

        internal val loopEnds = ArrayDeque<LoopFrame>()

        internal val builder = Builder(coreFun?.name ?: lambdaCtx!!.name)
        internal lateinit var sig: Sig

        /** 当前函数的返回类型（具名函数或 lambda；lambda 的 Unit 返回就是 null）。 */
        internal val currentRet: LowType?
            get() = if (lambdaCtx != null) lambdaCtx.retType else sig.ret

        /**
         * owned 作用域栈（对象与带载荷的 Result 的 owned 绑定,以及栈上 MIXED 记录的
         * 对象字段释放责任,见 [OwnedEntry]）；帧内按登记序逆序释放。
         * 参数是借用（borrow ABI），不登记。
         */
        internal val ownedScopes = ArrayDeque<MutableList<OwnedEntry>>()

        /** inout 参数的回写计划登记（见外层 InoutParam）。 */
        internal val inoutParams = mutableListOf<InoutParam>()

        /*
         * 非局部退出通道的三组正交状态（谁写谁读见 LowerNonLocal.kt 头注）：
         * 1. 具名函数作为 return/fail 目标:[currentNl]/[currentNlType] 是本帧
         *    entry 分配的 NlRet({pending, value?});只可能出现在具名函数体
         *    (coreFun != null)的下降里。
         * 2. lambda 体内指向具名函数目标:[lambdaNl] 是 env 槽 0 读来的指针,
         *    由外层逐层转发;只在 lambda 体(lambdaCtx != null)下降里非空。
         * 3. 跨 lambda 的 leave@outer:[currentLambdaNl]/[currentLambdaNlType]
         *    是本 lambda 自身作为目标时的退出帧;[lambdaTargetNls] 是从 env
         *    转发槽读来的、指向更外层目标帧的指针列表(NlScan.lambdaForward
         *    决定下标)。三组互不干扰,统一经 nlPtrFor(frame) 分派(LowerNonLocal)。
         */
        internal var currentNl: LowTemp? = null

        internal var currentNlType: LowType.Struct? = null

        internal var lambdaNl: LowValue? = null

        /**
         * 4. 跨 lambda 的 break/continue:循环所在帧(具名函数或外层 lambda)为被指向的
         *    循环分配控制帧 [LoopFrame.ctl]({pending, kind},见 lowerWhile);[lambdaLoopPtrs]
         *    是从 env 转发槽读来的、指向更外层循环控制帧的指针列表(下标即
         *    CoreLambdaExpr.forwardLoops 的下标,经 nlPtrFor(CoreFrame.Loop) 分派)。
         */
        internal val lambdaLoopPtrs = mutableListOf<LowValue>()

        internal var currentLambdaNl: LowTemp? = null

        internal var currentLambdaNlType: LowType.Struct? = null

        /**
         * @mem(region)(L3)的当前 region 句柄:prologue 装配(rt_region_new
         * + push),所有退出路径的收尾拆解(pop + free,与 releaseAllOwned
         * 同覆盖)。非 null 时 rt_alloc 族的堆分配自动走 bump 区(rt 层
         * current region 分派)——递归每层一个 region(每层各自装配)。
         */
        internal var currentRegion: LowTemp? = null

        internal var lambdaTargetNls: List<LowValue> = emptyList()

        /**
         * flat 版本的 run(f$flat):prologue 用无头栈槽组装(struct 参数从展开的
         * 字段参数直存无头槽,进 stackSlots——体内字段读写复用 P1a/P2 机制),
         * 其余参数常规 alloca(Low 层索引按展开偏移)。体下降/收尾与 run 一致。
         * structIdxs 多聚合全拆(@mem(stack) 的 L1 语义)。
         */
        fun runFlat(sig: Sig, structIdxs: List<Int>): LowFunction {
            this.sig = sig
            val flatName = "${coreFun!!.name}\$flat"
            builder.position(builder.newLabel("entry"))
            var lowIdx = 0
            coreFun.params.forEachIndexed { coreIdx, param ->
                if (coreIdx in structIdxs) {
                    // 栈槽组装:flat 字段参数 → 无头字段布局直存。
                    val structSema = param.type as SemaType.Struct
                    val decl = ctx.structDecls.getValue(structSema.name)
                    val slot = builder.alloca(
                        stackStructSlotTy(structSema.name, decl.fields.map { it.sema ?: SemaType.Unit }),
                        param.name,
                    )
                    markHeaderless(slot)
                    defineSlot(param.slotId!!, slot)
                    stackSlots += param.slotId!!
                    val fieldSlots = ctx.structFieldSlots.getValue(structSema.name)
                    decl.fields.forEachIndexed { fi, f ->
                        val ty = ctx.lowTypeOf(f.sema ?: SemaType.Unit)
                        val p = LowParamRef(lowIdx, ty)
                        builder.emit(
                            LowStore(
                                fieldAddr(slot, structSema.name, fieldSlots[fi]), p, align = fieldSlots[fi].align
                            )
                        )
                        lowIdx++
                    }
                } else {
                    val ty = ctx.lowTypeOf(param.type)
                    val slot = builder.alloca(ty, param.name)
                    defineSlot(param.slotId!!, slot)
                    builder.emit(LowStore(slot, LowParamRef(lowIdx, ty)))
                    lowIdx++
                }
            }
            lowerBlock(coreFun.body)
            if (!builder.terminated()) {
                commitInout(success = true)
                releaseAllOwned()
            }
            builder.finish(sig.ret)
            return LowFunction(
                name = flatName,
                params = sig.params,
                ret = sig.ret,
                frameId = coreFun.frameId,
                blocks = builder.build(),
                isClosureBody = false,
                isFfi = false,
                isRuntime = false,
            )
        }

        /**
         * 无头版本的 run(f$raw):raw 参数以 opaque 指针（无对象头 payload）传入，
         * 其绑定值标成无头；体内字段访问与相关运行时调用按无头布局下降。其余
         * 参数与体下降与原版完全一致——等价性来自布局版本化（原版只接堆对象）。
         */
        fun runRaw(sig: Sig, rawIdxs: List<Int>, name: String): LowFunction {
            this.sig = sig
            rawParamIndices = rawIdxs.toSet()
            builder.position(builder.newLabel("entry"))
            ownedScopes.addLast(mutableListOf())
            coreFun!!.params.forEachIndexed { i, p ->
                prologueParam(i, p)
                if (i in rawParamIndices) headerlessBindings += p.slotId!!
            }
            maybeAllocNlFrame()
            maybeRegionSetup()
            lowerBlock(coreFun.body)
            if (!builder.terminated()) {
                commitInout(success = true)
                releaseAllOwned()
            }
            builder.finish(sig.ret)
            return LowFunction(
                name = name,
                params = sig.params,
                ret = sig.ret,
                frameId = coreFun.frameId,
                blocks = builder.build(),
                isClosureBody = false,
                isFfi = false,
                isRuntime = false,
            )
        }

        /**
         * 常量版本的 run(f$const<k>,F3-A):prologue 把常量**直存参数槽**
         * (alloca 原参数类型 + store 字面量——体内对参数的引用照常 load 槽,
         * 零体改写;常量折叠由 SROA 在 LLVM 层传播),其余参数照常规 alloca。
         * 语义等价性由构造保证:常量进参数槽 = 实参进参数槽(beta 归约)。
         * LowParamRef 序号 = 删常量位后的版本签名序(调用点跳过该实参)。
         */
        fun runConst(sig: Sig, version: ConstVersion): LowFunction {
            this.sig = sig
            builder.position(builder.newLabel("entry"))
            var lowIdx = 0
            coreFun!!.params.forEachIndexed { coreIdx, param ->
                if (coreIdx == version.idx) {
                    // 常量参数:常量直存参数槽(体内引用零改写)。
                    val ty = lowTypeOf(param.type)
                    val slot = builder.alloca(ty, param.name)
                    defineSlot(param.slotId!!, slot)
                    builder.emit(LowStore(slot, constLowValue(version.value, param.type)))
                    return@forEachIndexed
                }
                if (param.type == SemaType.Unit) {
                    // 与 prologueParam 对齐:Unit 无槽,但占签名序(signature 全量映射)。
                    lowIdx++
                    return@forEachIndexed
                }
                val ty = lowTypeOf(param.type)
                val slot = builder.alloca(ty, param.name)
                defineSlot(param.slotId!!, slot)
                builder.emit(LowStore(slot, LowParamRef(lowIdx, ty)))
                lowIdx++
            }
            maybeAllocNlFrame()
            lowerBlock(coreFun.body)
            if (!builder.terminated()) {
                commitInout(success = true)
                releaseAllOwned()
            }
            builder.finish(sig.ret)
            return LowFunction(
                name = version.name,
                params = sig.params,
                ret = sig.ret,
                frameId = coreFun.frameId,
                blocks = builder.build(),
                isClosureBody = false,
                isFfi = false,
                isRuntime = false,
            )
        }

        /** 标量字面量 → LowValue(与 lowerExpr 字面量分支同逻辑;参数类型定宽)。 */
        private fun constLowValue(lit: CoreExpr, sema: SemaType): LowValue = when (lit) {
            is CoreIntLit -> if (lit.value.bitLength() <= 64) LowConstInt(lit.value.toLong(), requireInt(sema))
            else LowConstWide(lit.value, requireInt(sema))

            is CoreFloatLit -> {
                val t = requireFloat(sema)
                LowConstFloat(lit.value.materialize(IeeeFormat.fromWidth(t.width)), t)
            }
            is CoreBoolLit -> if (sema == SemaType.Tribool) {
                LowConstInt(if (lit.value) 1L else 0L, LowI32)
            } else {
                LowConstInt(if (lit.value) 1L else 0L, LowI1)
            }
            is CoreTriboolLit -> LowConstInt(lit.value.code.toLong(), LowI32)
            is CoreCharLit -> LowConstInt(lit.value.toLong(), requireInt(sema))
            else -> error("CoreToLow: 常量版本参数必须是标量字面量,实为 ${lit::class.simpleName}")
        }

        fun run(sig: Sig): LowFunction {
            this.sig = sig
            // ffi 外部函数:无体时仅生成签名声明;有体时正常编译函数体(用于 .lm 内嵌实现)。
            if (coreFun!!.isFfi && coreFun.body.stmts.isEmpty()) {
                return LowFunction(
                    name = coreFun.name,
                    params = sig.params,
                    ret = sig.ret,
                    frameId = coreFun.frameId,
                    blocks = emptyList(),
                    isClosureBody = false,
                    isFfi = true,
                    isVariadic = coreFun.isVariadic,
                    externName = coreFun.externName,
                )
            }
            builder.position(builder.newLabel("entry"))
            // 参数根的 owned 帧:var 参数按值副本持有的引用随函数退出释放。
            ownedScopes.addLast(mutableListOf())
            coreFun.params.forEachIndexed(::prologueParam)
            // 推迟的 ffi 动态界视图参数:瘦指针参数包装成胖视图(界取链接参数槽)。
            deferredDynViewParams.forEach { (index, param) -> wrapDynViewParam(index, param) }
            maybeAllocNlFrame()
            maybeRegionSetup()
            lowerBlock(coreFun.body)
            if (!builder.terminated()) {
                // 隐式返回：void 函数没有显式 CoreExitStmt，inout 提交与释放在此收尾。
                commitInout(success = true)
                releaseAllOwned()
            }
            builder.finish(sig.ret)
            return LowFunction(
                name = coreFun.name,
                params = sig.params,
                ret = sig.ret,
                frameId = coreFun.frameId,
                blocks = builder.build(),
                isClosureBody = false,
                isFfi = coreFun.isFfi,
                isRuntime = coreFun.isRuntime,
                externName = coreFun.externName,
            )
        }

        /**
         * ffi 带体函数的动态界视图参数序言:ABI 瘦指针 LowParamRef 与链接的
         * 长度参数(已从槽读出)包装成胖视图存入本地槽,函数体按下标语义使用。
         * Ptr(`&[T, n]` 有担保视图)与 Addr(`*[T, n]` 程序员管理地址)同一通道。
         */
        private fun wrapDynViewParam(index: Int, param: CoreParam) {
            val arr = param.type.viewArray ?: error("CoreToLow: 动态界视图参数错位")
            val bound = arr.dynBound as DynBound.Ffi
            val slot = builder.alloca(lowTypeOf(param.type), param.name)
            defineSlot(param.slotId!!, slot)
            val lenSlot = slots[ffiLenParamSlot(bound.name)] ?: error("CoreToLow: ffi 长度参数槽缺失 ${bound.name}")
            val len = builder.temp(LowI32)
            builder.emit(LowLoad(len, lenSlot, LowI32))
            val agg = dynViewBuild(LowParamRef(index, LowType.Ptr(null)), len)
            builder.emit(LowStore(slot, agg))
        }

        /**
         * 单个具名函数参数的入口序言：
         * - `val` 参数按 borrow ABI 存入本地槽；
         * - `var` 参数按值 ABI 传入，在本地槽持有独立副本（对象/Result retain，
         *   随函数退出释放；变异点经 COW 隔离调用方），不写回；
         * - `inout` 参数——实参为调用方槽地址：本地槽装载后按
         *   可失败 inout 克隆 / 其余对象 retain 的规则接管，出口按失败/成功
         *   策略写回（登记进 [inoutParams]）。
         * - ffi 带体(.lm 内嵌实现)的动态界视图参数 `&[T, n]` 推迟登记:ABI 瘦
         *   指针须在全体参数落槽后包装成胖视图(界取链接的长度参数槽)。
         */
        private val deferredDynViewParams = mutableListOf<Pair<Int, CoreParam>>()

        private fun prologueParam(index: Int, param: CoreParam) {
            if (param.type == SemaType.Unit) return
            val isDynViewParam = coreFun?.isFfi == true && param.type.viewArray?.dynBound != null
            if (isDynViewParam) {
                deferredDynViewParams += index to param
                return
            }
            val ty = if (index in rawParamIndices) sig.params[index].type else lowTypeOf(param.type)
            if (param.kind == BindKind.Val || param.kind == BindKind.Var) {
                val slot = builder.alloca(ty, param.name)
                defineSlot(param.slotId!!, slot)
                if (param.type is SemaType.FfiStruct) {
                    // ffi struct 值参数按值语义快照:复制到本帧 alloca。
                    val structTy = (ty as LowType.Ptr).pointee as LowType.Struct
                    val mem = builder.alloca(structTy, "${param.name}.mem")
                    copyFfiBytes(structTy, LowParamRef(index, ty), mem)
                    builder.emit(LowStore(slot, mem))
                } else if (param.kind == BindKind.Var) {
                    // var 局部副本：按值语义持有传入引用（对象/Result retain），
                    // 随函数退出释放；不写回调用方。
                    val v = takeOwnership(LV(LowParamRef(index, ty), false), param.type)
                    builder.emit(LowStore(slot, v))
                    if (isObj(param.type) || param.type is SemaType.Or) {
                        ownedScopes.last() += OwnedEntry.Binding(param.slotId!!, ty, param.type)
                    }
                } else {
                    builder.emit(LowStore(slot, LowParamRef(index, ty)))
                }
                return
            }
            // inout 参数：实参为调用方槽地址。可失败函数入口克隆对象（变异独立于
            // 调用方，失败即丢弃，这是 skip 免 COW 的前提）；其余对象 retain 共享。
            val callerAddr = LowParamRef(index, LowType.Ptr(ty))
            val local = builder.alloca(ty, param.name)
            defineSlot(param.slotId!!, local)
            val loaded = builder.temp(ty)
            builder.emit(LowLoad(loaded, callerAddr, ty))
            var v: LowValue = loaded
            if (isObj(param.type)) {
                if (sig.ret is LowType.Result) {
                    val cloned = builder.temp(ty)
                    builder.emit(LowClone(cloned, loaded, ty))
                    v = cloned
                } else {
                    retain(loaded, ty)
                }
            }
            builder.emit(LowStore(local, v))
            inoutParams += InoutParam(
                name = param.name,
                localSlot = local,
                callerAddr = callerAddr,
                ty = ty,
                sema = param.type,
                alwaysCommit = false,
            )
        }

        /**
         * lambda 体下降：entry 依次装载退出帧引用与捕获快照（引用归 env，
         * 不登记释放），参数从 1 号起（0 号是 env）。env 槽位约定见
         * LowerLambda 的建 env 侧——槽 0 起先是 nl 指针（如有），随后是
         * 转发的目标 lambda 退出帧、转发的循环控制帧指针，最后是捕获
         * （逐槽布局见 EnvCaptureLayout）。
         */
        fun runLambda(): LowFunction {
            val lam = lambdaCtx!!
            val params = listOf(
                LowParam(
                    "env",
                    LowType.Ptr(null),
                    Ownership.Borrowed
                )
            ) + lam.expr.params.map { (n, t) -> LowParam(n, lowTypeOf(t), Ownership.Borrowed) }
            builder.position(builder.newLabel("entry"))
            val env = LowParamRef(0, LowType.Ptr(null))
            loadExitFrameRefs(lam, env)
            snapshotCaptures(lam, env, captureLayout(lam))
            lam.expr.params.forEachIndexed { i, (pname, pty) ->
                val ty = lowTypeOf(pty)
                val slot = builder.alloca(ty, pname)
                // 形参身份在 SlotResolve 分配的并行表里(Pair 无处放 id)。
                defineSlot(lam.expr.lambdaParamSlotIds!![i], slot)
                builder.emit(LowStore(slot, LowParamRef(i + 1, ty)))
            }
            lowerBlock(lam.expr.body, scoped = false)
            if (!builder.terminated()) terminateWithLambdaTail(lam)
            builder.finish(lam.retType)
            return LowFunction(
                name = lam.name,
                params = params,
                ret = lam.retType,
                frameId = lam.expr.frameId,
                blocks = builder.build(),
                isClosureBody = true,
            )
        }

        /**
         * 装载退出通道引用：非局部 return/fail 的目标具名函数帧（env 槽 0，
         * 如有）、内层 `leave@outer` 经 env 转发的目标 lambda 帧（每目标一槽），
         * 以及本 lambda 自身作为 leave 目标时的退出帧（entry 分配并清 pending）。
         */
        private fun loadExitFrameRefs(lam: LambdaCtx, env: LowValue) {
            if (lam.hasNl && lam.nlType != null) {
                val nlTy = LowType.Ptr(lam.nlType)
                val nl = builder.temp(nlTy)
                builder.emit(LowEnvLoad(nl, env, 0, nlTy))
                lambdaNl = nl
            }
            lam.lambdaNlTypes.forEachIndexed { i, ty0 ->
                val nlTy = LowType.Ptr(ty0)
                val nl = builder.temp(nlTy)
                builder.emit(LowEnvLoad(nl, env, (if (lam.hasNl) 1 else 0) + i, nlTy))
                lambdaTargetNls += nl
            }
            // 转发的循环控制帧指针(排在上两组之后):体内跨 lambda 的 break/continue 经它写目标循环。
            lam.loopCtlTypes.forEachIndexed { i, ty0 ->
                val ptrTy = LowType.Ptr(ty0)
                val ptr = builder.temp(ptrTy)
                builder.emit(
                    LowEnvLoad(ptr, env, (if (lam.hasNl) 1 else 0) + lam.lambdaNlTypes.size + i, ptrTy),
                )
                lambdaLoopPtrs += ptr
            }
            if (lam.expr.frameId in ctx.nlInfo.lambdaTargets) {
                val ty = nlRetType(lam.retType)
                val frame = builder.alloca(ty, "leave.frame")
                val pendingPtr = builder.temp(LowType.Ptr(LowI32))
                builder.emit(LowGep(pendingPtr, frame, listOf(ctx.zeroI32)))
                builder.emit(LowStore(pendingPtr, ctx.zeroI32))
                currentLambdaNl = frame
                currentLambdaNlType = ty
            }
        }

        /** 捕获快照进本地槽（env 仍持有引用，这里不登记释放）。 */
        private fun snapshotCaptures(lam: LambdaCtx, env: LowValue, layout: EnvCaptureLayout) {
            lam.expr.captures.forEachIndexed { i, cap ->
                val ty = lowTypeOf(cap.type)
                val local = builder.alloca(ty, cap.name)
                // 键是**外层**绑定身份(SlotResolve 的捕获解析):体内引用经
                // 词法作用域落到同一 id,块出口的 savedSlots 恢复外层槽。
                defineSlot(cap.slotId ?: error("CoreToLow: 捕获 ${cap.name} 未解析外层绑定"), local)
                loadEnvCapture(local, env, ty, layout.cells(i))
            }
        }

        /** 无显式出口的 lambda 尾：尾表达式借用的值接管引用后随帧释放并返回。 */
        private fun terminateWithLambdaTail(lam: LambdaCtx) {
            val tail = lam.expr.tailExpr
            var v: LV? = null
            if (tail != null) {
                v = lowerExpr(tail)
                if (!v.owned) {
                    if (tail.type is SemaType.Or && lowTypeOf(tail.type) is LowType.Result) {
                        retainResult(v.value, lowTypeOf(tail.type) as LowType.Result, tail.type as SemaType.Or)
                    } else if (isObj(tail.type)) {
                        retain(v.value, lowTypeOf(tail.type))
                    }
                }
            }
            releaseAllOwned()
            builder.terminate(LowReturn(v?.value))
        }

        internal val adapterCache = mutableMapOf<String, LowFuncRef>()

        internal val structMixedCache = mutableMapOf<String, Boolean>()

        /** 扩展文件里构造嵌套下降实例须经宿主接收者，统一走工厂。 */
        internal fun newLambdaLowering(coreFun: CoreFunction?, sigs: Map<String, Sig>, ctx: LambdaCtx) =
            FunctionLowering(coreFun, sigs, lambdaCtx = ctx)

        internal fun newAdapterLowering(coreFun: CoreFunction, sigs: Map<String, Sig>) = FunctionLowering(coreFun, sigs)

        /** 程序级上下文（类型表 / rt 签名 / 全局计数等）：扩展文件经此直访唯一真身。 */
        internal val ctx: CoreToLow get() = this@CoreToLow
    }

    internal inner class Builder(private val functionName: String) {
        internal val blocks = linkedMapOf<String, MutableBlock>()
        internal var current: MutableBlock? = null

        internal inner class MutableBlock(val label: String) {
            val instructions = mutableListOf<LowInst>()
            var terminator: LowTerminator? = null
        }

        fun newLabel(prefix: String): String = "${functionName}.$prefix.${labelId++}"

        /** 被存活终结符指向的块标签(有存活前驱):吞没态下 position 只有进入这些块才退出吞没。 */
        private val liveTargets = mutableSetOf<String>()

        fun position(label: String) {
            current = blocks.getOrPut(label) { MutableBlock(label) }
            // 吞没态只有进入"有存活前驱的块"才退出(见 enterDead):短路汇合块、循环出口
            // 这类被存活终结符指向的块照常下降;辅助函数(retainResult 的 tag 分支等)在
            // 吞没态里新建的块没有存活前驱,继续吞没。此前一律退出:这些辅助函数前半段
            // 的指令已被丢弃,后半段却落进不可达块,引用从未定义的临时(LowCheck"使用
            // 了未定义的 temp")。
            if (label in liveTargets) dead = false
        }

        fun currentLabel(): String = current?.label ?: error("Builder: 没有当前基本块")

        fun terminated(): Boolean = dead || current?.terminator != null

        /** 发散吞没态(见 [enterDead]):当前位置之后发射的指令与终结符全部丢弃。 */
        private var dead = false

        /**
         * 发散吞没:值块内的语句已经终结当前块(return/fail/静态死路),而表达式
         * 下降没有中途退出的通道——当前语句余下的指令(绑定的槽与写回、短路
         * 右侧的写槽……)全部不可达,丢弃即可。[terminated] 在吞没态恒真:块级
         * 效果(本块后续语句、inout 提交、释放、函数收尾)经既有的 terminated
         * 判断自然跳过;下一次 [position] 进入有存活前驱的块(被存活终结符指向,
         * 见 [liveTargets])即退出吞没态(短路汇合块、循环出口这类有别的前驱的块
         * 照常下降);没有存活前驱的块不退出。
         */
        fun enterDead() {
            dead = true
        }

        fun emit(inst: LowInst) {
            if (dead) return
            val block = current ?: error("Builder: 没有当前基本块")
            check(block.terminator == null) { "Builder: 终结符之后不能再插入指令" }
            block.instructions += inst
        }

        fun terminate(term: LowTerminator) {
            if (dead) return
            val block = current ?: error("Builder: 没有当前基本块")
            check(block.terminator == null) { "Builder: 基本块已有终结符" }
            block.terminator = term
            liveTargets += when (term) {
                is LowBr -> listOf(term.dest)
                is LowCondBr -> listOf(term.thenBlock, term.elseBlock)
                is LowSwitch -> term.cases.map { it.second } + term.default
                else -> emptyList()
            }
        }

        fun temp(type: LowType): LowTemp = LowTemp(tempId++, type)

        fun alloca(type: LowType, name: String?): LowTemp {
            val slot = temp(LowType.Ptr(type))
            emit(LowAlloca(slot, type, name))
            return slot
        }

        fun finish(ret: LowType?) {
            // 从入口出发的可达集(常量条件分支只走必然执行的一侧:`if true`、
            // match 的必中末臂、`while true`——落空边上的块对可达性而言不存在)。
            // 未终结且不可达的块是死块(双臂 return 的 if 合并块、全臂发散的
            // match 之后、循环后的静态死路,以及死块的下游——只看"无前驱"会
            // 漏掉仅被死块引用的那一段)——补 unreachable,不属于"应有显式
            // 出口"的断言范围(Check 的出口覆盖已保证可达路径全部终结)。
            fun successors(label: String): List<String> =
                when (val t = blocks[label]?.terminator) {
                    is LowBr -> listOf(t.dest)
                    is LowCondBr -> when (val c = t.cond) {
                        is LowConstInt -> if (c.value != 0L) listOf(t.thenBlock) else listOf(t.elseBlock)
                        else -> listOf(t.thenBlock, t.elseBlock)
                    }
                    is LowSwitch -> t.cases.map { it.second } + t.default
                    else -> emptyList()
                }
            val reachable = mutableSetOf<String>()
            blocks.keys.firstOrNull()?.let { entry ->
                val work = ArrayDeque<String>()
                work += entry
                while (work.isNotEmpty()) {
                    val label = work.removeLast()
                    if (reachable.add(label)) work += successors(label)
                }
            }
            for (block in blocks.values) {
                if (block.terminator == null) {
                    when {
                        block.label !in reachable ->
                            block.terminator = LowUnreachable
                        // Unit 返回的函数体可自然结束(如 while 是尾语句),隐式补 return。
                        // 非 Unit 返回的可达块未终结属 lowering bug(Check 出口覆盖
                        // 已保证不存在),直接断言失败而非静默补 unreachable。
                        ret == null -> block.terminator = LowReturn(null)
                        else -> check(false) {
                            "CoreToLow: 函数 $functionName 的块 ${block.label} 未终结（非 Unit 返回应有显式出口）"
                        }
                    }
                }
            }
            if (blocks.isEmpty()) {
                position(newLabel("entry"))
                terminate(if (ret == null) LowReturn(null) else LowUnreachable)
            }
        }

        fun build(): List<LowBlock> = blocks.values.map { block ->
            LowBlock(
                label = block.label,
                params = emptyList(),
                instructions = block.instructions.toList(),
                terminator = block.terminator!!,
            )
        }
    }

    internal fun ownershipOf(kind: BindKind): Ownership = when (kind) {
        BindKind.Val, BindKind.Var -> Ownership.Borrowed
        BindKind.Inout -> Ownership.Inout
    }

    internal fun isVoidType(type: SemaType): Boolean = type == SemaType.Unit || type is SemaType.Mark

    internal fun requireInt(type: SemaType): LowType.Int =
        lowTypeOf(type) as? LowType.Int ?: error("CoreToLow: 期望整数类型，实际 $type")

    internal fun requireFloat(type: SemaType): LowType.Float =
        lowTypeOf(type) as? LowType.Float ?: error("CoreToLow: 期望浮点类型，实际 $type")

    /** 对象元素(string/struct/variant/闭包/嵌套数组)按 8 字节 Obj* 槽存储。 */
    /** 数组元素是否引用语义(标量数组与对象数组的分派);flat variant 是纯值,走标量数组。 */
    internal fun isObjElem(elem: SemaType): Boolean = isObjSema(elem)

    /**
     * 数组元素槽字节数:向上取整到 2 的幂(i24 → 4 字节槽,i12 → 2)——
     * rt 的元素定址只收 1/2/4/8/16(偏移与尺寸同级对齐,LLVM 默认对齐访问);
     * 高位 padding 由类型化 load/store 截断,值域不受影响。
     */
    internal fun arrayElemBytes(elem: SemaType): Int = when (val ty = lowTypeOf(elem)) {
        is LowType.Int -> pow2SlotBytes(ty.width)
        is LowType.Float -> ty.width / 8
        // Addr/不透明外部类型/Obj 是指针宽度的槽(目标相关:amd64/arm64=8,ia32/thumbv7m=4)。
        is LowType.Ptr if elem is SemaType.Addr || elem is SemaType.Opaque -> ptrBytes
        else -> if (isObjElem(elem)) ptrBytes else error("CoreToLow: 非标量元素 $elem")
    }

    private fun pow2SlotBytes(width: Int): Int {
        if (width > 128) {
            // 超大宽度(>128 位)：8 字节对齐栅格，访问带显式对齐（≤16，calloc 基址保证）。
            return ((width + 7) / 8 + 7) / 8 * 8
        }
        var b = 1
        while (b * 8 < width) b *= 2
        return b
    }

    internal fun lowTypeOf(type: SemaType): LowType = when (type) {
        // 伪类型只存在于 Check 层;物化扫描保证不泄漏到这里(到达即 bug)。
        is SemaType.PseudoInt -> error("CoreToLow: 伪类型 ${if (type.unsigned) "uint" else "int"}(${type.value}) 未物化")
        is SemaType.PhaseInt -> error("CoreToLow: 编译期整数 ${type.sign} 泄漏到运行时下降")
        // Var/AnyObj 只存在于泛型模板;单态化通道保证不泄漏到这里(到达即 bug)。
        is SemaType.Var -> error("CoreToLow: 泛型参数 ${type.name} 未单态化")
        // Self 只存在于契约身份签名;实现注册时已被具体类型替换(到达即 bug)。
        SemaType.Self -> error("CoreToLow: 契约 Self 占位泄漏到下降层")
        // Void(禁止使用标记)只存在于 Check 层;主分派门控保证不泄漏(到达即 bug)。
        SemaType.VoidUnit -> error("CoreToLow: Void 标记泄漏到下降层(门控未拦下)")
        // VoidNever(恒真循环/全臂跳转的 if·match——永不产出值)在值位与 ⊥ 同例:
        // Check 的容忍通道放行(位置不可达,值永不出现),到达这里的只是 zero-init
        // 的临时占位(与 never 同一 i32 表示)——if/match 全分支跳转时的结果槽。
        SemaType.VoidNever -> LowI32
        SemaType.AnyObj -> LowType.Ptr(null)
        // 身份盒 mut[T] / 元组容器 Map:运行时对象,低层统一 obj 指针。
        is SemaType.Mut, is SemaType.Map -> LowType.Ptr(null)
        // Bits 统一映射:整数 Int(width)、浮点 Float(width);
        // 符号性/类别由 cast kind 显式携带(LowType 只描述存储形态)。
        is SemaType.Bits -> if (type.arith == NumArith.Float) LowType.Float(type.width) else LowType.Int(type.width)

        SemaType.Bool -> LowI1
        SemaType.Tribool -> LowI32
        SemaType.Char -> LowI32
        SemaType.Unit -> LowI32
        // never(⊥)无值:发散表达式的产出路径必然已终止,到达这里的只是
        // zero-init 的临时占位(与 Unit 同一 i32 表示),值永不具名地流动。
        SemaType.Never -> LowI32
        SemaType.Str -> LowType.Ptr(null)
        // 动态界视图 &[T, N]:胖指针 {addr, len}(界是运行期元数据;无稳定 ABI,
        // 静态界保持瘦指针,编译器对可折叠界可自由瘦身)。
        is SemaType.Ptr if (type.elem as? SemaType.Array)?.dynBound != null -> LowType.Struct(
            "dynview",
            listOf(LowType.Ptr(null), LowI32)
        )

        is SemaType.Ptr -> LowType.Ptr(null)
        // *[T, N] 程序员管理地址:与视图同一胖表示(承诺光谱的无担保极)。
        is SemaType.Addr if (type.elem as? SemaType.Array)?.dynBound != null -> LowType.Struct(
            "dynview",
            listOf(LowType.Ptr(null), LowI32)
        )

        is SemaType.Addr -> LowType.Ptr(null)
        // 不透明外部类型:指针宽度的外来标记,无对象头、不参与引用计数(与裸地址同表示;
        // isObjSema 对它为 false,所有权纪律一律不触发)。
        is SemaType.Opaque -> LowType.Ptr(null)
        is SemaType.Array -> {
            check(type.dynBound == null) { "CoreToLow: 动态界只合法于 &[T, N] 指针视图(裸 Array 错位)" }
            LowType.Ptr(lowTypeOf(type.elem))
        }

        is SemaType.Or -> LowType.Result(lowTypeOf(type.ok), lowTypeOf(type.err))
        is SemaType.Fun, is SemaType.Mark, SemaType.Error -> LowType.Ptr(null)
        // flat variant（含表 enum）是行号；boxed 表示待定案。
        is SemaType.Variant -> if (type.name in flatVariants) LowI32 else LowType.Ptr(null)
        is SemaType.Struct -> structTypes[type.name]?.let { LowType.Ptr(it) } ?: LowType.Ptr(null)
        is SemaType.FfiStruct -> ffiStructTypes[type.name]?.let { LowType.Ptr(it) } ?: LowType.Ptr(null)
    }

}

/** struct 单个字段的槽布局（相对 payload 的字节偏移/大小/对齐）。
 *  对象字段 unit 为 8 字节槽序（掩码位序）；标量字段 unit 为 -1。 */
internal data class FieldSlot(val offset: Int, val size: Int, val align: Int, val unit: Int)

/** 普通 struct 的 C 视图布局。 */
internal data class FfiViewLayout(
    val fields: List<Pair<Int, Int>>,
    val align: Int,
    val size: Int,
)

internal data class Sig(
    val params: List<LowParam>,
    val ret: LowType?,
    /** ffi 函数的 SysV 展开计划(非 ffi 函数为 null)。 */
    val ffiPlan: FfiSigPlan? = null,
    /** vararg(仅 ffi):调用点的 callee 函数类型按 vararg 发出。 */
    val isVariadic: Boolean = false,
)

/** 表达式求值结果：owned 表示调用方拿到的是新引用（需要时可直接转移）。 */
internal data class LV(val value: LowValue, val owned: Boolean)

/**
 * 活动循环的下降状态：`break` 跳 end，`continue` 跳 cont（有 step 则跳 step，否则 cond）；
 * depth 是进入循环时的 owned 作用域深度，跳转时释放到该层。
 */
internal class LoopFrame(
    val label: String?,
    val end: String,
    val cont: String,
    val depth: Int,
    /** 下降期间是否有 break 跳到本循环的出口块(出口可达性的依据,见 lowerWhile)。 */
    var hasBreak: Boolean = false,
    /** 循环帧 id(跨 lambda 的 break/continue 的目标键;见 CoreWhileStmt.loopId)。 */
    val id: Int? = null,
    /** 控制帧 {pending, kind} 的栈槽:仅被跨 lambda 的跳转指向的循环分配(NlScan.loopTargets)。
     *  内层 lambda 写入,本帧内调用点的接力检查消费(propagationCheck)。 */
    var ctl: LowTemp? = null,
)

/** inout 参数的回写计划：本地槽、调用方槽地址与提交策略。 */
internal class InoutParam(
    val name: String,
    /** 登记时的本地槽（shadowed 绑定不得干扰写回）。 */
    val localSlot: LowTemp,
    val callerAddr: LowValue,
    val ty: LowType,
    val sema: SemaType?,
    /** mut 的修改在失败路径也提交；inout 失败不提交。 */
    val alwaysCommit: Boolean,
)

/** lambda 下降上下文：名字、返回类型与捕获槽位。 */
internal class LambdaCtx(
    val expr: CoreLambdaExpr,
    val name: String,
    val retType: LowType?,
    val captureIndex: Map<String, Int>,
    /** 非局部 return/fail：env 槽存具名函数目标帧 NlRet 指针。 */
    val hasNl: Boolean = false,
    /** 目标具名函数的 NlRet 结构（GEP 寻址用）。 */
    val nlType: LowType.Struct? = null,
    /** 跨 lambda leave：env 槽存「目标 lambda 退出帧」指针（每个转发目标一槽，有序）。 */
    val lambdaNlTypes: List<LowType.Struct> = emptyList(),
    /** 跨 lambda 的 break/continue：env 槽存「目标循环控制帧」指针(每个转发目标一槽,
     *  下标即 CoreLambdaExpr.forwardLoops 的下标;排在上两组槽之后)。 */
    val loopCtlTypes: List<LowType.Struct> = emptyList(),
)
