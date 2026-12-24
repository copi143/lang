package lumos.builtin

import lumos.ast.BuiltinTypeSymbol
import lumos.ast.NumArith
import lumos.ast.SemaType

/**
 * 内建类型名录：声明式的单一事实源。
 *
 * 数值族(i/u/f 梯)**按档位生成**——名字/类型/文档都从 宽度×家族 机械构造；
 * 手写只保留两类不可生成的信息:
 * - **决策档**([intDisplayWidths]/[floatDisplayWidths]/[layoutScalarNames]):
 *   补全候选/文档展示/后缀提示的枚举域与布局开放域——任意宽度梯子
 *   (i2..u65536)无法全枚举,固定档只是展示与策略的落点;
 * - **语义域与非数值族**(usize/isize/bool/char/string/unit/never):
 *   名字与语义不进数值模板。
 *
 * 消费方(全部派生，不再各自维护清单):
 * - [resolveType][lumos.sema.Check.resolveType] 的类型名解析(含数值后缀 'i64 的映射);
 * - Check 的符号表(typeSymbols/LSP 悬停/补全/语义高亮);
 * - registerDecls 的同名重复检查(内建名不可被用户类型遮蔽——旧实现里
 *   `struct i32` 合法但被静默遮蔽，现在统一按重复报错);
 * - Layout 的第一版标量白名单、Completion 的类型候选。
 *
 * Result 是唯一带类型参数的内建，解析仍走 resolveType 的专用分支(按实参构造 Or)。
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

    // ---------------------------------------------------------------- 数值梯

    /** 整数类型位宽域:i/u 为 [2,65536],浮点为 [floatDisplayWidths]。 */
    const val MAX_INT_WIDTH: Int = 65536

    /** 整数固定档:补全候选/文档展示域(全梯经 [byName] 按名可达,无需枚举)。 */
    private val intDisplayWidths = listOf(8, 16, 32, 64, 128)

    /** 浮点固定档 = LLVM 原生浮点集(half/f32/f64/fp128);f80(x86_fp80)平台相关不入梯。 */
    private val floatDisplayWidths = listOf(16, 32, 64, 128)

    /** 布局层第一版开放的标量域(名字级决策;i128/u128/f16/f32 不开——与旧逐条名单一致)。 */
    private val layoutScalarNames = setOf(
        "i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64", "f64", "bool", "tribool", "char", "usize", "isize",
    )

    private fun signed(w: Int) = SemaType.Bits(w, bitwise = true, shift = true, arith = NumArith.Signed)
    private fun unsigned(w: Int) = SemaType.Bits(w, bitwise = true, shift = true, arith = NumArith.Unsigned)
    private fun flo(w: Int) = SemaType.Bits(w, bitwise = false, shift = false, arith = NumArith.Float)

    private fun intDecl(w: Int, arith: NumArith): Decl {
        val name = (if (arith == NumArith.Unsigned) "u" else "i") + w
        val signedness = if (arith == NumArith.Unsigned) "无符号" else "有符号"
        return Decl(name, if (arith == NumArith.Unsigned) unsigned(w) else signed(w),
            "$w 位${signedness}整数", layoutScalar = name in layoutScalarNames)
    }

    private fun floatDecl(w: Int): Decl =
        Decl("f$w", flo(w), "$w 位浮点(IEEE 754)", layoutScalar = "f$w" in layoutScalarNames)

    /** 名字 → Decl(树/预导入派生回查;含 semanticDomain 等元数据)。 */
    val decls: Map<String, Decl> by lazy { all.associateBy { it.name } }

    val all: List<Decl> = buildList {
        // 数值固定档(生成):i 梯 → u 梯 → f 梯。
        for (w in intDisplayWidths) add(intDecl(w, NumArith.Signed))
        for (w in intDisplayWidths) add(intDecl(w, NumArith.Unsigned))
        for (w in floatDisplayWidths) add(floatDecl(w))
        // —— 编译期整数(语义域：不参与定宽布局、字面量后缀或运行时 ABI) ——
        add(Decl("int", SemaType.INT, "任意精度编译期整数(符号性未定)", semanticDomain = true))
        add(Decl("sint", SemaType.SINT, "任意精度有符号编译期整数", semanticDomain = true))
        add(Decl("uint", SemaType.UINT, "任意精度非负编译期整数", semanticDomain = true))
        // —— 语义域与非数值族(手写:名字/语义不进数值模板) ——
        add(Decl("bool", SemaType.Bool, "命题类型(逻辑与判等,无数值语义)", layoutScalar = true))
        add(Decl("tribool", SemaType.Tribool, "三值逻辑类型(true/false/unknown)", layoutScalar = true))
        add(Decl("char", SemaType.Char, "Unicode 标量值", layoutScalar = true))
        add(Decl("string", SemaType.Str, "UTF-8 文本(引用计数对象;字面量静态后备零分配)"))
        add(Decl("usize", SemaType.USIZE, "机器字宽无符号整数(对象大小/长度/字节计数)", layoutScalar = true, semanticDomain = true))
        add(Decl("isize", SemaType.ISIZE, "机器字宽有符号整数(指针偏移/索引差值)", layoutScalar = true, semanticDomain = true))
        add(Decl("unit", SemaType.Unit, "单值类型(⊤):唯一值 ();0 元组,零大小"))
        add(Decl("never", SemaType.Never, "空类型(⊥):无值;发散路径(return/fail/break/continue/leave)定型为它"))
    }

    private val fixed: Map<String, SemaType> = all.associate { it.name to it.sema }

    /**
     * 名字 → 类型。固定家族查表;**任意宽度整数按名生成**(i2..u65536,
     * N 不许前导零)——所有宽度平等(LLVM 任意位宽原生支持),
     * 打印(>64 位按需生成 __print_bits{N})下沉给后端。
     * i1 不开放(1 位是 bool 的命题域)。浮点按 LLVM 原生集生成。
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

    /** iN/uN(N∈[2,65536],无前导零)与 fN(N∈{16,32,64,128})的名字解析;i1 拒绝(bool 域)。 */
    fun parseWidth(name: String): Pair<Int, NumArith>? {
        val m = Regex("^([iuf])([1-9][0-9]*)$").matchEntire(name) ?: return null
        val (k, digits) = m.destructured
        val w = digits.toIntOrNull() ?: return null
        if (w > MAX_INT_WIDTH) return null
        return when (k) {
            "i" -> if (w < 2) null else w to NumArith.Signed
            "u" -> if (w < 2) null else w to NumArith.Unsigned
            else -> if (w in floatDisplayWidths) w to NumArith.Float else null
        }
    }

    /** 符号表条目(LSP 悬停/高亮;declSpan 为 none,跳转定义按无位置处理)。 */
    fun symbols(): Map<String, BuiltinTypeSymbol> = all.associate { it.name to BuiltinTypeSymbol(it.name, it.sema, it.doc) }

    /** 布局层第一版标量白名单(派生;与旧硬编码名单逐一对应)。 */
    val layoutScalars: Set<String> = all.filter { it.layoutScalar }.map { it.name }.toSet()

    /** 数值类型名(字面量后缀域:'i64 即类型 i64;固定档全集,任意宽度经 [byName] 同样可作后缀)。 */
    val numericNames: List<String> = all.filter { it.sema is SemaType.Bits }.map { it.name }
}
