package lumos.standard.parse

import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Span
import java.nio.file.Files
import java.nio.file.Path

/**
 * 全局根装载(名字体系 §7 / manifest.md §4,期 3a-2):
 * 从主清单出发装载 path 依赖(递归各自的清单,清单环拒绝),每个依赖的
 * src(文件或目录)装载为一个模块;全局根 = 别名 → 模块键(按清单分表)。
 *
 * 文件的**清单归属**由 [Compiler] 在装载完成后按路径前缀统一计算
 * (文件在哪个清单的 src 之下就归属哪个清单——库文件体内的 `::lib.x`
 * 按库自己的清单解析,不串味)。registry 引用装载点名「随后」。
 */
object GlobalRootLoader {

    /** manifestKey → (别名 → 模块键)。 */
    data class Result(val roots: Map<String, Map<String, String>>)

    /** 递归装载清单的依赖图(文件进 [ctx],与主装载共享 done 表 → 装载一次)。 */
    internal fun loadDeps(
        manifestPath: Path,
        manifestLoader: (Path) -> lumos.entry.Manifest?,
        ctx: Load.Loader,
        diagnostics: DiagnosticBag,
        span: Span = Span.none,
        visiting: MutableSet<String> = mutableSetOf(),
    ): Result {
        val key = manifestPath.toAbsolutePath().normalize().toString()
        if (key in visiting) {
            diagnostics.error(Category.Name, span, "清单依赖环:$key")
            return Result(emptyMap())
        }
        visiting += key
        val roots = LinkedHashMap<String, Map<String, String>>()
        val manifest = manifestLoader(manifestPath)
        if (manifest == null) {
            diagnostics.error(Category.Name, span, "依赖清单不可解析:$key")
            return Result(roots)
        }
        val aliases = LinkedHashMap<String, String>()
        for ((alias, dep) in manifest.deps) {
            when (dep) {
                is lumos.entry.Manifest.Dep.Local -> {
                    val depManifestPath = dep.dir.resolve(lumos.entry.Manifest.FILE_NAME)
                    if (!Files.isRegularFile(depManifestPath)) {
                        diagnostics.error(Category.Name, span, "path 依赖缺清单:$alias → ${dep.dir}")
                        continue
                    }
                    val sub = loadDeps(depManifestPath, manifestLoader, ctx, diagnostics, span, visiting)
                    roots += sub.roots
                    val libManifest = manifestLoader(depManifestPath) ?: continue
                    val mod = if (Files.isDirectory(libManifest.src)) {
                        ctx.directory(libManifest.src, span)
                    } else {
                        ctx.filePublic(libManifest.src, span)
                    }
                    if (mod != null) aliases[alias] = mod.path
                }

                is lumos.entry.Manifest.Dep.Registry ->
                    diagnostics.error(
                        Category.Unimplemented, span,
                        "registry 依赖随后(层 1 只支持 path):$alias = ${dep.lib}:${dep.version}",
                    )
            }
        }
        roots[key] = aliases
        visiting.remove(key)
        return Result(roots)
    }
}
