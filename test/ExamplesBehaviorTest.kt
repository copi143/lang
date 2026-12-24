package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * examples/ 全语料的**行为**扫描（此前 examples 只有编译/投影层覆盖——
 * CoreOwnershipDiffTest 比对投影、LowOwnershipCheckTest 降低几个文件，运行期
 * 输出零断言）。三类锁定：
 *
 * 1. **金样**：每个 example 编译（真实路径：Compiler → clang → 二进制）运行，
 *    输出逐字节等于金样（本测试建立时的实跑输出，建立时已人工核对 sane）——
 *    任何行为回归在此现形；
 * 2. **退出码**：runProgram 对非零退出/编译失败直接抛错（含 trap/abort）；
 * 3. **差分**：同一程序在优化开/关两态（`lang.opt.stackify` /
 *    `lang.opt.constver`）输出必须一致。
 *
 * 金样是内联 map（全部示例输出合计 < 2KB，自包含优于外挂 fixtures）。
 * 新增 example 时在此补金样；带清单示例按项目目录键登记。
 */
class ExamplesBehaviorTest : LumosTest() {

    /** examples/ 全部示例（无清单 .lm + 有清单项目，按相对路径排序，确定性）。 */
    private val exampleCases: List<ExampleCase> = ExamplesSupport.allCases()

    private fun runCase(case: ExampleCase, optLevel: Int = 0): String =
        if (case.manifest != null) {
            ExamplesSupport.runManifest(case.manifest, optLevel)
        } else {
            runProgram(case.path.toFile().readText(), case.path.toString(), optLevel = optLevel)
        }

    @Test
    fun exampleOutputsMatchGoldens() {
        for (case in exampleCases) {
            val expected = goldens[case.key]
                ?: error("examples/${case.key} 缺少金样——新 example 请先人工核对输出再补")
            val actual = runCase(case)
            assertEquals(expected, actual, "examples/${case.key} 的输出漂移")
        }
    }

    @Test
    fun exampleOutputsAreStableAcrossOptimizationSwitches() {
        for (case in exampleCases) {
            val on = runCase(case)
            System.setProperty("lang.opt.stackify", "false")
            System.setProperty("lang.opt.constver", "false")
            val off = try {
                runCase(case)
            } finally {
                System.clearProperty("lang.opt.stackify")
                System.clearProperty("lang.opt.constver")
            }
            assertEquals(on, off, "examples/${case.key} 优化开关两态行为必须一致")
        }
    }

    @Test
    fun exampleOutputsAreStableAcrossLlvmOptLevels() {
        // LLVM 优化级别轴:用户 IR 过 LLVM opt(SROA/折叠是栈化与常量版本化
        // 的收益机制),但**行为**不得随 -O0/-O2 漂移——const-version 首版
        // 曾被 -O2 折成 0ms 的教训就在这一类。金样按默认级别建立,-O2 输出
        // 必须逐字节相同。
        for (case in exampleCases) {
            val at0 = runCase(case, optLevel = 0)
            val at2 = runCase(case, optLevel = 2)
            assertEquals(at0, at2, "examples/${case.key} 的输出不得随 LLVM 优化级别漂移")
        }
    }

    private companion object {
        /** 金样（建立时实跑输出，已人工核对）。 */
        val goldens = mapOf(
            "no-manifest/types/bigint.lm" to "1267650600228229401496703205376\n2535301200456458802993406410752\n9999999999\n1\n170141183460469231731687303715884105727\n",
            "no-manifest/misc/builtinroot.lm" to "77\n3\n9\n5\n1000000000000000000000\n",
            "no-manifest/basics/caesar.lm" to "uryyb\nB\n",
            "no-manifest/basics/chars.lm" to "A\nz\n65\n122\n1\n1\n中\n0\n中\n1\n3\n20013\n",
            "no-manifest/basics/compiletime.lm" to "100\nhello, world\n45\nHEY!\n3\n7\n",
            "no-manifest/misc/contracts.lm" to "vec\nvec\nvec\n4\n0\n",
            "no-manifest/memory-ffi/cow.lm" to "1\n10\n",
            "no-manifest/errors/errors.lm" to "0.5\n-1\n100\n42\n-1\n",
            "no-manifest/memory-ffi/ffi.lm" to "7\n2.5\n",
            "no-manifest/types/generics.lm" to "5\n2\nhey\n7\n42\n9\n",
            "no-manifest/basics/infix.lm" to "11\n14\n7\n5\n3\n2\n-1\n-1\n7\n",
            "no-manifest/misc/lambda.lm" to "5\n42\n15\n0\n7\n5\n12\n5\n",
            "no-manifest/algorithms/list.lm" to "3\n10\n20\n30\n3\n4\n40\n",
            "no-manifest/types/mut.lm" to "10\n10\n",
            "no-manifest/algorithms/pal.lm" to "1\n0\n1\n1\n0\n",
            "no-manifest/misc/patterns.lm" to "0\n10\n20\n30\nyes\nno\n7\n8\n9\npos-even\npos-odd\nnon-pos\nhead\nlong-head\nempty\nmid\n5\n",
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
    }
}
