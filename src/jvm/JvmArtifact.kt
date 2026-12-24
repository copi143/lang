package lumos.jvm

import java.net.JarURLConnection
import java.nio.file.Files
import java.util.jar.JarFile
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.io.path.readBytes
import kotlin.streams.toList

/**
 * JVM 产物的落盘。生成的类引用运行时类（`lumos.jvm.rt.*`：输出、Result、mut 盒、非局部退出），
 * 而运行时类由 Kotlin 写成、依赖 Kotlin 标准库——产物要离开编译器运行，这两样得一起带上。
 */
object JvmArtifact {
    /** 编译器自带的运行时类：内名 → 字节码（`lumos.jvm.rt` 包下的全部类）。 */
    fun runtimeClasses(): Map<String, ByteArray> =
        packageClasses(lumos.jvm.rt.Trap::class.java, "lumos/jvm/rt/")

    /**
     * Kotlin 标准库的类：内名 → 字节码。可执行 jar 需要它；类目录输出不带，由使用者自行放到类路径上。
     */
    fun kotlinStdlibClasses(): Map<String, ByteArray> = packageClasses(kotlin.jvm.internal.Intrinsics::class.java, "")

    /**
     * 找到 [anchor] 这个类所在的 jar 或类目录，取出其中名字以 [prefix] 开头的全部类。
     * 从类目录运行（Gradle 的 run/test）走 file: URL，从分发jar运行（installDist）走 jar: URL。
     */
    private fun packageClasses(anchor: Class<*>, prefix: String): Map<String, ByteArray> {
        val resourceName = anchor.name.replace('.', '/') + ".class"
        val url = anchor.classLoader.getResource(resourceName) ?: error("找不到类资源 $resourceName")
        val connection = url.openConnection()
        connection.useCaches = false
        return when (connection) {
            is JarURLConnection -> connection.jarFile.use { jar ->
                jar.entries().asSequence()
                    .filter { it.name.endsWith(".class") && it.name.startsWith(prefix) && !it.name.startsWith("META-INF/") }
                    .associate { it.name.removeSuffix(".class") to jar.getInputStream(it).readBytes() }
            }
            else -> {
                // 类目录:资源 URL 是 <类根>/<包路径>/<类名>.class,类根 = 逐级上溯包路径的深度;
                // 键 = 相对类根的路径(标准库取整个类根,运行时包再按前缀过滤)。
                var root = Path.of(url.toURI())
                repeat(anchor.name.count { it == '.' } + 1) { root = root.parent }
                val base = root
                Files.walk(root).use { stream ->
                    stream.filter { it.fileName.toString().endsWith(".class") && !it.fileName.toString().endsWith("module-info.class") }
                        .map { base.relativize(it).joinToString("/").removeSuffix(".class") to it }
                        .filter { it.first.startsWith(prefix) }
                        .toList()
                        .associate { it.first to it.second.readBytes() }
                }
            }
        }
    }

    /** 写成类目录：`<dir>/<内名>.class`。 */
    fun writeDirectory(dir: Path, classes: Map<String, ByteArray>) {
        for ((name, bytes) in classes) {
            val f = dir.resolve(name + ".class")
            f.parent?.let { Files.createDirectories(it) }
            Files.write(f, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
        }
    }

    /**
     * 写成可执行 jar：`Main-Class` 是入口类，条目时间戳固定（同样的输入得到同样的 jar）。
     * [extra] 是随产物一起打进去的类（运行时类、Kotlin 标准库）。
     */
    fun writeJar(file: Path, classes: Map<String, ByteArray>, extra: Map<String, ByteArray> = emptyMap(), mainClass: String = PROGRAM_CLASS) {
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.MAIN_CLASS] = mainClass.replace('/', '.')
        }
        file.parent?.let { Files.createDirectories(it) }
        // manifest 条目手工写入并固定时间戳:构造器自动写入的 MANIFEST.MF
        // 取当前时间(zip 2 秒粒度),两次落盘跨边界即字节不同,破坏可复现性。
        JarOutputStream(Files.newOutputStream(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)).use { jar ->
            val manifestEntry = JarEntry(JarFile.MANIFEST_NAME).apply { time = FIXED_TIME }
            jar.putNextEntry(manifestEntry)
            manifest.write(jar)
            jar.closeEntry()
            for ((name, bytes) in extra + classes) {
                val entry = JarEntry(name + ".class")
                entry.time = FIXED_TIME
                jar.putNextEntry(entry)
                jar.write(bytes)
                jar.closeEntry()
            }
        }
    }

    /** 生成类的 jar 条目时间：固定值（1980-01-01，zip 能表示的最早时间）。 */
    private const val FIXED_TIME = 315532800000L
}
