package lumos.project

import lumos.shared.fs.FileSystem
import lumos.shared.fs.RealFileSystem
import lumos.shared.parse.MiniToml
import lumos.shared.target.Arch
import lumos.shared.target.Target
import java.nio.file.Path

/**
 * 项目清单(docs/manifest.md):发现、解析与校验。
 *
 * 层 1 语义:版本引用只支持精确(区间是层 2);`path` 依赖装载本地目录;
 * `[prelude]`/`[prelude.errors]` 是期 4(解析容忍、暂不生效);lock 不存在
 * (全精确版本,装载零决策)。`lumos` 字段由 [lumos.project.loader.ProjectLoader]
 * 在项目装载时统一检查(主清单与依赖清单同门),此前忽略。
 */
data class Manifest(
    /** 清单文件的绝对路径(包根定位基准)。 */
    val path: Path,
    val name: String?,
    val version: String?,
    val lumos: String?,
    /** 入口(文件或目录;绝对路径,相对清单目录解析)。 */
    val src: Path,
    /** 目标架构键(docs/system-programming.md §2;缺省宿主,装载期登记校验)。 */
    val arch: String? = null,
    /** 软件环境键(docs/system-programming.md §2):受理为参照——解析存储,
     *  不诊断、不改变产物;登记表校验随 env 轴落地。 */
    val env: String? = null,
    val deps: Map<String, Dep>,
    /** [prelude] 配置(期 4):收编(+)、删除(-)、别名注入(:: 路径)。 */
    val prelude: Prelude = Prelude(),
    /** [prelude.errors]:精确名或 /正则/(斜杠定界)→ 错误消息;声明序首中。 */
    val preludeErrors: List<PreludeError> = emptyList(),
) {
    data class Prelude(
        val adopt: List<String> = emptyList(),
        val removed: List<String> = emptyList(),
        /** 别名注入:裸名 → :: 路径段。 */
        val aliases: Map<String, List<String>> = emptyMap(),
    )

    data class PreludeError(val pattern: String, val regex: Regex?, val message: String) {
        fun matches(name: String): Boolean = regex?.matches(name) ?: (pattern == name)
    }

    sealed interface Dep {
        /** registry 引用(库名:精确版本;层 1 仅记录,装载点名"随后")。 */
        data class Registry(val lib: String, val version: String) : Dep

        /** 本地路径依赖(相对清单目录)。 */
        data class Local(val dir: Path) : Dep

        /** 随编译器分发的内建包（当前仅 std = "default"）。 */
        data object Bundled : Dep
    }

    companion object {
        const val FILE_NAME = "lumos.toml"

        /** 自 startDir 向上查找最近的清单;无则 null。 */
        fun find(startDir: Path, fs: FileSystem = RealFileSystem()): Path? {
            var dir = fs.toAbsoluteNormalized(startDir)
            while (true) {
                val candidate = fs.resolve(dir, FILE_NAME)
                if (fs.open(candidate)?.isFile ?: false) return candidate
                dir = fs.open(dir)?.parent ?: return null
            }
        }

        /** 解析与校验;错误经 [error] 报告(带位置的消息),首个错误后返回 null。 */
        fun load(
            file: Path,
            error: (String) -> Unit,
            fs: FileSystem = RealFileSystem(),
        ): Manifest? {
            val fileNorm = fs.toAbsoluteNormalized(file)
            val text = fs.open(fileNorm)?.asFile?.readText() ?: run {
                error("清单不可读:$fileNorm")
                return@load null
            }
            val doc = try {
                MiniToml.parse(text)
            } catch (e: MiniToml.TomlException) {
                error("清单语法错误(第 ${e.line} 行):${e.message?.substringAfter(": ")}")
                return null
            }
            val root = fs.open(fileNorm)?.parent ?: Path.of(".")
            val rootNorm = fs.toAbsoluteNormalized(root)
            var ok = true
            val pkg = doc.tables["package"] ?: emptyMap()
            val name = (pkg["name"] as? MiniToml.Value.Str)?.text
            if (pkg.containsKey("name") && name == null) {
                error("[package] name 必须是字符串"); ok = false
            }
            // name 直接作产物文件名(build/bin/<name>):限标识符形态,防路径逃逸。
            if (name != null && (name.isEmpty() || name.any { !it.isLetterOrDigit() && it != '_' && it != '-' })) {
                error("[package] name 必须是标识符形态(字母/数字/_/-):$name"); ok = false
            }
            val version = (pkg["version"] as? MiniToml.Value.Str)?.text
            if (version != null && !VERSION.matches(version)) {
                error("version 必须是语义化版本(得到 $version)"); ok = false
            }
            val lumos = (pkg["lumos"] as? MiniToml.Value.Str)?.text
            if (lumos != null && !VERSION.matches(lumos)) {
                error("lumos 字段必须是 X.Y 形态(得到 $lumos)"); ok = false
            }

            val srcRaw = (doc.root["src"] as? MiniToml.Value.Str)?.text
            if (srcRaw == null) {
                error("清单缺 src 字段(文件或目录)")
                return null
            }
            val src = fs.resolve(rootNorm, srcRaw)
            val srcKey = fs.toAbsoluteNormalized(src).toString()
            if (!within(rootNorm.toString(), srcKey)) {
                error("src 必须位于包根目录内:$srcRaw(相对 $rootNorm)")
                return null
            }
            if (!fs.exists(src)) {
                error("src 不存在:$srcRaw(相对 $rootNorm)")
                return null
            }

            // arch 键(docs/system-programming.md §2):装载期登记校验,未登记点名。
            val arch = (doc.root["arch"] as? MiniToml.Value.Str)?.text
            if (doc.root.containsKey("arch")) {
                if (arch == null) {
                    error("arch 字段必须是字符串(已登记:${Arch.registered.joinToString("、")})")
                    ok = false
                } else if (Arch.byKey(arch) == null) {
                    error(Target.unregisteredMessage(arch))
                    ok = false
                }
            }
            // env 键(docs/system-programming.md §2):装载期登记校验——
            // 形态合法性与 arch×env 组合都在登记表内核对,未登记/未实施点名。
            val env = (doc.root["env"] as? MiniToml.Value.Str)?.text
            if (doc.root.containsKey("env")) {
                if (env == null) {
                    error("env 字段必须是字符串(none 或 <os>+<runtime>)")
                    ok = false
                } else if (ok) {
                    // 组合校验含 arch(已校验或缺省宿主);首个错误已报告即不再重复。
                    val archKey = arch ?: Arch.host().key
                    Target.resolve(archKey, env) { error(it); ok = false }
                }
            }

            val deps = LinkedHashMap<String, Dep>()
            for ((alias, v) in doc.tables["deps"] ?: emptyMap()) {
                if (!validAlias(alias)) {
                    error("[deps] 别名必须是标识符形态:$alias")
                    ok = false; continue
                }
                when (v) {
                    is MiniToml.Value.Str -> {
                        // 省略写法("0.4" = 别名即库名)/ 显式("lib:1.0")/ 随编译器分发的 std。
                        val spec = v.text
                        if (spec == "default") {
                            deps[alias] = Dep.Bundled
                            continue
                        }
                        val dep = when {
                            spec.contains(':') -> {
                                val lib = spec.substringBefore(':')
                                val ver = spec.substringAfter(':')
                                if (lib.isEmpty() || !VERSION.matches(ver)) {
                                    error("[deps] $alias 版本引用非法:$spec(期望 库名:X.Y)")
                                    ok = false; continue
                                }
                                Dep.Registry(lib, ver)
                            }

                            else -> {
                                if (!VERSION.matches(spec)) {
                                    error("[deps] $alias 版本非法:$spec(期望 X.Y 或 库名:X.Y)")
                                    ok = false; continue
                                }
                                Dep.Registry(alias, spec)
                            }
                        }
                        deps[alias] = dep
                    }

                    is MiniToml.Value.Table -> {
                        val p = v.entries["path"]
                        if (v.entries.keys != setOf("path") || p == null) {
                            error("[deps] $alias 内联表只支持 { path = \"…\" }(层 1)")
                            ok = false; continue
                        }
                        deps[alias] = Dep.Local(fs.resolve(rootNorm, p))
                    }

                    else -> {
                        error("[deps] $alias 的值形态不支持(字符串或 { path = … })")
                        ok = false
                    }
                }
            }
            // 未知字段点名(拼写错误静默忽略是清单的常见坑)。
            val knownRoot = setOf("src", "arch", "env")
            val knownPkg = setOf("name", "version", "lumos")
            val knownTables =
                setOf("", "package", "deps", "prelude", "prelude.errors", "build", "dev-dependencies", "workspace")
            for (k in doc.root.keys) if (k !in knownRoot) {
                error("未知清单字段:$k(顶层只有 src)"); ok = false
            }
            for (k in (doc.tables["package"] ?: emptyMap()).keys) if (k !in knownPkg) {
                error("未知 [package] 字段:$k(支持:${knownPkg.joinToString("/")})"); ok = false
            }
            for ((t, _) in doc.tables) if (t !in knownTables) {
                error("未知清单表:[$t](保留字段见 docs/manifest.md §8)"); ok = false
            }
            // 留位表只允许空表:非空显式报"尚未实施",避免静默忽略。
            for (t in listOf("build", "dev-dependencies", "workspace")) {
                if (!doc.tables[t].isNullOrEmpty()) {
                    error("[$t] 尚未实施(当前版本只支持空表)"); ok = false
                }
            }
            if (!ok) return null
            // [prelude]/[prelude.errors](期 4):解析并生效。
            var prelude = Prelude()
            for ((k, v) in doc.tables["prelude"] ?: emptyMap()) {
                when {
                    k == "+" -> {
                        val items = when (v) {
                            is MiniToml.Value.Str -> listOf(v.text)
                            is MiniToml.Value.StrList -> v.items
                            else -> {
                                error("[prelude] + 必须是字符串或字符串数组"); ok = false; continue
                            }
                        }
                        if (items.isNotEmpty()) {
                            error("[prelude] + 收编尚未实施(随 registry 落地)"); ok = false
                        }
                        prelude = prelude.copy(adopt = prelude.adopt + items)
                    }

                    k == "-" -> prelude = prelude.copy(
                        removed = prelude.removed + when (v) {
                            is MiniToml.Value.Str -> listOf(v.text)
                            is MiniToml.Value.StrList -> v.items
                            else -> {
                                error("[prelude] - 必须是字符串或字符串数组"); ok = false; continue
                            }
                        },
                    )

                    else -> {
                        val text = (v as? MiniToml.Value.Str)?.text
                        if (text == null || !text.startsWith("::")) {
                            error("[prelude] $k 的值必须是 \"::路径\""); ok = false; continue
                        }
                        val nonNullText = text
                        val segs = nonNullText.removePrefix("::").split('.')
                        if (segs.any { it.isEmpty() }) {
                            error("[prelude] $k 路径非法:$nonNullText"); ok = false; continue
                        }
                        prelude = prelude.copy(aliases = prelude.aliases + (k to segs))
                    }
                }
            }
            val preludeErrors = mutableListOf<PreludeError>()
            for ((k, v) in doc.tables["prelude.errors"] ?: emptyMap()) {
                val msg = (v as? MiniToml.Value.Str)?.text
                if (msg == null) {
                    error("[prelude.errors] $k 的值必须是字符串"); ok = false; continue
                }
                val nonNullMsg = msg
                if (k.startsWith("/") && k.endsWith("/") && k.length >= 2) {
                    val body = k.substring(1, k.length - 1)
                    val re = try {
                        Regex(body)
                    } catch (e: Exception) {
                        error("[prelude.errors] 正则非法:$k(${e.message})"); ok = false; continue
                    }
                    preludeErrors += PreludeError(k, re, nonNullMsg)
                } else {
                    preludeErrors += PreludeError(k, null, nonNullMsg)
                }
            }
            if (!ok) return null
            return Manifest(
                path = fileNorm,
                name = name,
                version = version,
                lumos = lumos,
                src = src,
                arch = arch,
                env = env,
                deps = deps,
                prelude = prelude,
                preludeErrors = preludeErrors,
            )
        }

        private fun within(root: String, path: String): Boolean =
            path == root || path.startsWith(if (root.endsWith("/")) root else "$root/")

        private fun validAlias(alias: String): Boolean =
            alias.isNotEmpty() && !alias.startsWith('-') && !alias.endsWith('-') &&
                alias.all { it.isLetterOrDigit() || it == '_' || it == '-' }

        private val VERSION = Regex("""\d+\.\d+(\.\d+)?""")
    }
}
