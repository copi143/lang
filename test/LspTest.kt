package lang

import lang.lsp.LangLanguageServer
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.MessageActionItem
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.ShowMessageRequestParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.services.LanguageClient
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** LSP 诊断服务:打开/修改/关闭的发布行为、UTF-16 位置换算、use 依赖的内存覆盖。 */
class LspTest {
    private class RecordingClient : LanguageClient {
        val published = mutableListOf<PublishDiagnosticsParams>()
        override fun telemetryEvent(`object`: Any?) {}
        override fun publishDiagnostics(params: PublishDiagnosticsParams) {
            published += params
        }
        override fun showMessage(messageParams: MessageParams) {}
        override fun showMessageRequest(requestParams: ShowMessageRequestParams): CompletableFuture<MessageActionItem> =
            CompletableFuture.completedFuture(MessageActionItem())
        override fun logMessage(message: MessageParams) {}
    }

    private class Fixture {
        val client = RecordingClient()
        val server = LangLanguageServer(debounceMs = 0).apply { connect(client) }
        val dir = Path.of(".tmp", "lsp-test").toAbsolutePath().normalize()

        fun uri(name: String): String = dir.resolve(name).toUri().toString()
        fun open(name: String, text: String) {
            val params = DidOpenTextDocumentParams()
            params.textDocument = TextDocumentItem(uri(name), "lang", 1, text)
            server.textDocumentService.didOpen(params)
        }

        fun change(name: String, text: String) {
            val id = VersionedTextDocumentIdentifier(uri(name), 2)
            val event = TextDocumentContentChangeEvent()
            event.text = text
            server.textDocumentService.didChange(DidChangeTextDocumentParams(id, listOf(event)))
        }

        fun lastFor(uri: String): PublishDiagnosticsParams? =
            client.published.lastOrNull { it.uri == uri }

        fun flush() = server.awaitChecks()
    }

    @Test
    fun syntaxErrorIsPublishedOnOpen() {
        val f = Fixture()
        f.open("main.lang", "act main -> i32 { val x: i32x = 1 return 0 }")
        f.flush()
        val p = f.lastFor(f.uri("main.lang"))!!
        assertEquals(1, p.diagnostics.size)
        assertTrue("i32x" in p.diagnostics[0].message.left)
        assertEquals(0, p.diagnostics[0].range.start.line) // LSP 行号 0 基
    }

    @Test
    fun semaErrorPositionsConvertToUtf16() {
        val f = Fixture()
        // 😀 与错误点同行且在其之前:ANTLR 列按码点计,LSP character 按 UTF-16 码元计,二者差 1。
        val line = "    val s: string = \"😀\" val n: i32 = s"
        f.open("main.lang", "act main -> i32 {\n$line\n    return 0\n}")
        f.flush()
        val d = f.lastFor(f.uri("main.lang"))!!.diagnostics.single()
        assertEquals(1, d.range.start.line)
        // Kotlin String 下标即 UTF-16 码元:行内子串下标就是期望值;若漏做换算会小 1。
        assertEquals(line.indexOf("= s") + 2, d.range.start.character)
    }

    @Test
    fun changeFixesAndClearsDiagnostics() {
        val f = Fixture()
        f.open("main.lang", "act main -> i32 { val x: i32 = \"s\" return 0 }")
        f.flush()
        assertTrue(f.lastFor(f.uri("main.lang"))!!.diagnostics.isNotEmpty())
        f.change("main.lang", "act main -> i32 { val x: i32 = 1 return 0 }")
        f.flush()
        assertEquals(0, f.lastFor(f.uri("main.lang"))!!.diagnostics.size)
    }

    @Test
    fun didCloseClearsDiagnostics() {
        val f = Fixture()
        f.open("main.lang", "act main -> i32 { val x: i32x = 1 return 0 }")
        f.flush()
        f.server.textDocumentService.didClose(
            DidCloseTextDocumentParams(TextDocumentIdentifier(f.uri("main.lang"))),
        )
        val p = f.lastFor(f.uri("main.lang"))!!
        assertEquals(0, p.diagnostics.size)
    }

    @Test
    fun openDependencyOverridesDiskAndAttributesSyntaxErrorsToItsUri() {
        val f = Fixture()
        // 依赖文件只存在于内存(磁盘上没有),且带语法错误:错误应归到依赖自身的 URI。
        f.open("dep.lang", "fun helper( -> i32 { return 1 }")
        f.open(
            "main.lang",
            """
            use "dep.lang"
            act main -> i32 {
                print(helper())
                return 0
            }
            """.trimIndent(),
        )
        f.flush()
        val dep = f.lastFor(f.uri("dep.lang"))!!
        assertTrue(dep.diagnostics.isNotEmpty())
        // 语法错误让装载中止,主文件没有可发布内容(尚未发布过即为空)。
        assertTrue(f.lastFor(f.uri("main.lang"))?.diagnostics?.isEmpty() ?: true)
    }

    @Test
    fun dependencyEditTakesEffectWithoutDiskRoundTrip() {
        val f = Fixture()
        f.open("dep.lang", "fun helper() -> i32 { return 1 }")
        f.open(
            "main.lang",
            """
            use "dep.lang"
            act main -> i32 {
                print(helper())
                return 0
            }
            """.trimIndent(),
        )
        f.flush()
        assertTrue(f.lastFor(f.uri("main.lang"))?.diagnostics?.isEmpty() ?: true)
        // 依赖改为需要参数,主文件的调用立刻报错(内存覆盖生效,与磁盘无关)。
        f.change("dep.lang", "fun helper(a: i32) -> i32 { return a }")
        f.flush()
        val main = f.lastFor(f.uri("main.lang"))!!
        assertTrue(main.diagnostics.isNotEmpty())
    }
}
