package lumos.jvm

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * 生成类的收集器：内部名 → 字节码，按生成顺序。
 *
 * 栈帧由 ASM 计算。合并两个引用类型时 ASM 要求给出公共父类，默认实现要去装载这两个类——
 * 生成的类此刻还没装载，所以兜底：同一个类型就是它自己，装载不了的一律按 Object 汇合
 * （struct、变体、闭包这些生成的类之间也只可能作为 Object 汇合）。
 */
class ClassSink(private val debugNoFrames: Boolean = System.getProperty("lumos.jvm.noframes") == "true") {
    private val classes = LinkedHashMap<String, ByteArray>()

    val names: Set<String> get() = classes.keys

    fun toMap(): Map<String, ByteArray> = LinkedHashMap(classes)

    fun writer(access: Int, name: String, superClass: String = "java/lang/Object", interfaces: Array<String> = emptyArray()): ClassWriter {
        // 调试:-Dlumos.jvm.noframes=true 只算最大栈不算栈帧:栈深不一致时 COMPUTE_FRAMES 会直接崩,
        // 关掉它才能把类落盘看字节码;同时降到 V1_5,让旧式类型推断验证器来跑——它的报错带出问题的
        // 字节码偏移(新验证器没有 StackMapTable 直接拒绝,给不出细节)。
        val noFrames = debugNoFrames
        val flags = if (noFrames) ClassWriter.COMPUTE_MAXS else ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS
        val writer = object : ClassWriter(flags) {
            override fun getCommonSuperClass(type1: String, type2: String): String {
                if (type1 == type2) return type1
                return try {
                    super.getCommonSuperClass(type1, type2)
                } catch (_: Throwable) {
                    "java/lang/Object"
                }
            }
        }
        writer.visit(if (noFrames) Opcodes.V1_5 else CLASS_VERSION, access or Opcodes.ACC_PUBLIC, name, null, superClass, interfaces)
        return writer
    }

    fun put(name: String, writer: ClassWriter) {
        writer.visitEnd()
        classes[name] = writer.toByteArray()
    }

    /** 定义一个类：建 writer、执行 [body]（加字段与方法）、收尾登记。 */
    fun define(
        name: String,
        superClass: String = "java/lang/Object",
        interfaces: Array<String> = emptyArray(),
        access: Int = 0,
        body: ClassWriter.() -> Unit,
    ) {
        val writer = writer(access, name, superClass, interfaces)
        writer.body()
        put(name, writer)
    }

    companion object {
        /** 生成类的 Class 文件版本（JVM 25 上运行，产物面向 Java 17 起的运行时）。 */
        const val CLASS_VERSION = Opcodes.V17
    }
}
