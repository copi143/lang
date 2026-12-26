package lumos.core.passes

import java.math.BigInteger

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.FunSymbol
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.proof.ProofResult
import lumos.proof.range.BoundsProof
import lumos.proof.range.Range
import lumos.proof.range.RangeEnvironment

/**
 * 边界证明(P2 第一批:结构化归纳变量 + len/常量事实追踪)。
 *
 * 识别形态:
 *
 *   var i = init                // init 可证 >= 0
 *   while i < bound {           // Lt;Le 仅限常量/区间界(len 界拒绝 Le);翻向 bound > i 等价
 *     ... xs[i] ...             // 读/写均打标
 *     i = i + 1                 // step 恰为该步进
 *   }
 *
 * 当 init >= 0 且 bound <= len(xs) 均可证时,body 内的 xs[i] 读(CoreIndexExpr)
 * 与写(CoreIndexLValue)就地置 boundsProven,lowering 跳过冗余的边界检查
 * (消除形态见 LowerInlineAccess.arraySlotUnchecked)。for i in 0..n 经
 * LowerFor 下降后形态同构,自动命中(0..len(xs) 是典型)。
 *
 * 证明要素(保守纪律:任何一环不命中即放弃,保持运行期检查,语义不变):
 * - i 是 var,step 恰为 i = i + k(k ≥ 0 字面量,或循环域内未被重绑且值域
 *   可证 ≥ 0 的名字;或 k + i;自增即 k = 1 特例),body(含嵌套 lambda 体)
 *   内无对 i 的旁写;
 * - bound 即 len(xs) 调用,或 val 名经事实表追到 len(xs),或常量 k
 *   (此时打标点要求接收者是定长 [T, n] 且 n >= k);
 * - xs 自 len 快照点到循环结束不被重绑:val 天然满足;var 的任何重绑都先让旧事实
 *   失效(含别的名字里 len(xs) 的快照),循环体/步进内的重绑在证明时点名排除;
 * - len 快照与循环证明都按**绑定实例**关联(不是按名字):下标或数组在证明生效的
 *   区间里被重绑、或被内层作用域的同名声明遮蔽,当前可见的绑定就不是证明时的
 *   那一个,证明不再命中。按名字匹配时,`val n = len(a)` 之后的 `a = array(2)`、
 *   以及循环体里的 `val i = 100`,都会让证明套到另一个数组或另一个变量上。
 * - init >= 0:常量 >= 0 / val 链到常量 >= 0 / len(...)(恒非负)。
 *
 * 分支守卫(所有函数;下标非负须由同一条件的合取项、绑定事实或无符号类型给出):
 *
 *   if i >= 0 && i < len(a) { … a[i] … }    // 读与写均打标;翻向 len(a) > i 等价
 *   if i >= 0 && i <= len(a) - 1 { … }      // i <= len(a) 不蕴含在界(i == len 即越界),不识别
 *   assert i >= 0 && i < len(a)             // assert 之后到作用域出口
 *
 * 证明只在守卫为真的分支块内生效(assert 形态保持到作用域出口),按判定守卫时两个名字的
 * 绑定实例匹配:块内重绑 i 或 a 即不再命中。
 *
 * 管线位置:LowerFor 之后、Anf 之前——cond 仍是源表达式树(Anf 会把
 * 比较拆成临时绑定并包 BlockExpr,模式匹配将失真)。标记型 pass:
 * 不改结构,不设前置语句,CoreForm 保持 ForLowered。
 */
class BoundsProve(private val program: CoreProgram) {

    /** 函数名 -> 各形参是否非 Val（rw / var 实参可写回重绑，需令数组长度与值事实失效）。 */
    private val nonValParamFlags: Map<String, List<Boolean>> =
        program.functions.associate { fn -> fn.name to fn.params.map { it.kind != BindKind.Val } }

    /** 一次调用中被传给 rw/var 形参的裸名实参列表（可能被被调方重绑）。 */
    private fun callWrittenArgNames(call: CoreCallExpr): List<String> {
        val callee = call.callee as? CoreNameExpr ?: return emptyList()
        val flags = (callee.symbol as? FunSymbol)?.paramKinds?.takeIf { it.isNotEmpty() }?.map { it != BindKind.Val }
            ?: nonValParamFlags[callee.name]
            ?: return emptyList()
        if (flags.none { it }) return emptyList()
        val out = ArrayList<String>()
        call.args.forEachIndexed { i, arg ->
            if (flags.getOrNull(i) == true) (arg as? CoreNameExpr)?.name?.let(out::add)
        }
        return out
    }

    fun lower(): CoreProgram {
        for (fn in program.functions) {
            // 泛型模板与具体函数同样分析(打标只依赖 0<=i<len,与元素类型无关;
            // 单态化深拷贝经构造参数透传标记)。
            FnProve().run(fn)
        }
        return program
    }

    /**
     * 边界可信判定(F3-D,Versionize 的决策源):把参数的长度事实带入后对
     * [fn] 重跑一遍边界证明,**在树上打标**,返回该参数的全部下标节点
     * (`CoreIndexExpr` / `CoreIndexLValue`)集合——调用方据"是否全部
     * boundsProven"决定是否生成免检查版本。数组参数名 → 长度 k 的映射
     * [arrayLens];[paramRanges] 是参数的区间前提(如 `@requires(i < len(xs))`
     * 配合 len = k 收出的下标区间,Versionize 从契约谓词收窄得到),FnProve
     * 把它作为参数初值事实参与下标证明;调用方必须传 fn 的**副本**(判定同时
     * 在副本上打标,原版树不受影响——原版的证明已由 lower() 完成,这里是
     * 叠加判定)。
     */
    fun proveWith(
        fn: CoreFunction,
        arrayLens: Map<String, BigInteger>,
        paramRanges: Map<String, Pair<BigInteger, BigInteger>> = emptyMap(),
    ): Set<Any> {
        if (arrayLens.isEmpty()) return emptySet()
        val nodes = mutableSetOf<Any>()
        val param = arrayLens.keys.singleOrNull() ?: error("BoundsProve: 边界可信一次只带一个参数的长度事实")
        val k = arrayLens.getValue(param)
        val prove = FnProve(param, k, paramRanges)
        prove.run(fn)
        object : CoreWalk() {
            override fun walkExpr(e: CoreExpr) {
                if (e is CoreIndexExpr && (e.receiver as? CoreNameExpr)?.name == param) nodes += e
                super.walkExpr(e)
            }

            override fun walkLValue(lv: CoreLValue) {
                if (lv is CoreIndexLValue && (lv.receiver as? CoreNameLValue)?.name == param) nodes += lv
                super.walkLValue(lv)
            }
        }.walkBlock(fn.body)
        return nodes
    }

    /** 绑定的值事实(仅 val 绑定与 init 时刻的 var 有意义)。 */
    private sealed interface ValueFact {
        data class Const(val v: BigInteger) : ValueFact

        /** 取快照时 [array] 这个名字指着的数组的长度;[binding] 是当时的绑定实例,
         *  该名之后被重绑或被遮蔽,快照就不再描述当前可见的数组。 */
        data class LenOf(val array: String, val binding: Binding?) : ValueFact
        /** Check/ValueFlow 证明的非空半开整数区间 [lo, hi)。 */
        data class Range(val lo: BigInteger, val hi: BigInteger) : ValueFact
        data object Unknown : ValueFact
    }

    private data class Binding(
        val kind: BindKind,
        val type: SemaType,
        /** 绑定值的事实;var 随后续重绑失效(顺序流即时改写为 Unknown)。 */
        val initFact: ValueFact,
        /** array(k) 构造的长度事实(bind init 是 array 内建调用时为 k):
         *  bound 常量打标的依据之一(xs = array(1000) 的长度恰是 1000,
         *  非定长 [T] 也能证 bound <= len)。 */
        val arrayLen: BigInteger? = null,
    )

    /** 循环证明结果:生效证明 + body 内证明生效的前缀语句数。 */
    private data class LoopProof(val proofs: List<Proof>, val prefix: Int)

    /**
     * 循环归纳证明的生效项:下标变量 -> 上界来源。证明记着判定时下标(与数组)名字的绑定实例,
     * 打标点按实例匹配:区间内该名被重绑、或被内层作用域的同名声明遮蔽,可见的绑定就换了,
     * 证明不再命中。[idxBind] 为 null 表示判定时该名字不可见,同样不命中。
     */
    private sealed interface Proof {
        /** bound 追到 len(array):打标点要求接收者就是该数组当时的绑定。 */
        data class UpToLen(val idx: String, val array: String, val idxBind: Binding? = null, val arrayBind: Binding? = null) : Proof {
            override fun resolve(lookup: (String) -> Binding?): Proof = copy(idxBind = lookup(idx), arrayBind = lookup(array))
        }

        /** bound 是常量 k:打标点要求接收者是定长 [T, n] 且 n >= k。 */
        data class UpToConst(val idx: String, val bound: BigInteger, val idxBind: Binding? = null) : Proof {
            override fun resolve(lookup: (String) -> Binding?): Proof = copy(idxBind = lookup(idx))
        }

        /**
         * 分支守卫 `idx < len(array)` 在该分支块内成立。[idxBind]/[arrayBind] 是判定守卫时两个名字
         * 的绑定,任一被重绑(绑定换新实例)即不再匹配;下标非负由同一条件的合取项给出时
         * [nonNegByGuard] 为 true,否则按绑定事实或无符号类型判定。
         */
        data class GuardUpToLen(
            val idx: String,
            val array: String,
            val idxBind: Binding?,
            val arrayBind: Binding?,
            val nonNegByGuard: Boolean,
        ) : Proof {
            override fun resolve(lookup: (String) -> Binding?): Proof = this
        }

        /** 把只带名字的循环证明对应到此刻可见的绑定实例。 */
        fun resolve(lookup: (String) -> Binding?): Proof
    }

    private inner class FnProve(
        private val trustedParam: String? = null,
        private val trustedLen: BigInteger? = null,
        private val paramRanges: Map<String, Pair<BigInteger, BigInteger>> = emptyMap(),
    ) {
        private val scopes = ArrayDeque<MutableMap<String, Binding>>()
        private val proofs = ArrayDeque<Proof>()

        fun run(fn: CoreFunction) {
            scopes.addLast(mutableMapOf())
            // 参数是绑定:val 参数不可重绑(可作 LenOf 目标),inout(var)按可写处理。
            for (p in fn.params) {
                // 边界可信判定(F3-D):调用方带入的长度事实——该数组参数的
                // arrayLen 就是 k,常量下标/UpToConst 循环由此可证。
                val len = if (p.name == trustedParam) trustedLen else null
                // 契约区间前提(如 @requires(i < len(xs)) 收出的下标区间):
                // ValueFact.Range 是半开 [lo, hi),闭区间入参转为 hi + 1。
                val fact = paramRanges[p.name]?.let { (lo, hi) ->
                    ValueFact.Range(lo, hi + BigInteger.ONE) as ValueFact
                } ?: ValueFact.Unknown
                scopes.last()[p.name] = Binding(p.kind, p.type, fact, len)
            }
            block(fn.body, scoped = false)
        }

        private fun lookup(name: String): Binding? {
            for (s in scopes.asReversed()) s[name]?.let { return it }
            return null
        }

        /** 赋值更新名字当前可见的绑定:外层变量在块内赋值也更新外层,不制造内层影子。 */
        private fun assignBinding(name: String, binding: Binding) {
            for (s in scopes.asReversed()) {
                if (name in s) {
                    s[name] = binding
                    return
                }
            }
            scopes.last()[name] = binding
        }

        // ---------------------------------------------------------------- 语句

        private fun block(b: CoreBlock, scoped: Boolean = true) {
            if (scoped) scopes.addLast(mutableMapOf())
            // assert 保持的守卫证明只在本块内有效,出口即撤。
            val base = proofs.size
            for (s in b.stmts) stmt(s)
            while (proofs.size > base) proofs.removeLast()
            if (scoped) scopes.removeLast()
        }

        private fun stmt(s: CoreStmt) {
            when (s) {
                is CoreBindStmt -> {
                    expr(s.value)
                    scopes.last()[s.name] = Binding(s.kind, s.value.type, factWithRange(s.value, s.provenRange), arrayLenOf(s.value))
                }

                is CoreAssignStmt -> {
                    lvalue(s.target)
                    expr(s.value)
                    // 裸名字赋值是重绑:先让旧事实失效,再按 RHS 可证的程度写新事实(如循环
                    // 计数重置 i = 0——读循环的归纳变量初值由此可证),不可证就停在失效。
                    // 失效对每个分支都要做:名字换到了新值,别的名字里 len(该名) 的快照
                    // (val n = len(a) 之后 a = array(2))不再描述它——只更新不失效时,
                    // 旧快照会被当成新数组的长度用于循环证明。
                    // 下标/字段写不改长度,不算重绑。
                    (s.target as? CoreNameLValue)?.let { t ->
                        val fact = factWithRange(s.value, s.provenRange)
                        val len = arrayLenOf(s.value)
                        val cur = lookup(t.name)
                        invalidate(t.name)
                        when {
                            fact != ValueFact.Unknown ->
                                assignBinding(
                                    t.name,
                                    Binding(
                                        cur?.kind ?: BindKind.Var,
                                        cur?.type ?: s.value.type,
                                        fact,
                                        len,
                                    ),
                                )
                            // array(k) 赋值:factOf 不认构造调用(值事实
                            // Unknown),但长度事实可证——保留长度、失效值。
                            len != null ->
                                assignBinding(
                                    t.name,
                                    Binding(
                                        cur?.kind ?: BindKind.Var,
                                        cur?.type ?: s.value.type,
                                        ValueFact.Unknown,
                                        len,
                                    ),
                                )
                            else -> invalidate(t.name)
                        }
                    }
                }

                is CoreWhileStmt -> whileStmt(s)

                is CoreScopeStmt -> block(s.block)

                is CoreMultiBranch -> {
                    // assert 展开(单臂空块、else 为纯 trap):守卫为假即已发散,守卫证明保持到作用域出口。
                    val keepsGuards = isAssertShape(s)
                    for (b in s.branches) {
                        expr(b.cond)
                        val guards = lenGuardProofs(b.cond, b.block)
                        proofs.addAll(guards)
                        block(b.block)
                        if (!keepsGuards) repeat(guards.size) { proofs.removeLast() }
                    }
                    s.elseBlock?.let(::block)
                    // 分支内被重绑的名字在合并后事实失效(保守:不区分分支命中)。
                    for (name in collectRebinds(s)) invalidate(name)
                }

                is CoreExprStmt -> expr(s.expr)
                is CoreExitStmt -> s.value?.let(::expr)
                is CoreBreakStmt, is CoreContinueStmt -> {}
                // 已过 LowerFor;防御性递归(链序变动时不静默漏扫)。
                is CoreForStmt -> {
                    expr(s.start)
                    s.end?.let(::expr)
                    block(s.body)
                }
            }
        }

        /**
         * 归纳循环证明。cond 先按外层上下文递归(其中的下标不享受本循环证明);
         * body 的证明生效区间按语句序:遇到对归纳变量的写入(典型为尾部
         * i = i + 1)即止——其后的语句看到的已是新值,不保证 < bound。
         * step 不打标(保守——第一批没有 step 内下标的需求)。
         * 循环结束后,全域内被重绑的名字事实失效。
         */
        private fun whileStmt(s: CoreWhileStmt) {
            val rebinds = collectRebinds(s)
            // 先基于循环入口前的初值事实识别归纳循环，再在检查 cond/body 前失效循环内被重绑的变量
            // （防止在循环内被重绑为更短数组的 var 数组仍沿用循环前的旧 arrayLen）。
            val loop = analyzeLoop(s)
            for (name in rebinds) invalidate(name)
            expr(s.cond)
            // 手工拆 block 的遍历:证明只在 body 的前缀语句生效,作用域仍包全程。
            scopes.addLast(mutableMapOf())
            val base = proofs.size
            var idx = 0
            if (loop != null) {
                // 绑定实例在重绑失效之后取:循环变量自己就在失效名单里,失效会换新实例。
                proofs.addAll(loop.proofs.map { it.resolve(::lookup) })
                while (idx < loop.prefix) {
                    stmt(s.body.stmts[idx])
                    idx++
                }
                repeat(loop.proofs.size) { proofs.removeLast() }
            }
            while (idx < s.body.stmts.size) {
                stmt(s.body.stmts[idx])
                idx++
            }
            scopes.removeLast()
            s.step?.let { block(it) }
            for (name in rebinds) invalidate(name)
            // 循环体内 assert 保持的守卫证明不带出循环。
            while (proofs.size > base) proofs.removeLast()
        }

        /** assert 展开形态:单臂、臂内为空、else 是单条 trap 语句(else 缺省时守卫为假直接落到后续代码,不能保持)。 */
        private fun isAssertShape(s: CoreMultiBranch): Boolean =
            s.branches.size == 1 && s.branches.single().block.stmts.isEmpty() &&
                ((s.elseBlock?.stmts?.singleOrNull() as? CoreExprStmt)?.expr is CoreTrapExpr)

        /** 条件的合取项(`a && b && c` 展平;其他形态是单项)。 */
        private fun conjuncts(cond: CoreExpr?): List<CoreExpr> {
            val b = cond as? CoreBinaryExpr ?: return listOfNotNull(cond)
            if (b.op != BinOp.BoolAnd) return listOf(cond)
            return conjuncts(b.left) + conjuncts(b.right)
        }

        /** 合取项是否给出 `i >= 0`(`i >= 0` 或 `0 <= i`)。 */
        private fun nonNegGuardName(part: CoreExpr): String? {
            val b = part as? CoreBinaryExpr ?: return null
            if (b.op == BinOp.Ge) {
                val name = (b.left as? CoreNameExpr)?.name
                if (name != null && (factOf(b.right) as? ValueFact.Const)?.v == BigInteger.ZERO) return name
            }
            if (b.op == BinOp.Le) {
                val name = (b.right as? CoreNameExpr)?.name
                if (name != null && (factOf(b.left) as? ValueFact.Const)?.v == BigInteger.ZERO) return name
            }
            return null
        }

        /**
         * `i < B`(或 `i <= B`)是否蕴含 `i < len(数组)`:B 是 `len(数组)` 时仅 `<` 成立
         * (`i <= len` 允许 i == len,即越界);B 是 `len(数组) - k`(k ≥ 1)时两者皆成立。
         */
        private fun impliedByLen(op: BinOp, bound: CoreExpr): String? {
            (factOf(bound) as? ValueFact.LenOf)?.let {
                return if (op == BinOp.Lt && liveLenSource(it) != null) it.array else null
            }
            val sub = bound as? CoreBinaryExpr ?: return null
            if (sub.op != BinOp.Sub) return null
            val array = (factOf(sub.left) as? ValueFact.LenOf)?.takeIf { liveLenSource(it) != null }?.array ?: return null
            val k = (sub.right as? CoreIntLit)?.value ?: return null
            return when {
                k.signum() >= 1 -> array
                k.signum() == 0 && op == BinOp.Lt -> array
                else -> null
            }
        }

        /** 合取项是否形如 `i < len(a)`、`i <= len(a) - 1` 或其翻向 `len(a) > i`;返回 (下标名, 数组名)。 */
        private fun lenUpperBoundOf(part: CoreExpr): Pair<String, String>? {
            val b = part as? CoreBinaryExpr ?: return null
            when (b.op) {
                BinOp.Lt -> (b.left as? CoreNameExpr)?.name?.let { i -> impliedByLen(BinOp.Lt, b.right)?.let { return i to it } }
                BinOp.Le -> (b.left as? CoreNameExpr)?.name?.let { i -> impliedByLen(BinOp.Le, b.right)?.let { return i to it } }
                // 翻向:len(a) > i 即 i < len(a);len(a) >= i 即 i <= len(a)。
                BinOp.Gt -> (b.right as? CoreNameExpr)?.name?.let { i -> impliedByLen(BinOp.Lt, b.left)?.let { return i to it } }
                BinOp.Ge -> (b.right as? CoreNameExpr)?.name?.let { i -> impliedByLen(BinOp.Le, b.left)?.let { return i to it } }
                else -> Unit
            }
            return null
        }

        /**
         * 分支守卫给出的 `i < len(a)` 证明。下标非负须由同一条件的合取项、绑定事实(常量/len/区间下界)
         * 或无符号类型给出;分支块内重绑 i 或 a 则放弃(证明按绑定实例匹配,这里提前排除)。
         */
        private fun lenGuardProofs(cond: CoreExpr?, block: CoreBlock): List<Proof> {
            val parts = conjuncts(cond)
            val nonNegNames = parts.mapNotNull(::nonNegGuardName).toSet()
            val rebinds = collectRebinds(block)
            val out = mutableListOf<Proof>()
            for (part in parts) {
                val (i, xs) = lenUpperBoundOf(part) ?: continue
                val iBind = lookup(i)
                if (i in rebinds || xs in rebinds) continue
                val byGuard = i in nonNegNames
                val byType = (iBind?.type as? SemaType.Bits)?.arith == NumArith.Unsigned
                val byFact = provablyNonNeg(iBind?.initFact ?: ValueFact.Unknown)
                if (!byGuard && !byType && !byFact) continue
                out += Proof.GuardUpToLen(i, xs, iBind, lookup(xs), byGuard)
            }
            return out
        }

        /** 重绑失效:该名的事实归零;所有 LenOf(该名) 事实一并归零
         *  (数组换对象后,旧 len 快照不再描述现值)。 */
        private fun invalidate(name: String) {
            for (s in scopes) {
                // arrayLen 一并失效:重绑后数组的长度事实不随 copy 泄漏
                // (xs = array(500) 后 bound=1000 的循环若沿用旧 1000 即误证)。
                s[name]?.let { s[name] = it.copy(initFact = ValueFact.Unknown, arrayLen = null) }
                for ((n, b) in s) {
                    if ((b.initFact as? ValueFact.LenOf)?.array == name) {
                        s[n] = b.copy(initFact = ValueFact.Unknown)
                    }
                }
            }
        }

        /** len 快照此刻仍描述的名字对应的可见绑定;快照之后该名被重绑或被遮蔽则返回 null。 */
        private fun liveLenSource(snapshot: ValueFact.LenOf): Binding? =
            lookup(snapshot.array)?.takeIf { it === snapshot.binding }

        // ---------------------------------------------------------------- 表达式

        private fun expr(e: CoreExpr) {
            when (e) {
                is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit, is CoreTriboolLit,
                is CoreZeroExpr, is CoreNameExpr, is CoreFnAddrExpr, is CoreTrapExpr -> {}

                is CoreIndexExpr -> {
                    expr(e.receiver)
                    val xs = (e.receiver as? CoreNameExpr)?.name
                    val preBind = xs?.let(::lookup)
                    val preLen = effectiveArrayLen(e.receiver.type, preBind)
                    val indexRebindsXs = xs != null && xs in collectRebinds(e.index)
                    expr(e.index)
                    val i = (e.index as? CoreNameExpr)?.name
                    if (xs != null && i != null && !indexRebindsXs && matchProof(xs, i, preBind)) {
                        e.boundsProven = true
                    }
                    // 常量 / ValueFlow 区间下标（定长 [T, N]、mut([T, N])、array(k)、#[…] 或 F3-D trustedLen）。
                    if (!indexRebindsXs && preLen != null && provesIndexInLen(e.index, e.receiver, e.indexRange, preLen)) {
                        e.boundsProven = true
                    }
                }

                is CoreTagExpr -> expr(e.value)
                is CorePayloadExpr -> expr(e.value)
                is CoreMutNewExpr -> expr(e.value)
                is CoreMapLit -> e.entries.forEach { expr(it.first); expr(it.second) }
                is CoreBinaryExpr -> {
                    expr(e.left); expr(e.right)
                }

                is CoreUnaryMinus -> expr(e.inner)
                is CoreCastExpr -> {
                    expr(e.inner); e.dynBound?.let(::expr)
                }

                is CoreFieldExpr -> expr(e.receiver)
                is CoreDerefExpr -> expr(e.receiver)
                is CoreCallExpr -> {
                    expr(e.callee); e.args.forEach(::expr)
                    for (written in callWrittenArgNames(e)) invalidate(written)
                }

                is CoreDispatchCall -> e.args.forEach(::expr)
                is CoreNewExpr -> e.fields.forEach { expr(it.second) }
                is CoreArrayLit -> e.elements.forEach(::expr)
                is CoreMatchExpr -> {
                    expr(e.scrutinee)
                    e.arms.forEach {
                        it.guard?.let(::expr)
                        expr(it.result)
                    }
                    for (name in collectRebinds(e)) invalidate(name)
                }

                is CoreCatchExpr -> {
                    expr(e.left); expr(e.right)
                    for (name in collectRebinds(e)) invalidate(name)
                }

                is CoreIfExpr -> {
                    expr(e.cond)
                    block(e.thenBlock)
                    e.elseBlock?.let(::block)
                    for (name in collectRebinds(e)) invalidate(name)
                }

                is CoreBlockExpr -> block(e.block)
                is CoreFailExpr -> e.value?.let(::expr)
                is CoreResultExpr -> e.args.forEach(::expr)
                is CoreLambdaExpr -> {
                    // 捕获是值快照:lambda 体按独立作用域遍历(体内写入不影响
                    // 外层绑定;对归纳变量的旁写由 collectRebinds 穿入捕获)。
                    block(e.body)
                    e.tailExpr?.let(::expr)
                }
            }
        }

        private fun lvalue(lv: CoreLValue) {
            when (lv) {
                is CoreNameLValue -> {}
                is CoreFieldLValue -> lvalue(lv.receiver)
                is CoreIndexLValue -> {
                    lvalue(lv.receiver)
                    // 第一批只证裸名接收者(字段链 xs.buf[i] 的 len 归属另行分析)。
                    val xs = (lv.receiver as? CoreNameLValue)?.name
                    val preBind = xs?.let(::lookup)
                    val preLen = effectiveArrayLen(preBind?.type, preBind)
                    val indexRebindsXs = xs != null && xs in collectRebinds(lv.index)
                    expr(lv.index)
                    val i = (lv.index as? CoreNameExpr)?.name
                    if (xs != null && i != null && !indexRebindsXs && matchProof(xs, i, preBind)) {
                        lv.boundsProven = true
                    }
                    // 常量 / ValueFlow 区间下标（定长 [T, N]、mut([T, N])、array(k)、#[…] 或 F3-D trustedLen）。
                    if (!indexRebindsXs && preLen != null && provesIndexInLen(lv.index, lv.receiver, lv.indexRange, preLen)) {
                        lv.boundsProven = true
                    }
                }

                is CoreDerefLValue -> expr(lv.expr)
            }
        }

        // ---------------------------------------------------------------- 证明

        /** 托管数组（定长 [T, N]、mut([T, N]) 或已知 arrayLen 的 [T]）的有效长度。 */
        private fun effectiveArrayLen(recvType: SemaType?, bind: Binding?): BigInteger? = when (recvType) {
            is SemaType.Array if recvType.dynBound == null ->
                recvType.size?.let { BigInteger.valueOf(it.toLong()) } ?: bind?.arrayLen
            is SemaType.Mut -> (recvType.elem as? SemaType.Array)
                ?.takeIf { it.dynBound == null && it.size != null }
                ?.size?.let { BigInteger.valueOf(it.toLong()) }
            else -> null
        }

        /** 下标可证落在 [0, len) 内；判定式统一收敛到 proof/range 的 BoundsProof。 */
        private fun provesIndexInLen(
            index: CoreExpr,
            receiver: CoreNode,
            indexRange: Pair<BigInteger, BigInteger>?,
            len: BigInteger,
        ): Boolean {
            if (len.signum() <= 0) return false
            val range = indexRangeOf(index, indexRange)
            return BoundsProof.proveIndex(index, receiver, range, len) is ProofResult.Proven
        }

        /**
         * BoundsProve 的既有事实归约为统一 Range；未知值保持全域，由共享内核拒绝。
         * 两个来源都是真值域的超集:Check/ValueFlow 的 indexRange 与 proveWith
         * 注入的参数区间前提(如 @requires 收窄)取交集——全域的 indexRange
         * 不得压过更精确的契约前提。
         */
        private fun indexRangeOf(index: CoreExpr, indexRange: Pair<BigInteger, BigInteger>?): Range {
            val fromIndexRange = indexRange?.let { (lo, hi) ->
                Range(lumos.proof.range.Bound.Finite(lo), lumos.proof.range.Bound.Finite(hi.dec()))
            }
            val fromFact = when (val fact = factOf(index)) {
                is ValueFact.Const -> Range.singleton(fact.v)
                is ValueFact.Range -> Range(
                    lumos.proof.range.Bound.Finite(fact.lo),
                    lumos.proof.range.Bound.Finite(fact.hi.dec()),
                )
                else -> null
            }
            return when {
                fromIndexRange != null && fromFact != null -> fromIndexRange.intersect(fromFact)
                fromIndexRange != null -> fromIndexRange
                fromFact != null -> fromFact
                else -> RangeEnvironment.fullRange(index.type)
            }
        }

        /** 证明命中判定:下标与数组都还是证明时的那个绑定(未被重绑、未被同名遮蔽),
         *  且按上界来源核对数组(定长容量 / array(k) 构造的长度事实)。 */
        private fun matchProof(xs: String, i: String, bind: Binding?): Boolean = proofs.any { p ->
            when (p) {
                is Proof.UpToLen -> p.idx == i && p.array == xs && lookup(i) === p.idxBind && lookup(xs) === p.arrayBind
                is Proof.UpToConst -> {
                    p.idx == i && lookup(i) === p.idxBind && p.bound.signum() >= 0 && when {
                        // 定长 [T, n]:容量 >= bound。
                        (bind?.type as? SemaType.Array)?.size != null -> {
                            val size = (bind.type as SemaType.Array).size!!
                            BigInteger.valueOf(size.toLong()) >= p.bound
                        }
                        // array(k) 构造:长度事实 >= bound(xs = array(1000) 的
                        // 长度恰是 1000,非定长 [T] 同样可证)。
                        bind?.arrayLen != null -> bind.arrayLen >= p.bound
                        else -> false
                    }
                }

                // 分支守卫:下标与数组都还是守卫判定时的那个绑定(未被重绑),下标非负成立。
                is Proof.GuardUpToLen ->
                    p.idx == i && p.array == xs && lookup(i) === p.idxBind && lookup(xs) === p.arrayBind &&
                        (p.nonNegByGuard || (lookup(i)?.type as? SemaType.Bits)?.arith == NumArith.Unsigned ||
                            provablyNonNeg(lookup(i)?.initFact ?: ValueFact.Unknown))
            }
        }

        /**
         * 识别 while 归纳循环(不满足任一要素即 null)。
         *
         * 循环变量在比较左侧;在右侧(左侧为非名字表达式,如 `len(xs) > i`)
         * 等价翻向,翻向后仅认 `<`(与 CheckedArithmetic 的候选解释不同口径:
         * 两侧皆名字的歧义形态保持保守拒绝)。
         *
         * 条件界支持 `<` 与 `≤`:`≤` 仅限常量/区间界(`i ≤ v` ⇒ `i < v + 1`),
         * `len(...)` 界拒绝 `≤`(`i ≤ len` 不蕴含 `i < len`,i = len 即越界)。
         *
         * 归纳变量的写入约束分两形态:
         * - 带 step(LowerFor 产物):step 恰为 i = i + k(k ≥ 0 字面量或值域
         *   可证 ≥ 0 的稳定名,见 [matchStep]),body 无 i 旁写,证明覆盖 body 全程;
         * - 手写 while(step == null):body 内至多一次 i 写入,且必须是
         *   尾部 i = i + k(同 [matchStep] 的步长口径)——证明只覆盖该写入
         *   之前的语句(其后的语句看到的已是新值);无写入则覆盖全程(只读循环 i 不变)。
         */
        private fun analyzeLoop(s: CoreWhileStmt): LoopProof? {
            val cond = s.cond as? CoreBinaryExpr ?: return null
            // 循环变量在比较左侧;在右侧(左侧为非名字表达式,如 len(xs) > i)
            // 时等价翻向——翻向后仅认 <(≥ 翻成 ≤,不在第一批,与左侧形态同)。
            // 两侧皆名字保持保守:左侧按变量解释,其 op 非 < 即放弃(歧义消解
            // 交给界重绑守卫兜底,与 CheckedArithmetic 的候选解释不同口径)。
            val leftName = cond.left as? CoreNameExpr
            val op: BinOp
            val i: String
            when {
                leftName != null -> {
                    if (cond.op != BinOp.Lt && cond.op != BinOp.Le) return null
                    op = cond.op
                    i = leftName.name
                }
                cond.op == BinOp.Gt -> {
                    op = BinOp.Lt
                    i = (cond.right as? CoreNameExpr)?.name ?: return null
                }
                else -> return null
            }
            val boundExpr: CoreExpr = if (leftName != null) cond.right else cond.left
            val iBind = lookup(i) ?: return null
            if (!provablyNonNeg(iBind.initFact)) return null
            // 循环域内的重绑:先于 step 匹配计算——命名步长不得在循环域内被
            // 重绑(值跨迭代恒定);bound 自身若在循环内被改写(如 var n += 100),
            // 以及 LenOf 来源的 xs 若被重绑,均放弃证明。
            val rebinds = collectRebinds(s)

            val bodySize = s.body.stmts.size
            val prefix: Int = if (s.step != null) {
                if (iBind.kind != BindKind.Var) return null
                if (!matchStep(s.step, i, rebinds)) return null
                // body(含嵌套 lambda)内对 i 的旁写会使归纳失效。
                if (collectRebinds(s.body).contains(i)) return null
                bodySize
            } else {
                val writes = s.body.stmts.mapIndexedNotNull { pos, st ->
                    if (collectRebinds(st).contains(i)) pos else null
                }
                when {
                    writes.isEmpty() -> bodySize
                    // 唯一写入在尾部且恰为步进:前缀生效。
                    iBind.kind == BindKind.Var && writes.size == 1 && writes[0] == bodySize - 1 &&
                        matchStep(CoreBlock(listOf(s.body.stmts.last()), s.body.span), i, rebinds) -> bodySize - 1

                    else -> return null
                }
            }

            val boundName = (boundExpr as? CoreNameExpr)?.name
            if (boundName != null && boundName in rebinds) return null
            val proofs = when (val bound = factOf(boundExpr)) {
                is ValueFact.LenOf -> {
                    // Le 配 LenOf 不健全:i ≤ len 不蕴含 i < len(i = len 即越界),仅认 Lt。
                    if (op != BinOp.Lt) return null
                    // 快照之后该名已被重绑:它描述的是旧数组,不能当作当前数组的长度。
                    val xsBind = liveLenSource(bound) ?: return null
                    if (xsBind.type !is SemaType.Array) return null
                    if (rebinds.contains(bound.array)) return null
                    listOf(Proof.UpToLen(i, bound.array))
                }

                // UpToConst 语义是 i < bound:Le 界收缩一格(i ≤ v ⇒ i < v + 1)。
                is ValueFact.Const -> listOf(
                    Proof.UpToConst(i, bound.v + if (op == BinOp.Le) BigInteger.ONE else BigInteger.ZERO),
                )
                // ValueFlow 证明 bound < hi（即 bound <= hi - 1）:
                // Lt → i < bound ≤ hi - 1 蕴含 i < hi - 1;Le → i ≤ bound < hi 蕴含 i < hi。
                is ValueFact.Range if bound.hi > BigInteger.ZERO ->
                    listOf(Proof.UpToConst(i, if (op == BinOp.Le) bound.hi else bound.hi - BigInteger.ONE))
                else -> return null
            }
            return LoopProof(proofs, prefix)
        }

        /** step 恰为 i = i + k(或 k + i):k 为 ≥ 0 字面量(自增即 k = 1 特例),
         *  或循环域内未被重绑且值域可证 ≥ 0 的名字(常量 / ValueFlow 区间下界
         *  ≥ 0 / len(...) 恒非负)。单调性论证:k 恒定且 ≥ 0 ⇒ i 沿迭代不减
         *  ⇒ init ≥ 0 的下界保持;上界始终由每轮求值的循环条件给出,与 k 无关。
         *  循环域内被重绑的名字值跨迭代不恒定(且可能为负),拒绝——与归纳
         *  变量旁写排除同一纪律;循环变量自身也在重绑集内,`i = i + i` 拒绝。 */
        private fun matchStep(step: CoreBlock?, i: String, rebinds: Set<String>): Boolean {
            val only = step?.stmts?.singleOrNull() as? CoreAssignStmt ?: return false
            val target = only.target as? CoreNameLValue ?: return false
            if (target.name != i) return false
            val add = only.value as? CoreBinaryExpr ?: return false
            if (add.op != BinOp.Add) return false
            val isK = { e: CoreExpr ->
                when (val v = e) {
                    is CoreIntLit -> v.value.signum() >= 0
                    is CoreNameExpr -> v.name !in rebinds && provablyNonNeg(factOf(v))
                    else -> false
                }
            }
            val isI = { e: CoreExpr -> (e as? CoreNameExpr)?.name == i }
            return (isI(add.left) && isK(add.right)) || (isK(add.left) && isI(add.right))
        }

        /** init >= 0:常量非负 / len(...)(恒非负) / ValueFlow 证明下界 >= 0 的区间。 */
        private fun provablyNonNeg(fact: ValueFact): Boolean = when (fact) {
            is ValueFact.Const -> fact.v.signum() >= 0
            is ValueFact.LenOf -> true
            is ValueFact.Range -> fact.lo.signum() >= 0
            ValueFact.Unknown -> false
        }

        /** 构造表达式的长度事实：array(k)（k 可为字面量或已知常量 val）、数组字面量 #[…] 或已知长度的 val 别名。 */
        private fun arrayLenOf(e: CoreExpr): BigInteger? = when (e) {
            is CoreArrayLit -> BigInteger.valueOf(e.elements.size.toLong())
            is CoreNameExpr -> lookup(e.name)?.takeIf { it.kind == BindKind.Val }?.arrayLen
            is CoreCallExpr -> {
                val callee = e.callee as? CoreNameExpr
                if (callee?.name == "array" && callee.symbol is BuiltinSymbol) {
                    val arg = e.args.singleOrNull()
                    val v = arg?.let { (factOf(it) as? ValueFact.Const)?.v }
                    v?.takeIf { it.signum() >= 0 }
                } else null
            }
            else -> null
        }

        /** 合并局部表达式事实与 Check/ValueFlow 区间（优先保留 Const / LenOf 精确来源）。 */
        private fun factWithRange(e: CoreExpr, range: Pair<BigInteger, BigInteger>?): ValueFact {
            val base = factOf(e)
            if (base != ValueFact.Unknown) return base
            if (range == null || range.first >= range.second) return ValueFact.Unknown
            return if (range.first + BigInteger.ONE == range.second) ValueFact.Const(range.first)
            else ValueFact.Range(range.first, range.second)
        }

        /** 表达式的事实:常量 / val 名链(递归解析) / len(xs) 调用。 */
        private fun factOf(e: CoreExpr): ValueFact = when (e) {
            is CoreIntLit -> ValueFact.Const(e.value)
            is CoreNameExpr -> lookup(e.name)?.initFact ?: ValueFact.Unknown

            is CoreCallExpr -> {
                val callee = e.callee as? CoreNameExpr
                if (callee?.name == "len" && callee.symbol is BuiltinSymbol) {
                    val arg = e.args.singleOrNull() as? CoreNameExpr
                    if (arg != null) ValueFact.LenOf(arg.name, lookup(arg.name)) else ValueFact.Unknown
                } else {
                    ValueFact.Unknown
                }
            }

            else -> ValueFact.Unknown
        }

        // ---------------------------------------------------------------- 扫描

        /** 节点(语句/块)全域(含嵌套块/分支/循环体与 step/lambda 体)内被整体
         *  重绑的名字(target 为裸名字);下标/字段写不改长度,不算重绑。 */
        private fun collectRebinds(node: CoreNode): Set<String> {
            val out = mutableSetOf<String>()
            val w = object : CoreWalk() {
                override fun walkStmt(stmt: CoreStmt) {
                    (stmt as? CoreAssignStmt)?.let { (it.target as? CoreNameLValue)?.let { t -> out += t.name } }
                    super.walkStmt(stmt)
                }

                override fun walkExpr(expr: CoreExpr) {
                    if (expr is CoreCallExpr) out.addAll(callWrittenArgNames(expr))
                    super.walkExpr(expr)
                }
            }
            when (node) {
                is CoreStmt -> w.walkStmt(node)
                is CoreBlock -> w.walkBlock(node)
                is CoreExpr -> w.walkExpr(node)
                else -> {}
            }
            return out
        }
    }
}
