package lumos

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.LocalSymbol
import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.core.passes.CoreWalk
import lumos.core.passes.SlotResolve
import lumos.shared.diag.Span
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SlotResolve 契约(绑定身份解析):名字 → 槽身份。锁四类形态:
 * 影子绑定分离、lambda 形参/捕获、mark 参数(非运行时值)、发散临时
 * (LowerCatch 裁掉 fail 出口之后的死代码;幻影 id 通道保留为安全网)。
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
                val f = lambda { *x: i32 -> x + a[0] }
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
    fun failExitTruncatesTheRestOfBlock() {
        // LowerCatch 把"绑定值是 fail"的 bind 整条换成 fail exit,并裁掉同块其后
        // 的语句(出口之后不可达)。`return fail e` 的 ANF 临时(__anf$,Never 型)
        // 原先在被撤下的 bind 之后还留着一个使用点,只能靠 SlotResolve 的幻影
        // id 兜底(带声明类型的用户绑定 `val xs: [i32] = fail e` 兜不住,硬错);
        // 现在死代码在 Core 层就不复存在——出口唯一,不残留使用点。
        val src = """
            fun f() -> i32 or string {
                return fail "bad"
            }
            fun g() -> i32 or string {
                val xs: [i32] = fail "bad"
                return len(xs)
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val program = toCore(src)
        val f = program.functions.single { it.name == "f" }
        assertTrue(uses(f.body, "__anf$0").isEmpty(), "fail 出口之后的语句不可达,应被裁掉,不残留发散临时的使用点")
        val g = program.functions.single { it.name == "g" }
        assertTrue(uses(g.body, "xs").isEmpty(), "fail 绑定之后的语句(含对该绑定的引用)应被裁掉")
        for (fn in listOf(f, g)) {
            val exits = mutableListOf<CoreStmt>()
            object : CoreWalk() {
                override fun walkStmt(stmt: CoreStmt) {
                    if (stmt is CoreExitStmt) exits += stmt
                    super.walkStmt(stmt)
                }
            }.walkBlock(fn.body)
            assertEquals(1, exits.size, "${fn.name} 应只有一个出口")
        }
    }

    @Test
    fun paramSymbolUseResolvesToParamSlotDespiteShadowingLocal() {
        // 签名语境(如 @ensures)对形参的引用带 ParamSymbol:函数体内同名局部
        // 影子绑定不得把形参引用吞到局部槽——否则出口检查会读错值(ensures
        // 可能被局部值静默满足/违反)。
        val src = """
            @checked
            @ensures(result >= param)
            fun f(param: i32) -> i32 {
                val param = 0
                return 0
            }
            act main -> i32 { print(f(5)); return 0 }
        """.trimIndent()
        val fn = toCore(src).functions.single { it.name == "f" }
        val paramSlot = fn.params.single().slotId
        assertNotNull(paramSlot)
        val shadowBind = binds(fn.body).single { it.name == "param" }
        assertTrue(shadowBind.slotId != paramSlot, "局部影子绑定不得复用形参槽")
        // ensures 编辑后的条件里对 param 的引用应解析到形参槽(而非影子绑定)。
        val rhsUses = uses(fn.body, "param").filter { it.slotId == paramSlot }
        assertTrue(rhsUses.isNotEmpty(), "ensures 中的 param 引用应解析到形参槽")
    }

    @Test
    fun lambdaCaptureResolvesToShadowingLocalNotParam() {
        // 形参 x 被同名局部 val x 遮蔽后,lambda 捕获必须落到局部绑定,
        // 不能按名字回退到形参槽。
        val src = """
            fun f(x: i32) -> i32 {
                val x = 5
                val g = lambda { -> x }
                return g()
            }
            act main -> i32 { print(f(1)); return 0 }
        """.trimIndent()
        val fn = toCore(src).functions.single { it.name == "f" }
        val paramSlot = fn.params.single().slotId
        val shadowBind = binds(fn.body).single { it.name == "x" }
        val lambda = object : CoreWalk() {
            var found: CoreLambdaExpr? = null
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr && found == null) found = expr
                super.walkExpr(expr)
            }
        }.also { it.walkBlock(fn.body) }.found ?: error("未找到 lambda")
        val capture = lambda.captures.single()
        assertEquals(shadowBind.slotId, capture.slotId, "捕获应解析到同名局部影子绑定")
        assertTrue(capture.slotId != paramSlot, "捕获不得回退到形参槽")
        assertEquals("5\n", runProgram(src))
    }

    @Test
    fun nestedLambdaCaptureResolvesToEnclosingLambdaParam() {
        // 内层 lambda 捕获的 x 是外层 lambda 的形参,不是函数形参或伪造符号。
        val src = """
            fun f(x: i32) -> i32 {
                val g = lambda { *x: i32 -> lambda { -> x } }
                return g(7)()
            }
            act main -> i32 { print(f(1)); return 0 }
        """.trimIndent()
        val fn = toCore(src).functions.single { it.name == "f" }
        val lambdas = mutableListOf<CoreLambdaExpr>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) lambdas += expr
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)
        assertEquals(2, lambdas.size, "应有两个嵌套 lambda")
        val outer = lambdas[0]
        val inner = lambdas[1]
        val outerParam = outer.lambdaParamSlotIds!!.single()
        assertEquals(outerParam, inner.captures.single().slotId, "内层捕获应解析到外层 lambda 形参槽")
        val innerUses = mutableListOf<CoreNameExpr>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr && expr.name == "x") innerUses += expr
                super.walkExpr(expr)
            }
        }.apply {
            walkBlock(inner.body)
            inner.tailExpr?.let(::walkExpr)
        }
        assertEquals(outerParam, innerUses.single().slotId, "内层体内引用应使用同一槽")
        assertEquals("7\n", runProgram(src))
    }

    @Test
    fun unreachableNeverUseStillGetsPhantomId() {
        // 幻影通道本身保留为安全网:绑定已被撤下而使用点仍在的 Core(Never 型
        // 名字无可见绑定),解析不得硬错,也不得与正常 id 命名空间混淆(负数)。
        val use = CoreNameExpr(
            "t",
            LocalSymbol("t", SemaType.Never, BindKind.Val),
            SemaType.Never,
            move = false,
            span = Span.none,
        )
        val fn = CoreFunction(
            name = "f",
            color = Color.Act,
            params = emptyList(),
            retType = null,
            body = CoreBlock(listOf<CoreStmt>(CoreExprStmt(use, Span.none)), Span.none),
            frameId = 0,
        )
        val resolved = SlotResolve(CoreProgram(decls = emptyList(), functions = listOf(fn))).lower()
            .functions.single()
        val id = uses(resolved.body, "t").single().slotId
        assertNotNull(id, "不可达使用点仍要有 id(幻影)")
        assertTrue(id < 0, "幻影 id 为负数:$id")
    }
}
