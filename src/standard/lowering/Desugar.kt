package lumos.standard.lowering

import lumos.ast.*
import lumos.ast.core.*
import lumos.standard.ast.*
import lumos.sema.TypeDisplay
import lumos.sema.Unions
import lumos.sema.unwrapGroup
import lumos.sema.isObjType
import lumos.sema.unwrapped
import lumos.shared.diag.InternalCompilerError
import lumos.shared.diag.Span
import java.math.BigInteger

/** 逃逸标记注解名(ffi 签名的参数/返回位;语义见 docs/ownership.md §7)。 */
private val ESCAPE_MARKERS = setOf("esc", "own", "end", "borrow")
/** ffi 指针权限注解(阶段 2):readable/writable/notAlias 见 docs/pointer-safety.md §3.2。 */
private val PERMISSION_MARKERS = setOf("readable", "writable", "notAlias")

/**
 * Surface AST -> Core AST。
 *
 * 当前阶段的去糖边界：
 * - 去掉 GroupExpr / WrapExpr 等纯表达式包装；
 * - 把函数体从 surface AST 中分离出来并保留符号/类型/声明级信息；
 * - LastUse/Uniq/FailOrder 由 CoreOwnership 在 Core 上统一分析；
 * - for / if 表达式 / match / or / lambda 仍作为高层 Core 节点保留，
 *   后续可以继续下降为更小的控制流和错误传播形式；
 * - return / leave / fail 统一成带目标帧的 CoreExitStmt，但失败出口在 LowerCatch 后才最终成形。
 */
class Desugar(
    private val program: Program,
    private val flat: Set<String>,
    private val flatVariants: Set<String>,
) {
    private var nextFrameId = 0
    private var nextTriboolTemp = 0
    private var nextSelectTemp = 0

    /** 已声明 variant/表 enum 的有限域基数(成员/tag 顺序即选择映射顺序)。 */
    private val selectDomainSizes: Map<String, Int> = buildMap {
        for (d in program.decls) when (d) {
            is VariantTypeDecl -> put(d.name, d.variants.size)
            is EnumDecl -> put(d.name, d.rows.size)
        }
    }

    private fun selectDomainSize(t: SemaType): Int? = when (t) {
        SemaType.Bool -> 2
        SemaType.Tribool -> 3
        is SemaType.Variant -> selectDomainSizes[t.name]
        else -> null
    }

    private fun tupleSelectDomain(elems: List<SemaType>): Int? {
        if (elems.isEmpty()) return null
        if (elems.all { it == SemaType.Bool }) return 2
        if (elems.any { it == SemaType.Tribool } && elems.all { it == SemaType.Bool || it == SemaType.Tribool }) return 3
        val first = elems.firstOrNull()
        if (first is SemaType.Variant && elems.all { it == first }) return selectDomainSize(first)
        return null
    }

    private data class SelectViewInfo(val elem: SemaType, val size: Int?, val tupleName: String?)

    private fun selectViewInfo(r: SemaType): SelectViewInfo = when {
        r is SemaType.Array && r.dynBound == null -> SelectViewInfo(r.elem, r.size, null)
        r is SemaType.Struct -> {
            val fields = lumos.sema.Tuples.fields(r.name)
                ?: error("Desugar: ~> 的右侧不是数据视图(${TypeDisplay.type(r)})")
            val elem = fields.firstOrNull()?.type
                ?: error("Desugar: ~> 的右侧元组为空(${TypeDisplay.type(r)})")
            if (fields.any { it.label != null || it.type != elem }) {
                error("Desugar: ~> 的右侧元组必须是同质匿名位置元组(${TypeDisplay.type(r)})")
            }
            SelectViewInfo(elem, fields.size, r.name)
        }
        else -> error("Desugar: ~> 的右侧不是数据视图(${TypeDisplay.type(r)})")
    }

    private fun selectTemp(prefix: String): String = "<select-$prefix@${nextSelectTemp++}>"

    private fun i32Const(v: Long, span: Span): CoreExpr =
        CoreIntLit(BigInteger.valueOf(v), null, SemaType.I32, span)

    private fun i32Block(v: Long, span: Span): CoreBlock =
        CoreBlock(listOf(CoreExprStmt(i32Const(v, span), span)), span)

    private fun triboolLit(v: Tribool, span: Span): CoreExpr = CoreTriboolLit(v, SemaType.Tribool, span)

    private fun triboolMatch(scrut: CoreExpr, arms: List<Pair<Pattern, CoreExpr>>, span: Span): CoreMatchExpr =
        CoreMatchExpr(
            scrut,
            arms.map { (p, r) -> CoreMatchArm(p, r, span, null) },
            SemaType.Tribool,
            span,
            exhaustive = true,
        )

    private fun lowerTriboolNot(inner: CoreExpr, span: Span): CoreExpr = triboolMatch(
        inner,
        listOf(
            Pattern.TriboolLit(Tribool.True, span) to triboolLit(Tribool.False, span),
            Pattern.TriboolLit(Tribool.False, span) to triboolLit(Tribool.True, span),
            Pattern.TriboolLit(Tribool.Unknown, span) to triboolLit(Tribool.Unknown, span),
        ),
        span,
    )

    /** Kleene && / ||:左操作数绑定临时名后按三值分支;右操作数只在需要时求值一次(短路)。 */
    private fun lowerTriboolLogic(op: BinOp, left: CoreExpr, right: CoreExpr, span: Span): CoreExpr {
        val tmp = "<tribool@${nextTriboolTemp++}>"
        val sym = LocalSymbol(tmp, SemaType.Tribool, BindKind.Val)
        val ref = CoreNameExpr(tmp, sym, SemaType.Tribool, span = span)
        val bind = CoreBindStmt(BindKind.Val, tmp, left, span)
        val body = if (op == BinOp.BoolAnd) {
            triboolMatch(
                ref,
                listOf(
                    Pattern.TriboolLit(Tribool.False, span) to triboolLit(Tribool.False, span),
                    Pattern.Wildcard(span) to triboolMatch(
                        right,
                        listOf(
                            Pattern.TriboolLit(Tribool.False, span) to triboolLit(Tribool.False, span),
                            Pattern.TriboolLit(Tribool.True, span) to triboolMatch(
                                ref,
                                listOf(
                                    Pattern.TriboolLit(Tribool.True, span) to triboolLit(Tribool.True, span),
                                    Pattern.Wildcard(span) to triboolLit(Tribool.Unknown, span),
                                ),
                                span,
                            ),
                            Pattern.TriboolLit(Tribool.Unknown, span) to triboolLit(Tribool.Unknown, span),
                        ),
                        span,
                    ),
                ),
                span,
            )
        } else {
            triboolMatch(
                ref,
                listOf(
                    Pattern.TriboolLit(Tribool.True, span) to triboolLit(Tribool.True, span),
                    Pattern.Wildcard(span) to triboolMatch(
                        right,
                        listOf(
                            Pattern.TriboolLit(Tribool.True, span) to triboolLit(Tribool.True, span),
                            Pattern.TriboolLit(Tribool.False, span) to triboolMatch(
                                ref,
                                listOf(
                                    Pattern.TriboolLit(Tribool.False, span) to triboolLit(Tribool.False, span),
                                    Pattern.Wildcard(span) to triboolLit(Tribool.Unknown, span),
                                ),
                                span,
                            ),
                            Pattern.TriboolLit(Tribool.Unknown, span) to triboolLit(Tribool.Unknown, span),
                        ),
                        span,
                    ),
                ),
                span,
            )
        }
        return CoreBlockExpr(
            CoreBlock(listOf(bind, CoreExprStmt(body, span)), span),
            SemaType.Tribool,
            span,
        )
    }

    /** 正在下降的具名函数的返回类型(裸 fail 的失败值加宽需要函数的错误类型)。 */
    private var currentReturnType: SemaType? = null

    /** 从 cast 目标类型取 Check 注入的 &[T, N] 界符号(剥冗余括号后 Ptr/Addr 包 Array)。 */
    private fun dynBoundSymbolOf(target: TypeAst): Symbol? {
        var t: TypeAst = target
        while (t is ParenType) t = t.inner
        var arr: TypeAst? = when (t) {
            is PtrType -> t.inner
            is AddrType -> t.inner
            else -> null
        }
        while (arr is ParenType) arr = arr.inner
        return (arr as? ArrayType)?.dynBoundSymbol
    }

    /** 当前函数体内嵌套 lambda 的 (标签, 帧) 链，供 leave@label 解析外层目标。 */
    private val lambdaChain = ArrayDeque<Pair<String?, CoreFrame.Lambda>>()

    /**
     * 循环帧 id 的重编号。Check 的循环 id 只在单个 Check 实例内唯一——预导入与用户
     * 程序各自由自己的实例编号，会撞号；而循环帧 id 在下降层是程序级的键（被跨 lambda
     * 指向的循环据此分配控制帧）。循环与指向它的 break/continue 必同属一个具名函数体，
     * 故按函数体把源级 id 映射为程序内唯一的新 id（进入每个具名函数时清空）。
     */
    private val loopIds = HashMap<Int, Int>()
    private var nextLoopId = 0

    /** 源级循环 id → Core 循环帧 id；负数表示 Check 未分配（不参与跨 lambda 跳转）。 */
    private fun loopFrame(source: Int): Int? = if (source < 0) null else loopIds.getOrPut(source) { nextLoopId++ }

    /**
     * lambda 内建调用(恒等通道)判定:callee 是内建 lambda 的符号引用且恰一实参。
     * Check 已收敛其实参为函数值类型;Desugar 透明展开为实参本身。
     */
    private fun isLambdaIdentityCall(expr: CallExpr): Boolean {
        val callee = expr.callee as? NameExpr ?: return false
        val sym = callee.symbol
        return sym is BuiltinSymbol && sym.name == "lambda" && expr.args.size == 1
    }

    /** run 内建调用(立即求值块通道)判定:恰一个尾随 lambda 实参。
     *  Check 已把体按普通块检查;Desugar 重组 body+tailExpr 为块发 CoreBlockExpr。 */
    private fun isRunCall(expr: CallExpr): Boolean {
        val callee = expr.callee as? NameExpr ?: return false
        val sym = callee.symbol
        return sym is BuiltinSymbol && sym.name == "run" && expr.args.size == 1 && expr.args[0] is LambdaExpr
    }

    fun lower(): CoreProgram {
        val functions = mutableListOf<CoreFunction>()
        // 常量声明合成为零参 def 函数(def.const.<符号名>:顶层 val 是声明名,静态成员是
        // <owner>.<成员>):编译期求值走统一路径,引用点(CoreNameExpr.symbol 是
        // ConstSymbol)由 CoreEval 解释替换。
        for (d in program.decls.filterIsInstance<ConstDecl>()) {
            val frameId = nextFrameId++
            val frame = CoreFrame.Function(frameId)
            val sema = d.semaType ?: SemaType.Error
            functions += CoreFunction(
                name = "def.const.${d.constName}",
                color = Color.Def,
                params = emptyList(),
                retType = sema,
                body = CoreBlock(
                    listOf(CoreExitStmt(frame, ExitEffect.Success, expr(d.value as StandardExpr, frame, null), d.span)),
                    d.span,
                ),
                frameId = frameId,
            )
        }
        functions += program.decls.filterIsInstance<FunDecl>().map { decl ->
            loopIds.clear()
            currentReturnType = decl.semaReturnType ?: SemaType.Unit
            val frameId = nextFrameId++
            val frame = CoreFrame.Function(frameId)
            val sourceParams = decl.params.zip(decl.semaParams ?: List(decl.params.size) { SemaType.Unit })
                .map { (p, sema) -> CoreParam(p.name, sema, p.kind) }
            // 参数逃逸标记(ffi 签名注解):与 sourceParams 对齐,mark 擦除后
            // 随 params 过滤(与 params 的 filterNot 同谓词)。
            val paramEscapes = decl.params.map { p ->
                p.annotations.firstOrNull { it.name in ESCAPE_MARKERS }?.name
            }
            // 参数权限注解(ffi 指针权限,阶段 2):与 sourceParams 对齐,mark 擦除
            // 后随 params 过滤。readable/writable/notAlias 见 docs/pointer-safety.md §3.2。
            val paramPermissions = decl.params.map { p ->
                p.annotations.filter { it.name in PERMISSION_MARKERS }.map { it.name }.toSet()
            }
            // env 依赖追加为隐式 inout 参数(inout ABI:调用方传槽地址,返回时提交——
            // 嵌套调用的更新经逐级提交对调用方后续代码可见)。sourceParams 同步
            // 追加,保 projectRuntimeArguments 的三方对齐;调用点的隐式实参由
            // Check 回填在 CallExpr.envArgs。
            val envParams = decl.envDeps.map {
                CoreParam(it.slotName, it.sema ?: SemaType.Struct(it.typeName), BindKind.Inout)
            }
            CoreFunction(
                genericParams = decl.genericParams,
                genericConstraints = decl.genericParamConstraints.keys,
                // 契约实现:表面名按接收者类型修饰(Check 的调用点重写同规则)。
                // prelude 直连函数:Core/Low 内部名与源名分裂(用户同名声明不撞名)。
                name = when {
                    decl.runtimePath != null -> lumos.builtin.BuiltinPrelude.coreFunName(decl.name)
                    decl.name.contains('.') -> lumos.sema.implMangledName(
                        decl.name, decl.implOwnerType ?: decl.semaParams?.firstOrNull() ?: SemaType.Unit
                    )

                    else -> decl.name
                },
                color = decl.color,
                // mark 参数编译期擦除，不进 Core（Check 注入的 sema 签名按位对齐）。
                params = sourceParams.filterNot { it.type is SemaType.Mark } + envParams,
                sourceParams = sourceParams + envParams,
                retType = decl.semaReturnType,
                immediate = decl.returnType.unwrapped is OrType,
                body = block(decl.body, frame, null),
                frameId = frameId,
                inlinePolicy = if (decl.annotations.any { it.name == "inline" }) {
                    InlinePolicy.ForceInline
                } else {
                    InlinePolicy.Normal
                },
                isFfi = decl.isFfi,
                externName = decl.externName,
                jvmBinding = decl.jvmBinding,
                paramEscapes = paramEscapes.filterIndexed { i, _ -> sourceParams[i].type !is SemaType.Mark },
                paramPermissions = paramPermissions.filterIndexed { i, _ -> sourceParams[i].type !is SemaType.Mark },
                retEscape = decl.retAnnotations.firstOrNull { it.name in ESCAPE_MARKERS }?.name,
                isVariadic = decl.isFfi && decl.variadic != VariadicSpec.None,
                isRuntime = decl.isRuntime,
                memLocal = decl.memLocal,
                memStack = decl.memStack,
                memRegion = decl.memRegion,
                envDeps = decl.envDeps,
                checkedArithmetic = decl.annotations.any { it.name == "checked" },
                // @requires/@ensures 契约:在函数帧内下降(参数与 result 可见),
                // 形态与体表达式同一套;ensures 里的 result 名字原样保留,
                // CheckedArithmetic 在出口/调用点按名字替换。
                requires = decl.semaRequires.map { expr(it, frame, null) },
                ensures = decl.semaEnsures.map { expr(it, frame, null) },
            )
        }
        return CoreProgram(
            decls = program.decls.filterNot { it is FunDecl || it is ConstDecl },
            functions = functions,
            // ffi val 导出常量登记(顶层 val 与静态成员同一条管线):init 由 CoreEval 求值
            // 回填(链接期档为原体)。name 是常量符号名(对账键);外部符号名取 @symbol
            // 覆盖名,否则顶层 val 用声明名(null 即声明名)、静态成员用成员名。
            exportedConsts = program.decls.filterIsInstance<ConstDecl>()
                .filter { it.isFfi }
                .map {
                    ExportedConst(
                        it.constName, it.semaType ?: SemaType.Error,
                        it.externName ?: (it as? StaticValDecl)?.name, it.section, it.span,
                        linked = it.linked,
                    )
                },
            // 链接期常量(internal 全局,引用点 load):init 由 CoreEval 回填原体。
            linkedConsts = program.decls.filterIsInstance<ConstDecl>()
                .filter { it.linked && !it.isFfi }
                .map { LinkedConst(it.constName, it.semaType ?: SemaType.Error, it.span) },
            flat = flat,
            flatVariants = flatVariants,
        )
    }

    private fun block(block: Block, functionFrame: CoreFrame.Function, lambdaFrame: CoreFrame.Lambda?): CoreBlock =
        CoreBlock(block.stmts.flatMap { stmt(it, functionFrame, lambdaFrame) }, block.span)

    /**
     * 值块的语句(块值取自末尾的表达式语句)。末尾是值位 if 时(`run { if c { a } else { b } }`、
     * `or` 右侧块、match 臂结果块、if 的两个臂……)这一句须按表达式下降(CoreIfExpr——
     * LowerIf 用临时接各臂的值);按语句位下降(CoreMultiBranch)没有值语义,各臂的值无人
     * 接,块值丢失(此前 `return run { if c { a } else { b } }` 一律拿到零值)。Unit 与发散
     * (全臂跳转)的 if 没有值,仍走语句位。
     */
    private fun valueBlock(b: Block, functionFrame: CoreFrame.Function, lambdaFrame: CoreFrame.Lambda?): CoreBlock {
        val last = b.stmts.lastOrNull()
        val tail = (last as? ExprStmt)?.expr as? IfExpr
        if (tail != null && tail.type != SemaType.Unit && tail.type != SemaType.Never && tail.type != SemaType.Error) {
            return CoreBlock(
                b.stmts.dropLast(1).flatMap { stmt(it, functionFrame, lambdaFrame) } +
                    CoreExprStmt(expr(tail, functionFrame, lambdaFrame), last.span),
                b.span,
            )
        }
        return block(b, functionFrame, lambdaFrame)
    }

    private fun stmt(
        stmt: Stmt,
        functionFrame: CoreFrame.Function,
        lambdaFrame: CoreFrame.Lambda?,
    ): List<CoreStmt> = when (stmt) {
        is BindStmt -> if (stmt.names != null) {
            // 元组解构:绑定元组本体,再按位模式递归展开(名字绑定/通配跳过/嵌套元组深入)。
            // tupleOf 由 Check 回填;缺失是内部不变量破坏,点名而非裸 NPE。
            val tupName = stmt.tupleOf
                ?: throw InternalCompilerError("Desugar", "tuple-type-backfill", stmt.span, "元组解构缺少元组类型(Check 未回填)")
            val elems = lumos.sema.Tuples.elements(tupName) ?: emptyList()
            val tupBind = CoreBindStmt(
                BindKind.Val, stmt.name,
                expr(stmt.value, functionFrame, lambdaFrame),
                stmt.span,
            )
            val tupRef = CoreNameExpr(
                stmt.name,
                lumos.ast.LocalSymbol(stmt.name, SemaType.Struct(tupName), BindKind.Val),
                SemaType.Struct(tupName),
                false,
                stmt.span,
            )
            val fieldBinds = stmt.names.flatMapIndexed { i, pos ->
                val fieldName = lumos.sema.Tuples.fields(tupName)?.getOrElse(i) { null }?.label ?: "v${i + 1}"
                destructureBinds(pos, CoreFieldExpr(tupRef, fieldName, elems.getOrElse(i) { SemaType.Error }, stmt.span), elems.getOrElse(i) { SemaType.Error })
            }
            listOf(tupBind) + fieldBinds
        } else {
            listOf(
                CoreBindStmt(
                    if (stmt.effectivelyVal) BindKind.Val else stmt.kind,
                    stmt.name,
                    expr(stmt.value, functionFrame, lambdaFrame),
                    stmt.span,
                    provenRange = stmt.valueRange,
                )
            )
        }

        is AssignStmt -> if (stmt.target is TupleLValue) {
            // 并行赋值:RHS 求值一次进临时元组,逐位从临时读出写目标(交换正确)。
            val tup = stmt.target
            val vt = stmt.value.type as? SemaType.Struct
                ?: throw InternalCompilerError("Desugar", "tuple-type-backfill", stmt.span, "并行赋值的 RHS 类型不是元组 struct(Check 未回填)")
            val elems = lumos.sema.Tuples.elements(vt.name) ?: emptyList()
            val tmpName = "<par@${stmt.span}>"
            val tmpBind = CoreBindStmt(
                BindKind.Val, tmpName,
                expr(stmt.value, functionFrame, lambdaFrame),
                stmt.span,
            )
            val writes = tup.targets.mapIndexed { i, t ->
                val fieldName = lumos.sema.Tuples.fields(vt.name)?.getOrElse(i) { null }?.label ?: "v${i + 1}"
                CoreAssignStmt(
                    lvalue(t, functionFrame, lambdaFrame),
                    CoreFieldExpr(
                        CoreNameExpr(
                            tmpName,
                            lumos.ast.LocalSymbol(tmpName, SemaType.Struct(vt.name), BindKind.Val),
                            SemaType.Struct(vt.name),
                            false,
                            stmt.span,
                        ),
                        fieldName,
                        elems.getOrElse(i) { SemaType.Error },
                        stmt.span,
                    ),
                    stmt.span,
                )
            }
            listOf(tmpBind) + writes
        } else if (stmt.readModifyWrite) {
            // 盒内值元素续写(路线 A,读改写下降):box[].x = e(或 box[].arr[0] = e)
            // 降为 val t = box[]; t.x = e; box[] = t——语义与整槽替换同构(COW 单引用
            // 优化保证零额外拷贝)。Check 已判定并置位 readModifyWrite。
            val root = derefRootOf(stmt.target)!!
            val boxExpr = root.expr
            val mutElem = (boxExpr.type as? SemaType.Mut)?.elem ?: SemaType.Error
            val tmp = "<rw@${stmt.span}>"
            val tmpSym = lumos.ast.LocalSymbol(tmp, mutElem, BindKind.Val)
            val tmpLv = NameLValue(tmp, stmt.span).also { it.symbol = tmpSym }
            val boxCore = CoreDerefExpr(expr(boxExpr, functionFrame, lambdaFrame), mutElem, stmt.span)
            listOf(
                CoreBindStmt(
                    BindKind.Val, tmp,
                    boxCore,
                    stmt.span,
                ),
                CoreAssignStmt(
                    lvalue(replaceRootReceiver(stmt.target, tmpLv), functionFrame, lambdaFrame),
                    expr(stmt.value, functionFrame, lambdaFrame),
                    stmt.span,
                    provenRange = stmt.valueRange,
                ),
                CoreAssignStmt(
                    CoreDerefLValue(expr(boxExpr, functionFrame, lambdaFrame), stmt.span),
                    CoreNameExpr(tmp, tmpSym, mutElem, false, stmt.span),
                    stmt.span,
                ),
            )
        } else {
            listOf(CoreAssignStmt(
                lvalue(stmt.target, functionFrame, lambdaFrame),
                expr(stmt.value, functionFrame, lambdaFrame),
                stmt.span,
                provenRange = stmt.valueRange,
            ))
        }

        is AssertStmt -> {
            // assert 展开:条件真跳过,否则 trap。CheckedArithmetic 的发散感知
            // 分支合并让条件事实保留给后续代码(循环体顶部断言即循环不变量)。
            val cond = expr(stmt.cond, functionFrame, lambdaFrame)
            listOf(
                CoreMultiBranch(
                    branches = listOf(CoreBranch(cond, CoreBlock(emptyList(), stmt.span), stmt.span)),
                    elseBlock = CoreBlock(
                        listOf(CoreExprStmt(CoreTrapExpr("assertion failed", stmt.span), stmt.span)),
                        stmt.span,
                    ),
                    span = stmt.span,
                ),
            )
        }

        is ExprStmt -> when (val inner = stmt.expr) {
            // 控制流单形态的语句位:解包降为 Core 语句节点(无值语义);
            // 跳转表达式(块尾/独立语句)同通道——表达式中间的跳转被
            // Check 点名,不可达 Desugar。
            is ReturnExpr -> listOf(CoreExitStmt(
                target = functionFrame,
                effect = ExitEffect.Success,
                value = inner.value?.let { expr(it, functionFrame, lambdaFrame) },
                span = inner.span,
            ))

            is LeaveExpr -> {
                val target = if (inner.label == null) {
                    lambdaFrame ?: error("Desugar: leave 只允许出现在 lambda 内")
                } else {
                    lambdaChain.lastOrNull { it.first == inner.label }?.second
                        ?: error("Desugar: 未知 lambda 标签 ${inner.label}")
                }
                listOf(CoreExitStmt(
                    target = target,
                    effect = ExitEffect.Success,
                    value = inner.value?.let { expr(it, functionFrame, lambdaFrame) },
                    span = inner.span,
                ))
            }

            // 跨 lambda 的 break/continue:带循环帧目标的退出语句(控制帧通道,LowerNonLocal);
            // 局部的仍是结构化跳转(下降层按活动循环定位)。
            is BreakExpr -> if (inner.crossesLambda) {
                listOf(
                    CoreExitStmt(
                        CoreFrame.Loop(loopFrame(inner.targetLoopId) ?: error("去糖: 跨 lambda 的 break 没有目标循环帧 id（Check 应先解析）")),
                        ExitEffect.Break,
                        null,
                        inner.span,
                    ),
                )
            } else {
                listOf(CoreBreakStmt(inner.span, label = inner.label))
            }
            is ContinueExpr -> if (inner.crossesLambda) {
                listOf(
                    CoreExitStmt(
                        CoreFrame.Loop(loopFrame(inner.targetLoopId) ?: error("去糖: 跨 lambda 的 continue 没有目标循环帧 id（Check 应先解析）")),
                        ExitEffect.Continue,
                        null,
                        inner.span,
                    ),
                )
            } else {
                listOf(CoreContinueStmt(inner.span, label = inner.label))
            }
            is IfExpr -> listOf(CoreMultiBranch(
                listOf(
                    CoreBranch(
                        expr(inner.cond, functionFrame, lambdaFrame),
                        block(inner.thenBlock, functionFrame, lambdaFrame),
                        inner.span,
                    ),
                ),
                inner.elseBlock?.let { block(it, functionFrame, lambdaFrame) },
                inner.span,
            ))

            is WhileExpr -> {
                // 循环不变量(专用语法:while cond invariant(cond) { body })下降为
                // 循环体顶部的 assert,CheckedArithmetic 把其事实 narrow 进循环体环境;
                // invariant 字段同时保留条件本身,供归纳验证(入口保持 + 体执行保持)。
                val bodyStmts = inner.body.stmts.toMutableList()
                if (inner.invariant != null) {
                    bodyStmts.add(0, AssertStmt(inner.invariant!!, inner.invariant.span))
                }
                val newBody = Block(bodyStmts, inner.body.span)
                listOf(CoreWhileStmt(
                    expr(inner.cond, functionFrame, lambdaFrame),
                    block(newBody, functionFrame, lambdaFrame),
                    inner.span,
                    label = inner.label,
                    loopId = loopFrame(inner.loopId),
                    invariant = inner.invariant?.let { expr(it, functionFrame, lambdaFrame) },
                ))
            }

            is ForExpr -> listOf(CoreForStmt(
                inner.name,
                expr(inner.start, functionFrame, lambdaFrame),
                inner.end?.let { expr(it, functionFrame, lambdaFrame) },
                block(inner.body, functionFrame, lambdaFrame),
                inner.span,
                label = inner.label,
                loopId = loopFrame(inner.loopId),
                startRange = inner.startRange,
                endRange = inner.endRange,
            ))

            else -> listOf(CoreExprStmt(expr(inner, functionFrame, lambdaFrame), stmt.span))
        }
        is UnsupportedStmt -> error("去糖遇到未实现语句: ${stmt.reason}")
        is DeclStmt -> error("Desugar: 块内函数已被 Check 点名,不进入下降")
    }

    /** 解构位模式展开:名字绑定(owned 随元素型)、通配丢弃、嵌套元组递归深入。 */
    private fun destructureBinds(pat: Pattern, value: CoreExpr, ty: SemaType): List<CoreStmt> = when (pat) {
        is Pattern.Wildcard -> emptyList()
        is Pattern.Name -> listOf(
            CoreBindStmt(BindKind.Val, pat.name, value, pat.span, owned = ty.isObjType),
        )

        is Pattern.Tuple -> {
            val elems = (ty as? SemaType.Struct)?.name?.let { lumos.sema.Tuples.elements(it) } ?: emptyList()
            pat.elements.flatMapIndexed { i, sub ->
                destructureBinds(sub, CoreFieldExpr(value, "v${i + 1}", elems.getOrElse(i) { SemaType.Error }, sub.span), elems.getOrElse(i) { SemaType.Error })
            }
        }

        else -> error("Desugar: 解构位不支持 ${pat::class.simpleName}")
    }

    private fun lvalue(
        lvalue: LValue,
        functionFrame: CoreFrame.Function,
        lambdaFrame: CoreFrame.Lambda?,
    ): CoreLValue = when (lvalue) {
        is NameLValue -> CoreNameLValue(lvalue.name, lvalue.symbol, lvalue.span)
        is TupleLValue -> error("Desugar: 并行赋值目标已在上方展开")
        is FieldLValue -> CoreFieldLValue(
            this.lvalue(lvalue.receiver, functionFrame, lambdaFrame),
            lvalue.field,
            lvalue.span,
        )

        is IndexLValue -> CoreIndexLValue(
            this.lvalue(lvalue.receiver, functionFrame, lambdaFrame),
            expr(lvalue.index, functionFrame, lambdaFrame),
            lvalue.span,
            indexRange = lvalue.indexRange,
        )

        is DerefLValue -> CoreDerefLValue(expr(lvalue.expr, functionFrame, lambdaFrame), lvalue.span)
    }

    /** 目标链的根 DerefLValue(链上最深处的解引用);非解引用根返回 null。 */
    private fun derefRootOf(lv: LValue): DerefLValue? = when (lv) {
        is DerefLValue -> lv
        is FieldLValue -> derefRootOf(lv.receiver)
        is IndexLValue -> derefRootOf(lv.receiver)
        else -> null
    }

    /** 把目标链的根接收者替换为 [replacement](读改写下降的临时绑定)。 */
    private fun replaceRootReceiver(lv: LValue, replacement: LValue): LValue = when (lv) {
        is NameLValue -> lv
        is TupleLValue -> lv
        is DerefLValue -> replacement // 根解引用替换为临时名绑定
        is FieldLValue -> FieldLValue(replaceRootReceiver(lv.receiver, replacement), lv.field, lv.span)
        is IndexLValue -> IndexLValue(replaceRootReceiver(lv.receiver, replacement), lv.index, lv.span)
    }

    /**
     * 表达式下降入口:联合的隐式加宽在此合成(节点带 Check 的加宽标记)。
     * 节点自身按成员类型下降(Check 把节点类型定在了使用处的联合上,下降期间临时换回),
     * 外面包一层构造器调用——与显式 `some(v)` 同形状,Core 各 pass 按变体构造识别。
     */
    private fun expr(
        expr: StandardExpr,
        functionFrame: CoreFrame.Function,
        lambdaFrame: CoreFrame.Lambda?,
    ): CoreExpr {
        if (expr is BlockExpr && expr.orFilter != null) return lowerOrFilter(expr, functionFrame, lambdaFrame)
        val member = expr.widen
        val subUnion = expr.widenUnion
        val errWiden = expr.widenOr
        if (member == null && subUnion == null && errWiden == null) return exprCore(expr, functionFrame, lambdaFrame)
        val ownType = member?.payload ?: subUnion?.first ?: errWiden!!.first
        val useSiteType = expr.type
        expr.type = ownType
        val core = try {
            exprCore(expr, functionFrame, lambdaFrame)
        } finally {
            expr.type = useSiteType
        }
        return when {
            member != null -> unionCtor(member, core, expr.span)
            subUnion != null -> widenUnion(core, subUnion.first, subUnion.second, expr.span)
            else -> widenOrResult(core, errWiden!!.first, errWiden.second, expr.span)
        }
    }

    /**
     * 子联合 → 超联合:按源联合的成员逐个重标记(下降成 match,与手写等价)。
     * 全部成员都是目标联合的成员(Check 已保证)。
     */
    private fun widenUnion(value: CoreExpr, from: SemaType.Variant, to: SemaType.Variant, span: Span): CoreExpr {
        val tmp = "<widen-union@$span>"
        val binder = "<widen-member@$span>"
        fun ref(name: String, ty: SemaType) = CoreNameExpr(name, LocalSymbol(name, ty, BindKind.Val), ty, span = span)
        val arms = Unions.members(from.name)!!.map { m ->
            val fromMember = unionMemberSymbol(from, m) ?: error("Desugar: 联合 ${from.name} 缺少成员 $m")
            val toMember = unionMemberSymbol(to, m) ?: error("Desugar: 联合 ${to.name} 缺少成员 $m")
            val pattern = Pattern.Name(fromMember.name, Pattern.Name(binder, null, span), span)
                .also { it.resolvedVariant = fromMember }
            CoreMatchArm(pattern, unionCtor(toMember, ref(binder, m), span), span)
        }
        val match = CoreMatchExpr(ref(tmp, from), arms, to, span, exhaustive = true)
        // 尾表达式语句 = 块值(与 valueBlock 同形)。
        return CoreBlockExpr(
            CoreBlock(listOf(CoreBindStmt(BindKind.Val, tmp, value, span), CoreExprStmt(match, span)), span),
            to,
            span,
        )
    }

    private fun unionCtor(member: VariantSymbol, value: CoreExpr, span: Span): CoreExpr = CoreCallExpr(
        CoreNameExpr(member.name, member, SemaType.Variant(member.variantTypeName), span = span),
        listOf(value),
        SemaType.Variant(member.variantTypeName),
        span,
    )

    /**
     * 这一环的错误值在下降层的绑定名(与 Check.handlerBinding 一致):环是带参块时是参数名(过滤块
     * 用内部名——块自己的 match 按成员绑定参数),否则是隐式的 e。
     */
    private fun orErrBindName(link: StandardExpr): String {
        val u = unwrapGroup(link)
        if (u is BlockExpr && u.block.params.isNotEmpty()) {
            return u.orFilter?.errRef ?: (u.block.params.singleOrNull()?.first ?: "e")
        }
        return "e"
    }

    /**
     * or 处理链的下降:逐环发 CoreCatchExpr(LowerCatch 不动)。第 j 环的 catch 以「到此为止的链值」
     * 为左侧,右侧是本环的值;本环未收束(值是 T or E')时,右侧是以本环的值为左侧的下一环 catch。
     * 从最后一环向前折叠;链收束后的死尾巴(Check 标记)不下降。
     */
    private fun lowerOrChain(chain: OrChain, functionFrame: CoreFrame.Function, lambdaFrame: CoreFrame.Lambda?): CoreExpr {
        val live = chain.liveLinks
        val headOr = chain.head.type as? SemaType.Or
            ?: error("Desugar: or 链首不是 T or E(${chain.head.type})")
        val last = chain.links[live - 1].expr
        val lastFail = last as? FailExpr
        // 最后一环:值(收束),或裸 fail(重抛)。
        var right: CoreExpr? = null
        var rightTy: SemaType
        var bareFailTarget: CoreFrame? = null
        if (lastFail != null && lastFail.value == null) {
            rightTy = chain.type
            bareFailTarget = if (lastFail.label == null) {
                functionFrame
            } else {
                lambdaChain.lastOrNull { it.first == lastFail.label }?.second
                    ?: error("Desugar: 未知 fail 标签 ${lastFail.label}")
            }
        } else {
            right = expr(last, functionFrame, lambdaFrame)
            rightTy = chain.type
        }
        // 倒数第二环向前:这些环都未收束(值是 T or E'),它们的值是下一环 catch 的左侧。
        for (k in live - 2 downTo 0) {
            val link = chain.links[k]
            val value = expr(link.expr, functionFrame, lambdaFrame)
            val valueOr = link.expr.type as? SemaType.Or
                ?: error("Desugar: or 链中间的环收束后仍有后续环(下降不变量破坏)")
            right = lowerCatchStage(
                left = value, leftOr = valueOr, right = right!!, rightTy = rightTy,
                bareFail = false, failTarget = null,
                errBind = orErrBindName(chain.links[k + 1].expr), span = chain.links[k + 1].span,
                functionFrame = functionFrame,
            )
            bareFailTarget = null
        }
        // 链首那一环:右侧(第一环的值,或以第一环的值为左侧的下一环 catch)在第一环的错误值作用域里求值。
        return lowerCatchStage(
            left = expr(chain.head, functionFrame, lambdaFrame), leftOr = headOr,
            right = right, rightTy = rightTy,
            bareFail = bareFailTarget != null, failTarget = bareFailTarget,
            errBind = orErrBindName(chain.links[0].expr), span = chain.links[0].span,
            functionFrame = functionFrame,
        )
    }

    /**
     * 一环 catch 的下降:左侧(到此为止的链值)失败时在错误值的作用域里求值右侧,结果类型就是
     * 右侧的类型。两侧错误类型相同时同型透传;左侧的错误是右侧错误的一部分(链站等引入新错误)时,
     * 左侧先加宽到右侧类型;其余(收窄、或不相关)交给 LowerCatch 的错误侧变化形态——成功臂把载荷
     * 重包成结果类型。
     */
    private fun lowerCatchStage(
        left: CoreExpr,
        leftOr: SemaType.Or,
        right: CoreExpr?,
        rightTy: SemaType,
        bareFail: Boolean,
        failTarget: CoreFrame?,
        errBind: String,
        span: Span,
        functionFrame: CoreFrame.Function,
    ): CoreExpr {
        if (bareFail) {
            return widenBareFail(left, leftOr, rightTy, span, failTarget ?: functionFrame)
        }
        val r = right!!
        // 未收束的一环:值是 T or E'(成功类型与链一致)。收束环的值就是成功类型 T——T 本身可以是
        // Result/unit 等,所以按「成功类型是否一致」区分,不能只看是不是 T or E。
        val rightOr = (rightTy as? SemaType.Or)?.takeIf { it.ok == leftOr.ok }
            ?: return CoreCatchExpr(left, r, rightTy, span, errBind = errBind)
        if (rightOr == leftOr) return CoreCatchExpr(left, r, rightOr, span, errBind = errBind)
        if (errSubset(leftOr.err, rightOr.err)) {
            return CoreCatchExpr(widenOrResult(left, leftOr, rightOr, span), r, rightOr, span, errBind = errBind)
        }
        return CoreCatchExpr(left, r, rightOr, span, errBind = errBind)
    }

    private fun coreRef(name: String, ty: SemaType, span: Span) =
        CoreNameExpr(name, LocalSymbol(name, ty, BindKind.Val), ty, span = span)

    /**
     * 过滤处理块 `a or { *e: E1 -> … } or …`:只处理标注的错误类型,其余重抛给右边的下一环。
     * 下降成对当前错误值的 match:命中成员 → ok(块体,块内参数绑定到该成员);其余 → err(错误值
     * 收窄到剩余错误类型)。块类型 成功类型 or 剩余错误 由 Check 回填([lumos.sema.OrFilter])。
     */
    private fun lowerOrFilter(block: BlockExpr, functionFrame: CoreFrame.Function, lambdaFrame: CoreFrame.Lambda?): CoreExpr {
        val info = block.orFilter!!
        val resTy = block.type as? SemaType.Or ?: error("Desugar: 过滤处理块的类型不是 T or 剩余错误(${block.type})")
        val input = info.inputErr as? SemaType.Variant
            ?: error("Desugar: 过滤处理块的输入错误类型不是联合(${info.inputErr})")
        val span = block.span
        val paramName = block.block.params.single().first
        // 标注是子联合时,参数的类型是该联合(Check 解析标注时已按规范名登记)。
        val annotUnion = if (info.covered.size > 1) {
            SemaType.Variant(info.covered.map { TypeDisplay.type(it) }.sorted().joinToString(" | ", "(", ")"))
        } else {
            null
        }
        // 块体按成功类型下降(节点类型是使用处的 T or 剩余错误)。
        val useSiteType = block.type
        block.type = resTy.ok
        val body = try {
            exprCore(block, functionFrame, lambdaFrame)
        } finally {
            block.type = useSiteType
        }
        val bodyStmts = (body as CoreBlockExpr).block.stmts
        val tmp = "<or-filter@$span>"
        val arms = info.covered.map { m ->
            val member = unionMemberSymbol(input, m) ?: error("Desugar: 联合 ${input.name} 缺少成员 $m")
            val pattern = Pattern.Name(member.name, Pattern.Name(tmp, null, span), span)
                .also { it.resolvedVariant = member }
            // 参数绑定:标注是单个成员时直接绑该成员;标注是子联合时把成员值加宽成标注的联合。
            val bound = if (annotUnion != null) {
                val toMember = unionMemberSymbol(annotUnion, m) ?: error("Desugar: 联合 ${annotUnion.name} 缺少成员 $m")
                unionCtor(toMember, coreRef(tmp, m, span), span)
            } else {
                coreRef(tmp, m, span)
            }
            val okBody = CoreBlockExpr(
                CoreBlock(listOf(CoreBindStmt(BindKind.Val, paramName, bound, span)) + bodyStmts, span),
                resTy.ok,
                span,
            )
            CoreMatchArm(pattern, CoreResultExpr("Result", "ok", listOf(okBody), resTy, span), span)
        } + CoreMatchArm(
            Pattern.Wildcard(span),
            CoreResultExpr("Result", "err", listOf(convertErr(coreRef(info.errRef, input, span), input, resTy.err, span)), resTy, span),
            span,
        )
        return CoreMatchExpr(coreRef(info.errRef, input, span), arms, resTy, span, exhaustive = true)
    }

    /**
     * 错误值在错误类型间的转换(沿联合的包含关系,加宽与收窄通用):相同原样;单个成员 → 联合:
     * 构造成该成员;联合 → 联合/单个成员:按源联合的成员逐个重标记——成员在目标联合里就构造成
     * 目标成员,恰是目标的单个成员类型就取出,其余成员的分支在这条路径上不可达(Check 已保证
     * 运行时只会出现目标里的类型),给零值兜底。
     */
    private fun convertErr(value: CoreExpr, from: SemaType, to: SemaType, span: Span): CoreExpr {
        if (from == to) return value
        val toUnion = (to as? SemaType.Variant)?.takeIf { Unions.isUnionName(it.name) }
        val fromUnion = (from as? SemaType.Variant)?.takeIf { Unions.isUnionName(it.name) }
        if (fromUnion == null) {
            val member = toUnion?.let { unionMemberSymbol(it, from) }
                ?: error("Desugar: 错误值无法从 $from 转换到 $to")
            return unionCtor(member, value, span)
        }
        val tmp = "<or-member@$span>"
        val arms = Unions.members(fromUnion.name)!!.map { m ->
            val member = unionMemberSymbol(fromUnion, m) ?: error("Desugar: 联合 ${fromUnion.name} 缺少成员 $m")
            val pattern = Pattern.Name(member.name, Pattern.Name(tmp, null, span), span)
                .also { it.resolvedVariant = member }
            val out = when {
                toUnion != null -> unionMemberSymbol(toUnion, m)?.let { unionCtor(it, coreRef(tmp, m, span), span) }
                m == to -> coreRef(tmp, m, span)
                else -> null
            } ?: CoreZeroExpr(to, span)
            CoreMatchArm(pattern, out, span)
        }
        val match = CoreMatchExpr(coreRef(tmp, from, span), arms, to, span, exhaustive = true)
        return CoreBlockExpr(
            CoreBlock(listOf(CoreBindStmt(BindKind.Val, tmp, value, span), CoreExprStmt(match, span)), span),
            to,
            span,
        )
    }

    /** 错误类型的子集关系(与 Check.errWidensTo 同律):相同、成员、或子联合。 */
    private fun errSubset(inner: SemaType, outer: SemaType): Boolean {
        if (inner == outer) return true
        val outerUnion = outer as? SemaType.Variant ?: return false
        if (!Unions.isUnionName(outerUnion.name)) return false
        val innerMembers = if (inner is SemaType.Variant && Unions.isUnionName(inner.name)) Unions.members(inner.name)!! else listOf(inner)
        return innerMembers.all { unionMemberSymbol(outerUnion, it) != null }
    }

    /** 联合成员的权威符号(Check 登记在 program.typeSymbols)。 */
    private fun unionMemberSymbol(union: SemaType.Variant, member: SemaType): VariantSymbol? =
        (program.typeSymbols[union.name] as? VariantTypeSymbol)?.variants?.firstOrNull { it.payload == member }

    /**
     * 裸 fail 形态的 catch(or fail / 自动传播):函数的 E 是包含左侧 E 的联合时,重抛的失败值
     * 要加宽——Check 没有值节点可标记,这里改写成与手写 `x or fail <成员>(e)` 相同的显式形态
     * (绑定 e,右侧 fail 带构造值);否则维持裸形态。
     */
    private fun widenBareFail(
        left: CoreExpr,
        leftOr: SemaType.Or,
        resultType: SemaType,
        span: Span,
        target: CoreFrame,
    ): CoreExpr {
        val funErr = (currentReturnType as? SemaType.Or)?.err as? SemaType.Variant
        if (funErr == null || !Unions.isUnionName(funErr.name) || funErr == leftOr.err) {
            return CoreCatchExpr(
                left,
                CoreFailExpr(value = null, target = target, type = resultType, span = span),
                resultType,
                span,
            )
        }
        // 重抛的失败值 e 加宽成联合成员;e 本身是子联合时按成员重标记。
        val e = CoreNameExpr("e", LocalSymbol("e", leftOr.err, BindKind.Val), leftOr.err, span = span)
        val member = unionMemberSymbol(funErr, leftOr.err)
        val subUnion = (leftOr.err as? SemaType.Variant)?.takeIf { Unions.isUnionName(it.name) }
        val wrapped = when {
            member != null -> unionCtor(member, e, span)
            subUnion != null -> widenUnion(e, subUnion, funErr, span)
            else -> return CoreCatchExpr(
                left,
                CoreFailExpr(value = null, target = target, type = resultType, span = span),
                resultType,
                span,
            )
        }
        return CoreCatchExpr(
            left,
            CoreFailExpr(value = wrapped, target = target, type = SemaType.Never, span = span),
            resultType,
            span,
            errBind = "e",
        )
    }

    /**
     * 错误侧的类型调整(Or → Or,成功类型相同):`T or E1` 的值作为 `T or E2` 使用(E2 是 E1 的超联合
     * 或子集)——ok 原样重包,err 侧的载荷经 [convertErr] 重标记。下降成对 Result 的 match(与手写
     * 等价),全走既有通道。
     */
    private fun widenOrResult(value: CoreExpr, from: SemaType.Or, to: SemaType.Or, span: Span): CoreExpr {
        if (from == to) return value
        if (from.ok != to.ok) error("Desugar: 错误侧类型调整要求成功类型相同($from → $to)")
        val tmp = "<widen-or@$span>"
        val ok = "<widen-ok@$span>"
        val err = "<widen-err@$span>"
        val arms = listOf(
            CoreMatchArm(
                Pattern.Result("Result", "ok", Pattern.Name(ok, null, span), span),
                CoreResultExpr("Result", "ok", listOf(coreRef(ok, from.ok, span)), to, span),
                span,
            ),
            CoreMatchArm(
                Pattern.Result("Result", "err", Pattern.Name(err, null, span), span),
                CoreResultExpr(
                    "Result", "err",
                    listOf(convertErr(coreRef(err, from.err, span), from.err, to.err, span)),
                    to, span,
                ),
                span,
            ),
        )
        val match = CoreMatchExpr(coreRef(tmp, from, span), arms, to, span, exhaustive = true)
        // 尾表达式语句 = 块值(与 valueBlock 同形)。
        return CoreBlockExpr(
            CoreBlock(listOf(CoreBindStmt(BindKind.Val, tmp, value, span), CoreExprStmt(match, span)), span),
            to,
            span,
        )
    }

    /** 选择子 → 候选下标 i32:bool true→0/false→1;tribool true→0/false→1/unknown→2;variant/enum 按 tag。 */
    private fun selectorIndexCore(sel: CoreExpr, selTy: SemaType, span: Span): CoreExpr = when (selTy) {
        SemaType.Bool -> CoreIfExpr(
            sel,
            i32Block(0, span),
            i32Block(1, span),
            SemaType.I32,
            span,
        )

        SemaType.Tribool -> CoreMatchExpr(
            sel,
            listOf(
                CoreMatchArm(Pattern.TriboolLit(Tribool.True, span), i32Const(0, span), span),
                CoreMatchArm(Pattern.TriboolLit(Tribool.False, span), i32Const(1, span), span),
                CoreMatchArm(Pattern.TriboolLit(Tribool.Unknown, span), i32Const(2, span), span),
            ),
            SemaType.I32,
            span,
            exhaustive = true,
        )

        is SemaType.Variant -> if (sel.isAtomicAnf()) {
            CoreTagExpr(sel, SemaType.I32, span)
        } else {
            // tag 读取要求接收者原子(ANF 契约):逐车道选择子来自元组字段读,先绑临时。
            val tmp = selectTemp("tag")
            val bind = CoreBindStmt(BindKind.Val, tmp, sel, span)
            val tag = CoreTagExpr(coreRef(tmp, selTy, span), SemaType.I32, span)
            CoreBlockExpr(CoreBlock(listOf(bind, CoreExprStmt(tag, span)), span), SemaType.I32, span)
        }

        else -> error("Desugar: ~> 选择子类型不支持 ${TypeDisplay.type(selTy)}")
    }

    /** 索引转 i32 下标:i32 直通;usize 超 i32 上限按越界 trap(与数组下标同语义)。 */
    private fun indexToI32Core(idx: CoreExpr, idxTy: SemaType, span: Span): CoreExpr = when (idxTy) {
        SemaType.I32 -> idx
        SemaType.USIZE -> {
            val tmp = selectTemp("idx")
            val bind = CoreBindStmt(BindKind.Val, tmp, idx, span)
            val tooBig = CoreBinaryExpr(
                BinOp.Gt,
                coreRef(tmp, SemaType.USIZE, span),
                CoreIntLit(BigInteger.valueOf(Int.MAX_VALUE.toLong()), null, SemaType.USIZE, span),
                SemaType.Bool,
                span,
            )
            val trap = CoreMultiBranch(
                listOf(
                    CoreBranch(
                        tooBig,
                        CoreBlock(listOf(CoreExprStmt(CoreTrapExpr("index out of bounds", span), span)), span),
                        span,
                    ),
                ),
                null,
                span,
            )
            val cast = CoreCastExpr(
                coreRef(tmp, SemaType.USIZE, span),
                ConversionKind.Canonicalizing,
                false,
                SemaType.I32,
                span,
            )
            CoreBlockExpr(CoreBlock(listOf(bind, trap, CoreExprStmt(cast, span)), span), SemaType.I32, span)
        }

        else -> error("Desugar: ~> 索引类型不支持 ${TypeDisplay.type(idxTy)}")
    }

    /** 同质元组数据视图按动态下标取值:逐候选匹配常量字段,越界落 trap。 */
    private fun tupleViewIndexCore(
        view: () -> CoreExpr,
        idx: CoreExpr,
        elemTy: SemaType,
        n: Int,
        span: Span,
    ): CoreExpr {
        val arms = (0 until n).map { k ->
            CoreMatchArm(
                Pattern.Int(BigInteger.valueOf(k.toLong()), span),
                CoreFieldExpr(view(), "v${k + 1}", elemTy, span),
                span,
            )
        } + CoreMatchArm(Pattern.Wildcard(span), CoreTrapExpr("index out of bounds", span), span)
        return CoreMatchExpr(idx, arms, elemTy, span, exhaustive = true)
    }

    /** 有限域选择要求动态候选数组长度等于域基数:运行期检查,不符 trap。 */
    private fun selectLengthCheck(arrRef: CoreExpr, arrTy: SemaType, expected: Int, span: Span): CoreStmt {
        val fnTy = SemaType.Fun(listOf(arrTy), SemaType.I32, Color.Fun)
        val callee = CoreNameExpr("len", BuiltinSymbol("len", fnTy), fnTy, move = false, span = span)
        val len = CoreCallExpr(callee, listOf(arrRef), SemaType.I32, span)
        val mismatch = CoreBinaryExpr(BinOp.Ne, len, i32Const(expected.toLong(), span), SemaType.Bool, span)
        return CoreMultiBranch(
            listOf(
                CoreBranch(
                    mismatch,
                    CoreBlock(listOf(CoreExprStmt(CoreTrapExpr("selection candidate length mismatch", span), span)), span),
                    span,
                ),
            ),
            null,
            span,
        )
    }

    /** 构造 `~>` 的元组结果:校验结果元数,逐车道装配。 */
    private fun tupleLaneResult(
        resultTy: SemaType,
        expectedSize: Int,
        what: String,
        span: Span,
        lane: (Int) -> Pair<String, CoreExpr>,
    ): CoreExpr {
        val resultName = (resultTy as? SemaType.Struct)?.name
            ?: error("Desugar: ~> $what 的结果不是元组($resultTy)")
        val resultElems = lumos.sema.Tuples.elements(resultName)
            ?: error("Desugar: ~> $what 的结果元组 $resultName 未登记")
        if (resultElems.size != expectedSize) {
            error("Desugar: ~> $what 的结果元数 ${resultElems.size} 与左侧 $expectedSize 不一致")
        }
        return CoreNewExpr(resultName, resultElems.indices.map(lane), resultTy, span)
    }

    /** `~>` 选择/聚合下降(Check 已定型;左侧选择子/索引、右侧有序数据视图):
     *  - 数组 gather(左侧索引数组)→ 合成 gather 内建调用(索引先求值、数据后求值,长度随索引);
     *  - 有限域选择 → 选择子映射为候选下标,逐车道取候选(数组下标或同质元组字段);
     *  - 索引 gather → 逐车道按索引取数据视图元素(数组下标或同质元组字段,越界 trap);
     *  - 选择子与数据视图各求值一次;有限域动态数组长度=域基数在运行期检查。 */
    private fun lowerSelect(
        expr: BinaryExpr,
        functionFrame: CoreFrame.Function,
        lambdaFrame: CoreFrame.Lambda?,
    ): CoreExpr {
        val span = expr.span
        val resultTy = expr.type
        val leftTy = expr.left.type
        val rightTy = expr.right.type
        val leftCore = expr(expr.left, functionFrame, lambdaFrame)
        val rightCore = expr(expr.right, functionFrame, lambdaFrame)

        if (leftTy is SemaType.Array) {
            val fnTy = SemaType.Fun(listOf(leftTy, rightTy), resultTy, Color.Fun)
            val callee = CoreNameExpr(
                "gather",
                BuiltinSymbol("gather", fnTy),
                fnTy,
                move = false,
                span = span,
            )
            return CoreCallExpr(callee, listOf(leftCore, rightCore), resultTy, span)
        }

        val pre = mutableListOf<CoreStmt>()
        val leftTmp = selectTemp("l")
        pre += CoreBindStmt(BindKind.Val, leftTmp, leftCore, span)
        val rightTmp = selectTemp("r")
        pre += CoreBindStmt(BindKind.Val, rightTmp, rightCore, span)
        fun leftRef(): CoreExpr = coreRef(leftTmp, leftTy, span)
        fun rightRef(): CoreExpr = coreRef(rightTmp, rightTy, span)

        val leftFields = (leftTy as? SemaType.Struct)?.let { lumos.sema.Tuples.fields(it.name) }
        if (leftFields != null && leftFields.any { it.label != null }) {
            error("Desugar: ~> 的左侧选择子/索引元组必须是匿名位置元组(${TypeDisplay.type(leftTy)})")
        }
        val leftElems = leftFields?.map { it.type }
        val view = selectViewInfo(rightTy)
        val domain = if (leftElems != null) tupleSelectDomain(leftElems) else selectDomainSize(leftTy)
        fun selectAt(idx: CoreExpr): CoreExpr =
            if (view.tupleName != null) {
                val tupleSize = view.size
                    ?: error("Desugar: ~> 的元组数据视图缺少长度(${TypeDisplay.type(rightTy)})")
                tupleViewIndexCore(::rightRef, idx, view.elem, tupleSize, span)
            } else {
                CoreIndexExpr(rightRef(), idx, view.elem, span)
            }

        val body: CoreExpr = if (domain != null) {
            if (view.tupleName == null && view.size == null) {
                pre += selectLengthCheck(rightRef(), rightTy, domain, span)
            }
            if (leftElems != null) {
                tupleLaneResult(resultTy, leftElems.size, "有限域元组选择", span) { i ->
                    val laneTy = leftElems[i]
                    val sel = CoreFieldExpr(leftRef(), "v${i + 1}", laneTy, span)
                    val idx = selectorIndexCore(sel, laneTy, span)
                    "v${i + 1}" to selectAt(idx)
                }
            } else {
                val idx = selectorIndexCore(leftRef(), leftTy, span)
                selectAt(idx)
            }
        } else {
            if (leftElems != null) {
                tupleLaneResult(resultTy, leftElems.size, "索引 gather", span) { i ->
                    val laneTy = leftElems[i]
                    val rawIdx = CoreFieldExpr(leftRef(), "v${i + 1}", laneTy, span)
                    val idx = indexToI32Core(rawIdx, laneTy, span)
                    "v${i + 1}" to selectAt(idx)
                }
            } else {
                val idx = indexToI32Core(leftRef(), leftTy, span)
                selectAt(idx)
            }
        }
        return CoreBlockExpr(CoreBlock(pre + CoreExprStmt(body, span), span), resultTy, span)
    }

    private fun exprCore(
        expr: StandardExpr,
        functionFrame: CoreFrame.Function,
        lambdaFrame: CoreFrame.Lambda?,
    ): CoreExpr = when (expr) {
        // 命名实参在 Check 绑定时已重写为位置形态;到达下降即编译器事故。
        is NamedArgExpr -> error("Desugar: 命名实参未被调用绑定(${expr.name})")
        // 跳转表达式的表达式位不可达:合法位置仅块尾/语句位(降为 Core
        // 语句节点),表达式中间被 Check 点名。
        is ReturnExpr, is LeaveExpr, is BreakExpr, is ContinueExpr ->
            error("Desugar: 跳转表达式出现在表达式位(Check 门控未拦下)——内部不变量破坏")

        is TupleExpr -> CoreNewExpr(
            expr.typeName ?: error("Desugar: 元组构造缺少合成名"),
            expr.elements.mapIndexed { i, e -> (e.label ?: "v${i + 1}") to expr(e.expr, functionFrame, lambdaFrame) },
            expr.type,
            expr.span,
        )

        is MapLit -> CoreMapLit(
            expr.entries.map { (k, v) ->
                expr(k, functionFrame, lambdaFrame) to expr(v, functionFrame, lambdaFrame)
            },
            expr.type,
            expr.span,
        )

        is MutNewExpr -> CoreMutNewExpr(expr(expr.value, functionFrame, lambdaFrame), expr.type, expr.span)
        is IntLit -> CoreIntLit(expr.value, expr.tag, expr.type, expr.span)
        is FloatLit -> CoreFloatLit(expr.value, expr.tag, expr.type, expr.span)
        is StringLit -> CoreStringLit(expr.value, expr.type, expr.span)
        is CharLit -> CoreCharLit(expr.value, expr.type, expr.span)
        is BoolLit -> if (expr.type == SemaType.Tribool) {
            CoreTriboolLit(Tribool.fromBool(expr.value), expr.type, expr.span)
        } else {
            CoreBoolLit(expr.value, expr.type, expr.span)
        }
        is TriboolLit -> CoreTriboolLit(expr.value, expr.type, expr.span)
        is GlobalPathExpr -> expr.replacement?.let { expr(it, functionFrame, lambdaFrame) }
            ?: error("Desugar: :: 路径表达式应已在 Check 重写(到达即 bug)")
        is BuiltinPathExpr -> expr.replacement?.let { expr(it, functionFrame, lambdaFrame) }
            ?: error("Desugar: %% 路径表达式应已在 Check 重写(到达即 bug)")

        is NameExpr -> CoreNameExpr(
            expr.name,
            expr.symbol,
            expr.type,
            span = expr.span,
        )

        is BinaryExpr -> if (expr.op == BinOp.Select) {
            lowerSelect(expr, functionFrame, lambdaFrame)
        } else if (expr.type == SemaType.Tribool && (expr.op == BinOp.BoolAnd || expr.op == BinOp.BoolOr)) {
            lowerTriboolLogic(
                expr.op,
                expr(expr.left, functionFrame, lambdaFrame),
                expr(expr.right, functionFrame, lambdaFrame),
                expr.span,
            )
        } else if (lumos.sema.Tuples.isTuple(expr.type)) {
            // 元组逐元素提升:Check 已定型并校验(元数/广播/移位/比较掩码规则);此处按
            // 结果元素型装配——元组侧逐位字段读,标量侧整用(广播)。
            val lCore = expr(expr.left, functionFrame, lambdaFrame)
            val rCore = expr(expr.right, functionFrame, lambdaFrame)
            val lIsTup = lumos.sema.Tuples.isTuple(expr.left.type)
            val rIsTup = lumos.sema.Tuples.isTuple(expr.right.type)
            // 输入字段类型必须来自左右源元组，不能使用结果元素类型：次序比较的结果是
            // bool 掩码，但源字段仍是 i32/f64 等数值；混用会让第二 lane 起读成 i1。
            val lInputElems = if (lIsTup) {
                lumos.sema.Tuples.elements((expr.left.type as SemaType.Struct).name)
            } else null
            val rInputElems = if (rIsTup) {
                lumos.sema.Tuples.elements((expr.right.type as SemaType.Struct).name)
            } else null

            val (lPre, lShared) = shareTupleOperand(lCore, expr.left.type, "l", expr.span)
            val (rPre, rShared) = shareTupleOperand(rCore, expr.right.type, "r", expr.span)
            val result = tupleLiftBinary(
                expr.op, lShared, rShared, expr.type as SemaType.Struct, lInputElems, rInputElems, expr.span,
            )
            val pre = lPre + rPre
            if (pre.isEmpty()) result else CoreBlockExpr(
                CoreBlock(pre + CoreExprStmt(result, expr.span), expr.span),
                expr.type,
                expr.span,
            )
        } else {
            CoreBinaryExpr(
                expr.op,
                expr(expr.left, functionFrame, lambdaFrame),
                expr(expr.right, functionFrame, lambdaFrame),
                expr.type,
                expr.span,
            )
        }

        is UnaryMinus -> if (lumos.sema.Tuples.isTuple(expr.type)) {
            // 操作数先求值一次(与二元路径同律):此前每个 lane 各读一遍操作数表达式,
            // `-pair()` 这类调用被执行两次,副作用也随之重复。
            val (pre, inner) = shareTupleOperand(
                expr(expr.inner, functionFrame, lambdaFrame), expr.inner.type, "inner", expr.span,
            )
            val result = tupleUnaryMinus(inner, expr.type as SemaType.Struct, expr.span)
            if (pre.isEmpty()) result else CoreBlockExpr(
                CoreBlock(pre + CoreExprStmt(result, expr.span), expr.span),
                expr.type,
                expr.span,
            )
        } else {
            val inner = expr(expr.inner, functionFrame, lambdaFrame)
            // 取负的带后缀字面量恰好是 2^(w-1):这就是有符号类型的最小值,折叠成负字面量。
            // 此前留下 UnaryMinus(字面量 2^(w-1)),而实例化的值域检查只看字面量本身,
            // `-2147483648'i32` 即被拒(字面量 2147483648 超出 i32 值域)。
            val bits = inner.type as? SemaType.Bits
            val isMin =
                inner is CoreIntLit && bits != null && bits.arith == NumArith.Signed &&
                    inner.value == BigInteger.ONE.shiftLeft(bits.width - 1)
            if (isMin) CoreIntLit(inner.value.negate(), inner.tag, inner.type, expr.span)
            else CoreUnaryMinus(inner, expr.type, expr.span)
        }

        // `!x` 统一去糖：bool → `x == false`；整数按补码展开为 `x ^ 全 1`
        // （有符号类型取 -1、无符号类型取 2^w-1，均落在目标类型值域内）。
        is NotExpr -> {
            val inner = expr(expr.inner, functionFrame, lambdaFrame)
            if (inner.type == SemaType.Tribool) {
                lowerTriboolNot(inner, expr.span)
            } else if (inner.type == SemaType.Bool) {
                CoreBinaryExpr(
                    BinOp.Eq,
                    inner,
                    CoreBoolLit(false, SemaType.Bool, expr.span),
                    SemaType.Bool,
                    expr.span,
                )
            } else {
                val bits = inner.type as? SemaType.Bits
                val allOnes =
                    if (bits != null && bits.arith == NumArith.Unsigned) BigInteger.ONE.shiftLeft(bits.width).subtract(BigInteger.ONE)
                    else BigInteger.ONE.negate()
                CoreBinaryExpr(
                    BinOp.BitXor,
                    inner,
                    CoreIntLit(allOnes, null, inner.type, expr.span),
                    inner.type,
                    expr.span,
                )
            }
        }

        is CastExpr -> {
            val inner = expr(expr.inner, functionFrame, lambdaFrame)
            // 转换语义分类(Check 已回填类型;as? 的类型是 Or,按剥壳后的 ok 分类)。
            val target = if (expr.op == CastOp.AsQ) (expr.type as? SemaType.Or)?.ok ?: expr.type else expr.type
            // 同型 as 是恒等约束(foo(x) as i32 的语义角色),去糖时消解为原值。
            if (inner.type == target && expr.op != CastOp.AsQ) {
                inner
            } else {
                val kind = when {
                    inner.type is SemaType.PhaseInt && target is SemaType.Bits ->
                        if (expr.op == CastOp.As) ConversionKind.ValuePreserving else ConversionKind.Canonicalizing

                    // 同宽浮点↔整数位重解释(Check 的 castOpMatches 已放行):
                    // kind 穿到 Core,下降层按 Reinterpretation 出 BitCast。
                    expr.op == CastOp.Bitcast &&
                        ConversionClassify.isFloatIntBitcastPair(inner.type, target) ->
                        ConversionKind.Reinterpretation

                    else -> ConversionClassify.classify(inner.type, target)
                        ?: if (inner.type is SemaType.Ptr || inner.type is SemaType.Addr || target is SemaType.Ptr || target is SemaType.Addr) {
                            ConversionKind.Reinterpretation
                        } else {
                            ConversionKind.Unrestricted
                        }
                }
                // 动态界构造(瘦→胖):界绑定按值捕获进 Core 节点,
                // 符号由 Check 注入在 target 的 ArrayType 节点上(剥括号取)。
                val dynBound = (target.viewArray?.dynBound as? DynBound.Local)
                    ?.let {
                        CoreNameExpr(it.name, dynBoundSymbolOf(expr.target), SemaType.I32, false, expr.span)
                    }
                CoreCastExpr(inner, kind, expr.op == CastOp.AsQ, expr.type, expr.span, dynBound)
            }
        }

        is FieldExpr -> if (expr.asNameRef) {
            // Check 重写的模块常量引用:receiver 是内部名载体。
            expr(expr.receiver, functionFrame, lambdaFrame)
        } else {
            CoreFieldExpr(expr(expr.receiver, functionFrame, lambdaFrame), expr.field, expr.type, expr.span)
        }

        is IndexExpr -> CoreIndexExpr(
            expr(expr.receiver, functionFrame, lambdaFrame),
            expr(expr.index, functionFrame, lambdaFrame),
            expr.type,
            expr.span,
            indexRange = expr.indexRange,
        )

        is DerefExpr -> CoreDerefExpr(
            expr(expr.receiver, functionFrame, lambdaFrame),
            expr.type,
            expr.span,
        )

        is CallExpr -> {
            // 自动失败传播(fun 作用域,Check 标记):Core 调用保持原本的 or 类型,
            // 外包 CoreCatchExpr(CoreFail)呈现成功类型——与显式 or fail 同形状。
            val callTy = expr.autoFail ?: expr.type
            val core: CoreExpr = if (expr.resultCtor != null) CoreResultExpr(
            // Result.ok/.err 限定构造(Check 的类型成员限定式回填)。
            "Result", expr.resultCtor!!,
            expr.args.map { expr(it, functionFrame, lambdaFrame) },
            callTy,
            expr.span,
        ) else if (expr.dispatch != null) CoreDispatchCall(
            // 泛型体内的能力调用:符号化身份分派,单态化时按定位实参解析实现。
            expr.dispatch!!,
            expr.args.map { expr(it, functionFrame, lambdaFrame) },
            callTy,
            expr.span,
        ) else if (isLambdaIdentityCall(expr)) {
            // lambda 内建是恒等通道(语法层把 lambda 值化的桥):Check 已收敛
            // 单实参为函数值类型,Core 层透明展开为实参本身——下游
            // (Stackify/所有权/LowerLambda)看到的与旧语法值位 lambda 一致。
            expr(expr.args[0], functionFrame, lambdaFrame)
        } else if (isRunCall(expr)) {
            // run 内建是立即求值块通道:内联块视图在当前帧下降(不建 lambda 帧)——
            // 与 if/while 体同一 block→CoreBlock 路径,var 直访外层槽、非局部控制流透明。
            val lambda = expr.args[0] as LambdaExpr
            CoreBlockExpr(valueBlock(lambda.asInlineBlock(), functionFrame, lambdaFrame), expr.type, expr.span)
        } else CoreCallExpr(
            expr(expr.callee, functionFrame, lambdaFrame),
            // env 隐式实参(Check 推导 pass 回填):提供方槽按被调方 envDeps 序追加尾部,
            // 与被调方签名追加的隐式 inout 参数对齐。
            expr.args.map { expr(it, functionFrame, lambdaFrame) } +
                (expr.envArgs?.map { (slot, ty) ->
                    CoreNameExpr(slot, LocalSymbol(slot, ty, BindKind.Var), ty, false, expr.span)
                } ?: emptyList()),
            callTy,
            expr.span,
            instantiation = expr.instantiation,
        )
            // 自动传播合成的 or fail:函数的 E 是包含调用 E 的联合时,失败值加宽成联合成员。
            if (expr.autoFail != null) widenBareFail(core, expr.autoFail!!, expr.type, expr.span, functionFrame)
            else core
        }

        is NewExpr -> CoreNewExpr(
            expr.typeName,
            expr.fields.map { (name, value) -> name to expr(value, functionFrame, lambdaFrame) },
            expr.type,
            expr.span,
        )

        is ArrayLit -> CoreArrayLit(
            expr.elements.map { expr(it, functionFrame, lambdaFrame) },
            expr.type,
            expr.span,
        )

        is MatchExpr -> CoreMatchExpr(
            expr(expr.scrutinee, functionFrame, lambdaFrame),
            expr.arms.map { arm ->
                CoreMatchArm(
                    arm.pattern,
                    // 臂尾跳转(return/leave/break/continue)与块尾同通道:降为
                    // 语句节点——包进无尾值的块表达式,臂值类型是 VoidNever
                    // (Check 的臂统一按发散臂处理;LowerMatch 对发散臂不写
                    // 结果槽)。表达式中间的跳转仍由 Check 点名。
                    when (val r = arm.result) {
                        is ReturnExpr, is LeaveExpr, is BreakExpr, is ContinueExpr ->
                            CoreBlockExpr(
                                CoreBlock(stmt(ExprStmt(r, r.span), functionFrame, lambdaFrame), r.span),
                                SemaType.VoidNever,
                                r.span,
                            )

                        else -> expr(r, functionFrame, lambdaFrame)
                    },
                    arm.span,
                    arm.guard?.let { g -> expr(g, functionFrame, lambdaFrame) },
                )
            },
            expr.type,
            expr.span,
            exhaustive = expr.exhaustive,
        )

        is OrChain -> lowerOrChain(expr, functionFrame, lambdaFrame)

        is IfExpr -> CoreIfExpr(
            expr(expr.cond, functionFrame, lambdaFrame),
            valueBlock(expr.thenBlock, functionFrame, lambdaFrame),
            // 臂是值块:`else if` 链在语法树里是 else { <if 语句> },臂尾的 if 同样须按
            // 表达式下降,否则后续臂的值无人接(`val x = if a { 1 } else if b { 2 } else { 3 }`
            // 取到后续臂时块值丢失)。
            expr.elseBlock?.let { valueBlock(it, functionFrame, lambdaFrame) },
            expr.type,
            expr.span,
        )

        is BlockExpr -> CoreBlockExpr(valueBlock(expr.block, functionFrame, lambdaFrame), expr.type, expr.span)

        is PinExpr -> {
            val body = valueBlock(expr.body, functionFrame, lambdaFrame)
            val value = expr.value
            if (value == null) {
                CoreBlockExpr(body, expr.type, expr.span)
            } else {
                // pin x = expr：外层求值一次后绑定为块级新局部；Check 已把块内 x 引用改写为指针视图。
                val bind = CoreBindStmt(
                    BindKind.Val,
                    expr.name,
                    expr(value, functionFrame, lambdaFrame),
                    expr.span,
                )
                CoreBlockExpr(
                    CoreBlock(listOf(bind) + body.stmts, body.span),
                    expr.type,
                    expr.span,
                )
            }
        }

        is WithEnvExpr -> {
            // env 遮蔽:值在外层语境求值,块级新局部槽(更新不外泄)。块值取自 body 末尾表达式语句(Check 已回填 expr.type)。
            val slot = expr.slotName ?: error("Desugar: with env 遮蔽槽名缺失(Check 未回填)")
            val bind = CoreBindStmt(
                BindKind.Var, slot,
                expr(expr.value, functionFrame, lambdaFrame),
                expr.span,
            )
            CoreBlockExpr(
                CoreBlock(listOf(bind) + expr.body.stmts.flatMap { s -> stmt(s, functionFrame, lambdaFrame) }, expr.span),
                expr.type,
                expr.span,
            )
        }

        // while/for 表达式形态:会结束的循环产出 VoidUnit——Check 主分派的门控
        // 必然已点名,编译在 Check 阶段即失败,本节点不应到达 Desugar。
        is WhileExpr, is ForExpr ->
            if (expr.type !is SemaType.VoidNever) throw InternalCompilerError(
                "Desugar", "void-gate-miss", expr.span,
                "while/for 表达式形态带 Void 标记,门控未拦下——内部不变量破坏",
            ) else {
                // 恒真循环(条件恒真且体无可到达 break)产出 VoidNever——永不完成;
                // Check 的值位容忍通道放行(`val x = while true { }`),按块表达式
                // 下降:循环语句 + 永不出现的块值(类型仍是 VoidNever,下降层对
                // 恒真循环的出口块按静态死路处理)。
                CoreBlockExpr(
                    CoreBlock(stmt(ExprStmt(expr, expr.span), functionFrame, lambdaFrame), expr.span),
                    expr.type,
                    expr.span,
                )
            }

        is FailExpr -> {
            // fail@label：失败穿透到标记的外层 lambda 边界；无标签则向外冒泡
            // 到当前具名函数帧(非局部 fail 的默认目标)。
            val target = if (expr.label == null) {
                functionFrame
            } else {
                lambdaChain.lastOrNull { it.first == expr.label }?.second
                    ?: error("Desugar: 未知 fail 标签 ${expr.label}")
            }
            CoreFailExpr(
                value = expr.value?.let { expr(it, functionFrame, lambdaFrame) },
                target = target,
                type = expr.type,
                span = expr.span,
            )
        }

        is LambdaExpr -> lambda(expr, functionFrame)

        is ResultExpr -> CoreResultExpr(
            expr.qualifier,
            expr.variant,
            expr.args.map { expr(it, functionFrame, lambdaFrame) },
            expr.type,
            expr.span,
        )

        is GroupExpr -> expr(expr.inner, functionFrame, lambdaFrame)
        is WrapExpr -> expr(expr.inner, functionFrame, lambdaFrame)
        is UnsupportedExpr -> error("去糖遇到未实现表达式: ${expr.reason}")
        is DslWordExpr -> error("Desugar: DSL 词已被 Check 点名,不进入下降")

        is FnAddrExpr -> {
            val unwrapped = (expr.operand as? GroupExpr)?.inner ?: expr.operand
            val sym = (unwrapped as? NameExpr)?.symbol as? FunSymbol
                ?: error("去糖: & 的操作数不是已解析的函数符号(Check 应先点名)")
            CoreFnAddrExpr(sym.name, expr.type ?: SemaType.Addr(sym.type), expr.span)
        }
    }

    /** 元组逐元素提升的操作数共享:非原子操作数先求值一次(绑到临时名);否则同一调用会被复制到
     *  每个 lane,副作用也随之重复。 */
    private fun shareTupleOperand(core: CoreExpr, ty: SemaType, side: String, span: Span): Pair<List<CoreStmt>, CoreExpr> {
        if (core.isAtomicAnf()) return emptyList<CoreStmt>() to core
        val tmpName = "<tuple-$side@$span>"
        val bind = CoreBindStmt(BindKind.Val, tmpName, core, span)
        val ref = CoreNameExpr(
            tmpName,
            lumos.ast.LocalSymbol(tmpName, ty, BindKind.Val),
            ty,
            span = span,
        )
        return listOf(bind) to ref
    }

    private fun tupleElemsOf(ty: SemaType?): List<SemaType>? =
        (ty as? SemaType.Struct)?.name?.let { lumos.sema.Tuples.elements(it) }

    /**
     * 元组逐元素提升的按位装配:元组侧逐位字段读,标量侧整用(广播);[lIn]/[rIn] 为 null
     * 表示该侧是广播的标量。lane 仍是元组时递归——Check.liftTupleBinary 逐位重新定型,嵌套
     * 元组同样逐元素提升;此前这里只展开一层,嵌套元组的运算在 sema 放行、下降成操作数为
     * 元组的 CoreBinaryExpr,到 LowCheck 才以内部错误现形。
     */
    private fun tupleLiftBinary(
        op: BinOp,
        l: CoreExpr,
        r: CoreExpr,
        out: SemaType.Struct,
        lIn: List<SemaType>?,
        rIn: List<SemaType>?,
        span: Span,
    ): CoreExpr {
        val elems = lumos.sema.Tuples.elements(out.name) ?: emptyList()
        return CoreNewExpr(
            out.name,
            elems.mapIndexed { i, outTy ->
                val li = if (lIn != null) CoreFieldExpr(l, "v${i + 1}", lIn[i], span) else l
                val ri = if (rIn != null) CoreFieldExpr(r, "v${i + 1}", rIn[i], span) else r
                val lane = (outTy as? SemaType.Struct)
                    ?.takeIf { lumos.sema.Tuples.isTupleName(it.name) }
                    ?.let { nested ->
                        tupleLiftBinary(op, li, ri, nested, tupleElemsOf(lIn?.getOrNull(i)), tupleElemsOf(rIn?.getOrNull(i)), span)
                    }
                    ?: CoreBinaryExpr(op, li, ri, outTy, span)
                "v${i + 1}" to lane
            },
            out,
            span,
        )
    }

    /** 元组逐元素取负的按位装配;lane 仍是元组时递归(同 [tupleLiftBinary])。 */
    private fun tupleUnaryMinus(inner: CoreExpr, out: SemaType.Struct, span: Span): CoreExpr {
        val elems = lumos.sema.Tuples.elements(out.name) ?: emptyList()
        return CoreNewExpr(
            out.name,
            elems.mapIndexed { i, outTy ->
                val field = CoreFieldExpr(inner, "v${i + 1}", outTy, span)
                val lane = (outTy as? SemaType.Struct)
                    ?.takeIf { lumos.sema.Tuples.isTupleName(it.name) }
                    ?.let { nested -> tupleUnaryMinus(field, nested, span) }
                    ?: CoreUnaryMinus(field, outTy, span)
                "v${i + 1}" to lane
            },
            out,
            span,
        )
    }

    /**
     * lambda 去糖:分配退出帧并入链登记词法关系,参数类型取 Check 推断的
     * 函数类型(TypeAst 不再进入 Core);@inline 注解转成 InlinePolicy。
     * 隐式参数绑定(空参数表 + 期望函数类型,Check 已回填):元数 1 参数名即
     * it;元数 ≥2 参数发合成名 it$1..it$N,体内引用过 it 时在入口合成元组
     * 绑定(捕获与点号访问都落在这个局部绑定上,未使用不构造)。
     */
    private fun lambda(expr: LambdaExpr, functionFrame: CoreFrame.Function): CoreLambdaExpr {
        val frameId = nextFrameId++
        val lambda = CoreFrame.Lambda(frameId)
        val inferred = expr.inferredFunType
        lambdaChain.addLast(expr.label to lambda)
        var body = block(expr.body, functionFrame, lambda)
        val tail = expr.tailExpr?.let { expr(it, functionFrame, lambda) }
        lambdaChain.removeLast()
        val implicit = expr.implicitParamTypes
        val params = if (implicit != null) {
            val names = implicit.mapIndexed { i, ty ->
                (if (implicit.size == 1) "it" else "it\$${i + 1}") to ty
            }
            if (implicit.size >= 2 && expr.itUsed) {
                val tupType = SemaType.Struct(
                    lumos.sema.Tuples.name(implicit.map { lumos.sema.Tuples.TupleField(null, it) }),
                )
                val itBind = CoreBindStmt(
                    BindKind.Val,
                    "it",
                    CoreNewExpr(
                        tupType.name,
                        names.mapIndexed { i, (n, ty) ->
                            "v${i + 1}" to CoreNameExpr(n, lumos.ast.LocalSymbol(n, ty, BindKind.Val), ty, false, expr.span)
                        },
                        tupType,
                        expr.span,
                    ),
                    expr.span,
                )
                body = CoreBlock(listOf(itBind) + body.stmts, body.span)
            }
            names
        } else {
            expr.params.mapIndexed { i, (n, _) ->
                n to (inferred?.params?.getOrNull(i) ?: expr.params[i].second.let { SemaType.Unit })
            }
        }
        return CoreLambdaExpr(
            params = params,
            body = body,
            tailExpr = tail,
            type = expr.type,
            span = expr.span,
            frameId = frameId,
            inferredRetType = expr.inferredRetType,
            inferredColor = expr.inferredColor,
            inferredFunType = expr.inferredFunType,
            captures = expr.captures.map { CoreCapture(it.name, it.type, CaptureMode.Shared, it.span) },
            // 所有 lambda 都记录最近的词法具名函数帧；内层 lambda 的非局部退出
            // 需要通过外层 lambda 环境逐层传递目标帧。
            exitTarget = functionFrame,
            hasNonLocalExit = expr.hasNonLocalExit,
            // 跨 lambda 的 break/continue:子树里需要经本 lambda 的 env 转发的目标循环帧
            // (同步重编号为程序内唯一)。
            forwardLoops = expr.forwardLoops.map { loopFrame(it) ?: error("去糖: 转发的循环没有循环帧 id（Check 应先解析）") },
            inlinePolicy = if (expr.annotations.any { it.name == "inline" }) {
                InlinePolicy.ForceInline
            } else {
                InlinePolicy.Normal
            },
            label = expr.label,
        )
    }
}
