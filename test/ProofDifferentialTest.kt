package lumos

import lumos.entry.Compiler
import lumos.ast.core.CoreTrapExpr
import lumos.core.passes.CoreWalk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * checked/wrap 差分等价:同一表达式在 wrap 与 @checked 两种语义下运行,
 * 以测试内独立计算的数学模型为基准三方对照——
 *
 *  - 数学值落在目标值域内:wrap 输出 == checked 输出 == 数学值(检查消除
 *    不得改变可达路径的语义,checked 的 proof 消除必须与运行时检查一致);
 *  - 数学值越出值域:@checked 必须 trap(wrap 输出 == 回绕表示)。
 *
 * 小宽度(u8/i8)全边界值 × 表达式面(+ - * / % << >> 一元负号 to/as)枚举,
 * 是 14 个证明切片(算术检查消除、数组下标、契约、循环归纳)的 soundness 网。
 */
class ProofDifferentialTest : LumosTest() {

    private class Ty(val name: String, val min: Long, val max: Long, val samples: List<Long>) {
        val width: Long get() = max - min + 1

        /** 越域数学值的 wrap 表示(模宽度回绕)。 */
        fun wrap(m: Long): Long = Math.floorMod(m - min, width) + min

        /** 值的源码形式;i8 的 -128 字面量超域,用表达式书写。 */
        fun literal(v: Long): String = if (v == min && min < 0) {
            "0 - ${max} - 1"        // 例:i8 的 -128 → 0 - 127 - 1
        } else {
            v.toString()
        }

        fun inDomain(m: Long): Boolean = m in min..max
    }

    private data class Op(val template: String, val math: (Long) -> Long, val target: String? = null)

    private val u8 = Ty("u8", 0, 255, listOf(0, 1, 2, 127, 128, 200, 255))
    private val i8 = Ty("i8", -128, 127, listOf(-128, -100, -2, -1, 0, 1, 100, 127))
    private val i16 = Ty("i16", -32768, 32767, emptyList())

    private val u8Ops = listOf(
        Op("x + 1", { it + 1 }),
        Op("x + 100", { it + 100 }),
        Op("x - 1", { it - 1 }),
        Op("x * 2", { it * 2 }),
        Op("x * 3", { it * 3 }),
        Op("x / 2", { it / 2 }),
        Op("x % 3", { it % 3 }),
        Op("x << 1", { it shl 1 }),
        Op("x >> 1", { it shr 1 }),
        Op("x as i16", { it }, i16.name),
    )

    private val i8Ops = listOf(
        Op("x + 1", { it + 1 }),
        Op("x - 1", { it - 1 }),
        Op("x * 2", { it * 2 }),
        Op("x * 3", { it * 3 }),
        Op("x / 2", { it / 2 }),
        Op("x % 3", { it % 3 }),
        Op("-x", { -it }),
        Op("x << 1", { it shl 1 }),
        Op("x >> 1", { it shr 1 }),
        Op("x bitcast u8", { it }, u8.name),
    )

    private val i8MinLiteral = "0 - 127 - 1"

    @Test
    fun checkedMatchesMathematicsAndWrapOnReachablePaths() {
        val declarations = StringBuilder()
        val wrapMain = StringBuilder("act main -> i32 {\n")
        val checkedMain = StringBuilder("act main -> i32 {\n")
        val wrapExpected = mutableListOf<Long>()
        val checkedExpected = mutableListOf<Long>()
        val inDomainFlags = mutableListOf<Boolean>()
        val resultDomains = mutableListOf<Ty>()

        for ((ti, ty) in listOf(u8, i8).withIndex()) {
            val ops = if (ty == u8) u8Ops else i8Ops
            for ((oi, op) in ops.withIndex()) {
                val resultTy = op.target ?: ty.name
                val resultDomain = domainOf(resultTy)
                resultDomains += resultDomain
                val fnBody = op.template
                declarations.appendLine("fun w${ti}_$oi(x: ${ty.name}) -> $resultTy { return $fnBody }")
                declarations.appendLine("@checked")
                declarations.appendLine("fun c${ti}_$oi(x: ${ty.name}) -> $resultTy { return $fnBody }")
                for (v in ty.samples) {
                    val m = op.math(v)
                    val call = "w${ti}_$oi(${ty.literal(v)})"
                    wrapMain.appendLine("    print($call)")
                    // wrap 输出是目标类型域内的回绕表示(cast 场景即目标类型的位模式)
                    wrapExpected += resultDomain.wrap(m)
                    val inDomain = resultDomain.inDomain(m)
                    inDomainFlags += inDomain
                    if (inDomain) {
                        checkedMain.appendLine("    print(c${ti}_$oi(${ty.literal(v)}))")
                        checkedExpected += m
                    }
                }
            }
        }
        wrapMain.appendLine("    return 0")
        wrapMain.appendLine("}")
        checkedMain.appendLine("    return 0")
        checkedMain.appendLine("}")

        val wrapProgram = "$declarations\n$wrapMain"
        val checkedProgram = "$declarations\n$checkedMain"

        val wrapOut = runProgram(wrapProgram).trim().lines().map { it.toLong() }
        assertEquals(wrapExpected, wrapOut, "wrap 输出应等于数学值在目标域的回绕表示")

        val checkedOut = runProgram(checkedProgram).trim().lines().map { it.toLong() }
        assertEquals(checkedExpected, checkedOut, "可达路径上 checked 输出应等于数学值(检查消除不得改语义)")

        // checked 只运行值域内场景,其输出应是 wrap 输出的对应子序列(逐值一致)
        assertEquals(wrapExpected.filterIndexed { index, _ -> inDomainFlags[index] }, checkedOut, "wrap 与 checked 在可达路径上逐值一致")
        assertEquals(runProgram(checkedProgram), JvmTestSupport.run(checkedProgram), "JVM 后端差分")
    }

    @Test
    fun checkedTrapsExactlyWhenMathematicsExitsDomain() {
        for ((ti, ty) in listOf(u8, i8).withIndex()) {
            val ops = if (ty == u8) u8Ops else i8Ops
            for ((oi, op) in ops.withIndex()) {
                val resultTy = op.target ?: ty.name
                val outOfDomain = ty.samples.map { it to op.math(it) }
                    .filter { (_, m) -> !domainOf(op.target ?: ty.name).inDomain(m) }
                if (outOfDomain.isEmpty()) continue
                val (v, m) = outOfDomain.first()
                val src = """
                    @checked
                    fun c(x: ${ty.name}) -> $resultTy { return ${op.template} }
                    act main -> i32 { print(c(${ty.literal(v)})); return 0 }
                """.trimIndent()
                // 越域 ⟹ 必须 trap(trap 断言内部校验非零退出)
                this runProc src trap null
                val core = Compiler().lowerToCore(src)
                assertTrue(trapCount(core.functions.single { it.name == "c" }) > 0, "$resultTy 场景 ${op.template} 应有运行时检查")
                // 抽样一个场景验证 JVM 后端同样 trap
                if (oi == 0) {
                    val jvm = JvmTestSupport.runRaw(src)
                    assertTrue(jvm.code != 0, "$resultTy ${op.template}($v) 应在 JVM 上 trap")
                }
            }
        }
    }

    private fun domainOf(name: String): Ty = when (name) {
        u8.name -> u8
        i8.name -> i8
        else -> i16
    }

    @Test
    fun checkedFunctionTrustedVersionKeepsOverflowChecks() {
        // @checked 被调方的常量下标满足 trusted 版本化(实参 array(k) 的长度事实)。
        // 版本副本拷贝的是 CheckedArithmetic 重写后的函数体(Versionize 位于其后),
        // 溢出检查与 requires 入口验证随体继承——本测试锁定这一不变量,防止
        // 管线重排或版本化排除逻辑变化时 @checked 的承诺被静默破坏。
        val src = """
            @checked
            fun get3(xs: [i32], v: i32) -> i32 {
                val s = v * 2
                return xs[3] + s
            }
            act main -> i32 {
                val arr = array(8)
                print(get3(arr, 2000000000))
                return 0
            }
        """.trimIndent()
        this runProc src trap "Mul overflow"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0, "trusted 副本应在 JVM 上保持溢出检查")
        assertTrue("Mul overflow" in jvm.merged, "trusted 副本的溢出检查: ${jvm.merged}")
    }

    private fun trapCount(function: lumos.ast.core.CoreFunction): Int {
        var count = 0
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is CoreTrapExpr) count++
                super.walkExpr(expr)
            }
        }.walkBlock(function.body)
        return count
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(4)
}
