package lumos.core.passes

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.ConversionKind
import lumos.ast.FunSymbol
import lumos.ast.LocalSymbol
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.proof.Predicate
import lumos.proof.ProofContext
import lumos.proof.ProofRequest
import lumos.proof.ProofResult
import lumos.proof.SemanticsVersion
import lumos.proof.range.Bound
import lumos.proof.range.Range
import lumos.proof.range.RangeAnalysis
import lumos.proof.range.RangeEnvironment
import lumos.proof.range.RangeProofBackend
import lumos.shared.diag.Span
import java.math.BigInteger

/** @checked 的局部值域证明与检查插入。默认 wrap 的函数完全不走此转换。 */
internal class CheckedArithmetic(program: CoreProgram) : CoreRewrite(program) {
    private lateinit var environment: RangeEnvironment
    private var inLoop = false
    private var currentEnsures: List<CoreExpr> = emptyList()

    /** 被调方契约表:@ensures 传播只在被调方是 @checked(出口被验证)时可信。 */
    private val functionTable = program.functions.associateBy { it.name }

    /** 函数名 → 各形参是否非 Val(rw / var 实参可写回重绑,归纳守卫按重绑对待)。 */
    private val nonValParamFlags: Map<String, List<Boolean>> =
        program.functions.associate { fn -> fn.name to fn.params.map { it.kind != BindKind.Val } }

    /** 调用中传给 rw/var 形参的裸名实参(被调方成功时写回——值在调用点变化,
     *  对归纳守卫计为重绑;与 BoundsProve 的 callWrittenArgNames 同口径)。 */
    private fun callWrittenArgNames(call: CoreCallExpr): List<String> {
        val callee = call.callee as? CoreNameExpr ?: return emptyList()
        val flags = (callee.symbol as? FunSymbol)?.paramKinds?.map { it != BindKind.Val }
            ?: nonValParamFlags[callee.name]
            ?: return emptyList()
        if (flags.none { it }) return emptyList()
        val out = ArrayList<String>()
        call.args.forEachIndexed { i, arg ->
            if (flags.getOrNull(i) == true) (arg as? CoreNameExpr)?.name?.let(out::add)
        }
        return out
    }

    /** MemoryFlow 已初始化的 mut 盒名集合(本函数),作为 mut 数组下标证明的
     *  fail-closed 前提:mut 数组下标访问除需值域证明在界外,还要求接收者盒
     *  已由 MemoryFlow 标记为已初始化,避免对未构造盒消除边界检查。 */
    private lateinit var currentInitializedBoxes: Set<String>

    override fun lower(): CoreProgram = program.copy(
        functions = program.functions.map { function ->
            if (!function.checkedArithmetic) {
                function
            } else {
                environment = RangeEnvironment.initial(function)
                currentEnsures = function.ensures
                // P1: MemoryFlow 集成——预计算本函数的已初始化 mut 盒名集合,
                // 作为 mut 数组下标证明的 fail-closed 前提。
                currentInitializedBoxes = MemoryFlow(program).factsOf(function)
                // @requires 前置条件收窄参数值域:体内证明的前提。
                for (req in function.requires) {
                    environment = environment.narrow(req, truth = true)
                }
                inLoop = false
                // 先按收窄后的前提重写函数体;入口检查在体重写后 prepend,
                // 条件单独经 rewriteExpr instrument(它不动环境,保住前提收窄——
                // 若入口检查走 rewriteStmt 的分支合并,条件为假的出口会并回
                // 全域,体内证明前提全部失效)。
                val body = rewriteBlock(function.body)
                val entry = function.requires.map { requiresEntryCheck(it) }
                function.copy(body = CoreBlock(entry + body.stmts, function.body.span))
            }
        },
    )

    /** @requires 的入口运行时检查:条件为真跳过,否则 trap(前提已被体内证明引用)。 */
    private fun requiresEntryCheck(req: CoreExpr): CoreMultiBranch {
        val (pre, lowered) = rewriteExpr(req)
        return contractCheck(wrapPre(pre, lowered), "requires violated", req.span)
    }

    /** 契约检查的公共形态:条件为真跳过,否则 trap。 */
    private fun contractCheck(condition: CoreExpr, message: String, span: Span): CoreMultiBranch = CoreMultiBranch(
        branches = listOf(CoreBranch(condition, CoreBlock(emptyList(), span), span)),
        elseBlock = CoreBlock(
            listOf(CoreExprStmt(CoreTrapExpr(message, span), span)),
            span,
        ),
        span = span,
    )

    override fun rewriteStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreBindStmt -> {
            val lowered = super.rewriteStmt(stmt)
            val bind = lowered.lastOrNull() as? CoreBindStmt
            if (bind != null) {
                val condition = when (val value = bind.value) {
                    is CoreBinaryExpr -> value
                    is CoreNameExpr -> environment[value.name]?.condition
                    else -> null
                }
                val arrayLength = when (val t = bind.value.type) {
                    is SemaType.Array -> RangeAnalysis(environment).arrayLengthOf(bind.value)
                    is SemaType.Mut -> (t.elem as? SemaType.Array)?.let { RangeAnalysis(environment).arrayLengthOf(bind.value) }
                    else -> null
                }
                environment = environment.with(
                    bind.name, bind.value.type, RangeAnalysis(environment).rangeOf(bind.value),
                    condition, arrayLength, immutable = bind.kind == BindKind.Val,
                )
                // @checked 被调方的 @ensures 契约收窄返回值事实(出口已被验证)。
                for (ens in ensuresOf(bind.value)) {
                    val substituted = substituteResult(ens, bind.name, bind.value.type, bind.span)
                    environment = environment.narrow(substituted, truth = true)
                }
            }
            lowered
        }
        is CoreAssignStmt -> {
            val lowered = super.rewriteStmt(stmt)
            val target = stmt.target as? CoreNameLValue
            if (target != null) {
                val type = environment[target.name]?.type ?: stmt.value.type
                val arrayLength = when (val t = stmt.value.type) {
                    is SemaType.Array -> RangeAnalysis(environment).arrayLengthOf(stmt.value)
                    is SemaType.Mut -> (t.elem as? SemaType.Array)?.let { RangeAnalysis(environment).arrayLengthOf(stmt.value) }
                    else -> null
                }
                // 赋值覆盖值域事实但绑定可变性不变(val 数组的 COW 写不改名字绑定)
                environment = environment.with(
                    target.name, type, RangeAnalysis(environment).rangeOf(stmt.value),
                    arrayLength = arrayLength, immutable = environment[target.name]?.immutable ?: false,
                )
            }
            lowered
        }
        is CoreScopeStmt -> {
            val parent = environment
            val lowered = super.rewriteStmt(stmt)
            environment = environment.restoreLocals(parent)
            lowered
        }
        is CoreMultiBranch -> rewriteBranches(stmt)
        is CoreWhileStmt -> rewriteWhile(stmt)
        is CoreExitStmt -> rewriteExit(stmt)
        else -> super.rewriteStmt(stmt)
    }

    /**
     * 循环归纳事实:识别 LowerFor 的产物形态(`step` 字段只由 LowerFor 产生,
     * surface while 不带 step),循环变量在 body 与 step 其余部分未被改写时,
     * 其值在每轮 body 执行时落在 `[初值下界, 循环条件上界 - 1]`。
     *
     * body 证明环境 = 非循环变量事实全部宽化(它们可能被前几轮改写,循环前
     * 事实不覆盖后续轮次)+ 活跃归纳事实(嵌套时外层事实保留——外层 body 已
     * 验证未改写其循环变量)。环境本身已保守化,循环内的检查消除交给证明:
     * 循环变量相关运算可证即免检查,其余事实为 unknown 自然保留检查。
     */
    private fun rewriteWhile(original: CoreWhileStmt): List<CoreStmt> {
        var stmt = original
        val previous = inLoop
        inLoop = true
        val fact = inductionFact(stmt)
        // 区间不动点收敛补充:对循环域内被改写的整数变量做联合收敛(归纳
        // 识别失败的形态——分支重置、多更新并集、非单调但有界),总是运行,
        // 与归纳事实取并集(sound:二者区间都含全部可达值)。
        val converged = convergedRanges(stmt)
        // 循环前入口环境(未 widenAll):基例验证与归纳步模拟的起点——i 的初值
        // 事实(var i = 0)此时仍有效,循环内证明环境则用 widenAll 后的。
        val preWiden = environment
        environment = environment.widenAll()
        for ((name, range) in converged) {
            val f = environment[name] ?: continue
            val joined = environment[name]?.range?.let { it.union(range) } ?: range
            environment = environment.with(name, f.type, joined, f.condition, f.arrayLength, f.immutable)
        }
        for (active in inductionFacts) {
            environment = environment.with(active.name, active.type, active.range)
        }
        environment = environment.narrow(stmt.cond, truth = true)
        // 循环不变量归纳验证:验证「入口保持 + 体执行保持」两性质——证明通过则
        // 编译器已静态确认每轮不变式成立,运行时 assert 检查可消除(替换为空)。
        // 验证不通过保留原运行时检查。基例与模拟用循环前入口环境(preWiden)。
        val provedInvariant = verifyInvariant(stmt, preWiden)
        if (provedInvariant) {
            stmt = stmt.copy(body = removeInvariantAssert(stmt.body))
        }
        // 循环入口环境快照:本循环域内未被改写(赋值/调用写回)的变量值恒定,
        // 入口事实在循环后仍成立——含外层归纳事实(迭代级不变量,内层循环
        // 结束后对外层 body 后续语句仍有效)。
        val entry = environment
        inLoop = false
        if (fact != null) {
            inductionFacts += fact
            environment = environment.with(fact.name, fact.type, fact.range)
        }
        val lowered = super.rewriteStmt(stmt)
        if (fact != null) {
            inductionFacts.removeAt(inductionFacts.lastIndex)
        }
        environment = environment.widenAll()
        // 按入口快照恢复:本循环域内被改写的名字事实已失效(实际值可能越出
        // 入口区间),不恢复;ANF 临时名唯一不复用,不恢复。
        val rebinds = rebindsIn(stmt)
        for (name in entry.names()) {
            if (name.contains('$') || name in rebinds) continue
            val f = entry[name] ?: continue
            environment = environment.with(name, f.type, f.range, f.condition, f.arrayLength, f.immutable)
        }
        inLoop = previous
        return lowered
    }

    /**
     * 循环不变量归纳验证:验证用户标注的 `invariant(inv)` 满足归纳性质——
     * 基例(入口保持:循环条件与前置事实下 inv 成立)+ 归纳步(体保持:一轮
     * body 执行后 inv 仍成立)。两步都证明通过则返回 true,调用方(rewriteWhile)
     * 据此消除体首的运行时 assert。
     *
     * invariant 由 Desugar 保留在 CoreWhileStmt.invariant 字段。
     *
     * 归纳步的模拟:从入口环境(entry)出发做区间不动点迭代——每轮「模拟
     * body 执行 + 收窄循环条件为真(回边后下一轮起点)」,迭代到环境不再
     * 扩大(不动点)或超过迭代上限;验证不动点环境满足不变量。单轮转移会漏
     * 多轮累积(如 `invariant(i < 5)` 配 `i = i + 1`,单轮 [0,0]→[1,1] 误判
     * 成立),不动点迭代让 i 增长到条件域,正确拒绝;不收敛则保守保留运行时
     * assert。区间并集覆盖全部可达路径。
     *
     * [entryEnv] 是循环前入口环境(未 widenAll):基例与模拟的起点,保留
     * 循环变量初值事实(var i = 0),经 narrow 循环条件后即「首轮 body 起点」。
     *
     * 保守纪律:任一环节(基例不可证、体保持被破坏、模拟遇到无法建模的语句)
     * 不通过即返回 false——保留运行时 assert,语义不变(未证明不是失败证明)。
     */
    private fun verifyInvariant(stmt: CoreWhileStmt, entryEnv: RangeEnvironment): Boolean {
        val invariant = stmt.invariant ?: return false
        val entry = entryEnv.narrow(stmt.cond, truth = true)
        // 基例:循环前环境 + 循环条件为真下,不变量成立。
        if (!provesInEnv(entry, invariant)) return false
        // 归纳步:从 entry 出发做不动点迭代——每轮「模拟 body 执行 + 收窄循环
        // 条件为真(回边后下一轮起点)」,迭代到环境不再扩大(不动点)或超过上限;
        // 验证不动点环境满足不变量。单轮转移会漏多轮累积(如 invariant(i < 5)
        // 配 i = i + 1,单轮 [0,0]→[1,1] 误判成立),不动点迭代则让 i 增长到
        // 条件域,正确拒绝。迭代上限防御发散(不收敛则保守保留运行时 assert)。
        val bodyStmts = stmt.body.stmts.dropWhile { it is CoreBindStmt && it.name.contains('$') }.drop(1)
        var env = entry
        var converged = false
        repeat(MAX_CONVERGENCE_ITERATIONS) {
            val afterBody = simulateBlock(bodyStmts, env) ?: return false
            val next = afterBody.narrow(stmt.cond, truth = true)
            val joined = mergeEnvs(env, next)
            // RangeEnvironment 是普通 class,== 是引用比较;用结构相等判定收敛。
            if (sameFacts(env, joined)) {
                converged = true
                return@repeat
            }
            env = joined
        }
        if (!converged) return false
        return provesInEnv(env, invariant)
    }

    /** 两个环境的逐变量区间并集(取更宽区间)。 */
    private fun mergeEnvs(a: RangeEnvironment, b: RangeEnvironment): RangeEnvironment {
        var out = a
        for (name in b.names()) {
            val bf = b[name] ?: continue
            val af = a[name]
            val range = if (af == null) bf.range else af.range.union(bf.range)
            out = out.with(name, bf.type, range, bf.condition, bf.arrayLength, af?.immutable == true && bf.immutable)
        }
        return out
    }

    /** 结构相等:两个环境的所有名字区间一致(RangeEnvironment 无 equals,须手比)。 */
    private fun sameFacts(a: RangeEnvironment, b: RangeEnvironment): Boolean {
        if (a.names() != b.names()) return false
        return a.names().all { name ->
            val af = a[name] ?: return false
            val bf = b[name] ?: return false
            af.range == bf.range && af.arrayLength == bf.arrayLength
        }
    }

    /** 移除已证明的 invariant assert:跳过前置 ANF 临时绑定后删除首个断言语句。 */
    private fun removeInvariantAssert(body: CoreBlock): CoreBlock {
        val rest = body.stmts.dropWhile { it is CoreBindStmt && it.name.contains('$') }
        return if (rest.firstOrNull() is CoreMultiBranch) {
            CoreBlock(body.stmts.drop(body.stmts.size - rest.size + 1), body.span)
        } else {
            body
        }
    }

    /**
     * 在指定环境下证明布尔表达式恒真:经 narrow 收窄后,若涉及变量的区间
     * 均未被收窄,则原环境已满足该表达式(恒真);任一区间被收窄说明存在
     * 不满足的值,不能证明。BoolAnd 会分解收窄,正确覆盖合取式;BoolOr 的
     * 收窄不受支持(恒真不可证),保守返回 false——保留运行时检查。
     */
    private fun provesInEnv(env: RangeEnvironment, expr: CoreExpr): Boolean {
        val narrowed = env.narrow(expr, truth = true)
        return namesIn(expr).all { name ->
            narrowed[name]?.range == env[name]?.range
        }
    }

    /** 轻量区间模拟:顺序应用一条语句对环境的更新;无法建模返回 null。 */
    private fun simulateStmt(stmt: CoreStmt, env: RangeEnvironment): RangeEnvironment? = when (stmt) {
        is CoreBindStmt -> {
            val analysis = RangeAnalysis(env)
            env.with(
                stmt.name, stmt.value.type, analysis.rangeOf(stmt.value),
                condition = (stmt.value as? CoreBinaryExpr),
                arrayLength = (stmt.value.type as? SemaType.Array)?.let { analysis.arrayLengthOf(stmt.value) },
                immutable = stmt.kind == BindKind.Val,
            )
        }
        is CoreAssignStmt -> {
            val target = stmt.target as? CoreNameLValue ?: return env
            val type = env[target.name]?.type ?: stmt.value.type
            env.with(
                target.name, type, RangeAnalysis(env).rangeOf(stmt.value),
                arrayLength = (stmt.value.type as? SemaType.Array)?.let { RangeAnalysis(env).arrayLengthOf(stmt.value) },
                immutable = env[target.name]?.immutable ?: false,
            )
        }
        is CoreMultiBranch -> {
            var acc: RangeEnvironment? = null
            var fallthrough = env
            for (b in stmt.branches) {
                val condEnv = fallthrough.narrow(b.cond, truth = true)
                val blockEnv = simulateBlock(b.block.stmts, condEnv) ?: return null
                acc = if (acc == null) blockEnv else acc.merge(blockEnv)
                fallthrough = fallthrough.narrow(b.cond, truth = false)
            }
            val elseEnv = stmt.elseBlock?.let { simulateBlock(it.stmts, fallthrough) } ?: fallthrough
            val result = if (acc == null) elseEnv else acc.merge(elseEnv)
            result ?: env
        }
        is CoreScopeStmt -> {
            val inner = simulateBlock(stmt.block.stmts, env) ?: return null
            inner.restoreLocals(env)
        }
        is CoreWhileStmt -> {
            // 嵌套循环:内部迭代不对外暴露(环境不变),但若其域内改写本层被模拟
            // 的名字,区间转移失真——放弃验证(保守保留运行时 assert)。
            val rebinds = rebindsIn(stmt)
            if (env.names().any { it in rebinds && !it.contains('$') }) null else env
        }
        else -> env
    }

    private fun simulateBlock(stmts: List<CoreStmt>, env: RangeEnvironment): RangeEnvironment? {
        var e = env
        for (s in stmts) {
            e = simulateStmt(s, e) ?: return null
        }
        return e
    }

    /** 活跃归纳事实栈:嵌套 for-in 时外层循环变量的事实在内层 body 仍成立。 */
    private val inductionFacts = mutableListOf<InductionFact>()

    private data class InductionFact(val name: String, val type: SemaType, val range: Range)

    /**
     * 归纳事实的识别与构造,两个来源(循环条件与更新方向必须匹配;条件边界
     * 支持严格 `<`/`>` 与非严格 `≤`/`≥`,非严格形态的区间端点不收缩一格;
     * 循环变量在比较任一侧——候选解释按「左侧原样、右侧翻向 `n > i` ≡
     * `i < n`」序尝试,取第一个通过全部守卫的解释):
     *  - LowerFor 产物(`step` 字段):`for i in lo..hi` → `while <Lt(i, hi)> { body } step { i = i + 1 }`;
     *  - 通用 while 的 body 内更新:`while <Lt(i, n)> { ...; i = i + 2 }`、`var i = n; while <Gt(i, 0)> { ...; i = i - 1 }`。
     * 区间 soundness 依据:循环条件每轮求值给出更新方向上的界、变量沿该方向
     * 单调、更新表达式的溢出由检查拦截(trap 后赋值不执行)。条件界在循环域
     * 内不得被重绑——界被改写后循环前的值域事实跨迭代失效(陈旧事实会误证
     * 消除检查,见 [rebindsIn] 守卫)。线性更新(增
     * `+k` / 减 `-k`,k ≥ 0)无条件单调;乘除更新(`*k` / `/k`,k ≥ 1)的单调
     * 性依赖非负前提——负值翻倍更负、负值除法向零回移,故要求初值(增)或
     * 条件界(减)非负。步长 k 为字面量,或值域可证非负/正的表达式(单赋值
     * 绑定递归解析、涉及名字块内未被改写,见 [stepOperandBound]);错配
     * (Lt + Sub / Gt + Add 的发散形态)、负系数与不可证值域的步长不识别,
     * 保守走原路径。continue 停滞与分支内更新都保持单调,break 提前退出不影响。
     */
    private fun inductionFact(stmt: CoreWhileStmt): InductionFact? {
        val cond = conditionOf(stmt.cond) as? CoreBinaryExpr ?: return null
        // 候选解释:循环变量在左侧(op 原样)或在右侧(等价翻向,`n > i` ≡ `i < n`)。
        // 两侧皆名字时按序尝试、取第一个通过全部守卫的候选——错误解释被既有
        // 守卫拦截:它的界是被真实更新的循环变量(在重绑集内)或更新方向与
        // 条件错配(画像 NonMonotonic)。
        val candidates = buildList {
            (cond.left as? CoreNameExpr)?.let { add(Triple(it, cond.op, cond.right)) }
            (cond.right as? CoreNameExpr)?.let { right ->
                flipComparison(cond.op)?.let { add(Triple(right, it, cond.left)) }
            }
        }
        for ((variable, op, boundExpr) in candidates) {
            inductionFactFor(stmt, variable, op, boundExpr)?.let { return it }
        }
        return null
    }

    /** 单个候选解释的归纳事实构造;任一守卫不命中即 null(保守放弃该解释)。 */
    private fun inductionFactFor(
        stmt: CoreWhileStmt,
        variable: CoreNameExpr,
        op: BinOp,
        boundExpr: CoreExpr,
    ): InductionFact? {
        val increasing = when (op) {
            BinOp.Lt, BinOp.Le -> true
            BinOp.Gt, BinOp.Ge -> false
            else -> return null
        }
        // 严格边界(`<`/`>`)的区间端点要收缩一格;非严格(`≤`/`≥`)直接取条件界
        val strict = op == BinOp.Lt || op == BinOp.Gt
        val bodyProfile = monotonicUpdatesOnly(stmt.body, variable.name, increasing)
        val stepProfile = stmt.step?.let { monotonicUpdatesOnly(it, variable.name, increasing) } ?: UpdateProfile.Linear
        val profile = when {
            bodyProfile == UpdateProfile.NonMonotonic || stepProfile == UpdateProfile.NonMonotonic ->
                UpdateProfile.NonMonotonic
            bodyProfile == UpdateProfile.NeedsNonNeg || stepProfile == UpdateProfile.NeedsNonNeg ->
                UpdateProfile.NeedsNonNeg
            else -> UpdateProfile.Linear
        }
        val initial = environment[variable.name]?.range ?: return null
        // 循环域内重绑的名字集合:条件界不得在其中——界被改写后,循环前的
        // 值域事实跨迭代失效(界可能沿更新方向无界增长,循环变量随之越过
        // 陈旧事实的区间),陈旧事实会误证消除检查,故不识别(soundness)。
        val rebinds = rebindsIn(stmt)
        if (namesIn(boundExpr).any { it in rebinds }) return null
        val bound = RangeAnalysis(environment).rangeOf(boundExpr)
        // 乘除的单调前提:增方向要求初值下界 ≥ 0(负值翻倍更负),减方向要求条件下界 ≥ 0(负值除法向零回移)
        if (profile == UpdateProfile.NeedsNonNeg) {
            val relevant = if (increasing) initial.lower else bound.lower
            if (relevant !is Bound.Finite || relevant.value.signum() < 0) return null
        }
        if (profile == UpdateProfile.NonMonotonic) return null
        val range = if (increasing) {
            // 增形态:v < hi(v ≤ hi)→ v ∈ [初值下界, hi 上界 - 1(上界)]
            val upper = (bound.upper as? Bound.Finite)?.value ?: return null
            val lower = (initial.lower as? Bound.Finite)?.value ?: return null
            val limit = if (strict) upper.dec() else upper
            if (lower > limit) return null
            Range(Bound.Finite(lower), Bound.Finite(limit))
        } else {
            // 减形态:v > lo(v ≥ lo)→ v ∈ [lo 下界 + 1(下界), 初值上界]
            val lower = (bound.lower as? Bound.Finite)?.value ?: return null
            val upper = (initial.upper as? Bound.Finite)?.value ?: return null
            val start = if (strict) lower.inc() else lower
            if (start > upper) return null
            Range(Bound.Finite(start), Bound.Finite(upper))
        }
        return InductionFact(variable.name, variable.type, range)
    }

    /** 块内更新的单调性画像:线性单调 / 单调但依赖非负前提 / 存在破坏单调的更新。 */
    private enum class UpdateProfile { Linear, NeedsNonNeg, NonMonotonic }

    /**
     * 归纳失败后的区间不动点收敛:非单调但有界的更新形态(如 `i = i / 2` 的
     * 向下取整收敛、`i = (i + n) % m` 的模循环)单调画像不识别,但区间迭代
     * 可以证明其有界。从入口值域出发,把 body/step 内的更新表达式视为转移
     * 函数:每轮把变量的当前区间代入更新表达式求值(经临时环境),并集后与
     * 循环条件界交集,直到不动点(区间不再扩大)或超过迭代上限。
     *
     * soundness:转移函数用区间求值覆盖"每轮 body 执行点变量的所有可达值",
     * 循环条件每轮求值给出界,不动点区间包含全部可达值——用它作归纳事实
     * 证明循环内运算是 sound 的。收敛判定要求区间有限(端点 finite),否则
     * 全域无意义,保守放弃。更新操作数内的名字若在循环域内被改写,其区间
     * 由联合迭代本身给出;但涉及调用写回的名字无法静态建模,整体放弃
     * (沿用 rebindsIn 守卫)。
     */
    private fun convergedRanges(stmt: CoreWhileStmt): Map<String, Range> {
        val cond = conditionOf(stmt.cond) as? CoreBinaryExpr ?: return emptyMap()
        // 循环域内被改写的整数变量集合(循环变量 + 累积变量,排除 ANF 临时名)。
        val updatesBy = LinkedHashMap<String, MutableList<CoreExpr>>()
        val order = mutableListOf<String>()
        val collect = object : CoreWalk() {
            override fun walkStmt(s: CoreStmt) {
                (s as? CoreAssignStmt)?.let {
                    val target = (it.target as? CoreNameLValue)?.name
                    if (target != null && !target.contains('$') && environment[target]?.type is SemaType.Bits) {
                        updatesBy.getOrPut(target) { mutableListOf() }.add(it.value)
                        if (target !in order) order += target
                    }
                }
                super.walkStmt(s)
            }
        }
        collect.walkBlock(stmt.body)
        stmt.step?.let(collect::walkBlock)
        if (updatesBy.isEmpty()) return emptyMap()
        // 条件界名字在循环域内被改写则放弃:界被改写后每轮收窄基于不同界,
        // 收敛区间失真(同归纳守卫的 rebindsIn 纪律)。
        val rebinds = rebindsIn(stmt)
        if (namesIn(cond).any { it in rebinds }) return emptyMap()
        // 调用写回的名字无法静态建模(写回值任意),出现即整体放弃。
        val writtenBack = mutableSetOf<String>()
        val wb = object : CoreWalk() {
            override fun walkExpr(e: CoreExpr) {
                if (e is CoreCallExpr) writtenBack += callWrittenArgNames(e)
                super.walkExpr(e)
            }
        }
        wb.walkBlock(stmt.body)
        stmt.step?.let(wb::walkBlock)
        if (writtenBack.isNotEmpty()) return emptyMap()
        // 入口各变量的当前事实。
        val current = HashMap<String, Range>()
        for (name in order) {
            val fact = environment[name] ?: return emptyMap()
            current[name] = fact.range
        }
        // 循环条件界(每轮交集收窄;不满足条件的值不可能出现在 body 执行点)。
        // 用 narrow 精化而非 rangeOf:比较表达式的 rangeOf 是全域,须按条件收窄。
        var converged = false
        repeat(MAX_CONVERGENCE_ITERATIONS) {
            var changed = false
            for (name in order) {
                val range = jointTransfer(name, current, updatesBy.getValue(name)) ?: return emptyMap()
                // 以转移结果为该变量事实,收窄循环条件为真——不满足条件的值不可能在 body 执行点。
                val fact = environment[name] ?: return emptyMap()
                val narrowedEnv = environment.with(name, fact.type, range, fact.condition, fact.arrayLength, fact.immutable)
                val bounded = narrowedEnv.narrow(cond, truth = true)[name]?.range ?: return emptyMap()
                val next = current[name]!!.union(bounded)
                if (next != current[name]) {
                    current[name] = next
                    changed = true
                }
            }
            if (!changed) {
                converged = true
                return@repeat
            }
        }
        if (!converged) return emptyMap()
        // 全部收敛到有限区间才接受。
        val out = LinkedHashMap<String, Range>()
        for (name in order) {
            val r = current[name] ?: return emptyMap()
            if (r.lower !is Bound.Finite || r.upper !is Bound.Finite) return emptyMap()
            if (r.isEmpty) return emptyMap()
            out[name] = r
        }
        return out
    }

    /** 联合转移:把全部目标变量的当前区间代入更新表达式求值(并集该变量的全部更新)。 */
    private fun jointTransfer(
        name: String,
        current: Map<String, Range>,
        updates: List<CoreExpr>,
    ): Range? {
        var acc: Range? = null
        for (update in updates) {
            var local = environment
            // 当前联合区间覆盖所有被跟踪目标;其余名字读循环前事实。
            for ((n, r) in current) {
                val f = environment[n] ?: continue
                local = local.with(n, f.type, r, f.condition, f.arrayLength, f.immutable)
            }
            val range = RangeAnalysis(local).rangeOf(update)
            if (range.isEmpty) return null
            acc = if (acc == null) range else acc.union(range)
        }
        return acc
    }

    companion object {
        /** 不动点收敛的迭代上限:线性更新 2-3 轮即收敛,模/整除收敛更快;上限防病态循环。 */
        private const val MAX_CONVERGENCE_ITERATIONS = 16
    }


    /**
     * 块内对某个变量的更新分析结果:单调性画像 + 更新表达式序列(顺序语义)。
     * 序列供两层消费——归纳识别的单调画像,以及归纳失败后的区间不动点收敛
     * (非单调但有界更新:如 `i = i / 2` 的向下取整收敛、`i = (i + n) % m`
     * 的模循环,单调画像不识别,但区间迭代可以证明其有界)。
     */
    private class UpdateAnalysis(
        val profile: UpdateProfile,
        val updates: List<CoreExpr>,
    )

    /**
     * 块内对 [variable] 的全部赋值沿 [increasing] 方向的单调性画像
     * (增:`+k` 线性或 `*k` 非负前提;减:`-k` 线性或 `/k` 非负前提;k 为
     * 字面量或值域可证的表达式——单赋值绑定递归解析,见 [stepOperandBound];
     * 块内无赋值即变量恒为初值,线性)。先一遍收集块内的绑定次数/赋值名字
     * 全集与更新序列(顶层名字回溯在收集时点快照,保持顺序语义),再逐个
     * 画像:步长操作数的稳定性守卫需要完整的赋值集合——操作数(或其内部
     * 名字)在块内任意位置被改写都可能破坏跨迭代单调性。绑定映射跨嵌套块
     * 共享:恰好绑定一次的单赋值绑定(ANF 临时、块内 val)可递归解析到绑定
     * 值;同名多绑定(兄弟作用域遮蔽)无法归值,一律拒绝解析。
     *
     * 「改写」含调用写回:传给 rw/var 形参的裸名实参被调方成功时写回,值
     * 在调用点变化而无赋值语句——写回名字计入 assigned(步长守卫),写回
     * 循环变量本身则单调性被任意跳跃破坏,直接 NonMonotonic。
     */
    private fun monotonicUpdatesOnly(block: CoreBlock, variable: String, increasing: Boolean): UpdateProfile =
        updatesOf(block, variable, increasing).profile

    private fun updatesOf(block: CoreBlock, variable: String, increasing: Boolean): UpdateAnalysis {
        val locals = HashMap<String, CoreExpr>()
        val bindingCount = HashMap<String, Int>()
        val assigned = mutableSetOf<String>()
        val updates = mutableListOf<CoreExpr>()
        var variableWrittenBack = false
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                when (stmt) {
                    is CoreBindStmt -> {
                        locals[stmt.name] = stmt.value
                        bindingCount[stmt.name] = (bindingCount[stmt.name] ?: 0) + 1
                    }
                    is CoreAssignStmt -> {
                        val target = (stmt.target as? CoreNameLValue)?.name
                        if (target != null) {
                            assigned += target
                            if (target == variable) {
                                val v = stmt.value
                                updates += if (v is CoreNameExpr) locals[v.name] ?: v else v
                            }
                        }
                    }
                    else -> Unit
                }
                super.walkStmt(stmt)
            }

            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreCallExpr) {
                    for (written in callWrittenArgNames(expr)) {
                        assigned += written
                        if (written == variable) variableWrittenBack = true
                    }
                }
                super.walkExpr(expr)
            }
        }.walkBlock(block)
        val resolvable = HashMap<String, CoreExpr>()
        val ambiguous = mutableSetOf<String>()
        for ((name, count) in bindingCount) {
            if (count == 1) resolvable[name] = locals.getValue(name) else ambiguous += name
        }
        if (variableWrittenBack) return UpdateAnalysis(UpdateProfile.NonMonotonic, updates)
        var profile = UpdateProfile.Linear
        for (value in updates) {
            profile = combine(profile, updateProfile(value, variable, increasing, resolvable, ambiguous, assigned))
        }
        return UpdateAnalysis(profile, updates)
    }

    private fun combine(left: UpdateProfile, right: UpdateProfile): UpdateProfile = when {
        left == UpdateProfile.NonMonotonic || right == UpdateProfile.NonMonotonic -> UpdateProfile.NonMonotonic
        left == UpdateProfile.NeedsNonNeg || right == UpdateProfile.NeedsNonNeg -> UpdateProfile.NeedsNonNeg
        else -> UpdateProfile.Linear
    }

    /**
     * 条件方向上的单调更新画像:线性(`+k`/`-k`,k ≥ 0,两侧可交换)、
     * 乘除(`*k`/`/k`,k ≥ 1,单调但需非负前提)、其余(负系数、不可证
     * 值域的步长、错配)不单调。
     */
    private fun updateProfile(
        value: CoreExpr,
        variable: String,
        increasing: Boolean,
        resolvable: Map<String, CoreExpr>,
        ambiguous: Set<String>,
        assigned: Set<String>,
    ): UpdateProfile {
        val updated = value as? CoreBinaryExpr ?: return UpdateProfile.NonMonotonic
        val leftVar = (updated.left as? CoreNameExpr)?.name == variable
        val rightVar = (updated.right as? CoreNameExpr)?.name == variable
        val step = when {
            leftVar -> updated.right
            rightVar -> updated.left
            else -> return UpdateProfile.NonMonotonic
        }
        // 单调门槛:加减步长 ≥ 0 即沿条件方向不回退(恒增/恒减);乘除要求
        // ≥ 1(乘 0 会把值拉回 0 破坏下界不变量,除 0 是运行时 trap)。
        val minStep = when (updated.op) {
            BinOp.Add, BinOp.Sub -> BigInteger.ZERO
            BinOp.Mul, BinOp.Div -> BigInteger.ONE
            else -> return UpdateProfile.NonMonotonic
        }
        val stepBound = stepOperandBound(step, resolvable, ambiguous, assigned) ?: return UpdateProfile.NonMonotonic
        if (stepBound < minStep) return UpdateProfile.NonMonotonic
        return when {
            increasing && updated.op == BinOp.Add -> UpdateProfile.Linear
            !increasing && updated.op == BinOp.Sub -> UpdateProfile.Linear
            updated.op == BinOp.Mul && increasing -> UpdateProfile.NeedsNonNeg
            updated.op == BinOp.Div && !increasing -> UpdateProfile.NeedsNonNeg
            else -> UpdateProfile.NonMonotonic
        }
    }

    /**
     * 步长操作数的可证下界:字面量直接取值;其余形态先经单赋值绑定递归
     * 解析到叶子形态([resolveThrough]),再求值域——名字读循环前环境的
     * 值域事实,复合表达式交给 [RangeAnalysis]。解析全程涉及的名字都不得
     * 在块内被赋值(值跨迭代恒定,下界在每个更新点都成立);同名多绑定
     * 不追溯。任一环节不满足返回 null(保守不识别)。
     * soundness:操作数恒定 ⇒ 更新表达式沿条件方向单调 ⇒ 归纳区间
     * `[初值, 条件界]` 覆盖每轮 body 执行点的实际值。
     */
    private fun stepOperandBound(
        step: CoreExpr,
        resolvable: Map<String, CoreExpr>,
        ambiguous: Set<String>,
        assigned: Set<String>,
    ): BigInteger? {
        if (namesIn(step).any { it in assigned }) return null
        val resolved = resolveThrough(step, resolvable, ambiguous, depth = 0) ?: return null
        if (namesIn(resolved).any { it in assigned }) return null
        val range = when (resolved) {
            is CoreIntLit -> Range.singleton(resolved.value)
            is CoreNameExpr -> environment[resolved.name]?.range ?: return null
            else -> RangeAnalysis(environment).rangeOf(resolved)
        }
        return (range.lower as? Bound.Finite)?.value
    }

    /**
     * 单赋值绑定解析:名字递归替换为绑定值(ANF 临时、恰好绑定一次的块内
     * val);同名多绑定(ambiguous)无法归值,整体返回 null。Val 绑定不可
     * 重赋、无环,解析必然终止;深度上限防御病态绑定链。
     */
    private fun resolveThrough(expr: CoreExpr, resolvable: Map<String, CoreExpr>, ambiguous: Set<String>, depth: Int): CoreExpr? {
        if (depth > 64) return null
        return when (expr) {
            is CoreNameExpr -> resolvable[expr.name]?.let { resolveThrough(it, resolvable, ambiguous, depth + 1) }
                ?: if (expr.name in ambiguous) null else expr
            is CoreBinaryExpr -> {
                val left = resolveThrough(expr.left, resolvable, ambiguous, depth + 1) ?: return null
                val right = resolveThrough(expr.right, resolvable, ambiguous, depth + 1) ?: return null
                expr.copy(left = left, right = right)
            }
            is CoreUnaryMinus -> {
                val inner = resolveThrough(expr.inner, resolvable, ambiguous, depth + 1) ?: return null
                expr.copy(inner = inner)
            }
            else -> expr
        }
    }

    /** 表达式内全部名字引用。 */
    private fun namesIn(expr: CoreExpr): List<String> {
        val names = mutableListOf<String>()
        object : CoreWalk() {
            override fun walkExpr(e: CoreExpr) {
                if (e is CoreNameExpr) names += e.name
                super.walkExpr(e)
            }
        }.walkExpr(expr)
        return names
    }

    /** 比较方向的等价翻向:循环变量在条件右侧时 `n > i` ≡ `i < n`。 */
    private fun flipComparison(op: BinOp): BinOp? = when (op) {
        BinOp.Lt -> BinOp.Gt
        BinOp.Le -> BinOp.Ge
        BinOp.Gt -> BinOp.Lt
        BinOp.Ge -> BinOp.Le
        else -> null
    }

    /** 循环域(cond、body 与 step,含嵌套块/分支)内被整体重绑的名字集合:裸名
     *  赋值目标,或调用写回(传给 rw/var 形参的裸名实参——被调方成功时写回,
     *  值在调用点变化而无赋值语句)。条件界的稳定性守卫与循环后的事实恢复
     *  以此为准(cond 每轮求值,其中的写回同样使事实跨迭代失效)。 */
    private fun rebindsIn(stmt: CoreWhileStmt): Set<String> {
        val out = mutableSetOf<String>()
        val walker = object : CoreWalk() {
            override fun walkStmt(s: CoreStmt) {
                (s as? CoreAssignStmt)?.let { (it.target as? CoreNameLValue)?.let { t -> out += t.name } }
                super.walkStmt(s)
            }

            override fun walkExpr(e: CoreExpr) {
                if (e is CoreCallExpr) out += callWrittenArgNames(e)
                super.walkExpr(e)
            }
        }
        walker.walkExpr(stmt.cond)
        walker.walkBlock(stmt.body)
        stmt.step?.let(walker::walkBlock)
        return out
    }

    /**
     * 条件表达式的回溯:ANF 把 while 条件包成 BlockExpr(临时绑定 + 名字引用),
     * 名字再回溯到绑定值(块内局部优先,其次环境事实)。
     */
    private fun conditionOf(expr: CoreExpr): CoreExpr? = when (expr) {
        is CoreBlockExpr -> {
            val locals = HashMap<String, CoreExpr>()
            var last: CoreExpr? = null
            for (stmt in expr.block.stmts) {
                when (stmt) {
                    is CoreBindStmt -> locals[stmt.name] = stmt.value
                    is CoreExprStmt -> last = stmt.expr
                    else -> return null
                }
            }
            last?.let { named(it, locals) }
        }
        is CoreNameExpr -> named(expr, emptyMap())
        else -> expr
    }

    private fun named(expr: CoreExpr, locals: Map<String, CoreExpr>): CoreExpr? {
        if (expr !is CoreNameExpr) return expr
        return locals[expr.name]?.let { conditionOf(it) } ?: environment[expr.name]?.condition?.let { conditionOf(it) } ?: expr
    }

    /**
     * @ensures 的出口验证:每个成功 return 的值求值一次绑定为临时,把条件里的
     * `result` 名字替换为该临时后插检查,违反即 trap——调用点引用的返回值事实
     * 在运行时成立。失败传播(fail)与循环跳转出口不受契约约束。
     */
    private fun rewriteExit(stmt: CoreExitStmt): List<CoreStmt> {
        if (currentEnsures.isEmpty() || stmt.effect != ExitEffect.Success) {
            return super.rewriteStmt(stmt)
        }
        val lowered = super.rewriteStmt(stmt)
        val exit = lowered.lastOrNull() as? CoreExitStmt ?: return lowered
        val value = exit.value ?: return lowered
        val (resultStmt, result) = bindTemp(value, "ensures_result")
        val checks = currentEnsures.map { ensures ->
            val (pre, loweredCondition) = rewriteExpr(substituteResult(ensures, result.name, value.type, stmt.span))
            contractCheck(wrapPre(pre, loweredCondition), "ensures violated", stmt.span)
        }
        return lowered.dropLast(1) + listOf(resultStmt) + checks + listOf(exit.copy(value = result))
    }

    /** 调用点的被调方 @ensures 契约;仅 @checked 被调方(出口被验证)可信。 */
    private fun ensuresOf(value: CoreExpr): List<CoreExpr> {
        val callee = (value as? CoreCallExpr)?.callee as? CoreNameExpr ?: return emptyList()
        val fn = functionTable[callee.name] ?: return emptyList()
        return if (fn.checkedArithmetic) fn.ensures else emptyList()
    }

    /** 把契约条件里的 `result` 名字替换为 [bindName](调用点绑定/出口临时)。 */
    private fun substituteResult(expr: CoreExpr, bindName: String, type: SemaType, span: Span): CoreExpr = when (expr) {
        is CoreNameExpr -> if (expr.name == "result") {
            CoreNameExpr(bindName, LocalSymbol(bindName, type, BindKind.Val), type, move = false, span = span)
        } else {
            expr
        }
        is CoreBinaryExpr -> expr.copy(
            left = substituteResult(expr.left, bindName, type, span),
            right = substituteResult(expr.right, bindName, type, span),
        )
        is CoreUnaryMinus -> expr.copy(inner = substituteResult(expr.inner, bindName, type, span))
        is CoreCastExpr -> expr.copy(inner = substituteResult(expr.inner, bindName, type, span))
        else -> expr
    }

    private fun rewriteBranches(stmt: CoreMultiBranch): List<CoreStmt> {
        val prefix = mutableListOf<CoreStmt>()
        var fallthrough = environment
        val exits = mutableListOf<RangeEnvironment>()
        val branches = stmt.branches.mapIndexed { index, branch ->
            val (pre, condition) = rewriteExpr(branch.cond)
            val conditionWithPre = if (index == 0) {
                prefix += pre
                condition
            } else {
                wrapPre(pre, condition)
            }
            environment = fallthrough.narrow(conditionWithPre, truth = true)
            val block = rewriteBlock(branch.block)
            // 发散感知:以 trap/fail/return 结尾的臂出口不可达,其环境不参与合并——
            // assert 展开的 else 臂是纯 trap,条件事实因此保留给后续代码。
            if (!diverges(block)) exits += environment
            fallthrough = fallthrough.narrow(conditionWithPre, truth = false)
            branch.copy(cond = conditionWithPre, block = block)
        }
        val elseBlock = stmt.elseBlock?.let { original ->
            environment = fallthrough
            val lowered = rewriteBlock(original)
            if (!diverges(lowered)) exits += environment
            lowered
        } ?: run {
            exits += fallthrough
            null
        }
        if (exits.isNotEmpty()) {
            environment = exits.reduce { left, right -> left.merge(right) }
        }
        // 全臂发散时后续不可达,环境保持当前值即可(不影响可达路径的证明)。
        return prefix + CoreMultiBranch(branches, elseBlock, stmt.span)
    }

    /** 块是否以确定发散的语句结尾(trap/fail 表达式或任何控制出口)。 */
    private fun diverges(block: CoreBlock): Boolean = when (val last = block.stmts.lastOrNull()) {
        is CoreExprStmt -> last.expr is CoreTrapExpr || last.expr is CoreFailExpr
        is CoreExitStmt -> true
        else -> false
    }

    override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
        is CoreIndexExpr -> rewriteIndex(expr)
        is CoreLambdaExpr -> emptyList<CoreStmt>() to expr
        is CoreUnaryMinus -> rewriteNeg(expr)
        is CoreCastExpr -> rewriteCast(expr)
        is CoreCallExpr -> rewriteCall(expr)
        is CoreBinaryExpr -> when (expr.op) {
            BinOp.Add, BinOp.Sub, BinOp.Mul -> rewriteOverflowBinary(expr)
            BinOp.Div, BinOp.Mod -> rewriteDivision(expr)
            BinOp.Shl, BinOp.Shr -> rewriteShift(expr)
            else -> super.rewriteExpr(expr)
        }
        else -> super.rewriteExpr(expr)
    }

    /**
     * 调用写回失效:传给 rw/var 形参的裸名实参被调方成功时写回(失败路径的
     * 回滚静态不可分辨),值可任意变化——调用点即失效该名字的事实(值域全域、
     * 长度与条件事实清除),陈旧事实会误证消除检查。保守纪律:不做跨函数
     * 分析(不看被调方是否真写该形参),与 BoundsProve 的 callWrittenArgNames
     * 同口径;归纳守卫(rebindsIn/单调画像)另行覆盖循环域。
     */
    private fun rewriteCall(expr: CoreCallExpr): Pair<List<CoreStmt>, CoreExpr> {
        val (pre, lowered) = super.rewriteExpr(expr)
        for (name in callWrittenArgNames(expr)) {
            environment[name]?.let { fact ->
                environment = environment.with(
                    name, fact.type, RangeEnvironment.fullRange(fact.type),
                    arrayLength = null, immutable = false,
                )
            }
        }
        // ffi 指针权限(阶段 2,notAlias 数据流检查)由 FfiPermissionCheck pass 统一处理
        // (作用于全部函数,不只 @checked;本函数仅做算术值域证明)。
        return pre to lowered
    }

    override fun rewriteLValue(lvalue: CoreLValue): Pair<List<CoreStmt>, CoreLValue> {
        val (pre, lowered) = super.rewriteLValue(lvalue)
        if (lowered is CoreIndexLValue && !inLoop && provesBounds(lowered.index, lowered.receiver)) {
            lowered.boundsProven = true
        }
        return pre to lowered
    }

    private fun rewriteIndex(expr: CoreIndexExpr): Pair<List<CoreStmt>, CoreExpr> {
        val (pre, lowered) = super.rewriteExpr(expr)
        if (lowered is CoreIndexExpr && !inLoop && provesBounds(lowered.index, lowered.receiver)) {
            lowered.boundsProven = true
        }
        return pre to lowered
    }

    private fun rewriteOverflowBinary(expr: CoreBinaryExpr): Pair<List<CoreStmt>, CoreExpr> {
        val type = expr.type as? SemaType.Bits
        if (type == null || (type.arith != NumArith.Signed && type.arith != NumArith.Unsigned)) {
            return super.rewriteExpr(expr)
        }
        val (pre, loweredExpr) = super.rewriteExpr(expr)
        val lowered = loweredExpr as CoreBinaryExpr
        if (pre.isNotEmpty() || inLoop || !provesInRange(lowered)) {
            val (checkPre, result) = insertOverflowCheck(lowered)
            return pre + checkPre to result
        }
        return pre to lowered
    }

    private fun rewriteDivision(expr: CoreBinaryExpr): Pair<List<CoreStmt>, CoreExpr> {
        val type = expr.type as? SemaType.Bits
        // 无符号除/取模没有 MIN/-1 溢出形态；除零沿用既有运行时 trap。
        if (type == null || type.arith != NumArith.Signed) {
            return super.rewriteExpr(expr)
        }
        val (pre, loweredExpr) = super.rewriteExpr(expr)
        val lowered = loweredExpr as CoreBinaryExpr
        if (pre.isEmpty() && !inLoop && provesDivisionSafe(lowered, type)) {
            return pre to lowered
        }
        val (checkPre, result) = insertDivisionCheck(lowered, type)
        return pre + checkPre to result
    }

    private fun rewriteShift(expr: CoreBinaryExpr): Pair<List<CoreStmt>, CoreExpr> {
        val type = expr.type as? SemaType.Bits
        if (type == null || (type.arith != NumArith.Signed && type.arith != NumArith.Unsigned)) {
            return super.rewriteExpr(expr)
        }
        val (pre, loweredExpr) = super.rewriteExpr(expr)
        val lowered = loweredExpr as CoreBinaryExpr
        if (pre.isEmpty() && !inLoop && provesShiftSafe(lowered, type)) {
            return pre to lowered
        }
        val (checkPre, result) = insertShiftCheck(lowered, type)
        return pre + checkPre to result
    }

    private fun rewriteNeg(expr: CoreUnaryMinus): Pair<List<CoreStmt>, CoreExpr> {
        val type = expr.type as? SemaType.Bits
        if (type == null || (type.arith != NumArith.Signed && type.arith != NumArith.Unsigned)) {
            return super.rewriteExpr(expr)
        }
        val (pre, loweredExpr) = super.rewriteExpr(expr)
        val lowered = loweredExpr as CoreUnaryMinus
        if (pre.isEmpty() && !inLoop && provesNegSafe(lowered, type)) {
            return pre to lowered
        }
        val (checkPre, result) = insertNegCheck(lowered, type)
        return pre + checkPre to result
    }

    private fun rewriteCast(expr: CoreCastExpr): Pair<List<CoreStmt>, CoreExpr> {
        val from = expr.inner.type as? SemaType.Bits
        val to = expr.type as? SemaType.Bits
        // 值保持转换的源域必然包含于目标域，永不越界；可失败 as? 自带值域检查；
        // 浮点与其他数值域不进入整数证明，保持原样。
        if (from == null || to == null || expr.fallible ||
            expr.kind == ConversionKind.ValuePreserving ||
            (from.arith != NumArith.Signed && from.arith != NumArith.Unsigned) ||
            (to.arith != NumArith.Signed && to.arith != NumArith.Unsigned)
        ) {
            return super.rewriteExpr(expr)
        }
        val (pre, loweredExpr) = super.rewriteExpr(expr)
        val lowered = loweredExpr as CoreCastExpr
        if (pre.isEmpty() && !inLoop && proves(Predicate.InRangeOf(lowered.inner, Range.ofBits(to)))) {
            return pre to lowered
        }
        val (checkPre, result) = insertCastCheck(lowered, from, to)
        return pre + checkPre to result
    }

    private fun provesBounds(index: CoreExpr, receiver: CoreNode): Boolean {
        val analysis = RangeAnalysis(environment)
        val length = analysis.arrayLengthOf(receiver)
        val lengthValue = (length.lower as? Bound.Finite)?.value ?: BigInteger.ZERO
        val proven = lumos.proof.range.BoundsProof.proveIndex(
            index,
            receiver,
            analysis.rangeOf(index),
            lengthValue,
        ) is ProofResult.Proven
        if (!proven) return false
        // P1: MemoryFlow 集成——mut 数组接收者必须已知已初始化(fail-closed 守卫)。
        // 非 mut 接收者或非数组接收者不受此限制;mut 数组若未在 MemoryFlow
        // 中标记为已初始化,即使值域证明在界也不消除边界检查。
        val name = when (receiver) {
            is CoreNameExpr -> receiver.name
            is CoreNameLValue -> receiver.name
            else -> null
        }
        if (name != null) {
            val recvType = when (receiver) {
                is CoreNameExpr -> receiver.type
                is CoreNameLValue -> environment[name]?.type
                else -> null
            }
            val elemType = (recvType as? SemaType.Mut)?.elem
            if (elemType is SemaType.Array && !(name in currentInitializedBoxes)) {
                return false
            }
        }
        return true
    }

    private fun provesInRange(expr: CoreBinaryExpr): Boolean {
        val type = expr.type as? SemaType.Bits ?: return false
        return proves(Predicate.InRange(expr, type))
    }

    /** 除法免检查：`left != MIN` 或 `right != -1` 至少一个可证（除零由运行时兜底）。 */
    private fun provesDivisionSafe(expr: CoreBinaryExpr, type: SemaType.Bits): Boolean {
        val min = BigInteger.ONE.shiftLeft(type.width - 1).negate()
        return proves(Predicate.NotEqual(expr.left, min)) ||
            proves(Predicate.NotEqual(expr.right, BigInteger.ONE.negate()))
    }

    /**
     * 移位免检查：移位量必须落在 `[0, width)` 内（越界是底层 poison）；
     * 左移还需要区间乘 2^k 后仍在值域内，右移没有溢出形态。
     */
    private fun provesShiftSafe(expr: CoreBinaryExpr, type: SemaType.Bits): Boolean {
        val amountDomain = Range(Bound.Finite(BigInteger.ZERO), Bound.Finite(BigInteger.valueOf(type.width.toLong() - 1)))
        if (!proves(Predicate.InRangeOf(expr.right, amountDomain))) {
            return false
        }
        return expr.op != BinOp.Shl || proves(Predicate.InRange(expr, type))
    }

    /** 一元负号免检查：有符号要求操作数不取 `MIN`，无符号只有 0 的负号在值域内。 */
    private fun provesNegSafe(expr: CoreUnaryMinus, type: SemaType.Bits): Boolean = when (type.arith) {
        NumArith.Signed -> proves(Predicate.NotEqual(expr.inner, BigInteger.ONE.shiftLeft(type.width - 1).negate()))
        else -> proves(Predicate.InRangeOf(expr.inner, Range.singleton(BigInteger.ZERO)))
    }

    private fun proves(predicate: Predicate): Boolean {
        val context = ProofContext(SemanticsVersion.CheckedArithmeticV1, RangeProofBackend(RangeAnalysis(environment)))
        val request = ProofRequest(
            goal = predicate,
            assumptions = currentAssumptions(),
            semantics = SemanticsVersion.CheckedArithmeticV1,
        )
        return context.prove(request) is ProofResult.Proven
    }

    private fun currentAssumptions(): List<Predicate> = environment.names().sorted().flatMap { name ->
        val fact = environment[name]!!
        buildList {
            add(
                Predicate.KnownRange(
                    CoreNameExpr(name, LocalSymbol(name, fact.type, BindKind.Val), fact.type, move = false, span = Span.none),
                    fact.range,
                ),
            )
            fact.arrayLength?.let { length ->
                val lengthName = "len($name)"
                add(
                    Predicate.KnownRange(
                        CoreNameExpr(lengthName, LocalSymbol(lengthName, SemaType.USIZE, BindKind.Val), SemaType.USIZE, move = false, span = Span.none),
                        length,
                    ),
                )
            }
        }
    }

    /** 先求值左右操作数各一次，再用 wrapped 结果检测溢出；生成的检查不再递归 instrument。 */
    private fun insertOverflowCheck(expr: CoreBinaryExpr): Pair<List<CoreStmt>, CoreExpr> {
        val type = expr.type as SemaType.Bits
        val (leftStmt, left) = bindTemp(expr.left, "checked_left")
        val (rightStmt, right) = bindTemp(expr.right, "checked_right")
        val (resultStmt, result) = bindTemp(CoreBinaryExpr(expr.op, left, right, type, expr.span), "checked_result")
        val condition = overflowCondition(expr.op, left, right, result, type, expr.span)
        return listOf(leftStmt, rightStmt, resultStmt, trapBranch(condition, "${expr.op.name} overflow", expr.span)) to result
    }

    /** 除法溢出只有 `MIN / -1`（取模同型）：先各自求值一次，再在执行除法前拦截。 */
    private fun insertDivisionCheck(expr: CoreBinaryExpr, type: SemaType.Bits): Pair<List<CoreStmt>, CoreExpr> {
        val span = expr.span
        val (leftStmt, left) = bindTemp(expr.left, "checked_dividend")
        val (rightStmt, right) = bindTemp(expr.right, "checked_divisor")
        val min = int(BigInteger.ONE.shiftLeft(type.width - 1).negate(), type, span)
        val minusOne = int(BigInteger.ONE.negate(), type, span)
        val condition = and(cmp(BinOp.Eq, left, min, span), cmp(BinOp.Eq, right, minusOne, span), span)
        return listOf(leftStmt, rightStmt, trapBranch(condition, "${expr.op.name} overflow", span)) to
            CoreBinaryExpr(expr.op, left, right, type, span)
    }

    /**
     * 移位检查：先拦移位量（`< 0 || >= width` 是底层 poison），移位执行之后
     * 左移再用「回移不还原」检测丢位。检查在移位执行前 trap，poison 不会流进比较。
     */
    private fun insertShiftCheck(expr: CoreBinaryExpr, type: SemaType.Bits): Pair<List<CoreStmt>, CoreExpr> {
        val span = expr.span
        val (leftStmt, left) = bindTemp(expr.left, "checked_shift_base")
        val (amountStmt, amount) = bindTemp(expr.right, "checked_shift_amount")
        val amountType = expr.right.type as? SemaType.Bits ?: SemaType.I32
        val amountInvalid = or(
            cmp(BinOp.Lt, amount, int(BigInteger.ZERO, amountType, span), span),
            cmp(BinOp.Ge, amount, int(BigInteger.valueOf(type.width.toLong()), amountType, span), span),
            span,
        )
        val stmts = mutableListOf<CoreStmt>(leftStmt, amountStmt, trapBranch(amountInvalid, "shift amount out of range", span))
        val shifted = CoreBinaryExpr(expr.op, left, amount, type, span)
        if (expr.op != BinOp.Shl) {
            return stmts to shifted
        }
        val (resultStmt, result) = bindTemp(shifted, "checked_shift_result")
        stmts += resultStmt
        val shiftedBack = CoreBinaryExpr(BinOp.Shr, result, amount, type, span)
        stmts += trapBranch(cmp(BinOp.Ne, shiftedBack, left, span), "Shl overflow", span)
        return stmts to result
    }

    /** 一元负号：`0 - x` 的下降形态不变，只在其前置入 `x == MIN`（有符号）或 `x != 0`（无符号）拦截。 */
    private fun insertNegCheck(expr: CoreUnaryMinus, type: SemaType.Bits): Pair<List<CoreStmt>, CoreExpr> {
        val span = expr.span
        val (innerStmt, inner) = bindTemp(expr.inner, "checked_neg_operand")
        val condition = when (type.arith) {
            NumArith.Signed -> cmp(
                BinOp.Eq,
                inner,
                int(BigInteger.ONE.shiftLeft(type.width - 1).negate(), type, span),
                span,
            )
            else -> cmp(BinOp.Ne, inner, int(BigInteger.ZERO, type, span), span)
        }
        return listOf(innerStmt, trapBranch(condition, "Negation overflow", span)) to
            CoreUnaryMinus(inner, type, span)
    }

    /**
     * 转换检查：源数学值必须落在目标值域内（`Canonicalizing` 截断与 `Reinterpretation`
     * 位重解释都会改值）。比较在源类型下进行，界值超出源表示的一侧恒不违反，无需发射。
     */
    private fun insertCastCheck(expr: CoreCastExpr, from: SemaType.Bits, to: SemaType.Bits): Pair<List<CoreStmt>, CoreExpr> {
        val span = expr.span
        val targetDomain = Range.ofBits(to)
        val targetLower = (targetDomain.lower as Bound.Finite).value
        val targetUpper = (targetDomain.upper as Bound.Finite).value
        val sourceDomain = Range.ofBits(from)
        val sourceLower = (sourceDomain.lower as Bound.Finite).value
        val sourceUpper = (sourceDomain.upper as Bound.Finite).value
        val lowerViolates = sourceLower < targetLower
        val upperViolates = sourceUpper > targetUpper
        if (!lowerViolates && !upperViolates) {
            // 源值域整体包含于目标域：无论运行时取什么值都不可能越界。
            return emptyList<CoreStmt>() to expr
        }
        val (srcStmt, src) = bindTemp(expr.inner, "checked_cast_source")
        val condition = buildList {
            if (lowerViolates) add(cmp(BinOp.Lt, src, int(targetLower, from, span), span))
            if (upperViolates) add(cmp(BinOp.Gt, src, int(targetUpper, from, span), span))
        }.reduce { left, right -> or(left, right, span) }
        return listOf(srcStmt, trapBranch(condition, "Cast overflow", span)) to expr.copy(inner = src)
    }

    private fun trapBranch(condition: CoreExpr, message: String, span: Span): CoreMultiBranch = CoreMultiBranch(
        listOf(CoreBranch(condition, CoreBlock(listOf(CoreExprStmt(CoreTrapExpr(message, span), span)), span), span)),
        elseBlock = null,
        span = span,
    )

    private fun overflowCondition(
        op: BinOp,
        left: CoreNameExpr,
        right: CoreNameExpr,
        result: CoreNameExpr,
        type: SemaType.Bits,
        span: Span,
    ): CoreExpr {
        val zero = int(BigInteger.ZERO, type, span)
        return when (type.arith) {
            NumArith.Unsigned -> when (op) {
                BinOp.Add -> cmp(BinOp.Lt, result, left, span)
                BinOp.Sub -> cmp(BinOp.Lt, left, right, span)
                BinOp.Mul -> and(
                    cmp(BinOp.Ne, right, zero, span),
                    cmp(BinOp.Ne, div(result, right, type, span), left, span),
                    span,
                )
                else -> error("not arithmetic")
            }
            NumArith.Signed -> when (op) {
                BinOp.Add -> or(
                    and(and(cmp(BinOp.Gt, left, zero, span), cmp(BinOp.Gt, right, zero, span), span), cmp(BinOp.Lt, result, zero, span), span),
                    and(and(cmp(BinOp.Lt, left, zero, span), cmp(BinOp.Lt, right, zero, span), span), cmp(BinOp.Ge, result, zero, span), span),
                    span,
                )
                BinOp.Sub -> or(
                    and(and(cmp(BinOp.Ge, left, zero, span), cmp(BinOp.Lt, right, zero, span), span), cmp(BinOp.Lt, result, zero, span), span),
                    and(and(cmp(BinOp.Lt, left, zero, span), cmp(BinOp.Gt, right, zero, span), span), cmp(BinOp.Ge, result, zero, span), span),
                    span,
                )
                BinOp.Mul -> {
                    val min = int(BigInteger.ONE.shiftLeft(type.width - 1).negate(), type, span)
                    val minusOne = int(BigInteger.ONE.negate(), type, span)
                    or(
                        or(
                            and(cmp(BinOp.Eq, left, min, span), cmp(BinOp.Eq, right, minusOne, span), span),
                            and(cmp(BinOp.Eq, right, min, span), cmp(BinOp.Eq, left, minusOne, span), span),
                            span,
                        ),
                        and(cmp(BinOp.Ne, right, zero, span), cmp(BinOp.Ne, div(result, right, type, span), left, span), span),
                        span,
                    )
                }
                else -> error("not arithmetic")
            }
            else -> error("checked arithmetic requires integer operands")
        }
    }

    private fun int(value: BigInteger, type: SemaType.Bits, span: Span) = CoreIntLit(value, null, type, span)
    private fun cmp(op: BinOp, left: CoreExpr, right: CoreExpr, span: Span) = CoreBinaryExpr(op, left, right, SemaType.Bool, span)
    private fun and(left: CoreExpr, right: CoreExpr, span: Span) = cmp(BinOp.BoolAnd, left, right, span)
    private fun or(left: CoreExpr, right: CoreExpr, span: Span) = cmp(BinOp.BoolOr, left, right, span)
    private fun div(left: CoreExpr, right: CoreExpr, type: SemaType.Bits, span: Span) = CoreBinaryExpr(BinOp.Div, left, right, type, span)
}
