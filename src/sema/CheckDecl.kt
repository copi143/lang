package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.builtin.BuiltinFuncs
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import kotlin.collections.*

/**
 * 声明层检查：注册([registerDecls] 重复名/变体载荷域)、顶层 val 类型推导、
 * 声明体检查(struct 字段域/函数体/常量初值)、非局部退出安全、注解校验
 * 与表 enum(列域/行唯一性)。类壳与相位驱动见 Check.kt。
 */

/** 声明注册:struct/fun/常量/mark/variant/enum 登记进符号表；重复名与
 *  变体载荷域在此报错。省略类型的顶层 val 先按 Error 占位，类型推导
 *  在 [inferConstTypes] 按声明序回填。 */
internal fun Check.registerDecls(program: Program) {
    // 契约实现(限定名函数)延后注册：依赖集合计算完成(铸造路径沿集合解析)。
    val implDecls = mutableListOf<FunDecl>()
    for (decl in program.decls) {
        diagnostics.pushFile(program.declFiles[decl])
            currentFileKey = program.declFiles[decl]
        try {
            when (decl) {
                is ContractDecl -> registerContract(decl, program)
                is StructDecl -> if (decl.genericParams.isEmpty()) {
                    if (decl.name in structs || decl.name in marks || decl.name in genericStructs) {
                        diagnostics.error(Category.Name, decl.span, "重复的结构体 ${decl.name}")
                    }
                    structs[decl.name] = StructSymbol(decl.name, decl.fields, identity = decl.identity).also {
                        it.declSpan = decl.span; it.declFile = program.declFiles[decl]
                    }
                } else {
                    // 泛型 struct 模板:进独立名录,字段在 checkDecls 符号化解析;
                    // 实例化在类型位/构造位触达时按修饰名生成具体声明。
                    if (decl.name in structs || decl.name in marks || decl.name in genericStructs) {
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
                        variantTypes.containsKey(decl.name)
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

                is FunDecl -> if (decl.isFfi) {
                    // ffi 外部函数:拒绝泛型、契约实现位名;检查参数/返回类型;注册签名,不检查函数体。
                    if (decl.variadic != VariadicSpec.None) {
                        val tailTy = (decl.variadic as? VariadicSpec.Typed)?.type
                        if (tailTy != null) {
                            val resolved = resolveType(tailTy)
                            ffiTypeOk(resolved, tailTy.span)
                        }
                    }
                    if (decl.name.contains('.')) {
                        diagnostics.error(Category.Name, decl.span, "ffi 函数不支持契约实现位名: ${decl.name}")
                    } else if (!C_IDENT_REGEX.matches(decl.name)) {
                        // 名字直译为 C 符号(链接期无转义通道),引号任意名在此收界。
                        diagnostics.error(
                            Category.Name, decl.span,
                            "ffi 函数名直译为 C 符号,必须是合法 C 标识符: ${decl.name}",
                        )
                    } else if (decl.genericParams.isNotEmpty()) {
                        diagnostics.error(Category.Unimplemented, decl.span, "ffi 函数不支持泛型")
                    } else if (decl.name in BuiltinFuncs.ffiLibcReserved &&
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
                        val params = decl.params.mapIndexed { i, p ->
                            val ty = resolveType(p.type)
                            ffiTypeOk(ty, p.span, isReturn = false)
                            ty
                        }
                        val ret = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
                        ffiTypeOk(ret, decl.returnType?.let { it.span } ?: decl.span, isReturn = true)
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
                        ).also { it.declSpan = decl.span; it.declFile = program.declFiles[decl] }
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
                        decl.semaParams = params
                        decl.semaReturnType = ret
                        functions[decl.name] = FunSymbol(
                            decl.name,
                            SemaType.Fun(params, ret, decl.color, decl.returnType.unwrapped is OrType),
                            decl.color,
                            decl.params.map { it.kind },
                            isRuntime = true,
                        ).also { it.declSpan = decl.span; it.declFile = program.declFiles[decl] }
                    }
                } else if (decl.name.contains('.')) {
                    implDecls += decl
                } else if (decl.genericParams.isEmpty()) {
                    // 预导入别名可被遮蔽:内建符号(BuiltinSymbol)允许用户同名覆盖,
                    // 真内建经 %% 路径恒可达(名字体系期 1:保留名制废除)。
                    val existing = functions[decl.name]
                    if ((existing != null && existing !is BuiltinSymbol) || decl.name in genericFuns) {
                        diagnostics.error(Category.Name, decl.span, "重复的函数 ${decl.name}")
                    }
                    val params = decl.params.map { resolveType(it.type) }
                    val ret = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
                    decl.semaReturnType = ret
                    decl.semaParams = params
                    functions[decl.name] = FunSymbol(
                        decl.name,
                        SemaType.Fun(params, ret, decl.color, decl.returnType.unwrapped is OrType),
                        decl.color,
                        decl.params.map { it.kind },
                    ).also { it.declSpan = decl.span; it.declFile = program.declFiles[decl] }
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
                    } finally {
                        genericTypeParams = saved
                    }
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

                is DefConstDecl -> {
                    // 带类型:直接登记。省略类型(顶层 val):先占位,登记遍结束后
                    // 按声明序推导回填——常量之间的引用必须先声明。
                    val ty = decl.type?.let { resolveType(it) } ?: SemaType.Error
                    // 顶层 val 是编译期常量:身份类型是运行时堆对象,装不进常量域。
                    if (identityType(ty)) {
                        diagnostics.error(
                            Category.Name, decl.span,
                            "顶层 val 是编译期常量,身份类型($ty)是运行时对象",
                        )
                    }
                    constants[decl.name] = ConstSymbol(decl.name, ty, decl.value).also {
                        it.declSpan = decl.span; it.declFile = program.declFiles[decl]
                    }
                }

                is MarkDecl -> {
                    if (decl.name in marks || decl.name in structs || decl.name in variantTypes) {
                        diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
                    }
                    marks[decl.name] = MarkSymbol(decl.name)
                }

                is VariantTypeDecl -> {
                    if (decl.name in variantTypes || decl.name in structs || decl.name in marks) {
                        diagnostics.error(Category.Name, decl.span, "重复的类型 ${decl.name}")
                    }
                    val vs = decl.variants.mapIndexed { i, v ->
                        if (v.name in variants) diagnostics.error(Category.Name, v.span, "重复的变体 ${v.name}")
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
                            it.declSpan = v.span; it.declFile = program.declFiles[decl]; variants[v.name] = it
                        }
                    }
                    variantTypes[decl.name] = VariantTypeSymbol(decl.name, vs).also {
                        it.declSpan = decl.span; it.declFile = program.declFiles[decl]
                    }
                }

                is EnumDecl -> {
                    if (decl.name in variantTypes || decl.name in structs || decl.name in marks) {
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
    computeContractSets()
    resolveGenericConstraints(program)
    for (d in implDecls) {
        diagnostics.pushFile(program.declFiles[d])
        try {
            registerImpl(d, program)
        } finally {
            diagnostics.popFile()
        }
    }

}

/** 顶层 val 省略类型:按声明序推导回填(后声明的常量可引用先声明的)。 */
internal fun Check.inferConstTypes(program: Program) {
    // 顶层 val 省略类型:按声明序推导回填(后声明的常量可引用先声明的)。
    for (decl in program.decls.filterIsInstance<DefConstDecl>()) {
        diagnostics.pushFile(program.declFiles[decl])
            currentFileKey = program.declFiles[decl]
        try {
            if (decl.type == null) {
                val savedColor = currentColor
                currentColor = Color.Def
                val value = decl.value as? StandardExpr ?: continue
                var inferred = expr(value)
                currentColor = savedColor
                // 顶层常量是编译期值:整型伪值即刻按梯子凝固(def 求值要具体类型)。
                if (inferred is SemaType.PseudoInt) {
                    val target = ladderOf(inferred.value, inferred.sign)
                    materializeExpr(value, target)
                    inferred = target
                }
                decl.semaType = inferred
                constants[decl.name] = ConstSymbol(decl.name, inferred, decl.value).also {
                    it.declSpan = decl.span; it.declFile = program.declFiles[decl]
                }
            } else {
                decl.semaType = constants[decl.name]?.type
            }
        } finally {
            diagnostics.popFile()
        }
    }
}

/** 声明体检查:struct 字段域校验、函数体、常量初值与标注一致性。 */
internal fun Check.checkDecls(program: Program) {
    for (decl in program.decls) {
        diagnostics.pushFile(program.declFiles[decl])
            currentFileKey = program.declFiles[decl]
        try {
            when (decl) {
                is FfiStructDecl -> validateFfiStructViews(decl)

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
                            if (t == SemaType.Name) {
                                diagnostics.error(
                                    Category.Unimplemented, it.span,
                                    "name 字段布局尚未实现；请先使用局部变量或参数保存 name"
                                )
                            }
                            // 标量字段域:所有数值类型(i2..u65536 / f32/f64)、char/bool 与
                            // ffi struct(内联 C 字节)平等合法;name 与对象字段另行处理。
                            val scalarFieldOk = t == SemaType.Char || t == SemaType.Bool ||
                                t is SemaType.Bits || t is SemaType.FfiStruct
                            if (!scalarFieldOk && !t.isObjType && t !is SemaType.Error &&
                                t !is SemaType.Or && t != SemaType.Name
                            ) {
                                diagnostics.error(
                                    Category.Unimplemented, it.span,
                                    "struct 字段当前仅支持数值类型/char/bool 或对象（name 布局尚未实现）",
                                )
                            }
                        }
                    } else {
                        // 泛型模板字段符号化解析(T → Var),实例化时按绑定替换。
                        val saved = genericTypeParams
                        genericTypeParams = decl.genericParams.toSet()
                        try {
                            decl.fields.forEach { it.sema = resolveType(it.type) }
                        } finally {
                            genericTypeParams = saved
                        }
                    }
                }
                is FunDecl -> if (decl.isFfi && decl.body.stmts.isEmpty()) {
                    // ffi 外部声明:无函数体需检查;聚合参数/返回在此校验隐式视图
                    // (registerDecls 时 struct 字段尚未解析)。
                    for (p in decl.params) {
                        val t = p.type.let { resolveType(it) }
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
                } else if (decl.genericParams.isEmpty()) checkFun(decl) else checkGenericFun(decl)
                is DefConstDecl -> {
                    // lenient 装载下初值可能缺失/残缺:降级为诊断而非硬抛,
                    // 不拖垮其余声明的检查。
                    val v = decl.value as? StandardExpr
                    if (v == null) {
                        diagnostics.error(Category.Syntax, decl.span, "常量初值缺失（语法错误）")
                    } else {
                        val savedColor = currentColor
                        currentColor = Color.Def
                        val constTy = constants[decl.name]!!.type
                        var ty = expr(v, expected = constTy)
                        currentColor = savedColor
                        // 无标注常量的占位 Error 或伪值:按登记类型/梯子凝固。
                        if (ty is SemaType.PseudoInt) {
                            val target = if (constTy is SemaType.Bits && constTy.arith != NumArith.Float) constTy else ladderOf(ty.value, ty.sign)
                            materializeExpr(v, target)
                            ty = target
                        }
                        decl.semaType = constTy
                        expect(decl.value.span, constTy, ty)
                    }
                }

                else -> Unit
            }
        } finally {
            diagnostics.popFile()
        }
    }
}

// ----- 非局部 return/fail 的位置检查 -----
//
// return/fail 要跳出 lambda 帧，目标帧必须存活。实现上只接受两种位置：
// 直接作为具名高阶函数实参，且该形参在函数体内只被同步调用（不存储、不返回、不逃逸）。
// 其余位置一律拒绝，避免 lambda 被保存后跳到已失效的外层帧。

private lateinit var funDeclsByName: Map<String, FunDecl>

internal fun Check.validateNonLocalReturns(program: Program) {
    funDeclsByName = program.decls.filterIsInstance<FunDecl>().associateBy { it.name }
    for (decl in program.decls) {
        diagnostics.pushFile(program.declFiles[decl])
            currentFileKey = program.declFiles[decl]
        try {
            if (decl is FunDecl) validateBlock(decl.body, parentSafe = true)
        } finally {
            diagnostics.popFile()
        }
    }
}

internal fun Check.validateBlock(block: Block, parentSafe: Boolean) {
    for (stmt in block.stmts) validateStmt(stmt, parentSafe)
}

internal fun Check.validateStmt(stmt: Stmt, parentSafe: Boolean) {
    when (stmt) {
        is BindStmt -> validateExpr(stmt.value, parentSafe, safePosition = false)
        is AssignStmt -> {
            validateLValue(stmt.target, parentSafe)
            validateExpr(stmt.value, parentSafe, safePosition = false)
        }

        is IfStmt -> {
            validateExpr(stmt.cond, parentSafe, safePosition = false)
            validateBlock(stmt.thenBlock, parentSafe)
            stmt.elseBlock?.let { validateBlock(it, parentSafe) }
        }

        is WhileStmt -> {
            validateExpr(stmt.cond, parentSafe, safePosition = false)
            validateBlock(stmt.body, parentSafe)
        }

        is ForStmt -> {
            validateExpr(stmt.start, parentSafe, safePosition = false)
            stmt.end?.let { validateExpr(it, parentSafe, safePosition = false) }
            validateBlock(stmt.body, parentSafe)
        }

        is ReturnStmt -> stmt.value?.let { validateExpr(it, parentSafe, safePosition = false) }
        is LeaveStmt -> stmt.value?.let { validateExpr(it, parentSafe, safePosition = false) }
        is ExprStmt -> validateExpr(stmt.expr, parentSafe, safePosition = false)
        is PinStmt -> validateBlock(stmt.body, parentSafe)
        is BreakStmt, is ContinueStmt, is UnsupportedStmt -> Unit
    }
}

internal fun Check.validateLValue(lv: LValue, parentSafe: Boolean) {
    when (lv) {
        is NameLValue -> Unit
        is TupleLValue -> lv.targets.forEach { validateLValue(it, parentSafe) }
        is FieldLValue -> validateLValue(lv.receiver, parentSafe)
        is IndexLValue -> {
            validateLValue(lv.receiver, parentSafe)
            validateExpr(lv.index, parentSafe, safePosition = false)
        }

        is DerefLValue -> validateExpr(lv.expr, parentSafe, safePosition = false)
    }
}

internal fun Check.validateExpr(expr: Expr, parentSafe: Boolean, safePosition: Boolean) {
    when (expr) {
        is LambdaExpr -> {
            val safe = parentSafe && safePosition
            // return/fail 飞向具名函数：整条祖先链都必须存活（parentSafe）。
            if (expr.hasNonLocalExit && !safe) {
                diagnostics.error(
                    Category.Unimplemented,
                    expr.span,
                    "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数",
                )
            }
            // leave@outer 只依赖目标 lambda 存活：只要本 lambda 被同步调用即可；
            // 中间 lambda 也会被标记并在各自位置单独检查。
            if (expr.hasLambdaExit && !safePosition) {
                diagnostics.error(
                    Category.Unimplemented,
                    expr.span,
                    "带跨 lambda leave 的 lambda 只能直接传给不会保存该回调的具名函数",
                )
            }
            validateBlock(expr.body, safe)
            expr.tailExpr?.let { validateExpr(it, safe, safePosition = false) }
        }

        is GroupExpr -> validateExpr(expr.inner, parentSafe, safePosition)
        is WrapExpr -> validateExpr(expr.inner, parentSafe, safePosition = false)
        is ResultExpr -> expr.args.forEach { validateExpr(it, parentSafe, safePosition = false) }
        is UnaryMinus -> validateExpr(expr.inner, parentSafe, safePosition = false)
        is BitNotExpr -> validateExpr(expr.inner, parentSafe, safePosition = false)
        is CastExpr -> validateExpr(expr.inner, parentSafe, safePosition = false)
        is BinaryExpr -> {
            validateExpr(expr.left, parentSafe, safePosition = false)
            validateExpr(expr.right, parentSafe, safePosition = false)
        }

        is FieldExpr -> validateExpr(expr.receiver, parentSafe, safePosition = false)
        is IndexExpr -> {
            validateExpr(expr.receiver, parentSafe, safePosition = false)
            validateExpr(expr.index, parentSafe, safePosition = false)
        }

        is CallExpr -> validateCall(expr, parentSafe)
        is NewExpr -> expr.fields.forEach { validateExpr(it.second, parentSafe, safePosition = false) }
        is ArrayLit -> expr.elements.forEach { validateExpr(it, parentSafe, safePosition = false) }
        is MatchExpr -> {
            validateExpr(expr.scrutinee, parentSafe, safePosition = false)
            expr.arms.forEach { validateExpr(it.result, parentSafe, safePosition = false) }
        }

        is CatchExpr -> {
            validateExpr(expr.left, parentSafe, safePosition = false)
            validateExpr(expr.right, parentSafe, safePosition = false)
        }

        is IfExpr -> {
            validateExpr(expr.cond, parentSafe, safePosition = false)
            validateBlock(expr.thenBlock, parentSafe)
            expr.elseBlock?.let { validateBlock(it, parentSafe) }
        }

        is BlockExpr -> validateBlock(expr.block, parentSafe)
        is FailExpr, is NameExpr, is IntLit, is FloatLit, is BoolLit, is CharLit, is StringLit, is UnsupportedExpr -> Unit
    }
}

internal fun Check.validateCall(expr: CallExpr, parentSafe: Boolean) {
    val callee = unwrapGroup(expr.callee)
    val fn = when (callee) {
        is NameExpr -> callee.symbol as? FunSymbol
        else -> null
    }
    validateExpr(callee, parentSafe, safePosition = false)
    val decl = fn?.let { funDeclsByName[it.name] }
    expr.args.forEachIndexed { i, arg ->
        val paramSafe = decl != null && !paramEscapes(decl, i, mutableSetOf())
        validateExpr(arg, parentSafe, safePosition = paramSafe)
    }
}

/** 该函数是否可能在返回后仍持有第 index 个形参（存储、返回、捕获或传给未知函数）。 */
internal fun Check.paramEscapes(decl: FunDecl, index: Int, visiting: MutableSet<String>): Boolean {
    val p = decl.params.getOrNull(index) ?: return true
    if (p.kind != BindKind.Val) return true
    if (!visiting.add(decl.name)) return true
    val esc = EscapeScan(decl.params[index].name)
    esc.scanBlock(decl.body)
    visiting.remove(decl.name)
    return esc.escaped
}

/** 形参逃逸扫描:定位参数名在嵌套 lambda/赋值中的逃逸。 */
private class EscapeScan(private val paramName: String) {
    var escaped = false
    private var paramDepth = 0

    private fun isParam(e: Expr): Boolean {
        val n = (e as? StandardExpr)?.let(::unwrapGroup) ?: return false
        return n is NameExpr && n.name == paramName && (n.symbol is ParamSymbol)
    }

    fun scanBlock(block: Block) {
        block.stmts.forEach(::scanStmt)
    }

    private fun scanStmt(stmt: Stmt) {
        if (escaped) return
        when (stmt) {
            is BindStmt -> if (containsParam(stmt.value)) escaped = true else scanExpr(stmt.value)
            is AssignStmt -> {
                if (containsParam(stmt.value)) escaped = true else scanExpr(stmt.value)
                scanLValue(stmt.target)
            }

            is IfStmt -> {
                scanExpr(stmt.cond)
                scanBlock(stmt.thenBlock)
                stmt.elseBlock?.let { scanBlock(it) }
            }

            is WhileStmt -> {
                scanExpr(stmt.cond)
                scanBlock(stmt.body)
            }

            is ForStmt -> {
                scanExpr(stmt.start)
                stmt.end?.let(::scanExpr)
                scanBlock(stmt.body)
            }

            is ReturnStmt -> if (stmt.value != null && containsParam(stmt.value)) {
                escaped = true
            } else {
                stmt.value?.let(::scanExpr)
            }

            is LeaveStmt -> if (stmt.value != null && containsParam(stmt.value)) {
                escaped = true
            } else {
                stmt.value?.let(::scanExpr)
            }

            is ExprStmt -> scanExpr(stmt.expr)
            is PinStmt -> scanBlock(stmt.body)
            is BreakStmt, is ContinueStmt, is UnsupportedStmt -> Unit
        }
    }

    private fun scanLValue(lv: LValue) {
        if (escaped) return
        when (lv) {
            is NameLValue -> Unit
            is TupleLValue -> lv.targets.forEach(::scanLValue)
            is FieldLValue -> scanLValue(lv.receiver)
            is IndexLValue -> {
                scanLValue(lv.receiver)
                scanExpr(lv.index)
            }

            is DerefLValue -> scanExpr(lv.expr)
        }
    }

    private fun scanExpr(expr: Expr) {
        if (escaped) return
        when (expr) {
            is CallExpr -> {
                val callee = unwrapGroup(expr.callee)
                if (isParam(callee)) {
                    // 直接调用回调是安全用法。
                } else {
                    scanExpr(callee)
                }
                expr.args.forEach { arg ->
                    if (isParam(arg)) escaped = true else scanExpr(arg)
                }
            }

            is FieldExpr -> if (isParam(expr.receiver)) escaped = true else scanExpr(expr.receiver)
            is IndexExpr -> {
                if (isParam(expr.receiver)) escaped = true else scanExpr(expr.receiver)
                scanExpr(expr.index)
            }

            is NewExpr -> expr.fields.forEach { (_, v) -> if (containsParam(v)) escaped = true else scanExpr(v) }
            is ArrayLit -> expr.elements.forEach { if (containsParam(it)) escaped = true else scanExpr(it) }
            is LambdaExpr -> if (containsParamBlock(expr.body) || expr.tailExpr?.let { containsParam(it) } == true) {
                escaped = true
            }

            is GroupExpr -> scanExpr(expr.inner)
            is WrapExpr -> scanExpr(expr.inner)
            is ResultExpr -> expr.args.forEach { if (containsParam(it)) escaped = true else scanExpr(it) }
            is UnaryMinus -> scanExpr(expr.inner)
            is BitNotExpr -> scanExpr(expr.inner)
            is CastExpr -> scanExpr(expr.inner)
            is BinaryExpr -> {
                if (containsParam(expr.left) || containsParam(expr.right)) escaped = true
                scanExpr(expr.left)
                scanExpr(expr.right)
            }

            is MatchExpr -> {
                if (containsParam(expr.scrutinee)) escaped = true
                scanExpr(expr.scrutinee)
                expr.arms.forEach { scanExpr(it.result) }
            }

            is CatchExpr -> {
                scanExpr(expr.left)
                scanExpr(expr.right)
            }

            is IfExpr -> {
                scanExpr(expr.cond)
                scanBlock(expr.thenBlock)
                expr.elseBlock?.let { scanBlock(it) }
            }

            is BlockExpr -> scanBlock(expr.block)
            is FailExpr -> expr.value?.let { if (containsParam(it)) escaped = true else scanExpr(it) }
            is NameExpr -> if (isParam(expr)) escaped = true
            is IntLit, is FloatLit, is BoolLit, is CharLit, is StringLit, is UnsupportedExpr -> Unit
        }
    }

    private fun containsParamBlock(block: Block): Boolean {
        val old = escaped
        escaped = false
        val before = paramDepth
        paramDepth++
        scanBlock(block)
        val found = escaped
        paramDepth = before
        escaped = old
        return found
    }

    private fun containsParam(expr: Expr): Boolean {
        val old = escaped
        escaped = false
        scanExpr(expr)
        val found = escaped
        escaped = old
        return found
    }
}

/** 校验声明 / lambda 的前缀修饰：未知报错，`inline` 记录策略但暂未实现，给出警告。 */
internal fun Check.validateAnnotations(annotations: List<Modifier>) {
    for (a in annotations) {
        when (a.name) {
            "inline" -> diagnostics.warning(
                Category.Unimplemented, a.span,
                "@inline 已记为强制内联策略；强制内联尚未实现，本次未内联",
            )

            "runtime" -> {}
            else -> diagnostics.error(Category.Syntax, a.span, "未知的修饰 @${a.name}")
        }
    }
}

/** 表 enum 的合法列类型；name 类型随列访问一起实现。 */
private val tableColumnTypes = setOf(
    SemaType.I32, SemaType.I64, SemaType.U8, SemaType.F64,
    SemaType.Bool, SemaType.Char, SemaType.Str,
)

/** 表 enum 声明检查；行注册为无载荷 VariantSymbol，tag 即行号，复用 flat variant 通道。 */
internal fun Check.checkEnumTable(decl: EnumDecl) {
    if (decl.columns.any { it.name == "name" }) {
        diagnostics.error(Category.Name, decl.span, "name 列由 variant 名称保留")
    }
    val seenColumns = mutableSetOf<String>()
    for (col in decl.columns) {
        if (!seenColumns.add(col.name)) {
            diagnostics.error(Category.Name, col.span, "重复的列 ${col.name}")
        }
        if (col.index && col.repeatable) {
            diagnostics.error(Category.Name, col.span, "index 列必须唯一")
        }
        val colSema = resolveType(col.type)
        col.sema = colSema
        if (colSema !in tableColumnTypes) {
            diagnostics.error(Category.Unimplemented, col.span, "列类型第一版只支持标量和 string")
        }
    }
    decl.rows.forEachIndexed { i, row ->
        if (row.name in variants) diagnostics.error(Category.Name, row.span, "重复的变体 ${row.name}")
        variants[row.name] = VariantSymbol(row.name, decl.name, i, payload = null)
        if (row.values.size != decl.columns.size) {
            diagnostics.error(Category.Type, row.span, "行 ${row.name} 的列数与表头不一致")
            return@forEachIndexed
        }
        decl.columns.indices.forEach { j -> checkColumnValue(row, decl.columns[j], row.values[j]) }
    }
    checkColumnUniqueness(decl)
    enumTables[decl.name] = decl
}

internal fun Check.checkColumnValue(row: TableRowDecl, col: TableColumnDecl, value: Expr) {
    val ty = resolveType(col.type)
    val ok = when (value) {
        is IntLit -> ty == SemaType.I32 || ty == SemaType.I64 || ty == SemaType.U8
        is FloatLit -> ty == SemaType.F64
        is BoolLit -> ty == SemaType.Bool
        is CharLit -> ty == SemaType.Char
        is StringLit -> ty == SemaType.Str
        else -> false
    }
    if (!ok) {
        diagnostics.error(Category.Type, value.span, "列 ${col.name} 的值必须是匹配类型的编译期字面量")
    }
}

/** 默认唯一的列在行间查重；repeatable 列跳过。 */
internal fun Check.checkColumnUniqueness(decl: EnumDecl) {
    for ((j, col) in decl.columns.withIndex()) {
        if (col.repeatable) continue
        val seen = mutableMapOf<Any, Span>()
        for (row in decl.rows) {
            if (row.values.size != decl.columns.size) continue
            val key = literalKey(row.values[j]) ?: continue
            if (seen.put(key, row.span) != null) {
                diagnostics.error(Category.Type, row.span, "列 ${col.name} 默认唯一：行 ${row.name} 与前面的行重复")
            }
        }
    }
}

internal fun Check.literalKey(value: Expr): Any? = when (value) {
    is IntLit -> value.value
    is FloatLit -> value.value
    is BoolLit -> value.value
    is CharLit -> value.value
    is StringLit -> value.value
    else -> null
}

/** 内置运行时源文件(rt_*.lm)：它们声明 libc 符号(如 rt_put_ascii.lm 声明 putchar)是常态，
 *  豁免 libc 保留名检查；用户源文件的同类声明仍被点名。declFiles 存绝对路径，取末段判断。 */
internal fun isBuiltinRuntimeSource(file: String?): Boolean {
    if (file == null) return false
    val name = file.substringAfterLast('/')
    return name.startsWith("rt_") && name.endsWith(".lm")
}

/** ffi struct 字段域：C 可表示类型——恰为 8/16/32/64 位的整数、f32/f64、bool(_Bool)、
 *  嵌套 ffi struct、可生成隐式视图的普通 struct。char/string/name/数组/变体等托管或
 *  无 C 对应的类型不可用。 */
internal fun Check.ffiFieldOk(t: SemaType, span: Span): Boolean = when {
    t is SemaType.Bits && t.arith != NumArith.Float && t.width in FFI_C_INT_WIDTHS -> true
    t is SemaType.Bits && t.arith == NumArith.Float -> true // f32/f64
    t == SemaType.Bool -> true
    t is SemaType.FfiStruct -> true
    t is SemaType.Struct && ffiViewOk(t.name) -> true
    else -> {
        diagnostics.error(
            Category.Unimplemented, span,
            "ffi struct 字段须为 C 可表示类型(8/16/32/64 位整数、f32/f64、bool、指针、嵌套 struct)：$t",
        )
        false
    }
}

/** 普通 struct 的隐式 ffi 视图可用性：全部字段可 C 表示(递归)。无对象字段是前提
 *  (对象字段进入 rc 世界,不可埋入 C 内存)。 */
internal fun Check.ffiViewOk(name: String): Boolean {
    ffiViewCache[name]?.let { return it }
    if (name in ffiViewInProgress) return false
    ffiViewInProgress += name
    try {
        val sym = structs[name] ?: return false.also { ffiViewCache[name] = false }
        val ok = sym.fields.all { f ->
            val t = f.sema ?: return@all false
            when {
                t is SemaType.Bits && t.arith != NumArith.Float && t.width in FFI_C_INT_WIDTHS -> true
                t is SemaType.Bits -> true // f32/f64
                t == SemaType.Bool -> true
                t is SemaType.FfiStruct -> true
                t is SemaType.Struct -> ffiViewOk(t.name)
                else -> false
            }
        }
        ffiViewCache[name] = ok
        return ok
    } finally {
        ffiViewInProgress -= name
    }
}

/** ffi struct 的嵌套普通 struct 字段视图校验（checkDecls 时所有 struct 字段已解析）。 */
internal fun Check.validateFfiStructViews(decl: FfiStructDecl) {
    for (f in decl.fields) {
        val t = f.sema ?: continue
        if (t is SemaType.Struct && !ffiViewOk(t.name)) {
            diagnostics.error(
                Category.Unimplemented, f.span,
                "ffi struct ${decl.name} 字段 ${f.name} 引用的 struct ${t.name} 无法生成 C 视图：${ffiViewBlocker(t.name) ?: "字段不可用 C 表示"}",
            )
        }
    }
}

/** 视图不可生成的首个阻塞字段（诊断定位用）。 */
internal fun Check.ffiViewBlocker(name: String): String? {
    val sym = structs[name] ?: return null
    for (f in sym.fields) {
        val t = f.sema ?: continue
        val ok = when {
            t is SemaType.Bits && t.arith != NumArith.Float && t.width in FFI_C_INT_WIDTHS -> true
            t is SemaType.Bits -> true
            t == SemaType.Bool -> true
            t is SemaType.FfiStruct -> true
            t is SemaType.Struct -> ffiViewOk(t.name)
            else -> false
        }
        if (!ok) return "字段 ${f.name} 类型 $t 不可用 C 表示"
    }
    return null
}

/** C 标量宽度域。 */
internal val FFI_C_INT_WIDTHS = setOf(8, 16, 32, 64)

/** ffi 函数名的 C 标识符域(名字直译为 C 符号,链接期不做任何转义)。 */
private val C_IDENT_REGEX = Regex("[A-Za-z_][A-Za-z0-9_]*")

/** 检查类型是否可用于 FFI 参数/返回值：支持整数(i1~i64/u1~u64)、浮点(f32/f64)、bool、Unit(作为返回值)、指针([T] 安全 / Addr[T] 原始)。ffi 返回不能是 [T]，只能是 Addr[T] 或标量。 */
internal fun Check.ffiTypeOk(ty: SemaType, span: Span, isReturn: Boolean = false): Boolean = when (ty) {
    SemaType.Unit, SemaType.Error -> true
    is SemaType.Bits -> if (ty.width <= 64) true else {
        diagnostics.error(Category.Unimplemented, span, "ffi 不支持位宽超过 64 的整数类型：i${ty.width}/u${ty.width}")
        false
    }
    SemaType.Bool -> true
    // string 参数/返回放开:ABI 即 Obj*(与 struct 视图同级的指针形态)——
    // 接收方须是 rt 感知的(.lm 内嵌运行时或 rt.c),任意 libc 函数不认识它。
    SemaType.Str -> true
    is SemaType.FfiStruct -> true
    is SemaType.Struct -> true // 隐式视图:checkDecls 字段解析后校验(此处字段可能未解析)
    is SemaType.Addr -> true
    is SemaType.Ptr -> if (isReturn) {
        diagnostics.error(Category.Unimplemented, span, "ffi 返回不能是 [T]，请改用 Addr[T]")
        false
    } else true
    else -> {
        diagnostics.error(Category.Unimplemented, span, "ffi 暂不支持类型：$ty")
        false
    }
}
