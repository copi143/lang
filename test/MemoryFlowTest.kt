package lumos

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.Color
import lumos.ast.SemaType
import lumos.ast.core.CoreAssignStmt
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBranch
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreFrame
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreMultiBranch
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNameLValue
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.ast.core.CoreZeroExpr
import lumos.ast.core.CoreParam
import lumos.ast.core.CoreBinaryExpr
import lumos.ast.core.CoreStringLit
import lumos.ast.LocalSymbol
import lumos.core.passes.MemoryFlow
import lumos.shared.diag.InternalCompilerError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 盒初始化数据流验证的阶段 1 单测(docs/pointer-safety.md §3.1):
 * MemoryFlow 对手工构造的 Core 形态的判定行为——
 *  - 合法形态(mut(v) 构造 → 解引用;别名转移 → 解引用;mut 参数 → 解引用)通过;
 *  - 违反形态(无构造的解引用)fail-closed 抛内部错误;
 *  - 控制流形态(分支内构造合流后解引用)通过。
 * 管线默认不挂载(match 的结果槽下降形态尚需专门识别),本单测锁定基建行为。
 */
class MemoryFlowTest : LumosTest() {

    /** 验证通过(mut(v) 构造 → 解引用):恒真性质的基础形态。 */
    @Test
    fun constructedBoxDerefPasses() {
        MemoryFlow(CoreFlowTestUtils.programOf(
            CoreBindStmt(BindKind.Var, "m", CoreFlowTestUtils.mutNew(41, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreExprStmt(CoreFlowTestUtils.deref("m", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
        )).verify()
    }

    /** 别名转移:m2 = m1 后解引用 m2——事实随别名传递。 */
    @Test
    fun aliasTransferPasses() {
        MemoryFlow(CoreFlowTestUtils.programOf(
            CoreBindStmt(BindKind.Var, "m1", CoreFlowTestUtils.mutNew(41, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "m2", CoreFlowTestUtils.name("m1", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
            CoreExprStmt(CoreFlowTestUtils.deref("m2", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
        )).verify()
    }

    /** mut[T] 参数恒已初始化(调用方传入):参数解引用通过。 */
    @Test
    fun mutParameterPasses() {
        val program = CoreProgram(
            decls = emptyList(),
            functions = listOf(
                CoreFunction(
                    name = "read",
                    color = Color.Fun,
                    params = listOf(CoreParam("m", CoreFlowTestUtils.mutI32, BindKind.Val)),
                    retType = CoreFlowTestUtils.i32,
                    body = CoreBlock(
                        listOf(
                            CoreBindStmt(BindKind.Val, "v", CoreFlowTestUtils.deref("m", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
                            CoreExitStmt(
                                target = CoreFrame.Function(1),
                                effect = lumos.ast.core.ExitEffect.Success,
                                value = CoreFlowTestUtils.name("v", CoreFlowTestUtils.i32),
                                span = CoreFlowTestUtils.span,
                            ),
                        ),
                        CoreFlowTestUtils.span,
                    ),
                    frameId = 1,
                ),
            ),
        )
        MemoryFlow(program).verify()
    }

    /** 分支内构造合流:两个臂都构造,合流后解引用通过。 */
    @Test
    fun branchConvergencePasses() {
        val cond = CoreNameExpr("k", LocalSymbol("k", CoreFlowTestUtils.i32, BindKind.Val), CoreFlowTestUtils.i32, move = false, span = CoreFlowTestUtils.span)
        val mTarget = CoreNameLValue("m", null, CoreFlowTestUtils.span)
        MemoryFlow(CoreFlowTestUtils.programOf(
            CoreBindStmt(BindKind.Val, "k", CoreFlowTestUtils.intLit(1), CoreFlowTestUtils.span),
            // 外层 m 初始未初始化(未知来源),两分支都把它重绑成新盒后合流。
            CoreBindStmt(BindKind.Var, "m", CoreFlowTestUtils.name("missing", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
            CoreMultiBranch(
                branches = listOf(
                    CoreBranch(cond, CoreBlock(listOf(CoreAssignStmt(mTarget, CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span)), CoreFlowTestUtils.span), CoreFlowTestUtils.span),
                ),
                elseBlock = CoreBlock(listOf(CoreAssignStmt(mTarget, CoreFlowTestUtils.mutNew(2, CoreFlowTestUtils.i32), CoreFlowTestUtils.span)), CoreFlowTestUtils.span),
                span = CoreFlowTestUtils.span,
            ),
            CoreExprStmt(CoreFlowTestUtils.deref("m", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
        )).verify()
    }

    @Test
    fun branchLocalBindingDoesNotLeak() {
        // 分支块内新声明的局部盒在出口消亡,不能泄漏成外层已初始化事实。
        val cond = CoreNameExpr("k", LocalSymbol("k", CoreFlowTestUtils.i32, BindKind.Val), CoreFlowTestUtils.i32, move = false, span = CoreFlowTestUtils.span)
        val program = CoreFlowTestUtils.programOf(
            CoreBindStmt(BindKind.Val, "k", CoreFlowTestUtils.intLit(1), CoreFlowTestUtils.span),
            CoreMultiBranch(
                branches = listOf(
                    CoreBranch(cond, CoreBlock(listOf(CoreBindStmt(BindKind.Var, "m", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span)), CoreFlowTestUtils.span), CoreFlowTestUtils.span),
                ),
                elseBlock = CoreBlock(listOf(CoreBindStmt(BindKind.Var, "m", CoreFlowTestUtils.mutNew(2, CoreFlowTestUtils.i32), CoreFlowTestUtils.span)), CoreFlowTestUtils.span),
                span = CoreFlowTestUtils.span,
            ),
            CoreExprStmt(CoreFlowTestUtils.deref("m", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
        )
        val error = runCatching { MemoryFlow(program).verify() }.exceptionOrNull()
        assertTrue(error is InternalCompilerError, "分支局部绑定不得泄漏到分支外: $error")
    }

    /** fail-closed:悬空盒名(无任何构造来源)的解引用抛内部错误——语言不变量破坏是编译器 bug 级。 */
    @Test
    fun unconstructedDerefFailsClosed() {
        // 悬空名字:main 里没有 m 的任何绑定(手工构造的非法 Core 形态;
        // 源码层面 Check 的 mut 绑定恒初始化使该形态不可达)
        val program = CoreFlowTestUtils.programOf(
            CoreExprStmt(CoreFlowTestUtils.deref("m", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
        )
        val error = runCatching { MemoryFlow(program).verify() }.exceptionOrNull()
        assertTrue(error is InternalCompilerError, "悬空盒名解引用应 fail-closed: $error")
        assertTrue(error.invariant == "mut-box-initialized", "不变量名: ${error.invariant}")
    }

    /** match 的结果槽下降形态:zero 初值 + 分支臂赋值收敛 + 别名链——合法,通过。 */
    @Test
    fun matchResultSlotFormPasses() {
        val cond = CoreNameExpr("k", LocalSymbol("k", CoreFlowTestUtils.i32, BindKind.Val), CoreFlowTestUtils.i32, move = false, span = CoreFlowTestUtils.span)
        MemoryFlow(CoreFlowTestUtils.programOf(
            CoreBindStmt(BindKind.Var, "r", CoreZeroExpr(CoreFlowTestUtils.mutI32, CoreFlowTestUtils.span), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Val, "k", CoreFlowTestUtils.intLit(1), CoreFlowTestUtils.span),
            CoreMultiBranch(
                branches = listOf(
                    CoreBranch(cond, CoreBlock(listOf(CoreBindStmt(BindKind.Var, "tmp", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span)), CoreFlowTestUtils.span), CoreFlowTestUtils.span),
                ),
                elseBlock = CoreBlock(listOf(CoreBindStmt(BindKind.Var, "tmp", CoreFlowTestUtils.mutNew(2, CoreFlowTestUtils.i32), CoreFlowTestUtils.span)), CoreFlowTestUtils.span),
                span = CoreFlowTestUtils.span,
            ),
            CoreBindStmt(BindKind.Var, "n", CoreFlowTestUtils.name("r", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
            CoreExprStmt(CoreFlowTestUtils.deref("n", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
        )).verify()
    }

    /** fail-closed:解引用在构造之前的顺序流位置同样拦截。 */
    @Test
    fun derefBeforeConstructionFailsClosed() {
        val program = CoreFlowTestUtils.programOf(
            CoreExprStmt(CoreFlowTestUtils.deref("m", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "m", CoreFlowTestUtils.mutNew(41, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreExprStmt(CoreFlowTestUtils.deref("m", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
        )
        val error = runCatching { MemoryFlow(program).verify() }.exceptionOrNull()
        assertTrue(error is InternalCompilerError, "构造前解引用应 fail-closed: $error")
    }

    /** len 调用与标量算术的形态:非 Mut 解引用不验证(FFI 阶段)。 */
    @Test
    fun nonMutFormsAreOutOfScope() {
        val lenFnTy = SemaType.Fun(listOf(SemaType.Str), CoreFlowTestUtils.i32, Color.Fun)
        val lenCall = CoreCallExpr(
            CoreNameExpr("len", BuiltinSymbol("len", lenFnTy), lenFnTy, move = false, span = CoreFlowTestUtils.span),
            listOf(CoreNameExpr("s", LocalSymbol("s", SemaType.Str, BindKind.Val), SemaType.Str, move = false, span = CoreFlowTestUtils.span)),
            CoreFlowTestUtils.i32,
            CoreFlowTestUtils.span,
        )
        MemoryFlow(CoreFlowTestUtils.programOf(
            CoreBindStmt(BindKind.Val, "s", lumos.ast.core.CoreStringLit("hi", SemaType.Str, CoreFlowTestUtils.span), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Val, "n", lenCall, CoreFlowTestUtils.span),
            CoreBindStmt(
                BindKind.Val,
                "r",
                CoreBinaryExpr(BinOp.Add, CoreFlowTestUtils.name("n", CoreFlowTestUtils.i32), CoreFlowTestUtils.intLit(1), CoreFlowTestUtils.i32, CoreFlowTestUtils.span),
                CoreFlowTestUtils.span,
            ),
        )).verify()
    }

    @Test
    fun shadowedLocalAndBreakPreserveOuterBoxFacts() {
        // 分支/run 块内同名影子绑定、以及含 break 的循环都不得抹掉外层已初始化
        // 盒事实(否则正常解引用被误报 MemoryFlow/mut-box-initialized ICE)。
        val src = """
            act main -> i32 {
                val a = mut(1)
                val c = true
                if c {
                    val a = 5
                    print(a)
                }
                run {
                    val a = 7
                    print(a)
                }
                print(a[])
                val box = mut(2)
                var i = 0
                while i < 2 { break }
                print(box[])
                return 0
            }
        """.trimIndent()
        assertEquals("5\n7\n1\n2\n", runProgram(src))
    }

    @Test
    fun loopRebindAndNestedShadowPreserveFacts() {
        // 循环体内重绑盒变量后,循环出口仍应视为已初始化;循环体内层同名
        // 影子绑定不得抹掉外层盒事实。
        val rebindSrc = """
            act main -> i32 {
                var a = mut(1)
                var i = 0
                while i < 2 {
                    a = mut(2)
                    i = i + 1
                }
                print(a[])
                return 0
            }
        """.trimIndent()
        assertEquals("2\n", runProgram(rebindSrc))
        val shadowSrc = """
            act main -> i32 {
                val a = mut(1)
                var i = 0
                while i < 2 {
                    if i == 0 {
                        val a = 5
                        print(a)
                    }
                    i = i + 1
                }
                print(a[])
                return 0
            }
        """.trimIndent()
        assertEquals("5\n1\n", runProgram(shadowSrc))
    }

    @Test
    fun lambdaMutParamIsInitialized() {
        // lambda 的 mut 形参按语言不变量恒已初始化,不能因未登记事实而 fail-closed。
        val src = """
            act main -> i32 {
                val f = lambda { *x: mut[i32] -> x[] }
                val a = mut(5)
                print(f(a))
                return 0
            }
        """.trimIndent()
        assertEquals("5\n", runProgram(src))
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(13)
}
