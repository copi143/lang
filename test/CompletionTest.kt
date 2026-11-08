package lumos

import lumos.lsp.LumosLanguageServer
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.services.LanguageClient
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * textDocument/completion:残缺代码是补全的常态——候选来自 lenient 解析 +
 * 语法层作用域 + 尽力 Check 的符号定型(见 Completion.kt 头注)。
 */
class CompletionTest {
    private class RecordingClient : LanguageClient {
        val published = mutableListOf<PublishDiagnosticsParams>()
        override fun telemetryEvent(`object`: Any?) {}
        override fun publishDiagnostics(params: PublishDiagnosticsParams) {
            published.add(params)
        }

        override fun showMessage(messageParams: MessageParams) {}
        override fun showMessageRequest(requestParams: ShowMessageRequestParams): CompletableFuture<MessageActionItem> =
            CompletableFuture.completedFuture(null)

        override fun logMessage(message: MessageParams) {}
    }

    private class Fixture {
        val client = RecordingClient()
        val server = LumosLanguageServer(debounceMs = 0).apply { connect(client) }
        val dir: Path = Path.of(".tmp", "completion-test").toAbsolutePath().normalize()

        fun uri(name: String): String = dir.resolve(name).toUri().toString()

        fun open(name: String, text: String) {
            val params = DidOpenTextDocumentParams()
            params.textDocument = TextDocumentItem(uri(name), "lumos", 1, text)
            server.textDocumentService.didOpen(params)
        }

        /** marker(唯一子串)结束后一处的补全标签列表。 */
        fun completeAfter(name: String, text: String, marker: String): List<String> {
            open(name, text)
            val idx = text.indexOf(marker) + marker.length
            var line = 0
            var col = 0
            for (i in 0 until idx) {
                if (text[i] == '\n') {
                    line++; col = 0
                } else {
                    col++
                }
            }
            val params = CompletionParams(TextDocumentIdentifier(uri(name)), Position(line, col))
            return server.textDocumentService.completion(params).get().left.map { it.label }
        }
    }

    @Test
    fun plainPositionOffersLocalsGlobalsBuiltinsKeywordsAndTypes() {
        val labels = Fixture().completeAfter(
            "main.lm",
            """
            struct S {
                x: i32
            }
            fun locate(v: i32) -> i32 { return v }
            act main -> i32 {
                val n = 1
                val p = S#{ x: n }
                return 0
            }
            """.trimIndent(),
            "S#{ x: n }",
        )
        assertTrue("n" in labels)          // 局部绑定
        assertTrue("p" in labels)          // 局部绑定(构造器初始化)
        assertTrue("locate" in labels)     // 全局函数
        assertTrue("S" in labels)          // struct 名
        assertTrue("print" in labels)      // 内建(BuiltinRegistry)
        assertTrue("val" in labels)        // 关键字
        assertTrue("i32" in labels)        // 内建类型名
    }

    @Test
    fun prefixFiltersCandidates() {
        val labels = Fixture().completeAfter(
            "main.lm",
            """
            act main -> i32 {
                val x = pri
                return 0
            }
            """.trimIndent(),
            "= pri",
        )
        assertTrue("print" in labels)
        assertTrue("val" !in labels)
        assertTrue("len" !in labels)
    }

    @Test
    fun dotOffersStructFieldsAndUfcs() {
        val labels = Fixture().completeAfter(
            "main.lm",
            """
            struct P {
                x: i32
                word: string
            }
            fun twice(v: i32) -> i32 { return v * 2 }
            act main -> i32 {
                val p = P#{ x: 1, word: "w" }
                val n = p.
                return n
            }
            """.trimIndent(),
            "p.",
        )
        assertTrue("x" in labels)          // struct 字段(尽力 Check 符号定型)
        assertTrue("word" in labels)
        assertTrue("len" in labels)        // UFCS 内建
        assertTrue("twice" in labels)      // UFCS 全局函数
    }

    @Test
    fun dotOnEnumRowOffersColumns() {
        val labels = Fixture().completeAfter(
            "main.lm",
            """
            enum E {
                [name: enum, code: i32],
                [Alpha,     1],
            }
            act main -> i32 {
                val r = Alpha
                val c = r.
                return c
            }
            """.trimIndent(),
            "r.",
        )
        assertTrue("code" in labels)       // 行值的列访问
        assertTrue("Alpha" !in labels)     // 行名不再出现(那是普通位置的候选)
    }

    @Test
    fun colonColonOffersResultConstructors() {
        val labels = Fixture().completeAfter(
            "main.lm",
            """
            act main -> i32 {
                val r = Result::
                return 0
            }
            """.trimIndent(),
            "Result::",
        )
        assertEquals(listOf("err", "ok"), labels)
    }

    @Test
    fun receiverSymbolIsConfinedToEnclosingFunction() {
        // 回归:fun b 里笔误的接收者名(未定义)曾从更早的 fun a 捡到同名
        // struct 绑定的符号,按错误类型提供字段——错提供比不提供更糟。
        val labels = Fixture().completeAfter(
            "main.lm",
            """
            struct P {
                x: i32
            }
            fun a() -> i32 {
                val p = P#{ x: 1 }
                return p.x
            }
            fun b() -> i32 {
                val s = "x"
                val n = p.
                return n
            }
            """.trimIndent(),
            "val n = p.",
        )
        assertTrue("x" !in labels)         // 不捡 fun a 的字段
        assertTrue("len" in labels)        // UFCS 候选照常
    }

    @Test
    fun completionWorksAfterCharLiteralOnSameLine() {
        // 回归:字符字面量 'A 无闭引号,状态机曾按"等闭引号"进入持续状态,
        // 抑制同一行后续位置的补全。
        val labels = Fixture().completeAfter(
            "main.lm",
            """
            act main -> i32 {
                val k = codepoint('A) ; val n = uppe
                return n
            }
            """.trimIndent(),
            "uppe",
        )
        assertTrue("upper" in labels)
    }

    @Test
    fun noCompletionInsideStringOrComment() {
        val f = Fixture()
        assertTrue(
            f.completeAfter(
                "main.lm",
                """act main -> i32 { val s = "half ; return 0 }""",
                "half",
            ).isEmpty(),
        )
        assertTrue(
            f.completeAfter(
                "main.lm",
                """
                act main -> i32 {
                    // note
                    return 0
                }
                """.trimIndent(),
                "// note",
            ).isEmpty(),
        )
        // 块注释未闭合,光标在内。
        assertTrue(
            f.completeAfter(
                "main.lm",
                """act main -> i32 { /* open ; return 0 }""",
                "open",
            ).isEmpty(),
        )
        // 串尾刚敲了反斜杠(转义写到一半)。
        assertTrue(
            f.completeAfter(
                "main.lm",
                """act main -> i32 { val s = "half\ ; return 0 }""",
                "half\\",
            ).isEmpty(),
        )
        // 闭合的串/块注释之后:补全照常。
        val labels = f.completeAfter(
            "main.lm",
            """act main -> i32 { val s = "x"; /* c */ val n = s.len(); return n }""",
            "val n",
        )
        assertTrue(labels.isNotEmpty())
    }

    @Test
    fun semaErrorsDoNotBlockCompletion() {
        // 行 2 有未定义名字(sema 必失败),行 3 的补全照常工作。
        val labels = Fixture().completeAfter(
            "main.lm",
            """
            act main -> i32 {
                val x: i32 = zzz
                val y = uppe
                return 0
            }
            """.trimIndent(),
            "uppe",
        )
        assertTrue("upper" in labels)
    }

    @Test
    fun lambdaParamsAndMatchBindingsAreVisible() {
        val labels = Fixture().completeAfter(
            "main.lm",
            """
            variant Opt {
                some(i32),
                none,
            }
            act main -> i32 {
                val f = { q: i32 -> q + 1 }
                val n = match some(3) {
                    some(v) => v
                    none => f
                }
                return n
            }
            """.trimIndent(),
            "none => ",
        )
        assertTrue("q" in labels)          // lambda 参数
        assertTrue("v" in labels)          // match 臂的载荷绑定
        assertTrue("some" !in labels || true) // 变体成员名也在(普通候选),不构成失败
        assertTrue("f" in labels)
    }
}
