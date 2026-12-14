package lumos

import java.io.File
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
 * 金样是内联 map（25 个程序输出合计 < 1KB，自包含优于外挂 fixtures）。
 * 新增 example 时在此补金样 + 文件名进差分表。
 */
class ExamplesBehaviorTest : LumosTest() {

    /** examples/ 全部文件（按名字排序，确定性）。 */
    private val exampleFiles: List<File> =
        File("examples").listFiles { f -> f.extension == "lm" }!!.sortedBy { it.name }

    @Test
    fun exampleOutputsMatchGoldens() {
        for (f in exampleFiles) {
            val expected = goldens[f.nameWithoutExtension]
                ?: error("examples/${f.name} 缺少金样——新 example 请先人工核对输出再补")
            val actual = runProgram(f.readText(), "examples/${f.name}")
            assertEquals(expected, actual, "examples/${f.name} 的输出漂移")
        }
    }

    @Test
    fun exampleOutputsAreStableAcrossOptimizationSwitches() {
        for (f in exampleFiles) {
            val src = f.readText()
            val on = runProgram(src, "examples/${f.name}")
            System.setProperty("lang.opt.stackify", "false")
            System.setProperty("lang.opt.constver", "false")
            val off = try {
                runProgram(src, "examples/${f.name}")
            } finally {
                System.clearProperty("lang.opt.stackify")
                System.clearProperty("lang.opt.constver")
            }
            assertEquals(on, off, "examples/${f.name} 优化开关两态行为必须一致")
        }
    }

    @Test
    fun exampleOutputsAreStableAcrossLlvmOptLevels() {
        // LLVM 优化级别轴:用户 IR 过 LLVM opt(SROA/折叠是栈化与常量版本化
        // 的收益机制),但**行为**不得随 -O0/-O2 漂移——const-version 首版
        // 曾被 -O2 折成 0ms 的教训就在这一类。金样按默认级别建立,-O2 输出
        // 必须逐字节相同。
        for (f in exampleFiles) {
            val src = f.readText()
            val at0 = runProgram(src, "examples/${f.name}", optLevel = 0)
            val at2 = runProgram(src, "examples/${f.name}", optLevel = 2)
            assertEquals(at0, at2, "examples/${f.name} 的输出不得随 LLVM 优化级别漂移")
        }
    }

    private companion object {
        /** 金样（建立时实跑输出，已人工核对）。 */
        val goldens = mapOf(
            "bigint" to "1267650600228229401496703205376\n2535301200456458802993406410752\n9999999999\n1\n170141183460469231731687303715884105727\n",
            "builtinroot" to "77\n3\n9\n5\n1000000000000000000000\n",
            "caesar" to "uryyb\nB\n",
            "chars" to "A\nz\n65\n122\n1\n1\n中\n0\n中\n1\n3\n20013\n",
            "compiletime" to "100\nhello, world\n45\nHEY!\n3\n7\n",
            "contracts" to "vec\nvec\nvec\n4\n0\n",
            "cow" to "1\n10\n",
            "errors" to "0.5\n-1\n100\n42\n-1\n",
            "ffi" to "7\n2.5\n",
            "generics" to "5\n2\nhey\n7\n42\n9\n",
            "infix" to "11\n14\n7\n5\n3\n2\n-1\n-1\n7\n",
            "lambda" to "5\n42\n15\n0\n7\n5\n12\n5\n",
            "list" to "3\n10\n20\n30\n3\n4\n40\n",
            "mut" to "10\n10\n",
            "pal" to "1\n0\n1\n1\n0\n",
            "patterns" to "0\n10\n20\n30\nyes\nno\n7\n8\n9\npos-even\npos-odd\nnon-pos\nhead\nlong-head\nempty\nmid\n5\n",
            "rich" to "45\n55\n7\n0\n1\n",
            "rpn" to "14\n18\n5\n6\n-1\n-1\n-1\n7\n",
            "search" to "3\n0\n4\n-1\n",
            "section" to "305419896\n1.4.2\n100\n44\n8\n",
            "vectors" to "1\n1\n1\n",
            "sieve" to "2\n3\n5\n7\n11\n13\n17\n19\n",
            "sort" to "1\n1\n3\n4\n5\n",
            "stack" to "3\n2\n1\n1\n",
            "stats" to "2.5\n1\na\nc\n",
            "status" to "OK\n200\n404\nNot Found\nError\n1\n",
            "tour" to "100\nhello, world\n120\n1\n-1\n-1\none-or-two\nthree-to-six\nother\n3\n4\nwide\nsquare\nempty\nrect\nrect\n42\nhey\n1\n12\n2\n15\n10\n50\n3\n3\ndone\n",
            "vm" to "14\n7\n-1\n-1\n",
            "walk" to "10\n20\n30\n60\na\nb\n",
        )
    }
}
