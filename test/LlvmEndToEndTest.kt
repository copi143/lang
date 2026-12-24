package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/** 全部示例的固定期望输出:原生(LLVM)与 JVM 两个后端的端到端测试共用同一张表。 */
internal val exampleOutputs: Map<String, String> = mapOf(
        "no-manifest/basics/caesar.lm" to "uryyb\nB\n",
        "no-manifest/basics/chars.lm" to "A\nz\n65\n122\n1\n1\n中\n0\n中\n1\n3\n20013\n",
        "no-manifest/memory-ffi/cow.lm" to "1\n10\n",
        "no-manifest/basics/infix.lm" to "11\n14\n7\n5\n3\n2\n-1\n-1\n7\n",
        "no-manifest/misc/lambda.lm" to "5\n42\n15\n0\n7\n5\n12\n5\n",
        "no-manifest/algorithms/list.lm" to "3\n10\n20\n30\n3\n4\n40\n",
        "no-manifest/types/bigint.lm" to "1267650600228229401496703205376\n2535301200456458802993406410752\n9999999999\n1\n170141183460469231731687303715884105727\n",
        "no-manifest/misc/builtinroot.lm" to "77\n3\n9\n5\n1000000000000000000000\n",
        "no-manifest/basics/compiletime.lm" to "100\nhello, world\n45\nHEY!\n3\n7\n",
        "no-manifest/misc/contracts.lm" to "vec\nvec\nvec\n4\n0\n",
        "no-manifest/errors/errors.lm" to "0.5\n-1\n100\n42\n-1\n",
        "no-manifest/memory-ffi/ffi.lm" to "7\n2.5\n",
        "no-manifest/types/generics.lm" to "5\n2\nhey\n7\n42\n9\n",
        "no-manifest/types/mut.lm" to "10\n10\n",
        "no-manifest/misc/patterns.lm" to "0\n10\n20\n30\nyes\nno\n7\n8\n9\npos-even\npos-odd\nnon-pos\nhead\nlong-head\nempty\nmid\n5\n",
        "no-manifest/algorithms/pal.lm" to "1\n0\n1\n1\n0\n",
        "no-manifest/basics/rich.lm" to "45\n55\n7\n0\n1\n",
        "no-manifest/algorithms/rpn.lm" to "14\n18\n5\n6\n-1\n-1\n-1\n7\n",
        "no-manifest/algorithms/search.lm" to "3\n0\n4\n-1\n",
        "no-manifest/memory-ffi/section.lm" to "305419896\n1.4.2\n100\n44\n8\n",
        "no-manifest/memory-ffi/vectors.lm" to "1\n1\n1\n",
        "no-manifest/algorithms/sieve.lm" to "2\n3\n5\n7\n11\n13\n17\n19\n",
        "no-manifest/algorithms/sort.lm" to "1\n1\n3\n4\n5\n",
        "no-manifest/algorithms/stack.lm" to "3\n2\n1\n1\n",
        "no-manifest/basics/stats.lm" to "2.5\n1\na\nc\n",
        "no-manifest/misc/status.lm" to "OK\n200\n404\nNot Found\nError\n1\n",
        "with-manifest/apps/greeter" to "Hello, Lumos!\nv0.1.0\n0.1.0\n",
        "no-manifest/types/tour.lm" to "100\nhello, world\n120\n1\n-1\n-1\none-or-two\nthree-to-six\nother\n3\n4\nwide\nsquare\nempty\nrect\nrect\n42\nhey\n1\n12\n2\n15\n10\n50\n3\n3\ndone\n",
        "no-manifest/algorithms/vm.lm" to "14\n7\n-1\n-1\n",
        "no-manifest/basics/walk.lm" to "10\n20\n30\n60\na\nb\n",
    )

class LlvmEndToEndTest {
    @Test
    fun examplesMatchExpectedOutputs() {
        val cases = ExamplesSupport.allCases()
        check(cases.isNotEmpty())
        assertEquals(exampleOutputs.keys, cases.map { it.key }.toSet())
        for (case in cases.sortedBy { it.key }) {
            val expected = exampleOutputs.getValue(case.key)
            val actual = if (case.manifest != null) {
                ExamplesSupport.runManifest(case.manifest)
            } else {
                LlvmTestSupport.jitRun(case.path.toFile().readText(), case.path.toString())
            }
            assertEquals(expected, actual, "example ${case.key}")
        }
    }

    @Test
    fun printsAndReturns() {
        assertEquals(
            "1\n",
            LlvmTestSupport.jitRun(
                """
                act main() -> i32 {
                    print(1)
                    return 0
                }
                """.trimIndent(),
            ),
        )
    }

    /** 生产二进制路径(compileToBinary):进程内 TargetMachine 对象发射 +
     *  对象级链接(.lm 内置运行时 .o + rt.o)。此前测试全走文本路径,该链路是盲区;
     *  覆盖 O0 与 O2(后者经 PassManagerBuilder 模块优化管线)。 */
    @Test
    fun compileToBinaryProducesWorkingExecutables() {
        val src = """
            act main() -> i32 {
                print(1267650600228229401496703205376)
                print("ok")
                return 0
            }
            """.trimIndent()
        for (opt in listOf(0, 2)) {
            val dir = lumos.shared.fs.TempDirs.create("e2e-bin-")
            try {
                val srcFile = dir.resolve("main.lm").also { it.toFile().writeText(src) }
                val bin = dir.resolve("out")
                lumos.entry.Compiler(optLevel = opt).compileToBinary(srcFile, bin)
                val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
                val out = process.inputStream.readBytes().decodeToString()
                check(process.waitFor() == 0) { "-O$opt 产物运行失败:\n$out" }
                assertEquals("1267650600228229401496703205376\nok\n", out, "-O$opt 输出")
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    }
}
