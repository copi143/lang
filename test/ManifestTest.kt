package lumos

import lumos.entry.Manifest
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 清单基座(docs/manifest.md):迷你 TOML 子集、发现、字段校验、src 双解析。
 * 全量端到端(run/build 的产物路径与执行)由 CLI 承载,此处锁解析与校验语义。
 */
class ManifestTest {
    private fun dir(): java.nio.file.Path = Files.createTempDirectory("lumos-manifest")

    private fun loadOk(text: String): Manifest {
        val d = dir()
        d.resolve("main.lm").writeText("act main() -> i32 { return 0 }")
        d.resolve("app/main.lm").let { Files.createDirectories(it.parent); it.writeText("// 占位") }
        d.resolve("src/main.lm").let { Files.createDirectories(it.parent); it.writeText("// 占位") }
        val f = d.resolve(Manifest.FILE_NAME)
        f.writeText(text)
        val errs = mutableListOf<String>()
        val m = Manifest.load(f, error = { errs += it })
        assertTrue(errs.isEmpty(), errs.joinToString("\n"))
        return assertNotNull(m)
    }

    private fun loadErr(text: String, expect: String) {
        val d = dir()
        d.resolve("x.lm").writeText("// 占位")
        val f = d.resolve(Manifest.FILE_NAME)
        f.writeText(text)
        val errs = mutableListOf<String>()
        val m = Manifest.load(f, error = { errs += it })
        assertNull(m)
        assertTrue(errs.any { it.contains(expect) }, errs.joinToString("\n"))
    }

    @Test
    fun tomlSubsetShapes() {
        val m = loadOk(
            """
            src = "src"
            [package]
            name = "demo"
            version = "0.1.0"
            lumos = "0.1"
            [deps]
            std = "0.4"
            img = "image:2.1"
            myux = { path = "../myutils" }
            """.trimIndent(),
        )
        assertEquals("demo", m.name)
        assertEquals("0.1.0", m.version)
        assertEquals("0.1", m.lumos)
        assertEquals(3, m.deps.size)
        assertEquals(Manifest.Dep.Registry("std", "0.4"), m.deps["std"])
        assertEquals(Manifest.Dep.Registry("image", "2.1"), m.deps["img"])
        assertEquals(true, m.deps["myux"] is Manifest.Dep.Local)
    }

    @Test
    fun tomlCommentAndStringArray() {
        val m = loadOk(
            """
            # 顶层注释
            src = "main.lm"  # 行尾注释
            [prelude]
            - = ["print"]
            """.trimIndent(),
        )
        assertTrue(m.src.fileName.toString().endsWith("main.lm"))
        // 数组元素带引号内的逗号不切分。
        val m2 = loadOk(
            """
            src = "main.lm"
            [prelude]
            - = ["pr,int", "println"]
            """.trimIndent(),
        )
        assertEquals(listOf("pr,int", "println"), m2.prelude.removed)
    }

    @Test
    fun discoveryWalksUp() {
        val d = dir()
        val sub = Files.createDirectories(d.resolve("a/b"))
        d.resolve(Manifest.FILE_NAME).writeText("src = \"x.lm\"")
        assertEquals(d.resolve(Manifest.FILE_NAME), Manifest.find(sub))
        assertNull(Manifest.find(Files.createTempDirectory("lumos-none")))
    }

    @Test
    fun fieldValidation() {
        loadErr("""src = "nope.lm"""", "src 不存在")
        loadErr("versio = \"1\"\nsrc = \"x.lm\"", "未知清单字段")
        loadErr("src = \"x.lm\"\n[package]\nnam = \"x\"", "未知 [package] 字段")
        loadErr("src = \"x.lm\"\n[packages]\nx = \"1\"", "未知清单表")
        loadErr("src = \"x.lm\"\n[deps]\nbad = \"abc\"", "版本非法")
        loadErr("src = \"x.lm\"\n[deps]\nbad = \"lib:abc\"", "版本引用非法")
        loadErr("src = \"x.lm\"\n[deps]\nbad = { ver = \"1\" }", "内联表只支持")
        // [package] 校验是致命的(曾只报错不拦截)。
        loadErr("src = \"x.lm\"\n[package]\nversion = \"abc\"", "version 必须是语义化版本")
        loadErr("src = \"x.lm\"\n[package]\nlumos = \"abc\"", "lumos 字段必须是 X.Y 形态")
        loadErr("src = \"x.lm\"\n[package]\nname = \"../escape\"", "name 必须是标识符形态")
        // src 文件必须存在;目录同理。
        val d = dir()
        d.resolve(Manifest.FILE_NAME).writeText("""src = "sub"""")
        loadErrOn(d, "src 不存在")
    }

    private fun loadErrOn(d: java.nio.file.Path, expect: String) {
        val errs = mutableListOf<String>()
        val m = Manifest.load(d.resolve(Manifest.FILE_NAME), error = { errs += it })
        assertNull(m)
        assertTrue(errs.any { it.contains(expect) }, errs.joinToString("\n"))
    }

    @Test
    fun srcDirectoryResolves() {
        val d = dir()
        Files.createDirectories(d.resolve("app"))
        val m = loadOk("src = \"app\"")
        assertTrue(java.nio.file.Files.isDirectory(m.src))
    }

    @Test
    fun globalRootEndToEnd() {
        // path 依赖 + :: 四形态(调用/常量/类型/构造)端到端。
        val root = Files.createTempDirectory("lumos-global")
        val lib = Files.createDirectories(root.resolve("lib"))
        lib.resolve(Manifest.FILE_NAME).writeText("src = \"math.lm\"\n[package]\nname = \"mathlib\"\n")
        lib.resolve("math.lm").writeText(
            """pub val E: i32 = 2
pub fun double(x: i32) -> i32 = x * 2
pub struct P {v: i32}
"""
        )
        val app = Files.createDirectories(root.resolve("app"))
        root.resolve(Manifest.FILE_NAME).writeText("src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n")
        app.resolve("main.lm").writeText(
            """act main() -> i32 {
    print(::mathlib.double(21))
    print(::mathlib.E)
    val p: ::mathlib.P = ::mathlib.P#{ v: 5 }
    print(p.v)
    return 0
}
"""
        )
        val m = Manifest.load(root.resolve(Manifest.FILE_NAME), error = { })!!
        val ir = lumos.entry.Compiler().emitLlvmWithBuiltinsFromManifest(m)
        assertTrue("define" in ir)
        // 错误形态:别名/成员不可达点名。
        app.resolve("main.lm").writeText("act main() -> i32 { print(::nolib.f()) ; return 0 }\n")
        val err = assertFailsWith<lumos.shared.diag.CompileError> {
            lumos.entry.Compiler().emitLlvmWithBuiltinsFromManifest(m)
        }
        assertTrue(err.diagnostics.any { it.message.contains(":: 路径不可达:nolib.f") })
        // registry 依赖点名「随后」。
        root.resolve(Manifest.FILE_NAME).writeText("src = \"app\"\n[deps]\nrx = \"somelib:1.0\"\n")
        val m2 = Manifest.load(root.resolve(Manifest.FILE_NAME), error = { })!!
        val err2 = assertFailsWith<lumos.shared.diag.CompileError> {
            lumos.entry.Compiler().emitLlvmWithBuiltinsFromManifest(m2)
        }
        assertTrue(err2.diagnostics.any { it.message.contains("registry 依赖随后") })
    }

    @Test
    fun preludeConfigEndToEnd() {
        val root = Files.createTempDirectory("lumos-p4")
        val lib = Files.createDirectories(root.resolve("lib"))
        lib.resolve(Manifest.FILE_NAME).writeText("src = \"math.lm\"\n[package]\nname = \"mathlib\"\n")
        lib.resolve("math.lm").writeText("pub fun double(x: i32) -> i32 = x * 2\n")
        val app = Files.createDirectories(root.resolve("app"))
        root.resolve(Manifest.FILE_NAME).writeText(
            """
            src = "app"
            [deps]
            mathlib = { path = "lib" }
            [prelude]
            dbl = "::mathlib.double"
            - = ["print"]
            [prelude.errors]
            prnt = "拼错了?print 已被本项目 [prelude] 删除"
            /^Old[A-Z].*/ = "v2 API 已迁移,见指南"
            """.trimIndent(),
        )
        val m = Manifest.load(root.resolve(Manifest.FILE_NAME), error = { })
        fun compile(src: String) {
            app.resolve("main.lm").writeText(src)
            lumos.entry.Compiler().emitLlvmWithBuiltinsFromManifest(m!!)
        }
        // 别名注入 + %% 恒可达。
        compile("act main() -> i32 { %%io.print(dbl(21)) ; return 0 }\n")
        // 默认名删除:裸名不可达。
        val e1 = assertFailsWith<lumos.shared.diag.CompileError> {
            compile("act main() -> i32 { print(1) ; return 0 }\n")
        }
        assertTrue(e1.diagnostics.any { it.message.contains("未定义的名字 print") }, e1.toString())
        // 精确错误规则(prnt 是调用)。
        val e2 = assertFailsWith<lumos.shared.diag.CompileError> {
            compile("act main() -> i32 { %%io.print(prnt(1)) ; return 0 }\n")
        }
        assertTrue(e2.diagnostics.any { it.message.contains("拼错了?print 已被本项目") }, e2.toString())
        // 正则规则。
        val e3 = assertFailsWith<lumos.shared.diag.CompileError> {
            compile("act main() -> i32 { %%io.print(OldThing(1)) ; return 0 }\n")
        }
        assertTrue(e3.diagnostics.any { it.message.contains("v2 API 已迁移") }, e3.toString())
        // 编辑距离建议。
        val e4 = assertFailsWith<lumos.shared.diag.CompileError> {
            compile("act main() -> i32 { %%io.print(dblx(1)) ; return 0 }\n")
        }
        assertTrue(e4.diagnostics.any { it.message.contains("最接近:dbl") }, e4.toString())
    }

    @Test
    fun useFromGlobalRoot() {
        // use vec = ::lib.path 形态:名字注入文件根(函数/类型/构造三面)。
        val root = Files.createTempDirectory("lumos-useg")
        val lib = Files.createDirectories(root.resolve("lib"))
        lib.resolve(Manifest.FILE_NAME).writeText("src = \"math.lm\"\n[package]\nname = \"mathlib\"\n")
        lib.resolve("math.lm").writeText(
            """pub fun double(x: i32) -> i32 = x * 2
pub struct P {v: i32}
"""
        )
        val app = Files.createDirectories(root.resolve("app"))
        root.resolve(Manifest.FILE_NAME).writeText("src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n")
        app.resolve("main.lm").writeText(
            """use double = ::mathlib.double
use P = ::mathlib.P
act main() -> i32 {
    print(double(21))
    val p: P = P#{ v: 3 }
    print(p.v)
    return 0
}
"""
        )
        val m = Manifest.load(root.resolve(Manifest.FILE_NAME), error = { })!!
        val ir = lumos.entry.Compiler().emitLlvmWithBuiltinsFromManifest(m)
        assertTrue("define" in ir)
    }

    @Test
    fun multiSegmentGlobalRoot() {
        // 多段 :: 导航(目录库的子模块表):调用/类型/构造三面 + use :: 多段注入。
        val root = Files.createTempDirectory("lumos-multi")
        val libSrc = Files.createDirectories(root.resolve("lib/src/collections"))
        root.resolve("lib").resolve(Manifest.FILE_NAME).writeText("src = \"src\"\n[package]\nname = \"mathlib\"\n")
        libSrc.resolve("vec.lm").writeText(
            """pub val E: i32 = 7
pub fun answer() -> i32 = 42
pub struct P {v: i32}
"""
        )
        val app = Files.createDirectories(root.resolve("app"))
        root.resolve(Manifest.FILE_NAME).writeText("src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n")
        app.resolve("main.lm").writeText(
            """use ans = ::mathlib.collections.vec.answer
act main() -> i32 {
    print(::mathlib.collections.vec.answer())
    print(::mathlib.collections.vec.E)
    val p: ::mathlib.collections.vec.P = ::mathlib.collections.vec.P#{ v: 5 }
    print(p.v)
    print(ans())
    return 0
}
"""
        )
        val m = Manifest.load(root.resolve(Manifest.FILE_NAME), error = { })!!
        val ir = lumos.entry.Compiler().emitLlvmWithBuiltinsFromManifest(m)
        assertTrue("define" in ir)
        // 不可达中段的点名。
        app.resolve("main.lm").writeText("act main() -> i32 { print(::mathlib.nope.x.f()) ; return 0 }\n")
        val err = assertFailsWith<lumos.shared.diag.CompileError> {
            lumos.entry.Compiler().emitLlvmWithBuiltinsFromManifest(m)
        }
        assertTrue(err.diagnostics.any { it.message.contains(":: 路径不可达:mathlib.nope.x.f") })
    }

    @Test
    fun fileSrcManifestLoadsEntry() {
        // src 是文件:入口必须真正装载(回归:文件 src 曾只装依赖,产物缺 main)。
        val root = Files.createTempDirectory("lumos-filesrc")
        root.resolve("main.lm").writeText("act main() -> i32 { return 0 }\n")
        root.resolve(Manifest.FILE_NAME).writeText("src = \"main.lm\"\n")
        val m = Manifest.load(root.resolve(Manifest.FILE_NAME), error = { })!!
        val ir = lumos.entry.Compiler().emitLlvmWithBuiltinsFromManifest(m)
        assertTrue(Regex("""define\s+[^@]*@main\(""").containsMatchIn(ir), "产物缺 @main 定义")
    }

    @Test
    fun dotSrcSkipsManifestFile() {
        // src = "." 布局:清单文件自身不是目录成员。
        val root = Files.createTempDirectory("lumos-dotsrc")
        root.resolve("main.lm").writeText("act main() -> i32 { return 0 }\n")
        root.resolve(Manifest.FILE_NAME).writeText("src = \".\"\n")
        val m = Manifest.load(root.resolve(Manifest.FILE_NAME), error = { })!!
        val ir = lumos.entry.Compiler().emitLlvmWithBuiltinsFromManifest(m)
        assertTrue("define" in ir)
    }

    @Test
    fun suggestionDoesNotSelfSuggest() {
        // use :: 指向不可达路径:该别名不进建议候选池,也不允许自荐。
        val root = Files.createTempDirectory("lumos-sugg")
        val lib = Files.createDirectories(root.resolve("lib"))
        lib.resolve(Manifest.FILE_NAME).writeText("src = \"math.lm\"\n")
        lib.resolve("math.lm").writeText("pub fun double(x: i32) -> i32 = x * 2\n")
        val app = Files.createDirectories(root.resolve("app"))
        root.resolve(Manifest.FILE_NAME).writeText("src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n")
        app.resolve("main.lm").writeText(
            "use ans = ::mathlib.nope.deep.answer\nact main() -> i32 { print(ans()) ; return 0 }\n"
        )
        val m = Manifest.load(root.resolve(Manifest.FILE_NAME), error = { })!!
        val err = assertFailsWith<lumos.shared.diag.CompileError> {
            lumos.entry.Compiler().emitLlvmWithBuiltinsFromManifest(m)
        }
        val msg = err.diagnostics.map { it.message }.joinToString("\n")
        assertTrue(msg.contains("未定义的名字 ans"), msg)
        assertTrue(!msg.contains("最接近:ans"), msg)
    }

    @Test
    fun tomlSyntaxErrors() {
        loadErr("x = = 1\nsrc = \"a.lm\"", "不支持的值形态")
        loadErr("src = bare\n", "不支持的值形态")
        loadErr("src = \"a.lm\"\n[dup]\nx = \"1\"\n[dup]\ny = \"2\"", "重复的表")
    }
}
