package lumos.standard.lowering

import lumos.ast.*
import lumos.ast.core.*
import lumos.core.passes.CoreRewrite
import lumos.shared.num.FloatLiteral
import lumos.shared.num.IeeeFormat
import lumos.shared.num.IeeeValue
import lumos.sema.TypeDisplay
import lumos.core.passes.CoreWalk
import lumos.shared.diag.Span
import lumos.standard.ast.BoolLit
import lumos.standard.ast.TriboolLit
import java.math.BigInteger

/**
 * Core 层编译期求值（def 的完整实现）。
 *
 * 位置在 Desugar 之后、LowerFor/LowerIf 等结构下降之前：糖已脱（`~`、数组
 * 字面量等已是 Core 形态），而 If/Match 等结构还在原位，比展开后的多块形式
 * 好解释。
 *
 * 做两件事：
 *  - def 函数的调用点（实参全部可求值）解释执行，替换为结果字面量；
 *  - def 常量（Desugar 合成的 `def.const.<名>` 零参函数）的引用点同样替换。
 *
 * 解释器只走标量值（整/浮/bool/char）：def 的纯度（只接受 val 参数、只调用
 * def、无 act 副作用）由 Check 保证，所有权机制完全不参与。任何求值障碍
 * （除零、移位越界、递归过深、暂不支持的节点）都收集为 [EvalFailure]，
 * 由 Compiler 统一转为诊断——失败即中止，不产生部分折叠。
 */
class CoreEval(private val program: CoreProgram) {

    fun evaluate(): Pair<CoreProgram, List<EvalFailure>> {
        val failures = linkedSetOf<EvalFailure>()
        // prelude 直连函数(@runtime(%%path) 的纯 Lumos 实现)视同 def 域可求值——
        // Check 的效果豁免与之配对;用户 shadow 的同名函数被 Check 拦,不会到达这里。
        val defFns = program.functions
            .filter { it.color == Color.Def || it.name in lumos.builtin.BuiltinPrelude.coreNames }
            .associateBy { it.name }
        val interpreter = Interpreter(program, defFns, failures)
        // def 是「编译期计算」:定义即求值(eager)。未被引用的 def 常量也求值,
        // 死代码里的编译期错误(除零/递归等)不被掩盖;失败收集后照常中止。
        // ffi val 导出常量在此把求值结果回填为字面量(CoreToLow 落 LowGlobal);
        // 链接期档(初值含 &f)不求值,回填原体表达式(常量表达式)。
        val exported = program.exportedConsts.associateBy { "def.const.${it.name}" }
        val linked = program.linkedConsts.associateBy { "def.const.${it.name}" }
        val exportedInits = mutableMapOf<String, CoreExpr>()
        val linkedInits = mutableMapOf<String, CoreExpr>()
        for (name in defFns.keys.filter { it.startsWith("def.const.") }) {
            try {
                val fn = defFns.getValue(name)
                val ec = exported[name]
                val lc = linked[name]
                when {
                    ec != null && ec.linked -> exportedInits[ec.name] = rawInitOf(fn)
                    ec != null -> exportedInits[ec.name] = interpreter.evalExportedConst(fn, ec.type, ec.span)
                    lc != null -> linkedInits[lc.name] = rawInitOf(fn)
                    else -> interpreter.invokePublic(fn, emptyList(), null)
                }
            } catch (a: Abort) {
                // 已记入 failures
            }
        }
        val rewritten = program.functions.map { f ->
            // prelude 直连函数:体是运行时实现,不做编译期折叠尝试
            // (体内的非常量内建调用会在折叠路径炸出无谓失败)。
            if (f.color != Color.Def && f.name in lumos.builtin.BuiltinPrelude.coreNames) {
                f
            } else if (f.phaseOnly) {
                // 编译期专用 def 的形参只有在实际调用时才有值；保留原 body 供解释器执行。
                f
            } else {
                try {
                    f.copy(
                        body = interpreter.rewriteBlock(f.body),
                        // 契约条件(@requires/@ensures)与函数体走同一条编译期重写:条件里的 def
                        // 调用、def 常量引用同样折叠。CheckedArithmetic 在此之后才把条件降进
                        // 函数体,不在这里折叠的话,被引用的 def 会按「只被编译期消费」删除,
                        // 留下的调用点在 Core 形态验证处成为内部错误。
                        requires = f.requires.map(interpreter::rewriteCondition),
                        ensures = f.ensures.map(interpreter::rewriteCondition),
                    )
                } catch (a: Abort) {
                    f
                }
            }
        }
        // 引用闭包:被运行时调用点(直接或经 def 调 def 链)引用的 def 保留并照常发射;
        // 其余 def(只被编译期消费)删除——IR 里没有只折叠不调用的 def 函数体。
        val kept = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        fun collectRefs(block: CoreBlock) {
            object : CoreWalk() {
                override fun walkExpr(e: CoreExpr) {
                    if (e is CoreNameExpr && e.name in defFns && e.symbol is FunSymbol) {
                        if (kept.add(e.name)) queue.addLast(e.name)
                    }
                    super.walkExpr(e)
                }
            }.walkBlock(block)
        }
        fun collectConditionRefs(fn: CoreFunction) {
            for (cond in fn.requires + fn.ensures) collectRefs(CoreBlock(listOf(CoreExprStmt(cond, cond.span)), cond.span))
        }
        rewritten.filter { it.color != Color.Def }.forEach {
            collectRefs(it.body)
            collectConditionRefs(it)
        }
        while (queue.isNotEmpty()) {
            val name = queue.removeFirst()
            rewritten.firstOrNull { it.name == name }?.let { fn -> collectRefs(fn.body) }
        }
        val functions = rewritten.filter { !it.phaseOnly && (it.color != Color.Def || it.name in kept) }
        // 阶段消去是源码语义保证，不依赖 -Xverify：残留一律转为用户诊断，禁止后端获得运行时解释。
        fun residual(span: Span, what: String) {
            failures += EvalFailure(span, "编译期整数未被求值/物化，不能进入运行时：$what")
        }
        for (fn in functions) {
            fn.retType?.let { if (it.containsPhaseInt) residual(fn.body.span, TypeDisplay.type(it)) }
            fn.params.forEach { if (it.type.containsPhaseInt) residual(fn.body.span, "参数 ${it.name}: ${TypeDisplay.type(it.type)}") }
            object : CoreWalk() {
                override fun walkExpr(e: CoreExpr) {
                    if (e.type.containsPhaseInt) residual(e.span, TypeDisplay.type(e.type))
                    val sym = (e as? CoreNameExpr)?.symbol as? FunSymbol
                    if (sym?.type?.isPhaseOnly == true) residual(e.span, "编译期专用函数 ${sym.name} 的残留引用")
                    super.walkExpr(e)
                }
            }.apply {
                walkBlock(fn.body)
                // 契约条件会降进函数体,阶段整数与编译期专用 def 的残留同样不许进入运行时。
                (fn.requires + fn.ensures).forEach(::walkExpr)
            }
        }
        program.exportedConsts.forEach {
            if (it.type is SemaType.PhaseInt) residual(it.span, "导出常量 ${it.name}")
        }
        program.linkedConsts.forEach {
            if (it.type is SemaType.PhaseInt) residual(it.span, "链接期常量 ${it.name}")
        }
        return program.copy(
            functions = functions,
            exportedConsts = program.exportedConsts.map { it.copy(init = exportedInits[it.name] ?: it.init) },
            linkedConsts = program.linkedConsts.map { it.copy(init = linkedInits[it.name] ?: it.init) },
        ) to failures.toList()
    }

    /** 链接期档的 init:合成 def.const 函数的体是单个 exit 包装的原表达式,原样取出。 */
    private fun rawInitOf(fn: CoreFunction): CoreExpr {
        val exit = fn.body.stmts.single() as? CoreExitStmt
            ?: error("CoreEval: 链接期常量 ${fn.name} 的合成体不是单 exit")
        return exit.value ?: error("CoreEval: 链接期常量 ${fn.name} 的合成 exit 无值")
    }

    data class EvalFailure(val span: Span, val message: String)

    /** 单点失败即放弃当前函数的重写（violations 非空整个编译中止，无需收集更多）。 */
    private class Abort(val failure: EvalFailure) : RuntimeException()

    private class Interpreter(
        prog: CoreProgram,
        private val defFns: Map<String, CoreFunction>,
        private val failures: MutableCollection<EvalFailure>,
    ) : CoreRewrite(prog) {
        /** struct 名 → 字段名 → 字段类型，用于 CoreNewExpr 构造与 CoreFieldExpr 查找。 */
        private val structDecls: Map<String, Map<String, SemaType>> =
            prog.decls
                .filterIsInstance<lumos.ast.StructDecl>()
                .associate { sd ->
                    sd.name to sd.fields.associate { fd -> fd.name to (fd.sema ?: SemaType.Error) }
                }

        /** 契约条件是裸表达式:子表达式重写产生的前置语句包成块表达式(条件位置一律支持块条件)。 */
        fun rewriteCondition(expr: CoreExpr): CoreExpr {
            val (pre, e) = rewriteExpr(expr)
            return wrapPre(pre, e)
        }

        override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> {
            val (pre, e) = super.rewriteExpr(expr)
            if (e is CoreCastExpr && e.inner.type is SemaType.PhaseInt) {
                // 子调用已先折叠；父级 as/to 在这里完成运行时边界物化。
                return emptyList<CoreStmt>() to literalOf(evalExpr(e), e.type, e.span)
            }
            val name = (e as? CoreCallExpr)?.let { directDefName(it.callee) }
            if (e is CoreCallExpr && name != null) {
                // 实参全部是编译期常量才折叠;含运行时值则保留调用点,
                // def 按普通纯函数运行时调用(纯度由 Check 保证)。
                val args = e.args.map { tryEval(it) }
                if (args.any { it == null }) {
                    if (defFns.getValue(name).phaseOnly) {
                        throw abort(e.span, "编译期专用 def `$name` 的实参必须全部是编译期常量，不能回退到运行时调用")
                    }
                    return pre to e
                }
                // prelude 直连函数:不编译期折叠——调用点保留走运行时
                // (体是运行时实现;解释执行由 def 通道的通用解释器覆盖)。
                if (defFns.getValue(name).color != Color.Def) return pre to e
                return emptyList<CoreStmt>() to literalOf(
                    invoke(defFns.getValue(name), args.filterNotNull(), e.span),
                    e.type,
                    e.span,
                )
            }
            if (e is CoreNameExpr && e.symbol is ConstSymbol) {
                // 链接期常量:编译期不可求值,引用点保留(CoreToLow 生成全局 load)。
                if ((e.symbol as ConstSymbol).linked) return pre to e
                // 值即 BoolLit 的常量(内建 true/false,以及值恰为字面量的用户
                // 常量)直接直译——与 def.const 合成体求值结果等价,无合成体的
                // 内建值由此通道覆盖。
                (e.symbol.value as? BoolLit)?.let {
                    return emptyList<CoreStmt>() to literalOf(CVal.B(it.value), e.type, e.span)
                }
                (e.symbol.value as? TriboolLit)?.let {
                    return emptyList<CoreStmt>() to literalOf(CVal.T(it.value), e.type, e.span)
                }
                val fn =
                    defFns["def.const.${e.symbol.name}"] ?: throw abort(e.span, "def 常量 ${e.name} 没有可求值的定义")
                return emptyList<CoreStmt>() to literalOf(invoke(fn, emptyList(), e.span), e.type, e.span)
            }
            return pre to e
        }

        /** 试探求值:任何障碍都静默返回 null(用于判断实参是否可常量折叠)。 */
        private fun tryEval(e: CoreExpr): CVal? = try {
            evalExpr(e)
        } catch (a: Abort) {
            failures.remove(a.failure)
            null
        }

        // ----- 解释器 -----

        private val depth = ArrayDeque<Int>()

        private fun abort(span: Span, message: String, silent: Boolean = false): Abort =
            Abort(EvalFailure(span, message)).also { if (!silent) failures += it.failure }

        private sealed class CVal {
            data class I(val v: BigInteger, val bits: SemaType.Bits) : CVal() {
                override fun toString() = v.toString()
            }
            data class P(val v: BigInteger, val type: SemaType.PhaseInt) : CVal() {
                override fun toString() = v.toString()
            }
            data class F(val v: IeeeValue) : CVal() {
                override fun toString() = "${v.format.name}(0x${v.bits.toString(16)})"
            }
            data class B(val v: Boolean) : CVal() {
                override fun toString() = v.toString()
            }
            data class T(val v: Tribool) : CVal() {
                override fun toString() = v.label
            }
            data class C(val v: Int) : CVal() {
                override fun toString() = "'${Character.toChars(v).joinToString("")}'"
            }
            data class S(val v: String) : CVal() {
                override fun toString() = "\"$v\""
            }
            data class A(val elems: List<CVal>, val elemType: SemaType) : CVal() {
                override fun toString() = elems.joinToString(", ", "[", "]")
            }
            data class Struct(val fields: Map<String, Pair<CVal, SemaType>>) : CVal() {
                override fun toString() = fields.map { (k, v) -> "$k=${v.first}" }.joinToString(", ", "{", "}")
            }
            object U : CVal() {
                override fun toString() = "unit"
            }
        }

        private class BreakSignal : RuntimeException(null, null, false, false)

        private class ContinueSignal : RuntimeException(null, null, false, false)

        private class ReturnSignal(val value: CVal) : RuntimeException(null, null, false, false)

        private fun directDefName(callee: CoreExpr): String? =
            (callee as? CoreNameExpr)?.takeIf {
                val sym = it.symbol
                // 名字一致性之外还须函数身份一致:用户同名声明(act find vs prelude
                // fun find)不得借道名字错配到 defFns 的另一个函数。
                sym is FunSymbol &&
                    ((it.symbol as FunSymbol).color == Color.Def ||
                        (it.symbol as FunSymbol).declFile?.startsWith("runtime://") == true)
            }?.let { defFns[it.name]?.name }

        private fun evalCall(name: String, args: List<CoreExpr>, at: CoreExpr): CVal {
            val fn = defFns[name] ?: throw abort(at.span, "def 调用目标 $name 不可求值")
            // prelude 直连函数:解释执行其函数体(通用解释器;码点语义与运行时
            // 一致)——求值失败(输入依赖的边界)回退调用点走运行时。
            if (fn.color != Color.Def) {
                val beforeSize = failures.size
                try {
                    return invoke(fn, args.map { evalExpr(it) }, at.span)
                } catch (a: Abort) {
                    val tail = failures.toList()
                    failures.clear()
                    failures.addAll(tail.take(beforeSize))
                    throw Abort(EvalFailure(at.span, "prelude 直连函数调用不折叠"))
                }
            }
            return invoke(fn, args.map { evalExpr(it) }, at.span)
        }

        fun invokePublic(fn: CoreFunction, args: List<CVal>, span: Span?): CVal = invoke(fn, args, span ?: Span.none)

        /** `ffi val` 导出常量求值:结果直译为字面量(CoreToLow 落 LowGlobal 的 init)。 */
        fun evalExportedConst(fn: CoreFunction, type: SemaType, span: Span): CoreExpr =
            literalOf(invoke(fn, emptyList(), span), type, span)

        private fun invoke(fn: CoreFunction, args: List<CVal>, span: Span): CVal {
            if (depth.size >= 64) throw abort(span, "def 求值递归过深（上限 64 层）")
            if (fn.color != Color.Def && fn.name !in lumos.builtin.BuiltinPrelude.coreNames) {
                throw abort(span, "def 只能调用 def 函数（${fn.name}）")
            }
            if (args.size != fn.params.size) throw abort(span, "${fn.name} 期望 ${fn.params.size} 个参数")
            depth.addLast(fn.frameId)
            val saved = scopeStack
            try {
                scopeStack = ArrayDeque()
                push()
                fn.params.forEachIndexed { i, p -> topScope()[p.name] = args[i] }
                val result = try {
                    execBlock(fn.body)
                } catch (r: ReturnSignal) {
                    r.value
                }
                return result
            } finally {
                scopeStack = saved
                depth.removeLast()
            }
        }

        private var scopeStack = ArrayDeque<MutableMap<String, CVal>>()

        private fun push() {
            scopeStack.addLast(mutableMapOf())
        }

        private fun pop() {
            scopeStack.removeLast()
        }

        private fun topScope(): MutableMap<String, CVal> = scopeStack.last()

        private fun lookup(name: String): CVal? {
            for (scope in scopeStack.asReversed()) scope[name]?.let { return it }
            return null
        }

        /** 块的值 = 最后一个非 Unit 表达式语句；def 函数无尾表达式时为 Unit。 */
        private fun execBlock(block: CoreBlock): CVal {
            push()
            var value: CVal = CVal.U
            try {
                for (stmt in block.stmts) {
                    value = execStmt(stmt)
                }
            } finally {
                pop()
            }
            return value
        }

        private fun execStmt(stmt: CoreStmt): CVal = when (stmt) {
            is CoreBindStmt -> {
                val v = evalExpr(stmt.value)
                topScope()[stmt.name] = v
                CVal.U
            }

            is CoreAssignStmt -> execAssign(stmt)

            is CoreExprStmt -> evalExpr(stmt.expr)

            is CoreExitStmt -> {
                if (stmt.effect == ExitEffect.Fail) {
                    throw abort(stmt.span, "def 求值：fail")
                }
                // 跨 lambda 的循环跳转(lambda 体在 def 求值中尚不可达)不得误作 return。
                if (stmt.effect == ExitEffect.Break || stmt.effect == ExitEffect.Continue) {
                    throw abort(stmt.span, "def 求值暂不支持跨 lambda 的 break/continue")
                }
                throw ReturnSignal(stmt.value?.let { evalExpr(it) } ?: CVal.U)
            }

            is CoreScopeStmt -> execBlock(stmt.block)

            is CoreWhileStmt -> execWhile(stmt)

            is CoreBreakStmt -> {
                if (stmt.label != null) throw abort(stmt.span, "def 求值暂不支持带标签 break")
                throw BreakSignal()
            }

            is CoreContinueStmt -> {
                if (stmt.label != null) throw abort(stmt.span, "def 求值暂不支持带标签 continue")
                throw ContinueSignal()
            }

            is CoreMultiBranch -> execMulti(stmt)

            is CoreForStmt -> execFor(stmt)
        }

        private fun evalExpr(e: CoreExpr): CVal = when (e) {
            is CoreIntLit -> when (val type = e.type) {
                is SemaType.PhaseInt -> CVal.P(e.value, type)
                else -> CVal.I(e.value, type as? SemaType.Bits ?: bitsOf(type, e.span))
            }
            is CoreFloatLit -> CVal.F(e.value.materialize(IeeeFormat.fromWidth(bitsOf(e.type, e.span).width)))
            is CoreBoolLit -> CVal.B(e.value)
            is CoreTriboolLit -> CVal.T(e.value)
            is CoreCharLit -> CVal.C(e.value)
            is CoreZeroExpr -> when (val type = e.type) {
                is SemaType.PhaseInt -> CVal.P(BigInteger.ZERO, type)
                SemaType.Tribool -> CVal.T(Tribool.False)
                else -> {
                    val bits = bitsOf(type, e.span)
                    if (bits.arith == NumArith.Float) {
                        CVal.F(IeeeValue.zero(IeeeFormat.fromWidth(bits.width)))
                    } else {
                        CVal.I(BigInteger.ZERO, bits)
                    }
                }
            }

            is CoreNameExpr -> evalName(e)

            is CoreUnaryMinus -> when (val v = evalExpr(e.inner)) {
                is CVal.I -> CVal.I(wrap(v.v.negate(), v.bits, e.span), v.bits)
                is CVal.P -> {
                    if (v.type.sign == SemaType.PseudoSign.Unsigned) {
                        throw abort(e.span, "def 求值：uint 不能取负")
                    }
                    CVal.P(v.v.negate(), v.type)
                }
                is CVal.F -> CVal.F(-v.v)
                else -> throw abort(e.span, "def 求值：取负的操作数不是数值")
            }

            is CoreBinaryExpr -> when (e.op) {
                BinOp.BoolAnd, BinOp.BoolOr -> {
                    val left = evalExpr(e.left) as? CVal.B ?: throw abort(e.span, "def 求值：逻辑左操作数不是 bool")
                    if ((e.op == BinOp.BoolAnd && !left.v) || (e.op == BinOp.BoolOr && left.v)) {
                        CVal.B(if (e.op == BinOp.BoolOr) left.v else false)
                    } else {
                        binary(e, left, evalExpr(e.right))
                    }
                }

                else -> binary(e, evalExpr(e.left), evalExpr(e.right))
            }

            is CoreCastExpr -> cast(e, evalExpr(e.inner))

            is CoreIfExpr -> {
                val c = evalExpr(e.cond) as? CVal.B ?: throw abort(e.span, "def 求值：if 条件不是 bool")
                if (c.v) execBlock(e.thenBlock) else e.elseBlock?.let { execBlock(it) } ?: CVal.U
            }

            is CoreBlockExpr -> execBlock(e.block)

            is CoreStringLit -> CVal.S(e.value)

            is CoreArrayLit -> CVal.A(
                e.elements.map { evalExpr(it) },
                (e.type as? SemaType.Array)?.elem ?: SemaType.I32,
            )

            is CoreIndexExpr -> evalIndex(e)

            is CoreDerefExpr -> throw abort(e.span, "def 求值暂不支持指针解引用(ptr[])")

            is CoreMatchExpr -> {
                val v = evalExpr(e.scrutinee)
                var result: CVal? = null
                for (arm in e.arms) {
                    if (matchPattern(arm.pattern, v)) {
                        // 将单标识符模式绑定的值入栈，供守卫与结果表达式引用
                        val bound = mutableMapOf<String, CVal>()
                        collectBindings(arm.pattern, v, bound)
                        push()
                        topScope().putAll(bound)
                        try {
                            arm.guard?.let { g ->
                                val c = evalExpr(g) as? CVal.B ?: throw abort(g.span, "def 求值：match 守卫条件不是 bool")
                                if (!c.v) continue
                            }
                            result = evalExpr(arm.result)
                            break
                        } finally {
                            pop()
                        }
                    }
                }
                // Check 已要求所有位置的 match 都必须穷尽；落到 abort 即内部不变量破坏。
                result ?: throw abort(e.span, "def 求值：match 无匹配分支")
            }

            is CoreCallExpr -> {
                val name = directDefName(e.callee)
                if (name != null) evalCall(name, e.args, e)
                else builtinEval(e) ?: throw abort(e.span, "def 求值暂只支持直接调用 def 函数或 len")
            }

            is CoreFieldExpr -> {
                val recv = evalExpr(e.receiver)
                when (val r = recv) {
                    is CVal.Struct -> r.fields[e.field]?.first
                        ?: throw abort(e.span, "def 求值：结构体没有字段 ${e.field}")
                    else -> throw abort(e.span, "def 求值：字段访问接收者不是结构体")
                }
            }

            is CoreNewExpr -> {
                if (e.typeName.startsWith("Tup")) {
                    throw abort(e.span, "def 求值暂不支持元组构造")
                }
                val fieldTypes = structDecls[e.typeName]
                    ?: throw abort(e.span, "def 求值：未知结构体 ${e.typeName}")
                val fieldExprs = e.fields.toMap()
                val fields = mutableMapOf<String, Pair<CVal, SemaType>>()
                for (fn in fieldTypes.keys) {
                    val fe = fieldExprs[fn]
                        ?: throw abort(e.span, "def 求值：结构体 ${e.typeName} 缺少字段 $fn")
                    fields[fn] = evalExpr(fe) to fieldTypes[fn]!!
                }
                CVal.Struct(fields.toMap())
            }

            is CoreFailExpr -> {
                throw abort(e.span, "def 求值：fail")
            }

            is CoreTrapExpr -> {
                throw abort(e.span, "def 求值：${e.message}")
            }

            is CoreFnAddrExpr ->
                throw abort(e.span, "函数地址(&${e.fnName})是链接期常量,编译期不可求值")

            else -> throw abort(e.span, "def 求值暂不支持表达式 ${e::class.simpleName}")
        }

        /** 名字求值:ConstSymbol 走其合成 def 函数(值即 BoolLit 的常量直译,
         *  覆盖内建 true/false),其余查词法作用域。 */
        private fun evalName(e: CoreNameExpr): CVal = when {
            e.symbol is ConstSymbol -> {
                (e.symbol.value as? BoolLit)?.let { return CVal.B(it.value) }
                (e.symbol.value as? TriboolLit)?.let { return CVal.T(it.value) }
                val fn =
                    defFns["def.const.${e.symbol.name}"] ?: throw abort(e.span, "def 常量 ${e.name} 没有可求值的定义")
                invoke(fn, emptyList(), e.span)
            }

            else -> lookup(e.name) ?: throw abort(e.span, "def 求值引用了非常量名字 ${e.name}")
        }

        /** 下标求值:数组按元素序;string 按码点序(与运行时 rt_str_at 一致)。 */
        private fun evalIndex(e: CoreIndexExpr): CVal {
            val recv = evalExpr(e.receiver)
            val idx = evalExpr(e.index) as? CVal.I ?: throw abort(e.span, "def 求值：下标不是整数")
            return when (recv) {
                is CVal.A -> {
                    val i = idx.v.toInt()
                    if (i < 0 || i >= recv.elems.size) throw abort(e.span, "def 求值：下标越界 $i")
                    recv.elems[i]
                }

                is CVal.S -> {
                    // 码点序下标(与运行时 rt_str_at 一致;Kotlin 的 [] 是 UTF-16 单位,
                    // 非码点字符上两者结果不同)。
                    val i = idx.v.toInt()
                    if (i < 0) throw abort(e.span, "def 求值：下标越界 $i")
                    var pos = 0
                    var idx2 = 0
                    while (pos < recv.v.length) {
                        val cp = recv.v.codePointAt(pos)
                        if (idx2 == i) return CVal.C(cp)
                        pos += Character.charCount(cp)
                        idx2++
                    }
                    throw abort(e.span, "def 求值：下标越界 $i")
                }

                else -> throw abort(e.span, "def 求值：下标接收者不是数组或字符串")
            }
        }

        /** 赋值:仅简单名字,沿词法作用域栈逆序定位。 */
        private fun execAssign(stmt: CoreAssignStmt): CVal {
            val target = stmt.target
            if (target is CoreNameLValue) {
                val v = evalExpr(stmt.value)
                var set = false
                for (scope in scopeStack.asReversed()) {
                    if (target.name in scope) {
                        scope[target.name] = v
                        set = true
                        break
                    }
                }
                if (!set) throw abort(stmt.span, "def 求值赋值目标 ${target.name} 不可见")
            } else {
                throw abort(stmt.span, "def 求值只支持对简单名字赋值")
            }
            return CVal.U
        }

        /** 循环:continue 落到 step,break 出局;100000 轮上限防失控。 */
        private fun execWhile(stmt: CoreWhileStmt): CVal {
            if (stmt.label != null) throw abort(stmt.span, "def 求值暂不支持带标签循环")
            var rounds = 0
            while (true) {
                val c = evalExpr(stmt.cond) as? CVal.B ?: throw abort(stmt.span, "def 求值：循环条件不是 bool")
                if (!c.v) break
                try {
                    for (st in stmt.body.stmts) execStmt(st)
                } catch (_: ContinueSignal) {
                    // 落到 step 后继续
                } catch (_: BreakSignal) {
                    break
                }
                stmt.step?.let { for (st in it.stmts) execStmt(st) }
                if (++rounds > 100_000) throw abort(stmt.span, "def 求值循环超过 100000 轮上限")
            }
            return CVal.U
        }

        /** for-in:range 形态按 start..end 开区间计数;迭代形态按元素序(数组)/标量序(string,与 rt 一致)。 */
        private fun execFor(stmt: CoreForStmt): CVal {
            if (stmt.label != null) throw abort(stmt.span, "def 求值暂不支持带标签循环")
            var rounds = 0
            push()
            try {
                if (stmt.end != null) {
                    var i = intOf(evalExpr(stmt.start), stmt.span, "for 起点")
                    val hi = intOf(evalExpr(stmt.end), stmt.span, "for 终点")
                    while (i < hi) {
                        topScope()[stmt.name] = CVal.I(i, SemaType.I32)
                        try {
                            for (st in stmt.body.stmts) execStmt(st)
                        } catch (_: ContinueSignal) {
                        } catch (_: BreakSignal) {
                            return CVal.U
                        }
                        i = i.add(BigInteger.ONE)
                        if (++rounds > 100_000) throw abort(stmt.span, "def 求值循环超过 100000 轮上限")
                    }
                } else {
                    val items: List<CVal> = when (val xs = evalExpr(stmt.start)) {
                        is CVal.A -> xs.elems
                        is CVal.S -> xs.v.codePoints().toArray().map { CVal.C(it) }
                        else -> throw abort(stmt.span, "def 求值：for 的迭代对象不是数组或字符串")
                    }
                    for (item in items) {
                        topScope()[stmt.name] = item
                        try {
                            for (st in stmt.body.stmts) execStmt(st)
                        } catch (_: ContinueSignal) {
                        } catch (_: BreakSignal) {
                            return CVal.U
                        }
                        if (++rounds > 100_000) throw abort(stmt.span, "def 求值循环超过 100000 轮上限")
                    }
                }
            } finally {
                pop()
            }
            return CVal.U
        }

        private fun intOf(v: CVal, span: Span, what: String): BigInteger =
            (v as? CVal.I)?.v ?: throw abort(span, "def 求值：$what 不是整数")

        /** 多分支:顺序取首个命中臂,否则 else 块。 */
        private fun execMulti(stmt: CoreMultiBranch): CVal {
            var result: CVal = CVal.U
            var taken = false
            for (branch in stmt.branches) {
                val c = evalExpr(branch.cond) as? CVal.B ?: throw abort(branch.span, "def 求值：if 条件不是 bool")
                if (c.v) {
                    result = execBlock(branch.block)
                    taken = true
                    break
                }
            }
            if (!taken) stmt.elseBlock?.let { result = execBlock(it) }
            return result
        }

        /** def 域的 match:字面量四族(int/bool/char/范围)与 or/通配;struct 模式待 struct 值。 */
        private fun matchPattern(p: Pattern, v: CVal): Boolean = when (p) {
            is Pattern.Invalid -> throw abort(p.span, "def 求值：不合法的模式字面量")
            is Pattern.Typed -> throw abort(p.span, "def 求值：带类型的绑定应已在 Check 归一")
            is Pattern.Wildcard -> true
            is Pattern.Int -> v is CVal.I && v.v == p.value
            is Pattern.Bool -> when (v) {
                is CVal.B -> v.v == p.value
                is CVal.T -> v.v == Tribool.fromBool(p.value)
                else -> false
            }
            is Pattern.TriboolLit -> v is CVal.T && v.v == p.value
            is Pattern.Char -> v is CVal.C && v.v == p.value
            is Pattern.Range -> v is CVal.I && p.lo <= v.v && v.v < p.hi
            is Pattern.Or -> p.alternatives.any { matchPattern(it, v) }
            is Pattern.Struct -> {
                when (val r = v) {
                    is CVal.Struct -> p.fields.all { (fname, fp) ->
                        r.fields[fname]?.let { (cv, _) -> matchPattern(fp, cv) } ?: false
                    }
                    else -> false
                }
            }
            is Pattern.Tuple -> throw abort(p.span, "def 求值暂不支持元组模式")
            is Pattern.Name -> true // 单标识符模式匹配任意值（绑定在 def 域求值中由调用方建立）

            is Pattern.Result -> throw abort(p.span, "def 求值暂不支持 Result 模式")
        }

        /** 将模式绑定的变量名→值写入 out（def 域中仅 Name 模式绑定整个值）。 */
        private fun collectBindings(p: Pattern, v: CVal, out: MutableMap<String, CVal>) {
            when (p) {
                is Pattern.Name -> out[p.name] = v
                is Pattern.Wildcard -> Unit
                is Pattern.Or -> p.alternatives.forEach { collectBindings(it, v, out) }
                is Pattern.Struct -> when (val r = v) {
                    is CVal.Struct -> p.fields.forEach { (fname, fp) ->
                        r.fields[fname]?.let { (cv, _) -> collectBindings(fp, cv, out) }
                    }
                    else -> Unit
                }
                else -> Unit // 字面量/范围/元组等不绑定变量
            }
        }

        /** def 域内建纯函数表:逐个与 rt 语义对齐(字符串内建按 Unicode 标量计数:len/s[i]/substr 同律)。 */
        private fun builtinEval(e: CoreCallExpr): CVal? {
            val callee = e.callee as? CoreNameExpr ?: return null
            if (callee.symbol !is BuiltinSymbol) return null
            return builtinEvalHandlers[callee.name]?.invoke(e) ?: throw abort(
                e.span,
                "def 求值不支持内建 ${callee.name}"
            )
        }

        /** 内建求值处理器表:按函数名分派，消除 when(callee.name) 字符串特判。
    字符串搜索/转换族(find/contains/starts_with/ends_with/upper/lower/trim)
    自 34edea5 起是 prelude 直连内建(普通函数、def 域由函数体解释执行)——
    不再是 BuiltinSymbol,本表不再收录(旧条目双门不通已成死代码)。 */
        private val builtinEvalHandlers: Map<String, (CoreCallExpr) -> CVal> = mapOf(
            "len" to ::evalLen,
            "abs" to ::evalAbs,
            "min" to { e -> evalMinMax(e, "min") },
            "max" to { e -> evalMinMax(e, "max") },
            "concat" to ::evalConcat,
            "slice" to ::evalSlice,
            "gather" to ::evalGather,
            "substr" to ::evalSubstr,
            "codepoint" to ::evalCodepoint,
            "chr" to ::evalChr,
            "is_ascii" to ::evalIsAscii,
            "str" to ::evalStr,
        )

        // ----- 内建求值处理器（逐个与 rt 语义对齐） -----

        private fun evalLen(e: CoreCallExpr): CVal = when (val recv = evalExpr(e.args[0])) {
            is CVal.A -> CVal.I(BigInteger.valueOf(recv.elems.size.toLong()), SemaType.I32)
            is CVal.S -> CVal.I(BigInteger.valueOf(recv.v.codePointCount(0, recv.v.length).toLong()), SemaType.I32)
            else -> throw abort(e.span, "def 求值：len 的实参不是数组或字符串")
        }

        private fun evalAbs(e: CoreCallExpr): CVal = when (val v = evalExpr(e.args[0])) {
            // 整数取负后回绕:INT_MIN 域取自身,与 rt 的 select(0-x) 一致。
            is CVal.I -> CVal.I(wrap(v.v.abs(), v.bits, e.span), v.bits)
            is CVal.P -> phaseValue(v.v.abs(), v.type, e.span)
            is CVal.F -> CVal.F(v.v.abs())
            else -> throw abort(e.span, "def 求值：abs 的实参不是数值")
        }

        private fun evalMinMax(e: CoreCallExpr, op: String): CVal {
            val span = e.span
            val a = evalExpr(e.args[0])
            val b = evalExpr(e.args[1])
            if (a is CVal.P && b is CVal.P) {
                if (a.type != b.type) throw abort(span, "def 求值：$op 的阶段整数类型不一致")
                val takeA = if (op == "min") a.v < b.v else a.v > b.v
                return if (takeA) a else b
            }
            if (a is CVal.F && b is CVal.F) {
                // 与 LowerBuiltin 一致：min(a,b)=a<b?a:b；max(a,b)=a<b?b:a。
                // NaN 使比较为 false，signed zero 的选侧也因此保持一致。
                val less = a.v.orderedCompare(b.v)?.let { it < 0 } == true
                return when (op) {
                    "min" -> if (less) a else b
                    else -> if (less) b else a
                }
            }
            if (a is CVal.I && b is CVal.I) {
                val takeA = if (op == "min") a.v < b.v else a.v > b.v
                return if (takeA) a else b
            }
            throw abort(span, "def 求值：$op 的实参不是同型数值")
        }

        private fun evalConcat(e: CoreCallExpr): CVal {
            val span = e.span
            val a = evalExpr(e.args[0]) as? CVal.A ?: throw abort(span, "def 求值：concat 的实参不是数组")
            val b = evalExpr(e.args[1]) as? CVal.A ?: throw abort(span, "def 求值：concat 的实参不是数组")
            return CVal.A(a.elems + b.elems, a.elemType)
        }

        private fun evalSlice(e: CoreCallExpr): CVal {
            val span = e.span
            val a = evalExpr(e.args[0]) as? CVal.A ?: throw abort(span, "def 求值：slice 的实参不是数组")
            val start = intArg(e, 1, "slice")
            val len = intArg(e, 2, "slice")
            if (start < 0 || len < 0 || start > a.elems.size || len > a.elems.size - start) {
                throw abort(span, "def 求值：slice 越界（start=$start, len=$len, 长度=${a.elems.size}）")
            }
            return CVal.A(a.elems.subList(start, start + len), a.elemType)
        }

        private fun evalGather(e: CoreCallExpr): CVal {
            val span = e.span
            val idx = evalExpr(e.args[0]) as? CVal.A ?: throw abort(span, "def 求值：gather 的索引不是数组")
            val data = evalExpr(e.args[1]) as? CVal.A ?: throw abort(span, "def 求值：gather 的数据不是数组")
            val out = idx.elems.map { iv ->
                val bi = (iv as? CVal.I)?.v ?: throw abort(span, "def 求值：gather 的索引不是整数")
                if (bi.signum() < 0 || bi >= BigInteger.valueOf(data.elems.size.toLong())) {
                    throw abort(span, "def 求值：gather 越界（索引=$bi, 长度=${data.elems.size}）")
                }
                data.elems[bi.toInt()]
            }
            return CVal.A(out, data.elemType)
        }

        private fun evalSubstr(e: CoreCallExpr): CVal {
            val span = e.span
            val scalars = strArg(e, 0).codePoints().toArray()
            val start = intArg(e, 1, "substr")
            val len = intArg(e, 2, "substr")
            // start/len 按 Unicode 标量计数,与 rt_sub_str 及 s[i] 下标同律(prelude 的 trim 等
            // 以标量下标调用 substr)。按字节裁剪时 trim("中ab") 在这里成了前 3 个字节"中",
            // 而运行时是"中ab"——常量实参折叠与运行时分叉(def fuzz 种子 96 逮住)。
            if (start < 0 || len < 0 || start > scalars.size || len > scalars.size - start) {
                throw abort(span, "def 求值：substr 越界（start=$start, len=$len, 长度=${scalars.size}）")
            }
            return CVal.S(String(scalars, start, len))
        }

        private fun evalCodepoint(e: CoreCallExpr): CVal {
            val span = e.span
            val c = evalExpr(e.args[0]) as? CVal.C ?: throw abort(span, "def 求值：codepoint 的实参不是 char")
            return CVal.I(BigInteger.valueOf(c.v.toLong()), SemaType.I32)
        }

        private fun evalChr(e: CoreCallExpr): CVal {
            val span = e.span
            val v = intArg(e, 0, "chr")
            if (!Character.isValidCodePoint(v) || v in 0xD800..0xDFFF) {
                throw abort(span, "def 求值：chr 的 $v 不是合法标量值（拒绝代理区）")
            }
            return CVal.C(v)
        }

        private fun evalIsAscii(e: CoreCallExpr): CVal {
            val span = e.span
            val c = evalExpr(e.args[0]) as? CVal.C ?: throw abort(span, "def 求值：is_ascii 的实参不是 char")
            return CVal.B(c.v < 128)
        }

        private fun evalStr(e: CoreCallExpr): CVal {
            val span = e.span
            return when (val v = evalExpr(e.args[0])) {
                is CVal.C -> CVal.S(String(Character.toChars(v.v)))
                is CVal.A -> {
                    val vals = v.elems.map {
                        intOf(it, span, "str 的数组元素")
                    }
                    if (vals.any { it.signum() < 0 || it > BigInteger.valueOf(255) }) {
                        throw abort(span, "def 求值：str 的字节值必须在 0..255")
                    }
                    val arr = ByteArray(vals.size) { vals[it].toByte() }
                    // 整体须是合法 UTF-8(rt 同款校验;def 点名而非 trap)。
                    try {
                        val dec =
                            Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        CVal.S(dec.decode(java.nio.ByteBuffer.wrap(arr)).toString())
                    } catch (_: java.nio.charset.CharacterCodingException) {
                        throw abort(span, "def 求值：str 的字节序列不是合法 UTF-8")
                    }
                }

                else -> throw abort(span, "def 求值：str 的实参在此域不支持（${v::class.simpleName}）")
            }
        }

        // ----- 内建求值共用辅助 -----

        /** 第 i 个实参求值为字符串。 */
        private fun strArg(e: CoreCallExpr, i: Int): String = (evalExpr(e.args[i]) as? CVal.S ?: throw abort(
            e.span,
            "def 求值：${e.callee} 的第 $i 个实参不是字符串"
        )).v

        /** 第 i 个实参求值为 Int。 */
        private fun intArg(e: CoreCallExpr, i: Int, fnName: String): Int =
            intOf(evalExpr(e.args[i]), e.span, fnName).toInt()

        private fun bitsOf(type: SemaType, span: Span): SemaType.Bits =
            type as? SemaType.Bits ?: throw abort(span, "def 求值期望数值类型，实际 $type")

        private fun phaseValue(v: BigInteger, type: SemaType.PhaseInt, span: Span): CVal.P {
            if (type.sign == SemaType.PseudoSign.Unsigned && v.signum() < 0) {
                throw abort(span, "def 求值：uint 运算产生负数 $v")
            }
            return CVal.P(v, type)
        }

        /** 按宽度回绕到类型域:无符号 → [0, 2^w);有符号 → [-2^(w-1), 2^(w-1))(与运行时回绕一致)。 */
        private fun wrap(v: BigInteger, bits: SemaType.Bits, span: Span): BigInteger {
            val m = BigInteger.ONE.shiftLeft(bits.width)
            return if (bits.arith == NumArith.Unsigned) {
                v.mod(m)
            } else {
                val half = BigInteger.ONE.shiftLeft(bits.width - 1)
                v.add(half).mod(m).subtract(half)
            }
        }

        /** 编译期值判等：标量浮点按 IEEE；对象聚合沿用运行时深比较的表示规则。 */
        private fun valueEquals(l: CVal, r: CVal): Boolean = when {
            l is CVal.F && r is CVal.F -> l.v.numericEquals(r.v)
            // 标量数组与对象数组在运行时最终走 memcmp/rt_deep_eq；浮点元素在此
            // 保持位模式相等（NaN 同位可等、正负零不同位不等），不能改成标量 IEEE 规则。
            l is CVal.A && r is CVal.A -> l == r
            l is CVal.Struct && r is CVal.Struct ->
                l.fields.keys == r.fields.keys && l.fields.all { (name, field) ->
                    val other = r.fields.getValue(name)
                    if (field.second != other.second) return@all false
                    when (field.second) {
                        // structEq 对标量字段做类型化比较，浮点字段因此采用 IEEE。
                        is SemaType.Bits, SemaType.Bool, SemaType.Tribool, SemaType.Char, SemaType.Unit ->
                            valueEquals(field.first, other.first)

                        // 对象槽走 rt_deep_eq，嵌套聚合遵循其表示级深比较。
                        else -> field.first == other.first
                    }
                }

            else -> l == r
        }

        private fun binary(e: CoreBinaryExpr, l: CVal, r: CVal): CVal = when (e.op) {
            BinOp.Add -> if (l is CVal.S && r is CVal.S) CVal.S(l.v + r.v) else arith(e, l, r)
            BinOp.Sub, BinOp.Mul, BinOp.Div -> arith(e, l, r)
            BinOp.Mod -> {
                if (l is CVal.P && r is CVal.P) arith(e, l, r)
                else if (l is CVal.I && r is CVal.I) CVal.I(l.v % r.v, l.bits)
                else throw abort(e.span, "def 求值:取模仅支持整数")
            }

            BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor -> bitwise(e, l, r)
            BinOp.Shl, BinOp.Shr -> shift(e, l, r)
            BinOp.Eq, BinOp.Ne -> {
                val equal = valueEquals(l, r)
                CVal.B(if (e.op == BinOp.Eq) equal else !equal)
            }

            BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> compare(e, l, r)
            BinOp.Rol, BinOp.Ror -> throw abort(e.span, "def 求值:循环移位的宽度语义未及")
            BinOp.Select -> throw abort(e.span, "def 求值：选择/聚合运算符 ~> 未在 Desugar 下降")

            BinOp.BoolAnd, BinOp.BoolOr -> when {
                l is CVal.T && r is CVal.T -> CVal.T(
                    if (e.op == BinOp.BoolAnd) {
                        when {
                            l.v == Tribool.False || r.v == Tribool.False -> Tribool.False
                            l.v == Tribool.True && r.v == Tribool.True -> Tribool.True
                            else -> Tribool.Unknown
                        }
                    } else {
                        when {
                            l.v == Tribool.True || r.v == Tribool.True -> Tribool.True
                            l.v == Tribool.False && r.v == Tribool.False -> Tribool.False
                            else -> Tribool.Unknown
                        }
                    },
                )
                l is CVal.B && r is CVal.B -> CVal.B(if (e.op == BinOp.BoolAnd) l.v && r.v else l.v || r.v)
                else -> throw abort(e.span, "def 求值：逻辑运算操作数不是 bool/tribool")
            }
        }

        private fun arith(e: CoreBinaryExpr, l: CVal, r: CVal): CVal {
            if (l is CVal.P && r is CVal.P) {
                if (l.type != r.type) throw abort(e.span, "def 求值：编译期整数两侧类型不一致")
                if ((e.op == BinOp.Div || e.op == BinOp.Mod) && r.v.signum() == 0) {
                    throw abort(e.span, "def 求值：编译期除零/取模零")
                }
                val raw = when (e.op) {
                    BinOp.Add -> l.v + r.v
                    BinOp.Sub -> l.v - r.v
                    BinOp.Mul -> l.v * r.v
                    BinOp.Div -> l.v / r.v
                    BinOp.Mod -> l.v % r.v
                    else -> throw abort(e.span, "def 求值：编译期整数不支持该算术")
                }
                return phaseValue(raw, l.type, e.span)
            }
            if (l is CVal.F && r is CVal.F) {
                if (l.v.format != r.v.format) throw abort(e.span, "def 求值：浮点两侧格式不一致")
                return CVal.F(
                    when (e.op) {
                        BinOp.Add -> l.v + r.v
                        BinOp.Sub -> l.v - r.v
                        BinOp.Mul -> l.v * r.v
                        BinOp.Div -> l.v / r.v
                        else -> throw abort(e.span, "def 求值：浮点不支持该运算")
                    },
                )
            }
            val a = l as? CVal.I ?: throw abort(e.span, "def 求值：算术操作数不是数值")
            val b = r as? CVal.I ?: throw abort(e.span, "def 求值：算术操作数不是数值")
            if (a.bits != b.bits) throw abort(e.span, "def 求值：算术两边宽度不一致（${a.bits} 与 ${b.bits}）")
            val raw = when (e.op) {
                BinOp.Add -> a.v + b.v
                BinOp.Sub -> a.v - b.v
                BinOp.Mul -> a.v * b.v
                // 无符值恒以非负真值承载,除法/取模天然按无符号;有符号按截断商。
                BinOp.Div -> {
                    if (b.v.signum() == 0) throw abort(e.span, "def 求值：编译期除零")
                    a.v / b.v
                }

                else -> throw abort(e.span, "def 求值：不支持的算术")
            }
            return CVal.I(wrap(raw, a.bits, e.span), a.bits)
        }

        private fun bitwise(e: CoreBinaryExpr, l: CVal, r: CVal): CVal {
            if (l is CVal.P && r is CVal.P) {
                if (l.type != r.type) throw abort(e.span, "def 求值：编译期整数两侧类型不一致")
                val raw = when (e.op) {
                    BinOp.BitAnd -> l.v.and(r.v)
                    BinOp.BitOr -> l.v.or(r.v)
                    else -> l.v.xor(r.v)
                }
                return phaseValue(raw, l.type, e.span)
            }
            val a = l as? CVal.I ?: throw abort(e.span, "def 求值：按位操作数不是整数")
            val b = r as? CVal.I ?: throw abort(e.span, "def 求值：按位操作数不是整数")
            if (a.bits != b.bits) throw abort(e.span, "def 求值：按位两边宽度不一致")
            return CVal.I(
                wrap(
                    when (e.op) {
                        BinOp.BitAnd -> a.v.and(b.v)
                        BinOp.BitOr -> a.v.or(b.v)
                        else -> a.v.xor(b.v)
                    },
                    a.bits,
                    e.span,
                ),
                a.bits,
            )
        }

        private fun shift(e: CoreBinaryExpr, l: CVal, r: CVal): CVal {
            val a = l as? CVal.I ?: throw abort(e.span, "def 求值：移位左操作数不是整数")
            val b = r as? CVal.I ?: throw abort(e.span, "def 求值：移位量不是整数")
            val n = b.v
            if (n.signum() < 0 || n >= BigInteger.valueOf(a.bits.width.toLong())) {
                throw abort(e.span, "def 求值：移位量 $n 越界（0..${a.bits.width - 1}）")
            }
            // 非负值的 shiftRight 即逻辑右移;负值(有符号域)即算术右移。
            val raw = if (e.op == BinOp.Shl) a.v.shiftLeft(n.toInt()) else a.v.shiftRight(n.toInt())
            return CVal.I(wrap(raw, a.bits, e.span), a.bits)
        }

        private fun compare(e: CoreBinaryExpr, l: CVal, r: CVal): CVal {
            val c: Int? = when {
                l is CVal.I && r is CVal.I -> {
                    if (l.bits != r.bits) throw abort(e.span, "def 求值：比较两边宽度不一致")
                    // 值域回绕保证:无符恒非负、有符带符号——自然序即类型序。
                    l.v.compareTo(r.v)
                }

                l is CVal.P && r is CVal.P -> {
                    if (l.type != r.type) throw abort(e.span, "def 求值：编译期整数比较两侧类型不一致")
                    l.v.compareTo(r.v)
                }
                l is CVal.F && r is CVal.F -> l.v.orderedCompare(r.v)
                l is CVal.C && r is CVal.C -> l.v.compareTo(r.v)
                else -> throw abort(e.span, "def 求值：比较操作数类型不匹配")
            }
            // IEEE 无序：任一操作数为 NaN 时，四种关系比较全部为 false。
            if (c == null) return CVal.B(false)
            return CVal.B(
                when (e.op) {
                    BinOp.Lt -> c < 0
                    BinOp.Le -> c <= 0
                    BinOp.Gt -> c > 0
                    else -> c >= 0
                },
            )
        }

        private fun cast(e: CoreCastExpr, v: CVal): CVal {
            val to = e.type as? SemaType.Bits ?: throw abort(e.span, "def 求值：转换目标不是数值类型 $e.type")
            if (v is CVal.P) {
                if (to.arith == NumArith.Float) throw abort(e.span, "def 求值：编译期整数第一版不能直接物化为浮点")
                return when (e.kind) {
                    ConversionKind.ValuePreserving -> {
                        val unsigned = to.arith == NumArith.Unsigned
                        val upper = BigInteger.ONE.shiftLeft(if (unsigned) to.width else to.width - 1)
                        val min = if (unsigned) BigInteger.ZERO else upper.negate()
                        val max = upper.subtract(BigInteger.ONE)
                        if (v.v < min || v.v > max) {
                            throw abort(e.span, "def 求值：编译期整数 ${v.v} 超出 i/u${to.width} 值域，as 不能保值物化")
                        }
                        CVal.I(v.v, to)
                    }

                    ConversionKind.Canonicalizing -> CVal.I(wrap(v.v, to, e.span), to)
                    else -> throw abort(e.span, "def 求值：编译期整数只允许 as/to 物化")
                }
            }
            val targetIsFloat = to.arith == NumArith.Float
            if (e.kind == ConversionKind.Reinterpretation) {
                when {
                    v is CVal.I && targetIsFloat -> {
                        val format = IeeeFormat.fromWidth(to.width)
                        return CVal.F(IeeeValue.fromBits(format, v.v.mod(format.modulus)))
                    }

                    v is CVal.F && !targetIsFloat -> return CVal.I(wrap(v.v.bits, to, e.span), to)
                }
            }
            return when {
                v is CVal.I && !targetIsFloat -> CVal.I(wrap(v.v, to, e.span), to)
                v is CVal.I && targetIsFloat ->
                    CVal.F(IeeeValue.fromInteger(IeeeFormat.fromWidth(to.width), v.v))

                v is CVal.F && targetIsFloat -> {
                    val format = IeeeFormat.fromWidth(to.width)
                    CVal.F(
                        when {
                            v.v.isNaN -> IeeeValue.quietNaN(format)
                            v.v.isInfinite -> IeeeValue.infinity(format, v.v.negative)
                            v.v.isZero -> IeeeValue.zero(format, v.v.negative)
                            else -> IeeeValue.fromRational(format, v.v.toRational()!!)
                        },
                    )
                }

                v is CVal.F -> CVal.I(v.v.toIntegerSaturated(to.width, to.arith == NumArith.Unsigned), to)
                else -> throw abort(e.span, "def 求值：不支持的转换（$v -> $to）")
            }
        }

        private fun literalOf(v: CVal, type: SemaType, span: Span): CoreExpr = when (v) {
            is CVal.I -> CoreIntLit(v.v, null, type, span)
            is CVal.P -> CoreIntLit(v.v, null, v.type, span)
            is CVal.F -> CoreFloatLit(FloatLiteral.Raw(v.v), null, type, span)
            is CVal.B -> if (type == SemaType.Tribool) {
                CoreTriboolLit(Tribool.fromBool(v.v), type, span)
            } else {
                CoreBoolLit(v.v, type, span)
            }
            is CVal.T -> CoreTriboolLit(v.v, type, span)
            is CVal.C -> CoreCharLit(v.v, type, span)
            is CVal.S -> CoreStringLit(v.v, type, span)
            is CVal.A -> CoreArrayLit(v.elems.map { literalOf(it, v.elemType, span) }, type, span)
            is CVal.Struct -> {
                val structName = (type as? SemaType.Struct)?.name
                    ?: throw abort(span, "def 求值：结构体字面量类型不是 struct")
                CoreNewExpr(
                    structName,
                    v.fields.map { entry ->
                        val (fn, cvft) = entry
                        val (cv, ft) = cvft
                        fn to literalOf(cv, ft, span)
                    },
                    type,
                    span,
                )
            }
            CVal.U -> throw abort(span, "def 求值结果为 Unit，没有可折叠的值")
        }
    }
}
