package lumos.sema

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.Symbol

/** 人读的类型/符号描述(LSP 悬停用)。 */
object TypeDisplay {

    fun type(t: SemaType): String = when (t) {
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
        is SemaType.Array -> "[${type(t.elem)}]"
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
        is lumos.ast.LocalSymbol -> "```lumos\n${kindLabel(sym.kind)} ${sym.name}: ${type(sym.type)}\n```"
        is lumos.ast.ParamSymbol -> "```lumos\nparam ${sym.name}: ${type(sym.type)}\n```"
        is lumos.ast.FunSymbol -> {
            val f = sym.type
            "```lumos\n${colorLabel(sym.color)} ${sym.name}(${f.params.joinToString(", ") { type(it) }}) -> ${type(f.ret)}\n```"
        }

        is lumos.ast.BuiltinSymbol -> {
            val f = sym.type
            "```lumos\n内建 ${sym.name}(${f.params.joinToString(", ") { type(it) }}) -> ${type(f.ret)}\n```"
        }

        is lumos.ast.ConstSymbol -> "```lumos\nval ${sym.name}: ${type(sym.type)}\n```\n编译期常量(def 求值)"
        is lumos.ast.StructSymbol ->
            "```lumos\nstruct ${sym.name}\n```\n${sym.fields.joinToString(" · ") { "${it.name}: ${type(it.sema ?: SemaType.Unit)}" }}"

        is lumos.ast.VariantTypeSymbol ->
            "```lumos\nvariant ${sym.name}\n```\n${sym.variants.joinToString(" · ") { v -> v.payload?.let { "${v.name}(${type(it)})" } ?: v.name }}"

        is lumos.ast.VariantSymbol -> {
            val payload = sym.payload?.let { "(${type(it)})" } ?: ""
            "```lumos\n${sym.variantTypeName}::${sym.name}$payload\n```"
        }

        is lumos.ast.MarkSymbol -> "```lumos\nmark ${sym.name}\n```\n编译期名义标记,运行时擦除"
    }
}
