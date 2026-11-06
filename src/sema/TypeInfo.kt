package lumos.sema

import lumos.ast.*
import lumos.ast.standard.GroupExpr
import lumos.ast.standard.NameExpr

internal val scalarTypeNames = setOf("i32", "i64", "u8", "f64", "bool", "char", "name")

/** 数组第一版允许的元素类型检查：任意数值(Bits)与 bool/char;name 是静态指针、string/struct 是对象，均不在内。 */
internal fun isArrayElemScalar(ty: SemaType): Boolean =
    ty is SemaType.Bits || ty == SemaType.Bool || ty == SemaType.Char

/** 数组允许的元素类型:数值标量/bool/char,或对象(string/嵌套数组/struct/variant/闭包)。 */
internal fun isArrayElemAllowed(ty: SemaType): Boolean =
    isArrayElemScalar(ty) || ty == SemaType.Str || ty is SemaType.Array ||
        ty is SemaType.Struct || ty is SemaType.Variant || ty is SemaType.Fun

internal fun isObjAst(ast: TypeAst?, marks: Set<String>): Boolean = when (ast) {
    null -> false
    is ParenType -> isObjAst(ast.inner, marks)
    is OrType -> false
    is SliceType -> true
    is NamedType -> ast.name != "Result" && (ast.name == "string" || (ast.name !in scalarTypeNames && ast.name !in marks))
    is FunType, is ActType -> true
    is PtrType, is ArrayType, is AddrType -> false
}

internal fun isObjType(ty: SemaType): Boolean =
    ty is SemaType.Struct || ty is SemaType.Variant || ty is SemaType.Fun || ty is SemaType.Array || ty == SemaType.Str

internal fun unwrapTypeAst(ast: TypeAst?): TypeAst? = when (ast) {
    is ParenType -> unwrapTypeAst(ast.inner)
    else -> ast
}

internal fun unwrapName(e: Expr): NameExpr? = when (e) {
    is GroupExpr -> unwrapName(e.inner)
    is NameExpr -> e
    else -> null
}

internal fun resultParts(ast: TypeAst?): Pair<TypeAst, TypeAst>? = when (val t = unwrapTypeAst(ast)) {
    is OrType -> t.ok to t.err
    is NamedType -> if (t.name == "Result" && t.args.size == 2) t.args[0] to t.args[1] else null
    else -> null
}

/** SemaType 版的 Result 拆解（与 resultParts 同语义，供 Core 消费）。 */
internal fun resultPartsSema(ty: SemaType?): Pair<SemaType, SemaType>? = when (ty) {
    is SemaType.Or -> ty.ok to ty.err
    else -> null
}

/** SemaType 版的对象类型判定（与 isObjAst 同语义）。 */
internal fun isObjSema(ty: SemaType): Boolean =
    ty is SemaType.Struct || ty is SemaType.Variant || ty is SemaType.Fun || ty is SemaType.Array ||
            ty == SemaType.Str
