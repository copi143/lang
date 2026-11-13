package lumos

import java.nio.file.Files

/** LLVM 后端测试的公共编译/运行辅助。 */
internal object LlvmTestSupport {
    fun emit(src: String, fileName: String = "test.lm"): String = Compiler().emitLlvmWithBuiltins(src, fileName)

    fun run(src: String, fileName: String = "test.lm"): String {
        val dir = Files.createTempDirectory("lumos-llvm-test")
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
}
