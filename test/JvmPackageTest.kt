package lumos

import lumos.entry.Compiler
import lumos.jvm.GeneratedRunner
import lumos.jvm.JvmArtifact
import lumos.jvm.JvmOutput
import lumos.jvm.PROGRAM_CLASS
import lumos.shared.fs.TempDirs
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `@file [ @jvmPackage("com.acme"), ]`：JVM 后端把这个文件生成的类放进指定的 Java 包。
 *
 * - 写了的文件自成单元：顶层函数进 `<包>/<类名>`（入口文件的类叫 `Program`，其余按文件名取名、首字母
 *   大写），它声明的 struct、体内创建的 lambda 与具名函数的适配器类也落在那个包里
 *   （非入口文件里把具名函数当值的形态目前过不了前端,适配器的落包只在入口文件上覆盖）；
 * - 没写的文件保持原样（`Lm/Program` 等）；跨单元的调用是 public 静态方法调用；
 * - 可执行 jar 的 `Main-Class` 跟随入口类；原生后端不消费这个注解。
 */
class JvmPackageTest {
    /** 多文件工程:临时目录下的若干文件;入口固定叫 main.lm。 */
    private fun project(vararg files: Pair<String, String>): Path {
        val d = TempDirs.create("lumos-jvmpkg-")
        for ((p, t) in files) d.resolve(p).let { f -> f.parent?.let { Files.createDirectories(it) }; f.writeText(t) }
        return d
    }

    private fun compile(main: String, mainFile: Path): JvmOutput = Compiler().compileToJvmOutput(main, mainFile.toString())

    private class Run(val code: Int, val output: String)

    private fun run(o: JvmOutput): Run = GeneratedRunner.run(o.classes, o.mainClass).let { Run(it.code, it.merged) }

    private fun runJava(vararg args: String): Run {
        val p = ProcessBuilder(listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString()) + args)
            .redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        return Run(p.waitFor(), out)
    }

    /** 这个类里有没有 JVM 入口 `main(String[])`(只看字节码,不装载)。 */
    private fun hasJvmMain(classes: Map<String, ByteArray>, internal: String): Boolean {
        var found = false
        org.objectweb.asm.ClassReader(classes[internal] ?: return false).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor? {
                if (name == "main" && descriptor == "([Ljava/lang/String;)V") found = true
                return null
            }
        }, 0)
        return found
    }

    private val stdlib: String by lazy {
        val url = kotlin.jvm.internal.Intrinsics::class.java.classLoader.getResource("kotlin/jvm/internal/Intrinsics.class")!!
        val connection = url.openConnection() as java.net.JarURLConnection
        connection.useCaches = false
        Path.of(connection.jarFileURL.toURI()).toString()
    }

    /** 不用字符串内建的程序:预导入函数之外,类清单恰好是本文件生成的那些。 */
    private val entryProgram = """
        @file [ @jvmPackage("com.acme.app"), ]
        struct P { x: i32 }
        fun twice(f: fun(i32) -> i32, n: i32) -> i32 { return f(f(n)) }
        fun inc(n: i32) -> i32 { return n + 1 }
        fun apply(f: fun(i32) -> i32, n: i32) -> i32 { return f(n) }
        act main -> i32 {
            val p = P#{ x: 2 }
            print(twice(lambda { *n: i32 -> n * p.x }, 10))
            print(apply(inc, 41))
            print((1, 2).v1)
            return 3
        }
    """.trimIndent()

    @Test
    fun entryFilePackageMovesAllOfItsClasses() {
        val o = compile(entryProgram, Path.of("app.lm"))
        assertEquals("com/acme/app/Program", o.mainClass)
        for (cls in listOf(
            "com/acme/app/Program",
            "com/acme/app/S_s_P",
            "com/acme/app/S_s_Tup2_i32_i32",
            "com/acme/app/Lambda_lambda_0",
            "com/acme/app/A_a_inc",
        )) assertTrue(cls in o.classes, "$cls 应当在包里:${o.classes.keys}")
        assertTrue(hasJvmMain(o.classes, "com/acme/app/Program"))
        // 预导入函数是编译器自带的,留在默认单元;那里没有 JVM 入口。
        assertFalse(hasJvmMain(o.classes, PROGRAM_CLASS))
        val r = run(o)
        assertEquals("40\n42\n1\n", r.output)
        assertEquals(3, r.code)
    }

    @Test
    fun fileWithoutPackageStaysInLm() {
        val o = compile("act main -> i32 {\n    print(1)\n    return 0\n}\n", Path.of("app.lm"))
        assertEquals(PROGRAM_CLASS, o.mainClass)
        assertEquals(setOf(PROGRAM_CLASS), o.classes.keys)
        assertEquals("1\n", run(o).output)
        // `Lm` 就是默认单元的包:写它等于不写。
        val same = compile("@file [ @jvmPackage(\"Lm\"), ]\nact main -> i32 {\n    print(1)\n    return 0\n}\n", Path.of("app.lm"))
        assertEquals(setOf(PROGRAM_CLASS), same.classes.keys)
    }

    @Test
    fun libraryFileGetsItsOwnClassNamedAfterTheFile() {
        val d = project(
            "my_lib.lm" to """
                @file [ @jvmPackage("com.acme.math"), ]
                struct Pt { x: i32, y: i32 }
                fun mk(x: i32) -> Pt { return Pt#{ x: x, y: x + 1 } }
                fun tw(f: fun(i32) -> i32, n: i32) -> i32 { return f(f(n)) }
            """.trimIndent(),
        )
        val main = """
            use "my_lib.lm"
            act main -> i32 {
                print(my_lib.tw(lambda { *n: i32 -> n * 7 }, 2))
                print(my_lib.mk(5).y)
                return 0
            }
        """.trimIndent()
        val o = compile(main, d.resolve("app.lm"))
        assertEquals(PROGRAM_CLASS, o.mainClass)
        val names = o.classes.keys
        for (cls in listOf("com/acme/math/My_lib", "com/acme/math/S_s_m1_Pt")) {
            assertTrue(cls in names, "$cls 应当生成:$names")
        }
        // 入口文件没写包:它自己的东西(含它体内创建的 lambda)留在 Lm。
        assertTrue("Lm/Lambda_lambda_0" in names, names.toString())
        assertTrue(names.none { it.startsWith("com/acme/math/Lambda_") }, names.toString())
        val r = run(o)
        assertEquals("98\n6\n", r.output)
        assertEquals(0, r.code)
    }

    @Test
    fun entryAndLibraryMayBothCarryPackages() {
        val d = project(
            "math.lm" to "@file [ @jvmPackage(\"com.acme.math\"), ]\nfun sq(n: i32) -> i32 { return n * n }\n",
            "text.lm" to "@file [ @jvmPackage(\"com.acme.text\"), ]\nfun twice(s: string) -> string { return s + s }\n",
        )
        val main = "@file [ @jvmPackage(\"org.app\"), ]\nuse \"math.lm\"\nuse \"text.lm\"\nact main -> i32 {\n    print(math.sq(3))\n    print(text.twice(\"ab\"))\n    return 0\n}\n"
        val o = compile(main, d.resolve("app.lm"))
        assertEquals("org/app/Program", o.mainClass)
        for (cls in listOf("org/app/Program", "com/acme/math/Math", "com/acme/text/Text")) assertTrue(cls in o.classes, cls)
        assertEquals("9\nabab\n", run(o).output)
    }

    @Test
    fun sameStemInSamePackageIsDisambiguated() {
        val d = project(
            "a/util.lm" to "@file [ @jvmPackage(\"u\"), ]\nfun v() -> i32 { return 1 }\nstruct S { q: i32 }\n",
            "b/util.lm" to "@file [ @jvmPackage(\"u\"), ]\nfun v() -> i32 { return 2 }\nstruct S { q: i32 }\n",
        )
        val main = """
            use u1 = "a/util.lm"
            use "b/util.lm"
            act main -> i32 {
                val s = u1.S#{ q: 5 }
                val t = util.S#{ q: 6 }
                print(u1.v() + util.v() + s.q + t.q)
                return 0
            }
        """.trimIndent()
        val o = compile(main, d.resolve("app.lm"))
        val names = o.classes.keys
        assertTrue("u/Util" in names && "u/Util_2" in names, names.toString())
        assertTrue("u/S_s_m1_S" in names && "u/S_s_m2_S" in names, names.toString())
        assertEquals("14\n", run(o).output)
    }

    @Test
    fun executableJarAndClassDirectoryFollowTheEntryPackage() {
        val d = project("plain.lm" to "fun five() -> i32 { return 5 }\n")
        val main = "@file [ @jvmPackage(\"org.app\"), ]\nuse \"plain.lm\"\nact main -> i32 {\n    print(plain.five())\n    return 4\n}\n"
        val o = compile(main, d.resolve("app.lm"))
        assertEquals("org/app/Program", o.mainClass)
        val runtime = JvmArtifact.runtimeClasses()
        val jar = d.resolve("app.jar")
        JvmArtifact.writeJar(jar, o.classes, runtime + JvmArtifact.kotlinStdlibClasses(), o.mainClass)
        runJava("-jar", jar.toString()).let {
            assertEquals("5\n", it.output)
            assertEquals(4, it.code)
        }
        val out = d.resolve("classes")
        JvmArtifact.writeDirectory(out, o.classes + runtime)
        runJava("-cp", "$out:$stdlib", "org.app.Program").let {
            assertEquals("5\n", it.output)
            assertEquals(4, it.code)
        }
    }

    @Test
    fun nativeBackendDoesNotConsumeIt() {
        assertEquals("40\n", LlvmTestSupport.run("@file [ @jvmPackage(\"com.acme\"), ]\nfun twice(n: i32) -> i32 { return n * 2 }\nact main -> i32 {\n    print(twice(twice(twice(5))))\n    return 0\n}\n"))
    }
}
