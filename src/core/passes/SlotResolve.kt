package lumos.core.passes

import lumos.ast.BindKind
import lumos.ast.LocalSymbol
import lumos.ast.ParamSymbol
import lumos.ast.SemaType
import lumos.ast.Symbol
import lumos.ast.core.*

/**
 * 绑定身份解析(SlotResolve):给每个**值绑定**(bind/参数/lambda 形参)发
 * 函数内唯一的 slotId,并把全部名字使用点(CoreNameExpr/CoreNameLValue/
 * CoreCapture)解析到其绑定的 id。
 *
 * 为什么需要它:Core IR 的使用点是名字引用,而名字会被**影子绑定**复用
 * (同名不同槽)。按名字键的事实表(LastUse 的 useIds 是自己一套、Region
 * 逃逸分析原来按名字、CoreToLow 的 slots/movedSlots 也按名字)因此分不清
 * 内外层绑定——影子泄漏/误报、块出口恢复补丁、穿透写污染不对称,都源于
 * 此。槽身份让每个绑定是独立实体,影子绑定天然分离,不需要名字层的补丁。
 *
 * 契约(program.slotsResolved = true 后,CoreVerifier `core-slot-resolution`
 * 不变量):
 * - 每个值绑定(bind/param/lambda 形参)有非空 slotId,函数内唯一;
 * - 每个 LocalSymbol/ParamSymbol 的使用点解析到**词法可见**的绑定 id;
 * - 非值名字(函数/内建/常量/变体构造名)slotId = null;
 * - lambda 捕获解析到**外层**绑定(只读快照;体内引用经词法作用域解析到
 *   同一 id,事实继承与捕获位逃逸查问都用它)。
 *
 * 管线位:Versionize 之后(trusted 副本的 bind 也要解析)、CoreLastUse 之前
 * (LastUse 从此复用本解析,不再自建 luScopes/useIds)。
 */
class SlotResolve(private val program: CoreProgram) {

    fun lower(): CoreProgram {
        program.functions.forEach(::resolveFunction)
        return program.copy(slotsResolved = true)
    }

    /** 每个函数的解析上下文(词法作用域栈 + id 分配器)。 */
    private inner class FunScope {
        val scopes = CoreScopes<Int>()
        var nextId = 0
        var phantomSeq = 0
        /** 函数形参名 → 参数槽 id:ParamSymbol 使用点始终指形参,不被同名局部遮蔽。 */
        val paramSlots = HashMap<String, Int>()

        fun define(name: String): Int {
            val id = nextId++
            scopes.define(name, id)
            return id
        }

        fun defineParam(name: String): Int {
            val id = define(name)
            paramSlots[name] = id
            return id
        }

        /** 值名字解析;非值名字(函数/内建/常量/变体)返回 null。 */
        fun resolve(name: String, symbol: Symbol?): Int? {
            if (symbol !is LocalSymbol && symbol !is ParamSymbol) return null
            // mark 参数是能力约束参数,运行时已被 Monomorphize 擦除(Monomorphize
            // 在边界处擦除),无运行时槽——按非值名字处理。
            if (symbol is ParamSymbol && symbol.type is SemaType.Mark) return null
            // 形参引用按符号身份解析到参数槽:函数体内同名局部绑定(Z.val 或
            // lambda 形参)会遮蔽词法查找,但 ensures 等签名语境对形参的引用
            // 仍带 ParamSymbol,不能落到同名局部槽。
            if (symbol is ParamSymbol) {
                paramSlots[name]?.let { return it }
            }
            val found = scopes.lookup(name)
            if (found != null) return found
            // LowerCatch 把"绑定值是 fail"的 bind 整条替换成 fail exit——绑定
            // 消失,而 ANF 临时(__anf$,类型 Never)的使用点留在其后(该点不可达:
            // 执行已在 fail exit 发散)。此类使用发**幻影 id**(负数,与正常
            // id 命名空间分离),事实为空(不可达值不可观测);其余未解析一律
            // 硬错——那意味着作用域纪律真出了漏洞。
            if (symbol?.type is SemaType.Never) return phantom(name)
            error(
                "SlotResolve: 值名字 $name 无可见绑定(symbol=$symbol,作用域深度=${scopes.depth})",
            )
        }

        /** 幻影 id(不可达使用点):负数,按函数内分配序唯一。 */
        fun phantom(name: String): Int {
            val id = -1 - phantomSeq++
            return id
        }

        fun<T> scoped(body: () -> T): T = scopes.scoped(body)
    }

    private fun resolveFunction(fn: CoreFunction) {
        val fs = FunScope()
        // 函数根作用域:参数先入(形参名字与体内绑定同一命名空间)。
        fs.scopes.push()
        try {
            fn.params.forEach { p ->
                p.slotId = fs.defineParam(p.name)
            }
            resolveBlock(fn.body, fs)
        } finally {
            fs.scopes.pop()
        }
    }

    private fun resolveBlock(block: CoreBlock, fs: FunScope) {
        block.stmts.forEach { resolveStmt(it, fs) }
    }

    private fun resolveStmt(stmt: CoreStmt, fs: FunScope) {
        when (stmt) {
            is CoreBindStmt -> {
                resolveExpr(stmt.value, fs)
                // 值先求值再定义(绑定在使用之后可见)。
                stmt.slotId = fs.define(stmt.name)
            }

            is CoreAssignStmt -> {
                resolveLValue(stmt.target, fs)
                resolveExpr(stmt.value, fs)
            }

            is CoreMultiBranch -> {
                for (b in stmt.branches) {
                    resolveExpr(b.cond, fs)
                    fs.scoped { resolveBlock(b.block, fs) }
                }
                stmt.elseBlock?.let { fs.scoped { resolveBlock(it, fs) } }
            }

            is CoreWhileStmt -> {
                resolveExpr(stmt.cond, fs)
                fs.scoped { resolveBlock(stmt.body, fs) }
                stmt.step?.let { fs.scoped { resolveBlock(it, fs) } }
            }

            is CoreForStmt -> {
                resolveExpr(stmt.start, fs)
                stmt.end?.let { resolveExpr(it, fs) }
                // 循环变量遮蔽同名外层绑定(LowerFor 通常已将其消解为 bind,
                // 此处防御性分配身份)。
                fs.scoped {
                    stmt.loopVarSlotId = fs.define(stmt.name)
                    resolveBlock(stmt.body, fs)
                }
            }

            is CoreScopeStmt -> fs.scoped { resolveBlock(stmt.block, fs) }

            is CoreExprStmt -> resolveExpr(stmt.expr, fs)

            is CoreExitStmt -> stmt.value?.let { resolveExpr(it, fs) }

            is CoreBreakStmt, is CoreContinueStmt -> Unit
        }
    }

    private fun resolveLValue(lv: CoreLValue, fs: FunScope) {
        when (lv) {
            is CoreNameLValue -> lv.slotId = fs.resolve(lv.name, lv.symbol)
            is CoreFieldLValue -> resolveLValue(lv.receiver, fs)
            is CoreIndexLValue -> {
                resolveLValue(lv.receiver, fs)
                resolveExpr(lv.index, fs)
            }
            is CoreDerefLValue -> resolveExpr(lv.expr, fs)
        }
    }

    private fun resolveExpr(expr: CoreExpr, fs: FunScope) {
        when (expr) {
            is CoreNameExpr -> expr.slotId = fs.resolve(expr.name, expr.symbol)
            is CoreFnAddrExpr, is CoreTrapExpr -> Unit // 非值名字(函数符号),无绑定身份

            is CoreTagExpr -> resolveExpr(expr.value, fs)
            is CorePayloadExpr -> resolveExpr(expr.value, fs)
            is CoreUnaryMinus -> resolveExpr(expr.inner, fs)
            is CoreMutNewExpr -> resolveExpr(expr.value, fs)
            is CoreCastExpr -> {
                resolveExpr(expr.inner, fs)
                expr.dynBound?.let { resolveExpr(it, fs) }
            }

            is CoreMapLit -> expr.entries.forEach { (k, v) ->
                resolveExpr(k, fs)
                resolveExpr(v, fs)
            }

            is CoreBinaryExpr -> {
                resolveExpr(expr.left, fs)
                resolveExpr(expr.right, fs)
            }

            is CoreIndexExpr -> {
                resolveExpr(expr.receiver, fs)
                resolveExpr(expr.index, fs)
            }

            is CoreFieldExpr -> resolveExpr(expr.receiver, fs)
            is CoreDerefExpr -> resolveExpr(expr.receiver, fs)

            is CoreCallExpr -> {
                resolveExpr(expr.callee, fs)
                expr.args.forEach { resolveExpr(it, fs) }
            }

            is CoreDispatchCall -> expr.args.forEach { resolveExpr(it, fs) }

            is CoreNewExpr -> expr.fields.forEach { (_, v) -> resolveExpr(v, fs) }

            is CoreArrayLit -> expr.elements.forEach { resolveExpr(it, fs) }

            is CoreResultExpr -> expr.args.forEach { resolveExpr(it, fs) }

            is CoreCatchExpr -> {
                resolveExpr(expr.left, fs)
                // errBind 在右支可见(catch `or` 的错误绑定)。
                fs.scoped {
                    expr.errBindSlotId = expr.errBind?.let { fs.define(it) }
                    resolveExpr(expr.right, fs)
                }
            }

            is CoreFailExpr -> expr.value?.let { resolveExpr(it, fs) }

            is CoreIfExpr -> {
                resolveExpr(expr.cond, fs)
                fs.scoped { resolveBlock(expr.thenBlock, fs) }
                expr.elseBlock?.let { fs.scoped { resolveBlock(it, fs) } }
            }

            is CoreMatchExpr -> {
                resolveExpr(expr.scrutinee, fs)
                for (arm in expr.arms) {
                    arm.guard?.let { resolveExpr(it, fs) }
                    fs.scoped { resolveExpr(arm.result, fs) }
                }
            }

            is CoreBlockExpr -> fs.scoped { resolveBlock(expr.block, fs) }

            is CoreLambdaExpr -> resolveLambda(expr, fs)

            is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit,
            is CoreBoolLit, is CoreTriboolLit, is CoreZeroExpr -> Unit
        }
    }

    /**
     * lambda 体独立作用域:形参发新身份;捕获名解析到**外层**绑定并在体内
     * 遮蔽同名外层名(词法上体内引用经内层条目落到同一外层 id——事实继承
     * 与 CoreToLow 的槽保存/恢复都按这个模型工作)。
     */
    private fun resolveLambda(lambda: CoreLambdaExpr, fs: FunScope) {
        fs.scoped {
            lambda.lambdaParamSlotIds = lambda.params.map { (pname, _) -> fs.define(pname) }
            for (cap in lambda.captures) {
                // 捕获是外层词法绑定:直接查词法作用域,不能伪造 ParamSymbol
                // 走 paramSlots(否则同名局部/外层 lambda 形参会被误解析到函数形参槽)。
                cap.slotId = fs.scopes.lookup(cap.name)
                    ?: error("SlotResolve: lambda 捕获 ${cap.name} 无可见外层绑定")
                // 体内对捕获名的引用落到外层 id(与 CoreCapture.slotId 同一实体)。
                fs.scopes.define(cap.name, cap.slotId!!)
            }
            resolveBlock(lambda.body, fs)
            lambda.tailExpr?.let { resolveExpr(it, fs) }
        }
    }

    private fun dumpBlock(b: CoreBlock): String =
        b.stmts.joinToString("\n") { stmt ->
            val self = "${stmt::class.simpleName} ${when (stmt) {
                is CoreBindStmt -> "bind ${stmt.name} = ${stmt.value::class.simpleName}"
                is CoreAssignStmt -> "assign"
                is CoreExitStmt -> "exit value=${stmt.value?.let { it::class.simpleName }}"
                is CoreMultiBranch -> "branch(${stmt.branches.size})"
                is CoreWhileStmt -> "while"
                is CoreScopeStmt -> "scope"
                is CoreExprStmt -> "expr ${stmt.expr::class.simpleName}"
                else -> stmt::class.simpleName ?: "?"
            }}"
            val inner = when (stmt) {
                is CoreBindStmt -> dumpExpr(stmt.value)
                is CoreExitStmt -> stmt.value?.let { dumpExpr(it) } ?: ""
                is CoreExprStmt -> dumpExpr(stmt.expr)
                is CoreScopeStmt -> dumpBlock(stmt.block)
                else -> ""
            }
            "  $self${if (inner.isNotEmpty()) "\n${inner.prependIndent("    ")}" else ""}"
        }

    private fun dumpExpr(e: CoreExpr): String = when (e) {
        is CoreNameExpr -> "name ${e.name}(${e.symbol?.let { it::class.simpleName }})"
        is CoreFailExpr -> "fail(${e.value?.let { dumpExpr(it) } ?: ""})"
        is CoreStringLit -> "str"
        else -> e::class.simpleName ?: "?"
    }
}
