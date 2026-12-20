package lumos

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.Color
import lumos.ast.SemaType
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBranch
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreDerefExpr
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreFrame
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIntLit
import lumos.ast.core.CoreMultiBranch
import lumos.ast.core.CoreMutNewExpr
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.ast.core.CoreZeroExpr
import lumos.ast.core.CoreParam
import lumos.ast.core.CoreBinaryExpr
import lumos.ast.core.CoreStringLit
import lumos.ast.LocalSymbol
import lumos.core.passes.MemoryFlow
import lumos.shared.diag.InternalCompilerError
import lumos.shared.diag.Span
import java.math.BigInteger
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
class MemoryFlowTest {

    private val i32 = SemaType.I32
    private val mutI32 = SemaType.Mut(i32, local = false)
    private val span = Span.none

    private fun intLit(v: Long) = CoreIntLit(BigInteger.valueOf(v), null, i32, span)
    private fun name(n: String, ty: SemaType) = CoreNameExpr(n, LocalSymbol(n, ty, BindKind.Var), ty, move = false, span = span)
    private fun deref(n: String, ty: SemaType) = CoreDerefExpr(name(n, ty), ty, span)
    private fun mutNew(v: Long, elemTy: SemaType) = CoreMutNewExpr(intLit(v), SemaType.Mut(elemTy, local = false), span)

    /** act main -> i32 { stmts };零返回。 */
    private fun programOf(vararg stmts: CoreStmt): CoreProgram = CoreProgram(
        decls = emptyList(),
        functions = listOf(
            CoreFunction(
                name = "main",
                color = Color.Act,
                params = emptyList(),
                retType = i32,
                body = CoreBlock(
                    stmts.toList() + CoreExitStmt(
                        target = CoreFrame.Function(0),
                        effect = lumos.ast.core.ExitEffect.Success,
                        value = intLit(0),
                        span = span,
                    ),
                    span,
                ),
                frameId = 0,
            ),
        ),
    )

    /** 验证通过(mut(v) 构造 → 解引用):恒真性质的基础形态。 */
    @Test
    fun constructedBoxDerefPasses() {
        MemoryFlow(programOf(
            CoreBindStmt(BindKind.Var, "m", mutNew(41, i32), span),
            CoreExprStmt(deref("m", mutI32), span),
        )).verify()
    }

    /** 别名转移:m2 = m1 后解引用 m2——事实随别名传递。 */
    @Test
    fun aliasTransferPasses() {
        MemoryFlow(programOf(
            CoreBindStmt(BindKind.Var, "m1", mutNew(41, i32), span),
            CoreBindStmt(BindKind.Var, "m2", name("m1", mutI32), span),
            CoreExprStmt(deref("m2", mutI32), span),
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
                    params = listOf(CoreParam("m", mutI32, BindKind.Val)),
                    retType = i32,
                    body = CoreBlock(
                        listOf(
                            CoreBindStmt(BindKind.Val, "v", deref("m", mutI32), span),
                            CoreExitStmt(
                                target = CoreFrame.Function(1),
                                effect = lumos.ast.core.ExitEffect.Success,
                                value = name("v", i32),
                                span = span,
                            ),
                        ),
                        span,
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
        val cond = CoreNameExpr("k", LocalSymbol("k", i32, BindKind.Val), i32, move = false, span = span)
        MemoryFlow(programOf(
            CoreBindStmt(BindKind.Val, "k", intLit(1), span),
            CoreMultiBranch(
                branches = listOf(
                    CoreBranch(cond, CoreBlock(listOf(CoreBindStmt(BindKind.Var, "m", mutNew(1, i32), span)), span), span),
                ),
                elseBlock = CoreBlock(listOf(CoreBindStmt(BindKind.Var, "m", mutNew(2, i32), span)), span),
                span = span,
            ),
            CoreExprStmt(deref("m", mutI32), span),
        )).verify()
    }

    /** fail-closed:悬空盒名(无任何构造来源)的解引用抛内部错误——语言不变量破坏是编译器 bug 级。 */
    @Test
    fun unconstructedDerefFailsClosed() {
        // 悬空名字:main 里没有 m 的任何绑定(手工构造的非法 Core 形态;
        // 源码层面 Check 的 mut 绑定恒初始化使该形态不可达)
        val program = programOf(
            CoreExprStmt(deref("m", mutI32), span),
        )
        val error = runCatching { MemoryFlow(program).verify() }.exceptionOrNull()
        assertTrue(error is InternalCompilerError, "悬空盒名解引用应 fail-closed: $error")
        assertTrue(error.invariant == "mut-box-initialized", "不变量名: ${error.invariant}")
    }

    /** match 的结果槽下降形态:zero 初值 + 分支臂赋值收敛 + 别名链——合法,通过。 */
    @Test
    fun matchResultSlotFormPasses() {
        val cond = CoreNameExpr("k", LocalSymbol("k", i32, BindKind.Val), i32, move = false, span = span)
        MemoryFlow(programOf(
            CoreBindStmt(BindKind.Var, "r", CoreZeroExpr(mutI32, span), span),
            CoreBindStmt(BindKind.Val, "k", intLit(1), span),
            CoreMultiBranch(
                branches = listOf(
                    CoreBranch(cond, CoreBlock(listOf(CoreBindStmt(BindKind.Var, "tmp", mutNew(1, i32), span)), span), span),
                ),
                elseBlock = CoreBlock(listOf(CoreBindStmt(BindKind.Var, "tmp", mutNew(2, i32), span)), span),
                span = span,
            ),
            CoreBindStmt(BindKind.Var, "n", name("r", mutI32), span),
            CoreExprStmt(deref("n", mutI32), span),
        )).verify()
    }

    /** fail-closed:解引用在构造之前的顺序流位置同样拦截。 */
    @Test
    fun derefBeforeConstructionFailsClosed() {
        val program = programOf(
            CoreExprStmt(deref("m", mutI32), span),
            CoreBindStmt(BindKind.Var, "m", mutNew(41, i32), span),
            CoreExprStmt(deref("m", mutI32), span),
        )
        val error = runCatching { MemoryFlow(program).verify() }.exceptionOrNull()
        assertTrue(error is InternalCompilerError, "构造前解引用应 fail-closed: $error")
    }

    /** len 调用与标量算术的形态:非 Mut 解引用不验证(FFI 阶段)。 */
    @Test
    fun nonMutFormsAreOutOfScope() {
        val lenFnTy = SemaType.Fun(listOf(SemaType.Str), i32, Color.Fun)
        val lenCall = CoreCallExpr(
            CoreNameExpr("len", BuiltinSymbol("len", lenFnTy), lenFnTy, move = false, span = span),
            listOf(CoreNameExpr("s", LocalSymbol("s", SemaType.Str, BindKind.Val), SemaType.Str, move = false, span = span)),
            i32,
            span,
        )
        MemoryFlow(programOf(
            CoreBindStmt(BindKind.Val, "s", lumos.ast.core.CoreStringLit("hi", SemaType.Str, span), span),
            CoreBindStmt(BindKind.Val, "n", lenCall, span),
            CoreBindStmt(
                BindKind.Val,
                "r",
                CoreBinaryExpr(BinOp.Add, name("n", i32), intLit(1), i32, span),
                span,
            ),
        )).verify()
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(9)

    private fun assertTestCaseCount(expected: Int) {
        val actual = javaClass.declaredMethods.count { m -> m.annotations.any { it.annotationClass.simpleName == "Test" } }
        assertEquals(expected, actual, "MemoryFlowTest 的 @Test 用例数应为 $expected")
    }
}
