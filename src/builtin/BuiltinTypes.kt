package lumos.builtin

import lumos.ast.BuiltinTypeSymbol
import lumos.ast.NumArith
import lumos.ast.SemaType

/**
 * 内建类型名录：声明式的单一事实源。
 *
 * 消费方(全部派生，不再各自维护清单):
 * - [resolveType][lumos.sema.Check.resolveType] 的类型名解析(含数值后缀 'i64 的映射);
 * - Check 的符号表(typeSymbols/LSP 悬停/补全/语义高亮);
 * - registerDecls 的同名重复检查(内建名不可被用户类型遮蔽——旧实现里
 *   `struct i32` 合法但被静默遮蔽，现在统一按重复报错);
 * - Layout 的第一版标量白名单、Completion 的类型候选。
 *
 * 新增内建类型只改这一处。Result 是唯一带类型参数的内建，解析仍走
 * resolveType 的专用分支(按实参构造 Or)。
 */
object BuiltinTypes {
    class Decl(
        val name: String,
        val sema: SemaType,
        val doc: String,
        /** 布局层第一版开放的标量域(flat 字段/表列白名单);非全量内建开放。 */
        val layoutScalar: Boolean = false,
        /** 不参与 i/uNN 数值预导入派生(语义域类型:usize/isize 不与数值梯子同位)。 */
        val semanticDomain: Boolean = false,
    )

    private fun i(width: Int) = SemaType.Bits(width, bitwise = true, shift = true, arith = NumArith.Signed)
    private fun u(width: Int) = SemaType.Bits(width, bitwise = true, shift = true, arith = NumArith.Unsigned)
    private fun f(width: Int) = SemaType.Bits(width, bitwise = false, shift = false, arith = NumArith.Float)

    /** 名字 → Decl(树/预导入派生回查;含 semanticDomain 等元数据)。 */
    val decls: Map<String, Decl> by lazy { all.associateBy { it.name } }

    val all: List<Decl> = listOf(
        Decl("i8", i(8), "8 位有符号整数", layoutScalar = true),
        Decl("i16", i(16), "16 位有符号整数", layoutScalar = true),
        Decl("i32", i(32), "32 位有符号整数", layoutScalar = true),
        Decl("i64", i(64), "64 位有符号整数", layoutScalar = true),
        Decl("i128", i(128), "128 位有符号整数", layoutScalar = true),
        Decl("u8", u(8), "8 位无符号整数", layoutScalar = true),
        Decl("u16", u(16), "16 位无符号整数", layoutScalar = true),
        Decl("u32", u(32), "32 位无符号整数", layoutScalar = true),
        Decl("u64", u(64), "64 位无符号整数", layoutScalar = true),
        Decl("u128", u(128), "128 位无符号整数", layoutScalar = true),
        Decl("f32", f(32), "32 位浮点(IEEE 754)"),
        Decl("f64", f(64), "64 位浮点(IEEE 754)", layoutScalar = true),
        Decl("bool", SemaType.Bool, "命题类型(逻辑与判等,无数值语义)", layoutScalar = true),
        Decl("char", SemaType.Char, "Unicode 标量值", layoutScalar = true),
        Decl("string", SemaType.Str, "UTF-8 文本(引用计数对象;字面量静态后备零分配)"),
        Decl("usize", SemaType.USIZE, "机器字宽无符号整数(对象大小/长度/字节计数)", layoutScalar = true, semanticDomain = true),
        Decl("isize", SemaType.ISIZE, "机器字宽有符号整数(指针偏移/索引差值)", layoutScalar = true, semanticDomain = true),
        Decl("unit", SemaType.Unit, "单值类型(⊤):唯一值 ();0 元组,零大小"),
        Decl("never", SemaType.Never, "空类型(⊥):无值;发散路径(return/fail/break/continue/leave)定型为它"),
    )

    private val fixed: Map<String, SemaType> = all.associate { it.name to it.sema }

    /**
     * 名字 → 类型。固定家族查表;**任意宽度整数按名生成**(i2..u65536,
     * N 不许前导零)——所有宽度平等(LLVM 任意位宽原生支持),
     * 打印(>64 位按需生成 __print_bits{N})下沉给后端。
     * i1 不开放(1 位是 bool 的命题域)。浮点仍限 {32,64}。
     *
     * 注意：`keys`/`entries` 只枚举固定名录；动态宽度名（i72 等）只能经
     * [get]/[containsKey] 查询。需要枚举全集的地方（树/预导入）应使用 [all]。
     */
    val byName: Map<String, SemaType> = object : AbstractMap<String, SemaType>() {
        override val entries: Set<Map.Entry<String, SemaType>> = fixed.entries
        override fun containsKey(key: String): Boolean = fixed.containsKey(key) || parseWidth(key) != null
        override fun get(key: String): SemaType? =
            fixed[key] ?: parseWidth(key)?.let { (w, arith) ->
                SemaType.Bits(w, bitwise = arith != NumArith.Float, shift = arith != NumArith.Float, arith = arith)
            }
    }

    /** 数值类型位宽域:i/u 为 [2,65536],浮点为 {32,64}。 */
    const val MAX_INT_WIDTH: Int = 65536

    /** iN/uN(N∈[2,65536],无前导零)的名字解析;i1 拒绝(bool 域)。 */
    fun parseWidth(name: String): Pair<Int, NumArith>? {
        val m = Regex("^([iuf])([1-9][0-9]*)$").matchEntire(name) ?: return null
        val (k, digits) = m.destructured
        val w = digits.toIntOrNull() ?: return null
        if (w > MAX_INT_WIDTH) return null
        return when (k) {
            "i" -> if (w < 2) null else w to NumArith.Signed
            "u" -> if (w < 2) null else w to NumArith.Unsigned
            else -> if (w == 32 || w == 64) w to NumArith.Float else null
        }
    }

    /** 符号表条目(LSP 悬停/高亮;declSpan 为 none,跳转定义按无位置处理)。 */
    fun symbols(): Map<String, BuiltinTypeSymbol> = all.associate { it.name to BuiltinTypeSymbol(it.name, it.sema, it.doc) }

    /** 布局层第一版标量白名单(派生；与旧硬编码名单逐一对应)。 */
    val layoutScalars: Set<String> = all.filter { it.layoutScalar }.map { it.name }.toSet()

    /** 数值类型名(字面量后缀域:'i64 即类型 i64)。 */
    val numericNames: List<String> = all.filter { it.sema is SemaType.Bits }.map { it.name }
}
