package lumos

import lumos.entry.Compiler
import lumos.shared.fs.TempDirs
import java.io.File
import kotlin.test.Test

/** 审查修复的回归：owned 接收者读取、嵌套调用、UFCS inout 接收者、Result 实参。 */
class LowAuditRegressionTest {
    private fun tryLow(src: String, name: String): String {
        return try {
            val ir = Compiler().emitLlvmViaLow(src, "$name.lm")
            val dir = TempDirs.create("audit")
            try {
                File(dir.toFile(), "o.ll").writeText(ir)
                val rtSrcs = LlvmTestSupport.writeRtSources(dir)
                val p = ProcessBuilder(
                    "clang",
                    "-std=c11",
                    "-O0",
                    "-Wno-override-module",
                    "-I",
                    dir.toFile().absolutePath,
                    "-o",
                    "${dir.toFile().absolutePath}/o",
                    "${dir.toFile().absolutePath}/o.ll",
                    *rtSrcs.map { it.toString() }.toTypedArray(),
                ).redirectErrorStream(true).start()
                check(p.waitFor() == 0) { "clang: ${p.inputStream.readBytes().decodeToString().take(200)}" }
                val pb = ProcessBuilder("${dir.toFile().absolutePath}/o").redirectErrorStream(true)
                pb.environment()["MALLOC_PERTURB_"] = "165"
                val r = pb.start()
                val out = r.inputStream.readBytes().decodeToString()
                "EXIT=${r.waitFor()} OUT=[${out.replace("\n", "|").take(60)}]"
            } finally {
                dir.toFile().deleteRecursively()
            }
        } catch (e: Throwable) {
            "THROW: ${e.message.orEmpty().take(90)}"
        }
    }

    @Test
    fun ownedReceiverAndNestedCalls() {
        // #1 borrowReceiver 先释放后读取：move 接收者 rc==1 时读取已释放内存。
        println(
            "A1: ${tryLow(
                """
            fun mk() -> [i32] { return array(2) }
            act main -> i32 {
                val a = mk()
                print(a[0])
                return 0
            }
            """.trimIndent(),
                "a1",
            )}"
        )
        // #2 pendingReleases 嵌套调用：外层登记的实参被内层调用提前释放。
        println(
            "A2: ${tryLow(
                """
            fun inner(n: i32) -> i32 { return n }
            fun f(a: string, b: i32) -> i32 { return len(a) + b }
            act main -> i32 {
                print(f("hello", inner(3)))
                return 0
            }
            """.trimIndent(),
                "a2",
            )}"
        )
        // #3 UFCS 对 move 的 inout 接收者：槽被清空后传地址。
        println(
            "A3: ${tryLow(
                """
            struct Box { n: [i32],
                len: i32 }
            fun put(inout b: Box, x: i32) {
                b.n[b.len] = x
                b.len = b.len + 1
            }
            act main -> i32 {
                var b = Box#{ n: array(2), len: 0 }
                b.put(7)
                print(b.len)
                return 0
            }
            """.trimIndent(),
                "a3",
            )}"
        )
        // #4 Result 作实参：owned 聚合值被 rt_release。
        println(
            "A4: ${tryLow(
                """
            fun g() -> i32 or i32 { return 5 }
            fun f(r: Result[i32, i32]) -> i32 { return r or -1 }
            act main -> i32 {
                print(f(g() as Result))
                return 0
            }
            """.trimIndent(),
                "a4",
            )}"
        )
    }
}
