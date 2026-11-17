package lumos

import lumos.entry.lsp.LumosLanguageServer
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.services.LanguageClient
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

/** LSP 测试共用腿：录制诊断的客户端、零防抖服务器与 uri/open/change 工具。 */
internal class LspTestFixture(dirName: String) {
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

    private val client = RecordingClient()
    val server = LumosLanguageServer(debounceMs = 0).apply { connect(client) }
    val dir: Path = Path.of(".tmp", dirName).toAbsolutePath().normalize()

    fun uri(name: String): String = dir.resolve(name).toUri().toString()

    fun open(name: String, text: String) {
        val params = DidOpenTextDocumentParams()
        params.textDocument = TextDocumentItem(uri(name), "lumos", 1, text)
        server.textDocumentService.didOpen(params)
    }

    fun change(name: String, text: String) {
        val id = VersionedTextDocumentIdentifier(uri(name), 2)
        val event = TextDocumentContentChangeEvent()
        event.text = text
        server.textDocumentService.didChange(DidChangeTextDocumentParams(id, listOf(event)))
    }

    fun lastFor(uri: String): PublishDiagnosticsParams? = client.published.lastOrNull { it.uri == uri }

    fun flush() = server.awaitChecks()
}
