package lumos

import lumos.entry.Compiler
import lumos.jvm.JvmArtifact
import lumos.jvm.JvmUnsupported
import lumos.shared.diag.CompileError
import lumos.shared.diag.Severity
import lumos.shared.fs.TempDirs
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * ffi 声明的 JVM 绑定：`@jvmStatic` / `@jvmMethod` / `@jvmNew`。
 *
 * 声明还是原来的 `ffi fun` / `ffi act`（能力域强制表态、黑盒纪律照旧），JVM 后端按绑定把函数生成为对 Java
 * 方法的转发；原生后端不读绑定，照旧绑 C 符号——同一个声明可以两个绑定都写。
 *
 * - 描述符显式写出，Check 把它与 lumos 签名逐项对上（类型域见下）；
 * - 边界换算：`i128`/`u128` 的返回值回绕到 lumos 的值域，`string` 与不透明类型的 null 返回转 trap，
 *   描述符是 `C` 的 `char` 参数查 16 位范围（`I` 是 Java 的码点形参，按 int 原样传）；
 * - Java 方法抛出的 `Exception` 转成 trap（`rt: <类名>: <消息>`，退出码 134）；
 * - `ffi` 签名的类型域按目标后端核对：原生按 C ABI（`char`、超过 64 位的整数不收），JVM 按绑定的域。
 */
class JvmBindingTest : LumosTest() {
    private val decls = """
        opaque StringBuilder = "java.lang.StringBuilder"
        opaque List = "java.util.List"

        @normal @jvmStatic("java.lang.Math", "sqrt", "(D)D")
        ffi fun sqrt(x: f64) -> f64
        @normal @jvmStatic("java.lang.Math", "max", "(FF)F")
        ffi fun maxf(a: f32, b: f32) -> f32
        @normal @jvmStatic("java.lang.Integer", "parseInt", "(Ljava/lang/String;)I")
        ffi fun parse_int(s: string) -> i32
        @normal @jvmStatic("java.lang.Integer", "toUnsignedString", "(I)Ljava/lang/String;")
        ffi fun unsigned_str(v: u32) -> string
        @normal @jvmStatic("java.lang.Long", "compareUnsigned", "(JJ)I")
        ffi fun cmp_u(a: u64, b: u64) -> i32
        @normal @jvmStatic("java.lang.Boolean", "toString", "(Z)Ljava/lang/String;")
        ffi fun bool_str(b: bool) -> string
        @normal @jvmStatic("java.math.BigInteger", "valueOf", "(J)Ljava/math/BigInteger;")
        ffi fun big(v: i64) -> i128
        @normal @jvmMethod("shiftLeft", "(I)Ljava/math/BigInteger;")
        ffi fun shl(a: i128, n: i32) -> i128
        @normal @jvmMethod("longValue", "()J")
        ffi fun to_long(a: i128) -> i64
        @normal @jvmMethod("length", "()I")
        ffi fun len(s: string) -> i32
        @normal @jvmMethod("toUpperCase", "()Ljava/lang/String;")
        ffi fun to_upper(s: string) -> string
        @normal @jvmMethod("charAt", "(I)C")
        ffi fun char_at(s: string, i: i32) -> char
        @normal @jvmMethod("indexOf", "(I)I")
        ffi fun index_of(s: string, c: char) -> i32
        @normal @jvmMethod("isEmpty", "()Z")
        ffi fun is_empty(s: string) -> bool
        @normal @jvmMethod("substring", "(I)Ljava/lang/String;")
        ffi fun substring(s: string, from: i32) -> string
        @normal @jvmNew("java.lang.StringBuilder", "(Ljava/lang/String;)V")
        ffi fun new_sb(s: string) -> StringBuilder
        @normal @jvmMethod("append", "(C)Ljava/lang/StringBuilder;")
        ffi fun append_char(sb: StringBuilder, c: char) -> StringBuilder
        @normal @jvmMethod("append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;")
        ffi fun append(sb: StringBuilder, s: string) -> StringBuilder
        @normal @jvmMethod("toString", "()Ljava/lang/String;")
        ffi fun to_string(sb: StringBuilder) -> string
        @normal @jvmNew("java.util.ArrayList", "()V")
        ffi fun new_list() -> List
        @normal @jvmMethod("size", "()I", interface = true)
        ffi fun size(xs: List) -> i32
        @normal @jvmMethod("add", "(Ljava/lang/Object;)Z", interface = true)
        ffi fun add(xs: List, x: string) -> bool
        @normal @jvmStatic("java.lang.System", "identityHashCode", "(Ljava/lang/Object;)I")
        ffi act identity_code(sb: StringBuilder) -> i32
    """.trimIndent()

    private fun program(body: String): String =
        decls + "\nact main -> i32 {\n" + body.trimIndent().prependIndent("    ") + "\n    return 0\n}"

    private fun runOnJvm(body: String): String = JvmTestSupport.run(program(body))

    private class Run(val code: Int, val output: String)

    private fun runRaw(body: String): Run = JvmTestSupport.runRaw(program(body)).let { Run(it.code, it.merged) }

    /** JVM 后端的错误消息（签名域按 JVM 绑定核对）；能编译通过时为空。 */
    private fun jvmErrors(src: String): List<String> =
        try {
            Compiler().compileToJvmOutput(src.trimIndent(), "test.lm")
            emptyList()
        } catch (e: CompileError) {
            e.diagnostics.filter { it.severity == Severity.Error }.map { it.message }
        }

    private fun oneError(src: String): String = jvmErrors(src).single()

    // ------------------------------------------------------------ 运行

    @Test
    fun staticMethodsCarryEveryBoundaryType() {
        val out = runOnJvm(
            """
            print(sqrt(2.0))
            print(maxf(1.5'f32, 2.5'f32))
            print(parse_int("42"))
            print(unsigned_str(4294967295'u32))
            print(cmp_u(1'u64, 2'u64))
            print(bool_str(true))
            print(big(3'i64) + big(4'i64))
            print(shl(big(1'i64), 127))
            print(to_long(big(5'i64)))
            """,
        )
        // i128 的返回值回绕到 lumos 的值域:BigInteger.shiftLeft(1, 127) 超出 128 位,按 i128 解释是 -2^127。
        assertEquals("1.41421\n2.5\n42\n4294967295\n-1\ntrue\n7\n-170141183460469231731687303715884105728\n5\n", out)
    }

    @Test
    fun instanceMethodsOnStrings() {
        val out = runOnJvm(
            """
            print(len("hello"))
            print(to_upper("abc"))
            print(char_at("hello", 1))
            print(index_of("hello", 'l))
            print(if is_empty("") { 1 } else { 0 })
            print(substring("hello", 2))
            """,
        )
        assertEquals("5\nABC\ne\n2\n1\nllo\n", out)
    }

    @Test
    fun constructorsOpaqueTypesAndInterfaces() {
        val out = runOnJvm(
            """
            val sb = new_sb("a")
            val sb2 = append(sb, "b")
            print(if same(sb, sb2) { 1 } else { 0 })
            print(to_string(sb2))
            val xs = new_list()
            print(size(xs))
            print(if add(xs, "x") { 1 } else { 0 })
            print(size(xs))
            print(if identity_code(sb) == identity_code(sb) { 1 } else { 0 })
            """,
        )
        // append 返回的是接收者本身(same 成立);ArrayList 经 List 接口的方法使用;Object 形参收 string。
        assertEquals("1\nab\n0\n1\n1\n1\n", out)
    }

    @Test
    fun javaExceptionsBecomeTraps() {
        val r = runRaw("print(parse_int(\"x\"))")
        assertEquals(134, r.code)
        assertEquals("rt: java.lang.NumberFormatException: For input string: \"x\"\n", r.output)
    }

    @Test
    fun charParametersFollowTheDescriptor() {
        // 描述符是 C 的查 16 位范围(lumos 的 char 是 Unicode 标量,Java 的 char 只有 16 位)。
        assertEquals("ab\n", runOnJvm("print(to_string(append_char(new_sb(\"a\"), 'b)))"))
        val r = runRaw("print(to_string(append_char(new_sb(\"a\"), \"😀\"[0])))")
        assertEquals(134, r.code)
        assertEquals("rt: char 超出 Java char 的范围(0..65535): 128512\n", r.output)
        // 描述符是 I 的是 Java 的码点形参:原样传,不设 16 位上限。
        assertEquals("1\n", runOnJvm("print(index_of(\"x😀y\", \"😀\"[0]))"))
    }

    @Test
    fun boundFunctionsWorkAsValuesAndInsideLambdas() {
        val out = runOnJvm(
            """
            val fs = #[sqrt, sqrt]
            print(fs[1](9.0))
            val f = lambda { *s: string -> to_upper(s) }
            print(f("ok"))
            """,
        )
        assertEquals("3\nOK\n", out)
    }

    @Test
    fun executableJarRunsTheBindingsOnAPlainJava() {
        val d = TempDirs.create("lumos-jvmbind-")
        try {
            val o = Compiler().compileToJvmOutput(program("print(to_string(append(new_sb(\"jar\"), \"!\")))\nprint(len(\"abc\"))"), "app.lm")
            val jar = d.resolve("app.jar")
            JvmArtifact.writeJar(jar, o.classes, JvmArtifact.runtimeClasses() + JvmArtifact.kotlinStdlibClasses(), o.mainClass)
            val p = ProcessBuilder(listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", jar.toString()))
                .redirectErrorStream(true).start()
            assertEquals("jar!\n3\n", p.inputStream.readBytes().decodeToString())
            assertEquals(0, p.waitFor())
        } finally {
            d.toFile().deleteRecursively()
        }
    }

    // ------------------------------------------------------------ 签名的域按后端核对

    @Test
    fun nativeBackendIgnoresTheBindingAndJvmUsesIt() {
        // 同一个声明两个绑定都写:原生调 C 符号 c_abs,JVM 调 Math.abs。
        val src = """
            @normal @symbol("c_abs") @jvmStatic("java.lang.Math", "abs", "(I)I")
            ffi fun c_abs(x: i32) -> i32
            act main -> i32 {
                print(c_abs(0 - 5))
                return 0
            }
        """.trimIndent()
        assertEquals("5\n", JvmTestSupport.run(src))
        val d = TempDirs.create("lumos-jvmbind-c-")
        try {
            val irFile = d.resolve("out.ll")
            val bin = d.resolve("out")
            irFile.toFile().writeText(Compiler().emitLlvm(src, "test.lm"))
            val rt = LlvmTestSupport.writeRtSources(d)
            val helper = d.resolve("helper.c")
            helper.writeText("int c_abs(int x) { return x < 0 ? -x : x; }\n")
            // clang 驱动接受混合输入:编译 .ll/rt.c/helper.c 并链接对象级 .lm 内置运行时。
            val clang = ProcessBuilder(
                listOf("clang", "-std=c11", "-O0", "-Wno-override-module", "-I", d.toString(), "-o", bin.toString(),
                    irFile.toString(), helper.toString()) + rt.map { it.toString() } + LlvmTestSupport.builtinObjects.map { it.toString() },
            ).redirectErrorStream(true).start()
            val clangOut = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor() == 0) { "clang failed:\n$clangOut" }
            val p = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            assertEquals("5\n", p.inputStream.readBytes().decodeToString())
            check(p.waitFor() == 0)
        } finally {
            d.toFile().deleteRecursively()
        }
    }

    @Test
    fun signatureDomainFollowsTheTargetBackend() {
        val src = """
            @normal @jvmMethod("charAt", "(I)C")
            ffi fun char_at(s: string, i: i32) -> char
            act main -> i32 {
                print(char_at("abc", 1))
                return 0
            }
        """.trimIndent()
        // JVM 后端:char 是绑定域里的类型。
        assertEquals("b\n", JvmTestSupport.run(src))
        // 原生后端(以及不知道后端的检查通道):声明仍是一个 C 符号声明,签名要过 C ABI 的域。
        val native = assertFailsWith<CompileError> { Compiler().emitLlvm(src, "test.lm") }
            .diagnostics.filter { it.severity == Severity.Error }.map { it.message }
        assertTrue(
            native.any { "带 JVM 绑定的 ffi 声明在原生上仍是一个 C 符号声明" in it && "Char" in it },
            native.toString(),
        )
    }

    @Test
    fun unboundFfiIsRejectedByTheJvmBackendWithAPointerToTheBindings() {
        val e = assertFailsWith<JvmUnsupported> {
            Compiler().compileToJvmOutput("@rawmem ffi fun get_addr() -> *i32\n@rawmem act main -> i32 {\n    return 0\n}", "test.lm")
        }
        assertTrue("给它写 @jvmStatic/@jvmMethod/@jvmNew 即可绑定到 Java 方法" in e.message!!, e.message)
    }

    // ------------------------------------------------------------ 绑定的形态与描述符(Check)

    private val i32Pair = "@normal @jvmStatic(\"java.lang.Math\", \"max\", \"(II)I\")\nffi fun mx(a: i32, b: i32) -> i32\nact main -> i32 {\n    print(mx(1, 2))\n    return 0\n}"

    @Test
    fun bindingTakesStringLiteralsInASpecificShape() {
        for ((src, fragment) in listOf(
            "@jvmStatic(\"java.lang.Math\", \"sqrt\")\nffi fun f(x: f64) -> f64" to "注解 @jvmStatic 需要 3 个字符串字面量参数",
            "@jvmMethod(\"length\")\nffi fun f(s: string) -> i32" to "注解 @jvmMethod 需要 2 个字符串字面量参数",
            "@jvmStatic(\"java.lang.Math\", \"sqrt\", \"D)D\")\nffi fun f(x: f64) -> f64" to "不是合法的 JVM 方法描述符",
            "@jvmStatic(\"java.lang.Math\", \"sqrt\", \"(D)D\", 1)\nffi fun f(x: f64) -> f64" to "需要 3 个字符串字面量参数",
            "@jvmStatic(\"java.lang.Math\", \"sqrt\", \"(D)D\", interface = true)\nffi fun f(x: f64) -> f64" to "不接受这个命名参数",
            "@jvmStatic(\"1a.b\", \"sqrt\", \"(D)D\")\nffi fun f(x: f64) -> f64" to "包名段 `1a`",
            "@jvmStatic(\"java.lang.Math\", \"sq rt\", \"(D)D\")\nffi fun f(x: f64) -> f64" to "不是合法的 Java 方法名",
        )) {
            val src2 = "@normal $src\nact main -> i32 {\n    return 0\n}"
            assertTrue(fragment in oneError(src2), "$src\n→ ${jvmErrors(src2)}")
        }
        // 合法的形态:def 函数可以当实参(注解实参在 Check 折常量,与 @symbol 同一条通路)。
        assertTrue(
            jvmErrors(
                """
                def pkg() -> string { return "java.lang.Math" }
                @normal @jvmStatic(pkg(), "sqrt", "(D)D")
                ffi fun f(x: f64) -> f64
                act main -> i32 {
                    return 0
                }
                """.trimIndent(),
            ).isEmpty(),
        )
    }

    @Test
    fun descriptorMustMatchTheSignature() {
        fun with(ann: String, sig: String) = "@normal $ann\n$sig\nact main -> i32 {\n    return 0\n}"
        for ((src, fragment) in listOf(
            with("@jvmStatic(\"java.lang.Math\", \"max\", \"(I)I\")", "ffi fun mx(a: i32, b: i32) -> i32") to
                "描述符有 1 个参数,签名的参数有 2 个",
            with("@jvmStatic(\"java.lang.Math\", \"abs\", \"(J)I\")", "ffi fun c_abs(x: i32) -> i32") to
                "第 1 个参数是 `i32`(描述符里是 `J`),应为 `I`",
            with("@jvmStatic(\"java.lang.Math\", \"abs\", \"(I)J\")", "ffi fun c_abs(x: i32) -> i32") to
                "返回类型是 `i32`(描述符里是 `J`),应为 `I`",
            with("@jvmStatic(\"java.lang.System\", \"exit\", \"(I)V\")", "ffi fun bye(code: i32) -> i32") to
                "返回类型是 `i32`(描述符里是 `V`),应为 `I`",
            with("@jvmMethod(\"length\", \"()I\")", "ffi fun len(s: string, n: i32) -> i32") to
                "描述符有 0 个参数,签名的参数(接收者之外)有 1 个",
            with("@jvmMethod(\"length\", \"(I)I\")", "ffi fun len(s: string) -> i32") to
                "描述符有 1 个参数,签名的参数(接收者之外)有 0 个",
            with("@jvmMethod(\"isEmpty\", \"()Ljava/lang/String;\")", "ffi fun is_empty(s: string) -> bool") to
                "返回类型是 `bool`(描述符里是 `Ljava/lang/String;`),应为 `Z`",
            // 字符串形参只放行到 Object:别的超类型不认。
            with("@jvmMethod(\"contentEquals\", \"(Ljava/lang/CharSequence;)Z\")", "ffi fun same_text(a: string, b: string) -> bool") to
                "第 1 个参数是 `string`(描述符里是 `Ljava/lang/CharSequence;`),应为 `Ljava/lang/String;`(或 `Ljava/lang/Object;`)",
        )) {
            assertTrue(fragment in oneError(src), "$src\n→ ${jvmErrors(src)}")
        }
    }

    @Test
    fun unsupportedSignatureTypesAreNamed() {
        for ((sig, shown) in listOf(
            "ffi fun f(x: i8) -> i32" to "i8",
            "ffi fun f(x: i16) -> i32" to "i16",
            "ffi fun f(x: [i32]) -> i32" to "[i32]",
            "ffi fun f(p: Pair) -> i32" to "Pair",
            "ffi fun f(x: fun(i32) -> i32) -> i32" to "fun(i32) -> i32",
        )) {
            val src = "struct Pair { a: i32 }\n@normal @jvmStatic(\"java.lang.Math\", \"abs\", \"(I)I\")\n$sig\nact main -> i32 {\n    return 0\n}"
            val e = oneError(src)
            assertTrue("JVM 绑定暂不支持第 1 个参数的类型" in e && shown in e, "$sig\n→ $e")
        }
        val ret = oneError("@normal @jvmStatic(\"java.lang.Math\", \"abs\", \"(I)[I\")\nffi fun f(x: i32) -> [i32]\nact main -> i32 {\n    return 0\n}")
        assertTrue("JVM 绑定暂不支持返回类型 `[i32]`" in ret, ret)
    }

    @Test
    fun instanceMethodsNeedAUsableReceiver() {
        for ((sig, fragment) in listOf(
            "ffi fun f(x: i32) -> i32" to "第一个参数是接收者,须是 string、i128/u128 或带外部名的不透明类型(实际是 i32)",
            "ffi fun f() -> i32" to "签名至少要有 1 个参数",
        )) {
            val src = "@normal @jvmMethod(\"length\", \"()I\")\n$sig\nact main -> i32 {\n    return 0\n}"
            assertTrue(fragment in oneError(src), "$sig\n→ ${jvmErrors(src)}")
        }
        // 接收者是不透明类型时,所属类取自它的外部名。
        assertTrue(
            "没有外部名" in oneError("opaque Handle\n@normal @jvmMethod(\"size\", \"()I\")\nffi fun size_of(h: Handle) -> i32\nact main -> i32 {\n    return 0\n}"),
        )
        assertTrue(jvmErrors(i32Pair).isEmpty())
    }

    @Test
    fun constructorsHaveTheirOwnRules() {
        for ((src, fragment) in listOf(
            "opaque Sb = \"java.lang.StringBuilder\"\n@normal @jvmNew(\"java.lang.StringBuilder\", \"(Ljava/lang/String;)Ljava/lang/StringBuilder;\")\nffi fun mk(s: string) -> Sb" to
                "返回类型是 V",
            "opaque Sb = \"java.lang.StringBuilder\"\n@normal @jvmNew(\"java.lang.StringBuilder\", \"(I)V\")\nffi fun mk(s: string) -> Sb" to
                "第 1 个参数是 `string`(描述符里是 `I`),应为 `Ljava/lang/String;`(或 `Ljava/lang/Object;`)",
            "@normal @jvmNew(\"java.lang.StringBuilder\", \"()V\")\nffi fun mk() -> i32" to
                "返回类型须是不透明类型或 string(实际是 `i32`)",
        )) {
            assertTrue(fragment in oneError("$src\nact main -> i32 {\n    return 0\n}"), "$src\n→ ${jvmErrors("$src\nact main -> i32 {\n    return 0\n}")}")
        }
    }

    @Test
    fun atMostOneBindingAndOnlyPlainValParameters() {
        assertTrue(
            "只能有一个 JVM 绑定" in oneError(
                "@normal @jvmStatic(\"java.lang.Math\", \"abs\", \"(I)I\") @jvmNew(\"java.lang.StringBuilder\", \"()V\")\nffi fun f(x: i32) -> i32\nact main -> i32 {\n    return 0\n}",
            ),
        )
        assertTrue("JVM 绑定的参数只收 val" in oneError("@normal @jvmStatic(\"java.lang.Math\", \"abs\", \"(I)I\")\nffi fun f(inout x: i32) -> i32\nact main -> i32 {\n    return 0\n}"))
        assertTrue("JVM 绑定不支持 vararg 尾位" in oneError("@normal @jvmStatic(\"java.lang.Math\", \"max\", \"(II)I\")\nffi fun f(x: i32, ...: i32) -> i32\nact main -> i32 {\n    return 0\n}"))
    }

    @Test
    fun bindingsBelongToBodilessFfiDeclarationsOnly() {
        val ann = "@jvmStatic(\"java.lang.Math\", \"abs\", \"(I)I\")"
        for ((decl, what) in listOf(
            "ffi fun f(x: i32) -> i32 { return x }" to "带体的 ffi 声明",
            "fun f(x: i32) -> i32 { return x }" to "普通函数",
        )) {
            val src = "@normal $ann\n$decl\nact main -> i32 {\n    print(f(1))\n    return 0\n}"
            assertTrue("只对无体的 ffi 声明有意义(这里是$what)" in jvmErrors(src).joinToString("\n"), decl)
        }
        val lambda = "act main -> i32 {\n    val f = lambda $ann { *x: i32 -> x }\n    return 0\n}"
        assertTrue("只对无体的 ffi 声明有意义" in jvmErrors(lambda).joinToString("\n"))
    }

    @Test
    fun wellFormedBindingsCompile() {
        assertTrue(jvmErrors(i32Pair).isEmpty())
        assertTrue(jvmErrors(program("print(len(\"x\"))")).isEmpty())
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(19)
}
