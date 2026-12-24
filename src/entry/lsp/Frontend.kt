package lumos.entry.lsp

import lumos.project.Manifest
import lumos.project.loader.ProjectLoader
import lumos.sema.Check
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Span
import lumos.shared.fs.FileSystem
import lumos.shared.fs.InMemoryFileSystem
import lumos.standard.ast.Program
import java.nio.file.Path

/**
 * LSP 尽力前端:装载 + 类型检查,残缺代码不致命。
 *
 * LSP 各特性(诊断/高亮/补全/跳转)共用这个组合,容忍度一致:
 * 任一步抛出就到此为止,已得的产物照常使用——诊断已入 [bag],
 * Check 已回填的部分符号留在 AST 上;中止原因打一行 stderr 日志
 * (协议走 stdout,stderr 不干扰)。
 *
 * 装载策略由调用方传参:[lenient] 把语法错误降级到声明粒度(其余声明的
 * sema 照常,依赖文件语法错误不再让整条装载链缺阵);[fs] 决定内容来源
 * (LSP 传分层文件系统:打开文档在内存层、未打开的依赖回落磁盘)。
 */
internal class FrontendOutcome(
    /** 装载产物;null 表示树残缺到无法装载。 */
    val program: Program?,
    /** Check 完成后的同一份树(typeSymbols 等已回填);null 表示 Check 中途抛出。 */
    val checked: Program?,
    /** Check 的查询接口(capabilitySets 等);null 表示 Check 中途抛出。 */
    val checker: Check?,
)

internal fun tryFrontend(
    text: String,
    fileName: String,
    bag: DiagnosticBag,
    lenient: Boolean = false,
    fs: FileSystem = InMemoryFileSystem(), // 默认纯内存(无磁盘回落);LSP 显式传分层 FS
): FrontendOutcome {
    val program = try {
        val entryPath = Path.of(fileName).toAbsolutePath().normalize()
        val manifestPath = Manifest.find(entryPath.parent ?: Path.of("."), fs)
        if (manifestPath != null) {
            val errs = mutableListOf<String>()
            val manifest = Manifest.load(manifestPath, { errs += it }, fs)
            if (manifest == null) {
                errs.forEach { bag.error(Category.Name, Span.none, it) }
                null
            } else {
                ProjectLoader(fs, lenient = lenient).loadManifest(manifest, bag, entryFile = entryPath).program
            }
        } else {
            ProjectLoader(fs, lenient = lenient).loadFile(text, fileName, bag).program
        }
    } catch (t: Exception) {
        System.err.println("lumos-lsp: load failed for $fileName: $t")
        null
    }
    if (program == null) return FrontendOutcome(null, null, null)
    var checked: Program? = null
    var checker: Check? = null
    try {
        val c = Check(bag)
        checked = c.check(program)
        checker = c // check 完整完成才暴露;中途抛出时不给部分回填的实例。
    } catch (t: Exception) {
        System.err.println("lumos-lsp: check aborted for $fileName: $t")
    }
    return FrontendOutcome(program, checked, checker)
}
