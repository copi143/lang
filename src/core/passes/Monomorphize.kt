package lumos.core.passes

import lumos.ast.*
import lumos.ast.core.*
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.InternalCompilerError
import lumos.shared.diag.Severity
import lumos.shared.diag.Span
import lumos.sema.*

/**
 * 泛型单态化(设计见 docs/core-revision.md §15.6):结构下降完成后、
 * Core 分析(LastUse/FailOrder/Uniq)之前运行。
 *
 * - 具体函数体里带 instantiation 标记的 CoreCallExpr → 按修饰名生成模板的
 *   深拷贝实例(Var → 具体标量 | AnyObj 域，符号与帧号全部换新，字面量
 *   携 Var 类型的在此做值域检查——与符号化检查合起来等价于每实例化检查);
 * - 实例体内再出现的实例标记递归展开(工作列到不动点);
 * - 调用点改指修饰名；模板本体从最终程序中移除(CoreCheck 之后只见具体)。
 */
class Monomorphize(
    private val program: CoreProgram,
    /** 契约实现名录(身份 → 归属类型 → 实现函数);CoreDispatchCall 的解析表。 */
    private val implTable: Map<ContractIdentity, Map<SemaType, FunSymbol>> = emptyMap(),
    /** 泛型约束需求集(函数名 → 约束参数 → 契约身份需求)。 */
    private val constraintDemands: Map<String, Map<String, Set<ContractIdentity>>> = emptyMap(),
    /** 具体类型的能力集；具体化后重新校验泛型约束。 */
    private val capabilitySets: Map<SemaType, Set<ContractIdentity>> = emptyMap(),
) {
    private val templates = program.functions.filter { it.genericParams.isNotEmpty() }
        .associateBy { it.name }

    /** 含跨模板传递后的有效约束；键为模板名，值为约束参数到需求集。 */
    private val effectiveConstraintDemands: Map<String, Map<String, Set<ContractIdentity>>> by lazy {
        computeEffectiveConstraintDemands()
    }
    private val generated = LinkedHashMap<String, CoreFunction>()
    private var nextFrameId = firstAvailableFrameId()

    fun lower(): CoreProgram {
        // 展开:具体函数的调用点重指(rewriteFun)会在发现泛型调用时经
        // instantiate() 占位符登记 + 递归实例化,新实例体内的实例标记同样递归展开。
        for (fn in program.functions) {
            if (fn.genericParams.isEmpty()) replaceOriginal(rewriteFun(fn))
        }
        val kept = originals.values.toList()
        return program.copy(functions = kept + generated.values.toList())
    }

    /**
     * 计算每个泛型模板的有效约束需求。
     *
     * 直接声明的约束是起点；当模板把自身类型变量传给另一个受约束的泛型
     * 参数时，目标模板的需求集也成为当前模板对应类型变量的需求。固定点
     * 计算可覆盖跨多层模板的传递。
     */
    private fun computeEffectiveConstraintDemands(): Map<String, Map<String, Set<ContractIdentity>>> {
        val effective = LinkedHashMap<String, MutableMap<String, MutableSet<ContractIdentity>>>()
        for (template in templates.values) {
            val declared = constraintDemands[template.name].orEmpty()
            effective[template.name] = declared.mapValues { (_, demand) -> demand.toMutableSet() }.toMutableMap()
        }

        var changed = true
        while (changed) {
            changed = false
            for (outer in templates.values) {
                val outerVars = outer.genericParams.toSet()
                val outerDemands = effective.getValue(outer.name)
                for (call in genericCallsIn(outer)) {
                    val targetName = (call.callee as? CoreNameExpr)?.name ?: continue
                    val target = templates[targetName] ?: continue
                    val targetDemands = effective[targetName].orEmpty()
                    for ((targetParam, demand) in targetDemands.toList()) {
                        val sources = mutableSetOf<String>()
                        target.sourceParams.forEachIndexed { index, param ->
                            val actual = call.args.getOrNull(index)?.type ?: return@forEachIndexed
                            collectConstraintSources(
                                param.type,
                                actual,
                                targetParam,
                                outerVars,
                                sources,
                            )
                        }
                        collectConstraintSources(
                            target.retType,
                            call.type,
                            targetParam,
                            outerVars,
                            sources,
                        )
                        for (source in sources) {
                            val demands = outerDemands.getOrPut(source) { mutableSetOf() }
                            if (demands.addAll(demand)) changed = true
                        }
                    }
                }
            }
        }
        return effective.mapValues { (_, demands) ->
            demands.mapValues { (_, demand) -> demand.toSet() }
        }
    }

    /** 模板体中指向其他泛型模板的调用。 */
    private fun genericCallsIn(fn: CoreFunction): List<CoreCallExpr> {
        val calls = mutableListOf<CoreCallExpr>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreCallExpr) {
                    val name = (expr.callee as? CoreNameExpr)?.name
                    if (name != null && name in templates) calls += expr
                }
                super.walkExpr(expr)
            }
        }.also { walker -> walker.walkBlock(fn.body) }
        return calls
    }

    /**
     * 收集目标泛型变量与当前模板类型变量之间的结构对应关系。
     *
     * 目标变量与当前变量使用独立名字空间；同名也不会混淆。
     */
    private fun collectConstraintSources(
        targetType: SemaType?,
        actualType: SemaType?,
        targetVar: String,
        outerVars: Set<String>,
        out: MutableSet<String>,
    ) {
        if (targetType == null || actualType == null) return
        when (targetType) {
            is SemaType.Var if targetType.name == targetVar -> {
                if (actualType is SemaType.Var && actualType.name in outerVars) out += actualType.name
            }

            is SemaType.Array if actualType is SemaType.Array ->
                collectConstraintSources(targetType.elem, actualType.elem, targetVar, outerVars, out)

            is SemaType.Or if actualType is SemaType.Or -> {
                collectConstraintSources(targetType.ok, actualType.ok, targetVar, outerVars, out)
                collectConstraintSources(targetType.err, actualType.err, targetVar, outerVars, out)
            }

            is SemaType.Fun if actualType is SemaType.Fun -> {
                targetType.params.zip(actualType.params).forEach { (target, actual) ->
                    collectConstraintSources(target, actual, targetVar, outerVars, out)
                }
                collectConstraintSources(targetType.ret, actualType.ret, targetVar, outerVars, out)
            }

            is SemaType.Ptr if actualType is SemaType.Ptr ->
                collectConstraintSources(targetType.elem, actualType.elem, targetVar, outerVars, out)

            is SemaType.Addr if actualType is SemaType.Addr ->
                collectConstraintSources(targetType.elem, actualType.elem, targetVar, outerVars, out)

            else -> Unit
        }
    }

    /** 具体类型确定后重新校验模板的有效约束需求。 */
    private fun validateTemplateConstraints(
        template: CoreFunction,
        domains: List<SemaType>,
        span: Span,
    ) {
        val demands = effectiveConstraintDemands[template.name].orEmpty()
        for ((param, demand) in demands) {
            val index = template.genericParams.indexOf(param)
            val concrete = domains.getOrNull(index) ?: continue
            if (containsVar(concrete)) continue
            val capabilities = capabilitySets[concrete].orEmpty()
            val missing = missingGenericConstraintDemands(demand, capabilities)
            if (missing.isEmpty()) continue
            throw CompileError(
                listOf(
                    Diagnostic(
                        span,
                        genericConstraintDiagnosticMessage(concrete, param, missing),
                        Severity.Error,
                        Category.Type,
                    ),
                ),
            )
        }
    }

    // ---------- 原函数替换 ----------

    private val originals = LinkedHashMap<String, CoreFunction>()

    private fun replaceOriginal(fn: CoreFunction) {
        originals[fn.name] = fn
    }

    // ---------- 函数体改写(调用点重指 + 发现新实例) ----------

    private fun rewriteFun(fn: CoreFunction): CoreFunction {
        // 具体函数只改写调用点;帧号恒等(模板帧号才需要换新)。
        val ctx = Inst(mutableMapOf(), fn.name, remapFrames = false)
        val body = ctx.block(fn.body)
        return fn.copy(body = body)
    }

    /** 实例化模板:typeMap = 参数名 → 域归约类型。 */
    private fun instantiate(template: CoreFunction, domains: List<SemaType>, span: Span): CoreFunction {
        val mangled = mangleGeneric(template.name, domains)
        generated[mangled]?.let { return it }
        val typeMap = template.genericParams.zip(domains).toMap()
        val frame = CoreFrame.Function(nextFrameId++)
        val ctx = Inst(typeMap, mangled, instantiationSpan = span)
        // 模板自身的函数帧 → 实例的新帧(return/fail 的目标在体内以 frameId 引用)。
        ctx.seedFrame(template.frameId, frame.frameId)
        val sourceParams = template.sourceParams.map { p ->
            CoreParam(p.name, ctx.subst(p.type) ?: p.type, p.kind)
        }
        val params = sourceParams.filterNot { it.type is SemaType.Mark }
        // 先登记签名占位，再复制函数体：同键递归调用会命中占位而不是再次实例化。
        val placeholder = template.copy(
            name = mangled,
            params = params,
            sourceParams = sourceParams,
            retType = template.retType?.let { ctx.subst(it) },
            body = CoreBlock(emptyList(), template.body.span),
            frameId = frame.frameId,
            genericParams = emptyList(),
        )
        generated[mangled] = placeholder
        val completed = placeholder.copy(body = ctx.block(template.body))
        generated[mangled] = completed
        return completed
    }

    private data class ConcreteCallSignature(
        val type: SemaType.Fun,
        val paramKinds: List<BindKind>,
    )

    /**
     * 构造调用点的具体签名。
     *
     * Core 函数体只保留运行时参数；调用点仍保留 mark 参数及其实参，以便
     * verifier 与后端按同一套擦除规则对齐。类型变量本身绑定为 mark 时，
     * 该参数也按 mark 处理。
     */
    private fun concreteCallSignature(
        template: CoreFunction,
        instance: CoreFunction,
        domains: List<SemaType>,
        originalSymbol: Symbol?,
    ): ConcreteCallSignature {
        val original = originalSymbol as? FunSymbol
        val originalType = original?.type
        val originalKinds = original?.paramKinds
        // env 尾参不进调用点 Fun 类型(源级签名由符号的 envDeps 单列,
        // 与具体函数同一约定——CoreVerifier 按 fnType.params + envDeps 对齐)。
        val envCount = instance.envDeps.size
        val runtimeTypes = instance.params.dropLast(envCount).map { it.type }
        val runtimeKinds = instance.params.dropLast(envCount).map { it.kind }
        val instSourceParams = instance.sourceParams.dropLast(envCount)
        val typeMap = template.genericParams.zip(domains).toMap()

        val sourceTypes = if (originalType != null && originalType.params.size == instSourceParams.size) {
            originalType.params
        } else {
            instSourceParams.map { it.type }
        }
        val sourceKinds = if (originalKinds != null && originalKinds.size == sourceTypes.size) {
            originalKinds
        } else {
            instSourceParams.map { it.kind }
        }

        val concreteTypes = mutableListOf<SemaType>()
        val concreteKinds = mutableListOf<BindKind>()
        var runtimeIndex = 0
        sourceTypes.forEachIndexed { index, paramType ->
            val concreteType = substituteVars(paramType, typeMap)
            if (concreteType is SemaType.Mark) {
                concreteTypes += concreteType
                concreteKinds += sourceKinds.getOrNull(index) ?: BindKind.Val
            } else {
                concreteTypes += runtimeTypes.getOrNull(runtimeIndex) ?: concreteType
                concreteKinds += runtimeKinds.getOrNull(runtimeIndex) ?: sourceKinds.getOrNull(index) ?: BindKind.Val
                runtimeIndex++
            }
        }
        return ConcreteCallSignature(
            type = SemaType.Fun(
                params = concreteTypes,
                ret = instance.retType ?: SemaType.Unit,
                color = instance.color,
                immediate = instance.immediate,
            ),
            paramKinds = concreteKinds,
        )
    }

    /**
     * 符号化检查允许 [T]，但具体替换可能产生普通类型位本就禁止的数组元素。
     * 在实例化边界重新应用同一元素域，避免非法类型流入后端变成内部错误。
     */
    private fun validateInstantiatedArrays(type: SemaType, instanceName: String, span: Span) {
        val invalid = firstInvalidArray(type) ?: return
        throw CompileError(
            listOf(
                Diagnostic(
                    span,
                    "实例化 $instanceName 后得到 ${TypeDisplay.type(invalid)}：数组元素 ${TypeDisplay.type(invalid.elem)} 不受支持；" +
                        "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)",
                    Severity.Error,
                    Category.Unimplemented,
                ),
            ),
        )
    }

    private fun firstInvalidArray(type: SemaType): SemaType.Array? = when (type) {
        is SemaType.Array -> if (!type.elem.isArrayElemAllowed) type else firstInvalidArray(type.elem)
        is SemaType.Or -> firstInvalidArray(type.ok) ?: firstInvalidArray(type.err)
        is SemaType.Fun -> type.params.firstNotNullOfOrNull(::firstInvalidArray) ?: firstInvalidArray(type.ret)
        is SemaType.Ptr -> firstInvalidArray(type.elem)
        is SemaType.Addr -> firstInvalidArray(type.elem)
        is SemaType.Map -> firstInvalidArray(type.key) ?: firstInvalidArray(type.value)
        is SemaType.Mut -> firstInvalidArray(type.elem)
        else -> null
    }

    /** 函数帧与 lambda 帧都来自同一编号空间；实例化必须从所有现有帧之后取号。 */
    private fun firstAvailableFrameId(): Int {
        var max = -1
        for (fn in program.functions) max = maxOf(max, fn.frameId)
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) max = maxOf(max, expr.frameId)
                super.walkExpr(expr)
            }
        }.also { walker ->
            program.functions.forEach { walker.walkBlock(it.body) }
        }
        return max + 1
    }

    // ---------- 深拷贝 + 替换 ----------

    private inner class Inst(
        private val typeMap: Map<String, SemaType>,
        private val selfName: String,
        private val remapFrames: Boolean = true,
        private val instantiationSpan: Span? = null,
    ) {
        /** 函数帧与 lambda 帧是两个校验域，实例化时分别维护映射。 */
        private val functionFrameMap = HashMap<Int, Int>()
        private val lambdaFrameMap = HashMap<Int, Int>()

        fun seedFrame(old: Int, new: Int) {
            functionFrameMap[old] = new
        }

        private fun newLambdaFrame(old: Int): Int =
            if (remapFrames) lambdaFrameMap.getOrPut(old) { nextFrameId++ } else old

        private fun mapFunctionFrame(old: Int): Int =
            if (remapFrames) functionFrameMap.getOrPut(old) { nextFrameId++ } else old

        private fun mapFrame(frame: CoreFrame): CoreFrame = when (frame) {
            is CoreFrame.Function -> CoreFrame.Function(mapFunctionFrame(frame.frameId))
            is CoreFrame.Lambda -> CoreFrame.Lambda(newLambdaFrame(frame.frameId))
            // 循环帧 id 是程序级的键,随循环节点原样拷贝(实例体整体复制,跳转与目标循环一同复制)。
            is CoreFrame.Loop -> frame
        }

        fun subst(t: SemaType?): SemaType? = t?.let {
            substituteVars(it, typeMap).also { concrete ->
                instantiationSpan?.let { span -> validateInstantiatedArrays(concrete, selfName, span) }
            }
        }

        fun block(b: CoreBlock): CoreBlock = CoreBlock(b.stmts.map(::stmt), b.span)

        private fun stmt(s: CoreStmt): CoreStmt = when (s) {
            is CoreBindStmt -> CoreBindStmt(s.kind, s.name, expr(s.value), s.span, s.owned, s.provenRange)
            is CoreAssignStmt -> CoreAssignStmt(lvalue(s.target), expr(s.value), s.span, s.provenRange)
            is CoreExprStmt -> CoreExprStmt(expr(s.expr), s.span)
            is CoreScopeStmt -> CoreScopeStmt(block(s.block), s.span)
            is CoreWhileStmt -> CoreWhileStmt(expr(s.cond), block(s.body), s.span, s.step?.let(::block), s.label, s.loopId, s.invariant?.let(::expr))
            is CoreExitStmt -> CoreExitStmt(
                mapFrame(s.target),
                s.effect,
                s.value?.let(::expr),
                s.span,
            )

            is CoreMultiBranch -> CoreMultiBranch(
                s.branches.map { CoreBranch(expr(it.cond), block(it.block), it.span) },
                s.elseBlock?.let(::block),
                s.span,
            )

            else -> s
        }

        private fun lvalue(lv: CoreLValue): CoreLValue = when (lv) {
            is CoreNameLValue -> CoreNameLValue(lv.name, lv.symbol?.let(::symbol), lv.span)
            is CoreFieldLValue -> CoreFieldLValue(lvalue(lv.receiver), lv.field, lv.span)
            is CoreIndexLValue -> CoreIndexLValue(lvalue(lv.receiver), expr(lv.index), lv.span, lv.boundsProven, lv.indexRange)
            is CoreDerefLValue -> CoreDerefLValue(expr(lv.expr), lv.span)
        }

        private fun symbol(sym: Symbol): Symbol = when (sym) {
            is LocalSymbol -> {
                val t = subst(sym.type) ?: sym.type
                if (t === sym.type) sym else LocalSymbol(sym.name, t, sym.kind, sym.declSpan, sym.declFile)
            }

            is ParamSymbol -> {
                val t = subst(sym.type) ?: sym.type
                if (t === sym.type) sym else ParamSymbol(sym.name, t, sym.kind, sym.declSpan, sym.declFile)
            }

            // 内建符号的类型可能由下降 pass 按模板类型合成(LowerFor 为 for-in 合成的 len
            // 调用:参数 [T])——同样替换,否则实例体的符号仍带类型变量(验证器的
            // core-monomorphic-type 拒绝;此前泛型函数体里的 for x in xs 一律编译失败)。
            is BuiltinSymbol -> {
                val t = subst(sym.type)
                if (t == null || t == sym.type) sym else BuiltinSymbol(sym.name, t as SemaType.Fun, sym.declSpan, sym.declFile)
            }

            else -> sym
        }

        fun expr(e: CoreExpr): CoreExpr = when (e) {
            is CoreMutNewExpr -> CoreMutNewExpr(expr(e.value), e.type, e.span)
            is CoreMapLit -> CoreMapLit(
                e.entries.map { (k, v) -> expr(k) to expr(v) },
                e.type,
                e.span,
            )
            is CoreTrapExpr -> e
            is CoreIntLit -> {
                val t = subst(e.type)
                if (t is SemaType.Bits && t.arith != NumArith.Float) {
                    if (!fitsBigIntInBits(e.value, t)) throw CompileError(
                        listOf(
                            Diagnostic(
                                e.span,
                                "实例化 ${selfName}:字面量 ${e.value} 超出 ${TypeDisplay.type(t)} 值域",
                                Severity.Error,
                                Category.Type,
                            )
                        )
                    )
                }
                CoreIntLit(e.value, e.tag, t ?: e.type, e.span)
            }

            is CoreFloatLit -> CoreFloatLit(e.value, e.tag, subst(e.type) ?: e.type, e.span)
            is CoreBoolLit, is CoreTriboolLit -> e
            is CoreCharLit -> e
            is CoreStringLit -> e
            is CoreZeroExpr -> CoreZeroExpr(subst(e.type) ?: e.type, e.span)
            is CoreFnAddrExpr -> CoreFnAddrExpr(e.fnName, subst(e.type) ?: e.type, e.span)
            is CoreNameExpr -> CoreNameExpr(e.name, e.symbol?.let(::symbol), subst(e.type) ?: e.type, e.move, e.span)
            is CoreUnaryMinus -> CoreUnaryMinus(expr(e.inner), subst(e.type) ?: e.type, e.span)
            is CoreBinaryExpr -> CoreBinaryExpr(e.op, expr(e.left), expr(e.right), subst(e.type) ?: e.type, e.span)
            is CoreCastExpr -> CoreCastExpr(expr(e.inner), e.kind, e.fallible, subst(e.type) ?: e.type, e.span, e.dynBound?.let(::expr))
            is CoreFieldExpr -> CoreFieldExpr(expr(e.receiver), e.field, subst(e.type) ?: e.type, e.span)
            is CoreIndexExpr -> CoreIndexExpr(expr(e.receiver), expr(e.index), subst(e.type) ?: e.type, e.span, e.boundsProven, e.indexRange)
            is CoreDerefExpr -> CoreDerefExpr(expr(e.receiver), subst(e.type) ?: e.type, e.span)
            is CoreDispatchCall -> {
                // 身份分派 → 具体实现调用:定位位(首个 Self 参数;构造形态按返回)
                // 实参此刻已替换为具体类型,查实现名录得修饰名函数。
                val args = e.args.map { expr(it) }
                val selfIdx = e.identity.params.indexOfFirst { it == SemaType.Self }
                val ownerTy = if (selfIdx >= 0) args.getOrNull(selfIdx)?.type else subst(e.type) ?: e.type
                val impl = ownerTy?.let { implTable[e.identity]?.get(it) }
                    ?: throw CompileError(
                        listOf(
                            Diagnostic(
                                e.span,
                                "实例化失败:${ownerTy ?: "？"} 未实现 ${e.identity}(实现集 ⊇ 需求集 应已在 Check 判定)",
                                Severity.Error,
                                Category.Type,
                            ),
                        ),
                    )
                val retTy = subst(e.type) ?: e.type
                CoreCallExpr(
                    CoreNameExpr(impl.name, impl, impl.type, span = e.span),
                    args,
                    retTy,
                    e.span,
                )
            }

            is CoreCallExpr -> {
                val orig = e.callee as? CoreNameExpr
                val template = templates[orig?.name]
                // 具体调用与模板体嵌套调用都按目标模板的复合形参结构重新
                // 推导；有效约束参与域归约，约束参数保留具体类型。
                val domains = template?.let { t ->
                    val targetType = (orig?.symbol as? FunSymbol)?.type
                    val paramTypes = targetType?.params
                        ?: t.sourceParams.dropLast(t.envDeps.size).map { it.type }
                    val constrainedParams = effectiveConstraintDemands[t.name]?.keys ?: t.genericConstraints
                    inferGenericDomains(
                        // 目标模板的类型变量属于目标模板自身，不能套用外层
                        // typeMap；外层变量只存在于实参与实际返回类型中。
                        // env 尾参不参与域推断(env 类型一律具体,先剥除对齐)。
                        paramTypes = paramTypes,
                        argTypes = e.args.dropLast(t.envDeps.size).map { substituteVars(it.type, typeMap) },
                        genericParams = t.genericParams,
                        constrainedParams = constrainedParams,
                        returnType = t.retType,
                        actualReturnType = subst(e.type),
                    ) ?: e.instantiation
                }
                if (template != null && domains != null) {
                    validateTemplateConstraints(template, domains, e.span)
                    val instance = instantiate(template, domains, e.span)
                    val signature = concreteCallSignature(template, instance, domains, orig?.symbol)
                    val sym = orig?.symbol
                    val callSym = if (sym is FunSymbol) {
                        FunSymbol(
                            instance.name,
                            signature.type,
                            instance.color,
                            signature.paramKinds,
                            sym.declSpan,
                            sym.declFile,
                            envDeps = instance.envDeps,
                        )
                    } else {
                        FunSymbol(
                            instance.name,
                            signature.type,
                            instance.color,
                            signature.paramKinds,
                            envDeps = instance.envDeps,
                        )
                    }
                    val callee = CoreNameExpr(instance.name, callSym, callSym.type, false, e.callee.span)
                    val callArgs = e.args.map(::expr)
                    // 对象域实例的运行时返回类型是 AnyObj，但调用点仍保留具体
                    // 类型；这正是泛型对象域在边界处的类型恢复。
                    return CoreCallExpr(
                        callee,
                        callArgs,
                        subst(e.type) ?: e.type,
                        e.span,
                    )
                }
                CoreCallExpr(expr(e.callee), e.args.map(::expr), subst(e.type) ?: e.type, e.span)
            }

            is CoreNewExpr -> CoreNewExpr(
                e.typeName,
                e.fields.map { it.first to expr(it.second) },
                subst(e.type) ?: e.type,
                e.span,
            )

            is CoreArrayLit -> CoreArrayLit(e.elements.map(::expr), subst(e.type) ?: e.type, e.span)
            is CoreResultExpr -> CoreResultExpr(
                e.qualifier,
                e.variant,
                e.args.map(::expr),
                subst(e.type) ?: e.type,
                e.span
            )

            is CoreMatchExpr -> CoreMatchExpr(
                expr(e.scrutinee),
                e.arms.map { CoreMatchArm(it.pattern, expr(it.result), it.span, it.guard?.let(::expr)) },
                subst(e.type) ?: e.type,
                e.span,
            )

            is CoreCatchExpr -> CoreCatchExpr(expr(e.left), expr(e.right), subst(e.type) ?: e.type, e.span, e.errBind)
            is CoreIfExpr -> CoreIfExpr(
                expr(e.cond),
                block(e.thenBlock),
                e.elseBlock?.let(::block),
                subst(e.type) ?: e.type,
                e.span
            )

            is CoreBlockExpr -> CoreBlockExpr(block(e.block), subst(e.type) ?: e.type, e.span)
            is CoreFailExpr -> CoreFailExpr(
                e.value?.let(::expr),
                mapFrame(e.target),
                subst(e.type) ?: e.type,
                e.span,
            )

            is CoreLambdaExpr -> {
                // 先登记自身 lambda 帧，再下降其体；体中的 leave 目标才能命中同一映射。
                val frameId = newLambdaFrame(e.frameId)
                val body = block(e.body)
                val tailExpr = e.tailExpr?.let(::expr)
                val exitTarget = e.exitTarget?.let { CoreFrame.Function(mapFunctionFrame(it.frameId)) }
                val inferredFun = subst(e.inferredFunType) ?: e.inferredFunType
                // 类型变量被替成非函数类型属于内部错误;裸 as 会丢上下文的 CCE。
                if (inferredFun != null && inferredFun !is SemaType.Fun) {
                    throw InternalCompilerError(
                        "Monomorphize", "lambda-fun-type", e.span,
                        "实例化 $selfName:lambda 的函数类型被替换为非函数类型 $inferredFun",
                    )
                }
                CoreLambdaExpr(
                    e.params.map { (n, t) -> n to (subst(t) ?: t) },
                    body,
                    tailExpr,
                    subst(e.type) ?: e.type,
                    e.span,
                    frameId,
                    subst(e.inferredRetType) ?: e.inferredRetType,
                    e.inferredColor,
                    inferredFun as? SemaType.Fun,
                    e.captures.map { CoreCapture(it.name, subst(it.type) ?: it.type, it.mode, it.span) },
                    exitTarget,
                    e.hasNonLocalExit,
                    e.inlinePolicy,
                    e.label,
                    // 跨 lambda 的 break/continue:循环帧 id 原样带过(整体构造会丢字段
                    // ——与 copy 不同,新增字段须在此同步)。
                    e.forwardLoops,
                )
            }

            is CoreTagExpr -> CoreTagExpr(expr(e.value), subst(e.type) ?: e.type, e.span)
            is CorePayloadExpr -> CorePayloadExpr(expr(e.value), e.ok, subst(e.type) ?: e.type, e.span)
        }
    }
}
