package lumos

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.SemaType
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreDerefExpr
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreFrame
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIntLit
import lumos.ast.core.CoreMutNewExpr
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.ast.LocalSymbol
import lumos.shared.diag.Span
import java.math.BigInteger

/** 盒初始化/别名集数据流单测共享的 Core 结构构造工具。 */
internal object CoreFlowTestUtils {
    val i32 = SemaType.I32
    val mutI32 = SemaType.Mut(i32, local = false)
    val span = Span.none

    fun intLit(v: Long) = CoreIntLit(BigInteger.valueOf(v), null, i32, span)
    fun name(n: String, ty: SemaType) = CoreNameExpr(n, LocalSymbol(n, ty, BindKind.Var), ty, move = false, span = span)
    fun deref(n: String, ty: SemaType) = CoreDerefExpr(name(n, ty), ty, span)
    fun mutNew(v: Long, elemTy: SemaType) = CoreMutNewExpr(intLit(v), SemaType.Mut(elemTy, local = false), span)

    /** act main -> i32 { stmts };零返回。 */
    fun programOf(vararg stmts: CoreStmt): CoreProgram = CoreProgram(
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
}
