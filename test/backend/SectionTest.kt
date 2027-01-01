package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.nio.file.Path

/**
 * `ffi val` 导出常量与 `@section` 段放置（docs/system-programming.md §7.1）：
 * - `ffi val`:实体化为外部符号(exact 名,`@symbol` 可覆盖)并强制保留(llvm.used);
 * - `@section`:仅改段,须 ffi val;sealed 封闭语义以注解站点(origin)归组;
 * - 引用点仍是编译期内联,全局是产物的数据面。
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

    // ---- ffi val:导出 + 保留 ----

    @Test
    fun ffiValExportedAndRetained() {
        val ir = ir(
            """
            ffi val BootMagic: u32 = h'12345678
            act main -> i32 {
                print(BootMagic)
                return 0
            }
            """
        )
        val global = ir.lineSequence().first { it.contains("@BootMagic") && it.contains('=') }
        assertTrue(global.startsWith("@BootMagic = constant i32 305419896"), "应为外部符号 constant:$global")
        assertTrue("section" !in global, "无 @section 不改段:$global")
        val used = ir.lineSequence().firstOrNull { it.contains("@llvm.used") }
        assertTrue(used != null && "@BootMagic" in used, "used 数组应收 @BootMagic:$used")
    }

    // 模块同时含带体 ffi 函数与 ffi val 导出时,两处各登记一次 llvm.used:LLVMAddGlobal 对重名
    // 自动改名,第二个成了 @llvm.used.1——不再是特殊全局,导出常量被 --gc-sections 整段裁掉
    // (examples/no-manifest/memory-ffi/vectors.lm 的 Vectors 表曾从产物里消失)。只查「IR 含
    // @llvm.used」的断言拦不住它:这里锁定只有一个数组,且链接后符号仍在。
    @Test
    fun ffiValAndBodiedFfiShareOneUsedList() {
        val src = """
            @normal ffi fun f(x: i32) -> i32 { return x + 1 }
            @section(".boot") ffi val Magic: u32 = h'12345678
            act main() -> i32 {
                print(Magic)
                print(f(1))
                return 0
            }
        """.trimIndent()
        val used = ir(src).lineSequence().filter { it.contains("llvm.used") }.toList()
        assertEquals(1, used.size, "llvm.used 只能有一个数组:$used")
        assertTrue("@f" in used.single() && "@Magic" in used.single(), "导出函数与导出常量应在同一个数组里:${used.single()}")
        val symbols = LlvmTestSupport.nmSymbolsOf(src)
        org.junit.jupiter.api.Assumptions.assumeTrue(symbols != null, "nm 不可用")
        assertTrue("Magic" in symbols!!, "链接后导出常量应保留:$symbols")
        assertTrue("f" in symbols, "链接后带体 ffi 函数应保留:$symbols")
        this run src expect "305419896\n2\n"
    }

    @Test
    fun vectorsExampleKeepsExportedTable() {
        // 真实语料:向量表与处理函数并存,此前产物里没有 Vectors。
        val symbols = LlvmTestSupport.nmSymbols(Path.of("examples/no-manifest/memory-ffi/vectors.lm"))
        org.junit.jupiter.api.Assumptions.assumeTrue(symbols != null, "nm 不可用")
        for (name in listOf("Vectors", "reset_handler", "timer_handler", "irq5_stub")) {
            assertTrue(name in symbols!!, "$name 应保留在产物里")
        }
    }

    @Test
    fun ffiValSymbolRenames() {
        val ir = ir(
            """
            @symbol("lm_fw_version") ffi val FwVersion: u32 = h'10402
            act main -> i32 {
                print(FwVersion)
                return 0
            }
            """
        )
        assertTrue("@lm_fw_version = constant i32 66562" in ir, "覆盖名:\n$ir")
        assertTrue("@FwVersion" !in ir, "lumos 名不应出现在符号面:\n$ir")
        val used = ir.lineSequence().first { it.contains("@llvm.used") }
        assertTrue("@lm_fw_version" in used, "used 应收覆盖名:$used")
    }

    @Test
    fun ffiValScalarKindsCovered() {
        val ir = ir(
            """
            ffi val F: f64 = 2.5
            ffi val B: bool = true
            ffi val C: char = 'x
            ffi val W: i128 = 123456789012345678901234567890
            ffi val S: string = "1.2.3"
            act main -> i32 { return 0 }
            """
        )
        assertTrue("double 2.5" in ir.replace("2.500000e+00", "2.5"), "f64 初值:\n$ir")
        assertTrue("@B = constant i1 true" in ir, "bool 初值:\n$ir")
        assertTrue("@C = constant i32 120" in ir, "char 初值:\n$ir")
        assertTrue("@W = constant i128 123456789012345678901234567890" in ir, "i128 初值:\n$ir")
        assertTrue(Regex("""@S = constant \{ i32, i32, i32, i32, \[5 x i8\] \}""").containsMatchIn(ir), "string 初值:\n$ir")
        val used = ir.lineSequence().first { it.contains("@llvm.used") }
        for (n in listOf("F", "B", "C", "W", "S")) {
            assertTrue("@$n" in used, "used 应收 @$n:$used")
        }
    }

    // ---- @section:仅改段 ----

    @Test
    fun sectionPlacesFfiVal() {
        val ir = ir(
            """
            @section(".boot") ffi val BootMagic: u32 = h'12345678
            act main -> i32 { return 0 }
            """
        )
        assertTrue("@BootMagic = constant i32 305419896, section \".boot\"" in ir, "ffi val 应放置到段:\n$ir")
    }

    @Test
    fun plainValSectionRejected() {
        // @section 不再蕴含保留:普通 val 的全局无人引用,放置无意义,点名拒绝。
        rejects(
            """
            @section(".boot") val X: u32 = 1
            act main -> i32 { return 0 }
            """,
            "@section 只修饰 ffi val",
        )
    }

    @Test
    fun plainValSymbolRejected() {
        rejects(
            """
            @symbol("c_name") val X: u32 = 1
            act main -> i32 { return 0 }
            """,
            "@symbol 只修饰 ffi 声明",
        )
    }

    // ---- 定长数组聚合 ----

    @Test
    fun fixedArrayExported() {
        val ir = ir(
            """
            @section(".boot") ffi val IrqTable: [u32, 4] = #[h'10, h'14, h'18, h'1c]
            act main -> i32 {
                print(IrqTable[2])
                return 0
            }
            """
        )
        assertTrue(
            "@IrqTable = constant [4 x i32] [i32 16, i32 20, i32 24, i32 28], section \".boot\"" in ir,
            "定长数组应整体落段:\n$ir",
        )
        val used = ir.lineSequence().first { it.contains("@llvm.used") }
        assertTrue("@IrqTable" in used, "used 应收 @IrqTable:$used")
    }

    @Test
    fun nestedFixedArrayExported() {
        val ir = ir(
            """
            ffi val M: [i32, 2, 2] = #[#[1, 2], #[3, 4]]
            act main -> i32 { return 0 }
            """
        )
        assertTrue(
            "@M = constant [2 x [2 x i32]] [[2 x i32] [i32 1, i32 2], [2 x i32] [i32 3, i32 4]]" in ir,
            "嵌套定长数组:\n$ir",
        )
    }

    @Test
    fun fixedArrayRunsEndToEnd() {
        val out = LlvmTestSupport.jitRun(
            """
            @section(".boot") ffi val IrqTable: [u32, 4] = #[h'10, h'14, h'18, h'1c]
            act main -> i32 {
                print(IrqTable[0] + IrqTable[3])
                return 0
            }
            """.trimIndent(),
            "test.lm",
        )
        assertEquals("44\n", out)
    }

    // ---- sealed ----

    @Test
    fun sealedBlockIsOneContribution() {
        val ir = ir(
            """
            @section(".boot", sealed = true) {
                ffi val A: u32 = 1
                ffi val B: u32 = 2
            }
            act main -> i32 {
                print(A + B)
                return 0
            }
            """
        )
        assertTrue("@A = constant i32 1, section \".boot\"" in ir, "A 应落段:\n$ir")
        assertTrue("@B = constant i32 2, section \".boot\"" in ir, "B 应落段:\n$ir")
    }

    @Test
    fun foreignJoinSealedSectionRejected() {
        rejects(
            """
            @section(".boot", sealed = true) {
                ffi val A: u32 = 1
            }
            @section(".boot") ffi val B: u32 = 2
            act main -> i32 { return 0 }
            """,
            "已由 sealed @section 封闭",
        )
    }

    @Test
    fun declLevelSealedRejectsOthers() {
        rejects(
            """
            @section(".boot", sealed = true) ffi val A: u32 = 1
            @section(".boot") ffi val B: u32 = 2
            act main -> i32 { return 0 }
            """,
            "常量 B 不能再加入该段",
        )
    }

    @Test
    fun doubleSealRejected() {
        rejects(
            """
            @section(".boot", sealed = true) ffi val A: u32 = 1
            @section(".boot", sealed = true) ffi val B: u32 = 2
            act main -> i32 { return 0 }
            """,
            "再次封闭",
        )
    }

    @Test
    fun openSectionAllowsMultipleSites() {
        val ir = ir(
            """
            @section(".boot", sealed = false) ffi val A: u32 = 1
            @section(".boot") ffi val B: u32 = 2
            act main -> i32 {
                print(A + B)
                return 0
            }
            """
        )
        assertTrue("@A = constant i32 1, section \".boot\"" in ir, "A 应落段:\n$ir")
        assertTrue("@B = constant i32 2, section \".boot\"" in ir, "B 应落段:\n$ir")
    }

    // ---- 诊断 ----

    @Test
    fun referenceStillInlines() {
        // 导出是附加效果:常量引用点仍按编译期值折叠(与无注解常量同语义)。
        val ir = ir(
            """
            ffi val Limit: i32 = 40 + 2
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
            @inline ffi val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "未知的常量修饰 @inline",
        )
    }

    @Test
    fun missingSectionNameRejected() {
        rejects(
            """
            @section ffi val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "@section 需要段名字符串参数",
        )
    }

    @Test
    fun illegalSectionNameRejected() {
        rejects(
            """
            @section("my section") ffi val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "段名含非法字符",
        )
    }

    @Test
    fun duplicateSectionRejected() {
        rejects(
            """
            @section(".a") @section(".b") ffi val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "只能有一个 @section",
        )
    }

    @Test
    fun unknownNamedArgRejected() {
        rejects(
            """
            @section(".boot", frozen = true) ffi val X: i32 = 1
            act main -> i32 { return 0 }
            """,
            "未知的命名参数 frozen",
        )
    }

    @Test
    fun badSealedValueRejected() {
        rejects(
            """
            @section(".boot", sealed = yes) ffi val X: i32 = 1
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
    fun dynamicArrayRejected() {
        rejects(
            """
            ffi val A: [i32] = #[1, 2, 3]
            act main -> i32 { return 0 }
            """,
            "ffi val 常量暂只支持标量、函数地址与定长数组",
        )
    }

    @Test
    fun stringArrayRejected() {
        rejects(
            """
            ffi val A: [string, 2] = #["a", "b"]
            act main -> i32 { return 0 }
            """,
            "ffi val 常量暂只支持标量、函数地址与定长数组",
        )
    }

    @Test
    fun structConstRejected() {
        rejects(
            """
            struct Pt { x: i32, y: i32 }
            ffi val P: Pt = Pt#{ x: 1, y: 2 }
            act main -> i32 { return 0 }
            """,
            "ffi val 常量暂只支持标量、函数地址与定长数组",
        )
    }

    @Test
    fun externNameDuplicateWithFunRejected() {
        rejects(
            """
            @normal ffi fun foo(x: i32) -> i32
            ffi val foo: i32 = 1
            act main -> i32 { return 0 }
            """,
            "ffi 外部符号 foo 重复",
        )
    }
}
