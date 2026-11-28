package lumos.shared.fs

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

interface FileSystem {
    /** 判断路径是否存在 */
    fun exists(path: Path): Boolean

    /** 判断路径是否可访问 */
    fun accessible(path: Path): Boolean

    /** 将路径规范化为绝对路径（去除 . / .. / 符号链接）。实现可按需解析符号链接。 */
    fun toAbsoluteNormalized(path: Path): Path

    /** 以当前文件系统为基准解析相对路径。 */
    fun resolve(base: Path, relative: String): Path

    // ========== 新 api ==========

    /** 打开文件/文件夹，不存在则返回空 */
    fun open(path: Path): INode?

    /** 创建文件夹，存在则返回空 */
    fun createDir(path: Path, recursive: Boolean = false): IDir?

    /** 创建文件，存在则返回空 */
    fun createFile(path: Path, recursive: Boolean = false): IFile?

    /** 打开文件夹，不存在则创建 */
    fun openOrCreateDir(path: Path, recursive: Boolean = false): IDir? = (open(path) ?: createDir(path, recursive))?.asDir

    /** 打开文件，不存在则创建 */
    fun openOrCreateFile(path: Path, recursive: Boolean = false): IFile? = (open(path) ?: createFile(path, recursive))?.asFile

    sealed class INode(val fs: FileSystem, val path: Path) {
        val isDir get() = this is IDir
        val isFile get() = this is IFile
        val isOther get() = this is IOther
        val asDir get() = this as? IDir
        val asFile get() = this as? IFile
        val asOther get() = this as? IOther
        val parent: Path? get() = path.parent
    }

    abstract class IDir(fs: FileSystem, path: Path) : INode(fs, path) {
        open fun listNames(): List<String>? = list()?.map { it.fileName.toString() }

        abstract fun list(): List<Path>?

        open fun openAll(): List<INode>? = list()?.mapNotNull { fs.open(it) }

        /** 删除文件夹 */
        abstract fun delete(recursive: Boolean = false): Boolean

        /** 将文件夹移动并重命名 */
        abstract fun move(path: Path, replace: Boolean): Boolean

        /** 创建路径为 path 的文件夹并将当前文件夹下的所有内容拷贝过去 */
        abstract fun copy(path: Path, replace: Boolean): Boolean

        open fun open(path: String): INode? = fs.open(fs.resolve(this.path, path))

        open fun createDir(path: String, recursive: Boolean = false): IDir? =
            fs.createDir(fs.resolve(this.path, path), recursive)

        open fun createFile(path: String, recursive: Boolean = false): IFile? =
            fs.createFile(fs.resolve(this.path, path), recursive)

        open fun openOrCreateDir(path: String, recursive: Boolean = false): IDir? =
            fs.openOrCreateDir(fs.resolve(this.path, path), recursive)

        open fun openOrCreateFile(path: String, recursive: Boolean = false): IFile? =
            fs.openOrCreateFile(fs.resolve(this.path, path), recursive)
    }

    abstract class IFile(fs: FileSystem, path: Path) : INode(fs, path) {
        /** 从文件读取内容 */
        open fun readText(): String? = readBytes()?.let { String(it) }

        /** 写入文本文件 */
        open fun writeText(text: String): Boolean = writeBytes(text.toByteArray())

        /** 从文件读取内容，不得修改返回的数组 */
        abstract fun readBytes(): ByteArray?

        /** 写入字节文件 */
        abstract fun writeBytes(bytes: ByteArray): Boolean

        abstract val size: Long

        abstract val lastModified: Long

        /** 删除文件 */
        abstract fun delete(): Boolean

        /** 将文件移动到目标路径 */
        abstract fun move(path: Path, replace: Boolean = false): Boolean

        abstract fun copy(path: Path, replace: Boolean = false): Boolean
    }

    abstract class IOther(fs: FileSystem, path: Path) : INode(fs, path)
}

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
        override fun list(): List<Path>? = runCatching { Files.list(path).toList() }.getOrNull()

        override fun delete(recursive: Boolean): Boolean = runCatching {
            if (recursive) path.toFile().deleteRecursively() else Files.deleteIfExists(path)
        }.getOrDefault(false)

        override fun move(path: Path, replace: Boolean): Boolean = runCatching {
            if (replace) {
                Files.move(this.path, path, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(this.path, path)
            }
        }.isSuccess

        override fun copy(path: Path, replace: Boolean): Boolean = runCatching {
            if (replace) {
                Files.copy(this.path, path, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.copy(this.path, path)
            }
        }.isSuccess
    }

    class IFile(fs: RealFileSystem, path: Path) : FileSystem.IFile(fs, fs.toAbsoluteNormalized(path)) {
        override fun readText(): String? = runCatching { Files.readString(path) }.getOrNull()
        override fun readBytes(): ByteArray? = runCatching { Files.readAllBytes(path) }.getOrNull()

        override fun writeText(text: String): Boolean = runCatching { Files.writeString(path, text) }.isSuccess
        override fun writeBytes(bytes: ByteArray): Boolean = runCatching { Files.write(path, bytes) }.isSuccess

        override val size: Long = Files.size(path)
        override val lastModified: Long = Files.getLastModifiedTime(path).toMillis()
        override fun delete(): Boolean {
            TODO("Not yet implemented")
        }

        override fun move(path: Path, replace: Boolean): Boolean = runCatching {
            if (replace) {
                Files.move(this.path, path, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(this.path, path)
            }
        }.isSuccess

        override fun copy(path: Path, replace: Boolean): Boolean = runCatching {
            if (replace) {
                Files.copy(this.path, path, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.copy(this.path, path)
            }
        }.isSuccess
    }

    class IOther(fs: RealFileSystem, path: Path) : FileSystem.IOther(fs, fs.toAbsoluteNormalized(path))
}

class InMemoryFileSystem : FileSystem {
    internal val root = IDir(this, Path.of("/"))

    override fun exists(path: Path): Boolean = open(path) != null
    override fun accessible(path: Path): Boolean = exists(path)
    override fun toAbsoluteNormalized(path: Path): Path = path.toAbsolutePath().normalize()
    override fun resolve(base: Path, relative: String): Path = base.resolve(relative).normalize()

    class IDir(fs: InMemoryFileSystem, path: Path) : FileSystem.IDir(fs, fs.toAbsoluteNormalized(path)) {
        internal val files = mutableMapOf<String, FileSystem.INode>()
        internal var deleted = false

        override fun list(): List<Path>? = if (deleted) null else files.map { it.value.path }

        override fun openAll(): List<FileSystem.INode>? = if (deleted) null else files.map { it.value }

        override fun delete(recursive: Boolean): Boolean {
            if (this == (fs as InMemoryFileSystem).root) return false
            if (deleted) return false
            if (files.isNotEmpty() && !recursive) return false
            deleted = true
            return true
        }

        override fun move(path: Path, replace: Boolean): Boolean = runCatching {
            TODO()
        }.isSuccess

        override fun copy(path: Path, replace: Boolean): Boolean = runCatching {
            TODO()
        }.isSuccess
    }

    class IFile(fs: InMemoryFileSystem, path: Path) : FileSystem.IFile(fs, path) {
        private var data = ByteArray(0)

        override fun readBytes(): ByteArray = data
        override fun writeBytes(bytes: ByteArray): Boolean {
            data = bytes
            return true
        }

        override val size: Long get() = data.size.toLong()

        override var lastModified: Long = System.currentTimeMillis()

        override fun delete(): Boolean {
            TODO()
        }

        override fun move(path: Path, replace: Boolean): Boolean {
            TODO()
        }

        override fun copy(path: Path, replace: Boolean): Boolean {
            TODO()
        }
    }

    override fun open(path: Path): FileSystem.INode? {
        var now: FileSystem.INode = root
        for (part in toAbsoluteNormalized(path)) {
            val parent = now as? IDir ?: return null
            now = parent.files[part.toString()] ?: return null
        }
        return now
    }

    override fun createDir(path: Path, recursive: Boolean): FileSystem.IDir? {
        var now: FileSystem.INode = root
        for (part in toAbsoluteNormalized(path)) {
            val parent = now as? IDir ?: return null
            now = parent.files[part.toString()] ?: run {
                val dir = IDir(this, resolve(parent.path, part.toString()))
                parent.files[part.toString()] = dir
                dir
            }
        }
        return now as? IDir
    }

    override fun createFile(path: Path, recursive: Boolean): FileSystem.IFile? {
        // 与磁盘语义对齐:父目录缺失时非递归失败、递归自动补齐;只有根级路径直接落在 root。
        val parentPath = path.parent
        val parent = when {
            parentPath == null -> root
            recursive -> createDir(parentPath, recursive = true)
            else -> open(parentPath)
        } as? IDir ?: return null
        if (parent.files[path.fileName.toString()] != null) return null
        val file = IFile(this, resolve(parent.path, path.fileName.toString()))
        parent.files[path.fileName.toString()] = file
        return file
    }
}
