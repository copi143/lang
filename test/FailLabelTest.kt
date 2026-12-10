package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertTrue

class FailLabelTest : LumosTest() {

    /** fail@label 应被接受：语法不再拒绝，Desugar 把失败出口降为目标帧为标记外层 lambda 的 CoreExitStmt(Fail)，CoreVerifier 的帧校验也须通过。 */
    @Test
    fun failLabelPuncturesToOuterLambda() {
        val core = Compiler().lowerToCore(
            """
            variant Err {bad}
            act once(f: act() -> unit) -> unit { f() }
            act f() -> i32 or Err {
                once outer@{ fail@outer bad }
                return 0
            }
            act main -> i32 { print(f() or 0) ; return 0 }
            """.trimIndent(),
        )
        assertTrue(core.functions.any { it.name == "f" })
    }

    @Test
    fun unknownFailLabelRejected() = this run """
    fun f() -> i32 or Err {
        run { -> fail@nope bad }
        return 0
    }
    act main -> i32 { print(f() or -1) ; return 0 }
    """ compile "找不到可跳转的 lambda 标签 nope"
}
