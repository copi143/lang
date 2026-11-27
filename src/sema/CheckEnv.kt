package lumos.sema

import lumos.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import lumos.standard.ast.*

/**
 * env 隐式环境（docs/language-design.md §env）：
 * - 声明直接依赖 `@env(t: T)`（叶子声明位，T 必须是 struct，绑定名是隐式可变参数）；
 * - 间接依赖由本模块的推导 pass 求传递闭包（fixpoint，递归环安全）；
 * - 调用点提供方解析：with 遮蔽栈（内层优先）→ 当前函数自身依赖集；
 * - 穿参在 Desugar 复用 var 参数的 inout ABI（调用方传槽地址，返回时提交）。
 *
 * 时序：registerDecls 解析声明位 → 体检查记录全部直接调用边（含 with 栈
 * 快照）→ 体检查完毕后 fixpoint 推导 → 回头解析每个记录的调用点的提供方
 * （被调方后检查也能拿到最终依赖集）。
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
)

/** 注册位解析 `@env`：位置合法性、struct 类型、类型唯一、名碰撞。返回声明位依赖。 */
internal fun Check.parseEnvAnnotation(decl: FunDecl): List<EnvDep> {
    val env = decl.annotations.filter { it.name == "env" }
    if (env.isEmpty()) return emptyList()
    val at = env.first().span
    when {
        decl.isFfi -> diagnostics.error(Category.Type, at, "ffi 声明不能带 @env（ABI 固定）")
        decl.color == Color.Act -> diagnostics.error(
            Category.Type, at,
            "act 不能带 @env（env 初值由 act 经 `with XxxEnv(...) { }` 提供）",
        )

        decl.color == Color.Def -> diagnostics.error(Category.Type, at, "def 不支持 @env（编译期求值无运行期环境）")
        decl.genericParams.isNotEmpty() ->
            diagnostics.error(Category.Unimplemented, at, "泛型函数暂不支持 @env")
    }
    val deps = mutableListOf<EnvDep>()
    for (bind in env.flatMap { it.args }) {
        val ty = resolveType(bind.type)
        if (ty !is SemaType.Struct) {
            diagnostics.error(Category.Type, bind.span, "env 类型必须是 struct（类型→值注册表），得到 $ty")
            continue
        }
        if (ty.name in genericStructs) {
            diagnostics.error(Category.Unimplemented, bind.span, "env 类型暂不支持泛型 struct")
            continue
        }
        if (deps.any { it.typeName == ty.name }) {
            diagnostics.error(Category.Type, bind.span, "同一 env 类型 ${ty.name} 重复声明（类型→值注册表每型一槽）")
            continue
        }
        if (decl.params.any { it.name == bind.name } || deps.any { it.bindName == bind.name }) {
            diagnostics.error(Category.Name, bind.span, "env 绑定名 ${bind.name} 与参数/其他 env 绑定重名")
            continue
        }
        deps += EnvDep(ty.name, bind.name, ty)
    }
    return deps
}

/**
 * 依赖推导：deps(f) = declared(f) ∪ ⋃ deps(直接被调方)，fixpoint 至不动点
 * （递归环安全：集合单调增长，类型有限）。推断位 bindName = null，
 * 排序 = 声明位在先（源序），推断位按类型名序（确定性）。
 */
internal fun Check.inferEnvDeps(program: Program) {
    // 只有 fun 接收依赖(act 不能携带隐式参数——入口 ABI 固定,初值必须经
    //  with 提供,这正是 act 入口纪律;ffi/def 在 parseEnvAnnotation 已拒)。
    val decls = program.decls.filterIsInstance<FunDecl>()
        .filter { it.genericParams.isEmpty() && !it.isFfi && it.color == Color.Fun }
    val byName = decls.associateBy { it.name }
    // 调用边:体检查记录的直接调用(名字 → FunSymbol 名;只关心落在普通函数表里的)。
    val edges = mutableMapOf<String, MutableSet<String>>()
    for (p in pendingEnvCalls) {
        val caller = p.caller?.name ?: continue
        edges.getOrPut(caller) { mutableSetOf() }.add(p.callee.name)
    }
    val result = decls.associate { it.name to it.envDeps.associateBy { d -> d.typeName }.toMutableMap() }
    var changed = true
    while (changed) {
        changed = false
        for (d in decls) {
            val cur = result.getValue(d.name)
            for (calleeName in edges[d.name].orEmpty()) {
                val calleeDecl = byName[calleeName] ?: continue
                for (dep in result[calleeName]?.values ?: calleeDecl.envDeps) {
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
 * env 调用点回填隐式实参；无提供方按语境点名（act 入口/def/lambda/泛型）。
 */
internal fun Check.resolveEnvCalls() {
    for (p in pendingEnvCalls) {
        val deps = p.callee.envDeps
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
                        "$what：act 入口必须经 `with ${dep.typeName}(...) { }` 提供初值",
                    )
                    else -> diagnostics.error(
                        Category.Type, p.span,
                        "$what：请为 ${p.caller.name} 标 @env 或经 with 提供（泛型函数暂不支持 env 依赖）",
                    )
                }
            } else {
                args += slot to (dep.sema ?: SemaType.Struct(dep.typeName))
            }
        }
        p.expr.envArgs = args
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

/** `with XxxEnv(seed = 42) { ... }` 检查：struct 类型、字段存在且类型匹配、
 *  生成帧内唯一遮蔽槽名,压栈后查体(更新不外泄——槽是块内新局部)。 */
internal fun Check.withEnvStmt(stmt: WithEnvStmt) {
    val struct = structs[stmt.typeName]
    if (struct == null) {
        diagnostics.error(Category.Name, stmt.span, "env 遮蔽目标必须是已声明的 struct：${stmt.typeName}")
        return
    }
    if (stmt.typeName in genericStructs) {
        diagnostics.error(Category.Unimplemented, stmt.span, "env 类型暂不支持泛型 struct")
        return
    }
    val fields = struct.fields
    for (init in stmt.inits) {
        val f = fields.firstOrNull { it.name == init.name }
        if (f == null) {
            diagnostics.error(Category.Name, init.span, "${stmt.typeName} 没有字段 ${init.name}")
            continue
        }
        if (stmt.inits.count { it.name == init.name } > 1) {
            diagnostics.error(Category.Syntax, init.span, "字段 ${init.name} 重复初始化")
            continue
        }
        val actual = expr(init.expr, expected = f.sema)
        expect(init.expr.span, f.sema ?: SemaType.Error, actual)
    }
    // 未初始化字段的零值填充目前只支持标量(对象字段零值语义未定)。
    for (f in fields) {
        if (stmt.inits.none { it.name == f.name }) {
            val t = f.sema
            if (t !is SemaType.Bits && t != SemaType.Bool && t != SemaType.Char) {
                diagnostics.error(
                    Category.Unimplemented, stmt.span,
                    "env 遮蔽的未初始化字段只支持标量零值：${f.name} 需要显式初值",
                )
            }
        }
    }
    val slot = "\$env\$${stmt.typeName}\$${envSlotCounter++}"
    stmt.slotName = slot
    envWithStack.addLast(stmt.typeName to slot)
    block(stmt.body)
    envWithStack.removeLast()
}
