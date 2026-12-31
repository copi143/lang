package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * F3-D 边界可信版本化的**流安全**:调用方长度事实必须走控制流合并
 * (分支合流取交集、循环回边不动点、inout 重绑失效),不能是顺序遍历
 * 的快照——否则合流点/回边上"最后遍历到的长度"会误证,生成免检版本,
 * 运行期越界无人拦。
 *
 * 四个形态全部以"误证 → 免检越界"收尾;锁定方式:
 * - IR 断言:不生成 f$trusted(不可证就不给版本);
 * - 行为断言:runProc trap(运行期检查必须拦下);
 * - 差分:优化开/关两态(代码+输出)一致。
 */
class TrustedFlowSafetyTest : LumosTest() {

    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    /** 运行期结果(退出码+输出)——trap 用例的差分载体(runProgram 遇非零退出会抛)。 */
    private fun outcome(src: String): Pair<Int, String> {
        val r = (this runProc src) as LumosTest.Result.Run
        return r.code to r.output
    }

    /** 差分:constver 开关两态的行为必须一致(关态=版本化全关的对照)。 */
    private fun assertDiffSame(src: String) {
        val on = outcome(src)
        System.setProperty("lang.opt.constver", "false")
        val off = try {
            outcome(src)
        } finally {
            System.clearProperty("lang.opt.constver")
        }
        assertEquals(off, on, "优化开关两态行为必须一致:\non=$on\noff=$off")
    }

    /** 被测调:固定下标 xs[3](len>3 才有意义)。 */
    private val nthDecl = "fun nth(xs: [i32]) -> i32 { return xs[0] + xs[3] }"

    // ----- 形态 1b:分支内影子绑定泄漏 -----

    /**
     * 分支体内 `var xs = array(9)` 是**影子绑定**(外层 xs 不受影响,
     * 实测 len 仍是 2)——顺序流把 bind 的转名事实写进同一张表,
     * 分支出口后泄漏成"当前长度 9" → nth 的 xs[3] 误证。实测(旧
     * 编译器):IR 出现 fn_nth$trusted 且运行不 trap 打印垃圾值;
     * 修复后:影子事实不出作用域(出口与入口取交集)。
     */
    private val branchShadowCase = """
        $nthDecl
        act main -> i32 {
            var xs = array(2)
            var c = 1
            if c == 1 { var xs = array(9) }
            print(nth(xs))
            return 0
        }
    """

    @Test
    fun branchShadowHasNoLengthFact() {
        val text = ir(branchShadowCase)
        assertTrue("fn_nth\$trusted" !in text, "分支影子绑定的事实不得泄漏到合流点:$text")
    }

    @Test
    fun branchShadowStillTraps() {
        this runProc branchShadowCase.trimIndent() trap "index out of bounds"
    }

    // ----- 形态 1:分支合流取交集 -----

    /**
     * if/else 两分支各把 xs 重绑成不同长度——合流点没有任何"当前
     * 长度事实"(两路径的值不同)。顺序遍历会保留后遍历分支(else)
     * 的 array(4) → xs[3] 误判可证 → 免检版本 → flag==1 走 then 的
     * array(2) 时越界无人拦。
     */
    private val branchMergeCase = """
        $nthDecl
        act main -> i32 {
            var flag = 1
            var xs = array(2)
            xs[0] = 11 ; xs[1] = 22
            if flag == 1 { xs = array(2) } else { xs = array(4) }
            print(nth(xs))
            return 0
        }
    """

    @Test
    fun branchMergeHasNoLengthFact() {
        val text = ir(branchMergeCase)
        assertTrue("fn_nth\$trusted" !in text, "分支合流点不可证长度,不得生成 trusted:$text")
    }

    @Test
    fun branchMergeStillTraps() {
        this runProc branchMergeCase.trimIndent() trap "index out of bounds"
    }

    @Test
    fun branchMergeDiffSame() {
        assertDiffSame(branchMergeCase.trimIndent())
    }

    // ----- 形态 2:循环回边 -----

    /**
     * 调用点在循环体内、xs 在循环尾重绑成更短数组——第二轮迭代的
     * 长度事实与首轮不同。顺序快照记的是首轮的 array(4) → 第二轮
     * xs[3] 免检越界。循环头必须是 entry 与回边的合流(不动点)。
     */
    private val loopBackEdgeCase = """
        $nthDecl
        act main -> i32 {
            var xs = array(4)
            xs[0] = 1 ; xs[1] = 2 ; xs[2] = 3 ; xs[3] = 4
            var n = 0
            while n < 2 {
                print(nth(xs))
                xs = array(2)
                n = n + 1
            }
            return 0
        }
    """

    @Test
    fun loopBackEdgeHasNoLengthFact() {
        val text = ir(loopBackEdgeCase)
        assertTrue("fn_nth\$trusted" !in text, "循环回边改变长度,不得生成 trusted:$text")
    }

    @Test
    fun loopBackEdgeStillTraps() {
        this runProc loopBackEdgeCase.trimIndent() trap "index out of bounds"
    }

    // ----- 形态 3:inout(var)形参重绑 -----

    /**
     * xs 以 var 位传给 rebind,被调整体重绑成 array(2)——调用方的
     * 长度事实在调用后失效。顺序流只看 bind 位的 array(4) → nth 的
     * xs[3] 免检越界。任何 call 的 inout 实参位都要让该名字的事实
     * 失效(被调可能重绑,不做跨函数分析)。
     */
    private val inoutRebindCase = """
        fun rebind(inout xs: [i32]) { xs = array(2) }
        $nthDecl
        act main -> i32 {
            var xs = array(4)
            xs[0] = 1 ; xs[1] = 2 ; xs[2] = 3 ; xs[3] = 4
            rebind(xs)
            print(nth(xs))
            return 0
        }
    """

    @Test
    fun inoutRebindHasNoLengthFact() {
        val text = ir(inoutRebindCase)
        assertTrue("fn_nth\$trusted" !in text, "inout 调用后长度可能改变,不得生成 trusted:$text")
    }

    @Test
    fun inoutRebindStillTraps() {
        this runProc inoutRebindCase.trimIndent() trap "index out of bounds"
    }

    // ----- 形态 4:循环内分支(回边 × 合流复合) -----

    /**
     * while 体内 if/else 各绑不同长度、调用点在 if 之后——第二轮
     * 走 else 的 array(2)。不动点 + 交集合并都要正确才不误证。
     */
    private val nestedLoopBranchCase = """
        $nthDecl
        act main -> i32 {
            var xs = array(4)
            var n = 0
            while n < 2 {
                if n == 0 { xs = array(4) } else { xs = array(2) }
                xs[0] = 1 ; xs[3] = 4
                print(nth(xs))
                n = n + 1
            }
            return 0
        }
    """

    @Test
    fun nestedLoopBranchHasNoLengthFact() {
        val text = ir(nestedLoopBranchCase)
        assertTrue("fn_nth\$trusted" !in text, "循环内分支合流不可证长度,不得生成 trusted:$text")
    }

    @Test
    fun nestedLoopBranchStillTraps() {
        this runProc nestedLoopBranchCase.trimIndent() trap "index out of bounds"
    }

    // ----- 反向对照:分支合流但两路径同长仍生成 trusted -----

    /** 两分支都把 xs 重绑成 array(4)——交集保留事实 4,收益不被流安全
     *  误伤(两路径长度确实都是 4,免检等价)。注:重绑是新数组(零初始化),
     *  元素赋值须在 if 之后。 */
    private val sameLengthCase = """
        $nthDecl
        act main -> i32 {
            var c = 1
            var xs = array(4)
            if c == 1 { xs = array(4) } else { xs = array(4) }
            xs[0] = 1 ; xs[1] = 2 ; xs[2] = 3 ; xs[3] = 4
            print(nth(xs))
            return 0
        }
    """

    @Test
    fun branchesSameLengthStillTrusted() {
        val text = ir(sameLengthCase)
        assertTrue("fn_nth\$trusted" in text, "两分支同长(交集保留事实)应仍生成 trusted:$text")
        run(sameLengthCase.trimIndent()) expect "5\n"
    }

    // ----- 反向对照:直码(无合流/回边)仍生成 trusted -----

    /** 直码 + array(k) 构造 + 固定下标——收益场景不能被流安全误伤。 */
    @Test
    fun straightLineStillTrusted() {
        val text = ir(
            """
            $nthDecl
            act main -> i32 {
                var xs = array(4)
                xs[0] = 1 ; xs[1] = 2 ; xs[2] = 3 ; xs[3] = 4
                print(nth(xs))
                return 0
            }
            """.trimIndent(),
        )
        assertTrue("fn_nth\$trusted" in text, "直码 + array(4) 应仍生成 trusted:$text")
    }
}
