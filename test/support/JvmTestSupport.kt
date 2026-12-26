package lumos

import lumos.entry.Compiler
import lumos.jvm.GeneratedRunner
import lumos.jvm.PROGRAM_CLASS
import lumos.shared.diag.LintSettings

/** JVM 字节码后端的测试入口:编译 → 装载 → 运行,返回标准输出(非零退出码视为失败)。 */
object JvmTestSupport {
    /** 调试:把生成的类按内名写到目录(用 javap -c 看)。 */
    fun dump(src: String, dir: java.io.File = java.io.File(".tmp/jvm/cls")): Map<String, ByteArray> {
        val classes = Compiler().compileToJvm(src)
        dir.deleteRecursively()
        for ((name, bytes) in classes) {
            val f = dir.resolve(name + ".class")
            f.parentFile.mkdirs()
            f.writeBytes(bytes)
        }
        return classes
    }

    fun run(src: String, fileName: String = "test.lm", lint: LintSettings = LintSettings()): String {
        val result = GeneratedRunner.run(Compiler(lint = lint).compileToJvm(src, fileName), PROGRAM_CLASS)
        check(result.code == 0) { "program failed (exit ${result.code}):\n${result.output}" }
        return result.output
    }

    /** 同时返回退出码(trap 用例)。 */
    fun runRaw(src: String, fileName: String = "test.lm", lint: LintSettings = LintSettings()) =
        GeneratedRunner.run(Compiler(lint = lint).compileToJvm(src, fileName), PROGRAM_CLASS)
}
