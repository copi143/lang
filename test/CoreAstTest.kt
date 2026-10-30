package lang

import lang.ast.Block
import lang.ast.Color
import lang.ast.FunDecl
import lang.ast.SemaType
import lang.core.CaptureMode
import lang.core.CoreBindStmt
import lang.core.CoreBlock
import lang.core.CoreCheck
import lang.core.CoreExitStmt
import lang.core.CoreExprStmt
import lang.core.CoreFnAnalysis
import lang.core.CoreFunction
import lang.core.CoreMultiBranch
import lang.core.CoreNameExpr
import lang.core.CoreProgram
import lang.core.CoreScopeStmt
import lang.core.CoreWhileStmt
import lang.core.ExitEffect
import lang.core.FunctionFrame
import lang.core.InlinePolicy
import lang.diag.Span
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CoreAstTest {
    @Test
    fun groupAndWrapAreRemoved() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or string {
                return (n)
            }
            act main -> i32 {
                print((wrap f(1)) or 0)
                return 0
            }
            """.trimIndent(),
        )

        val f = core.functions.single { it.decl.name == "f" }
        val ret = assertIs<CoreExitStmt>(f.body.stmts.last())
        assertIs<CoreNameExpr>(ret.value)
        assertEquals(ExitEffect.Success, ret.effect)

        val main = core.functions.single { it.decl.name == "main" }
        val bindStmts = main.body.stmts.filterIsInstance<CoreBindStmt>()
        assertTrue(bindStmts.none { it.value is lang.core.CoreCatchExpr })

        val scope = main.body.stmts.filterIsInstance<CoreScopeStmt>().single()
        val multi = scope.block.stmts.filterIsInstance<CoreMultiBranch>().single()
        assertTrue(multi.branches.single().cond is lang.core.CoreBinaryExpr)

        val scrut = scope.block.stmts.filterIsInstance<CoreBindStmt>().single()
        assertTrue(scrut.name.startsWith("__catch_s"))
        val left = assertIs<CoreNameExpr>(scrut.value)
        val leftBind = bindStmts.single { it.name == left.name }
        assertIs<lang.core.CoreCallExpr>(leftBind.value)
    }

    @Test
    fun lambdaMetadataSurvivesLowering() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                val n = 7
                val f = { x: i32 -> x + n }
                print(f(1))
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val lambda = findLambda(main.body)
        assertTrue(lambda.inferredFunType != null)
        assertEquals(SemaType.I32, lambda.inferredRetType)
        val capture = lambda.captures.single()
        assertEquals("n", capture.name)
        assertEquals(SemaType.I32, capture.type)
        assertEquals(CaptureMode.Shared, capture.mode)
        assertEquals(InlinePolicy.Normal, lambda.inlinePolicy)
        val exitTarget = assertIs<FunctionFrame>(lambda.exitTarget)
        assertEquals(main.frameId, exitTarget.frameId)
    }

    @Test
    fun declarationsAndFunctionBodiesAreSeparated() {
        val core = Compiler().lowerToCore(
            """
            struct Box { n: i32 }
            fun get(b: Box) -> i32 { return b.n }
            act main -> i32 {
                print(get(Box { n: 3 }))
                return 0
            }
            """.trimIndent(),
        )

        assertTrue(core.decls.none { it is FunDecl })
        assertEquals(listOf("get", "main"), core.functions.map { it.decl.name })
    }

    @Test
    fun coreCheckRejectsUnresolvedNames() {
        val decl = FunDecl(
            color = Color.Fun,
            name = "main",
            params = emptyList(),
            returnType = null,
            body = Block(emptyList(), Span.none),
            span = Span.none,
        )
        val bad = CoreNameExpr("missing", null, SemaType.I32, move = false, span = Span.none)
        val stmt = CoreExprStmt(bad, Span.none)
        val program = CoreProgram(
            decls = emptyList(),
            functions = listOf(
                CoreFunction(
                    decl = decl,
                    body = CoreBlock(listOf(stmt), Span.none),
                    frameId = 0,
                    normal = CoreFnAnalysis(emptySet(), emptySet()),
                ),
            ),
        )

        val error = assertFailsWith<IllegalStateException> { CoreCheck(program).check() }
        assertTrue(error.message!!.contains("missing"))
    }

    @Test
    fun coreLastUseMarksLastLocalUseAsMove() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                val a = array(2)
                val b = a
                print(b[0])
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val b = findBind(main.body, "b")
        val moved = assertIs<CoreNameExpr>(b.value)
        assertEquals("a", moved.name)
        assertTrue(moved.move)
    }

    @Test
    fun coreLastUseDoesNotMarkMovesInsideLoops() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var i = 0
                while (i < 2) {
                    val a = array(1)
                    val b = a
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val loop = main.body.stmts.filterIsInstance<CoreWhileStmt>().single()
        val b = findBind(loop.body, "b")
        val moved = assertIs<CoreNameExpr>(b.value)
        assertEquals("a", moved.name)
        assertFalse(moved.move)
    }

    private fun findBind(block: CoreBlock, name: String): CoreBindStmt =
        block.stmts.filterIsInstance<CoreBindStmt>().single { it.name == name }

    private fun findLambda(block: CoreBlock): lang.core.CoreLambdaExpr {
        for (stmt in block.stmts) {
            when (stmt) {
                is lang.core.CoreBindStmt -> {
                    val value = stmt.value
                    if (value is lang.core.CoreLambdaExpr) return value
                }

                else -> Unit
            }
        }
        error("lambda not found")
    }
}
