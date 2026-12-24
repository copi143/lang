package lumos.sema

/**
 * 类型解析:TypeAst → SemaType([resolveType])与数值域助手
 * (宽度白名单/后缀表/值域/类型名)。类壳与相位驱动见 Check.kt。
 */

import lumos.ast.*
import lumos.builtin.BuiltinTree
import lumos.builtin.BuiltinTypes
import lumos.shared.diag.Category
import lumos.shared.diag.Diag
import lumos.shared.diag.Span
import lumos.standard.ast.IntLit
import lumos.standard.ast.NameExpr
import lumos.standard.parse.FileModule
import java.math.BigInteger

/** 类型侧的冗余括号:包裹自界定形态(名/方括号族/元组/mut/fun/act/路径)或又一层括号。
 *  OrType 除外:`A or (B or C)` 的右结合括号是语法必需。 */
internal fun parenTypeWrapIsRedundant(inner: TypeAst): Boolean = when (inner) {
    is ParenType -> true
    is NamedType, is MutType, is TupleType -> true
    is PtrType, is SliceType, is ArrayType, is AddrType -> true
    is BuiltinPathType, is GlobalPathType -> true
    is FunType -> true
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
    SemaType.Bool, SemaType.Tribool, SemaType.Char, SemaType.Str -> true
    else -> false
}

/** Map 值域(v1 = ≤64 位整型标量/string/对象;浮点值与 i128 值待 or 消费对齐)。 */
internal fun isMapValueSema(t: SemaType): Boolean = when (t) {
    is SemaType.Bits -> t.arith != NumArith.Float && t.width <= 64
    SemaType.Tribool, SemaType.Str -> true
    else -> t.isObjType
}

/** Volatile[T] 第一版的物理内存域：标量或定长标量数组。 */
private fun volatileMemoryOk(t: SemaType): Boolean = when (t) {
    is SemaType.Bits, SemaType.Bool, SemaType.Tribool, SemaType.Char -> true
    is SemaType.Array -> t.size != null && t.dynBound == null &&
        (t.elem is SemaType.Bits || t.elem == SemaType.Bool || t.elem == SemaType.Tribool || t.elem == SemaType.Char)
    else -> false
}

/** Atomic[T] 第一版：目标可兑现的 8/16/32/64 位整数标量。 */
private fun Check.atomicMemoryOk(t: SemaType): Boolean =
    t is SemaType.Bits &&
        (t.arith == NumArith.Signed || t.arith == NumArith.Unsigned) &&
        t.width in setOf(8, 16, 32, 64) && t.width <= target.arch.pointerBytes * 8

internal fun Check.resolveType(
    ast: TypeAst,
    returnPosition: Boolean = false,
    // val/var 绑定的标注位:T or E 的位置纪律由 Diag.OrBindType 裁决(发射在 CheckStmt.bindStmt),
    // 这里照常解析——与 Result[T, E] 同型,lint 放行后绑定即可成立。
    bindPosition: Boolean = false,
): SemaType = when (ast) {
    is TupleType -> {
        val fields = ast.fields.map { f ->
            val t = resolveType(f.type)
            Tuples.TupleField(f.label, t)
        }
        if (fields.any { it.type is SemaType.PhaseInt }) {
            diagnostics.error(Category.Type, ast.span, "元组不能存储编译期整数，请先物化为定宽整数")
            SemaType.Error
        } else if (fields.any { it.type is SemaType.Or }) {
            diagnostics.error(Category.Type, ast.span, "元组元素暂不支持 T or E")
            SemaType.Error
        } else if (fields.any { it.type == SemaType.Unit || it.type == SemaType.Never }) {
            diagnostics.error(Category.Type, ast.span, "元组元素不能是 unit/never(零大小槽位 v1 未开放)")
            SemaType.Error
        } else {
            SemaType.Struct(tupleStruct(fields, ast.span))
        }
    }

    is MutType -> when (val elem = resolveType(ast.inner)) {
        is SemaType.Or -> {
            diagnostics.error(Category.Type, ast.span, "mut[T] 的元素暂不支持 T or E(结果值不是盒的适用域)")
            SemaType.Error
        }

        is SemaType.PhaseInt -> {
            diagnostics.error(Category.Type, ast.span, "mut[T] 不能存储编译期整数")
            SemaType.Error
        }

        SemaType.Unit, SemaType.Never -> {
            diagnostics.error(Category.Type, ast.span, "mut[T] 的元素不能是 unit/never(零大小槽位 v1 未开放)")
            SemaType.Error
        }

        else -> {
            SemaType.Mut(elem)
        }
    }

    is FunType -> {
        val params = ast.params.map { resolveType(it) }
        val ret = ast.ret?.let { resolveType(it) } ?: SemaType.Unit
        if (ret is SemaType.PhaseInt || params.any { it is SemaType.PhaseInt }) {
            diagnostics.error(Category.Type, ast.span, "编译期专用 def 只能直接调用，不能构造函数值类型")
            SemaType.Error
        } else {
            SemaType.Fun(params, ret, ast.color, immediate = ast.ret?.unwrapped is OrType)
        }
    }

    is NamedType -> {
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
            val internal = (moduleMember(target, member) as? ModuleMember.Visible)?.internal
            if (internal == null) {
                diagnostics.error(Category.Name, ast.span, moduleAccessMessage(alias, target, member, "类型"))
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
        val explicit =
            fm?.shortNames?.get(effectiveName) ?: fm?.globalUses?.get(effectiveName)?.let { globalResolve(it) }
            ?: preludeAlias(effectiveName)?.let { globalResolve(it) }
        // 清单 [prelude] - 删除的默认名不可达(显式声明优先,与表达式位同语义)。
        if (explicit == null && preludeRemoved(effectiveName)) {
            diagnostics.error(Category.Name, ast.span, "名称 $effectiveName 已被 [prelude] 删除(请用 %% 路径或恢复)")
            return SemaType.Error
        }
        val resolvedName = explicit ?: fm?.let { globSymbolName(it, effectiveName) }?.let { g ->
            when (g) {
                null -> null
                FileModule.GLOB_CONFLICT -> {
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
            resolvedName in opaques -> SemaType.Opaque(resolvedName)
            resolvedName in ffiStructs -> SemaType.FfiStruct(resolvedName)
            resolvedName in variantTypes -> SemaType.Variant(resolvedName)
            resolvedName in enumTables -> SemaType.Variant(resolvedName)
            resolvedName in marks -> SemaType.Mark(resolvedName)

            // 预导入别名兜底。
            effectiveName == "Atomic" -> {
                if (ast.args.size != 1) {
                    diagnostics.error(Category.Type, ast.span, "Atomic 必须有一个类型参数 Atomic[T]")
                    SemaType.Error
                } else when (val memory = resolveType(ast.args[0])) {
                    is SemaType.Error -> SemaType.Error
                    else -> if (atomicMemoryOk(memory)) {
                        SemaType.Ptr(memory, volatile = true, atomic = true)
                    } else {
                        diagnostics.error(
                            Category.Type, ast.span,
                            "Atomic[T] 第一版只支持目标原子宽度内的 8/16/32/64 位整数" +
                                "（当前目标最多 ${target.arch.pointerBytes * 8} 位），实际为 ${TypeDisplay.type(memory)}",
                        )
                        SemaType.Error
                    }
                }
            }

            effectiveName == "Volatile" -> {
                if (ast.args.size != 1) {
                    diagnostics.error(Category.Type, ast.span, "Volatile 必须有一个类型参数 Volatile[T]")
                    SemaType.Error
                } else when (val memory = resolveType(ast.args[0])) {
                    is SemaType.Error -> SemaType.Error
                    else -> if (volatileMemoryOk(memory)) {
                        SemaType.Ptr(memory, volatile = true)
                    } else {
                        diagnostics.error(
                            Category.Type, ast.span,
                            "Volatile[T] 第一版只支持标量或定长标量数组，实际为 ${TypeDisplay.type(memory)}",
                        )
                        SemaType.Error
                    }
                }
            }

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
                    if (ok is SemaType.PhaseInt || err is SemaType.PhaseInt) {
                        diagnostics.error(Category.Result, ast.span, "Result 不能存储编译期整数，请先物化为定宽整数")
                        SemaType.Error
                    } else if (ok is SemaType.Mark || err is SemaType.Mark) {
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
        if (ast.inner is ArrayType && !ast.fromMultiDim) {
            warnOnce(ast.span.toString() + "D") {
                reportDiag(Diag.NestedArrayType, ast.span, "嵌套数组类型 [[T, M], N] 可简写为 [T, N, M]")
            }
        }
        // 静态界是编译期整数表达式(如 [T, N + 1]);动态界仍只接受单个名字,
        // 仅 bitcast 构造位捕获局部绑定或 ffi 签名链接参数(见 dynArrayMisplaced)。
        val inner = resolveType(ast.inner)
        val sizeName = (ast.size as? NameExpr)?.name
        var sizeInvalid = false

        fun staticSize(): Int? {
            val value = constEval(ast.size, "定长数组尺寸", defOk = true)
            if (value == null) {
                sizeInvalid = true
                return null
            }
            val v = (value as? ConstVal.I)?.v
            if (v == null) {
                diagnostics.error(Category.Type, ast.size.span, "定长数组的尺寸必须是整数")
                sizeInvalid = true
                return null
            }
            if (v.bitLength() > 31) {
                diagnostics.error(Category.Type, ast.size.span, "定长数组的尺寸超出支持范围(最大 ${Int.MAX_VALUE})")
                sizeInvalid = true
                return null
            }
            return v.toInt()
        }

        // 单名未命中常量时保留动态界回退;其余形态必须整体完成静态求值。
        val constN = if (sizeName == null || constants[sizeName] != null) staticSize() else null
        when {
            inner !is SemaType.Error && !inner.isArrayElemAllowed -> {
                diagnostics.error(
                    Category.Unimplemented,
                    ast.span,
                    "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)"
                )
                SemaType.Error
            }

            sizeInvalid -> SemaType.Error

            constN != null && constN <= 0 -> {
                val detail = if (ast.size is IntLit) "得到 $constN" else "常量 ${ast.sizeText} = $constN"
                diagnostics.error(Category.Type, ast.span, "定长数组的尺寸必须为正($detail)")
                SemaType.Error
            }

            constN != null -> SemaType.Array(inner, constN)

            // ffi 签名链接:界与长度参数同值(&[T, n] 经独立参数传长度)。
            sizeName != null && dynBoundParamScope?.contains(sizeName) == true -> SemaType.Array(
                inner, null, DynBound.Ffi(sizeName, dynBoundParamScope!!.getValue(sizeName))
            )

            // 构造位捕获:界是 i32 局部绑定在构造位点的当前值(冻结)。
            sizeName != null && dynBoundValueScope -> {
                val sym = lookupQuiet(sizeName)
                if ((sym is LocalSymbol || sym is ParamSymbol) && sym.type == SemaType.I32) {
                    // 符号注入 TypeAst:Desugar 按此产出已解析的 CoreNameExpr。
                    ast.dynBoundSymbol = sym
                    SemaType.Array(inner, null, DynBound.Local(sizeName))
                } else if (sym is LocalSymbol || sym is ParamSymbol) {
                    diagnostics.error(
                        Category.Type, ast.span,
                        "视图的界绑定 $sizeName 必须是 i32(得到 ${TypeDisplay.type(sym.type)})",
                    )
                    SemaType.Error
                } else {
                    diagnostics.error(
                        Category.Name, ast.span,
                        "尺寸名 $sizeName 未定义(需要 def 整数常量、i32 局部绑定或 ffi 长度参数)",
                    )
                    SemaType.Error
                }
            }

            sizeName != null -> {
                diagnostics.error(
                    Category.Unimplemented, ast.span,
                    "命名尺寸 $sizeName 需要 def 整数常量;动态界只在 bitcast 构造位与 ffi 签名可用",
                )
                SemaType.Error
            }

            else -> {
                diagnostics.error(Category.Unimplemented, ast.span, "动态数组尺寸暂只支持单个绑定名")
                SemaType.Error
            }
        }
    }

    is PtrType -> when (val inner = resolveType(ast.inner)) {
        is SemaType.Error -> SemaType.Error

        is SemaType.PhaseInt -> {
            diagnostics.error(Category.Type, ast.span, "指针元素不能是编译期整数")
            SemaType.Error
        }

        // &T 承诺"存在一个有效元素";unit/never 是零大小/无值,元素无意义。
        // 裸地址(无内容主张)用 *never(承诺光谱最底极)。
        SemaType.Unit, SemaType.Never -> {
            diagnostics.error(
                Category.Type, ast.span,
                "指针元素不能是 unit/never(零大小;不透明裸地址用 *never)",
            )
            SemaType.Error
        }

        else -> SemaType.Ptr(inner)
    }

    is AddrType -> {
        val inner = resolveType(ast.inner)
        if (inner is SemaType.Error) SemaType.Error
        else if (inner is SemaType.PhaseInt) {
            diagnostics.error(Category.Type, ast.span, "裸地址元素不能是编译期整数")
            SemaType.Error
        } else SemaType.Addr(inner)
    }

    is ParenType -> {
        warnRedundantParenType(ast)
        resolveType(ast.inner, returnPosition)
    }

    is GlobalPathType -> {
        val shown = ast.segments.joinToString(".")
        // 内部名直接查平面表(依赖模块的类型已内部名化)。
        when (val internal = globalResolve(ast.segments)) {
            null -> {
                if (currentRoot().isEmpty()) {
                    diagnostics.error(Category.Name, ast.span, ":: 路径需要清单依赖(当前文件无 [deps] 归属):$shown")
                } else {
                    diagnostics.error(Category.Name, ast.span, globalPathMessage(ast.segments))
                }
                SemaType.Error
            }

            in genericStructs -> {
                if (ast.args.isEmpty()) {
                    diagnostics.error(Category.Type, ast.span, "泛型 struct ::$shown 需要类型实参")
                    SemaType.Error
                } else {
                    instantiateStructByAst(genericStructs.getValue(internal), ast.args, ast.span)
                }
            }

            in structs, in variantTypes, in enumTables, in marks -> {
                if (ast.args.isNotEmpty()) {
                    diagnostics.error(Category.Type, ast.span, "类型 ::$shown 不接受类型实参")
                    SemaType.Error
                } else when (internal) {
                    in structs -> SemaType.Struct(internal)
                    in marks -> SemaType.Mark(internal)
                    else -> SemaType.Variant(internal)
                }
            }
            else -> {
                diagnostics.error(Category.Name, ast.span, ":: 路径不是类型:$shown")
                SemaType.Error
            }
        }
    }

    is BuiltinPathType -> {
        if (ast.args.isNotEmpty()) {
            diagnostics.error(Category.Type, ast.span, "内建路径 %%${ast.segments.joinToString(".")} 不接受类型实参")
            SemaType.Error
        } else BuiltinTree.typeAt(ast.segments) ?: run {
            diagnostics.error(
                Category.Name, ast.span,
                "%% 路径不存在:${ast.segments.joinToString(".")}(内建树见 docs/name-system.md)",
            )
            SemaType.Error
        }
    }

    is OrType -> {
        if (!returnPosition && !bindPosition) diagnostics.error(
            Category.Result, ast.span, "T or E 只能用于函数返回位置；存储结果请使用 Result[T, E]"
        )
        val ok = resolveType(ast.ok)
        val err = resolveType(ast.err)
        if (ok is SemaType.PhaseInt || err is SemaType.PhaseInt) {
            diagnostics.error(Category.Result, ast.span, "T or E 不能携带编译期整数，请先物化为定宽整数")
            SemaType.Error
        } else if (ok is SemaType.Mark || err is SemaType.Mark) {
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

    is UnionType -> unionType(ast)
}

/** 数值后缀域(派生自 BuiltinTypes;'i64 的 i64 即类型名)。 */

/** 数值类型名 -> Bits(注册表派生;旧实现按名字形状算宽度,i032 会静默解析成 i32)。 */
internal fun Check.bitsTypeOf(name: String): SemaType.Bits? = BuiltinTypes.byName[name] as? SemaType.Bits

internal fun Check.numericWidthError(name: String): String {
    val kind = when (name.firstOrNull()) {
        'f' -> "浮点"
        'i' -> "有符号整数"
        'u' -> "无符号整数"
        else -> "数值类型"
    }
    // 整型域 i2..u65536 平等合法;此处实际只覆盖越界、浮点非梯内与前导零等形态。
    val legal = if (name.firstOrNull() == 'f') "f16/f32/f64/f128" else "i2..i65536 / u2..u65536(无前导零)"
    return "$kind 宽度须在 $legal 内：$name"
}

internal fun Check.typeNameOf(bits: SemaType.Bits): String =
    (if (bits.arith == NumArith.Unsigned) "u" else "i") + bits.width

/**
 * 动态界 Array 错位扫描:界来源(Array.dynBound)只允许直接被 Ptr(`&[T, n]`
 * 有担保视图)或 *T(`*[T, n]` 程序员管理地址)包裹;托管位(裸 Array、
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
        "动态界只合法于 &[T, N] 视图或 *[T, N] 程序员管理地址(外层需 & 或 * 前缀);托管数组的尺寸必须编译期已知",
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
