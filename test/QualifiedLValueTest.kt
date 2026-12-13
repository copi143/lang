package lumos

import lumos.standard.ast.DerefLValue
import lumos.standard.ast.FieldExpr
import lumos.standard.ast.NameExpr
import lumos.standard.ast.AssignStmt
import lumos.standard.parse.Parse
import lumos.shared.diag.DiagnosticBag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** lvalue 复用 qualifiedName 后的点分路径与根路径边界。 */
class QualifiedLValueTest : LumosTest() {
    @Test
    fun qualifiedTargetsKeepFieldAndDerefSemantics() = this run """
    struct Inner { x: i32 }
    struct Outer { inner: Inner }
    act main -> i32 {
        var o = Outer#{ inner: Inner#{ x: 1 } }
        o.inner.x = 7
        print(o.inner.x)
        o.inner.x += 2
        print(o.inner.x)
        return 0
    }
    """ expect "7\n9\n"

    @Test
    fun derefTargetRebuildsQualifiedReceiver() {
        val program = Parse.parse("fun f() { a.b[] = 1 }", "test.lm", DiagnosticBag())
        val fn = program.decls.filterIsInstance<lumos.ast.FunDecl>().single()
        val assign = fn.body.stmts.filterIsInstance<AssignStmt>().single()
        val deref = assertIs<DerefLValue>(assign.target)
        val field = assertIs<FieldExpr>(deref.expr)
        assertEquals("b", field.field)
        assertIs<NameExpr>(field.receiver)
    }

    @Test
    fun rootPrefixedTargetsAreRejectedExplicitly() {
        this run "act main -> i32 { ::x = 1; return 0 }" compile "赋值目标不支持 %% 或 :: 根路径"
        this run "act main -> i32 { %%x = 1; return 0 }" compile "赋值目标不支持 %% 或 :: 根路径"
    }
}
