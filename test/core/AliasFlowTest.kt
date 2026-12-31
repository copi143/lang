package lumos

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.core.CoreAssignStmt
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBranch
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreDerefLValue
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreMultiBranch
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNameLValue
import lumos.ast.core.CoreParam
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.ast.LocalSymbol
import lumos.core.passes.AliasFlow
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

    private fun derefWrite(n: String, ty: SemaType, v: Long): CoreStmt = CoreAssignStmt(
        CoreDerefLValue(CoreFlowTestUtils.name(n, ty), CoreFlowTestUtils.span),
        CoreFlowTestUtils.intLit(v),
        CoreFlowTestUtils.span,
    )

    private fun rebind(n: String, value: lumos.ast.core.CoreExpr): CoreStmt =
        CoreAssignStmt(CoreNameLValue(n, null, CoreFlowTestUtils.span), value, CoreFlowTestUtils.span)

    private fun exitFacts(vararg stmts: CoreStmt): Map<String, Set<String>> =
        AliasFlow(CoreFlowTestUtils.programOf(*stmts)).scan().getValue("main")

    /** 构造开新组:a 与 b 各自独占(分离性)。 */
    @Test
    fun constructionStartsDisjointGroups() {
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "b", CoreFlowTestUtils.mutNew(2, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            derefWrite("a", CoreFlowTestUtils.mutI32, 10),
            derefWrite("b", CoreFlowTestUtils.mutI32, 20),
        )
        assertEquals(setOf("a"), facts["a"], "a 应独占")
        assertEquals(setOf("b"), facts["b"], "b 应独占——写 a 不影响 b(分离性)")
    }

    /** 别名转移:b = a 后共享同一组(共享写对双方可见)。 */
    @Test
    fun aliasTransferSharesGroup() {
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "b", CoreFlowTestUtils.name("a", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
            derefWrite("b", CoreFlowTestUtils.mutI32, 99),
        )
        assertEquals(setOf("a", "b"), facts["a"], "b 别名 a 后共享组")
        assertEquals(setOf("a", "b"), facts["b"], "别名组含双方——写 b 对 a 可见")
    }

    /** 重绑脱离旧组:a = mut(v) 后 a 开新组,b 保持旧组(写 a 不再影响 b)。 */
    @Test
    fun rebindLeavesOldGroup() {
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "b", CoreFlowTestUtils.name("a", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
            rebind("a", CoreFlowTestUtils.mutNew(2, CoreFlowTestUtils.i32)),
            derefWrite("a", CoreFlowTestUtils.mutI32, 10),
            derefWrite("b", CoreFlowTestUtils.mutI32, 20),
        )
        assertEquals(setOf("a"), facts["a"], "a 重绑后开新组")
        assertEquals(setOf("b"), facts["b"], "b 保持旧组——重绑后写 a 不影响 b(分离性恢复)")
    }

    /** 作用域出口:消亡名字从组移除,成员集收缩。 */
    @Test
    fun scopeExitShrinksGroup() {
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            lumos.ast.core.CoreScopeStmt(
                CoreBlock(listOf(CoreBindStmt(BindKind.Var, "b", CoreFlowTestUtils.name("a", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span)), CoreFlowTestUtils.span),
                CoreFlowTestUtils.span,
            ),
            derefWrite("a", CoreFlowTestUtils.mutI32, 10),
        )
        // b 在 scope 内声明、scope 出口消亡——键与所有成员引用同步移除,
        // a 的成员集收缩回 {a}(独占性恢复)。
        assertEquals(setOf("a"), facts.keys, "scope 出口不得残留局部键")
        assertEquals(setOf("a"), facts["a"], "scope 出口后 a 的组应收缩")
    }

    /** 分支分歧:then 臂让 a 加入 c 的组、else 臂 a 保持旧组——成员集分歧,合流后保守移出。 */
    @Test
    fun branchDivergenceRemovesFacts() {
        val cond = CoreNameExpr("k", LocalSymbol("k", CoreFlowTestUtils.i32, BindKind.Val), CoreFlowTestUtils.i32, move = false, CoreFlowTestUtils.span)
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "k", CoreFlowTestUtils.intLit(1), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "c", CoreFlowTestUtils.mutNew(2, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreMultiBranch(
                branches = listOf(
                    CoreBranch(cond, CoreBlock(listOf(rebind("a", CoreFlowTestUtils.name("c", CoreFlowTestUtils.mutI32))), CoreFlowTestUtils.span), CoreFlowTestUtils.span),
                ),
                elseBlock = CoreBlock(listOf(derefWrite("a", CoreFlowTestUtils.mutI32, 5)), CoreFlowTestUtils.span),
                span = CoreFlowTestUtils.span,
            ),
            derefWrite("a", CoreFlowTestUtils.mutI32, 7),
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
            CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "b", CoreFlowTestUtils.name("a", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "c", CoreFlowTestUtils.mutNew(2, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            rebind("a", CoreFlowTestUtils.name("c", CoreFlowTestUtils.mutI32)),
        )
        assertEquals(setOf("a", "c"), facts["a"])
        assertEquals(setOf("a", "c"), facts["c"])
        assertEquals(setOf("b"), facts["b"], "旧组必须同步移除 a")
    }

    /** mut 参数可携带调用方别名,函数内不得据此宣称参数独占。 */
    @Test
    fun mutParameterDoesNotStartExclusiveGroup() {
        val base = CoreFlowTestUtils.programOf(derefWrite("p", CoreFlowTestUtils.mutI32, 9))
        val fn = base.functions.single().copy(params = listOf(CoreParam("p", CoreFlowTestUtils.mutI32, BindKind.Val)))
        val facts = AliasFlow(base.copy(functions = listOf(fn))).scan().getValue("main")
        assertNull(facts["p"], "调用方别名不可见,参数事实必须保守未知")
    }

    /** 分支局部别名在臂出口先消亡,不应抹掉两侧一致的外层独占事实。 */
    @Test
    fun branchLocalAliasDiesBeforeMeet() {
        val cond = CoreNameExpr("k", LocalSymbol("k", CoreFlowTestUtils.i32, BindKind.Val), CoreFlowTestUtils.i32, move = false, CoreFlowTestUtils.span)
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "k", CoreFlowTestUtils.intLit(1), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreMultiBranch(
                branches = listOf(
                    CoreBranch(
                        cond,
                        CoreBlock(listOf(CoreBindStmt(BindKind.Val, "inner", CoreFlowTestUtils.name("a", CoreFlowTestUtils.mutI32), CoreFlowTestUtils.span)), CoreFlowTestUtils.span),
                        CoreFlowTestUtils.span,
                    ),
                ),
                elseBlock = CoreBlock(emptyList(), CoreFlowTestUtils.span),
                span = CoreFlowTestUtils.span,
            ),
        )
        assertEquals(setOf("a"), facts.keys)
        assertEquals(setOf("a"), facts["a"], "inner 消亡后,a 在两臂均为独占")
    }

    private fun callStmt(name: String, paramKinds: List<BindKind>, args: List<CoreExpr>, ret: SemaType = CoreFlowTestUtils.i32): CoreStmt {
        val fnTy = SemaType.Fun(args.map { it.type }, ret, Color.Fun)
        val callee = CoreNameExpr(name, FunSymbol(name, fnTy, Color.Fun, paramKinds), fnTy, move = false, span = CoreFlowTestUtils.span)
        return CoreExprStmt(CoreCallExpr(callee, args, ret, CoreFlowTestUtils.span), CoreFlowTestUtils.span)
    }

    @Test
    fun callWritebackInvalidatesAliasFacts() {
        // inout 指针/盒实参写回可能把调用方变量重绑到任意对象(甚至别名到其他
        // 实参),调用后不能继续宣称任何精确别名组。
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "b", CoreFlowTestUtils.mutNew(2, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            callStmt(
                "replace",
                listOf(BindKind.Inout, BindKind.Val),
                listOf(
                    CoreFlowTestUtils.name("a", CoreFlowTestUtils.mutI32),
                    CoreFlowTestUtils.name("b", CoreFlowTestUtils.mutI32),
                ),
            ),
        )
        assertNull(facts["a"], "写回实参 a 的别名关系未知")
        assertNull(facts["b"], "b 可能被写回后的 a 别名,不能继续独占")
    }

    @Test
    fun scalarInoutCallKeepsAliasFacts() {
        // 标量 inout 参数写回不改变指针/盒别名关系,不应误清空事实。
        val facts = exitFacts(
            CoreBindStmt(BindKind.Var, "a", CoreFlowTestUtils.mutNew(1, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "b", CoreFlowTestUtils.mutNew(2, CoreFlowTestUtils.i32), CoreFlowTestUtils.span),
            CoreBindStmt(BindKind.Var, "k", CoreFlowTestUtils.intLit(0), CoreFlowTestUtils.span),
            callStmt("bump", listOf(BindKind.Inout), listOf(CoreFlowTestUtils.name("k", CoreFlowTestUtils.i32))),
        )
        assertEquals(setOf("a"), facts["a"])
        assertEquals(setOf("b"), facts["b"])
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(11)
}
