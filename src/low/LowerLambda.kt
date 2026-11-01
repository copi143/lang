package lang.low

import lang.ast.ActType
import lang.ast.AddrType
import lang.ast.ArrayType
import lang.ast.BinOp
import lang.ast.BindKind
import lang.ast.LocalSymbol
import lang.ast.BuiltinType
import lang.ast.BuiltinSymbol
import lang.ast.Color
import lang.ast.ConstSymbol
import lang.ast.EnumDecl
import lang.ast.FunSymbol
import lang.ast.FunType
import lang.ast.NamedType
import lang.ast.OrType
import lang.ast.ParenType
import lang.ast.PtrType
import lang.ast.SemaType
import lang.ast.SliceType
import lang.ast.StructDecl
import lang.ast.TableRowDecl
import lang.ast.Symbol
import lang.ast.TypeAst
import lang.ast.VariantSymbol
import lang.ast.VariantTypeDecl
import lang.core.CoreAssignStmt
import lang.core.CoreBinaryExpr
import lang.core.CoreBindStmt
import lang.core.CoreBlock
import lang.core.CoreBlockExpr
import lang.core.CoreBoolLit
import lang.core.CoreBreakStmt
import lang.core.CoreCallExpr
import lang.core.CoreCastExpr
import lang.core.CoreCharLit
import lang.core.CoreExitStmt
import lang.core.CoreDerefLValue
import lang.core.CoreExpr
import lang.core.CoreExprStmt
import lang.core.CoreFieldExpr
import lang.core.CoreFieldLValue
import lang.core.CoreFloatLit
import lang.core.CoreForStmt
import lang.core.CoreFunction
import lang.core.CoreIndexExpr
import lang.core.CoreIndexLValue
import lang.core.CoreIntLit
import lang.core.CoreMatchExpr
import lang.core.CoreCatchExpr
import lang.core.CoreIfExpr
import lang.core.CoreLambdaExpr
import lang.core.CoreLValue
import lang.core.CoreMultiBranch
import lang.core.CoreNameExpr
import lang.core.CoreNameLValue
import lang.core.CoreNewExpr
import lang.core.CoreProgram
import lang.core.CorePayloadExpr
import lang.core.CoreResultExpr
import lang.core.CoreScopeStmt
import lang.core.CoreStmt
import lang.core.CoreStringLit
import lang.core.CoreTagExpr
import lang.core.CoreUnaryMinus
import lang.core.CoreWalk
import lang.core.CoreWhileStmt
import lang.core.CoreZeroExpr
import lang.core.ExitEffect
import lang.core.CoreFrameRef
import lang.core.FunctionFrame
import lang.core.InlinePolicy
import lang.core.LambdaFrame

    /**
     * lambda 创建（P3）：lambda lifting 成独立低层函数（env 在 0 号参数），
     * 捕获快照进 env（对象 retain 一份，引用归 env），对象捕获配 drop 函数。
     */
    internal fun CoreToLow.FunctionLowering.lowerLambdaCreate(expr: CoreLambdaExpr): LV {
        // 自身带非局部退出，或嵌套了这样的 lambda（沿 env 链传递 nl 槽）。
        val hasNl = expr.frameId in nlInfo.needsSlot
        // 非局部退出要求目标帧指针可用：lambda 内取 env[0]（嵌套经外层 env 传递）。
        val nlValue: LowValue? = if (hasNl) {
            val target = expr.exitTarget
                ?: error("CoreToLow: 非局部 lambda 缺少目标帧")
            nlPtrFor(target.frameId)
                ?: error("CoreToLow: 非局部退出的目标帧不可达（跨多层暂不支持）")
        } else {
            null
        }
        if (expr.inlinePolicy == InlinePolicy.ForceInline) {
            error("CoreToLow: ForceInline 内联属 P4 InlineLambda")
        }
        val name = "lambda.${lambdaCounter++}"
        val retType = if (isVoidType(expr.inferredRetType)) null else lowTypeOf(expr.inferredRetType)
        val nlType = nlValue?.let { nlTypeForTarget(expr.exitTarget!!) }
        val ctx = LambdaCtx(
            expr, name, retType,
            expr.captures.mapIndexed { i, c -> c.name to i }.toMap(),
            hasNl = nlValue != null,
            nlType = nlType,
        )
        val body = newLambdaLowering(null, sigs, ctx).runLambda()
        extraFns += body

        // 捕获源读取（host 的本地槽；嵌套 lambda 的外层捕获已在 entry 入槽）。
        val stores = mutableListOf<LowCaptureStore>()
        if (nlValue != null && nlType != null) {
            stores += LowCaptureStore(nlValue, LowPtr(nlType), Ownership.Borrowed)
        }
        stores.addAll(expr.captures.map { cap ->
            val sema = cap.type
            val ty = lowTypeOf(sema)
            val slot = slots[cap.name]
                ?: error("CoreToLow: 未知捕获源 ${cap.name}")
            val v = builder.temp(ty)
            builder.emit(LowLoad(v, slot, ty))
            if (isObj(sema)) retain(v, ty)
            LowCaptureStore(v, ty, Ownership.Borrowed)
        })
        val fnType = LowFunc(
            listOf(LowPtr(null)) + expr.params.map { lowTypeOf(it.second) },
            retType,
        )
        val drop = if (expr.captures.any { isObj(it.type) }) {
            val dropFn = dropFunctionFor(ctx)
            extraFns += dropFn
            LowFuncRef(dropFn.name, LowFunc(listOf(LowPtr(null)), null))
        } else {
            null
        }
        val result = builder.temp(LowPtr(null))
        builder.emit(LowClosureCreate(result, LowFuncRef(name, fnType), stores, drop))
        return LV(result, true)
    }


    /** drop(env)：释放 env 中对象捕获的引用（闭包释放时由运行时回调）。 */
    internal fun CoreToLow.FunctionLowering.dropFunctionFor(ctx: LambdaCtx): LowFunction {
        val lowering = newLambdaLowering(null, sigs, ctx)
        return lowering.runDrop()
    }


    internal fun CoreToLow.FunctionLowering.runDrop(): LowFunction {
        val lam = lambdaCtx!!
        val name = "drop.${lam.name}"
        val params = listOf(LowParam("env", LowPtr(null), Ownership.Borrowed))
        builder.position(builder.newLabel("entry"))
        val env = LowParamRef(0, LowPtr(null))
        val capBase = if (lam.hasNl) 1 else 0
        lam.expr.captures.forEachIndexed { i, cap ->
            if (isObj(cap.type)) {
                val ty = lowTypeOf(cap.type)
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
        val coreFn = funByName[fnName] ?: error("CoreToLow: 未知函数 $fnName")
        val sig = sigs[fnName] ?: error("CoreToLow: 未知函数签名 $fnName")
        val name = "adapter.${fnName}.${adapterCounter++}"
        val params = listOf(LowParam("env", LowPtr(null), Ownership.Borrowed)) +
            sig.params.map { LowParam(it.name, it.type, it.ownership) }
        val lowering = newAdapterLowering(coreFn, sigs)
        val fn = lowering.runAdapter(name, params, sig)
        extraFns += fn
        return LowFuncRef(name, LowFunc(params.map { it.type }, sig.ret))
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
                callee = LowFuncRef(coreFun!!.decl.name, LowFunc(sig.params.map { it.type }, sig.ret)),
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
