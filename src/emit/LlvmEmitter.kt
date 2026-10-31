package lang.emit

import lang.ast.*
import lang.core.CoreFnAnalysis
import lang.core.CoreFunction
import lang.core.CoreProgram
import lang.sema.resultParts
import org.lwjgl.llvm.LLVMCore
import java.util.IdentityHashMap
import kotlin.collections.ArrayDeque
import kotlin.collections.List
import kotlin.collections.Map
import kotlin.collections.MutableList
import kotlin.collections.Set
import kotlin.collections.all
import kotlin.collections.any
import kotlin.collections.asReversed
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.collections.contains
import kotlin.collections.drop
import kotlin.collections.dropLast
import kotlin.collections.emptyList
import kotlin.collections.emptyMap
import kotlin.collections.emptySet
import kotlin.collections.filter
import kotlin.collections.filterNot
import kotlin.collections.first
import kotlin.collections.forEach
import kotlin.collections.forEachIndexed
import kotlin.collections.getOrNull
import kotlin.collections.getOrPut
import kotlin.collections.getValue
import kotlin.collections.indexOfFirst
import kotlin.collections.iterator
import kotlin.collections.last
import kotlin.collections.lastOrNull
import kotlin.collections.linkedMapOf
import kotlin.collections.listOf
import kotlin.collections.map
import kotlin.collections.mapIndexed
import kotlin.collections.mapIndexedNotNull
import kotlin.collections.mapOf
import kotlin.collections.mutableListOf
import kotlin.collections.mutableMapOf
import kotlin.collections.mutableSetOf
import kotlin.collections.none
import kotlin.collections.plus
import kotlin.collections.plusAssign
import kotlin.collections.reversed
import kotlin.collections.set
import kotlin.collections.setOf
import kotlin.collections.single
import kotlin.collections.toList
import kotlin.collections.toMap
import kotlin.collections.toSet
import kotlin.collections.zip
import lang.core.CoreAssignStmt as AssignStmt
import lang.core.CoreBinaryExpr as BinaryExpr
import lang.core.CoreBindStmt as BindStmt
import lang.core.CoreBlock as Block
import lang.core.CoreBlockExpr as BlockExpr
import lang.core.CoreBoolLit as BoolLit
import lang.core.CoreBreakStmt as BreakStmt
import lang.core.CoreCallExpr as CallExpr
import lang.core.CoreCastExpr as CastExpr
import lang.core.CoreCapture
import lang.core.CoreCatchExpr as CatchExpr
import lang.core.CoreCharLit as CharLit
import lang.core.CoreDerefLValue as DerefLValue
import lang.core.CoreExpr as Expr
import lang.core.CoreExprStmt as ExprStmt
import lang.core.CoreExitStmt as ExitStmt
import lang.core.CoreFailExpr as FailExpr
import lang.core.ExitEffect
import lang.core.FunctionFrame
import lang.core.LambdaFrame
import lang.core.CoreFieldExpr as FieldExpr
import lang.core.CoreFieldLValue as FieldLValue
import lang.core.CoreFloatLit as FloatLit
import lang.core.CoreForStmt as ForStmt
import lang.core.CoreIfExpr as IfExpr
import lang.core.CoreIndexExpr as IndexExpr
import lang.core.CoreIndexLValue as IndexLValue
import lang.core.CoreIntLit as IntLit
import lang.core.CoreLValue as LValue
import lang.core.CoreLambdaExpr as LambdaExpr
import lang.core.CoreMatchExpr as MatchExpr
import lang.core.CoreMultiBranch as MultiBranch
import lang.core.CoreNameExpr as NameExpr
import lang.core.CoreNameLValue as NameLValue
import lang.core.CoreNewExpr as NewExpr
import lang.core.CoreNode as Node
import lang.core.CorePayloadExpr as PayloadExpr
import lang.core.CoreResultExpr as ResultExpr
import lang.core.CoreScopeStmt as ScopeStmt
import lang.core.CoreStmt as Stmt
import lang.core.CoreStringLit as StringLit
import lang.core.CoreTagExpr as TagExpr
import lang.core.CoreUnaryMinus as UnaryMinus
import lang.core.CoreWhileStmt as WhileStmt
import lang.core.CoreZeroExpr as ZeroExpr

/**
 * 直接生成 LLVM IR 的后端。
 *
 * - 具名函数、lambda、适配器都编译成 LLVM 函数；
 * - 函数值使用运行时 RT_CLOSURE 对象，统一 ABI 为 (env, params...)；
 * - 非局部 return/fail 不用 setjmp/longjmp，而是设置目标帧的 pending 值，
 *   调用点检查 pending 并沿调用链显式返回零值，目标帧消费后返回真实结果。
 */
class LlvmEmitter(private val program: CoreProgram) {
    private val flat = program.flat
    private val flatVariants = program.flatVariants

    private enum class Repr { I32, I64, U8, F64, Bool, Char, Obj, Unit, Res, Flat, Name }

    private data class V(
        val value: Long,
        val repr: Repr,
        val release: Boolean = false,
        val ty: SemaType? = null,
    )

    private data class Binding(
        val name: String,
        val type: SemaType,
        val addr: Long,
        val owned: Boolean,
    )

    private data class LambdaInfo(
        val expr: LambdaExpr,
        val captures: List<CoreCapture>,
        val funType: SemaType.Fun,
        val cname: String,
        val envName: String,
        val dropName: String,
        val targetFun: FunDecl?,
        val targetFrameId: Int?,
        val fn: Long,
        val envType: Long,
        val fnType: Long,
    )

    private data class Runtime(
        val retain: Long,
        val release: Long,
        val clone: Long,
        val cow: Long,
        val cowSlot: Long,
        val newRecord: Long,
        val newMixed: Long,
        val newArray: Long,
        val len: Long,
        val i32Field: Long,
        val setI32Field: Long,
        val slotI32: Long,
        val setSlotI32: Long,
        val slotObj: Long,
        val setSlotObj: Long,
        val i32At: Long,
        val i32Put: Long,
        val arrayEq: Long,
        val newStr: Long,
        val strLen: Long,
        val strAt: Long,
        val chr: Long,
        val strFromChar: Long,
        val strFromBytes: Long,
        val bytes: Long,
        val strCat: Long,
        val printChar: Long,
        val printStr: Long,
        val cstrEq: Long,
        val cstrEqStr: Long,
        val strFromCstr: Long,
        val printCstr: Long,
        val newClosure: Long,
        val closureFn: Long,
        val closureEnv: Long,
        val printf: Long,
        val printfType: Long,
        val calloc: Long,
        val free: Long,
    )

    private val m = LlvmModule("lang")
    private var runtime: Runtime? = null

    private val structFields = linkedMapOf<String, List<Pair<String, Repr>>>()
    private val structIds = mutableMapOf<String, Int>()
    private val variantTypeNames = mutableSetOf<String>()
    private val variantNFields = mutableMapOf<String, Int>()
    private val enumTables = linkedMapOf<String, EnumDecl>()

    /** 表 enum 的静态布局：行 = { name, 列... }；string 列存 C 串，访问时构造新值。 */
    private class TableGlobal(
        val arrayType: Long,
        val rowType: Long,
        val tablePtr: Long,
        val columns: List<TableColumnDecl>,
    )

    private val tableGlobals = linkedMapOf<String, TableGlobal>()
    private var tableConstCounter = 0
    private val variantInfo = mutableMapOf<String, Triple<String, Int, Boolean>>()
    private val constI32 = mutableMapOf<String, Long>()
    private val funDecls = mutableMapOf<String, FunDecl>()
    private val markNames = mutableSetOf<String>()

    private val lambdas = mutableListOf<LambdaInfo>()
    private val lambdaByExpr = IdentityHashMap<LambdaExpr, LambdaInfo>()
    private val nonLocalTargets = IdentityHashMap<FunDecl, String>()
    private val functionValueAdapters = IdentityHashMap<FunDecl, String>()
    private val adapterOrder = mutableListOf<FunDecl>()

    private val flatStructTypes = mutableMapOf<String, Long>()
    private val resultTypes = mutableMapOf<SemaType.Or, Long>()
    private val nlRetTypes = IdentityHashMap<FunDecl, Long>()
    private val envTypes = IdentityHashMap<LambdaExpr, Long>()
    private val normalFns = IdentityHashMap<FunDecl, Long>()
    private val uniqueFns = IdentityHashMap<FunDecl, Long>()
    private val adapterFns = IdentityHashMap<FunDecl, Long>()
    private val funDeclByFrameId: Map<Int, FunDecl> = program.functions.associate { it.frameId to it.decl }

    private fun frameIdOf(decl: FunDecl?): Int =
        if (decl == null) -1
        else funDeclByFrameId.entries.firstOrNull { it.value === decl }?.key ?: -1

    private var lambdaCounter = 0
    private var resultCounter = 0

    // 当前发射状态
    private var currentFn = 0L
    private var currentFnType = 0L
    private var currentFun: FunDecl? = null
    private var currentFunFrameId: Int = -1
    private var currentLambda: LambdaInfo? = null
    private var currentLambdaEnv: Long = 0L
    private var currentNl: Long = 0L
    private var currentNlType: Long = 0L
    private var currentRetType: SemaType = SemaType.Unit
    private var failable = false
    private var curAnalysis = CoreFnAnalysis(emptySet(), emptySet())
    private var currentAssign: AssignStmt? = null

    private var varObjParams = listOf<Param>()
    private var varFlatParams = listOf<Param>()
    private var varScalarParams = listOf<Param>()
    private var paramValues = mapOf<String, Long>()

    // 写回必须指向参数本身的本地槽，不能按名字重新查绑定（内层可能声明同名局部）。
    private val inoutAddrs = mutableMapOf<String, Long>()

    private val scope = ArrayDeque<MutableList<Binding>>()
    private val usedLocalNames = mutableSetOf<String>()
    private val loopFrames = ArrayDeque<Int>()
    private val pendingTemps = mutableListOf<Pair<Long, SemaType>>()

    private var nlPendingGlobal = 0L
    private var nlOkGlobal = 0L

    fun emit(): String {
        try {
            collect()
            declareRuntime()
            emitEnumTables()
            declareFunctions()
            emitFunctions()
            emitMain()
            val err = m.verify()
            if (err != null) {
                throw IllegalStateException("LLVM IR 校验失败:\n$err\n\n${m.text()}")
            }
            return m.text()
        } finally {
            m.close()
        }
    }

    // ---------------------------------------------------------------- collect

    private fun collect() {
        var id = 100
        for (decl in program.decls) {
            when (decl) {
                is StructDecl -> {
                    structFields[decl.name] = decl.fields.map { it.name to repr(it.type) }
                    structIds[decl.name] = id++
                }

                is VariantTypeDecl -> {
                    val n = if (decl.variants.any { it.payload != null }) 2 else 1
                    variantTypeNames += decl.name
                    variantNFields[decl.name] = n
                    structIds[decl.name] = id++
                    decl.variants.forEachIndexed { i, v ->
                        variantInfo[v.name] = Triple(decl.name, i, v.payload != null)
                    }
                }

                is EnumDecl -> {
                    // 表 enum：行即无载荷 variant，行号即 tag；flat 表示复用现有通道。
                    variantTypeNames += decl.name
                    variantNFields[decl.name] = 1
                    structIds[decl.name] = id++
                    enumTables[decl.name] = decl
                    decl.rows.forEachIndexed { i, r ->
                        variantInfo[r.name] = Triple(decl.name, i, false)
                    }
                }

                is DefConstDecl -> {
                    val v = decl.value
                    if (v is lang.ast.IntLit) constI32[decl.name] = v.value
                }

                is MarkDecl -> markNames += decl.name
                else -> Unit
            }
        }
        registerTypes()
        for (coreFun in program.functions) {
            funDecls[coreFun.decl.name] = coreFun.decl
            collectNode(coreFun.body)
        }
        for (coreFun in program.functions) {
            collectFunctionRefs(coreFun.body)
        }
    }

    private fun collectNode(node: Node) {
        when (node) {
            is Block -> node.stmts.forEach(::collectNode)
            is BindStmt -> collectNode(node.value)
            is AssignStmt -> {
                collectNode(node.target)
                collectNode(node.value)
            }

            is WhileStmt -> {
                collectNode(node.cond)
                collectNode(node.body)
            }

            is ForStmt -> {
                collectNode(node.start)
                node.end?.let(::collectNode)
                collectNode(node.body)
            }

            is MultiBranch -> {
                node.branches.forEach {
                    collectNode(it.cond)
                    collectNode(it.block)
                }
                node.elseBlock?.let(::collectNode)
            }

            is ScopeStmt -> collectNode(node.block)
            is ExitStmt -> node.value?.let(::collectNode)
            is ExprStmt -> collectNode(node.expr)
            is BinaryExpr -> {
                collectNode(node.left)
                collectNode(node.right)
            }

            is UnaryMinus -> collectNode(node.inner)
            is CastExpr -> collectNode(node.inner)
            is FieldExpr -> collectNode(node.receiver)
            is IndexExpr -> {
                collectNode(node.receiver)
                collectNode(node.index)
            }

            is CallExpr -> {
                collectNode(node.callee)
                node.args.forEach(::collectNode)
            }

            is NewExpr -> node.fields.forEach { collectNode(it.second) }
            is TagExpr -> collectNode(node.value)
            is PayloadExpr -> collectNode(node.value)
            is MatchExpr -> {
                collectNode(node.scrutinee)
                node.arms.forEach { collectNode(it.result) }
            }

            is CatchExpr -> {
                collectNode(node.left)
                collectNode(node.right)
            }

            is IfExpr -> {
                collectNode(node.cond)
                collectNode(node.thenBlock)
                node.elseBlock?.let(::collectNode)
            }

            is BlockExpr -> collectNode(node.block)
            is LambdaExpr -> {
                node.body.stmts.forEach(::collectNode)
                node.tailExpr?.let(::collectNode)
                if (lambdaByExpr[node] != null) return
                val id = lambdaCounter++
                val cname = "lambda_$id"
                val envName = "LambdaEnv_$id"
                val dropName = "lambda_env_drop_$id"
                val funType = node.inferredFunType
                    ?: SemaType.Fun(
                        node.params.map { semaOf(it.second) },
                        node.inferredRetType,
                        node.inferredColor,
                        immediate = node.inferredRetType is SemaType.Or,
                    )
                val captures = node.captures.filter { it.type != SemaType.Unit && it.type !is SemaType.Mark }
                val targetDecl = node.exitTarget?.let { funDeclByFrameId[it.frameId] }
                if (node.hasNonLocalExit) {
                    targetDecl?.let { nonLocalTargets[it] = nlRetName(it) }
                }
                val envType = createEnvType(envName, captures, node)
                val fnType = m.typeFunction(
                    retLlvmType(funType.ret),
                    listOf(m.ptr) + funType.params.filterNot { isMark(it) }.map(::llvmType),
                )
                val fn = m.addFunction(cname, fnType)
                val info = LambdaInfo(
                    node,
                    captures,
                    funType,
                    cname,
                    envName,
                    dropName,
                    targetDecl,
                    node.exitTarget?.frameId,
                    fn,
                    envType,
                    fnType
                )
                lambdaByExpr[node] = info
                lambdas += info
            }

            is ResultExpr -> node.args.forEach(::collectNode)
            is FailExpr -> node.value?.let(::collectNode)
            is NameLValue -> Unit
            is FieldLValue -> collectNode(node.receiver)
            is IndexLValue -> {
                collectNode(node.receiver)
                collectNode(node.index)
            }

            is DerefLValue -> collectNode(node.expr)
            else -> Unit
        }
    }

    private fun createEnvType(name: String, captures: List<CoreCapture>, node: LambdaExpr): Long {
        envTypes[node]?.let { return it }
        val fields = mutableListOf<Long>()
        val hasNl = node.exitTarget?.let { funDeclByFrameId[it.frameId] }
            ?.let { target -> nonLocalTargets.containsKey(target) } == true
        if (hasNl) fields += m.ptr
        captures.forEach { fields += resultFieldType(it.type) }
        fields += m.i32
        val t = m.typeStruct(name, fields)
        envTypes[node] = t
        return t
    }

    private fun collectFunctionRefs(block: Block) {
        walkExprs(block) { expr ->
            if (expr is NameExpr && expr.symbol is FunSymbol) {
                val decl = funDecls[expr.name] ?: return@walkExprs
                if (decl.params.all { it.kind == BindKind.Val } &&
                    decl.params.none { isMark(it.type) } &&
                    !isMark(decl.returnType)
                ) {
                    if (functionValueAdapters.putIfAbsent(decl, "fn_${decl.name}_closure") == null) {
                        adapterOrder += decl
                    }
                }
            }
        }
    }

    private class RefWalker(private val visit: (Expr) -> Unit) {
        fun walkBlock(b: Block) {
            for (s in b.stmts) {
                when (s) {
                    is BindStmt -> walk(s.value)
                    is AssignStmt -> {
                        walkLValue(s.target)
                        walk(s.value)
                    }

                    is WhileStmt -> {
                        walk(s.cond)
                        walkBlock(s.body)
                    }

                    is ForStmt -> {
                        walk(s.start)
                        s.end?.let(::walk)
                        walkBlock(s.body)
                    }

                    is MultiBranch -> {
                        for (branch in s.branches) {
                            walk(branch.cond)
                            walkBlock(branch.block)
                        }
                        s.elseBlock?.let(::walkBlock)
                    }

                    is ScopeStmt -> walkBlock(s.block)
                    is ExitStmt -> s.value?.let(::walk)
                    is ExprStmt -> walk(s.expr)
                    else -> Unit
                }
            }
        }

        fun walk(e: Expr) {
            visit(e)
            when (e) {
                is ResultExpr -> e.args.forEach(::walk)
                is UnaryMinus -> walk(e.inner)
                is CastExpr -> walk(e.inner)
                is BinaryExpr -> {
                    walk(e.left)
                    walk(e.right)
                }

                is FieldExpr -> walk(e.receiver)
                is IndexExpr -> {
                    walk(e.receiver)
                    walk(e.index)
                }

                is CallExpr -> {
                    walk(e.callee)
                    e.args.forEach(::walk)
                }

                is NewExpr -> e.fields.forEach { walk(it.second) }
                is TagExpr -> walk(e.value)
                is PayloadExpr -> walk(e.value)
                is MatchExpr -> {
                    walk(e.scrutinee)
                    e.arms.forEach { walk(it.result) }
                }

                is CatchExpr -> {
                    walk(e.left)
                    walk(e.right)
                }

                is IfExpr -> {
                    walk(e.cond)
                    walkBlock(e.thenBlock)
                    e.elseBlock?.let(::walkBlock)
                }

                is BlockExpr -> walkBlock(e.block)
                is LambdaExpr -> {
                    walkBlock(e.body)
                    e.tailExpr?.let(::walk)
                }

                is FailExpr -> e.value?.let(::walk)
                else -> Unit
            }
        }

        private fun walkLValue(lv: LValue) {
            when (lv) {
                is FieldLValue -> walkLValue(lv.receiver)
                is IndexLValue -> {
                    walkLValue(lv.receiver)
                    walk(lv.index)
                }

                is DerefLValue -> walk(lv.expr)
                else -> Unit
            }
        }
    }

    private fun walkExprs(block: Block, visit: (Expr) -> Unit) {
        RefWalker(visit).walkBlock(block)
    }

    // ------------------------------------------------------------ LLVM types

    private fun registerTypes() {
        for ((name, fields) in structFields) {
            if (name in flat) {
                flatStructTypes[name] = m.typeStruct(
                    "Flat_$name",
                    fields.map { (_, r) -> scalarLlvmType(r) },
                )
            }
        }
    }

    private fun scalarLlvmType(r: Repr): Long = when (r) {
        Repr.I32, Repr.Bool, Repr.Char -> m.i32
        Repr.I64 -> m.i64
        Repr.U8 -> m.i8
        Repr.F64 -> m.f64
        Repr.Obj, Repr.Name -> m.ptr
        Repr.Unit -> m.i32
        Repr.Res -> m.i32
        Repr.Flat -> m.i32
    }

    private fun llvmType(ty: SemaType): Long = when (ty) {
        SemaType.I32, SemaType.Bool, SemaType.Char -> m.i32
        SemaType.I64 -> m.i64
        SemaType.U8 -> m.i8
        SemaType.F64 -> m.f64
        SemaType.Unit, is SemaType.Mark, SemaType.Error -> m.i32
        is SemaType.Or -> resultType(ty)
        is SemaType.Struct -> if (ty.name in flat) flatStructTypes[ty.name]!! else m.ptr
        is SemaType.Variant -> if (ty.name in flatVariants) m.i32 else m.ptr
        is SemaType.Fun, SemaType.Str, SemaType.ArrayI32, SemaType.Name -> m.ptr
    }

    private fun retLlvmType(ty: SemaType): Long =
        if (ty == SemaType.Unit || ty is SemaType.Mark) m.void else llvmType(ty)

    private fun resultType(ty: SemaType.Or): Long {
        resultTypes[ty]?.let { return it }
        val fields = listOf(m.i32, resultFieldType(ty.ok), resultFieldType(ty.err))
        val t = m.typeStruct("Res_${resultCounter++}", fields)
        resultTypes[ty] = t
        return t
    }

    private fun resultFieldType(ty: SemaType): Long = when (ty) {
        is SemaType.Or -> resultType(ty)
        is SemaType.Struct -> if (ty.name in flat) flatStructTypes[ty.name]!! else m.ptr
        SemaType.Unit, is SemaType.Mark -> m.i32
        else -> llvmType(ty)
    }

    private fun nlRetType(decl: FunDecl): Long {
        nlRetTypes[decl]?.let { return it }
        val fields = mutableListOf(m.i32)
        if (semaOrUnit(decl.returnType) != SemaType.Unit) fields += llvmType(semaOrUnit(decl.returnType))
        val t = m.typeStruct(nlRetName(decl), fields)
        nlRetTypes[decl] = t
        return t
    }

    private fun nlRetName(decl: FunDecl): String = "NlRet_fn_${decl.name}"

    private fun repr(ty: SemaType): Repr = when (ty) {
        SemaType.I32 -> Repr.I32
        SemaType.I64 -> Repr.I64
        SemaType.U8 -> Repr.U8
        SemaType.F64 -> Repr.F64
        SemaType.Bool -> Repr.Bool
        SemaType.Char -> Repr.Char
        SemaType.Unit, is SemaType.Mark, SemaType.Error -> Repr.Unit
        is SemaType.Or -> Repr.Res
        is SemaType.Struct -> if (ty.name in flat) Repr.Flat else Repr.Obj
        is SemaType.Variant -> if (ty.name in flatVariants) Repr.I32 else Repr.Obj
        is SemaType.Fun -> Repr.Obj
        SemaType.ArrayI32, SemaType.Str -> Repr.Obj
        SemaType.Name -> Repr.Name
    }

    private fun repr(ast: TypeAst?): Repr = when (ast) {
        null -> Repr.Unit
        is ParenType -> repr(ast.inner)
        is OrType -> Repr.Res
        is FunType, is ActType -> Repr.Obj
        is NamedType if ast.name == "Result" -> Repr.Res
        is NamedType if ast.name == "Unit" -> Repr.Unit
        is BuiltinType if ast.name == "bool" -> Repr.Bool
        is BuiltinType if ast.name == "i32" -> Repr.I32
        is BuiltinType if ast.name == "i64" -> Repr.I64
        is BuiltinType if ast.name == "u8" -> Repr.U8
        is BuiltinType if ast.name == "f64" -> Repr.F64
        is NamedType if ast.name == "i32" -> Repr.I32
        is NamedType if ast.name == "i64" -> Repr.I64
        is NamedType if ast.name == "u8" -> Repr.U8
        is NamedType if ast.name == "f64" -> Repr.F64
        is NamedType if ast.name == "bool" -> Repr.Bool
        is BuiltinType if ast.name == "char" -> Repr.Char
        is NamedType if ast.name == "char" -> Repr.Char
        is BuiltinType if ast.name == "string" -> Repr.Obj
        is NamedType if ast.name == "string" -> Repr.Obj
        is NamedType if ast.name == "name" -> Repr.Name
        is NamedType if ast.name in markNames -> Repr.Unit
        is NamedType if ast.name in flat -> Repr.Flat
        is NamedType if ast.name in flatVariants -> Repr.I32
        else -> Repr.Obj
    }

    private fun orParts(ast: TypeAst?): Pair<SemaType, SemaType>? =
        resultParts(ast)?.let { semaOf(it.first) to semaOf(it.second) }

    private fun semaOf(ast: TypeAst): SemaType = when (ast) {
        is ParenType -> semaOf(ast.inner)
        is OrType -> SemaType.Or(semaOf(ast.ok), semaOf(ast.err))
        is FunType -> {
            val ret = ast.ret?.let { semaOf(it) } ?: SemaType.Unit
            SemaType.Fun(ast.params.map { semaOf(it) }, ret, Color.Fun, immediate = ret is SemaType.Or)
        }

        is ActType -> {
            val ret = ast.ret?.let { semaOf(it) } ?: SemaType.Unit
            SemaType.Fun(ast.params.map { semaOf(it) }, ret, Color.Act, immediate = ret is SemaType.Or)
        }

        is BuiltinType -> when (ast.name) {
            "i64" -> SemaType.I64
            "u8" -> SemaType.U8
            "f64" -> SemaType.F64
            "bool" -> SemaType.Bool
            "char" -> SemaType.Char
            "string" -> SemaType.Str
            else -> SemaType.I32
        }

        is NamedType -> when (ast.name) {
            "Result" -> SemaType.Or(semaOf(ast.args[0]), semaOf(ast.args[1]))
            "i64" -> SemaType.I64
            "u8" -> SemaType.U8
            "f64" -> SemaType.F64
            "bool" -> SemaType.Bool
            "char" -> SemaType.Char
            "string" -> SemaType.Str
            "name" -> SemaType.Name
            "i32" -> SemaType.I32
            in structFields.keys -> SemaType.Struct(ast.name)
            in variantTypeNames -> SemaType.Variant(ast.name)
            in markNames -> SemaType.Mark(ast.name)
            else -> SemaType.Unit
        }

        is SliceType -> SemaType.ArrayI32
        else -> SemaType.Unit
    }

    private fun semaOrUnit(ast: TypeAst?): SemaType = ast?.let(::semaOf) ?: SemaType.Unit

    private fun isMark(ast: TypeAst?): Boolean = when (ast) {
        is ParenType -> isMark(ast.inner)
        is NamedType -> ast.name in markNames
        else -> false
    }

    private fun isMark(ty: SemaType): Boolean = ty is SemaType.Mark

    private fun isInout(p: Param) = p.kind == BindKind.Var || p.kind == BindKind.Mut

    private fun paramType(p: Param): Long =
        if (isInout(p)) m.ptr else llvmType(semaOf(p.type))

    private fun keptParams(decl: FunDecl): List<Param> = decl.params.filter { !isMark(it.type) }

    private fun funType(decl: FunDecl): Long =
        m.typeFunction(retLlvmType(semaOrUnit(decl.returnType)), keptParams(decl).map(::paramType))

    private fun lambdaKeptParams(info: LambdaInfo): List<Triple<Int, String, SemaType>> =
        info.expr.params.mapIndexedNotNull { i, (name, ast) ->
            val ty = info.funType.params.getOrNull(i) ?: semaOf(ast)
            if (isMark(ty)) null else Triple(i, name, ty)
        }

    private fun adapterKept(decl: FunDecl): List<Param> = keptParams(decl)

    private fun adapterType(decl: FunDecl): Long =
        m.typeFunction(retLlvmType(semaOrUnit(decl.returnType)), listOf(m.ptr) + adapterKept(decl).map(::paramType))

    // ---------------------------------------------------------- declarations

    /** 生成表 enum 的只读静态行数组；调用早于任何函数体发射，不依赖 builder 位置。 */
    private fun emitEnumTables() {
        for ((tableName, decl) in enumTables) {
            val rowType = m.structType(listOf(m.ptr) + decl.columns.map { tableStorage(semaOf(it.type)) })
            val arrayTy = m.arrayType(rowType, decl.rows.size)
            val tablePtr = m.addGlobal("table.$tableName", arrayTy, null)
            val rows = decl.rows.map { row ->
                val cells = mutableListOf(m.addCstringGlobal(row.name, ".name.${tableName}.${row.name}"))
                row.values.forEachIndexed { j, v -> cells += tableConstant(v, decl.columns[j], tableName) }
                m.constStruct(cells)
            }
            m.setInitializer(tablePtr, m.constArray(rowType, rows))
            m.setGlobalConstant(tablePtr)
            tableGlobals[tableName] = TableGlobal(arrayTy, rowType, tablePtr, decl.columns)
        }
    }

    /** 列存储：bool 按位存 i32，name/string 存 C 串指针，其余按宽度。 */
    private fun tableStorage(ty: SemaType): Long = when (ty) {
        SemaType.I32, SemaType.U8, SemaType.Char, SemaType.Bool -> m.i32
        SemaType.I64 -> m.i64
        SemaType.F64 -> m.f64
        else -> m.ptr
    }

    private fun tableConstant(
        value: lang.ast.Expr,
        col: TableColumnDecl,
        tableName: String,
    ): Long = when (value) {
        is lang.ast.IntLit -> m.constInt(tableStorage(semaOf(col.type)), value.value)
        is lang.ast.FloatLit -> m.constReal(value.value)
        is lang.ast.BoolLit -> m.constInt(m.i32, if (value.value) 1L else 0L)
        is lang.ast.CharLit -> m.constInt(m.i32, value.value.toLong())
        is lang.ast.StringLit ->
            m.addCstringGlobal(value.value, ".col.${tableName}.${col.name}.${tableConstCounter++}")

        else -> error("表 enum 列值必须是编译期字面量")
    }

    private fun declareRuntime() {
        fun f(ret: Long, vararg params: Long) = m.typeFunction(ret, params.toList())
        val printfType = m.typeFunction(m.i32, listOf(m.ptr), vararg = true)
        val rt = Runtime(
            retain = m.addFunction("rt_retain", f(m.ptr, m.ptr)),
            release = m.addFunction("rt_release", f(m.void, m.ptr)),
            clone = m.addFunction("rt_clone", f(m.ptr, m.ptr)),
            cow = m.addFunction("rt_cow", f(m.ptr, m.ptr)),
            cowSlot = m.addFunction("rt_cow_slot", f(m.ptr, m.ptr, m.i32)),
            newRecord = m.addFunction("rt_new_record", f(m.ptr, m.i32, m.i32)),
            newMixed = m.addFunction("rt_new_mixed", f(m.ptr, m.i32, m.i32, m.i32)),
            newArray = m.addFunction("rt_new_i32_array", f(m.ptr, m.i32)),
            len = m.addFunction("rt_len", f(m.i32, m.ptr)),
            i32Field = m.addFunction("rt_i32_field", f(m.i32, m.ptr, m.i32)),
            setI32Field = m.addFunction("rt_set_i32_field", f(m.void, m.ptr, m.i32, m.i32)),
            slotI32 = m.addFunction("rt_slot_i32", f(m.i32, m.ptr, m.i32)),
            setSlotI32 = m.addFunction("rt_set_slot_i32", f(m.void, m.ptr, m.i32, m.i32)),
            slotObj = m.addFunction("rt_slot_obj", f(m.ptr, m.ptr, m.i32)),
            setSlotObj = m.addFunction("rt_set_slot_obj", f(m.void, m.ptr, m.i32, m.ptr)),
            i32At = m.addFunction("rt_i32_at", f(m.i32, m.ptr, m.i32)),
            i32Put = m.addFunction("rt_i32_put", f(m.void, m.ptr, m.i32, m.i32)),
            arrayEq = m.addFunction("rt_i32_array_eq", f(m.i32, m.ptr, m.ptr)),
            newStr = m.addFunction("rt_new_str", f(m.ptr, m.ptr, m.i32)),
            strLen = m.addFunction("rt_str_len", f(m.i32, m.ptr)),
            strAt = m.addFunction("rt_str_at", f(m.i32, m.ptr, m.i32)),
            chr = m.addFunction("rt_chr", f(m.i32, m.i32)),
            strFromChar = m.addFunction("rt_str_from_char", f(m.ptr, m.i32)),
            strFromBytes = m.addFunction("rt_str_from_bytes", f(m.ptr, m.ptr)),
            bytes = m.addFunction("rt_bytes", f(m.ptr, m.ptr)),
            strCat = m.addFunction("rt_str_cat", f(m.ptr, m.ptr, m.ptr)),
            printChar = m.addFunction("rt_print_char", f(m.void, m.i32)),
            printStr = m.addFunction("rt_print_str", f(m.void, m.ptr)),
            cstrEq = m.addFunction("rt_cstr_eq", f(m.i32, m.ptr, m.ptr)),
            cstrEqStr = m.addFunction("rt_cstr_eq_str", f(m.i32, m.ptr, m.ptr)),
            strFromCstr = m.addFunction("rt_str_from_cstr", f(m.ptr, m.ptr)),
            printCstr = m.addFunction("rt_print_cstr", f(m.void, m.ptr)),
            newClosure = m.addFunction("rt_new_closure", f(m.ptr, m.ptr, m.ptr, m.ptr)),
            closureFn = m.addFunction("rt_closure_fn", f(m.ptr, m.ptr)),
            closureEnv = m.addFunction("rt_closure_env", f(m.ptr, m.ptr)),
            printf = m.addFunction("printf", printfType),
            printfType = printfType,
            calloc = m.addFunction("calloc", f(m.ptr, m.i64, m.i64)),
            free = m.addFunction("free", f(m.void, m.ptr)),
        )
        runtime = rt
        nlPendingGlobal = m.addGlobal("rt_nl_pending", m.i32, m.constInt(m.i32, 0))
        nlOkGlobal = m.addGlobal("rt_nl_ok", m.i32, m.constInt(m.i32, 0))
    }

    private fun declareFunctions() {
        for (coreFun in program.functions) {
            val decl = coreFun.decl
            normalFns[decl] = m.addFunction("fn_${decl.name}", funType(decl))
            if (coreFun.unique != null) {
                uniqueFns[decl] = m.addFunction("fn_${decl.name}_uq", funType(decl))
            }
        }
        for (decl in adapterOrder) {
            adapterFns[decl] = m.addFunction(functionValueAdapters.getValue(decl), adapterType(decl))
        }
    }

    private fun emitFunctions() {
        for (coreFun in program.functions) {
            val decl = coreFun.decl
            val cloneEntry = failableOf(decl) && coreFun.failPlanViolation != false
            emitFun(coreFun, normalFns.getValue(decl), coreFun.normal, cloneEntry)
            coreFun.unique?.let { emitFun(coreFun, uniqueFns.getValue(decl), it, cloneAtEntry = false) }
        }
        for (info in lambdas) {
            emitDrop(info)
            emitLambdaFunc(info)
        }
        for (decl in adapterOrder) {
            emitAdapter(decl)
        }
    }

    private fun failableOf(decl: FunDecl): Boolean = orParts(decl.returnType) != null

    // ----------------------------------------------------------- function body

    private fun emitFun(coreFun: CoreFunction, fn: Long, fnAnalysis: CoreFnAnalysis, cloneAtEntry: Boolean) {
        val decl = coreFun.decl
        val saved = saveState()
        currentFn = fn
        currentFnType = funType(decl)
        currentFun = decl
        currentFunFrameId = coreFun.frameId
        currentLambda = null
        currentLambdaEnv = 0
        currentNl = 0
        currentNlType = 0
        currentRetType = semaOrUnit(decl.returnType)
        failable = failableOf(decl)
        curAnalysis = fnAnalysis
        varObjParams = decl.params.filter { isInout(it) && repr(semaOf(it.type)) == Repr.Obj }
        varFlatParams = decl.params.filter { isInout(it) && repr(semaOf(it.type)) in setOf(Repr.Flat, Repr.Res) }
        varScalarParams = decl.params.filter {
            isInout(it) && repr(semaOf(it.type)) !in setOf(Repr.Obj, Repr.Unit, Repr.Res, Repr.Flat)
        }
        resetScope()
        paramValues = keptParams(decl).mapIndexed { i, p -> p.name to LLVMCore.LLVMGetParam(fn, i) }.toMap()
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        positionAllocas(entry)
        if (nonLocalTargets.containsKey(decl)) {
            currentNlType = nlRetType(decl)
            currentNl = m.alloca(currentNlType, "nl.frame")
        }
        currentNl.let { if (it != 0L) m.store(zero(currentNlType), it) }
        initValueParams(decl)
        initInoutParams(decl, cloneAtEntry)
        emitBlock(coreFun.body, isFunBody = true)
        if (!m.isTerminated()) emitNormalFallthrough()
        restoreState(saved)
    }

    private fun emitLambdaFunc(info: LambdaInfo) {
        val saved = saveState()
        currentFn = info.fn
        currentFnType = info.fnType
        currentFun = info.targetFun
        currentFunFrameId = info.targetFrameId ?: -1
        currentLambda = info
        currentLambdaEnv = LLVMCore.LLVMGetParam(info.fn, 0)
        currentNl = 0
        currentNlType = 0
        currentRetType = info.funType.ret
        failable = info.targetFun?.let(::failableOf) ?: false
        curAnalysis = CoreFnAnalysis(emptySet(), emptySet())
        varObjParams = emptyList()
        varFlatParams = emptyList()
        varScalarParams = emptyList()
        paramValues = emptyMap()
        resetScope()
        val entry = m.appendBlock(info.fn, "entry")
        m.positionAtEnd(entry)
        positionAllocas(entry)
        // env fields
        var field = 0
        if (envHasNl(info)) field++ // nl 字段由闭包创建时写入，lambda 内只读
        for (cap in info.captures) {
            val addr = m.alloca(llvmType(cap.type), "cap.${cap.name}")
            val fieldPtr = m.structGep(info.envType, currentLambdaEnv, field, "cap.ptr")
            m.store(m.load(llvmType(cap.type), fieldPtr, "cap.v"), addr)
            scope.last() += Binding(cap.name, cap.type, addr, owned = false)
            usedLocalNames += cap.name
            field++
        }
        lambdaKeptParams(info).forEachIndexed { j, p ->
            val addr = m.alloca(llvmType(p.third), "p.${p.second}")
            m.store(LLVMCore.LLVMGetParam(info.fn, j + 1), addr)
            scope.last() += Binding(p.second, p.third, addr, owned = false)
            usedLocalNames += p.second
        }
        info.expr.body.stmts.forEach { if (!m.isTerminated()) emitStmt(it) }
        if (!m.isTerminated()) {
            info.expr.tailExpr?.let { tail ->
                val v = emitExpr(tail, own = true)
                if (!m.isTerminated()) emitLambdaReturn(v)
            }
        }
        if (!m.isTerminated()) {
            releaseAll()
            if (currentRetType == SemaType.Unit) m.retVoid() else m.ret(zero(llvmType(currentRetType)))
        }
        restoreState(saved)
    }

    private fun emitAdapter(decl: FunDecl) {
        val saved = saveState()
        val fn = adapterFns.getValue(decl)
        currentFn = fn
        currentFnType = adapterType(decl)
        currentFun = decl
        currentFunFrameId = frameIdOf(decl)
        currentLambda = null
        currentLambdaEnv = 0
        currentNl = 0
        currentNlType = 0
        currentRetType = semaOrUnit(decl.returnType)
        failable = failableOf(decl)
        curAnalysis = CoreFnAnalysis(emptySet(), emptySet())
        varObjParams = emptyList()
        varFlatParams = emptyList()
        varScalarParams = emptyList()
        paramValues = emptyMap()
        resetScope()
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        positionAllocas(entry)
        val target = normalFns.getValue(decl)
        val args = adapterKept(decl).mapIndexed { i, _ -> LLVMCore.LLVMGetParam(fn, i + 1) }
        val call = m.call(funType(decl), target, args, "call")
        if (semaOrUnit(decl.returnType) == SemaType.Unit) m.retVoid() else m.ret(call)
        restoreState(saved)
    }

    private data class SavedState(
        val currentFn: Long,
        val currentFnType: Long,
        val currentFun: FunDecl?,
        val currentFunFrameId: Int,
        val currentLambda: LambdaInfo?,
        val currentLambdaEnv: Long,
        val currentNl: Long,
        val currentNlType: Long,
        val currentRetType: SemaType,
        val failable: Boolean,
        val curAnalysis: CoreFnAnalysis,
        val varObjParams: List<Param>,
        val varFlatParams: List<Param>,
        val varScalarParams: List<Param>,
        val paramValues: Map<String, Long>,
        val scope: List<MutableList<Binding>>,
        val usedLocalNames: Set<String>,
        val loopFrames: List<Int>,
        val pendingTemps: List<Pair<Long, SemaType>>,
    )

    private fun saveState() = SavedState(
        currentFn, currentFnType, currentFun, currentFunFrameId, currentLambda, currentLambdaEnv, currentNl, currentNlType,
        currentRetType, failable, curAnalysis, varObjParams, varFlatParams, varScalarParams, paramValues,
        scope.toList(), usedLocalNames.toSet(), loopFrames.toList(), pendingTemps.toList(),
    )

    private fun restoreState(s: SavedState) {
        currentFn = s.currentFn
        currentFnType = s.currentFnType
        currentFun = s.currentFun
        currentFunFrameId = s.currentFunFrameId
        currentLambda = s.currentLambda
        currentLambdaEnv = s.currentLambdaEnv
        currentNl = s.currentNl
        currentNlType = s.currentNlType
        currentRetType = s.currentRetType
        failable = s.failable
        curAnalysis = s.curAnalysis
        varObjParams = s.varObjParams
        varFlatParams = s.varFlatParams
        varScalarParams = s.varScalarParams
        paramValues = s.paramValues
        scope.clear(); scope.addAll(s.scope)
        usedLocalNames.clear(); usedLocalNames.addAll(s.usedLocalNames)
        loopFrames.clear(); loopFrames.addAll(s.loopFrames)
        pendingTemps.clear(); pendingTemps.addAll(s.pendingTemps)
    }

    private fun resetScope() {
        scope.clear()
        usedLocalNames.clear()
        loopFrames.clear()
        pendingTemps.clear()
        inoutAddrs.clear()
        scope.add(mutableListOf())
    }

    private fun positionAllocas(entry: Long) {
        m.positionAtEnd(entry)
        val dummy = m.allocaHere(m.i8, "entry.dummy")
        m.positionBefore(entry, dummy)
    }

    private fun initValueParams(decl: FunDecl) {
        for (p in decl.params) {
            if (isInout(p) || isMark(p.type)) continue
            val ty = semaOf(p.type)
            val addr = m.alloca(llvmType(ty), "v.${p.name}")
            m.store(paramValues.getValue(p.name), addr)
            scope.last() += Binding(p.name, ty, addr, owned = false)
            usedLocalNames += p.name
        }
    }

    private fun initInoutParams(decl: FunDecl, cloneAtEntry: Boolean) {
        val rt = runtime!!
        for (p in varObjParams) {
            val ptr = paramValues.getValue(p.name)
            val old = m.load(m.ptr, ptr, "p.${p.name}")
            val v = if (failable && cloneAtEntry && p.kind == BindKind.Var) {
                m.call(m.typeFunction(m.ptr, listOf(m.ptr)), rt.clone, listOf(old), "clone")
            } else {
                m.call(m.typeFunction(m.ptr, listOf(m.ptr)), rt.retain, listOf(old), "retain")
            }
            val addr = m.alloca(m.ptr, "v.${p.name}")
            m.store(v, addr)
            inoutAddrs[p.name] = addr
            scope.last() += Binding(p.name, semaOf(p.type), addr, owned = false)
        }
        for (p in varFlatParams) {
            val ty = semaOf(p.type)
            val ptr = paramValues.getValue(p.name)
            val addr = m.alloca(llvmType(ty), "v.${p.name}")
            val v = m.load(llvmType(ty), ptr, "p.${p.name}")
            m.store(v, addr)
            retainValue(v, ty)
            inoutAddrs[p.name] = addr
            scope.last() += Binding(p.name, ty, addr, owned = false)
        }
        for (p in varScalarParams) {
            val ty = semaOf(p.type)
            val ptr = paramValues.getValue(p.name)
            val addr = m.alloca(llvmType(ty), "v.${p.name}")
            val v = m.load(llvmType(ty), ptr, "p.${p.name}")
            m.store(v, addr)
            inoutAddrs[p.name] = addr
            scope.last() += Binding(p.name, ty, addr, owned = false)
        }
    }

    // ------------------------------------------------------------- statements

    private fun emitBlock(block: Block, isFunBody: Boolean = false) {
        for (stmt in block.stmts) {
            if (m.isTerminated()) break
            emitStmt(stmt)
        }
        if (!isFunBody && !m.isTerminated()) releaseFrame(scope.last())
    }

    private fun emitStmt(stmt: Stmt) {
        if (m.isTerminated()) return
        when (stmt) {
            is BindStmt -> {
                if (isMark(stmt.value.type)) return
                val v = emitExpr(stmt.value, own = stmt.owned)
                if (!m.isTerminated()) declareLocal(stmt.name, stmt.value.type, v.value, owned = stmt.owned)
            }

            is AssignStmt -> emitAssign(stmt)
            is WhileStmt -> {
                val condBB = m.appendBlock(currentFn, "while.cond")
                val bodyBB = m.appendBlock(currentFn, "while.body")
                val endBB = m.appendBlock(currentFn, "while.end")
                m.br(condBB)
                m.positionAtEnd(condBB)
                val c = truthy(emitExpr(stmt.cond, own = true).value, stmt.cond.type)
                m.condBr(c, bodyBB, endBB)
                m.positionAtEnd(bodyBB)
                scope.addLast(mutableListOf())
                loopFrames.addLast(scope.size - 1)
                val savedEnd = loopEndBlock
                loopEndBlock = endBB
                emitBlock(stmt.body)
                loopFrames.removeLast()
                loopEndBlock = savedEnd
                if (!m.isTerminated()) m.br(condBB)
                scope.removeLast()
                m.positionAtEnd(endBB)
            }

            is ForStmt -> emitFor(stmt)
            is ExitStmt -> {
                val value = stmt.value
                val v = value?.let { emitExpr(it, own = true) }
                if (!m.isTerminated()) emitExitStmt(stmt, v, value?.type ?: SemaType.Unit)
            }

            is BreakStmt -> {
                scope.drop(loopFrames.last()).asReversed().forEach(::releaseFrame)
                m.br(loopEndBlock ?: error("break 不在循环中"))
            }

            is ExprStmt -> {
                val v = emitExpr(stmt.expr, own = true)
                if (!m.isTerminated() && v.release && !alwaysReturnsExpr(stmt.expr)) releaseValue(
                    v.value,
                    stmt.expr.type
                )
            }

            is ScopeStmt -> {
                scope.addLast(mutableListOf())
                emitBlock(stmt.block)
                scope.removeLast()
            }

            is MultiBranch -> {
                val endBB = m.appendBlock(currentFn, "multi.end")
                for (branch in stmt.branches) {
                    if (m.isTerminated()) break
                    val cond = truthy(emitExpr(branch.cond, own = true).value, branch.cond.type)
                    if (m.isTerminated()) break
                    val bodyBB = m.appendBlock(currentFn, "multi.body")
                    val nextBB = m.appendBlock(currentFn, "multi.next")
                    m.condBr(cond, bodyBB, nextBB)
                    m.positionAtEnd(bodyBB)
                    scope.addLast(mutableListOf())
                    emitBlock(branch.block)
                    scope.removeLast()
                    if (!m.isTerminated()) m.br(endBB)
                    m.positionAtEnd(nextBB)
                }
                if (!m.isTerminated()) {
                    val elseBlock = stmt.elseBlock
                    if (elseBlock != null) {
                        scope.addLast(mutableListOf())
                        emitBlock(elseBlock)
                        scope.removeLast()
                    }
                    if (!m.isTerminated()) m.br(endBB)
                }
                m.positionAtEnd(endBB)
            }
        }
    }

    private var loopEndBlock: Long? = null

    private fun emitFor(stmt: ForStmt) {
        if (stmt.end != null) {
            val lo = emitExpr(stmt.start, own = true)
            val hi = emitExpr(stmt.end, own = true)
            scope.addLast(mutableListOf())
            val addr = m.alloca(m.i32, "v.${stmt.name}")
            m.store(lo.value, addr)
            scope.last() += Binding(stmt.name, SemaType.I32, addr, owned = false)
            val condBB = m.appendBlock(currentFn, "for.cond")
            val bodyBB = m.appendBlock(currentFn, "for.body")
            val endBB = m.appendBlock(currentFn, "for.end")
            m.br(condBB)
            m.positionAtEnd(condBB)
            val cur = m.load(m.i32, addr, "i")
            val cond = m.icmp(LlvmPred.IntSlt, cur, hi.value, "for.cmp")
            m.condBr(cond, bodyBB, endBB)
            m.positionAtEnd(bodyBB)
            val savedEnd = loopEndBlock
            loopEndBlock = endBB
            scope.addLast(mutableListOf())
            loopFrames.addLast(scope.size - 1)
            emitBlock(stmt.body)
            loopFrames.removeLast()
            if (!m.isTerminated()) {
                val next = m.intAdd(m.load(m.i32, addr, "i"), m.constInt(m.i32, 1), "i.next")
                m.store(next, addr)
                m.br(condBB)
            }
            scope.removeLast()
            loopEndBlock = savedEnd
            scope.removeLast()
            m.positionAtEnd(endBB)
            return
        }

        val xs = emitExpr(stmt.start, own = true)
        val isStr = stmt.start.type == SemaType.Str
        val lenFn = if (isStr) runtime!!.strLen else runtime!!.len
        val atFn = if (isStr) runtime!!.strAt else runtime!!.i32At
        val elemTy = if (isStr) SemaType.Char else SemaType.I32
        scope.addLast(mutableListOf())
        val buffer = declareLocal("iter${lambdaCounter++}", stmt.start.type, xs.value)
        val count = declareLocal("itern${lambdaCounter++}", SemaType.I32, m.constInt(m.i32, 0))
        // 长度提升为循环前一次求值
        m.store(m.call(m.typeFunction(m.i32, listOf(m.ptr)), lenFn, listOf(m.load(m.ptr, buffer)), "len"), count)
        val elemAddr = m.alloca(llvmType(elemTy), "v.${stmt.name}")
        scope.last() += Binding(stmt.name, elemTy, elemAddr, owned = false)
        val idx = m.alloca(m.i32, "i")
        m.store(m.constInt(m.i32, 0), idx)
        val condBB = m.appendBlock(currentFn, "foreach.cond")
        val bodyBB = m.appendBlock(currentFn, "foreach.body")
        val endBB = m.appendBlock(currentFn, "foreach.end")
        m.br(condBB)
        m.positionAtEnd(condBB)
        val i = m.load(m.i32, idx, "i")
        val n = m.load(m.i32, count, "n")
        val cond = m.icmp(LlvmPred.IntSlt, i, n, "foreach.cmp")
        m.condBr(cond, bodyBB, endBB)
        m.positionAtEnd(bodyBB)
        val elem = m.call(
            m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
            atFn,
            listOf(m.load(m.ptr, buffer), i),
            "elem",
        )
        m.store(elem, elemAddr)
        val savedEnd = loopEndBlock
        loopEndBlock = endBB
        scope.addLast(mutableListOf())
        loopFrames.addLast(scope.size - 1)
        emitBlock(stmt.body)
        loopFrames.removeLast()
        if (!m.isTerminated()) {
            m.store(m.intAdd(m.load(m.i32, idx, "i"), m.constInt(m.i32, 1), "i.next"), idx)
            m.br(condBB)
        }
        scope.removeLast()
        loopEndBlock = savedEnd
        m.positionAtEnd(endBB)
        releaseFrame(scope.last())
        scope.removeLast()
    }

    private fun emitAssign(stmt: AssignStmt) {
        currentAssign = stmt
        when (val t = stmt.target) {
            is NameLValue -> {
                val v = emitExpr(stmt.value, own = true)
                if (m.isTerminated()) return
                val b = binding(t.name)
                releaseValue(m.load(llvmType(b.type), b.addr, "old"), b.type)
                m.store(v.value, b.addr)
            }

            is FieldLValue -> {
                val root = rootNameLValue(t)
                if (isFlatRoot(root)) {
                    val v = emitExpr(stmt.value, own = true)
                    if (m.isTerminated()) return
                    val b = binding(root.name)
                    val st = b.type as SemaType.Struct
                    val p = m.structGep(flatStructTypes[st.name]!!, b.addr, fieldIndex(st, t.field), "f")
                    m.store(v.value, p)
                    return
                }
                if (rootKind(root) == BindKind.Var && needCow()) {
                    val b = binding(root.name)
                    m.store(
                        m.call(
                            m.typeFunction(m.ptr, listOf(m.ptr)),
                            runtime!!.cow,
                            listOf(m.load(m.ptr, b.addr)),
                            "cow"
                        ), b.addr
                    )
                }
                val v = emitExpr(stmt.value, own = true)
                if (m.isTerminated()) return
                val (recv, index, fieldRepr) = fieldPath(t)
                val mixed = mixedStruct(root)
                val recvV = m.load(m.ptr, recv)
                when (fieldRepr) {
                    Repr.I32, Repr.Bool -> {
                        val fn = if (mixed) runtime!!.setSlotI32 else runtime!!.setI32Field
                        m.call(
                            m.typeFunction(m.void, listOf(m.ptr, m.i32, m.i32)),
                            fn,
                            listOf(recvV, m.constInt(m.i32, index.toLong()), v.value),
                        )
                    }

                    Repr.Obj -> {
                        m.call(
                            m.typeFunction(m.void, listOf(m.ptr, m.i32, m.ptr)),
                            runtime!!.setSlotObj,
                            listOf(recvV, m.constInt(m.i32, index.toLong()), v.value),
                        )
                        releaseValue(v.value, stmt.value.type)
                    }

                    else -> Unit
                }
            }

            is IndexLValue -> {
                val arr = emitArrayForIndex(t.receiver)
                val idx = emitExpr(t.index, own = true)
                val v = emitExpr(stmt.value, own = true)
                if (m.isTerminated()) return
                m.call(
                    m.typeFunction(m.void, listOf(m.ptr, m.i32, m.i32)),
                    runtime!!.i32Put,
                    listOf(arr, idx.value, v.value),
                )
            }

            else -> Unit
        }
    }

    private fun isFlatRoot(root: NameLValue): Boolean =
        (root.symbol?.type as? SemaType.Struct)?.name in flat

    private fun mixedStruct(root: NameLValue): Boolean {
        val ty = root.symbol?.type as? SemaType.Struct ?: return false
        return structFields[ty.name]!!.any { it.second == Repr.Obj }
    }

    private fun fieldIndex(ty: SemaType.Struct, field: String): Int =
        structFields[ty.name]!!.indexOfFirst { it.first == field }

    private fun emitArrayForIndex(lv: LValue): Long = when (lv) {
        is NameLValue -> {
            if (rootKind(lv) == BindKind.Var && needCow()) {
                val b = binding(lv.name)
                m.store(
                    m.call(
                        m.typeFunction(m.ptr, listOf(m.ptr)),
                        runtime!!.cow,
                        listOf(m.load(m.ptr, b.addr)),
                        "cow"
                    ), b.addr
                )
            }
            m.load(m.ptr, binding(lv.name).addr)
        }

        is FieldLValue -> {
            val root = rootNameLValue(lv)
            if (rootKind(root) == BindKind.Var && needCow()) {
                val b = binding(root.name)
                m.store(
                    m.call(
                        m.typeFunction(m.ptr, listOf(m.ptr)),
                        runtime!!.cow,
                        listOf(m.load(m.ptr, b.addr)),
                        "cow"
                    ), b.addr
                )
            }
            val (_, index, _) = fieldPath(lv)
            val recv = m.load(m.ptr, binding(root.name).addr)
            if (rootKind(root) == BindKind.Var) {
                m.call(
                    m.typeFunction(m.ptr, listOf(m.ptr, m.i32)),
                    runtime!!.cowSlot,
                    listOf(recv, m.constInt(m.i32, index.toLong())),
                    "slot"
                )
            } else {
                m.call(
                    m.typeFunction(m.ptr, listOf(m.ptr, m.i32)),
                    runtime!!.slotObj,
                    listOf(recv, m.constInt(m.i32, index.toLong())),
                    "slot"
                )
            }
        }

        else -> error("不支持的下标左值")
    }

    private fun rootNameLValue(lv: LValue): NameLValue = when (lv) {
        is NameLValue -> lv
        is FieldLValue -> rootNameLValue(lv.receiver)
        is IndexLValue -> rootNameLValue(lv.receiver)
        else -> error("unsupported lvalue")
    }

    private fun rootKind(lv: NameLValue): BindKind = when (val s = lv.symbol) {
        is LocalSymbol -> s.kind
        is ParamSymbol -> s.kind
        else -> BindKind.Val
    }

    private fun fieldPath(lv: FieldLValue): Triple<Long, Int, Repr> {
        val recvLv = lv.receiver as? NameLValue ?: error("第一版只支持 x.field 赋值")
        val structName = (recvLv.symbol!!.type as SemaType.Struct).name
        val fields = structFields[structName]!!
        val index = fields.indexOfFirst { it.first == lv.field }
        return Triple(binding(recvLv.name).addr, index, fields[index].second)
    }

    // ------------------------------------------------------------- expressions

    private fun emitExpr(expr: Expr, own: Boolean): V = when (expr) {
        is IntLit -> {
            val r = when (expr.tag) {
                "i64" -> Repr.I64
                "u8" -> Repr.U8
                else -> Repr.I32
            }
            V(m.constInt(llvmType(expr.type), expr.value), r, false, expr.type)
        }

        is BoolLit -> V(m.constInt(m.i32, if (expr.value) 1 else 0), Repr.Bool, false, SemaType.Bool)
        is CharLit -> V(m.constInt(m.i32, expr.value.toLong()), Repr.Char, false, SemaType.Char)
        is FloatLit -> V(m.constReal(expr.value), Repr.F64, false, SemaType.F64)
        is StringLit -> emitStrLit(expr)
        is ZeroExpr -> {
            val ty = expr.type
            V(zero(llvmType(ty)), repr(ty), false, ty)
        }

        is TagExpr -> {
            val v = emitExpr(expr.value, own = false)
            val ty = expr.value.type
            val tag = when {
                ty is SemaType.Or -> m.extractValue(v.value, 0, "tag")
                ty is SemaType.Variant && ty.name !in flatVariants ->
                    m.call(
                        m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
                        runtime!!.i32Field,
                        listOf(v.value, m.constInt(m.i32, 0)),
                        "tag"
                    )

                else -> v.value
            }
            V(tag, Repr.I32, false, expr.type)
        }

        is PayloadExpr -> {
            val v = emitExpr(expr.value, own = false)
            val ty = expr.value.type
            val payload = when {
                ty is SemaType.Or -> m.extractValue(v.value, if (expr.ok == true) 1 else 2, "payload")
                ty is SemaType.Variant && ty.name !in flatVariants ->
                    m.call(
                        m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
                        runtime!!.i32Field,
                        listOf(v.value, m.constInt(m.i32, 1)),
                        "payload"
                    )

                else -> v.value
            }
            V(payload, repr(expr.type), false, expr.type)
        }

        is CastExpr -> {
            val inner = emitExpr(expr.inner, own = true)
            val to = expr.type
            V(castValue(inner.value, expr.inner.type, to), repr(to), false, to)
        }

        is NameExpr -> nameExpr(expr, own)
        is ResultExpr -> {
            val ty = expr.type as SemaType.Or
            val value = emitExpr(expr.args.single(), own = true)
            val ok = expr.variant == "ok"
            val t = buildResult(ty, ok, value.value, if (ok) ty.ok else ty.err, ok)
            V(t, Repr.Res, true, ty)
        }

        is UnaryMinus -> {
            val inner = emitExpr(expr.inner, own = true)
            val v = when (expr.type) {
                SemaType.F64 -> m.fNeg(inner.value, "neg")
                SemaType.U8 -> m.trunc(m.neg(promoteU8(inner.value), "neg"), m.i8, "neg.u8")
                else -> m.neg(inner.value, "neg")
            }
            V(v, repr(expr.type), false, expr.type)
        }

        is BinaryExpr -> withTemps { emitBin(expr) }
        is FieldExpr -> emitField(expr, own)
        is IndexExpr -> {
            val recv = emitExpr(expr.receiver, own = false)
            val idx = emitExpr(expr.index, own = true)
            val isStr = expr.receiver.type == SemaType.Str
            val at = if (isStr) runtime!!.strAt else runtime!!.i32At
            val r = if (isStr) Repr.Char else Repr.I32
            val v = m.call(m.typeFunction(m.i32, listOf(m.ptr, m.i32)), at, listOf(recv.value, idx.value), "at")
            V(v, r, false, expr.type)
        }

        is CallExpr -> withTemps { emitCall(expr) }
        is NewExpr -> withTemps { emitNew(expr) }
        is MatchExpr -> emitMatch(expr)
        is CatchExpr -> error("LlvmEmitter: CoreCatchExpr 应已由 LowerCatch 下降")
        is IfExpr -> emitIfExpr(expr)
        is BlockExpr -> emitBlockValue(expr.block)
        is FailExpr -> error("LlvmEmitter: CoreFailExpr 应已由 LowerCatch 下降")

        is LambdaExpr -> {
            val info = lambdaByExpr[expr] ?: error("Lambda info not found for expression")
            emitClosure(info)
        }
    }

    private fun emitStrLit(expr: StringLit): V {
        val bytes = expr.value.encodeToByteArray()
        val g = m.globalString(expr.value, "str")
        val len = m.constInt(m.i32, bytes.size.toLong())
        val obj = m.call(m.typeFunction(m.ptr, listOf(m.ptr, m.i32)), runtime!!.newStr, listOf(g, len), "str")
        return V(obj, Repr.Obj, true, SemaType.Str)
    }

    private fun nameExpr(expr: NameExpr, own: Boolean): V {
        if (expr.symbol is ConstSymbol) {
            constI32[expr.name]?.let { return V(m.constInt(m.i32, it), Repr.I32, false, SemaType.I32) }
        }
        if (isMark(expr.type)) return V(m.constInt(m.i32, 0), Repr.Unit, false, expr.type)
        if (expr.symbol is VariantSymbol) {
            variantInfo[expr.name]?.let { return emitVariant(it.first, it.second, null) }
        }
        if (expr.symbol is FunSymbol) {
            val decl = funDecls[expr.name] ?: error("未知函数 ${expr.name}")
            val adapter = adapterFns[decl] ?: error("函数 ${expr.name} 不能作为函数值")
            val obj = m.call(
                m.typeFunction(m.ptr, listOf(m.ptr, m.ptr, m.ptr)),
                runtime!!.newClosure,
                listOf(adapter, m.constNull(m.ptr), m.constNull(m.ptr)),
                "closure",
            )
            return V(obj, Repr.Obj, true, expr.type)
        }
        val b = binding(expr.name)
        val r = repr(expr.type)
        val loaded = m.load(llvmType(b.type), b.addr, "v.${expr.name}")
        if (r == Repr.Res && own) {
            retainValue(loaded, expr.type)
            return V(loaded, r, true, expr.type)
        }
        if (r != Repr.Obj) return V(loaded, r, false, expr.type)
        if (own && expr.move) {
            m.store(m.constNull(m.ptr), b.addr)
            return V(loaded, Repr.Obj, true, expr.type)
        }
        if (!own) return V(loaded, Repr.Obj, false, expr.type)
        val retained = m.call(m.typeFunction(m.ptr, listOf(m.ptr)), runtime!!.retain, listOf(loaded), "retain")
        return V(retained, Repr.Obj, true, expr.type)
    }

    private fun emitBin(expr: BinaryExpr): V {
        when (expr.op) {
            BinOp.And -> {
                val left = emitExpr(expr.left, own = true)
                val addr = m.alloca(m.i32, "and")
                m.store(m.constInt(m.i32, 0), addr)
                val rhsBB = m.appendBlock(currentFn, "and.rhs")
                val endBB = m.appendBlock(currentFn, "and.end")
                m.condBr(truthy(left.value, expr.left.type), rhsBB, endBB)
                m.positionAtEnd(rhsBB)
                val right = emitExpr(expr.right, own = true)
                if (!m.isTerminated()) m.store(right.value, addr)
                if (!m.isTerminated()) m.br(endBB)
                m.positionAtEnd(endBB)
                return V(m.load(m.i32, addr), Repr.Bool, false, SemaType.Bool)
            }

            BinOp.Or -> {
                val left = emitExpr(expr.left, own = true)
                val addr = m.alloca(m.i32, "or")
                m.store(m.constInt(m.i32, 1), addr)
                val rhsBB = m.appendBlock(currentFn, "or.rhs")
                val endBB = m.appendBlock(currentFn, "or.end")
                m.condBr(truthy(left.value, expr.left.type), endBB, rhsBB)
                m.positionAtEnd(rhsBB)
                val right = emitExpr(expr.right, own = true)
                if (!m.isTerminated()) m.store(right.value, addr)
                if (!m.isTerminated()) m.br(endBB)
                m.positionAtEnd(endBB)
                return V(m.load(m.i32, addr), Repr.Bool, false, SemaType.Bool)
            }

            BinOp.Eq, BinOp.Ne -> return emitEq(expr)
            BinOp.Add if expr.left.type == SemaType.Str -> {
                val l = hold(emitExpr(expr.left, own = true), expr.left.type)
                val r = emitExpr(expr.right, own = true)
                val obj = m.call(
                    m.typeFunction(m.ptr, listOf(m.ptr, m.ptr)),
                    runtime!!.strCat,
                    listOf(l.value, r.value),
                    "cat",
                )
                releaseValue(l.value, expr.left.type)
                releaseValue(r.value, expr.right.type)
                return V(obj, Repr.Obj, true, SemaType.Str)
            }

            else -> Unit
        }
        val l = emitExpr(expr.left, own = true)
        val r = emitExpr(expr.right, own = true)
        val promo = promoteCompare(expr.left.type, expr.right.type)
        val outRepr = when (expr.op) {
            BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div -> repr(expr.type)
            else -> Repr.Bool
        }
        if (expr.op in setOf(BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge)) {
            val p = promo ?: expr.left.type
            val lv = convertNumeric(l.value, expr.left.type, p)
            val rv = convertNumeric(r.value, expr.right.type, p)
            val pred = when (expr.op) {
                BinOp.Lt -> if (p == SemaType.F64) LlvmPred.Flt else if (p == SemaType.Char) LlvmPred.IntUlt else LlvmPred.IntSlt
                BinOp.Le -> if (p == SemaType.F64) LlvmPred.Fle else if (p == SemaType.Char) LlvmPred.IntUle else LlvmPred.IntSle
                BinOp.Gt -> if (p == SemaType.F64) LlvmPred.Fgt else if (p == SemaType.Char) LlvmPred.IntUgt else LlvmPred.IntSgt
                else -> if (p == SemaType.F64) LlvmPred.Fge else if (p == SemaType.Char) LlvmPred.IntUge else LlvmPred.IntSge
            }
            val cmp = if (p == SemaType.F64) m.fcmp(pred, lv, rv, "cmp") else m.icmp(pred, lv, rv, "cmp")
            return V(m.zext(cmp, m.i32, "b"), Repr.Bool, false, SemaType.Bool)
        }
        val result = when (expr.op) {
            BinOp.Add -> arith(expr.type, l.value, r.value, "add", m::fAdd, m::intAdd)
            BinOp.Sub -> arith(expr.type, l.value, r.value, "sub", m::fSub, m::intSub)
            BinOp.Mul -> arith(expr.type, l.value, r.value, "mul", m::fMul, m::intMul)
            BinOp.Div -> arith(expr.type, l.value, r.value, "div", m::fDiv, m::intDiv)
            else -> error("unreachable")
        }
        return V(result, outRepr, false, expr.type)
    }

    private fun arith(
        ty: SemaType,
        l: Long,
        r: Long,
        name: String,
        fop: (Long, Long, String) -> Long,
        iop: (Long, Long, String) -> Long,
    ): Long = when (ty) {
        SemaType.F64 -> fop(l, r, name)
        SemaType.U8 -> m.trunc(iop(promoteU8(l), promoteU8(r), name), m.i8, "$name.u8")
        else -> iop(l, r, name)
    }

    private fun promoteU8(v: Long): Long = m.zext(v, m.i32, "u8.promote")

    private fun emitEq(expr: BinaryExpr): V {
        val l = hold(emitExpr(expr.left, own = true), expr.left.type)
        val r = hold(emitExpr(expr.right, own = true), expr.right.type)
        val promo = promoteCompare(expr.left.type, expr.right.type)
        val eq: Long = if (promo != null) {
            val lv = convertNumeric(l.value, expr.left.type, promo)
            val rv = convertNumeric(r.value, expr.right.type, promo)
            if (promo == SemaType.F64) m.fcmp(LlvmPred.Foeq, lv, rv, "eq")
            else m.icmp(LlvmPred.IntEq, lv, rv, "eq")
        } else when (val ty = expr.left.type) {
            SemaType.ArrayI32, SemaType.Str ->
                if (expr.right.type == SemaType.Name) {
                    truthyI32(
                        m.call(
                            m.typeFunction(m.i32, listOf(m.ptr, m.ptr)),
                            runtime!!.cstrEqStr,
                            listOf(r.value, l.value),
                            "eq",
                        ),
                    )
                } else {
                    truthyI32(
                        m.call(m.typeFunction(m.i32, listOf(m.ptr, m.ptr)), runtime!!.arrayEq, listOf(l.value, r.value), "eq"),
                    )
                }

            SemaType.Name -> {
                val fn = if (expr.right.type == SemaType.Name) runtime!!.cstrEq else runtime!!.cstrEqStr
                truthyI32(m.call(m.typeFunction(m.i32, listOf(m.ptr, m.ptr)), fn, listOf(l.value, r.value), "eq"))
            }

            is SemaType.Struct -> {
                val fields = structFields[ty.name]!!
                if (ty.name in flat) {
                    var acc: Long? = null
                    fields.forEachIndexed { i, (_, rep) ->
                        val lv = m.extractValue(l.value, i, "lf")
                        val rv = m.extractValue(r.value, i, "rf")
                        val one = eqScalar(lv, rv, rep)
                        acc = if (acc == null) one else m.intAnd(acc, one, "eq.and")
                    }
                    acc ?: m.constInt(m.i1, 1)
                } else {
                    val mixed = fields.any { it.second == Repr.Obj }
                    var acc: Long? = null
                    fields.forEachIndexed { i, (_, rep) ->
                        val one = if (rep == Repr.Obj) {
                            val ls = m.call(
                                m.typeFunction(m.ptr, listOf(m.ptr, m.i32)),
                                runtime!!.slotObj,
                                listOf(l.value, m.constInt(m.i32, i.toLong())),
                                "ls"
                            )
                            val rs = m.call(
                                m.typeFunction(m.ptr, listOf(m.ptr, m.i32)),
                                runtime!!.slotObj,
                                listOf(r.value, m.constInt(m.i32, i.toLong())),
                                "rs"
                            )
                            val cmp = m.call(
                                m.typeFunction(m.i32, listOf(m.ptr, m.ptr)),
                                runtime!!.arrayEq,
                                listOf(ls, rs),
                                "eq"
                            )
                            truthyI32(cmp)
                        } else {
                            val get = if (mixed) runtime!!.slotI32 else runtime!!.i32Field
                            val lv = m.call(
                                m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
                                get,
                                listOf(l.value, m.constInt(m.i32, i.toLong())),
                                "lf"
                            )
                            val rv = m.call(
                                m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
                                get,
                                listOf(r.value, m.constInt(m.i32, i.toLong())),
                                "rf"
                            )
                            m.icmp(LlvmPred.IntEq, lv, rv, "eq")
                        }
                        acc = if (acc == null) one else m.intAnd(acc, one, "eq.and")
                    }
                    acc ?: m.constInt(m.i1, 1)
                }
            }

            is SemaType.Variant -> {
                if (ty.name in flatVariants) {
                    m.icmp(LlvmPred.IntEq, l.value, r.value, "eq")
                } else {
                    val n = variantNFields[ty.name]!!
                    val lt = m.call(
                        m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
                        runtime!!.i32Field,
                        listOf(l.value, m.constInt(m.i32, 0)),
                        "lt"
                    )
                    val rt = m.call(
                        m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
                        runtime!!.i32Field,
                        listOf(r.value, m.constInt(m.i32, 0)),
                        "rt"
                    )
                    var acc = m.icmp(LlvmPred.IntEq, lt, rt, "tag")
                    if (n > 1) {
                        val lp = m.call(
                            m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
                            runtime!!.i32Field,
                            listOf(l.value, m.constInt(m.i32, 1)),
                            "lp"
                        )
                        val rp = m.call(
                            m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
                            runtime!!.i32Field,
                            listOf(r.value, m.constInt(m.i32, 1)),
                            "rp"
                        )
                        acc = m.intAnd(acc, m.icmp(LlvmPred.IntEq, lp, rp, "payload"), "eq")
                    }
                    acc
                }
            }

            SemaType.F64 -> m.fcmp(LlvmPred.Foeq, l.value, r.value, "eq")
            else -> m.icmp(LlvmPred.IntEq, l.value, r.value, "eq")
        }
        val result = if (expr.op == BinOp.Eq) eq else m.intNot(eq, "ne")
        releaseValue(l.value, expr.left.type)
        releaseValue(r.value, expr.right.type)
        return V(m.zext(result, m.i32, "b"), Repr.Bool, false, SemaType.Bool)
    }

    private fun eqScalar(l: Long, r: Long, rp: Repr): Long = when (rp) {
        Repr.F64 -> m.fcmp(LlvmPred.Foeq, l, r, "eq")
        else -> m.icmp(LlvmPred.IntEq, l, r, "eq")
    }

    private fun emitIfExpr(expr: IfExpr): V {
        val c = truthy(emitExpr(expr.cond, own = true).value, expr.cond.type)
        val ty = expr.type
        val r = repr(ty)
        val addr = if (r == Repr.Unit) 0L else m.alloca(llvmType(ty), "if.result")
        val thenBB = m.appendBlock(currentFn, "ifexpr.then")
        val elseBB = m.appendBlock(currentFn, "ifexpr.else")
        val endBB = m.appendBlock(currentFn, "ifexpr.end")
        m.condBr(c, thenBB, elseBB)
        m.positionAtEnd(thenBB)
        scope.addLast(mutableListOf())
        val tv = emitBlockValue(expr.thenBlock)
        if (!m.isTerminated()) {
            if (addr != 0L) m.store(tv.value, addr)
            m.br(endBB)
        }
        scope.removeLast()
        m.positionAtEnd(elseBB)
        scope.addLast(mutableListOf())
        if (expr.elseBlock != null) {
            val ev = emitBlockValue(expr.elseBlock)
            if (!m.isTerminated()) {
                if (addr != 0L) m.store(ev.value, addr)
                m.br(endBB)
            }
        } else if (!m.isTerminated()) {
            m.br(endBB)
        }
        scope.removeLast()
        m.positionAtEnd(endBB)
        return if (addr == 0L) V(m.constInt(m.i32, 0), Repr.Unit, false, SemaType.Unit)
        else V(m.load(llvmType(ty), addr), r, r == Repr.Obj || r == Repr.Res, ty)
    }

    private fun emitBlockValue(block: Block): V {
        if (block.stmts.isEmpty()) return V(m.constInt(m.i32, 0), Repr.Unit, false, SemaType.Unit)
        scope.addLast(mutableListOf())
        for (stmt in block.stmts.dropLast(1)) {
            if (m.isTerminated()) break
            emitStmt(stmt)
        }
        val last = block.stmts.last()
        val result = if (m.isTerminated()) {
            V(m.constInt(m.i32, 0), Repr.Unit, false, SemaType.Unit)
        } else when (last) {
            is ExprStmt -> emitExpr(last.expr, own = true)
            else -> {
                emitStmt(last)
                V(m.constInt(m.i32, 0), Repr.Unit, false, SemaType.Unit)
            }
        }
        if (!m.isTerminated()) releaseFrame(scope.last())
        scope.removeLast()
        return result
    }

    private fun emitMatch(expr: MatchExpr): V {
        val resultScrut = expr.scrutinee.type as? SemaType.Or
        val source = emitExpr(expr.scrutinee, own = resultScrut != null)
        scope.addLast(mutableListOf())
        val scrut = if (resultScrut != null) {
            val addr = m.alloca(llvmType(resultScrut), "match.scrut")
            m.store(source.value, addr)
            addr
        } else 0L
        val scrutVal = if (scrut != 0L) m.load(llvmType(resultScrut!!), scrut) else source.value
        val resultRepr = repr(expr.type)
        val addr = if (resultRepr == Repr.Unit) 0L else m.alloca(llvmType(expr.type), "match.result")
        val endBB = m.appendBlock(currentFn, "match.end")
        val scrutTy = expr.scrutinee.type
        val tag = when {
            resultScrut != null -> m.extractValue(scrutVal, 0, "tag")
            scrutTy is SemaType.Variant && scrutTy.name !in flatVariants ->
                m.call(
                    m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
                    runtime!!.i32Field,
                    listOf(scrutVal, m.constInt(m.i32, 0)),
                    "tag"
                )

            else -> scrutVal
        }
        var nextBB = m.currentBlock()
        expr.arms.forEach { arm ->
            val armBB = m.appendBlock(currentFn, "match.arm")
            val afterBB = m.appendBlock(currentFn, "match.after")
            m.condBr(armCond(arm.pattern, tag), armBB, afterBB)
            m.positionAtEnd(armBB)
            scope.addLast(mutableListOf())
            bindArm(arm.pattern, scrutVal, expr.scrutinee.type)
            val v = emitExpr(arm.result, own = true)
            if (!m.isTerminated()) {
                if (addr != 0L) m.store(v.value, addr)
                releaseFrame(scope.last())
                m.br(endBB)
            }
            scope.removeLast()
            m.positionAtEnd(afterBB)
            nextBB = afterBB
        }
        if (!m.isTerminated()) m.br(endBB)
        m.positionAtEnd(endBB)
        if (resultScrut != null) releaseValue(scrutVal, resultScrut)
        releaseFrame(scope.last())
        scope.removeLast()
        return if (addr == 0L) V(m.constInt(m.i32, 0), Repr.Unit, false, SemaType.Unit)
        else V(
            m.load(llvmType(expr.type), addr),
            resultRepr,
            resultRepr == Repr.Obj || resultRepr == Repr.Res,
            expr.type
        )
    }

    private fun armCond(pattern: Pattern, tag: Long): Long = when (pattern) {
        is ResultPattern -> m.icmp(LlvmPred.IntEq, tag, m.constInt(m.i32, if (pattern.variant == "ok") 1 else 0), "arm")
        is WildcardPattern -> m.constInt(m.i1, 1)
        is IntPattern -> m.icmp(LlvmPred.IntEq, tag, m.constInt(m.i32, pattern.value), "arm")
        is NamePattern -> {
            val v = variantInfo[pattern.name]
            if (v != null) m.icmp(LlvmPred.IntEq, tag, m.constInt(m.i32, v.second.toLong()), "arm")
            else m.constInt(m.i1, 1)
        }
    }

    private fun bindArm(pattern: Pattern, scrut: Long, ty: SemaType) {
        if (pattern is ResultPattern && pattern.inner is NamePattern) {
            val result = ty as SemaType.Or
            val payload = if (pattern.variant == "ok") result.ok else result.err
            val field = if (pattern.variant == "ok") 1 else 2
            declareLocal(pattern.inner.name, payload, m.extractValue(scrut, field), owned = false)
        } else if (pattern is NamePattern && pattern.inner is NamePattern) {
            val v = m.call(
                m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
                runtime!!.i32Field,
                listOf(scrut, m.constInt(m.i32, 1)),
                "payload"
            )
            declareLocal(pattern.inner.name, SemaType.I32, v, owned = false)
        } else if (pattern is NamePattern && pattern.inner == null && pattern.name !in variantInfo) {
            declareLocal(pattern.name, ty, scrut, owned = false)
        }
    }

    private fun emitField(expr: FieldExpr, own: Boolean): V {
        val recvTy = expr.receiver.type
        if (recvTy is SemaType.Variant && recvTy.name in tableGlobals) return emitTableColumn(expr)
        val recv = emitExpr(expr.receiver, own = false)
        val st = expr.receiver.type as SemaType.Struct
        val fields = structFields[st.name]!!
        val index = fields.indexOfFirst { it.first == expr.field }
        val fieldRepr = fields[index].second
        if (st.name in flat) {
            return V(m.extractValue(recv.value, index, "field"), fieldRepr, false, expr.type)
        }
        val mixed = fields.any { it.second == Repr.Obj }
        if (fieldRepr == Repr.Obj) {
            val v = m.call(
                m.typeFunction(m.ptr, listOf(m.ptr, m.i32)),
                runtime!!.slotObj,
                listOf(recv.value, m.constInt(m.i32, index.toLong())),
                "field",
            )
            if (!own) return V(v, Repr.Obj, false, expr.type)
            val r = m.call(m.typeFunction(m.ptr, listOf(m.ptr)), runtime!!.retain, listOf(v), "field.retain")
            return V(r, Repr.Obj, true, expr.type)
        }
        val get = if (mixed) runtime!!.slotI32 else runtime!!.i32Field
        val v = m.call(
            m.typeFunction(m.i32, listOf(m.ptr, m.i32)),
            get,
            listOf(recv.value, m.constInt(m.i32, index.toLong())),
            "field"
        )
        return V(v, fieldRepr, false, expr.type)
    }

    /** 表 enum 列访问：行号寻址只读静态表；name 零分配，string 列构造新值。 */
    private fun emitTableColumn(expr: FieldExpr): V {
        val g = tableGlobals.getValue((expr.receiver.type as SemaType.Variant).name)
        val colIndex = if (expr.field == "name") 0 else g.columns.indexOfFirst { it.name == expr.field } + 1
        val recv = emitExpr(expr.receiver, own = false)
        val rowPtr = m.gep(g.arrayType, g.tablePtr, listOf(m.constInt(m.i32, 0), recv.value), "row")
        val cellPtr = m.structGep(g.rowType, rowPtr, colIndex, "cell")
        return when {
            expr.field == "name" ->
                V(m.load(m.ptr, cellPtr, "name"), Repr.Name, false, SemaType.Name)

            expr.type == SemaType.Str -> {
                val c = m.load(m.ptr, cellPtr, "cs")
                val obj = m.call(m.typeFunction(m.ptr, listOf(m.ptr)), runtime!!.strFromCstr, listOf(c), "str")
                V(obj, Repr.Obj, true, SemaType.Str)
            }

            expr.type == SemaType.F64 -> V(m.load(m.f64, cellPtr, "col.f"), Repr.F64, false, SemaType.F64)
            expr.type == SemaType.I64 -> V(m.load(m.i64, cellPtr, "col.i"), Repr.I64, false, SemaType.I64)
            expr.type == SemaType.Bool -> V(
                m.icmp(LlvmPred.IntNe, m.load(m.i32, cellPtr, "col.b"), m.constInt(m.i32, 0), "col.b1"),
                Repr.Bool,
                false,
                SemaType.Bool,
            )

            else -> V(m.load(m.i32, cellPtr, "col.i"), Repr.I32, false, expr.type)
        }
    }

    private fun emitNew(expr: NewExpr): V {
        val fields = structFields[expr.typeName]!!
        val values = linkedMapOf<String, V>()
        for ((name, e) in expr.fields) {
            values[name] = hold(emitExpr(e, own = true), e.type)
        }
        if (expr.typeName in flat) {
            var agg = zero(flatStructTypes.getValue(expr.typeName))
            fields.forEachIndexed { i, (name, _) -> agg = m.insertValue(agg, values.getValue(name).value, i, "new") }
            return V(agg, Repr.Flat, false, SemaType.Struct(expr.typeName))
        }
        val id = structIds.getValue(expr.typeName)
        val mixed = fields.any { it.second == Repr.Obj }
        if (mixed) {
            var mask = 0
            fields.forEachIndexed { i, (_, r) -> if (r == Repr.Obj) mask = mask or (1 shl i) }
            val obj = m.call(
                m.typeFunction(m.ptr, listOf(m.i32, m.i32, m.i32)),
                runtime!!.newMixed,
                listOf(
                    m.constInt(m.i32, id.toLong()),
                    m.constInt(m.i32, fields.size.toLong()),
                    m.constInt(m.i32, mask.toLong())
                ),
                "new",
            )
            fields.forEachIndexed { i, (name, r) ->
                if (r == Repr.Obj) {
                    m.call(
                        m.typeFunction(m.void, listOf(m.ptr, m.i32, m.ptr)),
                        runtime!!.setSlotObj,
                        listOf(obj, m.constInt(m.i32, i.toLong()), values.getValue(name).value),
                    )
                    releaseValue(values.getValue(name).value, values.getValue(name).ty ?: SemaType.Unit)
                } else {
                    m.call(
                        m.typeFunction(m.void, listOf(m.ptr, m.i32, m.i32)),
                        runtime!!.setSlotI32,
                        listOf(obj, m.constInt(m.i32, i.toLong()), values.getValue(name).value),
                    )
                }
            }
            return V(obj, Repr.Obj, true, SemaType.Struct(expr.typeName))
        }
        val obj = m.call(
            m.typeFunction(m.ptr, listOf(m.i32, m.i32)),
            runtime!!.newRecord,
            listOf(m.constInt(m.i32, id.toLong()), m.constInt(m.i32, fields.size.toLong())),
            "new",
        )
        fields.forEachIndexed { i, (name, _) ->
            m.call(
                m.typeFunction(m.void, listOf(m.ptr, m.i32, m.i32)),
                runtime!!.setI32Field,
                listOf(obj, m.constInt(m.i32, i.toLong()), values.getValue(name).value),
            )
        }
        return V(obj, Repr.Obj, true, SemaType.Struct(expr.typeName))
    }

    private fun emitVariant(variantTypeName: String, tag: Int, payload: V?): V {
        if (payload == null && variantTypeName in flatVariants) return V(
            m.constInt(m.i32, tag.toLong()),
            Repr.I32,
            false,
            SemaType.Variant(variantTypeName)
        )
        val n = variantNFields.getValue(variantTypeName)
        val id = structIds.getValue(variantTypeName)
        val obj = m.call(
            m.typeFunction(m.ptr, listOf(m.i32, m.i32)),
            runtime!!.newRecord,
            listOf(m.constInt(m.i32, id.toLong()), m.constInt(m.i32, n.toLong())),
            "variant",
        )
        m.call(
            m.typeFunction(m.void, listOf(m.ptr, m.i32, m.i32)),
            runtime!!.setI32Field,
            listOf(obj, m.constInt(m.i32, 0), m.constInt(m.i32, tag.toLong()))
        )
        if (payload != null) {
            m.call(
                m.typeFunction(m.void, listOf(m.ptr, m.i32, m.i32)),
                runtime!!.setI32Field,
                listOf(obj, m.constInt(m.i32, 1), payload.value)
            )
        }
        return V(obj, Repr.Obj, true, SemaType.Variant(variantTypeName))
    }

    private fun emitClosure(info: LambdaInfo): V {
        val rt = runtime!!
        val envSize = m.sizeOf(info.envType)
        val env = m.call(
            m.typeFunction(m.ptr, listOf(m.i64, m.i64)),
            rt.calloc,
            listOf(m.constInt(m.i64, 1), m.constInt(m.i64, envSize)),
            "env",
        )
        var field = 0
        if (envHasNl(info)) {
            val nl = nlPointer(info.targetFun)
            m.store(nl, m.structGep(info.envType, env, field, "env.nl"))
            field++
        }
        for (cap in info.captures) {
            val src = m.load(llvmType(cap.type), binding(cap.name).addr, "cap")
            val slot = m.structGep(info.envType, env, field, "env.cap")
            if (cap.type is SemaType.Or) {
                m.store(src, slot)
                retainValue(m.load(llvmType(cap.type), slot), cap.type)
            } else if (repr(cap.type) == Repr.Obj) {
                m.store(m.call(m.typeFunction(m.ptr, listOf(m.ptr)), rt.retain, listOf(src), "retain"), slot)
            } else {
                m.store(src, slot)
            }
            field++
        }
        val obj = m.call(
            m.typeFunction(m.ptr, listOf(m.ptr, m.ptr, m.ptr)),
            rt.newClosure,
            listOf(info.fn, env, dropFn(info)),
            "closure",
        )
        return V(obj, Repr.Obj, true, info.funType)
    }

    private val dropFns = IdentityHashMap<LambdaExpr, Long>()
    private fun dropFn(info: LambdaInfo): Long = dropFns.getOrPut(info.expr) {
        m.addFunction(info.dropName, m.typeFunction(m.void, listOf(m.ptr)))
    }

    private fun emitDrop(info: LambdaInfo) {
        val saved = saveState()
        val fn = dropFn(info)
        currentFn = fn
        currentFnType = m.typeFunction(m.void, listOf(m.ptr))
        currentFun = null
        currentFunFrameId = -1
        currentLambda = null
        currentRetType = SemaType.Unit
        failable = false
        resetScope()
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        positionAllocas(entry)
        val env = LLVMCore.LLVMGetParam(fn, 0)
        var field = 0
        if (envHasNl(info)) field++
        for (cap in info.captures) {
            val slot = m.structGep(info.envType, env, field, "cap")
            releaseValue(m.load(llvmType(cap.type), slot), cap.type)
            field++
        }
        m.retVoid()
        restoreState(saved)
    }

    private fun envHasNl(info: LambdaInfo): Boolean =
        info.targetFun != null && nonLocalTargets.containsKey(info.targetFun)

    private fun nlPointer(target: FunDecl?): Long {
        if (target == null) return m.constNull(m.ptr)
        currentLambda?.let {
            if (it.targetFun === target) {
                if (!envHasNl(it)) return m.constNull(m.ptr)
                val env = currentLambdaEnv
                return m.load(m.ptr, m.structGep(it.envType, env, 0, "nl"), "nl")
            }
        }
        if (currentFun === target && currentNl != 0L) return currentNl
        return m.constNull(m.ptr)
    }

    private fun emitCall(expr: CallExpr): V {
        val callee = expr.callee
        if (callee is NameExpr) {
            val sym = callee.symbol
            if (sym is LocalSymbol || sym is ParamSymbol) {
                val fn = sym.type as? SemaType.Fun ?: error("${callee.name} 不是函数")
                return emitFunctionValueCall(expr, callee, fn)
            }
        } else if (callee !is FieldExpr) {
            val fn = callee.type as? SemaType.Fun ?: error("只能调用函数")
            return emitFunctionValueCall(expr, callee, fn)
        }
        val (name, callArgs) = when (callee) {
            is NameExpr -> callee.name to expr.args
            is FieldExpr -> callee.field to (listOf(callee.receiver) + expr.args)
        }
        val rt = runtime!!

        if (name == "codepoint") {
            val a = emitExpr(callArgs[0], own = true)
            return V(a.value, Repr.I32, false, expr.type)
        }
        if (name == "chr") {
            val a = emitExpr(callArgs[0], own = true)
            return V(
                m.call(m.typeFunction(m.i32, listOf(m.i32)), rt.chr, listOf(a.value), "chr"),
                Repr.Char,
                false,
                expr.type
            )
        }
        if (name == "is_ascii") {
            val a = emitExpr(callArgs[0], own = true)
            val cmp = m.icmp(LlvmPred.IntUle, a.value, m.constInt(m.i32, 0x7f), "ascii")
            return V(m.zext(cmp, m.i32, "b"), Repr.Bool, false, expr.type)
        }
        if (name == "bytes") {
            val a = emitExpr(callArgs[0], own = true)
            val v = m.call(m.typeFunction(m.ptr, listOf(m.ptr)), rt.bytes, listOf(a.value), "bytes")
            if (a.release && a.repr == Repr.Obj) releaseValue(a.value, callArgs[0].type)
            return V(v, Repr.Obj, true, expr.type)
        }
        if (name == "str") {
            val a = emitExpr(callArgs[0], own = true)
            val fn = when (callArgs[0].type) {
                SemaType.ArrayI32 -> rt.strFromBytes
                SemaType.Name -> rt.strFromCstr
                else -> rt.strFromChar
            }
            val ty = when (callArgs[0].type) {
                SemaType.ArrayI32, SemaType.Name -> m.typeFunction(m.ptr, listOf(m.ptr))
                else -> m.typeFunction(m.ptr, listOf(m.i32))
            }
            val v = m.call(ty, fn, listOf(a.value), "str")
            if (a.release && a.repr == Repr.Obj) releaseValue(a.value, callArgs[0].type)
            return V(v, Repr.Obj, true, expr.type)
        }
        if (name == "array") {
            val n = emitExpr(callArgs[0], own = true)
            val v = m.call(m.typeFunction(m.ptr, listOf(m.i32)), rt.newArray, listOf(n.value), "array")
            return V(v, Repr.Obj, true, expr.type)
        }
        if (name == "len") {
            val a = emitExpr(callArgs[0], own = true)
            val fn = if (callArgs[0].type == SemaType.Str) rt.strLen else rt.len
            val v = m.call(m.typeFunction(m.i32, listOf(m.ptr)), fn, listOf(a.value), "len")
            if (a.release && a.repr == Repr.Obj) releaseValue(a.value, callArgs[0].type)
            return V(v, Repr.I32, false, expr.type)
        }
        variantInfo[name]?.let { info ->
            val arg = emitExpr(callArgs[0], own = true)
            return emitVariant(info.first, info.second, arg)
        }
        val fnDecl = funDecls[name]
        val fnValue = if (fnDecl != null) callName(name, expr) else 0L
        val evaluated = mutableListOf<Pair<V, Expr>>()
        val args = callArgs.mapIndexedNotNull { i, arg ->
            val p = fnDecl?.params?.getOrNull(i)
            if (p != null && isMark(p.type)) return@mapIndexedNotNull null
            if (p != null && isInout(p)) {
                val n = unwrapCoreName(arg) ?: error("var/mut 实参必须是可寻址绑定")
                val b = binding(n.name)
                evaluated += V(b.addr, Repr.Obj, false, semaOf(p.type)) to arg
                b.addr
            } else {
                val v = hold(borrowArg(arg, p) ?: emitExpr(arg, own = true), arg.type)
                evaluated += v to arg
                v.value
            }
        }
        if (name == "print") {
            val arg = evaluated.first().first
            when (callArgs[0].type) {
                SemaType.Str -> {
                    m.call(m.typeFunction(m.void, listOf(m.ptr)), rt.printStr, listOf(arg.value))
                    if (arg.release && arg.repr == Repr.Obj) releaseValue(arg.value, callArgs[0].type)
                }

                SemaType.Name -> m.call(m.typeFunction(m.void, listOf(m.ptr)), rt.printCstr, listOf(arg.value))

                SemaType.Char -> m.call(m.typeFunction(m.void, listOf(m.i32)), rt.printChar, listOf(arg.value))
                SemaType.I64 -> printFmt("%lld\n", arg.value, m.i64)
                SemaType.U8 -> printFmt("%u\n", m.zext(arg.value, m.i32, "u8"), m.i32)
                SemaType.F64 -> printFmt("%g\n", arg.value, m.f64)
                else -> printFmt("%d\n", arg.value, m.i32)
            }
            return V(m.constInt(m.i32, 0), Repr.Unit, false, SemaType.Unit)
        }
        val callType = if (fnDecl != null) funType(fnDecl) else null
        val result = if (callType != null) {
            val c = m.call(callType, fnValue, args, "call")
            emitPropagationCheck()
            c
        } else {
            error("未知函数 $name")
        }
        evaluated.forEach { (a, arg) -> if (a.release) releaseValue(a.value, arg.type) }
        return resultOf(expr, result)
    }

    private fun emitFunctionValueCall(expr: CallExpr, calleeExpr: Expr, fn: SemaType.Fun): V {
        val rt = runtime!!
        val callee = hold(emitExpr(calleeExpr, own = true), calleeExpr.type)
        if (m.isTerminated()) return V(m.constInt(m.i32, 0), Repr.Unit, false, expr.type)
        val env = m.call(m.typeFunction(m.ptr, listOf(m.ptr)), rt.closureEnv, listOf(callee.value), "env")
        val argPairs = expr.args.mapIndexedNotNull { i, arg ->
            val p = fn.params.getOrNull(i)
            if (p != null && isMark(p)) null else arg to (p ?: arg.type)
        }
        val args = argPairs.map { (arg, ty) -> hold(emitExpr(arg, own = true), ty) }
        val fnType = m.typeFunction(
            retLlvmType(fn.ret),
            listOf(m.ptr) + fn.params.filterNot { isMark(it) }.map(::llvmType),
        )
        val raw = m.call(m.typeFunction(m.ptr, listOf(m.ptr)), rt.closureFn, listOf(callee.value), "fn")
        val result = m.call(fnType, raw, listOf(env) + args.map { it.value }, "call.indirect")
        emitPropagationCheck()
        if (callee.release) releaseValue(callee.value, calleeExpr.type)
        args.zip(argPairs).forEach { (a, pair) -> if (a.release) releaseValue(a.value, pair.second) }
        return resultOf(expr, result)
    }

    private fun resultOf(expr: CallExpr, result: Long): V = when (val ty = expr.type) {
        SemaType.Unit -> V(m.constInt(m.i32, 0), Repr.Unit, false, ty)
        else -> V(result, repr(ty), repr(ty) == Repr.Obj || repr(ty) == Repr.Res, ty)
    }

    private fun unwrapCoreName(expr: Expr): NameExpr? = when (expr) {
        is NameExpr -> expr
        else -> null
    }

    private fun borrowArg(arg: Expr, p: Param?): V? {
        if (p != null && p.kind != BindKind.Val) return null
        if (repr(arg.type) != Repr.Obj) return null
        val n = unwrapCoreName(arg) ?: return null
        if (n.symbol !is LocalSymbol && n.symbol !is ParamSymbol) return null
        if (n.move) return null
        val b = binding(n.name)
        return V(m.load(m.ptr, b.addr), Repr.Obj, false, arg.type)
    }

    private fun callName(name: String, expr: CallExpr): Long {
        val decl = funDecls.getValue(name)
        return if (expr in curAnalysis.uniqueCalls) uniqueFns[decl] ?: normalFns.getValue(decl)
        else normalFns.getValue(decl)
    }

    private fun printFmt(fmt: String, value: Long, type: Long) {
        val g = m.globalString(fmt, "fmt")
        m.call(runtime!!.printfType, runtime!!.printf, listOf(g, value))
    }

    // ------------------------------------------------------- ownership/cleanup

    private fun needCow(): Boolean = currentAssign !in curAnalysis.skip

    private fun binding(name: String): Binding {
        for (frame in scope.reversed()) {
            frame.lastOrNull { it.name == name }?.let { return it }
        }
        error("未找到绑定 $name")
    }

    private fun declareLocal(name: String, ty: SemaType, value: Long, owned: Boolean = true): Long {
        val addr = m.alloca(llvmType(ty), "v.$name")
        m.store(value, addr)
        scope.last() += Binding(name, ty, addr, owned)
        usedLocalNames += name
        return addr
    }

    private fun retainValue(value: Long, ty: SemaType) = manageValue(value, ty, retain = true)
    private fun releaseValue(value: Long, ty: SemaType) = manageValue(value, ty, retain = false)

    private fun manageValue(value: Long, ty: SemaType, retain: Boolean) {
        if (value == 0L) return
        if (ty is SemaType.Or) {
            val ok = m.extractValue(value, 0, "ok")
            val isOk = m.icmp(LlvmPred.IntNe, ok, m.constInt(m.i32, 0), "is.ok")
            val okBB = m.appendBlock(currentFn, "own.ok")
            val errBB = m.appendBlock(currentFn, "own.err")
            val endBB = m.appendBlock(currentFn, "own.end")
            m.condBr(isOk, okBB, errBB)
            m.positionAtEnd(okBB)
            manageValue(m.extractValue(value, 1, "ok.v"), ty.ok, retain)
            if (!m.isTerminated()) m.br(endBB)
            m.positionAtEnd(errBB)
            manageValue(m.extractValue(value, 2, "err.v"), ty.err, retain)
            if (!m.isTerminated()) m.br(endBB)
            m.positionAtEnd(endBB)
        } else if (repr(ty) == Repr.Obj) {
            val fn = if (retain) runtime!!.retain else runtime!!.release
            m.call(m.typeFunction(if (retain) m.ptr else m.void, listOf(m.ptr)), fn, listOf(value))
        }
    }

    private fun releaseFrame(frame: List<Binding>) {
        for (b in frame.asReversed()) {
            if (!b.owned) continue
            val v = m.load(llvmType(b.type), b.addr, "rel")
            releaseValue(v, b.type)
        }
    }

    private fun releaseAll() {
        for ((v, ty) in pendingTemps.asReversed()) releaseValue(v, ty)
        for (frame in scope.reversed()) releaseFrame(frame)
    }

    private fun hold(v: V, ty: SemaType): V {
        if (v.release && repr(ty) in setOf(Repr.Obj, Repr.Res)) pendingTemps += v.value to ty
        return v
    }

    private inline fun withTemps(block: () -> V): V {
        val start = pendingTemps.size
        try {
            return block()
        } finally {
            pendingTemps.subList(start, pendingTemps.size).clear()
        }
    }

    private fun zero(type: Long): Long = m.constNull(type)

    private fun truthyI32(v: Long): Long = m.icmp(LlvmPred.IntNe, v, m.constInt(m.i32, 0), "truth")

    private fun truthy(v: Long, ty: SemaType): Long = when (ty) {
        SemaType.F64 -> m.fcmp(LlvmPred.Fone, v, m.constReal(0.0), "truth")
        SemaType.I64 -> m.icmp(LlvmPred.IntNe, v, m.constInt(m.i64, 0), "truth")
        SemaType.U8 -> m.icmp(LlvmPred.IntNe, v, m.constInt(m.i8, 0), "truth")
        else -> truthyI32(v)
    }

    private fun convertNumeric(v: Long, from: SemaType, to: SemaType): Long {
        if (from == to) return v
        return when {
            from == SemaType.U8 && to == SemaType.I32 -> m.zext(v, m.i32, "cvt")
            from == SemaType.U8 && to == SemaType.I64 -> m.sext(m.zext(v, m.i32, "cvt"), m.i64, "cvt")
            from == SemaType.U8 && to == SemaType.F64 -> m.uiToFp(v, m.f64, "cvt")
            from == SemaType.I32 && to == SemaType.I64 -> m.sext(v, m.i64, "cvt")
            from == SemaType.I32 && to == SemaType.F64 -> m.siToFp(v, m.f64, "cvt")
            from == SemaType.I64 && to == SemaType.I32 -> m.trunc(v, m.i32, "cvt")
            from == SemaType.I64 && to == SemaType.F64 -> m.siToFp(v, m.f64, "cvt")
            from == SemaType.F64 && to == SemaType.I32 -> m.fpToSi(v, m.i32, "cvt")
            from == SemaType.F64 && to == SemaType.I64 -> m.fpToSi(v, m.i64, "cvt")
            from == SemaType.Char && to == SemaType.I64 -> m.zext(v, m.i64, "cvt")
            from == SemaType.Char && to == SemaType.F64 -> m.uiToFp(v, m.f64, "cvt")
            to == SemaType.U8 -> m.trunc(convertNumeric(v, from, SemaType.I32), m.i8, "cvt")
            else -> v
        }
    }

    private fun castValue(v: Long, from: SemaType, to: SemaType): Long {
        if (from == to) return v
        if (to == SemaType.Unit || to is SemaType.Mark) return m.constInt(m.i32, 0)
        if (from == SemaType.Bool && to != SemaType.F64) return convertNumeric(v, SemaType.I32, to)
        if (to == SemaType.Bool) return m.zext(truthy(v, from), m.i32, "cast.bool")
        if (repr(from) == Repr.Obj || repr(to) == Repr.Obj) return v
        return convertNumeric(v, from, to)
    }

    // ------------------------------------------------------------ exits/propagation

    private fun emitNormalFallthrough() {
        writebackVarParams(success = true)
        releaseAll()
        if (currentRetType == SemaType.Unit) m.retVoid() else m.ret(zero(llvmType(currentRetType)))
    }

    private fun emitLambdaReturn(v: V?) {
        releaseAll()
        if (currentRetType == SemaType.Unit) {
            m.retVoid()
        } else if (v == null) {
            m.ret(zero(llvmType(currentRetType)))
        } else {
            m.ret(v.value)
        }
    }

    private fun emitExit(ok: Boolean, v: V?, valueTy: SemaType) {
        if (failable) {
            val retTy = currentRetType as? SemaType.Or
            if (retTy != null && ok && valueTy == retTy && v != null) {
                emitResultReturnValue(v.value)
            } else {
                val result = if (retTy == null) {
                    v?.value ?: zero(llvmType(currentRetType))
                } else {
                    buildResult(retTy, ok, v?.value, valueTy, ok)
                }
                writebackVarParams(success = ok)
                releaseAll()
                m.ret(result)
            }
        } else {
            writebackVarParams(success = true)
            releaseAll()
            if (currentRetType == SemaType.Unit) m.retVoid()
            else m.ret(v?.value ?: zero(llvmType(currentRetType)))
        }
    }

    /** 返回一个动态 Result 值：按结果的 ok 位选择 var 参数是提交还是回滚。 */
    private fun emitResultReturnValue(result: Long) {
        val ok = m.extractValue(result, 0, "exit.ok")
        val okBB = m.appendBlock(currentFn, "exit.ok")
        val errBB = m.appendBlock(currentFn, "exit.err")
        m.condBr(truthyI32(ok), okBB, errBB)
        m.positionAtEnd(okBB)
        writebackVarParams(success = true)
        releaseAll()
        m.ret(result)
        m.positionAtEnd(errBB)
        writebackVarParams(success = false)
        releaseAll()
        m.ret(result)
    }

    private fun emitExitStmt(stmt: ExitStmt, v: V?, valueTy: SemaType) {
        when (val target = stmt.target) {
            is LambdaFrame -> {
                val lam = currentLambda
                if (lam == null || lam.expr.frameId != target.frameId) {
                    error("LlvmEmitter: 暂不支持跨 lambda 退出")
                }
                if (stmt.effect == ExitEffect.Fail) {
                    error("LlvmEmitter: fail 不能以 lambda 为目标")
                }
                emitLambdaReturn(v)
            }

            is FunctionFrame -> {
                val targetDecl = funDeclByFrameId[target.frameId]
                    ?: error("LlvmEmitter: 未知函数帧 ${target.frameId}")
                if (currentFunFrameId != target.frameId) {
                    error("LlvmEmitter: 暂不支持跨多层退出")
                }
                if (currentLambda == null) {
                    if (stmt.effect == ExitEffect.Fail) {
                        emitFailLocal(v, valueTy)
                    } else {
                        emitExit(ok = true, v, valueTy)
                    }
                } else {
                    emitNonLocalExitTo(targetDecl, ok = stmt.effect == ExitEffect.Success, v, valueTy)
                }
            }
        }
    }

    private fun emitFailLocal(v: V?, valueTy: SemaType) {
        val retTy = currentRetType as? SemaType.Or
        if (retTy == null) {
            m.unreachable()
            return
        }
        val result = buildResult(retTy, false, v?.value, valueTy, false)
        writebackVarParams(success = false)
        releaseAll()
        m.ret(result)
    }

    private fun buildResult(ty: SemaType.Or, ok: Boolean, value: Long?, valueTy: SemaType, success: Boolean): Long {
        var r = zero(resultType(ty))
        r = m.insertValue(r, m.constInt(m.i32, if (ok) 1 else 0), 0, "res.ok")
        if (ok) {
            if (ty.ok != SemaType.Unit && value != null) r = m.insertValue(r, value, 1, "res.value")
        } else {
            if (ty.err != SemaType.Unit && value != null) r = m.insertValue(r, value, 2, "res.error")
        }
        return r
    }

    private fun emitNonLocalExitTo(target: FunDecl, ok: Boolean, v: V?, valueTy: SemaType) {
        val nl = lambdaNlPointer() ?: error("非局部 return/fail 缺少目标帧")
        val parts = orParts(target.returnType)
        if (parts != null) {
            val t = SemaType.Or(parts.first, parts.second)
            val result = if (ok && valueTy == t && v != null) v.value else buildResult(t, ok, v?.value, valueTy, ok)
            m.store(result, m.structGep(nlRetType(target), nl, 1, "nl.value"))
        } else if (ok && v != null) {
            if (semaOrUnit(target.returnType) != SemaType.Unit) {
                m.store(v.value, m.structGep(nlRetType(target), nl, 1, "nl.value"))
            }
        }
        m.store(m.constInt(m.i32, 1), m.structGep(nlRetType(target), nl, 0, "nl.pending"))
        m.store(m.constInt(m.i32, 1), nlPendingGlobal)
        m.store(m.constInt(m.i32, if (ok) 1 else 0), nlOkGlobal)
        releaseAll()
        if (currentRetType == SemaType.Unit) m.retVoid() else m.ret(zero(llvmType(currentRetType)))
    }

    private fun lambdaNlPointer(): Long? {
        val lam = currentLambda ?: return null
        if (!envHasNl(lam)) return null
        return m.load(m.ptr, m.structGep(lam.envType, currentLambdaEnv, 0, "nl.ptr"), "nl")
    }

    private fun emitPropagationCheck() {
        if (m.isTerminated()) return
        val cont = m.appendBlock(currentFn, "nl.cont")
        val prop = m.appendBlock(currentFn, "nl.prop")
        val pending = m.load(m.i32, nlPendingGlobal, "nl.pending")
        m.condBr(truthyI32(pending), prop, cont)
        m.positionAtEnd(prop)
        if (currentNl != 0L) {
            val own = m.load(m.i32, m.structGep(currentNlType, currentNl, 0, "own.pending"), "own")
            val ownBB = m.appendBlock(currentFn, "nl.own")
            val outerBB = m.appendBlock(currentFn, "nl.outer")
            m.condBr(truthyI32(own), ownBB, outerBB)
            m.positionAtEnd(ownBB)
            m.store(m.constInt(m.i32, 0), nlPendingGlobal)
            when {
                currentRetType == SemaType.Unit -> {
                    writebackVarParams(success = true)
                    releaseAll()
                    m.retVoid()
                }

                currentRetType is SemaType.Or -> {
                    val value = m.load(llvmType(currentRetType), m.structGep(currentNlType, currentNl, 1, "nl.value"))
                    emitResultReturnValue(value)
                }

                else -> {
                    val value = m.load(llvmType(currentRetType), m.structGep(currentNlType, currentNl, 1, "nl.value"))
                    writebackVarParams(success = true)
                    releaseAll()
                    m.ret(value)
                }
            }
            m.positionAtEnd(outerBB)
            propagateReturn()
        } else {
            propagateReturn()
        }
        m.positionAtEnd(cont)
    }

    private fun propagateReturn() {
        // 非局部出口正在展开当前帧：它不会正常返回，因此 var 参数的修改不提交。
        discardVarParams()
        releaseAll()
        if (currentRetType == SemaType.Unit) m.retVoid() else m.ret(zero(llvmType(currentRetType)))
    }

    /** 丢弃当前未完成调用的 var 参数本地副本，不写回调用方。 */
    private fun discardVarParams() {
        val rt = runtime!!
        for (p in varObjParams) {
            val local = m.load(m.ptr, inoutAddrs.getValue(p.name), "drop")
            m.call(m.typeFunction(m.void, listOf(m.ptr)), rt.release, listOf(local))
        }
        for (p in varFlatParams) {
            val ty = semaOf(p.type)
            val local = m.load(llvmType(ty), inoutAddrs.getValue(p.name), "drop")
            releaseValue(local, ty)
        }
    }

    private fun writebackVarParams(success: Boolean) {
        writebackVarParamsDynamic(if (success) m.constInt(m.i32, 1) else m.constInt(m.i32, 0))
    }

    private fun writebackVarParamsDynamic(success: Long) {
        val fn = currentFun ?: return
        val rt = runtime!!
        for (p in varObjParams) {
            val local = m.load(m.ptr, inoutAddrs.getValue(p.name), "wb")
            val ptr = paramValues.getValue(p.name)
            val old = m.load(m.ptr, ptr, "wb.old")
            val transactional = failable && p.kind == BindKind.Var
            if (transactional) {
                val commit = m.appendBlock(currentFn, "wb.commit")
                val rollback = m.appendBlock(currentFn, "wb.rollback")
                val end = m.appendBlock(currentFn, "wb.end")
                m.condBr(truthyI32(success), commit, rollback)
                m.positionAtEnd(commit)
                m.call(m.typeFunction(m.void, listOf(m.ptr)), rt.release, listOf(old))
                m.store(local, ptr)
                m.br(end)
                m.positionAtEnd(rollback)
                m.call(m.typeFunction(m.void, listOf(m.ptr)), rt.release, listOf(local))
                m.br(end)
                m.positionAtEnd(end)
            } else {
                val same = m.icmp(LlvmPred.IntEq, old, local, "wb.same")
                val commitBB = m.appendBlock(currentFn, "wb.commit")
                val sameBB = m.appendBlock(currentFn, "wb.same")
                val endBB = m.appendBlock(currentFn, "wb.end")
                m.condBr(same, sameBB, commitBB)
                m.positionAtEnd(commitBB)
                m.call(m.typeFunction(m.void, listOf(m.ptr)), rt.release, listOf(old))
                m.store(local, ptr)
                m.br(endBB)
                m.positionAtEnd(sameBB)
                m.call(m.typeFunction(m.void, listOf(m.ptr)), rt.release, listOf(local))
                m.br(endBB)
                m.positionAtEnd(endBB)
            }
        }
        for (p in varFlatParams) {
            val ty = semaOf(p.type)
            val local = m.load(llvmType(ty), inoutAddrs.getValue(p.name), "wb")
            val ptr = paramValues.getValue(p.name)
            val always = !failable || p.kind == BindKind.Mut
            if (always) {
                val old = m.load(llvmType(ty), ptr, "wb.old")
                releaseValue(old, ty)
                m.store(local, ptr)
            } else {
                val commitBB = m.appendBlock(currentFn, "wb.commit")
                val rollbackBB = m.appendBlock(currentFn, "wb.rollback")
                val endBB = m.appendBlock(currentFn, "wb.end")
                m.condBr(truthyI32(success), commitBB, rollbackBB)
                m.positionAtEnd(commitBB)
                val old = m.load(llvmType(ty), ptr, "wb.old")
                releaseValue(old, ty)
                m.store(local, ptr)
                m.br(endBB)
                m.positionAtEnd(rollbackBB)
                releaseValue(local, ty)
                m.br(endBB)
                m.positionAtEnd(endBB)
            }
        }
        for (p in varScalarParams) {
            val local = m.load(llvmType(semaOf(p.type)), inoutAddrs.getValue(p.name), "wb")
            val ptr = paramValues.getValue(p.name)
            if (!failable || p.kind == BindKind.Mut) {
                m.store(local, ptr)
            } else {
                val commitBB = m.appendBlock(currentFn, "wb.commit")
                val endBB = m.appendBlock(currentFn, "wb.end")
                m.condBr(truthyI32(success), commitBB, endBB)
                m.positionAtEnd(commitBB)
                m.store(local, ptr)
                m.br(endBB)
                m.positionAtEnd(endBB)
            }
        }
    }

    // --------------------------------------------------------------- predicates

    private fun alwaysReturns(block: Block): Boolean {
        val last = block.stmts.lastOrNull() ?: return false
        return when (last) {
            is ExitStmt -> true
            is ExprStmt -> alwaysReturnsExpr(last.expr)
            is MultiBranch -> last.elseBlock != null &&
                last.branches.all { alwaysReturns(it.block) } &&
                alwaysReturns(last.elseBlock)

            else -> false
        }
    }

    private fun alwaysReturnsExpr(expr: Expr): Boolean = when (expr) {
        is FailExpr -> true
        is BlockExpr -> alwaysReturns(expr.block)
        is IfExpr -> expr.elseBlock != null && alwaysReturns(expr.thenBlock) && alwaysReturns(expr.elseBlock)
        else -> false
    }

    // -------------------------------------------------------------------- main

    private fun emitMain() {
        val mainDecl = funDecls["main"] ?: return
        val mainFn = normalFns.getValue(mainDecl)
        val mainType = m.typeFunction(m.i32, emptyList())
        val fn = m.addFunction("main", mainType)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        val r = m.call(funType(mainDecl), mainFn, emptyList(), "main.call")
        when (val ty = semaOrUnit(mainDecl.returnType)) {
            SemaType.Unit -> {
                m.ret(m.constInt(m.i32, 0))
            }

            is SemaType.Struct -> {
                m.ret(m.constInt(m.i32, 0))
            }

            SemaType.Str, SemaType.ArrayI32, is SemaType.Fun, is SemaType.Variant -> {
                if (ty is SemaType.Variant && ty.name in flatVariants) {
                    m.ret(r)
                } else {
                    releaseValue(r, ty)
                    m.ret(m.constInt(m.i32, 0))
                }
            }

            SemaType.Bool -> {
                val zero = m.constInt(m.i32, 0)
                m.ret(m.select(truthy(r, ty), zero, m.constInt(m.i32, 1), "exit"))
            }

            is SemaType.Or -> {
                val ok = m.extractValue(r, 0, "ok")
                releaseValue(r, ty)
                m.ret(m.select(truthyI32(ok), m.constInt(m.i32, 0), m.constInt(m.i32, 1), "exit"))
            }

            SemaType.F64 -> m.ret(m.fpToSi(r, m.i32, "exit"))
            SemaType.I64 -> m.ret(m.trunc(r, m.i32, "exit"))
            SemaType.U8 -> m.ret(m.zext(r, m.i32, "exit"))
            else -> m.ret(r)
        }
    }
}
