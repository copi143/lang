package lumos.ast

/**
 * 语义类型(SemaType 族):Check 之后的类型表示,Core 与后端只消费这一层。
 */

import java.math.BigInteger

sealed interface SemaType {
    /**
     * N 位二进制数据 + 运算能力集（源码书写 i32/u8/f64… 在 resolveType 处映射为 Bits，
     * Core 与以下层只见能力，不再按类型名匹配运算规则）。
     *
     * 能力组合全部合法——不一定有对应的源码书写形态，是为将来数值类型
     * （仅按位的 flags、仅判等类型等）预留的表示接口；书写侧的宽度白名单
     * 与 arith 组合在 resolveType 校验（整数 {8,16,32,64}，浮点 {32,64}）。
     */
    data class Bits(
        val width: Int,
        /** 按位二进制运算（& | ^ ~）。 */
        val bitwise: Boolean,
        /** 移位运算（<< >>，LLVM 语义：同宽操作数，移位量超界 poison）。 */
        val shift: Boolean,
        /** 算术及数值比较；==/!= 不属于此（任何类型永远可判等，浮点走 oeq）。 */
        val arith: NumArith,
    ) : SemaType

    /** 伪类型符号性:未定(无后缀,可吸附任意具体符号)/ 显有符号('i)/ 显无符号('u)。 */
    enum class PseudoSign { Undecided, Signed, Unsigned }

    /**
     * 编译期整型伪类型(占位):无后缀(未定)或 'i/'u(显式符号)整数字面量的
     * 延迟物化形态——值已知,宽度待定;接触具体类型时凝固(显式符号不可跨界:
     * 'i 不进无符号、'u 不进有符号),无约束时按值域梯子凝固(未定/有符号走
     * i32→i64,无符号走 u32→u64)。仅存在于 Check 层,Core/Low 永远见不到。
     */
    data class PseudoInt(
        val value: BigInteger,
        val sign: PseudoSign = PseudoSign.Undecided,
    ) : SemaType {
        val unsigned: Boolean get() = sign == PseudoSign.Unsigned

        // 类型同一性只看符号性:值是物化用的伴随数据,不参与类型相等
        // (否则 if/match 分支统一会把 PseudoInt(1) 与 PseudoInt(0) 视为不同类型)。
        override fun equals(other: Any?): Boolean = other is PseudoInt && other.sign == sign
        override fun hashCode(): Int = sign.hashCode() * 31 + PseudoInt::class.hashCode()
    }

    /** 编译期整数：值由 BigInteger 承载，无运行时表示；int/sint/uint 分别对应三种符号约束。 */
    data class PhaseInt(val sign: PseudoSign) : SemaType

    /** 泛型类型参数(泛型体的符号化检查里作为不透明类型流动;单态化时替换)。 */
    data class Var(val name: String) : SemaType

    /** 契约签名里的接收者占位(实现处被具体类型替换;只存在于身份签名,不进用户程序)。 */
    data object Self : SemaType

    /** 擦除体里 T 的定型:对象域统一表示(rt 统一头 + 8 字节引用槽)。 */
    data object AnyObj : SemaType

    data object Bool : SemaType
    /** 三值逻辑类型:true / false / unknown(Kleene 三值逻辑)。 */
    data object Tribool : SemaType
    data object Char : SemaType
    /** 单值类型(⊤):唯一值 ()。0 元组——元组谱系的 arity 0 端;零大小。 */
    data object Unit : SemaType
    /** 空类型(⊥):无值。return/fail/break/continue/leave 等发散路径定型为它;
     *  expect 位与任何期望类型兼容(定型规则,非子类型——类型构造器不协变:
     *  *never 不得隐式变成 *T)。 */
    data object Never : SemaType
    data object Error : SemaType
    /** 禁止使用标记(产出但不可消费)——按循环的发散性分两态:
     *  - [VoidUnit]:循环会正常结束(条件可假或有可到达 break),位置产出
     *    Unit 的禁用版;
     *  - [VoidNever]:条件恒真且体无可到达 break——循环永不完成(never
     *    语义),位置不产出值。
     *  两态的任何使用(绑定/运算/实参/print 等)都经 expr() 主分派点名
     *  (措辞按态区分);expect 位与 Error 同例容忍(门控已点名,不级联)。 */
    data object VoidUnit : SemaType
    data object VoidNever : SemaType

    /**
     * 托管数组（rt type_id 2，RT_BLOB）。size = null 为动态数组 `[T]`;
     * size = n 为定长 `[T, n]`——表示与动态完全同构(rt 对象 + COW 值语义),
     * 长度是编译期不变量:构造位点名校验元素数,len 折叠常量,push 拒绝。
     * dynBound 非空时不是托管数组,而是 `&[T, N]` 指针视图的界来源
     * （只合法于 Ptr 包裹下;见 docs/language-design.md FFI 指针域）。
     */
    data class Array(val elem: SemaType, val size: Int? = null, val dynBound: DynBound? = null) : SemaType

    /** 元组容器 Map[K, V]:值语义 COW 哈希表;读下标返回 V or MapErr。 */
    data class Map(val key: SemaType, val value: SemaType) : SemaType
    data object Str : SemaType
    data class Mark(val name: String) : SemaType
    data class Struct(val name: String) : SemaType
    /** ffi struct:C 布局裸内存值(非托管),按值语义复制;可经隐式视图与同布局普通 struct 互转。 */
    data class FfiStruct(val name: String) : SemaType
    /**
     * 不透明外部类型(`opaque Name = "外部名"`):表示由外部定义,lumos 看不到内部。值是句柄——
     * 只能从外部函数得到,传递即共享,只比同一性(`same`),没有字段,不能构造。
     * 不是对象域的成员:原生后端上是一个指针宽度、不参与引用计数的外来标记(C 那边看到的就是
     * `Name*`),与 `*T` 的表示同路;JVM 后端上是外部名所指类的对象引用。
     */
    data class Opaque(val name: String) : SemaType
    data class Variant(val name: String) : SemaType
    data class Or(val ok: SemaType, val err: SemaType) : SemaType
    /**
     * 有担保的非拥有指针 `&T`：编译器保证非空、对齐。
     * [volatile] 表示 `Volatile[T]`；[atomic] 表示默认 SeqCst 的 `Atomic[T]`。
     * `atomic = true` 时 `volatile` 恒为 true：Atomic 继承实际访问保证并增加原子性。
     */
    data class Ptr(
        val elem: SemaType,
        val volatile: Boolean = false,
        val atomic: Boolean = false,
    ) : SemaType {
        init {
            require(!atomic || volatile) { "Atomic 视图必须同时具有 Volatile 实际访问语义" }
        }
    }

    /** 身份盒 mut[T]:受管理的单槽引用,传递即共享,写入全局可见。 */
    /**
     * 身份盒 mut[T]。local=true = 函数内创建的局部盒(fun/def 域):写入无外部
     * 可见副作用(不逃逸由类型系统拦截——返回/参数/字段的声明类型恒 non-local,
     * local 盒在逃逸通道上类型不匹配);act 创建的盒恒 non-local(共享语义)。
     * local 不参与显示(TypeDisplay 仍为 mut[T]),参与相等(逃逸通道即类型错)。
     */
    data class Mut(val elem: SemaType, val local: Boolean = false) : SemaType
    /** 原始地址 `*T`：FFI 中不一定安全的指针，直接暴露给 C。 */
    data class Addr(val elem: SemaType) : SemaType
    data class Fun(
        val params: List<SemaType>, val ret: SemaType, val color: Color,
        val immediate: Boolean = false,
    ) : SemaType

    companion object {
        val I32 = Bits(32, bitwise = true, shift = true, arith = NumArith.Signed)
        val I64 = Bits(64, bitwise = true, shift = true, arith = NumArith.Signed)
        val U8 = Bits(8, bitwise = true, shift = true, arith = NumArith.Unsigned)
        val F64 = Bits(64, bitwise = false, shift = false, arith = NumArith.Float)
        /** 对象大小/长度(无符号,固定 64 位);len、数组长度、字节大小等语义域。 */
        val USIZE = Bits(64, bitwise = true, shift = true, arith = NumArith.Unsigned)
        /** 指针偏移/索引差值(有符号,固定 64 位);ptr - ptr、负偏移等语义域。 */
        val ISIZE = Bits(64, bitwise = true, shift = true, arith = NumArith.Signed)
        val INT = PhaseInt(PseudoSign.Undecided)
        val SINT = PhaseInt(PseudoSign.Signed)
        val UINT = PhaseInt(PseudoSign.Unsigned)
    }
}

/**
 * `&[T, N]` 视图的动态界来源（构造时捕获、按值冻结;类型永远是静态的,
 * 界是运行期元数据——瘦/胖指针是编译器的实现选择,无稳定 ABI 约束）。
 */
sealed interface DynBound {
    /** 构造位捕获:界是局部绑定(val/var)在构造位点的当前值。 */
    data class Local(val name: String) : DynBound

    /** ffi 签名链接:界与第 index 个参数(名 name)同值;ABI 上是瘦指针加独立长度参数。 */
    data class Ffi(val name: String, val index: Int) : DynBound

    /** view(xs, n) 物化:界是构造位实参 n 的求值值(array-semantics.md 的逻辑→物理通道)。 */
    object View : DynBound
}

/**
 * 胖视图通道的数组元素:Ptr/Addr 直接包裹的 Array(动态界通道专用)。
 * `&[T, n]` 是有担保视图极,`*[T, n]` 是程序员管理地址极——同一胖表示,
 * 互转 bitcast 是语义升降级(见 docs/language-design.md 承诺光谱)。
 */
val SemaType.viewArray: SemaType.Array?
    get() = when (this) {
        is SemaType.Ptr -> elem as? SemaType.Array
        is SemaType.Addr -> elem as? SemaType.Array
        else -> null
    }

/** 数值运算能力类别；None 为"仅按位/仅移位/仅判等"的将来类型预留。 */
enum class NumArith { None, Signed, Unsigned, Float }

/** 数值类型（Bits;arith 能力可为 None——仅按位类型也属于数值域）。 */
val SemaType.isNumeric: Boolean get() = this is SemaType.Bits

/** 阶段整数只存在于编译期求值域，不提供运行时数值表示。 */
val SemaType.isPhaseInt: Boolean get() = this is SemaType.PhaseInt

/** 防御性泄漏扫描：复合类型中的阶段整数同样没有运行时表示。 */
val SemaType.containsPhaseInt: Boolean
    get() = when (this) {
        is SemaType.PhaseInt -> true
        is SemaType.Array -> elem.containsPhaseInt
        is SemaType.Map -> key.containsPhaseInt || value.containsPhaseInt
        is SemaType.Or -> ok.containsPhaseInt || err.containsPhaseInt
        is SemaType.Ptr -> elem.containsPhaseInt
        is SemaType.Addr -> elem.containsPhaseInt
        is SemaType.Mut -> elem.containsPhaseInt
        is SemaType.Fun -> ret.containsPhaseInt || params.any { it.containsPhaseInt }
        else -> false
    }

/** 签名直接携带阶段类型的 def 是编译期专用函数；容器/函数类型嵌套形态由 Check 另行拒绝。 */
val SemaType.Fun.isPhaseOnly: Boolean
    get() = color == Color.Def && (ret is SemaType.PhaseInt || params.any { it is SemaType.PhaseInt })

/** 无符号整数（扩展/舍入/比较/除法选零扩展一侧）；char 是标量值，按非负处理。 */
val SemaType.isUnsignedInt: Boolean get() = (this as? SemaType.Bits)?.arith == NumArith.Unsigned || this == SemaType.Char

val SemaType.signedness: Signedness get() = if (this.isUnsignedInt) Signedness.Unsigned else Signedness.Signed

/** 数值比较的提升对齐(返回比较应使用的公共类型;不可提升返回 null)。 */
fun promoteCompare(a: SemaType, b: SemaType): SemaType? {
    if (a == b && a.isNumeric) return a
    if (a == SemaType.Char && b == SemaType.Char) return a
    fun norm(t: SemaType) = if (t == SemaType.Char) SemaType.I32 else t
    val a2 = norm(a)
    val b2 = norm(b)
    if (!a2.isNumeric || !b2.isNumeric) return null
    val ab = a2 as SemaType.Bits
    val bb = b2 as SemaType.Bits
    // 浮点与整数互不提升（现状：跨域比较要求先显式 cast）。
    if (ab.arith == NumArith.Float || bb.arith == NumArith.Float) return null
    // 宽者优先;同宽混合符号时对齐到有符号一侧（零扩展后的无符号值在带符号域安全）。
    return when {
        ab.width > bb.width -> a2
        ab.width < bb.width -> b2
        ab.arith == NumArith.Signed -> a2
        else -> b2
    }
}
