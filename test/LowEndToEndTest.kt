package lang

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 差分测试：同一源码分别走 Core emitter 与 Low -> LLVM 两条路径，运行输出必须一致。
 * 全部 examples 已对齐。
 */
class LowEndToEndTest : LangTest() {
    private val diffable = listOf(
        "caesar.lang", "chars.lang", "cow.lang", "infix.lang", "list.lang",
        "mut.lang", "pal.lang", "rich.lang", "rpn.lang", "search.lang",
        "sieve.lang", "sort.lang", "stack.lang", "status.lang", "vm.lang",
        "walk.lang",
    )

    private fun runViaLow(src: String, fileName: String): String {
        val ir = Compiler().emitLlvmViaLow(src, fileName)
        val dir = Files.createTempDirectory("low-e2e")
        try {
            val irFile = dir.resolve("out.ll")
            irFile.toFile().writeText(ir)
            val rt = dir.resolve("rt.c")
            rt.toFile().writeText(Compiler::class.java.getResource("/runtime/rt.c")!!.readText())
            val bin = dir.resolve("out")
            val clang = ProcessBuilder(
                "clang", "-std=c11", "-O0", "-Wno-override-module",
                "-o", bin.toString(), irFile.toString(), rt.toString(),
            ).redirectErrorStream(true).start()
            val out = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor() == 0) { "clang failed:\n$out\n$ir" }
            val run = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val ro = run.inputStream.readBytes().decodeToString()
            check(run.waitFor() == 0) { "program failed:\n$ro\n$ir" }
            return ro
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun diff(name: String) {
        val file = Path.of("examples", name).toFile()
        val expected = runProgram(file.readText(), file.path)
        val actual = runViaLow(file.readText(), file.path)
        assertEquals(expected, actual, name)
    }

    @Test
    fun examplesMatchBetweenEmitters() {
        for (name in diffable) diff(name)
    }

    @Test
    fun resultAndClosureSemanticsViaLow() {
        assertEquals(
            "3\n-1\n15\n",
            runViaLow(
                """
                fun f(n: i32) -> i32 or i32 {
                    if n < 0 { fail 7 }
                    return n
                }
                act main -> i32 {
                    print(f(3) or -1)
                    print(f(-1) or -1)
                    val k = 10
                    val g = { x: i32 -> x + k }
                    print(g(5))
                    return 0
                }
                """.trimIndent(),
                "sem.lang",
            ),
        )
    }

    /** 值语义隔离与 inout 提交：副本修改不得污染源。 */
    @Test
    fun valueSemanticsIsolationViaLow() {
        assertEquals(
            "1\n1\n2\n",
            runViaLow(
                """
                struct Box { n: []i32
                    len: i32 }
                fun put(var b: Box, x: i32) {
                    b.n[b.len] = x
                    b.len = b.len + 1
                }
                act main -> i32 {
                    var a = Box { n: array(4), len: 0 }
                    put(a, 1)
                    print(a.len)
                    var c = a
                    put(c, 2)
                    print(a.len)
                    print(c.len)
                    return 0
                }
                """.trimIndent(),
                "iso.lang",
            ),
        )
    }

    /** 显式 Result 构造与透传返回（构造 owned 的引用计数路径）。 */
    @Test
    fun explicitResultConstructionViaLow() {
        assertEquals(
            "5\n5\n-1\n",
            runViaLow(
                """
                variant Err { bad }
                fun make() -> Result<i32, Err> {
                    return Result::ok(5)
                }
                fun makeErr() -> Result<i32, Err> {
                    return Result::err(bad)
                }
                fun pass() -> Result<i32, Err> {
                    return make()
                }
                act main -> i32 {
                    print(make() or -1)
                    print(pass() or -1)
                    print(makeErr() or -1)
                    return 0
                }
                """.trimIndent(),
                "res.lang",
            ),
        )
    }
}
