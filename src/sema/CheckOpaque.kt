package lumos.sema

import lumos.ast.OpaqueDecl
import lumos.ast.OpaqueSymbol
import lumos.ast.SemaType
import lumos.ast.sourceName
import lumos.shared.diag.Category
import lumos.standard.ast.Program

/**
 * 不透明外部类型（`opaque Name = "外部名"`）：表示由外部定义，lumos 看不到内部。
 *
 * 值是句柄：只能从外部函数（ffi 声明）得到，传递即共享，只比同一性（`same`）——这几条由类型上的
 * 身份判定（[Check.identityType]）统一承担，与 `mut[T]`、identity struct 同一套规则（只收 `val`
 * 参数、不进编译期常量、`==` 拒绝）。没有字段、不能构造，表达式检查对它逐项点名。
 *
 * 它**不是**对象域的成员（不进 `SemaType.isObjType`）：原生后端把它当指针宽度的外来标记，不分配、
 * 不引用计数，C 那边看到的就是 `Name*`；JVM 后端把它当外部名所指类的对象引用。
 */

/** 外部名的写法示例(诊断用)。 */
internal const val OPAQUE_EXTERN_HINT = "java.lang.StringBuilder"

/**
 * Java 类名的二进制形态「包.类」（如 `java.util.ArrayList`），也可以只有类名——不透明类型的外部名与
 * `@jvmStatic` / `@jvmNew` 的类名实参共用。包名段是 Java 标识符且不是 Java 关键字；类名段另允许 `$`
 * （嵌套类的二进制名，如 `java.util.Map$Entry`）。返回 null 表示合法，否则是错误说明。
 * [emptyProblem] 是空串时的错误说明（两种位置的措辞不同）。
 */
internal fun javaBinaryNameProblem(name: String, emptyProblem: String): String? {
    val segments = name.split('.')
    val simple = segments.last()
    val badPackage = segments.dropLast(1).firstOrNull { !isJavaNameSegment(it) }
    return when {
        name.isEmpty() -> emptyProblem
        badPackage != null -> "不合法：包名段 `$badPackage` 要是 Java 标识符且不是 Java 关键字（如 \"$OPAQUE_EXTERN_HINT\"）"
        !javaClassNameSegment.matches(simple) || simple in javaKeywords ->
            "不合法：类名段 `$simple` 要是 Java 标识符且不是 Java 关键字（如 \"$OPAQUE_EXTERN_HINT\"）"
        else -> null
    }
}

/**
 * 登记不透明外部类型：名字在类型名里唯一；外部名（可省）在这里核对形态，同一文件里一个外部名
 * 只绑一次（两个名字指同一个外部类时，`same` 的结果会与「同名即同型」的直觉相悖）。
 */
internal fun Check.registerOpaqueDecl(decl: OpaqueDecl, program: Program) {
    if (decl.name in opaques || isTypeNameTaken(decl.name)) {
        diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
    } else {
        opaques[decl.name] = OpaqueSymbol(decl.name, decl.externName).also {
            it.declSpan = decl.span; it.declFile = program.declFiles[decl]; it.decl = decl
        }
    }
    val ext = decl.externName ?: return
    javaBinaryNameProblem(ext, "不能为空；不需要外部名就省略 `= \"…\"`")?.let { problem ->
        diagnostics.error(Category.Syntax, decl.span, "不透明类型 ${decl.name} 的外部名 \"$ext\" $problem")
        return
    }
    val file = program.declFiles[decl]
    val key = file to ext
    val first = opaqueExternOwners.putIfAbsent(key, decl)
    if (first != null && first !== decl) {
        diagnostics.error(
            Category.Name, decl.span,
            "外部名 \"$ext\" 已由同一文件里的不透明类型 ${first.name.sourceName()} 使用",
        )
    }
}

/** 名字是否已被某种类型占用（struct/泛型 struct 模板/ffi struct/variant/表 enum/mark/不透明类型）。 */
internal fun Check.isTypeNameTaken(internal: String): Boolean =
    internal in structs || internal in genericStructs || internal in ffiStructs ||
        internal in variantTypes || internal in enumTables || internal in marks || internal in opaques

/** 声明上的注解：具体语义尚未开放，点名而不是静默忽略。 */
internal fun Check.checkOpaqueDecl(decl: OpaqueDecl) {
    validateTypeAnnotations(decl.annotations, "opaque")
}
