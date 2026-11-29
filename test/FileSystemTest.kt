package lumos

import lumos.shared.fs.InMemoryFileSystem
import lumos.shared.fs.OverlayFileSystem
import lumos.shared.fs.RealFileSystem
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FileSystem 契约:内存 FS 的创建/删除/移动/拷贝语义、分层 FS 的回落与遮挡、磁盘 FS 的活值。 */
class FileSystemTest {
    // ---------- InMemoryFileSystem ----------

    @Test
    fun inMemoryCreateDirHonorsRecursiveAndContract() {
        val fs = InMemoryFileSystem()
        val p = Path.of("/a/b/c")
        assertNull(fs.createDir(p)) // 非递归:父目录缺失即失败
        assertNotNull(fs.createDir(p, recursive = true))
        assertNull(fs.createDir(p, recursive = true)) // 已存在 → 空(契约)
    }

    @Test
    fun inMemoryCreateFileRequiresParent() {
        val fs = InMemoryFileSystem()
        assertNull(fs.createFile(Path.of("/a/f.lm"))) // 父目录缺失
        assertNotNull(fs.createDir(Path.of("/a")))
        assertNotNull(fs.createFile(Path.of("/a/f.lm")))
        assertNull(fs.createFile(Path.of("/a/f.lm"))) // 已存在 → 空
    }

    @Test
    fun inMemoryDeleteUnlinks() {
        val fs = InMemoryFileSystem()
        val f = fs.openOrCreateFile(Path.of("/x/f.lm"), recursive = true)!!
        assertTrue(f.delete())
        assertNull(fs.open(Path.of("/x/f.lm")))
        assertFalse(f.delete()) // 已删除再删失败
        val d = fs.open(Path.of("/x"))!!.asDir!!
        assertTrue(d.delete()) // 空目录可删
        assertNull(fs.open(Path.of("/x")))
    }

    @Test
    fun inMemoryDirDeleteNeedsRecursiveWhenNotEmpty() {
        val fs = InMemoryFileSystem()
        fs.openOrCreateFile(Path.of("/x/f.lm"), recursive = true)
        val d = fs.open(Path.of("/x"))!!.asDir!!
        assertFalse(d.delete())
        assertTrue(d.delete(recursive = true))
        assertNull(fs.open(Path.of("/x/f.lm")))
        assertNull(fs.open(Path.of("/x")))
    }

    @Test
    fun inMemoryFileMoveAndCopy() {
        val fs = InMemoryFileSystem()
        val f = fs.openOrCreateFile(Path.of("/x/a.lm"), recursive = true)!!
        f.writeText("hi")
        assertNotNull(fs.createDir(Path.of("/y")))
        assertTrue(f.copy(Path.of("/y/b.lm")))
        assertEquals("hi", fs.open(Path.of("/y/b.lm"))!!.asFile!!.readText())
        assertFalse(f.move(Path.of("/nope/c.lm"))) // 目标父目录缺失:失败且源保留
        assertEquals("hi", fs.open(Path.of("/x/a.lm"))!!.asFile!!.readText())
        assertTrue(f.move(Path.of("/x/c.lm")))
        assertNull(fs.open(Path.of("/x/a.lm")))
        assertEquals("hi", fs.open(Path.of("/x/c.lm"))!!.asFile!!.readText())
    }

    @Test
    fun inMemoryMoveReplaceOverwritesExistingFile() {
        val fs = InMemoryFileSystem()
        val src = fs.openOrCreateFile(Path.of("/s/a.lm"), recursive = true)!!
        src.writeText("src")
        val dst = fs.openOrCreateFile(Path.of("/s/b.lm"), recursive = true)!!
        dst.writeText("dst")
        assertTrue(src.move(Path.of("/s/b.lm"), replace = true))
        assertEquals("src", fs.open(Path.of("/s/b.lm"))!!.asFile!!.readText())
        assertNull(fs.open(Path.of("/s/a.lm")))
    }

    @Test
    fun inMemoryDirCopyDuplicatesTree() {
        val fs = InMemoryFileSystem()
        fs.openOrCreateFile(Path.of("/x/sub/f.lm"), recursive = true)!!.writeText("v")
        val d = fs.open(Path.of("/x"))!!.asDir!!
        assertTrue(d.copy(Path.of("/z"), replace = false))
        assertEquals("v", fs.open(Path.of("/z/sub/f.lm"))!!.asFile!!.readText())
        assertEquals("v", fs.open(Path.of("/x/sub/f.lm"))!!.asFile!!.readText()) // 源不受影响
    }

    // ---------- OverlayFileSystem ----------

    @Test
    fun overlayFallsThroughToBackingAndShadows() {
        val dir = Files.createTempDirectory("langov")
        val dep = dir.resolve("dep.lm")
        dep.toFile().writeText("disk")
        val top = InMemoryFileSystem()
        val fs = OverlayFileSystem(top, RealFileSystem())
        // 未在内存层:回落磁盘
        assertTrue(fs.exists(dep))
        assertEquals("disk", fs.open(dep)!!.asFile!!.readText())
        // 内存层写入遮挡磁盘(打开文档场景)
        top.openOrCreateFile(dep, recursive = true)!!.writeText("memory")
        assertEquals("memory", fs.open(dep)!!.asFile!!.readText())
        // 写入只落内存层,backing 原文不变
        assertEquals("disk", RealFileSystem().open(dep)!!.asFile!!.readText())
    }

    @Test
    fun overlayDeleteBlocksFallThroughUntilRecreated() {
        val dir = Files.createTempDirectory("langov2")
        val p = dir.resolve("f.lm")
        p.toFile().writeText("disk")
        val top = InMemoryFileSystem()
        val fs = OverlayFileSystem(top, RealFileSystem())
        top.openOrCreateFile(p, recursive = true)!!.writeText("memory")
        assertEquals("memory", fs.open(p)!!.asFile!!.readText())
        // 删除内存层 → whiteout:不再回落磁盘
        assertTrue(top.open(p)!!.asFile!!.delete())
        assertNull(fs.open(p))
        assertFalse(fs.exists(p))
        // 重建即解除
        top.openOrCreateFile(p, recursive = true)!!.writeText("remade")
        assertEquals("remade", fs.open(p)!!.asFile!!.readText())
    }

    @Test
    fun overlayListsDirectoriesFromBacking() {
        val dir = Files.createTempDirectory("langov3")
        dir.resolve("a.lm").toFile().writeText("A")
        val fs = OverlayFileSystem(InMemoryFileSystem(), RealFileSystem())
        assertEquals(listOf("a.lm"), fs.open(dir)!!.asDir!!.listNames())
    }

    // ---------- RealFileSystem ----------

    @Test
    fun realFileSizeIsLive() {
        val dir = Files.createTempDirectory("langfs")
        val p = dir.resolve("f.txt")
        p.toFile().writeText("12345")
        val file = RealFileSystem().open(p)!!.asFile!!
        assertEquals(5, file.size)
        p.toFile().writeText("1234567")
        assertEquals(7, file.size) // 不重开节点也读到新值
    }

    @Test
    fun realFileDelete() {
        val dir = Files.createTempDirectory("langfs2")
        val p = dir.resolve("f.txt")
        p.toFile().writeText("x")
        val file = RealFileSystem().open(p)!!.asFile!!
        assertTrue(file.delete())
        assertFalse(Files.exists(p))
        assertFalse(file.delete()) // 幂等失败
    }
}
