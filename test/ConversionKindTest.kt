package lumos

import lumos.ast.ConversionClassify
import lumos.ast.ConversionKind
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreCastExpr
import lumos.ast.core.CoreExpr
import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 转换语义分类(六类体系，见 docs/conversions.md)的数值域矩阵:
 * 扩展(无符源/有符→有符)值保持；收缩与浮侧转换规范化；同宽异符号重解释;
 * 精确界限内整→浮值保持(i32→f64 是,i64→f64 不是)。
 */
class ConversionKindTest : LumosTest() {

    private fun bits(w: Int, u: Boolean = false, f: Boolean = false): SemaType.Bits {
        val arith = when {
            f -> NumArith.Float
            u -> NumArith.Unsigned
            else -> NumArith.Signed
        }
        return SemaType.Bits(w, bitwise = !f, shift = !f, arith = arith)
    }

    @Test
    fun integerMatrix() {
        // 扩展：值保持
        assertEquals(ConversionKind.ValuePreserving, ConversionClassify.classify(bits(8), bits(32)))
        assertEquals(ConversionKind.ValuePreserving, ConversionClassify.classify(bits(8, u = true), bits(16, u = true)))
        assertEquals(ConversionKind.ValuePreserving, ConversionClassify.classify(bits(8, u = true), bits(16)))
        // 有符→无符扩展:负值按符号扩展后的位模式重新解释,来回在低位上稳定
        assertEquals(ConversionKind.Canonicalizing, ConversionClassify.classify(bits(8), bits(16, u = true)))
        // 收缩:规范化
        assertEquals(ConversionKind.Canonicalizing, ConversionClassify.classify(bits(32), bits(8)))
        assertEquals(ConversionKind.Canonicalizing, ConversionClassify.classify(bits(32), bits(8, u = true)))
        // 同宽异符号:重解释
        assertEquals(ConversionKind.Reinterpretation, ConversionClassify.classify(bits(32), bits(32, u = true)))
        assertEquals(ConversionKind.Reinterpretation, ConversionClassify.classify(bits(32, u = true), bits(32)))
        // 同型:不产生转换
        assertEquals(null, ConversionClassify.classify(bits(32), bits(32)))
    }

    @Test
    fun floatMatrix() {
        // 精确界限:53 位内整→f64 值保持;i64(64 位)→f64 超出,规范化
        assertEquals(ConversionKind.ValuePreserving, ConversionClassify.classify(bits(32), bits(64, f = true)))
        assertEquals(ConversionKind.Canonicalizing, ConversionClassify.classify(bits(64), bits(64, f = true)))
        assertEquals(ConversionKind.Canonicalizing, ConversionClassify.classify(bits(128), bits(64, f = true)))
        // 24 位界限:i8→f32 值保持,i32→f32 规范化
        assertEquals(ConversionKind.ValuePreserving, ConversionClassify.classify(bits(8), bits(32, f = true)))
        assertEquals(ConversionKind.Canonicalizing, ConversionClassify.classify(bits(32), bits(32, f = true)))
        // 浮→整与浮收缩:规范化;浮扩展:值保持
        assertEquals(ConversionKind.Canonicalizing, ConversionClassify.classify(bits(64, f = true), bits(32)))
        assertEquals(ConversionKind.Canonicalizing, ConversionClassify.classify(bits(64, f = true), bits(32, f = true)))
        assertEquals(
            ConversionKind.ValuePreserving,
            ConversionClassify.classify(bits(32, f = true), bits(64, f = true))
        )
    }

    @Test
    fun charParticipatesByScalarWidth() {
        assertEquals(ConversionKind.ValuePreserving, ConversionClassify.classify(SemaType.Char, bits(64)))
        assertEquals(ConversionKind.Canonicalizing, ConversionClassify.classify(SemaType.Char, bits(8)))
        // 数值→char 由 Check 拒绝(chr() 构造,运行时查码点域);该方向归类不被使用。
        assertEquals(ConversionKind.Reinterpretation, ConversionClassify.classify(bits(32), SemaType.Char))
        // char→同宽数值:码点值域映入无损,是值保持(char 不是任意 32 位模式)。
        assertEquals(ConversionKind.ValuePreserving, ConversionClassify.classify(SemaType.Char, bits(32)))
    }

    @Test
    fun castSyntaxSplitEnforcesMatching() {
        // as = 值保持,to = 规范化,bitcast = 重解释;错用给出正确写法建议。
        runs(
            """
            act main -> i32 {
                val a: i8 = 1
                val b = a as i64
                val c = 300 to u8
                val d = 1'u32 bitcast i32
                print(b to i32)
                print(c as i32)
                print(d)
                return 0
            }
            """.trimIndent(),
            "1\n44\n1\n",
        )
        assertDiagnostic(
            "act main -> i32 { val x = 300 as u8 ; return 0 }",
            "是规范化,请写 to",
        )
        assertDiagnostic(
            "act main -> i32 { val x = 1'u32 as i32 ; return 0 }",
            "是重解释,请写 bitcast",
        )
        assertDiagnostic(
            "act main -> i32 { val x = 1'i8 to i64 ; return 0 }",
            "to 是规范化转换(值可能改变,来回稳定);Bits(width=8",
        )
    }

    @Test
    fun fallibleValuePreservingAsQ() {
        // 可失败值保持:域内成功取值,溢出/负值走 CastErr::overflow 的 or fallback。
        runs(
            """
            act main -> i32 {
                val a = 300
                print(a as? i8 or -1)
                print((a - 200) as? i8 or -1)
                print((-1'i8) as? u8 or 255)
                print(1'i8 as? u8 or 255)
                print(70000 as? u16 or 0)
                return 0
            }
            """.trimIndent(),
            "-1\n100\n255\n1\n0\n",
        )
    }

    @Test
    fun asQRejectsAlwaysSucceedingAndFloatDirections() {
        assertDiagnostic(
            "act main -> i32 { val x = 1'i8 as? i64 or 0 ; return 0 }",
            "该转换总会成功,请直接写 as",
        )
        assertDiagnostic(
            "act main -> i32 { val x = 1.5 as? i32 or 0 ; return 0 }",
            "as? 第一版只支持整数之间的可失败值保持",
        )
    }

    @Test
    fun coreCastCarriesItsClassifiedKind() {
        // 贯通:as 的 Core 节点带正确分类(行为不变,分类是纯标注)。
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                val a: i8 = 1
                val b = a as i64
                val c = 300 to u8
                val d = 1'u32 bitcast i32
                print(b to i32)
                print(c as i32)
                print(d)
                return 0
            }
            """.trimIndent(),
        )
        val kinds = mutableListOf<ConversionKind>()
        fun walk(e: CoreExpr) {
            if (e is CoreCastExpr) kinds += e.kind
            // 只需顶层链(b/c/d 均为初值表达式)
        }
        core.functions.single().body.stmts.forEach { st ->
            if (st is CoreBindStmt) walk(st.value)
        }
        // Anf 保求值序:b/c/d 的转换在前,print 的 as 在后——断言前三。
        assertEquals(
            listOf(
                ConversionKind.ValuePreserving,   // i8 -> i64
                ConversionKind.Canonicalizing,    // i32 -> u8
                ConversionKind.Reinterpretation,  // u32 -> i32
            ),
            kinds.take(3),
        )
    }
}
