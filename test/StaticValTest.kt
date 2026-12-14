package lumos

import lumos.entry.Compiler
import lumos.entry.CompilerMode
import lumos.entry.Manifest
import lumos.entry.lsp.Completion
import lumos.entry.lsp.SymbolQuery
import lumos.shared.diag.CompileError
import lumos.shared.diag.Severity
import lumos.shared.fs.TempDirs
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 静态成员常量：`val A.a = 1` / `val B.b = 2` 在 struct/mark 上附加静态成员。
 * 后半部分是边界修复的锁定:与实例字段分表(struct 照常构造)、非入口文件与跨文件访问、
 * 三级别可见性(`pub impl` 并入成员)、常量管线对齐(前向引用/类型不匹配是诊断而非内部错误、
 * 快速模式的依赖边、`ffi val`/`@section`/链接期分级、`@when` 剪枝)、LSP 悬停/跳转/补全。
 */
class StaticValTest : LumosTest() {

    @Test
    fun structStaticValDeclared() {
        val src = """
            struct A {}
            val A.a = 1
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun markStaticValDeclared() {
        val src = """
            mark B
            val B.b = 2
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun structStaticValWithType() {
        val src = """
            struct A {}
            val A.a: i64 = 1
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun duplicateStaticMemberRejected() {
        val src = """
            struct A {}
            val A.a = 1
            val A.a = 2
            act main -> i32 { return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("重复的成员") })
    }

    @Test
    fun unknownOwnerRejected() {
        val src = """
            val Z.z = 1
            act main -> i32 { return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("未知的类型") })
    }

    @Test
    fun implBlockStructStaticVal() {
        val src = """
            struct A {}
            impl A {
                val a = 1
                val b = 2
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun implBlockMarkStaticVal() {
        val src = """
            mark B
            impl B {
                val b = 2
                val c = 3
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun implBlockWithExplicitType() {
        val src = """
            struct A {}
            impl A {
                val a: i64 = 1
                val b: i32 = 2
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun implBlockPub() {
        val src = """
            struct A {}
            pub impl A {
                val a = 1
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun implBlockExplicitOwnerInside() {
        val src = """
            struct A {}
            struct C {}
            impl A {
                val a = 1
                val C.c = 2
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun useStructStaticVal() {
        val src = """
            struct A {}
            val A.a = 41
            act main -> i32 {
                print(A.a)
                return 0
            }
        """.trimIndent()
        this run src expect "41\n"
    }

    @Test
    fun useMarkStaticVal() {
        val src = """
            mark B
            val B.b = 7
            act main -> i32 {
                print(B.b)
                return 0
            }
        """.trimIndent()
        this run src expect "7\n"
    }

    @Test
    fun useImplBlockStaticVal() {
        val src = """
            struct A {}
            impl A {
                val a = 10
                val b = 20
            }
            act main -> i32 {
                print(A.a)
                print(A.b)
                return 0
            }
        """.trimIndent()
        this run src expect "10\n20\n"
    }

    @Test
    fun useStructStaticValInExpression() {
        val src = """
            struct A {}
            val A.a = 3
            act main -> i32 {
                print(A.a + 2)
                return 0
            }
        """.trimIndent()
        this run src expect "5\n"
    }

    @Test
    fun unknownStaticMemberRejected() {
        val src = """
            struct A {}
            act main -> i32 {
                print(A.z)
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("没有静态成员") })
    }

    // ------------------------------------------------------------ 边界修复

    private fun project(vararg files: Pair<String, String>): Path {
        val d = TempDirs.create("lumos-static-")
        for ((p, t) in files) d.resolve(p).let { f -> f.parent?.let { Files.createDirectories(it) }; f.writeText(t) }
        return d
    }

    private fun compileErrors(d: Path, main: String): List<String> {
        val f = d.resolve("main.lm")
        f.writeText(main)
        return assertFailsWith<CompileError> { Compiler().emitLlvm(main, f.toString()) }
            .diagnostics.filter { it.severity == Severity.Error }.map { it.message }
    }

    private fun mainOf(body: String, uses: String = "") = "$uses\nact main -> i32 {\n$body\n    return 0\n}\n".trimStart('\n')

    private fun assertHas(message: String?, fragment: String) =
        assertTrue(message?.contains(fragment) == true, "期望含「$fragment」,实际:${message?.take(220)}")

    private val lib = """
        pub struct A {}
        pub val A.a = 1
        val A.hidden_default = 10
        prv val A.hidden_prv = 20
        pub impl A {
            val b = 2
            val pub_member = 3
        }
        impl A {
            val pkg_member = 4
            prv val prv_member = 5
        }
        pub mark M
        val M.m = 100
        mark L
        val L.l = 7
        pub val Sum = A.a + M.m + L.l
        pub fun total() -> i32 = A.a + A.b + A.hidden_default + A.hidden_prv + A.pub_member + A.pkg_member + A.prv_member + M.m + L.l
    """.trimIndent()

    // 静态成员与实例字段分表:带静态成员的 struct 照常按字段构造、取字段、比较。
    @Test
    fun structWithStaticMembersStaysInstantiable() {
        val src = """
            struct P { x: i32 }
            val P.origin_x = 5
            impl P {
                val name = "P"
                val scale: i64 = 2
            }
            act main -> i32 {
                val p = P#{ x: 1 }
                val q = p
                print(p.x)
                print(p.x + P.origin_x)
                print(P.scale)
                print(P.name)
                val same = if q == p { 1 } else { 0 }
                print(same)
                return 0
            }
        """.trimIndent()
        this run src expect "1\n6\n2\nP\n1\n"
        // 实例上没有静态成员:静态成员只能经类型名访问。
        this compile src.replace("print(P.scale)", "print(p.scale)") compile "P 没有字段 scale"
    }

    // 非入口文件可声明静态成员(owner 随类型内部化);跨文件经 lib.A.a 访问,可见性三级别生效。
    @Test
    fun staticMemberAcrossFiles() {
        val d = project("lib.lm" to lib)
        val use = "use lib = \"lib.lm\""
        val file = d.resolve("main.lm").toString()
        assertEquals(
            "1\n2\n108\n152\n",
            runProgram(mainOf("print(lib.A.a)\nprint(lib.A.b)\nprint(lib.Sum)\nprint(lib.total())", use), file),
        )
        // 什么都不写 = 包内可见:匿名包 = 整个程序,同包的导入者看得到。
        assertEquals("4\n", runProgram(mainOf("print(lib.A.pkg_member)", use), file))
        assertHas(compileErrors(d, mainOf("print(lib.A.hidden_prv)", use)).first(), "静态成员 A.hidden_prv 是文件私有的(prv),别的文件访问不到")
        assertHas(compileErrors(d, mainOf("print(lib.A.nope)", use)).first(), "A 没有静态成员 nope")
        // 静态成员不是可按名导入的顶层名:裸名不因 lib 的导入而可达。
        assertHas(compileErrors(d, mainOf("print(a)", use)).first(), "未定义")
    }

    // 跨包(清单依赖):只有 pub 可达——经 :: 全局根与按路径 use 一样;包内可见的成员在包外点名。
    @Test
    fun packageVisibleStaticNeedsSamePackage() {
        val math = """
            pub struct A {}
            pub val A.pubc = 1
            val A.pkgc = 2
            impl A {
                val pkgd = 3
            }
            pub impl A {
                val pubd = 4
            }
        """.trimIndent()
        fun manifest(appMain: String): Manifest {
            val d = project(
                "lib/lumos.toml" to "src = \"math.lm\"\n[package]\nname = \"mathlib\"\n",
                "lib/math.lm" to math,
                "lumos.toml" to "src = \"app\"\n[deps]\nmathlib = { path = \"lib\" }\n",
                "app/main.lm" to appMain,
            )
            return Manifest.load(d.resolve("lumos.toml"), error = { throw IllegalStateException(it) })!!
        }
        fun errors(m: Manifest) = assertFailsWith<CompileError> { Compiler().emitLlvmFromManifest(m) }
            .diagnostics.filter { it.severity == Severity.Error }.map { it.message }
        val viaRoot = "act main -> i32 {\n    print(::mathlib.A.pubc)\n    return 0\n}\n"
        Compiler().emitLlvmFromManifest(manifest(viaRoot))
        assertHas(errors(manifest(viaRoot.replace("A.pubc", "A.pkgc"))).first(), "静态成员 A.pkgc 是包内可见的(没写 pub),当前文件在包外")
        assertHas(errors(manifest(viaRoot.replace("A.pubc", "A.pkgd"))).first(), "静态成员 A.pkgd 是包内可见的(没写 pub),当前文件在包外")
        Compiler().emitLlvmFromManifest(manifest(viaRoot.replace("A.pubc", "A.pubd")))
        val viaPath = "use m = \"../lib/math.lm\"\nact main -> i32 {\n    print(m.A.pubd)\n    return 0\n}\n"
        Compiler().emitLlvmFromManifest(manifest(viaPath))
        assertHas(errors(manifest(viaPath.replace("A.pubd", "A.pkgd"))).first(), "包内可见的(没写 pub)")
    }

    // impl 块头的可见性并入没写可见性的成员;成员自身的 vis 优先。
    @Test
    fun implBlockVisibilityAppliesToMembersWithoutOwn() {
        val d = project(
            "lib.lm" to """
                pub struct A {}
                pub impl A {
                    val a = 1
                    prv val b = 2
                }
                prv impl A {
                    val c = 3
                    pub val d = 4
                }
            """.trimIndent(),
        )
        val use = "use lib = \"lib.lm\""
        assertEquals(
            "1\n4\n",
            runProgram(mainOf("print(lib.A.a)\nprint(lib.A.d)", use), d.resolve("main.lm").toString()),
        )
        assertHas(compileErrors(d, mainOf("print(lib.A.b)", use)).first(), "静态成员 A.b 是文件私有的(prv)")
        assertHas(compileErrors(d, mainOf("print(lib.A.c)", use)).first(), "静态成员 A.c 是文件私有的(prv)")
    }

    // 省略类型的静态成员按声明序推导:前向/自引用是诊断,不是内部错误。
    @Test
    fun forwardReferenceBetweenStaticsIsDiagnosed() {
        this compile """
            struct A {}
            val A.a = A.b + 1
            val A.b = 1
            act main -> i32 { return 0 }
        """ compile "常量 A.b 在引用点尚未声明"
        this compile """
            struct A {}
            val A.a = A.a
            act main -> i32 { return 0 }
        """ compile "常量 A.a 在引用点尚未声明"
        // 顶层常量引用更晚的静态成员同理;带类型的静态成员注册期类型已知,前向引用合法。
        this compile """
            struct A {}
            val K = A.late
            val A.late = 1
            act main -> i32 { return 0 }
        """ compile "常量 A.late 在引用点尚未声明"
        this run """
            struct A {}
            val A.a: i32 = A.b + 1
            val A.b: i32 = 1
            act main -> i32 {
                print(A.a)
                return 0
            }
        """ expect "2\n"
    }

    // 带类型的静态成员:初值按期望类型核对(此前不核对,错配拖到 LLVM 校验才崩)。
    @Test
    fun typedStaticMismatchIsDiagnosed() {
        this compile """
            struct A {}
            val A.a: i64 = "str"
            act main -> i32 { return 0 }
        """ compile "类型不匹配"
        this run """
            struct A {}
            val A.a: i64 = 2
            act main -> i32 {
                print(A.a + 1)
                return 0
            }
        """ expect "3\n"
    }

    // 静态成员的修饰与顶层 val 同一条管线:未知注解点名,@when 剪枝,ffi val 导出+段放置。
    @Test
    fun staticMemberModifiersFollowTopLevelVal() {
        this compile """
            struct A {}
            @foo val A.b = 2
            act main -> i32 { return 0 }
        """ compile "未知的常量修饰 @foo"
        this compile """
            struct A {}
            @when(%%manifest.arch == "no-such-arch")
            val A.a = 1
            act main -> i32 {
                print(A.a)
                return 0
            }
        """ compile "A 没有静态成员 a"
        val ir = Compiler().emitLlvm(
            """
                struct A {}
                impl A {
                    @section(".boot") ffi val Magic: u32 = h'12345678
                    @symbol("renamed") ffi val Other: u32 = h'7
                }
                act main -> i32 { return 0 }
            """.trimIndent(),
            "test.lm",
        )
        assertTrue("@Magic = constant i32 305419896, section \".boot\"" in ir, "静态成员的 ffi val 应导出并放置到段:\n$ir")
        assertTrue("@renamed = constant i32 7" in ir, ir)
        val used = ir.lineSequence().first { it.contains("@llvm.used") }
        assertTrue("@Magic" in used && "@renamed" in used, "导出的静态成员须登记保留:\n$used")
        // 导出符号名进同一张查重表:与顶层 ffi val 撞名点名。
        this compile """
            struct A {}
            ffi val Dup: u32 = 1
            impl A {
                ffi val Dup: u32 = 2
            }
            act main -> i32 { return 0 }
        """ compile "ffi 外部符号 Dup 重复"
    }

    // 链接期分级:初值含 &函数地址的静态成员实体化为全局,引用点 load(可被其他链接期常量引用)。
    @Test
    fun linkedStaticMemberHoldsFunctionAddress() {
        this run """
            @normal ffi act cb() { return }
            struct T {}
            impl T {
                val handler: Addr[act()] = &cb
                val table: [Addr[act()], 2] = #[&cb, &cb]
            }
            val Top: Addr[act()] = T.handler
            @rawmem act main -> i32 {
                val a: u64 = T.handler bitcast u64
                val b: u64 = T.table[0] bitcast u64
                val c: u64 = Top bitcast u64
                val same = if a == b && b == c { 1 } else { 0 }
                print(same)
                return 0
            }
        """ expect "1\n"
        this compile """
            @normal ffi act cb() { return }
            struct T {}
            impl T {
                val handler: Addr[act()] = &cb
            }
            def d() -> u64 = T.handler bitcast u64
            act main -> i32 { return 0 }
        """ compile "def 域不能引用"
    }

    // 快速模式:静态成员初值引用的 def 经依赖边可达(此前无边,被裁掉后求值失败)。
    @Test
    fun fastModeKeepsDefsReachableFromStaticInit() {
        val src = """
            struct A {}
            def triple(n: i32) -> i32 = n * 3
            val A.k: i32 = triple(14)
            act main -> i32 {
                print(A.k)
                return 0
            }
        """.trimIndent()
        val fast = Compiler(mode = CompilerMode.Fast).emitLlvm(src, "test.lm")
        assertTrue("i32 42" in fast, "快速模式下静态成员的 def 依赖应可达:\n$fast")
    }

    // 泛型 struct 模板可作 owner:静态成员属于类型本身,不随实例化复制。
    @Test
    fun genericStructOwnsStatics() {
        this run """
            struct Pair[K, V] { k: K, v: V }
            val Pair.count = 1
            impl Pair {
                val tag = "pair"
            }
            act main -> i32 {
                print(Pair.count)
                print(Pair.tag)
                val p = Pair[i32, string]#{ k: 1, v: "x" }
                print(p.k)
                print(p.v)
                return 0
            }
        """ expect "1\npair\n1\nx\n"
    }

    // 登记纪律:owner 先声明且同文件、不与实例字段同名、值域(无身份类型/标记)、路径形态。
    @Test
    fun staticMemberRegistrationRules() {
        this compile "val Z.z = 1\nstruct Z {}\nact main -> i32 { return 0 }" compile
            "未知的类型 Z:静态成员的 owner 必须是本文件先声明的 struct 或 mark"
        this compile "struct P { x: i32 }\nval P.x = 1\nact main -> i32 { return 0 }" compile
            "重复的成员 P.x:静态成员不能与实例字段同名"
        this compile "struct A {}\nval A.m: mut[i32] = mut(1)\nact main -> i32 { return 0 }" compile
            "静态成员是编译期常量,身份类型"
        this compile "mark K\nstruct A {}\nval A.k: K = K\nact main -> i32 { return 0 }" compile
            "标记不能作为静态成员值"
        this compile "struct A {}\nval a.b.c = 1\nact main -> i32 { return 0 }" compile
            "静态成员的 owner 必须是单个类型名"
        // 给别的文件的类型挂静态成员:点名——owner 必须是本文件声明的类型(依赖文件的类型名
        // 不在本文件根;经别名限定的多段路径在构建层已拒)。
        val d = project("lib2.lm" to "pub struct Q {}\n", "lib.lm" to "val Q.z = 1\npub fun g() -> i32 = Q.z\n")
        val mainText = "struct G {}\nuse lib2 = \"lib2.lm\"\nuse lib = \"lib.lm\"\nact main -> i32 { return 0 }"
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(mainText, d.resolve("main.lm").toString()) }
        assertHas(
            err.diagnostics.map { it.message }.firstOrNull { it.contains("Q") },
            "未知的类型 Q:静态成员的 owner 必须是本文件先声明的 struct 或 mark",
        )
        // 值名遮蔽类型名:限定让位给字段访问。
        this compile """
            struct A { f: i32 }
            val A.f2 = 7
            act main -> i32 {
                val A = 3
                print(A.f2)
                return 0
            }
        """ compile "只能对结构体取字段"
    }

    // LSP:静态成员引用有悬停(签名+种类+可见性)与跳转,类型名之后补全成员,impl 进关键字表。
    @Test
    fun lspHoverDefinitionAndCompletion() {
        val src = """
            struct A {}
            impl A {
                val size: i32 = 4
                val name = "a"
            }
            act main -> i32 {
                print(A.size)
                return 0
            }
        """.trimIndent()
        val line = 6
        val col = src.split('\n')[line].indexOf("size")
        val hover = SymbolQuery.hover(src, "t.lm", line, col)
        assertNotNull(hover)
        assertTrue(hover.contains("val A.size: i32") && hover.contains("静态成员常量"), hover)
        assertTrue(hover.contains("可见性"), hover)
        val def = SymbolQuery.definition(src, "t.lm", line, col)
        assertNotNull(def)
        assertEquals(3, def.second.line) // impl 块内 `val size` 的声明行(1 基)
        // `A.s` 之后补全:给出静态成员。
        val partial = src.replace("A.size)", "A.s)")
        val items = Completion.complete(partial, "t.lm", line, col + 1)
        assertTrue(items.any { it.label == "size" && it.detail?.contains("静态成员") == true }, items.toString())
        // 普通位置不把成员名当顶层名补全;impl 是关键字。
        val plain = Completion.complete("act main -> i32 {\n    imp\n    return 0\n}", "t.lm", 1, 7)
        assertTrue(plain.any { it.label == "impl" }, plain.toString())
    }
}
