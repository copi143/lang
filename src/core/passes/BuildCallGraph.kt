package lumos.core.passes

import lumos.ast.BuiltinSymbol
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.core.*

/**
 * 调用事实分析（F2：IPO 决策基建，纯分析无行为变化）。
 *
 * 两个产出（CallFacts）：
 * - 调用点列表：每个直接具名调用的逐实参形态（STACKED/CONST/OBJ）——
 *   F3 版本化的分派输入（STACKED 实参是 f$flat 的目标，escapeBox 装箱位
 *   即分派点）；
 * - 参数使用归类：每个函数各参数在体内的使用画像（FIELD_READ 可拆标量、
 *   STORED 不可拆…）——F3 版本签名与 F4 代价模型的输入。
 *
 * v1 边界：间接调用（lambda/函数值）与变体构造不进图；参数名被内层
 * bind 遮蔽时该函数的参数画像整体退 OTHER（保守）。
 */
class BuildCallGraph(private val program: CoreProgram) {

    fun analyze(): CallFacts {
        val callSites = mutableListOf<CallSite>()
        val paramUses = linkedMapOf<String, List<ParamUses>>()

        for (fn in program.functions) {
            val stackNames = stackNamesOf(fn)
            callSites += collectCallSites(fn, stackNames)
            paramUses[fn.name] = analyzeParams(fn)
        }
        return CallFacts(callSites, paramUses)
    }

    // ----- 调用点收集 -----

    private fun collectCallSites(fn: CoreFunction, stackNames: Set<String>): List<CallSite> {
        val out = mutableListOf<CallSite>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreCallExpr) {
                    val callee = (expr.callee as? CoreNameExpr)?.symbol
                    if (callee is FunSymbol) {
                        out += CallSite(
                            caller = fn.name,
                            callee = callee.name,
                            args = expr.args.map { argForm(it, stackNames) },
                            span = expr.span,
                        )
                    }
                    // 变体构造/内建调用不进调用图;间接 callee(非 NameExpr)跳过。
                }
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)
        return out
    }

    private fun argForm(arg: CoreExpr, stackNames: Set<String>): ArgForm = when {
        arg is CoreNameExpr && arg.name in stackNames -> ArgForm.STACKED
        arg is CoreIntLit || arg is CoreFloatLit || arg is CoreBoolLit || arg is CoreTriboolLit ||
                arg is CoreCharLit || arg is CoreStringLit || arg is CoreZeroExpr -> ArgForm.CONST

        // array(k) 构造(k 字面量):数组长度编译期可知(F3-D 边界可信版本化的
        // 触发形态;k 随 value 保留在 CallSite 无关,判定侧重读实参树)。
        arg is CoreCallExpr && (arg.callee as? CoreNameExpr)?.name == "array" &&
                (arg.callee as? CoreNameExpr)?.symbol is BuiltinSymbol &&
                arg.args.singleOrNull() is CoreIntLit -> ArgForm.LEN_CONST

        else -> ArgForm.OBJ
    }

    /** 函数内 stackSlot 绑定名集合（anf 保证 bind 序；含转名成员）。 */
    private fun stackNamesOf(fn: CoreFunction): Set<String> {
        val names = mutableSetOf<String>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.stackSlot) names += stmt.name
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        return names
    }

    // ----- 参数使用归类 -----

    private fun analyzeParams(fn: CoreFunction): List<ParamUses> {
        // 参数名与任何 bind 同名（遮蔽）→ 整体退 OTHER（保守）。
        val bindNames = mutableSetOf<String>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt) bindNames += stmt.name
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        if (fn.params.any { it.name in bindNames }) {
            return fn.params.map { ParamUses(setOf(ParamUseForm.OTHER)) }
        }

        return fn.params.map { p ->
            val forms = mutableSetOf<ParamUseForm>()
            object : CoreWalk() {
                private fun hit(form: ParamUseForm) {
                    forms += form
                }

                override fun walkStmt(stmt: CoreStmt) {
                    when {
                        stmt is CoreExprStmt && stmt.expr is CoreNameExpr && stmt.expr.name == p.name ->
                            hit(ParamUseForm.DROPPED)

                        stmt is CoreExitStmt && stmt.value is CoreNameExpr &&
                                stmt.value.name == p.name -> hit(ParamUseForm.RETURNED)

                        // 赋值 RHS:值转移位,非字段读(flat 不可用)。
                        stmt is CoreAssignStmt && stmt.value is CoreNameExpr &&
                                stmt.value.name == p.name -> hit(ParamUseForm.OTHER)

                        // bind 的 value 位(anf 转名/构造):值转移,非字段读。
                        stmt is CoreBindStmt && stmt.value is CoreNameExpr &&
                                stmt.value.name == p.name -> hit(ParamUseForm.OTHER)
                    }
                    super.walkStmt(stmt)
                }

                override fun walkExpr(expr: CoreExpr) {
                    when {
                        expr is CoreFieldExpr && expr.receiver is CoreNameExpr &&
                                expr.receiver.name == p.name -> hit(ParamUseForm.FIELD_READ)

                        (expr is CoreTagExpr && expr.value is CoreNameExpr && expr.value.name == p.name) ||
                                (expr is CorePayloadExpr && expr.value is CoreNameExpr && expr.value.name == p.name) ->
                            hit(ParamUseForm.TAG_READ)

                        expr is CoreDerefExpr && expr.receiver is CoreNameExpr &&
                                expr.receiver.name == p.name -> hit(ParamUseForm.DEREF_READ)

                        expr is CoreCallExpr && expr.args.any { it is CoreNameExpr && it.name == p.name } ->
                            hit(ParamUseForm.FORWARDED)

                        // lambda 捕获该参数:回调经闭包 env 逃逸(被调把参数
                        // 装进自己创建的闭包——返回/存储后仍可能在别处被
                        // 调用),捕获本身不产生任何使用点形态——不命中就会
                        // 把"更长生命周期"误判成同帧 CALL(lambda 栈化白名单
                        // 的漏报口子,栈闭包帧返回后悬垂)。
                        expr is CoreLambdaExpr && expr.captures.any { it.name == p.name } ->
                            hit(ParamUseForm.STORED)

                        // 间接调用的 callee 位(参数名调用 p(args))——函数值
                        // 参数的"同帧回调"形态(lambda 栈化的白名单依据)。
                        // 间接调用的实参形态不进调用点清单(v1 边界不变)。
                        expr is CoreCallExpr && expr.callee is CoreNameExpr &&
                                expr.callee.name == p.name &&
                                expr.callee.symbol !is FunSymbol -> hit(ParamUseForm.CALL)

                        // match scrutinee:值语义位(scrut 槽存句柄,栈对象不可
                        // 进入)——flat 不可用,归 OTHER(保守)。
                        expr is CoreMatchExpr && expr.scrutinee is CoreNameExpr &&
                                expr.scrutinee.name == p.name -> hit(ParamUseForm.OTHER)

                        // 其余值位:下标接收者/一元/转换/块尾值——非字段读。
                        (expr is CoreIndexExpr && expr.receiver is CoreNameExpr &&
                                expr.receiver.name == p.name) ||
                                (expr is CoreUnaryMinus && expr.inner is CoreNameExpr && expr.inner.name == p.name) ||
                                (expr is CoreCastExpr && expr.inner is CoreNameExpr && expr.inner.name == p.name) ||
                                (expr is CoreBlockExpr && expr.block.stmts.lastOrNull() is CoreExprStmt &&
                                        ((expr.block.stmts.last() as CoreExprStmt).expr as? CoreNameExpr)?.name == p.name &&
                                        (expr.block.stmts.last() as CoreExprStmt).expr.type != SemaType.Unit) ->
                            hit(ParamUseForm.OTHER)

                        // 算术/比较等二元操作数:非拆解语义(OTHER)。
                        expr is CoreBinaryExpr && (
                                (expr.left is CoreNameExpr && expr.left.name == p.name) ||
                                        (expr.right is CoreNameExpr && expr.right.name == p.name)
                                ) -> hit(ParamUseForm.OTHER)

                        (expr is CoreNewExpr && expr.fields.any { (it.second as? CoreNameExpr)?.name == p.name }) ||
                                (expr is CoreArrayLit && expr.elements.any { (it as? CoreNameExpr)?.name == p.name }) ||
                                (expr is CoreMapLit && expr.entries.any { (it.first as? CoreNameExpr)?.name == p.name }) ->
                            hit(ParamUseForm.STORED)
                    }
                    super.walkExpr(expr)
                }
            }.walkBlock(fn.body)
            // 无使用 = 参数被调用后丢弃(DROPPED);非 OTHER。
            if (forms.isEmpty()) forms += ParamUseForm.DROPPED
            ParamUses(forms)
        }
    }
}
