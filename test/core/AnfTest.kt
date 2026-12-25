package lumos

import lumos.ast.BinOp
import lumos.ast.core.*
import lumos.core.passes.CoreWalk
import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A-normal form：复合表达式拆成临时绑定，短路和循环条件保持原有求值时机。 */
class AnfTest {
    @Test
    fun nestedCallArgumentsBecomeAtomic() {
        val core = Compiler().lowerToCore(
            """
            fun add(a: i32, b: i32) -> i32 { return a + b }
            fun inc(x: i32) -> i32 { return x + 1 }
            act main -> i32 {
                print(add(inc(1), inc(2)))
                return 0
            }
            """.trimIndent(),
        )

        val addFun = core.functions.single { it.name == "add" }
        val addReturn = assertIs<CoreExitStmt>(addFun.body.stmts.last())
        assertIs<CoreNameExpr>(addReturn.value)
        assertEquals(ExitEffect.Success, addReturn.effect)

        val main = core.functions.single { it.name == "main" }
        val callValues = main.body.stmts.filterIsInstance<CoreBindStmt>().mapNotNull { it.value as? CoreCallExpr }
        val addCall = callValues.single { (it.callee as? CoreNameExpr)?.name == "add" }
        assertTrue(addCall.args.all { it is CoreNameExpr })
        assertTrue(callValues.any { (it.callee as? CoreNameExpr)?.name == "inc" })
    }

    @Test
    fun shortCircuitRightSideStaysConditional() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var a = array(1)
                var i = 0
                while i < len(a) && a[i] == 1 {
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.name == "main" }
        val loop = main.body.stmts.filterIsInstance<CoreWhileStmt>().single()
        val condBlock = assertIs<CoreBlockExpr>(loop.cond)
        val and = condBlock.block.stmts.filterIsInstance<CoreBindStmt>().mapNotNull { it.value as? CoreBinaryExpr }
            .single { it.op == BinOp.BoolAnd }
        assertIs<CoreBlockExpr>(and.right)
    }

    @Test
    fun loopConditionIsNotHoistedOutOfLoop() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var i = 0
                while i < 3 {
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.name == "main" }
        val loop = main.body.stmts.filterIsInstance<CoreWhileStmt>().single()
        assertIs<CoreBlockExpr>(loop.cond)
    }

    // lambda 尾值是 run 块(体内带语句):尾表达式须原子——绑定到体内临时,尾只剩
    // 名字引用。此前原样保留,验证器即拒(core-anf-atomic"lambda 尾表达式 仍是
    // 复合表达式")。
    @Test
    fun lambdaTailThatIsARunBlockBecomesAtomic() {
        val core = Compiler().lowerToCore(
            """
            fun g(x: i32) -> i32 { return x }
            act apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }
            act main -> i32 {
                val k = 1
                val f = lambda { *p: i32 ->
                    val a = g(p)
                    run { a }
                }
                print(apply(f, k))
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.name == "main" }
        var lambda: CoreLambdaExpr? = null
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) lambda = expr
                super.walkExpr(expr)
            }
        }.walkBlock(main.body)
        val f = assertNotNull(lambda)
        // 尾只剩名字引用;run 块本体绑定在体内临时上。
        assertIs<CoreNameExpr>(f.tailExpr)
        assertTrue(f.body.stmts.any { it is CoreBindStmt && it.value is CoreBlockExpr })
    }

    // 臂结果、or 右侧是 mut(v)、#{…} 这类没有专门 ANF 分支的构造:孩子全原子时没有前导
    // 语句,构造本身仍是复合表达式——须包进惰性块(验证器只接受原子/fail/块)。此前原样
    // 透传,验证器即拒(core-anf-atomic "match 臂结果 仍是复合表达式 CoreMutNewExpr")。
    @Test
    fun leafConstructsInLazyPositionsAreDeferred() {
        val core = Compiler().lowerToCore(
            """
            variant Err { bad }
            fun pick(c: bool) -> Map[string, i32] or Err {
                val m = #{"a": 1}
                if c { return m }
                fail bad
            }
            act main -> i32 {
                val k = 'a
                val n: mut[i32] = match k {
                    'a => mut(1)
                    _ => mut(2)
                }
                val m = match k {
                    'a => #{"a": 1}
                    _ => #{"b": 2}
                }
                val r = pick(false) or #{"b": 2}
                n[] = n[] + (m["a"] or 0) + (r["b"] or 0)
                print(n[])
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.name == "main" }
        val muts = mutableListOf<CoreMutNewExpr>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreMutNewExpr) muts += expr
                super.walkExpr(expr)
            }
        }.walkBlock(main.body)
        // 盒构造还在(臂没被当成不可达裁掉)。
        assertTrue(muts.isNotEmpty())
    }
}
