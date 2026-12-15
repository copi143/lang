package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import lumos.entry.lsp.MatchWalker
import lumos.entry.lsp.applyRuleToText
import lumos.entry.lsp.tryFrontend
import lumos.recast.Action
import lumos.recast.Condition
import lumos.recast.FactStore
import lumos.recast.Pattern
import lumos.recast.Rule
import lumos.recast.SemanticFact
import lumos.recast.FactStatus
import lumos.shared.diag.DiagnosticBag

/** recast 轻量匹配与替换预览的单元测试。 */
class RecastTest {

    private val src = """
        fun rot13(b: i32) -> i32 {
            return b
        }
        act main -> i32 {
            var s = "hello"
            var bs = bytes(s)
            for i in 0..len(bs) {
                bs[i] = rot13(bs[i])
            }
            print(str(bs))
            val n = codepoint('A)
            print(chr(n + 1))
            return 0
        }
    """.trimIndent()

    @Test
    fun matchCallPrint() {
        val rule = Rule.Simple(
            pattern = Pattern.NodeType("call", "print"),
            action = Action.Replace("call log"),
            conditions = emptyList(),
        )
        val bag = DiagnosticBag()
        val outcome = tryFrontend(src, "t.lm", bag, lenient = true)
        val program = assertNotNull(outcome.program)
        val walker = MatchWalker(src, rule, null)
        val hits = walker.run(program)
        assertEquals(2, hits.size)
        for (h in hits) {
            assertEquals(Action.Replace("call log"), h.action)
        }
    }

    @Test
    fun matchActMainWithVisibility() {
        val rule = Rule.Simple(
            pattern = Pattern.NodeType("act", "main"),
            action = null,
            conditions = listOf(Condition.Visibility("pub")),
        )
        val bag = DiagnosticBag()
        val outcome = tryFrontend(src, "t.lm", bag, lenient = true)
        val program = assertNotNull(outcome.program)
        val walker = MatchWalker(src, rule, null)
        val hits = walker.run(program)
        // 当前 visibility 建表只登记类型符号,声明可见性默认 Package,pub 条件不命中
        assertEquals(0, hits.size)
    }

    @Test
    fun matchNamedTypeI32() {
        val rule = Rule.Simple(
            pattern = Pattern.NodeType("type", "i32"),
            action = Action.Delete,
            conditions = emptyList(),
        )
        val bag = DiagnosticBag()
        val outcome = tryFrontend(src, "t.lm", bag, lenient = true)
        val program = assertNotNull(outcome.program)
        val walker = MatchWalker(src, rule, null)
        val hits = walker.run(program)
        // fun rot13(b: i32) -> i32 和 act main -> i32 共有 3 处 i32 命名类型
        assertEquals(3, hits.size)
        for (h in hits) {
            assertEquals(Action.Delete, h.action)
        }
    }

    @Test
    fun matchStringLiteral() {
        val rule = Rule.Simple(
            pattern = Pattern.StringLiteral("\"hello\""),
            action = Action.Replace("\"world\""),
            conditions = emptyList(),
        )
        val bag = DiagnosticBag()
        val outcome = tryFrontend(src, "t.lm", bag, lenient = true)
        val program = assertNotNull(outcome.program)
        val walker = MatchWalker(src, rule, null)
        val hits = walker.run(program)
        // 当前 MatchWalker 未接线 StringLiteral 模式,命中 0
        assertEquals(0, hits.size)
    }

    @Test
    fun factStoreStatusUnknownWhenNotRegistered() {
        FactStore.Default.clear()
        assertEquals(FactStatus.Unknown, FactStore.Default.statusOf("pure", "f"))
    }

    @Test
    fun factStoreRegisterProven() {
        FactStore.Default.clear()
        FactStore.Default.register(SemanticFact("pure", listOf("f"), FactStatus.Proven, "effect_analysis"))
        assertEquals(FactStatus.Proven, FactStore.Default.statusOf("pure", "f"))
        assertTrue(FactStore.Default.isSatisfied("pure", "f"))
    }

    @Test
    fun factStoreHigherPriorityWins() {
        FactStore.Default.clear()
        // 先 assumed，再 proven：保留 proven
        FactStore.Default.register(SemanticFact("terminates", listOf("g"), FactStatus.Assumed, "user_contract"))
        FactStore.Default.register(SemanticFact("terminates", listOf("g"), FactStatus.Proven, "proof"))
        assertEquals(FactStatus.Proven, FactStore.Default.statusOf("terminates", "g"))

        // 新 fact store：先 proven，再 assumed：保留 proven
        val store2 = FactStore()
        store2.register(SemanticFact("acyclic", listOf("d"), FactStatus.Proven, "analysis"))
        store2.register(SemanticFact("acyclic", listOf("d"), FactStatus.Assumed, "user_contract"))
        assertEquals(FactStatus.Proven, store2.statusOf("acyclic", "d"))
    }

    @Test
    fun matchWithFactConditionUnknownBlocks() {
        // where pure(main) 未注册：unknown 阻止匹配
        val rule = Rule.Simple(
            pattern = Pattern.NodeType("fun", "main"),
            action = null,
            conditions = listOf(Condition.FactCondition("pure", listOf("main"))),
        )
        val bag = DiagnosticBag()
        val outcome = tryFrontend(src, "t.lm", bag, lenient = true)
        val program = assertNotNull(outcome.program)
        val walker = MatchWalker(src, rule, null)
        assertEquals(0, walker.run(program).size)

        // 注册 proven 后：命中
        FactStore.Default.register(SemanticFact("pure", listOf("main"), FactStatus.Proven, "user_contract"))
        assertEquals(1, walker.run(program).size)
    }

    @Test
    fun matchStringLiteralPattern() {
        // "hello" 是 src 中的字符串字面量
        val rule = Rule.Simple(
            pattern = Pattern.StringLiteral("hello"),
            action = Action.Replace("world"),
            conditions = emptyList(),
        )
        val bag = DiagnosticBag()
        val outcome = tryFrontend(src, "t.lm", bag, lenient = true)
        val program = assertNotNull(outcome.program)
        val walker = MatchWalker(src, rule, null)
        val hits = walker.run(program)
        assertEquals(1, hits.size)
        assertEquals(Action.Replace("world"), hits.first().action)
    }

    @Test
    fun matchFunDeclWithVisibility() {
        // act main 没有显式可见性，默认 Package
        val rulePub = Rule.Simple(
            pattern = Pattern.NodeType("act", "main"),
            action = null,
            conditions = listOf(Condition.Visibility("pub")),
        )
        val bag = DiagnosticBag()
        val outcome = tryFrontend(src, "t.lm", bag, lenient = true)
        val program = assertNotNull(outcome.program)
        val checker = assertNotNull(outcome.checker)
        val walker = MatchWalker(src, rulePub, checker)
        assertEquals(0, walker.run(program).size)

        // default (Package) 应该命中
        val ruleDefault = Rule.Simple(
            pattern = Pattern.NodeType("act", "main"),
            action = null,
            conditions = listOf(Condition.Visibility("default")),
        )
        val walker2 = MatchWalker(src, ruleDefault, checker)
        assertEquals(1, walker2.run(program).size)
    }

    @Test
    fun applyReplaceProducesExpectedText() {
        // call print -> call log 应该替换掉 print 调用
        val rule = Rule.Simple(
            pattern = Pattern.NodeType("call", "print"),
            action = Action.Replace("call log"),
            conditions = emptyList(),
        )
        val bag = DiagnosticBag()
        val outcome = tryFrontend(src, "t.lm", bag, lenient = true)
        val program = assertNotNull(outcome.program)
        val walker = MatchWalker(src, rule, null)
        val hits = walker.run(program)
        assertEquals(2, hits.size)

        val newText = lumos.entry.lsp.applyRuleToText(src, rule, hits)
        // 两个 print 调用都应该被替换
        assertTrue(newText.contains("call log(str(bs))"), newText)
        assertTrue(newText.contains("call log(chr(n + 1))"), newText)
        assertFalse(newText.contains("print("), newText)
    }
}
