package lumos.shared.fs

import java.nio.file.Path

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
    fun openOrCreateDir(path: Path, recursive: Boolean = false): IDir? =
        (open(path) ?: createDir(path, recursive))?.asDir

    /** 打开文件，不存在则创建 */
    fun openOrCreateFile(path: Path, recursive: Boolean = false): IFile? =
        (open(path) ?: createFile(path, recursive))?.asFile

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
