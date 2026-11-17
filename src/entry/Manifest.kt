package lumos.entry

import lumos.shared.parse.MiniToml
import java.nio.file.Files
import java.nio.file.Path

/**
 * 项目清单(docs/manifest.md):发现、解析与校验。
 *
 * 层 1 语义:版本引用只支持精确(区间是层 2);`path` 依赖装载本地目录;
 * `[prelude]`/`[prelude.errors]` 是期 4(解析容忍、暂不生效);lock 不存在
 * (全精确版本,装载零决策)。`lumos` 字段自 0.1 起检查,此前忽略。
 */
data class Manifest(
    /** 清单文件的绝对路径(包根定位基准)。 */
    val path: Path,
    val name: String?,
    val version: String?,
    val lumos: String?,
    /** 入口(文件或目录;绝对路径,相对清单目录解析)。 */
    val src: Path,
    val deps: Map<String, Dep>,
) {
    sealed interface Dep {
        /** registry 引用(库名:精确版本;层 1 仅记录,装载点名"随后")。 */
        data class Registry(val lib: String, val version: String) : Dep
        /** 本地路径依赖(相对清单目录)。 */
        data class Local(val dir: Path) : Dep
    }

    companion object {
        const val FILE_NAME = "lumos.toml"

        /** 自 startDir 向上查找最近的清单;无则 null。 */
        fun find(startDir: Path): Path? {
            var dir = startDir.toAbsolutePath().normalize()
            while (true) {
                val candidate = dir.resolve(FILE_NAME)
                if (Files.isRegularFile(candidate)) return candidate
                dir = dir.parent ?: return null
            }
        }

        /** 解析与校验;错误经 [error] 报告(带位置的消息),首个错误后返回 null。 */
        fun load(
            file: Path,
            error: (String) -> Unit,
        ): Manifest? {
            val text = try {
                Files.readString(file)
            } catch (_: Exception) {
                error("清单不可读:${file.toAbsolutePath().normalize()}")
                return null
            }
            val doc = try {
                MiniToml.parse(text)
            } catch (e: MiniToml.TomlException) {
                error("清单语法错误(第 ${e.line} 行):${e.message?.substringAfter(": ")}")
                return null
            }
            val root = file.parent.toAbsolutePath().normalize()
            val pkg = doc.tables["package"] ?: emptyMap()
            val name = (pkg["name"] as? MiniToml.Value.Str)?.text
            if (pkg.containsKey("name") && name == null) error("[package] name 必须是字符串")
            val version = (pkg["version"] as? MiniToml.Value.Str)?.text
            if (version != null && !VERSION.matches(version)) error("version 必须是语义化版本(得到 $version)")
            val lumos = (pkg["lumos"] as? MiniToml.Value.Str)?.text
            if (lumos != null && !VERSION.matches(lumos)) error("lumos 字段必须是 X.Y 形态(得到 $lumos)")

            val srcRaw = (doc.root["src"] as? MiniToml.Value.Str)?.text
            if (srcRaw == null) {
                error("清单缺 src 字段(文件或目录)")
                return null
            }
            val src = root.resolve(srcRaw).normalize()
            if (!Files.exists(src)) {
                error("src 不存在:$srcRaw(相对 ${root})")
                return null
            }

            val deps = LinkedHashMap<String, Dep>()
            var ok = true
            for ((alias, v) in doc.tables["deps"] ?: emptyMap()) {
                when (v) {
                    is MiniToml.Value.Str -> {
                        // 省略写法("0.4" = 别名即库名)/ 显式("lib:1.0")。
                        val spec = v.text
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
                                if (alias.any { !it.isLetterOrDigit() && it != '_' && it != '-' }) {
                                    error("[deps] 别名必须是标识符形态:$alias")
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
                        deps[alias] = Dep.Local(root.resolve(p).normalize())
                    }

                    else -> {
                        error("[deps] $alias 的值形态不支持(字符串或 { path = … })")
                        ok = false
                    }
                }
            }
            // 未知字段点名(拼写错误静默忽略是清单的常见坑)。
            val knownRoot = setOf("src")
            val knownPkg = setOf("name", "version", "lumos")
            val knownTables = setOf("", "package", "deps", "prelude", "prelude.errors", "build", "dev-dependencies", "workspace")
            for (k in doc.root.keys) if (k !in knownRoot) {
                error("未知清单字段:$k(顶层只有 src)"); ok = false
            }
            for (k in (doc.tables["package"] ?: emptyMap()).keys) if (k !in knownPkg) {
                error("未知 [package] 字段:$k(支持:${knownPkg.joinToString("/")})"); ok = false
            }
            for ((t, _) in doc.tables) if (t !in knownTables) {
                error("未知清单表:[$t](保留字段见 docs/manifest.md §8)"); ok = false
            }
            if (!ok) return null
            // 期 4 字段([prelude]/[prelude.errors])与 [build]/[dev-dependencies]/[workspace]:
            // 解析容忍,暂不生效。
            return Manifest(
                path = file.toAbsolutePath().normalize(),
                name = name,
                version = version,
                lumos = lumos,
                src = src,
                deps = deps,
            )
        }

        private val VERSION = Regex("""\d+\.\d+(\.\d+)?""")
    }
}
