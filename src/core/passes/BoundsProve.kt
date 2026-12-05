package lumos.core.passes

import java.math.BigInteger

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.SemaType
import lumos.ast.core.*

/**
 * 边界证明(P2 第一批:结构化归纳变量 + len/常量事实追踪)。
 *
 * 识别形态:
 *
 *   var i = init                // init 可证 >= 0
 *   while i < bound {           // 仅 Lt;Le 不在第一批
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
 * - i 是 var,step 恰为 i = i + 1(或 1 + i),body(含嵌套 lambda 体)内
 *   无对 i 的旁写;
 * - bound 即 len(xs) 调用,或 val 名经事实表追到 len(xs),或常量 k
 *   (此时打标点要求接收者是定长 [n]T 且 n >= k);
 * - xs 自 len 快照点到循环结束不被重绑:val 天然满足;var 的重绑点会把
 *   所有 LenOf(xs) 事实失效(顺序流),循环体/步进内的重绑在证明时点名排除;
 * - init >= 0:常量 >= 0 / val 链到常量 >= 0 / len(...)(恒非负)。
 *
 * 管线位置:LowerFor 之后、Anf 之前——cond 仍是源表达式树(Anf 会把
 * 比较拆成临时绑定并包 BlockExpr,模式匹配将失真)。标记型 pass:
 * 不改结构,不设前置语句,CoreForm 保持 ForLowered。
 */
class BoundsProve(private val program: CoreProgram) {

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
     * [arrayLens];调用方必须传 fn 的**副本**(判定同时在副本上打标,
     * 原版树不受影响——原版的证明已由 lower() 完成,这里是叠加判定)。
     */
    fun proveWith(fn: CoreFunction, arrayLens: Map<String, BigInteger>): Set<Any> {
        if (arrayLens.isEmpty()) return emptySet()
        val nodes = mutableSetOf<Any>()
        val param = arrayLens.keys.singleOrNull() ?: error("BoundsProve: 边界可信一次只带一个参数的长度事实")
        val k = arrayLens.getValue(param)
        val prove = FnProve(param, k)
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
        data class LenOf(val array: String) : ValueFact
        data object Unknown : ValueFact
    }

    private data class Binding(
        val kind: BindKind,
        val type: SemaType,
        /** 绑定值的事实;var 随后续重绑失效(顺序流即时改写为 Unknown)。 */
        val initFact: ValueFact,
        /** array(k) 构造的长度事实(bind init 是 array 内建调用时为 k):
         *  bound 常量打标的依据之一(xs = array(1000) 的长度恰是 1000,
         *  非定长 []T 也能证 bound <= len)。 */
        val arrayLen: BigInteger? = null,
    )

    /** 循环证明结果:生效证明 + body 内证明生效的前缀语句数。 */
    private data class LoopProof(val proofs: List<Proof>, val prefix: Int)

    /** 循环归纳证明的生效项:下标变量 -> 上界来源。 */
    private sealed interface Proof {
        /** bound 追到 len(array):打标点要求接收者就是该数组名。 */
        data class UpToLen(val idx: String, val array: String) : Proof

        /** bound 是常量 k:打标点要求接收者是定长 [n]T 且 n >= k。 */
        data class UpToConst(val idx: String, val bound: BigInteger) : Proof
    }

    private inner class FnProve(private val trustedParam: String? = null, private val trustedLen: BigInteger? = null) {
        private val scopes = ArrayDeque<MutableMap<String, Binding>>()
        private val proofs = ArrayDeque<Proof>()

        fun run(fn: CoreFunction) {
            scopes.addLast(mutableMapOf())
            // 参数是绑定:val 参数不可重绑(可作 LenOf 目标),inout(var)按可写处理。
            for (p in fn.params) {
                // 边界可信判定(F3-D):调用方带入的长度事实——该数组参数的
                // arrayLen 就是 k,常量下标/UpToConst 循环由此可证。
                val len = if (p.name == trustedParam) trustedLen else null
                scopes.last()[p.name] = Binding(p.kind, p.type, ValueFact.Unknown, len)
            }
            block(fn.body, scoped = false)
        }

        private fun lookup(name: String): Binding? {
            for (s in scopes.asReversed()) s[name]?.let { return it }
            return null
        }

        // ---------------------------------------------------------------- 语句

        private fun block(b: CoreBlock, scoped: Boolean = true) {
            if (scoped) scopes.addLast(mutableMapOf())
            for (s in b.stmts) stmt(s)
            if (scoped) scopes.removeLast()
        }

        private fun stmt(s: CoreStmt) {
            when (s) {
                is CoreBindStmt -> {
                    expr(s.value)
                    scopes.last()[s.name] = Binding(s.kind, s.value.type, factOf(s.value), arrayLenOf(s.value))
                }

                is CoreAssignStmt -> {
                    lvalue(s.target)
                    expr(s.value)
                    // 裸名字赋值是重绑:RHS 事实可证则更新(如循环计数重置
                    // i = 0——读循环的归纳变量初值由此可证),不可证才失效。
                    // 下标/字段写不改长度,不算重绑。
                    (s.target as? CoreNameLValue)?.let { t ->
                        val fact = factOf(s.value)
                        val len = arrayLenOf(s.value)
                        val cur = lookup(t.name)
                        when {
                            fact != ValueFact.Unknown ->
                                scopes.last()[t.name] = Binding(
                                    cur?.kind ?: BindKind.Var,
                                    cur?.type ?: s.value.type,
                                    fact,
                                    len,
                                )
                            // array(k) 赋值:factOf 不认构造调用(值事实
                            // Unknown),但长度事实可证——保留长度、失效值。
                            len != null ->
                                scopes.last()[t.name] = Binding(
                                    cur?.kind ?: BindKind.Var,
                                    cur?.type ?: s.value.type,
                                    ValueFact.Unknown,
                                    len,
                                )
                            else -> invalidate(t.name)
                        }
                    }
                }

                is CoreWhileStmt -> whileStmt(s)

                is CoreScopeStmt -> block(s.block)

                is CoreMultiBranch -> {
                    for (b in s.branches) {
                        expr(b.cond)
                        block(b.block)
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
            expr(s.cond)
            val loop = analyzeLoop(s)
            // 手工拆 block 的遍历:证明只在 body 的前缀语句生效,作用域仍包全程。
            scopes.addLast(mutableMapOf())
            var idx = 0
            if (loop != null) {
                proofs.addAll(loop.proofs)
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
            for (name in collectRebinds(s)) invalidate(name)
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

        // ---------------------------------------------------------------- 表达式

        private fun expr(e: CoreExpr) {
            when (e) {
                is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit,
                is CoreZeroExpr, is CoreNameExpr, is CoreFnAddrExpr -> {}

                is CoreIndexExpr -> {
                    expr(e.receiver)
                    expr(e.index)
                    val xs = (e.receiver as? CoreNameExpr)?.name
                    val i = (e.index as? CoreNameExpr)?.name
                    if (xs != null && i != null && matchProof(xs, i, lookup(xs))) {
                        e.boundsProven = true
                    }
                    // 常量下标(array(k) 构造的长度事实:k < len 即免检查——
                    // 无循环形态,不进 matchProof 的循环证明)。
                    if (xs != null && provesConstIndex(xs, e.index)) e.boundsProven = true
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
                }

                is CoreCatchExpr -> {
                    expr(e.left); expr(e.right)
                }

                is CoreIfExpr -> {
                    expr(e.cond)
                    block(e.thenBlock)
                    e.elseBlock?.let(::block)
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
                    expr(lv.index)
                    // 第一批只证裸名接收者(字段链 xs.buf[i] 的 len 归属另行分析)。
                    val xs = (lv.receiver as? CoreNameLValue)?.name
                    val i = (lv.index as? CoreNameExpr)?.name
                    if (xs != null && i != null && matchProof(xs, i, lookup(xs))) {
                        lv.boundsProven = true
                    }
                    // 常量下标(array(k) 长度事实,无循环形态)。
                    if (xs != null && provesConstIndex(xs, lv.index)) lv.boundsProven = true
                }

                is CoreDerefLValue -> expr(lv.expr)
            }
        }

        // ---------------------------------------------------------------- 证明

        /** 常量下标可证:xs[k](k 是字面量且 0<=k<arrayLen(xs))。 */
        private fun provesConstIndex(xs: String, index: CoreExpr): Boolean {
            val k = (index as? CoreIntLit)?.value ?: return false
            if (k.signum() < 0) return false
            val len = lookup(xs)?.arrayLen ?: return false
            return k < len
        }

        /** 证明命中判定:下标变量匹配,且按上界来源核对数组(名 / 定长容量 /
         *  array(k) 构造的长度事实)。 */
        private fun matchProof(xs: String, i: String, bind: Binding?): Boolean = proofs.any { p ->
            when (p) {
                is Proof.UpToLen -> p.idx == i && p.array == xs
                is Proof.UpToConst -> {
                    p.idx == i && p.bound.signum() >= 0 && when {
                        // 定长 [n]T:容量 >= bound。
                        (bind?.type as? SemaType.Array)?.size != null -> {
                            val size = (bind.type as SemaType.Array).size!!
                            BigInteger.valueOf(size.toLong()) >= p.bound
                        }
                        // array(k) 构造:长度事实 >= bound(xs = array(1000) 的
                        // 长度恰是 1000,非定长 []T 同样可证)。
                        bind?.arrayLen != null -> bind.arrayLen >= p.bound
                        else -> false
                    }
                }
            }
        }

        /**
         * 识别 while 归纳循环(不满足任一要素即 null)。
         *
         * 归纳变量的写入约束分两形态:
         * - 带 step(LowerFor 产物):step 恰为 i = i + 1,body 无 i 旁写,
         *   证明覆盖 body 全程;
         * - 手写 while(step == null):body 内至多一次 i 写入,且必须是
         *   尾部 i = i + 1——证明只覆盖该写入之前的语句(其后的语句
         *   看到的已是新值);无写入则覆盖全程(只读循环 i 不变)。
         */
        private fun analyzeLoop(s: CoreWhileStmt): LoopProof? {
            val cond = s.cond as? CoreBinaryExpr ?: return null
            if (cond.op != BinOp.Lt) return null
            val i = (cond.left as? CoreNameExpr)?.name ?: return null
            val iBind = lookup(i) ?: return null
            if (iBind.kind != BindKind.Var) return null
            if (!provablyNonNeg(iBind.initFact)) return null

            val bodySize = s.body.stmts.size
            val prefix: Int = if (s.step != null) {
                if (!matchStep(s.step, i)) return null
                // body(含嵌套 lambda)内对 i 的旁写会使归纳失效。
                if (collectRebinds(s.body).contains(i)) return null
                bodySize
            } else {
                val writes = s.body.stmts.mapIndexedNotNull { pos, st ->
                    if (collectRebinds(st).contains(i)) pos else null
                }
                when {
                    writes.isEmpty() -> bodySize
                    // 唯一写入在尾部且恰为自增:前缀生效。
                    writes.size == 1 && writes[0] == bodySize - 1 &&
                        matchStep(CoreBlock(listOf(s.body.stmts.last()), s.body.span), i) -> bodySize - 1

                    else -> return null
                }
            }

            // 循环域内的数组重绑:LenOf 来源的 xs 不得被重绑(否则 len 快照失真)。
            val rebinds = collectRebinds(s)
            val proofs = when (val bound = factOf(cond.right)) {
                is ValueFact.LenOf -> {
                    val xsBind = lookup(bound.array) ?: return null
                    if (xsBind.type !is SemaType.Array) return null
                    if (rebinds.contains(bound.array)) return null
                    listOf(Proof.UpToLen(i, bound.array))
                }

                is ValueFact.Const -> listOf(Proof.UpToConst(i, bound.v))
                ValueFact.Unknown -> return null
            }
            return LoopProof(proofs, prefix)
        }

        /** step 恰为 i = i + 1(或 1 + i)。 */
        private fun matchStep(step: CoreBlock?, i: String): Boolean {
            val only = step?.stmts?.singleOrNull() as? CoreAssignStmt ?: return false
            val target = only.target as? CoreNameLValue ?: return false
            if (target.name != i) return false
            val add = only.value as? CoreBinaryExpr ?: return false
            if (add.op != BinOp.Add) return false
            val isOne = { e: CoreExpr -> (e as? CoreIntLit)?.value == BigInteger.ONE }
            val isI = { e: CoreExpr -> (e as? CoreNameExpr)?.name == i }
            return (isI(add.left) && isOne(add.right)) || (isOne(add.left) && isI(add.right))
        }

        /** init >= 0:常量非负 / len(...)(恒非负)。 */
        private fun provablyNonNeg(fact: ValueFact): Boolean = when (fact) {
            is ValueFact.Const -> fact.v.signum() >= 0
            is ValueFact.LenOf -> true
            ValueFact.Unknown -> false
        }

        /** array(k) 内建构造的长度事实:k(数组的元素个数在构造点即知)。 */
        private fun arrayLenOf(e: CoreExpr): BigInteger? {
            val call = e as? CoreCallExpr ?: return null
            val callee = call.callee as? CoreNameExpr ?: return null
            if (callee.name != "array" || callee.symbol !is BuiltinSymbol) return null
            val n = (call.args.singleOrNull() as? CoreIntLit)?.value ?: return null
            return n
        }

        /** 表达式的事实:常量 / val 名链(递归解析) / len(xs) 调用。 */
        private fun factOf(e: CoreExpr): ValueFact = when (e) {
            is CoreIntLit -> ValueFact.Const(e.value)
            is CoreNameExpr -> {
                val b = lookup(e.name)
                // var 的当前值随赋值漂移,只有 val 能链。
                if (b != null && b.kind == BindKind.Val) b.initFact else ValueFact.Unknown
            }

            is CoreCallExpr -> {
                val callee = e.callee as? CoreNameExpr
                if (callee?.name == "len" && callee.symbol is BuiltinSymbol) {
                    val arg = e.args.singleOrNull() as? CoreNameExpr
                    if (arg != null) ValueFact.LenOf(arg.name) else ValueFact.Unknown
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
            }
            when (node) {
                is CoreStmt -> w.walkStmt(node)
                is CoreBlock -> w.walkBlock(node)
                else -> {}
            }
            return out
        }
    }
}
