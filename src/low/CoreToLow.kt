package lang.low

import lang.ast.ActType
import lang.ast.AddrType
import lang.ast.ArrayType
import lang.ast.BindKind
import lang.ast.BuiltinType
import lang.ast.FunType
import lang.ast.NamedType
import lang.ast.OrType
import lang.ast.ParenType
import lang.ast.PtrType
import lang.ast.SliceType
import lang.ast.TypeAst
import lang.core.CoreProgram

/**
 * Core AST -> Low-level AST 的入口。
 *
 * 当前只完成最小骨架：为每个 CoreFunction 建立 LowFunction 签名和一个占位 entry
 * block，函数体下降、闭包转换和 CFG 化都还未实现。
 */
class CoreToLow {
    fun lower(program: CoreProgram): LowModule {
        val functions = program.functions.map { coreFun ->
            LowFunction(
                name = coreFun.decl.name,
                params = coreFun.decl.params.map { param ->
                    LowParam(
                        name = param.name,
                        type = lowTypeOf(param.type),
                        ownership = ownershipOf(param.kind),
                    )
                },
                ret = coreFun.decl.returnType?.let(::lowTypeOf),
                frameId = coreFun.frameId,
                blocks = listOf(placeholderEntry()),
                isClosureBody = false,
            )
        }
        return LowModule(globals = emptyList(), functions = functions)
    }

    private fun placeholderEntry(): LowBlock =
        LowBlock(
            label = "entry",
            params = emptyList(),
            instructions = emptyList(),
            // TODO: 替换成真正的 CoreBlock 下降结果。
            terminator = LowUnreachable,
        )

    private fun ownershipOf(kind: BindKind): Ownership = when (kind) {
        BindKind.Val -> Ownership.Borrowed
        BindKind.Var, BindKind.Mut -> Ownership.Inout
    }

    private fun lowTypeOf(ast: TypeAst): LowType = when (ast) {
        is ParenType -> lowTypeOf(ast.inner)
        is BuiltinType -> builtin(ast.name)
        is NamedType -> when (ast.name) {
            "i32", "i64", "u8", "f32", "f64", "bool", "char" -> builtin(ast.name)
            // Result / struct / enum 的 Low-level 布局后续再补。
            else -> LowPtr(null)
        }

        is PtrType -> LowPtr(lowTypeOf(ast.inner))
        is AddrType -> LowPtr(lowTypeOf(ast.inner))
        is SliceType -> LowPtr(null)
        is ArrayType -> LowPtr(null)
        is FunType, is ActType -> LowPtr(null)
        is OrType -> LowPtr(null)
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
