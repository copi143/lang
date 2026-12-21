package lumos.core.pipeline

import lumos.ast.BuiltinSymbol
import lumos.ast.BindKind
import lumos.ast.ConversionClassify
import lumos.ast.ConversionKind
import lumos.ast.DynBound
import lumos.ast.FunDecl
import lumos.ast.FunSymbol
import lumos.ast.LocalSymbol
import lumos.ast.ParamSymbol
import lumos.ast.SemaType
import lumos.ast.Symbol
import lumos.ast.core.*
import lumos.core.passes.CoreWalk
import lumos.core.passes.coreNeedsFailPlan
import lumos.core.passes.coreNeedsUniqueVariant
import lumos.shared.diag.InternalCompilerError
import lumos.shared.diag.Span
import lumos.sema.isDivergingType
import lumos.sema.isObjType
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Core AST 的分阶段内部不变量检查器。
 *
 * [CoreForm] 描述某个 pass 前后的合法形态；本类在每个 pass 前后验证这些约束。
 * 用户可见的名字、类型和效果诊断仍由 surface Check 负责；这里只验证编译器
 * 内部 lowering 产物是否自洽。
 */
class CoreVerifier(private val program: CoreProgram) {
    /** Stackify 判定集缓存(契约检查的单一事实源;无 stackSlot 标记时惰性不用)。 */
    private val decideCache: Set<CoreBindStmt> by lazy {
        lumos.core.passes.Stackify(program).decide().binds
    }

    /** Versionize 常量版本判定缓存(F3-A 契约的单一事实源;无 constCallee 标记时惰性不用)。 */
    private val constDecideCache: lumos.core.passes.Versionize.ConstPlan by lazy {
        lumos.core.passes.Versionize(program).decideConst()
    }

    /** lambda 栈化判定缓存(F1c 契约的判定源之一;与 Stackify 判定集合并覆盖 stackSlot 标记)。 */
    private val lambdaDecideCache: Set<CoreBindStmt> by lazy {
        lumos.core.passes.StackifyLambda(program).decide()
    }

    /** 边界可信版本判定缓存(F3-D 契约的单一事实源;无 trustedCallee 标记时惰性不用)。 */
    private val trustedDecideCache: Map<CoreCallExpr, Int> by lazy {
        lumos.core.passes.Versionize(program).decideTrusted(
            program.flatFuns.keys + program.constFuns.keys
        ).callVersions
    }

    fun verify(form: CoreForm, stage: String) {
        verifyBase(form, stage)
        if (CoreProperty.Anf in form.requiredProperties) verifyAnf(stage)
        if (CoreProperty.Monomorphic in form.requiredProperties) verifyMonomorphic(stage)
        // 绑定身份解析契约(SlotResolve 之后全程生效):每次验证查一遍,放在形态类检查之后
        // (它们更粗粒度、更可操作,优先报)。此前挂在 checkBaseType 的末尾——每个表达式
        // 节点、及其类型的每个组成部分,都把整个程序的全部函数重走一遍,验证成本是
        // "节点数 × 整个程序的大小":pass 越多、程序越大越慢,是编译耗时的大头。
        if (program.slotsResolved) verifySlotResolution(stage)
    }

    // ------------------------------------------------------------------ base

    /**
     * `core-slot-resolution`(SlotResolve 契约,slotsResolved 后全程生效):
     * 每个值绑定有非空 slotId 且函数内唯一;每个 Local/Param 符号的使用点
     * 解析到非空 id;该 id 必须是本函数定义过的绑定(指向已定义实体)。
     * 违规在此点名,而不是让分析侧拿着 null/野 id 静默漏判。
     */
    private fun verifySlotResolution(stage: String) {
        for (fn in program.functions) {
            val defined = mutableSetOf<Int>()
            fn.params.forEach { p ->
                failIf(p.slotId == null || !defined.add(p.slotId!!), stage, "core-slot-resolution", fn.body.span, "参数 ${p.name} 的 slotId 缺失或重复")
            }
            object : CoreWalk() {
                override fun walkStmt(stmt: CoreStmt) {
                    if (stmt is CoreBindStmt) {
                        failIf(stmt.slotId == null || !defined.add(stmt.slotId!!), stage, "core-slot-resolution", stmt.span, "绑定 ${stmt.name} 的 slotId 缺失或重复")
                    }
                    // LowerFor 未消解的 for 循环变量(SlotResolve 防御性分配身份)。
                    if (stmt is CoreForStmt) {
                        failIf(stmt.loopVarSlotId == null || !defined.add(stmt.loopVarSlotId!!), stage, "core-slot-resolution", stmt.span, "for 循环变量的 slotId 缺失或重复")
                    }
                    super.walkStmt(stmt)
                }

                override fun walkLValue(lv: CoreLValue) {
                    // 写入目标的名字解析与读位同律(CoreAssignStmt 的 target)。
                    if (lv is CoreNameLValue && isRuntimeValueSymbol(lv.symbol)) {
                        val lid = lv.slotId
                        failIf(
                            lid == null || (lid >= 0 && lid !in defined),
                            stage, "core-slot-resolution", lv.span,
                            "写入目标 ${lv.name} 未解析或指向未定义绑定",
                        )
                    }
                    super.walkLValue(lv)
                }

                override fun walkExpr(expr: CoreExpr) {
                    // 表达式内联的绑定位(lambda 形参/catch 错误绑定)也进 defined。
                    when (expr) {
                        is CoreLambdaExpr -> {
                            // 形参 id 数与 params 一一对应(并行表错位 = 身份与
                            // 形参对不上,体内引用会落到错的 id)。
                            failIf(
                                expr.lambdaParamSlotIds?.size != expr.params.size,
                                stage, "core-slot-resolution", expr.span,
                                "lambda 形参身份数与形参个数不一致(${expr.lambdaParamSlotIds?.size} vs ${expr.params.size})",
                            )
                            expr.lambdaParamSlotIds?.forEach { id ->
                                failIf(!defined.add(id), stage, "core-slot-resolution", expr.span, "lambda 形参 id $id 缺失或重复")
                            }
                            // 捕获解析到**外层**绑定:其 id 必须是本函数已定义
                            // 的绑定(指向野 id = 捕获通道解析错位)。
                            for (cap in expr.captures) {
                                failIf(
                                    cap.slotId == null || cap.slotId !! !in defined,
                                    stage, "core-slot-resolution", cap.span,
                                    "lambda 捕获 ${cap.name} 未解析或指向未定义绑定",
                                )
                            }
                        }

                        is CoreCatchExpr ->
                            expr.errBindSlotId?.let { id ->
                                failIf(!defined.add(id), stage, "core-slot-resolution", expr.span, "catch 错误绑定的 id 缺失或重复")
                            }
                        else -> Unit
                    }
                    when (expr) {
                        is CoreNameExpr ->
                            if (isRuntimeValueSymbol(expr.symbol)) {
                                val id = expr.slotId
                                // 负数 = SlotResolve 的幻影 id(不可达使用点,
                                // LowerCatch 丢掉发散 bind 后的形状)——放行;
                                // 非负 id 必须指向本函数已定义的绑定。
                                failIf(id == null || (id >= 0 && id !in defined), stage, "core-slot-resolution", expr.span, "名字 ${expr.name} 未解析或指向未定义绑定")
                            }

                        else -> Unit
                    }
                    super.walkExpr(expr)
                }
            }.walkBlock(fn.body)
        }
    }

    /** 运行时值名字(local/参数,mark 参数除外——能力参数已被擦除,无槽)。 */
    private fun isRuntimeValueSymbol(sym: Symbol?): Boolean = when (sym) {
        is LocalSymbol -> true
        is ParamSymbol -> sym.type !is SemaType.Mark
        else -> false
    }

    private fun verifyBase(form: CoreForm, stage: String) {
        failIf(
            program.decls.any { it is FunDecl },
            stage,
            "core-no-surface-function",
            Span.none,
            "顶层声明中仍包含 surface FunDecl",
        )

        val names = mutableSetOf<String>()
        for (fn in program.functions) {
            failIf(!names.add(fn.name), stage, "core-unique-function", fn.body.span, "重复函数 ${fn.name}")
        }

        val functionFrames = mutableSetOf<Int>()
        for (fn in program.functions) {
            failIf(
                !functionFrames.add(fn.frameId),
                stage,
                "core-unique-function-frame",
                fn.body.span,
                "函数 ${fn.name} 的帧 id ${fn.frameId} 重复",
            )
        }

        val lambdaFrames = mutableSetOf<Int>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) {
                    failIf(
                        !lambdaFrames.add(expr.frameId),
                        stage,
                        "core-unique-lambda-frame",
                        expr.span,
                        "lambda 的帧 id ${expr.frameId} 重复",
                    )
                }
                super.walkExpr(expr)
            }
        }.also { walker ->
            program.functions.forEach { walker.walkBlock(it.body) }
        }

        // 循环帧:全部 CoreWhileStmt 的 loopId(跨 lambda 的 break/continue 目标须在其中)。
        val loopFrames = mutableSetOf<Int>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreWhileStmt) stmt.loopId?.let { loopFrames += it }
                if (stmt is CoreForStmt) stmt.loopId?.let { loopFrames += it }
                super.walkStmt(stmt)
            }
        }.also { walker -> program.functions.forEach { walker.walkBlock(it.body) } }

        for (fn in program.functions) {
            // 栈化标记的契约(P1a):已标记的 stackSlot 绑定必须是 Stackify
            // 判定集的成员(判定器是逃逸白名单的单一事实源;后续 pass 若引入
            // 新的使用形态,违规在此点名,而不是拖到 LowCheck 的类型症状)。
            object : CoreWalk() {
                override fun walkStmt(stmt: CoreStmt) {
                    if (stmt is CoreBindStmt && stmt.stackSlot) {
                        // 双判定源:Stackify(struct/variant/mut 构造)+
                        // StackifyLambda(lambda 的 CALL 位白名单,F1c)。
                        failIf(
                            stmt !in decideCache && stmt !in lambdaDecideCache,
                            stage,
                            "core-stackslot-local",
                            stmt.span,
                            "栈化绑定 ${stmt.name} 的使用越出逃逸白名单(传参/存储/返回/捕获等位)",
                        )
                    }
                    super.walkStmt(stmt)
                }
            }.walkBlock(fn.body)
            // 常量版本标记的契约(F3-A):constCallee >= 0 的调用点必须是
            // Versionize.decideConst 判定集的成员且版本序号一致(判定器是
            // 常量分派的单一事实源;决策条件随后续 pass 变化时违规在此点名)。
            object : CoreWalk() {
                override fun walkExpr(expr: CoreExpr) {
                    if (expr is CoreCallExpr && expr.constCallee >= 0) {
                        val name = (expr.callee as? CoreNameExpr)?.name
                        val expected = name?.let { constDecideCache.callVersions[expr] }
                        failIf(
                            expected == null || expected != expr.constCallee,
                            stage,
                            "core-const-callee-local",
                            expr.span,
                            "常量版本调用点 $name#${expr.constCallee} 不在 Versionize 判定集内(实参形态/版本预算已变)",
                        )
                    }
                    super.walkExpr(expr)
                }
            }.walkBlock(fn.body)
            // 常量版本绑定(F3-D):trustedCallee >= 0 的调用点必须带
            // LEN_CONST 实参(array(k))且被调该参数位下标全部可证,序号
            // 与 decideTrusted 判定集一致(判定在函数体副本上跑,
            // BoundsProve.proveWith 是证明的单一事实源)。
            object : CoreWalk() {
                override fun walkExpr(expr: CoreExpr) {
                    if (expr is CoreCallExpr && expr.trustedCallee >= 0) {
                        val name = (expr.callee as? CoreNameExpr)?.name
                        val expected = name?.let { trustedDecideCache[expr] }
                        failIf(
                            expected == null || expected != expr.trustedCallee,
                            stage,
                            "core-trusted-callee-local",
                            expr.span,
                            "边界可信调用点 $name#${expr.trustedCallee} 不在 Versionize 判定集内(实参非 array(k) 或下标不可证)",
                        )
                    }
                    super.walkExpr(expr)
                }
            }.walkBlock(fn.body)
            val collector = Collector(form, stage, functionFrames, lambdaFrames, loopFrames, fn.frameId)
            collector.walkBlock(fn.body)
            collector.checkFunctionTypes(fn)
            if (CoreProperty.Analyzed in form.requiredProperties) {
                checkAnalysisCompletion(fn, stage)
                collector.checkAnalysis(fn, "normal", fn.normal)
                fn.unique?.let { collector.checkAnalysis(fn, "unique", it) }
            }
        }
    }

    /** Analyzed 形态要求三个分析 pass 均显式完成，且可选结果与适用条件一致。 */
    private fun checkAnalysisCompletion(fn: CoreFunction, stage: String) {
        failIf(
            !fn.analysisState.lastUseComplete,
            stage,
            "core-analysis-incomplete",
            fn.body.span,
            "函数 ${fn.name} 尚未完成 LastUse 分析",
        )
        failIf(
            !fn.analysisState.failOrderComplete,
            stage,
            "core-analysis-incomplete",
            fn.body.span,
            "函数 ${fn.name} 尚未完成 FailOrder 分析",
        )
        failIf(
            !fn.analysisState.uniqComplete,
            stage,
            "core-analysis-incomplete",
            fn.body.span,
            "函数 ${fn.name} 尚未完成 Uniq 分析",
        )

        val needsPlan = coreNeedsFailPlan(fn, program.flat)
        failIf(
            needsPlan && fn.failPlanViolation == null,
            stage,
            "core-analysis-result",
            fn.body.span,
            "函数 ${fn.name} 缺少失败回滚计划结果",
        )
        failIf(
            !needsPlan && fn.failPlanViolation != null,
            stage,
            "core-analysis-result",
            fn.body.span,
            "函数 ${fn.name} 不适用失败回滚计划，却带有分析结果",
        )

        val needsUnique = coreNeedsUniqueVariant(fn, program.flat)
        failIf(
            needsUnique && fn.unique == null,
            stage,
            "core-analysis-result",
            fn.body.span,
            "函数 ${fn.name} 缺少唯一变体分析结果",
        )
        failIf(
            !needsUnique && fn.unique != null,
            stage,
            "core-analysis-result",
            fn.body.span,
            "函数 ${fn.name} 不适用唯一变体，却带有分析结果",
        )
    }

    /**
     * 遍历骨架复用 [CoreWalk]（子节点结构的单一事实源）；这里只保留每类节点的
     * 阶段约束与收集钩子。
     */
    private inner class Collector(
        private val form: CoreForm,
        private val stage: String,
        private val functionFrames: Set<Int>,
        private val lambdaFrames: Set<Int>,
        private val loopFrames: Set<Int>,
        private val currentFunctionFrameId: Int,
    ) : CoreWalk() {
        val assigns = identitySet<CoreAssignStmt>()
        val calls = identitySet<CoreCallExpr>()
        private val lexicalLambdaFrames = ArrayDeque<Int>()
        /** 词法上处于作用域的循环帧(Check 给循环分配的 loopId)。 */
        private val lexicalLoopFrames = ArrayDeque<Int>()

        fun checkFunctionTypes(fn: CoreFunction) {
            val projectedParams = fn.sourceParams.filterNot { it.type is SemaType.Mark }
            failIf(
                projectedParams.map { it.type to it.kind } != fn.params.map { it.type to it.kind },
                stage,
                "core-call-arg-projection",
                fn.body.span,
                "函数 ${fn.name} 的源级形参投影与运行时形参不一致",
            )
            for (param in fn.params) {
                checkBaseType(param.type, fn.body.span, "参数 ${param.name}", stage)
            }
            fn.retType?.let { checkBaseType(it, fn.body.span, "函数 ${fn.name} 的返回类型", stage) }
            failIf(
                fn.immediate && fn.retType !is SemaType.Or,
                stage,
                "core-immediate-contract",
                fn.body.span,
                "函数 ${fn.name} 标记为立即处理返回，但返回类型不是 or 联合",
            )
        }

        override fun walkStmt(stmt: CoreStmt) {
            when (stmt) {
                is CoreAssignStmt -> assigns += stmt
                // LowerFor 之前 for 仍是独立节点:循环帧 id 已就位,同样入词法循环栈
                // (体内任意层 lambda 的跨 lambda 跳转都算词法包住)。
                is CoreForStmt -> {
                    rejectFeature(CoreFeature.For, stmt, "CoreForStmt", form, stage)
                    walkLexicalLoop(stmt.loopId, stmt)
                    return
                }
                is CoreMultiBranch -> {
                    for (branch in stmt.branches) {
                        // 发散类型(never/VoidNever)的条件合法:expect 位 ⊥ 与任何期望
                        // 类型兼容是定型规则(Check 放行全分支跳转的 if/match 作条件),
                        // 其求值必然已离开,分支体与其后都是死代码——下降不触及。
                        failIf(
                            branch.cond.type != SemaType.Bool && !isDivergingType(branch.cond.type),
                            stage,
                            "core-branch-condition-bool",
                            branch.cond.span,
                            "多分支条件类型为 ${branch.cond.type}，应为 bool",
                        )
                    }
                    if (CoreProperty.FlatBranches in form.requiredProperties) {
                        val nested = stmt.elseBlock?.stmts?.lastOrNull()
                        // 扁平化会把 else 前缀中的绑定缩进各条件块；若前缀含用户可见
                        // 绑定，FlattenBranches 会刻意保留嵌套结构以维持作用域。
                        val userBindingInPrefix = stmt.elseBlock?.stmts?.dropLast(1)?.any { prefixStmt ->
                            prefixStmt is CoreBindStmt && !isCompilerGeneratedName(prefixStmt.name)
                        } == true
                        failIf(
                            nested is CoreMultiBranch && !userBindingInPrefix,
                            stage,
                            "core-flat-branches",
                            nested?.span ?: stmt.span,
                            "多分支的 else 尾部仍嵌套可安全扁平化的多分支",
                        )
                    }
                }

                is CoreWhileStmt -> {
                    failIf(
                        stmt.cond.type != SemaType.Bool && !isDivergingType(stmt.cond.type),
                        stage,
                        "core-while-condition-bool",
                        stmt.cond.span,
                        "while 条件类型为 ${stmt.cond.type}，应为 bool",
                    )
                    walkLexicalLoop(stmt.loopId, stmt)
                    return
                }

                is CoreExitStmt -> checkFrame(stmt.target, stmt.span)
                else -> Unit
            }
            super.walkStmt(stmt)
        }

        override fun walkLValue(lv: CoreLValue) {
            if (lv is CoreNameLValue) {
                failIf(
                    lv.symbol == null,
                    stage,
                    "core-resolved-lvalue",
                    lv.span,
                    "左值 ${lv.name} 没有解析符号",
                )
            }
            super.walkLValue(lv)
        }

        override fun walkExpr(expr: CoreExpr) {
            checkBaseType(expr.type, expr.span, "表达式 ${expr::class.simpleName}", stage)
            when (expr) {
                is CoreNameExpr -> {
                    failIf(
                        expr.symbol == null,
                        stage,
                        "core-resolved-name",
                        expr.span,
                        "名字 ${expr.name} 没有解析符号",
                    )
                    if (expr.move) {
                        failIf(
                            expr.symbol !is LocalSymbol,
                            stage,
                            "core-local-move",
                            expr.span,
                            "move 位点 ${expr.name} 不是本地绑定",
                        )
                    }
                }

                is CoreCallExpr -> calls += expr
                is CoreCastExpr -> checkCast(expr)
                is CoreMatchExpr -> rejectFeature(CoreFeature.Match, expr, "CoreMatchExpr", form, stage)
                is CoreCatchExpr -> rejectFeature(CoreFeature.Catch, expr, "CoreCatchExpr", form, stage)
                is CoreIfExpr -> rejectFeature(CoreFeature.IfExpr, expr, "CoreIfExpr", form, stage)
                is CoreFailExpr -> {
                    rejectFeature(CoreFeature.Fail, expr, "CoreFailExpr", form, stage)
                    checkFrame(expr.target, expr.span)
                }

                is CoreLambdaExpr -> {
                    failIf(
                        expr.inferredFunType == null,
                        stage,
                        "core-lambda-function-type",
                        expr.span,
                        "lambda 缺少推断后的函数类型",
                    )
                    expr.params.forEach { (name, type) -> checkBaseType(type, expr.span, "lambda 参数 $name", stage) }
                    checkBaseType(expr.inferredRetType, expr.span, "lambda 返回类型", stage)
                    expr.inferredFunType?.let { checkBaseType(it, expr.span, "lambda 函数类型", stage) }
                    expr.captures.forEach { capture -> checkBaseType(capture.type, capture.span, "lambda 捕获 ${capture.name}", stage) }
                    expr.exitTarget?.let { checkFrame(it, expr.span) }
                }

                else -> Unit
            }
            if (expr is CoreLambdaExpr) {
                lexicalLambdaFrames.addLast(expr.frameId)
                super.walkExpr(expr)
                lexicalLambdaFrames.removeLast()
            } else {
                super.walkExpr(expr)
            }
        }

        private fun checkCast(expr: CoreCastExpr) {
            // 转换分类与类型对必须一致(Desugar 判定漂移即内部错误);
            // 可失败转换的类型是 Or，按剥壳后的 ok 校验。
            val target = if (expr.fallible) (expr.type as? SemaType.Or)?.ok ?: expr.type else expr.type
            val fromPtr = expr.inner.type is SemaType.Ptr || expr.inner.type is SemaType.Addr
            val toPtr = target is SemaType.Ptr || target is SemaType.Addr
            if (fromPtr || toPtr) {
                failIf(
                    expr.kind != ConversionKind.Reinterpretation,
                    stage,
                    "core-pointer-cast-kind",
                    expr.span,
                    "指针转换 ${expr.inner.type} -> ${expr.type} 只能用 bitcast",
                )
            } else {
                val expect = ConversionClassify.classify(expr.inner.type, target)
                // 同宽浮点↔整数的位重解释形态(Check/Desugar 按 bitcast 语法位
                // 分派):classify 只认类型对(给 Canonicalizing),此处豁免一致。
                val bitcastFloatInt = expr.kind == ConversionKind.Reinterpretation &&
                    ConversionClassify.isFloatIntBitcastPair(expr.inner.type, target)
                val phaseMaterialization = expr.inner.type is SemaType.PhaseInt && target is SemaType.Bits &&
                    (expr.kind == ConversionKind.ValuePreserving || expr.kind == ConversionKind.Canonicalizing)
                failIf(
                    (expect == null || expr.kind != expect) && !bitcastFloatInt && !phaseMaterialization,
                    stage,
                    "core-cast-kind",
                    expr.span,
                    "转换 ${expr.inner.type} -> ${expr.type} 的分类是 ${expr.kind}，应为 $expect",
                )
            }
        }

        /** 在词法循环栈上登记循环帧 id 后走循环子树(体内任意层 lambda 的跳转都算词法包住)。 */
        private fun walkLexicalLoop(loopId: Int?, stmt: CoreStmt) {
            if (loopId == null) {
                super.walkStmt(stmt)
                return
            }
            lexicalLoopFrames.addLast(loopId)
            try {
                super.walkStmt(stmt)
            } finally {
                lexicalLoopFrames.removeLast()
            }
        }

        private fun checkFrame(target: CoreFrame, span: Span) {
            val frameId = when (target) {
                is CoreFrame.Function -> target.frameId
                is CoreFrame.Lambda -> target.frameId
                is CoreFrame.Loop -> target.loopId
            }
            val known = when (target) {
                is CoreFrame.Function -> frameId in functionFrames
                is CoreFrame.Lambda -> frameId in lambdaFrames
                is CoreFrame.Loop -> frameId in loopFrames
            }
            failIf(!known, stage, "core-resolved-frame", span, "退出目标帧 $frameId 不存在")

            val lexicallyOwned = when (target) {
                is CoreFrame.Function -> frameId == currentFunctionFrameId
                is CoreFrame.Lambda -> frameId in lexicalLambdaFrames
                // 循环帧:目标循环须词法包住退出点(跨任意层 lambda 向上,不越具名函数)。
                is CoreFrame.Loop -> frameId in lexicalLoopFrames
            }
            failIf(
                !lexicallyOwned,
                stage,
                "core-frame-lexical-owner",
                span,
                "退出目标帧 $frameId 不属于当前词法作用域",
            )
        }

        fun checkAnalysis(fn: CoreFunction, variant: String, analysis: CoreFnAnalysis) {
            for (assign in analysis.skip) {
                failIf(
                    assign !in assigns,
                    stage,
                    "core-analysis-node",
                    fn.body.span,
                    "${fn.name}/$variant 的 skip 引用了函数体外的赋值节点",
                )
            }
            for (call in analysis.uniqueCalls) {
                failIf(
                    call !in calls,
                    stage,
                    "core-analysis-node",
                    fn.body.span,
                    "${fn.name}/$variant 的 uniqueCalls 引用了函数体外的调用节点",
                )
            }
        }
    }

    // ------------------------------------------------------------- base type

    private fun checkBaseType(type: SemaType, span: Span, where: String, stage: String) {
        when (type) {
            SemaType.Error -> fail(stage, "core-resolved-type", span, "$where 仍带 Error 类型")
            is SemaType.PseudoInt -> fail(
                stage,
                "core-resolved-type",
                span,
                "$where 仍带编译期伪整数类型",
            )

            is SemaType.Or -> {
                checkBaseType(type.ok, span, "$where 的 ok 类型", stage)
                checkBaseType(type.err, span, "$where 的 err 类型", stage)
            }

            is SemaType.Array -> checkBaseType(type.elem, span, "$where 的元素类型", stage)
            is SemaType.Ptr -> checkBaseType(type.elem, span, "$where 的指针目标类型", stage)
            is SemaType.Addr -> checkBaseType(type.elem, span, "$where 的地址目标类型", stage)
            is SemaType.Fun -> {
                type.params.forEachIndexed { index, param ->
                    checkBaseType(param, span, "$where 的第 $index 个参数类型", stage)
                }
                checkBaseType(type.ret, span, "$where 的返回类型", stage)
            }

            else -> Unit
        }
    }

    // ------------------------------------------------------------------- ANF

    private fun verifyAnf(stage: String) {
        object : CoreWalk() {
            override fun walkLValue(lv: CoreLValue) {
                when (lv) {
                    is CoreIndexLValue -> requireAtomic(lv.index, lv.span, stage, "下标左值的下标")
                    is CoreDerefLValue -> requireAtomic(lv.expr, lv.span, stage, "解引用左值的源")
                    else -> Unit
                }
                super.walkLValue(lv)
            }

            override fun walkExpr(expr: CoreExpr) {
                when (expr) {
                    is CoreBinaryExpr -> {
                        requireAtomic(expr.left, expr.span, stage, "二元运算左操作数")
                        val allowDeferredRight = expr.op == lumos.ast.BinOp.BoolAnd || expr.op == lumos.ast.BinOp.BoolOr
                        requireAtomic(expr.right, expr.span, stage, "二元运算右操作数", allowDeferredRight)
                    }

                    is CoreUnaryMinus -> requireAtomic(expr.inner, expr.span, stage, "一元运算操作数")
                    is CoreCastExpr -> requireAtomic(expr.inner, expr.span, stage, "转换源")
                    is CoreFieldExpr -> requireAtomic(expr.receiver, expr.span, stage, "字段接收者")
                    is CoreIndexExpr -> {
                        requireAtomic(expr.receiver, expr.span, stage, "下标接收者")
                        requireAtomic(expr.index, expr.span, stage, "下标")
                    }

                    is CoreDerefExpr -> requireAtomic(expr.receiver, expr.span, stage, "解引用接收者")

                    is CoreCallExpr -> {
                        when (val callee = expr.callee) {
                            is CoreNameExpr -> requireAtomic(callee, expr.span, stage, "调用目标")
                            is CoreFieldExpr -> requireAtomic(callee.receiver, expr.span, stage, "UFCS 接收者")
                            else -> requireAtomic(callee, expr.span, stage, "调用目标")
                        }
                        expr.args.forEach { requireAtomic(it, expr.span, stage, "调用实参") }
                    }

                    is CoreDispatchCall -> expr.args.forEach {
                        requireAtomic(it, expr.span, stage, "契约分派实参")
                    }

                    is CoreNewExpr -> expr.fields.forEach { (_, value) ->
                        requireAtomic(value, expr.span, stage, "构造字段")
                    }

                    is CoreArrayLit -> expr.elements.forEach {
                        requireAtomic(it, expr.span, stage, "数组元素")
                    }

                    is CoreResultExpr -> expr.args.forEach {
                        requireAtomic(it, expr.span, stage, "Result 构造实参")
                    }

                    is CoreIfExpr -> requireAtomic(expr.cond, expr.span, stage, "if 条件")
                    is CoreMatchExpr -> {
                        requireAtomic(expr.scrutinee, expr.span, stage, "match 被匹配值")
                        expr.arms.forEach { arm ->
                            requireAtomic(
                                arm.result,
                                arm.span,
                                stage,
                                "match 臂结果",
                                allowDeferred = true,
                                allowFail = true,
                            )
                        }
                    }

                    is CoreCatchExpr -> {
                        requireAtomic(expr.left, expr.span, stage, "or 左侧")
                        requireAtomic(expr.right, expr.span, stage, "or 右侧", allowDeferred = true, allowFail = true)
                    }

                    is CoreBlockExpr -> Unit
                    is CoreFailExpr -> expr.value?.let {
                        requireAtomic(it, expr.span, stage, "fail 载荷")
                    }

                    is CoreLambdaExpr -> expr.tailExpr?.let {
                        requireAtomic(it, expr.span, stage, "lambda 尾表达式")
                    }

                    is CoreTagExpr -> requireAtomic(expr.value, expr.span, stage, "tag 接收者")
                    is CorePayloadExpr -> requireAtomic(expr.value, expr.span, stage, "payload 接收者")
                    else -> Unit
                }
                super.walkExpr(expr)
            }
        }.also { walker ->
            program.functions.forEach { walker.walkBlock(it.body) }
        }
    }

    private fun requireAtomic(
        expr: CoreExpr,
        span: Span,
        stage: String,
        where: String,
        allowDeferred: Boolean = false,
        allowFail: Boolean = false,
    ) {
        val atomic = expr.isAtomicAnf()
        val deferred = allowDeferred && expr is CoreBlockExpr
        val failControl = allowFail && expr is CoreFailExpr
        failIf(
            !atomic && !deferred && !failControl,
            stage,
            "core-anf-atomic",
            span,
            "$where 仍是复合表达式 ${expr::class.simpleName}",
        )
    }

    // ----------------------------------------------------------- monomorphic

    private fun verifyMonomorphic(stage: String) {
        val functionsByName = program.functions.associateBy { it.name }
        for (fn in program.functions) {
            failIf(
                fn.genericParams.isNotEmpty(),
                stage,
                "core-monomorphic-function",
                fn.body.span,
                "函数 ${fn.name} 仍是泛型模板",
            )
            fn.params.forEach { param ->
                failIf(
                    containsTypePlaceholder(param.type),
                    stage,
                    "core-monomorphic-type",
                    fn.body.span,
                    "参数 ${param.name} 仍含泛型/契约占位类型 ${param.type}",
                )
            }
            fn.retType?.let { type ->
                failIf(
                    containsTypePlaceholder(type),
                    stage,
                    "core-monomorphic-type",
                    fn.body.span,
                    "函数 ${fn.name} 的返回类型仍含泛型/契约占位类型 $type",
                )
            }
        }

        object : CoreWalk() {
            override fun walkLValue(lv: CoreLValue) {
                if (lv is CoreNameLValue) {
                    lv.symbol?.let { symbol ->
                        failIf(
                            containsTypePlaceholder(symbol.type),
                            stage,
                            "core-monomorphic-type",
                            lv.span,
                            "左值 ${lv.name} 的符号仍含泛型/契约占位类型 ${symbol.type}",
                        )
                    }
                }
                super.walkLValue(lv)
            }

            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreDispatchCall) {
                    fail(
                        stage,
                        "core-monomorphic-dispatch",
                        expr.span,
                        "单态化后仍残留契约身份分派调用",
                    )
                }
                failIf(
                    containsTypePlaceholder(expr.type),
                    stage,
                    "core-monomorphic-type",
                    expr.span,
                    "表达式 ${expr::class.simpleName} 仍含泛型/契约占位类型 ${expr.type}",
                )
                when (expr) {
                    is CoreNameExpr -> checkNameType(expr, stage)
                    is CoreCallExpr -> checkCall(expr, functionsByName, stage)
                    is CoreLambdaExpr -> checkLambda(expr, stage)
                    else -> Unit
                }
                super.walkExpr(expr)
            }
        }.also { walker ->
            program.functions.forEach { walker.walkBlock(it.body) }
        }
    }

    private fun checkNameType(expr: CoreNameExpr, stage: String) {
        val symbol = expr.symbol ?: return
        failIf(
            containsTypePlaceholder(symbol.type),
            stage,
            "core-monomorphic-type",
            expr.span,
            "名字 ${expr.name} 的符号仍含泛型/契约占位类型 ${symbol.type}",
        )
        if (symbol is FunSymbol) {
            // prelude 直连函数的 Core/Low 内部名与源名分裂(用户同名声明不撞名)。
            failIf(
                expr.name != (symbol.coreName ?: symbol.name),
                stage,
                "core-call-callee-name",
                expr.span,
                "调用目标名 ${expr.name} 与符号名 ${symbol.name} 不一致",
            )
        }
        // 直接调用的 surface callee 节点没有单独回填函数类型；值引用则必须与符号一致。
        if (symbol is LocalSymbol || symbol is ParamSymbol) {
            failIf(
                !symbolTypeCompatible(symbol.type, expr.type),
                stage,
                "core-name-type",
                expr.span,
                "名字 ${expr.name} 的表达式类型 ${expr.type} 与符号类型 ${symbol.type} 不一致",
            )
        } else if (expr.type != SemaType.Unit) {
            failIf(
                !typesCompatible(symbol.type, expr.type),
                stage,
                "core-name-type",
                expr.span,
                "名字 ${expr.name} 的表达式类型 ${expr.type} 与符号类型 ${symbol.type} 不一致",
            )
        }
    }

    private fun checkCall(
        expr: CoreCallExpr,
        functionsByName: Map<String, CoreFunction>,
        stage: String,
    ) {
        val callee = expr.callee as? CoreNameExpr ?: return
        val symbol = callee.symbol ?: return
        // 内建函数存在 print/array/len 等按实参域特判的签名，不能用名录统一签名校验。
        if (symbol is BuiltinSymbol) return
        val fnType = symbol.type as? SemaType.Fun ?: return

        // vararg ffi:实参不少于固定前缀(Check 已逐位检查尾实参)。
        val variadic = (symbol as? FunSymbol)?.isVariadic == true
        // env 线程化:调用点尾部追加的隐式实参(提供方槽)与 FunSymbol.envDeps 对齐;
        // Fun 类型只载源级签名,arity 放行尾部 env 实参并逐位校验类型。
        val envDeps = (symbol as? FunSymbol)?.envDeps ?: emptyList()
        val expectedArity = fnType.params.size + envDeps.size
        if (expr.args.size < fnType.params.size || (!variadic && expr.args.size != expectedArity)) {
            fail(
                stage,
                "core-call-arity",
                expr.span,
                "函数 ${symbol.name} 期望 ${fnType.params.size} 个实参，实际 ${expr.args.size}",
            )
        }
        val runtimeIndices = fnType.params.indices.filter { fnType.params[it] !is SemaType.Mark }
        for (index in runtimeIndices) {
            val expected = fnType.params[index]
            val actual: SemaType = expr.args[index].type
            failIf(
                !typesCompatible(expected, actual),
                stage,
                "core-call-argument-type",
                expr.args[index].span,
                "函数 ${symbol.name} 的第 $index 个实参类型 $actual 与签名 $expected 不一致",
            )
        }
        // env 尾部实参逐位校验(与 envDeps 序对齐)。
        envDeps.forEachIndexed { i, dep ->
            val arg = expr.args.getOrNull(fnType.params.size + i) ?: return@forEachIndexed
            val depTy = dep.sema ?: SemaType.Struct(dep.typeName)
            failIf(
                !typesCompatible(depTy, arg.type),
                stage,
                "core-call-env-arg-type",
                arg.span,
                "函数 ${symbol.name} 的 env 实参 ${dep.typeName} 类型 ${arg.type} 与依赖 $depTy 不一致",
            )
        }
        failIf(
            !typesCompatible(fnType.ret, expr.type),
            stage,
            "core-call-return-type",
            expr.span,
            "函数 ${symbol.name} 的调用结果类型 ${expr.type} 与签名 ${fnType.ret} 不一致",
        )

        if (symbol is FunSymbol) checkFunctionSymbol(symbol, fnType, functionsByName, stage)
    }

    private fun checkFunctionSymbol(
        symbol: FunSymbol,
        fnType: SemaType.Fun,
        functionsByName: Map<String, CoreFunction>,
        stage: String
    ) {
        val target = functionsByName[symbol.coreName ?: symbol.name]
        if (target == null) {
            fail(
                stage,
                "core-call-signature",
                symbol.declSpan,
                "函数符号 ${symbol.name} 没有对应的可执行 Core 函数",
            )
        }
        // env 线程化:实例签名尾部追加隐式 var 参数(envDeps);符号签名只载源级
        // 参数,比对前剥掉实例的 env 尾部。
        val envCount = symbol.envDeps.size
        val targetStripped = target.copy(params = target.params.dropLast(envCount))
        val expectedType = runtimeFunctionType(functionSignature(targetStripped))
        failIf(
            runtimeFunctionType(fnType) != expectedType,
            stage,
            "core-call-signature",
            symbol.declSpan,
            "函数符号 ${symbol.name} 的签名 ${fnType} 与实例签名 $expectedType 不一致",
        )
        failIf(
            symbol.paramKinds.size != fnType.params.size,
            stage,
            "core-call-param-kinds",
            symbol.declSpan,
            "函数符号 ${symbol.name} 的参数种类数量 ${symbol.paramKinds.size} 与签名元数 ${fnType.params.size} 不一致",
        )
        val runtimeKinds = symbol.paramKinds.filterIndexed { index, _ -> fnType.params[index] !is SemaType.Mark }
        failIf(
            runtimeKinds != targetStripped.params.map { it.kind },
            stage,
            "core-call-param-kinds",
            symbol.declSpan,
            "函数符号 ${symbol.name} 的参数种类 $runtimeKinds 与实例 ${targetStripped.params.map { it.kind }} 不一致",
        )
        // env 隐式参数一律是 var(inout)。
        failIf(
            target.params.takeLast(envCount).any { it.kind != BindKind.Var },
            stage,
            "core-call-env-kinds",
            symbol.declSpan,
            "函数 ${symbol.name} 的 env 隐式参数必须是 var(inout)",
        )
        failIf(
            symbol.color != target.color || symbol.isFfi != target.isFfi,
            stage,
            "core-call-signature",
            symbol.declSpan,
            "函数符号 ${symbol.name} 的颜色/ffi 元数据与实例不一致",
        )
    }

    private fun checkLambda(expr: CoreLambdaExpr, stage: String) {
        val inferred = expr.inferredFunType ?: fail(
            stage,
            "core-lambda-signature",
            expr.span,
            "lambda 缺少推断后的函数类型",
        )
        failIf(
            containsTypePlaceholder(inferred.ret) || inferred.params.any(::containsTypePlaceholder),
            stage,
            "core-monomorphic-type",
            expr.span,
            "lambda 的推断函数类型仍含泛型/契约占位类型 $inferred",
        )
        failIf(
            containsTypePlaceholder(expr.inferredRetType),
            stage,
            "core-monomorphic-type",
            expr.span,
            "lambda 的推断返回类型仍含泛型/契约占位类型 ${expr.inferredRetType}",
        )
        failIf(
            inferred.params != expr.params.map { it.second },
            stage,
            "core-lambda-signature",
            expr.span,
            "lambda 参数类型 ${expr.params.map { it.second }} 与推断签名 ${inferred.params} 不一致",
        )
        failIf(
            inferred.ret != expr.inferredRetType || inferred.color != expr.inferredColor,
            stage,
            "core-lambda-signature",
            expr.span,
            "lambda 的推断返回类型/颜色与函数签名不一致",
        )
        failIf(
            inferred.immediate && inferred.ret !is SemaType.Or,
            stage,
            "core-lambda-signature",
            expr.span,
            "lambda 函数签名标记为立即处理返回，但返回类型 ${inferred.ret} 不是 or 联合",
        )
        failIf(
            expr.type != inferred,
            stage,
            "core-lambda-type",
            expr.span,
            "lambda 表达式类型 ${expr.type} 与推断函数类型 $inferred 不一致",
        )
        expr.params.forEach { param: Pair<String, SemaType> ->
            val (name, type) = param
            failIf(
                containsTypePlaceholder(type),
                stage,
                "core-monomorphic-type",
                expr.span,
                "lambda 参数 $name 仍含泛型/契约占位类型 $type",
            )
        }
        expr.captures.forEach { capture: CoreCapture ->
            failIf(
                containsTypePlaceholder(capture.type),
                stage,
                "core-monomorphic-type",
                expr.span,
                "lambda 捕获 ${capture.name} 仍含泛型/契约占位类型 ${capture.type}",
            )
        }
    }

    private fun functionSignature(fn: CoreFunction): SemaType.Fun = SemaType.Fun(
        params = fn.params.map { it.type },
        ret = fn.retType ?: SemaType.Unit,
        color = fn.color,
        immediate = fn.immediate,
    )

    /** mark 参数在 Core 执行签名中已擦除，签名比较时按位过滤。 */
    private fun runtimeFunctionType(type: SemaType.Fun): SemaType.Fun = SemaType.Fun(
        params = type.params.filterNot { it is SemaType.Mark },
        ret = type.ret,
        color = type.color,
        immediate = type.immediate,
    )

    /** 泛型对象域允许具体对象类型流入 AnyObj 槽；回调颜色可由纯 lambda 提升。 */
    private fun typesCompatible(expected: SemaType, actual: SemaType): Boolean = when {
        expected == actual -> true
        // 发散类型(never/VoidNever)的实值位与任何期望类型兼容——Check 的定型
        // 规则(expect 位 ⊥ 全兼容):fail 出口/全分支跳转的 if·match 作实参、
        // 返回值、绑定初值……所在路径必然已离开,该值永不出现。
        isDivergingType(actual) -> true
        expected == SemaType.AnyObj && actual.isObjType -> true
        expected is SemaType.Array && actual is SemaType.Array ->
            if (expected.dynBound is DynBound.Ffi || expected.dynBound is DynBound.View) {
                // ffi &[T, n] 参数位与 view 物化产物:实参是同元素的任意界视图
                // (界与长度参数的适配由 Check 编译期点名 + 下降层边界 trap 分担)。
                typesCompatible(expected.elem, actual.elem)
            } else if (actual.dynBound is DynBound.View) {
                // view 产物进静态界参数:同元素互认(界值运行期校验)。
                typesCompatible(expected.elem, actual.elem)
            } else {
                expected.size == actual.size && expected.dynBound == actual.dynBound &&
                    typesCompatible(expected.elem, actual.elem)
            }

        expected is SemaType.Or && actual is SemaType.Or ->
            typesCompatible(expected.ok, actual.ok) && typesCompatible(expected.err, actual.err)

        expected is SemaType.Ptr && actual is SemaType.Ptr ->
            expected.volatile == actual.volatile && expected.atomic == actual.atomic &&
                typesCompatible(expected.elem, actual.elem)
        expected is SemaType.Addr && actual is SemaType.Addr -> typesCompatible(expected.elem, actual.elem)
        expected is SemaType.Fun && actual is SemaType.Fun ->
            expected.params.size == actual.params.size &&
                expected.params.zip(actual.params).all { (e, a) -> typesCompatible(e, a) } &&
                typesCompatible(expected.ret, actual.ret) &&
                expected.immediate == actual.immediate

        else -> false
    }

    /** pin 作用域中的名字按地址视图使用，底层绑定类型仍保持原类型。 */
    private fun symbolTypeCompatible(symbolType: SemaType, exprType: SemaType): Boolean =
        typesCompatible(symbolType, exprType) ||
            (exprType is SemaType.Ptr && exprType.elem == symbolType) ||
            (exprType is SemaType.Addr && exprType.elem == symbolType)

    private fun containsTypePlaceholder(type: SemaType): Boolean = when (type) {
        is SemaType.Var, SemaType.Self -> true
        is SemaType.Or -> containsTypePlaceholder(type.ok) || containsTypePlaceholder(type.err)
        is SemaType.Array -> containsTypePlaceholder(type.elem)
        is SemaType.Ptr -> containsTypePlaceholder(type.elem)
        is SemaType.Addr -> containsTypePlaceholder(type.elem)
        is SemaType.Fun -> type.params.any(::containsTypePlaceholder) || containsTypePlaceholder(type.ret)
        else -> false
    }

    // --------------------------------------------------------------- helpers

    private fun rejectFeature(
        feature: CoreFeature,
        node: CoreNode,
        kind: String,
        form: CoreForm,
        stage: String,
    ) {
        if (feature in form.forbiddenFeatures) {
            fail(
                stage,
                "core-forbidden-feature",
                node.span,
                "形态 ${form.name} 不得残留 $kind",
            )
        }
    }

    private fun failIf(condition: Boolean, stage: String, invariant: String, span: Span, detail: String) {
        if (condition) fail(stage, invariant, span, detail)
    }

    private fun fail(stage: String, invariant: String, span: Span, detail: String): Nothing {
        throw InternalCompilerError(stage, invariant, span, detail)
    }

    private fun <T> identitySet(): MutableSet<T> = Collections.newSetFromMap(IdentityHashMap<T, Boolean>())
}
