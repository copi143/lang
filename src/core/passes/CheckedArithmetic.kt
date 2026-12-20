package lumos.core.passes

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.ConversionKind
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

    override fun lower(): CoreProgram = program.copy(
        functions = program.functions.map { function ->
            if (!function.checkedArithmetic) {
                function
            } else {
                environment = RangeEnvironment.initial(function)
                currentEnsures = function.ensures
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
                val arrayLength = (bind.value.type as? SemaType.Array)?.let { RangeAnalysis(environment).arrayLengthOf(bind.value) }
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
                val arrayLength = (stmt.value.type as? SemaType.Array)?.let { RangeAnalysis(environment).arrayLengthOf(stmt.value) }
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
    private fun rewriteWhile(stmt: CoreWhileStmt): List<CoreStmt> {
        val previous = inLoop
        inLoop = true
        val fact = inductionFact(stmt)
        environment = environment.widenAll()
        for (active in inductionFacts) {
            environment = environment.with(active.name, active.type, active.range)
        }
        environment = environment.narrow(stmt.cond, truth = true)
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
        inLoop = previous
        return lowered
    }

    /** 活跃归纳事实栈:嵌套 for-in 时外层循环变量的事实在内层 body 仍成立。 */
    private val inductionFacts = mutableListOf<InductionFact>()

    private data class InductionFact(val name: String, val type: SemaType, val range: Range)

    /**
     * 归纳事实的识别与构造,自增有两个来源:
     *  - LowerFor 产物(`step` 字段):`for i in lo..hi` → `while <Lt(i, hi)> { body } step { t = i + 1; i = t }`;
     *  - 通用 while 的 body 末尾自增:`while <Lt(i, n)> { ...; i = i + 1 }`。
     * 条件与自增都可能包着 ANF 临时绑定,按块内局部绑定回溯。归纳区间的
     * soundness 只依赖三件事:循环条件每轮求值(上界)、变量自初值起单调不减
     * (下界,body 除自增外不改写)、自增量不溢出(上界 ≤ MAX 时自增被条件排除)。
     * continue 跳过自增只会停滞(区间仍覆盖),break 提前退出(不影响)。
     * 变量被改写(或初值/上界不可精确求值)时不给事实,保守走原路径。
     */
    private fun inductionFact(stmt: CoreWhileStmt): InductionFact? {
        val cond = conditionOf(stmt.cond) as? CoreBinaryExpr ?: return null
        if (cond.op != BinOp.Lt) return null
        val variable = cond.left as? CoreNameExpr ?: return null
        val stepIncrement = stmt.step?.let { incrementOf(it, variable.name) }
        if (stepIncrement == null && trailingIncrementOf(stmt.body, variable.name) == null) return null
        // 上界:循环条件的右端值域(LowerFor 的快照 val,事实已固化);下界:变量初始绑定的下界。
        val upper = (RangeAnalysis(environment).rangeOf(cond.right).upper as? Bound.Finite)?.value ?: return null
        val lower = (environment[variable.name]?.range?.lower as? Bound.Finite)?.value ?: return null
        if (lower > upper) return null
        // 循环变量被改写则单调性不成立,归纳不成立;
        // 自增赋值本身排除(step 或 body 末尾),其余语句不得写变量。
        if (stepIncrement != null) {
            // for 形态:自增在 step,body 直接扫
            if (writesTo(variable.name, stmt.body)) return null
            val stepWithoutIncrement = CoreBlock(
                stmt.step.stmts.filterNot { s -> s is CoreAssignStmt && (s.target as? CoreNameLValue)?.name == variable.name },
                stmt.step.span,
            )
            if (writesTo(variable.name, stepWithoutIncrement)) return null
        } else {
            // while 形态:末尾自增赋值排除后扫 body
            val bodyWithoutIncrement = CoreBlock(stmt.body.stmts.dropLast(1), stmt.body.span)
            if (writesTo(variable.name, bodyWithoutIncrement)) return null
        }
        return InductionFact(variable.name, variable.type, Range(Bound.Finite(lower), Bound.Finite(upper.dec())))
    }

    /**
     * 通用 while 的 body 末尾自增识别:`...; v = v + 1`(或 ANF 形态
     * `t = v + 1; v = t`)必须是块的最后语句——自增之后的语句若引用变量,
     * 其值域会越过归纳区间,不识别(保守)。
     */
    private fun trailingIncrementOf(body: CoreBlock, variable: String): CoreBinaryExpr? {
        val assign = body.stmts.lastOrNull() as? CoreAssignStmt ?: return null
        val target = assign.target as? CoreNameLValue ?: return null
        if (target.name != variable) return null
        val value = when (val v = assign.value) {
            is CoreNameExpr -> {
                // ANF 临时:向前找紧邻的绑定(atomic(v + 1) 恒紧邻其引用)
                val bind = body.stmts.dropLast(1).lastOrNull() as? CoreBindStmt ?: return null
                if (bind.name != v.name) return null
                bind.value
            }
            else -> v
        }
        val added = value as? CoreBinaryExpr ?: return null
        if (added.op != BinOp.Add) return null
        val leftVar = (added.left as? CoreNameExpr)?.name == variable
        val rightOne = (added.right as? CoreIntLit)?.value == BigInteger.ONE
        val swapped = (added.left as? CoreIntLit)?.value == BigInteger.ONE &&
            (added.right as? CoreNameExpr)?.name == variable
        return if ((leftVar && rightOne) || swapped) added else null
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

    /** step 块的自增识别:`v = v + 1`(或 ANF 形态 `t = v + 1; v = t`)。 */
    private fun incrementOf(step: CoreBlock, variable: String): CoreBinaryExpr? {
        val locals = HashMap<String, CoreExpr>()
        var assign: CoreAssignStmt? = null
        for (stmt in step.stmts) {
            when (stmt) {
                is CoreBindStmt -> locals[stmt.name] = stmt.value
                is CoreAssignStmt -> if (assign != null) return null else assign = stmt
                else -> return null
            }
        }
        val target = (assign?.target as? CoreNameLValue) ?: return null
        if (target.name != variable) return null
        val value = when (val v = assign.value) {
            is CoreNameExpr -> locals[v.name] ?: v
            else -> v
        }
        val added = value as? CoreBinaryExpr ?: return null
        if (added.op != BinOp.Add) return null
        val leftVar = (added.left as? CoreNameExpr)?.name == variable
        val rightOne = (added.right as? CoreIntLit)?.value == BigInteger.ONE
        val swapped = (added.left as? CoreIntLit)?.value == BigInteger.ONE &&
            (added.right as? CoreNameExpr)?.name == variable
        return if ((leftVar && rightOne) || swapped) added else null
    }

    /** 循环变量名在块内是否被赋值改写(取址通道不存在:`&` 只取函数地址,mut 盒按值拷贝)。 */
    private fun writesTo(name: String, block: CoreBlock): Boolean {
        var found = false
        object : CoreWalk() {
            override fun walkLValue(lv: CoreLValue) {
                if (lv is CoreNameLValue && lv.name == name) found = true
                super.walkLValue(lv)
            }
        }.walkBlock(block)
        return found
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
        is CoreBinaryExpr -> when (expr.op) {
            BinOp.Add, BinOp.Sub, BinOp.Mul -> rewriteOverflowBinary(expr)
            BinOp.Div, BinOp.Mod -> rewriteDivision(expr)
            BinOp.Shl, BinOp.Shr -> rewriteShift(expr)
            else -> super.rewriteExpr(expr)
        }
        else -> super.rewriteExpr(expr)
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
        return lumos.proof.range.BoundsProof.proveIndex(
            index,
            receiver,
            analysis.rangeOf(index),
            lengthValue,
        ) is ProofResult.Proven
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
