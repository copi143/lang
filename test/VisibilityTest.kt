package lumos

import lumos.entry.Compiler
import lumos.project.Manifest
import lumos.entry.lsp.SymbolQuery
import lumos.shared.diag.CompileError
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Severity
import lumos.shared.fs.TempDirs
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 顶层声明的可见性(docs/name-system.md §8):`prv` = 只有本文件;什么都不写(默认,没有
 * 关键字)= 本包之内;`pub` = 所有人。包 = 清单目录,没有清单覆盖的文件同属匿名包。
 * 转发不提升可见性;同名不同来源点名;pub 声明的签名引用窄可见的类型是可调警告。
 */
class VisibilityTest : LumosTest() {
    private fun project(vararg files: Pair<String, String>): Path {
        val d = TempDirs.create("lumos-vis-")
        for ((p, t) in files) d.resolve(p).let { f -> f.parent?.let { Files.createDirectories(it) }; f.writeText(t) }
        return d
    }

    private fun compileErrors(d: Path, main: String): List<String> {
        val f = d.resolve("main.lm")
        f.writeText(main)
        return assertFailsWith<CompileError> { Compiler().emitLlvm(main, f.toString()) }
            .diagnostics.filter { it.severity == Severity.Error }.map { it.message }
    }

    private fun assertHas(message: String?, fragment: String) =
        assertTrue(message?.contains(fragment) == true, "期望含「$fragment」,实际:${message?.take(220)}")

    private fun main(body: String, uses: String = "") = "$uses\nact main -> i32 {\n$body\n    return 0\n}\n".trimStart('\n')

    /** 清单工程:lib 包(mathlib)+ 根包(依赖它)。返回根清单。 */
    private fun manifestProject(libMath: String, appMain: String): Manifest {
        val d = project(
            "lib/lumos.toml" to "src = \"math.lm\"\n[package]\nname = \"mathlib\"\n",
            "lib/math.lm" to libMath,
            "lumos.toml" to "src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n",
            "app/main.lm" to appMain,
        )
        return Manifest.load(d.resolve("lumos.toml"), error = { throw IllegalStateException(it) })!!
    }

    private fun manifestErrors(m: Manifest): List<String> =
        assertFailsWith<CompileError> { Compiler().emitLlvmFromManifest(m) }
            .diagnostics.filter { it.severity == Severity.Error }.map { it.message }

    private val util = """
        fun helper(x: i32) -> i32 = x + 1
        val N: i32 = 7
        struct P { v: i32 }
    """.trimIndent()

    // 什么都不写 = 包内可见:同包的导入者经别名 / 通配 / 目录都看得到(匿名包 = 整个程序)。
    @Test
    fun defaultIsPackageVisible() {
        val d = project("util.lm" to util, "mymod/a.lm" to "fun twice(x: i32) -> i32 = x * 2\n")
        assertEquals(
            "2\n7\n3\n", runProgram(
                main(
                    "print(util.helper(1))\nprint(util.N)\nprint(util.P#{ v: 3 }.v)", "use util = \"util.lm\""
                ), d.resolve("main.lm").toString(),
            ),
        )
        assertEquals(
            "2\n", runProgram(
                main("print(helper(1))", "use \"util.lm.*\""), d.resolve("main.lm").toString(),
            ),
        )
        assertEquals(
            "6\n", runProgram(
                main("print(m.twice(3))", "use m = \"mymod\""), d.resolve("main.lm").toString(),
            ),
        )
    }

    // prv = 只有本文件:本文件照常可用;经别名 / 通配 / 兄弟成员都访问不到,诊断说明级别。
    @Test
    fun prvIsFilePrivate() {
        val d = project(
            "util.lm" to """
                prv fun secret(x: i32) -> i32 = x
                prv val HIDDEN: i32 = 5
                prv struct Hidden { v: i32 }
                fun user() -> i32 = secret(2) + HIDDEN
            """.trimIndent(),
            "mymod/a.lm" to """
                prv fun inner() -> i32 = 1
                pub fun f() -> i32 = inner()
            """.trimIndent(),
            "mymod/b.lm" to """
                pub fun g() -> i32 = a.inner() + 1
            """.trimIndent(),
        )
        assertEquals(
            "7\n", runProgram(
                main("print(util.user())", "use util = \"util.lm\""), d.resolve("main.lm").toString(),
            ),
        )
        val use = "use util = \"util.lm\""
        assertHas(
            compileErrors(d, main("print(util.secret(1))", use)).first(),
            "util 未导出函数 secret:它是文件私有的(prv),别的文件访问不到",
        )
        assertHas(compileErrors(d, main("print(util.HIDDEN)", use)).first(), "util 未导出名称 HIDDEN:它是文件私有的(prv)")
        assertHas(compileErrors(d, main("val h: util.Hidden = h", use)).first(), "util 未导出类型 Hidden:它是文件私有的(prv)")
        assertHas(compileErrors(d, main("val h = util.Hidden#{ v: 1 }", use)).first(), "util 未导出结构体 Hidden:它是文件私有的(prv)")
        assertHas(
            compileErrors(d, main("print(m.g())", "use m = \"mymod\"")).first(),
            "a 未导出函数 inner:它是文件私有的(prv)",
        )
        // 目标里根本没有的名字:仍报"不存在"。
        assertHas(compileErrors(d, main("print(util.nope(1))", use)).first(), "util 未导出函数 nope(不存在)")
    }

    // 跨包只看得到 pub:经 :: 全局根,或按路径直接 use 另一个包的文件(绕过清单)都一样。
    @Test
    fun crossPackageSeesOnlyPub() {
        val math = "fun helper(x: i32) -> i32 = x + 1\npub fun double(x: i32) -> i32 = helper(x) + helper(x)\n"
        val viaRoot = "act main -> i32 {\n    print(::mathlib.double(3))\n    return 0\n}\n"
        assertTrue("define" in Compiler().emitLlvmFromManifest(manifestProject(math, viaRoot)))
        assertHas(
            manifestErrors(manifestProject(math, viaRoot.replace("::mathlib.double(3)", "::mathlib.helper(1)"))).first(),
            "mathlib 未导出名称 helper:它是包内可见的(没写 pub),当前文件在包外;要给包外用请在声明处写 pub(:: 路径只到 pub)",
        )
        val viaPath = "act main -> i32 {\n    print(m.double(3))\n    return 0\n}\n"
        val usePath = "use m = \"../lib/math.lm\"\n"
        assertTrue("define" in Compiler().emitLlvmFromManifest(manifestProject(math, usePath + viaPath)))
        assertHas(
            manifestErrors(manifestProject(math, usePath + viaPath.replace("m.double(3)", "m.helper(1)"))).first(),
            "m 未导出函数 helper:它是包内可见的(没写 pub),当前文件在包外",
        )
        // 通配导入包外的文件:包内可见的名字不进来。
        assertHas(
            manifestErrors(
                manifestProject(
                    math,
                    "use \"../lib/math.lm.*\"\nact main -> i32 {\n    print(double(3))\n    print(helper(1))\n    return 0\n}\n",
                ),
            ).first(),
            "未定义的名字 helper",
        )
    }

    // 包 = 清单目录:src 是文件时,同目录的兄弟文件与入口同包(按 src 前缀算它们算无归属)。
    @Test
    fun packageIsTheManifestDirectory() {
        val d = project(
            "lumos.toml" to "src = \"src/main.lm\"\n[package]\nname = \"app\"\n",
            "src/util.lm" to util,
            "src/main.lm" to main("print(util.helper(1))", "use util = \"util.lm\""),
        )
        val m = Manifest.load(d.resolve("lumos.toml"), error = { throw IllegalStateException(it) })!!
        assertTrue("define" in Compiler().emitLlvmFromManifest(m))
        // 嵌套不放大:子目录里的清单是另一个包,即使在根清单的目录之下——包内可见的名字不过去。
        val d2 = project(
            "lumos.toml" to "src = \"src/main.lm\"\n[package]\nname = \"app\"\n[deps]\ninner = { path = \"src/inner\" }\n",
            "src/main.lm" to "",
            "src/inner/lumos.toml" to "src = \"util.lm\"\n[package]\nname = \"inner\"\n",
            "src/inner/util.lm" to "fun helper(x: i32) -> i32 = x + 1\npub fun api(x: i32) -> i32 = helper(x)\n",
        )
        val m2 = Manifest.load(d2.resolve("lumos.toml"), error = { throw IllegalStateException(it) })!!
        d2.resolve("src/main.lm").writeText("act main -> i32 {\n    print(::inner.api(1))\n    return 0\n}\n")
        assertTrue("define" in Compiler().emitLlvmFromManifest(m2))
        d2.resolve("src/main.lm").writeText("act main -> i32 {\n    print(::inner.helper(1))\n    return 0\n}\n")
        assertHas(manifestErrors(m2).first(), "inner 未导出名称 helper:它是包内可见的(没写 pub),当前文件在包外")
    }

    // 转发不提升可见性:包内可见的名字经 pub use 仍是包内可见——同包看得到,包外看不到。
    @Test
    fun forwardingDoesNotLiftVisibility() {
        val lib = "fun helper(x: i32) -> i32 = x + 1\npub fun double(x: i32) -> i32 = x * 2\n"
        fun project(appMain: String): Manifest {
            val d = project(
                "lib/lumos.toml" to "src = \"lib.lm\"\n[package]\nname = \"mylib\"\n",
                "lib/math.lm" to lib,
                "lib/lib.lm" to "pub use math = \"math.lm\"\npub fun viaHelper(x: i32) -> i32 = math.helper(x)\n",
                "lumos.toml" to "src = \"app\"\n[deps]\nmylib = { path = \"lib\" }\n",
                "app/main.lm" to appMain,
            )
            return Manifest.load(d.resolve("lumos.toml"), error = { throw IllegalStateException(it) })!!
        }
        val ok = "act main -> i32 {\n    print(::mylib.double(4))\n    print(::mylib.viaHelper(1))\n    return 0\n}\n"
        assertTrue("define" in Compiler().emitLlvmFromManifest(project(ok)))
        assertHas(
            manifestErrors(project(ok.replace("::mylib.double(4)", "::mylib.helper(1)"))).first(),
            "mylib 未导出名称 helper:它是包内可见的(没写 pub)",
        )
        // 转发也不带过包边界:app 包里的聚合文件 pub use 了包外的 math.lm,math 的包内可见名字
        // 不进 app 包的包面——app 的其它文件经聚合文件同样看不到。
        val d = project(
            "lib/lumos.toml" to "src = \"lib.lm\"\n[package]\nname = \"mylib\"\n",
            "lib/math.lm" to lib,
            "lib/lib.lm" to "",
            "lumos.toml" to "src = \"app\"\n[deps]\nmylib = { path = \"lib\" }\n",
            "app/agg.lm" to "pub use m = \"../lib/math.lm\"\n",
            "app/main.lm" to "",
        )
        val m = Manifest.load(d.resolve("lumos.toml"), error = { throw IllegalStateException(it) })!!
        d.resolve("app/main.lm").writeText("use agg = \"agg.lm\"\nact main -> i32 {\n    print(agg.double(4))\n    return 0\n}\n")
        assertTrue("define" in Compiler().emitLlvmFromManifest(m))
        d.resolve("app/main.lm").writeText("use agg = \"agg.lm\"\nact main -> i32 {\n    print(agg.helper(1))\n    return 0\n}\n")
        assertHas(manifestErrors(m).first(), "agg 未导出函数 helper(不存在)")
    }

    // 同名不同来源点名(此前是静默:目录面后者覆盖、pub use 转发先到者胜);prv 不进任何面,不构成冲突。
    @Test
    fun sameNameFromDifferentSourcesIsDiagnosed() {
        val d1 = project("mymod/a.lm" to "fun f() -> i32 = 1\n", "mymod/b.lm" to "fun f() -> i32 = 2\n")
        assertHas(
            compileErrors(d1, main("print(m.f())", "use m = \"mymod\"")).first(),
            "目录 mymod 的成员 a 与 b 都导出了同名 f;请在成员处消歧(改名,或收窄为 prv)",
        )
        val d2 = project(
            "a.lm" to "pub use b = \"b.lm\"\npub use c = \"c.lm\"\n",
            "b.lm" to "pub fun f() -> i32 = 1\n",
            "c.lm" to "pub fun f() -> i32 = 2\n",
        )
        assertHas(
            compileErrors(d2, main("print(a.f())", "use a = \"a.lm\"")).first(),
            "pub use 转发:名字 f 已由另一条转发(b)带入,同名不同来源",
        )
        val d3 = project(
            "mymod/a.lm" to "prv fun f() -> i32 = 1\npub fun g() -> i32 = f()\n",
            "mymod/b.lm" to "fun f() -> i32 = 2\n",
        )
        assertEquals(
            "2\n1\n", runProgram(
                main("print(m.f())\nprint(m.g())", "use m = \"mymod\""), d3.resolve("main.lm").toString(),
            ),
        )
    }

    // 通配导入的包内层:同包看得到,并与 pub 层一起参与同名冲突判定。
    @Test
    fun globPackageLayer() {
        val d = project("a.lm" to "fun g() -> i32 = 1\n", "b.lm" to "fun g() -> i32 = 2\n")
        val uses = "use \"a.lm.*\"\nuse \"b.lm.*\"\n"
        assertHas(compileErrors(d, main("print(g())", uses)).first(), "名称 g 来自多个通配导入,请用限定式(别名.成员)")
        // 显式声明优先于通配(包内层同理)。
        assertEquals(
            "3\n", runProgram(
                "fun g() -> i32 = 3\n" + main("print(g())", uses), d.resolve("main.lm").toString(),
            ),
        )
    }

    // use 只有两态:普通 use(含显式 prv use)只导入给本文件;pub use 转发。
    @Test
    fun prvUseIsAnOrdinaryUse() {
        val d = project("b.lm" to "pub fun f() -> i32 = 4\n", "a.lm" to "prv use b = \"b.lm\"\npub fun g() -> i32 = b.f() + 1\n")
        assertEquals(
            "5\n4\n", runProgram(
                main("print(a.g())\nprint(b.f())", "use a = \"a.lm\"\nprv use b = \"b.lm\""), d.resolve("main.lm").toString(),
            ),
        )
        assertHas(compileErrors(d, main("print(a.f())", "use a = \"a.lm\"")).first(), "a 未导出函数 f(不存在)")
    }

    // 非入口文件的 main 不设特例:默认包内可见,可经别名调用。
    @Test
    fun nonEntryMainIsAnOrdinaryDeclaration() {
        val d = project("lib.lm" to "fun main() -> i32 = 9\n")
        assertEquals(
            "9\n", runProgram(
                main("print(lib.main())", "use lib = \"lib.lm\""), d.resolve("main.lm").toString(),
            ),
        )
    }

    // pub 声明的签名引用了没写 pub 的用户类型:可调警告(默认 Warning),级别可调到 Ignore / Error。
    @Test
    fun publicSignatureExposingNarrowTypeIsWarned() {
        fun messages(src: String, lint: LintSettings = LintSettings()): List<String> {
            val c = Compiler(lint)
            return try {
                c.emitLlvm(src, "test.lm")
                c.warnings.map { it.message }
            } catch (e: CompileError) {
                e.diagnostics.filter { it.severity == Severity.Error }.map { it.message }
            }
        }
        val src = """
            struct Hidden { v: i32 }
            prv struct Secret { v: i32 }
            pub fun make() -> Hidden = Hidden#{ v: 1 }
            pub fun peek(s: Secret) -> i32 = s.v
            pub fun width(x: i32) -> i32 = x
            act main -> i32 { return 0 }
        """.trimIndent()
        val warns = messages(src)
        assertHas(warns.firstOrNull { "make 的签名" in it }, "pub 声明 make 的签名(返回位)引用了包内可见的(没写 pub)类型 Hidden")
        assertHas(warns.firstOrNull { "peek 的签名" in it }, "pub 声明 peek 的签名(参数 s)引用了文件私有的(prv)类型 Secret")
        assertTrue(warns.none { "width" in it }, "签名只含内建类型不报:$warns")
        assertEquals(emptyList(), messages(src, LintSettings(mapOf("pub-signature-visibility" to LintLevel.Ignore))))
        assertTrue(messages(src, LintSettings().with("pub-signature-visibility", LintLevel.Error)!!).any { "make 的签名" in it })
        // 跨文件:经别名引用的包内可见类型同样点名,消息里的声明名显示原名而非内部名。
        val d = project("hidden.lm" to "struct Hidden { v: i32 }\n", "lib.lm" to "use h = \"hidden.lm\"\npub fun peek(p: h.Hidden) -> i32 = p.v\n")
        val f = d.resolve("main.lm")
        f.writeText("use lib = \"lib.lm\"\nact main -> i32 { return 0 }")
        val c = Compiler()
        c.emitLlvm(f.readText(), f.toString())
        assertHas(
            c.warnings.map { it.message }.firstOrNull { "peek" in it },
            "pub 声明 peek 的签名(参数 p)引用了包内可见的(没写 pub)类型 Hidden",
        )
    }

    // 悬停显示有效可见性:可见性没有关键字可看,由 LSP 补上。
    @Test
    fun hoverShowsEffectiveVisibility() {
        val src = """
            fun helper(x: i32) -> i32 = x + 1
            prv fun secret(x: i32) -> i32 = x
            pub fun api(x: i32) -> i32 = x
            act main -> i32 {
                print(helper(1))
                print(secret(2))
                print(api(3))
                return 0
            }
        """.trimIndent()
        fun hoverOf(name: String): String {
            val line = src.split('\n').indexOfFirst { "print($name(" in it }
            val col = src.split('\n')[line].indexOf(name)
            return SymbolQuery.hover(src, "t.lm", line, col) ?: error("悬停为空:$name")
        }
        assertHas(hoverOf("helper"), "包内可见(默认)")
        assertHas(hoverOf("secret"), "文件私有(prv)")
        assertHas(hoverOf("api"), "pub:所有人可见")
    }
}
