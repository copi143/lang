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

/** 三值逻辑值:false=0 / true=1 / unknown=2(与 bool 的 0/1 对齐,便于共享 tag 视图)。 */
enum class Tribool(val code: Int, val label: String) {
    False(0, "false"),
    True(1, "true"),
    Unknown(2, "unknown"),
    ;

    companion object {
        fun fromBool(v: Boolean): Tribool = if (v) True else False
        fun fromCode(code: Int): Tribool = entries.firstOrNull { it.code == code } ?: Unknown
    }
}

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

enum class BinOp(val infixGroup: InfixGroup) {
    Mul(InfixGroup.Mul), Div(InfixGroup.Mul), Mod(InfixGroup.Mul),
    Add(InfixGroup.Add), Sub(InfixGroup.Add),
    Shl(InfixGroup.Shift), Shr(InfixGroup.Shift), Rol(InfixGroup.Shift), Ror(InfixGroup.Shift),
    Lt(InfixGroup.Cmp), Le(InfixGroup.Cmp), Gt(InfixGroup.Cmp), Ge(InfixGroup.Cmp),
    Eq(InfixGroup.Eq), Ne(InfixGroup.Eq),
    BitAnd(InfixGroup.BitAnd),
    BitXor(InfixGroup.BitXor),
    BitOr(InfixGroup.BitOr),
    BoolAnd(InfixGroup.BoolAnd),
    BoolOr(InfixGroup.BoolOr),
    Select(InfixGroup.Select),
    ;

    val associativity get() = infixGroup.associativity
    val precedence get() = infixGroup.precedence
}

enum class InfixGroup (
    val label: String,
    val associativity: Associativity,
    lowerThan: InfixGroup? = null,
) {
    Root("operator precedence root", Associativity.None),
    Mul("multiplication", Associativity.Left, Root),
    Add("addition", Associativity.Left, Mul),
    Shift("bit shift", Associativity.Left, Add),
    Cmp("comparison", Associativity.None, Shift),
    Eq("equality", Associativity.None, Cmp),
    BitAnd("", Associativity.Left, Eq),
    BitXor("", Associativity.Left, BitAnd),
    BitOr("", Associativity.Left, BitXor),
    BoolAnd("", Associativity.Left, BitOr),
    BoolOr("", Associativity.Left, BoolAnd),
    Select("selection", Associativity.Left, BoolOr),
    ;

    // 暂时写法，之后修改为运算符注册表，以后要支持自定义运算符
    val precedence: Int = if (lowerThan == null) 100 else lowerThan.precedence - 1
}

enum class Associativity { Left, Right, Chain, None }

sealed interface SharedNode : Node
