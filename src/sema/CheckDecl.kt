package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.builtin.BuiltinFuncs
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import kotlin.collections.*

/**
 * 声明层检查：注册([registerDecls] 重复名/变体载荷域)、顶层 val 类型推导
 * ([inferConstTypes])、声明体检查([checkDecls])与注解校验。
 * 非局部退出安全在 CheckNonLocal.kt，表 enum 在 CheckEnum.kt，
 * FFI 域在 CheckFfi.kt。类壳与相位驱动见 Check.kt。
 */

/** 声明注册:struct/fun/常量/mark/variant/enum 登记进符号表；重复名与
 *  变体载荷域在此报错。省略类型的顶层 val 先按 Error 占位，类型推导
 *  在 [inferConstTypes] 按声明序回填。 */
internal fun Check.registerDecls(program: Program) {
    // 形参名表(调用点命名实参绑定用):全部 FunDecl 按源名登记(含契约实现)。
    program.decls.filterIsInstance<FunDecl>().forEach { d ->
        funParamNames[d.name] = d.params.map { it.name }
    }
    // 契约实现(限定名函数)延后注册：依赖集合计算完成(铸造路径沿集合解析)。
    val implDecls = mutableListOf<FunDecl>()
    for (decl in program.decls) {
        diagnostics.pushFile(program.declFiles[decl])
            currentFileKey = program.declFiles[decl]
        // (静态成员常量的成员名不是顶层名,不进表——它经 owner 类型访问。)
        if (decl is SharedDecl && decl !is StaticValDecl) declsByInternalName[decl.name] = decl
        try {
            when (decl) {
                is ContractDecl -> registerContract(decl, program)
                is StructDecl -> if (decl.genericParams.isEmpty()) {
                    if (decl.name in structs || decl.name in marks || decl.name in genericStructs ||
                        decl.name in opaques
                    ) {
                        diagnostics.error(Category.Name, decl.span, "重复的结构体 ${decl.name}")
                    }
                    structs[decl.name] = StructSymbol(decl.name, decl.fields, identity = decl.identity).also {
                        it.declSpan = decl.span; it.declFile = program.declFiles[decl]
                    }
                } else {
                    // 泛型 struct 模板:进独立名录,字段在 checkDecls 符号化解析;
                    // 实例化在类型位/构造位触达时按修饰名生成具体声明。
                    if (decl.name in structs || decl.name in marks || decl.name in genericStructs ||
                        decl.name in opaques
                    ) {
                        diagnostics.error(Category.Name, decl.span, "重复的结构体 ${decl.name}")
                    }
                    // 与泛型函数同款:参数必须出现在字段类型里,否则任何实例化都约束不到它。
                    val saved = genericTypeParams
                    genericTypeParams = decl.genericParams.toSet()
                    val fieldTys = try {
                        decl.fields.map { resolveType(it.type) }
                    } finally {
                        genericTypeParams = saved
                    }
                    for (p in decl.genericParams) {
                        if (fieldTys.none { containsVarNamed(it, p) }) {
                            diagnostics.error(
                                Category.Type, decl.span,
                                "泛型参数 $p 未使用(必须出现在字段类型,否则无法约束)",
                            )
                        }
                    }
                    genericStructs[decl.name] = decl
                }

                is FfiStructDecl -> {
                    // ffi struct:C 布局,字段域限 C 可表示类型(8/16/32/64 位整数、f32/f64、
                    // bool、嵌套 ffi struct、可生成隐式视图的普通 struct)。
                    val existing = structs[decl.name] != null || ffiStructs.containsKey(decl.name) ||
                        variantTypes.containsKey(decl.name) || decl.name in opaques
                    if (existing) {
                        diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
                    } else {
                        for (f in decl.fields) {
                            val t = resolveType(f.type)
                            f.sema = t
                            if (t is SemaType.Error) continue
                            if (!ffiFieldOk(t, f.span)) continue
                        }
                        ffiStructs[decl.name] = decl
                    }
                }

                is FunDecl -> {
                    if (decl.isFfi && decl.annotations.any { it.name == "checked" }) {
                        diagnostics.error(Category.Unimplemented, decl.span, "@checked 目前只支持 fun/act 语言内函数")
                    }
                    // 体必需性(函数族统一文法后由 Check 裁决):ffi 外部声明与
                    // @runtime 协议函数可无体,其余声明必须带体(hasBody 区分显式空块)。
                    if (!decl.hasBody && !decl.isFfi && !decl.isRuntime) {
                        diagnostics.error(
                            Category.Syntax, decl.span,
                            "${decl.color.label} 声明必须带函数体(仅 ffi 外部声明与 @runtime 协议函数可省略)",
                        )
                    }
                    // 代码生成档根(RFC §3):ffi(外部符号面含带体实现)、导出面
                    // (pub)与入口 main——注册期顺路标记,闭包沿依赖边闭出来。
                    if (decl.isFfi || decl.visibility == Visibility.Public || decl.name == "main") scheduler?.genRoots?.add(decl)
                    // 参数/返回位注解(逃逸标记):非 ffi 一律点名——逃逸是 ffi
                    // 边界契约,语言内签名无此概念。
                    if (!decl.isFfi &&
                        (decl.params.any { it.annotations.isNotEmpty() } || decl.retAnnotations.isNotEmpty())
                    ) {
                        diagnostics.error(
                            Category.Type, decl.span,
                            "参数/返回位注解(逃逸标记)只对 ffi 签名有意义",
                        )
                    }
                    // env 声明位解析(位置合法性/struct/重名);推断位由 inferEnvDeps 追加。
                    decl.envDeps = parseEnvAnnotation(decl)
                    // @symbol("c_name"):仅 ffi 合法;单个、字符串参数、合法 C 标识符、
                    // 不撞 libc 保留符号(与裸名 ffi 同一理由:LLVM 静默改名后无法链接)。
                    validateSymbolAnnotation(decl, program)
                    if (decl.isFfi) {
                    // JVM 后端上带绑定注解的声明绑的是 Java 方法,不是 C 符号:名字的 C 标识符与 libc
                    // 保留符号两条要求不适用(签名的域同理,见 ffiTypeOkFor)。
                    val jvmBound = backend == lumos.shared.target.Backend.Jvm &&
                        decl.annotations.any { it.name in JVM_BINDING_ANNOTATIONS }
                    // ffi 外部函数:拒绝泛型、契约实现位名;检查参数/返回类型;注册签名,不检查函数体。
                    if (decl.variadic != VariadicSpec.None) {
                        val tailTy = (decl.variadic as? VariadicSpec.Typed)?.type
                        if (tailTy != null) {
                            val resolved = resolveType(tailTy)
                            ffiTypeOkFor(decl, resolved, tailTy.span)
                        }
                    }
                    if (decl.name.contains('.')) {
                        diagnostics.error(Category.Name, decl.span, "ffi 函数不支持契约实现位名: ${decl.name}")
                    } else if (!jvmBound && !C_IDENT_REGEX.matches(decl.name)) {
                        // 名字直译为 C 符号(链接期无转义通道),引号任意名在此收界。
                        diagnostics.error(
                            Category.Name, decl.span,
                            "ffi 函数名直译为 C 符号,必须是合法 C 标识符: ${decl.name}",
                        )
                    } else if (decl.genericParams.isNotEmpty()) {
                        diagnostics.error(Category.Unimplemented, decl.span, "ffi 函数不支持泛型")
                    } else if (!jvmBound && decl.name in BuiltinFuncs.ffiLibcReserved &&
                        !isBuiltinRuntimeSource(program.declFiles[decl])
                    ) {
                        // 与后端固定声明的 libc 符号重名会被 LLVM 静默改名(puts -> puts.1)，
                        // 产生无法链接的声明，在此点名。
                        diagnostics.error(
                            Category.Name, decl.span,
                            "ffi 函数名与 libc 保留符号冲突：${decl.name}，请换一个名字",
                        )
                    } else {
                        val existing = functions[decl.name]
                        if (existing != null && existing !is BuiltinSymbol) {
                            diagnostics.error(Category.Name, decl.span, "重复的函数 ${decl.name}")
                        }
                        // ffi 签名链接语境:&[T, n] 的界链接到同签名的长度参数
                        // (顺序无关,整表先注册再解析)。
                        dynBoundParamScope = decl.params.mapIndexed { i, p -> p.name to i }.toMap()
                        val (params, ret) = try {
                            val ps = decl.params.mapIndexed { i, p ->
                                val ty = resolveType(p.type)
                                ffiTypeOkFor(decl, ty, p.span, isReturn = false)
                                ty
                            }
                            val rt = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
                            ps to rt
                        } finally {
                            dynBoundParamScope = null
                        }
                        ffiTypeOkFor(decl, ret, decl.returnType?.let { it.span } ?: decl.span, isReturn = true)
                        validatePhaseSignature(decl, params, ret)
                        decl.params.forEachIndexed { i, p ->
                            validateDynViewLinkage(params[i], params, p.span)
                        }
                        validateDynViewLinkage(ret, params, decl.returnType?.span ?: decl.span)
                        // 逃逸标记注解:位置规则与指针通道限定(语义见 ownership.md §7)。
                        validateFfiEscapeMarkers(decl, params, ret)
                        // 指针权限注解:readable/writable/notAlias(阶段 2 签名契约,见 pointer-safety.md §3.2)。
                        validateFfiPermissionMarkers(decl, params, ret)
                        // 能力域强制表态:恰好一个域;@normal 签名禁含 *T(防撒谎)。
                        val domains = validateFfiDomain(decl, params, ret)
                        // 外部符号名查重(生效名 = @symbol 参数 ?: 声明名)。
                        val extName = decl.externName ?: decl.name
                        val prev = ffiExternNames.putIfAbsent(extName, decl.span)
                        if (prev != null) {
                            diagnostics.error(
                                Category.Name, decl.span,
                                "ffi 外部符号 $extName 重复(首次出现于 $prev):${decl.name}",
                            )
                        }
                        decl.semaReturnType = ret
                        decl.semaParams = params
                        functions[decl.name] = FunSymbol(
                            decl.name,
                            SemaType.Fun(params, ret, decl.color, decl.returnType.unwrapped is OrType),
                            decl.color,
                            decl.params.map { it.kind },
                            isFfi = true,
                            isVariadic = decl.variadic != VariadicSpec.None,
                            variadicTail = (decl.variadic as? VariadicSpec.Typed)
                                ?.type?.let { resolveType(it) },
                            domains = domains,
                        ).also { it.declSpan = decl.span; it.declFile = program.declFiles[decl]; it.decl = decl }
                    }
                } else if (decl.variadic != VariadicSpec.None) {
                    diagnostics.error(
                        Category.Unimplemented, decl.span,
                        "vararg 尾位只在 ffi 声明中合法(语言内函数元数恒定;接收可变实参推迟)",
                    )
                } else if (decl.isRuntime) {
                    // @runtime 协议函数:符号直译纪律(与 ffi 同)但域是完整 lumos 域;
                    // 无体 = 协议声明(注册签名),带体 = 协议实现(照常检查)。
                    if (decl.name.contains('.')) {
                        diagnostics.error(Category.Name, decl.span, "@runtime 函数不支持契约实现位名: ${decl.name}")
                    } else if (!C_IDENT_REGEX.matches(decl.name)) {
                        diagnostics.error(
                            Category.Name, decl.span,
                            "@runtime 函数符号直译,必须是合法 C 标识符: ${decl.name}",
                        )
                    } else if (decl.genericParams.isNotEmpty()) {
                        diagnostics.error(Category.Unimplemented, decl.span, "@runtime 函数不支持泛型(单态化改名与符号直译冲突)")
                    } else if (decl.name in BuiltinFuncs.ffiLibcReserved) {
                        diagnostics.error(
                            Category.Name, decl.span,
                            "@runtime 函数名与 libc 保留符号冲突：${decl.name}，请换一个名字",
                        )
                    } else {
                        val existing = functions[decl.name]
                        if (existing != null && existing !is BuiltinSymbol) {
                            diagnostics.error(Category.Name, decl.span, "重复的函数 ${decl.name}")
                        }
                        val params = decl.params.map { it.type }.map { resolveType(it) }
                        val ret = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
                        rejectNeverReturn(ret, decl.returnType, decl.span)
                        validatePhaseSignature(decl, params, ret)
                        decl.semaParams = params
                        decl.semaReturnType = ret
                        functions[decl.name] = FunSymbol(
                            decl.name,
                            SemaType.Fun(params, ret, decl.color, decl.returnType.unwrapped is OrType),
                            decl.color,
                            decl.params.map { it.kind },
                            isRuntime = true,
                        ).also { it.declSpan = decl.span; it.declFile = program.declFiles[decl]; it.decl = decl }
                    }
                } else if (decl.name.contains('.')) {
                    // 实现位名仅 fun 颜色合法:def 是编译期函数,act 的效果面与
                    // 契约签名通道不符(统一文法前由文法直接拒绝,现 Check 点名)。
                    if (decl.color != Color.Fun) {
                        diagnostics.error(
                            Category.Name, decl.span,
                            "契约实现位名仅 fun 声明支持: ${decl.name}",
                        )
                    } else {
                        implDecls += decl
                    }
                } else if (decl.genericParams.isEmpty()) {
                    // @runtime(%%path) 路径绑定约束:末段须与函数名一致(裸名与 %% 同指);
                    // 本体是完全普通函数——普通注册 + 内建树注册(符号面派生)。
                    decl.runtimePath?.let { path ->
                        if (path.last() != decl.name || decl.name.contains('.')) {
                            diagnostics.error(
                                Category.Name, decl.span,
                                "@runtime(%%${path.joinToString(".")}) 的路径末段须与函数名一致(得到 ${decl.name})",
                            )
                        }
                        if (decl.genericParams.isNotEmpty()) {
                            diagnostics.error(Category.Unimplemented, decl.span, "@runtime(%%path) 直连函数暂不支持泛型")
                        }
                    }
                    // 预导入别名可被遮蔽:内建符号(BuiltinSymbol)允许用户同名覆盖,
                    // 真内建经 %% 路径恒可达(名字体系期 1:保留名制废除)。
                    // prelude 直连符号(普通 FunSymbol,runtime:// 来源)同款可 shadow。
                    val existing = functions[decl.name]
                    val shadowable = existing is BuiltinSymbol || existing?.declFile?.startsWith("runtime://") == true
                    if ((existing != null && !shadowable) || decl.name in genericFuns) {
                        diagnostics.error(Category.Name, decl.span, "重复的函数 ${decl.name}")
                    }
                    val params = decl.params.map { resolveType(it.type) }
                    val ret = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
                    rejectNeverReturn(ret, decl.returnType, decl.span)
                    validatePhaseSignature(decl, params, ret)
                    decl.semaReturnType = ret
                    decl.semaParams = params
                    functions[decl.name] = FunSymbol(
                        decl.name,
                        SemaType.Fun(params, ret, decl.color, decl.returnType.unwrapped is OrType),
                        decl.color,
                        decl.params.map { it.kind },
                        domains = domainsOf(decl),
                        // 路径绑定函数的 Core/Low 内部名(与用户同名声明不撞 Core 名)。
                        coreName = decl.runtimePath?.let { lumos.builtin.BuiltinPrelude.coreFunName(decl.name) },
                    ).also { sym ->
                        sym.declSpan = decl.span; sym.declFile = program.declFiles[decl]; sym.decl = decl
                        // 路径绑定:%%path 注册进内建树的 runtime 函数面
                        // (路径恒指真身,不受用户 shadow 影响)。
                        decl.runtimePath?.let { path ->
                            lumos.builtin.BuiltinPrelude.pathFuns =
                                lumos.builtin.BuiltinPrelude.pathFuns + (path to sym)
                        }
                    }
                } else {
                    // 泛型函数:签名符号化解析(T → Var),进独立名录;
                    // 调用点走推断通道,体在 checkDecls 做一次符号化检查。
                    if (functions[decl.name]?.let { it !is BuiltinSymbol } == true || decl.name in genericFuns) {
                        diagnostics.error(Category.Name, decl.span, "重复的函数 ${decl.name}")
                    }
                    val saved = genericTypeParams
                    genericTypeParams = decl.genericParams.toSet()
                    try {
                        decl.semaParams = decl.params.map { resolveType(it.type) }
                        decl.semaReturnType = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
                        rejectNeverReturn(decl.semaReturnType ?: SemaType.Unit, decl.returnType, decl.span)
                    } finally {
                        genericTypeParams = saved
                    }
                    validatePhaseSignature(decl, decl.semaParams.orEmpty(), decl.semaReturnType ?: SemaType.Unit)
                    // 泛型参数必须出现在参数或返回类型——否则任何约束位都够不着它。
                    for (p in decl.genericParams) {
                        val used = decl.semaParams.orEmpty().any { containsVarNamed(it, p) } ||
                            containsVarNamed(decl.semaReturnType ?: SemaType.Unit, p)
                        if (!used) {
                            diagnostics.error(
                                Category.Type, decl.span,
                                "泛型参数 $p 未使用(必须出现在参数或返回类型,否则无法约束)",
                            )
                        }
                    }
                    genericFuns[decl.name] = decl
                    }
                }

                is DefConstDecl -> {
                    // 代码生成档根(RFC §3):ffi val(导出常量)与导出面(pub);
                    // @section 保留段的标记在 validateConstExports(消费点)。
                    if (decl.isFfi || decl.visibility == Visibility.Public) scheduler?.genRoots?.add(decl)
                    // 带类型:直接登记。省略类型(顶层 val):先占位,登记遍结束后
                    // 按声明序推导回填——常量之间的引用必须先声明。
                    val ty = decl.type?.let { resolveType(it) } ?: SemaType.Error
                    // 顶层 val 是编译期常量:身份类型是运行时堆对象,装不进常量域。
                    if (identityType(ty)) {
                        diagnostics.error(
                            Category.Name, decl.span,
                            "顶层 val 是编译期常量,身份类型(${TypeDisplay.type(ty)})是运行时对象",
                        )
                    }
                    // @section/@symbol 的校验与生效名查重在 validateConstExports
                    // (注册期之后、注解 def 调用字面化之后)——值可为 def 调用。
                    constants[decl.name] = ConstSymbol(decl.name, ty, decl.value).also {
                        it.declSpan = decl.span; it.declFile = program.declFiles[decl]; it.decl = decl
                    }
                }

                is MarkDecl -> {
                    if (decl.name in marks || decl.name in structs || decl.name in variantTypes ||
                        decl.name in opaques
                    ) {
                        diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
                    }
                    marks[decl.name] = MarkSymbol(decl.name)
                }

                is OpaqueDecl -> registerOpaqueDecl(decl, program)

                is StaticValDecl -> registerStaticMember(decl, program)

                is VariantTypeDecl -> {
                    if (decl.name in variantTypes || decl.name in structs || decl.name in marks ||
                        decl.name in opaques
                    ) {
                        diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
                    }
                    val localNames = mutableSetOf<String>()
                    val vs = decl.variants.mapIndexed { i, v ->
                        // 同类型内不可重名;跨类型同名合法(限定名消歧,裸名引用歧义时点名)。
                        if (!localNames.add(v.name)) {
                            diagnostics.error(Category.Name, v.span, "重复的变体 ${v.name}")
                        }
                        val payload = v.payload?.let { resolveType(it) }
                        // 载荷域:数值标量(任意宽度 2..65536)/bool/char,或对象(string/数组/struct/variant/闭包)。
                        if (payload != null && payload !is SemaType.Error && !payload.isArrayElemAllowed) {
                            diagnostics.error(
                                Category.Unimplemented, v.span,
                                "变体载荷只支持数值标量(任意宽度)/bool/char 或对象(string/数组/struct/variant/闭包)",
                            )
                        }
                        v.semaPayload = payload
                        VariantSymbol(v.name, decl.name, i, payload).also {
                            it.declSpan = v.span; it.declFile = program.declFiles[decl]
                            variants.getOrPut(v.name) { mutableListOf() }.add(it)
                        }
                    }
                    variantTypes[decl.name] = VariantTypeSymbol(decl.name, vs).also {
                        it.declSpan = decl.span; it.declFile = program.declFiles[decl]
                    }
                }

                is EnumDecl -> {
                    if (decl.name in variantTypes || decl.name in structs || decl.name in marks ||
                        decl.name in opaques
                    ) {
                        diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
                    }
                    checkEnumTable(decl)
                }

                is UseDecl -> diagnostics.error(Category.Syntax, decl.span, "use 未展开")
                is UnsupportedDecl -> diagnostics.error(Category.Unimplemented, decl.span, decl.reason)
            }
        } finally {
            diagnostics.popFile()
        }
    }
    // 契约实现延后注册收尾:集合计算(身份铸造归一)完成后,实现按集合解析铸造根。
    computeContractSets(program)
    resolveGenericConstraints(program)
    for (d in implDecls) {
        diagnostics.pushFile(program.declFiles[d])
        try {
            registerImpl(d, program)
        } finally {
            diagnostics.popFile()
        }
    }
    // 可见性 lint:pub 声明的签名引用了没写 pub 的用户类型(全部声明登记之后)。
    lintPublicSignatures(program)
}

/**
 * 静态成员常量登记(`val A.a = …` / `impl A { … }`):owner 必须是同一文件里更早声明的
 * struct / mark / 泛型 struct 模板;成员进 owner 的静态成员表(与实例字段分表——
 * struct 照常按字段构造实例),符号名 `<owner>.<成员>`——Desugar 合成
 * `def.const.<owner>.<成员>`,导出常量与链接期全局按同一名字对账。省略类型的成员
 * 先按 Error 占位,[inferConstTypes] 回填;初值在体检查按期望类型核对(与顶层 val 同一条管线)。
 */
internal fun Check.registerStaticMember(decl: StaticValDecl, program: Program) {
    val shown = "${decl.owner.sourceName()}.${decl.name}"
    fun reject(msg: String) = diagnostics.error(Category.Name, decl.span, msg)
    if (decl.owner.contains('.')) {
        reject("静态成员的 owner 必须是本文件声明的 struct 或 mark(不支持限定路径):${decl.owner}")
        return
    }
    if (!isStaticOwner(decl.owner)) {
        reject("未知的类型 ${decl.owner.sourceName()}:静态成员的 owner 必须是本文件先声明的 struct 或 mark")
        return
    }
    val ownerFile = declsByInternalName[decl.owner]?.let { program.declFiles[it] }
    if (ownerFile != null && ownerFile != program.declFiles[decl]) {
        reject("静态成员 $shown 只能声明在 owner 类型所在的文件(类型声明于别的文件)")
        return
    }
    val members = staticMembers.getOrPut(decl.owner) { mutableMapOf() }
    if (decl.name in members) {
        reject("重复的成员 $shown(静态成员)")
        return
    }
    if (structs[decl.owner]?.fields?.any { it.name == decl.name } == true) {
        reject("重复的成员 $shown:静态成员不能与实例字段同名")
        return
    }
    val ty = decl.type?.let { resolveType(it) } ?: SemaType.Error
    if (identityType(ty)) {
        reject("静态成员是编译期常量,身份类型(${TypeDisplay.type(ty)})是运行时对象")
    }
    if (ty is SemaType.Mark) {
        reject("标记不能作为静态成员值,请用 val 参数传递")
    }
    // 代码生成档根(RFC §3):ffi val(导出常量)与导出面(pub),与顶层 val 同纪律。
    if (decl.isFfi || decl.visibility == Visibility.Public) scheduler?.genRoots?.add(decl)
    members[decl.name] = ConstSymbol(decl.constName, ty, decl.value).also {
        it.declSpan = decl.span; it.declFile = program.declFiles[decl]; it.decl = decl
    }
}

/** 常量省略类型:按声明序推导回填(后声明的常量可引用先声明的)。顶层 val 与静态成员
 *  常量同一条序——`val K2 = A.a + 1` 与 `val A.b = K + 1` 都只允许引用更早的声明。 */
internal fun Check.inferConstTypes(program: Program) {
    val order = program.decls.filterIsInstance<ConstDecl>()
    val ranks = java.util.IdentityHashMap<ConstDecl, Int>()
    order.forEachIndexed { i, d -> ranks[d] = i }
    constRanks = ranks
    for (decl in order) {
        diagnostics.pushFile(program.declFiles[decl])
            currentFileKey = program.declFiles[decl]
        try {
            if (decl.type == null) {
                // 判空在语境设置之前(原 `?: continue` 在设置后跳过恢复——
                // inConstInit 泄漏到后续常量推导,窗口化顺手修复)。
                val value = decl.value as? StandardExpr ?: continue
                // 静态成员的登记可能已失败(owner 未知等,已点名):没有符号可回填。
                val member = if (decl is StaticValDecl) constSymbolOf(decl) ?: continue else null
                val saved = saveCtx()
                val savedFlow = enterIsolatedFlow()
                var inferred: SemaType
                try {
                    currentColor = Color.Def
                    inConstInit = true
                    currentConstDecl = decl
                    inferringConst = decl
                    inferred = expr(value)
                } finally {
                    inferringConst = null
                    exitIsolatedFlow(savedFlow)
                    restoreCtx(saved)
                }
                // 常量是编译期值:整型伪值即刻按梯子凝固(def 求值要具体类型)。
                if (inferred is SemaType.PseudoInt) {
                    val target = ladderOf(inferred.value, inferred.sign)
                    materializeExpr(value, target)
                    inferred = target
                }
                decl.semaType = inferred
                when (decl) {
                    is DefConstDecl -> constants[decl.name] = ConstSymbol(decl.name, inferred, decl.value).also {
                        it.declSpan = decl.span; it.declFile = program.declFiles[decl]; it.decl = decl
                        it.linked = decl.linked
                    }
                    is StaticValDecl -> member?.let {
                        // 与顶层 val 同款:推导完成后以带类型的符号替换占位符号。
                        // 推导出 mark 的静态成员点名:标记只能经 val 参数传递,不作常量值。
                        if (inferred is SemaType.Mark) {
                            diagnostics.error(
                                Category.Alias, decl.span,
                                "标记不能作为静态成员值 ${decl.owner.sourceName()}.${decl.name},请用 val 参数传递",
                            )
                        }
                        staticMembers[decl.owner]?.set(decl.name, ConstSymbol(decl.constName, inferred, decl.value).also { sym ->
                            sym.declSpan = decl.span; sym.declFile = program.declFiles[decl]; sym.decl = decl
                            sym.linked = decl.linked
                        })
                    }
                }
            } else {
                // 带类型:登记期类型已知,初值在体检查按期望类型核对。
                decl.semaType = constSymbolOf(decl)?.type
            }
        } finally {
            diagnostics.popFile()
        }
    }
}

/**
 * 顶层 val 前缀修饰的消费(§2.1):@section 段与 @symbol 生效名的校验/查重。
 * 从注册期挪到注解 def 调用字面化之后——值可为 def 调用(动态段名/符号名),
 * 此时按字面量直读。ffi 函数的 extern 名已在注册期入表,此处同表查重。
 */
internal fun Check.validateConstExports(program: Program) {
    for (decl in program.decls) {
        if (decl !is ConstDecl) continue
        // @section 保留段:段内的声明是代码生成档根(段被链接器保留,
        // 与引用无关;docs/pipeline.md §3 取外部可达面的段成员)。
        if (decl.modifiers.any { it.name == "section" }) scheduler?.genRoots?.add(decl)
        diagnostics.pushFile(program.declFiles[decl])
        try {
            validateConstModifiers(decl)
            // ffi val 导出常量:符号直译(生效名 = @symbol 参数 ?: 声明名),
            // 与 ffi 函数同表查重;libc 保留符号同纪律拦截。
            if (decl.isFfi) {
                val ext = decl.externName ?: decl.name
                if (!C_IDENT_REGEX.matches(ext)) {
                    diagnostics.error(
                        Category.Name, decl.span,
                        "ffi val 常量符号直译,必须是合法 C 标识符: $ext",
                    )
                } else if (ext in BuiltinFuncs.ffiLibcReserved &&
                    !isBuiltinRuntimeSource(program.declFiles[decl])
                ) {
                    diagnostics.error(Category.Name, decl.span, "ffi val 常量符号与 libc 保留符号冲突: $ext")
                } else {
                    val prev = ffiExternNames.putIfAbsent(ext, decl.span)
                    if (prev != null) {
                        diagnostics.error(
                            Category.Name, decl.span,
                            "ffi 外部符号 $ext 重复(首次出现于 $prev):${decl.name}",
                        )
                    }
                }
            }
        } finally {
            diagnostics.popFile()
        }
    }
}

internal fun Check.checkDecls(program: Program) {
    // 体检查的调度器驱动(RFC §6 切片 3):检查档根 = 全部用户声明,每个
    // 声明沿 ensure 通道拉到 BodyChecked——注解 def 拉取与全量循环同通道,
    // phase 去重吸收拉取过的声明(原 annotationPulled 旁路删除)。
    for (decl in program.decls) ensureBodyChecked(decl)
}

/** 单个声明的体检查工作(checkDecls 循环体的分派;ensure 通道的执行端)。 */
internal fun Check.checkDeclBody(decl: Decl) {
    when (decl) {
        is StructDecl -> validateTypeAnnotations(decl.annotations, "struct")
        is FfiStructDecl -> validateTypeAnnotations(decl.annotations, "struct")
        is ContractDecl -> validateTypeAnnotations(decl.annotations, "contract")
        is VariantTypeDecl -> validateTypeAnnotations(decl.annotations, "variant")
        is EnumDecl -> validateTypeAnnotations(decl.annotations, "enum")
        is MarkDecl -> validateTypeAnnotations(decl.annotations, "mark")
        is OpaqueDecl -> checkOpaqueDecl(decl)
        else -> Unit
    }
    when (decl) {
        is FfiStructDecl -> {
            validateFfiStructViews(decl)
        }

                is StructDecl -> {
                    if (decl.genericParams.isEmpty()) {
                        decl.fields.forEach {
                            val t = resolveType(it.type)
                            it.sema = t
                            if (t is SemaType.Or) {
                                diagnostics.error(
                                    Category.Unimplemented,
                                    it.span,
                                    "Result 字段布局尚未实现；请先使用局部变量或参数保存 Result"
                                )
                            }
                            // 标量字段域:所有数值类型(i2..u65536 / f32/f64)、char/bool、
                            // ffi struct(内联 C 字节)与不透明外部类型(指针宽度的外来标记)平等合法;
                            // 对象字段另行处理。
                            val scalarFieldOk = t == SemaType.Char || t == SemaType.Bool || t == SemaType.Tribool ||
                                t is SemaType.Bits || t is SemaType.FfiStruct || t is SemaType.Opaque
                            if (!scalarFieldOk && !t.isObjType && t !is SemaType.Error &&
                                t !is SemaType.Or
                            ) {
                                diagnostics.error(
                                    Category.Unimplemented, it.span,
                                    "struct 字段当前仅支持数值类型/char/bool 或对象",
                                )
                            }
                        }
                    } else {
                        // 泛型模板字段符号化解析(T → Var),实例化时按绑定替换。
                        val saved = genericTypeParams
                        genericTypeParams = decl.genericParams.toSet()
                        try {
                            decl.fields.forEach {
                                it.sema = resolveType(it.type)
                                if (it.sema?.containsPhaseInt == true) {
                                    diagnostics.error(Category.Type, it.span, "泛型 struct 模板字段不能包含编译期整数")
                                }
                            }
                        } finally {
                            genericTypeParams = saved
                        }
                    }
                }
                is FunDecl -> if (decl.isFfi && decl.body.stmts.isEmpty()) {
                    // ffi 外部声明:无函数体需检查;聚合参数/返回在此校验隐式视图
                    // (registerDecls 时 struct 字段尚未解析)。类型取已解析的
                    // semaParams——重新解析会丢掉 &[T, n] 的签名链接语境。
                    decl.params.forEachIndexed { i, p ->
                        rejectFfiInoutParam(decl, p)
                        val t = decl.semaParams?.getOrNull(i) ?: SemaType.Error
                        if (t is SemaType.Struct && !ffiViewOk(t.name)) {
                            diagnostics.error(
                                Category.Unimplemented, p.span,
                                "ffi 参数类型 struct ${t.name} 无法生成 C 视图：${ffiViewBlocker(t.name) ?: "字段不可用 C 表示"}",
                            )
                        }
                    }
                    val rt = decl.semaReturnType
                    if (rt is SemaType.Struct && !ffiViewOk(rt.name)) {
                        diagnostics.error(
                            Category.Unimplemented, decl.span,
                            "ffi 返回类型 struct ${rt.name} 无法生成 C 视图：${ffiViewBlocker(rt.name) ?: "字段不可用 C 表示"}",
                        )
                    }
                    // JVM 后端的绑定(@jvmStatic/@jvmMethod/@jvmNew):描述符与上面的签名逐项对上后回填到声明。
                    decl.jvmBinding = jvmBindingOf(decl)
                } else {
                    rejectJvmBindings(decl.annotations, if (decl.isFfi) "带体的 ffi 声明" else "普通函数")
                    if (decl.genericParams.isEmpty()) checkFun(decl) else checkGenericFun(decl)
                }
                is ConstDecl -> {
                    // 静态成员的登记可能已失败(owner 未知等,已点名):初值不再检查。
                    val sym = if (decl is StaticValDecl) constSymbolOf(decl) ?: return else null
                    // lenient 装载下初值可能缺失/残缺:降级为诊断而非硬抛,
                    // 不拖垮其余声明的检查。
                    val v = decl.value as? StandardExpr
                    if (v == null) {
                        diagnostics.error(Category.Syntax, decl.span, "常量初值缺失（语法错误）")
                    } else {
                        // 语境窗口:初值在 def 域检查,窗口外做凝固/回填(与
                        // inferConstTypes 同序,语义零变化)。
                        val saved = saveCtx()
                        val savedFlow = enterIsolatedFlow()
                        val constTy = sym?.type ?: constants[decl.name]!!.type
                        if (constTy is SemaType.PhaseInt && (decl.isFfi || decl.linked)) {
                            diagnostics.error(
                                Category.Type, decl.span,
                                "FFI/链接期常量不能使用编译期整数类型，请显式物化为定宽整数",
                            )
                        }
                        var ty: SemaType
                        try {
                            currentColor = Color.Def
                            inConstInit = true
                            currentConstDecl = decl
                            ty = expr(v, expected = constTy)
                        } finally {
                            exitIsolatedFlow(savedFlow)
                            restoreCtx(saved)
                        }
                        // 链接期分级回填到符号(引用点门禁/折叠通道读数)。
                        (sym ?: constants[decl.name])?.linked = decl.linked
                        // 无标注常量的占位 Error 或伪值:按登记类型/梯子凝固。
                        if (ty is SemaType.PseudoInt) {
                            val target = if (constTy is SemaType.Bits && constTy.arith != NumArith.Float) constTy else ladderOf(ty.value, ty.sign)
                            materializeExpr(v, target)
                            ty = target
                        }
                        decl.semaType = constTy
                        expect(decl.value.span, constTy, ty)
                        // 链接期档的初值形状:常量表达式(&函数地址/字面量/数组/
                        // 引用其他链接期常量)——运行期成分(调用等)留到全局
                        // 运行期初始化通道实施后放开。
                        if (decl.linked) {
                            validateLinkedConstShape(decl, v)
                            // 链接期数组常量落裸 [N x T] 布局:必须定长(动态界是
                            // 托管元数据,与裸布局不兼容)。
                            fun fixedArray(t: SemaType): Boolean = when (t) {
                                is SemaType.Array -> t.size != null && t.dynBound == null && fixedArray(t.elem)
                                else -> true
                            }
                            if (!fixedArray(constTy)) {
                                diagnostics.error(
                                    Category.Type, decl.span,
                                    "链接期常量 ${decl.name} 的数组必须定长(裸布局与动态界不兼容)",
                                )
                            }
                        }
                        // ffi val 导出常量要落成 LLVM 全局的常量初始化式,当前支持
                        // 整/浮/bool/char/string 标量、函数地址(*fn,链接期档)
                        // 与定长数组(同规则元素,可嵌套);
                        // struct 与动态数组的常量初始化通道尚未实施。
                        if (decl.isFfi && !sectionConstTypeOk(constTy)) {
                            diagnostics.error(
                                Category.Unimplemented, decl.span,
                                "ffi val 常量暂只支持标量、函数地址与定长数组:${decl.name} 是 ${TypeDisplay.type(constTy)}",
                            )
                        }
                    }
                }

        else -> Unit
    }
}

/**
 * ffi 视图的界链接校验:&[T, n] 引用的长度参数 n 必须存在且为 i32;
 * 动态界不得落在托管位(裸数组/嵌套结构)。
 */
internal fun Check.validateDynViewLinkage(ty: SemaType, paramTypes: List<SemaType>, span: Span) {
    rejectMisplacedDynArray(ty, span)
    fun checkBound(t: SemaType) {
        val arr = t.viewArray ?: return
        val bound = arr.dynBound as? DynBound.Ffi ?: return
        val nTy = paramTypes.getOrNull(bound.index)
        if (nTy != SemaType.I32) {
            diagnostics.error(
                Category.Type, span,
                "视图 ${TypeDisplay.type(t)} 的长度参数 ${bound.name} 必须是 i32${if (nTy != null) "(得到 ${TypeDisplay.type(nTy)})" else ""}",
            )
        }
    }
    checkBound(ty)
}

/** 声明返回位的 never(v1 点名拒绝):never 无值,语言内函数体无法构造
 *  (fail 只在 T or E 契约内合法);发散语义由 T or E 的 fail 表达承担。
 *  类型位与 lambda 推断不在此列(fun() -> never 函数值类型合法)。 */
internal fun Check.rejectNeverReturn(ret: SemaType, ast: TypeAst?, span: Span) {
    if (ret == SemaType.Never) {
        diagnostics.error(
            Category.Unimplemented, ast?.span ?: span,
            "返回类型 never v1 不开放(never 无值,函数体无法构造;发散用 T or E 的 fail)",
        )
    }
}

/** 逃逸标记注解名校验表(ffi 签名的参数/返回位;语义见 docs/ownership.md §7)。 */
private val ESCAPE_ANNOTATIONS = setOf("esc", "own", "end", "borrow")

/** 指针权限注解名(ffi 签名参数位;语义见 docs/pointer-safety.md §3.2)。
 *  readable=被调方只读、writable=被调方可写(隐含 readable)、notAlias=实参不得与其他实参别名。 */
internal val PERMISSION_ANNOTATIONS = setOf("readable", "writable", "notAlias")

/**
 * ffi 签名的指针权限注解校验(阶段 2,签名契约):
 * - 位置:权限只对 ffi 参数位有意义,返回位拒绝——权限陈述的是「被调方如何
 *   访问实参指向的数据」,返回值没有这一维度;
 * - 类型:只对指针通道(*T / &T)有意义——非指针参数无权权限;
 * - 互斥:readable 与 writable 冲突(同一槽只陈述一个访问模式);notAlias 可与
 *   readable/writable 并存(访问模式与别名性正交);
 * - 与逃逸标记组合:readable/writable 与 esc/own/borrow 正交(访问模式 vs 所有权);
 *   notAlias 与 esc/own **冲突**——逃逸(所有权转移)后 C 侧可长期留存实参,后续
 *   可能与其他留存引用/后续调用实参别名,「本调用点不与其它实参别名」的承诺无法
 *   跨调用静态维持,点名拒绝(未证明不是失败证明)。
 */
internal fun Check.validateFfiPermissionMarkers(decl: FunDecl, params: List<SemaType>, ret: SemaType) {
    decl.params.forEachIndexed { i, p ->
        val markers = p.annotations.filter { it.name in PERMISSION_ANNOTATIONS }
        if (markers.isEmpty()) return@forEachIndexed
        markers.filter { it.args.isNotEmpty() || it.values.isNotEmpty() }.forEach {
            diagnostics.error(Category.Syntax, it.span, "权限注解 @${it.name} 不接受参数")
        }
        if (params[i] !is SemaType.Ptr && params[i] !is SemaType.Addr && params[i] !is SemaType.Error) {
            diagnostics.error(
                Category.Type, p.type.span,
                "权限注解 @${markers.first().name} 只对指针通道(&T 或 *T)有意义:参数 ${p.name} 的类型是 ${TypeDisplay.type(params[i])}",
            )
        }
        val modes = markers.filter { it.name == "readable" || it.name == "writable" }
        if (modes.size > 1) {
            diagnostics.error(
                Category.Type, modes[1].span,
                "参数 ${p.name} 的 @readable 与 @writable 冲突(只能选一个访问模式)",
            )
        }
        // notAlias 与逃逸标记(esc/own 所有权转移)冲突:逃逸后 C 侧可留存实参,
        // notAlias 的「不与其它实参别名」承诺无法跨调用维持,点名拒绝。
        if (markers.any { it.name == "notAlias" }) {
            val escape = p.annotations.firstOrNull { it.name == "esc" || it.name == "own" }
            if (escape != null) {
                diagnostics.error(
                    Category.Type, escape.span,
                    "参数 ${p.name} 的 @notAlias 与 @${escape.name} 冲突:逃逸后 C 侧可留存实参," +
                        "别名性承诺无法跨调用维持(用 @borrow 保持借用语义)",
                )
            }
        }
    }
    val retMarkers = decl.retAnnotations.filter { it.name in PERMISSION_ANNOTATIONS }
    if (retMarkers.isNotEmpty()) {
        diagnostics.error(
            Category.Type, retMarkers.first().span,
            "权限注解 @${retMarkers.first().name} 只对 ffi 参数位有意义(返回位无被调方访问实参的概念;逃逸用 @own/@end/@borrow)",
        )
    }
}

/**
 * ffi 签名的逃逸标记校验(原类型携带形态的注解化):
 * - 参数位:esc(开 ESC 窗)/own(开 OWN 窗)/borrow(显式默认);end 只属返回位;
 * - 返回位:own(记录已逃逸)/end(关窗)/borrow(显式默认);esc 只属参数位;
 * - 每槽至多一个标记;标记只对指针通道(&T 或 *T)有意义。
 */
internal fun Check.validateFfiEscapeMarkers(decl: FunDecl, params: List<SemaType>, ret: SemaType) {
    fun validate(
        modifiers: List<Modifier>,
        position: String,
        slot: String,
        typeName: SemaType,
        allowed: Set<String>,
        typeSpan: Span,
    ) {
        val markers = modifiers.filter { it.name in ESCAPE_ANNOTATIONS }
        modifiers.filter { it.name !in ESCAPE_ANNOTATIONS && it.name !in PERMISSION_ANNOTATIONS }.forEach {
            diagnostics.error(Category.Syntax, it.span, "未知的逃逸标记注解 @${it.name}(只有 esc/own/end/borrow;指针权限用 @readable/@writable/@notAlias)")
        }
        if (markers.size > 1) {
            diagnostics.error(
                Category.Type, markers[1].span,
                "$slot 只能有一个逃逸标记(得到 ${markers.joinToString("/")})",
            )
        }
        markers.firstOrNull()?.let { m ->
            if (m.args.isNotEmpty()) {
                diagnostics.error(Category.Syntax, m.span, "逃逸标记 @${m.name} 不接受参数")
            }
            if (m.name !in allowed) {
                diagnostics.error(
                    Category.Type, m.span,
                    "逃逸标记 @${m.name} 不能用于$position($position 只支持 ${allowed.joinToString("/")})",
                )
            }
            if (typeName !is SemaType.Ptr && typeName !is SemaType.Addr && typeName !is SemaType.Error) {
                diagnostics.error(
                    Category.Type, typeSpan,
                    "逃逸标记只对指针通道(&T 或 *T)有意义:$slot 的类型是 ${TypeDisplay.type(typeName)}",
                )
            }
        }
    }
    decl.params.forEachIndexed { i, p ->
        validate(p.annotations, "参数位", "参数 ${p.name}", params[i], setOf("esc", "own", "borrow"), p.type.span)
    }
    validate(
        decl.retAnnotations, "返回位", "返回值", ret,
        setOf("own", "end", "borrow"), decl.returnType?.span ?: decl.span,
    )
}

/**
 * 校验 `@symbol("c_name")` 注解:仅 ffi 函数合法(外部符号名覆盖);
 * 单个、字符串参数、合法 C 标识符。外部名查重在 ffi 注册分支(生效名
 * = @symbol 参数 ?: 声明名,与无注解 ffi 同表)。
 */
internal fun Check.validateSymbolAnnotation(decl: FunDecl, program: Program) {
    val mods = decl.annotations.filter { it.name == "symbol" }
    if (!decl.isFfi && mods.isNotEmpty()) {
        diagnostics.error(Category.Syntax, mods.first().span, "@symbol 只对 ffi 函数有意义")
    }
    if (mods.size > 1) {
        diagnostics.error(Category.Syntax, mods[1].span, "函数 ${decl.name} 只能有一个 @symbol")
    }
    mods.firstOrNull()?.let { m ->
        if (m.values.size != 1) {
            diagnostics.error(Category.Syntax, m.span, "@symbol 需要恰一个字符串符号名参数:@symbol(\"_start\")")
        }
        val ext = m.constString
        if (ext == null) {
            diagnostics.error(Category.Syntax, m.span, "@symbol 需要符号名字符串参数:@symbol(\"_start\")")
        } else if (!C_IDENT_REGEX.matches(ext)) {
            diagnostics.error(Category.Syntax, m.span, "@symbol 的符号名必须是合法 C 标识符: $ext")
        } else if (ext in BuiltinFuncs.ffiLibcReserved && !isBuiltinRuntimeSource(program.declFiles[decl])) {
            diagnostics.error(Category.Name, m.span, "@symbol 的符号名与 libc 保留符号冲突: $ext")
        }
    }
}

/**
 * 链接期常量初值的形状校验:常量表达式(函数地址/标量字面量/字符串/数组
 * 组合/括号/引用其他链接期常量)。其余形态(函数调用、运算、bitcast 等)
 * 是运行期成分,点名拒绝——全局运行期初始化通道未实施。
 */
internal fun Check.validateLinkedConstShape(decl: ConstDecl, e: Expr) {
    val ok = when (e) {
        is FnAddrExpr -> true
        is IntLit, is FloatLit, is BoolLit, is TriboolLit, is CharLit, is StringLit -> true
        is ArrayLit -> e.elements.all { linkedConstShapeOk(it) }
        is GroupExpr -> linkedConstShapeOk(e.inner)
        else -> linkedConstRef(e)
    }
    if (!ok) {
        diagnostics.error(
            Category.Unimplemented, e.span,
            "链接期常量 ${decl.name} 的初值只支持 &函数地址、字面量与数组组合(运行期成分的全局初始化未实施)",
        )
    }
}

private fun linkedConstShapeOk(e: Expr): Boolean = when (e) {
    is FnAddrExpr -> true
    is IntLit, is FloatLit, is BoolLit, is TriboolLit, is CharLit, is StringLit -> true
    is ArrayLit -> e.elements.all { linkedConstShapeOk(it) }
    is GroupExpr -> linkedConstShapeOk(e.inner)
    else -> linkedConstRef(e)
}

/** 对其他链接期常量的引用:名字引用(顶层 val),或 Check 重写成名字引用的限定形态
 *  (`alias.K` 模块常量、`T.k` 静态成员——receiver 承载常量符号)。 */
private fun linkedConstRef(e: Expr): Boolean {
    val carrier = when (e) {
        is NameExpr -> e
        is FieldExpr -> if (e.asNameRef) e.receiver as? NameExpr else null
        else -> null
    } ?: return false
    return (carrier.symbol as? ConstSymbol)?.linked == true
}

/** `@section` 常量的元素类型:整/浮/bool/char 标量、函数地址(`*fn`,
 *  链接期档),或定长数组嵌套(同规则)。 */
private fun sectionConstElemOk(t: SemaType): Boolean = when (t) {
    is SemaType.Bits, is SemaType.Bool, is SemaType.Tribool, is SemaType.Char -> true
    is SemaType.Addr -> t.elem is SemaType.Fun
    is SemaType.Array -> t.size != null && t.dynBound == null && sectionConstElemOk(t.elem)
    else -> false
}

/** `@section` 常量的顶层类型:标量(含 string)、函数地址(`*fn`,链接期档)
 *  或定长数组(元素过 sectionConstElemOk)。 */
private fun sectionConstTypeOk(t: SemaType): Boolean = when {
    t is SemaType.Error -> true // 错误已报,不再追加诊断
    t is SemaType.Bits || t is SemaType.Bool || t is SemaType.Tribool || t is SemaType.Char || t is SemaType.Str -> true
    t is SemaType.Addr -> t.elem is SemaType.Fun
    t is SemaType.Array -> t.size != null && t.dynBound == null && sectionConstElemOk(t.elem)
    else -> false
}

/**
 * 校验常量声明(顶层 val 与静态成员常量)的前缀修饰:接受 `@section(".seg")` 与
 * `@symbol("c_name")`,两者都以 `ffi val` 为前提——ffi val 承担导出与
 * 保留,@section 仅改段、@symbol 仅改名。
 */
internal fun Check.validateConstModifiers(decl: ConstDecl) {
    val sections = decl.modifiers.filter { it.name == "section" }
    val symbols = decl.modifiers.filter { it.name == "symbol" }
    decl.modifiers.filter { it.name != "section" && it.name != "symbol" && it.name != "when" }.forEach {
        diagnostics.error(Category.Syntax, it.span, "未知的常量修饰 @${it.name}(顶层 val 支持 @section/@symbol)")
    }
    if (sections.size > 1) {
        diagnostics.error(Category.Syntax, sections[1].span, "常量 ${decl.name} 只能有一个 @section")
    }
    if (symbols.size > 1) {
        diagnostics.error(Category.Syntax, symbols[1].span, "常量 ${decl.name} 只能有一个 @symbol")
    }
    if (sections.isNotEmpty() && !decl.isFfi) {
        diagnostics.error(
            Category.Syntax, sections.first().span,
            "@section 只修饰 ffi val(放置以导出为前提:ffi val 承担导出与保留)",
        )
    }
    symbols.firstOrNull()?.let { m ->
        if (!decl.isFfi) {
            diagnostics.error(Category.Syntax, m.span, "@symbol 只修饰 ffi 声明(ffi val/ffi fun)")
        }
        if (m.values.size != 1) {
            diagnostics.error(Category.Syntax, m.span, "@symbol 需要恰一个字符串符号名参数:@symbol(\"c_name\")")
        }
        val ext = m.constString
        if (ext == null) {
            diagnostics.error(Category.Syntax, m.span, "@symbol 需要符号名字符串参数:@symbol(\"c_name\")")
        } else if (!C_IDENT_REGEX.matches(ext)) {
            diagnostics.error(Category.Syntax, m.span, "@symbol 的符号名必须是合法 C 标识符: $ext")
        }
    }
    sections.firstOrNull()?.let { m ->
        if (m.values.size != 1) {
            diagnostics.error(Category.Syntax, m.span, "@section 需要恰一个段名字符串参数:@section(\".boot\")")
        }
        val name = m.constString
        if (name == null) {
            diagnostics.error(Category.Syntax, m.span, "@section 需要段名字符串参数:@section(\".boot\")")
        } else if (!name.matches(Regex("[A-Za-z0-9._-]+"))) {
            diagnostics.error(
                Category.Syntax, m.span,
                "@section 段名含非法字符(允许字母/数字/._-):\"$name\"",
            )
        }
        // 命名参数:只认 sealed(折常量后须为布尔——true/false 经预导入常量
        // 解析),重复与未知名均点名。
        m.named.groupBy { it.name }.filterValues { it.size > 1 }.keys.forEach { dup ->
            diagnostics.error(Category.Syntax, m.span, "@section 的命名参数 $dup 重复")
        }
        m.named.forEach { na ->
            when (na.name) {
                "sealed" -> {
                    val b = constEval(na.value, "@section sealed") as? ConstVal.B
                    if (b == null) {
                        diagnostics.error(Category.Syntax, na.span, "@section 的 sealed 只接受 true/false")
                    }
                }
                else -> diagnostics.error(Category.Syntax, na.span, "@section 未知的命名参数 ${na.name}(现有:sealed)")
            }
        }
    }
}

/**
 * sealed 段的封闭性检查(全程序一遍,checkDecls 之后)。
 * 站点 = 注解来源(origin 非 null 为块头,同块共享;null 为声明自身):
 * 块是 sealed 的一次贡献——块内 N 个常量不互斥;段被某站点 sealed 后,
 * 其他站点的任何贡献(含再次 sealed)在贡献点点名拒绝。
 */
internal fun Check.checkSealedSections(program: Program) {
    data class Contribution(
        val site: String,
        val siteSpan: Span,
        val file: String?,
        val declName: String,
        val span: Span,
        val sealed: Boolean,
    )

    val bySection = linkedMapOf<String, MutableList<Contribution>>()
    for (decl in program.decls.filterIsInstance<ConstDecl>()) {
        val m = decl.modifiers.firstOrNull { it.name == "section" } ?: continue
        val sec = m.constString ?: continue
        val file = program.declFiles[decl]
        val siteSpan = m.origin ?: m.span
        bySection.getOrPut(sec) { mutableListOf() } += Contribution(
            site = "$file§$siteSpan",
            siteSpan = siteSpan,
            file = file,
            declName = decl.name,
            span = m.span,
            sealed = m.named.any { it.name == "sealed" && (it.value as? BoolLit)?.value == true },
        )
    }
    for ((sec, contribs) in bySection) {
        val seals = contribs.filter { it.sealed }.distinctBy { it.site }
        if (seals.isEmpty()) continue
        val seal = seals.first()
        val at = seal.file?.let { "$it:" } ?: ""
        seals.drop(1).forEach { extra ->
            diagnostics.error(
                Category.Name, extra.span,
                "段 \"$sec\" 已被 sealed @section 封闭(封闭点 $at${seal.siteSpan}),此处再次封闭",
            )
        }
        for (c in contribs) {
            if (c.site != seal.site) {
                diagnostics.error(
                    Category.Name, c.span,
                    "段 \"$sec\" 已由 sealed @section 封闭(封闭点 $at${seal.siteSpan}),常量 ${c.declName} 不能再加入该段",
                )
            }
        }
    }
}

/** 结构体注解已接入 AST;具体语义尚未开放时不得静默忽略。 */
internal fun Check.validateTypeAnnotations(annotations: List<Modifier>, kind: String) {
    for (a in annotations) {
        diagnostics.error(Category.Unimplemented, a.span, "$kind 注解 @${a.name} 尚未实施")
    }
}

/** 校验声明 / lambda 的前缀修饰：未知报错，`inline` 记录策略但暂未实现，给出警告。 */
internal fun Check.validateAnnotations(annotations: List<Modifier>) {
    // 块形式对注解逐一裁决:能力域、@mem、@when 与 @env 支持块(语义即批量并入);
    // 其余注解来自块头(origin 非 null)时点名拒绝——块语法对所有注解开放,
    // 块适配性由各注解的校验负责。
    val blockCapable = BLOCK_ANNOTATIONS
    for (a in annotations) {
        if (a.origin != null && a.name !in blockCapable) {
            diagnostics.error(Category.Syntax, a.span, "注解 @${a.name} 不支持块形式(请标注在单个声明上)")
        }
        // 命名参数:@section 的封段参数;@jvmMethod 的 interface = true(形态在 jvmBindingOf 核对)。
        // @env 的实参形态由 parseEnvAnnotation 统一核对(含泛型函数)。
        if (a.named.isNotEmpty() && a.name != "section" && a.name != "env" && a.name !in JVM_BINDING_ANNOTATIONS) {
            diagnostics.error(Category.Syntax, a.named.first().span, "注解 @${a.name} 不接受命名参数")
        }
        when (a.name) {
            "inline" -> diagnostics.warning(
                Category.Unimplemented, a.span,
                "@inline 已记为强制内联策略；强制内联尚未实现，本次未内联",
            )

            "runtime" -> {}
            // @checked:fun/act 的算术值域证明与检查消除；放置限制在 checkFun/lambdaExpr。
            "checked" -> {}
            // @requires(cond):@checked 的前置条件契约；恰一个布尔表达式,
            // 类型与放置校验在 checkFun(需要参数作用域)。
            "requires" -> if (a.values.size != 1) {
                diagnostics.error(
                    Category.Syntax, a.span,
                    "@requires 需要恰一个布尔表达式(@requires(x >= 0 && x < 100))",
                )
            }
            // @ensures(cond):@checked 的后置条件契约;result 名字指返回值,
            // 类型与放置校验在 checkFun(需要 result:返回类型 作用域)。
            "ensures" -> if (a.values.size != 1) {
                diagnostics.error(
                    Category.Syntax, a.span,
                    "@ensures 需要恰一个布尔表达式(@ensures(result >= 0))",
                )
            }
            // @noautofail:fun 上禁用自动失败传播(放置校验在 checkFun/checkGenericFun)。
            "noautofail" -> {}
            // @when(条件):条件编译(§2);剪枝在 check() 入口,这里只查参数形态。
            "when" -> if (a.values.size != 1) {
                diagnostics.error(
                    Category.Syntax, a.span,
                    "@when 需要恰一个条件表达式(判据:%%manifest.arch/env 与字符串字面量的比较)",
                )
            }
            // @symbol("c_name"):ffi 外部符号名覆盖;合法性校验在 validateSymbolAnnotation。
            "symbol" -> {}
            // ffi 声明的 JVM 绑定:形态与描述符对应关系在 jvmBindingOf(无体 ffi 声明)核对,
            // 出现在别的位置由 checkDeclBody / lambdaExpr 点名。
            in JVM_BINDING_ANNOTATIONS -> {}
            // 能力域注解:语义校验在 validateFfiDomain/validateFunDomain。
            in capabilityDomains -> {}
            // env 注解:绑定/空括号/相邻 lint 与类型校验在 parseEnvAnnotation。
            "env" -> {}
            // @mem(级别):内存契约注解。local(L2)/stack(L1)/region(L3)已实施;
            // scoped(L4)是设计定稿未实施项。
            "mem" -> when (val mode = a.constString) {
                "local" -> {}
                null -> diagnostics.error(
                    Category.Syntax, a.span,
                    "@mem 需要级别字符串参数:@mem(\"local\")",
                )
                "stack" -> {
                    // L1:纯栈值函数,已实施(签名强制 flat,体内零堆)。
                }
                "region" -> {
                    // L3:函数域替代栈,已实施(bump region,构造不逃逸)。
                }
                "scoped" -> diagnostics.error(
                    Category.Unimplemented, a.span,
                    "@mem(scoped)(L4:词法所有权域)尚未实施",
                )
                else -> diagnostics.error(
                    Category.Syntax, a.span,
                    "未知的 @mem 级别 $mode(现有:local;规划:stack/region/scoped;实参是字符串字面量)",
                )
            }
            // 只属于文件头的注解写在声明上:指路,而不是报成未知。
            "jvmPackage" -> diagnostics.error(
                Category.Syntax, a.span,
                "注解 @jvmPackage 只能写在文件头(@file [ @jvmPackage(\"com.acme.math\"), ])",
            )
            else -> diagnostics.error(Category.Syntax, a.span, "未知的修饰 @${a.name}")
        }
        val emptyArgList = a.hasArgList && a.args.isEmpty() && a.values.isEmpty() && a.named.isEmpty()
        val argCheckedByName = a.name in setOf("mem", "when", "requires", "ensures", "section", "symbol")
        if (a.name != "env" && (a.args.isNotEmpty() || (emptyArgList && !argCheckedByName))) {
            diagnostics.error(Category.Syntax, a.span, "注解 @${a.name} 不接受参数（只有 @env 带绑定参数）")
        }
    }
}
