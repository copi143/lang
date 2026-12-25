package lumos.project

import lumos.shared.fs.FileSystem
import lumos.shared.fs.InMemoryFileSystem
import lumos.shared.fs.TempDirs
import java.net.JarURLConnection
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * 随编译器分发的标准库包（resources/std）。
 *
 * 清单里的 `std = "default"` 解析到这里：资源树按内容哈希落到临时缓存目录，
 * 再作为普通 path 包交给 [lumos.project.loader.ProjectLoader] 装载。std 没有
 * 任何编译器特权——它和用户依赖一样走清单、全局根、可见性与普通 Lumos 编译。
 */
internal object BundledStd {
    private const val RESOURCE_ROOT = "std"
    private const val ANCHOR = "$RESOURCE_ROOT/${Manifest.FILE_NAME}"

    private val files: Map<String, ByteArray> by lazy { readResourceTree() }
    private val hash: String by lazy { contentHash(files) }
    private val diskRoot: Path by lazy { extractToDisk() }

    /** 返回当前文件系统可见的 std 清单路径；必要时把资源树物化进该文件系统。 */
    fun materialize(fs: FileSystem): Path {
        if (fs !is InMemoryFileSystem) {
            val manifest = diskRoot.resolve(Manifest.FILE_NAME)
            if (fs.open(manifest)?.isFile == true) return manifest
        }
        val root = Path.of("/__lumos_bundled_std__").resolve(hash)
        writeInto(fs, root)
        return root.resolve(Manifest.FILE_NAME)
    }

    private fun readResourceTree(): Map<String, ByteArray> {
        val out = sortedMapOf<String, ByteArray>()
        val loader = BundledStd::class.java.classLoader
        val anchors = loader.getResources(ANCHOR).toList()
        if (anchors.isEmpty()) error("内建 std 资源缺失:/$ANCHOR")
        for (url in anchors) {
            when (url.protocol) {
                "file" -> {
                    val manifest = Path.of(url.toURI())
                    val dir = manifest.parent ?: continue
                    if (!Files.isDirectory(dir)) continue
                    Files.walk(dir).use { stream ->
                        stream.filter { Files.isRegularFile(it) }.sorted().forEach { p ->
                            val rel = dir.relativize(p).toString().replace('\\', '/')
                            out.putIfAbsent(rel, Files.readAllBytes(p))
                        }
                    }
                }

                "jar" -> {
                    val conn = url.openConnection() as JarURLConnection
                    val jar = conn.jarFile
                    val prefix = "$RESOURCE_ROOT/"
                    val entries = jar.entries()
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        if (!e.isDirectory && e.name.startsWith(prefix)) {
                            val rel = e.name.removePrefix(prefix)
                            if (rel.isNotEmpty()) {
                                out.putIfAbsent(rel, jar.getInputStream(e).use { it.readBytes() })
                            }
                        }
                    }
                }

                else -> error("不支持的内建 std 资源 URL:$url")
            }
        }
        return out
    }

    private fun contentHash(files: Map<String, ByteArray>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for ((rel, bytes) in files) {
            md.update(rel.toByteArray(Charsets.UTF_8))
            md.update(0.toByte())
            md.update(bytes)
            md.update(0.toByte())
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun extractToDisk(): Path {
        val base = TempDirs.root.resolve("bundled-std")
        val root = base.resolve(hash)
        val manifest = root.resolve(Manifest.FILE_NAME)
        if (Files.isRegularFile(manifest)) return root
        Files.createDirectories(base)
        val staging = Files.createTempDirectory(base, "staging-")
        try {
            for ((rel, bytes) in files) {
                val target = staging.resolve(rel)
                Files.createDirectories(target.parent)
                Files.write(target, bytes)
            }
            try {
                Files.move(staging, root)
            } catch (_: FileAlreadyExistsException) {
            } catch (_: DirectoryNotEmptyException) {
            }
            if (!Files.isRegularFile(manifest)) {
                Files.createDirectories(root)
                for ((rel, bytes) in files) {
                    val target = root.resolve(rel)
                    Files.createDirectories(target.parent)
                    Files.write(target, bytes)
                }
            }
            return root
        } finally {
            if (Files.exists(staging)) staging.toFile().deleteRecursively()
        }
    }

    private fun writeInto(fs: FileSystem, root: Path) {
        for ((rel, bytes) in files) {
            val target = root.resolve(rel)
            target.parent?.let { fs.openOrCreateDir(it, recursive = true) }
            val file = fs.openOrCreateFile(target, recursive = true)
                ?: error("无法写入内建 std 资源:$target")
            if (!file.writeBytes(bytes)) error("无法写入内建 std 资源:$target")
        }
    }
}
