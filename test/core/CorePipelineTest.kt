package lumos

import lumos.ast.BindKind
import lumos.ast.BinOp
import lumos.ast.Color
import lumos.ast.ContractIdentity
import lumos.ast.FunSymbol
import lumos.ast.LocalSymbol
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.core.pipeline.CoreForm
import lumos.core.pipeline.CorePassRunner
import lumos.core.pipeline.CorePassStep
import lumos.core.pipeline.CoreVerifier
import lumos.entry.Compiler
import lumos.shared.diag.InternalCompilerError
import lumos.shared.diag.Span
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Core 层内形态契约与逐 pass 验证器。 */
class CorePipelineTest {
    @Test
    fun runnerRejectsInvalidPassOutput() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                return 0
            }
            """.trimIndent(),
        )
        val main = core.functions.single { it.name == "main" }
        val invalidFor = CoreForStmt(
            name = "i",
            start = CoreIntLit(BigInteger.ZERO, "i32", SemaType.I32, main.body.span),
            end = null,
            body = CoreBlock(emptyList(), main.body.span),
            span = main.body.span,
        )
        val invalid = core.copy(
            functions = core.functions.map { fn ->
                if (fn === main) {
                    fn.copy(body = CoreBlock(listOf(invalidFor), fn.body.span))
                } else {
                    fn
                }
            },
        )

        val error = assertFailsWith<InternalCompilerError> {
            CorePassRunner(
                listOf(
                    CorePassStep("BrokenPass", CoreForm.Monomorphic, CoreForm.Monomorphic) { invalid },
                ),
            ).lower(core)
        }

        assertEquals("after BrokenPass", error.stage)
        assertEquals("core-forbidden-feature", error.invariant)
        assertTrue(error.message!!.contains("CoreForStmt"))
    }

    @Test
    fun verifierRejectsNonBooleanBranchCondition() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                val x = if true { 1 } else { 2 }
                print(x)
                return 0
            }
            """.trimIndent(),
        )
        val main = core.functions.single { it.name == "main" }
        val branch = main.body.stmts.filterIsInstance<CoreMultiBranch>().single()
        val badBranch = branch.copy(
            branches = branch.branches.map { arm ->
                arm.copy(
                    cond = CoreIntLit(BigInteger.ONE, "i32", SemaType.I32, arm.cond.span),
                )
            },
        )
        val broken = core.copy(
            functions = core.functions.map { fn ->
                if (fn === main) {
                    fn.copy(
                        body = CoreBlock(
                            fn.body.stmts.map { stmt -> if (stmt === branch) badBranch else stmt },
                            fn.body.span,
                        ),
                    )
                } else {
                    fn
                }
            },
        )

        val error = assertFailsWith<InternalCompilerError> {
            CoreVerifier(broken).verify(CoreForm.Analyzed, "broken branch")
        }

        assertEquals("broken branch", error.stage)
        assertEquals("core-branch-condition-bool", error.invariant)
    }

    @Test
    fun runnerRejectsDiscontinuousPassForms() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                return 0
            }
            """.trimIndent(),
        )

        val error = assertFailsWith<InternalCompilerError> {
            CorePassRunner(
                listOf(
                    CorePassStep("First", CoreForm.Surface, CoreForm.ForLowered) { it },
                    CorePassStep("Second", CoreForm.Anf, CoreForm.MatchLowered) { it },
                ),
            ).lower(core)
        }

        assertEquals("CorePipeline", error.stage)
        assertEquals("core-pass-form-continuity", error.invariant)
    }

    @Test
    fun verifierRejectsEachMissingAnalysisCompletionFlag() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                return 0
            }
            """.trimIndent(),
        )

        listOf(
            "lastUseComplete" to { state: CoreAnalysisState -> state.copy(lastUseComplete = false) },
            "failOrderComplete" to { state: CoreAnalysisState -> state.copy(failOrderComplete = false) },
            "uniqComplete" to { state: CoreAnalysisState -> state.copy(uniqComplete = false) },
        ).forEach { (name, mutate) ->
            val broken = core.copy(
                functions = core.functions.map { fn ->
                    fn.copy(analysisState = mutate(fn.analysisState))
                },
            )

            val error = assertFailsWith<InternalCompilerError> {
                CoreVerifier(broken).verify(CoreForm.Analyzed, "broken $name")
            }

            assertEquals("broken $name", error.stage)
            assertEquals("core-analysis-incomplete", error.invariant)
        }
    }

    @Test
    fun verifierRejectsExtraFailPlanResult() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                return 0
            }
            """.trimIndent(),
        )
        val broken = core.copy(
            functions = core.functions.map { fn ->
                if (fn.name == "main") fn.copy(failPlanViolation = true) else fn
            },
        )

        val error = assertFailsWith<InternalCompilerError> {
            CoreVerifier(broken).verify(CoreForm.Analyzed, "extra fail plan")
        }

        assertEquals("extra fail plan", error.stage)
        assertEquals("core-analysis-result", error.invariant)
    }

    @Test
    fun verifierRejectsExtraUniqueAnalysisResult() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                return 0
            }
            """.trimIndent(),
        )
        val broken = core.copy(
            functions = core.functions.map { fn ->
                if (fn.name == "main") {
                    fn.copy(unique = CoreFnAnalysis(emptySet(), emptySet()))
                } else {
                    fn
                }
            },
        )

        val error = assertFailsWith<InternalCompilerError> {
            CoreVerifier(broken).verify(CoreForm.Analyzed, "extra unique analysis")
        }

        assertEquals("extra unique analysis", error.stage)
        assertEquals("core-analysis-result", error.invariant)
    }

    @Test
    fun verifierRejectsMissingFailPlanResult() {
        val core = Compiler().lowerToCore(
            """
            variant Err {bad}
            fun update(inout xs: [i32]) -> Result[i32, Err] {
                return Result.ok(1)
            }
            act main -> i32 {
                return 0
            }
            """.trimIndent(),
        )
        val broken = core.copy(
            functions = core.functions.map { fn ->
                if (fn.name == "update") fn.copy(failPlanViolation = null) else fn
            },
        )

        val error = assertFailsWith<InternalCompilerError> {
            CoreVerifier(broken).verify(CoreForm.Analyzed, "broken fail plan")
        }

        assertEquals("broken fail plan", error.stage)
        assertEquals("core-analysis-result", error.invariant)
    }

    @Test
    fun verifierRejectsExitFrameOwnedByAnotherFunction() {
        val owner = CoreFunction(
            name = "owner",
            color = Color.Fun,
            params = emptyList(),
            retType = SemaType.I32,
            body = CoreBlock(emptyList(), Span.none),
            frameId = 1,
        )
        val wrong = CoreFunction(
            name = "wrong",
            color = Color.Fun,
            params = emptyList(),
            retType = SemaType.I32,
            body = CoreBlock(
                listOf(
                    CoreExitStmt(
                        target = CoreFrame.Function(owner.frameId),
                        effect = ExitEffect.Success,
                        value = null,
                        span = Span.none,
                    ),
                ),
                Span.none,
            ),
            frameId = 2,
        )
        val program = CoreProgram(decls = emptyList(), functions = listOf(owner, wrong))

        val error = assertFailsWith<InternalCompilerError> {
            CoreVerifier(program).verify(CoreForm.Monomorphic, "broken frame")
        }

        assertEquals("broken frame", error.stage)
        assertEquals("core-frame-lexical-owner", error.invariant)
    }

    @Test
    fun verifierRejectsCorruptConcreteParamKinds() {
        val target = CoreFunction(
            name = "target",
            color = Color.Fun,
            params = listOf(CoreParam("x", SemaType.I32, BindKind.Val)),
            retType = SemaType.I32,
            body = CoreBlock(emptyList(), Span.none),
            frameId = 1,
        )
        val wrongSymbol = FunSymbol(
            name = "target",
            type = SemaType.Fun(listOf(SemaType.I32), SemaType.I32, Color.Fun),
            color = Color.Fun,
            paramKinds = listOf(BindKind.Var),
        )
        val call = CoreCallExpr(
            callee = CoreNameExpr(
                name = "target",
                symbol = wrongSymbol,
                type = SemaType.Unit,
                move = false,
                span = Span.none,
            ),
            args = listOf(CoreIntLit(BigInteger.ONE, "i32", SemaType.I32, Span.none)),
            type = SemaType.I32,
            span = Span.none,
        )
        val caller = CoreFunction(
            name = "caller",
            color = Color.Fun,
            params = emptyList(),
            retType = SemaType.I32,
            body = CoreBlock(listOf(CoreExprStmt(call, Span.none)), Span.none),
            frameId = 2,
        )
        val program = CoreProgram(decls = emptyList(), functions = listOf(target, caller))

        val error = assertFailsWith<InternalCompilerError> {
            CoreVerifier(program).verify(CoreForm.Monomorphic, "broken signature")
        }

        assertEquals("broken signature", error.stage)
        assertEquals("core-call-param-kinds", error.invariant)
    }

    @Test
    fun verifierRejectsInconsistentSourceParamProjection() {
        val fn = CoreFunction(
            name = "target",
            color = Color.Fun,
            params = listOf(CoreParam("x", SemaType.I32, BindKind.Val)),
            sourceParams = listOf(CoreParam("x", SemaType.I64, BindKind.Val)),
            retType = SemaType.I32,
            body = CoreBlock(emptyList(), Span.none),
            frameId = 1,
        )
        val program = CoreProgram(decls = emptyList(), functions = listOf(fn))

        val error = assertFailsWith<InternalCompilerError> {
            CoreVerifier(program).verify(CoreForm.Monomorphic, "broken projection")
        }

        assertEquals("broken projection", error.stage)
        assertEquals("core-call-arg-projection", error.invariant)
    }

    @Test
    fun verifierRejectsResidualDispatchCall() {
        val dispatch = CoreDispatchCall(
            identity = ContractIdentity(listOf("C"), "method", emptyList(), SemaType.I32),
            args = emptyList(),
            type = SemaType.I32,
            span = Span.none,
        )
        val fn = CoreFunction(
            name = "main",
            color = Color.Fun,
            params = emptyList(),
            retType = SemaType.I32,
            body = CoreBlock(listOf(CoreExprStmt(dispatch, Span.none)), Span.none),
            frameId = 1,
        )
        val program = CoreProgram(decls = emptyList(), functions = listOf(fn))

        val error = assertFailsWith<InternalCompilerError> {
            CoreVerifier(program).verify(CoreForm.Monomorphic, "broken dispatch")
        }

        assertEquals("broken dispatch", error.stage)
        assertEquals("core-monomorphic-dispatch", error.invariant)
    }

    @Test
    fun verifierRejectsCompositeDerefAndLvalueOperandsInAnf() {
        val composite = CoreBinaryExpr(
            op = BinOp.Add,
            left = CoreIntLit(BigInteger.ONE, "i32", SemaType.I32, Span.none),
            right = CoreIntLit(BigInteger.TWO, "i32", SemaType.I32, Span.none),
            type = SemaType.I32,
            span = Span.none,
        )
        val derefProgram = CoreProgram(
            decls = emptyList(),
            functions = listOf(
                CoreFunction(
                    name = "deref",
                    color = Color.Fun,
                    params = emptyList(),
                    retType = SemaType.I32,
                    body = CoreBlock(
                        listOf(CoreExprStmt(CoreDerefExpr(composite, SemaType.I32, Span.none), Span.none)),
                        Span.none,
                    ),
                    frameId = 1,
                ),
            ),
        )
        val indexProgram = CoreProgram(
            decls = emptyList(),
            functions = listOf(
                CoreFunction(
                    name = "index",
                    color = Color.Fun,
                    params = emptyList(),
                    retType = SemaType.I32,
                    body = CoreBlock(
                        listOf(
                            CoreAssignStmt(
                                target = CoreIndexLValue(
                                    receiver = CoreNameLValue(
                                        name = "xs",
                                        symbol = LocalSymbol(
                                            name = "xs",
                                            type = SemaType.Array(SemaType.I32),
                                            kind = BindKind.Val,
                                        ),
                                        span = Span.none,
                                    ),
                                    index = composite,
                                    span = Span.none,
                                ),
                                value = CoreIntLit(BigInteger.ONE, "i32", SemaType.I32, Span.none),
                                span = Span.none,
                            ),
                        ),
                        Span.none,
                    ),
                    frameId = 1,
                ),
            ),
        )
        val derefLValueProgram = CoreProgram(
            decls = emptyList(),
            functions = listOf(
                CoreFunction(
                    name = "deref_lvalue",
                    color = Color.Fun,
                    params = emptyList(),
                    retType = SemaType.I32,
                    body = CoreBlock(
                        listOf(
                            CoreAssignStmt(
                                target = CoreDerefLValue(composite, Span.none),
                                value = CoreIntLit(BigInteger.ONE, "i32", SemaType.I32, Span.none),
                                span = Span.none,
                            ),
                        ),
                        Span.none,
                    ),
                    frameId = 1,
                ),
            ),
        )

        listOf(derefProgram, indexProgram, derefLValueProgram).forEach { program ->
            val error = assertFailsWith<InternalCompilerError> {
                CoreVerifier(program).verify(CoreForm.Anf, "broken anf")
            }
            assertEquals("broken anf", error.stage)
            assertEquals("core-anf-atomic", error.invariant)
        }
    }

    @Test
    fun verifierTracksLoopFramesLexically() {
        // 跨 lambda 的 break/continue 以循环帧为目标:验证器按词法循环栈判定归属。
        val core = Compiler().lowerToCore(
            """
            act apply(f: act() -> unit) -> unit { f() }
            act main -> i32 {
                var i = 0
                while i < 1 {
                    apply { -> break }
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
        )
        val main = core.functions.single { it.name == "main" }
        val loop = main.body.stmts.filterIsInstance<CoreWhileStmt>().single()
        val loopId = requireNotNull(loop.loopId)

        // 循环确实词法包住 lambda 里的跳转:原样通过。
        CoreVerifier(core).verify(CoreForm.Monomorphic, "ok")

        fun withTrailingJump(target: CoreFrame): CoreProgram {
            val jump = CoreExitStmt(target = target, effect = ExitEffect.Break, value = null, span = loop.span)
            val body = CoreBlock(main.body.stmts.dropLast(1) + jump + main.body.stmts.last(), main.body.span)
            return core.copy(functions = core.functions.map { if (it === main) main.copy(body = body) else it })
        }

        fun verify(program: CoreProgram, stage: String): InternalCompilerError = assertFailsWith {
            CorePassRunner(
                listOf(CorePassStep(stage, CoreForm.Monomorphic, CoreForm.Monomorphic) { program }),
            ).lower(core)
        }

        // 同一循环帧、但跳转落在循环之外:词法归属不成立。
        assertEquals("core-frame-lexical-owner", verify(withTrailingJump(CoreFrame.Loop(loopId)), "jump outside loop").invariant)
        // 程序里不存在的循环帧。
        assertEquals("core-resolved-frame", verify(withTrailingJump(CoreFrame.Loop(loopId + 1000)), "unknown loop").invariant)
    }
}
