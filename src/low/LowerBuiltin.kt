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

    /** 内建下降：按实参类型分派到运行时函数；`rt_*` 的声明由 LowToLlvm 负责。 */
    internal fun CoreToLow.FunctionLowering.lowerBuiltin(name: String, expr: CoreCallExpr): LV {
        val args = expr.args
        when (name) {
            "print" -> {
                val arg = args.single()
                val lowered = lowerExpr(arg)
                callRt(null, printTarget(arg.type), listOf(lowered.value))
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
                callRt(result, "rt_new_i32_array", listOf(lowered.value))
                if (lowered.owned) release(lowered.value, lowTypeOf(args.single().type))
                return LV(result, true)
            }

            // char 就是标量值；codepoint 直接透传，chr 经运行时校验构造。
            "codepoint" -> return lowerExpr(args.single())

            "chr" -> {
                val lowered = lowerExpr(args.single())
                val result = builder.temp(LowI32)
                callRt(result, "rt_chr", listOf(lowered.value))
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
                callRt(result, "rt_bytes", listOf(lowered.value))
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
                        result, "rt_str_from_char",
                        listOf(a.value),
                    )

                    SemaType.ArrayI32 -> callRt(
                        result, "rt_str_from_bytes",
                        listOf(a.value),
                    )

                    SemaType.Name -> {
                        val bytes = builder.temp(objPtr)
                        callRt(bytes, "rt_str_from_cstr", listOf(a.value))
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


    internal fun CoreToLow.FunctionLowering.printTarget(ty: SemaType): String = when (ty) {
        SemaType.I32, SemaType.U8 -> "rt_print_i32"
        SemaType.I64 -> "rt_print_i64"
        SemaType.F64 -> "rt_print_f64"
        SemaType.Bool -> "rt_print_bool"
        SemaType.Char -> "rt_print_char"
        SemaType.Str -> "rt_print_str"
        SemaType.Name -> "rt_print_cstr"
        else -> error("CoreToLow: print 不支持 ${ty}")
    }


    internal fun CoreToLow.FunctionLowering.callRt(result: LowTemp?, name: String, args: List<LowValue>): LowValue {
        builder.emit(LowCall(result, LowFuncRef(name, rtSigs.getValue(name)), args))
        return result ?: LowUnitValue
    }
