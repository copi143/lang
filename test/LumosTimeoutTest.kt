package lumos

import kotlin.test.Test
import org.junit.jupiter.api.Tag

/**
 * 看门狗回归:死循环程序必须被运行期超时强制判红(约 35s 内结束),
 * 而不是卡住整个测试 JVM。
 *
 * 625366e 声称的 30s/120s 超时曾因 readBytes() 先于 waitFor() 而空转:
 * 子进程写满 64KB 管道缓冲后阻塞在 write,父进程 readBytes 阻塞在读,
 * 双方互锁、waitFor 永不可达。现为 redirectOutput 到文件 + waitFor 超时
 * + destroyForcibly(见 [LumosTest.runProgram]/lumos DSL 路径)。
 */
@Tag("heavy") // 重型:默认 test 排除,由 heavyTest 目标执行
class LumosTimeoutTest : LumosTest() {
    @Test
    fun runawayProgramIsKilledByTimeout() {
        val t0 = System.currentTimeMillis()
        // runProc 进程路径:死循环程序必须经外部进程超时看门狗杀死;
        // JIT 路径是进程内同步执行,死循环会卡住整个测试 JVM(无看门狗可达)。
        val r = this runProc "act main() -> i32 {\n    while true {\n    }\n    return 0\n}"
        val elapsed = System.currentTimeMillis() - t0
        val run = r as? LumosTest.Result.Run
        check(run != null) { "超时未归为运行失败: $r" }
        check(run.code != 0) { "超时判红失败(exit=0):\n${run.output}" }
        check("超时" in run.output) { "失败原因不含超时说明:\n${run.output}" }
        // 30s 看门狗 + 余量;上限 60s 防回归成永久阻塞。
        check(elapsed < 60_000) { "超时未在预期内生效(实际 ${elapsed}ms)" }
    }
}