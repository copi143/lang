package lumos.sema

import lumos.ast.BuiltinTypeSymbol
import lumos.ast.NumArith
import lumos.ast.SemaType

/**
 * 内建类型名录:声明式的单一事实源。
 *
 * 消费方(全部派生,不再各自维护清单):
 * - [resolveType][lumos.sema.Check.resolveType] 的类型名解析(含数值后缀 'i64 的映射);
 * - Check 的符号表(typeSymbols/LSP 悬停/补全/语义高亮);
 * - registerDecls 的同名重复检查(内建名不可被用户类型遮蔽——旧实现里
 *   `struct i32` 合法但被静默遮蔽,现在统一按重复报错);
 * - Layout 的第一版标量白名单、Completion 的类型候选。
 *
 * 新增内建类型只改这一处。Result 是唯一带类型参数的内建,解析仍走
 * resolveType 的专用分支(按实参构造 Or)。
 */
object BuiltinTypes {
    class Decl(
        val name: String,
        val sema: SemaType,
        val doc: String,
        /** 布局层第一版开放的标量域(flat 字段/表列白名单);非全量内建开放。 */
        val layoutScalar: Boolean = false,
    )

    private fun i(width: Int) = SemaType.Bits(width, bitwise = true, shift = true, arith = NumArith.Signed)
    private fun u(width: Int) = SemaType.Bits(width, bitwise = true, shift = true, arith = NumArith.Unsigned)
    private fun f(width: Int) = SemaType.Bits(width, bitwise = false, shift = false, arith = NumArith.Float)

    val all: List<Decl> = listOf(
        Decl("i8", i(8), "8 位有符号整数"),
        Decl("i16", i(16), "16 位有符号整数"),
        Decl("i32", i(32), "32 位有符号整数", layoutScalar = true),
        Decl("i64", i(64), "64 位有符号整数", layoutScalar = true),
        Decl("i128", i(128), "128 位有符号整数"),
        Decl("u8", u(8), "8 位无符号整数", layoutScalar = true),
        Decl("u16", u(16), "16 位无符号整数"),
        Decl("u32", u(32), "32 位无符号整数"),
        Decl("u64", u(64), "64 位无符号整数"),
        Decl("u128", u(128), "128 位无符号整数"),
        Decl("f32", f(32), "32 位浮点(IEEE 754)"),
        Decl("f64", f(64), "64 位浮点(IEEE 754)", layoutScalar = true),
        Decl("bool", SemaType.Bool, "命题类型(逻辑与判等,无数值语义)", layoutScalar = true),
        Decl("char", SemaType.Char, "Unicode 标量值", layoutScalar = true),
        Decl("name", SemaType.Name, "静态名称(NUL 结尾只读字节)", layoutScalar = true),
        Decl("string", SemaType.Str, "UTF-8 文本(引用计数对象)"),
        Decl("Unit", SemaType.Unit, "无值"),
    )

    val byName: Map<String, SemaType> = all.associate { it.name to it.sema }

    /** 符号表条目(LSP 悬停/高亮;declSpan 为 none,跳转定义按无位置处理)。 */
    fun symbols(): Map<String, BuiltinTypeSymbol> = all.associate { it.name to BuiltinTypeSymbol(it.name, it.sema, it.doc) }

    /** 布局层第一版标量白名单(派生;与旧硬编码名单逐一对应)。 */
    val layoutScalars: Set<String> = all.filter { it.layoutScalar }.map { it.name }.toSet()

    /** 数值类型名(字面量后缀域:'i64 即类型 i64)。 */
    val numericNames: List<String> = all.filter { it.sema is SemaType.Bits }.map { it.name }
}
