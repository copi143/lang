package lumos.core.passes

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
 *  - 分支合流:名字的成员集在两分支一致才保留,分歧即移出(must——
 *    分支选择不同盒时合流后的别名关系不可静态陈述)。
 *
 * 消费面(本通道只产事实,不做检查——别名关系是语义陈述而非恒真性质):
 *  - 写点的独占性:`aliasOf(name).size == 1` 即独占写,无其他别名可见;
 *  - 分离性:`aliasOf(a) ∩ aliasOf(b) == ∅` 即写 a 不影响 b。
 * 阶段 3 的槽代际陈述(深层写的句柄代际)在此通道上叠加关系谓词。
 */
/** 别名事实:mut[T] 类型名字 → 所属别名组的成员集(含自身)。 */
internal typealias AliasFacts = Map<String, Set<String>>

internal class AliasFlow(private val program: CoreProgram) : StructuredFlow<AliasFacts>(maxRounds = 8) {

    /** 逐函数扫描并返回出口事实快照:函数名 → (名字 → 别名组成员集)。 */
    fun scan(): Map<String, Map<String, Set<String>>> {
        val out = LinkedHashMap<String, Map<String, Set<String>>>()
        for (fn in program.functions) {
            var entry: AliasFacts = emptyMap()
            for (p in fn.params) {
                if (p.type is SemaType.Mut) entry = entry + (p.name to setOf(p.name))
            }
            out[fn.name] = flowBlock(fn.body, entry)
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
            for (b in stmt.branches) {
                val cf = flowExpr(b.cond, f)
                acc = meet(acc, flowBlock(b.block, cf))
            }
            val ef = stmt.elseBlock?.let { flowBlock(it, f) } ?: f
            val merged = meet(acc, ef)
            // 分支内声明的绑定在出口消亡:消亡成员从别名组收缩——
            // 组的关系对存活者仍成立(如 {a, inner} 在 inner 消亡后收缩为 {a})
            merged.mapValues { (_, members) ->
                val gone = stmt.branches.flatMap { declaredNames(it.block, f) } +
                    (stmt.elseBlock?.let { declaredNames(it, f) } ?: emptySet())
                members - gone
            }
        }

        is CoreWhileStmt -> flowLoop(f, stmt.cond, stmt.body, stmt.step)

        // for 已过 LowerFor;防御性递归。
        is CoreForStmt -> {
            val sf = flowExpr(stmt.start, f)
            stmt.end?.let { flowExpr(it, sf) }
            flowLoop(sf - stmt.name, null, stmt.body, null)
        }

        is CoreScopeStmt -> {
            val declared = declaredNames(stmt.block, f)
            val bf = flowBlock(stmt.block, f)
            // 消亡名字从组移除(组成员集收缩——a 的组 {a, b} 在 b 消亡后收缩为 {a})
            bf.mapValues { (_, members) -> members - declared }
        }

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
        when (value) {
            // 新盒:脱离旧组(旧组其他成员的成员集收缩,移除本名)并开新组(构造即独占)
            is CoreMutNewExpr -> {
                var out = f
                val oldMembers = f[name]
                if (oldMembers != null && oldMembers != setOf(name)) {
                    val shrunk = oldMembers - name
                    for (m in shrunk) out = out + (m to shrunk)
                }
                return out + (name to setOf(name))
            }
            is CoreNameExpr -> {
                // mut 类型名字转移:b 加入 a 的组,组内全体成员的成员集同步扩张
                val members = aliasOf(f, value.name) ?: return flowExpr(value, f) - name
                val newMembers = members + name
                var out = f
                for (m in newMembers) out = out + (m to newMembers)
                return out
            }
            // 其他形态(非盒值)脱离别名事实
            else -> return flowExpr(value, f) - name
        }
    }

    override fun flowExpr(expr: CoreExpr, f: AliasFacts): AliasFacts = when (expr) {
        is CoreMutNewExpr, is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit,
        is CoreBoolLit, is CoreZeroExpr, is CoreNameExpr, is CoreFnAddrExpr, is CoreTrapExpr,
        -> f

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
            s
        }
        is CoreDispatchCall -> {
            var s = f
            for (a in expr.args) s = flowExpr(a, s)
            s
        }
        is CoreLambdaExpr -> {
            // 捕获是值快照:别名组不跨 lambda 传递(体内别名关系独立陈述)
            flowBlock(expr.body, emptyMap())
            if (expr.tailExpr != null) flowExpr(expr.tailExpr, emptyMap())
            f
        }
        is CoreMatchExpr -> {
            var s = flowExpr(expr.scrutinee, f)
            for (arm in expr.arms) {
                val gf = arm.guard?.let { flowExpr(it, s) } ?: s
                s = flowExpr(arm.result, gf)
            }
            s
        }
        is CoreIfExpr -> {
            val cf = flowExpr(expr.cond, f)
            val tf = flowBlock(expr.thenBlock, cf)
            val ef = expr.elseBlock?.let { flowBlock(it, cf) } ?: cf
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
        is CoreCatchExpr -> flowExpr(expr.right, flowExpr(expr.left, f))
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
     * 分支合流(must):名字取交集,成员集取交集——
     * 「别名组的关系对交集内名字成立」(消亡成员与分歧成员随收缩消失,
     * 与 MemoryFlow 的 Set 交集语义对齐;scope 出口的成员收缩亦同构)。
     */
    private fun meet(a: AliasFacts?, b: AliasFacts): AliasFacts {
        val src = a ?: return b
        val out = LinkedHashMap<String, Set<String>>()
        for ((name, members) in src) {
            val other = b[name] ?: continue
            out[name] = members.intersect(other)
        }
        return out
    }

    /** 循环:回边取交集(组身份一致才保留);break/continue 中间态保守整体失效。 */
    private fun flowLoop(entry: AliasFacts, cond: CoreExpr?, body: CoreBlock, step: CoreBlock?): AliasFacts =
        super.flowLoop(entry, cond, body, step, { a, b -> meet(a, b) }) { header, _, _ ->
            if (hasBreakOrContinue(body)) emptyMap() else header
        }

    /** 块内(含嵌套块)新声明的绑定名(名字不在 [entry] 事实中)——作用域出口的消亡对象;
     *  入口已有事实的名字是外层重绑(更新),不消亡。 */
    private fun declaredNames(block: CoreBlock, entry: AliasFacts): Set<String> {
        val out = mutableSetOf<String>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.name !in entry) out += stmt.name
                super.walkStmt(stmt)
            }
        }.walkBlock(block)
        return out
    }
}
