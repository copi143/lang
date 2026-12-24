package lumos.sema

import lumos.builtin.BuiltinTypes
import lumos.ast.ParenType
import lumos.ast.SemaType
import lumos.ast.TypeAst

/** 布局层第一版标量白名单(派生自 BuiltinTypes.layoutScalars)。 */
internal val scalarTypeNames: Set<String> = BuiltinTypes.layoutScalars

/** 数组第一版允许的标量元素：任意数值(Bits)与 bool/char;name 是静态指针、string/struct 是对象，均不在内。 */
internal val SemaType.isArrayElemScalar: Boolean
    get() = this is SemaType.Bits || this == SemaType.Bool || this == SemaType.Tribool || this == SemaType.Char

/** 数组允许的元素类型：数值标量/bool/char,或对象(string/嵌套数组/struct/variant/闭包);
 *  Addr 是 8 字节非托管地址,与标量同处理(中断表等地址数组的落点)。 */
internal val SemaType.isArrayElemAllowed: Boolean
    get() = isArrayElemScalar || this == SemaType.Str || this is SemaType.Array ||
        this is SemaType.Struct || this is SemaType.Variant || this is SemaType.Fun ||
        this is SemaType.Addr || this is SemaType.Opaque ||
        // 泛型域：元素是类型参数(符号化期)或擦除后的统一对象域。
        this is SemaType.Var || this == SemaType.AnyObj

/**
 * 对象类型(堆槽、引用计数语义):string/数组/struct/variant/闭包。
 *
 * 不透明外部类型(SemaType.Opaque)**不在内**:它的值是外来句柄,原生后端上是一个指针宽度、
 * 不参与引用计数的标记——进了对象域就会被当成 rt 对象去 retain/release/擦除。允许它出现的位置
 * (数组元素、struct 字段、ffi 签名)各自点名放行。
 *
 * 无程序上下文的粗判定:不含 Mut 身份盒(后端视为 rt 堆对象),flat variant
 * 也算对象(flat 精化由使用方组合,如 core.passes 的 isCoreTrackableType
 * 会额外排除 flat struct)。需要 flat 精化与 Mut 的精确判定用
 * CoreToLow.isObjSema——两者在 flat variant 上结论相反,不可互换。
 */
internal val SemaType.isObjType: Boolean
    get() = this is SemaType.Struct || this is SemaType.Variant || this is SemaType.Fun ||
        this is SemaType.Array || this is SemaType.Map || this == SemaType.Str || this == SemaType.AnyObj

/** 剥掉句法括号层(ParenType),得到承载实际类型的节点。 */
internal val TypeAst?.unwrapped: TypeAst?
    get() = if (this is ParenType) inner.unwrapped else this

/** Result(T or E)的(ok, err)拆解;非 Result 类型返回 null。 */
internal val SemaType?.resultParts: Pair<SemaType, SemaType>?
    get() = (this as? SemaType.Or)?.let { it.ok to it.err }

/** SemaType 树里是否出现指定名字的泛型参数。 */
internal fun containsVarNamed(t: SemaType, name: String): Boolean = when (t) {
    is SemaType.Var -> t.name == name
    is SemaType.Array -> containsVarNamed(t.elem, name)
    is SemaType.Or -> containsVarNamed(t.ok, name) || containsVarNamed(t.err, name)
    is SemaType.Fun -> t.params.any { containsVarNamed(it, name) } || containsVarNamed(t.ret, name)
    is SemaType.Ptr -> containsVarNamed(t.elem, name)
    is SemaType.Addr -> containsVarNamed(t.elem, name)
    else -> false
}
