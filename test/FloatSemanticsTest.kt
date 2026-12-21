package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.fs.TempDirs

/** IEEE 字面量、特殊值、阶段一致性与饱和转换的端到端回归。 */
class FloatSemanticsTest : LumosTest() {
    @Test
    fun literalsAndSpecialValuesPreserveBits() = this run """
    act main() -> i32 {
        val big = 1p400'f128
        print(if big > 0.0'f128 { 1 } else { 0 })
        val inf = f'7F800000
        val nan = f'7FC00000
        print(if inf > 1.0'f32 { 1 } else { 0 })
        print(if nan == nan { 1 } else { 0 })
        print(if nan != nan { 1 } else { 0 })
        print((inf bitcast u32) as u64)
        print((nan bitcast u32) as u64)
        val nz = -0.0'f32
        print((nz bitcast u32) as u64)
        print(if nz == 0.0'f32 { 1 } else { 0 })
        return 0
    }
    """ expect "1\n1\n0\n1\n2139095040\n2143289344\n2147483648\n1\n"

    @Test
    fun literalRangeUsesTargetFormat() {
        this run "act main() -> i32 { val x = 70000'f16 ; return 0 }" compile "浮点字面量超出 f16 表示范围"
        this run "act main() -> i32 { val x = 1n10'f16 ; return 0 }" compile "浮点字面量低于 f16 最小可表示值"
        this run "act main() -> i32 { val x = 1p400'f64 ; return 0 }" compile "浮点字面量超出 f64 表示范围"
        this run "act main() -> i32 { val x = 70000.0 + 0.0'f16 ; return 0 }" compile "浮点字面量超出 f16 表示范围"
        this run "act main() -> i32 { val x = 1n10 + 0.0'f16 ; return 0 }" compile "浮点字面量低于 f16 最小可表示值"
        this run "enum E { [name: enum, x: f64], [A, 1p400] }\nact main() -> i32 { return 0 }" compile "浮点字面量超出 f64 表示范围"
        this run "enum E { [name: enum, x: f64], [A, f'3F800000] }\nact main() -> i32 { return 0 }" compile "列 x 的值必须是匹配类型的编译期字面量"
        this run """
        act main() -> i32 {
            val x = 1p400 + 0.0'f128
            print(if x > 0.0'f128 { 1 } else { 0 })
            return 0
        }
        """ expect "1\n"
    }

    @Test
    fun integerToFloatClassificationUsesRealPrecisions() {
        this run "act main() -> i32 { val x = 2049'i16 as f16 ; return 0 }" compile "请写 to"
        this run """
        act main() -> i32 {
            val x = 2049'i16 to f16
            print(x)
            print(x bitcast i16)
            return 0
        }
        """ expect "2048\n26624\n"
        this run """
        act main() -> i32 {
            val x = 9007199254740991'i54 as f64
            print(if x == 9007199254740991.0 { 1 } else { 0 })
            return 0
        }
        """ expect "1\n"
        this run "act main() -> i32 { val x = 1'u54 as f64 ; return 0 }" compile "请写 to"
    }

    @Test
    fun defAndRuntimeUseTheSameFloatFormat() {
        // f128 在 JVM 端用 double 承载(§5.1),113 位精度无法表达——def 编译期用精确
        // IeeeValue,但经运行期函数(如 id[T])的 f128 值会退化到 double 精度,与 def
        // 求值不一致。这是表示层限制(见 docs/jvm-backend.md §5.5 已知差异),JVM 端跳过。
        if (System.getProperty("lumos.test.runOnJvm") == "true") {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "JVM 端 f128 用 double 承载,精度差异见 §5.5")
        }
        this run """
        def gt16(x: f16) -> bool { return (x + 1.0'f16) > 2048.0'f16 }
        def gt32(x: f32) -> bool { return (x + 1.0'f32) > 16777216.0'f32 }
        def gt128(x: f128) -> bool {
            return (x + 1.0'f128 / 1152921504606846976.0'f128) > 1.0'f128
        }
        def nanEq() -> bool { val x = 0.0 / 0.0 ; return x == x }
        def nanNe() -> bool { val x = 0.0 / 0.0 ; return x != x }
        fun id[T](x: T) -> T = x
        act main() -> i32 {
            print(if gt16(2048.0'f16) { 1 } else { 0 })
            print(if gt16(id(2048.0'f16)) { 1 } else { 0 })
            print(if gt32(16777216.0'f32) { 1 } else { 0 })
            print(if gt32(id(16777216.0'f32)) { 1 } else { 0 })
            print(if gt128(1.0'f128) { 1 } else { 0 })
            print(if gt128(id(1.0'f128)) { 1 } else { 0 })
            print(if nanEq() { 1 } else { 0 })
            print(if nanNe() { 1 } else { 0 })
            return 0
        }
        """ expect "0\n0\n0\n0\n1\n1\n0\n1\n"
    }

    @Test
    fun floatToIntSaturatesWithoutPoison() = this run """
    act main() -> i32 {
        val posInf = f'7F800000
        val negInf = f'FF800000
        val nan = f'7FC00000
        print(posInf to i32)
        print(negInf to i32)
        print(nan to i32)
        print(128.0'f32 to i8)
        print((-129.0'f32) to i8)
        print((-1.0'f32) to u8)
        print(256.0'f32 to u8)
        print(2.75 to i32)
        print((-2.75) to i32)
        print(65504.0'f16 to i16)
        print(1p400'f128 to i128)
        print((-1p400'f128) to i128)
        print((0.0'f128 / 0.0'f128) to i128)
        return 0
    }
    """ expect "2147483647\n-2147483648\n0\n127\n-128\n0\n255\n2\n-2\n32767\n170141183460469231731687303715884105727\n-170141183460469231731687303715884105728\n0\n"

    @Test
    fun arithmeticNaNIsCanonicalAcrossStages() = this run """
    def nanBits(x: f32) -> u32 { return (x + 0.0'f32) bitcast u32 }
    def invalidBits(x: f32) -> u32 { return (x / x) bitcast u32 }
    def wideBits(x: f32) -> u64 { return (x as f64) bitcast u64 }
    fun id[T](x: T) -> T = x
    act main() -> i32 {
        print(nanBits(f'7FC00001))
        print(nanBits(id(f'7FC00001)))
        print(invalidBits(0.0'f32))
        print(invalidBits(id(0.0'f32)))
        print(wideBits(f'7FC00001))
        print(wideBits(id(f'7FC00001)))
        return 0
    }
    """ expect "2143289344\n2143289344\n2143289344\n2143289344\n9221120237041090560\n9221120237041090560\n"

    @Test
    fun aggregateEqualityMatchesRuntimeMatrix() = this run """
    struct Box { x: f32 }
    def arrayEq(x: f32, y: f32) -> bool = #[x] == #[y]
    def boxEq(x: f32, y: f32) -> bool = Box#{ x: x } == Box#{ x: y }
    fun id[T](x: T) -> T = x
    act main() -> i32 {
        print(if arrayEq(0.0'f32, -0.0'f32) { 1 } else { 0 })
        print(if arrayEq(id(0.0'f32), id(-0.0'f32)) { 1 } else { 0 })
        print(if arrayEq(f'7FC00000, f'7FC00000) { 1 } else { 0 })
        print(if arrayEq(id(f'7FC00000), id(f'7FC00000)) { 1 } else { 0 })
        print(if boxEq(0.0'f32, -0.0'f32) { 1 } else { 0 })
        print(if boxEq(id(0.0'f32), id(-0.0'f32)) { 1 } else { 0 })
        print(if boxEq(f'7FC00000, f'7FC00000) { 1 } else { 0 })
        print(if boxEq(id(f'7FC00000), id(f'7FC00000)) { 1 } else { 0 })
        return 0
    }
    """ expect "0\n0\n1\n1\n1\n1\n0\n0\n"

    @Test
    fun importedLiteralDiagnosticKeepsSourceFile() {
        val dir = TempDirs.create("float-diag")
        try {
            val lib = dir.resolve("lib.lm")
            lib.toFile().writeText("pub val bad: f64 = 1p400\n")
            val main = dir.resolve("main.lm")
            main.toFile().writeText("use lib = \"lib.lm\"\nact main() -> i32 { return 0 }\n")
            val err = assertFailsWith<CompileError> {
                Compiler().emitLlvm(main.toFile().readText(), main.toString())
            }
            val diagnostic = err.diagnostics.first { it.message.contains("超出 f64") }
            assertEquals(lib.toString(), diagnostic.fileName)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun optimizationKeepsFloatSemantics() {
        val src = """
        def gt16(x: f16) -> bool { return (x + 1.0'f16) > 2048.0'f16 }
        fun id[T](x: T) -> T = x
        act main() -> i32 {
            print(if gt16(2048.0'f16) { 1 } else { 0 })
            print(if gt16(id(2048.0'f16)) { 1 } else { 0 })
            val nan = f'7FC00000
            print(if nan != nan { 1 } else { 0 })
            print(1p400'f128 to i128)
            print((-129.0'f32) to i8)
            print(((-0.0'f32) bitcast u32) as u64)
            return 0
        }
        """.trimIndent()
        val expected = "0\n0\n1\n170141183460469231731687303715884105727\n-128\n2147483648\n"
        assertEquals(expected, runProgram(src, optLevel = 0), "-O0")
        assertEquals(expected, runProgram(src, optLevel = 2), "-O2")
    }
}
