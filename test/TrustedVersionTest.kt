package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * F3-D 边界可信版本化：调用方长度事实的被调免检查版本——实参是
 * `array(k)` 构造且被调该（数组）参数位的下标全部可证 < k 时，生成
 * `f$trusted` 版本（同 ABI 签名，副本函数体的 Index 节点已由
 * BoundsProve.proveWith 打 boundsProven——下标免检查，内联 GEP）。
 *
 * 与常量版本化（F3-A）并列的第三类上下文敏感 ABI：flat 消解装箱，
 * const 消解传参，trusted 消解**跨函数冗余边界检查**。
 */
class TrustedVersionTest : LumosTest() {

    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    /** A 场景:固定下标 nth(xs[0..3]) + 调用方 array(4)。 */
    private val nthCase = """
        fun nth(xs: [i32]) -> i32 { return xs[0] + xs[1] + xs[2] + xs[3] }
        act main -> i32 {
            var xs = array(4)
            xs[0] = 1 ; xs[1] = 2 ; xs[2] = 3 ; xs[3] = 4
            print(nth(xs))
            return 0
        }
    """

    @Test
    fun trustedVersionSkipsChecks() {
        // 被调固定下标版:rt_array_slot 从 4 降到 0(LLVM 内联后归属 main)。
        val ir = ir(nthCase)
        assertTrue("fn_nth\$trusted" in ir, "应生成 f\$trusted 版本:$ir")
        val main = ir.substringAfter("fn_main").substringBefore("fn_prelude")
        val slots = Regex("@rt_array_slot").findAll(main).count()
        assertEquals(0, slots, "被调副本的固定下标应免检查:$main")
    }

    @Test
    fun trustedVersionBehaves() {
        run(nthCase) expect "10\n"
    }

    @Test
    fun untrustedCallKeepsChecks() {
        // 实参是局部数组变量(非 array(k) 构造)——长度不可证,走原版
        // (保留检查,行为不变)。
        run(
            """
            fun nth(xs: [i32]) -> i32 { return xs[0] + xs[1] + xs[2] + xs[3] }
            fun build(n: i32) -> [i32] {
                var a = array(n)
                a[0] = 10 ; a[1] = 20 ; a[2] = 30 ; a[3] = 40
                return a
            }
            act main -> i32 {
                print(nth(build(4)))
                return 0
            }
            """
        ) expect "100\n"
    }

    @Test
    fun outOfReachIndexBlocksTrusted() {
        // 安全负例:实参 array(2) 而被调访问 xs[5]——下标不可证,不生成
        // trusted(保留运行期检查,trap 戳破)。
        this runProc """
            fun peek(xs: [i32]) -> i32 { return xs[5] }
            act main -> i32 {
                var xs = array(2)
                xs[0] = 1 ; xs[1] = 2
                print(peek(xs))
                return 0
            }
        """ trap "index out of bounds"
    }

    @Test
    fun trustedVersionForLoopIteration() {
        // 归纳形态:被调 while i < len(xs) 自证(UpToLen)——trusted 的
        // 价值在 bound 是常量/固定下标(参数带长度事实后可证)。
        run(
            """
            fun headSum(xs: [i32]) -> i32 { return xs[0] + xs[1] }
            act main -> i32 {
                var xs = array(4)
                xs[0] = 10 ; xs[1] = 20 ; xs[2] = 30 ; xs[3] = 40
                print(headSum(xs))
                return 0
            }
            """
        ) expect "30\n"
    }

    @Test
    fun trustedVersionOffOnSameBehavior() {
        val on = runProgram(nthCase.trimIndent())
        System.setProperty("lang.opt.constver", "false")
        // trusted 决策与常量版本同开关(F3 家族的差分对照位)。
        val off = try {
            runProgram(nthCase.trimIndent())
        } finally {
            System.clearProperty("lang.opt.constver")
        }
        // 注:该开关关整个 Versionize(flat+const+trusted 三家族),
        // 即版本化全关的对照;行为必须一致。
        assertEquals(on, off, "边界可信开关两态的行为必须一致")
    }
}
