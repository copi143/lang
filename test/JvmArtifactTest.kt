package lumos

import lumos.entry.Compiler
import lumos.jvm.JvmArtifact
import lumos.shared.fs.TempDirs
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.net.JarURLConnection
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * JVM 产物离开编译器运行：生成的类只引用 JDK、运行时类（lumos.jvm.rt）与 Kotlin 标准库；
 * 可执行 jar 在纯 `java -jar` 下运行，类目录在类路径补上 Kotlin 标准库后运行。
 */
class JvmArtifactTest {
    private val program = """
        variant Opt { none, some(i32) }
        fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
        act main -> i32 {
            print(twice(20) { *n: i32 -> n + 1 })
            print(match Opt.some(7) { Opt.some(v) => v Opt.none => 0 })
            print("bye")
            return 5
        }
    """.trimIndent()

    /** 收集一组类字节码里引用到的全部类（内部名，不含数组）。 */
    private fun referencedClasses(classes: Map<String, ByteArray>): Set<String> {
        val refs = HashSet<String>()
        val add: (String?) -> Unit = { n -> if (n != null) refs += n }
        for (bytes in classes.values) {
            ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<out String>?) {
                    add(superName)
                    interfaces?.forEach(add)
                }

                override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?): FieldVisitor? {
                    typesIn(descriptor).forEach(add)
                    return null
                }

                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                    typesIn(descriptor).forEach(add)
                    exceptions?.forEach(add)
                    return object : MethodVisitor(Opcodes.ASM9) {
                        // visitTypeInsn 的操作数是内部名或数组描述符([Ljava/lang/String;):描述符才拆,内部名整体是一个类。
                        override fun visitTypeInsn(opcode: Int, type: String) {
                            if (type.startsWith("[")) typesIn(type).forEach(add) else add(type)
                        }

                        override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                            add(owner)
                            typesIn(descriptor).forEach(add)
                        }

                        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                            add(owner)
                            typesIn(descriptor).forEach(add)
                        }

                        override fun visitLdcInsn(value: Any?) {
                            if (value is org.objectweb.asm.Type) typesIn(value.descriptor).forEach(add)
                        }
                    }
                }
            }, 0)
        }
        return refs
    }

    /** 字段/方法描述符里出现的类名（抹掉数组维度与基本类型）。 */
    private fun typesIn(descriptor: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < descriptor.length) {
            when (val c = descriptor[i]) {
                'L' -> {
                    val end = descriptor.indexOf(';', i)
                    if (end < 0) return out
                    out += descriptor.substring(i + 1, end)
                    i = end + 1
                }
                '[', '(', ')', 'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 'V' -> i++
                // 描述符之外的字符只会来自内部名(checkcast/new 的操作数),不是这里要处理的形态。
                else -> return out.also { if (c == '/') Unit }
            }
        }
        return out
    }

    private fun javaExecutable(): String =
        ProcessHandle.current().info().command().orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString())

    private fun runJava(vararg args: String): Pair<Int, String> {
        val p = ProcessBuilder(listOf(javaExecutable()) + args).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        return p.waitFor() to out
    }

    @Test
    fun runtimeClassesDependOnlyOnJdkKotlinAndThemselves() {
        val runtime = JvmArtifact.runtimeClasses()
        for (name in listOf("lumos/jvm/rt/Rt", "lumos/jvm/rt/Res", "lumos/jvm/rt/Mut", "lumos/jvm/rt/Trap", "lumos/jvm/rt/Exit")) {
            assertTrue(name in runtime, "运行时类缺 $name")
        }
        val outside = referencedClasses(runtime).filter { ref ->
            ref !in runtime && !ref.startsWith("java/") && !ref.startsWith("jdk/") && !ref.startsWith("kotlin/") && !ref.startsWith("sun/")
        }
        assertTrue(outside.isEmpty(), "运行时类引用了包外、JDK 与 Kotlin 标准库之外的类:$outside")
    }

    @Test
    fun executableJarRunsOnPlainJava() {
        val classes = Compiler().compileToJvm(program)
        val dir = TempDirs.create("jvm-jar-")
        try {
            val jar = dir.resolve("app.jar")
            JvmArtifact.writeJar(jar, classes, JvmArtifact.runtimeClasses() + JvmArtifact.kotlinStdlibClasses())
            val (code, out) = runJava("-jar", jar.toString())
            assertEquals("22\n7\nbye\n", out)
            assertEquals(5, code)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun classDirectoryRunsWithKotlinStdlibOnTheClasspath() {
        val classes = Compiler().compileToJvm(program)
        val dir = TempDirs.create("jvm-dir-")
        try {
            val out = dir.resolve("classes")
            JvmArtifact.writeDirectory(out, classes + JvmArtifact.runtimeClasses())
            assertTrue(out.resolve("Lm/Program.class").toFile().isFile)
            assertTrue(out.resolve("lumos/jvm/rt/Rt.class").toFile().isFile)
            val url = kotlin.jvm.internal.Intrinsics::class.java.classLoader.getResource("kotlin/jvm/internal/Intrinsics.class")
            assumeTrue(url != null && url.protocol == "jar", "Kotlin 标准库不在 jar 里(类目录形态),跳过类路径用例")
            val connection = url.openConnection() as JarURLConnection
            connection.useCaches = false
            val stdlib = Path.of(connection.jarFileURL.toURI()).toString()
            val (code, outText) = runJava("-cp", "$out:$stdlib", "Lm.Program")
            assertEquals("22\n7\nbye\n", outText)
            assertEquals(5, code)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun jarOutputIsReproducible() {
        val first = Compiler().compileToJvm(program)
        val second = Compiler().compileToJvm(program)
        val dir = TempDirs.create("jvm-repro-")
        try {
            val a = dir.resolve("a.jar")
            val b = dir.resolve("b.jar")
            val extra = JvmArtifact.runtimeClasses() + JvmArtifact.kotlinStdlibClasses()
            JvmArtifact.writeJar(a, first, extra)
            JvmArtifact.writeJar(b, second, extra)
            assertEquals(a.readBytes().size, b.readBytes().size)
            assertTrue(a.readBytes().contentEquals(b.readBytes()))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
