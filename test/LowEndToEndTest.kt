package lang

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 差分测试：同一源码分别走 Core emitter 与 Low -> LLVM 两条路径，运行输出必须一致。
 * 已知边界（差分列表外）：
 * - rich.lang / status.lang：boxed variant 与表 enum 列访问的 Low 表示待专项；
 * - list.lang：`var ys = xs` 后 `ys.push` 污染 xs（unique.skip 下共享直改）；
 * - infix.lang：normal.skip 下 inout Cursor 克隆链回退。
 * 后两者是同一个 COW/inout 判定问题的两面，修复后补回差分。
 */
class LowEndToEndTest : LangTest() {
    private val diffable = listOf(
        "caesar.lang", "chars.lang", "cow.lang", "infix.lang",
        "mut.lang", "pal.lang", "rpn.lang", "search.lang", "sieve.lang",
        "sort.lang", "stack.lang", "vm.lang", "walk.lang",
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
}
