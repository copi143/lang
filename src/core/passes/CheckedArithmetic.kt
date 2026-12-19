package lumos.core.passes

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.LocalSymbol
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.proof.Predicate
import lumos.proof.ProofContext
import lumos.proof.ProofResult
import lumos.proof.SemanticsVersion
import lumos.proof.range.RangeAnalysis
import lumos.proof.range.RangeEnvironment
import lumos.proof.range.RangeProofBackend
import lumos.shared.diag.Span
import java.math.BigInteger

/** @checked 的局部值域证明与检查插入。默认 wrap 的函数完全不走此转换。 */
internal class CheckedArithmetic(program: CoreProgram) : CoreRewrite(program) {
    private lateinit var environment: RangeEnvironment
    private var inLoop = false

    override fun lower(): CoreProgram = program.copy(
        functions = program.functions.map { function ->
            if (!function.checkedArithmetic) {
                function
            } else {
                environment = RangeEnvironment.initial(function)
                inLoop = false
                function.copy(body = rewriteBlock(function.body))
            }
        },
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
                environment = environment.with(bind.name, bind.value.type, RangeAnalysis(environment).rangeOf(bind.value), condition, arrayLength)
            }
            lowered
        }
        is CoreAssignStmt -> {
            val lowered = super.rewriteStmt(stmt)
            val target = stmt.target as? CoreNameLValue
            if (target != null) {
                val type = environment[target.name]?.type ?: stmt.value.type
                val arrayLength = (stmt.value.type as? SemaType.Array)?.let { RangeAnalysis(environment).arrayLengthOf(stmt.value) }
                environment = environment.with(target.name, type, RangeAnalysis(environment).rangeOf(stmt.value), arrayLength = arrayLength)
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
        is CoreWhileStmt -> {
            val previous = inLoop
            inLoop = true
            val lowered = super.rewriteStmt(stmt)
            inLoop = previous
            environment = environment.widenAll()
            lowered
        }
        else -> super.rewriteStmt(stmt)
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
            exits += environment
            fallthrough = fallthrough.narrow(conditionWithPre, truth = false)
            branch.copy(cond = conditionWithPre, block = block)
        }
        val elseBlock = stmt.elseBlock?.let { original ->
            environment = fallthrough
            val lowered = rewriteBlock(original)
            exits += environment
            lowered
        } ?: run {
            exits += fallthrough
            null
        }
        environment = exits.reduce { left, right -> left.merge(right) }
        return prefix + CoreMultiBranch(branches, elseBlock, stmt.span)
    }

    override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> {
        if (expr is CoreIndexExpr) {
            val (pre, lowered) = super.rewriteExpr(expr)
            if (lowered is CoreIndexExpr && !inLoop && provesBounds(lowered.index, lowered.receiver)) {
                lowered.boundsProven = true
            }
            return pre to lowered
        }
        if (expr is CoreLambdaExpr) return emptyList<CoreStmt>() to expr
        if (expr !is CoreBinaryExpr || expr.op !in setOf(BinOp.Add, BinOp.Sub, BinOp.Mul)) {
            return super.rewriteExpr(expr)
        }
        val (pre, loweredExpr) = super.rewriteExpr(expr)
        val lowered = loweredExpr as CoreBinaryExpr
        val type = lowered.type as? SemaType.Bits
        if (type == null || (type.arith != NumArith.Signed && type.arith != NumArith.Unsigned)) {
            return pre to lowered
        }
        if (pre.isNotEmpty() || inLoop || !provesInRange(lowered)) {
            val (checkPre, result) = insertOverflowCheck(lowered)
            return pre + checkPre to result
        }
        return pre to lowered
    }

    override fun rewriteLValue(lvalue: CoreLValue): Pair<List<CoreStmt>, CoreLValue> {
        val (pre, lowered) = super.rewriteLValue(lvalue)
        if (lowered is CoreIndexLValue && !inLoop && provesBounds(lowered.index, lowered.receiver)) {
            lowered.boundsProven = true
        }
        return pre to lowered
    }

    private fun provesBounds(index: CoreExpr, receiver: CoreNode): Boolean {
        val analysis = RangeAnalysis(environment)
        val backend = RangeProofBackend(analysis)
        val context = ProofContext(SemanticsVersion.CheckedArithmeticV1, backend)
        val request = lumos.proof.ProofRequest(
            goal = Predicate.InBounds(index, receiver),
            assumptions = currentAssumptions(),
            semantics = SemanticsVersion.CheckedArithmeticV1,
        )
        return context.prove(request) is ProofResult.Proven
    }

    private fun provesInRange(expr: CoreBinaryExpr): Boolean {
        val type = expr.type as? SemaType.Bits ?: return false
        val analysis = RangeAnalysis(environment)
        val backend = RangeProofBackend(analysis)
        val context = ProofContext(SemanticsVersion.CheckedArithmeticV1, backend)
        val request = lumos.proof.ProofRequest(
            goal = Predicate.InRange(expr, type),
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
        val trap = CoreExprStmt(CoreTrapExpr("${expr.op.name} overflow", expr.span), expr.span)
        val check = CoreMultiBranch(
            listOf(CoreBranch(condition, CoreBlock(listOf(trap), expr.span), expr.span)),
            elseBlock = null,
            span = expr.span,
        )
        return listOf(leftStmt, rightStmt, resultStmt, check) to result
    }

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
