// 类型语法(TypeAst 族):解析树上的类型位置节点,Check 经 resolveType 映射为 SemaType。
package lumos.ast

import lumos.diag.Span

sealed interface TypeAst : SharedNode

data class NamedType(val name: String, val args: List<TypeAst> = emptyList(), override val span: Span) : TypeAst

data class PtrType(val inner: TypeAst, override val span: Span) : TypeAst

data class SliceType(val inner: TypeAst, override val span: Span) : TypeAst

data class ArrayType(val size: String, val inner: TypeAst, override val span: Span) : TypeAst

data class AddrType(val inner: TypeAst, override val span: Span) : TypeAst

data class OrType(val ok: TypeAst, val err: TypeAst, override val span: Span) : TypeAst

data class ParenType(val inner: TypeAst, override val span: Span) : TypeAst

data class FunType(val params: List<TypeAst>, val ret: TypeAst?, override val span: Span) : TypeAst

data class ActType(val params: List<TypeAst>, val ret: TypeAst?, override val span: Span) : TypeAst
