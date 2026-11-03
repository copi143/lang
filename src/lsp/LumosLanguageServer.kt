package lumos.lsp

import lumos.diag.CompileError
import lumos.diag.DiagnosticBag
import lumos.diag.Severity
import lumos.parse.Load
import lumos.sema.Check
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.*

/**
 * 诊断先行的 LSP 服务:
 * - 文档同步 TextDocumentSyncKind.Full(didChange 推送全文),变更防抖后全量 Load + Check;
 * - 打开的文档以内存文本参与 use 依赖装载(未保存的修改立即生效于依赖它的文件);
 * - 任一文档变化后重查全部打开文档(use 依赖图未建反向索引,文件数少,全量代价可忽略);
 * - 语法错误按 Parse 标注的来源文件归组发布;sema 错误暂归入口文件(AST 尚未携带文件信息)。
 *
 * 文档以「规范 URI」(Path.toUri 百分号编码)为键做路径匹配,发布诊断时回显客户端发来的原始
 * URI——编辑器总是发送编码后的 URI,手写测试可能发裸路径,两者都要能工作。
 */
class LumosLanguageServer(
    private val debounceMs: Long = 250,
    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lumos-lsp").apply { isDaemon = true } },
) : LanguageServer {
    private lateinit var client: LanguageClient

    private class OpenDoc(val clientUri: String, val text: String) {
        var clean = true
    }

    /** 规范 uri -> 打开文档。 */
    private val docs = ConcurrentHashMap<String, OpenDoc>()

    private var shutdownRequested = false
    private var pending: ScheduledFuture<*>? = null

    fun connect(client: LanguageClient) {
        this.client = client
    }

    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> {
        val caps = ServerCapabilities()
        caps.textDocumentSync = Either.forLeft(TextDocumentSyncKind.Full)
        caps.semanticTokensProvider = SemanticTokensWithRegistrationOptions().apply {
            legend = SemanticTokensLegend(SemanticHighlight.tokenTypes, SemanticHighlight.tokenModifiers)
            full = Either.forLeft(true)
        }
        return CompletableFuture.completedFuture(InitializeResult(caps))
    }

    override fun shutdown(): CompletableFuture<Any> {
        shutdownRequested = true
        return CompletableFuture.completedFuture(null)
    }

    override fun exit() {
        scheduler.shutdownNow()
        Runtime.getRuntime().halt(if (shutdownRequested) 0 else 1)
    }

    override fun getTextDocumentService(): TextDocumentService = Docs()

    override fun getWorkspaceService(): WorkspaceService = object : WorkspaceService {
        override fun didChangeConfiguration(params: DidChangeConfigurationParams) {}
        override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {}
    }

    private fun canonicalKey(uri: String): String = uriToPath(uri)?.toUri()?.toString() ?: uri

    /** 打开文档的内存文本优先于磁盘;保存与否不影响依赖文件看到的版本。 */
    private fun overlay(): (Path) -> String? = { path -> docs[path.toUri().toString()]?.text }

    private fun scheduleCheck() {
        pending?.cancel(false)
        pending = scheduler.schedule({ checkDirty() }, debounceMs, TimeUnit.MILLISECONDS)
    }

    /** 测试用:与后台检查线程会合(防抖为 0 时,先入队的检查先于本栅栏执行)。 */
    internal fun awaitChecks() {
        scheduler.submit { }.get()
    }

    private fun checkDirty() {
        for ((_, doc) in docs.toList()) {
            try {
                runCheck(doc)
            } catch (t: Throwable) {
                System.err.println("lumos-lsp: check failed for ${doc.clientUri}: $t")
            }
        }
    }

    private fun runCheck(doc: OpenDoc) {
        val entryPath = uriToPath(doc.clientUri) ?: return
        val entryLines = doc.text.split('\n')

        val bag = DiagnosticBag()
        var program: lumos.ast.standard.Program? = null
        try {
            program = Load.load(doc.text, entryPath.toString(), bag, overlay())
        } catch (_: CompileError) {
            // 语法错误已收入 bag;残缺 AST 不做 sema(CLI 同款行为)。
        }
        if (program != null) {
            try {
                Check(bag).check(program)
            } catch (_: CompileError) {
                // sema 错误已收入 bag。
            }
        }

        // 按来源文件归组;未打开的文件不发布(其自身被打开时会独立检查)。
        val byClientUri = mutableMapOf<String, MutableList<lumos.diag.Diagnostic>>()
        for (d in bag.all) {
            val canonical = (d.fileName?.let(::pathOrNull) ?: entryPath).toUri().toString()
            docs[canonical]?.let { doc -> byClientUri.getOrPut(doc.clientUri) { mutableListOf() }.add(d) }
        }
        val targets = byClientUri.keys + docs.values.filter { !it.clean }.map { it.clientUri }
        for (clientUri in targets) {
            val diags = byClientUri[clientUri].orEmpty().map { it.toLsp(linesOf(clientUri, doc, entryLines)) }
            client.publishDiagnostics(PublishDiagnosticsParams(clientUri, diags))
        }
        for (d in docs.values) d.clean = true
        for ((clientUri, _) in byClientUri) docs[canonicalKey(clientUri)]?.clean = false
    }

    /** 诊断所在文件的行文本:入口用自身,依赖文件用其打开文档的内容。 */
    private fun linesOf(clientUri: String, entry: OpenDoc, entryLines: List<String>): List<String> =
        if (clientUri == entry.clientUri) entryLines else docs[canonicalKey(clientUri)]?.text?.split('\n')
            ?: emptyList()

    private fun uriToPath(uri: String): Path? = try {
        Path.of(URI.create(uri)).toAbsolutePath().normalize()
    } catch (_: IllegalArgumentException) {
        // 未百分号编码的 file URI(个别客户端/手写测试):按裸路径兜底。
        if (uri.startsWith("file://")) pathOrNull(uri.removePrefix("file://")) else null
    } catch (_: java.net.URISyntaxException) {
        null
    }

    private fun pathOrNull(path: String): Path? = try {
        Path.of(path).toAbsolutePath().normalize()
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * Span(1 基行、0 基列,码点计) -> LSP 诊断(0 基,UTF-16 码元计)。
     * 范围从报错点延到词尾,便于编辑器渲染波浪线;空词则零宽。
     */
    private fun lumos.diag.Diagnostic.toLsp(lines: List<String>): Diagnostic {
        val lineIdx = (span.line - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        val lineText = lines.getOrElse(lineIdx) { "" }
        val limit = lineText.codePointCount(0, lineText.length)
        val col = span.col.coerceIn(0, limit)
        var end = col
        while (end < limit && !Character.isWhitespace(lineText.codePointAt(lineText.offsetByCodePoints(0, end)))) end++
        return Diagnostic(
            Range(
                Position(lineIdx, lineText.offsetByCodePoints(0, col)),
                Position(lineIdx, lineText.offsetByCodePoints(0, end)),
            ),
            message,
            if (severity == Severity.Error) DiagnosticSeverity.Error else DiagnosticSeverity.Warning,
            "lumos",
            category.name,
        )
    }

    private inner class Docs : TextDocumentService {
        override fun didOpen(params: DidOpenTextDocumentParams) {
            val td = params.textDocument
            docs[canonicalKey(td.uri)] = OpenDoc(td.uri, td.text)
            scheduleCheck()
        }

        override fun didChange(params: DidChangeTextDocumentParams) {
            // Full 同步:contentChanges 的最后一个元素是全文;保留 clean 标志,
            // 让"修复错误后推送空诊断"不因文档对象被替换而丢失。
            val key = canonicalKey(params.textDocument.uri)
            docs[key]?.let {
                docs[key] = OpenDoc(it.clientUri, params.contentChanges.last().text).apply { clean = it.clean }
            }
            scheduleCheck()
        }

        override fun didSave(params: DidSaveTextDocumentParams) {
            scheduleCheck()
        }

        override fun didClose(params: DidCloseTextDocumentParams) {
            val key = canonicalKey(params.textDocument.uri)
            docs.remove(key)?.let {
                client.publishDiagnostics(PublishDiagnosticsParams(it.clientUri, emptyList()))
            }
        }

        /** 全量语义高亮:词法层兜底 + Check 成功时的语义覆盖(见 SemanticHighlight)。 */
        override fun semanticTokensFull(params: SemanticTokensParams): CompletableFuture<SemanticTokens> {
            val uri = params.textDocument.uri
            val path = uriToPath(uri)
            val result = CompletableFuture<SemanticTokens>()
            scheduler.execute {
                val text = docs[canonicalKey(uri)]?.text
                result.complete(
                    if (text != null && path != null) {
                        SemanticTokens(SemanticHighlight.compute(text, path.toString()))
                    } else {
                        SemanticTokens(emptyList())
                    },
                )
            }
            return result
        }
    }
}
