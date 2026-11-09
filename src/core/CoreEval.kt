package lumos.core

import lumos.ast.BinOp
import lumos.ast.Color
import lumos.ast.ConstSymbol
import lumos.ast.FunSymbol
import lumos.ast.NumArith
import lumos.ast.Pattern
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.diag.Span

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
        val defFns = program.functions.filter { it.color == Color.Def }.associateBy { it.name }
        val interpreter = Interpreter(program, defFns, failures)
        // def 是「编译期计算」:定义即求值(eager)。未被引用的 def 常量也求值,
        // 死代码里的编译期错误(除零/递归等)不被掩盖;失败收集后照常中止。
        for (name in defFns.keys.filter { it.startsWith("def.const.") }) {
            try {
                interpreter.invokePublic(defFns.getValue(name), emptyList(), null)
            } catch (a: Abort) {
                // 已记入 failures
            }
        }
        val rewritten = program.functions.map { f ->
            try {
                f.copy(body = interpreter.rewriteBlock(f.body))
            } catch (a: Abort) {
                f
            }
        }
        // 引用闭包:被运行时调用点(直接或经 def 调 def 链)引用的 def 保留并照常发射;
        // 其余 def(只被编译期消费)删除——IR 里没有只折叠不调用的 def 函数体。
        val kept = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        object : CoreWalk() {
            override fun walkExpr(e: CoreExpr) {
                val callee = (e as? CoreCallExpr)?.callee as? CoreNameExpr
                if (callee != null && callee.name in defFns && callee.symbol is FunSymbol) {
                    if (kept.add(callee.name)) queue.addLast(callee.name)
                }
                super.walkExpr(e)
            }
        }.also { w ->
            rewritten.filter { it.color != Color.Def }.forEach { w.walkBlock(it.body) }
        }
        while (queue.isNotEmpty()) {
            val name = queue.removeFirst()
            rewritten.firstOrNull { it.name == name }?.let { fn ->
                object : CoreWalk() {
                    override fun walkExpr(e: CoreExpr) {
                        val callee = (e as? CoreCallExpr)?.callee as? CoreNameExpr
                        if (callee != null && callee.name in defFns && callee.symbol is FunSymbol) {
                            if (kept.add(callee.name)) queue.addLast(callee.name)
                        }
                        super.walkExpr(e)
                    }
                }.also { it.walkBlock(fn.body) }
            }
        }
        val functions = rewritten.filter { it.color != Color.Def || it.name in kept }
        return program.copy(functions = functions) to failures.toList()
    }

    data class EvalFailure(val span: Span, val message: String)

    /** 单点失败即放弃当前函数的重写（violations 非空整个编译中止，无需收集更多）。 */
    private class Abort(val failure: EvalFailure) : RuntimeException()

    private class Interpreter(
        prog: CoreProgram,
        private val defFns: Map<String, CoreFunction>,
        private val failures: MutableCollection<EvalFailure>,
    ) : CoreRewrite(prog) {

        override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> {
            val (pre, e) = super.rewriteExpr(expr)
            if (e is CoreCallExpr && directDefName(e.callee) != null) {
                val name = directDefName(e.callee)!!
                // 实参全部是编译期常量才折叠;含运行时值则保留调用点,
                // def 按普通纯函数运行时调用(纯度由 Check 保证)。
                val args = e.args.map { tryEval(it) }
                if (args.any { it == null }) return pre to e
                return emptyList<CoreStmt>() to literalOf(
                    invoke(defFns.getValue(name), args.filterNotNull(), e.span),
                    e.type,
                    e.span,
                )
            }
            if (e is CoreNameExpr && e.symbol is ConstSymbol) {
                val fn = defFns["def.const.${e.name}"]
                    ?: throw abort(e.span, "def 常量 ${e.name} 没有可求值的定义")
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
            data class I(val v: Long, val bits: SemaType.Bits) : CVal()
            data class F(val v: Double) : CVal()
            data class B(val v: Boolean) : CVal()
            data class C(val v: Int) : CVal()
            data class S(val v: String) : CVal()
            data class A(val elems: List<CVal>, val elemType: SemaType) : CVal()
            object U : CVal()
        }

        private class BreakSignal : RuntimeException(null, null, false, false)

        private class ContinueSignal : RuntimeException(null, null, false, false)

        private class ReturnSignal(val value: CVal) : RuntimeException(null, null, false, false)

        private fun directDefName(callee: CoreExpr): String? =
            (callee as? CoreNameExpr)?.takeIf { it.symbol is FunSymbol }
                ?.let { defFns[it.name]?.name }

        private fun evalCall(name: String, args: List<CoreExpr>, at: CoreExpr): CVal {
            val fn = defFns[name] ?: throw abort(at.span, "def 调用目标 $name 不可求值")
            return invoke(fn, args.map { evalExpr(it) }, at.span)
        }

        fun invokePublic(fn: CoreFunction, args: List<CVal>, span: Span?): CVal =
            invoke(fn, args, span ?: Span.none)

        private fun invoke(fn: CoreFunction, args: List<CVal>, span: Span): CVal {
            if (depth.size >= 64) throw abort(span, "def 求值递归过深（上限 64 层）")
            if (fn.color != Color.Def) throw abort(span, "def 只能调用 def 函数（${fn.name}）")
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
                if (stmt.effect == ExitEffect.Fail) throw abort(stmt.span, "def 求值暂不支持 fail")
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

            else -> throw abort(stmt.span, "def 求值暂支持语句：绑定/赋值/表达式/return/if（得到 ${stmt::class.simpleName}）")
        }

        private fun evalExpr(e: CoreExpr): CVal = when (e) {
            is CoreIntLit -> CVal.I(e.value, e.type as? SemaType.Bits ?: bitsOf(e.type, e.span))
            is CoreFloatLit -> CVal.F(e.value)
            is CoreBoolLit -> CVal.B(e.value)
            is CoreCharLit -> CVal.C(e.value)
            is CoreZeroExpr -> CVal.I(0, bitsOf(e.type, e.span))

            is CoreNameExpr -> evalName(e)

            is CoreUnaryMinus -> when (val v = evalExpr(e.inner)) {
                is CVal.I -> CVal.I(wrap(-v.v, v.bits, e.span), v.bits)
                is CVal.F -> CVal.F(-v.v)
                else -> throw abort(e.span, "def 求值：取负的操作数不是数值")
            }

            is CoreBinaryExpr -> binary(e, evalExpr(e.left), evalExpr(e.right))

            is CoreCastExpr -> cast(e, evalExpr(e.inner))

            is CoreIfExpr -> {
                val c = evalExpr(e.cond) as? CVal.B
                    ?: throw abort(e.span, "def 求值：if 条件不是 bool")
                if (c.v) execBlock(e.thenBlock) else e.elseBlock?.let { execBlock(it) } ?: CVal.U
            }

            is CoreBlockExpr -> execBlock(e.block)

            is CoreStringLit -> CVal.S(e.value)

            is CoreArrayLit -> CVal.A(
                e.elements.map { evalExpr(it) },
                (e.type as? SemaType.Array)?.elem ?: SemaType.I32,
            )

            is CoreIndexExpr -> evalIndex(e)

            is CoreMatchExpr -> {
                val v = evalExpr(e.scrutinee)
                var result: CVal? = null
                for (arm in e.arms) {
                    if (matchPattern(arm.pattern, v)) {
                        result = evalExpr(arm.result)
                        break
                    }
                }
                result ?: throw abort(e.span, "def 求值：match 无匹配分支")
            }

            is CoreCallExpr -> {
                val name = directDefName(e.callee)
                if (name != null) evalCall(name, e.args, e)
                else builtinEval(e) ?: throw abort(e.span, "def 求值暂只支持直接调用 def 函数或 len")
            }

            else -> throw abort(e.span, "def 求值暂不支持表达式 ${e::class.simpleName}")
        }

        /** 名字求值:ConstSymbol 走其合成 def 函数,其余查词法作用域。 */
        private fun evalName(e: CoreNameExpr): CVal = when {
            e.symbol is ConstSymbol -> {
                val fn = defFns["def.const.${e.name}"]
                    ?: throw abort(e.span, "def 常量 ${e.name} 没有可求值的定义")
                invoke(fn, emptyList(), e.span)
            }

            else -> lookup(e.name)
                ?: throw abort(e.span, "def 求值引用了非常量名字 ${e.name}")
        }

        /** 下标求值:数组按元素序;string 按码点序(与运行时 rt_str_at 一致)。 */
        private fun evalIndex(e: CoreIndexExpr): CVal {
            val recv = evalExpr(e.receiver)
            val idx = evalExpr(e.index) as? CVal.I
                ?: throw abort(e.span, "def 求值：下标不是整数")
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
                val c = evalExpr(stmt.cond) as? CVal.B
                    ?: throw abort(stmt.span, "def 求值：循环条件不是 bool")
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

        /** 多分支:顺序取首个命中臂,否则 else 块。 */
        private fun execMulti(stmt: CoreMultiBranch): CVal {
            var result: CVal = CVal.U
            var taken = false
            for (branch in stmt.branches) {
                val c = evalExpr(branch.cond) as? CVal.B
                    ?: throw abort(branch.span, "def 求值：if 条件不是 bool")
                if (c.v) {
                    result = execBlock(branch.block)
                    taken = true
                    break
                }
            }
            if (!taken) stmt.elseBlock?.let { result = execBlock(it) }
            return result
        }

        /** def 域的 match:通配与整数字面量模式;变体/Result 模式报暂不支持。 */
        private fun matchPattern(p: Pattern, v: CVal): Boolean = when (p) {
            is Pattern.Invalid -> throw abort(p.span, "def 求值：不合法的模式字面量")
            is Pattern.Wildcard -> true
            is Pattern.Int -> v is CVal.I && v.v == p.value
            is Pattern.Bool -> v is CVal.B && v.v == p.value
            is Pattern.Char -> v is CVal.C && v.v == p.value
            is Pattern.Range -> v is CVal.I && p.lo <= v.v && v.v < p.hi
            is Pattern.Or -> p.alternatives.any { matchPattern(it, v) }
            is Pattern.Name -> throw abort(p.span, "def 求值暂不支持变体模式（${p.name}）")

            is Pattern.Result -> throw abort(p.span, "def 求值暂不支持 Result 模式")
        }

        /** def 域内的内建:len(数组/字符串)。返回 null 表示不是内建。 */
        private fun builtinEval(e: CoreCallExpr): CVal? {
            val callee = e.callee as? CoreNameExpr ?: return null
            if (callee.symbol !is lumos.ast.BuiltinSymbol) return null
            return when (callee.name) {
                "len" -> when (val recv = evalExpr(e.args.single())) {
                    is CVal.A -> CVal.I(recv.elems.size.toLong(), SemaType.I32 as SemaType.Bits)
                    // 码点数(与运行时 rt_str_len 一致,不是 UTF-16 单位数)。
                    is CVal.S -> CVal.I(recv.v.codePointCount(0, recv.v.length).toLong(), SemaType.I32 as SemaType.Bits)
                    else -> throw abort(e.span, "def 求值：len 的实参不是数组或字符串")
                }

                else -> throw abort(e.span, "def 求值不支持内建 ${callee.name}")
            }
        }

        private fun bitsOf(type: SemaType, span: Span): SemaType.Bits =
            type as? SemaType.Bits ?: throw abort(span, "def 求值期望整数类型，实际 $type")

        /** 按宽度回绕：无符号截断高位，有符号截断后符号扩展（与运行时回绕一致）。 */
        private fun wrap(v: Long, bits: SemaType.Bits, span: Span): Long = when (bits.width) {
            64 -> v
            else -> {
                if (bits.width > 64) throw abort(span, "def 求值第一版只支持不超过 64 位的整数宽度")
                if (bits.arith == NumArith.Unsigned) v and ((1L shl bits.width) - 1)
                else {
                    val sh = 64 - bits.width
                    (v shl sh) shr sh
                }
            }
        }

        private fun binary(e: CoreBinaryExpr, l: CVal, r: CVal): CVal = when (e.op) {
            BinOp.Add -> if (l is CVal.S && r is CVal.S) CVal.S(l.v + r.v) else arith(e, l, r)
            BinOp.Sub, BinOp.Mul, BinOp.Div -> arith(e, l, r)
            BinOp.Mod -> {
                if (l is CVal.I && r is CVal.I) CVal.I(l.v % r.v, l.bits)
                else throw abort(e.span, "def 求值:取模仅支持整数")
            }
            BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor -> bitwise(e, l, r)
            BinOp.Shl, BinOp.Shr -> shift(e, l, r)
            BinOp.Eq, BinOp.Ne -> CVal.B(if (e.op == BinOp.Eq) l == r else l != r)

            BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> compare(e, l, r)
            BinOp.And, BinOp.Or -> {
                val a = l as? CVal.B ?: throw abort(e.span, "def 求值：逻辑运算操作数不是 bool")
                val b = r as? CVal.B ?: throw abort(e.span, "def 求值：逻辑运算操作数不是 bool")
                CVal.B(if (e.op == BinOp.And) a.v && b.v else a.v || b.v)
            }
        }

        private fun arith(e: CoreBinaryExpr, l: CVal, r: CVal): CVal {
            if (l is CVal.F && r is CVal.F) {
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
                BinOp.Div -> {
                    if (b.v == 0L) throw abort(e.span, "def 求值：编译期除零")
                    val q = if (a.bits.arith == NumArith.Unsigned) {
                        java.lang.Long.divideUnsigned(a.v, b.v)
                    } else a.v / b.v
                    q
                }

                else -> throw abort(e.span, "def 求值：不支持的算术")
            }
            return CVal.I(wrap(raw, a.bits, e.span), a.bits)
        }

        private fun bitwise(e: CoreBinaryExpr, l: CVal, r: CVal): CVal {
            val a = l as? CVal.I ?: throw abort(e.span, "def 求值：按位操作数不是整数")
            val b = r as? CVal.I ?: throw abort(e.span, "def 求值：按位操作数不是整数")
            if (a.bits != b.bits) throw abort(e.span, "def 求值：按位两边宽度不一致")
            return CVal.I(
                wrap(
                    when (e.op) {
                        BinOp.BitAnd -> a.v and b.v
                        BinOp.BitOr -> a.v or b.v
                        else -> a.v xor b.v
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
            if (n < 0 || n >= a.bits.width) throw abort(e.span, "def 求值：移位量 $n 越界（0..${a.bits.width - 1}）")
            val raw = if (e.op == BinOp.Shl) {
                a.v shl n.toInt()
            } else {
                if (a.bits.arith == NumArith.Unsigned) a.v ushr n.toInt() else a.v shr n.toInt()
            }
            return CVal.I(wrap(raw, a.bits, e.span), a.bits)
        }

        private fun compare(e: CoreBinaryExpr, l: CVal, r: CVal): CVal {
            val c: Int = when {
                l is CVal.I && r is CVal.I -> {
                    if (l.bits != r.bits) throw abort(e.span, "def 求值：比较两边宽度不一致")
                    // 无符值以 Long 位模式承载,回绕后的高位是数值位:
                    // 必须按无符号序比较(与运行时 Ult/Ugt 一致),否则 5_u64-10_u64
                    // 这类回绕值在编译期与运行时给出相反结果。
                    if (l.bits.arith == NumArith.Unsigned) java.lang.Long.compareUnsigned(l.v, r.v)
                    else l.v.compareTo(r.v)
                }

                l is CVal.F && r is CVal.F -> l.v.compareTo(r.v)
                l is CVal.C && r is CVal.C -> l.v.compareTo(r.v)
                else -> throw abort(e.span, "def 求值：比较操作数类型不匹配")
            }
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
            val to = e.type
            return when {
                v is CVal.I && to is SemaType.Bits && to.arith != NumArith.Float -> {
                    if (to.width > 64) throw abort(e.span, "def 求值第一版只支持不超过 64 位的整数宽度")
                    CVal.I(wrap(v.v, to, e.span), to)
                }

                v is CVal.I && to is SemaType.Bits -> CVal.F(v.v.toDouble())
                v is CVal.F && to is SemaType.Bits && to.arith == NumArith.Float -> CVal.F(v.v)
                v is CVal.F && to is SemaType.Bits -> {
                    val d = v.v
                    if (d > Long.MAX_VALUE.toDouble() || d < Long.MIN_VALUE.toDouble()) {
                        throw abort(e.span, "def 求值：浮点转整数越界")
                    }
                    CVal.I(wrap(d.toLong(), to, e.span), to)
                }

                else -> throw abort(e.span, "def 求值：不支持的转换（$v -> $to）")
            }
        }

        private fun literalOf(v: CVal, type: SemaType, span: Span): CoreExpr = when (v) {
            is CVal.I -> CoreIntLit(v.v, null, type, span)
            is CVal.F -> CoreFloatLit(v.v, null, type, span)
            is CVal.B -> CoreBoolLit(v.v, type, span)
            is CVal.C -> CoreCharLit(v.v.toInt(), type, span)
            is CVal.S -> CoreStringLit(v.v, type, span)
            is CVal.A -> CoreArrayLit(v.elems.map { literalOf(it, v.elemType, span) }, type, span)
            CVal.U -> throw abort(span, "def 求值结果为 Unit，没有可折叠的值")
        }
    }
}
