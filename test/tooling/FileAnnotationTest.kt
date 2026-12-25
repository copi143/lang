package lumos

import lumos.ast.FunDecl
import lumos.entry.Compiler
import lumos.sema.Check
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diag
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Severity
import lumos.shared.fs.TempDirs
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 文件头注解列表 `@file [ @注解, … ]`：只出现在文件开头，列表项带 `@`。
 *
 * - 批量类（能力域、`@mem`、`@when`，与块头同一集合）在建树时并入本文件的全部声明，与块头同律；
 *   没有注解位的声明（struct/variant/enum 等）不受影响。
 * - 描述文件自身的 `@lint("规则=级别", …)` 登记为本文件的诊断级别：语法层与检查层的可调整诊断都按它
 *   报出；别的文件不受影响，也不随 `use` 传递。
 * - 形态问题（头部的名字、空列表、未闭合、位置）在语法分析之前点名；注解的名字与实参由 Check 点名。
 */
class FileAnnotationTest : LumosTest() {
    private fun compileOk(src: String) = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    private fun compileErrors(src: String): List<String> =
        assertFailsWith<CompileError> { compileOk(src) }.diagnostics.filter { it.severity == Severity.Error }.map { it.message }

    /** 警告不抛错:从 Compiler 收集(错误经 CompileError.diagnostics)。 */
    private fun diagnosticsOf(src: String): List<Diagnostic> {
        val c = Compiler()
        return try {
            c.emitLlvm(src.trimIndent(), "test.lm")
            c.warnings
        } catch (e: CompileError) {
            e.diagnostics
        }
    }

    /** 多文件工程:临时目录下的若干文件;入口固定叫 main.lm。 */
    private fun project(vararg files: Pair<String, String>): Path {
        val d = TempDirs.create("lumos-fileann-")
        for ((p, t) in files) d.resolve(p).let { f -> f.parent?.let { Files.createDirectories(it) }; f.writeText(t) }
        return d
    }

    private fun errorsAt(d: Path, main: String): List<String> {
        val f = d.resolve("main.lm")
        f.writeText(main)
        return assertFailsWith<CompileError> { Compiler().emitLlvm(main, f.toString()) }
            .diagnostics.filter { it.severity == Severity.Error }.map { it.message }
    }

    private val mainBody = """
        act main -> i32 {
            val q = buf4()
            return 0
        }
    """

    /** 指针程序:ffi 声明要域表态,指针通道转换要 @rawmem 授予。 */
    private val pointerDecls = """
        ffi fun test_buf() -> *i32
        fun buf4() -> &[i32, 4] {
            return test_buf() bitcast &[i32, 4]
        }
    """

    private val unwrittenVar = """
        act main -> i32 {
            var x = 1
            print(x)
            return 0
        }
    """

    // ------------------------------------------------------------ 批量类

    @Test
    fun fileHeaderGrantsDomainToEveryDeclaration() {
        compileOk("@file [ @rawmem, ]\n$pointerDecls\n$mainBody")
        // 没有文件头:两条门禁各自点名。
        val errors = compileErrors("$pointerDecls\n$mainBody")
        assertTrue(errors.any { "必须标注能力域" in it }, errors.toString())
        assertTrue(errors.any { "指针通道转换" in it }, errors.toString())
    }

    @Test
    fun fileHeaderIsTheWholeFileVersionOfTheBlock() {
        val indented = pointerDecls.trimIndent().prependIndent("    ")
        compileOk("@rawmem {\n$indented\n}\n$mainBody")
        compileOk("@file [\n    @rawmem,\n    @when(true),\n]\n$pointerDecls\n$mainBody")
    }

    @Test
    fun declarationsWithoutAnnotationSlotsAreLeftAlone() {
        compileOk(
            """
            @file [ @rawmem, ]
            struct S { x: i32 }
            variant V { a, b(i32) }
            fun f(s: S) -> i32 { return s.x }
            act main -> i32 {
                print(f(S#{ x: 3 }))
                return 0
            }
            """,
        )
        // 块内则点名:块只收能携带注解的声明。
        (this run "@rawmem {\n    struct S { x: i32 }\n}\nact main -> i32 { return 0 }") compile "块内只支持 fun/act/ffi/顶层 val 声明"
    }

    @Test
    fun memContractIsEnforcedTheSameWayAtAllThreeLevels() {
        val allocates = "fun f(a: [i32]) -> i32 {\n    val c = #[1, 2]\n    return a[0] + len(c)\n}\n"
        val main = "act main -> i32 { return 0 }\n"
        compileOk("$allocates\n$main")
        val indented = allocates.prependIndent("    ")
        val forms = listOf(
            "@mem(\"local\")\n$allocates" to "@mem(\"local\")",
            "@mem(\"local\") {\n$indented\n}" to "@mem(\"local\")",
            "@file [ @mem(\"local\"), ]\n$allocates" to "@mem(\"local\")",
        )
        for ((src, fragment) in forms) {
            val errors = compileErrors("$src\n$main")
            assertTrue(errors.any { fragment in it }, "$src → $errors")
        }
    }

    @Test
    fun whenConditionsCombineAcrossHeaderAndDeclaration() {
        // 文件级与声明级取与:声明级为假,函数被剪掉。
        val pruned = "@file [ @when(true), ]\n@when(false)\nfun f() -> i32 { return 1 }\nact main -> i32 { print(f())\n    return 0 }\n"
        assertTrue(compileErrors(pruned).any { "未定义的名字 f" in it }, compileErrors(pruned).toString())
        // 文件级为假:文件里的全部声明(含 main)一并剪掉。
        val bag = DiagnosticBag()
        val program = Check(bag).check(
            lumos.standard.parse.Load.load("@file [ @when(false), ]\nfun f() -> i32 { return 1 }\nact main -> i32 { return 0 }\n", "test.lm", bag),
        )
        assertTrue(program.decls.filterIsInstance<FunDecl>().isEmpty(), "文件级 @when(false) 应剪掉全部函数")
    }

    @Test
    fun whenPrunesTheWholeFileForItsImporters() {
        val lib = "@file [\n    @when(%s),\n]\nfun f() -> i32 { return 7 }\n"
        val main = "use \"lib.lm\"\nact main -> i32 {\n    print(lib.f())\n    return 0\n}\n"
        val kept = project("lib.lm" to lib.format("%%manifest.arch != \"thumbv7m\""))
        assertEquals("7\n", LlvmTestSupport.run(main, kept.resolve("main.lm").toString()))
        val dropped = project("lib.lm" to lib.format("%%manifest.arch == \"thumbv7m\""))
        // 被剪掉的函数对导入方不存在(点名在限定名 lib.f 上)。
        assertTrue(errorsAt(dropped, main).any { "lib.f" in it }, errorsAt(dropped, main).toString())
    }

    // ------------------------------------------------------------ @lint

    private fun ali001(ds: List<Diagnostic>) = ds.filter { it.code == Diag.VarNeverWritten.code }

    @Test
    fun lintSetsDiagnosticLevelsForItsOwnFile() {
        assertEquals(1, ali001(diagnosticsOf(unwrittenVar)).size)
        val ignored = diagnosticsOf("@file [ @lint(\"var-never-written=ignore\"), ]\n$unwrittenVar")
        assertTrue(ignored.isEmpty(), ignored.joinToString("\n") { it.toString() })
        val raised = diagnosticsOf("@file [ @lint(\"var-never-written=error\"), ]\n$unwrittenVar")
        assertEquals(Severity.Error, ali001(raised).single().severity)
    }

    @Test
    fun severalLintEntriesMerge() {
        val ds = diagnosticsOf(
            """
            @file [
                @lint("var-never-written=ignore"),
                @lint("sibling-effect=ignore"),
            ]
            fun g() -> i32 { return 1 }
            act main -> i32 {
                var x = 1
                print(x)
                return g() + g()
            }
            """,
        )
        assertTrue(ds.isEmpty(), ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun lintCoversSyntaxLayerDiagnosticsToo() {
        val badMembers = "variant Err {\n    bad\n    timeout,\n}\nact main -> i32 { return 0 }\n"
        assertTrue(compileErrors(badMembers).any { "之间必须用逗号分隔" in it })
        compileOk("@file [ @lint(\"layout-member-separator=ignore\"), ]\n$badMembers")
    }

    @Test
    fun lintArgumentsAreValidated() {
        val errors = compileErrors(
            """
            @file [
                @lint,
                @lint("no-such-rule=ignore", "var-never-written=nope", 1 + 1, "缺少等号"),
            ]
            act main -> i32 { return 0 }
            """,
        )
        for (fragment in listOf(
            "至少给一条规则",
            "未知的诊断规则 `no-such-rule`",
            "未知的诊断级别 `nope`",
            "必须是 \"规则=级别\" 形态的字符串字面量",
        )) {
            // 非字面量与缺等号各报一次「必须是 … 形态」。
            assertTrue(errors.count { fragment in it } >= 1, "期望「$fragment」:$errors")
        }
    }

    @Test
    fun lintDoesNotCrossFiles() {
        val d = project(
            "lib.lm" to "@file [ @lint(\"var-never-written=ignore\"), ]\nfun g() -> i32 {\n    var x = 1\n    return x\n}\n",
        )
        val f = d.resolve("main.lm")
        val main = "use \"lib.lm\"\nact main -> i32 {\n    var y = 1\n    print(lib.g() + y)\n    return 0\n}\n"
        f.writeText(main)
        val c = Compiler()
        c.emitLlvm(main, f.toString())
        val hits = ali001(c.warnings)
        assertEquals(1, hits.size, hits.joinToString("\n") { it.toString() })
        assertTrue("'y'" in hits.single().message, hits.single().message)
    }

    @Test
    fun batchAnnotationsDoNotCrossFiles() {
        val d = project(
            "lib.lm" to "@file [ @mem(\"local\"), ]\nfun ok(a: [i32]) -> i32 {\n    return a[0]\n}\n",
        )
        // lib 的函数在契约之下;导入方自己的函数不受它的文件头约束(否则这里的数组字面量分配会违约)。
        val main = """
            use "lib.lm"
            fun alloc() -> i32 {
                val c = #[1, 2]
                return lib.ok(c) + len(c)
            }
            act main -> i32 {
                print(alloc())
                return 0
            }
        """.trimIndent()
        Compiler().emitLlvm(main, d.resolve("main.lm").toString())
        // lib.ok(c) = 1,len(c) = 2。
        assertEquals("3\n", LlvmTestSupport.run(main, d.resolve("main.lm").toString()))
    }

    // ------------------------------------------------------------ 名字与形态

    @Test
    fun onlyBatchAndFileAnnotationsAreAcceptedAtFileLevel() {
        val available = "可用于文件头的注解:normal、rawmem、syscall、mem、when、lint、jvmPackage"
        for ((header, name) in listOf("@env(r: i32)" to "env", "@inline" to "inline", "@section(\".boot\")" to "section", "@foo" to "foo")) {
            val errors = compileErrors("@file [ $header, ]\nfun f() -> i32 { return 1 }\nact main -> i32 { return f() }")
            assertTrue(errors.any { "注解 @$name 不支持文件形式" in it && available in it }, "$header → $errors")
        }
    }

    @Test
    fun headerShapeIsCheckedBeforeParsing() {
        (this run "@file [ ]\nact main -> i32 { return 0 }") compile "文件注解列表为空"
        (this run "@fille [ @rawmem, ]\nact main -> i32 { return 0 }") compile "文件注解列表的头部是 @file"
        // 列表里只能放注解:声明关键字出现即视为列表在此之前结束。
        (this run "@file [ @rawmem, fun f() -> i32 { return 1 }, ]\nact main -> i32 { return 0 }") compile "文件注解列表没有闭合"
    }

    @Test
    fun unclosedListIsOneDiagnosticAndTheRestStillParses() {
        val unclosed = "@file [\n    @rawmem,\n\n$pointerDecls\n$mainBody"
        assertEquals(
            listOf("文件注解列表没有闭合:列表以 @file [ 开始,必须在第一条声明之前以 ] 结束"),
            compileErrors(unclosed),
        )
        // 文件后面的真实语法错误照常报出(行号不被吞掉的换行打乱),不被报成一串错位的信息。
        val withRealError = compileErrors("@file [\n    @rawmem,\n\nact main -> i32 {\n    var x = 1\n    print(x) print(x)\n    return 0\n}\n")
        assertEquals(2, withRealError.size, withRealError.toString())
        assertTrue(withRealError[0].startsWith("文件注解列表没有闭合"), withRealError.toString())
        assertTrue("同一行的语句之间必须有分号" in withRealError[1], withRealError.toString())
    }

    @Test
    fun lenientParsingSurvivesAnUnclosedList() {
        val bag = DiagnosticBag()
        val program = lumos.standard.parse.Parse.parse(
            "@file [\n    @lint(\"var-never-written=ignore\"),\n\nact main -> i32 {\n    var x = 1\n    print(x)\n    return 0\n}\n",
            "t.lm", bag, lenient = true,
        )
        val error = bag.all.single { it.severity == Severity.Error }
        assertTrue("没有闭合" in error.message, error.toString())
        assertEquals(listOf("main"), program.decls.filterIsInstance<FunDecl>().map { it.name })
        assertEquals(listOf("lint"), program.fileAnnotations.map { it.name })
    }

    @Test
    fun jvmPackageTakesOneDotSeparatedIdentifierName() {
        val withHeader = "@file [ @jvmPackage(%s), ]\nact main -> i32 { return 0 }\n"
        for ((value, fragment) in listOf(
            "\"\"" to "包名不能为空",
            "\"1a.b\"" to "包名 `1a.b` 不合法",
            "\"a..b\"" to "不合法",
            "\".a\"" to "不合法",
            "\"a.\"" to "不合法",
            "\"com acme\"" to "不合法",
            "\"a.class\"" to "包名段 `class` 是 Java 关键字",
            "\"x.true\"" to "是 Java 关键字",
            "1 + 1" to "只接受一个包名字符串字面量",
            "\"com.x\", \"com.y\"" to "只接受一个包名字符串字面量",
        )) {
            val errors = compileErrors(withHeader.format(value))
            assertTrue(errors.size == 1 && fragment in errors[0], "$value → $errors")
        }
        for (good in listOf("com.acme.math", "a", "x.y", "_", "A_1.b2")) compileOk(withHeader.format("\"$good\""))
        // 同一文件只出现一次。
        val twice = compileErrors("@file [ @jvmPackage(\"a\"), @jvmPackage(\"b\"), ]\nact main -> i32 { return 0 }")
        assertTrue(twice.single().contains("同一文件只能出现一次"), twice.toString())
    }

    @Test
    fun jvmPackageIsRejectedOnDeclarations() {
        (this run "@jvmPackage(\"com.acme\")\nfun f() -> i32 { return 1 }\nact main -> i32 { return f() }") compile
            "注解 @jvmPackage 只能写在文件头(@file [ @jvmPackage(\"com.acme.math\"), ])"
    }

    @Test
    fun headerOnlyAtTheVeryTop() {
        val message = "文件注解列表只能出现在文件开头"
        (this run "fun f() -> i32 { return 1 }\n@file [ @rawmem, ]\nact main -> i32 { return f() }") compile message
        (this run "@file [ @rawmem, ]\n@file [ @rawmem, ]\nact main -> i32 { return 0 }") compile message
    }

    @Test
    fun commentsAndBlankLinesMayPrecedeTheHeader() {
        compileOk("\n// 文件说明\n\n@file [\n    @rawmem, // 行尾注释\n]\n$pointerDecls\n$mainBody")
        // 文件注解对两个后端一视同仁:JVM 后端同样吃到 @lint。
        assertEquals("1\n", JvmTestSupport.run("@file [ @lint(\"var-never-written=ignore\"), ]\n$unwrittenVar"))
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(21)
}
