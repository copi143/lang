package lang

import lang.ast.BinOp
import lang.ast.SemaType
import lang.core.CoreBinaryExpr
import lang.core.CoreBlock
import lang.core.CoreCatchExpr
import lang.core.CoreExitStmt
import lang.core.CoreFailExpr
import lang.core.CoreIntLit
import lang.core.CoreLambdaExpr
import lang.core.CoreMultiBranch
import lang.core.CoreNameExpr
import lang.core.CoreScopeStmt
import lang.core.CoreStmt
import lang.core.CoreTagExpr
import lang.core.ExitEffect
import lang.core.FunctionFrame
import lang.core.LambdaFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 验证 or / fail 已下降成显式 tag 检查和带目标帧的失败出口。 */
class LowerCatchTest {
    @Test
    fun orLowersToErrTagCheck() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or string {
                if n == 0 { fail "bad" }
                return n
            }
            act main -> i32 {
                print(f(0) or -1)
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val scope = main.body.stmts.filterIsInstance<CoreScopeStmt>().single()
        val multi = scope.block.stmts.filterIsInstance<CoreMultiBranch>().single()
        assertEquals(1, multi.branches.size)
        assertNotNull(multi.elseBlock)

        val cond = assertIs<CoreBinaryExpr>(multi.branches.single().cond)
        assertEquals(BinOp.Eq, cond.op)
        assertIs<CoreTagExpr>(cond.left)
        val errTag = assertIs<CoreIntLit>(cond.right)
        assertEquals(0L, errTag.value)
        assertEquals(SemaType.I32, cond.left.type)
    }

    @Test
    fun bareFailBecomesFailExitWithErrPayload() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or string {
                if n == 0 { fail "bad" }
                return n
            }
            fun g(n: i32) -> i32 or string {
                val x = f(n) or fail
                return x + 1
            }
            act main -> i32 {
                print(g(0) or -1)
                return 0
            }
            """.trimIndent(),
        )

        val g = core.functions.single { it.decl.name == "g" }
        val fail = findFailExits(g.body).single()
        val payload = assertIs<CoreNameExpr>(fail.value)
        val target = assertIs<FunctionFrame>(fail.target)
        assertEquals(g.frameId, target.frameId)
        assertTrue(payload.name.startsWith("__catch_e"))
        assertTrue(g.body.stmts.none { it is CoreExitStmt && it.effect == ExitEffect.Fail })
    }

    @Test
    fun failValueBecomesFailExit() {
        val core = Compiler().lowerToCore(
            """
            fun f() -> i32 or string {
                return fail "bad"
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val f = core.functions.single { it.decl.name == "f" }
        val fails = f.body.stmts.filterIsInstance<CoreExitStmt>().filter { it.effect == ExitEffect.Fail }
        assertEquals(1, fails.size, f.body.stmts.toString())
        assertIs<lang.core.CoreStringLit>(fails.single().value)
    }

    @Test
    fun finalCoreContainsNoCatchOrFailExpression() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or string {
                if n == 0 { fail "bad" }
                return n
            }
            fun g(n: i32) -> i32 or string {
                return f(n) or fail
            }
            act main -> i32 {
                print(f(2) or f(3) or -1)
                print(g(0) or -1)
                return 0
            }
            """.trimIndent(),
        )

        for (funDecl in core.functions) {
            assertTrue(funDecl.body.stmts.none {
                it is lang.core.CoreBindStmt && (it.value is CoreCatchExpr || it.value is CoreFailExpr)
            })
        }
    }

    @Test
    fun symbolicFramesAreRecordedForReturnAndLeave() {
        val core = Compiler().lowerToCore(
            """
            fun f() -> i32 or string { return 1 }
            act main -> i32 {
                val lam = { -> leave 7 }
                print(lam())
                print(f() or 0)
                return 0
            }
            """.trimIndent(),
        )

        val f = core.functions.single { it.decl.name == "f" }
        val returnExit = assertIs<CoreExitStmt>(f.body.stmts.single())
        assertEquals(ExitEffect.Success, returnExit.effect)
        val functionTarget = assertIs<FunctionFrame>(returnExit.target)
        assertEquals(f.frameId, functionTarget.frameId)

        val main = core.functions.single { it.decl.name == "main" }
        val lambda = assertIs<CoreLambdaExpr>(
            main.body.stmts.filterIsInstance<lang.core.CoreBindStmt>()
                .single { it.value is CoreLambdaExpr }.value,
        )
        val left = assertIs<CoreExitStmt>(lambda.body.stmts.single())
        assertEquals(ExitEffect.Success, left.effect)
        val lambdaTarget = assertIs<LambdaFrame>(left.target)
        assertEquals(lambda.frameId, lambdaTarget.frameId)
    }

    private fun findFailExits(block: CoreBlock): List<CoreExitStmt> =
        block.stmts.flatMap(::findFailExits)

    private fun findFailExits(stmt: CoreStmt): List<CoreExitStmt> = when (stmt) {
        is CoreExitStmt -> if (stmt.effect == ExitEffect.Fail) listOf(stmt) else emptyList()
        is CoreScopeStmt -> findFailExits(stmt.block)
        is CoreMultiBranch -> stmt.branches.flatMap { findFailExits(it.block) } +
                (stmt.elseBlock?.let(::findFailExits) ?: emptyList())
        is lang.core.CoreWhileStmt -> findFailExits(stmt.body)
        is lang.core.CoreForStmt -> findFailExits(stmt.body)
        else -> emptyList()
    }
}
