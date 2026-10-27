package lang

import java.nio.file.Files
import java.nio.file.Path

/** LLVM 后端测试的公共编译/运行辅助。 */
internal object LlvmTestSupport {
    fun emit(src: String, fileName: String = "test.lang"): String = Compiler().emitLlvm(src, fileName)

    fun run(src: String, fileName: String = "test.lang"): String {
        val dir = Files.createTempDirectory("langc-llvm-test")
        try {
            val irFile = dir.resolve("out.ll")
            val bin = dir.resolve("out")
            irFile.toFile().writeText(emit(src, fileName))
            val rt = dir.resolve("rt.c")
            rt.toFile().writeText(Compiler::class.java.getResource("/runtime/rt.c")!!.readText())
            val clang = ProcessBuilder(
                "clang", "-std=c11", "-O0", "-Wno-override-module",
                "-o", bin.toString(), irFile.toString(), rt.toString(),
            ).redirectErrorStream(true).start()
            val clangOut = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
            val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            val code = process.waitFor()
            check(code == 0) { "program failed (exit $code):\n$out\n${irFile.toFile().readText()}" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** C 后端仅用于显式开启的差分对照，不作为默认语义基准。 */
    fun runC(src: String, fileName: String = "test.lang"): String {
        val dir = Files.createTempDirectory("langc-c-test")
        try {
            val cFile = dir.resolve("out.c")
            val bin = dir.resolve("out")
            cFile.toFile().writeText(Compiler().emitC(src, fileName))
            val gcc = ProcessBuilder("gcc", "-std=c11", "-O0", "-o", bin.toString(), cFile.toString())
                .redirectErrorStream(true).start()
            val gccOut = gcc.inputStream.readBytes().decodeToString()
            check(gcc.waitFor() == 0) { "gcc failed:\n$gccOut\n${cFile.toFile().readText()}" }
            val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            val code = process.waitFor()
            check(code == 0) { "program failed (exit $code):\n$out\n${cFile.toFile().readText()}" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
