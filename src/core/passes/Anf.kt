package lumos.core.passes

import lumos.ast.BinOp
import lumos.ast.BuiltinSymbol
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.shared.diag.Span

/**
 * A-normal form / let 规范化。
 *
 * 目标：把复合表达式拆成显式的临时绑定，使函数调用实参、二元/一元运算数、
 * 字段/下标基址都变成“原子”表达式（字面量、名字或 lambda）。控制流表达式
 * （if / match / or / block / fail）暂时保留在绑定右值或语句位置，等待后续
 * 的 CFG 下降。
 *
 * 该 pass 不改变语义，只让求值顺序和值流显式化，为后续 SSA/CFG 做准备。
 */
class Anf(program: CoreProgram) : CoreRewrite(program) {
    private fun bind(value: CoreExpr, span: Span): Pair<List<CoreStmt>, CoreExpr> {
        val (stmt, ref) = bindTemp(value, "__anf", span)
        return listOf(stmt) to ref
    }

    /** Anf 口径:tag/payload 读取也是原子(无需引入临时绑定)。 */
    private fun isAtomic(expr: CoreExpr): Boolean = expr.isAtomicAnf()

    /** 把表达式降到原子形式；如果本身不是原子，就引入临时绑定。 */
    private fun atomic(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> {
        val (pre, lowered) = rewriteExpr(expr)
        if (isAtomic(lowered)) return pre to lowered
        val (bindStmts, ref) = bind(lowered, lowered.span)
        return pre + bindStmts to ref
    }

    override fun rewriteStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreForStmt -> {
            val (startPre, start) = atomic(stmt.start)
            val (endPre, end) = stmt.end?.let(::atomic) ?: (emptyList<CoreStmt>() to null)
            startPre + endPre + CoreForStmt(stmt.name, start, end, rewriteBlock(stmt.body), stmt.span, stmt.label, stmt.loopId)
        }

        is CoreExitStmt -> {
            val (pre, value) = stmt.value?.let(::atomic) ?: (emptyList<CoreStmt>() to null)
            pre + stmt.copy(value = value)
        }

        is CoreMultiBranch -> {
            val (pre, lowered) = lowerBranches(stmt)
            pre + lowered
        }

        is CoreAssignStmt -> selfPushCall(stmt)?.let { call ->
            rewriteSelfPushAssign(stmt, call)
        } ?: super.rewriteStmt(stmt)

        else -> super.rewriteStmt(stmt)
    }

    /** x = push(x, elem) / x.push(elem)：保留赋值右值的调用形态，避免拆成
     *  bind+assign 后丢失“旧数组随覆盖被消费”的识别位（CoreToLow 据此走
     *  rt_push_*_consume 原地追加）。只匹配目标与首实参为同一绑定、动态数组。 */
    private fun selfPushCall(stmt: CoreAssignStmt): CoreCallExpr? {
        val target = stmt.target as? CoreNameLValue ?: return null
        val call = stmt.value as? CoreCallExpr ?: return null
        val first = when (val callee = call.callee) {
            is CoreNameExpr -> {
                if (callee.name != "push" || callee.symbol !is BuiltinSymbol || call.args.size != 2) return null
                call.args[0]
            }

            is CoreFieldExpr -> {
                if (callee.field != "push" || call.args.size != 1) return null
                callee.receiver
            }

            else -> return null
        } as? CoreNameExpr ?: return null
        if (first.name != target.name) return null
        if (target.symbol == null || first.symbol != target.symbol) return null
        val ty = call.type as? SemaType.Array ?: return null
        if (ty.size != null) return null
        return call
    }

    private fun rewriteSelfPushAssign(stmt: CoreAssignStmt, call: CoreCallExpr): List<CoreStmt> {
        val (targetPre, target) = rewriteLValue(stmt.target)
        val (calleePre, callee) = when (val c = call.callee) {
            is CoreFieldExpr -> {
                val (pre, receiver) = atomic(c.receiver)
                pre to CoreFieldExpr(receiver, c.field, c.type, c.span)
            }

            else -> atomic(call.callee)
        }
        val (argsPre, args) = atomicAll(call.args)
        return targetPre + calleePre + argsPre + listOf(
            stmt.copy(target = target, value = call.copy(callee = callee, args = args)),
        )
    }

    /**
     * 第一个分支的条件一定会求值，其临时绑定可以直接提到多分支之前；
     * 后续分支的条件只在前面分支失败时求值，必须包进 BlockExpr。
     */
    private fun lowerBranches(
        stmt: CoreMultiBranch,
    ): Pair<List<CoreStmt>, CoreMultiBranch> {
        val pre = mutableListOf<CoreStmt>()
        val branches = mutableListOf<CoreBranch>()
        for ((index, branch) in stmt.branches.withIndex()) {
            val (condPre, cond) = atomic(branch.cond)
            val loweredCond = if (index == 0) {
                pre += condPre
                cond
            } else if (condPre.isEmpty()) {
                cond
            } else {
                CoreBlockExpr(
                    CoreBlock(condPre + CoreExprStmt(cond, cond.span), cond.span),
                    cond.type,
                    cond.span,
                )
            }
            branches += branch.copy(cond = loweredCond, block = rewriteBlock(branch.block))
        }
        return pre to stmt.copy(branches = branches, elseBlock = stmt.elseBlock?.let(::rewriteBlock))
    }

    override fun rewriteLValue(lvalue: CoreLValue): Pair<List<CoreStmt>, CoreLValue> = when (lvalue) {
        is CoreIndexLValue -> {
            val (receiverPre, receiver) = rewriteLValue(lvalue.receiver)
            val (indexPre, index) = atomic(lvalue.index)
            receiverPre + indexPre to lvalue.copy(receiver = receiver, index = index)
        }

        is CoreDerefLValue -> {
            val (pre, expr) = atomic(lvalue.expr)
            pre to CoreDerefLValue(expr, lvalue.span)
        }

        else -> super.rewriteLValue(lvalue)
    }

    /**
     * 把前导语句包成表达式位置的块(进入才求值——短路右值/match 臂/catch 右侧的惰性序)。
     * 没有前导语句时,值须是原子、fail 或块才能原样放行:这些位置只接受三者之一
     * (验证器 core-anf-atomic)。没有专门 ANF 分支的构造(mut(v)、#{…}:孩子全原子时
     * 没有前导语句)本身仍是复合表达式,同样包进块——此前原样透传,`_ => mut(0)`、
     * `x or #{…}` 这类写法即被验证器拒绝。
     */
    private fun lazyBlock(pre: List<CoreStmt>, result: CoreExpr): CoreExpr =
        if (pre.isEmpty() && (isAtomic(result) || result is CoreBlockExpr || result is CoreFailExpr)) result
        else CoreBlockExpr(
            CoreBlock(pre + CoreExprStmt(result, result.span), result.span),
            result.type,
            result.span,
        )

    /** 逐个原子化子表达式；前导语句按实参/元素序累积。 */
    private fun atomicAll(exprs: List<CoreExpr>): Pair<List<CoreStmt>, List<CoreExpr>> {
        val pre = mutableListOf<CoreStmt>()
        val atoms = exprs.map { e ->
            val (p, atom) = atomic(e)
            pre += p
            atom
        }
        return pre to atoms
    }

    override fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
        is CoreUnaryMinus -> {
            val (pre, inner) = atomic(expr.inner)
            val (bindStmts, ref) = bind(expr.copy(inner = inner), expr.span)
            pre + bindStmts to ref
        }

        is CoreCastExpr -> {
            val (pre, inner) = atomic(expr.inner)
            val (bindStmts, ref) = bind(expr.copy(inner = inner), expr.span)
            pre + bindStmts to ref
        }

        is CoreDerefExpr -> {
            // ptr[] / mut[T][] 读穿:接收者原子化(嵌套解引用 n[][] 的内层进临时)。
            val (pre, recv) = atomic(expr.receiver)
            val (bindStmts, ref) = bind(CoreDerefExpr(recv, expr.type, expr.span), expr.span)
            pre + bindStmts to ref
        }

        is CoreBinaryExpr -> {
            val (leftPre, left) = atomic(expr.left)
            // && / || 的右侧必须短路：其前导语句包进惰性块(求值移入绑定右值),
            // 不能提升到左侧求值之前;其余二元运算两侧急切求值,前导语句正常
            // 按序前移(注意 atomic 可返回"非空前导 + 原子结果",不可误包块)。
            val rightLowered: Pair<List<CoreStmt>, CoreExpr> =
                if (expr.op == BinOp.BoolAnd || expr.op == BinOp.BoolOr) {
                    rewriteExpr(expr.right).let { (p, r) -> emptyList<CoreStmt>() to lazyBlock(p, r) }
                } else {
                    atomic(expr.right)
                }
            val (rightPre, right) = rightLowered
            val (bindStmts, ref) = bind(expr.copy(left = left, right = right), expr.span)
            leftPre + rightPre + bindStmts to ref
        }

        is CoreFieldExpr -> {
            val (pre, receiver) = atomic(expr.receiver)
            val (bindStmts, ref) = bind(expr.copy(receiver = receiver), expr.span)
            pre + bindStmts to ref
        }

        is CoreIndexExpr -> {
            val (receiverPre, receiver) = atomic(expr.receiver)
            val (indexPre, index) = atomic(expr.index)
            val (bindStmts, ref) = bind(expr.copy(receiver = receiver, index = index), expr.span)
            receiverPre + indexPre + bindStmts to ref
        }

        is CoreCallExpr -> {
            // 字段形式的 callee 只原子化接收者,字段选择本身保留(UFCS 调用点信息不丢)。
            val (calleePre, callee) = when (val c = expr.callee) {
                is CoreFieldExpr -> {
                    val (pre, receiver) = atomic(c.receiver)
                    pre to CoreFieldExpr(receiver, c.field, c.type, c.span)
                }

                else -> atomic(c)
            }
            val (argsPre, args) = atomicAll(expr.args)
            val (bindStmts, ref) = bind(expr.copy(callee = callee, args = args), expr.span)
            calleePre + argsPre + bindStmts to ref
        }

        is CoreDispatchCall -> {
            val (argsPre, args) = atomicAll(expr.args)
            val (bindStmts, ref) = bind(expr.copy(args = args), expr.span)
            argsPre + bindStmts to ref
        }

        is CoreNewExpr -> {
            val (pre, values) = atomicAll(expr.fields.map { it.second })
            val fields = expr.fields.mapIndexed { i, (name, _) -> name to values[i] }
            val (bindStmts, ref) = bind(expr.copy(fields = fields), expr.span)
            pre + bindStmts to ref
        }

        is CoreArrayLit -> {
            val (pre, elements) = atomicAll(expr.elements)
            val (bindStmts, ref) = bind(expr.copy(elements = elements), expr.span)
            pre + bindStmts to ref
        }

        is CoreResultExpr -> {
            val (pre, args) = atomicAll(expr.args)
            val (bindStmts, ref) = bind(expr.copy(args = args), expr.span)
            pre + bindStmts to ref
        }

        is CoreIfExpr -> {
            val (pre, cond) = atomic(expr.cond)
            val (bindStmts, ref) = bind(
                expr.copy(
                    cond = cond,
                    thenBlock = rewriteBlock(expr.thenBlock),
                    elseBlock = expr.elseBlock?.let(::rewriteBlock),
                ),
                expr.span,
            )
            pre + bindStmts to ref
        }

        is CoreMatchExpr -> {
            val (scrutPre, scrutinee) = atomic(expr.scrutinee)
            // 臂体只在被选中时求值,前导语句同样包惰性块;守卫前导并入臂体块
            // (守卫在 LowerMatch 的模式绑定之后求值)。
            val arms = expr.arms.map { arm ->
                val (armPre, result) = rewriteExpr(arm.result)
                // 守卫原子化:前导语句包进块表达式(求值时先跑前导,块值为守卫)。
                val (gPre, g) = arm.guard?.let { rewriteExpr(it) } ?: (emptyList<CoreStmt>() to null)
                CoreMatchArm(arm.pattern, lazyBlock(armPre, result), arm.span, g?.let { lazyBlock(gPre, it) })
            }
            val (bindStmts, ref) = bind(expr.copy(scrutinee = scrutinee, arms = arms), expr.span)
            scrutPre + bindStmts to ref
        }

        is CoreCatchExpr -> {
            val (leftPre, left) = atomic(expr.left)
            // catch 右侧只在失败进入时求值,前导语句包惰性块。
            val (rightPre, right) = rewriteExpr(expr.right)
            val (bindStmts, ref) = bind(expr.copy(left = left, right = lazyBlock(rightPre, right)), expr.span)
            leftPre + bindStmts to ref
        }

        is CoreLambdaExpr -> {
            // 尾值须原子(core-anf-atomic):run 块/值位 if·match 作 lambda 尾表达式时
            // 绑定到体内临时,尾表达式只剩名字引用(此前原样保留,验证器即拒:
            // "lambda 尾表达式 仍是复合表达式")。
            val body = rewriteBlock(expr.body)
            val loweredTail = expr.tailExpr?.let { rewriteExpr(it) } ?: (emptyList<CoreStmt>() to null)
            val (tailPre, tail) = loweredTail
            val (bindStmts, ref) = if (tail != null && !isAtomic(tail)) bind(tail, tail.span) else (emptyList<CoreStmt>() to tail)
            emptyList<CoreStmt>() to expr.copy(
                body = CoreBlock(body.stmts + tailPre + bindStmts, body.span),
                tailExpr = ref,
            )
        }

        is CoreBlockExpr -> emptyList<CoreStmt>() to expr.copy(block = rewriteBlock(expr.block))

        is CoreFailExpr -> {
            val value = expr.value
            if (value == null) {
                emptyList<CoreStmt>() to expr
            } else {
                val (pre, atom) = atomic(value)
                pre to expr.copy(value = atom)
            }
        }

        else -> super.rewriteExpr(expr)
    }
}
