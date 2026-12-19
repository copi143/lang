package lumos.sema

import lumos.ast.BindKind
import lumos.ast.FunDecl
import lumos.ast.JvmBinding
import lumos.ast.JvmBindingKind
import lumos.ast.Modifier
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.VariadicSpec
import lumos.ast.jvmInternalName
import lumos.ast.sourceName
import lumos.shared.diag.Category
import lumos.standard.ast.BoolLit
import lumos.standard.ast.StringLit

/**
 * ffi 声明的 JVM 绑定：`@jvmStatic` / `@jvmMethod` / `@jvmNew`。
 *
 * 声明本身与目标无关（名字、签名、能力域、黑盒纪律都是原有 `ffi` 的那一套），怎么绑到外部符号按后端取：
 * 原生后端照旧绑 C 符号（`@symbol` 或声明名），JVM 后端按这里的绑定把 lumos 函数生成为对 Java 方法的转发。
 * 两个绑定可以写在同一个声明上；只写 JVM 绑定的声明在原生上照常是一个 C 符号声明。
 *
 * 绑定写成显式的描述符（Java 的重载靠它才能唯一确定），这里把它与 lumos 签名逐项对上：
 *
 * | lumos 类型 | 描述符 |
 * |---|---|
 * | `bool`、`char` | `Z`、`C` |
 * | `i32`、`u32` | `I` |
 * | `i64`、`u64` | `J` |
 * | `f32`、`f64` | `F`、`D` |
 * | `i128`、`u128` | `Ljava/math/BigInteger;` |
 * | `string` | `Ljava/lang/String;` |
 * | 不透明外部类型 | `L<它的外部名>;` |
 *
 * 参数位另放行两种 Java 的惯用写法：`char` 参数可以对应 `I`（Java 用 int 表示码点，如 `String.indexOf(int)`），
 * 引用类型的参数可以对应 `Ljava/lang/Object;`（`List.add(Object)`、`println(Object)`）。此外引用类型只认精确的类
 * （`string` 实参传不进 `CharSequence` 形参）：编译器不加载 Java 类，无从判断子类型关系。
 * 实例方法的所属类取自接收者：`string` 是 `java.lang.String`，`i128`/`u128` 是 `java.math.BigInteger`，
 * 不透明类型是它的外部名；所属类是 Java 接口时写 `interface = true`（`invokeinterface` 与 `invokevirtual`
 * 不能混用）。构造器的描述符按 JVM 的写法以 `V` 结尾（`(Ljava/lang/String;)V`）。
 */

internal val JVM_BINDING_ANNOTATIONS = setOf("jvmStatic", "jvmMethod", "jvmNew")

private val JAVA_METHOD_NAME = Regex("[A-Za-z_$][A-Za-z0-9_$]*")

/** JVM 方法描述符里的一个类型：基本类型码（含返回位的 `V`）、类（内名）或数组。 */
internal sealed interface JvmDescType {
    data class Prim(val code: Char) : JvmDescType
    data class Cls(val internal: String) : JvmDescType
    data class Arr(val elem: JvmDescType) : JvmDescType
}

internal fun JvmDescType.text(): String = when (this) {
    is JvmDescType.Prim -> code.toString()
    is JvmDescType.Cls -> "L$internal;"
    is JvmDescType.Arr -> "[${elem.text()}"
}

/** 解析方法描述符 `(参数…)返回类型`；形态不对返回 null。 */
internal fun parseJvmMethodDescriptor(desc: String): Pair<List<JvmDescType>, JvmDescType>? {
    var i = 0
    fun type(): JvmDescType? {
        val c = desc.getOrNull(i) ?: return null
        i++
        return when (c) {
            in "BCDFIJSZ" -> JvmDescType.Prim(c)
            'L' -> {
                val end = desc.indexOf(';', i)
                if (end < 0) null else JvmDescType.Cls(desc.substring(i, end)).also { i = end + 1 }
            }
            '[' -> type()?.let { JvmDescType.Arr(it) }
            else -> null
        }
    }
    if (!desc.startsWith('(')) return null
    i = 1
    val params = ArrayList<JvmDescType>()
    while (true) {
        if (desc.getOrNull(i) == ')') {
            i++
            break
        }
        params += type() ?: return null
    }
    if (i == desc.length - 1 && desc.endsWith("V")) return params to JvmDescType.Prim('V')
    val ret = type() ?: return null
    if (i != desc.length) return null
    return params to ret
}

/** 不透明类型的外部名所指的类（JVM 内名）；没有外部名时点名并返回 null。 */
internal fun Check.opaqueClassOf(t: SemaType.Opaque, span: lumos.shared.diag.Span): String? {
    val extern = opaques[t.name]?.externName
    if (extern == null) {
        diagnostics.error(
            Category.Type, span,
            "不透明类型 ${t.name.sourceName()} 没有外部名,JVM 绑定用它作不了接收者、参数或返回类型",
        )
    }
    return extern?.jvmInternalName()
}

/**
 * lumos 类型在 JVM 绑定边界上的描述符；null 表示这个类型不在绑定支持的域里（由调用方点名）。
 * [span] 只在不透明类型缺外部名时用于诊断。
 */
internal fun Check.jvmBoundaryDesc(t: SemaType, span: lumos.shared.diag.Span): String? = when {
    t == SemaType.Bool -> "Z"
    t == SemaType.Char -> "C"
    t is SemaType.Bits && t.width == 32 -> if (t.arith == NumArith.Float) "F" else "I"
    t is SemaType.Bits && t.width == 64 -> if (t.arith == NumArith.Float) "D" else "J"
    t is SemaType.Bits && t.width == 128 && t.arith != NumArith.Float -> "Ljava/math/BigInteger;"
    t == SemaType.Str -> "Ljava/lang/String;"
    t is SemaType.Opaque -> opaqueClassOf(t, span)?.let { "L$it;" }
    else -> null
}

private const val SUPPORTED = "bool、char、i32/u32、i64/u64、f32、f64、i128/u128、string 与带外部名的不透明类型"

/** JVM 绑定只属于无体的 ffi 声明：出现在别的位置（带体的函数、lambda）时点名。 */
internal fun Check.rejectJvmBindings(annotations: List<Modifier>, what: String) {
    for (a in annotations) {
        if (a.name in JVM_BINDING_ANNOTATIONS) {
            diagnostics.error(
                Category.Syntax, a.span,
                "注解 @${a.name} 是 ffi 声明的 JVM 绑定,只对无体的 ffi 声明有意义(这里是$what)",
            )
        }
    }
}

/** 命名参数：只有 `@jvmMethod` 认 `interface = true`。 */
private fun Check.jvmBindingInterfaceFlag(a: Modifier): Boolean {
    val named = a.named
    if (named.isEmpty()) return false
    val n = named.first()
    if (named.size == 1 && n.name == "interface" && a.name == "jvmMethod" && (n.value as? BoolLit)?.value == true) return true
    diagnostics.error(
        Category.Syntax, n.span,
        "注解 @${a.name} 不接受这个命名参数(只有 @jvmMethod 认 interface = true:所属类是 Java 接口)",
    )
    return false
}

/**
 * 解析并核对无体 ffi 声明上的 JVM 绑定；没有绑定注解时返回 null。形态或对应关系有问题时点名并返回 null
 * （JVM 后端随后按「没有 JVM 绑定」拒绝，不会带着半截绑定去生成转发）。
 */
internal fun Check.jvmBindingOf(decl: FunDecl): JvmBinding? {
    val anns = decl.annotations.filter { it.name in JVM_BINDING_ANNOTATIONS }
    val a = anns.firstOrNull() ?: return null
    if (anns.size > 1) {
        diagnostics.error(Category.Syntax, anns[1].span, "一个 ffi 声明只能有一个 JVM 绑定(@jvmStatic、@jvmMethod、@jvmNew 取其一)")
    }
    val kind = when (a.name) {
        "jvmStatic" -> JvmBindingKind.Static
        "jvmMethod" -> JvmBindingKind.Method
        else -> JvmBindingKind.New
    }
    val shown = when (kind) {
        JvmBindingKind.Static -> "@jvmStatic(\"java.lang.Math\", \"sqrt\", \"(D)D\")"
        JvmBindingKind.Method -> "@jvmMethod(\"length\", \"()I\")"
        JvmBindingKind.New -> "@jvmNew(\"java.lang.StringBuilder\", \"(Ljava/lang/String;)V\")"
    }
    if (decl.variadic != VariadicSpec.None) {
        diagnostics.error(Category.Unimplemented, decl.span, "JVM 绑定不支持 vararg 尾位")
        return null
    }
    val viaInterface = jvmBindingInterfaceFlag(a)
    val want = if (kind == JvmBindingKind.Static) 3 else 2
    val strings = a.values.map { (it as? StringLit)?.value }
    if (a.values.size != want || strings.any { it == null }) {
        diagnostics.error(Category.Syntax, a.span, "注解 @${a.name} 需要 $want 个字符串字面量参数(如 $shown)")
        return null
    }
    val args = strings.map { it!! }
    val (ownerText, methodName, descriptor) = when (kind) {
        JvmBindingKind.Static -> Triple(args[0], args[1], args[2])
        JvmBindingKind.Method -> Triple(null, args[0], args[1])
        JvmBindingKind.New -> Triple(args[0], "<init>", args[1])
    }
    // 签名取注册期解析好的类型(与 ffi 视图校验同源)。
    val params = decl.semaParams ?: emptyList()
    val ret = decl.semaReturnType ?: SemaType.Unit
    if (decl.params.any { it.kind != BindKind.Val }) {
        diagnostics.error(Category.Syntax, a.span, "JVM 绑定的参数只收 val(Java 方法的形参按值传递,没有写回)")
        return null
    }
    if (kind != JvmBindingKind.New && !JAVA_METHOD_NAME.matches(methodName)) {
        diagnostics.error(Category.Syntax, a.span, "注解 @${a.name} 的方法名 `$methodName` 不是合法的 Java 方法名")
        return null
    }
    // 所属类:静态方法与构造器取自注解;实例方法取自接收者。
    val owner = when (kind) {
        JvmBindingKind.Method -> {
            val receiver = params.firstOrNull()
            when {
                receiver == null -> {
                    diagnostics.error(Category.Syntax, a.span, "@jvmMethod 的第一个参数是接收者:签名至少要有 1 个参数")
                    return null
                }
                receiver == SemaType.Str -> "java/lang/String"
                // lumos 的 i128/u128 在 JVM 上就是 java.math.BigInteger。
                receiver is SemaType.Bits && receiver.width == 128 && receiver.arith != NumArith.Float -> "java/math/BigInteger"
                receiver is SemaType.Opaque -> opaqueClassOf(receiver, a.span) ?: return null
                else -> {
                    diagnostics.error(
                        Category.Type, a.span,
                        "@jvmMethod 的第一个参数是接收者,须是 string、i128/u128 或带外部名的不透明类型(实际是 ${TypeDisplay.type(receiver)})",
                    )
                    return null
                }
            }
        }
        else -> {
            val text = ownerText ?: error("CheckJvmBinding: @jvmStatic/@jvmNew 的类名实参已核对为非空")
            javaBinaryNameProblem(text, "不能为空")?.let { problem ->
                diagnostics.error(Category.Syntax, a.span, "注解 @${a.name} 的类名 \"$text\" $problem")
                return null
            }
            text.jvmInternalName()
        }
    }
    // 描述符与签名逐项对应。
    val parsed = parseJvmMethodDescriptor(descriptor)
    if (parsed == null) {
        diagnostics.error(Category.Syntax, a.span, "注解 @${a.name} 的描述符 `$descriptor` 不是合法的 JVM 方法描述符(如 \"(ID)Ljava/lang/String;\")")
        return null
    }
    val (descParams, descRet) = parsed
    val valueParams = if (kind == JvmBindingKind.Method) params.drop(1) else params
    if (descParams.size != valueParams.size) {
        val whose = if (kind == JvmBindingKind.Method) "(接收者之外)" else ""
        diagnostics.error(
            Category.Type, a.span,
            "注解 @${a.name} 的描述符有 ${descParams.size} 个参数,签名的参数${whose}有 ${valueParams.size} 个",
        )
        return null
    }
    for ((i, t) in valueParams.withIndex()) {
        val expected = jvmBoundaryDesc(t, a.span)
        if (expected == null) {
            diagnostics.error(
                Category.Unimplemented, a.span,
                "JVM 绑定暂不支持第 ${i + 1} 个参数的类型 `${TypeDisplay.type(t)}`:$SUPPORTED",
            )
            return null
        }
        val actual = descParams[i].text()
        val reference = t == SemaType.Str || t is SemaType.Opaque
        val accepted = when {
            // Java 用 int 表示码点(String.indexOf(int)、StringBuilder.appendCodePoint(int)):lumos 的 char 是 Unicode 标量,按 int 传入。
            t == SemaType.Char -> actual == "C" || actual == "I"
            // Object 形参(List.add(Object)、println(Object)):引用类型的实参按 Object 传入——只放宽参数位。
            reference -> actual == expected || actual == "Ljava/lang/Object;"
            else -> actual == expected
        }
        if (!accepted) {
            val also = when {
                t == SemaType.Char -> "(或按码点传的 `I`)"
                reference -> "(或 `Ljava/lang/Object;`)"
                else -> ""
            }
            diagnostics.error(
                Category.Type, a.span,
                "注解 @${a.name} 的描述符与签名不对应:第 ${i + 1} 个参数是 `${TypeDisplay.type(t)}`" +
                    "(描述符里是 `$actual`),应为 `$expected`$also",
            )
            return null
        }
    }
    val expectedRet = if (ret is SemaType.Unit) "V" else jvmBoundaryDesc(ret, a.span)
    if (kind == JvmBindingKind.New) {
        // 构造器的描述符按 JVM 的写法以 V 结尾;lumos 侧的返回类型是声明者对接到的对象所做的断言
        // (构造 java.util.ArrayList 而按 java.util.List 使用是常态),编译器不加载类,无从核对子类型关系。
        if (descRet.text() != "V") {
            diagnostics.error(
                Category.Type, a.span,
                "注解 @jvmNew 的描述符是构造器的,返回类型是 V(如 \"(Ljava/lang/String;)V\";实际是 `${descRet.text()}`)",
            )
            return null
        }
        if (ret !is SemaType.Opaque && ret != SemaType.Str) {
            diagnostics.error(
                Category.Type, a.span,
                "@jvmNew 绑定的函数返回构造出的对象,返回类型须是不透明类型或 string(实际是 `${TypeDisplay.type(ret)}`)",
            )
            return null
        }
    } else if (expectedRet == null) {
        diagnostics.error(
            Category.Unimplemented, a.span,
            "JVM 绑定暂不支持返回类型 `${TypeDisplay.type(ret)}`:$SUPPORTED",
        )
        return null
    } else if (expectedRet != descRet.text()) {
        diagnostics.error(
            Category.Type, a.span,
            "注解 @${a.name} 的描述符与签名不对应:返回类型是 `${TypeDisplay.type(ret)}`(描述符里是 `${descRet.text()}`)," +
                "应为 `$expectedRet`",
        )
        return null
    }
    return JvmBinding(kind, owner, methodName, descriptor, viaInterface, descParams.map { it.text() })
}
