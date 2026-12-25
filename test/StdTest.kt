package lumos

import lumos.entry.Compiler
import lumos.project.Manifest
import lumos.project.loader.ProjectLoader
import lumos.shared.diag.DiagnosticBag
import lumos.shared.fs.InMemoryFileSystem
import lumos.shared.fs.OverlayFileSystem
import lumos.shared.fs.RealFileSystem
import lumos.shared.fs.TempDirs
import lumos.shared.target.Target
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 随编译器分发的 resources/std 标准库包：清单解析、模块导入与端到端运行。 */
class StdTest {
    private fun project(vararg files: Pair<String, String>): Path {
        val d = TempDirs.create("lumos-std-")
        for ((p, t) in files) {
            val f = d.resolve(p)
            f.parent?.let { Files.createDirectories(it) }
            f.writeText(t)
        }
        return d
    }

    private fun loadManifest(d: Path): Manifest =
        assertNotNull(Manifest.load(d.resolve(Manifest.FILE_NAME), error = { throw IllegalStateException(it) }))

    private fun runManifest(m: Manifest, d: Path): String {
        val bin = d.resolve("out")
        Compiler().compileToBinary(m.src, bin, manifest = m)
        val p = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        check(code == 0) { "std program exit $code: $out" }
        return out
    }

    @Test
    fun manifestDefaultStd() {
        val d = project(
            "main.lm" to "act main() -> i32 { return 0 }\n",
            Manifest.FILE_NAME to "src = \"main.lm\"\n[deps]\nstd = \"default\"\n",
        )
        val m = loadManifest(d)
        assertEquals(Manifest.Dep.Bundled, m.deps["std"])
    }

    private fun writeProject(fs: lumos.shared.fs.FileSystem, root: Path) {
        fs.openOrCreateDir(root.resolve("app"), recursive = true)
        fs.openOrCreateFile(root.resolve(Manifest.FILE_NAME), recursive = true)!!
            .writeText("src = \"app\"\n[deps]\nstd = \"default\"\n")
        fs.openOrCreateFile(root.resolve("app/main.lm"), recursive = true)!!
            .writeText("use ::std.sys\nact main() -> i32 { print(sys.getpid() >= 1) ; return 0 }\n")
    }

    @Test
    fun bundledStdWorksWithInMemoryFs() {
        val fs = InMemoryFileSystem()
        val root = Path.of("/proj")
        writeProject(fs, root)
        val m = assertNotNull(Manifest.load(root.resolve(Manifest.FILE_NAME), { throw IllegalStateException(it) }, fs))
        val bag = DiagnosticBag()
        val loaded = ProjectLoader(fs).loadManifest(m, bag)
        assertTrue(bag.all.isEmpty(), bag.all.joinToString("\n") { it.message })
        assertEquals(2, loaded.context.graph.packages.size)
    }

    @Test
    fun bundledStdWorksWithOverlayFs() {
        val fs = OverlayFileSystem(InMemoryFileSystem(), RealFileSystem())
        val root = Path.of("/proj")
        writeProject(fs, root)
        val m = assertNotNull(Manifest.load(root.resolve(Manifest.FILE_NAME), { throw IllegalStateException(it) }, fs))
        val bag = DiagnosticBag()
        val loaded = ProjectLoader(fs).loadManifest(m, bag)
        assertTrue(bag.all.isEmpty(), bag.all.joinToString("\n") { it.message })
        assertEquals(2, loaded.context.graph.packages.size)
    }

    @Test
    fun bundledStdSysGatedOffNonAmd64() {
        val d = project(
            Manifest.FILE_NAME to "src = \"app\"\narch = \"arm64\"\n[deps]\nstd = \"default\"\n",
            "app/main.lm" to "act main() -> i32 { return 0 }\n",
        )
        val target = Target.resolve("arm64", "linux+glibc") { throw IllegalStateException(it) }!!
        val ir = Compiler(target = target).emitLlvmFromManifest(loadManifest(d))
        assertTrue("define" in ir)
    }

    @Test
    fun bundledStdEndToEnd() {
        val d = project(
            Manifest.FILE_NAME to "src = \"app\"\n[deps]\nstd = \"default\"\n",
            "app/main.lm" to """
                use ::std.sys
                act main() -> i32 {
                    print(sys.getpid() >= 1)
                    print(sys.getppid() >= 0)
                    print(sys.gettid() >= 1)
                    print(sys.getuid() >= 0)
                    print(sys.geteuid() >= 0)
                    print(sys.getgid() >= 0)
                    print(sys.getegid() >= 0)
                    print(sys.sched_yield() or 1'u64)
                    print(sys.write(-1, 0, 0) or 999'u64)
                    print(sys.write(-1, 0, 0) or (sys.errorCode(e) to u64))
                    print(sys.close(-1) or 999'u64)
                    val badFd: i32 = -1
                    val rawErr = sys.raw(1, badFd to u64, 0, 0, 0, 0, 0)
                    print(sys.isError(rawErr))
                    print(sys.errnoOf(rawErr))
                    val addr = sys.mmap(0, 4096, sys.PROT_READ | sys.PROT_WRITE, sys.MAP_PRIVATE | sys.MAP_ANONYMOUS, -1, 0) or 0'u64
                    print(addr != 0)
                    print(sys.munmap(addr, 4096) or 1'u64)
                    print(sys.O_RDONLY)
                    print(sys.AT_FDCWD)
                    return 0
                }
            """.trimIndent() + "\n",
        )
        assertEquals(
            "1\n1\n1\n1\n1\n1\n1\n0\n999\n9\n999\n1\n9\n1\n0\n0\n-100\n",
            runManifest(loadManifest(d), d),
        )
    }
}
