package lumos.project

import java.nio.file.Path

/** 包身份:清单规范形绝对路径字符串。 */
@JvmInline
value class PackageId(val key: String)

/** 模块身份:装载器文件键(规范形绝对路径;目录虚拟模块为目录键)。 */
@JvmInline
value class ModuleId(val key: String)

/** 依赖图节点:一个清单及其解析出的直接依赖(别名 → 包)。 */
data class PackageNode(
    val id: PackageId,
    val manifest: Manifest,
    val rootDir: Path,
    val deps: Map<String, PackageId>,
)

/** 项目依赖图:包集合、装载顺序(依赖先、根最后)与文件归属查询。 */
data class ProjectGraph(
    val root: PackageId?,
    val packages: Map<PackageId, PackageNode>,
    val order: List<PackageId>,
) {
    /** 文件归属的包:按清单目录最长前缀计算(嵌套清单取内层);无归属为 null(匿名包)。 */
    fun packageOf(fileKey: String?): PackageId? {
        if (fileKey == null) return null
        var best: PackageId? = null
        var bestLen = -1
        for ((id, node) in packages) {
            val dir = node.rootDir.toString()
            val prefix = if (dir.endsWith("/")) dir else "$dir/"
            if (fileKey == dir || fileKey.startsWith(prefix)) {
                if (dir.length > bestLen) {
                    best = id
                    bestLen = dir.length
                }
            }
        }
        return best
    }

    companion object {
        val EMPTY = ProjectGraph(null, emptyMap(), emptyList())
    }
}

/**
 * 项目语境(清单模式):包图、文件归属、每包全局根与预导入配置。
 *
 * 纯文件模式使用 [EMPTY]:所有文件无归属(同属匿名包),无全局根,无清单预导入。
 */
data class ProjectContext(
    val graph: ProjectGraph = ProjectGraph.EMPTY,
    val filePackage: Map<String, PackageId> = emptyMap(),
    val globalRoots: Map<PackageId, Map<String, ModuleId>> = emptyMap(),
    val packagePreludes: Map<PackageId, Manifest.Prelude> = emptyMap(),
    val packagePreludeErrors: Map<PackageId, List<Manifest.PreludeError>> = emptyMap(),
) {
    fun packageOf(fileKey: String?): PackageId? =
        fileKey?.let { filePackage[it] ?: graph.packageOf(it) }

    fun rootsFor(fileKey: String?): Map<String, ModuleId> =
        packageOf(fileKey)?.let { globalRoots[it] } ?: emptyMap()

    fun preludeFor(fileKey: String?): Manifest.Prelude? =
        packageOf(fileKey)?.let { packagePreludes[it] }

    fun preludeErrorsFor(fileKey: String?): List<Manifest.PreludeError> =
        packageOf(fileKey)?.let { packagePreludeErrors[it] } ?: emptyList()

    fun samePackage(a: String?, b: String?): Boolean = packageOf(a) == packageOf(b)

    companion object {
        val EMPTY = ProjectContext()
    }
}

/** 共享的同包判定(装载器与检查器共用同一口径)。 */
internal fun samePackageOf(packageOf: (String?) -> PackageId?, a: String?, b: String?): Boolean =
    packageOf(a) == packageOf(b)
