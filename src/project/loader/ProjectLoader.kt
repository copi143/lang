package lumos.project.loader

import lumos.project.BundledStd
import lumos.project.Manifest
import lumos.project.ModuleId
import lumos.project.PackageId
import lumos.project.PackageNode
import lumos.project.ProjectContext
import lumos.project.ProjectGraph
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Span
import lumos.shared.fs.FileSystem
import lumos.shared.fs.RealFileSystem
import lumos.standard.ast.Program
import lumos.standard.parse.Load
import java.nio.file.Path

/** 项目装载产物:程序 + 类型化项目语境。 */
data class LoadedProject(val program: Program, val context: ProjectContext)

/**
 * 项目装载器:清单模式与纯文件模式的统一入口。
 *
 * 清单模式单次 DFS 遍历依赖图(清单缓存、path 依赖递归、环检测、diamond 去重),
 * 按 post-order(依赖先、根最后)装载各包 src,最后统一计算全局根与文件归属。
 * 纯文件模式走 [Load.load] 并附空语境(匿名包)。
 */
class ProjectLoader(
    private val fs: FileSystem = RealFileSystem(),
    private val lenient: Boolean = false,
    private val lint: LintSettings = LintSettings(),
) {
    /** 纯文件模式:无清单,所有文件同属匿名包。 */
    fun loadFile(source: String, fileName: String, diagnostics: DiagnosticBag): LoadedProject {
        val program = Load.load(source, fileName, diagnostics, lenient, fs, lint)
        val context = ProjectContext.EMPTY
        return LoadedProject(program.copy(project = context), context)
    }

    /**
     * 清单模式:装载 [manifest] 及其 path 依赖闭包。
     *
     * [entryFile] 非空时(LSP 打开文档)把该文件作为入口装载;其所属包仍按清单图
     * 装载其余模块(若入口文件不是该包 src,则 src 也作为非入口模块装载,供依赖方
     * 的 `::` 解析)。为空时按清单 src 装载(根包为入口,依赖包为非入口)。
     */
    fun loadManifest(
        manifest: Manifest,
        diagnostics: DiagnosticBag,
        entryFile: Path? = null,
    ): LoadedProject {
        val nodes = LinkedHashMap<PackageId, PackageNode>()
        val order = mutableListOf<PackageId>()
        val visiting = LinkedHashSet<PackageId>()
        val stack = mutableListOf<PackageId>()
        val labels = mutableMapOf<PackageId, String>()
        val manifestCache = HashMap<String, Manifest?>()
        manifestCache[fs.toAbsoluteNormalized(manifest.path).toString()] = manifest

        fun label(id: PackageId): String = labels[id] ?: nodes[id]?.manifest?.name ?: id.key

        fun visit(m: Manifest): PackageId {
            val id = PackageId(fs.toAbsoluteNormalized(m.path).toString())
            nodes[id]?.let { return id }
            if (id in visiting) {
                val idx = stack.indexOf(id)
                val chain = (if (idx >= 0) stack.drop(idx) else listOf(id)) + id
                diagnostics.error(
                    Category.Name, Span.none,
                    "清单依赖环:${chain.joinToString(" → ") { label(it) }}",
                )
                return id
            }
            visiting += id
            stack += id
            labels[id] = m.name ?: id.key
            val depIds = LinkedHashMap<String, PackageId>()
            for ((alias, dep) in m.deps) {
                when (dep) {
                    is Manifest.Dep.Local -> {
                        val depManifestPath = fs.resolve(dep.dir, Manifest.FILE_NAME)
                        if (!(fs.open(depManifestPath)?.isFile ?: false)) {
                            diagnostics.error(Category.Name, Span.none, "path 依赖缺清单:$alias → ${dep.dir}")
                            continue
                        }
                        val depKey = fs.toAbsoluteNormalized(depManifestPath).toString()
                        val sub = if (manifestCache.containsKey(depKey)) {
                            manifestCache[depKey]
                        } else {
                            loadManifestFile(depManifestPath, diagnostics).also { manifestCache[depKey] = it }
                        } ?: continue
                        depIds[alias] = visit(sub)
                    }

                    is Manifest.Dep.Bundled -> {
                        val bundledManifest = BundledStd.materialize(fs)
                        val depKey = fs.toAbsoluteNormalized(bundledManifest).toString()
                        val sub = if (manifestCache.containsKey(depKey)) {
                            manifestCache[depKey]
                        } else {
                            loadManifestFile(bundledManifest, diagnostics).also { manifestCache[depKey] = it }
                        } ?: continue
                        depIds[alias] = visit(sub)
                    }

                    is Manifest.Dep.Registry -> diagnostics.error(
                        Category.Unimplemented, Span.none,
                        "registry 依赖随后(层 1 只支持 path):$alias = ${dep.lib}:${dep.version}",
                    )
                }
            }
            visiting.remove(id)
            stack.removeLast()
            val rootDir = fs.toAbsoluteNormalized(m.path).parent ?: Path.of(".")
            nodes[id] = PackageNode(id, m, rootDir, depIds)
            order += id
            return id
        }

        val rootId = visit(manifest)

        // lumos 版本门:主清单与依赖清单同门(检查语义自 0.1 起;本编译器为 0.1 前开发版)。
        for (id in order) {
            val m = nodes[id]?.manifest ?: continue
            val v = m.lumos ?: continue
            val major = v.substringBefore('.').toIntOrNull() ?: 0
            val minor = v.substringAfter('.', "").substringBefore('.').toIntOrNull() ?: 0
            if (major > 0 || minor >= 1) {
                val prefix = if (id == rootId) "" else "依赖 ${label(id)}: "
                diagnostics.error(
                    Category.Name, Span.none,
                    "${prefix}本编译器早于 lumos 0.1(开发版),不满足清单声明 lumos = \"$v\"",
                )
            }
        }

        val graph = ProjectGraph(rootId, nodes, order)
        val preludes = LinkedHashMap<PackageId, Manifest.Prelude>()
        val preludeErrors = LinkedHashMap<PackageId, List<Manifest.PreludeError>>()
        for ((id, node) in nodes) {
            preludes[id] = node.manifest.prelude
            preludeErrors[id] = node.manifest.preludeErrors
        }
        if (diagnostics.hasErrors) {
            val context = ProjectContext(graph, emptyMap(), emptyMap(), preludes, preludeErrors)
            return LoadedProject(Program(emptyList(), project = context), context)
        }
        val ctx = Load.Loader(diagnostics, lenient, fs, lint)
        ctx.packageOf = { key -> graph.packageOf(key) }

        val entryNorm = entryFile?.let { fs.toAbsoluteNormalized(it) }
        val entryPkg = entryNorm?.let { graph.packageOf(it.toString()) } ?: rootId
        val moduleKey = mutableMapOf<PackageId, ModuleId>()

        for (id in order) {
            val node = nodes[id] ?: continue
            val srcNorm = fs.toAbsoluteNormalized(node.manifest.src)
            val srcIsDir = fs.open(srcNorm)?.isDir ?: false
            val isRoot = id == rootId
            val entryHere = if (id == entryPkg) entryNorm else null
            if (entryHere != null) {
                if (srcIsDir) {
                    val mainLm = fs.resolve(srcNorm, "main.lm")
                    if (entryHere == mainLm) {
                        val mod = ctx.directory(srcNorm, Span.none, entryStem = "main")
                        mod?.path?.let { moduleKey[id] = ModuleId(it) }
                    } else {
                        // 先按入口装载打开文件(若在 src 目录内,目录随后复用该模块)。
                        ctx.file(null, entryHere, Span.none, isEntry = true, parentKey = null)
                        val mod = ctx.directory(srcNorm, Span.none, entryStem = null)
                        mod?.path?.let { moduleKey[id] = ModuleId(it) }
                    }
                } else {
                    if (entryHere == srcNorm) {
                        val mod = ctx.file(null, entryHere, Span.none, isEntry = true, parentKey = null)
                        mod?.path?.let { moduleKey[id] = ModuleId(it) }
                    } else {
                        val srcMod = ctx.file(null, srcNorm, Span.none, isEntry = false, parentKey = null)
                        ctx.file(null, entryHere, Span.none, isEntry = true, parentKey = null)
                        srcMod?.path?.let { moduleKey[id] = ModuleId(it) }
                    }
                }
            } else {
                val asEntry = isRoot && entryNorm == null
                if (srcIsDir) {
                    if (asEntry) {
                        val mainLm = fs.resolve(srcNorm, "main.lm")
                        if (!(fs.open(mainLm)?.isFile ?: false)) {
                            diagnostics.error(
                                Category.Syntax, Span.none,
                                "src 是目录但缺 main.lm(目录入口的执行入口约定):$srcNorm",
                            )
                        }
                    }
                    val mod = ctx.directory(srcNorm, Span.none, entryStem = if (asEntry) "main" else null)
                    mod?.path?.let { moduleKey[id] = ModuleId(it) }
                } else {
                    val mod = ctx.file(null, srcNorm, Span.none, isEntry = asEntry, parentKey = null)
                    mod?.path?.let { moduleKey[id] = ModuleId(it) }
                }
            }
        }

        val roots = LinkedHashMap<PackageId, Map<String, ModuleId>>()
        for (id in order) {
            val node = nodes[id] ?: continue
            val aliases = LinkedHashMap<String, ModuleId>()
            for ((alias, depId) in node.deps) {
                moduleKey[depId]?.let { aliases[alias] = it }
            }
            roots[id] = aliases
        }
        ctx.globalRoots = roots

        val program = ctx.finishProgram()
        val filePackage = HashMap<String, PackageId>()
        for (fm in program.fileModules.orEmpty().keys) {
            graph.packageOf(fm)?.let { filePackage[fm] = it }
        }
        val context = ProjectContext(graph, filePackage, roots, preludes, preludeErrors)
        return LoadedProject(program.copy(project = context), context)
    }

    private fun loadManifestFile(path: Path, diagnostics: DiagnosticBag): Manifest? {
        val errs = mutableListOf<String>()
        val m = Manifest.load(path, { errs += it }, fs)
        if (m == null) errs.forEach { diagnostics.error(Category.Name, Span.none, it) }
        return m
    }
}
