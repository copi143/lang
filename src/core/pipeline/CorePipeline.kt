package lumos.core.pipeline

import lumos.ast.ContractIdentity
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.core.passes.coreNeedsFailPlan
import lumos.core.passes.coreNeedsUniqueVariant
import lumos.core.passes.LowerFor
import lumos.core.passes.MemoryFlow
import lumos.core.passes.BoundsProve
import lumos.core.passes.Anf
import lumos.core.passes.LowerIf
import lumos.core.passes.FlattenBranches
import lumos.core.passes.LowerMatch
import lumos.core.passes.LowerCatch
import lumos.core.passes.Monomorphize
import lumos.core.passes.RecastOptimize
import lumos.core.passes.CheckedArithmetic
import lumos.core.passes.DivisionByZeroGuard
import lumos.core.passes.FfiPermissionCheck
import lumos.core.passes.FieldWriteFusion
import lumos.core.passes.EscapeAnalysis
import lumos.core.passes.Stackify
import lumos.core.passes.StackifyLambda
import lumos.core.passes.BuildCallGraph
import lumos.core.passes.Versionize
import lumos.core.passes.NoHeap
import lumos.core.passes.SlotResolve
import lumos.core.passes.CoreOwnership
import lumos.core.passes.analyzeLastUse
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreProgram
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.InternalCompilerError
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Span

/**
 * 一次 Core pass 的阶段契约。
 *
 * [inputForm] / [outputForm] 分别描述 pass 执行前后的合法形态；统一执行器会在
 * 两端调用 [CoreVerifier]。[run] 只负责变换，不负责自行判断阶段是否合法。
 */
data class CorePassStep(
    val name: String,
    val inputForm: CoreForm,
    val outputForm: CoreForm,
    val run: (CoreProgram) -> CoreProgram,
)

/**
 * 按阶段契约执行 Core pass 序列。
 *
 * 该执行器是通用的，测试可以注入故意破坏不变量的 pass，验证错误会在对应
 * 阶段被立即发现，而不是拖到最终 emitter 才暴露。
 */
class CorePassRunner(private val steps: List<CorePassStep>, private val verify: Boolean = true) {
    fun lower(initial: CoreProgram): CoreProgram {
        verifyFormContinuity()
        var program = initial
        for (step in steps) {
            if (verify) CoreVerifier(program).verify(step.inputForm, "before ${step.name}")
            program = step.run(program)
            if (verify) CoreVerifier(program).verify(step.outputForm, "after ${step.name}")
        }
        return program
    }

    /** 相邻 pass 的输出形态必须就是下一 pass 的输入形态。 */
    private fun verifyFormContinuity() {
        for (index in 1 until steps.size) {
            val previous = steps[index - 1]
            val current = steps[index]
            if (previous.outputForm != current.inputForm) {
                throw InternalCompilerError(
                    stage = "CorePipeline",
                    invariant = "core-pass-form-continuity",
                    span = Span.none,
                    detail = "${previous.name} 输出 ${previous.outputForm.name}，但 ${current.name} 输入 ${current.inputForm.name}",
                )
            }
        }
    }
}

/**
 * Core 结构下降与分析流水线。
 *
 * 起点是 Desugar/CoreEval 后的 [CoreForm.Surface]；终点是
 * [CoreForm.Analyzed]，可直接交给 CoreToLow。
 */
class CorePipeline(
    private val impls: Map<ContractIdentity, Map<SemaType, FunSymbol>> = emptyMap(),
    /** 泛型约束需求集(函数名 → 约束参数 → 契约身份需求)。 */
    private val genericConstraints: Map<String, Map<String, Set<ContractIdentity>>> = emptyMap(),
    /** 具体类型的能力集；单态化后重新校验泛型约束。 */
    private val capabilitySets: Map<SemaType, Set<ContractIdentity>> = emptyMap(),
    /** 栈化 pass 开关(-Xno-stackify;差分测试的对照)。 */
    private val noStackify: Boolean = System.getProperty("lang.opt.stackify") == "false",
    /** 常量版本化开关(lang.opt.constver=false;差分测试的对照)。 */
    private val noConstVersion: Boolean = System.getProperty("lang.opt.constver") == "false",
    /** 内建等价重写开关(lang.opt.recast=false;差分测试的对照)。 */
    private val noRecast: Boolean = System.getProperty("lang.opt.recast") == "false",
    /** pass 前后形态验证开关(-Xno-verify;默认开——验证是 pass 契约的防线,
     *  关闭后破坏不变量会拖到 emitter 才暴露,仅在大项目求编译速度时关)。 */
    private val verify: Boolean = true,
    /** 可调整诊断的生效级别(--lint / @lint):Core 层发出的可调整诊断按它取级别。 */
    private val lint: LintSettings = LintSettings(),
    /** Core 层 pass 的诊断去向:降级为警告的诊断经此交还调用方(Error 级由各 pass 自行抛出)。 */
    private val diagnostics: DiagnosticBag = DiagnosticBag(),
) {
    fun lower(program: CoreProgram): CoreProgram = CorePassRunner(steps(), verify).lower(program)

    private fun steps(): List<CorePassStep> = listOf(
        CorePassStep("LowerFor", CoreForm.Surface, CoreForm.ForLowered) { p ->
            LowerFor(p).lower()
        },
        CorePassStep("BoundsProve", CoreForm.ForLowered, CoreForm.ForLowered) { p ->
            // 边界证明(P2):归纳循环的 len/常量事实追踪,给可证在界的下标
            // 就地置 boundsProven。必须在 Anf 之前(cond 仍是源表达式树);
            // 标记型 pass,不改结构。
            BoundsProve(p).lower()
        },
        CorePassStep("Anf", CoreForm.ForLowered, CoreForm.Anf) { p ->
            Anf(p).lower()
        },
        CorePassStep("LowerIf", CoreForm.Anf, CoreForm.IfLowered) { p ->
            LowerIf(p).lower()
        },
        CorePassStep("FlattenBranches", CoreForm.IfLowered, CoreForm.FlatBranches) { p ->
            FlattenBranches(p).lower()
        },
        CorePassStep("LowerMatch", CoreForm.FlatBranches, CoreForm.MatchLowered) { p ->
            LowerMatch(p).lower()
        },
        CorePassStep("LowerCatch", CoreForm.MatchLowered, CoreForm.Structured) { p ->
            LowerCatch(p).lower()
        },
        CorePassStep("Monomorphize", CoreForm.Structured, CoreForm.Monomorphic) { p ->
            Monomorphize(p, impls, genericConstraints, capabilitySets).lower()
        },
        CorePassStep("RecastOptimize", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            // 构建期已证明的内建规则；运行期只做模式与实例前提检查，不重新证明。
            if (!noRecast) RecastOptimize(p).lower() else p
        },
        // 整数除法/取模的除零防护:除零是 trap,作用于全部函数(不限 @checked)——原生此前只靠
        // 硬件故障,默认 -O2 下可证的除零被折成 poison,不再中止。须在 CheckedArithmetic 之前:
        // @checked 的乘法溢出检测用「回除不还原」,那里的内部除法自带短路保护,不该再被插检查。
        CorePassStep("DivisionByZeroGuard", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            DivisionByZeroGuard(p).lower()
        },
        // 证明结果三态分流:成立消除检查,未证明保留检查,证出为假按 lint 登记
        // (默认 Error,pass 内抛出;降级后经管线诊断交还调用方)。
        CorePassStep("CheckedArithmetic", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            CheckedArithmetic(p, lint, diagnostics).lower()
        },
        // FFI 指针权限(阶段 2,notAlias 数据流检查):作用于全部函数(权限是内存
        // 安全性质,不限 @checked),用 AliasFlow 事实在 ffi 调用点检查 notAlias 实参。
        CorePassStep("FfiPermissionCheck", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            FfiPermissionCheck(p).lower()
        },
        // 值元素续写的字段写融合(路线 A 的写消除):box[].x = e 下降产物三语句
        // 融合为单字段写——纯代码生成优化,语义等价(见 FieldWriteFusion)。
        CorePassStep("FieldWriteFusion", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            FieldWriteFusion(p).lower()
        },
        // 逃逸分析(档 A):判定值 struct 构造点是否逃逸并按大小分层——小对象写回
        // stackPlaced(栈上 alloca,免 rc),大对象仍堆上连续空间。值对象编译器决定
        // 最紧凑结构,身份对象逃逸才统一堆对象结构。
        CorePassStep("EscapeAnalysis", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            EscapeAnalysis(p, allowRawVersions = !noConstVersion).lower()
        },
        CorePassStep("Stackify", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            // 栈化决策(P1a):标记型 pass 不改结构;-Xno-stackify 可跳过
            // (差分测试的对照开关)。逃逸白名单的契约检查在 CoreVerifier。
            if (!noStackify) Stackify(p, allowRawVersions = !noConstVersion).lower() else p
        },
        CorePassStep("CallGraph", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            // F2 IPO 基建:调用事实(调用点实参形态+参数使用归类)——纯分析,
            // F3 版本化与 F4 代价模型的数据源。
            p.copy(callFacts = BuildCallGraph(p).analyze())
        },
        CorePassStep("StackifyLambda", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            // F1c lambda 栈化判定(标记型):构造即传给 CALL 位被调的 lambda
            // 置 stackSlot(无头栈闭包 [fn,env,drop]);传给函数时走被调的
            // f$raw 无头版本;-Xno-stackify 时跳过(差分对照)。
            if (!noStackify) StackifyLambda(p, allowRawVersions = !noConstVersion).lower() else p
        },
        CorePassStep("Versionize", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            // F3 版本化决策(flat 版本计划 + 调用点绑定);-Xno-stackify 时
            // 栈化名集合为空,决策自然落空(与开关自洽)。常量版本化
            // (F3-A)有独立开关 lang.opt.constver(差分测试的对照)。
            if (!noConstVersion) Versionize(p).lower() else p
        },
        CorePassStep("MemoryFlow", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            // 盒初始化数据流验证(docs/pointer-safety.md §3.1 阶段 1):语言不变量的
            // 机器检查契约——Versionize 之后,trusted 副本的解引用点一并验证。
            if (System.getenv("SKIP_MEMORYFLOW") == null) MemoryFlow(p).verify()
            p
        },
        CorePassStep("SlotResolve", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            // 绑定身份解析:名字键事实 → 槽身份键事实(影子绑定天然分离)。
            // 位在 Versionize 之后(trusted 副本的 bind 一并解析)、
            // CoreLastUse 之前(LastUse 复用本解析)。
            SlotResolve(p).lower()
        },
        CorePassStep("NoHeap", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            // @mem(local) 的 L2 契约验证:约束驱动 flat + 分配可达性
            // (违规抛 CompileError,CoreEval 的 bag 模式)。
            NoHeap(p).lower()
        },
        CorePassStep("CoreLastUse", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            val ownership = CoreOwnership(p)
            ownership.analyzeLastUse()
            p.copy(
                functions = p.functions.map { fn ->
                    fn.copy(analysisState = fn.analysisState.copy(lastUseComplete = true))
                },
                ownershipDecisions = ownership.decisions,
            )
        },
        CorePassStep("CoreFailOrder", CoreForm.Monomorphic, CoreForm.Monomorphic) { p ->
            val violations = CoreOwnership(p).failPlansOf()
            p.copy(
                functions = p.functions.map { fn ->
                    val needsPlan = coreNeedsFailPlan(fn, p.flat)
                    val violation = if (needsPlan) {
                        violations[fn] ?: missingAnalysisResult(
                            "CoreFailOrder",
                            fn,
                            "缺少失败回滚计划结果",
                        )
                    } else {
                        if (violations.containsKey(fn)) missingAnalysisResult(
                            "CoreFailOrder",
                            fn,
                            "不需要失败回滚计划的函数却产生了结果",
                        )
                        null
                    }
                    fn.copy(
                        failPlanViolation = violation,
                        analysisState = fn.analysisState.copy(failOrderComplete = true),
                    )
                },
            )
        },
        CorePassStep("CoreUniq", CoreForm.Monomorphic, CoreForm.Analyzed) { p ->
            // 唯一性格与逃逸窗口检查统一走 CoreOwnership
            // (CoreOwnershipDiffTest 锁定合并入口与管线分步调用的投影一致)。
            val ownership = CoreOwnership(p)
            ownership.detectReferenceCycles()
            val uniq = ownership.analyzeUniq()
            val ownershipDecisions = p.ownershipDecisions + ownership.decisions
            p.copy(
                functions = p.functions.map { fn ->
                    val normal = uniq.normal[fn] ?: missingAnalysisResult(
                        "CoreUniq",
                        fn,
                        "缺少普通变体分析结果",
                    )
                    val needsUnique = coreNeedsUniqueVariant(fn, p.flat)
                    val unique = when {
                        needsUnique && !uniq.unique.containsKey(fn) -> missingAnalysisResult(
                            "CoreUniq",
                            fn,
                            "缺少唯一变体分析结果",
                        )

                        !needsUnique && uniq.unique.containsKey(fn) -> missingAnalysisResult(
                            "CoreUniq",
                            fn,
                            "不需要唯一变体却产生了分析结果",
                        )

                        else -> uniq.unique[fn]
                    }
                    fn.copy(
                        normal = normal,
                        unique = unique,
                        analysisState = fn.analysisState.copy(uniqComplete = true),
                    )
                },
                ownershipDecisions = ownershipDecisions,
            )
        },
    )

    private fun missingAnalysisResult(stage: String, fn: CoreFunction, detail: String): Nothing =
        throw InternalCompilerError(
            stage = stage,
            invariant = "core-analysis-result",
            span = fn.body.span,
            detail = "函数 ${fn.name} 的 $detail",
        )
}
