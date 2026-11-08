package lumos

import lumos.lsp.LumosLanguageServer
import org.eclipse.lsp4j.*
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
        val server = LumosLanguageServer(debounceMs = 0).apply { connect(client) }
        val dir: Path = Path.of(".tmp", "lsp-test").toAbsolutePath().normalize()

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

    @Test
    fun syntaxErrorIsPublishedOnOpen() {
        val f = Fixture()
        f.open("main.lm", "act main -> i32 { val x: i32x = 1; return 0 }")
        f.flush()
        val p = f.lastFor(f.uri("main.lm"))!!
        assertEquals(1, p.diagnostics.size)
        assertTrue("i32x" in p.diagnostics[0].message.left)
        assertEquals(0, p.diagnostics[0].range.start.line) // LSP 行号 0 基
    }

    @Test
    fun semaErrorPositionsConvertToUtf16() {
        val f = Fixture()
        // 😀 与错误点同行且在其之前:ANTLR 列按码点计,LSP character 按 UTF-16 码元计,二者差 1。
        val line = "    val s: string = \"😀\"; val n: i32 = s"
        f.open("main.lm", "act main -> i32 {\n$line\n    return 0\n}")
        f.flush()
        val d = f.lastFor(f.uri("main.lm"))!!.diagnostics.single()
        assertEquals(1, d.range.start.line)
        // Kotlin String 下标即 UTF-16 码元:行内子串下标就是期望值;若漏做换算会小 1。
        assertEquals(line.indexOf("= s") + 2, d.range.start.character)
    }

    @Test
    fun changeFixesAndClearsDiagnostics() {
        val f = Fixture()
        f.open("main.lm", "act main -> i32 { val x: i32 = \"s\"; return 0 }")
        f.flush()
        assertTrue(f.lastFor(f.uri("main.lm"))!!.diagnostics.isNotEmpty())
        f.change("main.lm", "act main -> i32 { val x: i32 = 1; return 0 }")
        f.flush()
        assertEquals(0, f.lastFor(f.uri("main.lm"))!!.diagnostics.size)
    }

    @Test
    fun didCloseClearsDiagnostics() {
        val f = Fixture()
        f.open("main.lm", "act main -> i32 { val x: i32x = 1; return 0 }")
        f.flush()
        f.server.textDocumentService.didClose(
            DidCloseTextDocumentParams(TextDocumentIdentifier(f.uri("main.lm"))),
        )
        val p = f.lastFor(f.uri("main.lm"))!!
        assertEquals(0, p.diagnostics.size)
    }

    @Test
    fun openDependencyOverridesDiskAndAttributesSyntaxErrorsToItsUri() {
        val f = Fixture()
        // 依赖文件只存在于内存(磁盘上没有),且带语法错误:错误应归到依赖自身的 URI。
        f.open("dep.lm", "fun helper( -> i32 { return 1 }")
        f.open(
            "main.lm",
            """
            use "dep.lm"
            act main -> i32 {
                print(helper())
                return 0
            }
            """.trimIndent(),
        )
        f.flush()
        val dep = f.lastFor(f.uri("dep.lm"))!!
        assertTrue(dep.diagnostics.isNotEmpty())
        // 容错装载:依赖的语法错误只隔离该声明,主文件照常 sema——
        // helper 被降级为 UnsupportedDecl,调用处报未定义名字。
        val main = f.lastFor(f.uri("main.lm"))!!
        assertTrue(main.diagnostics.any { "helper" in it.message.left })
    }

    @Test
    fun entrySyntaxErrorOnlyQuarantinesItsDecl() {
        val f = Fixture()
        // 声明 1 语法残缺(隔离为 UnsupportedDecl),声明 2 完好但内含类型错误:
        // 两条诊断都要发布——sema 不因语法错误整体缺阵。
        f.open(
            "main.lm",
            """
            fun broken( -> i32 { return 1 }
            fun ok(v: i32) -> i32 { return v }
            act main -> i32 {
                print(ok("s"))
                return 0
            }
            """.trimIndent(),
        )
        f.flush()
        val p = f.lastFor(f.uri("main.lm"))!!
        assertTrue(p.diagnostics.any { "语法" in it.message.left })          // ANTLR 恢复诊断
        assertTrue(p.diagnostics.any { "声明包含语法错误" in it.message.left }) // 隔离降级
        assertTrue(p.diagnostics.any { "类型不匹配" in it.message.left })      // sema 照常
    }

    @Test
    fun brokenConstValueDoesNotAbortCheck() {
        val f = Fixture()
        // 常量初值残缺 + 后续函数类型错误:两者都发布,Check 不中途崩。
        f.open(
            "main.lm",
            """
            val N: i32 =
            fun bad() -> i32 { return "s" }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        f.flush()
        val p = f.lastFor(f.uri("main.lm"))!!
        assertTrue(p.diagnostics.any { "声明包含语法错误" in it.message.left }) // 常量声明被隔离
        assertTrue(p.diagnostics.any { "类型不匹配" in it.message.left })      // 后续检查照常
    }

    @Test
    fun dependencyEditTakesEffectWithoutDiskRoundTrip() {
        val f = Fixture()
        f.open("dep.lm", "fun helper() -> i32 { return 1 }")
        f.open(
            "main.lm",
            """
            use "dep.lm"
            act main -> i32 {
                print(helper())
                return 0
            }
            """.trimIndent(),
        )
        f.flush()
        assertTrue(f.lastFor(f.uri("main.lm"))?.diagnostics?.isEmpty() ?: true)
        // 依赖改为需要参数,主文件的调用立刻报错(内存覆盖生效,与磁盘无关)。
        f.change("dep.lm", "fun helper(a: i32) -> i32 { return a }")
        f.flush()
        val main = f.lastFor(f.uri("main.lm"))!!
        assertTrue(main.diagnostics.isNotEmpty())
    }
}
