package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.InternalCompilerError
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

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

    protected fun runProgram(file: File): String = runProgram(file.readText(), file.path)

    protected fun runProgram(src: String, fileName: String = "test.lm"): String {
        val dir = Files.createTempDirectory("lumos")
        // 超时与清理:fuzz 生成的随机程序可能运行时死循环——无超时的 waitFor
        // 会卡住整个测试 JVM;临时目录随 finally 删除(曾累积 19 万个)。
        try {
            val bin = dir.resolve("out")
            val irFile = dir.resolve("out.ll")
            irFile.toFile().writeText(Compiler().emitLlvmWithBuiltins(src, fileName))
            val clang = clang(ir = irFile, bin = bin, obj = LlvmTestSupport.rtObject)
            val clangOut = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
                clang.destroyForcibly()
                "clang 超时:\n$clangOut"
            }
            check(clang.exitValue() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
            val run = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = run.inputStream.readBytes().decodeToString()
            val finished = run.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                run.destroyForcibly()
                error("program 超时（30s——运行时死循环?）:\n$out")
            }
            check(run.exitValue() == 0) { "program failed (exit ${run.exitValue()}):\n$out" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    protected infix fun fileName(fileName: String): Config = Config.default.copy(fileName = fileName)

    data class Config(
        val fileName: String,
    ) {
        infix fun run(code: String): Result = lumos(code, fileName)

        companion object {
            val default = Config(
                fileName = "test.lm",
            )
        }
    }

    protected infix fun core(code: String): Result = lumos(code, pass = Pass.Core)
    protected infix fun compile(code: String): Result = lumos(code, pass = Pass.Compile)
    protected infix fun compileWithBuiltins(code: String): Result = lumos(code, pass = Pass.CompileWithBuiltins)
    protected infix fun link(code: String): Result = lumos(code, pass = Pass.Link)
    protected infix fun run(code: String): Result = lumos(code, pass = Pass.Run)

    enum class Pass { Core, Compile, CompileWithBuiltins, Link, Run }

    sealed interface Result {
        class Crash(val throwable: Throwable) : Result
        class Error(val exception: Exception) : Result
        class Internal(val exception: InternalCompilerError) : Result
        class Compile(val exception: CompileError) : Result
        class Link(val output: String, val ir: String) : Result
        class Run(val code: Int, val output: String) : Result

        fun Throwable.printToString() = StringWriter().also {
            this.printStackTrace(PrintWriter(it))
        }.toString()

        fun String.indent(n: Int = 4) = " ".repeat(n).let { ident ->
            this.split('\n').joinToString("\n") { "$ident$it" }
        }

        val msg
            get() = when (this) {
                is Crash -> "unknown crash:\n${throwable.printToString().indent(4)}"
                is Error -> "unknown error:\n${exception.printToString().indent(4)}"
                is Internal -> "internal error:\n${exception.printToString().indent(4)}"
                is Compile -> "compile error:\n${exception.printToString().indent(4)}"
                is Link -> "link error:\nclang:\n${output.indent(4)}\nir:\n${ir.indent(4)}"
                is Run -> "exit code: $code\noutput:\n${output.indent(4)}"
            }

        /** 断言代码运行结果为一个正常输出 */
        @OptIn(ExperimentalKotlinTestApi::class)
        infix fun expect(expect: String?) {
            assertTrue(this is Run) { msg }
            assertEquals(0, code) { msg }
            if (expect == null) return
            assertEquals(expect, output) { msg }
        }

        /** 断言代码运行结果为一个运行时错误 */
        @OptIn(ExperimentalKotlinTestApi::class)
        infix fun trap(trap: String?) {
            assertTrue(this is Run) { msg }
            assertNotEquals(0, code) { msg }
            if (trap == null) return
            assertTrue(output.contains("rt: $trap"))
        }

        /** 断言代码运行结果为一个编译器内部错误 */
        @OptIn(ExperimentalKotlinTestApi::class)
        infix fun internal(message: String?) {
            assertTrue(this is Internal) { msg }
            if (message == null) return
            assertTrue(exception.message?.contains(message) ?: false) { msg }
        }

        // 编译拒绝断言:命中含 fragment 的第一条诊断并返回(可继续断言 category 等)
        @OptIn(ExperimentalKotlinTestApi::class)
        infix fun compile(fragment: String?) {
            assertTrue(this is Compile) { msg }
            if (fragment == null) return
            assertTrue(exception.diagnostics.any { it.message.contains(fragment) }) { msg }
        }

        // 编译拒绝断言:命中含 fragment 的第一条诊断并返回(可继续断言 category 等)
        @OptIn(ExperimentalKotlinTestApi::class)
        infix fun compileDiagnostic(fragment: String): Diagnostic {
            assertTrue(this is Compile) { msg }
            val diagnostic = exception.diagnostics.firstOrNull { it.message.contains(fragment) }
            assertNotNull(diagnostic) { msg }
            return diagnostic
        }
    }

    companion object {
        private fun lumos(src: String, fileName: String = "test.lm", pass: Pass = Pass.Run): Result = runCatching {
            when (pass) {
                Pass.Core -> Compiler().lowerToCore(src, fileName)
                Pass.Compile -> Compiler().emitLlvm(src, fileName)
                else -> {}
            }
            val dir = Files.createTempDirectory("lumos")
            val bin = dir.resolve("out")
            val irFile = dir.resolve("out.ll").also {
                it.toFile().writeText(Compiler().emitLlvmWithBuiltins(src, fileName))
            }
            if (pass == Pass.CompileWithBuiltins) return Result.Run(0, "")
            val clang = clang(ir = irFile, bin = bin, obj = LlvmTestSupport.rtObject)
            val clangOut = clang.inputStream.readBytes().decodeToString()
            if (clang.waitFor() != 0) {
                return Result.Link(clangOut, irFile.toFile().readText())
            }
            if (pass == Pass.Link) return Result.Run(0, "")
            val run = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = run.inputStream.readBytes().decodeToString()
            return Result.Run(run.waitFor(), out)
        }.getOrElse {
            when (it) {
                is InternalCompilerError -> Result.Internal(it)
                is CompileError -> Result.Compile(it)
                is Exception -> Result.Error(it)
                else -> Result.Crash(it)
            }
        }

        private fun clang(ir: Path, bin: Path, obj: Path): Process = ProcessBuilder(
            "clang", "-std=c11", "-O0", "-Wno-override-module",
            "-o", bin.toString(), ir.toString(), obj.toString(),
        ).redirectErrorStream(true).start()
    }
}
