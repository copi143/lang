package lumos

import lumos.ast.Color
import lumos.ast.FunDecl
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.core.passes.CoreWalk
import lumos.standard.ast.Block
import lumos.core.pipeline.CoreVerifier
import lumos.core.pipeline.CoreForm
import lumos.entry.Compiler
import lumos.shared.diag.Span
import kotlin.test.*

class CoreAstTest {
    @Test
    fun groupAndWrapAreRemoved() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or string {
                return (n)
            }
            act main -> i32 {
                print((f(1) as Result) or 0)
                return 0
            }
            """.trimIndent(),
        )

        val f = core.functions.single { it.name == "f" }
        val ret = assertIs<CoreExitStmt>(f.body.stmts.last())
        assertIs<CoreNameExpr>(ret.value)
        assertEquals(ExitEffect.Success, ret.effect)

        val main = core.functions.single { it.name == "main" }
        val bindStmts = main.body.stmts.filterIsInstance<CoreBindStmt>()
        assertTrue(bindStmts.none { it.value is CoreCatchExpr })

        val scope = main.body.stmts.filterIsInstance<CoreScopeStmt>().single()
        val multi = scope.block.stmts.filterIsInstance<CoreMultiBranch>().single()
        assertTrue(multi.branches.single().cond is CoreBinaryExpr)

        val scrut = scope.block.stmts.filterIsInstance<CoreBindStmt>().single()
        assertTrue(scrut.name.startsWith("__catch_s"))
        val left = assertIs<CoreNameExpr>(scrut.value)
        val leftBind = bindStmts.single { it.name == left.name }
        assertIs<CoreCallExpr>(leftBind.value)
    }

    @Test
    fun lambdaMetadataSurvivesLowering() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                val n = 7
                val f = lambda { *x: i32 -> x + n }
                print(f(1))
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.name == "main" }
        val lambda = findLambda(main.body)
        assertTrue(lambda.inferredFunType != null)
        assertEquals(SemaType.I32, lambda.inferredRetType)
        val capture = lambda.captures.single()
        assertEquals("n", capture.name)
        assertEquals(SemaType.I32, capture.type)
        assertEquals(CaptureMode.Shared, capture.mode)
        assertEquals(InlinePolicy.Normal, lambda.inlinePolicy)
        val exitTarget = assertIs<CoreFrame.Function>(lambda.exitTarget)
        assertEquals(main.frameId, exitTarget.frameId)
    }

    @Test
    fun declarationsAndFunctionBodiesAreSeparated() {
        val core = Compiler().lowerToCore(
            """
            struct Box {n: i32}
            fun get(b: Box) -> i32 { return b.n }
            act main -> i32 {
                print(get(Box#{ n: 3 }))
                return 0
            }
            """.trimIndent(),
        )

        assertTrue(core.decls.none { it is FunDecl })
        assertEquals(
            listOf("get", "main"),
            core.functions.filter { it.name !in lumos.builtin.BuiltinPrelude.coreNames }.map { it.name },
        )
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
                    name = decl.name,
                    color = decl.color,
                    params = decl.params.zip(decl.semaParams ?: emptyList())
                        .map { (p, sema) -> CoreParam(p.name, sema, p.kind) },
                    retType = decl.semaReturnType,
                    body = CoreBlock(listOf(stmt), Span.none),
                    frameId = 0,
                    normal = CoreFnAnalysis(emptySet(), emptySet()),
                ),
            ),
        )

        val error = assertFailsWith<IllegalStateException> { CoreVerifier(program).verify(CoreForm.Analyzed, "CoreCheck") }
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

        val main = core.functions.single { it.name == "main" }
        val b = findBind(main.body, "b")
        val moved = assertIs<CoreNameExpr>(b.value)
        assertEquals("a", moved.name)
        assertTrue(moved.move)
    }

    @Test
    fun coreLastUseMarksPerIterationTempsInsideLoops() {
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

        // 新契约(取代"循环内一律不 move"的过度保守):a 是循环体内
        // 绑定的每迭代临时,唯一使用点即 b = a 且其后无活性——不动点
        // 收敛后该使用点是末次使用,move 成立(接管 retain/release 冗余
        // 对可消)。循环携带值(在循环外绑定、跨迭代存活)仍不 move。
        val main = core.functions.single { it.name == "main" }
        val loop = main.body.stmts.filterIsInstance<CoreWhileStmt>().single()
        val b = findBind(loop.body, "b")
        val moved = assertIs<CoreNameExpr>(b.value)
        assertEquals("a", moved.name)
        assertTrue(moved.move)
    }

    @Test
    fun coreLastUseDoesNotMarkLoopCarriedValues() {
        // 反向对照:n 在循环外绑定、循环内每轮都读——循环携带,活性穿越
        // 回边,move 不得置位(置位即清空槽,下一轮读 null)。
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                val n = array(1)
                var i = 0
                while (i < 2) {
                    print(n[0])
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
        )
        val main = core.functions.single { it.name == "main" }
        val loop = main.body.stmts.filterIsInstance<CoreWhileStmt>().single()
        var moves = 0
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr && expr.move) moves++
                super.walkExpr(expr)
            }
        }.walkBlock(loop.body)
        assertEquals(0, moves, "循环携带值不得 move")
    }

    private fun findBind(block: CoreBlock, name: String): CoreBindStmt =
        block.stmts.filterIsInstance<CoreBindStmt>().single { it.name == name }

    private fun findLambda(block: CoreBlock): CoreLambdaExpr {
        for (stmt in block.stmts) {
            when (stmt) {
                is CoreBindStmt -> {
                    val value = stmt.value
                    if (value is CoreLambdaExpr) return value
                }

                else -> Unit
            }
        }
        error("lambda not found")
    }
}
