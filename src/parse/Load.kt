package lumos.parse

import lumos.ast.Decl
import lumos.ast.FunDecl
import lumos.ast.SharedDecl
import lumos.ast.standard.Program
import lumos.ast.standard.UseDecl
import lumos.diag.Category
import lumos.diag.DiagnosticBag
import lumos.diag.Span
import java.nio.file.Files
import java.nio.file.Path

/**
 * 文件根装载(docs/name-system.md §6/§8)。
 *
 * 装载图从入口出发:use 递归、同一文件只装载一次(身份键 = 规范形绝对路径)、
 * **自环拒绝**(直接 use 自身)、深环静默跳过重入(环上折返名由 Check 的
 * 归属判定屏蔽)。非入口文件的**单段顶层名**改写为内部名 `mN$原名`
 * (N = 装载序号;入口不前缀——单文件程序零变化);含点名的声明
 * (契约实现 `fun A.foo`)不机械改写,由 Check 按文件语境解析。
 * 非入口文件的 main 是普通私有函数(不删除)。
 */
object Load {
    /** overlay:编辑器(LSP)在内存中打开的文档优先于磁盘内容;磁盘行为不受影响。 */
    fun load(
        source: String,
        fileName: String,
        diagnostics: DiagnosticBag,
        overlay: (Path) -> String? = { null },
        lenient: Boolean = false,
    ): Program {
        val entry = Path.of(fileName).toAbsolutePath().normalize()
        val ctx = Loader(diagnostics, overlay, lenient)
        ctx.file(source, entry, Span.none, isEntry = true, parentKey = null)
        val modules = ctx.finish()
        val decls = mutableListOf<Decl>()
        val declFiles = java.util.IdentityHashMap<Decl, String>()
        for (f in ctx.loaded()) {
            for (d in f.decls) {
                decls += d
                declFiles[d] = f.path
            }
        }
        return Program(decls, declFiles = declFiles, fileModules = modules.byPath)
    }

    private class ParsedFile(
        val path: String,
        val index: Int,
        val isEntry: Boolean,
        val decls: List<Decl>,
        val rawUses: List<UseDecl>,
        /** pub 短名 → 内部名(pub 声明直系;转发随后并入)。 */
        val ownExports: MutableMap<String, String>,
        val imports: MutableMap<String, String>,
        /** pub use 的(别名→目标键),exports 二遍计算用。 */
        val reExports: MutableMap<String, String>,
    ) {
        val shortNames = mutableMapOf<String, String>()
    }

    private class Loader(
        private val diagnostics: DiagnosticBag,
        private val overlay: (Path) -> String?,
        private val lenient: Boolean,
    ) {
        private val done = LinkedHashMap<String, ParsedFile>()
        private val visiting = mutableSetOf<String>()
        private var nextIndex = 1 // 入口 0 不占号

        fun file(source: String?, path: Path, span: Span, isEntry: Boolean, parentKey: String?): ParsedFile? {
            val key = path.toString()
            done[key]?.let { return it }
            // 自环(直接引用自身)先于环判定:拒绝。
            if (parentKey != null && key == parentKey) {
                diagnostics.error(Category.Syntax, span, "use 自环(文件引用自身)")
                return null
            }
            if (key in visiting) return null // 深环:静默跳过(装载由外层完成;折返名 Check 屏蔽)
            visiting += key
            val text = source ?: overlay(path) ?: if (!Files.isRegularFile(path)) {
                diagnostics.error(Category.Syntax, span, "找不到文件 $path")
                visiting.remove(key)
                return null
            } else {
                Files.readString(path)
            }
            val parsed = Parse.parse(text, key, diagnostics, lenient)
            val index = if (isEntry) 0 else nextIndex++
            val prefix = if (isEntry) "" else "m$index$"
            val dir = path.parent ?: Path.of(".").toAbsolutePath()

            // 先装载依赖(use 递归),再定型本文件名表。
            val imports = mutableMapOf<String, String>()
            val reExports = mutableMapOf<String, String>()
            val ownExports = mutableMapOf<String, String>()
            val rawUses = mutableListOf<UseDecl>()
            val renamed = mutableListOf<Decl>()
            for (d in parsed.decls) {
                when (d) {
                    is UseDecl -> {
                        rawUses += d
                        if (d.path.startsWith("::")) {
                            diagnostics.error(Category.Unimplemented, d.span, "全局根导入随后(期 3)")
                            continue
                        }
                        val stem = validateUsePath(d.path, d.span, diagnostics) ?: continue
                        val alias = d.alias ?: stem
                        if (alias in imports) {
                            diagnostics.error(Category.Name, d.span, "重复的别名 $alias")
                            continue
                        }
                        val target = dir.resolve(d.path).toAbsolutePath().normalize().toString()
                        imports[alias] = target
                        if (d.pub) reExports[alias] = target
                        file(null, Path.of(target), d.span, isEntry = false, parentKey = key)
                    }

                    else -> {
                        val r = rename(d, prefix)
                        renamed += r
                        val pub = when (d) {
                            is FunDecl -> d.pub
                            is lumos.ast.StructDecl -> d.pub
                            is lumos.ast.DefConstDecl -> d.pub
                            is lumos.ast.ContractDecl -> d.pub
                            is lumos.ast.VariantTypeDecl -> d.pub
                            is lumos.ast.EnumDecl -> d.pub
                            is lumos.ast.MarkDecl -> d.pub
                            else -> false
                        }
                        if (pub && d is SharedDecl && r is SharedDecl) {
                            ownExports[d.name] = r.name
                        }
                    }
                }
            }

            val f = ParsedFile(key, index, isEntry, renamed, rawUses, ownExports, imports, reExports)
            // 短名表:顶层名(含私有)→ 内部名;含点名(契约实现)不改不进短名表
            // (Check 按文件语境解析其段)。
            for (d in parsed.decls) {
                if (d is SharedDecl && d.name.all { it.isLetterOrDigit() || it == '_' }) {
                    f.shortNames[d.name] = prefix + d.name
                }
            }
            visiting.remove(key)
            done[key] = f
            return f
        }

        fun loaded(): Collection<ParsedFile> = done.values

        /** 全图装载完成后计算导出面(pub use 转发递归并入;转发环上不并入 = 屏蔽)。 */
        fun finish(): FileModules {
            val out = FileModules()
            val computed = mutableSetOf<String>()
            fun exportsOf(f: ParsedFile, resolving: MutableSet<String>): Map<String, String> {
                if (f.path in computed) return f.ownExports
                if (f.path in resolving) return emptyMap() // 转发环:折返名不并入
                resolving += f.path
                for ((_, targetKey) in f.reExports) {
                    val target = done[targetKey] ?: continue
                    for ((short, internal) in exportsOf(target, resolving)) f.ownExports.putIfAbsent(short, internal)
                }
                resolving.remove(f.path)
                computed.add(f.path)
                return f.ownExports
            }
            for (f in done.values) exportsOf(f, mutableSetOf())
            for (f in done.values) {
                out.byPath[f.path] = FileModule(
                    path = f.path,
                    index = f.index,
                    shortNames = f.shortNames,
                    exports = f.ownExports,
                    imports = f.imports,
                    isEntry = f.isEntry,
                )
            }
            return out
        }

        /** 单段顶层名前缀化;含点名(契约实现)与 UseDecl 原样。 */
        private fun rename(d: Decl, prefix: String): Decl {
            if (prefix.isEmpty()) return d
            if (d !is SharedDecl) return d
            if (!d.name.all { it.isLetterOrDigit() || it == '_' }) return d
            return when (d) {
                is FunDecl -> d.copy(name = prefix + d.name)
                is lumos.ast.StructDecl -> d.copy(name = prefix + d.name)
                is lumos.ast.DefConstDecl -> d.copy(name = prefix + d.name)
                is lumos.ast.ContractDecl -> d.copy(name = prefix + d.name)
                is lumos.ast.VariantTypeDecl -> d.copy(name = prefix + d.name)
                is lumos.ast.EnumDecl -> d.copy(name = prefix + d.name)
                is lumos.ast.MarkDecl -> d.copy(name = prefix + d.name)
                else -> d
            }
        }
    }
}
