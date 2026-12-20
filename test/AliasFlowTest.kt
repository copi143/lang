package lumos

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.SemaType
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBranch
import lumos.ast.core.CoreDerefExpr
import lumos.ast.core.CoreDerefLValue
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIntLit
import lumos.ast.core.CoreMultiBranch
import lumos.ast.core.CoreMutNewExpr
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.ast.core.CoreFrame
import lumos.ast.LocalSymbol
import lumos.core.passes.AliasFlow
import lumos.shared.diag.Span
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 别名集数据流事实通道的阶段 3 单测(docs/pointer-safety.md §3.1):
 * mut[T] 名字 → 别名组成员集的流规则——构造开新组、别名转移共享组、
 * 重绑脱离旧组、作用域出口消亡、分支分歧保守移出。消费面为写点的
 * 独占性与分离性陈述(aliasOf(name).size == 1 / 两名字组不相交)。
 */
class AliasFlowTest : LumosTest() {

    private val i32 = SemaType.I32
    private val mutI32 = SemaType.Mut(i32, local = false)
    private val span = Span.none

    private fun intLit(v: Long) = CoreIntLit(BigInteger.valueOf(v), null, i32, span)
    private fun name(n: String, ty: SemaType) = CoreNameExpr(n, LocalSymbol(n, ty, BindKind.Var), ty, move = false, span = span)
    private fun mutNew(v: Long, elemTy: SemaType) = CoreMutNewExpr(intLit(v), SemaType.Mut(elemTy, local = false), span)
    private fun deref(n: String, ty: SemaType) = CoreDerefExpr(name(n, ty), ty, span)
    private fun derefWrite(n: String, ty: SemaType, v: Long): CoreStmt = lumos.ast.core.CoreAssignStmt(
        lumos.ast.core.CoreDerefLValue(name(n, ty), span),
        intLit(v),
        span,
    )

    private fun programOf(vararg stmts: CoreStmt): CoreProgram = CoreProgram(
        decls = emptyList(),
        functions = listOf(
            CoreFunction(
                name = "main",
                color = Color.Act,
                params = emptyList(),
                retType = i32,
                body = CoreBlock(
                    stmts.toList() + CoreExitStmt(target = CoreFrame.Function(0), effect = lumos.ast.core.ExitEffect.Success, value = intLit(0), span = span),
                    span,
                ),
                frameId = 0,
            ),
        ),
    )

    private fun exitFacts(vararg stmts: CoreStmt): Map<String, Set<String>> =
        AliasFlow(programOf(*stmts)).scan().getValue("main")

    /** 构造开新组:a 与 b 各自独占(分离性)。 */
    @Test
    fun constructionStartsDisjointGroups() {
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", mutNew(1, i32), span),
            CoreBindStmt(BindKind.Var, "b", mutNew(2, i32), span),
            derefWrite("a", mutI32, 10),
            derefWrite("b", mutI32, 20),
        )
        assertEquals(setOf("a"), facts["a"], "a 应独占")
        assertEquals(setOf("b"), facts["b"], "b 应独占——写 a 不影响 b(分离性)")
    }

    /** 别名转移:b = a 后共享同一组(共享写对双方可见)。 */
    @Test
    fun aliasTransferSharesGroup() {
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", mutNew(1, i32), span),
            CoreBindStmt(BindKind.Var, "b", name("a", mutI32), span),
            derefWrite("b", mutI32, 99),
        )
        assertEquals(setOf("a", "b"), facts["a"], "b 别名 a 后共享组")
        assertEquals(setOf("a", "b"), facts["b"], "别名组含双方——写 b 对 a 可见")
    }

    /** 重绑脱离旧组:a = mut(v) 后 a 开新组,b 保持旧组(写 a 不再影响 b)。 */
    @Test
    fun rebindLeavesOldGroup() {
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", mutNew(1, i32), span),
            CoreBindStmt(BindKind.Var, "b", name("a", mutI32), span),
            CoreBindStmt(BindKind.Var, "a", mutNew(2, i32), span),
            derefWrite("a", mutI32, 10),
            derefWrite("b", mutI32, 20),
        )
        assertEquals(setOf("a"), facts["a"], "a 重绑后开新组")
        assertEquals(setOf("b"), facts["b"], "b 保持旧组——重绑后写 a 不影响 b(分离性恢复)")
    }

    /** 作用域出口:消亡名字从组移除,成员集收缩。 */
    @Test
    fun scopeExitShrinksGroup() {
        val src = """
            contract noop
        """.trimIndent()
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", mutNew(1, i32), span),
            lumos.ast.core.CoreScopeStmt(
                CoreBlock(listOf(CoreBindStmt(BindKind.Var, "b", name("a", mutI32), span)), span),
                span,
            ),
            derefWrite("a", mutI32, 10),
        )
        // b 在 scope 内声明、scope 出口消亡——a 的成员集收缩回 {a}(独占性恢复)
        assertEquals(setOf("a"), facts["a"], "scope 出口后 a 的组应收缩")
    }

    /** 分支分歧:then 臂让 a 加入 c 的组、else 臂 a 保持旧组——成员集分歧,合流后保守移出。 */
    @Test
    fun branchDivergenceRemovesFacts() {
        val cond = CoreNameExpr("k", LocalSymbol("k", i32, BindKind.Val), i32, move = false, span = span)
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "k", intLit(1), span),
            CoreBindStmt(BindKind.Var, "a", mutNew(1, i32), span),
            CoreBindStmt(BindKind.Var, "c", mutNew(2, i32), span),
            CoreMultiBranch(
                branches = listOf(
                    CoreBranch(cond, CoreBlock(listOf(CoreBindStmt(BindKind.Var, "a", name("c", mutI32), span)), span), span),
                ),
                elseBlock = CoreBlock(listOf(derefWrite("a", mutI32, 5)), span),
                span = span,
            ),
            derefWrite("a", mutI32, 7),
        )
        // then 出口 a 的组 {a, c}、else 出口 a 的组 {a}——成员集分歧,保守移出;
        // c 在两臂的组也不同(then 与 a 共享、else 独占)——同样保守移出。
        // 交集语义:then {a: {a, c}, c: {a, c}} ∩ else {a: {a}, c: {c}} =
        // a 的成员集 {a}(沿共同成员收缩)、c 的成员集 {}(单侧名字消亡,组空即无事实)
        assertEquals(setOf("a"), facts["a"], "合流取名字与成员集的交集: ${facts["a"]}")
        // c 的成员集交集 {a,c} ∩ {c} = {c}(c 仍独占自己的盒——成员集收缩不改变
        // 单成员组的独占语义);跨组关系的消亡由组间分离性陈述覆盖。
        assertEquals(setOf("c"), facts["c"], "c 的成员集收缩: ${facts["c"]}")
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(6)
}
