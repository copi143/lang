package lumos

import lumos.entry.Compiler
import lumos.entry.lsp.LumosLanguageServer
import lumos.project.Manifest
import lumos.project.loader.ProjectLoader
import lumos.shared.diag.CompileError
import lumos.shared.diag.DiagnosticBag
import lumos.shared.fs.TempDirs
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 项目层与依赖库规范化:单次依赖遍历、typed 语境、严格清单、use :: 通配/转发、LSP 清单模式。 */
class ProjectTest {
    private fun project(vararg files: Pair<String, String>): Path {
        val d = TempDirs.create("lumos-project-")
        for ((p, t) in files) {
            val f = d.resolve(p)
            f.parent?.let { Files.createDirectories(it) }
            f.writeText(t)
        }
        return d
    }

    private fun loadManifest(d: Path): Manifest =
        assertNotNull(Manifest.load(d.resolve(Manifest.FILE_NAME), error = { throw IllegalStateException(it) }))

    private fun compileErrors(m: Manifest): List<String> =
        assertFailsWith<CompileError> { Compiler().emitLlvmFromManifest(m) }
            .diagnostics.filter { it.severity == lumos.shared.diag.Severity.Error }.map { it.message }

    private fun runManifest(m: Manifest, d: Path): String {
        val bin = d.resolve("out")
        Compiler().compileToBinary(m.src, bin, manifest = m)
        val p = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        check(code == 0) { "manifest program exit $code: $out" }
        return out
    }

    private fun libProject(appMain: String, libBody: String = "pub fun double(x: i32) -> i32 = x * 2\npub val E: i32 = 7\nfun hidden() -> i32 = 1\n"): Path =
        project(
            "lib/lumos.toml" to "src = \"math.lm\"\n[package]\nname = \"mathlib\"\n",
            "lib/math.lm" to libBody,
            "lumos.toml" to "src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n",
            "app/main.lm" to appMain,
        )

    @Test
    fun useGlobalWildcardAndPatternRename() {
        val d = libProject(
            """
            use ::mathlib.*
            use D* = ::mathlib.*
            act main() -> i32 {
                print(double(21))
                print(E)
                print(Ddouble(2))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("42\n7\n4\n", runManifest(loadManifest(d), d))
        // 后缀模式改名与 pub use :: 通配转发。
        val dSuffix = libProject(
            """
            use *V = ::mathlib.*
            act main() -> i32 {
                print(doubleV(21))
                print(EV)
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("42\n7\n", runManifest(loadManifest(dSuffix), dSuffix))
        // :: 只到 pub:包内可见的 hidden 不因通配进入文件根。
        val d2 = libProject(
            """
            use ::mathlib.*
            act main() -> i32 {
                print(hidden())
                return 0
            }
            """.trimIndent(),
        )
        assertTrue(compileErrors(loadManifest(d2)).any { it.contains("未定义的名字 hidden") })
    }

    @Test
    fun pubUseGlobalReExport() {
        val d = project(
            "lib/lumos.toml" to "src = \"math.lm\"\n[package]\nname = \"mathlib\"\n",
            "lib/math.lm" to "pub fun double(x: i32) -> i32 = x * 2\npub val E: i32 = 7\n",
            "lumos.toml" to "src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n",
            "app/agg.lm" to "pub use ::mathlib.double\npub use ::mathlib.*\n",
            "app/main.lm" to """
                use agg = "agg.lm"
                act main() -> i32 {
                    print(agg.double(21))
                    print(agg.E)
                    return 0
                }
            """.trimIndent(),
        )
        assertEquals("42\n7\n", runManifest(loadManifest(d), d))
        // 单名转发带别名时:本地别名可用,再导出名仍是目标名。
        val d2 = project(
            "lib/lumos.toml" to "src = \"math.lm\"\n[package]\nname = \"mathlib\"\n",
            "lib/math.lm" to "pub fun double(x: i32) -> i32 = x * 2\n",
            "lumos.toml" to "src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n",
            "app/agg.lm" to "pub use dbl = ::mathlib.double\npub fun via() -> i32 = dbl(3)\n",
            "app/main.lm" to """
                use agg = "agg.lm"
                act main() -> i32 {
                    print(agg.double(4))
                    print(agg.via())
                    return 0
                }
            """.trimIndent(),
        )
        assertEquals("8\n6\n", runManifest(loadManifest(d2), d2))
        // pub use ::alias.* 带模式改名:再导出名按模式改名。
        val d3 = project(
            "lib/lumos.toml" to "src = \"math.lm\"\n[package]\nname = \"mathlib\"\n",
            "lib/math.lm" to "pub fun double(x: i32) -> i32 = x * 2\npub val E: i32 = 7\n",
            "lumos.toml" to "src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n",
            "app/agg.lm" to "pub use M* = ::mathlib.*\n",
            "app/main.lm" to """
                use agg = "agg.lm"
                act main() -> i32 {
                    print(agg.Mdouble(21))
                    print(agg.ME)
                    return 0
                }
            """.trimIndent(),
        )
        assertEquals("42\n7\n", runManifest(loadManifest(d3), d3))
    }

    @Test
    fun globalUseAliasConflictsWithFileUse() {
        val d = project(
            "lib/lumos.toml" to "src = \"math.lm\"\n[package]\nname = \"mathlib\"\n",
            "lib/math.lm" to "pub fun double(x: i32) -> i32 = x * 2\n",
            "lumos.toml" to "src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n",
            "app/dep.lm" to "pub fun f() -> i32 = 1\n",
            "app/main.lm" to """
                use x = "dep.lm"
                use x = ::mathlib.double
                act main() -> i32 { return 0 }
            """.trimIndent(),
        )
        assertTrue(compileErrors(loadManifest(d)).any { it.contains("重复的别名 x") })
        // 反向顺序同样点名。
        d.resolve("app/main.lm").writeText(
            """
            use x = ::mathlib.double
            use x = "dep.lm"
            act main() -> i32 { return 0 }
            """.trimIndent(),
        )
        assertTrue(compileErrors(loadManifest(d)).any { it.contains("重复的别名 x") })
    }

    @Test
    fun dependencyLumosGateAndCycleChain() {
        val d = project(
            "lib/lumos.toml" to "src = \"math.lm\"\n[package]\nname = \"mathlib\"\nlumos = \"0.1\"\n",
            "lib/math.lm" to "pub fun double(x: i32) -> i32 = x * 2\n",
            "lumos.toml" to "src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n",
            "app/main.lm" to "act main() -> i32 { return 0 }\n",
        )
        val errs = compileErrors(loadManifest(d))
        assertTrue(errs.any { it.contains("本编译器早于 lumos 0.1") && it.contains("mathlib") }, errs.joinToString("\n"))

        val c = project(
            "a/lumos.toml" to "src = \"a.lm\"\n[package]\nname = \"a\"\n[deps]\nb = { path = \"../b\" }\n",
            "a/a.lm" to "act main() -> i32 { return 0 }\n",
            "b/lumos.toml" to "src = \"b.lm\"\n[package]\nname = \"b\"\n[deps]\na = { path = \"../a\" }\n",
            "b/b.lm" to "pub fun f() -> i32 = 1\n",
        )
        val cycleErrs = compileErrors(loadManifest(c.resolve("a")))
        assertTrue(cycleErrs.any { it.contains("清单依赖环") && it.contains("a → b → a") }, cycleErrs.joinToString("\n"))
    }

    @Test
    fun diamondDependencyLoadedOnce() {
        val d = project(
            "common/lumos.toml" to "src = \"common.lm\"\n[package]\nname = \"common\"\n",
            "common/common.lm" to "pub fun f() -> i32 = 1\n",
            "left/lumos.toml" to "src = \"left.lm\"\n[package]\nname = \"left\"\n[deps]\ncommon = { path = \"../common\" }\n",
            "left/left.lm" to "pub fun l() -> i32 = ::common.f()\n",
            "right/lumos.toml" to "src = \"right.lm\"\n[package]\nname = \"right\"\n[deps]\ncommon = { path = \"../common\" }\n",
            "right/right.lm" to "pub fun r() -> i32 = ::common.f()\n",
            "lumos.toml" to "src = \"app\"\n[deps]\nleft = { path = \"left\" }\nright = { path = \"right\" }\n",
            "app/main.lm" to "act main() -> i32 { print(::left.l() + ::right.r()) ; return 0 }\n",
        )
        val m = loadManifest(d)
        val bag = DiagnosticBag()
        val loaded = ProjectLoader().loadManifest(m, bag)
        assertTrue(bag.all.isEmpty(), bag.all.joinToString("\n"))
        assertEquals(4, loaded.context.graph.packages.size)
        assertEquals(4, loaded.context.graph.order.size)
        assertEquals(loaded.context.graph.root, loaded.context.graph.order.last())
        assertEquals("2\n", runManifest(m, d))
        // 类型化语境:文件归属、全局根与包预导入按包查询。
        val mainKey = d.resolve("app/main.lm").toAbsolutePath().normalize().toString()
        val leftKey = d.resolve("left/left.lm").toAbsolutePath().normalize().toString()
        val rootPkg = loaded.context.packageOf(mainKey)
        val leftPkg = loaded.context.packageOf(leftKey)
        assertNotNull(rootPkg)
        assertNotNull(leftPkg)
        assertTrue(rootPkg != leftPkg)
        assertTrue(loaded.context.rootsFor(mainKey).containsKey("left"))
        assertTrue(loaded.context.rootsFor(leftKey).containsKey("common"))
    }

    @Test
    fun diamondInvalidManifestReportedOnce() {
        val d = project(
            "common/lumos.toml" to "src = \"missing.lm\"\n[package]\nname = \"common\"\n",
            "left/lumos.toml" to "src = \"left.lm\"\n[package]\nname = \"left\"\n[deps]\ncommon = { path = \"../common\" }\n",
            "left/left.lm" to "pub fun l() -> i32 = 1\n",
            "right/lumos.toml" to "src = \"right.lm\"\n[package]\nname = \"right\"\n[deps]\ncommon = { path = \"../common\" }\n",
            "right/right.lm" to "pub fun r() -> i32 = 2\n",
            "lumos.toml" to "src = \"app\"\n[deps]\nleft = { path = \"left\" }\nright = { path = \"right\" }\n",
            "app/main.lm" to "act main() -> i32 { return 0 }\n",
        )
        val bag = DiagnosticBag()
        ProjectLoader(lenient = true).loadManifest(loadManifest(d), bag)
        val missing = bag.all.filter { it.message.contains("src 不存在") }
        assertEquals(1, missing.size, bag.all.joinToString("\n") { it.message })
    }

    @Test
    fun manifestDirectoryEntryRequiresMain() {
        val d = project(
            "app/other.lm" to "pub fun f() -> i32 = 1\n",
            "lumos.toml" to "src = \"app\"\n",
        )
        val errs = compileErrors(loadManifest(d))
        assertTrue(errs.any { it.contains("缺 main.lm") }, errs.joinToString("\n"))
    }

    @Test
    fun manifestStrictValidation() {
        val d = project(
            "outside.lm" to "// outside\n",
            "lumos.toml" to "src = \"../outside.lm\"\n",
        )
        val errs = mutableListOf<String>()
        assertTrue(Manifest.load(d.resolve(Manifest.FILE_NAME), { errs += it }) == null)
        assertTrue(errs.any { it.contains("src 必须位于包根目录内") }, errs.joinToString("\n"))

        fun loadErr(text: String, expect: String) {
            val dir = project("x.lm" to "// x\n", "lumos.toml" to text)
            val e = mutableListOf<String>()
            assertTrue(Manifest.load(dir.resolve(Manifest.FILE_NAME), { e += it }) == null)
            assertTrue(e.any { it.contains(expect) }, e.joinToString("\n"))
        }
        loadErr("src = \"x.lm\"\n[build]\nout = \"bin\"\n", "尚未实施")
        loadErr("src = \"x.lm\"\n[dev-dependencies]\nx = \"1.0\"\n", "尚未实施")
        loadErr("src = \"x.lm\"\n[workspace]\nmembers = [\"a\"]\n", "尚未实施")
        loadErr("src = \"x.lm\"\n[prelude]\n+ = \"::std\"\n", "尚未实施")
        loadErr("src = \"x.lm\"\n[deps]\n- = \"1.0\"\n", "别名必须是标识符形态")
        loadErr("src = \"x.lm\"\n[deps]\n-bad = \"1.0\"\n", "别名必须是标识符形态")
    }

    @Test
    fun lspManifestModeAndColonColonCompletion() {
        val f = LspTestFixture("project-lsp")
        Files.createDirectories(f.dir.resolve("lib/src/collections"))
        Files.createDirectories(f.dir.resolve("app"))
        f.dir.resolve("lib/lumos.toml").writeText("src = \"src\"\n[package]\nname = \"mathlib\"\n")
        f.dir.resolve("lib/src/math.lm").writeText("pub fun double(x: i32) -> i32 = x * 2\npub val E: i32 = 7\n")
        f.dir.resolve("lib/src/collections/vec.lm").writeText("pub fun answer() -> i32 = 42\n")
        f.dir.resolve("lumos.toml").writeText("src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n")
        val main = """
            act main() -> i32 {
                print(::mathlib.double(21))
                return 0
            }
        """.trimIndent()
        f.open("app/main.lm", main)
        f.flush()
        val diags = f.lastFor(f.uri("app/main.lm"))?.diagnostics.orEmpty()
        assertTrue(diags.isEmpty(), diags.joinToString("\n") { it.message.left })

        fun completeAfter(marker: String): List<String> {
            val src = "act main() -> i32 {\n    val x = $marker\n    return 0\n}\n"
            f.change("app/main.lm", src)
            val idx = src.indexOf(marker) + marker.length
            var line = 0
            var col = 0
            for (i in 0 until idx) {
                if (src[i] == '\n') { line++; col = 0 } else col++
            }
            val params = CompletionParams(TextDocumentIdentifier(f.uri("app/main.lm")), Position(line, col))
            return f.server.textDocumentService.completion(params).get().left.map { it.label }
        }
        assertTrue("mathlib" in completeAfter("::"), ":: 根别名补全")
        assertTrue("double" in completeAfter("::mathlib."), ":: 模块导出补全")
        assertTrue("collections" in completeAfter("::mathlib."), ":: 子模块补全")
        assertTrue("vec" in completeAfter("::mathlib.collections."), ":: 子模块导航补全")
        assertTrue("answer" in completeAfter("::mathlib.collections.vec."), ":: 多段子模块导出补全")
        assertTrue("double" in completeAfter("::mathlib.dou"), ":: 前缀过滤")
    }

    @Test
    fun namedGlobalImportsResolveAtDecl() {
        // 具名 :: 导入在声明处解析:模块别名、成员别名与 pub use 转发可达时照常编译运行。
        val d = project(
            "lumos.toml" to "src = \"app\"\n[deps]\nstd = \"default\"\n",
            "app/main.lm" to """
                use ::std.text
                use c = ::std.collections
                use trim = ::std.text.trim_start
                pub use gcd = ::std.math.gcd
                act main() -> i32 {
                    print(c.sum(#[1, 2, 3]))
                    print(gcd(12, 18))
                    return 0
                }
            """.trimIndent() + "\n",
        )
        assertEquals("6\n6\n", runManifest(loadManifest(d), d))
    }

    @Test
    fun unreachableNamedGlobalImportsAreReportedAtDecl() {
        // 没被使用的别名同样在 use 处点名(此前要等到使用处才以「未定义的名字」出现):
        // 不存在的模块、不存在的成员、没声明的依赖别名、跨包指向 prv 成员。
        for ((body, path) in listOf(
            "use ::std.nosuch" to "std.nosuch",
            "use t = ::std.text.nosuch" to "std.text.nosuch",
            "use t = ::nosuchdep.thing" to "nosuchdep.thing",
        )) {
            val d = project(
                "lumos.toml" to "src = \"app\"\n[deps]\nstd = \"default\"\n",
                "app/main.lm" to "$body\nact main() -> i32 { return 0 }\n",
            )
            val errors = assertFailsWith<CompileError> { Compiler().emitLlvmFromManifest(loadManifest(d)) }.diagnostics
                .filter { it.severity == lumos.shared.diag.Severity.Error }
            val hit = errors.single { ":: 路径不可达:$path" in it.message }
            assertEquals(1, hit.span.line, "在 use 声明所在行点名:$path → ${errors.map { it.message }}")
        }
        // 跨包指向 prv 成员:原因写明级别
        val prv = project(
            "lumos.toml" to "src = \"app\"\n[deps]\nstd = \"default\"\n",
            "app/main.lm" to "use a = ::std.io.allocPage\nact main() -> i32 { return 0 }\n",
        )
        val prvError = compileErrors(loadManifest(prv)).single()
        assertTrue(":: 路径不可达:std.io.allocPage" in prvError && "文件私有" in prvError, prvError)
        // 编辑器里同样在 use 行出诊断
        val f = LspTestFixture("project-lsp-imports")
        Files.createDirectories(f.dir.resolve("app"))
        f.dir.resolve("lumos.toml").writeText("src = \"app\"\n[deps]\nstd = \"default\"\n")
        f.open("app/main.lm", "use t = ::std.text.nosuch\nact main() -> i32 { return 0 }\n")
        f.flush()
        val diags = f.lastFor(f.uri("app/main.lm"))?.diagnostics.orEmpty()
        assertTrue(
            diags.any { it.range.start.line == 0 && (it.message.left ?: "").contains(":: 路径不可达:std.text.nosuch") },
            diags.joinToString { it.message.left },
        )
    }

    @Test
    fun unreachableImportsInDependenciesAndPreludeAreReported() {
        // 依赖库文件里的悬空导入:入口没有使用任何相关名字,同样点名
        val lib = project(
            "lib/lumos.toml" to "src = \"math.lm\"\n[package]\nname = \"mathlib\"\n",
            "lib/math.lm" to "use x = ::std.nosuch\npub fun double(x: i32) -> i32 = x * 2\n",
            "lumos.toml" to "src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n",
            "app/main.lm" to "use d = ::mathlib.double\nact main() -> i32 { print(d(21)); return 0 }\n",
        )
        val libErrors = assertFailsWith<CompileError> { Compiler().emitLlvmFromManifest(loadManifest(lib)) }.diagnostics
            .filter { it.severity == lumos.shared.diag.Severity.Error }
        assertTrue(libErrors.any { ":: 路径不可达:std.nosuch" in it.message }, libErrors.joinToString { it.message })
        // 清单 [prelude] 的别名是同一条规则:目标不可达即点名
        val prelude = project(
            "lumos.toml" to "src = \"app\"\n[deps]\nstd = \"default\"\n[prelude]\ntotal = \"::std.collections.nosuch\"\n",
            "app/main.lm" to "act main() -> i32 { return 0 }\n",
        )
        val preludeError = compileErrors(loadManifest(prelude)).single()
        assertTrue("清单 [prelude] 的别名 total 不可达:std.collections.nosuch" in preludeError, preludeError)
    }
}
