package lumos.ast

/**
 * 前端语法中被 Core 及后端（emit / low）在去糖之后仍持有的词汇与声明，按类别分文件:
 * 词汇枚举与本文件、类型语法(TypeAst.kt)、语义类型(SemaType.kt)、
 * 解析符号(Symbol.kt)、声明(SharedDecl.kt)、模式(Pattern.kt)。
 *
 * 这一层是受控的共享面:Core AST 引用其中的词汇(BindKind、Symbol 族、
 * SemaType)与声明(struct / variant / 表 enum / mark)。函数与字段的
 * Check 解析结果经注入字段(FunDecl.semaReturnType / semaParams、
 * FieldDecl.sema、TableColumnDecl.sema)带给后端，后端不再有第二份
 * TypeAst -> SemaType 解析。纯前端节点留在 Ast.kt。
 */

enum class Signedness(val label: String) {
    Signed("signed"), Unsigned("unsigned");

    companion object {
        fun label(label: String): Signedness? = when (label) {
            "signed" -> Signed
            "unsigned" -> Unsigned
            else -> null
        }
    }
}

enum class Color(val label: String) {
    Def("def"), Fun("fun"), Act("act");

    companion object {
        fun label(label: String): Color? = when (label) {
            "def" -> Def
            "fun" -> Fun
            "act" -> Act
            else -> null
        }
    }
}

enum class BindKind(val label: String) {
    Val("val"), Var("var"), Inout("inout");

    companion object {
        fun label(label: String): BindKind? = when (label) {
            "val" -> Val
            "var" -> Var
            "inout" -> Inout
            else -> null
        }
    }
}

enum class BinOp { Or, And, Eq, Ne, Lt, Le, Gt, Ge, Add, Sub, Mul, Div, Mod, BitAnd, BitOr, BitXor, Shl, Shr, RotL, RotR }

sealed interface SharedNode : Node
