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
import lang.core.CoreWhileStmt
import lang.core.CoreZeroExpr
import lang.core.ExitEffect
import lang.core.CoreFrameRef
import lang.core.FunctionFrame
import lang.core.InlinePolicy
import lang.core.LambdaFrame

/**
 * Core AST -> Low-level AST 的入口。
 *
 * 已支持的最小下降：
 * - 参数与局部绑定使用 alloca 槽位，变量读写通过 load / store；
 * - 常量、名字、算术、比较、直接调用、一元负号；
 * - `CoreMultiBranch` / `while` / `break` -> 基本块 + `LowCondBr` / `LowBr`；
 * - 字段与 `[]i32` 下标 -> `LowGep` + load / store；
 * - 当前具名函数的 `CoreExitStmt`（Success / Fail）-> `LowReturn`；
 * - Result：`LowResult` 表示、构造（fail 出口与 `Result::ok` / `err`）、tag / 载荷读取；
 *   flat variant（含表 enum）的 tag 直接用值本身。
 *
 * 暂不支持：lambda / 闭包、非局部退出、`&&` / `||`、间接调用、非 `[]i32` 数组、
 * boxed variant 的 tag / 载荷、向量。准确状态以 docs/low-level-ast.md 为准。
 */
class CoreToLow {
    private data class Sig(
        val params: List<LowParam>,
        val ret: LowType?,
    )

    /** 表达式求值结果：owned 表示调用方拿到的是新引用（需要时可直接转移）。 */
    private data class LV(val value: LowValue, val owned: Boolean)

    /** var / mut 参数的回写计划：本地槽、调用方槽地址与提交策略。 */
    private class InoutParam(
        val name: String,
        /** 登记时的本地槽（shadowed 绑定不得干扰写回）。 */
        val localSlot: LowTemp,
        val callerAddr: LowValue,
        val ty: LowType,
        val sema: SemaType?,
        /** mut 的修改在失败路径也提交；var 失败不提交。 */
        val alwaysCommit: Boolean,
    )

    /** lambda 下降上下文：名字、返回类型与捕获槽位。 */
    private class LambdaCtx(
        val expr: CoreLambdaExpr,
        val name: String,
        val retType: LowType?,
        val captureIndex: Map<String, Int>,
        /** 非局部退出：env[0] 是目标帧 NlRet 指针，捕获从槽 1 起。 */
        val hasNl: Boolean = false,
        /** 目标帧的 NlRet 结构（GEP 寻址用）。 */
        val nlType: LowStruct? = null,
    )

    private var tempId = 0
    private var labelId = 0

    private var structDecls: Map<String, StructDecl> = emptyMap()
    private var structTypes: Map<String, LowStruct> = emptyMap()
    private var structFieldIndex: Map<String, Map<String, Int>> = emptyMap()
    private var flatVariants: Set<String> = emptySet()
    private var flatStructs: Set<String> = emptySet()
    private var structIds: Map<String, Int> = emptyMap()
    private var variantDecls: Map<String, VariantTypeDecl> = emptyMap()

    /** 表 enum 声明（列访问下降用）。 */
    private var enumTables: Map<String, EnumDecl> = emptyMap()

    /** 程序中是否存在带非局部退出的 lambda（决定是否生成 pending 全局与调用点检查）。 */
    private var programHasNl: Boolean = false

    private fun programHasNonLocalExit(program: CoreProgram): Boolean =
        program.functions.any { nlBlockHas(it.body) }

    private fun nlBlockHas(b: CoreBlock): Boolean = b.stmts.any(::nlStmtHas)

    private fun nlStmtHas(s: CoreStmt): Boolean = when (s) {
        is CoreBindStmt -> nlExprHas(s.value)
        is CoreAssignStmt -> nlExprHas(s.value)
        is CoreMultiBranch -> s.branches.any { nlExprHas(it.cond) || nlBlockHas(it.block) } ||
            s.elseBlock?.let(::nlBlockHas) == true

        is CoreWhileStmt -> nlExprHas(s.cond) || nlBlockHas(s.body)
        is CoreScopeStmt -> nlBlockHas(s.block)
        is CoreExitStmt -> s.value?.let(::nlExprHas) == true
        is CoreExprStmt -> nlExprHas(s.expr)
        else -> false
    }

    private fun nlExprHas(e: CoreExpr): Boolean = when (e) {
        is CoreLambdaExpr -> e.hasNonLocalExit || nlBlockHas(e.body) || e.tailExpr?.let(::nlExprHas) == true
        is CoreBlockExpr -> nlBlockHas(e.block)
        is CoreCallExpr -> nlExprHas(e.callee) || e.args.any(::nlExprHas)
        is CoreBinaryExpr -> nlExprHas(e.left) || nlExprHas(e.right)
        is CoreUnaryMinus -> nlExprHas(e.inner)
        is CoreCastExpr -> nlExprHas(e.inner)
        is CoreFieldExpr -> nlExprHas(e.receiver)
        is CoreIndexExpr -> nlExprHas(e.receiver) || nlExprHas(e.index)
        is CoreTagExpr -> nlExprHas(e.value)
        is CorePayloadExpr -> nlExprHas(e.value)
        is CoreMatchExpr -> nlExprHas(e.scrutinee) || e.arms.any { nlExprHas(it.result) }
        is CoreCatchExpr -> nlExprHas(e.left) || nlExprHas(e.right)
        is CoreIfExpr -> nlExprHas(e.cond) || nlBlockHas(e.thenBlock) || e.elseBlock?.let(::nlBlockHas) == true
        is CoreNewExpr -> e.fields.any { nlExprHas(it.second) }
        else -> false
    }

    /** boxed variant 的 rt 槽位数：有载荷 2（tag + payload），无载荷 1。 */
    private var variantSlotCount: Map<String, Int> = emptyMap()

    /** lambda / drop / adapter 等下降期生成的附属函数。 */
    private val extraFns = mutableListOf<LowFunction>()
    private var funByName: Map<String, CoreFunction> = emptyMap()
    private var lambdaCounter = 0
    private var adapterCounter = 0

    /** 字符串字节全局（值 -> 全局名）；`LowModule.globals` 的内容来源之一。 */
    private val stringGlobals = linkedMapOf<String, String>()
    private var stringCounter = 0

    fun lower(program: CoreProgram): LowModule {
        tempId = 0
        labelId = 0
        stringCounter = 0
        stringGlobals.clear()
        lambdaCounter = 0
        adapterCounter = 0
        extraFns.clear()
        funByName = program.functions.associateBy { it.decl.name }
        programHasNl = programHasNonLocalExit(program)
        flatVariants = program.flatVariants
        flatStructs = program.flat
        structDecls = program.decls.filterIsInstance<StructDecl>().associateBy { it.name }
        variantDecls = program.decls.filterIsInstance<VariantTypeDecl>().associateBy { it.name }
        enumTables = program.decls.filterIsInstance<EnumDecl>().associateBy { it.name }
        // struct 与 variant 共享 rt 类型 id 空间（按声明顺序编号）。
        structIds = buildMap {
            var id = 0
            for (d in program.decls) {
                when (d) {
                    is StructDecl, is VariantTypeDecl -> put(d.name, id++)
                    else -> Unit
                }
            }
        }
        variantSlotCount = variantDecls.mapValues { (_, d) ->
            if (d.variants.any { it.payload != null }) 2 else 1
        }
        structTypes = structDecls.mapValues { (name, decl) ->
            LowStruct(name, decl.fields.map { fieldLowType(it.type) })
        }
        structFieldIndex = structDecls.mapValues { (_, decl) ->
            decl.fields.mapIndexed { index, field -> field.name to index }.toMap()
        }
        val sigs = program.functions.associate { it.decl.name to signature(it) }
        val functions = program.functions.map { lowerFunction(it, sigs) }
        val globals = mutableListOf<LowGlobal>()
        globals += stringGlobals.map { (value, name) ->
            LowGlobal(name, LowPtr(null), LowConstString(value))
        }
        if (programHasNl) {
            globals += LowGlobal("rt_nl_pending", LowI32, LowConstInt(0L, LowI32))
        }
        return LowModule(globals = globals, functions = functions + extraFns)
    }

    private fun signature(coreFun: CoreFunction): Sig = Sig(
        params = coreFun.decl.params.map { param ->
            val ty = lowTypeOf(param.type)
            // var / mut 参数传绑定槽地址（inout ABI：本地副本 + 条件回写）。
            val effective = if (param.kind == BindKind.Var || param.kind == BindKind.Mut) LowPtr(ty) else ty
            LowParam(
                name = param.name,
                type = effective,
                ownership = ownershipOf(param.kind),
            )
        },
        ret = coreFun.decl.returnType
            ?.takeUnless(::isVoidType)
            ?.let(::lowTypeOf),
    )

    private fun lowerFunction(coreFun: CoreFunction, sigs: Map<String, Sig>): LowFunction {
        val sig = sigs.getValue(coreFun.decl.name)
        val lowering = FunctionLowering(coreFun, sigs)
        return lowering.run(sig)
    }

    private inner class FunctionLowering(
        private val coreFun: CoreFunction?,
        private val sigs: Map<String, Sig>,
        private val lambdaCtx: LambdaCtx? = null,
    ) {
        private val slots = mutableMapOf<String, LowTemp>()
        /** 循环出口与压栈时的作用域深度（break 释放循环体内的 owned 绑定）。 */
        private val loopEnds = ArrayDeque<Pair<String, Int>>()
        private val builder = Builder(coreFun?.decl?.name ?: lambdaCtx!!.name)
        private lateinit var sig: Sig

        /** 当前函数的返回类型（具名函数或 lambda；lambda 的 Unit 返回就是 null）。 */
        private val currentRet: LowType?
            get() = if (lambdaCtx != null) lambdaCtx.retType else sig.ret

        /**
         * owned 绑定的作用域栈（对象与带载荷的 Result）；帧内按绑定序逆序释放。
         * 参数是借用（borrow ABI），不登记。
         */
        private val ownedScopes = ArrayDeque<MutableList<Triple<String, LowType, SemaType>>>()

        /** var / mut 参数的回写计划登记（见外层 InoutParam）。 */
        private val inoutParams = mutableListOf<InoutParam>()

        /**
         * 本函数作为非局部退出目标时的 NlRet 帧（{pending, value?}，GEP 槽寻址）。
         * 非局部 return 写入它并置模块 pending；调用点检查发现 pending 且本帧命中时消费。
         */
        private var currentNl: LowTemp? = null
        private var currentNlType: LowStruct? = null

        /** lambda 体内：从 env[0] 读到的目标帧指针（外层逐层传递）。 */
        private var lambdaNl: LowValue? = null

        private fun nlPtrFor(frameId: Int): LowValue? {
            if (lambdaCtx != null) return lambdaNl
            if (coreFun?.frameId == frameId) return currentNl
            return null
        }

        /** NlRet 结构：槽 0 = pending(i32)，有返回值时槽 1 = 值。 */
        private fun nlRetType(ret: LowType?): LowStruct = LowStruct(
            "NlRet",
            if (ret == null) listOf(LowI32) else listOf(LowI32, ret),
        )

        fun run(sig: Sig): LowFunction {
            this.sig = sig
            builder.position(builder.newLabel("entry"))
            coreFun!!.decl.params.forEachIndexed { index, param ->
                if (isVoidType(param.type)) return@forEachIndexed
                val ty = lowTypeOf(param.type)
                if (param.kind == BindKind.Var || param.kind == BindKind.Mut) {
                    // inout：参数是调用方槽地址。可失败函数的 var 对象参数入口克隆
                    // （变异独立于调用方，失败即丢弃，这是 skip 免 COW 的前提）；
                    // 其余对象参数 retain 共享，mut 的修改对调用方可见。
                    val callerAddr = LowParamRef(index, LowPtr(ty))
                    val local = builder.alloca(ty, param.name)
                    slots[param.name] = local
                    val loaded = builder.temp(ty)
                    builder.emit(LowLoad(loaded, callerAddr, ty))
                    val sema = semaOfTypeAst(param.type)
                    var v: LowValue = loaded
                    if (sema != null && isObj(sema)) {
                        if (param.kind == BindKind.Var && this.sig.ret is LowResult) {
                            val cloned = builder.temp(ty)
                            builder.emit(LowClone(cloned, loaded, ty))
                            v = cloned
                        } else {
                            retain(loaded, ty)
                        }
                    }
                    builder.emit(LowStore(local, v))
                    inoutParams += InoutParam(
                        name = param.name,
                        localSlot = local,
                        callerAddr = callerAddr,
                        ty = ty,
                        sema = sema,
                        alwaysCommit = param.kind == BindKind.Mut,
                    )
                } else {
                    val slot = builder.alloca(ty, param.name)
                    slots[param.name] = slot
                    builder.emit(LowStore(slot, LowParamRef(index, ty)))
                }
            }
            maybeAllocNlFrame()
            lowerBlock(coreFun.body)
            if (!builder.terminated()) {
                // 隐式返回：void 函数没有显式 CoreExitStmt，inout 提交与释放在此收尾。
                commitInout(success = true)
                releaseAllOwned()
            }
            builder.finish(sig.ret)
            return LowFunction(
                name = coreFun.decl.name,
                params = sig.params,
                ret = sig.ret,
                frameId = coreFun.frameId,
                blocks = builder.build(),
                isClosureBody = false,
            )
        }

        /** lambda 体下降：entry 把捕获快照进本地槽（引用归 env，不登记释放），参数从 1 号起。 */
        fun runLambda(): LowFunction {
            val lam = lambdaCtx!!
            val params = listOf(LowParam("env", LowPtr(null), Ownership.Borrowed)) +
                lam.expr.params.map { (n, t) -> LowParam(n, lowTypeOf(t), Ownership.Borrowed) }
            builder.position(builder.newLabel("entry"))
            val env = LowParamRef(0, LowPtr(null))
            val capBase = if (lam.hasNl) 1 else 0
            if (lam.hasNl && lam.nlType != null) {
                val nlTy = LowPtr(lam.nlType)
                val nl = builder.temp(nlTy)
                builder.emit(LowEnvLoad(nl, env, 0, nlTy))
                lambdaNl = nl
            }
            lam.expr.captures.forEachIndexed { i, cap ->
                val ty = lowTypeOf(cap.type)
                val local = builder.alloca(ty, cap.name)
                slots[cap.name] = local
                val v = builder.temp(ty)
                builder.emit(LowEnvLoad(v, env, i + capBase, ty))
                builder.emit(LowStore(local, v))
            }
            lam.expr.params.forEachIndexed { i, (pname, pty) ->
                val ty = lowTypeOf(pty)
                val slot = builder.alloca(ty, pname)
                slots[pname] = slot
                builder.emit(LowStore(slot, LowParamRef(i + 1, ty)))
            }
            lowerBlock(lam.expr.body)
            if (!builder.terminated()) {
                val tail = lam.expr.tailExpr
                var v: LV? = null
                if (tail != null) {
                    v = lowerExpr(tail)
                    if (!v.owned) {
                        if (tail.type is SemaType.Or && lowTypeOf(tail.type) is LowResult) {
                            retainResult(v.value, lowTypeOf(tail.type) as LowResult, tail.type as SemaType.Or)
                        } else if (isObj(tail.type)) {
                            retain(v.value, lowTypeOf(tail.type))
                        }
                    }
                }
                releaseAllOwned()
                builder.terminate(LowReturn(v?.value))
            }
            builder.finish(lam.retType)
            return LowFunction(
                name = lam.name,
                params = params,
                ret = lam.retType,
                frameId = lam.expr.frameId,
                blocks = builder.build(),
                isClosureBody = true,
            )
        }

        /** 托管对象类型：进入 rc 世界的值。struct 一律走运行时对象（flat 布局优化属后端）。 */
        private fun isObj(type: SemaType): Boolean = when (type) {
            SemaType.Str, SemaType.ArrayI32 -> true
            is SemaType.Struct -> true
            is SemaType.Variant -> type.name !in flatVariants
            is SemaType.Or -> false
            else -> false
        }

        private fun rtFun(ret: LowType?, vararg params: LowType) =
            LowFunc(params.toList(), ret)

        private fun callRt(result: LowTemp?, name: String, fn: LowFunc, args: List<LowValue>): LowValue {
            builder.emit(LowCall(result, LowFuncRef(name, fn), args))
            return result ?: LowUnitValue
        }

        /** 运行时对象的构造：`CoreNewExpr`（struct）。字段语义直接取字段表达式类型。 */
        private fun lowerNew(expr: CoreNewExpr): LV {
            val decl = structDecls.getValue(expr.typeName)
            val fieldSema = expr.fields.associate { (name, e) -> name to e.type }
            // 求值全部字段；obj 字段按值语义接管（owned 转移 / borrow retain）。
            val values = LinkedHashMap<String, LowValue>()
            val ownedFields = HashMap<String, Boolean>()
            for ((name, e) in expr.fields) {
                val v = lowerExpr(e)
                values[name] = v.value
                ownedFields[name] = v.owned && isObj(fieldSema.getValue(name))
                // 不在此 retain：对象字段经 set_slot_obj 内部 retain 完成接管。
            }
            val id = structIds.getValue(expr.typeName)
            val hasObj = decl.fields.any { isObj(fieldSema[it.name] ?: SemaType.Unit) }
            val obj: LowValue = if (!hasObj) {
                val t = builder.temp(objPtr)
                callRt(
                    t, "rt_new_record", rtFun(objPtr, LowI32, LowI32),
                    listOf(
                        LowConstInt(id.toLong(), LowI32),
                        LowConstInt(decl.fields.size.toLong(), LowI32),
                    ),
                )
            } else {
                var mask = 0
                decl.fields.forEachIndexed { i, f ->
                    if (isObj(fieldSema[f.name] ?: SemaType.Unit)) mask = mask or (1 shl i)
                }
                val t = builder.temp(objPtr)
                callRt(
                    t, "rt_new_mixed", rtFun(objPtr, LowI32, LowI32, LowI32),
                    listOf(
                        LowConstInt(id.toLong(), LowI32),
                        LowConstInt(decl.fields.size.toLong(), LowI32),
                        LowConstInt(mask.toLong(), LowI32),
                    ),
                )
            }
            decl.fields.forEachIndexed { i, f ->
                val v = values[f.name] ?: zeroValue(LowI32)
                val fs = fieldSema[f.name] ?: SemaType.Unit
                if (isObj(fs)) {
                    // set_slot_obj 内部 retain 新值即完成接管；
                    // owned 临时（构造 / move）转移后归还多余的一份。
                    callRt(null, "rt_set_slot_obj", rtFun(null, objPtr, LowI32, objPtr), listOf(obj, LowConstInt(i.toLong(), LowI32), v))
                    if (ownedFields[f.name] == true) release(v, objPtr)
                } else if (hasObj) {
                    callRt(null, "rt_set_slot_i32", rtFun(null, objPtr, LowI32, LowI32), listOf(obj, LowConstInt(i.toLong(), LowI32), v))
                } else {
                    // 纯标量 record 是紧凑 i32 布局，走 i32_field 系列。
                    callRt(null, "rt_set_i32_field", rtFun(null, objPtr, LowI32, LowI32), listOf(obj, LowConstInt(i.toLong(), LowI32), v))
                }
            }
            return LV(obj, true)
        }

        private val objPtr: LowType get() = LowPtr(null)


        private fun retain(value: LowValue, type: LowType) {
            builder.emit(LowRetain(value, type))
        }

        /** 丢弃 owned 临时：对象直接释放，Result 释放有效载荷分支。 */
        private fun dropOwnedTemp(v: LV, sema: SemaType) {
            if (!v.owned || sema == SemaType.Unit) return
            val ty = lowTypeOf(sema)
            if (ty is LowResult && sema is SemaType.Or) {
                releaseResult(v.value, ty, sema)
            } else if (isObj(sema)) {
                release(v.value, ty)
            } else if (sema is SemaType.Fun) {
                // 闭包是 rt 堆对象（RT_CLOSURE 的 free 自带 env 回收）。
                release(v.value, LowPtr(null))
            }
        }

        private fun release(value: LowValue, type: LowType) {
            builder.emit(LowRelease(value, type))
        }

        /**
         * 绑定按值语义接管：owned 直接转移，borrow 拷贝一份。
         * 对象 retain；Result 聚合按值拷贝时 retain 有效载荷（对应释放时的分支 release）。
         */
        private fun takeOwnership(v: LV, sema: SemaType): LowValue {
            if (!v.owned) {
                val ty = lowTypeOf(sema)
                if (isObj(sema)) {
                    retain(v.value, ty)
                } else if (sema is SemaType.Or && ty is LowResult) {
                    retainResult(v.value, ty, sema)
                }
            }
            return v.value
        }

        private fun releaseBinding(name: String, type: LowType, sema: SemaType) {
            val slot = slots[name] ?: return
            val v = builder.temp(type)
            builder.emit(LowLoad(v, slot, type))
            if (type is LowResult && sema is SemaType.Or) {
                releaseResult(v, type, sema)
            } else {
                release(v, type)
            }
        }

        /** 弹出并逆序释放当前帧的 owned 绑定。 */
        private fun releaseFrame() {
            val frame = ownedScopes.removeLast()
            for ((name, ty, sema) in frame.asReversed()) releaseBinding(name, ty, sema)
        }

        /** 释放 Result 的有效载荷分支；纯标量载荷的 Result 无所有权动作。 */
        private fun releaseResult(value: LowValue, type: LowResult, sema: SemaType.Or) {
            if (!isObj(sema.ok) && !isObj(sema.err)) return
            val addr = addressOf(value, type)
            val tagPtr = builder.temp(LowPtr(LowI32))
            builder.emit(LowGep(tagPtr, addr, listOf(LowConstInt(0L, LowI32))))
            val tag = builder.temp(LowI32)
            builder.emit(LowLoad(tag, tagPtr, LowI32))
            releaseResultByTag(addr, type, sema, tag)
        }

        /** 按 tag 分支释放字段 1 / 2（三块）。 */
        private fun releaseResultByTag(addr: LowValue, type: LowResult, sema: SemaType.Or, tag: LowValue) {
            val condT = builder.temp(LowI1)
            builder.emit(LowCmp(condT, LowCmpPred.Eq, tag, LowConstInt(1L, LowI32)))
            val okBB = builder.newLabel("res.ok")
            val errBB = builder.newLabel("res.err")
            val endBB = builder.newLabel("res.end")
            builder.terminate(LowCondBr(condT, okBB, emptyList(), errBB, emptyList()))
            builder.position(okBB)
            if (isObj(sema.ok)) releaseCell(addr, type.ok, 1L)
            builder.terminate(LowBr(endBB, emptyList()))
            builder.position(errBB)
            if (isObj(sema.err)) releaseCell(addr, type.err, 2L)
            builder.terminate(LowBr(endBB, emptyList()))
            builder.position(endBB)
        }

        private fun releaseCell(addr: LowValue, cellType: LowType, index: Long) {
            val ptr = builder.temp(LowPtr(cellType))
            builder.emit(LowGep(ptr, addr, listOf(LowConstInt(index, LowI32))))
            val v = builder.temp(cellType)
            builder.emit(LowLoad(v, ptr, cellType))
            release(v, cellType)
        }

        /** 拷贝 Result：retain 有效载荷分支（透传返回等场景）。 */
        private fun retainResult(value: LowValue, type: LowResult, sema: SemaType.Or) {
            if (!isObj(sema.ok) && !isObj(sema.err)) return
            val addr = addressOf(value, type)
            val tagPtr = builder.temp(LowPtr(LowI32))
            builder.emit(LowGep(tagPtr, addr, listOf(LowConstInt(0L, LowI32))))
            val tag = builder.temp(LowI32)
            builder.emit(LowLoad(tag, tagPtr, LowI32))
            val condT = builder.temp(LowI1)
            builder.emit(LowCmp(condT, LowCmpPred.Eq, tag, LowConstInt(1L, LowI32)))
            val okBB = builder.newLabel("res.ret.ok")
            val errBB = builder.newLabel("res.ret.err")
            val endBB = builder.newLabel("res.ret.end")
            builder.terminate(LowCondBr(condT, okBB, emptyList(), errBB, emptyList()))
            builder.position(okBB)
            if (isObj(sema.ok)) {
                val (ptr, v) = loadCell(addr, type.ok, 1L)
                retain(v, type.ok)
            }
            builder.terminate(LowBr(endBB, emptyList()))
            builder.position(errBB)
            if (isObj(sema.err)) {
                val (ptr, v) = loadCell(addr, type.err, 2L)
                retain(v, type.err)
            }
            builder.terminate(LowBr(endBB, emptyList()))
            builder.position(endBB)
        }

        private fun loadCell(addr: LowValue, cellType: LowType, index: Long): Pair<LowValue, LowValue> {
            val ptr = builder.temp(LowPtr(cellType))
            builder.emit(LowGep(ptr, addr, listOf(LowConstInt(index, LowI32))))
            val v = builder.temp(cellType)
            builder.emit(LowLoad(v, ptr, cellType))
            return ptr to v
        }

        /** 变异基址：按需 COW 并写回绑定槽；skip（唯一引用）直接用当前值。
         *  嵌套变异（struct 字段里的数组）走 rt_cow_slot：槽内对象按需复制并更新槽。 */
        private fun mutationBase(recv: CoreLValue, assign: CoreAssignStmt): LowValue {
            if (recv is CoreFieldLValue) {
                val outer = mutationBase(recv.receiver, assign)
                val index = fieldIndexOf(recv.receiver, recv.field)
                val t = builder.temp(objPtr)
                callRt(
                    t, "rt_cow_slot", rtFun(objPtr, objPtr, LowI32),
                    listOf(outer, LowConstInt(index.toLong(), LowI32)),
                )
                return t
            }
            val nameLv = recv as? CoreNameLValue
                ?: error("CoreToLow: 变异接收者必须是绑定")
            val sema = nameLv.symbol?.type ?: error("CoreToLow: 变异接收者缺少符号")
            if (!isObj(sema)) error("CoreToLow: 只对托管对象做 COW 变异")
            val ty = lowTypeOf(sema)
            val slot = slots.getValue(nameLv.name)
            val cur = builder.temp(ty)
            builder.emit(LowLoad(cur, slot, ty))
            // mut 是别名语义：变异直接改共享对象；var 按需 COW。
            val kind = (nameLv.symbol as? LocalSymbol)?.kind
            if (kind == BindKind.Mut || skipCow(assign)) return cur
            val cowed = builder.temp(ty)
            builder.emit(LowCow(cowed, cur, ty))
            builder.emit(LowStore(slot, cowed))
            return cowed
        }

        private fun skipCow(assign: CoreAssignStmt): Boolean {
            // 只信 normal 变体：unique.skip 仅在调用点走 unique 版本（实参引用转移）时成立，
            // Low 层是单一函数体，一律按保守版本判定；共享对象上的变异必须 COW。
            val fn = coreFun ?: return false
            return assign in fn.normal.skip
        }

        private fun fieldSemaOf(receiver: CoreLValue, field: String): SemaType {
            val structName = structNameOf(receiver) ?: error("CoreToLow: 字段接收者不是 struct")
            val decl = structDecls.getValue(structName)
            val ast = decl.fields.firstOrNull { it.name == field }?.type
                ?: error("CoreToLow: struct $structName 没有字段 $field")
            return semaOfTypeAst(ast) ?: SemaType.I32
        }

        /**
         * 退出路径（return / fail）释放全部活跃帧。
         * 词法帧随后恢复：fallthrough 路径的绑定仍由各块结束负责释放，
         * 两条路径各释放一次，引用计数保持平衡。
         */
        private fun releaseAllOwned() {
            val snapshot = ownedScopes.toList()
            while (ownedScopes.isNotEmpty()) releaseFrame()
            ownedScopes.addAll(snapshot)
        }

        private fun lowerBlock(block: CoreBlock) {
            val depth = ownedScopes.size
            ownedScopes.addLast(mutableListOf())
            for (stmt in block.stmts) {
                if (builder.terminated()) break
                lowerStmt(stmt)
            }
            if (!builder.terminated()) {
                releaseFrame()
            }
            // 栈平衡：退出 / break 路径可能已释放并弹出更深的帧。
            while (ownedScopes.size > depth) ownedScopes.removeLast()
        }

        private fun lowerStmt(stmt: CoreStmt) {
            when (stmt) {
                is CoreBindStmt -> {
                    // void 值也必须求值（调用副作用）；只是不需要槽位。
                    val v = lowerExpr(stmt.value)
                    if (!isVoidType(stmt.value.type)) {
                        val sema = stmt.value.type
                        // 借用绑定（match 载荷等）不接管引用：直接存值，不参与释放。
                        val value = if (stmt.owned) takeOwnership(v, sema) else v.value
                        val slot = builder.alloca(lowTypeOf(sema), stmt.name)
                        slots[stmt.name] = slot
                        if (stmt.owned && (isObj(sema) || sema is SemaType.Or)) {
                            ownedScopes.last() += Triple(stmt.name, lowTypeOf(sema), sema)
                        }
                        builder.emit(LowStore(slot, value))
                    }
                }

                is CoreAssignStmt -> {
                    when (val t = stmt.target) {
                        is CoreNameLValue -> {
                            val slot = slots[t.name]
                                ?: error("CoreToLow: 未知赋值目标 ${t.name}")
                            val v = lowerExpr(stmt.value)
                            val sema = stmt.value.type
                            if (isObj(sema)) {
                                // 值语义覆盖：先释放槽里的旧引用，再接管新值。
                                val ty = lowTypeOf(sema)
                                val old = builder.temp(ty)
                                builder.emit(LowLoad(old, slot, ty))
                                release(old, ty)
                                builder.emit(LowStore(slot, takeOwnership(v, sema)))
                            } else if (sema is SemaType.Or && lowTypeOf(sema) is LowResult) {
                                val ty = lowTypeOf(sema) as LowResult
                                val old = builder.temp(ty)
                                builder.emit(LowLoad(old, slot, ty))
                                releaseResult(old, ty, sema)
                                if (!v.owned) retainResult(v.value, ty, sema)
                                builder.emit(LowStore(slot, v.value))
                            } else {
                                builder.emit(LowStore(slot, v.value))
                            }
                        }

                        is CoreIndexLValue -> {
                            // 数组元素写：变异点，先按需 COW。
                            val arr = mutationBase(t.receiver, stmt)
                            val idx = lowerExpr(t.index).value
                            val v = lowerExpr(stmt.value).value
                            callRt(
                                null, "rt_i32_put", rtFun(null, objPtr, LowI32, LowI32),
                                listOf(arr, idx, v),
                            )
                        }

                        is CoreFieldLValue -> {
                            val fieldSema = fieldSemaOf(t.receiver, t.field)
                            val structName = structNameOf(t.receiver)
                                ?: error("CoreToLow: 字段接收者不是 struct")
                            val obj = mutationBase(t.receiver, stmt)
                            val index = fieldIndexOf(t.receiver, t.field)
                            if (isObj(fieldSema)) {
                                val v = lowerExpr(stmt.value)
                                callRt(
                                    null, "rt_set_slot_obj", rtFun(null, objPtr, LowI32, objPtr),
                                    listOf(obj, LowConstInt(index.toLong(), LowI32), v.value),
                                )
                                // set_slot_obj 内部 retain 即接管；owned 临时归还多余一份。
                                if (v.owned) release(v.value, lowTypeOf(fieldSema))
                            } else {
                                val v = lowerExpr(stmt.value).value
                                // mixed 对象用 8 字节槽系；纯标量 record 是紧凑 i32 布局。
                                val fn = if (structIsMixed(structName)) "rt_set_slot_i32" else "rt_set_i32_field"
                                callRt(
                                    null, fn, rtFun(null, objPtr, LowI32, LowI32),
                                    listOf(obj, LowConstInt(index.toLong(), LowI32), v),
                                )
                            }
                        }

                        is CoreDerefLValue -> {
                            val address = lowerExpr(t.expr).value
                            val v = lowerExpr(stmt.value)
                            builder.emit(LowStore(address, v.value))
                        }
                    }
                }

                is CoreExprStmt -> {
                    val v = lowerExpr(stmt.expr)
                    dropOwnedTemp(v, stmt.expr.type)
                }

                is CoreMultiBranch -> lowerMulti(stmt)

                is CoreExitStmt -> lowerExit(stmt)

                is CoreScopeStmt -> lowerBlock(stmt.block)

                is CoreWhileStmt -> lowerWhile(stmt)

                is CoreBreakStmt -> {
                    val (end, depth) = loopEnds.lastOrNull()
                        ?: error("CoreToLow: break 不在循环中")
                    // 循环体内的 owned 绑定随跳出一并释放。
                    while (ownedScopes.size > depth) releaseFrame()
                    builder.terminate(LowBr(end, emptyList()))
                }

                is CoreForStmt -> error("CoreToLow: for 应已由 LowerFor 下降")
            }
        }

        private fun lowerWhile(stmt: CoreWhileStmt) {
            val condLabel = builder.newLabel("while.cond")
            val bodyLabel = builder.newLabel("while.body")
            val endLabel = builder.newLabel("while.end")

            builder.terminate(LowBr(condLabel, emptyList()))
            builder.position(condLabel)
            val cond = lowerExpr(stmt.cond)
            builder.terminate(LowCondBr(cond.value, bodyLabel, emptyList(), endLabel, emptyList()))

            builder.position(bodyLabel)
            loopEnds.addLast(endLabel to ownedScopes.size)
            lowerBlock(stmt.body)
            loopEnds.removeLast()
            if (!builder.terminated()) builder.terminate(LowBr(condLabel, emptyList()))

            builder.position(endLabel)
        }

        private fun lowerFieldAddr(lvalue: CoreFieldLValue): LowValue {
            val base = lowerLValueValue(lvalue.receiver)
            val fieldType = fieldTypeOf(lvalue)
            val index = fieldIndexOf(lvalue.receiver, lvalue.field)
            val ptr = builder.temp(LowPtr(fieldType))
            builder.emit(LowGep(ptr, base, listOf(LowConstInt(index.toLong(), LowI32))))
            return ptr
        }

        private fun lowerIndexAddr(lvalue: CoreIndexLValue): LowValue {
            val base = lowerLValueValue(lvalue.receiver)
            val index = lowerExpr(lvalue.index).value
            val elemType = elemTypeOf(lvalue.receiver)
            val ptr = builder.temp(LowPtr(elemType))
            builder.emit(LowGep(ptr, base, listOf(index)))
            return ptr
        }

        private fun lowerLValueValue(lvalue: CoreLValue): LowValue = when (lvalue) {
            is CoreNameLValue -> {
                val slot = slots[lvalue.name]
                    ?: error("CoreToLow: 未知绑定 ${lvalue.name}")
                val type = lvalueType(lvalue)
                val loaded = builder.temp(type)
                builder.emit(LowLoad(loaded, slot, type))
                loaded
            }

            is CoreFieldLValue -> {
                val addr = lowerFieldAddr(lvalue)
                val type = fieldTypeOf(lvalue)
                val loaded = builder.temp(type)
                builder.emit(LowLoad(loaded, addr, type))
                loaded
            }

            is CoreDerefLValue -> lowerExpr(lvalue.expr).value

            is CoreIndexLValue -> lowerIndexAddr(lvalue)
        }

        private fun lvalueType(lvalue: CoreLValue): LowType = when (lvalue) {
            is CoreNameLValue -> lvalue.symbol?.type?.let(::lowTypeOf) ?: LowPtr(null)
            is CoreFieldLValue -> fieldTypeOf(lvalue)
            is CoreDerefLValue -> LowPtr(null)
            is CoreIndexLValue -> elemTypeOf(lvalue.receiver)
        }

        private fun fieldTypeOf(lvalue: CoreFieldLValue): LowType {
            val structName = structNameOf(lvalue.receiver) ?: error("CoreToLow: 字段接收者不是 struct")
            val index = structFieldIndex[structName]?.get(lvalue.field)
                ?: error("CoreToLow: struct $structName 没有字段 ${lvalue.field}")
            return structTypes.getValue(structName).fields[index]
        }

        private fun fieldIndexOf(receiver: CoreLValue, field: String): Int {
            val structName = structNameOf(receiver) ?: error("CoreToLow: 字段接收者不是 struct")
            return structFieldIndex[structName]?.get(field)
                ?: error("CoreToLow: struct $structName 没有字段 $field")
        }

        private fun structNameOf(lvalue: CoreLValue): String? = when (lvalue) {
            is CoreNameLValue -> (lvalue.symbol?.type as? SemaType.Struct)?.name
            is CoreFieldLValue -> null
            is CoreDerefLValue -> null
            is CoreIndexLValue -> null
        }

        private fun elemTypeOf(receiver: CoreLValue): LowType = when (receiver) {
            is CoreNameLValue -> {
                val type = receiver.symbol?.type
                if (type == SemaType.ArrayI32) LowI32
                else error("CoreToLow: 暂不支持该下标接收者")
            }

            else -> error("CoreToLow: 暂不支持该下标接收者")
        }

        private fun lowerMulti(stmt: CoreMultiBranch) {
            val end = builder.newLabel("multi.end")
            var next = builder.currentLabel()

            for (branch in stmt.branches) {
                builder.position(next)
                val cond = lowerExpr(branch.cond).value
                val body = builder.newLabel("multi.body")
                val cont = builder.newLabel("multi.next")
                builder.terminate(LowCondBr(cond, body, emptyList(), cont, emptyList()))
                builder.position(body)
                lowerBlock(branch.block)
                if (!builder.terminated()) builder.terminate(LowBr(end, emptyList()))
                next = cont
            }

            builder.position(next)
            stmt.elseBlock?.let(::lowerBlock)
            if (!builder.terminated()) builder.terminate(LowBr(end, emptyList()))
            builder.position(end)
        }

        /** 本函数是某个 lambda 的非局部退出目标时，entry 分配 NlRet 帧并清零。 */
        private fun maybeAllocNlFrame() {
            if (coreFun == null || !programHasNl) return
            val isTarget = nlTargets.contains(coreFun.frameId)
            if (!isTarget) return
            val ty = nlRetType(sig.ret)
            val frame = builder.alloca(ty, "nl.frame")
            val pendingPtr = builder.temp(LowPtr(LowI32))
            builder.emit(LowGep(pendingPtr, frame, listOf(LowConstInt(0L, LowI32))))
            builder.emit(LowStore(pendingPtr, LowConstInt(0L, LowI32)))
            currentNl = frame
            currentNlType = ty
        }

        /**
         * 调用点传播检查（程序含非局部 lambda 时在每个直接 / 间接调用后）：
         * pending 未置则继续；本帧命中（NlRet.pending=1）则消费并返回真实结果；
         * 否则丢弃 var 写回、释放本地、返回零值继续上抛。
         */
        private fun propagationCheck(pend: List<Pair<LowValue, SemaType>> = emptyList()) {
            if (!programHasNl || builder.terminated()) return
            val pendingGlobal = LowGlobalRef("rt_nl_pending", LowPtr(LowI32))
            val cont = builder.newLabel("nl.cont")
            val prop = builder.newLabel("nl.prop")
            val pending = builder.temp(LowI32)
            builder.emit(LowLoad(pending, pendingGlobal, LowI32))
            val cond = builder.temp(LowI1)
            builder.emit(LowCmp(cond, LowCmpPred.Ne, pending, LowConstInt(0L, LowI32)))
            builder.terminate(LowCondBr(cond, prop, emptyList(), cont, emptyList()))

            builder.position(prop)
            val nl = currentNl
            if (nl != null) {
                val outerEnd = builder.newLabel("nl.outer")
                val ownPendingPtr = builder.temp(LowPtr(LowI32))
                builder.emit(LowGep(ownPendingPtr, nl, listOf(LowConstInt(0L, LowI32))))
                val own = builder.temp(LowI32)
                builder.emit(LowLoad(own, ownPendingPtr, LowI32))
                val ownCond = builder.temp(LowI1)
                builder.emit(LowCmp(ownCond, LowCmpPred.Ne, own, LowConstInt(0L, LowI32)))
                val ownBB = builder.newLabel("nl.own")
                builder.terminate(LowCondBr(ownCond, ownBB, emptyList(), outerEnd, emptyList()))

                builder.position(ownBB)
                // 消费：清全局 pending，返回 NlRet 值。Result 目标按 ok 位分支写回
                //（ok 提交 / err 回滚，对齐 emit 的 emitResultReturnValue），其余按成功。
                // own 分支接管展开点实参的释放（正常返回后调用点的释放代码不可达）。
                builder.emit(LowStore(pendingGlobal, LowConstInt(0L, LowI32)))
                fun releasePend() {
                    for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
                }
                val ret = currentRet
                if (ret is LowResult) {
                    val valuePtr = builder.temp(LowPtr(ret))
                    builder.emit(LowGep(valuePtr, nl, listOf(LowConstInt(1L, LowI32))))
                    val value = builder.temp(ret)
                    builder.emit(LowLoad(value, valuePtr, ret))
                    val tagPtr = builder.temp(LowPtr(LowI32))
                    builder.emit(LowGep(tagPtr, valuePtr, listOf(LowConstInt(0L, LowI32))))
                    val tag = builder.temp(LowI32)
                    builder.emit(LowLoad(tag, tagPtr, LowI32))
                    val okCond = builder.temp(LowI1)
                    builder.emit(LowCmp(okCond, LowCmpPred.Eq, tag, LowConstInt(1L, LowI32)))
                    val okBB = builder.newLabel("nl.res.ok")
                    val errBB = builder.newLabel("nl.res.err")
                    builder.terminate(LowCondBr(okCond, okBB, emptyList(), errBB, emptyList()))
                    builder.position(okBB)
                    commitInout(success = true)
                    releaseAllOwned()
                    releasePend()
                    builder.terminate(LowReturn(value))
                    builder.position(errBB)
                    commitInout(success = false)
                    releaseAllOwned()
                    releasePend()
                    builder.terminate(LowReturn(value))
                } else {
                    commitInout(success = true)
                    releaseAllOwned()
                    releasePend()
                    if (ret == null) {
                        builder.terminate(LowReturn(null))
                    } else {
                        val valuePtr = builder.temp(LowPtr(ret))
                        builder.emit(LowGep(valuePtr, nl, listOf(LowConstInt(1L, LowI32))))
                        val value = builder.temp(ret)
                        builder.emit(LowLoad(value, valuePtr, ret))
                        builder.terminate(LowReturn(value))
                    }
                }

                builder.position(outerEnd)
                propagateReturn(pend)
            } else {
                propagateReturn(pend)
            }
            builder.position(cont)
        }

        /** 非局部出口正在展开当前帧：不提交 inout（归还引用）、释放本地与展开点实参、返回零值上抛。 */
        private fun propagateReturn(pend: List<Pair<LowValue, SemaType>> = emptyList()) {
            for (p in inoutParams) {
                val cur = builder.temp(p.ty)
                builder.emit(LowLoad(cur, p.localSlot, p.ty))
                if (p.sema != null && isObj(p.sema)) release(cur, p.ty)
            }
            releaseAllOwned()
            for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
            val ret = currentRet
            builder.terminate(LowReturn(ret?.let { zeroValue(it) }))
        }

        /** 本程序中作为非局部退出目标的函数帧（lambda.exitTarget）。 */
        private val nlTargets: Set<Int> by lazy {
            if (!programHasNl) emptySet()
            else collectNlTargets()
        }

        private fun collectNlTargets(): Set<Int> {
            val targets = mutableSetOf<Int>()
            val stmts = ArrayDeque<CoreStmt>()
            val exprs = ArrayDeque<CoreExpr>()
            fun pushBlock(b: CoreBlock) = b.stmts.forEach(stmts::addLast)
            coreFun?.let { pushBlock(it.body) }
            while (stmts.isNotEmpty() || exprs.isNotEmpty()) {
                while (stmts.isNotEmpty()) {
                    when (val s = stmts.removeLast()) {
                        is CoreBindStmt -> exprs.addLast(s.value)
                        is CoreAssignStmt -> exprs.addLast(s.value)
                        is CoreMultiBranch -> {
                            s.branches.forEach { exprs.addLast(it.cond); pushBlock(it.block) }
                            s.elseBlock?.let(::pushBlock)
                        }

                        is CoreWhileStmt -> { exprs.addLast(s.cond); pushBlock(s.body) }
                        is CoreScopeStmt -> pushBlock(s.block)
                        is CoreExitStmt -> s.value?.let(exprs::addLast)
                        is CoreExprStmt -> exprs.addLast(s.expr)
                        else -> Unit
                    }
                }
                while (exprs.isNotEmpty()) {
                    when (val e = exprs.removeLast()) {
                        is CoreLambdaExpr -> {
                            // exitTarget 是无条件填充的元数据：只有真实非局部退出才建立目标帧。
                            if (e.hasNonLocalExit) e.exitTarget?.let { targets += it.frameId }
                            pushBlock(e.body)
                            e.tailExpr?.let(exprs::addLast)
                        }

                        is CoreBlockExpr -> pushBlock(e.block)
                        is CoreCallExpr -> { exprs.addLast(e.callee); e.args.forEach(exprs::addLast) }
                        is CoreBinaryExpr -> { exprs.addLast(e.left); exprs.addLast(e.right) }
                        is CoreUnaryMinus -> exprs.addLast(e.inner)
                        is CoreCastExpr -> exprs.addLast(e.inner)
                        is CoreFieldExpr -> exprs.addLast(e.receiver)
                        is CoreIndexExpr -> { exprs.addLast(e.receiver); exprs.addLast(e.index) }
                        is CoreMatchExpr -> { exprs.addLast(e.scrutinee); e.arms.forEach { exprs.addLast(it.result) } }
                        is CoreCatchExpr -> { exprs.addLast(e.left); exprs.addLast(e.right) }
                        is CoreIfExpr -> { exprs.addLast(e.cond); pushBlock(e.thenBlock); e.elseBlock?.let(::pushBlock) }
                        is CoreNewExpr -> e.fields.forEach { exprs.addLast(it.second) }
                        else -> Unit
                    }
                }
            }
            return targets
        }

        /**
         * var / mut 参数的提交：提交时释放调用方槽旧值并把本地当前值转移过去；
         * 不提交（var 的失败路径）则归还本地副本的引用。mut 的修改总是提交。
         */
        private fun commitInout(success: Boolean) {
            for (p in inoutParams) {
                val cur = builder.temp(p.ty)
                builder.emit(LowLoad(cur, p.localSlot, p.ty))
                val commit = success || p.alwaysCommit
                val obj = p.sema != null && isObj(p.sema!!)
                if (commit) {
                    if (obj) {
                        val old = builder.temp(p.ty)
                        builder.emit(LowLoad(old, p.callerAddr, p.ty))
                        release(old, p.ty)
                    }
                    builder.emit(LowStore(p.callerAddr, cur))
                } else if (obj) {
                    release(cur, p.ty)
                }
            }
        }

        private fun lowerExit(stmt: CoreExitStmt) {
            val target = stmt.target
            val isFunExit = target is FunctionFrame && coreFun != null && target.frameId == coreFun.frameId
            val isLambdaExit = target is LambdaFrame && lambdaCtx != null && target.frameId == lambdaCtx.expr.frameId
            if (!isFunExit && !isLambdaExit) {
                return lowerNonLocalExit(stmt, target)
            }
            commitInout(stmt.effect == ExitEffect.Success)
            val value = stmt.value
            val resultType = currentRet as? LowResult
            if (resultType != null) {
                val lv = if (value == null || isVoidType(value.type)) null else lowerExpr(value)
                // `return g()` 且 g 也返回同类型 Result 时，直接返回已有 Result。
                if (stmt.effect == ExitEffect.Success && lv != null && lowTypeOf(value!!.type) == resultType) {
                    val orTy = value.type as? SemaType.Or
                    if (!lv.owned && orTy != null) retainResult(lv.value, resultType, orTy)
                    releaseAllOwned()
                    builder.terminate(LowReturn(lv.value))
                } else {
                    val ok = stmt.effect == ExitEffect.Success
                    val payloadSema = if (value != null && !isVoidType(value.type)) value.type else null
                    val result = buildResult(resultType, ok, lv, payloadSema)
                    releaseAllOwned()
                    builder.terminate(LowReturn(result))
                }
                return
            }
            if (stmt.effect != ExitEffect.Success) {
                error("CoreToLow: 非 Result 函数不能 fail")
            }
            if (value == null || isVoidType(value.type)) {
                releaseAllOwned()
                builder.terminate(LowReturn(null))
            } else {
                val lv = lowerExpr(value)
                // 返回 borrow 的对象值时拷贝一份；owned（move / 构造 / 调用）直接转移。
                if (!lv.owned && isObj(value.type)) retain(lv.value, lowTypeOf(value.type))
                releaseAllOwned()
                builder.terminate(LowReturn(lv.value))
            }
        }

        /**
         * lambda 创建（P3）：lambda lifting 成独立低层函数（env 在 0 号参数），
         * 捕获快照进 env（对象 retain 一份，引用归 env），对象捕获配 drop 函数。
         */
        private fun lowerLambdaCreate(expr: CoreLambdaExpr): LV {
            // exitTarget 是无条件填充的元数据；真实标志是 hasNonLocalExit。
            // 嵌套 lambda 的非局部 return 指向同一具名函数，需要沿 env 链传递 nl 槽。
            val hasNl = expr.hasNonLocalExit || nlBlockHas(expr.body)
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
            val body = FunctionLowering(coreFun = null, sigs = sigs, lambdaCtx = ctx).runLambda()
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
        private fun dropFunctionFor(ctx: LambdaCtx): LowFunction {
            val lowering = FunctionLowering(coreFun = null, sigs = sigs, lambdaCtx = ctx)
            return lowering.runDrop()
        }

        fun runDrop(): LowFunction {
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

        private val adapterCache = mutableMapOf<String, LowFuncRef>()

        /** 具名函数值：适配器闭包（env 为空，转发调用）；同一函数只生成一份。 */
        private fun adapterFor(fnName: String): LowFuncRef =
            adapterCache.getOrPut(fnName) { buildAdapter(fnName) }

        private fun buildAdapter(fnName: String): LowFuncRef {
            val coreFn = funByName[fnName] ?: error("CoreToLow: 未知函数 $fnName")
            val sig = sigs[fnName] ?: error("CoreToLow: 未知函数签名 $fnName")
            val name = "adapter.${fnName}.${adapterCounter++}"
            val params = listOf(LowParam("env", LowPtr(null), Ownership.Borrowed)) +
                sig.params.map { LowParam(it.name, it.type, it.ownership) }
            val lowering = FunctionLowering(coreFun = coreFn, sigs = sigs)
            val fn = lowering.runAdapter(name, params, sig)
            extraFns += fn
            return LowFuncRef(name, LowFunc(params.map { it.type }, sig.ret))
        }

        fun runAdapter(name: String, params: List<LowParam>, sig: Sig): LowFunction {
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
        /** 目标函数的 NlRet 结构类型。 */
        private fun nlTypeForTarget(target: FunctionFrame): LowStruct {
            val targetDecl = funByName.entries.firstOrNull { it.value.frameId == target.frameId }?.value
                ?: error("CoreToLow: 未知目标帧 ${target.frameId}")
            return nlRetType(signature(targetDecl).ret)
        }

        /**
         * 非局部 return / fail：写目标函数的 NlRet（值 + pending），置模块 pending，
         * 释放本地后按零值返回，由各调用点的传播检查接力到目标帧。
         */
        private fun lowerNonLocalExit(stmt: CoreExitStmt, target: CoreFrameRef) {
            val funTarget = target as? FunctionFrame
                ?: error("CoreToLow: 暂不支持指向 lambda 帧的非局部退出")
            val nl = nlPtrFor(funTarget.frameId)
                ?: error("CoreToLow: 非局部退出的目标帧不可达")
            // 目标函数的返回类型（Result 打包语义与目标一致）。
            val targetDecl = funByName.entries.firstOrNull { it.value.frameId == funTarget.frameId }?.value
                ?: error("CoreToLow: 未知目标帧 ${funTarget.frameId}")
            val targetRet = signature(targetDecl).ret
            val ok = stmt.effect == ExitEffect.Success
            val value = stmt.value
            if (targetRet != null) {
                val lv = if (value == null || isVoidType(value.type)) null else lowerExpr(value)
                val stored: LowValue = if (targetRet is LowResult) {
                    if (ok && lv != null && lowTypeOf(value!!.type) == targetRet) {
                        // 嵌套 Result 透传：borrow 来源槽随后会被释放，NlRet 侧须持一份。
                        if (!lv.owned) retainResult(lv.value, targetRet, value.type as SemaType.Or)
                        lv.value
                    } else {
                        buildResult(targetRet, ok, lv, value?.type)
                    }
                } else {
                    // 对象值同理：borrow 的载荷要越过本地释放存活到目标帧消费。
                    if (lv != null && !lv.owned && value != null && isObj(value.type)) {
                        retain(lv.value, targetRet)
                    }
                    lv?.value ?: zeroValue(targetRet)
                }
                val valuePtr = builder.temp(LowPtr(targetRet))
                builder.emit(LowGep(valuePtr, nl, listOf(LowConstInt(1L, LowI32))))
                builder.emit(LowStore(valuePtr, stored))
            }
            val pendingPtr = builder.temp(LowPtr(LowI32))
            builder.emit(LowGep(pendingPtr, nl, listOf(LowConstInt(0L, LowI32))))
            builder.emit(LowStore(pendingPtr, LowConstInt(1L, LowI32)))
            builder.emit(LowStore(LowGlobalRef("rt_nl_pending", LowPtr(LowI32)), LowConstInt(1L, LowI32)))
            // 本地不提交 inout，归还引用后按零值返回。
            for (p in inoutParams) {
                val cur = builder.temp(p.ty)
                builder.emit(LowLoad(cur, p.localSlot, p.ty))
                if (p.sema != null && isObj(p.sema)) release(cur, p.ty)
            }
            releaseAllOwned()
            val ret = currentRet
            builder.terminate(LowReturn(ret?.let { zeroValue(it) }))
        }

        /**
         * Result 构造。载荷按值语义接管（owned 转移 / borrow 的对象载荷 retain 一份）。
         */
        private fun buildResult(
            type: LowResult,
            ok: Boolean,
            payload: LV?,
            payloadSema: SemaType?,
        ): LowValue {
            val slot = builder.alloca(type, "result")
            val tagPtr = builder.temp(LowPtr(LowI32))
            builder.emit(LowGep(tagPtr, slot, listOf(LowConstInt(0L, LowI32))))
            builder.emit(LowStore(tagPtr, LowConstInt(if (ok) 1L else 0L, LowI32)))

            fun cell(index: Long, cellType: LowType, v: LowValue?) {
                val ptr = builder.temp(LowPtr(cellType))
                builder.emit(LowGep(ptr, slot, listOf(LowConstInt(index, LowI32))))
                builder.emit(LowStore(ptr, v ?: zeroValue(cellType)))
            }

            val payloadType = if (ok) type.ok else type.err
            if (payload != null && payloadSema != null && !payload.owned && isObj(payloadSema)) {
                retain(payload.value, payloadType)
            }
            if (ok) {
                cell(1L, type.ok, payload?.value)
                cell(2L, type.err, null)
            } else {
                cell(2L, type.err, payload?.value)
                cell(1L, type.ok, null)
            }

            val result = builder.temp(type)
            builder.emit(LowLoad(result, slot, type))
            return result
        }

        private fun lowerExpr(expr: CoreExpr): LV = when (expr) {
            is CoreIntLit -> LV(LowConstInt(expr.value, requireInt(expr.type)), false)
            is CoreFloatLit -> LV(LowConstFloat(expr.value, requireFloat(expr.type)), false)
            is CoreBoolLit -> LV(LowConstInt(if (expr.value) 1L else 0L, LowI1), false)
            is CoreCharLit -> LV(LowConstInt(expr.value.toLong(), requireInt(expr.type)), false)

            is CoreZeroExpr -> LV(zeroValue(lowTypeOf(expr.type)), false)

            is CoreNameExpr -> lowerName(expr)

            is CoreUnaryMinus -> {
                val inner = lowerExpr(expr.inner)
                val type = lowTypeOf(expr.type)
                val result = builder.temp(type)
                builder.emit(LowBin(result, LowBinOp.Sub, zeroValue(type), inner.value))
                LV(result, false)
            }

            is CoreBinaryExpr -> lowerBinary(expr)

            is CoreBlockExpr -> lowerBlockValue(expr)

            is CoreFieldExpr -> lowerField(expr)

            is CoreIndexExpr -> lowerIndex(expr)

            is CoreCallExpr -> lowerCall(expr)

            is CoreNewExpr -> lowerNew(expr)

            is CoreLambdaExpr -> lowerLambdaCreate(expr)

            is CoreStringLit -> lowerStringLit(expr)

            is CoreCastExpr -> lowerCast(expr)

            is CoreTagExpr -> lowerTag(expr)

            is CorePayloadExpr -> lowerPayload(expr)

            is CoreResultExpr -> lowerResult(expr)

            else -> error("CoreToLow: 暂不支持表达式 ${expr::class.simpleName}")
        }

        private fun lowerBlockValue(expr: CoreBlockExpr): LV {
            // 块值绑定（如短路右侧的 anf）只在求值路径执行，使用独立帧，
            // 避免把未初始化的登记留到外层帧尾释放。
            val depth = ownedScopes.size
            ownedScopes.addLast(mutableListOf())
            val stmts = expr.block.stmts
            var result: LV = LV(LowUnitValue, false)
            for ((i, stmt) in stmts.withIndex()) {
                if (builder.terminated()) {
                    result = LV(LowUnitValue, false)
                    break
                }
                val isTailValue = i == stmts.lastIndex && stmt is CoreExprStmt && stmt.expr.type != SemaType.Unit
                if (isTailValue) {
                    // 只有最后一条非 Unit 表达式语句是块值。
                    result = lowerExpr(stmt.expr)
                } else if (stmt is CoreExprStmt) {
                    dropOwnedTemp(lowerExpr(stmt.expr), stmt.expr.type)
                } else {
                    lowerStmt(stmt)
                }
            }
            if (!builder.terminated()) {
                releaseFrame()
            }
            while (ownedScopes.size > depth) ownedScopes.removeLast()
            return result
        }

        /**
         * 表 enum 列访问：列值编译期已知，按行号 `LowSwitch` 分派到各行块写入结果槽。
         * name 列是静态字节（零分配）；string 列在行块内构造新值（owned）。
         */
        private fun lowerTableColumn(expr: CoreFieldExpr, tableName: String): LV {
            val table = enumTables.getValue(tableName)
            val isName = expr.field == "name"
            val colIndex = if (isName) -1 else table.columns.indexOfFirst { it.name == expr.field }
            if (!isName && colIndex < 0) {
                error("CoreToLow: 表 $tableName 没有列 ${expr.field}")
            }
            val sema: SemaType = if (isName) SemaType.Name
            else semaOfTypeAst(table.columns[colIndex].type) ?: SemaType.I32
            val colTy = lowTypeOf(sema)
            val recv = lowerExpr(expr.receiver).value
            val slot = builder.alloca(colTy, "col")
            val end = builder.newLabel("col.end")
            // 先在当前块终结 switch，再生成各行块（顺序不可颠倒）。
            val caseLabels = table.rows.mapIndexed { i, _ ->
                i.toLong() to builder.newLabel("col.$i")
            }
            builder.terminate(LowSwitch(recv, caseLabels, end))
            caseLabels.forEachIndexed { i, (_, lbl) ->
                builder.position(lbl)
                builder.emit(
                    LowStore(slot, tableCellValue(table, table.rows[i], expr.field, colIndex, sema)),
                )
                builder.terminate(LowBr(end, emptyList()))
            }
            builder.position(end)
            val t = builder.temp(colTy)
            builder.emit(LowLoad(t, slot, colTy))
            return LV(t, sema == SemaType.Str)
        }

        /** 行的列值：标量为常量，name / string 列经字符串全局，string 列构造新值。 */
        private fun tableCellValue(
            table: EnumDecl,
            row: TableRowDecl,
            field: String,
            colIndex: Int,
            sema: SemaType,
        ): LowValue {
            fun internString(value: String): LowValue {
                val g = stringGlobals.getOrPut(value) { ".str.${stringCounter++}" }
                return LowGlobalRef(g, LowPtr(null))
            }
            if (field == "name") return internString(row.name)
            val v = row.values[colIndex]
            return when (v) {
                is lang.ast.IntLit -> LowConstInt(v.value, lowTypeOf(sema) as? LowInt ?: LowI32)
                is lang.ast.BoolLit -> LowConstInt(if (v.value) 1L else 0L, if (sema == SemaType.Bool) LowI1 else LowI32)
                is lang.ast.CharLit -> LowConstInt(v.value.toLong(), LowI32)
                is lang.ast.FloatLit -> LowConstFloat(v.value, lowTypeOf(sema) as? LowFloat ?: LowF64)
                is lang.ast.StringLit -> {
                    val g = internString(v.value)
                    val t = builder.temp(objPtr)
                    callRt(t, "rt_str_from_cstr", rtFun(objPtr, objPtr), listOf(g))
                    t
                }

                else -> error("CoreToLow: 表列值必须是编译期字面量")
            }
        }

        private fun lowerField(expr: CoreFieldExpr): LV {
            val recvTy = expr.receiver.type
            if (recvTy is SemaType.Variant && recvTy.name in enumTables) {
                return lowerTableColumn(expr, recvTy.name)
            }
            val structName = (recvTy as? SemaType.Struct)?.name
                ?: error("CoreToLow: 字段接收者不是 struct")
            val index = structFieldIndex[structName]?.get(expr.field)
                ?: error("CoreToLow: struct $structName 没有字段 ${expr.field}")
            val recv = lowerExpr(expr.receiver)
            val out = if (isObj(expr.type)) {
                // obj 字段读取是借用。
                val t = builder.temp(objPtr)
                callRt(t, "rt_slot_obj", rtFun(objPtr, objPtr, LowI32), listOf(recv.value, LowConstInt(index.toLong(), LowI32)))
                LV(t, false)
            } else {
                val fn = if (structIsMixed(structName)) "rt_slot_i32" else "rt_i32_field"
                val t = builder.temp(LowI32)
                callRt(t, fn, rtFun(LowI32, objPtr, LowI32), listOf(recv.value, LowConstInt(index.toLong(), LowI32)))
                LV(t, false)
            }
            borrowReceiver(recv, expr.receiver.type)
            return out
        }

        /** 接收者是 move 的 owned 引用时，读取用毕即释放（字段 / 下标都是借用语义）。 */
        private fun borrowReceiver(v: LV, sema: SemaType) {
            if (v.owned && isObj(sema)) release(v.value, lowTypeOf(sema))
        }

        private val structMixedCache = mutableMapOf<String, Boolean>()

        /** struct 是否含对象槽（决定槽读写的 rt 函数族）。 */
        private fun structIsMixed(name: String): Boolean =
            structMixedCache.getOrPut(name) {
                val decl = structDecls.getValue(name)
                decl.fields.any { f -> semaOfTypeAst(f.type)?.let { isObj(it) } == true }
            }

        /** 字段声明类型 -> SemaType（只覆盖 struct 字段允许的类型形态）。 */
        private fun semaOfTypeAst(ast: TypeAst): SemaType? = when (ast) {
            is ParenType -> semaOfTypeAst(ast.inner)
            is BuiltinType -> when (ast.name) {
                "i32" -> SemaType.I32
                "i64" -> SemaType.I64
                "u8" -> SemaType.U8
                "f64" -> SemaType.F64
                "bool" -> SemaType.Bool
                "char" -> SemaType.Char
                "string" -> SemaType.Str
                else -> null
            }
            is NamedType -> when (ast.name) {
                "string" -> SemaType.Str
                "name" -> SemaType.Name
                "i32" -> SemaType.I32
                "i64" -> SemaType.I64
                "u8" -> SemaType.U8
                "f64" -> SemaType.F64
                "bool" -> SemaType.Bool
                "char" -> SemaType.Char
                in structDecls -> SemaType.Struct(ast.name)
                else -> null
            }
            is SliceType -> if (semaOfTypeAst(ast.inner) == SemaType.I32) SemaType.ArrayI32 else null
            is OrType -> SemaType.Or(semaOfTypeAst(ast.ok) ?: return null, semaOfTypeAst(ast.err) ?: return null)
            is FunType -> SemaType.Fun(
                ast.params.map { semaOfTypeAst(it) ?: return null },
                ast.ret?.let { semaOfTypeAst(it) ?: return null } ?: SemaType.Unit,
                Color.Fun,
                immediate = ast.ret?.let { it is OrType } == true,
            )

            is ActType -> SemaType.Fun(
                ast.params.map { semaOfTypeAst(it) ?: return null },
                ast.ret?.let { semaOfTypeAst(it) ?: return null } ?: SemaType.Unit,
                Color.Act,
                immediate = ast.ret?.let { it is OrType } == true,
            )

            else -> null
        }

        /** 下标读取：数组走 rt_i32_at（边界检查），string 走 rt_str_at（标量序）。 */
        private fun lowerIndex(expr: CoreIndexExpr): LV {
            val recvTy = expr.receiver.type
            if (recvTy != SemaType.ArrayI32 && recvTy != SemaType.Str) {
                error("CoreToLow: 暂不支持该下标表达式")
            }
            val recv = lowerExpr(expr.receiver)
            val index = lowerExpr(expr.index).value
            val fn = if (recvTy == SemaType.ArrayI32) "rt_i32_at" else "rt_str_at"
            val t = builder.temp(LowI32)
            callRt(t, fn, rtFun(LowI32, objPtr, LowI32), listOf(recv.value, index))
            borrowReceiver(recv, recvTy)
            return LV(t, false)
        }

        private fun lowerName(expr: CoreNameExpr): LV {
            val symbol: Symbol? = expr.symbol
            if (symbol is FunSymbol) {
                // 值上下文的具名函数：经适配器闭包统一到 (env, params...) ABI。
                val adapter = adapterFor(expr.name)
                val t = builder.temp(LowPtr(null))
                builder.emit(LowClosureCreate(t, adapter, emptyList(), null))
                return LV(t, true)
            }
            if (symbol is BuiltinSymbol) {
                error("CoreToLow: 内建函数 ${expr.name} 只能出现在调用位置")
            }
            if (symbol is VariantSymbol) {
                // flat variant（含表 enum 行）的值就是行号 tag；boxed 是 rt record 对象。
                if (symbol.variantTypeName in flatVariants) {
                    return LV(LowConstInt(symbol.tag.toLong(), LowI32), false)
                }
                return LV(boxedVariant(symbol.variantTypeName, symbol.tag, payload = null), true)
            }
            if (symbol is ConstSymbol) {
                // def 常量：只支持整型字面量值，直接折叠。
                val v = symbol.value
                if (v is lang.ast.IntLit) {
                    val t = lowTypeOf(symbol.type) as? LowInt ?: LowI32
                    return LV(LowConstInt(v.value, t), false)
                }
                error("CoreToLow: def 常量 ${expr.name} 的值暂只支持整型字面量")
            }
            val slot = slots[expr.name]
            if (slot == null) {
                // void 绑定不建槽；引用它的表达式类型也是 Unit（CoreCheck 已保证自洽）。
                if (isVoidType(expr.type)) return LV(LowUnitValue, false)
                error("CoreToLow: 未知绑定 ${expr.name}")
            }
            val type = lowTypeOf(expr.type)
            val result = builder.temp(type)
            builder.emit(LowLoad(result, slot, type))
            if (expr.move) {
                // 末次使用：源槽清空，引用随之转移。
                builder.emit(LowStore(slot, LowConstNull(type)))
                return LV(result, true)
            }
            return LV(result, false)
        }

        private fun lowerBinary(expr: CoreBinaryExpr): LV = when (expr.op) {
            BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div -> {
                if (expr.type == SemaType.Str) {
                    // 字符串拼接（仅 +）。
                    if (expr.op != BinOp.Add) error("CoreToLow: string 只支持 + 拼接")
                    val a = lowerExpr(expr.left)
                    val b = lowerExpr(expr.right)
                    val t = builder.temp(objPtr)
                    callRt(t, "rt_str_cat", rtFun(objPtr, objPtr, objPtr), listOf(a.value, b.value))
                    if (a.owned) release(a.value, objPtr)
                    if (b.owned) release(b.value, objPtr)
                    return LV(t, true)
                }
                val type = lowTypeOf(expr.type)
                val op = when (expr.op) {
                    BinOp.Add -> LowBinOp.Add
                    BinOp.Sub -> LowBinOp.Sub
                    BinOp.Mul -> LowBinOp.Mul
                    else -> LowBinOp.SDiv
                }
                val result = builder.temp(type)
                builder.emit(LowBin(result, op, lowerExpr(expr.left).value, lowerExpr(expr.right).value))
                LV(result, false)
            }

            BinOp.Eq, BinOp.Ne -> {
                val lt = expr.left.type
                val rt = expr.right.type
                // name 与 name / string 的比较走静态字节比较。
                val nameCmp = (lt == SemaType.Name && rt == SemaType.Name) ||
                    (lt == SemaType.Name && rt == SemaType.Str) ||
                    (lt == SemaType.Str && rt == SemaType.Name)
                // 对象内容比较（string / 数组 / boxed variant）走运行时逐字节比较。
                val objCmp = !nameCmp && (lt == SemaType.Str || lt == SemaType.ArrayI32 ||
                    (lt is SemaType.Variant && lt.name !in flatVariants))
                if (nameCmp || objCmp) {
                    val a = lowerExpr(expr.left)
                    val b = lowerExpr(expr.right)
                    val eq = builder.temp(LowI32)
                    when {
                        lt == SemaType.Name && rt == SemaType.Name ->
                            callRt(eq, "rt_cstr_eq", rtFun(LowI32, objPtr, objPtr), listOf(a.value, b.value))

                        lt == SemaType.Name ->
                            callRt(eq, "rt_cstr_eq_str", rtFun(LowI32, objPtr, objPtr), listOf(a.value, b.value))

                        rt == SemaType.Name ->
                            callRt(eq, "rt_cstr_eq_str", rtFun(LowI32, objPtr, objPtr), listOf(b.value, a.value))

                        else ->
                            callRt(eq, "rt_i32_array_eq", rtFun(LowI32, objPtr, objPtr), listOf(a.value, b.value))
                    }
                    // 用毕释放（owned 临时在比较完成后归还）。
                    if (a.owned) release(a.value, lowTypeOf(lt))
                    if (b.owned) release(b.value, lowTypeOf(rt))
                    val result = builder.temp(LowI1)
                    val pred = if (expr.op == BinOp.Eq) LowCmpPred.Ne else LowCmpPred.Eq
                    builder.emit(LowCmp(result, pred, eq, LowConstInt(0L, LowI32)))
                    LV(result, false)
                } else {
                    val pred = if (expr.op == BinOp.Eq) LowCmpPred.Eq else LowCmpPred.Ne
                    val result = builder.temp(LowI1)
                    builder.emit(LowCmp(result, pred, lowerExpr(expr.left).value, lowerExpr(expr.right).value))
                    LV(result, false)
                }
            }

            BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> {
                val pred = when (expr.op) {
                    BinOp.Lt -> LowCmpPred.Slt
                    BinOp.Le -> LowCmpPred.Sle
                    BinOp.Gt -> LowCmpPred.Sgt
                    else -> LowCmpPred.Sge
                }
                val result = builder.temp(LowI1)
                builder.emit(LowCmp(result, pred, lowerExpr(expr.left).value, lowerExpr(expr.right).value))
                LV(result, false)
            }

            BinOp.And, BinOp.Or -> lowerShortCircuit(expr)
        }

        /** && / || 短路：结果经 alloca 槽跨块传递；左假（and）/左真（or）跳过右求值。 */
        private fun lowerShortCircuit(expr: CoreBinaryExpr): LV {
            val isAnd = expr.op == BinOp.And
            val slot = builder.alloca(LowI1, "short")
            builder.emit(LowStore(slot, LowConstInt(if (isAnd) 0L else 1L, LowI1)))
            val evalRight = builder.newLabel(if (isAnd) "and.right" else "or.right")
            val end = builder.newLabel("short.end")
            val left = lowerExpr(expr.left)
            if (isAnd) {
                builder.terminate(LowCondBr(left.value, evalRight, emptyList(), end, emptyList()))
            } else {
                builder.terminate(LowCondBr(left.value, end, emptyList(), evalRight, emptyList()))
            }
            builder.position(evalRight)
            val right = lowerExpr(expr.right)
            builder.emit(LowStore(slot, right.value))
            builder.terminate(LowBr(end, emptyList()))
            builder.position(end)
            val result = builder.temp(LowI1)
            builder.emit(LowLoad(result, slot, LowI1))
            return LV(result, false)
        }

        private fun lowerCall(expr: CoreCallExpr): LV {
            val callee = expr.callee as? CoreNameExpr
            if (callee != null && callee.symbol is BuiltinSymbol) {
                return lowerBuiltin(callee.name, expr)
            }
            if (callee != null && callee.symbol is VariantSymbol) {
                // 带载荷构造：`some(v)`。载荷第一版为 i32 / bool（Check 保证）。
                val sym = callee.symbol as VariantSymbol
                if (sym.variantTypeName in flatVariants) {
                    error("CoreToLow: flat variant 不接受载荷调用")
                }
                if (expr.args.size != 1) {
                    error("CoreToLow: variant 构造期望 1 个载荷，实际 ${expr.args.size}")
                }
                val arg = lowerExpr(expr.args.single())
                var pv = arg.value
                if (expr.args.single().type == SemaType.Bool) {
                    val z = builder.temp(LowI32)
                    builder.emit(LowCast(z, pv, LowI32, LowCastKind.ZExt))
                    pv = z
                }
                return LV(boxedVariant(sym.variantTypeName, sym.tag, pv), true)
            }
            // UFCS：recv.f(a) = f(recv, a)，callee 是字段表达式且字段名命中具名函数。
            if (expr.callee is CoreFieldExpr) {
                val field = expr.callee as CoreFieldExpr
                if (sigs.containsKey(field.field)) {
                    val first = sigs.getValue(field.field).params.firstOrNull()
                    // inout 首参：直接取绑定槽地址，绝不求值接收者（move 会清空槽）。
                    val recvValue = if (first != null && first.ownership == Ownership.Inout) {
                        val name = (field.receiver as? CoreNameExpr)?.name
                            ?: error("CoreToLow: inout 接收者必须是绑定")
                        slots.getValue(name)
                    } else {
                        lowerExpr(field.receiver).value
                    }
                    return lowerNamedCall(field.field, listOf(field.receiver) + expr.args, recvValue)
                }
            }
            if (callee != null && callee.symbol is FunSymbol && sigs.containsKey(callee.name)) {
                return lowerNamedCall(callee.name, expr.args)
            }
            // 函数值调用：闭包对象经运行时拆出 fn / env 后间接调用。
            val fnSema = expr.callee.type as? SemaType.Fun
                ?: error("CoreToLow: 被调者不是函数：${expr.callee.type}")
            val closure = lowerExpr(expr.callee)
            val argVs = expr.args.map { lowerExpr(it) }
            val fnT = builder.temp(LowPtr(null))
            callRt(fnT, "rt_closure_fn", rtFun(LowPtr(null), LowPtr(null)), listOf(closure.value))
            val envT = builder.temp(LowPtr(null))
            callRt(envT, "rt_closure_env", rtFun(LowPtr(null), LowPtr(null)), listOf(closure.value))
            val retTy = lowTypeOf(fnSema.ret).takeUnless { it == LowI32 && fnSema.ret == SemaType.Unit }
            val result = retTy?.let { builder.temp(it) }
            builder.emit(
                LowCallIndirect(
                    result = result,
                    fn = fnT,
                    env = envT,
                    args = argVs.map { it.value },
                ),
            )
            val pend = argVs.zip(expr.args.map { it.type })
                .filter { it.first.owned && !isVoidType(it.second) }
                .map { it.first.value to it.second }
            propagationCheck(pend)
            for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
            if (closure.owned && fnSema != SemaType.Unit) {
                release(closure.value, LowPtr(null))
            }
            return LV(result ?: LowUnitValue, result != null)
        }

        /**
         * 具名函数调用（含 UFCS）。inout 位传绑定槽地址（不求值）；普通位按 borrow ABI，
         * owned 临时在调用完成后释放（Result 走分支释放）。`recvValue` 为 UFCS 预求值的接收者。
         */
        private fun lowerNamedCall(
            fnName: String,
            args: List<CoreExpr>,
            recvValue: LowValue? = null,
        ): LV {
            val sig = sigs.getValue(fnName)
            val pend = mutableListOf<Pair<LowValue, SemaType>>()
            val argValues = args.mapIndexed { i, arg ->
                if (i == 0 && recvValue != null) {
                    val recv = lowerExpr(arg)
                    if (recv.owned && !isVoidType(arg.type)) pend += recv.value to arg.type
                    recvValue
                } else {
                    val p = sig.params.getOrNull(i)
                    if (p != null && p.ownership == Ownership.Inout) {
                        val nameExpr = arg as? CoreNameExpr
                            ?: error("CoreToLow: var/mut 实参必须是绑定")
                        slots[nameExpr.name]
                            ?: error("CoreToLow: 未知绑定 ${nameExpr.name}")
                    } else {
                        val v = lowerExpr(arg)
                        if (v.owned && !isVoidType(arg.type)) pend += v.value to arg.type
                        v.value
                    }
                }
            }
            val result = sig.ret?.let { builder.temp(it) }
            builder.emit(
                LowCall(
                    result = result,
                    callee = LowFuncRef(fnName, LowFunc(sig.params.map { it.type }, sig.ret)),
                    args = argValues,
                ),
            )
            propagationCheck(pend)
            for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
            return LV(result ?: LowUnitValue, result != null)
        }

        /** 内建下降：按实参类型分派到运行时函数；`rt_*` 的声明由 LowToLlvm 负责。 */
        private fun lowerBuiltin(name: String, expr: CoreCallExpr): LV {
            val args = expr.args
            when (name) {
                "print" -> {
                    val arg = args.single()
                    val lowered = lowerExpr(arg)
                    val (fn, ty) = printTarget(arg.type)
                    builder.emit(LowCall(null, LowFuncRef(fn, ty), listOf(lowered.value)))
                    if (lowered.owned) release(lowered.value, lowTypeOf(arg.type))
                    return LV(LowUnitValue, false)
                }

                "len" -> {
                    val arg = args.single()
                    val lowered = lowerExpr(arg)
                    // string 的 len 是标量数（线性扫描），数组是元素个数。
                    val fn = if (arg.type == SemaType.Str) "rt_str_len" else "rt_len"
                    val result = builder.temp(LowI32)
                    builder.emit(
                        LowCall(result, LowFuncRef(fn, LowFunc(listOf(LowPtr(null)), LowI32)), listOf(lowered.value)),
                    )
                    if (lowered.owned) release(lowered.value, lowTypeOf(arg.type))
                    return LV(result, false)
                }

                "array" -> {
                    val lowered = lowerExpr(args.single())
                    val result = builder.temp(LowPtr(LowI32))
                    builder.emit(
                        LowCall(result, LowFuncRef("rt_new_i32_array", LowFunc(listOf(LowI32), LowPtr(LowI32))), listOf(lowered.value)),
                    )
                    if (lowered.owned) release(lowered.value, lowTypeOf(args.single().type))
                    return LV(result, true)
                }

                // char 就是标量值；codepoint 直接透传，chr 经运行时校验构造。
                "codepoint" -> return lowerExpr(args.single())

                "chr" -> {
                    val lowered = lowerExpr(args.single())
                    val result = builder.temp(LowI32)
                    callRt(result, "rt_chr", rtFun(LowI32, LowI32), listOf(lowered.value))
                    if (lowered.owned) release(lowered.value, lowTypeOf(args.single().type))
                    return LV(result, false)
                }

                "is_ascii" -> {
                    val c = lowerExpr(args.single())
                    val result = builder.temp(LowI1)
                    builder.emit(
                        LowCmp(result, LowCmpPred.Ule, c.value, LowConstInt(0x7FL, LowI32)),
                    )
                    return LV(result, false)
                }

                "bytes" -> {
                    val lowered = lowerExpr(args.single())
                    val result = builder.temp(objPtr)
                    callRt(result, "rt_bytes", rtFun(objPtr, objPtr), listOf(lowered.value))
                    if (lowered.owned) release(lowered.value, lowTypeOf(args.single().type))
                    return LV(result, true)
                }

                "str" -> {
                    // str(char) / str([]i32) / str(name)；char 与字节按运行时函数构造。
                    val a = lowerExpr(args.single())
                    val t = args.single().type
                    val result = builder.temp(objPtr)
                    when (t) {
                        SemaType.Char -> callRt(
                            result, "rt_str_from_char", rtFun(objPtr, LowI32),
                            listOf(a.value),
                        )

                        SemaType.ArrayI32 -> callRt(
                            result, "rt_str_from_bytes", rtFun(objPtr, objPtr),
                            listOf(a.value),
                        )

                        SemaType.Name -> {
                            val bytes = builder.temp(objPtr)
                            callRt(bytes, "rt_str_from_cstr", rtFun(objPtr, objPtr), listOf(a.value))
                            return LV(bytes, true)
                        }

                        else -> return lowerExpr(args.single())
                    }
                    if (a.owned) release(a.value, lowTypeOf(t))
                    return LV(result, true)
                }

                else -> error("CoreToLow: 内建 $name 下降未实现")
            }
        }

        private fun printTarget(ty: SemaType): Pair<String, LowFunc> = when (ty) {
            SemaType.I32, SemaType.U8 -> "rt_print_i32" to LowFunc(listOf(LowI32), null)
            SemaType.I64 -> "rt_print_i64" to LowFunc(listOf(LowI64), null)
            SemaType.F64 -> "rt_print_f64" to LowFunc(listOf(LowF64), null)
            SemaType.Bool -> "rt_print_bool" to LowFunc(listOf(LowI32), null)
            SemaType.Char -> "rt_print_char" to LowFunc(listOf(LowI32), null)
            SemaType.Str -> "rt_print_str" to LowFunc(listOf(LowPtr(null)), null)
            SemaType.Name -> "rt_print_cstr" to LowFunc(listOf(LowPtr(null)), null)
            else -> error("CoreToLow: print 不支持 ${ty}")
        }

        /** 字符串字面量：字节进只读全局，求值时经 rt_new_str 构造托管对象。 */
        private fun lowerStringLit(expr: CoreStringLit): LV {
            val globalName = stringGlobals.getOrPut(expr.value) { ".str.${stringCounter++}" }
            val byteLen = expr.value.encodeToByteArray().size
            val result = builder.temp(LowPtr(null))
            builder.emit(
                LowCall(
                    result,
                    LowFuncRef("rt_new_str", LowFunc(listOf(LowPtr(null), LowI32), LowPtr(null))),
                    listOf(LowGlobalRef(globalName, LowPtr(null)), LowConstInt(byteLen.toLong(), LowI32)),
                ),
            )
            return LV(result, true)
        }

        /** 数值转换；同宽同型直接透传。u8 无符号，其余整数有符号。 */
        private fun lowerCast(expr: CoreCastExpr): LV {
            val inner = lowerExpr(expr.inner)
            val from = lowTypeOf(expr.inner.type)
            val to = lowTypeOf(expr.type)
            if (from == to) return inner
            val kind = when {
                from is LowInt && to is LowInt ->
                    if (from.width < to.width) {
                        if (expr.inner.type == SemaType.U8) LowCastKind.ZExt else LowCastKind.SExt
                    } else {
                        LowCastKind.Trunc
                    }

                from is LowInt && to is LowFloat ->
                    if (expr.inner.type == SemaType.U8) LowCastKind.UIToFP else LowCastKind.SIToFP

                from is LowFloat && to is LowInt ->
                    if (expr.type == SemaType.U8) LowCastKind.FPToUI else LowCastKind.FPToSI

                else -> error("CoreToLow: 不支持的转换 ${expr.inner.type} -> ${expr.type}")
            }
            val result = builder.temp(to)
            builder.emit(LowCast(result, inner.value, to, kind))
            return LV(result, false)
        }

        /**
         * boxed variant 构造：`rt_new_record(id, n)` + 槽 0 写 tag、槽 1 写载荷
         * （与 emit 层布局对齐，载荷恒按 i32 槽存储）。
         */
        private fun boxedVariant(typeName: String, tag: Int, payload: LowValue?): LowValue {
            val id = structIds[typeName]
                ?: error("CoreToLow: 未知 variant 类型 $typeName")
            val slots = variantSlotCount.getValue(typeName)
            val obj = builder.temp(objPtr)
            callRt(
                obj, "rt_new_record", rtFun(objPtr, LowI32, LowI32),
                listOf(LowConstInt(id.toLong(), LowI32), LowConstInt(slots.toLong(), LowI32)),
            )
            callRt(
                null, "rt_set_i32_field", rtFun(null, objPtr, LowI32, LowI32),
                listOf(obj, LowConstInt(0L, LowI32), LowConstInt(tag.toLong(), LowI32)),
            )
            if (payload != null) {
                callRt(
                    null, "rt_set_i32_field", rtFun(null, objPtr, LowI32, LowI32),
                    listOf(obj, LowConstInt(1L, LowI32), payload),
                )
            }
            return obj
        }

        /** tag 读取：Result 读结构体字段 0；flat variant（含表 enum）的值本身就是 tag，直接透传。 */
        private fun lowerTag(expr: CoreTagExpr): LV {
            val scrutType = expr.value.type
            if (scrutType is SemaType.Or) {
                val value = lowerExpr(expr.value)
                val resultType = lowTypeOf(scrutType)
                val addr = addressOf(value.value, resultType)
                val tagPtr = builder.temp(LowPtr(LowI32))
                builder.emit(LowGep(tagPtr, addr, listOf(LowConstInt(0L, LowI32))))
                val tag = builder.temp(LowI32)
                builder.emit(LowLoad(tag, tagPtr, LowI32))
                if (value.owned) releaseResult(value.value, resultType as LowResult, scrutType)
                return LV(tag, false)
            }
            if (scrutType is SemaType.Variant && scrutType.name in flatVariants) {
                return lowerExpr(expr.value)
            }
            if (scrutType is SemaType.Variant) {
                // boxed variant：tag 在槽 0。
                val v = lowerExpr(expr.value)
                val t = builder.temp(LowI32)
                callRt(
                    t, "rt_i32_field", rtFun(LowI32, objPtr, LowI32),
                    listOf(v.value, LowConstInt(0L, LowI32)),
                )
                borrowReceiver(v, scrutType)
                return LV(t, false)
            }
            error("CoreToLow: 暂不支持该 tag 读取")
        }

        /** 载荷读取：Result 按 ok（字段 1）/ err（字段 2）取值；boxed variant 的载荷在槽 1。 */
        private fun lowerPayload(expr: CorePayloadExpr): LV {
            val scrutType = expr.value.type
            if (scrutType is SemaType.Or && expr.ok != null) {
                val value = lowerExpr(expr.value)
                val resultType = lowTypeOf(scrutType)
                val addr = addressOf(value.value, resultType)
                val fieldTy = lowTypeOf(expr.type)
                val fieldIndex = if (expr.ok) 1L else 2L
                val fieldPtr = builder.temp(LowPtr(fieldTy))
                builder.emit(LowGep(fieldPtr, addr, listOf(LowConstInt(fieldIndex, LowI32))))
                val payload = builder.temp(fieldTy)
                builder.emit(LowLoad(payload, fieldPtr, fieldTy))
                if (value.owned) releaseResult(value.value, resultType as LowResult, scrutType)
                return LV(payload, false)
            }
            if (scrutType is SemaType.Variant && expr.ok == null && scrutType.name !in flatVariants) {
                // boxed variant：载荷在槽 1，按 i32 读，bool 载荷截到 i1。
                val v = lowerExpr(expr.value)
                val raw = builder.temp(LowI32)
                callRt(
                    raw, "rt_i32_field", rtFun(LowI32, objPtr, LowI32),
                    listOf(v.value, LowConstInt(1L, LowI32)),
                )
                borrowReceiver(v, scrutType)
                if (expr.type == SemaType.Bool) {
                    val b = builder.temp(LowI1)
                    builder.emit(LowCast(b, raw, LowI1, LowCastKind.Trunc))
                    return LV(b, false)
                }
                return LV(raw, false)
            }
            error("CoreToLow: 暂不支持该载荷读取")
        }

        /**
         * 聚合值的寻址：LowResult 是 first-class 值，取字段需要地址。
         * 统一经临时 alloca + store；绑定槽直连与消解留给后续优化。
         */
        private fun addressOf(value: LowValue, type: LowType): LowValue {
            val slot = builder.alloca(type, "addr")
            builder.emit(LowStore(slot, value))
            return slot
        }

        /** `Result::ok(v)` / `Result::err(e)` 构造；复用 fail 出口的 buildResult。 */
        private fun lowerResult(expr: CoreResultExpr): LV {
            if (expr.qualifier != "Result" || expr.args.size != 1) {
                error("CoreToLow: 暂不支持构造器 ${expr.qualifier}::${expr.variant}")
            }
            val resultType = lowTypeOf(expr.type) as? LowResult
                ?: error("CoreToLow: Result 构造器的类型不是 LowResult: ${expr.type}")
            val payload = expr.args.single()
            val lv = if (isVoidType(payload.type)) null else lowerExpr(payload)
            val result = buildResult(resultType, expr.variant == "ok", lv, payload.type)
            // 构造出的 Result 拥有载荷引用（转移或 retain 的一份），交给消费方。
            return LV(result, true)
        }

        /** 零值：嵌套 Result 递归构造 err 零值；struct 在 Low 层是指针，零值为 null。 */
        private fun zeroValue(type: LowType): LowValue = when (type) {
            is LowInt -> LowConstInt(0L, type)
            is LowFloat -> LowConstFloat(0.0, type)
            is LowResult -> buildResult(type, ok = false, payload = null, payloadSema = null)
            else -> LowConstNull(type)
        }
    }

    private inner class Builder(private val functionName: String) {
        private val blocks = linkedMapOf<String, MutableBlock>()
        private var current: MutableBlock? = null

        private inner class MutableBlock(val label: String) {
            val instructions = mutableListOf<LowInst>()
            var terminator: LowTerminator? = null
        }

        fun newLabel(prefix: String): String = "${functionName}.$prefix.${labelId++}"

        fun position(label: String) {
            current = blocks.getOrPut(label) { MutableBlock(label) }
        }

        fun currentLabel(): String = current?.label ?: error("Builder: 没有当前基本块")

        fun terminated(): Boolean = current?.terminator != null

        fun emit(inst: LowInst) {
            val block = current ?: error("Builder: 没有当前基本块")
            check(block.terminator == null) { "Builder: 终结符之后不能再插入指令" }
            block.instructions += inst
        }

        fun terminate(term: LowTerminator) {
            val block = current ?: error("Builder: 没有当前基本块")
            check(block.terminator == null) { "Builder: 基本块已有终结符" }
            block.terminator = term
        }

        fun temp(type: LowType): LowTemp = LowTemp(tempId++, type)

        fun alloca(type: LowType, name: String?): LowTemp {
            val slot = temp(LowPtr(type))
            emit(LowAlloca(slot, type, name))
            return slot
        }

        fun finish(ret: LowType?) {
            for (block in blocks.values) {
                if (block.terminator == null) {
                    block.terminator = if (ret == null) LowReturn(null) else LowUnreachable
                }
            }
            if (blocks.isEmpty()) {
                position(newLabel("entry"))
                terminate(if (ret == null) LowReturn(null) else LowUnreachable)
            }
        }

        fun build(): List<LowBlock> = blocks.values.map { block ->
            LowBlock(
                label = block.label,
                params = emptyList(),
                instructions = block.instructions.toList(),
                terminator = block.terminator ?: LowUnreachable,
            )
        }
    }

    private fun ownershipOf(kind: BindKind): Ownership = when (kind) {
        BindKind.Val -> Ownership.Borrowed
        BindKind.Var, BindKind.Mut -> Ownership.Inout
    }

    private fun isVoidType(type: TypeAst): Boolean =
        (type as? BuiltinType)?.name == "Unit" || (type as? NamedType)?.name == "Unit"

    private fun isVoidType(type: SemaType): Boolean =
        type == SemaType.Unit || type is SemaType.Mark

    private fun requireInt(type: SemaType): LowInt =
        lowTypeOf(type) as? LowInt
            ?: error("CoreToLow: 期望整数类型，实际 $type")

    private fun requireFloat(type: SemaType): LowFloat =
        lowTypeOf(type) as? LowFloat
            ?: error("CoreToLow: 期望浮点类型，实际 $type")

    private fun lowTypeOf(ast: TypeAst): LowType = when (ast) {
        is ParenType -> lowTypeOf(ast.inner)
        is BuiltinType -> builtin(ast.name)
        is NamedType -> when {
            ast.name in setOf("i32", "i64", "u8", "f32", "f64", "bool", "char") -> builtin(ast.name)
            ast.name == "Result" && ast.args.size == 2 ->
                LowResult(lowFieldType(ast.args[0]), lowFieldType(ast.args[1]))

            structTypes.containsKey(ast.name) -> LowPtr(structTypes.getValue(ast.name))
            ast.name in flatVariants -> LowI32
            else -> LowPtr(null)
        }

        is PtrType -> LowPtr(lowTypeOf(ast.inner))
        is AddrType -> LowPtr(lowTypeOf(ast.inner))
        is SliceType -> LowPtr(lowTypeOf(ast.inner))
        is ArrayType -> LowPtr(lowTypeOf(ast.inner))
        is FunType, is ActType -> LowPtr(null)
        is OrType -> LowResult(lowFieldType(ast.ok), lowFieldType(ast.err))
    }

    /** struct 字段布局只用基础类型；嵌套 struct 字段先退化成指针。 */
    private fun fieldLowType(ast: TypeAst): LowType = when (ast) {
        is ParenType -> fieldLowType(ast.inner)
        is BuiltinType -> builtin(ast.name)
        is NamedType -> if (ast.name in structDecls) LowPtr(null)
        else when (ast.name) {
            "i32", "i64", "u8", "f32", "f64", "bool", "char" -> builtin(ast.name)
            else -> LowPtr(null)
        }

        is PtrType -> LowPtr(fieldLowType(ast.inner))
        is AddrType -> LowPtr(fieldLowType(ast.inner))
        is SliceType -> LowPtr(fieldLowType(ast.inner))
        is ArrayType -> LowPtr(fieldLowType(ast.inner))
        is FunType, is ActType -> LowPtr(null)
        is OrType -> LowPtr(null)
    }

    private fun lowFieldType(ast: TypeAst): LowType =
        if (isVoidType(ast)) LowI32 else lowTypeOf(ast)

    private fun lowTypeOf(type: SemaType): LowType = when (type) {
        SemaType.I32 -> LowI32
        SemaType.I64 -> LowI64
        SemaType.U8 -> LowI8
        SemaType.Bool -> LowI1
        SemaType.Char -> LowI32
        SemaType.F64 -> LowF64
        SemaType.Unit -> LowI32
        SemaType.Str -> LowPtr(null)
        SemaType.Name -> LowPtr(null)
        SemaType.ArrayI32 -> LowPtr(LowI32)
        is SemaType.Or -> LowResult(lowTypeOf(type.ok), lowTypeOf(type.err))
        is SemaType.Fun, is SemaType.Mark, SemaType.Error -> LowPtr(null)
        // flat variant（含表 enum）是行号；boxed 表示待定案。
        is SemaType.Variant -> if (type.name in flatVariants) LowI32 else LowPtr(null)
        is SemaType.Struct -> structTypes[type.name]?.let { LowPtr(it) } ?: LowPtr(null)
    }

    private fun builtin(name: String): LowType = when (name) {
        "i32" -> LowI32
        "i64" -> LowI64
        "u8" -> LowI8
        "f32" -> LowF32
        "f64" -> LowF64
        "bool" -> LowI1
        "char" -> LowI32
        "string" -> LowPtr(null)
        else -> LowPtr(null)
    }
}
