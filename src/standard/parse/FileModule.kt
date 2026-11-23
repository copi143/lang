package lumos.standard.parse

import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Span

/**
 * 文件根装载的产物(docs/name-system.md §6/§8):每个文件一份模块信息。
 *
 * - 内部名：非入口文件的顶层声明在装载时改名 `mN$原名`(N = 装载序号;
 *   入口文件不前缀，单文件程序零变化)。内部名不面向用户，诊断显示路径/别名。
 * - 短名表([shortNames]):本文件全部顶层名(含私有)→ 内部名——文件内裸名
 *   引用零改写,Check 解析时按当前文件查此表。
 * - 导出面([exports]):pub 声明(pub 短名 → 内部名);pub use 的目标面
 *   递归并入。use 别名经导出面限定访问。
 * - 导入表([imports]):别名 → 目标文件键；当前文件的 use 结果。
 */
data class FileModule(
    /** 文件键(装载身份：规范形绝对路径字符串)。 */
    val path: String,
    /** 装载序号(入口 0;内部名前缀 mN)。 */
    val index: Int,
    /** 本文件顶层短名(含私有)→ 内部名。 */
    val shortNames: Map<String, String>,
    /** pub 短名 → 内部名(pub use 的目标面已并入)。 */
    val exports: Map<String, String>,
    /** 别名 → 目标文件键。 */
    val imports: Map<String, String>,
    /** 是否入口文件。 */
    val isEntry: Boolean,
    /**
     * 通配导入的名字(use "lib.lm.*" / 模式改名):短名 → 内部名。
     * 值为 [GLOB_CONFLICT] 表示多个通配源同名——使用点点名(库升级安全)。
     * 优先级：显式声明(短名表)> 通配 > 预导入(通配可 shadow 内建名)。
     */
    val globNames: Map<String, String> = emptyMap(),
    /** 子模块导航表(目录虚拟模块:成员 stem → 成员文件/目录键;::lib.sub 用)。 */
    val submodules: Map<String, String> = emptyMap(),
    /** use :: 导入(本地别名 → :: 路径段;Check 解析时按清单语境注入)。 */
    val globalUses: Map<String, List<String>> = emptyMap(),
) {
    fun internal(name: String): String = if (isEntry) name else "m$index\$$name"

    companion object {
        const val GLOB_CONFLICT = "<glob-conflict>"
    }
}

/** use 路径的规范形校验与别名推导(§6 规则；返回 null = 合法)。 */
internal fun validateUsePath(raw: String, span: Span, diagnostics: DiagnosticBag): String? =
    validatePath(raw, span, diagnostics, allowDir = false)

/** 目录形态(无 .lm 尾):路径段规则同文件，末段 stem 也须标识符。 */
internal fun validateDirPath(raw: String, span: Span, diagnostics: DiagnosticBag): String? =
    validatePath(raw, span, diagnostics, allowDir = true)

private fun validatePath(raw: String, span: Span, diagnostics: DiagnosticBag, allowDir: Boolean): String? {
    fun bad(msg: String): Nothing? {
        diagnostics.error(Category.Syntax, span, "use 路径非法:$msg")
        return null
    }
    if (raw.startsWith("/")) return bad("必须是相对路径(无搜索路径,相对本文件)")
    val segs = raw.split('/')
    if (segs.any { it.isEmpty() || it == "." }) return bad("不允许 . 段或空段(当前目录直接写文件名)")
    // 进入后退出：非 ".." 段的紧邻后继是 ".." 即非法。
    for (i in 0 until segs.size - 1) {
        if (segs[i] != ".." && segs[i + 1] == "..") {
            return bad("不允许进入后再退出(${segs[i]}/..;直接写目标路径)")
        }
    }
    val last = segs.last()
    val dot = last.lastIndexOf('.')
    val isLm = dot == last.length - 3 && last.substring(dot + 1) == "lm"
    if (!isLm) {
        if (allowDir) {
            if (dot >= 0) return bad("目录名不能带后缀(得到 $last;文件后缀必须是 .lm)")
            if (last.any { !it.isLetterOrDigit() && it != '_' && it != '-' } ||
                last.startsWith("-") || last.endsWith("-") || last.isEmpty()
            ) return bad("目录名必须是标识符形态(- 为例外):$last")
            return last.replace('-', '_') // 目录形态:末段即 stem
        }
        return bad("后缀必须是 .lm(得到 $last;目录导入需标识符目录名)")
    }
    if (allowDir) return bad("目录名不能带后缀(得到 $last)")
    val stem = last.substring(0, dot)
    if (stem.isEmpty() || stem.startsWith('-') || stem.endsWith('-')) {
        return bad("文件名 stem 必须是标识符形态(- 为例外)")
    }
    if (stem.any { !it.isLetterOrDigit() && it != '_' && it != '-' }) {
        return bad("文件名 stem 必须是标识符字符(- 为例外):$stem")
    }
    return stemOf(stem)
}

private fun stemOf(stem: String): String? {
    if (stem.isEmpty() || stem.startsWith('-') || stem.endsWith('-')) return null
    return stem.replace('-', '_')
}

/** 装载产物:文件键 → 模块信息;供 Check 的文件语境解析。 */
class FileModules {
    val byPath = LinkedHashMap<String, FileModule>()

    fun entry(): FileModule? = byPath.values.firstOrNull { it.isEntry }
}
