package lumos.shared.fs

import java.nio.file.Path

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

        override fun list(): List<Path> = files.map { it.value.path }

        override fun openAll(): List<FileSystem.INode> = files.values.toList()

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
