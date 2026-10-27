package lang

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class LlvmEndToEndTest {
    private fun run(src: String, fileName: String = "test.lang"): String {
        val dir = Files.createTempDirectory("langc-llvm-test")
        val irFile = dir.resolve("out.ll")
        val bin = dir.resolve("out")
        irFile.toFile().writeText(Compiler().emitLlvm(src, fileName))
        val rt = dir.resolve("rt.c")
        rt.toFile().writeText(Compiler::class.java.getResource("/runtime/rt.c")!!.readText())
        val clang = ProcessBuilder(
            "clang", "-std=c11", "-O0", "-Wno-override-module",
            "-o", bin.toString(), irFile.toString(), rt.toString(),
        ).redirectErrorStream(true).start()
        val clangOut = clang.inputStream.readBytes().decodeToString()
        check(clang.waitFor() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
        val run = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
        val out = run.inputStream.readBytes().decodeToString()
        check(run.waitFor() == 0) { "program failed:\n$out\n${irFile.toFile().readText()}" }
        return out
    }

    private fun runC(src: String, fileName: String = "test.lang"): String {
        val dir = Files.createTempDirectory("langc-c-test")
        val cFile = dir.resolve("out.c")
        val bin = dir.resolve("out")
        cFile.toFile().writeText(Compiler().emitC(src, fileName))
        val gcc = ProcessBuilder("gcc", "-std=c11", "-O0", "-o", bin.toString(), cFile.toString())
            .redirectErrorStream(true).start()
        val gccOut = gcc.inputStream.readBytes().decodeToString()
        check(gcc.waitFor() == 0) { "gcc failed:\n$gccOut" }
        val run = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
        val out = run.inputStream.readBytes().decodeToString()
        check(run.waitFor() == 0) { "program failed:\n$out" }
        return out
    }

    @Test
    fun examplesMatchCBackend() {
        val dir = Path.of("examples")
        val files = Files.list(dir).use { it.filter { p -> p.toString().endsWith(".lang") }.toList() }
        check(files.isNotEmpty())
        for (file in files.sorted()) {
            val src = file.toFile().readText()
            val expected = runC(src, file.toString())
            val actual = run(src, file.toString())
            assertEquals(expected, actual, "example ${file.fileName}")
        }
    }

    @Test
    fun printsAndReturns() {
        assertEquals(
            "1\n",
            run(
                """
                act main() -> i32 {
                    print(1)
                    return 0
                }
                """.trimIndent(),
            ),
        )
    }
}
