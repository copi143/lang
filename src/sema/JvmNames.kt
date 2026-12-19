package lumos.sema

/** Java 标识符:包名与类名的每一段都要是它(类名段另允许 `$`,见 [javaClassNameSegment])。 */
internal val javaIdentifier = Regex("[A-Za-z_][A-Za-z0-9_]*")

/** Java 的简单类名:标识符字符之外允许 `$`(嵌套类的二进制名,如 `Map$Entry`)。 */
internal val javaClassNameSegment = Regex("[A-Za-z_$][A-Za-z0-9_$]*")

/**
 * Java 的关键字与字面量名。JVM 的类文件允许包名段叫这些名字,但 Java 源码里没法 import 或引用;
 * @jvmPackage 的目标恰恰是从 Java 那边调用,所以在这里拒绝。不透明类型的外部名同理。
 */
internal val javaKeywords = setOf(
    "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
    "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
    "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
    "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp", "super",
    "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void", "volatile", "while",
    "true", "false", "null",
)

/** 包名里第一个不合格的段(不是 Java 标识符,或是 Java 关键字);全部合格返回 null。 */
internal fun badJavaPackageSegment(value: String): String? =
    value.split('.').firstOrNull { !javaIdentifier.matches(it) || it in javaKeywords }

/** 一个标识符段是否可用作 Java 名(是标识符且不是关键字)。 */
internal fun isJavaNameSegment(segment: String): Boolean =
    javaIdentifier.matches(segment) && segment !in javaKeywords
