package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import org.junit.jupiter.api.Tag

/**
 * def 双路径 fuzz：类型感知生成器产出合法程序,每个 def 的常量调用
 * （CoreEval 编译期折叠）与 id[T] 转手调用（LLVM 运行时）逐对打印,
 * 断言两路径输出一致。
 *
 * Oracle：
 * - ICE：编译期抛非 CompileError 异常（崩溃/栈溢出）；
 * - 生成器缺陷：CompileError / 运行时 trap（生成器承诺只产合法程序）；
 * - 差分：相邻两行（编译期/运行时）不一致。
 *
 * 默认跑种子 1..64（套件内烟测）;`-Plumos.fuzz.seed=N` 复现单个种子,
 * `-Plumos.fuzz.count=N` 跑 1..N 的大规模活动（手动）。
 */
@Tag("heavy") // 重型:默认 test 排除,由 heavyTest 目标执行
class DefFuzzTest : LumosTest() {

    private fun seeds(): List<Long> {
        System.getProperty("lumos.fuzz.seed")?.let { return listOf(it.toLong()) }
        val count = System.getProperty("lumos.fuzz.count")?.toLong() ?: 64L
        return (1L..count).toList()
    }

    @Test
    fun seededDefProgramsAgreeAcrossPaths() {
        for (seed in seeds()) {
            val src = FuzzGen(seed).genProgram()
            val out = try {
                runProgram(src, "fuzz$seed.lm")
            } catch (e: Throwable) {
                fail("seed=$seed 程序编译/运行失败: ${e::class.simpleName}: ${e.message}\n$src")
            }
            check(out.endsWith("\n")) { "seed=$seed 输出无换行结尾\n$src" }
            // 空字符串 print 只产换行;只去最后一个分隔符,不能用 trimEnd(会吃掉空行)
            val lines = out.split("\n").dropLast(1)
            check(lines.size % 2 == 0) { "seed=$seed 输出行数非偶数\n$src" }
            for (i in lines.indices step 2) {
                assertEquals(lines[i], lines[i + 1], "seed=$seed 差分分叉（第 ${i / 2 + 1} 对）\n$src")
            }
        }
    }
}
