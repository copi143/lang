package lumos.sema

import lumos.ast.*

/** 人读的类型/符号描述(LSP 悬停用)。 */
object TypeDisplay {

    fun type(t: SemaType): String = when (t) {
        is SemaType.PseudoInt -> "${if (t.unsigned) "uint" else "int"}(${t.value}, 待物化)"
        is SemaType.Var -> t.name
        is SemaType.Mut -> "身份盒 mut[${type(t.elem)}]"
        SemaType.Self -> "Self"
        SemaType.AnyObj -> "任意对象"
        is SemaType.PhaseInt -> when (t.sign) {
            SemaType.PseudoSign.Undecided -> "int"
            SemaType.PseudoSign.Signed -> "sint"
            SemaType.PseudoSign.Unsigned -> "uint"
        }
        is SemaType.Bits -> when (t.arith) {
            NumArith.Signed -> "i${t.width}"
            NumArith.Unsigned -> "u${t.width}"
            NumArith.Float -> "f${t.width}"
            NumArith.None -> "num${t.width}"
        }

        SemaType.Bool -> "bool"
        SemaType.Tribool -> "tribool"
        SemaType.Char -> "char"
        SemaType.Str -> "string"

        SemaType.Unit -> "unit"
        SemaType.Never -> "never"
        SemaType.Error -> "<error>"
        SemaType.VoidUnit -> "<void:unit>"
        SemaType.VoidNever -> "<void:never>"
        is SemaType.Ptr -> when {
            t.atomic -> "Atomic[${type(t.elem)}]"
            t.volatile -> "Volatile[${type(t.elem)}]"
            else -> "ptr[${type(t.elem)}]"
        }
        is SemaType.Addr -> "*${if (t.elem is SemaType.Or) "(${type(t.elem)})" else type(t.elem)}"
        is SemaType.Array -> when {
            t.dynBound != null -> {
                val n = when (val b = t.dynBound!!) {
                    is DynBound.Local -> b.name
                    is DynBound.Ffi -> b.name
                    DynBound.View -> "n"
                }
                "[${type(t.elem)}, ${n}]"
            }

            t.size == null -> "[${type(t.elem)}]"
            else -> "[${type(t.elem)}, ${t.size}]"
        }
        is SemaType.Map -> "Map[${type(t.key)}, ${type(t.value)}]"
        is SemaType.Struct -> Tuples.display(t.name) ?: t.name
        is SemaType.FfiStruct -> "ffi[${t.name}]"
        is SemaType.Variant -> Unions.display(t.name) ?: t.name
        is SemaType.Mark -> t.name
        is SemaType.Opaque -> t.name
        is SemaType.Or -> "${type(t.ok)} or ${type(t.err)}"
        is SemaType.Fun -> "${t.color.label}(${t.params.joinToString(", ") { type(it) }}) -> ${type(t.ret)}"
    }

    /** 符号的悬停文本(code block 里的签名 + 一行说明)。 */
    fun symbol(sym: Symbol): String = when (sym) {
        GlobConflictSymbol -> "<通配冲突>"

        is FfiStructSymbol -> lumos("ffi struct ${sym.name}")
        is LocalSymbol -> lumos("${sym.kind.label} ${sym.name}: ${type(sym.type)}")
        is ParamSymbol -> lumos("param ${sym.name}: ${type(sym.type)}")
        is FunSymbol -> sym.type.let {
            lumos("${sym.color.label} ${sym.name}(${it.params.joinToString(", ") { s -> type(s) }}) -> ${type(it.ret)}")
        }

        is ContractSymbol -> lumos("contract ${sym.name}")

        is BuiltinSymbol -> {
            val f = sym.type
            lumos("内建 ${sym.name}(${f.params.joinToString(", ") { type(it) }}) -> ${type(f.ret)}")
        }

        is BuiltinTypeSymbol -> lumos("内建类型 ${sym.name}", sym.doc)
        is ConstSymbol -> lumos(
            // 静态成员的符号名是 <owner>.<成员>(owner 可能是内部名);各段显示源名。
            "val ${sym.name.split('.').joinToString(".") { it.sourceName() }}: ${type(sym.type)}",
            if (sym.decl is StaticValDecl) "静态成员常量(def 求值)" else "编译期常量(def 求值)",
        )
        is StructSymbol -> lumos(
            "struct ${sym.name}",
            sym.fields.joinToString(" · ") { "${it.name}: ${type(it.sema ?: SemaType.Unit)}" },
        )

        is VariantTypeSymbol -> {
            // 联合:成员就是类型本身(没有另外的标签)。
            val members = Unions.display(sym.name)
                ?: sym.variants.joinToString(" · ") { v -> v.payload?.let { "${v.name}(${type(it)})" } ?: v.name }
            lumos("variant ${sym.name}", members)
        }

        is VariantSymbol -> {
            val payload = sym.payload?.let { "(${type(it)})" } ?: ""
            val shown = if (Unions.isUnionName(sym.variantTypeName)) sym.payload?.let(::type) ?: sym.name else sym.name
            lumos("${sym.variantTypeName}::$shown$payload")
        }

        is MarkSymbol -> lumos("mark ${sym.name}", "编译期名义标记,运行时擦除")
        is OpaqueSymbol -> lumos(
            "opaque ${sym.name}" + (sym.externName?.let { " = \"$it\"" } ?: ""),
            "不透明外部类型:值是外来句柄,只能从外部函数得到,只比同一性(same)",
        )
    }

    /**
     * 悬停文本：声明放进 ```lumos 代码块，说明文字（`doc`）接在块外，
     * 否则说明会被当代码渲染。
     */
    private fun lumos(decl: String, doc: String? = null): String {
        val block = "```lumos\n${decl.trimIndent()}\n```"
        return if (doc == null) block else "$block\n$doc"
    }
}
