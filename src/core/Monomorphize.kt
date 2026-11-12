package lumos.core

import lumos.ast.BindKind
import lumos.ast.LocalSymbol
import lumos.ast.ParamSymbol
import lumos.ast.SemaType
import lumos.ast.core.CoreAssignStmt
import lumos.ast.core.CoreDispatchCall
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBinaryExpr
import lumos.ast.core.CoreArrayLit
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBlockExpr
import lumos.ast.core.CoreBoolLit
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreCastExpr
import lumos.ast.core.CoreCatchExpr
import lumos.ast.core.CoreCharLit
import lumos.ast.core.CoreDerefLValue
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreFailExpr
import lumos.ast.core.CoreFieldExpr
import lumos.ast.core.CoreFieldLValue
import lumos.ast.core.CoreFloatLit
import lumos.ast.core.CoreFrame
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIfExpr
import lumos.ast.core.CoreIndexExpr
import lumos.ast.core.CoreIndexLValue
import lumos.ast.core.CoreIntLit
import lumos.ast.core.CoreLambdaExpr
import lumos.ast.core.CoreLValue
import lumos.ast.core.CoreMatchArm
import lumos.ast.core.CoreMatchExpr
import lumos.ast.core.CoreMultiBranch
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNameLValue
import lumos.ast.core.CoreNewExpr
import lumos.ast.core.CorePayloadExpr
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreResultExpr
import lumos.ast.core.CoreScopeStmt
import lumos.ast.core.CoreStmt
import lumos.ast.core.CoreStringLit
import lumos.ast.core.CoreTagExpr
import lumos.ast.core.CoreUnaryMinus
import lumos.ast.core.CoreWhileStmt
import lumos.ast.core.CoreZeroExpr
import lumos.diag.Category
import lumos.diag.CompileError
import lumos.diag.Span
import lumos.sema.TypeDisplay
import lumos.sema.instantiationDomain
import lumos.sema.mangleGeneric
import lumos.sema.substituteVars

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
    private val implTable: Map<lumos.ast.ContractIdentity, Map<SemaType, lumos.ast.FunSymbol>> = emptyMap(),
) {
    private val templates = program.functions.filter { it.genericParams.isNotEmpty() }
        .associateBy { it.name }
    private val generated = LinkedHashMap<String, CoreFunction>()
    private var nextFrameId = (program.functions.maxOfOrNull { it.frameId } ?: 0) + 1 +
        program.functions.sumOf { countLambdaFrames(it.body) }

    fun lower(): CoreProgram {
        // 展开：从具体函数出发，工作列到不动点。
        val queue = ArrayDeque<Pair<CoreFunction, Boolean>>()
        program.functions.filter { it.genericParams.isEmpty() }.forEach { queue.add(it to false) }
        while (queue.isNotEmpty()) {
            val (fn, isCopy) = queue.removeFirst()
            val rewritten = rewriteFun(fn, queue)
            if (isCopy) generated[rewritten.name] = rewritten else replaceOriginal(rewritten)
        }
        val kept = originals.values.toList()
        return program.copy(functions = kept + generated.values.toList())
    }

    // ---------- 原函数替换 ----------

    private val originals = LinkedHashMap<String, CoreFunction>()

    private fun replaceOriginal(fn: CoreFunction) {
        originals[fn.name] = fn
    }

    // ---------- 函数体改写(调用点重指 + 发现新实例) ----------

    private fun rewriteFun(fn: CoreFunction, queue: ArrayDeque<Pair<CoreFunction, Boolean>>): CoreFunction {
        // 具体函数只改写调用点;帧号恒等(模板帧号才需要换新)。
        val ctx = Inst(mutableMapOf(), fn.name, remapFrames = false)
        val body = ctx.block(fn.body)
        return fn.copy(body = body)
    }

    /** 实例化模板:typeMap = 参数名 → 域归约类型。 */
    private fun instantiate(template: CoreFunction, domains: List<SemaType>): CoreFunction {
        val mangled = mangleGeneric(template.name, domains)
        if (mangled in generated) return generated.getValue(mangled)
        val typeMap = template.genericParams.zip(domains).toMap()
        val frame = CoreFrame.Function(nextFrameId++)
        val ctx = Inst(typeMap, mangled)
        // 模板自身的函数帧 → 实例的新帧(return/fail 的目标在体内以 frameId 引用)。
        ctx.seedFrame(template.frameId, frame.frameId)
        val params = template.params.map { p ->
            lumos.ast.core.CoreParam(p.name, substituteVars(p.type, typeMap), p.kind)
        }
        val fn = template.copy(
            name = mangled,
            params = params,
            retType = template.retType?.let { substituteVars(it, typeMap) },
            body = ctx.block(template.body),
            frameId = frame.frameId,
            genericParams = emptyList(),
        )
        generated[mangled] = fn
        return fn
    }

    private fun countLambdaFrames(b: CoreBlock): Int {
        var n = 0
        object : CoreWalk() {
            override fun walkExpr(e: CoreExpr) {
                if (e is CoreLambdaExpr) n++
                super.walkExpr(e)
            }
        }.walkBlock(b)
        return n
    }

    // ---------- 深拷贝 + 替换 ----------

    private inner class Inst(
        private val typeMap: Map<String, SemaType>,
        private val selfName: String,
        private val remapFrames: Boolean = true,
    ) {
        private val frameMap = HashMap<Int, Int>()

        fun seedFrame(old: Int, new: Int) {
            frameMap[old] = new
        }

        private fun newLambdaFrame(old: Int): Int =
            if (remapFrames) frameMap.getOrPut(old) { nextFrameId++ } else old

        fun subst(t: SemaType?): SemaType? = t?.let { substituteVars(it, typeMap) }

        fun block(b: CoreBlock): CoreBlock = CoreBlock(b.stmts.map(::stmt), b.span)

        private fun stmt(s: CoreStmt): CoreStmt = when (s) {
            is CoreBindStmt -> CoreBindStmt(s.kind, s.name, expr(s.value), s.span, s.owned)
            is CoreAssignStmt -> CoreAssignStmt(lvalue(s.target), expr(s.value), s.span)
            is CoreExprStmt -> CoreExprStmt(expr(s.expr), s.span)
            is CoreScopeStmt -> CoreScopeStmt(block(s.block), s.span)
            is CoreWhileStmt -> CoreWhileStmt(expr(s.cond), block(s.body), s.span, s.step?.let(::block), s.label)
            is CoreExitStmt -> CoreExitStmt(
                when (val t = s.target) {
                    is CoreFrame.Function ->
                        if (remapFrames) CoreFrame.Function(frameMap.getOrPut(t.frameId) { nextFrameId++ }) else t

                    else -> t
                },
                s.effect,
                s.value?.let(::expr),
                s.span,
            )

            is CoreMultiBranch -> CoreMultiBranch(
                s.branches.map { lumos.ast.core.CoreBranch(expr(it.cond), block(it.block), it.span) },
                s.elseBlock?.let(::block),
                s.span,
            )

            else -> s
        }

        private fun lvalue(lv: CoreLValue): CoreLValue = when (lv) {
            is CoreNameLValue -> CoreNameLValue(lv.name, lv.symbol?.let(::symbol), lv.span)
            is CoreFieldLValue -> CoreFieldLValue(lvalue(lv.receiver), lv.field, lv.span)
            is CoreIndexLValue -> CoreIndexLValue(lvalue(lv.receiver), expr(lv.index), lv.span)
            is CoreDerefLValue -> CoreDerefLValue(expr(lv.expr), lv.span)
            else -> lv
        }

        private fun symbol(sym: lumos.ast.Symbol): lumos.ast.Symbol = when (sym) {
            is LocalSymbol -> {
                val t = subst(sym.type) ?: sym.type
                if (t === sym.type) sym else LocalSymbol(sym.name, t, sym.kind, sym.declSpan, sym.declFile)
            }

            is ParamSymbol -> {
                val t = subst(sym.type) ?: sym.type
                if (t === sym.type) sym else ParamSymbol(sym.name, t, sym.kind, sym.declSpan, sym.declFile)
            }

            else -> sym
        }

        fun expr(e: CoreExpr): CoreExpr = when (e) {
            is CoreIntLit -> {
                val t = subst(e.type)
                if (t is SemaType.Bits && t.arith != lumos.ast.NumArith.Float) {
                    if (!lumos.sema.fitsBigIntInBits(e.value, t)) throw CompileError(
                        listOf(
                            lumos.diag.Diagnostic(
                                e.span,
                                "实例化 ${selfName}:字面量 ${e.value} 超出 ${TypeDisplay.type(t)} 值域",
                                lumos.diag.Severity.Error,
                                Category.Type,
                            )
                        )
                    )
                }
                CoreIntLit(e.value, e.tag, t ?: e.type, e.span)
            }

            is CoreFloatLit -> CoreFloatLit(e.value, e.tag, subst(e.type) ?: e.type, e.span)
            is CoreBoolLit -> e
            is CoreCharLit -> e
            is CoreStringLit -> e
            is CoreZeroExpr -> CoreZeroExpr(subst(e.type) ?: e.type, e.span)
            is CoreNameExpr -> CoreNameExpr(e.name, e.symbol?.let(::symbol), subst(e.type) ?: e.type, e.move, e.span)
            is CoreUnaryMinus -> CoreUnaryMinus(expr(e.inner), subst(e.type) ?: e.type, e.span)
            is CoreBinaryExpr -> CoreBinaryExpr(e.op, expr(e.left), expr(e.right), subst(e.type) ?: e.type, e.span)
            is CoreCastExpr -> CoreCastExpr(expr(e.inner), e.kind, e.fallible, subst(e.type) ?: e.type, e.span)
            is CoreFieldExpr -> CoreFieldExpr(expr(e.receiver), e.field, subst(e.type) ?: e.type, e.span)
            is CoreIndexExpr -> CoreIndexExpr(expr(e.receiver), expr(e.index), subst(e.type) ?: e.type, e.span)
            is CoreDispatchCall -> {
                // 身份分派 → 具体实现调用:定位位(首个 Self 参数;构造形态按返回)
                // 实参此刻已替换为具体类型,查实现名录得修饰名函数。
                val args = e.args.map { expr(it) }
                val selfIdx = e.identity.params.indexOfFirst { it == SemaType.Self }
                val ownerTy = if (selfIdx >= 0) args.getOrNull(selfIdx)?.type else subst(e.type) ?: e.type
                val impl = ownerTy?.let { implTable[e.identity]?.get(it) }
                    ?: throw CompileError(
                        listOf(
                            lumos.diag.Diagnostic(
                                e.span, "实例化失败:${ownerTy ?: "？"} 未实现 ${e.identity}(实现集 ⊇ 需求集 应已在 Check 判定)",
                                lumos.diag.Severity.Error, lumos.diag.Category.Type,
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
                val calleeName = (e.callee as? CoreNameExpr)?.name
                val template = templates[calleeName]
                // 具体调用带 instantiation 标记;模板体的嵌套调用没有标记——
                // 实参类型此刻已完成替换,按位置推导 Var 形参的域。
                val inst = e.instantiation
                    ?: template?.let { t ->
                        val substArgs = e.args.map { a -> substituteVars(a.type, typeMap) ?: a.type }
                        if (t.params.size == substArgs.size &&
                            t.params.zip(substArgs).all { (p, a) -> p.type is SemaType.Var || p.type == a }
                        ) {
                            // 约束参数豁免域归约(保持具体类型):身份分派在实例体内
                            // 按定位实参解析实现,AnyObj 共享体会丢失分派信息。
                            t.params.map { p ->
                                val idx = t.params.indexOf(p)
                                (p.type as? SemaType.Var)
                                    ?.takeIf { it.name !in t.genericConstraints }
                                    ?.let { instantiationDomain(substArgs[idx]) }
                                    ?: (p.type as? SemaType.Var)?.let { substArgs[idx] }
                                    ?: instantiationDomain(p.type)
                            }
                        } else null
                    }
                if (inst != null && template != null) {
                    run {
                        val domains = inst
                        val generated = instantiate(template, domains)
                        // 指向实例体的函数引用:借用 FunSymbol 形态承载签名(CoreCheck 要求名字有符号)。
                        val orig = e.callee as CoreNameExpr
                        val sym = orig.symbol
                        val callSym = if (sym is lumos.ast.FunSymbol) {
                            lumos.ast.FunSymbol(generated.name, sym.type, sym.color, sym.paramKinds, sym.declSpan, sym.declFile)
                        } else {
                            // 符号缺失(泛型 callee 常态):以实参/返回构造函数符号。
                            lumos.ast.FunSymbol(
                                generated.name,
                                SemaType.Fun(e.args.map { subst(it.type) ?: it.type }, subst(e.type) ?: e.type, generated.color),
                                generated.color,
                            )
                        }
                        val callee = CoreNameExpr(generated.name, callSym, callSym.type, false, e.callee.span)
                        return CoreCallExpr(callee, e.args.map(::expr), subst(e.type) ?: e.type, e.span)
                    }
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
            is CoreResultExpr -> CoreResultExpr(e.qualifier, e.variant, e.args.map(::expr), subst(e.type) ?: e.type, e.span)
            is CoreMatchExpr -> CoreMatchExpr(
                expr(e.scrutinee),
                e.arms.map { CoreMatchArm(it.pattern, expr(it.result), it.span) },
                subst(e.type) ?: e.type,
                e.span,
            )

            is CoreCatchExpr -> CoreCatchExpr(expr(e.left), expr(e.right), subst(e.type) ?: e.type, e.span, e.errBind)
            is CoreIfExpr -> CoreIfExpr(expr(e.cond), block(e.thenBlock), e.elseBlock?.let(::block), subst(e.type) ?: e.type, e.span)
            is CoreBlockExpr -> CoreBlockExpr(block(e.block), subst(e.type) ?: e.type, e.span)
            is CoreFailExpr -> CoreFailExpr(e.value?.let(::expr), e.target, subst(e.type) ?: e.type, e.span)
            is CoreLambdaExpr -> CoreLambdaExpr(
                e.params.map { (n, t) -> n to (subst(t) ?: t) },
                block(e.body),
                e.tailExpr?.let(::expr),
                subst(e.type) ?: e.type,
                e.span,
                newLambdaFrame(e.frameId),
                subst(e.inferredRetType) ?: e.inferredRetType,
                e.inferredColor,
                (subst(e.inferredFunType) ?: e.inferredFunType) as SemaType.Fun?,
                e.captures.map { lumos.ast.core.CoreCapture(it.name, subst(it.type) ?: it.type, it.mode, it.span) },
                e.exitTarget,
                e.hasNonLocalExit,
                e.inlinePolicy,
                e.label,
            )

            is CoreTagExpr -> CoreTagExpr(expr(e.value), subst(e.type) ?: e.type, e.span)
            is CorePayloadExpr -> CorePayloadExpr(expr(e.value), e.ok, subst(e.type) ?: e.type, e.span)
            else -> e
        }
    }
}
