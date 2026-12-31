package lumos

import lumos.entry.Compiler
import lumos.jvm.GeneratedClassLoader
import lumos.jvm.PROGRAM_CLASS
import lumos.shared.diag.CompileError
import lumos.shared.diag.Severity
import lumos.shared.fs.TempDirs
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 不透明外部类型 `opaque Name = "外部名"`：表示由外部定义，lumos 看不到内部。
 *
 * 值是句柄——只能从外部函数得到，传递即共享，只比同一性（`same`），没有字段、不能构造。
 * 身份规则（只收 `val` 参数、不进编译期常量、`==` 拒绝）与 `mut[T]`、identity struct 同一套。
 *
 * 它不是对象域的成员：原生后端把它当一个指针宽度、不参与引用计数的外来标记（C 那边看到的就是
 * `Name *`），所以能装进数组、struct 字段、变体载荷、元组，也能随 struct 的 C 视图过 FFI；
 * JVM 后端把它当外部名所指类的对象引用，不为它生成任何类。
 */
class OpaqueTypeTest : LumosTest() {
    // ------------------------------------------------------------ 规则(与后端无关)

    /** 原生路径的错误消息(能编译通过时为空)。 */
    private fun compileErrors(src: String): List<String> =
        try {
            Compiler().emitLlvm(src.trimIndent(), "test.lm")
            emptyList()
        } catch (e: CompileError) {
            e.diagnostics.filter { it.severity == Severity.Error }.map { it.message }
        }

    private val handle = "opaque Handle = \"java.lang.StringBuilder\"\n"

    @Test
    fun valuesComeOnlyFromTheOutside() {
        // 构造、取字段、struct 模式、print、str、数值转换:一律点名,而不是落进别的分支。
        for ((src, fragment) in listOf(
            "act main -> i32 {\n    val h = Handle#{}\n    return 0\n}" to "不透明类型 Handle 不能构造:它的值只能从外部函数得到",
            "fun f(h: Handle) -> i32 {\n    return h.size\n}" to "不透明类型 Handle 没有字段",
            "fun f(h: Handle) -> i32 {\n    return match h {\n        Handle#{ x: v } => v\n        _ => 0\n    }\n}" to "不能用 struct 模式拆解",
            "fun f(h: Handle) {\n    print(h)\n}" to "不透明类型 Handle 不能 print",
            "fun f(h: Handle) {\n    print(str(h))\n}" to "str 只接受 char、[i32] 或 string",
            "fun f(h: Handle) -> i64 {\n    return h as i64\n}" to "只能在数值类型之间转换",
        )) {
            val errors = compileErrors(handle + src)
            assertTrue(errors.any { fragment in it }, "$src\n→ $errors")
        }
    }

    @Test
    fun identityRulesAreTheSameAsIdentityTypes() {
        for ((src, fragment) in listOf(
            // == 没有内容相等,只有 same。
            "fun f(a: Handle, b: Handle) -> bool {\n    return a == b\n}" to "身份类型没有内容相等:用 same(a, b) 比较是否同一对象",
            // 只收 val 参数:共享句柄的副本回写没有意义。
            "fun f(inout h: Handle) {\n}" to "身份类型参数只收 val",
            // 编译期常量装不下运行期的句柄。
            "val h: Handle = Handle#{}" to "顶层 val 是编译期常量,身份类型(Handle)是运行时对象",
            // same 的两个实参必须是同一个不透明类型。
            "fun f(a: Handle, b: i32) -> bool {\n    return same(a, b)\n}" to "类型不匹配",
        )) {
            val errors = compileErrors(handle + src + "\nact main -> i32 {\n    return 0\n}").joinToString("\n")
            assertTrue(fragment in errors, "$src\n→ $errors")
        }
        // same 本身合法。
        Compiler().emitLlvm(handle + "fun f(a: Handle, b: Handle) -> bool {\n    return same(a, b)\n}\nact main -> i32 {\n    return 0\n}", "test.lm")
    }

    @Test
    fun externNameIsAJavaClassName() {
        val withName = "opaque Handle = %s\nact main -> i32 {\n    return 0\n}"
        for ((value, fragment) in listOf(
            "\"\"" to "不能为空",
            "\"1a.b\"" to "包名段 `1a`",
            "\"a..b\"" to "包名段 ``",
            "\"a.class\"" to "类名段 `class`",
            "\"true.b\"" to "包名段 `true`",
            "\"x.true\"" to "类名段 `true`",
            "\"a b.C\"" to "包名段 `a b`",
        )) {
            val errors = compileErrors(withName.format(value))
            assertTrue(errors.size == 1 && fragment in errors[0], "$value → $errors")
        }
        // 只有类名、嵌套类、带数字与下划线的段都合法。
        for (good in listOf("\"StringBuilder\"", "\"java.util.Map\$Entry\"", "\"a1._x.C2\"")) {
            assertTrue(compileErrors(withName.format(good)).isEmpty(), "$good")
        }
        // 不写外部名也合法:原生后端不需要它。
        assertTrue(compileErrors("opaque Handle\nact main -> i32 {\n    return 0\n}").isEmpty())
        // 未知转义在建树层点名(与 use 的路径同一条纪律)。
        assertTrue("未知转义" in compileErrors("opaque Handle = \"x\\qy\"\nact main -> i32 {\n    return 0\n}").single())
    }

    @Test
    fun externNameBindsOncePerFileAndTypeNamesAreUnique() {
        val twice = "opaque A = \"java.util.ArrayList\"\nopaque B = \"java.util.ArrayList\"\n"
        assertTrue("外部名 \"java.util.ArrayList\" 已由同一文件里的不透明类型 A 使用" in compileErrors(twice + "act main -> i32 {\n    return 0\n}").single())
        for ((decl, fragment) in listOf(
            "opaque A = \"java.util.ArrayList\"\nstruct A { x: i32 }" to "重复的结构体 A",
            "struct A { x: i32 }\nopaque A = \"java.util.ArrayList\"" to "重复的类型 A",
            "opaque A = \"java.util.ArrayList\"\nopaque A = \"java.util.LinkedList\"" to "重复的类型 A",
            "opaque A = \"java.util.ArrayList\"\nmark A" to "重复的类型 A",
            "opaque A = \"java.util.ArrayList\"\nvariant A { X }" to "重复的类型 A",
        )) {
            assertTrue(fragment in compileErrors("$decl\nact main -> i32 {\n    return 0\n}").joinToString("\n"), "$decl")
        }
    }

    @Test
    fun twoOpaqueTypesAreUnrelated() {
        val src = """
            opaque A = "java.util.ArrayList"
            opaque B = "java.util.LinkedList"
            fun f(a: A) -> i32 { return 1 }
            act g(b: B) -> i32 { return f(b) }
        """.trimIndent()
        val errors = compileErrors(src)
        assertTrue(errors.any { "类型不匹配" in it }, "$errors")
    }

    @Test
    fun mapValuesAreNotSupportedYet() {
        val errors = compileErrors(handle + "fun f() {\n    val m: Map[i32, Handle] = #{}\n}\n")
        assertTrue(errors.any { "Map 的值暂不支持 Handle" in it }, "$errors")
    }

    @Test
    fun annotationsOnOpaqueAreNamed() {
        assertTrue("opaque 注解 @foo 尚未实施" in compileErrors("@foo opaque A = \"java.util.ArrayList\"\nact main -> i32 {\n    return 0\n}").single())
    }

    // ------------------------------------------------------------ 原生:与真实 C 代码互操作

    /**
     * C 辅助。只读的静态对象是探雷:句柄上只要有任何写入(比如误发的引用计数),进程当场段错误。
     */
    private val helperC = """
        #include <stdint.h>
        #include <stdlib.h>
        static const char ro_a[] = "alpha-object";
        static const char ro_b[] = "beta-object";
        static int32_t tag_of(const void *h) {
            return h == (const void *)ro_a ? 1 : h == (const void *)ro_b ? 2 : 0;
        }
        const void *h_ro(int32_t which) { return which == 0 ? (const void *)ro_a : (const void *)ro_b; }
        int32_t h_tag(const void *h) { return tag_of(h); }
        static int32_t live = 0;
        void *h_new(int32_t v) { live++; int32_t *p = malloc(sizeof(int32_t)); *p = v; return p; }
        int32_t h_get(const void *h) { return *(const int32_t *)h; }
        void h_set(void *h, int32_t v) { *(int32_t *)h = v; }
        int32_t h_free(void *h) { live--; int32_t v = *(int32_t *)h; free(h); return v; }
        int32_t h_live(void) { return live; }
        const void *h_echo(const void *h) { return h; }
        typedef struct { int32_t n; const void *h; } Pair;
        int32_t pair_tag(Pair p) { return p.n * 10 + tag_of(p.h); }
        typedef struct { int8_t k; int32_t n; const void *h; } Rec;
        int32_t rec_tag(Rec r) { return r.k * 100 + r.n * 10 + tag_of(r.h); }
        static int32_t ro_num = 5;
        int32_t *h_num(void) { return &ro_num; }
        int32_t h_num_get(int32_t *p) { return *p; }
    """.trimIndent()

    private val decls = """
        opaque Handle
        struct Pair { n: i32, h: Handle }
        struct Outer { lo: i32, inner: Pair }
        ffi struct Rec { k: i8, n: i32, h: Handle }
        variant V { None, Some(Handle) }
        struct Box[T] { v: T }
        @normal ffi fun h_ro(which: i32) -> Handle
        @normal ffi fun h_tag(h: Handle) -> i32
        @normal ffi fun h_new(v: i32) -> Handle
        @normal ffi fun h_get(h: Handle) -> i32
        @rawmem ffi act h_set(h: Handle, v: i32)
        @normal ffi fun h_free(h: Handle) -> i32
        @normal ffi fun h_live() -> i32
        @normal ffi fun h_echo(h: Handle) -> Handle
        @normal ffi fun pair_tag(p: Pair) -> i32
        @normal ffi fun rec_tag(r: Rec) -> i32
        @rawmem ffi fun h_num() -> *i32
        @rawmem ffi fun h_num_get(p: *i32) -> i32
        fun pass(h: Handle) -> Handle { return h }
        fun id[T](x: T) -> T { return x }
        fun firstOf[T](xs: [T]) -> T { return xs[0] }
    """.trimIndent()

    private fun program(extra: String, body: String): String =
        decls + "\n" + extra.trimIndent() + "\n@rawmem act main -> i32 {\n" +
            body.trimIndent().prependIndent("    ") + "\n    return 0\n}"

    /** 单文件程序:落在临时目录的 test.lm,连同 C 辅助一起编译运行。 */
    private fun runWithHelper(src: String): String {
        val dir = TempDirs.create("lumos-opaque-")
        try {
            return buildAndRun(dir, dir.resolve("test.lm").also { it.writeText(src.trimIndent()) })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** 编译入口 [mainFile](lumos IR) + rt.c + C 辅助并运行。 */
    private fun buildAndRun(dir: java.nio.file.Path, mainFile: java.nio.file.Path): String {
        val irFile = dir.resolve("out.ll")
        val bin = dir.resolve("out")
        val text = mainFile.readText()
        irFile.toFile().writeText(Compiler().emitLlvm(text, mainFile.toString()))
        val rt = LlvmTestSupport.writeRtSources(dir)
        val helper = dir.resolve("helper.c")
        helper.writeText(helperC)
        // clang 驱动接受混合输入:编译 .ll/rt.c/helper.c 并链接对象级 .lm 内置运行时。
        val clang = ProcessBuilder(
            listOf("clang", "-std=c11", "-O0", "-Wno-override-module",
                "-I", dir.toString(), "-o", bin.toString(), irFile.toString(), helper.toString()) + rt.map { it.toString() } +
                LlvmTestSupport.builtinObjects.map { it.toString() },
        ).redirectErrorStream(true).start()
        val clangOut = clang.inputStream.readBytes().decodeToString()
        check(clang.waitFor() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
        val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
        val out = process.inputStream.readBytes().decodeToString()
        val code = process.waitFor()
        check(code == 0) { "program failed (exit $code):\n$out\n${irFile.toFile().readText()}" }
        return out
    }

    @Test
    fun nativeHandlesCrossFfiAndCompareByIdentity() {
        val out = runWithHelper(
            program("",
                """
                val a = h_ro(0)
                val b = h_ro(1)
                val a2 = h_ro(0)
                print(if same(a, a2) { 1 } else { 0 })
                print(if same(a, b) { 1 } else { 0 })
                print(h_tag(a))
                print(h_tag(pass(b)))
                print(h_tag(h_echo(a)))
                """,
            ),
        )
        // 同一个外部对象两次取到的是同一个句柄;不同的对象不是;lumos 函数与 C 函数原样传递。
        assertEquals("1\n0\n1\n2\n1\n", out)
    }

    @Test
    fun nativeHandlesFlowThroughLambdasBranchesArraysAndStructs() {
        val out = runWithHelper(
            program("variant Err { NotFound }\nfun find(which: i32) -> Handle or Err {\n    if which > 1 { return fail NotFound }\n    return h_ro(which)\n}",
                """
                val a = h_ro(0)
                val b = h_ro(1)
                val f = lambda { *x: Handle -> h_tag(x) }
                print(f(a))
                val c = if true { a } else { b }
                print(h_tag(c))
                var m = a
                print(h_tag(m))
                m = b
                print(h_tag(m))
                val hs = #[a, b, a]
                val z = hs[2]
                print(h_tag(z))
                val p = Pair#{ n: 3, h: b }
                print(h_tag(p.h))
                print(pair_tag(p))
                val p1 = Pair#{ n: 1, h: a }
                val p2 = Pair#{ n: 2, h: b }
                val ps = #[p1, p2]
                print(pair_tag(ps[1]))
                print(h_tag(id(a)))
                print(h_tag(firstOf(#[b, a])))
                print(h_tag(find(0) or (h_ro(1))))
                print(h_tag(find(5) or (h_ro(1))))
                """,
            ),
        )
        assertEquals("1\n1\n1\n2\n1\n2\n32\n22\n1\n2\n1\n2\n", out)
    }

    @Test
    fun nativeHandlesInHeapObjectsAliasAndAreFreedByTheOwner() {
        val out = runWithHelper(
            program("",
                """
                val m = h_new(7)
                val m2 = m
                print(h_get(m))
                print(if same(m, m2) { 1 } else { 0 })
                h_set(m, 9)
                print(h_get(m2))
                print(h_free(m))
                print(h_live())
                val x = h_new(1)
                val y = h_new(2)
                print(if same(x, y) { 1 } else { 0 })
                print(h_free(x) + h_free(y))
                print(h_live())
                """,
            ),
        )
        // 赋值是同一个句柄(经 m 的写入 m2 看得见);释放归外部函数,活性计数随之归零。
        assertEquals("7\n1\n9\n9\n0\n0\n3\n0\n", out)
    }

    @Test
    fun nativeHandlesInEveryValuePosition() {
        val out = runWithHelper(
            program("",
                """
                val a = h_ro(0)
                val b = h_ro(1)
                val m = mut(a)
                m[] = b
                print(if same(m[], b) { 1 } else { 0 })
                val fs: [Handle, 3] = #[a, b, a]
                print(h_tag(fs[1]))
                val zs: [Handle] = array(2)
                print(h_tag(zs[0]))
                val v = V.Some(b)
                match v {
                    V.Some(x) => print(h_tag(x))
                    V.None => print(9)
                }
                val t = (a, 7)
                print(h_tag(t.v1) * 10 + t.v2)
                val box = Box[Handle]#{ v: b }
                print(h_tag(box.v))
                val p = Pair#{ n: 4, h: a }
                print(h_tag(p.h) * 10 + p.n)
                var q = Pair#{ n: 5, h: a }
                q.h = b
                print(h_tag(q.h))
                val hs = #[a, b, a]
                var n = 0
                for h in hs {
                    n = n + h_tag(h)
                }
                print(n)
                val o = Outer#{ lo: 6, inner: Pair#{ n: 1, h: b } }
                print(h_tag(o.inner.h))
                var arr = #[a, a]
                arr[0] = b
                print(h_tag(arr[0]))
                """,
            ),
        )
        // 未赋值数组的元素是零值:空句柄,C 那边看到的是 NULL。
        assertEquals("1\n2\n0\n2\n17\n2\n14\n2\n4\n2\n2\n", out)
    }

    @Test
    fun nativeStructsWithHandlesCrossFfiAsPointers() {
        val out = runWithHelper(
            program("",
                """
                val a = h_ro(0)
                val b = h_ro(1)
                val p = Pair#{ n: 3, h: b }
                print(pair_tag(p))
                val r = Rec#{ k: 1, n: 2, h: a }
                print(rec_tag(r))
                """,
            ),
        )
        // 普通 struct 的隐式视图与 ffi struct:句柄在 C 视图里都是指针。
        assertEquals("32\n121\n", out)
    }

    @Test
    fun nativePointerWidthPayloadsInVariantsAreNotTruncated() {
        // 变体的载荷槽对非对象载荷走 4 字节通道;指针宽度的载荷(不透明类型,以及 *T)必须整值存取。
        val out = runWithHelper(
            program("variant P { None, Some(*i32) }",
                """
                val a = h_ro(1)
                val v = V.Some(a)
                match v {
                    V.Some(x) => print(h_tag(x))
                    V.None => print(9)
                }
                val p = P.Some(h_num())
                match p {
                    P.Some(x) => print(h_num_get(x))
                    P.None => print(8)
                }
                """,
            ),
        )
        assertEquals("2\n5\n", out)
    }

    @Test
    fun nativeHandlesAreNeverRefcounted() {
        val ir = Compiler().emitLlvm(
            program("",
                """
                val a = h_ro(0)
                val b = pass(a)
                var c = b
                c = h_ro(1)
                print(h_tag(c) + h_tag(a))
                """,
            ),
        )
        // main 里只有句柄与整数:一次引用计数都不该有(对象的程序在别处照常计数)。
        val mainBody = Regex("""(?s)define [^\n]*@fn_main\([^)]*\) \{(.*?)\n\}""").find(ir)?.groupValues?.get(1)
        val passBody = Regex("""(?s)define [^\n]*@fn_pass\([^)]*\) \{(.*?)\n\}""").find(ir)?.groupValues?.get(1)
        assertNotNull(mainBody)
        assertNotNull(passBody)
        for ((name, body) in listOf("main" to mainBody, "pass" to passBody)) {
            assertFalse(Regex("rt_retain|rt_release").containsMatchIn(body), "$name:\n$body")
        }
    }

    @Test
    fun nativeOpaqueTypeDeclaredInAnImportedFile() {
        val d = TempDirs.create("lumos-opaque-lib-")
        try {
            d.resolve("lib.lm").writeText("opaque Handle\n")
            val main = """
                use "lib.lm"
                @normal ffi fun h_ro(which: i32) -> lib.Handle
                @normal ffi fun h_tag(h: lib.Handle) -> i32
                fun pass(h: lib.Handle) -> lib.Handle { return h }
                act main -> i32 {
                    print(h_tag(pass(h_ro(1))))
                    return 0
                }
            """.trimIndent()
            val out = buildAndRun(d, d.resolve("main.lm").also { it.writeText(main) })
            assertEquals("2\n", out)
        } finally {
            d.toFile().deleteRecursively()
        }
    }

    // ------------------------------------------------------------ JVM:外部名所指类的对象引用

    private val jvmSrc = """
        opaque StringBuilder = "java.lang.StringBuilder"
        opaque Date = "java.util.Date"
        opaque SqlDate = "java.sql.Date"
        opaque Entry = "java.util.Map${'$'}Entry"
        struct Holder { tag: i32, sb: StringBuilder }
        variant V { None, Some(StringBuilder) }
        struct Box[T] { v: T }

        fun echo(x: StringBuilder) -> StringBuilder { return x }
        fun sameH(a: StringBuilder, b: StringBuilder) -> bool { return same(a, b) }
        fun hold(sb: StringBuilder) -> Holder { return Holder#{ tag: 7, sb: sb } }
        fun unhold(h: Holder) -> StringBuilder { return h.sb }
        fun arr(sb: StringBuilder) -> StringBuilder {
            val xs = #[sb, sb, sb]
            return xs[1]
        }
        fun viaLambda(sb: StringBuilder) -> StringBuilder {
            val f = lambda { *x: StringBuilder -> x }
            return f(sb)
        }
        fun rebind(sb: StringBuilder, other: StringBuilder) -> StringBuilder {
            var m = sb
            m = other
            return m
        }
        fun viaVariant(sb: StringBuilder) -> bool {
            val v = V.Some(sb)
            val r = match v {
                V.Some(x) => x
                V.None => sb
            }
            return same(r, sb)
        }
        fun viaBox(sb: StringBuilder) -> bool {
            val b = Box[StringBuilder]#{ v: sb }
            return same(b.v, sb)
        }
        fun viaMut(sb: StringBuilder) -> bool {
            val m = mut(sb)
            return same(m[], sb)
        }
        fun viaTuple(sb: StringBuilder) -> bool {
            val t = (sb, 1)
            return same(t.v1, sb)
        }
        fun which(d: Date) -> i32 { return 1 }
        fun entryType(e: Entry) -> i32 { return 2 }
        act main -> i32 {
            print(1)
            return 0
        }
    """.trimIndent()

    private class Loaded(val prog: Class<*>) {
        fun method(name: String) = prog.methods.first { it.name == "lm_$name" }
        fun call(name: String, vararg args: Any?): Any? = method(name).invoke(null, *args)
    }

    private fun load(src: String): Pair<Loaded, Map<String, ByteArray>> {
        val o = Compiler().compileToJvmOutput(src.trimIndent(), "test.lm")
        val loader = GeneratedClassLoader(o.classes, GeneratedClassLoader::class.java.classLoader)
        return Loaded(Class.forName(o.mainClass.replace('/', '.'), true, loader)) to o.classes
    }

    private fun signature(c: Loaded, name: String): String =
        c.method(name).let { "(${it.parameterTypes.joinToString(", ") { it.typeName }}) -> ${it.returnType.typeName}" }

    @Test
    fun jvmUsesTheBoundClassAndGeneratesNothingForTheType() {
        val (bare, bareClasses) = load(
            "opaque StringBuilder = \"java.lang.StringBuilder\"\n" +
                "fun echo(x: StringBuilder) -> StringBuilder { return x }\nact main -> i32 {\n    return 0\n}",
        )
        // 不为不透明类型生成任何类。
        assertEquals(setOf(PROGRAM_CLASS), bareClasses.keys)
        assertEquals("(java.lang.StringBuilder) -> java.lang.StringBuilder", signature(bare, "echo"))
        val (c, classes) = load(jvmSrc)
        // 函数描述符直接用外部名所指的类(嵌套类按二进制名)。
        assertFalse(classes.keys.isEmpty())
        assertEquals("(java.lang.StringBuilder) -> java.lang.StringBuilder", signature(c, "echo"))
        assertEquals("(java.lang.StringBuilder, java.lang.StringBuilder) -> int", signature(c, "sameH"))
        assertEquals("(java.util.Date) -> int", signature(c, "which"))
        assertEquals("(java.util.Map\$Entry) -> int", signature(c, "entryType"))
        val holder = c.call("hold", StringBuilder("x"))!!::class.java
        assertEquals("int", holder.getDeclaredField("f_f_Holder_tag").type.name)
        assertEquals("java.lang.StringBuilder", holder.getDeclaredField("f_f_Holder_sb").type.name)
    }

    @Test
    fun jvmHandlesKeepReferenceIdentity() {
        val (c, _) = load(jvmSrc)
        val sb = StringBuilder("alpha")
        val other = StringBuilder("beta")
        assertTrue(c.call("echo", sb) === sb)
        assertEquals(1, c.call("sameH", sb, sb))
        assertEquals(0, c.call("sameH", sb, other))
        assertTrue(c.call("unhold", c.call("hold", sb)) === sb)
        assertTrue(c.call("arr", sb) === sb)
        assertTrue(c.call("viaLambda", sb) === sb)
        assertTrue(c.call("rebind", sb, other) === other)
        // 变体载荷、泛型 struct 字段、mut 盒、元组:装进去再取出来还是同一个引用。
        for (name in listOf("viaVariant", "viaBox", "viaMut", "viaTuple")) {
            assertEquals(1, c.call(name, sb), name)
        }
        assertEquals(2, c.call("entryType", hashMapOf("k" to "v").entries.first()))
    }

    @Test
    fun jvmRunsTheProgramWithOpaqueTypesInScope() {
        assertEquals("1\n", JvmTestSupport.run(jvmSrc))
    }

    @Test
    fun jvmUnboundOpaqueIsReportedAtItsDeclaration() {
        val e = assertFailsWith<CompileError> {
            Compiler().compileToJvmOutput("opaque Foo\nfun f(x: Foo) -> Foo { return x }\nact main -> i32 {\n    return 0\n}", "test.lm")
        }
        val d = e.diagnostics.filter { it.severity == Severity.Error }.single()
        assertTrue("不透明类型 `Foo` 没有 JVM 绑定" in d.message && "opaque Foo = \"包.类\"" in d.message, d.message)
        assertEquals("test.lm", d.fileName?.substringAfterLast('/'))
        assertEquals(1, d.span.line)
        // 只声明不使用:没有绑定也照常通过(原生那边的声明文件可以原样拿给 JVM 后端)。
        Compiler().compileToJvmOutput("opaque Foo\nact main -> i32 {\n    return 0\n}", "test.lm")
    }

    @Test
    fun jvmPackageUnitDoesNotAffectOpaqueTypes() {
        // 外部类在它自己的包里,与文件的 @jvmPackage(本文件生成的类放哪)无关。
        val src = "@file [ @jvmPackage(\"org.app\"), ]\n" + jvmSrc
        val (c, classes) = load(src)
        assertEquals("(java.lang.StringBuilder) -> java.lang.StringBuilder", signature(c, "echo"))
        assertTrue("org/app/Program" in classes && "org/app/S_s_Holder" in classes, classes.keys.toString())
        assertEquals(0, lumos.jvm.GeneratedRunner.run(Compiler().compileToJvm(src, "test.lm"), "org/app/Program").code)
    }

    @Test
    fun jvmOpaqueDeclaredInAnImportedFile() {
        val d = TempDirs.create("lumos-opaque-jvm-")
        try {
            d.resolve("lib.lm").writeText("opaque Handle = \"java.lang.StringBuilder\"\nfun tag(h: Handle) -> Handle { return h }\n")
            val main = "use \"lib.lm\"\nfun f(h: lib.Handle) -> lib.Handle { return lib.tag(h) }\nact main -> i32 {\n    return 0\n}"
            val o = Compiler().compileToJvmOutput(main, d.resolve("main.lm").toString())
            val loader = GeneratedClassLoader(o.classes, GeneratedClassLoader::class.java.classLoader)
            val prog = Loaded(Class.forName(PROGRAM_CLASS.replace('/', '.'), true, loader))
            val sb = StringBuilder("x")
            assertEquals("(java.lang.StringBuilder) -> java.lang.StringBuilder", signature(prog, "f"))
            assertTrue(prog.call("f", sb) === sb)
        } finally {
            d.toFile().deleteRecursively()
        }
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(22)
}
