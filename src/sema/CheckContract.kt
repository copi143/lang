package lumos.sema

import lumos.ast.*
import lumos.standard.ast.CallExpr
import lumos.standard.ast.FieldExpr
import lumos.standard.ast.NameExpr
import lumos.standard.ast.Program
import lumos.standard.ast.StandardExpr
import lumos.shared.diag.Category
import lumos.shared.diag.Span

/**
 * 契约层检查(§15:身份集合的命名视图)。
 *
 * - 声明注册：签名 SemaType 化(首参数 Self)→ 身份铸造(铸造契约路径⊕函数名⊕签名);
 * - 集合计算：依赖归一(:> 直连 / <: 反向为边),不动点并集——环 = 别名等价，自然收敛;
 *   需求集内同名多身份合法:方法式调用默认一个都不选,由 default 行指定或沿依赖
 *   纯传递(见 [computeContractDefaults]),其余身份用限定式;
 * - 实现注册:`fun A.foo(...)`:路径沿集合解析回铸造根，签名与声明完全一致
 *   (Self ≔ 接收者类型),进类型能力集与实现名录;
 * - 调用分派：方法式(接收者能力集，命中必须唯一)与限定式(身份路径直取),
 *   见 [CheckCall] 的 FieldExpr 分支。
 *
 * 命名空间预留:ContractSymbol.path 与 ContractIdentity.path 都是段列表(v1 单段);
 * 实现限定名第一版恰好两段(契约.函数),更长路径预留给命名空间。
 */

/** 注册契约声明：重复名/签名形态(首参 Self、参数全 val)/契约内重名。 */
internal fun Check.registerContract(decl: ContractDecl, program: Program) {
    if (decl.name in contracts || decl.name in structs || decl.name in marks ||
        decl.name in variantTypes || decl.name in enumTables || decl.name in opaques
    ) {
        diagnostics.error(Category.Name, decl.span, "重复的契约 ${decl.name}")
        return
    }
    contracts[decl.name] = decl
    resolvingContractSig = true
    try {
        for (sig in decl.sigs) {
            for (p in sig.params) {
                if (p.kind != BindKind.Val) {
                    diagnostics.error(Category.Type, p.span, "契约签名参数必须是 val")
                }
            }
            val params = sig.params.map { resolveType(it.type) }
            // 验证：签名必须至少含一个 Self(参数任意位或返回位)——否则与实现
            // 类型无关联,进契约无意义。Self 的位置决定调用定位:
            // 首参数 = 方法形态(方法式可用);其他参数位 = 限定式按该位实参定位;
            // 仅返回位 = 构造形态(限定式按期望类型定位)。
            val ret = sig.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
            if (ret is SemaType.PhaseInt || params.any { it is SemaType.PhaseInt }) {
                diagnostics.error(Category.Type, sig.span, "契约签名不能包含编译期整数 int/sint/uint")
            }
            val hasSelf = params.any { containsSelf(it) } || containsSelf(ret)
            if (!hasSelf) {
                diagnostics.error(
                    Category.Type, sig.span,
                    "契约函数 ${sig.name} 的签名不含 Self,与实现类型无关联(请用普通函数)",
                )
            }
            sig.semaParams = params
            sig.semaRet = ret
        }
        decl.sigs.groupBy { it.name }.filterValues { it.size > 1 }.keys.forEach {
            diagnostics.error(Category.Name, decl.span, "契约 ${decl.name} 内函数 $it 重复声明")
        }
    } finally {
        resolvingContractSig = false
    }
    program.typeSymbols[decl.name] = ContractSymbol(decl.name, listOf(decl.name)).also {
        it.declSpan = decl.span; it.declFile = program.declFiles[decl]
    }
}

/**
 * 集合计算(所有契约声明注册完之后):归一依赖边 → 不动点并集 → 默认身份。
 * 强连通分量(含互为子集)在不动点下自然收敛为同一集合的多个名字,即别名等价。
 */
internal fun Check.computeContractSets(program: Program) {
    if (contracts.isEmpty()) return
    // 归一:A :> B ⇒ A 的集合 ⊇ B;A <: B ⇒ B 的集合 ⊇ A(边记在 B 名下)。
    val deps = mutableMapOf<String, MutableSet<String>>()
    for ((name, decl) in contracts) {
        for (b in decl.supersets) {
            when {
                b !in contracts -> diagnostics.error(Category.Name, decl.span, "未定义的契约 $b(依赖 :>)")
                else -> deps.getOrPut(name) { mutableSetOf() }.add(b)
            }
        }
        for (b in decl.subsets) {
            when {
                b !in contracts -> diagnostics.error(Category.Name, decl.span, "未定义的契约 $b(依赖 <:)")
                else -> deps.getOrPut(b) { mutableSetOf() }.add(name)
            }
        }
    }
    deps.forEach { (n, ds) -> ds.remove(n) }
    val own = contracts.mapValues { (_, decl) ->
        decl.sigs.map {
            ContractIdentity(listOf(decl.name), it.name, it.semaParams ?: emptyList(), it.semaRet ?: SemaType.Unit)
        }.toMutableSet()
    }
    val sets = own.mapValues { it.value.toMutableSet() }
    var changed = true
    while (changed) {
        changed = false
        for ((n, ds) in deps) {
            for (d in ds) {
                if (sets.getValue(n).addAll(sets.getValue(d))) changed = true
            }
        }
    }
    contractSets.putAll(sets)
    computeContractDefaults(deps, program)
}

/** 契约短名 → 内部名(模块内契约经归属文件的短名表;与实现的限定路径同一解析)。 */
private fun Check.internalContractName(raw: String, fileKey: String?): String =
    fileKey?.let { fileModules[it]?.shortNames?.get(raw) } ?: raw

/** 集合视图里同名多身份的名字:函数名 → 身份集合(唯一身份的名字不在其中)。 */
private fun Check.collidedNames(contract: String): Map<String, Set<ContractIdentity>> =
    contractSets[contract].orEmpty().groupBy { it.funName }
        .filterValues { it.toSet().size > 1 }.mapValues { it.value.toSet() }

/**
 * 默认身份——同名多身份合法,方法式调用默认**一个都不选**:
 * - 本契约的显式默认行(`default 名字 = 铸造根.函数`)说了算;
 * - 没写则沿依赖边纯传递:只从"该名字的身份集合与本契约完全相同"的依赖契约接过来
 *   (身份集合一变就断,新的冲突要重新表态);多个来源不一致视为没有默认;
 * - 都没有 = 该名字在本契约视图下不能方法式调用,调用处点名去写限定式。
 * 只记多身份的名字(唯一身份的名字天然就是默认),结果记入 [contractDefaults]。
 */
private fun Check.computeContractDefaults(deps: Map<String, MutableSet<String>>, program: Program) {
    // 默认行对照身份。
    val declared = mutableMapOf<String, MutableMap<String, ContractIdentity>>()
    for ((name, decl) in contracts) {
        for (d in decl.defaults) {
            fun reject(message: String) = diagnostics.error(Category.Name, d.span, message)
            val identity = defaultLineIdentity(d, decl, program, ::reject) ?: continue
            if (declared[name]?.containsKey(d.name) == true) {
                reject("契约 $name 内 ${d.name} 的默认重复指定")
            } else {
                declared.getOrPut(name) { mutableMapOf() }[d.name] = identity
            }
        }
    }
    val collided = contracts.keys.associateWith { collidedNames(it) }
    val resolved = mutableMapOf<String, MutableMap<String, ContractIdentity>>()
    val conflicted = mutableSetOf<Pair<String, String>>()
    declared.forEach { (name, ds) -> resolved.getOrPut(name) { mutableMapOf() }.putAll(ds) }
    // 传递到不动点:每个(契约, 函数名)至多先定后翻——定了的身份不会被另一个来源改写,
    // 只会翻成"没有默认"。
    var changed = true
    while (changed) {
        changed = false
        for (name in contracts.keys) {
            for ((fname, ids) in collided.getValue(name)) {
                val key = name to fname
                if (resolved[name]?.containsKey(fname) == true || key in conflicted) continue
                val sources = deps[name].orEmpty().filter { collided.getValue(it)[fname] == ids }
                val defaults = sources.mapNotNull { resolved[it]?.get(fname) }.toSet()
                when {
                    sources.any { it to fname in conflicted } || defaults.size > 1 -> {
                        conflicted += key
                        changed = true
                    }
                    defaults.size == 1 -> {
                        resolved.getOrPut(name) { mutableMapOf() }[fname] = defaults.single()
                        changed = true
                    }
                }
            }
        }
    }
    contractDefaults.clear()
    resolved.forEach { (name, ds) -> contractDefaults[name] = ds.filterKeys { it in collided.getValue(name) } }
}

/**
 * 默认行对照身份:右侧第一版恰两段(铸造根.函数,根内按名唯一);必须是本契约需求集内
 * 该函数名的身份。对照不上时经 [reject] 点名。
 */
private fun Check.defaultLineIdentity(
    line: ContractDefault,
    decl: ContractDecl,
    program: Program,
    reject: (String) -> Unit,
): ContractIdentity? {
    if (line.path.size != 2) {
        reject("默认行 ${line.name} = ${line.path.joinToString(".")} 第一版是 契约.函数 两段(铸造根)")
        return null
    }
    val (rawCname, funName) = line.path
    val cname = internalContractName(rawCname, program.declFiles[decl])
    if (cname !in contracts) {
        reject("未定义的契约 $rawCname(默认行)")
        return null
    }
    val candidates = (contractSets[cname] ?: emptySet()).filter { it.funName == funName }.toSet()
    val identity = when (candidates.size) {
        0 -> {
            reject("契约 $rawCname 的集合里没有函数 $funName(默认行)")
            return null
        }
        1 -> candidates.single()
        else -> {
            reject(
                "契约 $rawCname 内 $funName 有 ${candidates.size} 个身份,默认行要写能唯一确定的铸造根(${candidates.mintedPaths().joinToString(" / ")})",
            )
            return null
        }
    }
    if (funName != line.name) {
        reject("默认行左侧是 ${line.name},右侧却是 $funName 的身份")
        return null
    }
    if (identity !in contractSets.getValue(decl.name)) {
        reject("$identity 不在契约 ${decl.name} 的需求集里(默认必须是本契约需求集内的身份)")
        return null
    }
    return identity
}

/**
 * 注册实现:`fun A.foo(...)`。集合里按函数名解析回铸造根(集合纪律保证唯一);
 * 签名与契约声明完全一致(Self ≔ 接收者类型);进函数名录(限定名可直接调用)、
 * 实现名录与接收者类型的能力集。
 */
internal fun Check.registerImpl(decl: FunDecl, program: Program) {
    val segs = decl.name.split('.')
    if (segs.size != 2) {
        diagnostics.error(
            Category.Name, decl.span,
            "限定实现第一版是 契约.函数 两段(更长路径预留给命名空间):${decl.name}",
        )
        return
    }
    val (rawCname, fname) = segs.takeLast(2)
    // 契约名按实现归属文件的短名表解析(模块内契约的内部名);
    // try/finally 保证所有早退路径都恢复文件语境(此前三条 return 泄漏,后续声明解析错位)。
    val savedFileKey = currentFileKey
    currentFileKey = program.declFiles[decl]
    try {
        registerImplInFileContext(decl, program, rawCname, fname)
    } finally {
        currentFileKey = savedFileKey
    }
}

/** [registerImpl] 的主体:在实现归属文件语境下完成契约对照与名录注册。 */
private fun Check.registerImplInFileContext(decl: FunDecl, program: Program, rawCname: String, fname: String) {
    val cname = currentFileKey?.let { fileModules[it]?.shortNames?.get(rawCname) } ?: rawCname
    val cdecl = contracts[cname]
    if (cdecl == null) {
        diagnostics.error(Category.Name, decl.span, "未定义的契约 $rawCname")
        return
    }
    if (decl.genericParams.isNotEmpty()) {
        diagnostics.error(Category.Unimplemented, decl.span, "泛型契约实现随后(v1 实现是非泛型函数)")
        return
    }
    if (decl.params.any { it.kind != BindKind.Val }) {
        diagnostics.error(Category.Type, decl.span, "契约实现的参数必须是 val")
        return
    }
    val params = decl.params.map { resolveType(it.type) }
    val ret = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
    decl.semaReturnType = ret
    decl.semaParams = params
    val candidates = (contractSets[cname] ?: emptySet()).filter { it.funName == fname }.toSet()
    val identity = candidates.singleOrNull()
    if (identity == null) {
        // 同名多身份时实现的限定路径必须唯一确定身份:写铸造根。
        diagnostics.error(
            Category.Name, decl.span,
            if (candidates.isEmpty()) "契约 $rawCname 的集合里没有函数 $fname"
            else "契约 $rawCname 的需求集内 $fname 有 ${candidates.size} 个身份(${candidates.joinToString(", ")}),实现请写铸造根的路径(${candidates.mintedPaths().joinToString(" / ")})",
        )
        // 体照常检查:按表面名注册为普通函数(无调用点会引用它)。
        functions[decl.name] = FunSymbol(
            decl.name,
            SemaType.Fun(params, ret, decl.color, decl.returnType?.unwrapped is OrType),
            decl.color,
            decl.params.map { it.kind },
            domains = domainsOf(decl),
        ).also { it.declSpan = decl.span; it.declFile = program.declFiles[decl] }
        return
    }
    // 归属类型:按身份的 Self 定位——首个 Self 参数位的实参类型;
    // 构造形态(无 Self 参数)归属在返回类型。
    val selfIdx = identity.selfParamIndex()
    // 构造形态(无 Self 参数)的归属 = 返回位结构对照提取的实现类型
    // (`Self or E` ↔ `Q or E` → Q),不是替换后的整个返回类型。
    val recvTy = if (selfIdx >= 0) params.getOrNull(selfIdx) else extractOwner(identity.ret, ret)
    if (recvTy == null || recvTy == SemaType.Self || recvTy == SemaType.Error || recvTy is SemaType.Var ||
        recvTy is SemaType.PseudoInt || recvTy == SemaType.Unit
    ) {
        diagnostics.error(Category.Type, decl.span, "实现 $cname.$fname 的归属类型必须是具体类型")
        return
    }
    decl.implOwnerType = recvTy
    val sym = FunSymbol(
        implMangledName(decl.name, recvTy),
        SemaType.Fun(params, ret, decl.color, decl.returnType?.unwrapped is OrType),
        decl.color,
        decl.params.map { it.kind },
        domains = domainsOf(decl),
    ).also { it.declSpan = decl.span; it.declFile = program.declFiles[decl] }
    functions[sym.name] = sym
    val expectParams = identity.params.map { substSelf(it, recvTy) }
    val expectRet = substSelf(identity.ret, recvTy)
    if (params != expectParams || ret != expectRet) {
        diagnostics.error(
            Category.Type, decl.span,
            "实现签名与契约声明不一致:期望 (${expectParams.joinToString(", ") { TypeDisplay.type(it) }}) -> ${TypeDisplay.type(expectRet)},实际(${params.joinToString(", ") { TypeDisplay.type(it) }}) -> ${TypeDisplay.type(ret)}",
        )
    }
    val byType = impls.getOrPut(identity) { mutableMapOf() }
    if (byType.containsKey(recvTy)) {
        diagnostics.error(Category.Name, decl.span, "${TypeDisplay.type(recvTy)} 已实现 $identity(重复实现)")
    } else {
        byType[recvTy] = sym
        capabilitySets.getOrPut(recvTy) { mutableSetOf() }.add(identity)
        capabilityNames.add(identity.funName)
    }
}

/** Self 深检测:参数/返回的任意嵌套位(Or/Array 内)出现即视为关联实现类型。 */
private fun containsSelf(t: SemaType): Boolean = when {
    t == SemaType.Self -> true
    t is SemaType.Or -> containsSelf(t.ok) || containsSelf(t.err)
    t is SemaType.Array -> containsSelf(t.elem)
    else -> false
}

/**
 * 构造形态的归属类型:身份返回位(含嵌套)的 Self 与实现返回的结构对照提取
 * (`Self or CastErr` ↔ `Q or CastErr` → Q;结构不对应返回 null)。
 */
private fun extractOwner(sig: SemaType, impl: SemaType): SemaType? = when {
    sig == SemaType.Self -> impl
    sig is SemaType.Or && impl is SemaType.Or ->
        extractOwner(sig.ok, impl.ok) ?: extractOwner(sig.err, impl.err)

    sig is SemaType.Array && impl is SemaType.Array && sig.size == impl.size ->
        extractOwner(sig.elem, impl.elem)

    else -> null
}

/** Self 深替换(Or/Array 内一并替换为归属类型)。 */
internal fun substSelf(t: SemaType, owner: SemaType): SemaType = when {
    t == SemaType.Self -> owner
    t is SemaType.Or -> SemaType.Or(substSelf(t.ok, owner), substSelf(t.err, owner))
    t is SemaType.Array -> SemaType.Array(substSelf(t.elem, owner), t.size, t.dynBound)
    else -> t
}

/**
 * 身份的铸造路径限定式(`铸造根.函数`):消歧时要写的名字;同名多身份的根各不相同。
 */
private fun Collection<ContractIdentity>.mintedPaths(): List<String> =
    map { "${it.path.joinToString(".")}.${it.funName}" }.distinct()

/**
 * 身份的 Self 定位:第一个 Self 参数位;无 Self 参数 = 构造形态(-1,归属在返回位)。
 */
internal fun ContractIdentity.selfParamIndex(): Int = params.indexOfFirst { it == SemaType.Self }

/**
 * 实现的内部修饰名(同名不同接收者的实现共享表面名,Core/lowering 层按名索引
 * 必须唯一):表面名 + $ + 接收者类型名(非法名字符净化为 _)。Check 与 Desugar
 * 以同一条规则推导,调用点重写用的就是它。
 */
internal fun implMangledName(surface: String, recvTy: SemaType): String =
    "${surface}$${TypeDisplay.type(recvTy).replace(Regex("[^A-Za-z0-9_]"), "_")}"

/**
 * 符号化身份分派(泛型体内的能力调用):T 是类型参数,实现未知——按身份签名
 * (Self ≔ Var(T))全链检查,调用点标记 dispatch(Desugar → CoreDispatchCall),
 * 单态化时按定位实参的具体类型解析实现。
 */
internal fun Check.symbolicDispatchCall(
    identity: ContractIdentity,
    tyVar: SemaType.Var,
    expr: CallExpr,
    args: List<StandardExpr>,
    allowImmediate: Boolean,
): SemaType {
    val expectParams = identity.params.map { substSelf(it, tyVar) }
    if (args.size != expectParams.size) {
        diagnostics.error(
            Category.Type, expr.span,
            "${identity.path.joinToString(".")}.${identity.funName} 期望 ${expectParams.size} 个实参",
        )
        args.forEach { expr(it) }
        return SemaType.Error
    }
    args.zip(expectParams).forEach { (a, p) -> expect(a.span, p, expr(a, expected = p)) }
    val ret = substSelf(identity.ret, tyVar)
    val autoFailGated = immediateUseGate(expr, ret is SemaType.Or, ret as? SemaType.Or, allowImmediate, expr.span)
    val symFieldSpan = (unwrapGroup(expr.callee) as? FieldExpr)?.fieldSpan
    expr.callee = NameExpr(
        "${identity.path.joinToString(".")}.${identity.funName}",
        symFieldSpan ?: expr.callee.span,
    ).also { c ->
        // 悬停/跳转:合成"签名符号"(declSpan 指向契约声明里的签名行)。
        val mintDecl = contracts[identity.path.firstOrNull()]
        val sigSpan = mintDecl?.sigs?.firstOrNull { it.name == identity.funName }?.span
        c.symbol = FunSymbol(
            "${identity.path.joinToString(".")}.${identity.funName}",
            SemaType.Fun(expectParams, ret, Color.Fun),
            Color.Fun,
        ).also {
            it.declSpan = sigSpan ?: mintDecl?.span ?: Span.none
        }
    }
    expr.args = args
    expr.type = autoFailGated ?: ret
    expr.dispatch = identity
    return autoFailGated ?: ret
}

/** 限定式契约调用:`A.foo(recv, args…)`——身份路径直取,按首实参类型定位实现。 */
internal fun Check.qualifiedContractCall(
    cdecl: ContractDecl,
    fname: String,
    expr: CallExpr,
    allowImmediate: Boolean,
    expected: SemaType? = null,
): SemaType {
    val identities = (contractSets[cdecl.name] ?: emptySet()).filter { it.funName == fname }.toSet()
    if (identities.isEmpty()) {
        diagnostics.error(Category.Name, expr.span, "契约 ${cdecl.name} 的集合里没有函数 $fname")
        expr.args.forEach { expr(it) }
        return SemaType.Error
    }
    // 同名多身份:按本契约视图的默认身份走;没有默认(一个都不选)就写铸造根。
    val identity = when (identities.size) {
        1 -> identities.single()
        else -> contractDefaults[cdecl.name]?.get(fname)
    }
    if (identity == null) {
        diagnostics.error(
            Category.Name, expr.span,
            "契约 ${cdecl.name} 的需求集内 $fname 有 ${identities.size} 个身份(${identities.joinToString(", ")}),限定式请写铸造根(${identities.mintedPaths().joinToString(" / ")})",
        )
        expr.args.forEach { expr(it) }
        return SemaType.Error
    }
    // 定位:首个 Self 参数位按该位实参类型;构造形态(无 Self 参数)按期望类型。
    val selfIdx = identity.selfParamIndex()
    var recvTy: SemaType?
    if (selfIdx >= 0) {
        val locArg = expr.args.getOrNull(selfIdx)
        if (locArg == null) {
            diagnostics.error(Category.Type, expr.span, "${cdecl.name}.$fname 需要 ${identity.params.size} 个实参")
            expr.args.forEach { expr(it) }
            return SemaType.Error
        }
        recvTy = expr(locArg)
        // 泛型体内的定位实参是类型参数:符号化分派(实现单态化时解析)。
        if (recvTy is SemaType.Var) {
            return symbolicDispatchCall(identity, recvTy, expr, expr.args, allowImmediate)
        }
        // 伪类型定位实参按梯子凝固(Num.show(7) → i32 的实现)。
        if (recvTy is SemaType.PseudoInt) {
            val target = ladderOf(recvTy.value, recvTy.sign)
            materializeExpr(locArg, target)
            recvTy = target
        }
    } else {
        recvTy = expected
        if (recvTy is SemaType.PseudoInt) recvTy = ladderOf(recvTy.value, recvTy.sign)
        // 泛型体内的期望是类型参数:符号化分派(构造形态)。
        if (recvTy is SemaType.Var) {
            return symbolicDispatchCall(identity, recvTy, expr, expr.args, allowImmediate)
        }
        if (recvTy == null || recvTy == SemaType.Error) {
            diagnostics.error(
                Category.Type, expr.span,
                "${cdecl.name}.$fname 是构造形态(返回 Self),限定式调用需要期望类型定位实现",
            )
            expr.args.forEach { expr(it) }
            return SemaType.Error
        }
    }
    val impl = impls[identity]?.get(recvTy)
    if (impl == null) {
        diagnostics.error(
            Category.Type, expr.span,
            "${TypeDisplay.type(recvTy)} 未实现 $identity(限定式调用需要既有实现)",
        )
        expr.args.forEach { expr(it) }
        return SemaType.Error
    }
    // 重写 callee 为限定名(FieldExpr 的接收者是契约名,不是值;CoreToLow 的
    // UFCS 通道只认裸字段名,必须在 Check 前置重写)。首实参已求值过一次;
    // 求值副作用幂等(reads/捕获均有去重),directCall 再查一遍安全。
    val fieldSpan = (unwrapGroup(expr.callee) as? FieldExpr)?.fieldSpan
    expr.callee = NameExpr(impl.name, fieldSpan ?: expr.callee.span).also { it.symbol = impl }
    return directCall(impl.name, impl, expr, expr.args, allowImmediate)
}

/**
 * 泛型约束解析(registerDecls 收尾,集合计算之后):约束名 → 需求集身份(各契约集合并)
 * 与方法式默认(见 [demandDefaults];同名多身份合法,取不到默认的名字用限定式)。
 */
internal fun Check.resolveGenericConstraints(program: Program) {
    for (decl in program.decls.filterIsInstance<FunDecl>()) {
        if (decl.genericParams.isEmpty() || decl.genericParamConstraints.isEmpty()) continue
        val map = mutableMapOf<String, Set<ContractIdentity>>()
        val defaults = mutableMapOf<String, Map<String, ContractIdentity>>()
        for ((param, cnames) in decl.genericParamConstraints) {
            if (param !in decl.genericParams) {
                diagnostics.error(
                    Category.Type, decl.span,
                    "约束的 $param 不是 ${decl.name} 的类型参数",
                )
                continue
            }
            val set = mutableSetOf<ContractIdentity>()
            val defined = mutableListOf<String>()
            for (c in cnames) {
                val cs = contractSets[c]
                if (cs == null) {
                    diagnostics.error(Category.Name, decl.span, "未定义的契约 $c(约束)")
                    continue
                }
                set.addAll(cs)
                defined += c
            }
            map[param] = set
            defaults[param] = demandDefaults(defined, set)
        }
        genericFunConstraints[decl.name] = map
        genericFunDefaults[decl.name] = defaults
    }
    // 结构体泛型约束:语法可写,v1 点名(字段无体可消费约束)。
    for (decl in program.decls.filterIsInstance<StructDecl>()) {
        if (decl.genericParamConstraints.isNotEmpty()) {
            diagnostics.error(
                Category.Unimplemented, decl.span,
                "结构体泛型约束随后(v1 约束只在 fun/act)",
            )
        }
    }
}

/**
 * 需求集(由若干约束契约 [providers] 并成)内各函数的方法式默认:唯一身份的名字就是
 * 它;同名多身份只从"该名字的身份集合与并集完全相同"的来源契约接过来——约束组合
 * 没有自己的声明处,改不了默认,要改就定义一个具名契约并在里面写 default 行;
 * 取不到 = 一个都不选。
 */
private fun Check.demandDefaults(
    providers: List<String>,
    demand: Set<ContractIdentity>,
): Map<String, ContractIdentity> {
    val out = mutableMapOf<String, ContractIdentity>()
    demand.groupBy { it.funName }.forEach { (fname, ids) ->
        val set = ids.toSet()
        if (set.size == 1) return@forEach
        val sources = providers
            .filter { collidedNames(it)[fname] == set }
            .mapNotNull { contractDefaults[it]?.get(fname) }
            .toSet()
        if (sources.size == 1) out[fname] = sources.single()
    }
    return out
}

/**
 * 模块别名限定式调用:`alias.f(args…)`——别名 → 目标模块导出面 → 内部名,
 * 重写为具名调用。折返到当前文件的内部名 = 环,点名"名称被屏蔽"。
 */
internal fun Check.moduleQualifiedCall(
    alias: String,
    member: String,
    expr: CallExpr,
    allowImmediate: Boolean,
    expected: SemaType?,
): SemaType {
    val target = fileImport(alias)!!
    val internal = (moduleMember(target, member) as? ModuleMember.Visible)?.internal
    if (internal == null) {
        diagnostics.error(Category.Name, expr.span, moduleAccessMessage(alias, target, member, "函数"))
        expr.args.forEach { expr(it) }
        return SemaType.Error
    }
    if (ownerFileOf(internal) == currentFileKey) {
        diagnostics.error(Category.Name, expr.span, "名称 $member 被屏蔽(循环导入)")
        expr.args.forEach { expr(it) }
        return SemaType.Error
    }
    val sym = functions[internal]
    if (sym !is FunSymbol) {
        diagnostics.error(Category.Name, expr.span, "$alias.$member 不是函数")
        expr.args.forEach { expr(it) }
        return SemaType.Error
    }
    val fieldSpan = (unwrapGroup(expr.callee) as? FieldExpr)?.fieldSpan
    expr.callee = NameExpr(internal, fieldSpan ?: expr.callee.span).also {
        it.symbol = sym
        it.type = sym.type
    }
    return directCall(internal, sym, expr, expr.args, allowImmediate)
}
