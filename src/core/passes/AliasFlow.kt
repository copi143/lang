package lumos.core.passes

import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.core.*

/**
 * mut 盒的别名集数据流事实通道(docs/pointer-safety.md §3.1 阶段 3 的
 * 事实基建,MemoryFlow 的姊妹通道)。
 *
 * 事实:mut[T] 类型名字 → 它所属的别名组成员集(含自身)。成员集相同的
 * 名字指向同一个盒——别名共享写对组内全部成员可见,组分离则写互不影响。
 *
 * 流规则:
 *  - `val a = mut(v)` 构造:a 开启新组 {a};
 *  - `val b = a`(mut 类型名字转移):b 加入 a 的组,组内全体成员的成员集
 *    同步扩为 {a, b}(共享写对双方可见的静态陈述);
 *  - `a = mut(v)` 重绑:a 脱离旧组开启新组 {a},旧组成员保持旧组;
 *  - 作用域出口:消亡名字从组移除(成员集收缩);
 *  - 分支合流:名字的完整别名组在所有路径一致才保留,分歧即整组移出
 *    (must——逐成员取交集会把单侧别名误证成独占/分离)。
 *
 * 消费面(本通道只产事实,不做检查——别名关系是语义陈述而非恒真性质):
 *  - 写点的独占性:`aliasOf(name).size == 1` 即独占写,无其他别名可见;
 *  - 分离性:`aliasOf(a) ∩ aliasOf(b) == ∅` 即写 a 不影响 b。
 * 阶段 3 的槽代际陈述(深层写的句柄代际)在此通道上叠加关系谓词。
 */
/** 别名事实:mut[T] 类型名字 → 所属别名组的成员集(含自身)。 */
internal typealias AliasFacts = Map<String, Set<String>>

internal class AliasFlow(
    private val program: CoreProgram,
    /** 收敛后记录遍的调用点回调(实参别名事实按调用点当前状态给出)。 */
    private val onCall: ((CoreCallExpr, AliasFacts) -> Unit)? = null,
) : StructuredFlow<AliasFacts>(maxRounds = 8) {

    /** 函数名 → 各形参是否 inout(实参写回可能改变调用方别名关系；var 是局部副本不写回)。 */
    private val inoutParamFlags: Map<String, List<Boolean>> =
        program.functions.associate { fn -> fn.name to fn.params.map { it.kind == BindKind.Inout } }

    private fun callWrittenArgIndices(call: CoreCallExpr): List<Int> {
        val callee = call.callee as? CoreNameExpr ?: return emptyList()
        val flags = when (val sym = callee.symbol) {
            is FunSymbol -> sym.paramKinds.takeIf { it.isNotEmpty() }?.map { it == BindKind.Inout }
                ?: inoutParamFlags[callee.name] ?: return emptyList()
            null -> inoutParamFlags[callee.name] ?: return emptyList()
            else -> return emptyList()
        }
        if (flags.none { it }) return emptyList()
        return call.args.indices.filter { i ->
            flags.getOrNull(i) == true && call.args[i] is CoreNameExpr
        }
    }

    private fun aliasRelevant(type: SemaType): Boolean =
        type is SemaType.Mut || type is SemaType.Ptr || type is SemaType.Addr || type is SemaType.Array

    /** 逐函数扫描并返回出口事实快照:函数名 → (名字 → 别名组成员集)。 */
    fun scan(): Map<String, Map<String, Set<String>>> {
        val out = LinkedHashMap<String, Map<String, Set<String>>>()
        for (fn in program.functions) {
            // mut[T] 参数不建组:调用方实参可能携带本函数不可见的别名
            // (take(a) 且 a 与调用方 b 共享——参数内独占假设 unsound),
            // 参数的别名关系保守未知(aliasOf(param) = null)。
            out[fn.name] = flowBlock(fn.body, emptyMap())
        }
        return out
    }

    /** 名字的别名组成员集;非盒名字/无事实名字返回 null。 */
    private fun aliasOf(f: AliasFacts, name: String): Set<String>? = f[name]

    override fun flowBlock(block: CoreBlock, f: AliasFacts): AliasFacts {
        var g = f
        for (stmt in block.stmts) g = flowStmt(stmt, g)
        return g
    }

    private fun flowStmt(stmt: CoreStmt, f: AliasFacts): AliasFacts = when (stmt) {
        is CoreBindStmt -> withBinding(stmt.name, stmt.value, f)
        is CoreAssignStmt -> {
            // 下标/字段/解引用写不改别名关系(盒本体不被替换);裸名重绑走别名规则
            withBinding((stmt.target as? CoreNameLValue)?.name, stmt.value, flowLValue(stmt.target, f))
        }

        is CoreMultiBranch -> {
            var acc: AliasFacts? = null
            var fallthrough = f
            for (b in stmt.branches) {
                val cf = flowExpr(b.cond, fallthrough)
                val bf = flowBlock(b.block, cf)
                // 每条路径先结束自己的词法作用域,再合流:局部别名消亡不应
                // 抹掉外层事实,分歧组也不能靠逐成员交集伪造成独占事实。
                acc = meet(acc, leaveScope(b.block, cf, bf))
                // 条件求值本身可能有写回/副作用,后续分支与 else 都从条件后事实出发。
                fallthrough = cf
            }
            val ef = stmt.elseBlock?.let {
                val bf = flowBlock(it, fallthrough)
                leaveScope(it, fallthrough, bf)
            } ?: fallthrough
            meet(acc, ef)
        }

        is CoreWhileStmt -> flowLoop(f, stmt.cond, stmt.body, stmt.step)

        // for 已过 LowerFor;防御性递归。
        is CoreForStmt -> {
            val sf = flowExpr(stmt.start, f)
            stmt.end?.let { flowExpr(it, sf) }
            flowLoop(sf - stmt.name, null, stmt.body, null)
        }

        is CoreScopeStmt -> leaveScope(stmt.block, f, flowBlock(stmt.block, f))

        is CoreExprStmt -> flowExpr(stmt.expr, f)
        is CoreExitStmt -> if (stmt.value != null) flowExpr(stmt.value, f) else f
        is CoreBreakStmt, is CoreContinueStmt -> f
    }

    /**
     * 名字绑定/重绑的别名规则:mut 盒构造开新组;mut 类型名字转移进目标组
     * (组内全体成员的成员集同步扩张);其他形态(非盒值)脱离别名事实。
     */
    private fun withBinding(name: String?, value: CoreExpr, f: AliasFacts): AliasFacts {
        if (name == null) return flowExpr(value, f)
        // RHS 先求值,再改变目标的别名关系(Core 的赋值求值顺序)。
        val evaluated = flowExpr(value, f)
        val detached = detach(name, evaluated)
        return when (value) {
            // 新盒:目标先脱离旧组,再以单成员组表示本地独占。
            is CoreMutNewExpr -> detached + (name to setOf(name))

            is CoreNameExpr -> {
                // 盒/指针名字转移:目标加入源组;若源事实未知(如参数),
                // 只让目标失效,绝不由未知源构造独占组。
                val members = aliasOf(evaluated, value.name) ?: return detached
                joinGroup(detached, name, members)
            }

            is CoreCallExpr -> {
                val callee = value.callee as? CoreNameExpr
                val isView = callee?.name == "view" && callee.symbol is BuiltinSymbol &&
                    (value.type is SemaType.Ptr || value.type is SemaType.Addr)
                // view 每次物化都分配并拷贝到新的连续缓冲:结果是新的独占指针,
                // 与源数组/其他 view 调用都不别名(只有后续名字转移才共享组)。
                if (!isView) return detached
                detached + (name to setOf(name))
            }
            // 其他形态(非盒值/未知盒表达式)脱离别名事实。
            else -> detached
        }
    }

    private fun joinGroup(f: AliasFacts, name: String, members: Set<String>): AliasFacts {
        val newMembers = members + name
        var out = f
        for (m in newMembers) out = out + (m to newMembers)
        return out
    }

    /** 目标重绑前脱离旧组:删除自己的键,并从其余成员集中删除自己。 */
    private fun detach(name: String, f: AliasFacts): AliasFacts {
        val out = LinkedHashMap<String, Set<String>>()
        for ((other, members) in f) {
            if (other == name) continue
            val shrunk = members - name
            // 防御不一致/空组事实:组必须含键自身,否则不可用于独占证明。
            if (other in shrunk) out[other] = shrunk
        }
        return out
    }

    override fun flowExpr(expr: CoreExpr, f: AliasFacts): AliasFacts = when (expr) {
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit,
        is CoreBoolLit, is CoreTriboolLit, is CoreZeroExpr, is CoreNameExpr, is CoreFnAddrExpr, is CoreTrapExpr,
        -> f

        is CoreMutNewExpr -> flowExpr(expr.value, f)
        is CoreDerefExpr -> flowExpr(expr.receiver, f)
        is CoreIndexExpr -> flowExpr(expr.index, flowExpr(expr.receiver, f))
        is CoreFieldExpr -> flowExpr(expr.receiver, f)
        is CoreBinaryExpr -> flowExpr(expr.right, flowExpr(expr.left, f))
        is CoreUnaryMinus -> flowExpr(expr.inner, f)
        is CoreCastExpr -> expr.dynBound?.let { flowExpr(it, flowExpr(expr.inner, f)) } ?: flowExpr(expr.inner, f)
        is CoreArrayLit -> {
            var s = f
            for (e in expr.elements) s = flowExpr(e, s)
            s
        }
        is CoreMapLit -> {
            var s = f
            for ((k, v) in expr.entries) {
                s = flowExpr(k, s)
                s = flowExpr(v, s)
            }
            s
        }
        is CoreNewExpr -> {
            var s = f
            for ((_, v) in expr.fields) s = flowExpr(v, s)
            s
        }
        is CoreCallExpr -> {
            var s = flowExpr(expr.callee, f)
            for (a in expr.args) s = flowExpr(a, s)
            if (recording) onCall?.invoke(expr, s)
            // inout 实参写回可能把调用方变量重绑到任意盒/指针(甚至别名到
            // 其他实参),调用后无法再维持任何精确别名组:整体保守失效。
            val written = callWrittenArgIndices(expr)
            if (written.any { aliasRelevant(expr.args[it].type) }) {
                s = emptyMap()
            }
            s
        }
        is CoreDispatchCall -> {
            var s = f
            for (a in expr.args) s = flowExpr(a, s)
            s
        }
        is CoreLambdaExpr -> {
            // 捕获是值快照:只把被捕获名字的别名事实带进 lambda 体;
            // lambda 形参遮蔽同名外层绑定,不得继承外层事实。
            val captured = LinkedHashMap<String, Set<String>>()
            for (cap in expr.captures) f[cap.name]?.let { captured[cap.name] = it }
            for ((pname, _) in expr.params) captured.remove(pname)
            val bf = flowBlock(expr.body, captured)
            if (expr.tailExpr != null) flowExpr(expr.tailExpr, bf)
            f
        }
        is CoreMatchExpr -> {
            var fallthrough = flowExpr(expr.scrutinee, f)
            var acc: AliasFacts? = null
            for (arm in expr.arms) {
                val gf = arm.guard?.let { flowExpr(it, fallthrough) } ?: fallthrough
                acc = meet(acc, flowExpr(arm.result, gf))
                fallthrough = gf
            }
            acc ?: fallthrough
        }
        is CoreIfExpr -> {
            val cf = flowExpr(expr.cond, f)
            val thenOut = flowBlock(expr.thenBlock, cf)
            val tf = leaveScope(expr.thenBlock, cf, thenOut)
            val ef = expr.elseBlock?.let {
                val elseOut = flowBlock(it, cf)
                leaveScope(it, cf, elseOut)
            } ?: cf
            meet(tf, ef)
        }
        is CoreBlockExpr -> {
            val bf = flowBlock(expr.block, f)
            meet(bf, f)
        }
        is CoreFailExpr -> if (expr.value != null) flowExpr(expr.value, f) else f
        is CoreResultExpr -> {
            var s = f
            for (a in expr.args) s = flowExpr(a, s)
            s
        }
        is CoreCatchExpr -> meet(flowExpr(expr.left, f), flowExpr(expr.right, f))
        is CoreTagExpr -> flowExpr(expr.value, f)
        is CorePayloadExpr -> flowExpr(expr.value, f)
    }

    private fun flowLValue(lv: CoreLValue, f: AliasFacts): AliasFacts = when (lv) {
        is CoreNameLValue -> f
        is CoreFieldLValue -> flowLValue(lv.receiver, f)
        is CoreIndexLValue -> flowExpr(lv.index, flowLValue(lv.receiver, f))
        is CoreDerefLValue -> flowExpr(lv.expr, f)
    }

    /**
     * 分支合流(must):仅保留所有路径完全一致的完整别名组。
     * 不能对成员集逐项取交集:若仅 then 路径有 a/c 同组,交集会错得
     * a={a}、c={c},把可能别名误证成必然分离。组内任一成员分歧即整组失效。
     */
    private fun meet(a: AliasFacts?, b: AliasFacts): AliasFacts {
        val src = a ?: return b
        val out = LinkedHashMap<String, Set<String>>()
        for ((name, members) in src) {
            if (name !in members || b[name] != members) continue
            if (members.any { src[it] != members || b[it] != members }) continue
            out[name] = members
        }
        return out
    }

    /** 循环:回边仅保留完整一致组;break/continue 中间态保守整体失效。 */
    private fun flowLoop(entry: AliasFacts, cond: CoreExpr?, body: CoreBlock, step: CoreBlock?): AliasFacts =
        super.flowLoop(entry, cond, body, step, { a, b -> meet(a, b) }) { header, _, _ ->
            if (hasBreakOrContinue(body)) emptyMap() else header
        }

    /**
     * 结束词法作用域:局部键与其成员引用一起消亡;普通局部别名消亡后,
     * 外层组可收缩(如 {a, inner} → {a})。名字可能被影子绑定复用,而本通道
     * 尚未按 slotId 区分身份;若局部声明碰到入口已有组,无法区分「影子恢复」
     * 与「外层重绑」,该组整体失效(fail-closed),不恢复可能过期的入口事实。
     */
    private fun leaveScope(block: CoreBlock, entry: AliasFacts, exit: AliasFacts): AliasFacts {
        val declared = declaredNames(block)
        if (declared.isEmpty()) return exit
        val shadowed = buildSet {
            for ((name, members) in entry) {
                if (name in declared || members.any { it in declared }) {
                    add(name)
                    addAll(members)
                }
            }
        }
        val out = LinkedHashMap<String, Set<String>>()
        for ((name, members) in exit) {
            if (name in declared || name in shadowed || members.any { it in shadowed }) continue
            val alive = members - declared
            if (name in alive) out[name] = alive
        }
        return out
    }

    /** 块内(含嵌套块)声明的绑定名;外层重绑由 CoreAssignStmt 表示,不在此列。 */
    private fun declaredNames(block: CoreBlock): Set<String> {
        val out = mutableSetOf<String>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt) out += stmt.name
                super.walkStmt(stmt)
            }
        }.walkBlock(block)
        return out
    }
}
