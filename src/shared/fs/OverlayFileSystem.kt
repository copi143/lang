package lumos.shared.fs

import java.nio.file.Path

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
