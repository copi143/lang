package lumos.shared.fs

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

interface FileSystem {
    /** 判断路径是否存在 */
    fun exists(path: Path): Boolean

    /** 判断路径是否可访问 */
    fun accessible(path: Path): Boolean

    /** 将路径规范化为绝对路径（去除 . / ..；不解析符号链接——同一文件经不同链接访问视为不同文件，是装载身份键的已知局限）。 */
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

/**
 * 纯内存文件系统(无磁盘回落)。LSP 的分层文件系统以其为顶层:
 * [removed] 记录本层删除过的路径(路径 → 是否目录),供 [OverlayFileSystem]
 * 做 whiteout——删除后不再回落到 backing 的同名文件,重建即解除。
 */
class InMemoryFileSystem : FileSystem {
    internal val root = IDir(this, Path.of("/"))

    /** 本层删除过的绝对规范路径 → 是否目录(whiteout 表;OverlayFileSystem 查询)。 */
    internal val removed = mutableMapOf<String, Boolean>()

    override fun exists(path: Path): Boolean = open(path) != null
    override fun accessible(path: Path): Boolean = exists(path)
    override fun toAbsoluteNormalized(path: Path): Path = path.toAbsolutePath().normalize()
    override fun resolve(base: Path, relative: String): Path = base.resolve(relative).normalize()

    /** 定位 path 的父目录(摘链用);root 无父。 */
    internal fun parentDir(path: Path): IDir? {
        val parentPath = toAbsoluteNormalized(path).parent ?: return null
        return open(parentPath) as? IDir
    }

    class IDir(fs: InMemoryFileSystem, path: Path) : FileSystem.IDir(fs, fs.toAbsoluteNormalized(path)) {
        internal val files = mutableMapOf<String, FileSystem.INode>()

        override fun list(): List<Path>? = files.map { it.value.path }

        override fun openAll(): List<FileSystem.INode>? = files.values.toList()

        override fun delete(recursive: Boolean): Boolean {
            val self = fs as InMemoryFileSystem
            val parent = self.parentDir(path) ?: return false // root 或父链断裂
            if (files.isNotEmpty() && !recursive) return false
            if (parent.files.remove(path.fileName.toString()) == null) return false
            self.removed[path.toString()] = true
            return true
        }

        override fun move(path: Path, replace: Boolean): Boolean = copy(path, replace) && delete(recursive = true)

        override fun copy(path: Path, replace: Boolean): Boolean {
            val self = fs as InMemoryFileSystem
            val abs = self.toAbsoluteNormalized(path)
            val existing = self.open(abs)
            if (existing != null && !(replace && existing.isFile)) return false
            (existing as? FileSystem.IFile)?.delete()
            val dir = self.createDir(abs, recursive = true) ?: return false
            // 快照迭代:子项拷贝会修改目标,不碰本层;防自拷贝子树时并发修改。
            for ((name, child) in files.toList()) {
                when (child) {
                    is FileSystem.IFile -> if (!child.copy(dir.path.resolve(name))) return false
                    is FileSystem.IDir -> if (!child.copy(dir.path.resolve(name), replace = true)) return false
                    else -> return false
                }
            }
            return true
        }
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
            val self = fs as InMemoryFileSystem
            val parent = self.parentDir(path) ?: return false
            if (parent.files.remove(path.fileName.toString()) == null) return false
            self.removed[path.toString()] = false
            return true
        }

        override fun move(path: Path, replace: Boolean): Boolean {
            val self = fs as InMemoryFileSystem
            val abs = self.toAbsoluteNormalized(path)
            val parent = self.parentDir(abs) ?: return false
            val existing = parent.files[abs.fileName.toString()]
            if (existing != null && !(replace && existing.isFile)) return false
            val data = readBytes()
            (existing as? FileSystem.IFile)?.delete()
            val file = self.createFile(abs) ?: return false
            file.writeBytes(data)
            return delete()
        }

        override fun copy(path: Path, replace: Boolean): Boolean {
            val self = fs as InMemoryFileSystem
            val abs = self.toAbsoluteNormalized(path)
            val parent = self.parentDir(abs) ?: return false
            val existing = parent.files[abs.fileName.toString()]
            if (existing != null && !(replace && existing.isFile)) return false
            val data = readBytes()
            (existing as? FileSystem.IFile)?.delete()
            val file = self.createFile(abs) ?: return false
            return file.writeBytes(data)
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
        val abs = toAbsoluteNormalized(path)
        if (open(abs) != null) return null // 已存在(文件或目录)→ 契约返回空
        val parentPath = abs.parent
        val parent = when {
            parentPath == null -> root
            recursive -> openOrCreateDir(parentPath, recursive = true)
            else -> open(parentPath) // 非递归:父目录必须已存在
        } as? IDir ?: return null
        removed.remove(abs.toString())
        val dir = IDir(this, abs)
        parent.files[abs.fileName.toString()] = dir
        return dir
    }

    override fun createFile(path: Path, recursive: Boolean): FileSystem.IFile? {
        // 与磁盘语义对齐:父目录缺失时非递归失败、递归自动补齐;只有根级路径直接落在 root。
        val abs = toAbsoluteNormalized(path)
        val parentPath = abs.parent
        val parent = when {
            parentPath == null -> root
            recursive -> openOrCreateDir(parentPath, recursive = true)
            else -> open(parentPath)
        } as? IDir ?: return null
        if (parent.files[abs.fileName.toString()] != null) return null
        removed.remove(abs.toString())
        val file = IFile(this, abs)
        parent.files[abs.fileName.toString()] = file
        return file
    }
}

/**
 * 分层文件系统:内存层 [top] 优先,未命中回落 [backing](通常为磁盘)。
 *
 * LSP 场景:打开的文档写入内存层(未保存内容即时可见),其余文件照常读盘,
 * 目录入口可列出磁盘成员。写入(create*)只落在内存层,允许遮挡 backing 的
 * 同名文件;内存层删除经 whiteout([InMemoryFileSystem.removed])阻断该路径
 * 回落,重建即解除。节点操作归属各自层:backing 节点的 open/create 系列只看磁盘。
 */
class OverlayFileSystem(private val top: FileSystem, private val backing: FileSystem) : FileSystem {
    private val removed: Map<String, Boolean>
        get() = (top as? InMemoryFileSystem)?.removed ?: emptyMap()

    /** 内存层已删除的路径(删除目录时含其子树)视为不存在,不回落 backing。 */
    private fun blocked(path: Path): Boolean {
        val abs = top.toAbsoluteNormalized(path).toString()
        removed[abs]?.let { return true }
        return removed.any { (p, isDir) -> isDir && abs.startsWith("$p/") }
    }

    override fun exists(path: Path): Boolean = !blocked(path) && (top.exists(path) || backing.exists(path))

    override fun accessible(path: Path): Boolean = !blocked(path) && (top.accessible(path) || backing.accessible(path))

    override fun toAbsoluteNormalized(path: Path): Path = top.toAbsoluteNormalized(path)

    override fun resolve(base: Path, relative: String): Path = top.resolve(base, relative)

    override fun open(path: Path): FileSystem.INode? = if (blocked(path)) null else top.open(path) ?: backing.open(path)

    override fun createDir(path: Path, recursive: Boolean): FileSystem.IDir? = top.createDir(path, recursive)

    override fun createFile(path: Path, recursive: Boolean): FileSystem.IFile? = top.createFile(path, recursive)
}
