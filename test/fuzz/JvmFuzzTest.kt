package lumos

import lumos.entry.Compiler
import lumos.jvm.JvmArtifact
import lumos.jvm.JvmUnsupported
import lumos.shared.diag.CompileError
import lumos.shared.fs.TempDirs
import org.junit.jupiter.api.Tag
import java.net.JarURLConnection
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * JVM 字节码后端的差分 fuzz：[CompileFuzzGen] 产出的随机程序先经原生后端，再经 JVM 后端
 * （类目录产物，纯 `java` 运行），两边的退出码与输出必须一致。
 *
 * 两个后端都在子进程里运行并带超时：编译 fuzz 的程序只保证「编译器不崩溃」，运行时可能
 * 死循环、栈溢出或触发未定义行为（[CompileFuzzTest] 的 oracle 到编译为止）。
 *
 * Oracle：
 * - 前端拒绝的程序到不了后端，跳过；
 * - 原生程序超过 5s 未结束、输出超过采集上限、以信号结束（退出码 ≥ 128，134 的 trap 除外），或以
 *   `rt: oom` 结束：程序的运行时行为没有定义，跳过；原生结束而 JVM 超时未结束——失败；
 * - JVM 后端以 [JvmUnsupported] 拒绝的程序计入「不支持」并汇总原因——这些程序都不含指针与
 *   ffi，出现拒绝说明后端缺了某个语言特性，占比超过 2% 判红；
 * - 两边输出不一致——失败，报种子、两边结果与完整程序；差异落在 [explained] 列举的已知差异内
 *   （运行期除零的报告方式、`u32` 的打印，见 docs/jvm-backend.md §5.5）——通过并计数。
 *
 * 种子同 `CompileFuzzTest`：默认 1..128；`-Plumos.fuzz.seed=N` 复现单个种子，
 * `-Plumos.fuzz.count=N` 跑 1..N。
 */
@Tag("heavy")
class JvmFuzzTest {
    /** 一次运行的可观察行为：退出码与标准输出、标准错误合并后的文本；[truncated] 表示输出超过了采集上限。 */
    private data class Outcome(val code: Int, val output: String, val truncated: Boolean = false)

    private sealed interface JvmResult {
        data class Ran(val outcome: Outcome) : JvmResult
        data class Rejected(val reason: String) : JvmResult
    }

    private fun seeds(): List<Long> {
        System.getProperty("lumos.fuzz.seed")?.let { return listOf(it.toLong()) }
        val count = System.getProperty("lumos.fuzz.count")?.toLong() ?: 128L
        return (1L..count).toList()
    }

    /**
     * 编译器调用的串行点：两个后端的编译都在这把锁里做，只有子进程（clang、原生运行、`java`）并行。
     * 编译器内部有进程级的锁（内建名录、预导入），并发编译互相等待，实测比串行更慢。
     */
    private val compilerGate = Any()

    /** Kotlin 标准库的 jar：类目录产物在类路径上需要它（与 `JvmArtifactTest` 同一定位方式）。 */
    private val stdlib: String by lazy {
        val url = kotlin.jvm.internal.Intrinsics::class.java.classLoader.getResource("kotlin/jvm/internal/Intrinsics.class")
        val connection = url?.openConnection() as? JarURLConnection ?: error("Kotlin 标准库不在 jar 里")
        connection.useCaches = false
        Path.of(connection.jarFileURL.toURI()).toString()
    }

    private fun javaExecutable(): String =
        ProcessHandle.current().info().command().orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString())

    companion object {
        /** 输出采集上限：不终止的程序可能无限打印，超出的部分读走丢弃（否则子进程会堵在写满的管道上）。 */
        private const val OUTPUT_LIMIT = 1 shl 20

        /** 运行超时：会终止的 fuzz 程序都在几百毫秒内结束；更久的按「运行时行为没有定义」跳过。 */
        private const val RUN_TIMEOUT_SECONDS = 5L
    }

    /**
     * 跑一个子进程并返回退出码与合并输出；超时返回 null（进程被结束）。
     * 输出在守护线程里边读边丢过界的部分：不终止的程序永远读不到 EOF，超时判断必须放在 waitFor 上。
     */
    private fun runProcess(command: List<String>, timeoutSeconds: Long): Outcome? {
        val p = ProcessBuilder(command).redirectErrorStream(true).start()
        val captured = java.io.ByteArrayOutputStream()
        val truncated = java.util.concurrent.atomic.AtomicBoolean(false)
        val drain = kotlin.concurrent.thread(isDaemon = true, name = "jvm-fuzz-drain") {
            p.inputStream.use { input ->
                val buf = ByteArray(1 shl 15)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    val keep = minOf(n, OUTPUT_LIMIT - captured.size())
                    if (keep > 0) captured.write(buf, 0, keep)
                    if (keep < n) truncated.set(true)
                }
            }
        }
        if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            p.waitFor(5, TimeUnit.SECONDS)
            return null
        }
        drain.join(5_000)
        return Outcome(p.exitValue(), captured.toString("UTF-8"), truncated.get())
    }

    /**
     * 程序的运行时行为是否有定义：输出在上限内，正常退出，或以 rt 的 trap 结束（退出码 134）。
     * 内存耗尽（`rt: oom`）取决于运行时的内存上限——原生的分配池有定长，JVM 取决于堆大小——按没有定义处理。
     */
    private fun defined(o: Outcome) =
        !o.truncated && (o.code < 128 || o.code == 134) && !(o.code == 134 && o.output.endsWith("rt: oom\n"))

    /** 原生后端的可观察行为；返回 null 表示程序被前端拒绝、编译失败，或运行时行为没有定义。 */
    private fun nativeRun(src: String, fileName: String, dir: Path): Outcome? {
        val irText = try {
            synchronized(compilerGate) { Compiler().emitLlvm(src, fileName) }
        } catch (_: CompileError) {
            return null
        } catch (_: Throwable) {
            // 原生编译器在随机程序上崩溃属于 CompileFuzzTest 的职责，这里按拒绝处理。
            return null
        }
        val ir = dir.resolve("out.ll")
        val bin = dir.resolve("out")
        ir.toFile().writeText(irText)
        val link = runProcess(
            listOf("clang", "-std=c11", "-O0", "-Wno-override-module", "-o", bin.toString(), ir.toString()) +
                LlvmTestSupport.linkObjects.map { it.toString() },
            120,
        ) ?: error("clang 超时")
        check(link.code == 0) { "clang 失败:\n${link.output}" }
        val run = runProcess(listOf(bin.toString()), RUN_TIMEOUT_SECONDS) ?: return null
        return if (defined(run)) run else null
    }

    /** JVM 后端的可观察行为：类目录产物在纯 `java` 上运行。 */
    private fun jvmRun(src: String, fileName: String, dir: Path): JvmResult? {
        val classes = try {
            synchronized(compilerGate) { Compiler().compileToJvm(src, fileName) }
        } catch (e: JvmUnsupported) {
            return JvmResult.Rejected(e.message ?: "?")
        }
        val out = dir.resolve("classes")
        out.toFile().deleteRecursively()
        JvmArtifact.writeDirectory(out, classes + JvmArtifact.runtimeClasses())
        val run = runProcess(listOf(javaExecutable(), "-cp", "$out:$stdlib", "Lm.Program"), RUN_TIMEOUT_SECONDS) ?: return null
        return JvmResult.Ran(run)
    }

    /**
     * 已知差异（docs/jvm-backend.md §5.5）：两边只在这些点上允许不同。
     * 运行期整数除零——JVM 报 trap（134 与 `rt: division by zero`），原生以 SIGFPE 结束（136，无输出）。
     */
    private fun explained(native: Outcome, jvm: Outcome): Boolean {
        val trap = "rt: division by zero\n"
        if (jvm.code == 134 && native.code == 136 && jvm.output.endsWith(trap) && jvm.output.removeSuffix(trap) == native.output) return true
        // 值 ≥ 2^31 的 u32：JVM 按无符号打印，原生走 i32 的有符号打印——逐行相同，差异行只差一个 u32 的回绕。
        return native.code == jvm.code && onlyU32PrintDiffers(native.output, jvm.output)
    }

    private fun onlyU32PrintDiffers(native: String, jvm: String): Boolean {
        val a = native.split('\n')
        val b = jvm.split('\n')
        if (a.size != b.size) return false
        var differences = 0
        for (i in a.indices) {
            if (a[i] == b[i]) continue
            val v = b[i].toLongOrNull() ?: return false
            if (v < (1L shl 31) || v >= (1L shl 32) || a[i] != (v - (1L shl 32)).toString()) return false
            differences++
        }
        return differences > 0
    }

    @Test
    fun jvmBackendMatchesNativeOnGeneratedPrograms() {
        val all = seeds()
        val workers = maxOf(1, minOf(8, Runtime.getRuntime().availableProcessors() / 4, all.size))
        val pool = Executors.newFixedThreadPool(workers)
        val compared = AtomicInteger()
        val explainedCount = AtomicInteger()
        val skipped = AtomicInteger()
        val unsupportedReasons = java.util.Collections.synchronizedMap(HashMap<String, Int>())
        val failures = java.util.Collections.synchronizedList(ArrayList<String>())
        try {
            val jobs = all.chunked((all.size + workers - 1) / workers).map { chunk ->
                pool.submit {
                    val dir = TempDirs.create("jvm-fuzz-")
                    try {
                        for (seed in chunk) {
                            val src = CompileFuzzGen(seed).genProgram()
                            val native = nativeRun(src, "fuzz$seed.lm", dir)
                            if (native == null) {
                                skipped.incrementAndGet()
                                continue
                            }
                            val jvm = try {
                                jvmRun(src, "fuzz$seed.lm", dir)
                            } catch (e: Throwable) {
                                failures += report(seed, src, "JVM 后端异常 ${e::class.java.name}: ${e.message?.take(700)}", native, null)
                                continue
                            }
                            when (jvm) {
                                null -> failures += report(seed, src, "JVM 产物超过 ${RUN_TIMEOUT_SECONDS}s 未结束（原生已正常结束）", native, null)
                                is JvmResult.Rejected -> unsupportedReasons.merge(jvm.reason.take(80), 1, Int::plus)
                                is JvmResult.Ran -> if (jvm.outcome.truncated) {
                                    skipped.incrementAndGet()
                                } else {
                                    compared.incrementAndGet()
                                    when {
                                        jvm.outcome == native -> {}
                                        explained(native, jvm.outcome) -> explainedCount.incrementAndGet()
                                        else -> failures += report(seed, src, "两边输出不一致", native, jvm.outcome)
                                    }
                                }
                            }
                        }
                    } finally {
                        dir.toFile().deleteRecursively()
                    }
                }
            }
            jobs.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        val unsupported = unsupportedReasons.values.sum()
        println(
            "jvm fuzz: seeds=${all.size} compared=${compared.get()} explained=${explainedCount.get()} " +
                "unsupported=$unsupported skipped=${skipped.get()}",
        )
        unsupportedReasons.entries.sortedByDescending { it.value }.take(10).forEach { (m, n) -> println("  unsupported x$n: $m") }
        assertTrue(failures.isEmpty(), failures.take(6).joinToString("\n\n") + if (failures.size > 6) "\n\n…共 ${failures.size} 个失败" else "")
        assertTrue(
            unsupported <= maxOf(1, compared.get() / 50),
            "JVM 后端拒绝了 $unsupported 个前端接受的程序（已比对 ${compared.get()} 个），超过 2%——后端缺语言特性，原因见上方汇总",
        )
    }

    private fun report(seed: Long, src: String, what: String, native: Outcome?, jvm: Outcome?): String {
        val sb = StringBuilder("$what\n复现: ./gradlew heavyTest --tests lumos.JvmFuzzTest -Plumos.fuzz.seed=$seed\n")
        native?.let { sb.append("--- 原生: exit=${it.code} ${preview(it.output)}\n") }
        jvm?.let { sb.append("--- JVM : exit=${it.code} ${preview(it.output)}\n") }
        return sb.append("--- 程序 ---\n$src").toString()
    }

    private fun preview(s: String): String {
        val t = s.replace("\n", "⏎")
        return if (t.length > 300) t.take(300) + "…" else t
    }
}
