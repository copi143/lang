package lumos

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.SemaType
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreFrame
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreMutNewExpr
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNewExpr
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.ast.LocalSymbol
import lumos.core.passes.EscapeAnalysis
import lumos.shared.diag.Span
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 逃逸分析(档 A 静态证明)的验证:
 * 不逃逸的值 struct 构造点判入 nonEscaping(可免堆对象化),
 * 存盒/返回的构造点判逃逸(保持堆对象)——纯分析不改代码生成。
 */
class EscapeAnalysisTest {
    private val i32 = SemaType.I32
    private val span = Span.none

    private fun name(n: String, ty: SemaType) = CoreNameExpr(n, LocalSymbol(n, ty, BindKind.Val), ty, move = false, span)

    private fun newPoint(s: Span) = CoreNewExpr("P", listOf("x" to CoreFlowTestUtils.intLit(1)), i32, s)

    private fun programWith(stmts: List<CoreStmt>): CoreProgram {
        val fn = CoreFunction(
            name = "main",
            color = Color.Act,
            params = emptyList(),
            retType = i32,
            body = CoreBlock(stmts + CoreExitStmt(CoreFrame.Function(0), lumos.ast.core.ExitEffect.Success, CoreFlowTestUtils.intLit(0), span), span),
            frameId = 0,
        )
        return CoreProgram(decls = emptyList(), functions = listOf(fn))
    }

    @Test
    fun transientNewDoesNotEscape() {
        val s = Span.none
        val prog = programWith(listOf(CoreBindStmt(BindKind.Val, "p", newPoint(s), span)))
        val nonEsc = EscapeAnalysis(prog).analyze()
        assertTrue(s in nonEsc, "临时构造应判不逃逸: $nonEsc")
    }

    @Test
    fun storedInBoxEscapes() {
        val s = Span.none
        val prog = programWith(
            listOf(
                CoreBindStmt(BindKind.Val, "p", newPoint(s), span),
                CoreBindStmt(BindKind.Val, "box", CoreMutNewExpr(name("p", i32), SemaType.Mut(i32, local = false), span), span),
            ),
        )
        val nonEsc = EscapeAnalysis(prog).analyze()
        assertFalse(s in nonEsc, "存入 mut 盒的构造应判逃逸: $nonEsc")
    }

    @Test
    fun returnedEscapes() {
        val s = Span.none
        val fn = CoreFunction(
            name = "make",
            color = Color.Fun,
            params = emptyList(),
            retType = i32,
            body = CoreBlock(
                listOf(
                    CoreBindStmt(BindKind.Val, "p", newPoint(s), span),
                    CoreExitStmt(CoreFrame.Function(1), lumos.ast.core.ExitEffect.Success, name("p", i32), span),
                ),
                span,
            ),
            frameId = 1,
        )
        val prog = CoreProgram(decls = emptyList(), functions = listOf(fn))
        val nonEsc = EscapeAnalysis(prog).analyze()
        assertFalse(s in nonEsc, "返回的构造应判逃逸: $nonEsc")
    }

    @Test
    fun smallObjectGoesStack() {
        // 小对象(单 i32 字段,4 字节)且不逃逸:判入 stackAllocated。
        val s = Span.none
        val prog = programWith(listOf(CoreBindStmt(BindKind.Val, "p", newPoint(s), span)))
        val ea = EscapeAnalysis(prog)
        ea.analyze()
        assertTrue(s in ea.stackAllocated(), "小对象不逃逸应判栈上: " + ea.stackAllocated())
        assertTrue(s !in ea.heapAllocated(), "小对象不应判堆上")
    }

    @Test
    fun escapedGoesHeap() {
        // 存盒(逃逸)的构造:不判栈上(保持堆对象)。
        val s = Span.none
        val prog = programWith(
            listOf(
                CoreBindStmt(BindKind.Val, "p", newPoint(s), span),
                CoreBindStmt(BindKind.Val, "box", CoreMutNewExpr(name("p", i32), SemaType.Mut(i32, local = false), span), span),
            ),
        )
        val ea = EscapeAnalysis(prog)
        ea.analyze()
        assertTrue(s !in ea.stackAllocated(), "逃逸构造不应判栈上: " + ea.stackAllocated())
    }
}
