package lumos.sema

/**
 * 泛型调用与符号化体检查(设计见 docs/core-revision.md §15):
 *
 * - 泛型函数签名在 registerDecls 做一次**符号化解析**(T → SemaType.Var),
 *   体在 checkDecls 做一次**符号化检查**(T 作为不透明类型流动——v1 无约束,
 *   除移动/存储/传递/返回外的操作点名拒绝);
 * - 调用点做**实参推断**(结构统一，伪类型作通配物化进推断结果),算出
 *   实例化键(每类型参数 → 具体标量 | Obj 域),登记进 [Check.genericInstantiations];
 * - 实际体生成在 Core 的单态化通道(Monomorphize):按键深拷贝模板并替换
 *   Var,字面量的值域检查发生在替换时——符号化检查 + 替换期检查合起来
 *   等价于"每实例化检查"(对无约束 T 而言)。
 */

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.ContractIdentity
import lumos.ast.FunDecl
import lumos.ast.FunSymbol
import lumos.ast.LocalSymbol
import lumos.ast.OrType
import lumos.ast.ParamSymbol
import lumos.ast.SemaType
import lumos.standard.ast.CallExpr
import lumos.standard.ast.FieldExpr
import lumos.standard.ast.NameExpr
import lumos.standard.ast.StandardExpr
import lumos.shared.diag.Category

/** 调用点推断：把形参类型(可含 Var)与实参类型结构统一，收集绑定。 */
internal fun unifyGeneric(
    param: SemaType,
    arg: SemaType,
    bindings: MutableMap<String, SemaType>,
): Boolean {
    if (param is SemaType.Var) {
        val bound = bindings[param.name]
        if (bound == null) {
            bindings[param.name] = arg
            return true
        }
        return bound == arg
    }
    return when (param) {
        is SemaType.Array if arg is SemaType.Array && param.size == arg.size -> {
            unifyGeneric(param.elem, arg.elem, bindings)
        }

        is SemaType.Or if arg is SemaType.Or -> {
            unifyGeneric(param.ok, arg.ok, bindings) && unifyGeneric(param.err, arg.err, bindings)
        }

        is SemaType.Fun if arg is SemaType.Fun -> {
            param.immediate == arg.immediate && param.params.size == arg.params.size &&
                param.params.zip(arg.params).all { (p, a) ->
                    unifyGeneric(p, a, bindings)
                } && unifyGeneric(param.ret, arg.ret, bindings)
        }

        is SemaType.Ptr if arg is SemaType.Ptr && param.volatile == arg.volatile && param.atomic == arg.atomic ->
            unifyGeneric(param.elem, arg.elem, bindings)
        is SemaType.Addr if arg is SemaType.Addr -> unifyGeneric(param.elem, arg.elem, bindings)
        else -> param == arg
    }
}

/** Var 替换(返回类型/复合位置);未绑定的 Var 保持原样(模板层嵌套调用)。 */
internal fun substituteVars(t: SemaType, bindings: Map<String, SemaType>): SemaType = when {
    t is SemaType.Var -> bindings[t.name] ?: t
    t is SemaType.Array -> SemaType.Array(substituteVars(t.elem, bindings), t.size, t.dynBound)
    t is SemaType.Or -> SemaType.Or(substituteVars(t.ok, bindings), substituteVars(t.err, bindings))
    t is SemaType.Fun -> SemaType.Fun(
        t.params.map { substituteVars(it, bindings) },
        substituteVars(t.ret, bindings),
        t.color,
        t.immediate,
    )

    t is SemaType.Ptr -> SemaType.Ptr(substituteVars(t.elem, bindings), t.volatile, t.atomic)
    t is SemaType.Addr -> SemaType.Addr(substituteVars(t.elem, bindings))
    else -> t
}

/** 实例化域归约：对象域 → AnyObj(共享 Obj 体);标量保持原类型。 */
internal fun instantiationDomain(t: SemaType): SemaType =
    if (t.isObjType && t != SemaType.AnyObj) SemaType.AnyObj else t

/**
 * 从泛型调用的参数与可选返回位推导实例域。
 *
 * 参数类型允许把类型变量嵌在数组、Result、函数、指针等复合结构中；约束参数
 * 保留具体类型，其余参数按对象域归约到 [SemaType.AnyObj]。
 */
internal fun inferGenericDomains(
    paramTypes: List<SemaType>,
    argTypes: List<SemaType>,
    genericParams: List<String>,
    constrainedParams: Set<String>,
    returnType: SemaType? = null,
    actualReturnType: SemaType? = null,
): List<SemaType>? {
    if (paramTypes.size != argTypes.size) return null
    val bindings = mutableMapOf<String, SemaType>()
    if (!paramTypes.zip(argTypes).all { (param, arg) -> unifyGeneric(param, arg, bindings) }) {
        return null
    }
    if (returnType != null && actualReturnType != null &&
        !unifyGeneric(returnType, actualReturnType, bindings)
    ) {
        return null
    }
    return genericParams.map { name ->
        val bound = bindings[name] ?: return null
        if (name in constrainedParams) bound else instantiationDomain(bound)
    }
}

/** 修饰名:fun$T1$T2(对象域统一为 Obj)。类型实参经 [mangleTypeKey] 渲染(注入性编码)。 */
internal fun mangleGeneric(name: String, args: List<SemaType>): String = "${name}$${args.joinToString("$") {
    if (it == SemaType.AnyObj) "Obj" else mangleTypeKey(it)
}}"

/**
 * 修饰键的类型渲染(注入性编码,非人读——人读走 TypeDisplay):
 * 名字承载类型(struct/variant/ffi struct/mark)取**长度前缀的原始内部名**。
 * 引号任意名与元组显示形共处同一名字空间——`struct $"(i32, bool)"` 与元组
 * (i32, bool) 的显示形相同,显示形渲染会撞修饰键;长度前缀令键可确定性切分
 * (用户名字不含 $,见 QuotedNameCheck,`$` 在键中只作分隔符与元组内部名成分)。
 */
internal fun mangleTypeKey(t: SemaType): String = when (t) {
    is SemaType.Struct -> "${t.name.length}:${t.name}"
    is SemaType.Variant -> "V${t.name.length}:${t.name}"
    is SemaType.FfiStruct -> "F${t.name.length}:${t.name}"
    is SemaType.Mark -> "M${t.name.length}:${t.name}"
    is SemaType.Opaque -> "O${t.name.length}:${t.name}"
    is SemaType.Array -> "[${t.size?.toString() ?: ""}]${mangleTypeKey(t.elem)}"
    is SemaType.Or -> "${mangleTypeKey(t.ok)} or ${mangleTypeKey(t.err)}"
    is SemaType.Ptr -> when {
        t.atomic -> "atomic[${mangleTypeKey(t.elem)}]"
        t.volatile -> "volatile[${mangleTypeKey(t.elem)}]"
        else -> "ptr[${mangleTypeKey(t.elem)}]"
    }
    is SemaType.Addr -> "addr[${mangleTypeKey(t.elem)}]"
    is SemaType.Mut -> "mut[${mangleTypeKey(t.elem)}]"
    is SemaType.Fun ->
        "fun(${t.params.joinToString(",") { mangleTypeKey(it) }})->${mangleTypeKey(t.ret)}"

    else -> TypeDisplay.type(t) // 标量与内建:固定名录词,无用户可写成分
}

/** 具体类型未覆盖的泛型约束需求。 */
internal fun missingGenericConstraintDemands(
    demand: Set<ContractIdentity>,
    capabilities: Set<ContractIdentity>,
): Set<ContractIdentity> = demand.filterNot { it in capabilities }.toSet()

/** 泛型约束未满足的统一诊断文本。 */
internal fun genericConstraintDiagnosticMessage(
    concrete: SemaType,
    param: String,
    missing: Set<ContractIdentity>,
): String = "类型 ${TypeDisplay.type(concrete)} 未实现 ${missing.joinToString(", ") { it.toString() }}(约束 $param 的需求集未满足)"

/**
 * 泛型体的符号化检查：参数与体按 T = Var(T) 检查(不透明);
 * `val x: T = 5` 的伪值吸收进 Var(字面量携带 Var 类型，替换期做值域检查)。
 */
internal fun Check.checkGenericFun(decl: FunDecl) {
    validateAnnotations(decl.annotations)
    // 语境窗口(与 checkFun 对称,checkGenericFun 原无 try/finally——异常
    // 路径整段语境泄漏;快照机制统一修复)。
    val saved = saveCtx()
    val savedFlow = enterIsolatedFlow()
    try {
        currentColor = decl.color
        currentFun = decl
        genericTypeParams = decl.genericParams.toSet()
        currentReturn = decl.semaReturnType ?: SemaType.Unit
        // 与 checkFun 对称:@noautofail 禁用自动失败传播(仅 fun 有意义)。
        val noAutoFail = decl.annotations.firstOrNull { it.name == "noautofail" }
        if (noAutoFail != null && decl.color != Color.Fun) {
            diagnostics.error(
                Category.Syntax, noAutoFail.span,
                "@noautofail 仅对 fun 有意义——act 的失败传播保持显式 or fail,def 不涉及失败传播",
            )
        }
        currentNoAutoFail = noAutoFail != null
        activeRawmem = "rawmem" in domainsOf(decl)
        activeSyscall = "syscall" in domainsOf(decl)
        validateFunDomain(decl, decl.semaParams ?: emptyList(), currentReturn)
        push()
        try {
            decl.params.forEach { p ->
                val pty = decl.semaParams?.getOrNull(decl.params.indexOf(p)) ?: SemaType.Error
                define(ParamSymbol(p.name, pty, p.kind), p.span)
            }
            // env 声明位(@env):隐式 inout 参数,与具体函数同规则(checkFun 对称)。
            for (dep in decl.envDeps) {
                val bindName = dep.bindName ?: continue
                define(ParamSymbol(bindName, dep.sema ?: SemaType.Struct(dep.typeName), BindKind.Inout), decl.span)
            }
            funBody(decl.body, currentReturn)
            materializePending()
        } finally {
            pop()
        }
    } finally {
        exitIsolatedFlow(savedFlow)
        restoreCtx(saved)
    }
}

/**
 * 泛型调用：实参推断(两遍——具体实参先绑定，伪值实参后物化进绑定/梯子)、
 * 实例化登记(全具体时)与返回类型替换。符号化上下文里(泛型体内部调用泛型)
 * 绑定可含 Var——那是模板层嵌套，不登记实例，由外层实例化时在 Core 展开。
 */
internal fun Check.genericCall(
    decl: FunDecl,
    expr: CallExpr,
    args: List<StandardExpr>,
    allowImmediate: Boolean,
    expected: SemaType?,
): SemaType {
    val paramTys = decl.semaParams ?: emptyList()
    if (args.size != paramTys.size) {
        diagnostics.error(Category.Type, expr.span, "${decl.name} 期望 ${paramTys.size} 个参数,得到 ${args.size}")
        args.forEach { expr(it) }
        return SemaType.Error
    }
    if (decl.color == Color.Act) noteActEffect(expr.span, "fun 不能调用 act(${decl.name})", site = expr)
    // 使用位门移到返回位(替换后的具体 or 类型才可做 err 匹配)。
    // 第一遍：具体实参统一绑定；伪值实参暂缓。
    val argTys = args.map { expr(it) }.toMutableList()
    val bindings = mutableMapOf<String, SemaType>()
    val deferred = mutableListOf<Int>()
    for (i in args.indices) {
        val a = argTys[i]
        if (a is SemaType.PseudoInt) {
            deferred += i
        } else if (!unifyGeneric(paramTys[i], a, bindings)) {
            diagnostics.error(
                Category.Type, args[i].span,
                "类型实参推断冲突:参数 ${i + 1} 是 ${TypeDisplay.type(a)},与已推断的绑定不符",
            )
            return SemaType.Error
        }
    }
    // 第二遍:伪值实参物化进(已绑定或梯子的)形参类型。
    for (i in deferred) {
        when (val target = substituteVars(paramTys[i], bindings)) {
            is SemaType.Bits -> {
                materializeExpr(args[i], target)
                argTys[i] = target
            }

            is SemaType.Var -> {
                val bound = bindings[target.name]
                when {
                    // 自由 Var(具体调用方):伪值上梯子并绑定 T(id(5) ⇒ T = i32)。
                    bound == null -> {
                        val p = argTys[i] as SemaType.PseudoInt
                        val ladder = ladderOf(p.value, p.sign)
                        materializeExpr(args[i], ladder)
                        argTys[i] = ladder
                        bindings[target.name] = ladder
                    }
                    // 已绑定具体宽度:物化进绑定。
                    bound is SemaType.Bits -> {
                        materializeExpr(args[i], bound)
                        argTys[i] = bound
                    }
                    // 绑定是 Var(外层模板的 T):吸收。
                    else -> {
                        absorbPseudoIntoVar(args[i], target)
                        argTys[i] = target
                    }
                }
            }

            else -> {
                val pv = argTys[i] as SemaType.PseudoInt
                val ladder = ladderOf(pv.value, pv.sign)
                materializeExpr(args[i], ladder)
                argTys[i] = ladder
                unifyGeneric(paramTys[i], ladder, bindings)
            }
        }
    }
    // 逐实参对齐(绑定后形参类型)——复合位置与显式类型的错配在此点名。
    paramTys.forEachIndexed { i, p ->
        val want = substituteVars(p, bindings)
        if (argTys[i] != SemaType.Error && want != argTys[i] && want !is SemaType.Var) {
            expect(args[i].span, want, argTys[i])
        }
    }

    // 期望位统一:返回类型里的自由 Var 与期望结构统一(as 约束/val 标注/实参位)。
    // 记录本次期望是否真的绑定了此前未定的参数——同型 as 警告的豁免依据。
    if (expected != null) {
        val boundBefore = decl.genericParams.count { it in bindings }
        val retTy = decl.semaReturnType ?: SemaType.Unit
        unifyGeneric(substituteVars(retTy, bindings), expected, bindings)
        lastGenericExpectBound = decl.genericParams.count { it in bindings } > boundBefore
    }
    if (bindings.values.any { it is SemaType.PhaseInt }) {
        diagnostics.error(
            Category.Unimplemented, expr.span,
            "编译期整数第一版不能作为泛型类型实参，请先 as/to 物化为定宽整数",
        )
        return SemaType.Error
    }
    val missing = decl.genericParams.filter { it !in bindings }
    if (missing.isNotEmpty()) {
        diagnostics.error(
            Category.Type, expr.span,
            "无法推断 ${missing.joinToString("、") { it }}(实参/期望位都未约束,可用 as 约束或标注期望)",
        )
        return SemaType.Error
    }
    // 能力门禁按实例化后的签名判定(危险是类型的属性:T 绑定为 *T 时
    // 本次调用落入受限通道,模板签名不含 *T 也不能豁免)。
    val instParams = paramTys.map { substituteVars(it, bindings) }
    val instRet = substituteVars(decl.semaReturnType ?: SemaType.Unit, bindings)
    if (sigContainsAddr(instParams, instRet)) {
        requireRawmem(expr.span, "调用签名含 *T 的函数 ${decl.name}")
    }
    // callee 重写为裸名字(UFCS 的 FieldExpr 形态一并归一):统一由单态化
    // 通道解析——具体调用替换为修饰名;模板层的嵌套调用在实例化时按已
    // 替换的实参类型就地推导。
    val gFieldSpan = (unwrapGroup(expr.callee) as? FieldExpr)?.fieldSpan
    expr.callee = NameExpr(decl.name, gFieldSpan ?: expr.callee.span).also { c ->
        // 悬停/跳转:模板签名符号(泛型模板无普通 FunSymbol,在此按 sema 签名合成)。
        c.symbol = lumos.ast.FunSymbol(
            decl.name,
            SemaType.Fun(
                decl.semaParams ?: emptyList(),
                decl.semaReturnType ?: SemaType.Unit,
                decl.color,
                immediate = decl.returnType.unwrapped is OrType,
            ),
            decl.color,
            decl.params.map { it.kind },
        ).also { it.declSpan = decl.span }
    }
    expr.args = args
    // inout 实参可能被被调方写回：校验可写位置，令其值域失效并递增版本号。
    // var 参数只是函数内局部副本，实参按普通表达式求值，不写回调用方。
    decl.params.forEachIndexed { i, p ->
        if (p.kind == BindKind.Inout) {
            val arg = args.getOrNull(i) ?: return@forEachIndexed
            val name = unwrapGroup(arg)
            if (name !is NameExpr) {
                diagnostics.error(Category.Alias, arg.span, "inout 参数必须是变量名")
                return@forEachIndexed
            }
            val sym = name.symbol
            val writable = when (sym) {
                is LocalSymbol -> sym.kind != BindKind.Val
                is ParamSymbol -> sym.kind != BindKind.Val
                else -> false
            }
            if (!writable) {
                diagnostics.error(Category.Alias, arg.span, "inout 实参必须是可写绑定，不能传入 val 或常量")
            }
            if (sym != null && sym in pinned) {
                diagnostics.error(
                    Category.Alias, arg.span,
                    "pin 作用域内禁止将 '${name.name}' 传给 inout 参数：地址必须保持稳定",
                )
            }
            if (sym != null) {
                writtenSymbols += sym
                invalidateSymbolFlow(sym)
            }
        }
    }
    // env 调用边记录(泛型通道):依赖推导与提供方解析在全部体检查后
    // (inferEnvDeps/resolveEnvCalls);合成符号不载 envDeps,依赖集从模板 decl 取。
    (expr.callee as? NameExpr)?.symbol?.let { sym ->
        if (sym is FunSymbol) {
            pendingEnvCalls += PendingEnvCall(
                expr, sym, currentFun, envWithStack.toList(), lambdaCtxs.isNotEmpty(), expr.span,
                genericCallee = decl,
            )
        }
    }
    val ordered = decl.genericParams.map { bindings.getValue(it) }

    // 全具体才登记实例(模板层嵌套调用由外层实例化在 Core 展开)。
    if (ordered.none { containsVar(it) }) {
        // 约束判定:实现集 ⊇ 需求集(编译期保证能力调用可用;分派方式是实现策略)。
        for ((param, demand) in genericFunConstraints[decl.name] ?: emptyMap()) {
            val concrete = bindings.getValue(param)
            if (containsVar(concrete)) continue
            val caps = capabilitySets[concrete] ?: emptySet()
            val missing = missingGenericConstraintDemands(demand, caps)
            if (missing.isNotEmpty()) {
                diagnostics.error(
                    Category.Type, expr.span,
                    genericConstraintDiagnosticMessage(concrete, param, missing),
                )
            }
        }
        // 约束参数豁免域归约(与 Monomorphize 的嵌套推导同规则):
        // 实例键保持具体类型,身份分派依赖它。
        val domains = decl.genericParams.mapIndexed { i, p ->
            if (p in decl.genericParamConstraints) ordered[i] else instantiationDomain(ordered[i])
        }
        val mangled = mangleGeneric(decl.name, domains)
        genericInstantiations.getOrPut(mangled) { decl to domains }
        expr.instantiation = domains
    }
    val retTy = substituteVars(decl.semaReturnType ?: SemaType.Unit, bindings)
    // 自动失败传播门(替换后的具体 or 类型做 err 匹配;生效则呈现成功类型)。
    return immediateUseGate(expr, retTy is SemaType.Or, retTy as? SemaType.Or, allowImmediate, expr.span)
        ?: retTy
}

internal fun containsVar(t: SemaType): Boolean = when (t) {
    is SemaType.Var -> true
    is SemaType.Array -> containsVar(t.elem)
    is SemaType.Or -> containsVar(t.ok) || containsVar(t.err)
    is SemaType.Fun -> t.params.any(::containsVar) || containsVar(t.ret)
    is SemaType.Ptr -> containsVar(t.elem)
    is SemaType.Addr -> containsVar(t.elem)
    else -> false
}
