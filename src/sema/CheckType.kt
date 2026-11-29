package lumos.sema

/**
 * 类型解析:TypeAst → SemaType([resolveType])与数值域助手
 * (宽度白名单/后缀表/值域/类型名)。类壳与相位驱动见 Check.kt。
 */

import lumos.ast.*
import lumos.standard.ast.IntLit
import lumos.builtin.BuiltinTree
import lumos.builtin.BuiltinTypes
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import java.math.BigInteger

/** 类型侧的冗余括号:包裹自界定形态(名/方括号族/元组/mut/fun/act/路径)或又一层括号。
 *  OrType 除外:`A or (B or C)` 的右结合括号是语法必需。 */
internal fun parenTypeWrapIsRedundant(inner: TypeAst): Boolean = when (inner) {
    is ParenType -> true
    is NamedType, is MutType, is TupleType -> true
    is PtrType, is SliceType, is ArrayType, is AddrType -> true
    is BuiltinPathType, is GlobalPathType -> true
    is FunType, is ActType -> true
    else -> false
}

internal fun Check.warnRedundantParenType(ast: ParenType) {
    val nested = ast.inner is ParenType
    if (nested || parenTypeWrapIsRedundant(ast.inner)) {
        warnOnce(ast.span.toString() + (if (nested) "N" else "A")) {
            diagnostics.warning(
                Category.Syntax, ast.span,
                if (nested) "括号嵌套冗余:多层括号可直接折叠"
                else "冗余括号:类型括号内是自界定形态,去掉不改变语义",
            )
        }
    }
}

/** Map 键域(§7.2:相等与 hash 一致的不可变值;v1 = 非浮点标量与 string;
 *  浮点键因位型相等歧义拒绝,结构化键待后续)。 */
internal fun isMapKeySema(t: SemaType): Boolean = when (t) {
    is SemaType.Bits -> t.arith != NumArith.Float
    SemaType.Bool, SemaType.Char, SemaType.Str -> true
    else -> false
}

/** Map 值域(v1 = ≤64 位整型标量/string/对象;浮点值与 i128 值待 or 消费对齐)。 */
internal fun isMapValueSema(t: SemaType): Boolean = when (t) {
    is SemaType.Bits -> t.arith != NumArith.Float && t.width <= 64
    SemaType.Str -> true
    else -> t.isObjType
}

internal fun Check.resolveType(ast: TypeAst, returnPosition: Boolean = false): SemaType = when (ast) {
    is TupleType -> {
        val elems = ast.args.map { resolveType(it) }
        if (elems.any { it is SemaType.Or }) {
            diagnostics.error(Category.Type, ast.span, "元组元素暂不支持 T or E")
            SemaType.Error
        } else if (elems.any { it == SemaType.Unit || it == SemaType.Never }) {
            diagnostics.error(Category.Type, ast.span, "元组元素不能是 unit/never(零大小槽位 v1 未开放)")
            SemaType.Error
        } else {
            SemaType.Struct(tupleStruct(elems, ast.span))
        }
    }

    is MutType -> {
        val elem = resolveType(ast.inner)
        if (elem is SemaType.Or) {
            diagnostics.error(Category.Type, ast.span, "mut(T) 的元素暂不支持 T or E(结果值不是盒的适用域)")
            SemaType.Error
        } else if (elem == SemaType.Unit || elem == SemaType.Never) {
            diagnostics.error(Category.Type, ast.span, "mut(T) 的元素不能是 unit/never(零大小槽位 v1 未开放)")
            SemaType.Error
        } else {
            SemaType.Mut(elem)
        }
    }

    is FunType -> {
        val params = ast.params.map { resolveType(it) }
        val ret = ast.ret?.let { resolveType(it) } ?: SemaType.Unit
        SemaType.Fun(params, ret, Color.Fun, immediate = ast.ret?.unwrapped is OrType)
    }

    is ActType -> {
        val params = ast.params.map { resolveType(it) }
        val ret = ast.ret?.let { resolveType(it) } ?: SemaType.Unit
        SemaType.Fun(params, ret, Color.Act, immediate = ast.ret?.unwrapped is OrType)
    }

    is NamedType -> {
        // 逃逸标记只随指针族(Addr[...] 与 [T])有意义;其余具名类型带标记点名。
        if (ast.escapeMarker != null) {
            diagnostics.error(
                Category.Type, ast.span,
                "逃逸标记只对 Addr[...] 与 [T] 形态有意义(esc/own/end/borrow)",
            )
            return SemaType.Error
        }
        // 泛型类型参数：符号化检查/推断期间解析为 Var(单态化时替换)。
        if (ast.args.isEmpty() && ast.name in genericTypeParams) return SemaType.Var(ast.name)
        // 契约签名里的接收者占位:只在签名解析上下文生效,不进用户程序类型位。
        if (ast.args.isEmpty() && resolvingContractSig && ast.name == "Self") return SemaType.Self
        // 模块限定类型(alias.Point):别名 → 目标导出面 → 内部名,再走常规查表。
        val effectiveName = if (ast.name.contains('.')) {
            val dot = ast.name.indexOf('.')
            val alias = ast.name.substring(0, dot)
            val member = ast.name.substring(dot + 1)
            val target = fileImport(alias)
            if (target == null) {
                diagnostics.error(Category.Name, ast.span, "未定义的导入别名 $alias")
                return SemaType.Error
            }
            val internal = target.exports[member]
            if (internal == null) {
                if (ownerFileOf(internal ?: "") == currentFileKey) {
                    diagnostics.error(Category.Name, ast.span, "名称 $member 被屏蔽(循环导入)")
                } else {
                    diagnostics.error(
                        Category.Name, ast.span,
                        "$alias 未导出类型 $member(非 pub 或不存在)",
                    )
                }
                return SemaType.Error
            }
            if (ownerFileOf(internal) == currentFileKey) {
                diagnostics.error(Category.Name, ast.span, "名称 $member 被屏蔽(循环导入)")
                return SemaType.Error
            }
            internal
        } else ast.name
        // 类型名统一从标识符解析。文件根(短名表)优先,内建(预导入别名)兜底;
        // 同名声明是 shadow,真内建经 %% 恒可达。
        val fm = currentFileKey?.let { fileModules[it] }
        val explicit = fm?.shortNames?.get(effectiveName)
            ?: fm?.globalUses?.get(effectiveName)?.let { globalResolve(it) }
            ?: preludeAlias(effectiveName)?.let { globalResolve(it) }
        // 清单 [prelude] - 删除的默认名不可达(显式声明优先,与表达式位同语义)。
        if (explicit == null && preludeRemoved(effectiveName)) {
            diagnostics.error(Category.Name, ast.span, "名称 $effectiveName 已被 [prelude] 删除(请用 %% 路径或恢复)")
            return SemaType.Error
        }
        val resolvedName = explicit
            ?: fm?.globNames?.get(effectiveName).let { g ->
            when {
                g == null -> null
                g == lumos.standard.parse.FileModule.GLOB_CONFLICT -> {
                    diagnostics.error(
                        Category.Name, ast.span,
                        "类型 $effectiveName 来自多个通配导入,请用限定式(别名.成员)",
                    )
                    return SemaType.Error
                }

                else -> g
            }
        } ?: effectiveName
        when {
            // 用户类型优先。
            ast.args.isNotEmpty() && resolvedName in genericStructs -> instantiateStructByAst(
                genericStructs.getValue(
                    resolvedName
                ), ast.args, ast.span
            )

            resolvedName in structs -> SemaType.Struct(resolvedName)
            resolvedName in ffiStructs -> SemaType.FfiStruct(resolvedName)
            resolvedName in variantTypes -> SemaType.Variant(resolvedName)
            resolvedName in enumTables -> SemaType.Variant(resolvedName)
            resolvedName in marks -> SemaType.Mark(resolvedName)

            // 预导入别名兜底。
            effectiveName == "Map" -> {
                if (ast.args.size != 2) {
                    diagnostics.error(Category.Type, ast.span, "Map 必须有两个类型参数 Map[K, V]")
                    SemaType.Error
                } else {
                    val k = resolveType(ast.args[0])
                    val v = resolveType(ast.args[1])
                    if (!isMapKeySema(k)) {
                        diagnostics.error(
                            Category.Type, ast.span,
                            "Map 的键必须是标量或 string(得到 ${TypeDisplay.type(k)};结构化键未支持)",
                        )
                        return SemaType.Error
                    }
                    if (!isMapValueSema(v)) {
                        diagnostics.error(
                            Category.Type, ast.span,
                            "Map 的值暂不支持 ${TypeDisplay.type(v)}(≤64 位整型/string/对象;浮点与 i128 待 or 消费对齐)",
                        )
                        return SemaType.Error
                    }
                    SemaType.Map(k, v)
                }
            }

            effectiveName == "Result" -> {
                if (ast.args.size != 2) {
                    diagnostics.error(Category.Result, ast.span, "Result 必须有两个类型参数 Result[T, E]")
                    SemaType.Error
                } else {
                    val ok = resolveType(ast.args[0])
                    val err = resolveType(ast.args[1])
                    if (ok is SemaType.Mark || err is SemaType.Mark) {
                        diagnostics.error(Category.Result, ast.span, "标记不能出现在 Result 里")
                        SemaType.Error
                    } else if (ok == SemaType.Never || err == SemaType.Never) {
                        diagnostics.error(
                            Category.Result, ast.span,
                            "never 不进 Result(v1):无值的错误/成功载荷无意义",
                        )
                        SemaType.Error
                    } else SemaType.Or(ok, err)
                }
            }

            // Addr:与 Result 同为带类型参数的内建(ADDR 专词退役后由 NAME
            // 承载;用户同名声明经上方用户类型分支 shadow)。恰一实参的形态
            // 已在构建器特判为 AddrType,到达此处的都是 arity 错误形态。
            effectiveName == "Addr" -> {
                diagnostics.error(Category.Type, ast.span, "Addr 必须有且只有一个类型参数 Addr[T]")
                SemaType.Error
            }

            // 内建兜底(预导入别名;任意宽度按名生成)。
            BuiltinTypes.byName.containsKey(effectiveName) -> BuiltinTypes.byName.getValue(effectiveName)

            effectiveName.firstOrNull() in setOf('i', 'u', 'f') && ast.args.isEmpty() -> {
                diagnostics.error(Category.Unimplemented, ast.span, numericWidthError(effectiveName))
                SemaType.Error
            }

            ast.args.isNotEmpty() -> {
                diagnostics.error(Category.Unimplemented, ast.span, "类型 ${ast.name} 不接受类型实参(或尚未实现泛型)")
                SemaType.Error
            }

            else -> {
                reportUndefined(ast.span, effectiveName, "类型")
                SemaType.Error
            }
        }
    }

    is SliceType -> when (val inner = resolveType(ast.inner)) {
        !is SemaType.Error if !inner.isArrayElemAllowed -> {
            diagnostics.error(
                Category.Unimplemented, ast.span, "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)"
            )
            SemaType.Error
        }

        else -> {
            SemaType.Array(if (inner is SemaType.Error) SemaType.I32 else inner)
        }
    }

    is ArrayType -> {
        // 定长数组 [n]T 与 [[N]T] 指针视图的界。N 静态=编译期常量(NUM 或
        // def 整数常量);N 动态=局部绑定捕获(仅 bitcast 构造位)或 ffi 参数
        // 链接(仅 ffi 签名)——动态界只合法于 Ptr 包裹下(调用方校验,见
        // [dynArrayMisplaced])。
        val inner = resolveType(ast.inner)
        val n = ast.size.toIntOrNull()
        val constN = if (n == null) {
            (constants[ast.size]?.value as? IntLit)?.value?.let { v ->
                if (v.bitLength() <= 31) v.toInt() else null
            }
        } else null
        when {
            inner !is SemaType.Error && !inner.isArrayElemAllowed -> {
                diagnostics.error(
                    Category.Unimplemented, ast.span, "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)"
                )
                SemaType.Error
            }

            n != null && n <= 0 -> {
                diagnostics.error(Category.Type, ast.span, "定长数组的尺寸必须为正(得到 $n)")
                SemaType.Error
            }

            n != null -> SemaType.Array(inner, n)

            // def 整数常量:静态界(与字面量同通道,瘦指针)。
            constN != null && constN <= 0 -> {
                diagnostics.error(Category.Type, ast.span, "定长数组的尺寸必须为正(常量 ${ast.size} = $constN)")
                SemaType.Error
            }

            constN != null -> SemaType.Array(inner, constN)

            // ffi 签名链接:界与长度参数同值([[n]T] 经独立参数传长度)。
            dynBoundParamScope?.contains(ast.size) == true ->
                SemaType.Array(inner, null, DynBound.Ffi(ast.size, dynBoundParamScope!!.getValue(ast.size)))

            // 构造位捕获:界是 i32 局部绑定在构造位点的当前值(冻结)。
            dynBoundValueScope -> {
                val sym = lookupQuiet(ast.size)
                if ((sym is LocalSymbol || sym is ParamSymbol) && sym.type == SemaType.I32) {
                    // 符号注入 TypeAst:Desugar 按此产出已解析的 CoreNameExpr。
                    ast.dynBoundSymbol = sym
                    SemaType.Array(inner, null, DynBound.Local(ast.size))
                } else if (sym is LocalSymbol || sym is ParamSymbol) {
                    diagnostics.error(
                        Category.Type, ast.span,
                        "视图的界绑定 ${ast.size} 必须是 i32(得到 ${TypeDisplay.type(sym.type)})",
                    )
                    SemaType.Error
                } else {
                    diagnostics.error(
                        Category.Name, ast.span,
                        "尺寸名 ${ast.size} 未定义(需要 def 整数常量、i32 局部绑定或 ffi 长度参数)",
                    )
                    SemaType.Error
                }
            }

            else -> {
                diagnostics.error(
                    Category.Unimplemented, ast.span,
                    "命名尺寸 ${ast.size} 需要 def 整数常量;动态界只在 bitcast 构造位与 ffi 签名可用",
                )
                SemaType.Error
            }
        }
    }

    is PtrType -> {
        val inner = resolveType(ast.inner)
        when {
            inner is SemaType.Error -> SemaType.Error
            // [T] 承诺"存在一个有效元素";unit/never 是零大小/无值,元素无意义。
            // 裸地址(无内容主张)用 Addr[never](承诺光谱最底极)。
            inner == SemaType.Unit || inner == SemaType.Never -> {
                diagnostics.error(
                    Category.Type, ast.span,
                    "指针元素不能是 unit/never(零大小;不透明裸地址用 Addr[never])",
                )
                SemaType.Error
            }
            else -> SemaType.Ptr(inner, ast.escapeMarker)
        }
    }

    is AddrType -> {
        // Addr 软关键字化(ADDR 专词退役):用户同名声明 shadow 内建(与
        // bool/i32 同纪律)——恰一实参的形态在构建器仍产 AddrType,此处
        // 先查用户遮蔽再走内建通道;逃逸标记仅内建通道保留。
        val shadowed = "Addr" in structs || "Addr" in genericStructs || "Addr" in ffiStructs ||
            "Addr" in variantTypes || "Addr" in enumTables || "Addr" in marks
        if (shadowed) {
            return resolveType(NamedType("Addr", listOf(ast.inner), ast.span), returnPosition)
        }
        val inner = resolveType(ast.inner)
        if (inner is SemaType.Error) SemaType.Error else SemaType.Addr(inner, ast.escapeMarker)
    }

    is ParenType -> {
        warnRedundantParenType(ast)
        resolveType(ast.inner, returnPosition)
    }

    is GlobalPathType -> {
        val shown = ast.segments.joinToString(".")
        val internal = globalResolve(ast.segments)
        if (internal == null) {
            if (currentRoot().isEmpty()) {
                diagnostics.error(Category.Name, ast.span, ":: 路径需要清单依赖(当前文件无 [deps] 归属):$shown")
            } else {
                diagnostics.error(Category.Name, ast.span, ":: 路径不可达:$shown(别名/子模块/导出名不存在)")
            }
            return SemaType.Error
        }
        // 内部名直接查平面表(依赖模块的类型已内部名化)。
        when {
            internal in structs -> SemaType.Struct(internal)
            internal in variantTypes -> SemaType.Variant(internal)
            internal in enumTables -> SemaType.Variant(internal)
            internal in marks -> SemaType.Mark(internal)
            else -> {
                diagnostics.error(Category.Name, ast.span, ":: 路径不是类型:$shown")
                SemaType.Error
            }
        }
    }

    is BuiltinPathType -> BuiltinTree.typeAt(ast.segments) ?: run {
        diagnostics.error(
            Category.Name, ast.span,
            "%% 路径不存在:${ast.segments.joinToString(".")}(内建树见 docs/name-system.md)",
        )
        SemaType.Error
    }

    is OrType -> {
        if (!returnPosition) diagnostics.error(
            Category.Result, ast.span, "T or E 只能用于函数返回位置；存储结果请使用 Result[T, E]"
        )
        val ok = resolveType(ast.ok)
        val err = resolveType(ast.err)
        if (ok is SemaType.Mark || err is SemaType.Mark) {
            diagnostics.error(Category.Result, ast.span, "标记不能出现在 T or E 里")
            SemaType.Error
        } else if (ok == SemaType.Never || err == SemaType.Never) {
            diagnostics.error(
                Category.Result, ast.span,
                "never 不进 T or E(v1):不可失败的返回直接写普通类型,失败路径用 fail",
            )
            SemaType.Error
        } else SemaType.Or(ok, err)
    }
}

/** 数值后缀域(派生自 BuiltinTypes;'i64 的 i64 即类型名)。 */
internal val intSuffixes: List<String> = BuiltinTypes.numericNames.filter { !it.startsWith("f") }

/** 数值类型名 -> Bits(注册表派生;旧实现按名字形状算宽度,i032 会静默解析成 i32)。 */
internal fun Check.bitsTypeOf(name: String): SemaType.Bits? = BuiltinTypes.byName[name] as? SemaType.Bits

internal fun Check.numericWidthError(name: String): String {
    val kind = when (name.firstOrNull()) {
        'f' -> "浮点"
        'i' -> "有符号整数"
        'u' -> "无符号整数"
        else -> "数值类型"
    }
    // 整型域 i2..u65536 平等合法;此处实际只覆盖越界、浮点非白名单与前导零等形态。
    val legal = if (name.firstOrNull() == 'f') "f32/f64" else "i2..i65536 / u2..u65536(无前导零)"
    return "${kind}宽度须在 ${legal} 内：$name"
}

internal fun Check.typeNameOf(bits: SemaType.Bits): String =
    (if (bits.arith == NumArith.Unsigned) "u" else "i") + bits.width

/**
 * 动态界 Array 错位扫描:界来源(Array.dynBound)只允许直接被 Ptr(`[[n]T]`
 * 有担保视图)或 Addr(`Addr[[n]T]` 程序员管理地址)包裹;托管位(裸 Array、
 * 嵌套进元组/mut/函数签名等)一律拒绝。
 */
internal fun Check.dynArrayMisplaced(ty: SemaType, underPtr: Boolean = false): Boolean = when (ty) {
    is SemaType.Array -> (ty.dynBound != null && !underPtr) || dynArrayMisplaced(ty.elem, false)
    is SemaType.Ptr -> dynArrayMisplaced(ty.elem, true)
    is SemaType.Addr -> dynArrayMisplaced(ty.elem, true)
    is SemaType.Mut -> dynArrayMisplaced(ty.elem, false)
    is SemaType.Fun -> ty.params.any { dynArrayMisplaced(it, false) } || dynArrayMisplaced(ty.ret, false)
    is SemaType.Or -> dynArrayMisplaced(ty.ok, false) || dynArrayMisplaced(ty.err, false)
    else -> false
}

/** 错位时报诊断并返回是否已拒绝(调用方据此提前返回 Error)。 */
internal fun Check.rejectMisplacedDynArray(ty: SemaType, span: Span): Boolean {
    if (!dynArrayMisplaced(ty)) return false
    diagnostics.error(
        Category.Type, span,
        "动态界只合法于 [[N]T] 视图或 Addr[[N]T] 程序员管理地址(外层需 [ ] 或 Addr[ ] 包裹);" +
            "托管数组的尺寸必须编译期已知",
    )
    return true
}

internal fun Check.fitsInt(v: BigInteger, bits: SemaType.Bits): Boolean = fitsBigIntInBits(v, bits)

/** 值能否放进目标整数域(任意精度):无符号 [0, 2^w);有符号 [-2^(w-1), 2^(w-1))。 */
internal fun fitsBigIntInBits(v: BigInteger, bits: SemaType.Bits): Boolean = when (bits.arith) {
    NumArith.Unsigned -> v.signum() >= 0 && v < BigInteger.ONE.shiftLeft(bits.width)
    NumArith.Signed -> {
        val half = BigInteger.ONE.shiftLeft(bits.width - 1)
        v >= -half && v < half
    }

    else -> true
}
