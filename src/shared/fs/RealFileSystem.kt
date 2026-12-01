package lumos.shared.fs

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class RealFileSystem : FileSystem {
    override fun exists(path: Path): Boolean = Files.exists(path)
    override fun accessible(path: Path): Boolean = Files.isReadable(path)
    override fun toAbsoluteNormalized(path: Path): Path = path.toAbsolutePath().normalize()
    override fun resolve(base: Path, relative: String): Path = base.resolve(relative).normalize()

    override fun open(path: Path): FileSystem.INode? = if (!accessible(path)) null else when {
        Files.isDirectory(path) -> IDir(this, path)
        Files.isRegularFile(path) -> IFile(this, path)
        else -> IOther(this, path)
    }

    override fun createDir(path: Path, recursive: Boolean): IDir? = if (exists(path)) null else runCatching {
        if (recursive) Files.createDirectories(path.parent)
        Files.createDirectory(path)
        IDir(this, path)
    }.getOrNull()

    override fun createFile(path: Path, recursive: Boolean): IFile? = if (exists(path)) null else runCatching {
        if (recursive) Files.createDirectories(path.parent)
        Files.createFile(path)
        IFile(this, path)
    }.getOrNull()

    class IDir(fs: RealFileSystem, path: Path) : FileSystem.IDir(fs, fs.toAbsoluteNormalized(path)) {
        // Files.list 返回的 Stream 持有目录句柄,必须关闭(长驻进程防 fd 泄漏)。
        override fun list(): List<Path>? = runCatching { Files.list(path).use { it.toList() } }.getOrNull()

        override fun delete(recursive: Boolean): Boolean = runCatching {
            if (recursive) path.toFile().deleteRecursively() else Files.deleteIfExists(path)
        }.getOrDefault(false)

        override fun move(path: Path, replace: Boolean): Boolean = runCatching {
            val target = path.toAbsolutePath().normalize()
            if (replace) {
                Files.move(this.path, target, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(this.path, target)
            }
        }.isSuccess

        override fun copy(path: Path, replace: Boolean): Boolean = runCatching {
            val target = path.toAbsolutePath().normalize()
            if (replace) {
                Files.copy(this.path, target, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.copy(this.path, target)
            }
        }.isSuccess
    }

    class IFile(fs: RealFileSystem, path: Path) : FileSystem.IFile(fs, fs.toAbsoluteNormalized(path)) {
        override fun readText(): String? = runCatching { Files.readString(path) }.getOrNull()
        override fun readBytes(): ByteArray? = runCatching { Files.readAllBytes(path) }.getOrNull()

        override fun writeText(text: String): Boolean = runCatching { Files.writeString(path, text) }.isSuccess
        override fun writeBytes(bytes: ByteArray): Boolean = runCatching { Files.write(path, bytes) }.isSuccess

        // 活值:文件内容变化后无需重开节点(构造时快照会读到过期大小/时间)。
        override val size: Long get() = Files.size(path)
        override val lastModified: Long get() = Files.getLastModifiedTime(path).toMillis()

        override fun delete(): Boolean = runCatching { Files.deleteIfExists(path) }.getOrDefault(false)

        override fun move(path: Path, replace: Boolean): Boolean = runCatching {
            val target = path.toAbsolutePath().normalize()
            if (replace) {
                Files.move(this.path, target, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(this.path, target)
            }
        }.isSuccess

        override fun copy(path: Path, replace: Boolean): Boolean = runCatching {
            val target = path.toAbsolutePath().normalize()
            if (replace) {
                Files.copy(this.path, target, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.copy(this.path, target)
            }
        }.isSuccess
    }

    class IOther(fs: RealFileSystem, path: Path) : FileSystem.IOther(fs, fs.toAbsoluteNormalized(path))
}
