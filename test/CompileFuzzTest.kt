package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.diag.Severity
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 编译期 fuzz:随机程序只要求一件事——**编译器不抛非 CompileError 的异常**。
 * 不需要正确答案做对照,所以覆盖面可以远大于差分类 fuzz(执行类 fuzz 要求
 * 程序无未定义行为、输出可预言)。输入由 [CompileFuzzGen] 产出:按语言的检查
 * 规则生成"类型正确的特性组合",把去糖/下降/低层(存量内部错误几乎全在
 * 后半段)真正走到。
 *
 * Oracle:
 * - 正常返回或 CompileError(干净诊断)——通过;
 * - 其它任何异常(InternalCompilerError / IllegalStateException / 空指针 /
 *   栈溢出)——失败,报种子与完整程序;
 * - 单种子编译超过 60s——失败(编译器死循环不能卡住测试 JVM:编译在守护
 *   线程里跑,看门狗只 join)。
 *
 * 合法率下限:被诊断拒绝的程序不算失败,但合法率决定锻炼深度——低于 70%
 * 判红,提示生成器退化(或语言规则变了)。
 *
 * 默认跑种子 1..128(套件内烟测);`-Plumos.fuzz.seed=N` 复现单个种子,
 * `-Plumos.fuzz.count=N` 跑 1..N 的大规模活动(手动);`-Plumos.fuzz.dir=<目录>`
 * 把生成的程序落盘(查合法率/做语料)。
 */
@Tag("heavy") // 重型:默认 test 排除,由 heavyTest 目标执行
class CompileFuzzTest {

    private fun seeds(): List<Long> {
        System.getProperty("lumos.fuzz.seed")?.let { return listOf(it.toLong()) }
        val count = System.getProperty("lumos.fuzz.count")?.toLong() ?: 128L
        return (1L..count).toList()
    }

    private sealed interface Outcome
    private data object Accepted : Outcome
    private data class Rejected(val messages: List<String>) : Outcome
    private data class Crashed(val error: Throwable) : Outcome
    private data object Hung : Outcome

    /** 编译在守护线程里跑,看门狗只 join(超时后线程自生自灭,不阻塞测试 JVM 退出)。 */
    private fun compile(src: String, seed: Long): Outcome {
        var outcome: Outcome = Hung
        val t = thread(isDaemon = true, name = "compile-fuzz-$seed") {
            outcome = try {
                Compiler().emitLlvm(src, "fuzz$seed.lm")
                Accepted
            } catch (e: CompileError) {
                Rejected(e.diagnostics.filter { it.severity == Severity.Error }.map { it.message })
            } catch (e: Throwable) {
                Crashed(e)
            }
        }
        t.join(60_000)
        return outcome
    }

    @Test
    fun compilerNeverCrashesOnGeneratedPrograms() {
        val dir = System.getProperty("lumos.fuzz.dir")?.let(::File)?.also { it.mkdirs() }
        var accepted = 0
        var total = 0
        val rejections = HashMap<String, Int>()
        for (seed in seeds()) {
            val src = CompileFuzzGen(seed).genProgram()
            dir?.let { it.resolve("seed$seed.lm").writeText(src) }
            total++
            when (val o = compile(src, seed)) {
                Accepted -> accepted++
                is Rejected -> o.messages.forEach { m -> rejections.merge(normalize(m), 1, Int::plus) }
                is Crashed -> assertTrue(false, crashReport(seed, src, "编译器崩溃: ${o.error::class.simpleName}: ${o.error.message?.take(800)}"))
                Hung -> assertTrue(false, crashReport(seed, src, "编译超过 60s(疑似死循环)"))
            }
        }
        val rate = accepted.toDouble() / total
        println("compile fuzz: seeds=$total accepted=$accepted (${(rate * 100).toInt()}%) rejected=${total - accepted}")
        rejections.entries.sortedByDescending { it.value }.take(10).forEach { (m, n) -> println("  rejected x$n: $m") }
        assertTrue(
            rate >= 0.70,
            "合法率 ${(rate * 100).toInt()}% 低于下限 70%——生成器退化:被诊断拒绝的程序到不了下降层。主要拒绝原因:\n" +
                rejections.entries.sortedByDescending { it.value }.take(8).joinToString("\n") { "  x${it.value}: ${it.key}" },
        )
    }

    @Test
    // 同一种子两次生成逐字节相同(复现性的前提:失败报告里的种子足以重放)。
    fun generationIsDeterministicPerSeed() {
        for (seed in 1L..16L) {
            assertEquals(CompileFuzzGen(seed).genProgram(), CompileFuzzGen(seed).genProgram(), "seed=$seed 两次生成不一致")
        }
    }

    /** 诊断消息归类:取首行前缀(按句型聚合,变量名/数字造成的分支有限)。 */
    private fun normalize(message: String): String = message.lineSequence().firstOrNull()?.take(70) ?: ""

    private fun crashReport(seed: Long, src: String, what: String): String =
        "$what\n复现: ./gradlew heavyTest --tests lumos.CompileFuzzTest -Plumos.fuzz.seed=$seed\n--- 程序 ---\n$src"
}
