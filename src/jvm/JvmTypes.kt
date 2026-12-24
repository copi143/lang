package lumos.jvm

import lumos.ast.Color
import lumos.ast.isUnsignedInt
import lumos.ast.NumArith
import lumos.ast.OpaqueDecl
import lumos.ast.SemaType
import lumos.ast.core.CoreProgram
import lumos.ast.sourceName

/** 后端遇到 JVM 表示不了的东西时抛出：由编译入口转成「未实现」诊断。 */
class JvmUnsupported(message: String) : RuntimeException(message, null, false, false)

/**
 * 不透明类型在 JVM 上没有绑定（声明没给外部名）：这是声明上的问题而不是后端的能力边界，
 * 带着声明节点抛出，编译入口按声明的位置转成诊断。
 */
class JvmUnboundOpaque(val decl: OpaqueDecl) : RuntimeException(null, null, false, false) {
    val text: String
        get() = "不透明类型 `${decl.name.sourceName()}` 没有 JVM 绑定:声明时用 " +
            "`opaque ${decl.name.sourceName()} = \"包.类\"` 给出外部名"
}

/**
 * JVM 类的内名分配：同一类里按 key 去重、按形态加前缀；名字里的非法字符换成 `_`
 * （Core 名字带 `$`、`.`、泛型实例后缀等）。
 */
class ClassNames {
    private val byKey = HashMap<String, String>()
    private val used = HashSet<String>()

    fun assign(key: String, prefix: String): String = byKey.getOrPut(key) {
        var base = "$prefix${sanitize(key)}"
        var name = base
        var n = 2
        while (!used.add(name)) {
            name = base + "_" + n++
        }
        name
    }

    fun lookup(key: String): String? = byKey[key]

    companion object {
        fun sanitize(s: String): String {
            val sb = StringBuilder(s.length)
            for (c in s) {
                if (c == '_' || c.isLetterOrDigit() && c.code < 128) sb.append(c) else sb.append('_')
            }
            return if (sb.isEmpty()) "_" else sb.toString()
        }
    }
}

// 运行时类与常用类型的内名 / 描述符(后端各文件共用)。
const val BIG = "Ljava/math/BigInteger;"
const val BIG_CLASS = "java/math/BigInteger"
const val RES = "Llumos/jvm/rt/Res;"
const val RES_CLASS = "lumos/jvm/rt/Res"
const val MUT = "Llumos/jvm/rt/Mut;"
const val MUT_CLASS = "lumos/jvm/rt/Mut"
const val MAP = "Ljava/util/LinkedHashMap;"
const val MAP_CLASS = "java/util/LinkedHashMap"
const val OBJECT_CLASS = "java/lang/Object"
const val OBJ = "Ljava/lang/Object;"
const val OBJ_ARRAY = "[Ljava/lang/Object;"
const val STRING = "Ljava/lang/String;"
const val EXIT = "Llumos/jvm/rt/Exit;"
const val EXIT_CLASS = "lumos/jvm/rt/Exit"
const val RT = "lumos/jvm/rt/Rt"
const val PROGRAM_CLASS = "Lm/Program"
const val EQ = "lumos/jvm/rt/LmEq"

/**
 * 写回参数:`rw`(inout)与 `var` 前缀的形参在运行时同律——调用方传单元素数组,被调方成功出口写回、
 * 失败出口丢弃(见 docs/result.md「运行时与回滚」)。
 */
fun lumos.ast.core.CoreParam.writesBack(): Boolean =
    kind == lumos.ast.BindKind.Inout || kind == lumos.ast.BindKind.Var

/** 函数接口签名与数组元素保持原样的基本形态(其余一律擦成 Object)。 */
private val PRIMITIVES = hashSetOf("I", "J", "F", "D")

/** lumos 类型 → JVM 表示（栈、字段、参数、返回共用的描述符）。 */
class JvmTypes(val program: CoreProgram, val units: JvmUnits = JvmUnits(emptyMap())) {
    val names = ClassNames()

    fun kind(t: SemaType): K = kindOf(desc(t))

    fun desc(t: SemaType): String = when (t) {
        is SemaType.Bits -> when (t.arith) {
            NumArith.Float -> if (t.width <= 32) "F" else "D"
            else -> when {
                t.width <= 32 -> "I"
                t.width <= 64 -> "J"
                else -> BIG
            }
        }
        is SemaType.Bool, is SemaType.Tribool, is SemaType.Char, is SemaType.Unit, is SemaType.Never, is SemaType.VoidNever -> "I"
        is SemaType.Str -> STRING
        // 对象域的数组一律是 Object[]:泛型的对象域代码是共享的擦除版本(如 singleton$Obj 给所有
        // 对象类型用),它建出来的数组不知道具体元素类型——与原生「对象元素槽统一是 Obj*」对齐。
        // 读元素时按这一处的 Core 类型转回去(见 BodyGen.unerase);基本类型元素仍是专门的基本数组。
        is SemaType.Array -> desc(t.elem).let { if (it in PRIMITIVES) Asm.arrayDesc(it) else OBJ_ARRAY }
        is SemaType.Map -> MAP
        is SemaType.Struct -> structRef(t.name)
        // 不透明外部类型:值就是外部名所指类的对象引用;不为它生成任何类。
        is SemaType.Opaque -> "L${opaqueInternal(t.name)};"
        is SemaType.FfiStruct -> throw JvmUnsupported("ffi struct `${t.name}`（C 布局的非托管值）")
        is SemaType.Variant -> if (isFlatVariant(t.name)) "I" else variantRef(t.name)
        is SemaType.Or -> RES
        is SemaType.Mut -> MUT
        is SemaType.Fun -> names.assign(funSignature(t), "lumos/jvm/rt/Fn$").let { "L$it;" }
        is SemaType.AnyObj -> OBJ
        is SemaType.Mark -> "I"
        is SemaType.Ptr -> throw JvmUnsupported("指针类型 `&T` / `Volatile[T]` / `Atomic[T]`")
        is SemaType.Addr -> throw JvmUnsupported("地址类型 `*T`")
        else -> throw JvmUnsupported("类型 $t")
    }

    /** 返回位的描述符：Unit 与无返回类型都是 void。 */
    fun retDesc(t: SemaType?): String =
        if (t == null || t is SemaType.Unit || t is SemaType.VoidNever || t is SemaType.Mark) "V" else desc(t)

    fun isFlatVariant(name: String): Boolean = name in program.flatVariants

    fun isPrimitive(desc: String): Boolean = desc in PRIMITIVES

    fun isFloat(t: SemaType): Boolean = t is SemaType.Bits && t.arith == NumArith.Float

    fun isInt(t: SemaType): Boolean = t is SemaType.Bits && t.arith != NumArith.Float

    fun width(t: SemaType): Int? = (t as? SemaType.Bits)?.width

    fun unsigned(t: SemaType): Boolean = t.isUnsignedInt

    fun structRef(name: String): String = "L${structInternal(name)};"

    /** struct 的类名:按声明所在文件的单元取前缀(默认 `Lm/S_`,写了 @jvmPackage 的文件在自己的包里)。 */
    fun structInternal(name: String): String = names.assign("s:$name", units.ofName(name).prefix + "S_")

    fun variantRef(name: String): String = "L${variantInternal(name)};"

    /** 外部名「包.类」→ JVM 内名「包/类」(形态已由 Check 核对;嵌套类的类名段可含 `$`)。 */
    internal fun opaqueInternal(name: String): String = opaques.getOrPut(name) {
        val decl = program.decls.filterIsInstance<OpaqueDecl>().firstOrNull { it.name == name }
        val extern = decl?.externName ?: throw JvmUnboundOpaque(
            decl ?: throw JvmUnsupported("不透明类型 `${name.sourceName()}` 没有声明(到达即 bug)"),
        )
        val pkg = extern.substringBeforeLast('.', "").replace('.', '/')
        val simple = extern.substringAfterLast('.')
        if (pkg.isEmpty()) simple else "$pkg/$simple"
    }

    /** 不透明外部类型的外部名缓存(内名按 Core 名字去重)。 */
    private val opaques = HashMap<String, String>()

    fun variantInternal(name: String): String = names.assign("v:$name", units.ofName(name).prefix + "V_")

    /** 函数类型的运行时签名：mark 参数位没有运行时表示，略过。 */
    fun runtimeParams(t: SemaType.Fun): List<SemaType> = t.params.filter { it !is SemaType.Mark }

    /**
     * 函数类型 → 接口方法描述符。对象域类型一律擦成 Object:同一个函数值在具体型(fun(Pair)->i32)与
     * 擦除型(fun(Object)->i32)下必须对应同一个接口——原生后端里函数值是指针,两种类型天然互通,
     * JVM 上靠统一的接口 + 进入适配器或 lambda 时 checkcast 回具体类型做到。标量按位宽单态化,不擦。
     * mark 参数位没有运行时表示,略过;Unit 占一个 int 位。
     */
    fun funSignature(t: SemaType.Fun): String =
        runtimeParams(t).joinToString("", "(", ")${sigRet(t.ret)}") { sigSlot(it) }

    /** 函数接口里的一个值位:基本形态原样,对象域擦成 Object。 */
    fun sigSlot(t: SemaType): String = desc(t).let { if (it in PRIMITIVES) it else OBJ }

    fun sigRet(t: SemaType?): String = if (retDesc(t) == "V") "V" else sigSlot(t!!)

    /** 核心函数的 JVM 方法描述符：rw（inout）参数是调用方传入的单元素数组（事务性写回的单元）。 */
    fun methodDesc(params: List<lumos.ast.core.CoreParam>, ret: SemaType?): String {
        val sb = StringBuilder("(")
        for (p in params) {
            sb.append(paramSlot(p))
        }
        sb.append(')').append(retDesc(ret))
        return sb.toString()
    }

    /** 参数位的槽形态：mark 不占位；写回参数是单元素数组；Unit 占一个 int 位。 */
    fun paramSlot(p: lumos.ast.core.CoreParam): String = when {
        p.type is SemaType.Mark -> ""
        p.writesBack() -> Asm.arrayDesc(if (p.type is SemaType.Unit) "I" else desc(p.type))
        p.type is SemaType.Unit -> "I"
        else -> desc(p.type)
    }

    companion object {
        fun color(color: Color): String = color.label
    }
}
