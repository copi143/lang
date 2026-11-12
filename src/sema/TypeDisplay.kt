package lumos.sema

import lumos.ast.BuiltinTypeSymbol
import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.Color
import lumos.ast.ConstSymbol
import lumos.ast.ContractSymbol
import lumos.ast.FunSymbol
import lumos.ast.LocalSymbol
import lumos.ast.MarkSymbol
import lumos.ast.NumArith
import lumos.ast.ParamSymbol
import lumos.ast.SemaType
import lumos.ast.StructSymbol
import lumos.ast.Symbol
import lumos.ast.VariantSymbol
import lumos.ast.VariantTypeSymbol

/** 人读的类型/符号描述(LSP 悬停用)。 */
object TypeDisplay {

    fun type(t: SemaType): String = when (t) {
        is SemaType.PseudoInt -> (if (t.unsigned) "uint" else "int") + "(${t.value}, 待物化)"
        is SemaType.Var -> t.name
        SemaType.Self -> "Self"
        SemaType.AnyObj -> "任意对象"
        is SemaType.Bits -> when (t.arith) {
            NumArith.Signed -> "i${t.width}"
            NumArith.Unsigned -> "u${t.width}"
            NumArith.Float -> "f${t.width}"
            NumArith.None -> "num${t.width}"
        }

        SemaType.Bool -> "bool"
        SemaType.Char -> "char"
        SemaType.Str -> "string"
        SemaType.Name -> "name"
        SemaType.Unit -> "Unit"
        SemaType.Error -> "<error>"
        is SemaType.Array -> if (t.size == null) "[${type(t.elem)}]" else "[${t.size}${type(t.elem)}]"
        is SemaType.Struct -> t.name
        is SemaType.Variant -> t.name
        is SemaType.Mark -> t.name
        is SemaType.Or -> "${type(t.ok)} or ${type(t.err)}"
        is SemaType.Fun -> "${colorLabel(t.color)}(${t.params.joinToString(", ") { type(it) }}) -> ${type(t.ret)}"
    }

    private fun colorLabel(color: Color): String = when (color) {
        Color.Def -> "def"
        Color.Fun -> "fun"
        Color.Act -> "act"
    }

    private fun kindLabel(kind: BindKind): String = when (kind) {
        BindKind.Val -> "val"
        BindKind.Var -> "var"
        BindKind.Mut -> "mut"
    }

    /** 符号的悬停文本(code block 里的签名 + 一行说明)。 */
    fun symbol(sym: Symbol): String = when (sym) {
        is LocalSymbol -> "```lumos\n${kindLabel(sym.kind)} ${sym.name}: ${type(sym.type)}\n```"
        is ParamSymbol -> "```lumos\nparam ${sym.name}: ${type(sym.type)}\n```"
        is FunSymbol -> {
            val f = sym.type
            "```lumos\n${colorLabel(sym.color)} ${sym.name}(${f.params.joinToString(", ") { type(it) }}) -> ${type(f.ret)}\n```"
        }

        is ContractSymbol -> "```lumos\ncontract ${sym.name}\n```"
        lumos.ast.GlobConflictSymbol -> "<通配冲突>"

        is BuiltinSymbol -> {
            val f = sym.type
            "```lumos\n内建 ${sym.name}(${f.params.joinToString(", ") { type(it) }}) -> ${type(f.ret)}\n```"
        }

        is BuiltinTypeSymbol -> "```lumos\n内建类型 ${sym.name}\n```\n${sym.doc}"
        is ConstSymbol -> "```lumos\nval ${sym.name}: ${type(sym.type)}\n```\n编译期常量(def 求值)"
        is StructSymbol ->
            "```lumos\nstruct ${sym.name}\n```\n${sym.fields.joinToString(" · ") { "${it.name}: ${type(it.sema ?: SemaType.Unit)}" }}"

        is VariantTypeSymbol -> {
            val members = sym.variants.joinToString(" · ") { v -> v.payload?.let { "${v.name}(${type(it)})" } ?: v.name }
            "```lumos\nvariant ${sym.name}\n```\n$members"
        }

        is VariantSymbol -> {
            val payload = sym.payload?.let { "(${type(it)})" } ?: ""
            "```lumos\n${sym.variantTypeName}::${sym.name}$payload\n```"
        }

        is MarkSymbol -> "```lumos\nmark ${sym.name}\n```\n编译期名义标记,运行时擦除"
    }
}
