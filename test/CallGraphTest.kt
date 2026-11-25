package lumos

import lumos.ast.core.ArgForm
import lumos.ast.core.ParamUseForm
import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 调用事实分析（F2）的快照：调用点的实参形态与参数使用归类。
 * 纯分析层——本测试锁定分析器输出，为 F3 版本化提供数据源契约。
 */
class CallGraphTest {
    private fun facts(src: String) =
        Compiler().lowerToCore(src.trimIndent(), "test.lm").callFacts
            ?: error("CallGraph pass 未产出调用事实")

    @Test
    fun argFormsAndParamUsesClassified() {
        val f = facts(
            """
            struct Point { x: i32, y: i32 }
            fun getx(p: Point) -> i32 { return p.x }
            fun store(p: Point) -> Point { return Point#{ x: p.x, y: p.y } }
            act drop(p: Point) -> Unit { }
            act main -> i32 {
                val a = Point#{ x: 1, y: 2 }
                print(getx(a))
                print(getx(Point#{ x: 3, y: 4 }))
                print(store(a).y)
                drop(a)
                return 0
            }
            """
        )

        // 调用点:main → getx(a) [OBJ:a 传给 getx/store/drop 三处,多逃逸不栈化]、
        // getx(构造) [STACKED:单逃逸装箱位]、store(a) [OBJ]、drop(a) [OBJ]。
        val getxCalls = f.callSites.filter { it.callee == "getx" }
        assertEquals(2, getxCalls.size)
        assertEquals(listOf(ArgForm.OBJ), getxCalls[0].args)
        assertEquals(listOf(ArgForm.STACKED), getxCalls[1].args)

        // 参数使用归类。
        assertEquals(setOf(ParamUseForm.FIELD_READ), f.paramUses.getValue("getx")[0].forms)
        // store 的 p:构造的字段读位(FIELD_READ)+整参转发不存在——
        // Point#{x: p.x} 的 p.x 是字段读,不是 STORED(p 本身没被存)。
        assertEquals(setOf(ParamUseForm.FIELD_READ), f.paramUses.getValue("store")[0].forms)
        // drop 的 p:无使用(bind 后丢弃)——anf 后 bind(p 借用)+ExprStmt 丢弃。
        assertEquals(setOf(ParamUseForm.DROPPED), f.paramUses.getValue("drop")[0].forms)
    }

    @Test
    fun constArgsAndForwardedParams() {
        val f = facts(
            """
            fun add(a: i32, b: i32) -> i32 { return a + b }
            fun call() -> i32 { return add(1, 2) }
            act main -> i32 { return call() }
            """
        )
        // 常量实参。
        val addCall = f.callSites.single { it.callee == "add" }
        assertEquals(listOf(ArgForm.CONST, ArgForm.CONST), addCall.args)
        // a/b 的使用是算术运算(OTHER)。
        assertEquals(setOf(ParamUseForm.OTHER), f.paramUses.getValue("add")[0].forms)
    }

    @Test
    fun storedParamDetected() {
        val f = facts(
            """
            struct Box { p: Point }
            struct Point { x: i32, y: i32 }
            fun make(p: Point) -> Box { return Box#{ p: p } }
            act main -> i32 { return 0 }
            """
        )
        // p 存进 Box 的字段位——STORED(不可拆,obj 语义)。
        assertEquals(setOf(ParamUseForm.STORED), f.paramUses.getValue("make")[0].forms)
    }
}
