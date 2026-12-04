package lumos.ast

/**
 * 类型语法(TypeAst 族):解析树上的类型位置节点,Check 经 resolveType 映射为 SemaType。
 */

import lumos.shared.diag.Span

sealed interface TypeAst : SharedNode

/** 全局根路径类型(::lib.ns.f):段列表,Check 按清单语境解析到依赖模块。 */
data class GlobalPathType(val segments: List<String>, override val span: Span) : TypeAst

/** 内建根路径类型(%%types.num.i32):树路径,Check 解析到编译器内嵌名录。 */
data class BuiltinPathType(val segments: List<String>, override val span: Span) : TypeAst

/** 具名类型(用户类型/内建软关键字)。 */
data class NamedType(
    val name: String,
    val args: List<TypeAst> = emptyList(),
    override val span: Span,
) : TypeAst

data class PtrType(val inner: TypeAst, override val span: Span) : TypeAst

/** 身份盒类型 mut[T]。 */
data class MutType(val inner: TypeAst, override val span: Span) : TypeAst

/** 元组类型字段:label 为 null 表示匿名位置,非 null 表示命名字段。 */
data class TupleTypeField(val label: String?, val type: TypeAst)

/** 元组类型 (T1, T2, ...) / (x: T1, y: T2, ...):匿名位置 struct 的糖(arity >= 2)。 */
data class TupleType(
    val fields: List<TupleTypeField>,
    override val span: Span,
) : TypeAst

/** 位置类型列表(向后兼容,匿名元组用)。 */
internal fun TupleType.args(): List<TypeAst> = fields.map { it.type }

/** 字段列表(label + 类型)。 */
internal fun TupleType.fieldList(): List<TupleTypeField> = fields

data class SliceType(val inner: TypeAst, override val span: Span) : TypeAst

data class ArrayType(val size: String, val inner: TypeAst, override val span: Span) : TypeAst {
    /** Check 注入:动态界 `[[N]T]` 捕获的局部绑定符号(仅 bitcast 构造位;Desugar 据此产出 CoreNameExpr)。 */
    var dynBoundSymbol: Symbol? = null
}

data class AddrType(val inner: TypeAst, override val span: Span) : TypeAst

data class OrType(val ok: TypeAst, val err: TypeAst, override val span: Span) : TypeAst

data class ParenType(val inner: TypeAst, override val span: Span) : TypeAst

data class FunType(val params: List<TypeAst>, val ret: TypeAst?, override val span: Span) : TypeAst

data class ActType(val params: List<TypeAst>, val ret: TypeAst?, override val span: Span) : TypeAst
