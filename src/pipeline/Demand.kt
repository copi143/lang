package lumos.pipeline

import lumos.ast.Decl
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import java.util.IdentityHashMap

/**
 * 需求驱动编译的节点阶段(docs/pipeline.md §2)。序即依赖方向:拉取只能
 * 向高阶段走;每个声明节点沿依赖边被深度优先地拉过所需阶段。
 */
enum class Phase {
    /** 已解析(Load 产物;账本建立时所有用户声明的起点)。 */
    Parsed,

    /** 签名已登记(名录/类型可查;调用点核对与布局查询的最低需求)。 */
    Registered,

    /** 体已检查(诊断给出;def 值与常量初值可用的最低需求)。 */
    BodyChecked,

    /** 布局已计算(struct 字段偏移;Desugar 的 flat 判定输入)。 */
    Layouted,

    /** 已降下为 Core(Desugar 完成)。 */
    CoreLowered,

    /** def 编译期求值完成(调用点/常量引用已字面化)。 */
    DefEvaled,

    /** 已降下为 Low。 */
    LowLowered,

    /** 已发射(对象/IR 文本)。 */
    Emitted,
}

/** 单节点账本条目:已到阶段 + 当前 DFS 栈标记 + 入栈服务的目标阶段。 */
class NodeState {
    var phase = Phase.Parsed
    var inProgress = false

    /** 入栈时服务的目标阶段(环判定:栈上节点的新需求 ≥ 此值 → 环)。 */
    var serving = Phase.Parsed
}

/**
 * 需求驱动调度器(docs/pipeline.md):节点账本 + 依赖边 + ensure 拉取 API。
 *
 * 分层:递归拉取由调用方(Check 的 ensureBodyChecked/evalDefCall)承担,
 * [ensure] 只做环判定与记账——pipeline 包不反向依赖 sema。各阶段完成
 * 状态经 [advanceAll] 入账(Compiler 层 Desugar/CoreEval 后、签名登记后),
 * 节点级精确记账在 Check 窗口的 [enter]/[leave]。
 *
 * 环判定与阶段耦合(RFC §2 关键修正):灰 ≠ 必环。已达标([NodeState.phase]
 * ≥ 需求)直接放行——签名在首次触达时登记,不深挖,故签名级需求对灰节点
 * 直接满足;体级/值级需求打到栈上节点且不低于其入栈服务阶段才是环。
 * 运行时互递归(is_even/is_odd)只触发签名级需求,保持合法;def 值互指
 * (def a() = b() 且 def b() = a())的值循环在此点名。
 */
class Scheduler(private val diagnostics: DiagnosticBag) {

    /** 节点账本(声明身份键;阶段推进只升不降)。 */
    val nodes = IdentityHashMap<Decl, NodeState>()

    /** 依赖边:依赖方 → 被依赖节点集(体级引用时登记;增量重编译预留)。
     *  值集用身份集合——Decl 是深 data class,哈希即整棵 AST 遍历。 */
    val deps = IdentityHashMap<Decl, MutableSet<Decl>>()

    /**
     * 代码生成档根(RFC §3):main、ffi/导出面、@section 保留段、取地址面
     * ——Check 登记期间顺路标记(边信息在注册点现成,无需事后扫树)。
     */
    val genRoots = java.util.Collections.newSetFromMap(IdentityHashMap<Decl, Boolean>())

    /** 代码生成档可达闭包:根沿依赖边深度优先(快速模式的 Desugar 输入)。 */
    fun reachableClosure(): Set<Decl> {
        val out = java.util.Collections.newSetFromMap(IdentityHashMap<Decl, Boolean>())
        val work = ArrayDeque(genRoots)
        out.addAll(genRoots)
        while (work.isNotEmpty()) {
            val d = work.removeFirst()
            for (n in deps[d].orEmpty()) {
                if (out.add(n)) work.addLast(n)
            }
        }
        return out
    }

    fun state(decl: Decl): NodeState = nodes.computeIfAbsent(decl) { NodeState() }

    /** 体级引用边登记(from 的体引用 to;from 为 null=账本外语境,略)。 */
    fun edge(from: Decl?, to: Decl?) {
        if (from == null || to == null || from === to) return
        deps.computeIfAbsent(from) { java.util.Collections.newSetFromMap(IdentityHashMap()) }.add(to)
    }

    /** 节点为达到 [target] 入栈:登记服务阶段与处理中标记。 */
    fun enter(decl: Decl, target: Phase) {
        val st = state(decl)
        st.serving = target
        st.inProgress = true
    }

    /** 出栈:phase 推进到 [reached],处理中标记清除。 */
    fun leave(decl: Decl, reached: Phase) {
        val st = state(decl)
        st.inProgress = false
        if (st.phase < reached) st.phase = reached
    }

    /**
     * 需求登记:已达标放行;栈上且需求不低于入栈服务阶段 → 环,点名
     * (via 描述需求来源)。非环的未达标需求不在此驱动——递归拉取是
     * 调用方的职责(见类 KDoc 的分层)。
     */
    fun ensure(decl: Decl, target: Phase, via: String) {
        val st = state(decl)
        if (st.phase >= target) return
        val cyclic = st.inProgress && target >= st.serving
        if (cyclic) {
            diagnostics.error(
                Category.Type, decl.span,
                "$via 形成编译期循环:${decl.name} 正在为「${st.serving}」求值,又需「$target」",
            )
        }
    }

    /** 全量阶段完成后批量推进账本(切片 1 的记账通道;不回退)。 */
    fun advanceAll(decls: Collection<Decl>, to: Phase) {
        for (d in decls) {
            val st = state(d)
            if (st.phase < to) st.phase = to
        }
    }
}
