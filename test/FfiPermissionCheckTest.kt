package lumos

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.core.CoreAssignStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreFrame
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNameLValue
import lumos.ast.core.CoreParam
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.ast.LocalSymbol
import lumos.core.passes.FfiPermissionCheck
import lumos.shared.diag.CompileError
import lumos.shared.diag.Span
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * FfiPermissionCheck pass 的 Mut 数据流单测(阶段 2,手工构造 Core):
 * @notAlias 参数收到两个别名 mut 实参(val b = a,同组)时抛 CompileError——
 * 视图/Ptr 实参走符号同名检查(sema),mut 实参走 AliasFlow 别名组精确判定。
 */
class FfiPermissionCheckTest {
    private val i32 = SemaType.I32
    private val mutI32 = SemaType.Mut(i32, local = false)
    private val span = Span.none

    private fun name(n: String, ty: SemaType) = CoreNameExpr(n, LocalSymbol(n, ty, BindKind.Var), ty, move = false, span)

    /** 带 @notAlias 第一参数的 ffi 函数(手工声明,paramPermissions 编码签名注解)。 */
    private val ffiFn = CoreFunction(
        name = "scan2",
        color = Color.Fun,
        params = listOf(CoreParam("p", mutI32, BindKind.Val), CoreParam("q", mutI32, BindKind.Val)),
        retType = i32,
        body = CoreBlock(
            listOf(CoreExitStmt(CoreFrame.Function(0), lumos.ast.core.ExitEffect.Success, CoreFlowTestUtils.intLit(0), span)),
            span,
        ),
        frameId = 0,
        isFfi = true,
        paramPermissions = listOf(setOf("notAlias"), emptySet()),
    )

    private fun programWith(stmts: List<CoreStmt>): CoreProgram {
        val caller = CoreFunction(
            name = "caller",
            color = Color.Act,
            params = emptyList(),
            retType = i32,
            body = CoreBlock(stmts + CoreExitStmt(CoreFrame.Function(1), lumos.ast.core.ExitEffect.Success, CoreFlowTestUtils.intLit(0), span), span),
            frameId = 1,
        )
        return CoreProgram(decls = emptyList(), functions = listOf(ffiFn, caller))
    }

    private fun callScan2(a: CoreExpr, b: CoreExpr): CoreStmt {
        val funTy = SemaType.Fun(listOf(mutI32, mutI32), i32, Color.Fun)
        val callee = CoreNameExpr("scan2", FunSymbol("scan2", funTy, Color.Fun), funTy, move = false, span)
        return CoreBindStmt(BindKind.Val, "r", CoreCallExpr(callee, listOf(a, b), i32, span), span)
    }

    @Test
    fun distinctMutArgsAccepted() {
        // a 与 b 独立构造,不同组——@notAlias 通过。
        val prog = programWith(
            listOf(
                CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, i32), span),
                CoreBindStmt(BindKind.Var, "b", CoreFlowTestUtils.mutNew(2, i32), span),
                callScan2(name("a", mutI32), name("b", mutI32)),
            ),
        )
        FfiPermissionCheck(prog).lower()
    }

    @Test
    fun callSiteFactsUsedBeforeLaterRebind() {
        // 调用点 b 与 a 同组,调用后 b 重绑到新盒——检查必须使用调用点事实,
        // 不能用函数出口事实漏报。
        val prog = programWith(
            listOf(
                CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, i32), span),
                CoreBindStmt(BindKind.Var, "b", CoreFlowTestUtils.mutNew(2, i32), span),
                CoreAssignStmt(CoreNameLValue("b", null, span), name("a", mutI32), span),
                callScan2(name("a", mutI32), name("b", mutI32)),
                CoreAssignStmt(CoreNameLValue("b", null, span), CoreFlowTestUtils.mutNew(3, i32), span),
            ),
        )
        val e = assertFailsWith<CompileError> { FfiPermissionCheck(prog).lower() }
        assertTrue(
            e.diagnostics.any { "@notAlias 实参 a 与其他指针实参别名(AliasFlow 组重叠)" in it.message },
            "应报调用点 @notAlias 组重叠,实际:${e.diagnostics.map { it.message }}",
        )
    }

    @Test
    fun unknownPointerExpressionRejected() {
        // 非名字指针表达式(非 view/mut 新分配)无法证明不与 @notAlias 实参别名。
        val makeTy = SemaType.Fun(emptyList(), mutI32, Color.Fun)
        val make = CoreCallExpr(
            CoreNameExpr("make", FunSymbol("make", makeTy, Color.Fun), makeTy, move = false, span),
            emptyList(),
            mutI32,
            span,
        )
        val prog = programWith(
            listOf(
                CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, i32), span),
                callScan2(name("a", mutI32), make),
            ),
        )
        val e = assertFailsWith<CompileError> { FfiPermissionCheck(prog).lower() }
        assertTrue(
            e.diagnostics.any { "@notAlias 实参 a 与其他指针实参别名(AliasFlow 组重叠)" in it.message },
            "应报未知指针表达式重叠,实际:${e.diagnostics.map { it.message }}",
        )
    }

    @Test
    fun freshMutNewArgAccepted() {
        // mut(v) 每次求值都是新盒,与已有实参不别名。
        val prog = programWith(
            listOf(
                CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, i32), span),
                callScan2(name("a", mutI32), CoreFlowTestUtils.mutNew(2, i32)),
            ),
        )
        FfiPermissionCheck(prog).lower()
    }

    @Test
    fun aliasedMutArgsRejected() {
        // val b = a:同组(AliasFlow 别名组重叠),@notAlias 实参 a 与其他实参 b 别名。
        val prog = programWith(
            listOf(
                CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, i32), span),
                CoreBindStmt(BindKind.Val, "b", name("a", mutI32), span),
                callScan2(name("a", mutI32), name("b", mutI32)),
            ),
        )
        val e = assertFailsWith<CompileError> { FfiPermissionCheck(prog).lower() }
        assertTrue(
            e.diagnostics.any { "@notAlias 实参 a 与其他指针实参别名(AliasFlow 组重叠)" in it.message },
            "应报 @notAlias 组重叠,实际:${e.diagnostics.map { it.message }}",
        )
    }
}
