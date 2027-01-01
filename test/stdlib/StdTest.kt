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

    private fun runManifest(m: Manifest, d: Path, input: String = ""): String {
        val bin = d.resolve("out")
        Compiler().compileToBinary(m.src, bin, manifest = m)
        val p = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
        p.outputStream.use { it.write(input.toByteArray()) }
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

    @Test
    fun bundledStdTextMathCollectionsPathFmtRandom() {
        val d = project(
            Manifest.FILE_NAME to "src = \"app\"\n[deps]\nstd = \"default\"\n",
            "app/main.lm" to """
                use ::std.text
                use ::std.math
                use ::std.collections
                use ::std.path
                use ::std.fmt
                use ::std.random

                act main() -> i32 {
                    print(text.is_empty(""))
                    print(text.is_empty("x"))
                    print(text.trim_start("  hi "))
                    print(text.trim_end("  hi "))
                    print(text.trim_start(" \t\nx"))
                    print(text.trim_end("x \r\n"))
                    val parts = text.split("a,b,c", ",")
                    print(len(parts))
                    print(text.joinStrings(parts, "-"))
                    val emptyParts = text.split("", ",")
                    print(len(emptyParts))
                    print(emptyParts[0] == "")
                    val trailing = text.split("a,b,", ",")
                    print(len(trailing))
                    print(trailing[2] == "")
                    val ls = text.lines("a\r\nb\n")
                    print(len(ls))
                    print(ls[0])
                    print(ls[1])
                    print(text.replace("a-b-a", "a", "X"))
                    print(text.replace("aaa", "aa", "b"))
                    print(text.repeat("ab", 3))
                    print(text.repeat("x", 0) == "")
                    print(text.pad_left("7", 3, '0))
                    print(text.pad_right("x", 3, '.))
                    print(text.count("banana", "an"))
                    print(text.compare("a", "b"))
                    print(text.compare("abc", "abc"))
                    print(text.is_digit('7))
                    print(text.is_alpha('A))
                    print(text.is_alnum('9))
                    print(text.is_space(\'20))
                    print(math.gcd(12, 18))
                    print(math.gcd(-12, 18))
                    print(math.lcm(4, 6))
                    print(math.pow(2, 10))
                    print(math.pow(2, -1))
                    print(math.clamp(15, 0, 10))
                    print(math.clamp(-5, 0, 10))
                    print(math.sign(-7))
                    print(math.sign(0))
                    print(math.is_even(4))
                    print(math.is_odd(5))
                    print(math.is_prime(97))
                    print(math.is_prime(1))
                    print(math.gcd64(-12'i64, 18'i64))
                    print(math.lcm64(4'i64, 6'i64))
                    print(math.pow64(2'i64, 10))
                    print(math.clamp64(15'i64, 0'i64, 10'i64))
                    var xs = collections.newList()
                    print(collections.listIsEmpty(xs))
                    collections.listPush(xs, 3)
                    collections.listPush(xs, 1)
                    collections.listPush(xs, 2)
                    collections.listSort(xs)
                    print(collections.listGet(xs, 0) or -1)
                    print(collections.listGet(xs, 2) or -1)
                    print(collections.listPop(xs) or -1)
                    collections.listSet(xs, 0, 9) or ()
                    print(collections.listContains(xs, 9))
                    print(collections.listIndexOf(xs, 2))
                    collections.listReverse(xs)
                    print(collections.listGet(xs, 0) or -1)
                    print(collections.sum(collections.listToArray(xs)))
                    var ys = collections.listFromArray(#[5, 4, 3])
                    collections.listSort(ys)
                    print(collections.listGet(ys, 0) or -1)
                    collections.listClear(ys)
                    print(collections.listPop(ys) or -1)
                    print(collections.listGet(ys, 0) or -1)
                    print(collections.sum(#[1, 2, 3, 4]))
                    print(collections.contains(#[1, 2, 3], 2))
                    print(collections.indexOf(#[1, 2, 3], 3))
                    print(collections.reverse(#[1, 2, 3])[0])
                    print(collections.sort(#[3, 1, 2])[0])
                    print(path.is_absolute("/a"))
                    print(path.is_absolute("a"))
                    print(path.basename("/a/b/c.txt"))
                    print(path.basename("/"))
                    print(path.basename("a/"))
                    print(path.dirname("/a/b/c.txt"))
                    print(path.dirname("c.txt"))
                    print(path.dirname("/"))
                    print(path.extension("a.tar.gz"))
                    print(path.extension(".bashrc") == "")
                    print(path.stem("a.tar.gz"))
                    print(path.stem(".bashrc"))
                    print(path.join("/a", "b"))
                    print(path.join("/a/", "b"))
                    print(path.join("/a", "/b"))
                    print(path.join("", "b"))
                    print(fmt.boolToString(true))
                    print(fmt.i32ToString(-123))
                    print(fmt.i32ToString(0))
                    print(fmt.i64ToString(-9223372036854775807'i64 - 1'i64))
                    print(fmt.u64ToString(0'u64 - 1'u64))
                    print(fmt.hexU64(255'u64))
                    print(fmt.hexU32(16'u32))
                    print(fmt.binU64(10'u64))
                    print(fmt.octU64(8'u64))
                    var r1 = random.seed(42'u64)
                    var r2 = random.seed(42'u64)
                    print(random.nextU64(r1) == random.nextU64(r2))
                    print(random.nextU64(r1) != 0'u64)
                    print(random.nextI32(r1) >= 0)
                    print(random.nextBool(r1))
                    print(random.nextRange(r1, 1, 10) >= 1)
                    var sh = #[1, 2, 3, 4, 5]
                    random.shuffle(r1, sh)
                    print(collections.sum(sh))
                    return 0
                }
            """.trimIndent() + "\n",
        )
        assertEquals(
            "1\n0\nhi \n  hi\nx\nx\n3\na-b-c\n1\n1\n3\n1\n2\na\nb\nX-b-X\nba\nababab\n1\n007\nx..\n2\n-1\n0\n1\n1\n1\n1\n6\n6\n12\n1024\n0\n10\n0\n-1\n0\n1\n1\n1\n0\n6\n12\n1024\n10\n1\n1\n3\n3\n1\n1\n2\n11\n3\n-1\n-1\n10\n1\n2\n3\n1\n1\n0\nc.txt\n/\na\n/a/b\n.\n/\ngz\n1\na.tar\n.bashrc\n/a/b\n/a/b\n/b\nb\ntrue\n-123\n0\n-9223372036854775808\n18446744073709551615\nff\n10\n1010\n10\n1\n1\n1\n0\n1\n15\n",
            runManifest(loadManifest(d), d),
        )
    }

    @Test
    fun bundledStdTextUtf8SplitAndLines() {
        val d = project(
            Manifest.FILE_NAME to "src = \"app\"\n[deps]\nstd = \"default\"\n",
            "app/main.lm" to """
                use ::std.text
                act main -> i32 {
                    val p = text.split("中,文,中", ",")
                    print(len(p))
                    print(p[0])
                    print(p[1])
                    print(p[2])
                    val q = text.split("中文分隔文", "分隔")
                    print(len(q))
                    print(q[0])
                    print(q[1])
                    val e = text.split("中文", "")
                    print(len(e))
                    print(e[0])
                    val l = text.lines("中\r\n文\n\n")
                    print(len(l))
                    print(l[0])
                    print(l[1])
                    print(len(l[2]))
                    return 0
                }
            """.trimIndent() + "\n",
        )
        assertEquals(
            "3\n中\n文\n中\n2\n中文\n文\n1\n中文\n3\n中\n文\n0\n",
            runManifest(loadManifest(d), d),
        )
    }

    @Test
    fun bundledStdIoFsTime() {
        val d = project(
            Manifest.FILE_NAME to "src = \"app\"\n[deps]\nstd = \"default\"\n",
            "app/main.lm" to "act main() -> i32 { return 0 }\n",
        )
        val base = d.toString().replace("\\", "\\\\")
        val dir = d.resolve("dir").toString().replace("\\", "\\\\")
        val file = d.resolve("data.txt").toString().replace("\\", "\\\\")
        val file2 = d.resolve("data2.txt").toString().replace("\\", "\\\\")
        d.resolve("app/main.lm").writeText(
            """
                use ::std.io
                use ::std.fs
                use ::std.time

                act main() -> i32 {
                    val base = "$base"
                    val dir = "$dir"
                    val file = "$file"
                    val file2 = "$file2"
                    fs.writeFile(file, "hello\nworld") or ()
                    print(fs.exists(file))
                    print(fs.readFile(file) or "ERR")
                    fs.appendFile(file, "-tail") or ()
                    print(fs.readFile(file) or "ERR")
                    fs.renamePath(file, file2) or ()
                    print(fs.exists(file))
                    print(fs.exists(file2))
                    fs.remove(file2) or ()
                    print(fs.exists(file2))
                    fs.makeDir(dir, 493) or ()
                    print(fs.exists(dir))
                    fs.changeDir(dir) or ()
                    fs.writeFile("rel.txt", "rel") or ()
                    print(fs.readFile("rel.txt") or "ERR")
                    print(len(fs.cwd() or "") > 0)
                    fs.changeDir(base) or ()
                    fs.remove(dir + "/rel.txt") or ()
                    fs.removeDir(dir) or ()
                    print(fs.exists(dir))
                    io.writeString(1, "io-ok\n") or ()
                    io.writeLine(1, "line-ok") or ()
                    print(io.readString(0, 5) or "ERR")
                    print(io.readLine(0) or "ERR")
                    print(io.readLine(0) or "ERR")
                    print((time.nowNanos() or 0'i64) > 0'i64)
                    print((time.monotonicNanos() or 0'i64) >= 0'i64)
                    print((time.nowMillis() or 0'i64) > 0'i64)
                    print((time.monotonicMillis() or 0'i64) >= 0'i64)
                    time.sleepMillis(1) or ()
                    return 0
                }
            """.trimIndent() + "\n",
        )
        assertEquals(
            "1\nhello\nworld\nhello\nworld-tail\n0\n1\n0\n1\nrel\n1\n0\nio-ok\nline-ok\nabcde\n\nline2\n1\n1\n1\n1\n",
            runManifest(loadManifest(d), d, "abcde\nline2\n"),
        )
    }
}
