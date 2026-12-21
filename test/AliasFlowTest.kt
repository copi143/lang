package lumos

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.SemaType
import lumos.ast.core.CoreAssignStmt
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBranch
import lumos.ast.core.CoreDerefLValue
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIntLit
import lumos.ast.core.CoreMultiBranch
import lumos.ast.core.CoreMutNewExpr
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNameLValue
import lumos.ast.core.CoreParam
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.ast.core.CoreFrame
import lumos.ast.LocalSymbol
import lumos.core.passes.AliasFlow
import lumos.shared.diag.Span
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
    private fun derefWrite(n: String, ty: SemaType, v: Long): CoreStmt = CoreAssignStmt(
        CoreDerefLValue(name(n, ty), span),
        intLit(v),
        span,
    )

    private fun rebind(n: String, value: lumos.ast.core.CoreExpr): CoreStmt =
        CoreAssignStmt(CoreNameLValue(n, null, span), value, span)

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
            rebind("a", mutNew(2, i32)),
            derefWrite("a", mutI32, 10),
            derefWrite("b", mutI32, 20),
        )
        assertEquals(setOf("a"), facts["a"], "a 重绑后开新组")
        assertEquals(setOf("b"), facts["b"], "b 保持旧组——重绑后写 a 不影响 b(分离性恢复)")
    }

    /** 作用域出口:消亡名字从组移除,成员集收缩。 */
    @Test
    fun scopeExitShrinksGroup() {
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", mutNew(1, i32), span),
            lumos.ast.core.CoreScopeStmt(
                CoreBlock(listOf(CoreBindStmt(BindKind.Var, "b", name("a", mutI32), span)), span),
                span,
            ),
            derefWrite("a", mutI32, 10),
        )
        // b 在 scope 内声明、scope 出口消亡——键与所有成员引用同步移除,
        // a 的成员集收缩回 {a}(独占性恢复)。
        assertEquals(setOf("a"), facts.keys, "scope 出口不得残留局部键")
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
                    CoreBranch(cond, CoreBlock(listOf(rebind("a", name("c", mutI32))), span), span),
                ),
                elseBlock = CoreBlock(listOf(derefWrite("a", mutI32, 5)), span),
                span = span,
            ),
            derefWrite("a", mutI32, 7),
        )
        // then 出口 a/c 同组 {a, c},else 出口二者各自独占。逐成员取交集会
        // 错得 a={a}、c={c},把「可能同组」误证成「必分离」;必须整组失效。
        assertNull(facts["a"], "仅单侧成立的别名关系不得收缩成独占事实")
        assertNull(facts["c"], "c 也不能被误证为与 a 分离")
    }

    /** 重绑到另一组前必须脱离旧组:b 不得继续把已重绑的 a 当成别名。 */
    @Test
    fun rebindDetachesOldGroupBeforeJoiningNewGroup() {
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", mutNew(1, i32), span),
            CoreBindStmt(BindKind.Var, "b", name("a", mutI32), span),
            CoreBindStmt(BindKind.Var, "c", mutNew(2, i32), span),
            rebind("a", name("c", mutI32)),
        )
        assertEquals(setOf("a", "c"), facts["a"])
        assertEquals(setOf("a", "c"), facts["c"])
        assertEquals(setOf("b"), facts["b"], "旧组必须同步移除 a")
    }

    /** mut 参数可携带调用方别名,函数内不得据此宣称参数独占。 */
    @Test
    fun mutParameterDoesNotStartExclusiveGroup() {
        val base = programOf(derefWrite("p", mutI32, 9))
        val fn = base.functions.single().copy(params = listOf(CoreParam("p", mutI32, BindKind.Val)))
        val facts = AliasFlow(base.copy(functions = listOf(fn))).scan().getValue("main")
        assertNull(facts["p"], "调用方别名不可见,参数事实必须保守未知")
    }

    /** 分支局部别名在臂出口先消亡,不应抹掉两侧一致的外层独占事实。 */
    @Test
    fun branchLocalAliasDiesBeforeMeet() {
        val cond = CoreNameExpr("k", LocalSymbol("k", i32, BindKind.Val), i32, move = false, span = span)
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "k", intLit(1), span),
            CoreBindStmt(BindKind.Var, "a", mutNew(1, i32), span),
            CoreMultiBranch(
                branches = listOf(
                    CoreBranch(
                        cond,
                        CoreBlock(listOf(CoreBindStmt(BindKind.Val, "inner", name("a", mutI32), span)), span),
                        span,
                    ),
                ),
                elseBlock = CoreBlock(emptyList(), span),
                span = span,
            ),
        )
        assertEquals(setOf("a"), facts.keys)
        assertEquals(setOf("a"), facts["a"], "inner 消亡后,a 在两臂均为独占")
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(9)
}
