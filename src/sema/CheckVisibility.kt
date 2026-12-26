package lumos.sema

import lumos.ast.*
import lumos.project.PackageId
import lumos.shared.diag.Diag
import lumos.shared.diag.Span
import lumos.standard.ast.Program
import lumos.standard.parse.FileModule

/**
 * 可见性判定(docs/name-system.md §8)。
 *
 * 三级别:`prv` 只有本文件可见;什么都不写(默认,没有关键字)= 本包之内可见;
 * `pub` = 所有人可见,包括依赖方。两册可见面由装载层给出(FileModule.exports 是 pub 的
 * 导出面,FileModule.packageExports 是包面);装载器合并可见面(转发、目录、通配)时已按
 * 包过滤,别名 / 目录访问的"访问者是否与目标同包"在这里判。
 *
 * - **包** = 清单所在的目录(文件的清单归属按最长路径前缀计算,见 ProjectLoader);
 *   没有任何清单覆盖的文件同属一个匿名包。嵌套不放大可见性:子包与父包是两个包。
 * - 判定只有两条:名字对某文件可见,当且仅当它在该文件里声明,或经 use / 目录互见 /
 *   转发到达它且级别允许;转发不提升可见性(级别随名字走)。
 * - 同包访问(匿名包内亦然):导出面与包面都看得到;跨包:只看得到导出面。
 */

/** 文件的包;null = 没有清单覆盖(匿名包——所有无归属文件同包)。 */
internal fun Check.packageOf(fileKey: String?): PackageId? = project.packageOf(fileKey)

/** 两个文件是否同包。 */
internal fun Check.samePackage(a: String?, b: String?): Boolean = project.samePackage(a, b)

/** 经导入别名 / 目录访问目标模块某成员的结果。 */
internal sealed interface ModuleMember {
    /** 可见;[internal] 是内部名。 */
    data class Visible(val internal: String) : ModuleMember

    /** 名字存在,但级别不够。 */
    data class Hidden(val level: Visibility) : ModuleMember

    /** 目标里没有这个名字。 */
    data object Missing : ModuleMember
}

/** 按当前文件所在的包,判目标模块的某成员是否可见。 */
internal fun Check.moduleMember(target: FileModule, member: String): ModuleMember {
    target.exports[member]?.let { return ModuleMember.Visible(it) }
    if (samePackage(currentFileKey, target.path)) target.packageExports[member]?.let { return ModuleMember.Visible(it) }
    return when {
        // 短名表含全部顶层名(含包内可见的),所以先问包面再落到文件私有。
        // 目录虚拟模块没有短名表(成员的文件私有名字不进目录),只可能落到"不存在"。
        target.packageExports.containsKey(member) -> ModuleMember.Hidden(Visibility.Package)
        target.shortNames.containsKey(member) -> ModuleMember.Hidden(Visibility.Private)
        else -> ModuleMember.Missing
    }
}

/**
 * "看不到"的诊断文案,三种原因分开说。[kind] 是名字的种类(函数/类型/结构体/名称)。
 * 只在 [moduleMember] 判不可见时调用。
 */
internal fun Check.moduleAccessMessage(alias: String, target: FileModule, member: String, kind: String): String =
    when (val found = moduleMember(target, member)) {
        is ModuleMember.Visible -> "$alias 未导出$kind $member"
        is ModuleMember.Hidden -> when (found.level) {
            Visibility.Private -> "$alias 未导出$kind $member:它是文件私有的(prv),别的文件访问不到"
            Visibility.Package ->
                "$alias 未导出$kind $member:它是包内可见的(没写 pub),当前文件在包外;要给包外用请在声明处写 pub"
            Visibility.Public -> "$alias 未导出$kind $member"
        }
        ModuleMember.Missing -> "$alias 未导出$kind $member(不存在)"
    }

/** 静态成员对当前文件是否可见:同文件恒可见;跨文件按三级别取舍——`pub` 可见,
 *  包内可见(没写 pub)须同包,`prv` 不可见。级别是成员自身的属性,随 owner 走。 */
internal fun Check.staticMemberVisible(sym: ConstSymbol): Boolean {
    val file = sym.declFile
    if (file == null || file == currentFileKey) return true
    return when ((sym.decl as? StaticValDecl)?.visibility ?: Visibility.Public) {
        Visibility.Public -> true
        Visibility.Package -> samePackage(currentFileKey, file)
        Visibility.Private -> false
    }
}

/** 静态成员"看不到"的诊断文案,两种原因分开说(与 [moduleAccessMessage] 同款措辞)。 */
internal fun Check.staticAccessMessage(owner: String, member: String, sym: ConstSymbol): String {
    val shown = "$owner.$member"
    return when ((sym.decl as? StaticValDecl)?.visibility) {
        Visibility.Private -> "静态成员 $shown 是文件私有的(prv),别的文件访问不到"
        else -> "静态成员 $shown 是包内可见的(没写 pub),当前文件在包外;要给包外用请在声明处写 pub"
    }
}

/**
 * 通配导入层的名字解析:pub 层 + 包内层(装载期已按同包过滤)。两层同名不同来源返回
 * [FileModule.GLOB_CONFLICT],由调用侧点名去写限定式;都不存在返回 null。
 */
internal fun Check.globSymbolName(fm: FileModule, name: String): String? {
    val public = fm.globNames[name]
    val packageLevel = fm.globPackageNames[name]
    return when {
        public == null && packageLevel == null -> null
        packageLevel == null -> public
        public == null -> packageLevel
        // 同名既在 pub 层又在包内层:同包访问者两层都看得到,是冲突;相同则是同一个名字。
        public == packageLevel -> public
        else -> FileModule.GLOB_CONFLICT
    }
}

/** 当前文件经通配看得到的包内可见名字(建议候选池用)。 */
internal fun Check.visibleGlobPackageNames(fm: FileModule): Set<String> = fm.globPackageNames.keys

/** `::` 路径不可达的通用原因。 */
private const val GLOBAL_PATH_GENERIC_REASON = "(别名/子模块/导出名不存在)"

/**
 * 末段所在模块可达、但名字级别不够(没写 pub / prv)时的级别说明——`::` 恒为跨包边,只到 pub;
 * 其余情形(别名、子模块或导出名不存在)返回 null。
 */
internal fun Check.globalAccessReason(path: List<String>): String? {
    if (path.size < 2) return null
    var module = currentRoot()[path[0]]?.key?.let { fileModules[it] } ?: return null
    for (i in 1 until path.size - 1) {
        module = fileModules[module.submodules[path[i]] ?: return null] ?: return null
    }
    if (moduleMember(module, path.last()) is ModuleMember.Visible) return null
    return moduleAccessMessage(path.first(), module, path.last(), "名称") + "(:: 路径只到 pub)"
}

/** 使用点的 `::` 路径不可达文案:模块或名字不存在给通用文案,名字级别不够时说明级别。 */
internal fun Check.globalPathMessage(path: List<String>): String =
    globalAccessReason(path) ?: ":: 路径不可达:${path.joinToString(".")}$GLOBAL_PATH_GENERIC_REASON"

/** 声明处文案的路径与原因(括号里):具名 `use ::` 导入与清单 `[prelude]` 别名共用。 */
internal fun Check.declaredPathDetail(path: List<String>): String =
    path.joinToString(".") + (globalAccessReason(path)?.let { "($it)" } ?: GLOBAL_PATH_GENERIC_REASON)

/** 具名 `use ::` 导入在声明处的 `::` 路径不可达文案。 */
internal fun Check.globalDeclPathMessage(path: List<String>): String =
    ":: 路径不可达:" + declaredPathDetail(path)

/**
 * pub 声明的签名里引用了没写 pub 的用户类型:包外拿得到值却写不出这个类型。点名(可调:
 * --lint pub-signature-visibility=error|warning|ignore)。
 */
internal fun Check.lintPublicSignatures(program: Program) {
    for (decl in program.decls) {
        if (decl !is SharedDecl || decl.exportedVisibility != Visibility.Public) continue
        val file = program.declFiles[decl]
        diagnostics.pushFile(file)
        try { lintPublicSignature(decl, file) } finally { diagnostics.popFile() }
    }
}

/** 单个 pub 声明:沿签名里的类型 AST 找可见性窄于 pub 的用户类型。 */
private fun Check.lintPublicSignature(decl: SharedDecl, file: String?) {
    // 类型 AST → 它在签名里的位置说明
    val sites = mutableListOf<Pair<TypeAst, String>>()
    fun add(t: TypeAst?, where: String) {
        t?.let { sites += it to where }
    }
    when (decl) {
        is FunDecl -> {
            decl.params.forEach { add(it.type, "参数 ${it.name}") }
            add(decl.returnType, "返回位")
        }
        is ConstDecl -> add(decl.type, if (decl is StaticValDecl) "静态成员常量类型" else "常量类型")
        is StructDecl -> decl.fields.forEach { add(it.type, "字段 ${it.name}") }
        is FfiStructDecl -> decl.fields.forEach { add(it.type, "字段 ${it.name}") }
        is VariantTypeDecl -> decl.variants.forEach { add(it.payload, "变体 ${it.name} 的载荷") }
        is ContractDecl -> decl.sigs.forEach { sig ->
            sig.params.forEach { add(it.type, "契约函数 ${sig.name} 的参数 ${it.name}") }
            add(sig.returnType, "契约函数 ${sig.name} 的返回位")
        }
        else -> Unit
    }
    for ((ast, where) in sites) {
        for ((typeName, level) in narrowUserTypes(file, ast)) {
            val how = if (level == Visibility.Private) "文件私有的(prv)" else "包内可见的(没写 pub)"
            reportDiag(
                Diag.PublicSignatureVisibility, ast.span,
                // 非入口文件的声明名是内部名(mN$原名),诊断显示原名。
                "pub 声明 ${decl.name.substringAfter('$')} 的签名($where)引用了${how}类型 $typeName:包外拿得到值却写不出这个类型",
            )
        }
    }
}

/**
 * 类型 AST 里所有可见性窄于 pub 的用户类型(名字,级别)。内建、类型参数、`::` 路径
 * (能到达即是 pub)不算;类型实参一并走。
 */
private fun Check.narrowUserTypes(file: String?, ast: TypeAst): List<Pair<String, Visibility>> {
    val out = mutableListOf<Pair<String, Visibility>>()
    fun walk(t: TypeAst) {
        when (t) {
            is NamedType -> {
                namedUserType(file, t.name)?.let { out += it }
                t.args.forEach { walk(it) }
            }
            is OrType -> { walk(t.ok); walk(t.err) }
            is UnionType -> t.members.forEach { walk(it) }
            is ParenType -> walk(t.inner)
            is PtrType -> walk(t.inner)
            is MutType -> walk(t.inner)
            is SliceType -> walk(t.inner)
            is ArrayType -> walk(t.inner)
            is AddrType -> walk(t.inner)
            is TupleType -> t.fields.forEach { walk(it.type) }
            is FunType -> { t.params.forEach { walk(it) }; t.ret?.let { walk(it) } }
            else -> Unit
        }
    }
    walk(ast)
    return out
}

/**
 * 类型名(源码形)对应的用户类型声明及其可见性;不是用户声明(内建、类型参数)或已是 pub
 * 返回 null。`alias.X` 按目标文件的两册可见面取级别(级别是名字自身的属性,与访问者无关)。
 */
private fun Check.namedUserType(file: String?, name: String): Pair<String, Visibility>? {
    if (name.contains('.')) {
        val dot = name.indexOf('.')
        val target = file?.let { fileModules[it]?.imports?.get(name.substring(0, dot)) }?.let { fileModules[it] } ?: return null
        val member = name.substring(dot + 1)
        val level = when {
            target.exports.containsKey(member) -> Visibility.Public
            target.packageExports.containsKey(member) -> Visibility.Package
            target.shortNames.containsKey(member) -> Visibility.Private
            else -> return null
        }
        return if (level == Visibility.Public) null else member to level
    }
    val internal = file?.let { fileModules[it]?.shortNames?.get(name) } ?: return null
    val decl = declsByInternalName[internal] ?: return null
    return if (decl.exportedVisibility == Visibility.Public) null else name to decl.exportedVisibility
}
