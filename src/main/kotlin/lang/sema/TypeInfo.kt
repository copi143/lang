package lang.sema

import lang.ast.*

internal val scalarTypeNames = setOf("i32", "i64", "u8", "f64", "bool", "char")

internal fun isObjAst(ast: TypeAst?, marks: Set<String>): Boolean = when (ast) {
    null -> false
    is ParenType -> isObjAst(ast.inner, marks)
    is OrType -> false
    is SliceType -> true
    is BuiltinType -> ast.name == "string"
    is NamedType -> ast.name == "string" || (ast.name !in scalarTypeNames && ast.name !in marks)
    is PtrType, is ArrayType, is AddrType -> false
}

internal fun isObjType(ty: SemaType): Boolean =
    ty is SemaType.Struct || ty is SemaType.Enum || ty == SemaType.ArrayI32 || ty == SemaType.Str

internal fun unwrapTypeAst(ast: TypeAst?): TypeAst? = when (ast) {
    is ParenType -> unwrapTypeAst(ast.inner)
    else -> ast
}

internal fun unwrapName(e: Expr): NameExpr? = ((e as? GroupExpr)?.inner ?: e) as? NameExpr
