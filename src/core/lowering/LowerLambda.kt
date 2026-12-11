package lumos.core.lowering

/**
 * 闭包下降（FunctionLowering 扩展）：闭包创建（env 布局：nl 槽 + 捕获）、
 * env 释放 drop 函数、fun/act 适配器。lambda 体下降在 CoreToLow.FunctionLowering
 * 的 runLambda（宿主文件）。程序级状态经 `ctx` 访问。
 */

import lumos.ast.core.CoreFrame
import lumos.ast.core.CoreLambdaExpr
import lumos.ast.low.*

/**
 * lambda 创建（P3）：lambda lifting 成独立低层函数（env 在 0 号参数），
 * 捕获快照进 env（对象 retain 一份，引用归 env），对象捕获配 drop 函数。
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

    // 捕获源读取（host 的本地槽；嵌套 lambda 的外层捕获已在 entry 入槽）。
    val stores = mutableListOf<LowCaptureStore>()
    if (nlType != null) {
        stores += LowCaptureStore(nlValue, LowType.Ptr(nlType), Ownership.Borrowed)
    }
    lambdaNlValues.forEach { (v, t) ->
        stores += LowCaptureStore(v, LowType.Ptr(t), Ownership.Borrowed)
    }
    loopCtlValues.forEach { (v, t) ->
        stores += LowCaptureStore(v, LowType.Ptr(t), Ownership.Borrowed)
    }
    stores.addAll(expr.captures.map { cap ->
        val sema = cap.type
        val ty = ctx.lowTypeOf(sema)
        // 捕获槽按**外层**绑定身份取(SlotResolve 解析目标)。
        val slot = slots[cap.slotId ?: error("CoreToLow: 捕获 ${cap.name} 未解析外层绑定")]
            ?: error("CoreToLow: 未知捕获源 ${cap.name}")
        // 捕获源是栈化绑定(P1a):槽里是对象本体,不是对象指针——装箱成 rt 对象(F1b,
        // owned)存入 env,引用直接移交(闭包的 drop 释放),不再 retain。此前一律 load,
        // load 类型与栈槽的 pointee 对不上,LowCheck 即拒:全标量 struct 被 lambda
        // 捕获(且只此一处使用)时整个程序编不过。
        if (cap.slotId in stackSlots) return@map LowCaptureStore(boxStackSlot(slot, sema), ty, Ownership.Borrowed)
        val v = builder.temp(ty)
        builder.emit(LowLoad(v, slot, ty))
        if (isObj(sema)) retain(v, ty)
        LowCaptureStore(v, ty, Ownership.Borrowed)
    })
    val fnType = LowType.Func(
        listOf(LowType.Ptr(null)) + expr.params.map { ctx.lowTypeOf(it.second) },
        retType,
    )
    val drop = if (expr.captures.any { isObj(it.type) }) {
        val dropFn = dropFunctionFor(lamCtx)
        ctx.extraFns += dropFn
        LowFuncRef(dropFn.name, LowType.Func(listOf(LowType.Ptr(null)), null))
    } else {
        null
    }
    val result = builder.temp(LowType.Ptr(null))
    builder.emit(LowClosureCreate(result, LowFuncRef(name, fnType), stores, drop))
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
    val capBase = (if (lam.hasNl) 1 else 0) + lam.lambdaNlTypes.size + lam.loopCtlTypes.size
    lam.expr.captures.forEachIndexed { i, cap ->
        if (isObj(cap.type)) {
            val ty = ctx.lowTypeOf(cap.type)
            val v = builder.temp(ty)
            builder.emit(LowEnvLoad(v, env, i + capBase, ty))
            builder.emit(LowRelease(v, ty))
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
