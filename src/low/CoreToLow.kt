package lang.low

import lang.ast.ActType
import lang.ast.AddrType
import lang.ast.ArrayType
import lang.ast.BinOp
import lang.ast.BindKind
import lang.ast.BuiltinType
import lang.ast.FunSymbol
import lang.ast.FunType
import lang.ast.NamedType
import lang.ast.OrType
import lang.ast.ParenType
import lang.ast.PtrType
import lang.ast.SemaType
import lang.ast.SliceType
import lang.ast.Symbol
import lang.ast.TypeAst
import lang.core.CoreAssignStmt
import lang.core.CoreBinaryExpr
import lang.core.CoreBindStmt
import lang.core.CoreBlock
import lang.core.CoreBoolLit
import lang.core.CoreBreakStmt
import lang.core.CoreCallExpr
import lang.core.CoreCharLit
import lang.core.CoreExitStmt
import lang.core.CoreExpr
import lang.core.CoreExprStmt
import lang.core.CoreFloatLit
import lang.core.CoreForStmt
import lang.core.CoreFunction
import lang.core.CoreIntLit
import lang.core.CoreMultiBranch
import lang.core.CoreNameExpr
import lang.core.CoreNameLValue
import lang.core.CoreProgram
import lang.core.CoreScopeStmt
import lang.core.CoreStmt
import lang.core.CoreUnaryMinus
import lang.core.CoreWhileStmt
import lang.core.CoreZeroExpr
import lang.core.ExitEffect
import lang.core.FunctionFrame

/**
 * Core AST -> Low-level AST 的入口。
 *
 * 当前实现的是最小函数体下降：
 * - 参数和局部绑定使用 alloca 槽位，变量读写通过 load / store；
 * - 支持常量、名字、算术、比较、直接调用；
 * - 支持 `CoreMultiBranch` -> 基本块 + `LowCondBr`；
 * - 支持当前具名函数的 `CoreExitStmt(Success)` -> `LowReturn`。
 *
 * 暂不支持：lambda / 闭包、非局部退出、`while` / `for`、字段和下标、向量下降。
 */
class CoreToLow {
    private data class Sig(
        val params: List<LowParam>,
        val ret: LowType?,
    )

    private var tempId = 0
    private var labelId = 0

    fun lower(program: CoreProgram): LowModule {
        val sigs = program.functions.associate { it.decl.name to signature(it) }
        val functions = program.functions.map { lowerFunction(it, sigs) }
        return LowModule(globals = emptyList(), functions = functions)
    }

    private fun signature(coreFun: CoreFunction): Sig = Sig(
        params = coreFun.decl.params.map { param ->
            LowParam(
                name = param.name,
                type = lowTypeOf(param.type),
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
        private val coreFun: CoreFunction,
        private val sigs: Map<String, Sig>,
    ) {
        private val slots = mutableMapOf<String, LowTemp>()
        private val builder = Builder(coreFun.decl.name)

        fun run(sig: Sig): LowFunction {
            builder.position(builder.newLabel("entry"))
            coreFun.decl.params.forEachIndexed { index, param ->
                val type = lowTypeOf(param.type)
                if (isVoidType(param.type)) return@forEachIndexed
                val slot = builder.alloca(type, param.name)
                slots[param.name] = slot
                builder.emit(LowStore(slot, LowParamRef(index, type)))
            }
            lowerBlock(coreFun.body)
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

        private fun lowerBlock(block: CoreBlock) {
            for (stmt in block.stmts) {
                if (builder.terminated()) break
                lowerStmt(stmt)
            }
        }

        private fun lowerStmt(stmt: CoreStmt) {
            when (stmt) {
                is CoreBindStmt -> {
                    val type = lowTypeOf(stmt.value.type)
                    if (!isVoidType(stmt.value.type)) {
                        val value = lowerExpr(stmt.value)
                        val slot = builder.alloca(type, stmt.name)
                        slots[stmt.name] = slot
                        builder.emit(LowStore(slot, value))
                    }
                }

                is CoreAssignStmt -> {
                    val target = stmt.target
                    if (target !is CoreNameLValue) {
                        error("CoreToLow: 暂不支持非名字赋值 ${target::class.simpleName}")
                    }
                    val slot = slots[target.name]
                        ?: error("CoreToLow: 未知赋值目标 ${target.name}")
                    val value = lowerExpr(stmt.value)
                    builder.emit(LowStore(slot, value))
                }

                is CoreExprStmt -> {
                    lowerExpr(stmt.expr)
                }

                is CoreMultiBranch -> lowerMulti(stmt)

                is CoreExitStmt -> lowerExit(stmt)

                is CoreScopeStmt -> lowerBlock(stmt.block)

                is CoreWhileStmt, is CoreForStmt, is CoreBreakStmt ->
                    error("CoreToLow: 暂不支持 ${stmt::class.simpleName}")
            }
        }

        private fun lowerMulti(stmt: CoreMultiBranch) {
            val end = builder.newLabel("multi.end")
            var next = builder.currentLabel()

            for (branch in stmt.branches) {
                builder.position(next)
                val cond = lowerExpr(branch.cond)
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

        private fun lowerExit(stmt: CoreExitStmt) {
            if (stmt.effect != ExitEffect.Success) {
                error("CoreToLow: 暂不支持 fail 出口")
            }
            val target = stmt.target
            if (target !is FunctionFrame || target.frameId != coreFun.frameId) {
                error("CoreToLow: 暂不支持非局部退出")
            }
            val value = stmt.value
            if (value == null || isVoidType(value.type)) {
                builder.terminate(LowReturn(null))
            } else {
                builder.terminate(LowReturn(lowerExpr(value)))
            }
        }

        private fun lowerExpr(expr: CoreExpr): LowValue = when (expr) {
            is CoreIntLit -> LowConstInt(expr.value, requireInt(expr.type))
            is CoreFloatLit -> LowConstFloat(expr.value, requireFloat(expr.type))
            is CoreBoolLit -> LowConstInt(if (expr.value) 1L else 0L, LowI1)
            is CoreCharLit -> LowConstInt(expr.value.toLong(), requireInt(expr.type))

            is CoreZeroExpr -> zeroValue(lowTypeOf(expr.type))

            is CoreNameExpr -> lowerName(expr)

            is CoreUnaryMinus -> {
                val inner = lowerExpr(expr.inner)
                val type = lowTypeOf(expr.type)
                val result = builder.temp(type)
                builder.emit(LowBin(result, LowBinOp.Sub, zeroValue(type), inner))
                result
            }

            is CoreBinaryExpr -> lowerBinary(expr)

            is CoreCallExpr -> lowerCall(expr)

            else -> error("CoreToLow: 暂不支持表达式 ${expr::class.simpleName}")
        }

        private fun lowerName(expr: CoreNameExpr): LowValue {
            val symbol: Symbol? = expr.symbol
            if (symbol is FunSymbol) {
                val sig = sigs[expr.name] ?: error("CoreToLow: 未知函数 ${expr.name}")
                return LowFuncRef(expr.name, LowFunc(sig.params.map { it.type }, sig.ret))
            }
            val slot = slots[expr.name] ?: error("CoreToLow: 未知绑定 ${expr.name}")
            val type = lowTypeOf(expr.type)
            val result = builder.temp(type)
            builder.emit(LowLoad(result, slot, type))
            return result
        }

        private fun lowerBinary(expr: CoreBinaryExpr): LowValue = when (expr.op) {
            BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div -> {
                val type = lowTypeOf(expr.type)
                val op = when (expr.op) {
                    BinOp.Add -> LowBinOp.Add
                    BinOp.Sub -> LowBinOp.Sub
                    BinOp.Mul -> LowBinOp.Mul
                    else -> LowBinOp.SDiv
                }
                val result = builder.temp(type)
                builder.emit(LowBin(result, op, lowerExpr(expr.left), lowerExpr(expr.right)))
                result
            }

            BinOp.Eq, BinOp.Ne, BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> {
                val pred = when (expr.op) {
                    BinOp.Eq -> LowCmpPred.Eq
                    BinOp.Ne -> LowCmpPred.Ne
                    BinOp.Lt -> LowCmpPred.Slt
                    BinOp.Le -> LowCmpPred.Sle
                    BinOp.Gt -> LowCmpPred.Sgt
                    else -> LowCmpPred.Sge
                }
                val result = builder.temp(LowI1)
                builder.emit(LowCmp(result, pred, lowerExpr(expr.left), lowerExpr(expr.right)))
                result
            }

            BinOp.And, BinOp.Or -> error("CoreToLow: && / || 暂不支持")
        }

        private fun lowerCall(expr: CoreCallExpr): LowValue {
            val callee = expr.callee as? CoreNameExpr
                ?: error("CoreToLow: 暂不支持间接调用")
            if (callee.symbol !is FunSymbol) {
                error("CoreToLow: 暂不支持函数值调用 ${callee.name}")
            }
            val sig = sigs[callee.name] ?: error("CoreToLow: 未知函数 ${callee.name}")
            val args = expr.args.map(::lowerExpr)
            val result = sig.ret?.let { builder.temp(it) }
            builder.emit(
                LowCall(
                    result = result,
                    callee = LowFuncRef(callee.name, LowFunc(sig.params.map { it.type }, sig.ret)),
                    args = args,
                ),
            )
            return result ?: LowUnitValue
        }

        private fun zeroValue(type: LowType): LowValue = when (type) {
            is LowInt -> LowConstInt(0L, type)
            is LowFloat -> LowConstFloat(0.0, type)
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
        lowTypeOf(type) as? LowInt ?: LowI32

    private fun requireFloat(type: SemaType): LowFloat =
        lowTypeOf(type) as? LowFloat ?: LowF64

    private fun lowTypeOf(ast: TypeAst): LowType = when (ast) {
        is ParenType -> lowTypeOf(ast.inner)
        is BuiltinType -> builtin(ast.name)
        is NamedType -> when (ast.name) {
            "i32", "i64", "u8", "f32", "f64", "bool", "char" -> builtin(ast.name)
            else -> LowPtr(null)
        }

        is PtrType -> LowPtr(lowTypeOf(ast.inner))
        is AddrType -> LowPtr(lowTypeOf(ast.inner))
        is SliceType -> LowPtr(null)
        is ArrayType -> LowPtr(null)
        is FunType, is ActType -> LowPtr(null)
        is OrType -> LowPtr(null)
    }

    private fun lowTypeOf(type: SemaType): LowType = when (type) {
        SemaType.I32 -> LowI32
        SemaType.I64 -> LowI64
        SemaType.U8 -> LowI8
        SemaType.Bool -> LowI1
        SemaType.Char -> LowI32
        SemaType.F64 -> LowF64
        SemaType.Unit -> LowI32
        SemaType.Str, SemaType.ArrayI32, is SemaType.Fun,
        is SemaType.Struct, is SemaType.Enum, is SemaType.Or,
        is SemaType.Mark, SemaType.Error -> LowPtr(null)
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
