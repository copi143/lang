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
 * - 可见性(docs/name-system.md §8):`prv` 只在本文件;什么都不写 = 包内可见
 *   (默认,没有关键字);`pub` = 包外也可见。包 = 清单所在的目录,没有清单覆盖的
 *   文件同属一个匿名包。包面与通配的包内层在装载期就按"与访问者同包"过滤(转发、
 *   目录合并、通配展开都不带过包内可见的名字);别名访问时 Check 再按访问者所在包取舍。
 * - 导出面([exports]):pub 短名 → 内部名;pub use 的目标面递归并入,级别不变。
 *   use 别名经导出面限定访问。
 * - 包面([packageExports]):包内可见的短名 → 内部名(转发同样并入)。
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
    /** 包内可见(没写 pub/prv)的短名 → 内部名:同包的访问者看得到,包外看不到。
     *  含经 pub use 转发进来的,但只收与本文件同包的来源(转发不带过包边界)。 */
    val packageExports: Map<String, String> = emptyMap(),
    /** 别名 → 目标文件键。 */
    val imports: Map<String, String>,
    /** 是否入口文件。 */
    val isEntry: Boolean,
    /**
     * 通配导入的名字(use "lib.lm.*" / 模式改名):短名 → 内部名。
     * 值为 [GLOB_CONFLICT] 表示多个通配源同名——使用点点名(库升级安全)。
     * 优先级：显式声明(短名表)> 通配 > 预导入(通配可 shadow 内建名)。
     * 只含 pub 层;通配带进来的包内可见名字另见 [globPackageNames]。
     */
    val globNames: Map<String, String> = emptyMap(),
    /** 通配带进来的包内可见名字:短名 → 内部名(只收与本文件同包的来源);冲突标记同上。 */
    val globPackageNames: Map<String, String> = emptyMap(),
    /** 子模块导航表(目录虚拟模块:成员 stem → 成员文件/目录键;::lib.sub 用)。 */
    val submodules: Map<String, String> = emptyMap(),
    /** use :: 导入(本地别名 → :: 路径段;Check 解析时按清单语境注入)。 */
    val globalUses: Map<String, List<String>> = emptyMap(),
    /** 具名 `use ::` 导入的声明位置(本地别名 → `use` 所在 Span;`pub use ::` 转发由装载期点名,不在此列)。 */
    val globalUseSpans: Map<String, Span> = emptyMap(),
    /** use :: 指向子模块时的模块别名(本地别名 → 目标模块键)。 */
    val globalModuleImports: Map<String, String> = emptyMap(),
    /**
     * 文件头 `@file [ … ]` 里描述文件自身的注解(lumos.ast.Modifier)。批量类(能力域、@mem、@when)
     * 在建树时已并入各声明,不在此列;名字与实参由 Check 裁决,@lint 登记为本文件的诊断级别。
     */
    val annotations: List<lumos.ast.Modifier> = emptyList(),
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

/** 标识符形态校验(目录名/文件 stem/use 路径段共用):字母数字+_+-,首末不许 -;
 *  合法返回规范化 stem(- 转 _),非法返回 null。 */
internal fun validateStem(raw: String): String? {
    if (raw.isEmpty() || raw.startsWith('-') || raw.endsWith('-')) return null
    if (raw.any { !it.isLetterOrDigit() && it != '_' && it != '-' }) return null
    return raw.replace('-', '_')
}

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
            return validateStem(last) ?: return bad("目录名必须是标识符形态(- 为例外):$last")
        }
        return bad("后缀必须是 .lm(得到 $last;目录导入需标识符目录名)")
    }
    if (allowDir) return bad("目录名不能带后缀(得到 $last)")
    return validateStem(last.substring(0, dot))
        ?: return bad("文件名 stem 必须是标识符形态(- 为例外):${last.substring(0, dot)}")
}

/** 装载产物:文件键 → 模块信息;供 Check 的文件语境解析。 */
class FileModules {
    val byPath = LinkedHashMap<String, FileModule>()

    fun entry(): FileModule? = byPath.values.firstOrNull { it.isEntry }
}
