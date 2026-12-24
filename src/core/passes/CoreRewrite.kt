package lumos.core.passes

import java.math.BigInteger

import lumos.ast.BindKind
import lumos.ast.BinOp
import lumos.ast.LocalSymbol
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.shared.diag.Span

/**
 * Core AST 的自底向上变换基类（[CoreWalk] 的对偶）：子节点先变换，再原样重建节点。
 *
 * 默认实现覆盖全部节点的透传；pass 继承后 override 感兴趣的分支
 * （`else -> super.rewriteXxx(...)` 保留默认透传）。
 * 语义约定：
 *  - 表达式与左值返回 `前置语句 + 结果`（Anf 风格）：pre 聚合按求值顺序，
 *    语句级的 pre 由调用点决定去留；
 *  - 短路运算（&& / ||）右侧的 pre 不能提到左侧求值之前，默认包成
 *    CoreBlockExpr 保持求值顺序；
 *  - lambda 边界：tailExpr 的 pre 追加进 lambda 体尾，不外泄；
 *  - 已降级节点（For / Match / Catch / If / Fail）防御性递归，链序变动时
 *    不静默丢失（CoreCheck 仍会拒绝残留）。
 *
 * 与 [CoreWalk] 一样：新增 Core 节点只需补这里的分派。
 */
abstract class CoreRewrite(protected val program: CoreProgram) {
    protected var counter = 0

    protected val nextId get() = counter++

    /** 各 pass 生成临时名：前缀 + $ + 序号（保持与既有命名约定一致）。 */
    protected fun freshName(prefix: String): String = "$prefix$$nextId"

    /** 合成名字引用(LowerFor/LowerMatch/LowerCatch 共用的节点工厂)。 */
    protected fun name(
        name: String,
        type: SemaType,
        kind: BindKind = BindKind.Var,
        span: Span = Span.none,
    ): CoreNameExpr =
        CoreNameExpr(name, LocalSymbol(name, type, kind), type, move = false, span = span)

    protected fun nameLValue(name: String, type: SemaType, span: Span): CoreNameLValue =
        CoreNameLValue(name, LocalSymbol(name, type, BindKind.Var), span)

    /**
     * 临时绑定组合件(Anf / LowerIf 等的 atomic 同款):freshName + 符号 +
     * 绑定语句 + 名字引用。返回 (绑定语句, 引用),pre 的拼接由调用方自理。
     */
    protected fun bindTemp(
        value: CoreExpr,
        prefix: String,
        span: Span = value.span,
    ): Pair<CoreBindStmt, CoreNameExpr> {
        val name = freshName(prefix)
        val symbol = LocalSymbol(name, value.type, BindKind.Val)
        val stmt = CoreBindStmt(BindKind.Val, name, value, span)
        val ref = CoreNameExpr(name, symbol, value.type, move = false, span = span)
        return stmt to ref
    }

    protected fun intLit(value: Long, span: Span): CoreIntLit =
        intLit(BigInteger.valueOf(value), span)

    protected fun intLit(value: BigInteger, span: Span): CoreIntLit =
        CoreIntLit(value, "i32", SemaType.I32, span)

    /**
     * 把表达式的 pre 包回表达式本身（BlockExpr）：pre 为空则原样返回。
     * 用于不能外提 pre 的位置（循环条件 = 每轮求值、短路右侧、分支条件）。
     */
    protected fun wrapPre(pre: List<CoreStmt>, expr: CoreExpr): CoreExpr = if (pre.isEmpty()) {
        expr
    } else {
        CoreBlockExpr(CoreBlock(pre + CoreExprStmt(expr, expr.span), expr.span), expr.type, expr.span)
    }

    open fun lower(): CoreProgram = program.copy(
        functions = program.functions.map { funDecl ->
            funDecl.copy(body = rewriteBlock(funDecl.body))
        },
    )

    open fun rewriteBlock(block: CoreBlock): CoreBlock = CoreBlock(block.stmts.flatMap(::rewriteStmt), block.span)

    open fun rewriteStmt(stmt: CoreStmt): List<CoreStmt> = when (stmt) {
        is CoreBindStmt -> {
            val (pre, value) = rewriteExpr(stmt.value)
            pre + stmt.copy(value = value)
        }

        is CoreAssignStmt -> {
            val (targetPre, target) = rewriteLValue(stmt.target)
            val (valuePre, value) = rewriteExpr(stmt.value)
            targetPre + valuePre + stmt.copy(target = target, value = value)
        }

        is CoreExprStmt -> {
            val (pre, expr) = rewriteExpr(stmt.expr)
            pre + stmt.copy(expr = expr)
        }

        is CoreWhileStmt -> {
            // cond 的 pre 包回条件本身：保持每轮求值语义，不外提。
            val (pre, cond) = rewriteExpr(stmt.cond)
            listOf(
                stmt.copy(
                    cond = wrapPre(pre, cond),
                    body = rewriteBlock(stmt.body),
                    step = stmt.step?.let(::rewriteBlock),
                ),
            )
        }

        is CoreMultiBranch -> {
            // 首分支条件的 pre 可外提；后续分支的 pre 包回条件（各分支互斥，不能影响彼此）。
            val pres = mutableListOf<CoreStmt>()
            val branches = stmt.branches.mapIndexed { index, branch ->
                val (condPre, cond) = rewriteExpr(branch.cond)
                val lowered = if (index == 0) {
                    pres += condPre
                    cond
                } else {
                    wrapPre(condPre, cond)
                }
                branch.copy(cond = lowered, block = rewriteBlock(branch.block))
            }
            pres.toList() + listOf(
                stmt.copy(branches = branches, elseBlock = stmt.elseBlock?.let(::rewriteBlock)),
            )
        }

        is CoreScopeStmt -> listOf(stmt.copy(block = rewriteBlock(stmt.block)))
        is CoreExitStmt -> {
            val (pre, value) = stmt.value?.let(::rewriteExpr) ?: (emptyList<CoreStmt>() to null)
            pre + stmt.copy(value = value)
        }

        is CoreForStmt -> {
            val (startPre, start) = rewriteExpr(stmt.start)
            val (endPre, end) = stmt.end?.let(::rewriteExpr) ?: (emptyList<CoreStmt>() to null)
            buildList {
                addAll(startPre)
                addAll(endPre)
                // body 也须重写:契约是「已降级节点防御性递归」,跳体会让 LowerFor
                // 之前运行的子类静默漏掉 for 体内的节点。
                add(stmt.copy(start = start, end = end, body = rewriteBlock(stmt.body)))
            }
        }

        is CoreBreakStmt -> listOf(stmt)
        is CoreContinueStmt -> listOf(stmt)
    }

    open fun rewriteLValue(lvalue: CoreLValue): Pair<List<CoreStmt>, CoreLValue> = when (lvalue) {
        is CoreNameLValue -> emptyList<CoreStmt>() to lvalue
        is CoreFieldLValue -> {
            val (pre, receiver) = rewriteLValue(lvalue.receiver)
            pre to CoreFieldLValue(receiver, lvalue.field, lvalue.span)
        }

        is CoreIndexLValue -> {
            val (receiverPre, receiver) = rewriteLValue(lvalue.receiver)
            val (indexPre, index) = rewriteExpr(lvalue.index)
            receiverPre + indexPre to lvalue.copy(receiver = receiver, index = index)
        }

        is CoreDerefLValue -> {
            val (pre, expr) = rewriteExpr(lvalue.expr)
            pre to CoreDerefLValue(expr, lvalue.span)
        }
    }

    open fun rewriteExpr(expr: CoreExpr): Pair<List<CoreStmt>, CoreExpr> = when (expr) {
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit, is CoreTriboolLit,
        is CoreZeroExpr, is CoreNameExpr, is CoreTagExpr, is CorePayloadExpr,
        is CoreFnAddrExpr, is CoreTrapExpr,
        -> emptyList<CoreStmt>() to expr

        is CoreMutNewExpr -> {
            val (pre, value) = rewriteExpr(expr.value)
            pre to CoreMutNewExpr(value, expr.type, expr.span)
        }

        is CoreMapLit -> {
            val pre = mutableListOf<CoreStmt>()
            val newEntries = mutableListOf<Pair<CoreExpr, CoreExpr>>()
            for ((k, v) in expr.entries) {
                val (kp, ke) = rewriteExpr(k)
                pre += kp
                val (vp, ve) = rewriteExpr(v)
                pre += vp
                newEntries += ke to ve
            }
            pre to CoreMapLit(newEntries, expr.type, expr.span)
        }

        is CoreLambdaExpr -> {
            val body = rewriteBlock(expr.body)
            val (tailPre, tail) = expr.tailExpr?.let(::rewriteExpr) ?: (emptyList<CoreStmt>() to null)
            val fullBody = if (tailPre.isEmpty()) body else CoreBlock(body.stmts + tailPre, body.span)
            emptyList<CoreStmt>() to expr.copy(body = fullBody, tailExpr = tail)
        }

        is CoreBinaryExpr -> {
            val (leftPre, left) = rewriteExpr(expr.left)
            val (rightPre, right) = rewriteExpr(expr.right)
            if ((expr.op == BinOp.BoolAnd || expr.op == BinOp.BoolOr) && rightPre.isNotEmpty()) {
                val rightExpr = CoreBlockExpr(
                    CoreBlock(rightPre + CoreExprStmt(right, right.span), right.span),
                    right.type,
                    right.span,
                )
                leftPre to expr.copy(left = left, right = rightExpr)
            } else {
                leftPre + rightPre to expr.copy(left = left, right = right)
            }
        }

        is CoreUnaryMinus -> {
            val (pre, inner) = rewriteExpr(expr.inner)
            pre to expr.copy(inner = inner)
        }

        is CoreCastExpr -> {
            val (pre, inner) = rewriteExpr(expr.inner)
            val (boundPre, bound) = expr.dynBound?.let { rewriteExpr(it) } ?: (emptyList<CoreStmt>() to null)
            (pre + boundPre) to expr.copy(inner = inner, dynBound = bound)
        }

        is CoreFieldExpr -> {
            val (pre, receiver) = rewriteExpr(expr.receiver)
            pre to expr.copy(receiver = receiver)
        }

        is CoreIndexExpr -> {
            val (receiverPre, receiver) = rewriteExpr(expr.receiver)
            val (indexPre, index) = rewriteExpr(expr.index)
            receiverPre + indexPre to expr.copy(receiver = receiver, index = index)
        }

        is CoreDerefExpr -> {
            val (receiverPre, receiver) = rewriteExpr(expr.receiver)
            receiverPre to expr.copy(receiver = receiver)
        }

        is CoreDispatchCall -> {
            val pres = mutableListOf<CoreStmt>()
            val args = expr.args.map { arg ->
                val (pre, a) = rewriteExpr(arg)
                pres += pre
                a
            }
            pres to CoreDispatchCall(expr.identity, args, expr.type, expr.span)
        }

        is CoreCallExpr -> {
            val (calleePre, callee) = rewriteExpr(expr.callee)
            val pres = mutableListOf<CoreStmt>()
            val args = expr.args.map { arg ->
                val (pre, a) = rewriteExpr(arg)
                pres += pre
                a
            }
            calleePre + pres to expr.copy(callee = callee, args = args)
        }

        is CoreNewExpr -> {
            val pres = mutableListOf<CoreStmt>()
            val fields = expr.fields.map { (name, value) ->
                val (pre, v) = rewriteExpr(value)
                pres += pre
                name to v
            }
            pres.toList() to expr.copy(fields = fields)
        }

        is CoreArrayLit -> {
            val pres = mutableListOf<CoreStmt>()
            val elements = expr.elements.map { e ->
                val (pre, v) = rewriteExpr(e)
                pres += pre
                v
            }
            pres.toList() to expr.copy(elements = elements)
        }

        is CoreResultExpr -> {
            val pres = mutableListOf<CoreStmt>()
            val args = expr.args.map { arg ->
                val (pre, a) = rewriteExpr(arg)
                pres += pre
                a
            }
            pres.toList() to expr.copy(args = args)
        }

        is CoreIfExpr -> {
            val (pre, cond) = rewriteExpr(expr.cond)
            pre to expr.copy(
                cond = cond,
                thenBlock = rewriteBlock(expr.thenBlock),
                elseBlock = expr.elseBlock?.let(::rewriteBlock),
            )
        }

        is CoreMatchExpr -> {
            val (pre, scrutinee) = rewriteExpr(expr.scrutinee)
            pre to expr.copy(
                scrutinee = scrutinee,
                // 守卫在臂内惰性求值(模式绑定之后):pre 不能外提到 match 之前,
                // 包回守卫本身。基类此前不触守卫——值位 if/match 写在守卫里时
                // LowerIf 漏降(LowerIf 之后形态 surface 仍带 CoreIfExpr,验证器
                // 即拒),到达不了 LowerMatch 自己的守卫改写。
                arms = expr.arms.map { arm ->
                    arm.copy(
                        result = rewriteExpr(arm.result).second,
                        guard = arm.guard?.let { g ->
                            val (guardPre, guardExpr) = rewriteExpr(g)
                            wrapPre(guardPre, guardExpr)
                        },
                    )
                },
            )
        }

        is CoreCatchExpr -> {
            val (leftPre, left) = rewriteExpr(expr.left)
            val (rightPre, right) = rewriteExpr(expr.right)
            leftPre + rightPre to expr.copy(left = left, right = right)
        }

        is CoreBlockExpr -> emptyList<CoreStmt>() to expr.copy(block = rewriteBlock(expr.block))
        is CoreFailExpr -> {
            val (pre, value) = expr.value?.let(::rewriteExpr) ?: (emptyList<CoreStmt>() to null)
            pre to expr.copy(value = value)
        }
    }
}
