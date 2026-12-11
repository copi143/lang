package lumos.core.lowering

/**
 * 闭包下降（FunctionLowering 扩展）：env 捕获布局（[EnvCaptureLayout]）、闭包创建
 * （env 布局：nl 槽 + 捕获）、env 释放 drop 函数、fun/act 适配器。lambda 体下降在
 * CoreToLow.FunctionLowering 的 runLambda（宿主文件）。程序级状态经 `ctx` 访问。
 */

import lumos.ast.SemaType
import lumos.ast.core.CoreFrame
import lumos.ast.core.CoreLambdaExpr
import lumos.ast.low.*

/** 捕获值的一个落位单元：叶子标量 [type] 写在 env 的 [slot] 号槽；[path] 是从值根到该字段的字段下标链。 */
internal class EnvCell(val type: LowType, val slot: Int, val path: List<Int>)

/**
 * 闭包 env 的捕获布局——创建侧（堆 env / 栈 env）、lambda 体、drop 三处共用的唯一规则。
 * env 是 8 字节槽的栅格：
 * - 叶子标量（整数 / 浮点 / 指针）占 ceil(位宽 / 64) 个槽，128 位占连续 2 槽；
 * - 聚合（`LowType.Result`、动态界视图这类 `LowType.Struct`）按字段拆开、逐字段落槽，
 *   字段本身是聚合则递归。
 * 布局只取决于类型形状，与目标 ABI 的聚合布局无关。此前捕获值整体写入「一个」槽：
 * `{ i32, ptr, ptr }` 的 Result 与 128 位整数溢进邻槽和 env 之外——后写的捕获覆盖它的
 * 字段，载荷指针读到的是 env 之外的堆垃圾。
 */
internal class EnvCaptureLayout private constructor(
    /** 每个捕获的单元（[EnvCell.slot] 是 env 内的绝对槽号）。 */
    private val captureCells: List<List<EnvCell>>,
    /** env 的总槽数。 */
    val slots: Int,
) {
    /** 第 [index] 个捕获的各单元。 */
    fun cells(index: Int): List<EnvCell> = captureCells[index]

    companion object {
        /** 按捕获顺序自 [base] 号槽起排布（[base] 之前是 nl / 转发指针槽）。 */
        fun of(captures: List<LowType>, base: Int): EnvCaptureLayout {
            var next = base
            val perCapture = captures.map { ty ->
                val cells = cellsOf(ty, next, emptyList())
                next += span(ty)
                cells
            }
            return EnvCaptureLayout(perCapture, next)
        }

        /** 值在 env 中占的槽数。 */
        fun span(ty: LowType): Int = when (ty) {
            is LowType.Int -> (ty.width + 63) / 64
            is LowType.Float -> (ty.width + 63) / 64
            is LowType.Ptr -> 1
            is LowType.Result -> 1 + span(ty.ok) + span(ty.err)
            is LowType.Struct -> ty.fields.sumOf(::span)
            else -> error("CoreToLow: 不能作为闭包捕获的值类型 $ty")
        }

        /** 聚合 [ty] 的 LLVM 结构体字段类型（[LowGep] 的字段索引与之对齐）；叶子为空。 */
        fun fieldTypes(ty: LowType): List<LowType> = when (ty) {
            is LowType.Result -> listOf(LowI32, ty.ok, ty.err)
            is LowType.Struct -> ty.fields
            else -> emptyList()
        }

        private fun cellsOf(ty: LowType, slot: Int, path: List<Int>): List<EnvCell> {
            val fields = fieldTypes(ty)
            if (fields.isEmpty()) return listOf(EnvCell(ty, slot, path))
            var next = slot
            return fields.flatMapIndexed { index, field ->
                val cells = cellsOf(field, next, path + index)
                next += span(field)
                cells
            }
        }
    }
}

/**
 * 栈闭包直接向 env 槽写入时的访问对齐：env 槽栅格只保证 min(8, 指针宽度) 的对齐
 * （堆 env 来自 lm_calloc——tlsf 64 位 8 字节、32 位 4 字节——栈 env 块同此）。位宽超过
 * 指针宽度的标量显式降对齐，与 LowToLlvm 对堆 env 槽访问的规则一致。
 */
internal fun CoreToLow.envCellAlign(ty: LowType): Int? {
    val width = when (ty) {
        is LowType.Int -> ty.width
        is LowType.Float -> ty.width
        else -> return null
    }
    return if (width > ptrBytes * 8) minOf(8, ptrBytes) else null
}

/** 捕获区之前的槽数：nl 指针 + 转发的 lambda 退出帧指针 + 转发的循环控制帧指针。 */
internal val LambdaCtx.envPrefixSlots: Int
    get() = (if (hasNl) 1 else 0) + lambdaNlTypes.size + loopCtlTypes.size

/** 本 lambda 的 env 捕获布局（槽号含前缀）。 */
internal fun CoreToLow.captureLayout(lam: LambdaCtx): EnvCaptureLayout =
    EnvCaptureLayout.of(lam.expr.captures.map { lowTypeOf(it.type) }, lam.envPrefixSlots)

/** 聚合 [root] 内沿字段路径 [path] 的叶子字段地址（[base] 是带 pointee 的指针）；叶子即 [base] 本身。 */
internal fun CoreToLow.FunctionLowering.envFieldAddr(base: LowValue, root: LowType, path: List<Int>): LowValue {
    var addr = base
    var owner = root
    for (index in path) {
        val fieldTy = EnvCaptureLayout.fieldTypes(owner)[index]
        val p = builder.temp(LowType.Ptr(fieldTy))
        builder.emit(LowGep(p, addr, listOf(LowConstInt(index.toLong(), LowI32))))
        addr = p
        owner = fieldTy
    }
    return addr
}

/** 读出捕获源 [src]（类型 [root] 的槽）的各单元，逐个交给 [sink]（值，单元类型，env 槽号）。 */
internal fun CoreToLow.FunctionLowering.emitCaptureCells(
    src: LowValue,
    root: LowType,
    cells: List<EnvCell>,
    sink: (LowValue, LowType, Int) -> Unit,
) {
    cells.forEach { cell ->
        val v = builder.temp(cell.type)
        builder.emit(LowLoad(v, envFieldAddr(src, root, cell.path), cell.type))
        sink(v, cell.type, cell.slot)
    }
}

/** 从 env 的槽位重组捕获值（类型 [root]）到本地槽 [dst]——lambda 体与 drop 共用。 */
internal fun CoreToLow.FunctionLowering.loadEnvCapture(dst: LowValue, env: LowValue, root: LowType, cells: List<EnvCell>) {
    cells.forEach { cell ->
        val v = builder.temp(cell.type)
        builder.emit(LowEnvLoad(v, env, cell.slot, cell.type))
        builder.emit(LowStore(envFieldAddr(dst, root, cell.path), v))
    }
}

/** 捕获是否让 env 持有引用（需要 drop 函数释放）：对象，或带引用语义载荷的 Result。 */
internal fun CoreToLow.FunctionLowering.captureOwnsReference(sema: SemaType): Boolean =
    isObj(sema) || ((sema as? SemaType.Or)?.let { hasOwnedCell(it) } == true)

/**
 * lambda 创建（P3）：lambda lifting 成独立低层函数（env 在 0 号参数），
 * 捕获快照进 env（对象与 Result 载荷各 retain 一份，引用归 env），带引用的捕获配 drop 函数。
 */
internal fun CoreToLow.FunctionLowering.lowerLambdaCreate(expr: CoreLambdaExpr): LV {
    // 自身带非局部退出，或嵌套了这样的 lambda（沿 env 链传递 nl 槽）。
    val hasNl = expr.frameId in ctx.nlInfo.needsSlot
    // 非局部退出要求目标帧指针可用：lambda 内取 env 槽（嵌套经外层 env 传递）。
    val nlValue: LowValue? = if (hasNl) {
        val target = expr.exitTarget
            ?: error("CoreToLow: 非局部 lambda 缺少目标帧")
        nlPtrFor(target)
            ?: error("CoreToLow: 非局部退出的目标帧不可达")
    } else {
        null
    }
    // 跨 lambda leave：env 为每个转发目标留一槽，指针同样经外层 env 传递（或取自身退出帧）。
    val lambdaNlValues: List<Pair<LowValue, LowType.Struct>> =
        (ctx.nlInfo.lambdaForward[expr.frameId] ?: emptyList()).map { t ->
            val ptr = nlPtrFor(CoreFrame.Lambda(t))
                ?: error("CoreToLow: 跨 lambda 退出的目标帧不可达（目标 $t）")
            ptr to nlTypeForTarget(CoreFrame.Lambda(t))
        }
    // 跨 lambda 的 break/continue:env 为每个转发的目标循环留一槽,指针同样经外层 env
    // 传递(或取本帧活动循环的控制帧)。
    val loopCtlValues: List<Pair<LowValue, LowType.Struct>> = expr.forwardLoops.map { id ->
        val ptr = nlPtrFor(CoreFrame.Loop(id))
            ?: error("CoreToLow: 跨 lambda 循环跳转的目标循环控制帧不可达(循环 $id)")
        ptr to loopCtlType()
    }
    // ForceInline 目前只是已记录的策略：真正的 InlineLambda pass 未实现，
    // Check 已对 `@inline` 发出警告，这里按普通闭包下降（不报错）。
    val name = "lambda.${ctx.lambdaCounter++}"
    val retType = if (ctx.isVoidType(expr.inferredRetType)) null else ctx.lowTypeOf(expr.inferredRetType)
    val nlType = nlValue?.let { nlTypeForTarget(expr.exitTarget!!) }
    val lamCtx = LambdaCtx(
        expr, name, retType,
        expr.captures.mapIndexed { i, c -> c.name to i }.toMap(),
        hasNl = nlValue != null,
        nlType = nlType,
        lambdaNlTypes = lambdaNlValues.map { it.second },
        loopCtlTypes = loopCtlValues.map { it.second },
    )
    val body = newLambdaLowering(null, sigs, lamCtx).runLambda()
    ctx.extraFns += body

    val layout = ctx.captureLayout(lamCtx)

    // 捕获源读取（host 的本地槽；嵌套 lambda 的外层捕获已在 entry 入槽）。
    // 前缀槽:nl 指针、转发的 lambda 退出帧、转发的循环控制帧(与 loadExitFrameRefs 对齐)。
    val stores = mutableListOf<LowCaptureStore>()
    if (nlType != null) {
        stores += LowCaptureStore(nlValue, LowType.Ptr(nlType), Ownership.Borrowed, slot = 0)
    }
    val nlBase = if (nlType != null) 1 else 0
    lambdaNlValues.forEachIndexed { i, (v, t) ->
        stores += LowCaptureStore(v, LowType.Ptr(t), Ownership.Borrowed, slot = nlBase + i)
    }
    loopCtlValues.forEachIndexed { i, (v, t) ->
        stores += LowCaptureStore(v, LowType.Ptr(t), Ownership.Borrowed, slot = nlBase + lambdaNlValues.size + i)
    }
    expr.captures.forEachIndexed { i, cap ->
        val sema = cap.type
        val ty = ctx.lowTypeOf(sema)
        val cells = layout.cells(i)
        // 捕获槽按**外层**绑定身份取(SlotResolve 解析目标)。
        val slot = slots[cap.slotId ?: error("CoreToLow: 捕获 ${cap.name} 未解析外层绑定")]
            ?: error("CoreToLow: 未知捕获源 ${cap.name}")
        // 捕获源是栈化绑定(P1a):槽里是对象本体,不是对象指针——装箱成 rt 对象(F1b,
        // owned)存入 env,引用直接移交(闭包的 drop 释放),不再 retain。此前一律 load,
        // load 类型与栈槽的 pointee 对不上,LowCheck 即拒:全标量 struct 被 lambda
        // 捕获(且只此一处使用)时整个程序编不过。
        if (cap.slotId in stackSlots) {
            stores += LowCaptureStore(boxStackSlot(slot, sema), ty, Ownership.Borrowed, cells.single().slot)
            return@forEachIndexed
        }
        // Result 捕获:env 持有有效载荷的一份引用——按 tag retain(纯标量载荷无 rc 动作),
        // drop 按同一 tag 释放。不 retain 的话,外层绑定出作用域或被消费后 env 里的
        // 载荷指针悬空。
        if (sema is SemaType.Or) retainResultAt(slot, ty as LowType.Result, sema)
        emitCaptureCells(slot, ty, cells) { v, cellTy, cellSlot ->
            if (isObj(sema)) retain(v, cellTy)
            stores += LowCaptureStore(v, cellTy, Ownership.Borrowed, cellSlot)
        }
    }
    val fnType = LowType.Func(
        listOf(LowType.Ptr(null)) + expr.params.map { ctx.lowTypeOf(it.second) },
        retType,
    )
    val drop = if (expr.captures.any { captureOwnsReference(it.type) }) {
        val dropFn = dropFunctionFor(lamCtx)
        ctx.extraFns += dropFn
        LowFuncRef(dropFn.name, LowType.Func(listOf(LowType.Ptr(null)), null))
    } else {
        null
    }
    val result = builder.temp(LowType.Ptr(null))
    builder.emit(LowClosureCreate(result, LowFuncRef(name, fnType), stores, drop, layout.slots))
    return LV(result, true)
}

/** drop(env)：释放 env 中对象捕获的引用（闭包释放时由运行时回调）。 */
internal fun CoreToLow.FunctionLowering.dropFunctionFor(lamCtx: LambdaCtx): LowFunction {
    val lowering = newLambdaLowering(null, sigs, lamCtx)
    return lowering.runDrop()
}

internal fun CoreToLow.FunctionLowering.runDrop(): LowFunction {
    val lam = lambdaCtx!!
    val name = "drop.${lam.name}"
    val params = listOf(LowParam("env", LowType.Ptr(null), Ownership.Borrowed))
    builder.position(builder.newLabel("entry"))
    val env = LowParamRef(0, LowType.Ptr(null))
    val layout = ctx.captureLayout(lam)
    lam.expr.captures.forEachIndexed { i, cap ->
        val ty = ctx.lowTypeOf(cap.type)
        if (isObj(cap.type)) {
            val v = builder.temp(ty)
            builder.emit(LowEnvLoad(v, env, layout.cells(i).single().slot, ty))
            builder.emit(LowRelease(v, ty))
        } else if (cap.type is SemaType.Or && hasOwnedCell(cap.type)) {
            // Result 捕获:从 env 重组到本地槽后按 tag 释放有效载荷(与构造点的按 tag retain 对称)。
            val local = builder.alloca(ty, cap.name)
            loadEnvCapture(local, env, ty, layout.cells(i))
            releaseResultByTag(local, ty as LowType.Result, cap.type, tagOf(local))
        }
    }
    builder.terminate(LowReturn(null))
    return LowFunction(
        name = name,
        params = params,
        ret = null,
        frameId = null,
        blocks = builder.build(),
        isClosureBody = false,
    )
}

/** 具名函数值：适配器闭包（env 为空，转发调用）；同一函数只生成一份。 */
internal fun CoreToLow.FunctionLowering.adapterFor(fnName: String): LowFuncRef =
    adapterCache.getOrPut(fnName) { buildAdapter(fnName) }

internal fun CoreToLow.FunctionLowering.buildAdapter(fnName: String): LowFuncRef {
    val coreFn = ctx.funByName[fnName] ?: error("CoreToLow: 未知函数 $fnName")
    val sig = sigs[fnName] ?: error("CoreToLow: 未知函数签名 $fnName")
    val name = "adapter.${fnName}.${ctx.adapterCounter++}"
    val params = listOf(LowParam("env", LowType.Ptr(null), Ownership.Borrowed)) +
            sig.params.map { LowParam(it.name, it.type, it.ownership) }
    val lowering = newAdapterLowering(coreFn, sigs)
    val fn = lowering.runAdapter(name, params, sig)
    ctx.extraFns += fn
    return LowFuncRef(name, LowType.Func(params.map { it.type }, sig.ret))
}

internal fun CoreToLow.FunctionLowering.runAdapter(name: String, params: List<LowParam>, sig: Sig): LowFunction {
    this.sig = sig
    builder.position(builder.newLabel("entry"))
    // 转发：call fn(实参 = 1 号起的参数)；inout 位传对应参数槽。
    val args = sig.params.mapIndexed { i, p ->
        if (p.ownership == Ownership.Inout) {
            LowParamRef(i + 1, p.type)
        } else {
            val ty = p.type
            val slot = builder.alloca(ty, params[i + 1].name)
            builder.emit(LowStore(slot, LowParamRef(i + 1, ty)))
            val v = builder.temp(ty)
            builder.emit(LowLoad(v, slot, ty))
            v
        }
    }
    val result = sig.ret?.let { builder.temp(it) }
    builder.emit(
        LowCall(
            result = result,
            callee = LowFuncRef(coreFun!!.name, LowType.Func(sig.params.map { it.type }, sig.ret)),
            args = args,
        ),
    )
    builder.terminate(LowReturn(result))
    return LowFunction(
        name = name,
        params = params,
        ret = sig.ret,
        frameId = coreFun.frameId,
        blocks = builder.build(),
        isClosureBody = false,
    )
}
