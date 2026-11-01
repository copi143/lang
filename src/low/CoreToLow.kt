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




    internal var tempId = 0
    internal var labelId = 0

    internal var structDecls: Map<String, StructDecl> = emptyMap()
    internal var structTypes: Map<String, LowStruct> = emptyMap()
    internal var structFieldIndex: Map<String, Map<String, Int>> = emptyMap()
    internal var flatVariants: Set<String> = emptySet()
    internal var flatStructs: Set<String> = emptySet()
    internal var structIds: Map<String, Int> = emptyMap()
    internal var variantDecls: Map<String, VariantTypeDecl> = emptyMap()

    /** 表 enum 声明（列访问下降用）。 */
    internal var enumTables: Map<String, EnumDecl> = emptyMap()

    /** 常用常量与模块级全局引用（不可变 LowValue 可安全共享）。 */
    internal val zeroI32: LowConstInt = LowConstInt(0L, LowI32)
    internal val oneI32: LowConstInt = LowConstInt(1L, LowI32)
    internal val nlPendingGlobal: LowGlobalRef = LowGlobalRef("rt_nl_pending", LowPtr(LowI32))

    /** rt 函数签名表：callRt 按名查表，签名集中一处维护（与 resources/runtime/rt.c 对照）。 */
    internal val rtSigs: Map<String, LowFunc> = mapOf(
        "rt_new_record" to LowFunc(listOf(LowI32, LowI32), LowPtr(null)),
        "rt_new_mixed" to LowFunc(listOf(LowI32, LowI32, LowI32), LowPtr(null)),
        "rt_new_i32_array" to LowFunc(listOf(LowI32), LowPtr(LowI32)),
        "rt_set_slot_obj" to LowFunc(listOf(LowPtr(null), LowI32, LowPtr(null)), null),
        "rt_set_slot_i32" to LowFunc(listOf(LowPtr(null), LowI32, LowI32), null),
        "rt_set_i32_field" to LowFunc(listOf(LowPtr(null), LowI32, LowI32), null),
        "rt_i32_put" to LowFunc(listOf(LowPtr(null), LowI32, LowI32), null),
        "rt_slot_obj" to LowFunc(listOf(LowPtr(null), LowI32), LowPtr(null)),
        "rt_slot_i32" to LowFunc(listOf(LowPtr(null), LowI32), LowI32),
        "rt_i32_field" to LowFunc(listOf(LowPtr(null), LowI32), LowI32),
        "rt_cow_slot" to LowFunc(listOf(LowPtr(null), LowI32), LowPtr(null)),
        "rt_i32_at" to LowFunc(listOf(LowPtr(null), LowI32), LowI32),
        "rt_str_at" to LowFunc(listOf(LowPtr(null), LowI32), LowI32),
        "rt_i32_array_eq" to LowFunc(listOf(LowPtr(null), LowPtr(null)), LowI32),
        "rt_cstr_eq" to LowFunc(listOf(LowPtr(null), LowPtr(null)), LowI32),
        "rt_cstr_eq_str" to LowFunc(listOf(LowPtr(null), LowPtr(null)), LowI32),
        "rt_str_cat" to LowFunc(listOf(LowPtr(null), LowPtr(null)), LowPtr(null)),
        "rt_str_from_cstr" to LowFunc(listOf(LowPtr(null)), LowPtr(null)),
        "rt_str_from_char" to LowFunc(listOf(LowI32), LowPtr(null)),
        "rt_str_from_bytes" to LowFunc(listOf(LowPtr(null)), LowPtr(null)),
        "rt_str_len" to LowFunc(listOf(LowPtr(null)), LowI32),
        "rt_len" to LowFunc(listOf(LowPtr(null)), LowI32),
        "rt_closure_fn" to LowFunc(listOf(LowPtr(null)), LowPtr(null)),
        "rt_closure_env" to LowFunc(listOf(LowPtr(null)), LowPtr(null)),
        "rt_chr" to LowFunc(listOf(LowI32), LowI32),
        "rt_bytes" to LowFunc(listOf(LowPtr(null)), LowPtr(null)),
        "rt_print_i32" to LowFunc(listOf(LowI32), null),
        "rt_print_i64" to LowFunc(listOf(LowI64), null),
        "rt_print_f64" to LowFunc(listOf(LowF64), null),
        "rt_print_bool" to LowFunc(listOf(LowI32), null),
        "rt_print_char" to LowFunc(listOf(LowI32), null),
        "rt_print_str" to LowFunc(listOf(LowPtr(null)), null),
        "rt_print_cstr" to LowFunc(listOf(LowPtr(null)), null),
    )

    /** 非局部退出的程序级预计算（lower 入口一次扫描）。 */
    private lateinit var nlInfo: NlScan

    /**
     * 非局部退出的程序级预计算（单遍扫描，下降期只查表）：
     * [any] 存在带非局部退出的 lambda（决定 pending 全局与调用点检查）；
     * [targets] 被指向的目标函数帧；[needsSlot] 需要 env[0] 存 nl 指针的 lambda
     * （自身带非局部退出，或嵌套了这样的 lambda 而需沿 env 链传递）。
     */
    internal class NlScan(program: CoreProgram) : CoreWalk() {
        var any = false
            private set
        val targets = mutableSetOf<Int>()
        val needsSlot = mutableSetOf<Int>()

        /** 当前 lambda 子树内（含更深层嵌套）是否存在需要 nl 槽的 lambda。 */
        internal var subtreeNeeds = false

        init {
            program.functions.forEach { walkBlock(it.body) }
        }

        override fun walkExpr(e: CoreExpr) {
            if (e !is CoreLambdaExpr) {
                super.walkExpr(e)
                return
            }
            if (e.hasNonLocalExit) {
                any = true
                e.exitTarget?.let { targets += it.frameId }
            }
            val saved = subtreeNeeds
            subtreeNeeds = false
            super.walkExpr(e)
            val needs = e.hasNonLocalExit || subtreeNeeds
            if (needs) needsSlot += e.frameId
            subtreeNeeds = saved || needs
        }
    }

    /** boxed variant 的 rt 槽位数：有载荷 2（tag + payload），无载荷 1。 */
    internal var variantSlotCount: Map<String, Int> = emptyMap()

    /** lambda / drop / adapter 等下降期生成的附属函数。 */
    internal val extraFns = mutableListOf<LowFunction>()
    internal var funByName: Map<String, CoreFunction> = emptyMap()
    internal var lambdaCounter = 0
    internal var adapterCounter = 0

    /** 字符串字节全局（值 -> 全局名）；`LowModule.globals` 的内容来源之一。 */
    internal val stringGlobals = linkedMapOf<String, String>()
    internal var stringCounter = 0

    fun lower(program: CoreProgram): LowModule {
        tempId = 0
        labelId = 0
        stringCounter = 0
        stringGlobals.clear()
        lambdaCounter = 0
        adapterCounter = 0
        extraFns.clear()
        funByName = program.functions.associateBy { it.decl.name }
        nlInfo = NlScan(program)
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
        if (nlInfo.any) {
            globals += LowGlobal("rt_nl_pending", LowI32, zeroI32)
        }
        return LowModule(globals = globals, functions = functions + extraFns)
    }

    internal fun signature(coreFun: CoreFunction): Sig = Sig(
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

    internal fun lowerFunction(coreFun: CoreFunction, sigs: Map<String, Sig>): LowFunction {
        val sig = sigs.getValue(coreFun.decl.name)
        val lowering = FunctionLowering(coreFun, sigs)
        return lowering.run(sig)
    }


    internal inner class FunctionLowering(
        internal val coreFun: CoreFunction?,
        internal val sigs: Map<String, Sig>,
        internal val lambdaCtx: LambdaCtx? = null,
    ) {

        internal val slots = mutableMapOf<String, LowTemp>()

        /** 循环出口与压栈时的作用域深度（break 释放循环体内的 owned 绑定）。 */
        internal val loopEnds = ArrayDeque<Pair<String, Int>>()

        internal val builder = Builder(coreFun?.decl?.name ?: lambdaCtx!!.name)
        internal lateinit var sig: Sig

        /** 当前函数的返回类型（具名函数或 lambda；lambda 的 Unit 返回就是 null）。 */
        internal val currentRet: LowType?
            get() = if (lambdaCtx != null) lambdaCtx.retType else sig.ret

        /**
         * owned 绑定的作用域栈（对象与带载荷的 Result）；帧内按绑定序逆序释放。
         * 参数是借用（borrow ABI），不登记。
         */
        internal val ownedScopes = ArrayDeque<MutableList<Triple<String, LowType, SemaType>>>()

        /** var / mut 参数的回写计划登记（见外层 InoutParam）。 */
        internal val inoutParams = mutableListOf<InoutParam>()

        /**
         * 本函数作为非局部退出目标时的 NlRet 帧（{pending, value?}，GEP 槽寻址）。
         * 非局部 return 写入它并置模块 pending；调用点检查发现 pending 且本帧命中时消费。
         */
        internal var currentNl: LowTemp? = null

        internal var currentNlType: LowStruct? = null

        /** lambda 体内：从 env[0] 读到的目标帧指针（外层逐层传递）。 */
        internal var lambdaNl: LowValue? = null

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

        internal val adapterCache = mutableMapOf<String, LowFuncRef>()

        internal val structMixedCache = mutableMapOf<String, Boolean>()

        /** 字段声明类型 -> SemaType（只覆盖 struct 字段允许的类型形态）。 */
        internal fun semaOfTypeAst(ast: TypeAst): SemaType? = when (ast) {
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

        /** 扩展文件里构造嵌套下降实例须经宿主接收者，统一走工厂。 */
        internal fun newLambdaLowering(coreFun: CoreFunction?, sigs: Map<String, Sig>, ctx: LambdaCtx) =
            FunctionLowering(coreFun, sigs, lambdaCtx = ctx)

        internal fun newAdapterLowering(coreFun: CoreFunction, sigs: Map<String, Sig>) =
            FunctionLowering(coreFun, sigs)

        // ---- outer(CoreToLow)成员转发：扩展文件以 FunctionLowering 为接收者，经此访问程序级状态与类型工具 ----

        internal val nlInfo get() = this@CoreToLow.nlInfo
        internal val zeroI32 get() = this@CoreToLow.zeroI32
        internal val oneI32 get() = this@CoreToLow.oneI32
        internal val rtSigs get() = this@CoreToLow.rtSigs
        internal val structTypes get() = this@CoreToLow.structTypes
        internal val structIds get() = this@CoreToLow.structIds
        internal val structFieldIndex get() = this@CoreToLow.structFieldIndex
        internal val structDecls get() = this@CoreToLow.structDecls
        internal val variantSlotCount get() = this@CoreToLow.variantSlotCount
        internal val enumTables get() = this@CoreToLow.enumTables
        internal val flatVariants get() = this@CoreToLow.flatVariants
        internal val funByName get() = this@CoreToLow.funByName
        internal val extraFns get() = this@CoreToLow.extraFns
        internal val stringGlobals get() = this@CoreToLow.stringGlobals
        internal val nlPendingGlobal get() = this@CoreToLow.nlPendingGlobal
        internal var lambdaCounter
            get() = this@CoreToLow.lambdaCounter
            set(v) { this@CoreToLow.lambdaCounter = v }
        internal var adapterCounter
            get() = this@CoreToLow.adapterCounter
            set(v) { this@CoreToLow.adapterCounter = v }
        internal var stringCounter
            get() = this@CoreToLow.stringCounter
            set(v) { this@CoreToLow.stringCounter = v }

        internal fun lowTypeOf(type: SemaType): LowType = this@CoreToLow.lowTypeOf(type)
        internal fun lowTypeOf(ast: TypeAst): LowType = this@CoreToLow.lowTypeOf(ast)
        internal fun isVoidType(type: SemaType): Boolean = this@CoreToLow.isVoidType(type)
        internal fun isVoidType(type: TypeAst): Boolean = this@CoreToLow.isVoidType(type)
        internal fun requireInt(type: SemaType): LowInt = this@CoreToLow.requireInt(type)
        internal fun requireFloat(type: SemaType): LowFloat = this@CoreToLow.requireFloat(type)
        internal fun signature(coreFun: CoreFunction): Sig = this@CoreToLow.signature(coreFun)
    }





    internal inner class Builder(private val functionName: String) {
        internal val blocks = linkedMapOf<String, MutableBlock>()
        internal var current: MutableBlock? = null

        internal inner class MutableBlock(val label: String) {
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

    internal fun ownershipOf(kind: BindKind): Ownership = when (kind) {
        BindKind.Val -> Ownership.Borrowed
        BindKind.Var, BindKind.Mut -> Ownership.Inout
    }

    internal fun isVoidType(type: TypeAst): Boolean =
        (type as? BuiltinType)?.name == "Unit" || (type as? NamedType)?.name == "Unit"

    internal fun isVoidType(type: SemaType): Boolean =
        type == SemaType.Unit || type is SemaType.Mark

    internal fun requireInt(type: SemaType): LowInt =
        lowTypeOf(type) as? LowInt
            ?: error("CoreToLow: 期望整数类型，实际 $type")

    internal fun requireFloat(type: SemaType): LowFloat =
        lowTypeOf(type) as? LowFloat
            ?: error("CoreToLow: 期望浮点类型，实际 $type")

    internal fun lowTypeOf(ast: TypeAst): LowType = when (ast) {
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
    internal fun fieldLowType(ast: TypeAst): LowType = when (ast) {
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

    internal fun lowFieldType(ast: TypeAst): LowType =
        if (isVoidType(ast)) LowI32 else lowTypeOf(ast)

    internal fun lowTypeOf(type: SemaType): LowType = when (type) {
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

    internal fun builtin(name: String): LowType = when (name) {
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

internal data class Sig(
    val params: List<LowParam>,
    val ret: LowType?,
)

/** 表达式求值结果：owned 表示调用方拿到的是新引用（需要时可直接转移）。 */
internal data class LV(val value: LowValue, val owned: Boolean)

/** var / mut 参数的回写计划：本地槽、调用方槽地址与提交策略。 */
internal class InoutParam(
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
internal class LambdaCtx(
    val expr: CoreLambdaExpr,
    val name: String,
    val retType: LowType?,
    val captureIndex: Map<String, Int>,
    /** 非局部退出：env[0] 是目标帧 NlRet 指针，捕获从槽 1 起。 */
    val hasNl: Boolean = false,
    /** 目标帧的 NlRet 结构（GEP 寻址用）。 */
    val nlType: LowStruct? = null,
)
