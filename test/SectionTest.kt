package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * `@section(".seg")` 常量放置（docs/system-programming.md §7）：
 * - 常量实体化为指定段的 LLVM 全局，标记 constant；
 * - 放置蕴含保留：登记进 llvm.compiler.used；
 * - 引用点仍是编译期内联，全局是产物的数据面。
 */
class SectionTest : LumosTest() {
    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    private fun rejects(src: String, expect: String) {
        val e = kotlin.test.assertFailsWith<CompileError> { ir(src) }
        assertTrue(
            e.diagnostics.any { expect in it.message },
            "诊断应含「$expect」,实际:${e.diagnostics.map { it.message }}",
        )
    }

    @Test
    fun intConstPlacedAndRetained() {
        val ir = ir(
            """
            @section(".boot") val BootMagic: u32 = h'12345678
            act main -> i32 {
                print(BootMagic)
                return 0
            }
            """
        )
        assertTrue("section \".boot\"" in ir, "全局应带段放置:\n$ir")
        val global = ir.lineSequence().first { it.contains("@const.BootMagic") && it.contains('=') }
        assertTrue("constant i32 305419896" in global, "应是 constant i32 初值:$global")
        // 保留:llvm.compiler.used 引用该全局。
        val used = ir.lineSequence().firstOrNull { it.contains("@llvm.compiler.used") }
        assertTrue(used != null && "@const.BootMagic" in used, "used 数组应收 @const.BootMagic:$used")
    }

    @Test
    fun scalarKindsCovered() {
        val ir = ir(
            """
            @section(".boot") val F: f64 = 2.5
            @section(".boot") val B: bool = true
            @section(".boot") val C: char = 'x
            @section(".boot") val W: i128 = 123456789012345678901234567890
            @section(".boot") val S: string = "1.2.3"
            act main -> i32 { return 0 }
            """
        )
        assertTrue("double 2.5" in ir.replace("2.500000e+00", "2.5"), "f64 初值:\n$ir")
        assertTrue(Regex("""@const\.B = internal constant i1 true, section "\.boot"""").containsMatchIn(ir), "bool 初值:\n$ir")
        assertTrue(Regex("""@const\.C = internal constant i32 120, section "\.boot"""").containsMatchIn(ir), "char 初值:\n$ir")
        assertTrue(Regex("""@const\.W = internal constant i128 123456789012345678901234567890, section "\.boot"""").containsMatchIn(ir), "i128 初值:\n$ir")
        assertTrue(Regex("""@const\.S = internal constant .* section "\.boot"""").containsMatchIn(ir), "string 初值:\n$ir")
        // 五个全局全部进 used。
        val used = ir.lineSequence().first { it.contains("@llvm.compiler.used") }
        for (n in listOf("F", "B", "C", "W", "S")) {
            assertTrue("@const.$n" in used, "used 应收 @const.$n:$used")
        }
    }

    @Test
    fun referenceStillInlines() {
        // 放置是附加效果:常量引用点仍按编译期值折叠(与无注解常量同语义)。
        val ir = ir(
            """
            @section(".boot") val Limit: i32 = 40 + 2
            act main -> i32 {
                print(Limit)
                return Limit
            }
            """
        )
        assertTrue("constant i32 42" in ir, "初值求值:\n$ir")
        val main = LlvmText.function(ir, "fn_main")
        assertTrue("ret i32 42" in main, "引用点应内联为 42:$main")
    }

    @Test
    fun unknownAnnotationRejected() {
        rejects(
            """
            @inline val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "未知的常量修饰 @inline",
        )
    }

    @Test
    fun missingSectionNameRejected() {
        rejects(
            """
            @section val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "@section 需要段名字符串参数",
        )
    }

    @Test
    fun illegalSectionNameRejected() {
        rejects(
            """
            @section("my section") val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "段名含非法字符",
        )
    }

    @Test
    fun duplicateSectionRejected() {
        rejects(
            """
            @section(".a") @section(".b") val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "只能有一个 @section",
        )
    }

    @Test
    fun sealedBlockIsOneContribution() {
        // 块是 sealed 的一次贡献:块内多个常量共享 origin,不互斥。
        val ir = ir(
            """
            @section(".boot", sealed = true) {
                val A: u32 = 1
                val B: u32 = 2
            }
            act main -> i32 {
                print(A + B)
                return 0
            }
            """
        )
        assertTrue("@const.A" in ir && "@const.B" in ir, "块内常量都应放置:\n$ir")
        assertTrue(Regex("""section "\.boot"""").findAll(ir).count() >= 2, "两个全局都应进 .boot:\n$ir")
    }

    @Test
    fun foreignJoinSealedSectionRejected() {
        rejects(
            """
            @section(".boot", sealed = true) {
                val A: u32 = 1
            }
            @section(".boot") val B: u32 = 2
            act main -> i32 { return 0 }
            """,
            "已由 sealed @section 封闭",
        )
    }

    @Test
    fun declLevelSealedRejectsOthers() {
        rejects(
            """
            @section(".boot", sealed = true) val A: u32 = 1
            @section(".boot") val B: u32 = 2
            act main -> i32 { return 0 }
            """,
            "常量 B 不能再加入该段",
        )
    }

    @Test
    fun doubleSealRejected() {
        rejects(
            """
            @section(".boot", sealed = true) val A: u32 = 1
            @section(".boot", sealed = true) val B: u32 = 2
            act main -> i32 { return 0 }
            """,
            "再次封闭",
        )
    }

    @Test
    fun openSectionAllowsMultipleSites() {
        // 未 sealed:多个站点可自由向同一段添加。
        val ir = ir(
            """
            @section(".boot", sealed = false) val A: u32 = 1
            @section(".boot") val B: u32 = 2
            act main -> i32 {
                print(A + B)
                return 0
            }
            """
        )
        assertTrue("@const.A" in ir && "@const.B" in ir, "开放段应接受多处贡献:\n$ir")
    }

    @Test
    fun unknownNamedArgRejected() {
        rejects(
            """
            @section(".boot", frozen = true) val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "未知的命名参数 frozen",
        )
    }

    @Test
    fun badSealedValueRejected() {
        rejects(
            """
            @section(".boot", sealed = yes) val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "sealed 只接受 true/false",
        )
    }

    @Test
    fun nonBlockCapableAnnotationRejected() {
        rejects(
            """
            @inline {
                fun f() -> i32 { return 1 }
            }
            act main -> i32 { return 0 }
            """,
            "注解 @inline 不支持块形式",
        )
    }

    @Test
    fun fixedArrayPlacedAndRetained() {
        val ir = ir(
            """
            @section(".boot") val IrqTable: [4]u32 = #[h'10, h'14, h'18, h'1c]
            act main -> i32 {
                print(IrqTable[2])
                return 0
            }
            """
        )
        assertTrue(
            Regex("""@const\.IrqTable = internal constant \[4 x i32\] \[i32 16, i32 20, i32 24, i32 28\], section "\.boot"""")
                .containsMatchIn(ir),
            "定长数组应整体落段:\n$ir",
        )
        val used = ir.lineSequence().first { it.contains("@llvm.compiler.used") }
        assertTrue("@const.IrqTable" in used, "used 应收 @const.IrqTable:$used")
    }

    @Test
    fun nestedFixedArrayPlaced() {
        val ir = ir(
            """
            @section(".boot") val M: [2][2]i32 = #[#[1, 2], #[3, 4]]
            act main -> i32 { return 0 }
            """
        )
        assertTrue(
            Regex("""@const\.M = internal constant \[2 x \[2 x i32\]\] \[\[2 x i32\] \[i32 1, i32 2\], \[2 x i32\] \[i32 3, i32 4\]\], section "\.boot"""")
                .containsMatchIn(ir),
            "嵌套定长数组应整体落段:\n$ir",
        )
    }

    @Test
    fun scalarKindArraysCovered() {
        val ir = ir(
            """
            @section(".boot") val F: [2]f64 = #[1.5, 2.5]
            @section(".boot") val B: [2]bool = #[true, false]
            @section(".boot") val C: [2]char = #['a, 'z]
            act main -> i32 { return 0 }
            """
        )
        assertTrue(Regex("""@const\.F = internal constant \[2 x double\] \[double 1.500000e\+00, double 2.500000e\+00\]""").containsMatchIn(ir), "f64 数组:\n$ir")
        assertTrue(Regex("""@const\.B = internal constant \[2 x i1\] \[i1 true, i1 false\]""").containsMatchIn(ir), "bool 数组:\n$ir")
        assertTrue(Regex("""@const\.C = internal constant \[2 x i32\] \[i32 97, i32 122\]""").containsMatchIn(ir), "char 数组:\n$ir")
    }

    @Test
    fun fixedArrayRunsEndToEnd() {
        val out = LlvmTestSupport.jitRun(
            """
            @section(".boot") val IrqTable: [4]u32 = #[h'10, h'14, h'18, h'1c]
            act main -> i32 {
                print(IrqTable[0] + IrqTable[3])
                return 0
            }
            """.trimIndent(),
            "test.lm",
        )
        kotlin.test.assertEquals("44\n", out)
    }

    @Test
    fun dynamicArrayRejected() {
        rejects(
            """
            @section(".boot") val A: []i32 = #[1, 2, 3]
            act main -> i32 { return 0 }
            """,
            "@section 常量暂只支持标量与定长数组",
        )
    }

    @Test
    fun stringArrayRejected() {
        rejects(
            """
            @section(".boot") val A: [2]string = #["a", "b"]
            act main -> i32 { return 0 }
            """,
            "@section 常量暂只支持标量与定长数组",
        )
    }

    @Test
    fun structConstRejected() {
        rejects(
            """
            struct Pt { x: i32, y: i32 }
            @section(".boot") val P: Pt = Pt#{ x: 1, y: 2 }
            act main -> i32 { return 0 }
            """,
            "@section 常量暂只支持标量与定长数组",
        )
    }
}
