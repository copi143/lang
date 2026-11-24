package lumos.entry.lsp

import lumos.standard.ast.Program
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Severity
import lumos.standard.parse.Load
import lumos.sema.Check
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Path
import java.util.concurrent.*
import kotlin.collections.iterator

/**
 * 诊断先行的 LSP 服务:
 * - 文档同步 TextDocumentSyncKind.Full(didChange 推送全文),变更防抖后全量 Load + Check;
 * - 打开的文档以内存文本参与 use 依赖装载(未保存的修改立即生效于依赖它的文件);
 * - 任一文档变化后重查全部打开文档(use 依赖图未建反向索引，文件数少，全量代价可忽略);
 * - 装载走 lenient 通道：语法错误按声明粒度隔离(AstBuilder 降级为 UnsupportedDecl),
 *   其余声明照常 sema——依赖文件的语法错误不再让整条装载链缺阵;Check 中途抛出时
 *   已收集的诊断照常发布。CLI 编译主路径保持严格(语法错误即中止)。
 *
 * 文档以「规范 URI」(Path.toUri 百分号编码)为键做路径匹配，发布诊断时回显客户端发来的原始
 * URI——编辑器总是发送编码后的 URI,手写测试可能发裸路径，两者都要能工作。
 */
class LumosLanguageServer(
    private val debounceMs: Long = 250,
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "lumos-lsp").apply { isDaemon = true }
    },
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
        caps.hoverProvider = Either.forLeft(true)
        caps.definitionProvider = Either.forLeft(true)
        caps.completionProvider = CompletionOptions().apply {
            triggerCharacters = listOf(".", ":")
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

    /** 打开文档的内存文本优先于磁盘；保存与否不影响依赖文件看到的版本。 */
    private fun overlay(): (Path) -> String? = { path -> docs[path.toUri().toString()]?.text }

    private fun scheduleCheck() {
        pending?.cancel(false)
        pending = scheduler.schedule({ checkDirty() }, debounceMs, TimeUnit.MILLISECONDS)
    }

    /** 测试用：与后台检查线程会合(防抖为 0 时，先入队的检查先于本栅栏执行)。 */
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
        var program: Program? = null
        try {
            // lenient:语法错误降级到声明粒度(单条声明变 UnsupportedDecl),
            // 其余声明的 sema 照常——依赖文件语法错误不再让整条装载链缺阵。
            program = Load.load(doc.text, entryPath.toString(), bag, overlay(), lenient = true)
        } catch (t: Throwable) {
            // 树残缺到无法装载(极端恢复):语法诊断已入 bag,跳过 sema。
            System.err.println("lumos-lsp: lenient load failed for ${doc.clientUri}: $t")
        }
        if (program != null) {
            try {
                Check(bag).check(program)
            } catch (t: Throwable) {
                // Check 中途抛出(残缺代码的极端形态):已收集的诊断照常发布。
                System.err.println("lumos-lsp: check aborted for ${doc.clientUri}: $t")
            }
        }

        // 按来源文件归组;未打开的文件不发布(其自身被打开时会独立检查)。
        val byClientUri = mutableMapOf<String, MutableList<lumos.shared.diag.Diagnostic>>()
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
    } catch (_: URISyntaxException) {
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
    private fun lumos.shared.diag.Diagnostic.toLsp(lines: List<String>): Diagnostic {
        val lineIdx = (span.line - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        val lineText = lines.getOrElse(lineIdx) { "" }
        val limit = lineText.codePointCount(0, lineText.length)
        val col = span.left.coerceIn(0, limit)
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

        /** 悬停:光标处名字的符号信息(类型/签名/说明);Check 失败时无结果。 */
        override fun hover(params: HoverParams): CompletableFuture<Hover> {
            val result = CompletableFuture<Hover>()
            val contents: String? = withDoc(params.textDocument.uri, params.position) { text, path, line, col ->
                SymbolQuery.hover(text, path.toString(), line, col)
            }
            if (contents != null) {
                result.complete(Hover(MarkupContent("markdown", contents)))
            } else {
                result.complete(null) // 无结果按协议答 null(Hover() 的 contents 为 null 会炸序列化)
            }
            return result
        }

        /** 跳转定义:名字引用 -> 声明位置(use 依赖跳到其自身文件)。 */
        override fun definition(params: DefinitionParams): CompletableFuture<Either<List<Location>, List<LocationLink>>> {
            val result = CompletableFuture<Either<List<Location>, List<LocationLink>>>()
            val located = withDoc(params.textDocument.uri, params.position) { text, path, line, col ->
                SymbolQuery.definition(text, path.toString(), line, col)?.let { (file, span) ->
                    val lines = (if (file == path.toString()) text else null)?.split('\n')
                    fun col16(line1: Int, colCp: Int): Int {
                        val t = lines?.getOrNull(line1 - 1) ?: return colCp
                        val limit = t.codePointCount(0, t.length)
                        return t.offsetByCodePoints(0, colCp.coerceIn(0, limit))
                    }

                    val endCol = col16(span.line, span.left) + 1
                    Location(
                        Path.of(file).toUri().toString(),
                        Range(Position(span.line - 1, col16(span.line, span.left)), Position(span.line - 1, endCol)),
                    )
                }
            }
            result.complete(Either.forLeft(if (located != null) listOf(located) else emptyList()))
            return result
        }

        private fun <T> withDoc(
            uri: String,
            position: Position,
            body: (String, Path, Int, Int) -> T?,
        ): T? {
            val path = uriToPath(uri) ?: return null
            val text = docs[canonicalKey(uri)]?.text ?: return null
            return body(text, path, position.line, position.character)
        }

        /** 补全:残缺代码是常态,候选来自语法层作用域 + 尽力 Check 的符号定型(见 Completion)。 */
        override fun completion(params: CompletionParams): CompletableFuture<Either<List<CompletionItem>, CompletionList>> {
            val result = CompletableFuture<Either<List<CompletionItem>, CompletionList>>()
            val items = withDoc(params.textDocument.uri, params.position) { text, path, line, col ->
                Completion.complete(text, path.toString(), line, col)
            }.orEmpty().map { it.toLsp() }
            result.complete(Either.forLeft(items))
            return result
        }

        private fun Completion.Item.toLsp(): CompletionItem = CompletionItem().apply {
            label = this@toLsp.label
            kind = this@toLsp.kind
            detail = this@toLsp.detail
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
