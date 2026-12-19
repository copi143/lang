package lumos

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** 全部示例的固定期望输出:原生(LLVM)与 JVM 两个后端的端到端测试共用同一张表。 */
internal val exampleOutputs: Map<String, String> = mapOf(
        "caesar.lm" to "uryyb\nB\n",
        "chars.lm" to "A\nz\n65\n122\n1\n1\n中\n0\n中\n1\n3\n20013\n",
        "cow.lm" to "1\n10\n",
        "infix.lm" to "11\n14\n7\n5\n3\n2\n-1\n-1\n7\n",
        "lambda.lm" to "5\n42\n15\n0\n7\n5\n12\n5\n",
        "list.lm" to "3\n10\n20\n30\n3\n4\n40\n",
        "bigint.lm" to "1267650600228229401496703205376\n2535301200456458802993406410752\n9999999999\n1\n170141183460469231731687303715884105727\n",
        "builtinroot.lm" to "77\n3\n9\n5\n1000000000000000000000\n",
        "compiletime.lm" to "100\nhello, world\n45\nHEY!\n3\n7\n",
        "contracts.lm" to "vec\nvec\nvec\n4\n0\n",
        "errors.lm" to "0.5\n-1\n100\n42\n-1\n",
        "ffi.lm" to "7\n2.5\n",
        "generics.lm" to "5\n2\nhey\n7\n42\n9\n",
        "mut.lm" to "10\n10\n",
        "patterns.lm" to "0\n10\n20\n30\nyes\nno\n7\n8\n9\npos-even\npos-odd\nnon-pos\nhead\nlong-head\nempty\nmid\n5\n",
        "pal.lm" to "1\n0\n1\n1\n0\n",
        "rich.lm" to "45\n55\n7\n0\n1\n",
        "rpn.lm" to "14\n18\n5\n6\n-1\n-1\n-1\n7\n",
        "search.lm" to "3\n0\n4\n-1\n",
        "section.lm" to "305419896\n1.4.2\n100\n44\n8\n",
        "vectors.lm" to "1\n1\n1\n",
        "sieve.lm" to "2\n3\n5\n7\n11\n13\n17\n19\n",
        "sort.lm" to "1\n1\n3\n4\n5\n",
        "stack.lm" to "3\n2\n1\n1\n",
        "stats.lm" to "2.5\n1\na\nc\n",
        "status.lm" to "OK\n200\n404\nNot Found\nError\n1\n",
        "tour.lm" to "100\nhello, world\n120\n1\n-1\n-1\none-or-two\nthree-to-six\nother\n3\n4\nwide\nsquare\nempty\nrect\nrect\n42\nhey\n1\n12\n2\n15\n10\n50\n3\n3\ndone\n",
        "vm.lm" to "14\n7\n-1\n-1\n",
        "walk.lm" to "10\n20\n30\n60\na\nb\n",
    )

class LlvmEndToEndTest {
    @Test
    fun examplesMatchExpectedOutputs() {
        val files = Files.list(Path.of("examples")).use {
            it.filter { p -> p.toString().endsWith(".lm") }.toList()
        }
        check(files.isNotEmpty())
        assertEquals(exampleOutputs.keys, files.map { it.fileName.toString() }.toSet())
        for (file in files.sorted()) {
            val expected = exampleOutputs.getValue(file.fileName.toString())
            assertEquals(
                expected,
                LlvmTestSupport.jitRun(file.toFile().readText(), file.toString()),
                "example ${file.fileName}"
            )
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
