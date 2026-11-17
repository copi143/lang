package lumos.entry.lsp

import org.eclipse.lsp4j.launch.LSPLauncher

/** LSP 入口:stdin/stdout 上的 JSON-RPC。编辑器配置示例见 docs/lsp.md。 */
fun main() {
    val server = LumosLanguageServer()
    val launcher = LSPLauncher.createServerLauncher(server, System.`in`, System.out)
    server.connect(launcher.remoteProxy)
    launcher.startListening()
}
