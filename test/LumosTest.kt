package lumos

import lumos.entry.Compiler
import lumos.jvm.GeneratedRunner
import lumos.jvm.JvmUnsupported
import lumos.jvm.PROGRAM_CLASS
import lumos.shared.diag.CompileError
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.InternalCompilerError
import lumos.shared.fs.TempDirs
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Path
import kotlin.test.*

/**
 * 测试公共基类：编译运行、运行时 trap 断言与诊断断言。
 *
 * 断言分三层：
 * - runProgram：编译 + gcc + 运行，返回 stdout（编译或运行失败会抛错并带源码上下文）；
 * - expectTrap：程序以非零退出且输出 `rt: <msg>`（运行期不变量违规）；
 * - assertDiagnostic：编译期拒绝，返回匹配消息片段的第一条诊断（可继续断言 category/severity）。
 *
 * JVM 差分运行（`./gradlew jvmTest`）：`run`/`runProc` 改走 JVM 字节码后端，同一套语义用例在第二个
 * 后端上必须给出同样的输出；后端明确不支持的特性（ffi、指针……）以 [Result.Unsupported] 跳过。
 */
@org.junit.jupiter.api.Tag("dsl")
abstract class LumosTest {
    protected fun occurrences(s: String, sub: String): Int = s.split(sub).size - 1

    /**
     * 用例数核对:防"新测试被误嵌进上一个方法体"——那样的方法不是顶层
     * @Test(是局部函数),JUnit 不发现,BUILD SUCCESSFUL 但测试根本没跑
     * (MapTest 真实中招:两个 map_grow 回归"绿"是假象,实际从未执行)。
     * 新增测试必须同步 +1;若新方法不是顶层方法,计数不符在此现形。
     */
    protected fun assertTestCaseCount(expected: Int) {
        val actual = javaClass.declaredMethods.count { m ->
            m.annotations.any { it.annotationClass.simpleName == "Test" }
        }
        kotlin.test.assertEquals(
            expected, actual,
            "${javaClass.simpleName} 的 @Test 用例数应为 $expected(实际 $actual)——新测试若不是顶层方法(JUnit 不可见)会在此现形",
        )
    }

    protected fun runProgram(file: File): String = runProgram(file.readText(), file.path)

    protected fun runProgram(
        src: String,
        fileName: String = "test.lm",
        optLevel: Int = 0,
        lint: LintSettings = LintSettings(),
    ): String {
        val dir = TempDirs.create("case-")
        // 超时与清理:fuzz 生成的随机程序可能运行时死循环——无超时的 waitFor
        // 会卡住整个测试 JVM;临时目录随 finally 删除(曾累积 19 万个)。
        // 子进程输出一律 redirectOutput 到文件:管道读(readBytes)若先于
        // waitFor 执行,进程写满 64KB 管道缓冲后两边互锁,超时永远不可达
        // (625366e 的 30s/120s 曾因此空转)。
        try {
            val bin = dir.resolve("out")
            val irFile = dir.resolve("out.ll")
            irFile.toFile().writeText(Compiler(optLevel = optLevel, lint = lint).emitLlvm(src, fileName))
            val clangLog = dir.resolve("clang.log")
            val clang = clang(ir = irFile, bin = bin, objs = LlvmTestSupport.linkObjects, log = clangLog)
            val clangFinished = clang.waitFor(CLANG_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
            if (!clangFinished) {
                clang.destroyForcibly()
                error("clang 超时(${CLANG_TIMEOUT_SECONDS}s):\n${readLog(clangLog)}")
            }
            val clangOut = readLog(clangLog)
            check(clang.exitValue() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
            val runLog = dir.resolve("run.log")
            val run = ProcessBuilder(bin.toString()).redirectErrorStream(true)
                .redirectOutput(runLog.toFile()).start()
            val finished = run.waitFor(RUN_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                run.destroyForcibly()
                error("program 超时（${RUN_TIMEOUT_SECONDS}s——运行时死循环?）:\n${readLog(runLog)}")
            }
            val out = readLog(runLog)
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
    /** 进程路径执行:rt 的 die() 走 lm_panic(exit_group),JIT 里仍会杀死宿主 JVM——trap 断言用例必须走本入口。 */
    protected infix fun runProc(code: String): Result = lumos(code, pass = Pass.RunProc)

    enum class Pass { Core, Compile, CompileWithBuiltins, Link, Run, RunProc }

    sealed interface Result {
        class Crash(val throwable: Throwable) : Result
        class Error(val exception: Exception) : Result
        class Internal(val exception: InternalCompilerError) : Result
        class Compile(val exception: CompileError) : Result
        class Link(val output: String, val ir: String) : Result
        class Run(val code: Int, val output: String) : Result

        /** 仅 JVM 差分运行:后端以 JvmUnsupported 明确拒绝的程序,期望断言据此跳过用例。 */
        class Unsupported(val reason: String) : Result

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
                is Unsupported -> "JVM 字节码后端不支持:$reason"
            }

        /** JVM 差分运行里的跳过:后端明确拒绝的特性不在对照范围内(必须真的抛过 JvmUnsupported)。 */
        private fun skipIfUnsupportedOnJvm() {
            val unsupported = this as? Unsupported ?: return
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "JVM 字节码后端不支持:${unsupported.reason}")
        }

        /** 断言代码运行结果为一个正常输出 */
        @OptIn(ExperimentalKotlinTestApi::class)
        infix fun expect(expect: String?) {
            skipIfUnsupportedOnJvm()
            assertTrue(this is Run) { msg }
            assertEquals(0, code) { msg }
            if (expect == null) return
            assertEquals(expect, output) { msg }
        }

        /** 断言代码运行结果为一个运行时错误 */
        @OptIn(ExperimentalKotlinTestApi::class)
        infix fun trap(trap: String?) {
            skipIfUnsupportedOnJvm()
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
        /** clang/运行期程序的看门狗秒数:fuzz 随机程序死循环或 clang 挂起时强制红,不卡 JVM。 */
        private const val CLANG_TIMEOUT_SECONDS = 120L
        private const val RUN_TIMEOUT_SECONDS = 30L

        /** JVM 差分运行(由 jvmTest 目标设置):run/runProc 改走 JVM 字节码后端而不是 LLVM。 */
        private val runOnJvm = System.getProperty("lumos.test.runOnJvm") == "true"

        /**
         * 在 JVM 字节码后端上运行。后端以 JvmUnsupported 拒绝 → [Result.Unsupported](期望断言据此跳过);
         * 生成的代码抛出的 Java 异常(verifier、空指针……)算作运行失败,带上异常栈以便定位。
         */
        private fun runOnJvmBackend(src: String, fileName: String): Result {
            val r = try {
                val classes = Compiler().compileToJvm(src, fileName)
                try {
                    GeneratedRunner.run(classes, PROGRAM_CLASS)
                } catch (e: LinkageError) {
                    // 装载/链接失败:带上类清单,分清是后端没生成被引用的类,还是装载器/环境的问题。
                    return Result.Run(-1, "<JVM 装载失败 ${e::class.java.name}: ${e.message};原因:${e.cause}>\n生成的类:${classes.keys}\n" + e.stackTrace.take(6).joinToString("\n", prefix = "    at "))
                }
            } catch (e: JvmUnsupported) {
                return Result.Unsupported(e.message ?: e::class.simpleName ?: "?")
            } catch (e: java.lang.reflect.InvocationTargetException) {
                val cause = e.targetException
                return Result.Run(
                    -1, "<JVM 运行期异常 ${cause::class.java.name}: ${cause.message?.take(300)}>\n" +
                        cause.stackTrace.take(12).joinToString("\n", prefix = "    at "),
                )
            }
            return Result.Run(r.code, r.merged)
        }

        private fun lumos(src: String, fileName: String = "test.lm", pass: Pass = Pass.Run): Result {
            // 主 DSL 路径(this run/compile/fuzz…)与 runProgram 同纪律:
            // 临时目录 finally 删除 + clang/程序双超时 + 输出走文件重定向。
            // (早期只修了 runProgram,/tmp 下仍以每测试一个的速度累积(现统一收在 TempDirs.root 下)。)
            val dir = TempDirs.create("case-")
            try {
                return lumosIn(src, fileName, pass, dir)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        private fun lumosIn(src: String, fileName: String, pass: Pass, dir: Path): Result = runCatching {
            when (pass) {
                Pass.Core -> Compiler().lowerToCore(src, fileName)
                Pass.Compile -> Compiler().emitLlvm(src, fileName)
                else -> {}
            }
            // JVM 差分运行:两个运行档都不经 LLVM,直接生成字节码并在本进程装载执行。
            if (runOnJvm && (pass == Pass.Run || pass == Pass.RunProc)) return@runCatching runOnJvmBackend(src, fileName)
            // JIT 快速通道:正常退出的程序(exit code 任意)在进程内 MCJIT 执行,
            // 免 clang 编译与二进制进程往返。die()/lm_panic 的 trap 用例走 RunProc 进程路径。
            if (pass == Pass.Run) {
                val outcome = LlvmTestSupport.jitOutcome(src, fileName)
                return@runCatching Result.Run(outcome.code, outcome.output)
            }
            val bin = dir.resolve("out")
            val irFile = dir.resolve("out.ll").also {
                it.toFile().writeText(Compiler().emitLlvm(src, fileName))
            }
            if (pass == Pass.CompileWithBuiltins) return@runCatching Result.Run(0, "")
            val clangLog = dir.resolve("clang.log")
            val clang = clang(ir = irFile, bin = bin, objs = LlvmTestSupport.linkObjects, log = clangLog)
            if (!clang.waitFor(CLANG_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
                clang.destroyForcibly()
                return@runCatching Result.Link("clang 超时(${CLANG_TIMEOUT_SECONDS}s)", readLog(clangLog))
            }
            val clangOut = readLog(clangLog)
            if (clang.exitValue() != 0) {
                return@runCatching Result.Link(clangOut, irFile.toFile().readText())
            }
            if (pass == Pass.Link) return@runCatching Result.Run(0, "")
            val runLog = dir.resolve("run.log")
            val run = ProcessBuilder(bin.toString()).redirectErrorStream(true)
                .redirectOutput(runLog.toFile()).start()
            if (!run.waitFor(RUN_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
                run.destroyForcibly()
                // 超时归为运行失败:expect(0)/trap 断言会带上这段输出红掉。
                return@runCatching Result.Run(-1, "program 超时（${RUN_TIMEOUT_SECONDS}s——运行时死循环?）:\n${readLog(runLog)}")
            }
            return@runCatching Result.Run(run.exitValue(), readLog(runLog))
        }.getOrElse {
            when (it) {
                is InternalCompilerError -> Result.Internal(it)
                is CompileError -> Result.Compile(it)
                is Exception -> Result.Error(it)
                else -> Result.Crash(it)
            }
        }

        /** 日志读不出(被强杀进程写一半)时给占位文本,不抛二次异常。 */
        private fun readLog(file: Path): String = runCatching { file.toFile().readText() }.getOrElse { "<日志不可读>" }

        private fun clang(ir: Path, bin: Path, objs: List<Path>, log: Path): Process = ProcessBuilder(
            // clang 驱动接受混合输入:编译 .ll 并与对象级运行时(.lm 内置 .o + rt.o)链接。
            listOf("clang", "-std=c11", "-O0", "-Wno-override-module",
                "-o", bin.toString(), ir.toString()) + objs.map(Path::toString),
        ).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    }
}
