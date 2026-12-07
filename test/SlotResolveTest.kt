package lumos

import lumos.ast.core.*
import lumos.core.passes.CoreWalk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SlotResolve 契约(绑定身份解析):名字 → 槽身份。锁四类形态:
 * 影子绑定分离、lambda 形参/捕获、mark 参数(非运行时值)、发散临时
 * (LowerCatch 丢掉 bind 后的不可达使用点 → 幻影 id)。
 */
class SlotResolveTest : LumosTest() {

    private fun toCore(src: String): CoreProgram = lumos.entry.Compiler().lowerToCore(src)

    private fun binds(body: CoreBlock): List<CoreBindStmt> {
        val out = mutableListOf<CoreBindStmt>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt) out += stmt
                super.walkStmt(stmt)
            }
        }.walkBlock(body)
        return out
    }

    private fun uses(body: CoreBlock, name: String): List<CoreNameExpr> {
        val out = mutableListOf<CoreNameExpr>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr && expr.name == name) out += expr
                super.walkExpr(expr)
            }
        }.walkBlock(body)
        return out
    }

    @Test
    fun shadowedBindsAreDistinctSlots() {
        // 同名影子绑定必须是两个实体:分支内 var s 不影响外层 s——按名字键
        // 的分析正是分不清这一点(块出口恢复补丁的由来)。
        val src = """
            act main -> i32 {
                var s = "ab" + "cd"
                if true { var s = "x" }
                print(s)
                return 0
            }
        """.trimIndent()
        val fn = toCore(src).functions.single { it.name == "main" }
        val sBinds = binds(fn.body).filter { it.name == "s" }
        assertEquals(2, sBinds.size)
        val sorted = sBinds.sortedBy { it.span.line * 1000 + it.span.left }
        val outer = sorted.first()
        val inner = sorted.last()
        assertTrue(outer.slotId != null && inner.slotId != null, "两个绑定都必须有 id")
        assertTrue(outer.slotId!! != inner.slotId!!, "影子绑定不得共享 id")
        // 唯一的读位(print(s))解析到**外层**绑定。
        val use = uses(fn.body, "s").single()
        assertEquals(outer.slotId, use.slotId, "作用域外的使用必须落到外层绑定")
    }

    @Test
    fun lambdaParamsAndCapturesResolveToOwnEntities() {
        val src = """
            act main -> i32 {
                val a = array(1)
                val f = lambda { x: i32 -> x + a[0] }
                print(f(1))
                return 0
            }
        """.trimIndent()
        val fn = toCore(src).functions.single { it.name == "main" }
        val lambda = object : CoreWalk() {
            var found: CoreLambdaExpr? = null
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr && found == null) found = expr
                super.walkExpr(expr)
            }
        }.also { it.walkBlock(fn.body) }.found ?: error("未找到 lambda")
        // 形参一个 id;捕获 a 解析到外层绑定(体内引用同 id)。
        val aBind = binds(fn.body).single { it.name == "a" }
        assertEquals(1, lambda.lambdaParamSlotIds?.size)
        assertEquals(1, lambda.captures.size)
        assertEquals(aBind.slotId, lambda.captures.single().slotId, "捕获解析到外层绑定")
        val bodyX = uses(lambda.body, "x").single()
        val bodyA = uses(lambda.body, "a").single()
        assertEquals(lambda.lambdaParamSlotIds!!.single(), bodyX.slotId, "形参引用落到形参 id")
        assertEquals(aBind.slotId, bodyA.slotId, "体内捕获引用落到外层 id")
    }

    @Test
    fun markParameterUseIsNotAValueName() {
        // mark(能力)参数在运行边界被 Monomorphize 擦除——无运行时槽,
        // 使用点按非值名字处理(slotId = null,而不是硬错)。
        val src = """
            mark Read
            fun ident[T](x: T) -> T { return x }
            act main -> i32 {
                val ignored: Read = ident(Read)
                return 0
            }
        """.trimIndent()
        val program = toCore(src)
        val instance = program.functions.single { it.name == "ident\$M4:Read" }
        val xUse = uses(instance.body, "x").single()
        assertNull(xUse.slotId, "mark 参数使用点不是运行时值名字")
    }

    @Test
    fun divergedTempUseGetsPhantomId() {
        // LowerCatch 把"绑定值是 fail"的 bind 整条换成 fail exit——ANF 临时
        // (__anf$,Never 型)的使用点留在其后(不可达)。解析不得因此硬错,
        // 但也不得与正常 id 命名空间混淆:幻影 id 为负。
        val src = """
            fun f() -> i32 or string {
                return fail "bad"
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val f = toCore(src).functions.single { it.name == "f" }
        val anfUses = uses(f.body, "__anf$0")
        assertTrue(anfUses.isNotEmpty(), "应存在发散临时的残留使用点")
        assertTrue(anfUses.all { (it.slotId ?: 0) < 0 }, "不可达使用点必须拿幻影 id(负数):$anfUses")
    }
}