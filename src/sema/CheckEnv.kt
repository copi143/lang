package lumos.sema

import lumos.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Diag
import lumos.shared.diag.LintLevel
import lumos.shared.diag.Span
import lumos.standard.ast.*

/**
 * env 隐式环境（docs/language-design.md §env）：
 * - 声明直接依赖 `@env([val|var] t: T)`（叶子声明位，T 必须是值类型且不含身份，
 *   绑定名是隐式参数）；块头 `@env { ... }` 与声明级注解合并；
 * - 间接依赖由本模块的推导 pass 求传递闭包（fixpoint，递归环安全）；
 * - 调用点提供方解析：with 遮蔽栈（内层优先）→ 当前函数自身依赖集；
 * - 穿参在 Desugar 复用 inout 参数的 inout ABI（调用方传槽地址，返回时提交）。
 *
 * 时序：registerDecls 解析声明位 → 体检查记录全部直接调用边（含 with 栈
 * 快照）→ 体检查完毕后 fixpoint 推导 → 回头解析每个记录的调用点的提供方
 * （被调方后检查也能拿到最终依赖集）。身份/值类型判定须等 struct 字段
 * sema 解析完毕，故挂到 checkDecls 之后统一验证。
 */

/** 体检查期间记录的直接调用边：推导 pass 的图与提供方解析的现场。 */
internal class PendingEnvCall(
    val expr: CallExpr,
    val callee: FunSymbol,
    /** null = 顶层常量/def 求值位（无 env 提供能力）。 */
    val caller: FunDecl?,
    /** with 遮蔽栈快照(外层 → 内层序;解析时反向找最近遮蔽)。 */
    val withStack: List<Pair<String, String>>,
    val inLambda: Boolean,
    val span: Span,
    /** 泛型调用:目标模板 decl(合成符号不载 envDeps,依赖集从模板取)。 */
    val genericCallee: FunDecl? = null,
)

/** 待验证的 env 类型值语义：struct 字段 sema 在 checkDecls 才就绪，统一延后。 */
internal data class PendingEnvValueType(
    val span: Span,
    val type: SemaType,
    /** 诊断主语，如 `env 绑定 r 的类型` / `with 遮蔽值的类型`。 */
    val label: String,
    val fileName: String? = null,
)

/** env 类型键：struct 用类型名（与既有槽名一致），其余值类型用规范显示名。 */
internal fun envTypeKey(ty: SemaType): String = when (ty) {
    is SemaType.Struct -> ty.name
    else -> TypeDisplay.type(ty)
}

/** 内建标量/语义类型：语法合法，但作为 env 类型默认报 lint（极易冲突）。 */
private fun isBuiltinEnvType(ty: SemaType): Boolean = when (ty) {
    is SemaType.Bits, is SemaType.PhaseInt, is SemaType.PseudoInt,
    SemaType.Bool, SemaType.Tribool, SemaType.Char, SemaType.Str,
    SemaType.Unit, SemaType.Never -> true
    else -> false
}

private fun Check.reportEnvDiag(diag: Diag, span: Span, file: String?, message: String): Boolean {
    val key = "${diag.code}|${file ?: ""}|$span|$message"
    if (!reportedEnvAnnotationIssues.add(key)) return false
    val level = diagnostics.lintFor(lint, file).levelOf(diag)
    return when (level) {
        LintLevel.Ignore -> false
        LintLevel.Warning -> {
            diagnostics.warning(diag.category, span, message, fileName = file, code = diag.code); true
        }

        LintLevel.Error -> {
            diagnostics.error(diag.category, span, message, fileName = file, code = diag.code); true
        }
    }
}

private fun Check.reportEnvError(category: Category, span: Span, file: String?, message: String) {
    val key = "$category|${file ?: ""}|$span|$message"
    if (!reportedEnvAnnotationIssues.add(key)) return
    diagnostics.error(category, span, message, fileName = file)
}

/** 注册位解析 `@env`：注解形态/位置、类型值域、类型唯一、名碰撞；返回声明位依赖。 */
internal fun Check.parseEnvAnnotation(decl: FunDecl): List<EnvDep> {
    val env = decl.annotations.filter { it.name == "env" }
    if (env.isEmpty()) return emptyList()
    val file = declFiles[decl]
    for (a in env) {
        if (a.hasArgList && a.args.isEmpty() && a.values.isEmpty() && a.named.isEmpty()) {
            reportEnvDiag(
                Diag.EnvEmptyArgs, a.span, file,
                "@env() 是空注解:直接写 @env 或列出绑定（@env(r: RngEnv)）；空括号不提供任何依赖",
            )
        }
        if (a.adjacentEnv) {
            reportEnvDiag(
                Diag.EnvConsecutive, a.span, file,
                "相邻的 @env 注解可直接合并为一条（或放入同一个 @env 块）",
            )
        }
        if (a.values.isNotEmpty() || a.named.isNotEmpty()) {
            reportEnvError(
                Category.Syntax, a.span, file,
                "注解 @env 只接受绑定参数 [val|var] name: Type，不接受值实参或命名实参",
            )
        }
    }
    val at = env.first().span
    when {
        decl.isFfi -> {
            reportEnvError(Category.Type, at, file, "ffi 声明不能带 @env（ABI 固定）")
            return emptyList()
        }

        decl.color == Color.Act -> {
            reportEnvError(
                Category.Type, at, file,
                "act 不能带 @env（env 初值由 act 经 `with XxxEnv#{...} { }` 提供）",
            )
            return emptyList()
        }

        decl.color == Color.Def -> {
            reportEnvError(Category.Type, at, file, "def 不支持 @env（编译期求值无运行期环境）")
            return emptyList()
        }
    }
    val deps = mutableListOf<EnvDep>()
    for (bind in env.flatMap { it.args }) {
        val ty = resolveType(bind.type)
        if (ty is SemaType.Error) continue
        if (ty is SemaType.PhaseInt) {
            reportEnvError(Category.Type, bind.span, file, "env 类型不能是编译期整数（无运行时表示）")
            continue
        }
        if (ty is SemaType.Mark) {
            reportEnvError(Category.Type, bind.span, file, "env 类型不能是 mark（编译期擦除的标记类型）")
            continue
        }
        if (ty is SemaType.Struct && ty.name in genericStructs) {
            reportEnvError(Category.Unimplemented, bind.span, file, "env 类型暂不支持泛型 struct")
            continue
        }
        if (isBuiltinEnvType(ty)) {
            reportEnvDiag(
                Diag.EnvBuiltinType, bind.span, file,
                "env 类型 ${TypeDisplay.type(ty)} 是内建类型,容易与其他同类型 env 用途冲突;" +
                    "建议用专用 struct 包裹（--lint env-builtin-type=ignore 可放行）",
            )
        }
        val simpleTypeName = (bind.type as? NamedType)?.name?.substringAfterLast('.')
        if (simpleTypeName != null && bind.name == simpleTypeName) {
            reportEnvDiag(
                Diag.EnvBindTypeSameName, bind.span, file,
                "env 绑定名 ${bind.name} 与类型名同名:体内值位解析为 env 绑定、类型位解析为类型;" +
                    "建议变量小写、类型大写",
            )
        }
        val key = envTypeKey(ty)
        if (deps.any { it.typeName == key }) {
            reportEnvError(
                Category.Type, bind.span, file,
                "同一 env 类型 $key 重复声明（类型→值注册表每型一槽）",
            )
            continue
        }
        if (decl.params.any { it.name == bind.name } || deps.any { it.bindName == bind.name }) {
            reportEnvError(
                Category.Name, bind.span, file,
                "env 绑定名 ${bind.name} 与参数/其他 env 绑定重名",
            )
            continue
        }
        pendingEnvValueTypes += PendingEnvValueType(bind.span, ty, "env 绑定 ${bind.name} 的类型", file)
        deps += EnvDep(key, bind.name, ty, bind.kind)
    }
    return deps
}

/** checkDecls 之后统一验证 env 类型：必须是值类型、不得拥有身份（含嵌套）。 */
internal fun Check.validateEnvValueTypes() {
    val pending = pendingEnvValueTypes.toList()
    pendingEnvValueTypes.clear()
    for (p in pending) {
        if (p.type is SemaType.Error) continue
        val display = TypeDisplay.type(p.type)
        val analysis = identityAnalysis(p.type)
        val reason = when (analysis.fact) {
            IdentityFact.Free -> continue
            IdentityFact.Contains ->
                "含身份类型（${analysis.path.joinToString(" → ")}）"

            IdentityFact.Unknown ->
                "无法证明不含身份（${analysis.path.joinToString(" → ")}）"
        }
        reportEnvError(
            Category.Type, p.span, p.fileName,
            "${p.label} $display $reason：env 变量必须是值类型、不得拥有身份",
        )
    }
}

/**
 * 依赖推导：deps(f) = declared(f) ∪ ⋃ deps(直接被调方)，fixpoint 至不动点
 * （递归环安全：集合单调增长，类型有限）。推断位 bindName = null，
 * 排序 = 声明位在先（源序），推断位按类型名序（确定性）。
 */
internal fun Check.inferEnvDeps(program: Program) {
    // 只有 fun 接收依赖(act 不能携带隐式参数——入口 ABI 固定,初值必须经
    //  with 提供,这正是 act 入口纪律;ffi/def 在 parseEnvAnnotation 已拒)。
    //  泛型模板参与推导:env 类型一律具体,实例原样继承模板依赖集。
    val decls = program.decls.filterIsInstance<FunDecl>()
        .filter { !it.isFfi && it.color == Color.Fun }
    val byName = decls.associateBy { it.name }
    // 调用边:体检查记录的直接调用(名字 → FunSymbol 名;只关心落在普通函数表里的)。
    //  边携带调用点的 with 遮蔽类型集——被遮蔽的依赖由遮蔽槽吸收,不向调用方传播
    //  (否则"函数内部自己 with 供初值"会无谓强迫其调用方携带依赖)。
    val edges = mutableMapOf<String, MutableList<Pair<String, Set<String>>>>()
    for (p in pendingEnvCalls) {
        val caller = p.caller?.name ?: continue
        val shadowed = p.withStack.mapTo(HashSet()) { it.first }
        edges.getOrPut(caller) { mutableListOf() }
            .add((p.genericCallee?.name ?: p.callee.name) to shadowed)
    }
    val result = decls.associate { it.name to it.envDeps.associateBy { d -> d.typeName }.toMutableMap() }
    var changed = true
    while (changed) {
        changed = false
        for (d in decls) {
            val cur = result.getValue(d.name)
            for ((calleeName, shadowed) in edges[d.name].orEmpty()) {
                byName[calleeName] ?: continue
                for (dep in result.getValue(calleeName).values) {
                    if (dep.typeName in shadowed) continue
                    if (dep.typeName !in cur) {
                        cur[dep.typeName] = EnvDep(dep.typeName, null, dep.sema)
                        changed = true
                    }
                }
            }
        }
    }
    // 写回:声明位保序,推断位按类型名排序;FunDecl 与 FunSymbol 同步。
    for (d in decls) {
        val declared = d.envDeps
        val inferred = result.getValue(d.name).values
            .filter { dep -> declared.none { it.typeName == dep.typeName } }
            .sortedBy { it.typeName }
        d.envDeps = declared + inferred
        (functions[d.name] as? FunSymbol)?.envDeps = d.envDeps
        // 契约实现经身份分派调用,env 线程化暂不支持,在声明位截断。
        if (d.name.contains('.') && d.envDeps.isNotEmpty()) {
            diagnostics.error(Category.Unimplemented, d.span, "契约实现暂不支持 env 依赖")
        }
    }
}

/** 提供方解析：with 遮蔽栈内层优先，随后是当前函数自身依赖集。 */
internal fun Check.envProviderSlot(
    typeName: String,
    withStack: List<Pair<String, String>>,
    caller: FunDecl?,
): String? {
    for ((t, slot) in withStack.asReversed()) {
        if (t == typeName) return slot
    }
    return caller?.envDeps?.firstOrNull { it.typeName == typeName }?.slotName
}

/**
 * 提供方解析的 post-pass（全部体检查完毕、推导收敛后）：为每个记录的
 * env 调用点回填隐式实参；无提供方按语境点名（act 入口/def/lambda）。
 */
internal fun Check.resolveEnvCalls() {
    for (p in pendingEnvCalls) {
        // 泛型调用的合成符号不载 envDeps:依赖集从模板 decl 取(推导已写回)。
        val deps = p.genericCallee?.envDeps ?: p.callee.envDeps
        if (deps.isEmpty()) continue
        if (p.inLambda) {
            diagnostics.error(Category.Unimplemented, p.span, "lambda 暂不支持 env 依赖（捕获是值快照）")
            continue
        }
        val args = mutableListOf<Pair<String, SemaType>>()
        for (dep in deps) {
            val slot = envProviderSlot(dep.typeName, p.withStack, p.caller)
            if (slot == null) {
                val what = "调用需要 env 类型 ${dep.typeName}"
                when {
                    p.caller == null || p.caller.color == Color.Def ->
                        diagnostics.error(Category.Type, p.span, "$what：def/编译期求值不支持 env 依赖")
                    p.caller.color == Color.Act -> diagnostics.error(
                        Category.Type, p.span,
                        if (dep.sema is SemaType.Struct) {
                            "$what：act 入口必须经 `with ${dep.typeName}#{...} { }` 提供初值"
                        } else {
                            "$what：act 入口必须提供初值（当前 with 遮蔽只支持 struct 值）"
                        },
                    )
                    else -> diagnostics.error(
                        Category.Type, p.span,
                        "$what：请为 ${p.caller.name} 标 @env 或经 with 提供",
                    )
                }
            } else {
                args += slot to (dep.sema ?: SemaType.Struct(dep.typeName))
            }
        }
        p.expr.envArgs = args
        // 泛型调用点:合成符号回填依赖集——CoreVerifier 按符号 envDeps 对齐
        // env 尾参(模板调用在单态化前也要过 arity/类型校验)。
        if (p.genericCallee != null) {
            ((p.expr.callee as? NameExpr)?.symbol as? FunSymbol)?.envDeps = deps
        }
    }
    // 函数值位:带 env 依赖的函数不能作为函数值(线程化无法沿值逃逸;
    // 依赖集含推断位,须在推导收敛后判定)。
    for ((sym, span) in pendingEnvFunValues) {
        if (sym.envDeps.isNotEmpty()) {
            diagnostics.error(
                Category.Unimplemented, span,
                "带 env 依赖的函数 ${sym.name} 只能直接调用,不能作为函数值",
            )
        }
    }
}

/** `with RngEnv#{seed = 42} { ... }` 检查：值在外层语境求值,类型必须是 struct
 *  (决定遮蔽的 env 槽);生成帧内唯一遮蔽槽名,压栈后查体(更新不外泄——槽是
 *  块内新局部)。表达式值为块值。env 值类型不得含身份在 checkDecls 后统一验证。 */
internal fun Check.withEnvExpr(stmt: WithEnvExpr): SemaType {
    val ty = expr(stmt.value)
    val struct = ty as? SemaType.Struct
    if (struct == null) {
        if (ty !is SemaType.Error) {
            diagnostics.error(Category.Type, stmt.span, "with 遮蔽值必须是 struct（env 类型→值注册表），得到 $ty")
        }
        return SemaType.Error
    }
    if (struct.name in genericStructs) {
        diagnostics.error(Category.Unimplemented, stmt.span, "env 类型暂不支持泛型 struct")
        return SemaType.Error
    }
    stmt.typeName = struct.name
    val slot = "\$env\$${struct.name}\$${envSlotCounter++}"
    stmt.slotName = slot
    pendingEnvValueTypes += PendingEnvValueType(
        stmt.span,
        struct,
        "with 遮蔽值的类型",
        currentFun?.let { declFiles[it] },
    )
    envWithStack.addLast(struct.name to slot)
    val bodyTy = blockValue(stmt.body)
    envWithStack.removeLast()
    return bodyTy
}
