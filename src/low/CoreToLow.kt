package lang.low

import lang.ast.ActType
import lang.ast.AddrType
import lang.ast.ArrayType
import lang.ast.BinOp
import lang.ast.BindKind
import lang.ast.BuiltinType
import lang.ast.BuiltinSymbol
import lang.ast.FunSymbol
import lang.ast.FunType
import lang.ast.NamedType
import lang.ast.OrType
import lang.ast.ParenType
import lang.ast.PtrType
import lang.ast.SemaType
import lang.ast.SliceType
import lang.ast.StructDecl
import lang.ast.Symbol
import lang.ast.TypeAst
import lang.ast.VariantSymbol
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
import lang.core.CoreLValue
import lang.core.CoreMultiBranch
import lang.core.CoreNameExpr
import lang.core.CoreNameLValue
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
import lang.core.FunctionFrame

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

    private var tempId = 0
    private var labelId = 0

    private var structDecls: Map<String, StructDecl> = emptyMap()
    private var structTypes: Map<String, LowStruct> = emptyMap()
    private var structFieldIndex: Map<String, Map<String, Int>> = emptyMap()
    private var flatVariants: Set<String> = emptySet()

    /** 字符串字节全局（值 -> 全局名）；`LowModule.globals` 的内容来源之一。 */
    private val stringGlobals = linkedMapOf<String, String>()
    private var stringCounter = 0

    fun lower(program: CoreProgram): LowModule {
        tempId = 0
        labelId = 0
        stringCounter = 0
        stringGlobals.clear()
        flatVariants = program.flatVariants
        structDecls = program.decls.filterIsInstance<StructDecl>().associateBy { it.name }
        structTypes = structDecls.mapValues { (name, decl) ->
            LowStruct(name, decl.fields.map { fieldLowType(it.type) })
        }
        structFieldIndex = structDecls.mapValues { (_, decl) ->
            decl.fields.mapIndexed { index, field -> field.name to index }.toMap()
        }
        val sigs = program.functions.associate { it.decl.name to signature(it) }
        val functions = program.functions.map { lowerFunction(it, sigs) }
        val globals = stringGlobals.map { (value, name) ->
            LowGlobal(name, LowPtr(null), LowConstString(value))
        }
        return LowModule(globals = globals, functions = functions)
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
        private val loopEnds = ArrayDeque<String>()
        private val builder = Builder(coreFun.decl.name)
        private lateinit var sig: Sig

        fun run(sig: Sig): LowFunction {
            this.sig = sig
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
                    // void 值也必须求值（调用副作用）；只是不需要槽位。
                    val value = lowerExpr(stmt.value)
                    if (!isVoidType(stmt.value.type)) {
                        val slot = builder.alloca(type = lowTypeOf(stmt.value.type), name = stmt.name)
                        slots[stmt.name] = slot
                        builder.emit(LowStore(slot, value))
                    }
                }

                is CoreAssignStmt -> {
                    val address = lowerLValueAddr(stmt.target)
                    val value = lowerExpr(stmt.value)
                    builder.emit(LowStore(address, value))
                }

                is CoreExprStmt -> {
                    lowerExpr(stmt.expr)
                }

                is CoreMultiBranch -> lowerMulti(stmt)

                is CoreExitStmt -> lowerExit(stmt)

                is CoreScopeStmt -> lowerBlock(stmt.block)

                is CoreWhileStmt -> lowerWhile(stmt)

                is CoreBreakStmt -> {
                    val end = loopEnds.lastOrNull()
                        ?: error("CoreToLow: break 不在循环中")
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
            builder.terminate(LowCondBr(cond, bodyLabel, emptyList(), endLabel, emptyList()))

            builder.position(bodyLabel)
            loopEnds.addLast(endLabel)
            lowerBlock(stmt.body)
            loopEnds.removeLast()
            if (!builder.terminated()) builder.terminate(LowBr(condLabel, emptyList()))

            builder.position(endLabel)
        }

        private fun lowerLValueAddr(lvalue: CoreLValue): LowValue = when (lvalue) {
            is CoreNameLValue -> slots[lvalue.name]
                ?: error("CoreToLow: 未知赋值目标 ${lvalue.name}")

            is CoreFieldLValue -> lowerFieldAddr(lvalue)

            is CoreDerefLValue -> lowerExpr(lvalue.expr)

            is CoreIndexLValue -> lowerIndexAddr(lvalue)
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
            val index = lowerExpr(lvalue.index)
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

            is CoreDerefLValue -> lowerExpr(lvalue.expr)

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
            val target = stmt.target
            if (target !is FunctionFrame || target.frameId != coreFun.frameId) {
                error("CoreToLow: 暂不支持非局部退出")
            }
            val value = stmt.value
            val resultType = sig.ret as? LowResult
            if (resultType != null) {
                val lowered = if (value == null || isVoidType(value.type)) null else lowerExpr(value)
                // `return g()` 且 g 也返回同类型 Result 时，直接返回已有 Result。
                if (stmt.effect == ExitEffect.Success && lowered != null && lowTypeOf(value!!.type) == resultType) {
                    builder.terminate(LowReturn(lowered))
                } else {
                    val ok = stmt.effect == ExitEffect.Success
                    builder.terminate(LowReturn(buildResult(resultType, ok, lowered)))
                }
                return
            }
            if (stmt.effect != ExitEffect.Success) {
                error("CoreToLow: 非 Result 函数不能 fail")
            }
            if (value == null || isVoidType(value.type)) {
                builder.terminate(LowReturn(null))
            } else {
                builder.terminate(LowReturn(lowerExpr(value)))
            }
        }

        private fun buildResult(type: LowResult, ok: Boolean, value: LowValue?): LowValue {
            val slot = builder.alloca(type, "result")
            val tagPtr = builder.temp(LowPtr(LowI32))
            builder.emit(LowGep(tagPtr, slot, listOf(LowConstInt(0L, LowI32))))
            builder.emit(LowStore(tagPtr, LowConstInt(if (ok) 1L else 0L, LowI32)))

            val okPtr = builder.temp(LowPtr(type.ok))
            builder.emit(LowGep(okPtr, slot, listOf(LowConstInt(1L, LowI32))))
            builder.emit(LowStore(okPtr, if (ok) value ?: zeroValue(type.ok) else zeroValue(type.ok)))

            val errPtr = builder.temp(LowPtr(type.err))
            builder.emit(LowGep(errPtr, slot, listOf(LowConstInt(2L, LowI32))))
            builder.emit(LowStore(errPtr, if (!ok) value ?: zeroValue(type.err) else zeroValue(type.err)))

            val result = builder.temp(type)
            builder.emit(LowLoad(result, slot, type))
            return result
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

            is CoreBlockExpr -> lowerBlockValue(expr)

            is CoreFieldExpr -> lowerField(expr)

            is CoreIndexExpr -> lowerIndex(expr)

            is CoreCallExpr -> lowerCall(expr)

            is CoreStringLit -> lowerStringLit(expr)

            is CoreCastExpr -> lowerCast(expr)

            is CoreTagExpr -> lowerTag(expr)

            is CorePayloadExpr -> lowerPayload(expr)

            is CoreResultExpr -> lowerResult(expr)

            else -> error("CoreToLow: 暂不支持表达式 ${expr::class.simpleName}")
        }

        private fun lowerBlockValue(expr: CoreBlockExpr): LowValue {
            var result: LowValue = LowUnitValue
            for (stmt in expr.block.stmts) {
                if (builder.terminated()) break
                if (stmt is CoreExprStmt) {
                    result = lowerExpr(stmt.expr)
                } else {
                    lowerStmt(stmt)
                    result = LowUnitValue
                }
            }
            return result
        }

        private fun lowerField(expr: CoreFieldExpr): LowValue {
            val structName = (expr.receiver.type as? SemaType.Struct)?.name
                ?: error("CoreToLow: 字段接收者不是 struct")
            val index = structFieldIndex[structName]?.get(expr.field)
                ?: error("CoreToLow: struct $structName 没有字段 ${expr.field}")
            val fieldType = structTypes.getValue(structName).fields[index]

            val receiver = lowerExpr(expr.receiver)
            val ptr = builder.temp(LowPtr(fieldType))
            builder.emit(LowGep(ptr, receiver, listOf(LowConstInt(index.toLong(), LowI32))))
            val result = builder.temp(fieldType)
            builder.emit(LowLoad(result, ptr, fieldType))
            return result
        }

        private fun lowerIndex(expr: CoreIndexExpr): LowValue {
            val elemType = if (expr.receiver.type == SemaType.ArrayI32) {
                LowI32
            } else {
                error("CoreToLow: 暂不支持该下标表达式")
            }
            val receiver = lowerExpr(expr.receiver)
            val index = lowerExpr(expr.index)
            val ptr = builder.temp(LowPtr(elemType))
            builder.emit(LowGep(ptr, receiver, listOf(index)))
            val result = builder.temp(elemType)
            builder.emit(LowLoad(result, ptr, elemType))
            return result
        }

        private fun lowerName(expr: CoreNameExpr): LowValue {
            val symbol: Symbol? = expr.symbol
            if (symbol is FunSymbol) {
                val sig = sigs[expr.name] ?: error("CoreToLow: 未知函数 ${expr.name}")
                return LowFuncRef(expr.name, LowFunc(sig.params.map { it.type }, sig.ret))
            }
            if (symbol is BuiltinSymbol) {
                error("CoreToLow: 内建函数 ${expr.name} 只能出现在调用位置")
            }
            if (symbol is VariantSymbol) {
                // flat variant（含表 enum 行）的值就是行号 tag。
                if (symbol.variantTypeName in flatVariants) {
                    return LowConstInt(symbol.tag.toLong(), LowI32)
                }
                error("CoreToLow: boxed variant 的构造待表示定案后实现")
            }
            val slot = slots[expr.name]
            if (slot == null) {
                // void 绑定不建槽；引用它的表达式类型也是 Unit（CoreCheck 已保证自洽）。
                if (isVoidType(expr.type)) return LowUnitValue
                error("CoreToLow: 未知绑定 ${expr.name}")
            }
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

            BinOp.And, BinOp.Or -> lowerShortCircuit(expr)
        }

        /** && / || 短路：结果经 alloca 槽跨块传递；左假（and）/左真（or）跳过右求值。 */
        private fun lowerShortCircuit(expr: CoreBinaryExpr): LowValue {
            val isAnd = expr.op == BinOp.And
            val slot = builder.alloca(LowI1, "short")
            builder.emit(LowStore(slot, LowConstInt(if (isAnd) 0L else 1L, LowI1)))
            val evalRight = builder.newLabel(if (isAnd) "and.right" else "or.right")
            val end = builder.newLabel("short.end")
            val left = lowerExpr(expr.left)
            if (isAnd) {
                builder.terminate(LowCondBr(left, evalRight, emptyList(), end, emptyList()))
            } else {
                builder.terminate(LowCondBr(left, end, emptyList(), evalRight, emptyList()))
            }
            builder.position(evalRight)
            val right = lowerExpr(expr.right)
            builder.emit(LowStore(slot, right))
            builder.terminate(LowBr(end, emptyList()))
            builder.position(end)
            val result = builder.temp(LowI1)
            builder.emit(LowLoad(result, slot, LowI1))
            return result
        }

        private fun lowerCall(expr: CoreCallExpr): LowValue {
            val callee = expr.callee as? CoreNameExpr
                ?: error("CoreToLow: 暂不支持间接调用")
            when (val sym = callee.symbol) {
                is BuiltinSymbol -> return lowerBuiltin(callee.name, expr)
                is VariantSymbol -> error("CoreToLow: variant 构造调用待表示定案后实现")
                is FunSymbol -> {}
                else -> error("CoreToLow: 暂不支持函数值调用 ${callee.name}")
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

        /** 内建下降：按实参类型分派到运行时函数；`rt_*` 的声明由 LowToLlvm 负责。 */
        private fun lowerBuiltin(name: String, expr: CoreCallExpr): LowValue {
            val args = expr.args
            when (name) {
                "print" -> {
                    val arg = args.single()
                    val lowered = lowerExpr(arg)
                    val (fn, ty) = printTarget(arg.type)
                    builder.emit(LowCall(null, LowFuncRef(fn, ty), listOf(lowered)))
                    return LowUnitValue
                }

                "len" -> {
                    val lowered = lowerExpr(args.single())
                    val result = builder.temp(LowI32)
                    builder.emit(
                        LowCall(result, LowFuncRef("rt_len", LowFunc(listOf(LowPtr(null)), LowI32)), listOf(lowered)),
                    )
                    return result
                }

                "array" -> {
                    val lowered = lowerExpr(args.single())
                    val result = builder.temp(LowPtr(LowI32))
                    builder.emit(
                        LowCall(result, LowFuncRef("rt_new_i32_array", LowFunc(listOf(LowI32), LowPtr(LowI32))), listOf(lowered)),
                    )
                    return result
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
        private fun lowerStringLit(expr: CoreStringLit): LowValue {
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
            return result
        }

        /** 数值转换；同宽同型直接透传。u8 无符号，其余整数有符号。 */
        private fun lowerCast(expr: CoreCastExpr): LowValue {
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
            builder.emit(LowCast(result, inner, to, kind))
            return result
        }

        /** tag 读取：Result 读结构体字段 0；flat variant（含表 enum）的值本身就是 tag，直接透传。 */
        private fun lowerTag(expr: CoreTagExpr): LowValue {
            val scrutType = expr.value.type
            if (scrutType is SemaType.Or) {
                val value = lowerExpr(expr.value)
                val resultType = lowTypeOf(scrutType)
                val addr = addressOf(value, resultType)
                val tagPtr = builder.temp(LowPtr(LowI32))
                builder.emit(LowGep(tagPtr, addr, listOf(LowConstInt(0L, LowI32))))
                val tag = builder.temp(LowI32)
                builder.emit(LowLoad(tag, tagPtr, LowI32))
                return tag
            }
            if (scrutType is SemaType.Variant && scrutType.name in flatVariants) {
                return lowerExpr(expr.value)
            }
            error("CoreToLow: 暂不支持 boxed variant 的 tag 读取（见 docs/low-level-ast.md 的 enum 表示）")
        }

        /** 载荷读取：Result 按 ok（字段 1）/ err（字段 2）取值；enum 载荷随 boxed 表示一起实现。 */
        private fun lowerPayload(expr: CorePayloadExpr): LowValue {
            val scrutType = expr.value.type
            if (scrutType is SemaType.Or && expr.ok != null) {
                val value = lowerExpr(expr.value)
                val resultType = lowTypeOf(scrutType)
                val addr = addressOf(value, resultType)
                val fieldTy = lowTypeOf(expr.type)
                val fieldIndex = if (expr.ok) 1L else 2L
                val fieldPtr = builder.temp(LowPtr(fieldTy))
                builder.emit(LowGep(fieldPtr, addr, listOf(LowConstInt(fieldIndex, LowI32))))
                val payload = builder.temp(fieldTy)
                builder.emit(LowLoad(payload, fieldPtr, fieldTy))
                return payload
            }
            error("CoreToLow: 暂不支持该载荷读取（enum 载荷随表示定案后实现）")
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
        private fun lowerResult(expr: CoreResultExpr): LowValue {
            if (expr.qualifier != "Result" || expr.args.size != 1) {
                error("CoreToLow: 暂不支持构造器 ${expr.qualifier}::${expr.variant}")
            }
            val resultType = lowTypeOf(expr.type) as? LowResult
                ?: error("CoreToLow: Result 构造器的类型不是 LowResult: ${expr.type}")
            val payload = expr.args.single()
            val lowered = if (isVoidType(payload.type)) null else lowerExpr(payload)
            return buildResult(resultType, expr.variant == "ok", lowered)
        }

        /** 零值：嵌套 Result 递归构造 err 零值；struct 在 Low 层是指针，零值为 null。 */
        private fun zeroValue(type: LowType): LowValue = when (type) {
            is LowInt -> LowConstInt(0L, type)
            is LowFloat -> LowConstFloat(0.0, type)
            is LowResult -> buildResult(type, ok = false, value = null)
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
