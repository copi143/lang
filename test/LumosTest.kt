package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 测试公共基类：编译运行、运行时 trap 断言与诊断断言。
 *
 * 断言分三层：
 * - runProgram：编译 + gcc + 运行，返回 stdout（编译或运行失败会抛错并带源码上下文）；
 * - expectTrap：程序以非零退出且输出 `rt: <msg>`（运行期不变量违规）；
 * - assertDiagnostic：编译期拒绝，返回匹配消息片段的第一条诊断（可继续断言 category/severity）。
 */
abstract class LumosTest {
    protected fun occurrences(s: String, sub: String): Int = s.split(sub).size - 1

    protected fun runProgram(file: java.io.File): String = runProgram(file.readText(), file.path)

    protected fun runProgram(src: String, fileName: String = "test.lm"): String {
        val dir = Files.createTempDirectory("lumos")
        val bin = dir.resolve("out")
        val irFile = dir.resolve("out.ll")
        irFile.toFile().writeText(Compiler().emitLlvmWithBuiltins(src, fileName))
        // rt.o 由 LlvmTestSupport 预编译并跨测试复用,clang 只编译 IR + 链接
        val clang = ProcessBuilder(
            "clang", "-std=c11", "-O0", "-Wno-override-module",
            "-o", bin.toString(), irFile.toString(), LlvmTestSupport.rtObject.toString(),
        ).redirectErrorStream(true).start()
        val clangOut = clang.inputStream.readBytes().decodeToString()
        check(clang.waitFor() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
        val run = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
        val out = run.inputStream.readBytes().decodeToString()
        val code = run.waitFor()
        check(code == 0) { "program failed (exit $code):\n$out" }
        return out
    }

    // 运行时 trap 断言：die() 输出 "rt: <msg>" 且进程非零退出
    protected fun expectTrap(src: String, expected: String) {
        val err = assertFailsWith<IllegalStateException> { runProgram(src) }
        assertTrue(err.message.orEmpty().contains("rt: $expected"))
    }

    // 编译拒绝断言：触发包含片段的第一条诊断，供后续断言类别与级别
    protected fun assertDiagnostic(src: String, contains: String, fileName: String = "test.lm"): Diagnostic {
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src, fileName) }
        return err.diagnostics.first { it.message.contains(contains) }
    }

    // 编译+运行并断言 stdout:this run "源码" expect "输出"
    protected infix fun run(code: String): RunResult {
        return RunResult(runProgram(code.trimIndent()), null)
    }

    protected class RunResult(val result: String?, val exception: Exception?) {
        infix fun expect(out: String) {
            assertNotNull(result)
            assertEquals(out, result)
        }
    }
}
