package lumos

import lumos.entry.Compiler
import lumos.project.Manifest
import lumos.shared.fs.TempDirs
import java.nio.file.Files
import java.nio.file.Path

/** 示例发现与清单示例运行辅助（examples/ 两级分类：no-manifest / with-manifest）。 */
internal data class ExampleCase(
    /** 相对 examples/ 的稳定键：无清单为 .lm 路径，有清单为项目目录路径。 */
    val key: String,
    /** 无清单：.lm 文件；有清单：项目清单文件。 */
    val path: Path,
    /** 有清单示例的清单路径；无清单为 null。 */
    val manifest: Path?,
)

internal object ExamplesSupport {
    private val root: Path = Path.of("examples")

    fun key(path: Path): String = root.relativize(path).toString().replace('\\', '/')

    fun noManifestFiles(): List<Path> =
        Files.walk(root.resolve("no-manifest")).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".lm") }
                .sorted()
                .toList()
        }

    fun manifestFiles(): List<Path> {
        val base = root.resolve("with-manifest")
        val all = Files.walk(base).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString() == Manifest.FILE_NAME }
                .sorted()
                .toList()
        }
        val dirs = all.map { it.parent }.toSet()
        return all.filter { m ->
            var p = m.parent?.parent
            var nested = false
            while (p != null && p.startsWith(base)) {
                if (p in dirs) {
                    nested = true
                    break
                }
                p = p.parent
            }
            !nested
        }
    }

    fun noManifestCases(): List<ExampleCase> =
        noManifestFiles().map { ExampleCase(key(it), it, null) }

    fun manifestCases(): List<ExampleCase> =
        manifestFiles().map { m -> ExampleCase(key(m.parent), m, m) }

    fun allCases(): List<ExampleCase> = noManifestCases() + manifestCases()

    /** 按清单模式编译并运行示例，返回 stdout；失败抛错。 */
    fun runManifest(manifestPath: Path, optLevel: Int = 0): String {
        val dir = TempDirs.create("example-manifest-")
        try {
            val manifest = Manifest.load(manifestPath, error = { throw IllegalStateException(it) })
                ?: error("清单装载失败:$manifestPath")
            val bin = dir.resolve("out")
            Compiler(optLevel = optLevel).compileToBinary(manifest.src, bin, manifest = manifest)
            val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().readText()
            val code = process.waitFor()
            check(code == 0) { "$manifestPath 运行失败(exit $code):\n$out" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
