package lumos.parse

import lumos.ast.Decl
import lumos.ast.FunDecl
import lumos.ast.standard.Program
import lumos.ast.standard.UseDecl
import lumos.diag.Category
import lumos.diag.DiagnosticBag
import lumos.diag.Span
import java.nio.file.Files
import java.nio.file.Path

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
        val decls = mutableListOf<Decl>()
        val files = java.util.IdentityHashMap<Decl, String>()
        walk(
            source,
            entry,
            Span.none,
            diagnostics,
            mutableSetOf(),
            mutableSetOf(),
            decls,
            isEntry = true,
            overlay = overlay,
            files = files,
            lenient = lenient,
        )
        return Program(decls, declFiles = files)
    }

    private fun walk(
        source: String?,
        path: Path,
        span: Span,
        diagnostics: DiagnosticBag,
        visiting: MutableSet<Path>,
        done: MutableSet<Path>,
        out: MutableList<Decl>,
        isEntry: Boolean,
        overlay: (Path) -> String? = { null },
        files: java.util.IdentityHashMap<Decl, String> = java.util.IdentityHashMap(),
        lenient: Boolean = false,
    ) {
        if (path in visiting) {
            diagnostics.error(Category.Syntax, span, "循环导入")
            return
        }
        if (path in done) return
        visiting.add(path)
        val text = source ?: overlay(path) ?: if (!Files.isRegularFile(path)) {
            diagnostics.error(Category.Syntax, span, "找不到文件 $path")
            visiting.remove(path)
            return
        } else {
            Files.readString(path)
        }
        val program = Parse.parse(text, path.toString(), diagnostics, lenient)
        val dir = path.parent ?: Path.of(".").toAbsolutePath()
        for (decl in program.decls) {
            when (decl) {
                is UseDecl -> {
                    val rel = Path.of(decl.path)
                    if (rel.isAbsolute) {
                        diagnostics.error(Category.Syntax, decl.span, "use 路径必须是相对路径")
                    } else {
                        walk(
                            null,
                            dir.resolve(rel).normalize(),
                            decl.span,
                            diagnostics,
                            visiting,
                            done,
                            out,
                            false,
                            overlay,
                            files,
                            lenient,
                        )
                    }
                }

                is FunDecl -> if (decl.name == "main" && !isEntry) Unit else {
                    out.add(decl)
                    files[decl] = path.toString()
                }

                else -> {
                    out += decl
                    files[decl] = path.toString()
                }
            }
        }
        visiting.remove(path)
        done.add(path)
    }
}
