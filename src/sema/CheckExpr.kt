package lumos.sema

import lumos.ast.*
import lumos.builtin.BuiltinTree
import lumos.builtin.withSpan
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Diag
import lumos.shared.diag.Span
import lumos.shared.num.FloatLiteral
import lumos.shared.num.IeeeFormat
import java.math.BigInteger

/**
 * 表达式层检查：表达式分派([expr])与各形态(名字/一元/转换/下标/二元/
 * 构造/字面量定型/lambda/catch/if/块值)。伪整型物化引擎在
 * CheckPseudoInt.kt，match 与模式绑定在 CheckPattern.kt。
 * 类壳与相位驱动见 Check.kt。
 */

/** 二元运算的运算子分组(每次检查共享,不再随调用重建)。 */
private val ARITH_BIT_OPS = setOf(
    BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div, BinOp.Mod,
    BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor,
)
private val ORDER_COMPARE_OPS = setOf(BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge)
private val TUPLE_LIFT_OPS = ARITH_BIT_OPS + setOf(BinOp.Shl, BinOp.Shr, BinOp.Rol, BinOp.Ror) + ORDER_COMPARE_OPS
private val COMPARE_OPS = setOf(BinOp.Eq, BinOp.Ne) + ORDER_COMPARE_OPS
private val LOGIC_OPS = setOf(BinOp.BoolAnd, BinOp.BoolOr)

internal fun Check.expr(expr: StandardExpr, allowImmediate: Boolean = false, expected: SemaType? = null): SemaType {
    var ty = when (expr) {
        is TupleExpr -> tupleExpr(expr, expected)

        // 命名实参:调用绑定(directCall 入口)已重写为位置形态;到达此处
        // 即目标不接受命名实参(内建/函数值/变体构造)或脱离了实参位。
        is NamedArgExpr -> {
            diagnostics.error(
                Category.Syntax, expr.span,
                "命名实参只支持直接函数调用(形参名 = 表达式);此处目标按位置传参",
            )
            SemaType.Error
        }

        is MutNewExpr -> {
            // 构造是纯分配:fun/act 均可(写入才是效果)。
            // def 是编译期函数——盒是运行时堆对象,编译期求值无堆,点名。
            if (currentColor == Color.Def) {
                diagnostics.error(Category.Unimplemented, expr.span, "def 求值暂不支持 mut 盒（编译期无堆对象）")
            }
            // 盒边界是具体类型:无提示伪整型按值域梯子凝固。
            var elem = expr(expr.value)
            if (elem is SemaType.PseudoInt) {
                elem = settlePseudo(elem) { t -> materializeExpr(expr.value, t) }
            }
            if (elem is SemaType.Or) {
                diagnostics.error(Category.Type, expr.span, "mut[T] 的元素暂不支持 T or E")
                SemaType.Error
            } else if (elem is SemaType.Ptr) {
                diagnostics.error(Category.Type, expr.span, "mut[T] 暂不支持指针视图元素（包括 &T 与 Volatile[T]）")
                SemaType.Error
            } else {
                // fun/def 创建的盒是局部盒(不逃逸,函数内可写);act 的盒共享语义。
                SemaType.Mut(elem, local = currentColor != Color.Act)
            }
        }

        is IntLit -> intLitType(expr, expected)
        is BoolLit -> SemaType.Bool
        is TriboolLit -> SemaType.Tribool
        is FloatLit -> floatLitType(expr, expected)
        is StringLit -> SemaType.Str
        is CharLit -> SemaType.Char
        is NameExpr -> nameExpr(expr)
        is GlobalPathExpr -> {
            // 表达式位的常量访问(::lib.E);函数/类型仍需调用位/类型位。
            val internal = globalResolve(expr.segments)
            val sym = internal?.let { constants[it] }
            // 静态成员的路径形态 ::dep.A.a:前面的段是类型(::dep.A),末段是成员。
            val staticOwner = if (sym == null && expr.segments.size >= 3) {
                globalResolve(expr.segments.dropLast(1))?.takeIf { isStaticOwner(it) }
            } else null
            if (staticOwner != null) {
                staticPathRef(expr, staticOwner)
            } else if (sym == null) {
                diagnostics.error(
                    Category.Name, expr.span,
                    // 名字本身不可达(不存在 / 级别不够)与"可达但不是常量"分开说。
                    if (internal == null) globalPathMessage(expr.segments)
                    else ":: 路径只在类型位/调用位可用,或作为常量或静态成员访问:${expr.segments.joinToString(".")}",
                )
                SemaType.Error
            } else {
                expr.replacement = NameExpr(internal, expr.span).also {
                    it.symbol = sym
                    it.type = sym.type
                }
                sym.type
            }
        }
        is BuiltinPathExpr -> {
            // 清单根(%%manifest.arch/env):登记事实的编译期字符串——与
            // %%logic.* 同机制直译字面量,def 域由此拿到目标事实。
            // %%manifest 不做自动导入:仅此两字段,其余点名。
            if (expr.segments.firstOrNull() == "manifest") {
                val v = manifestFieldValue(expr.segments)
                if (v == null) {
                    diagnostics.error(
                        Category.Name, expr.span,
                        "%%manifest 仅提供 arch 与 env 两个字段:${expr.segments.joinToString(".")}",
                    )
                    return SemaType.Error
                }
                expr.replacement = StringLit(v, expr.span)
                return expr(expr.replacement!!, allowImmediate, expected)
            }
            // 调用位由 [call] 拦截重写;值位分派:内建常量(%%logic.*)直译
            // 字面量(与裸名 true/false 的 ConstSymbol 引用同构,shadow 后
            // 路径恒指真身);prelude 直连函数(@runtime(%%path))是普通 Lumos
            // 函数、可作函数值——先查 pathFuns;内建树函数不作值(需运行时
            // 实体);其余点名不存在。
            val lit = lumos.builtin.BuiltinValues.byPath[expr.segments]
            if (lit != null) {
                expr.replacement = lit.withSpan(expr.span)
                val t = expr(expr.replacement!!, allowImmediate, expected)
                expr.type = t
                recordExprDomain(expr, t)
                return t
            }
            val preludeSym = lumos.builtin.BuiltinPrelude.pathFuns[expr.segments]
            if (preludeSym != null) {
                expr.replacement = NameExpr(preludeSym.coreName ?: preludeSym.name, expr.span).also {
                    it.symbol = preludeSym
                    it.type = preludeSym.type
                }
                return preludeSym.type
            }
            if (BuiltinTree.funcs.containsKey(expr.segments)) {
                diagnostics.error(
                    Category.Name, expr.span,
                    "%% 路径只在类型位与调用位可用(内建函数不作值)",
                )
                return SemaType.Error
            }
            diagnostics.error(
                Category.Name, expr.span,
                "%% 路径不存在:${expr.segments.joinToString(".")}(内建树见 docs/name-system.md)",
            )
            SemaType.Error
        }

        is GroupExpr -> {
            warnRedundantParen(expr)
            expr(expr.inner, allowImmediate, expected)
        }
        is ResultExpr -> resultExpr(expr, expected)
        is WrapExpr -> wrapExpr(expr, expected)

        is UnaryMinus -> unaryMinus(expr, expected)
        is NotExpr -> notExpr(expr, expected)
        is FnAddrExpr -> fnAddrExpr(expr)

        is CastExpr -> castExpr(expr)

        is BinaryExpr -> binary(expr, expected)
        is FieldExpr -> {
            // Check 已重写的名字引用(模块常量 alias.E / 类型成员 / 静态成员 A.a):
            // 重写不是幂等的——再按字段访问解析会落到「只能对结构体取字段」,重查
            // (常量初值先推导后体检查、效果探针)直接按承载的符号取类型。
            val carrier = if (expr.asNameRef) expr.receiver as? NameExpr else null
            val carried = carrier?.symbol
            if (carrier != null && carried != null) {
                if (carried is ConstSymbol) constRefType(carrier, carried) else carried.type
            } else {
                // 模块别名成员(表达式位):alias.E 常量访问(pub 面),重写为内部名。
                val recvName = (expr.receiver as? NameExpr)?.name
                if (recvName != null && lookupQuiet(recvName) == null && fileImport(recvName) != null) {
                    val target = fileImport(recvName)!!
                    val internal = (moduleMember(target, expr.field) as? ModuleMember.Visible)?.internal
                    if (internal == null) {
                        diagnostics.error(Category.Name, expr.span, moduleAccessMessage(recvName, target, expr.field, "名称"))
                        SemaType.Error
                    } else if (ownerFileOf(internal) == currentFileKey) {
                        diagnostics.error(Category.Name, expr.span, "名称 ${expr.field} 被屏蔽(循环导入)")
                        SemaType.Error
                    } else {
                        val sym = constants[internal]
                        if (sym == null) {
                            diagnostics.error(Category.Name, expr.span, "$recvName.${expr.field} 不是常量")
                            SemaType.Error
                        } else {
                            // 重写为名字引用:receiver 承载内部名,Desugar 按名产出。
                            expr.receiver = NameExpr(internal, expr.fieldSpan ?: expr.span).also {
                                it.symbol = sym
                                it.type = sym.type
                            }
                            expr.asNameRef = true
                            sym.type
                        }
                    }
                } else if (recvName != null && isQualifiedTypeName(recvName, lookupQuiet(recvName))) {
                    // 类型成员限定值引用:Color.red(无载荷变体成员的 tag 值)。
                    // typeMemberRef 返回 null(receiver 非类型名)时落回字段访问路径。
                    typeMemberRef(expr, recvName)
                        ?: fieldType(expr(expr.receiver), expr.field, expr.span)
                        ?: SemaType.Error
                } else {
                    // 静态成员访问:A.a——A 是本文件可见的 struct/mark/泛型 struct 模板(值/函数
                    // 绑定遮蔽时不算,落回字段访问);或 lib.A.a——owner 经模块别名到达
                    // (::dep.A.a 是整条路径折成的单个路径表达式,由 GlobalPathExpr 分支处理)。
                    val owner = recvName?.let { staticOwnerInternal(it) } ?: qualifiedStaticOwner(expr.receiver)
                    if (owner != null) {
                        staticMemberRef(expr, owner)
                    } else {
                        fieldType(expr(expr.receiver), expr.field, expr.span) ?: SemaType.Error
                    }
                }
            }
        }

        is IndexExpr -> indexExpr(expr)
        is DerefExpr -> derefExpr(expr)

        is CallExpr -> call(expr, allowImmediate, expected)
        is NewExpr -> newExpr(expr)
        is ArrayLit -> arrayLit(expr, expected)
        is MapLit -> mapLit(expr, expected)
        is MatchExpr -> matchExpr(expr, expected)
        is OrChain -> orChain(expr, expected, allowImmediate)
        is IfExpr -> ifExpr(expr, expected)
        is WhileExpr -> whileExpr(expr)
        is ForExpr -> forExpr(expr)
        is PinExpr -> pinExpr(expr)
        is WithEnvExpr -> withEnvExpr(expr)
        // 跳转表达式:产出 VoidNever——不经下方门控收口(节点自身是控制流,
        // 不是「被消费的值」);其位置的合法性由块尾/语句位特判保证,表达式
        // 中间的直接消费在 expect/运算位容忍(永不执行——never 语义)。
        is ReturnExpr -> returnExpr(expr)
        is LeaveExpr -> leaveExpr(expr)
        is BreakExpr -> breakExpr(expr)
        is ContinueExpr -> continueExpr(expr)
        is BlockExpr -> {
            // 统一模型:花括号必须绑定到语法结构。裸块被拒绝——意图猜测按信号
            // 强度分层(见 bareLambdaIntent),只产生漏判(退化到 run 建议),不产生
            // 误导;unit 字面量 `()`(bare=false)不受影响。
            if (expr.bare) {
                val lambdaIntent = bareLambdaIntent(expr.block, expected)
                if (lambdaIntent) {
                    diagnostics.error(
                        Category.Syntax, expr.span,
                        "lambda 只允许出现在调用尾部——值化经 lambda 内建(lambda { ... })",
                    )
                } else {
                    diagnostics.error(
                        Category.Syntax, expr.span,
                        "裸块被拒绝——花括号必须绑定到语法结构(立即求值块用 run { ... })",
                    )
                }
                // 容错:lambda 意图且期望函数类型提供参数时绑定 it(镜像 lambdaExpr
                // 隐式绑定——元数 1 为参数,元数 ≥2 为参数打包元组),体检查按"假设
                // lambda 合法"继续,零"未定义名字 it"级联;run 意图不预绑定。
                // 体照常检查(体内的名字/类型错误不丢;参数容错绑定),节点凝固为 Error 防级联。
                blockValue(expr.block, expected, gated = false, bareIt = lambdaIntent)
                SemaType.Error
            } else {
                var t = blockValue(expr.block, expected)
                // 过滤处理块:未处理的错误重抛——块的类型是 成功类型 or 剩余错误。
                expr.orFilter?.let { if (t != SemaType.Error) t = SemaType.Or(t, it.remaining) }
                val dom = blockValueDomain(expr.block)
                if (dom != null) exprDomains[expr] = dom else exprDomains.remove(expr)
                val fdom = blockFieldDomain(expr.block)
                if (fdom != null) exprFieldDomains[expr] = fdom else exprFieldDomains.remove(expr)
                val pdom = blockPayloadDomain(expr.block)
                if (pdom != null) exprPayloads[expr] = pdom else exprPayloads.remove(expr)
                t
            }
        }
        is FailExpr -> failExpr(expr)
        // lambda 字面量 × 联合期望:唯一物化路径 = 恰好一个函数类型成员(按它检查,随后加宽)。
        is LambdaExpr -> lambdaExpr(expr, lambdaExpected(expected, expr))
        is UnsupportedExpr -> {
            diagnostics.error(Category.Unimplemented, expr.span, expr.reason)
            SemaType.Error
        }
        // 留在树里的 DSL 词(有处理器的在建树时已展开):没有处理器的点名一次;处理器已点名的
        // 不重复报。类型一律凝固为 Error(外围不级联)。
        is DslWordExpr -> {
            if (!expr.failed) {
                diagnostics.error(Category.Unimplemented, expr.span, "DSL 词 `${expr.name}` 没有对应的处理器")
            }
            SemaType.Error
        }
    }
    // 伪类型 × 具体期望:物化后返回期望类型(声明标注/实参/return/数组元素
    // 等所有传期望的位置都经此收口)。
    if (ty is SemaType.PseudoInt && expected is SemaType.Bits && expected.arith != NumArith.Float) {
        materializeExpr(expr, expected)
        expr.type = expected
        recordExprDomain(expr, expected)
        return expected
    }
    if (ty is SemaType.PseudoInt && expected is SemaType.PhaseInt) {
        if (!phaseSignCompatible(ty.sign, expected)) {
            diagnostics.error(Category.Type, expr.span, "整数值的显式符号与 ${TypeDisplay.type(expected)} 冲突")
        }
        validatePhaseValue(expr.span, ty.value, expected)
        materializePhaseExpr(expr, expected)
        expr.type = expected
        return expected
    }
    // 伪值 × 泛型参数:整棵字面量树吸收为 Var 类型(值域检查推迟到单态化替换)。
    if (ty is SemaType.PseudoInt && expected is SemaType.Var) {
        absorbPseudoIntoVar(expr, expected)
        expr.type = expected
        exprDomains.remove(expr)
        return expected
    }
    // 联合的隐式加宽(含伪整型的唯一物化路径):成员类型的值在期望联合处直接合法,
    // 节点类型定为联合并由 Desugar 合成成员构造;值域精确到该成员(见 CheckUnion.kt)。
    widenExpr(expr, expected, ty)?.let { widened ->
        ty = widened
        expr.type = ty
        return ty
    }
    if (ty == SemaType.Bool && expected == SemaType.Tribool && isBoolLiteralConst(expr)) {
        adaptBoolLiteralToTribool(expr)
        ty = SemaType.Tribool
    }
    expr.type = ty
    // 禁止使用标记门控:Void 值(while/for 表达式产出)的任何使用点名——
    // 绑定/运算/实参/print 等所有消费路径都经 expr() 求值,门在此收口。
    // 点名后凝固为 Error:外层传播(括号分组/运算/调用)走既有 Error 容忍
    // 通道,单次点名、零级联。
    // VoidUnit(循环会结束的禁用 Unit)在值位点名——循环是语句的语法纪律。
    // VoidNever(恒真循环/跳转——永不完成)不拦:位置不可达,值永不出现,
    // expect/运算位的容忍通道按 never 语义吸收(与 ⊥ 同例)。
    if (ty is SemaType.VoidUnit) {
        diagnostics.error(
            Category.Type, expr.span,
            "循环(while/for)的值禁止使用——循环是语句:只执行,不产出可使用的值",
        )
        expr.type = SemaType.Error
        exprDomains.remove(expr)
        return SemaType.Error
    }
    // 括号透明:立即处理型标记随内层。
    if (expr is GroupExpr) {
        if (expr.inner in immediateNodes) immediateNodes += expr else immediateNodes.remove(expr)
    }
    recordExprDomain(expr, ty)
    return ty
}

/**
 * 名字引用:作用域查找、未用 Result 回记、lambda 捕获注记;函数名作值
 * 仅限全 val 参数且不带 mark 的 fun(其余尚不支持,Builtin 一律拒绝)。
 */
/**
 * `&f` 函数取地址:操作数限 ffi 函数(带体/无体);类型 `*fn 签名`。
 * 免能力授予(受控入口,读出/调用须再经 bitcast 的 @rawmem 通道);
 * 链接期常量——def 域不可求值,顶层 val 右侧([Check.inConstInit])合法并
 * 触发链接期分级。
 */
internal fun Check.fnAddrExpr(expr: FnAddrExpr): SemaType {
    // 括号是透明包装;bitcast/as/to 比 & 紧——`&f bitcast u64` 的 operand
    // 是 CastExpr,点名引导到 `(&f) bitcast u64`。
    val unwrapped = (expr.operand as? GroupExpr)?.inner ?: expr.operand
    val target = unwrapped as? NameExpr
    if (target == null) {
        val hint = if (unwrapped is CastExpr) "(& 比 cast 优先级低,写 (&f) bitcast u64)" else ":&timer_handler"
        diagnostics.error(Category.Syntax, expr.span, "& 的操作数是 ffi 函数名$hint")
        expr(expr.operand)
        return SemaType.Error
    }
    val fn = lookupScoped(target.name, target.span)?.first as? FunSymbol
    target.symbol = fn
    // 取地址面(RFC §3):被取地址的函数是代码生成档根(函数指针可达,
    // 与调用图无关——调用边闭包追不到)。
    fn?.decl?.let { scheduler?.genRoots?.add(it) }
    when {
        fn == null -> {
            // & 只能作用于 ffi 函数名;对变量/字段取地址的常见误解(来自 C 的 &x)
            // 按对象类别给针对性引导:值对象与身份对象的共享方式不同。
            val sym = lookupScoped(target.name, target.span)?.first
            when (sym?.type) {
                is SemaType.Mut ->
                    diagnostics.error(
                        Category.Type, target.span,
                        "身份对象本身就是对共享内容的引用,无法取地址/引用:" +
                            "${target.name} 是 mut 盒,读写穿 `[]` 操作的是同一个盒",
                    )
                // 内建函数(type 是 Fun)不是 ffi 函数,不能取地址。
                is SemaType.Fun ->
                    diagnostics.error(Category.Type, target.span, "& 的操作数是 ffi 函数名:${target.name} 不是函数")
                null -> diagnostics.error(Category.Type, target.span, "& 的操作数是 ffi 函数名:${target.name} 不是函数")
                else ->
                    diagnostics.error(
                        Category.Type, target.span,
                        "不得对值对象取地址/引用:${target.name} 是值类型 ${sym!!.type}," +
                            "拷贝即产生独立副本;要共享可变内容,改用身份对象(mut 盒)包裹或引用 identity struct",
                    )
            }
            return SemaType.Error
        }
        fn.isRuntime -> {
            diagnostics.error(Category.Type, target.span, "@runtime 协议函数不能取地址(符号是模块内约定)")
            return SemaType.Error
        }
        !fn.isFfi -> {
            diagnostics.error(
                Category.Type, target.span,
                "只有 ffi 函数可取地址:${fn.name} 是普通函数(ABI 含隐式环境参数,地址无外部语义)",
            )
            return SemaType.Error
        }
    }
    if (currentColor == Color.Def && !inConstInit) {
        diagnostics.error(Category.Type, expr.span, "函数地址是链接期常量,def 域不可求值")
        return SemaType.Error
    }
    // 顶层 val 右侧:该 val 分级为链接期常量(实体化全局,引用点 load)。
    if (inConstInit) currentConstDecl?.linked = true
    return SemaType.Addr(fn.type)
}

internal fun Check.nameExpr(expr: NameExpr): SemaType {
    // lambda 隐式参数 it 的针对性诊断:完全不可解析且在 lambda 内时,
    // 点名不可用原因(期望未提供参数/显式参数互斥),不走通用"未定义的名字"。
    if (expr.name == "it" && lookupQuiet("it") == null) {
        val ctx = lambdaCtxs.lastOrNull()
        if (ctx != null) {
            val reason = if (ctx.expr.params.isNotEmpty()) {
                "当前 lambda 显式写出了参数(it 不产生隐式绑定;请直接使用参数名或移除参数表)"
            } else {
                "期望函数类型没有为 lambda 提供参数类型(请补类型注解,或显式写出参数)"
            }
            diagnostics.error(Category.Name, expr.span, "lambda 的隐式参数 it 不可用:$reason")
            expr.symbol = null
            expr.type = SemaType.Error
            return SemaType.Error
        }
    }
    val found = lookupScoped(expr.name, expr.span)
    val s = found?.first
    if (s != null) unusedResults.remove(s)
    if (s != null && s in implicitItSymbols) implicitItUsed += s
    if (s is LocalSymbol || s is ParamSymbol) argumentAccess.forEach { it.reads.add(s) }
    expr.symbol = s
    if (found != null) noteCapture(s!!, found.second, expr.span)
    if (s is VariantSymbol && s.payload != null) {
        diagnostics.error(Category.Type, expr.span, "${s.name} 需要参数")
    }
    if (s is VariantSymbol) {
        if ((variants[s.name]?.size ?: 0) > 1) {
            // 跨类型同名:裸名歧义,限定名是唯一消歧路径。
            diagnostics.error(
                Category.Name, expr.span,
                "变体成员 ${s.name} 同名于多个类型,请用限定名:${s.variantTypeName}.${s.name}",
            )
            return SemaType.Error
        }
        // 裸名值引用:限定名(Type.member)是规范形态,裸名进入限制过渡期
        // (match 模式位不警告——scrutinee 类型已约束,裸名天然无歧义)。
        diagnostics.warning(
            Category.Name, expr.span,
            "变体成员的裸名引用计划受限,建议限定名:${s.variantTypeName}.${s.name}",
        )
    }
    return when (s) {
        is FunSymbol -> {
            // 函数值位引用边(调度器账本;值逃逸是运行时可达,与调用边同级)。
            scheduler?.edge(currentFun ?: currentConstDecl, s.decl)
            // env 依赖的函数值位引用记录(依赖含推断位,post-pass 判定)。
            pendingEnvFunValues += s to expr.span
            if (s.isRuntime) {
                diagnostics.error(
                    Category.Unimplemented, expr.span,
                    "@runtime 协议函数只能直接调用,不能作为函数值(符号直译不走适配器)",
                )
                SemaType.Error
            } else if ("rawmem" in s.domains) {
                // 能力沿值逃逸则不可追踪(与 @runtime 同纪律)。
                diagnostics.error(
                    Category.Unimplemented, expr.span,
                    "@rawmem 能力域函数只能直接调用,不能作为函数值",
                )
                SemaType.Error
            } else if (s.isVariadic) {
                diagnostics.error(
                    Category.Unimplemented, expr.span,
                    "vararg ffi 函数只能直接调用,不能作为函数值(适配器是固定元数)",
                )
                SemaType.Error
            } else if (s.type.isPhaseOnly) {
                diagnostics.error(
                    Category.Unimplemented, expr.span,
                    "签名含 int/sint/uint 的 def 是编译期专用函数，只能直接调用，不能作为函数值",
                )
                SemaType.Error
            } else if (s.paramKinds.any { it == BindKind.Inout }) {
                diagnostics.error(Category.Unimplemented, expr.span, "带 inout 参数的函数不能作为函数值")
                SemaType.Error
            } else if (s.type.params.any { it is SemaType.Mark } || s.type.ret is SemaType.Mark) {
                diagnostics.error(Category.Unimplemented, expr.span, "带 mark 的函数不能作为函数值")
                SemaType.Error
            } else if (s.name in genericFuns || s.type.params.any { it is SemaType.Var } || s.type.ret is SemaType.Var) {
                diagnostics.error(Category.Unimplemented, expr.span, "泛型函数不能作为函数值(仅支持直接调用)")
                SemaType.Error
            } else s.type
        }

        is BuiltinSymbol -> {
            diagnostics.error(Category.Unimplemented, expr.span, "内建函数值尚未实现")
            SemaType.Error
        }

        is ConstSymbol -> constRefType(expr, s)

        else -> {
            val baseType = s?.type ?: SemaType.Error
            // pin 作用域内，pinned 变量直接视为 &T（指针），可作为稳定地址传给 FFI。
            // 本地绑定与参数都有绑定槽（prologueParam 为全部参数建槽），均可给出稳定地址。
            if (s != null && s in pinned && (s is LocalSymbol || s is ParamSymbol) &&
                s.type !is SemaType.Addr && s.type !is SemaType.Ptr
            ) {
                SemaType.Ptr(s.type)
            } else if (expr.name in genericFuns) {
                // 泛型函数不能作为函数值
                diagnostics.error(Category.Unimplemented, expr.span, "泛型函数不能作为函数值(仅支持直接调用)")
                SemaType.Error
            } else {
                baseType
            }
        }
    }
}

/** 下标接收位是否是对常量的限定引用形态(静态成员 `A.a` / `lib.A.a` / `::dep.A.a`):
 *  这些形态在求值时重写为名字引用,链接期数组常量在下标接收位合法。 */
internal fun Check.isConstRefReceiver(e: StandardExpr): Boolean = when {
    e !is FieldExpr ->
        e is GlobalPathExpr && e.segments.size >= 3 &&
            globalResolve(e.segments.dropLast(1))?.let { isStaticOwner(it) } == true
    e.asNameRef -> true
    else -> {
        val recvName = (e.receiver as? NameExpr)?.name
        (recvName != null && staticOwnerInternal(recvName) != null) || qualifiedStaticOwner(e) != null
    }
}

/**
 * 常量引用的纪律(顶层 val 与静态成员常量同一条路):依赖边、链接期常量的引用位
 * 门禁(def 域不可求值、数组只能按下标引用)、前向/自引用点名。[expr] 是承载符号的
 * 名字引用——模块常量(`alias.E`)与静态成员(`A.a`)经 Check 重写后同样走这里。
 */
internal fun Check.constRefType(expr: NameExpr, s: ConstSymbol): SemaType {
    // 常量引用边(调度器账本;常量被引用则其初值引用面可达)。
    scheduler?.edge(currentFun ?: currentConstDecl, s.decl)
    return when {
        // 链接期常量:def 域不可求值(能被 fun 使用,不能被 def 使用)。
        s.linked && currentColor == Color.Def && !inConstInit -> {
            diagnostics.error(
                Category.Type, expr.span,
                "链接期常量 ${s.name} 编译期不可求值,def 域不能引用(初值含 & 函数地址)",
            )
            SemaType.Error
        }
        // 链接期数组常量:裸布局全局,只能按下标引用(整体是托管对象,
        // 布局不兼容)——下标接收位由 indexExpr 设 linkedConstIndexCtx。
        s.linked && !linkedConstIndexCtx && s.type is SemaType.Array -> {
            diagnostics.error(
                Category.Unimplemented, expr.span,
                "链接期数组常量 ${s.name} 只能按下标引用(整体引用未实施)",
            )
            SemaType.Error
        }
        else -> {
            // 顶层 val 右侧引用链接期常量:链接期性沿引用传播。
            if (inConstInit && s.linked) currentConstDecl?.linked = true
            // 省略类型的顶层 val 按声明序推导:引用点仍是占位(类型未回填)
            // 的更晚声明/自身常量是前向引用——此前静默携带 Error 类型,
            // 拖到 CoreVerifier 才以内部错误现形。
            if (isForwardConstRef(s)) {
                diagnostics.error(
                    Category.Name, expr.span,
                    "常量 ${s.name} 在引用点尚未声明:省略类型的常量按声明序推导,常量必须先声明后引用(不能引用自身)",
                )
                SemaType.Error
            } else {
                s.type
            }
        }
    }
}

/**
 * 常量类型推导窗口内的前向/自引用:被引用常量省略了类型且仍是占位(类型未
 * 回填),声明序不早于推导中的常量。带类型标注的常量注册期类型已知,前向
 * 引用照常合法;更早的占位只会是语法错误降级(lenient 通道,已有诊断),不点名;
 * 窗口外(函数体检查等)所有占位已回填,恒为 false。
 */
private fun Check.isForwardConstRef(s: ConstSymbol): Boolean {
    val inferring = inferringConst ?: return false
    val decl = s.decl as? ConstDecl ?: return false
    if (decl.type != null || decl.semaType != null) return false
    val cur = constRanks[inferring] ?: return false
    val ref = constRanks[decl] ?: return false
    return ref >= cur
}

/**
 * as Result:立即处理型的 `T or E` 值 → 可存储的 Result(同型,运行期不变,只是许可的标记)。
 * 接受返回 T or E 的直接调用,以及由它起头且未收束的 or 链(`(f(1) or f(2)) as Result`);
 * 普通的 Result 值不能重复封装。期望是错误侧更宽的 Result 时做错误侧加宽(与 return 位同律)。
 */
internal fun Check.wrapExpr(expr: WrapExpr, expected: SemaType?): SemaType {
    val inner = expr.inner
    val innerTy = inOrValuePosition { expr(inner, allowImmediate = true) }
    val value = unwrapGroup(inner)
    val unhandledChain = (value as? OrChain)?.takeIf { it in immediateNodes && innerTy is SemaType.Or }
    if (!immediateCall(inner) && unhandledChain == null) {
        diagnostics.error(
            Category.Result, expr.span,
            "as Result 只能用于返回 T or E 的调用(或其未收束的 or 链),不能重复封装普通 Result",
        )
        return SemaType.Error
    }
    val from = innerTy as? SemaType.Or
    val want = expected as? SemaType.Or
    if (from != null && want != null && from != want && from.ok == want.ok && errWidensTo(from.err, want.err)) {
        // 链/调用节点标上错误侧加宽:下降时把 err 载荷包成期望联合的成员。
        value.widenOr = from to want
        value.type = want
        return want
    }
    return innerTy
}

internal fun Check.unaryMinus(expr: UnaryMinus, expected: SemaType?): SemaType {
    // 期望透传给内侧无后缀字面量(or -1 的 -1 适配 ok 类型);
    // 无符期望下取负仍由能力检查拒绝。
    val t = expr(expr.inner, expected = expected?.takeIf { e -> e is SemaType.Bits || e is SemaType.PhaseInt })
    // 元组逐元素取负。
    if (Tuples.isTuple(t)) {
        val elems = Tuples.elements((t as SemaType.Struct).name) ?: return SemaType.Error
        val tup = TupleExpr(
            null,
            elems.indices.map { i -> TupleFieldExpr(null, UnaryMinus(FieldExpr(expr.inner, "v${i + 1}", expr.span), expr.span)) },
            expr.span,
        )
        return expr(tup).also { expr.type = it }
    }
    // 伪值折叠取负(值已知,继续以伪类型传播)。
    if (t is SemaType.PseudoInt) {
        expr.type = SemaType.PseudoInt(t.value.negate(), t.sign)
        return expr.type as SemaType.PseudoInt
    }
    if (t is SemaType.PhaseInt) {
        return if (t.sign == SemaType.PseudoSign.Unsigned) {
            diagnostics.error(Category.Type, expr.span, "uint 不能取负，请改用 sint/int")
            SemaType.Error
        } else t
    }
    // 取负要求算术能力(浮点/有符号整数;无符号取负无值语义)。
    return if (t !is SemaType.Bits || (t.arith != NumArith.Float && t.arith != NumArith.Signed)) {
        diagnostics.error(Category.Type, expr.span, "该类型不能取负")
        SemaType.Error
    } else t
}

/** 冗余括号判定:包裹的是原子(或又一层括号)——去掉不改变任何结合。
 *  复合表达式(二元/if/match/or 等)不在此列:`(a * b) + c` 这类未改变
 *  运算顺序的书写性括号不算冗余,语法必需的包裹同样不警告。 */
internal fun parenWrapIsRedundant(inner: StandardExpr): Boolean = when (inner) {
    // BISECT-2b:仅字面量臂
    is GroupExpr -> true
    is IntLit, is FloatLit, is StringLit, is CharLit, is BoolLit, is TriboolLit -> true
    else -> false
}

/** 警告去重:同一位置(双遍解析:声明注册 + 函数体检查)只报一次。 */
internal fun Check.warnOnce(key: String, emit: () -> Unit) {
    if (parenWarned.add(key)) emit()
}

internal fun Check.warnRedundantParen(expr: GroupExpr) {
    val nested = expr.inner is GroupExpr
    if (nested || parenWrapIsRedundant(expr.inner)) {
        warnOnce(expr.span.toString() + (if (nested) "N" else "A")) {
            diagnostics.warning(
                Category.Syntax, expr.span,
                if (nested) "括号嵌套冗余:多层括号可直接折叠"
                else "冗余括号:括号内是原子,去掉不改变语义",
            )
        }
    }
}

/** 元组构造 (e1, ..., eN) / (x: e1, y: e2, ...):元素即字段边界(伪整型按梯子凝固),合成匿名/命名 struct。 */
internal fun Check.tupleExpr(expr: TupleExpr, expected: SemaType?): SemaType {
    // 期望是同元数的元组时逐位下推:Bits 期望传给元素——无后缀字面量与伪整数表达式按期望物化
    // (expr 入口的「伪类型 × 具体期望」收口),与标量位置 `val x: f32 = 1.0` 同律;此前元素不带
    // 期望检查,`(1.0, 2.0)` 在 (f32, f32) 位被定成 f64、`(1, 2)` 在 (i64, i64) 位被定成 i32。
    // 元组期望只传给元组字面量元素(递归到内层字面量);其余类型的期望不改变元素定型。
    val expectedElems = (expected as? SemaType.Struct)?.name?.let { Tuples.elements(it) }
        ?.takeIf { it.size == expr.elements.size }
    val fields = expr.elements.mapIndexed { i, fe ->
        val exp = expectedElems?.getOrNull(i)
        val elemExpected = when {
            exp is SemaType.Bits -> exp
            exp is SemaType.Struct && Tuples.isTupleName(exp.name) && unwrapGroup(fe.expr) is TupleExpr -> exp
            else -> null
        }
        var t = expr(fe.expr, expected = elemExpected)
        if (t is SemaType.PseudoInt) {
            t = settlePseudo(t) { target -> materializeExpr(fe.expr, target) }
            fe.expr.type = t
        }
        Tuples.TupleField(fe.label, t)
    }
    if (fields.any { it.type is SemaType.Or }) {
        diagnostics.error(Category.Type, expr.span, "元组元素暂不支持 T or E")
        return SemaType.Error
    }
    // 零大小槽位约束与元组类型位(resolveType)同一判据:字面量路径同样要点名——
    // 此前漏拦,()`(Unit)、fail(⊥)与全分支跳转的 if/match(VoidNever)作元素
    // 一路带到 CoreToLow 的布局计算才以"非标量字段"内部错误现形。
    expr.elements.forEachIndexed { i, fe ->
        val t = fields[i].type
        if (t == SemaType.Unit || t == SemaType.Never || t is SemaType.VoidNever) {
            diagnostics.error(Category.Type, fe.expr.span, "元组元素不能是 unit/never(零大小槽位 v1 未开放)")
            return SemaType.Error
        }
    }
    expected?.let { e ->
        if (e is SemaType.Struct && Tuples.isTupleName(e.name)) {
            // 元素已点名:外层按 Error 容忍通道处理,不再叠一条整体不匹配。
            if (fields.any { it.type == SemaType.Error }) return SemaType.Error
            val actual = SemaType.Struct(tupleStruct(fields, expr.span))
            if (e != actual) {
                // 点名后凝固为 Error:绑定/实参/return/赋值位随后的 expect 走 Error 容忍通道,同一
                // 不匹配只报一次(此前内外各报一次);解构位没有外层 expect,仍由这里兜底。
                expect(expr.span, e, actual)
                return SemaType.Error
            }
        }
    }
    expr.typeName = tupleStruct(fields, expr.span)
    return SemaType.Struct(expr.typeName!!)
}

/** 取得(必要时合成)元组 struct:登记符号与注入声明(与泛型实例化同通道)。 */
internal fun Check.tupleStruct(fields: List<Tuples.TupleField>, span: Span): String {
    val mangled = Tuples.name(fields)
    if (mangled !in structs) {
        val decl = Tuples.decl(mangled, fields, span)
        structInstantiations[mangled] = decl
        structs[mangled] = lumos.ast.StructSymbol(mangled, decl.fields).also { it.declSpan = span }
        Tuples.register(mangled, fields)
    }
    return mangled
}

/** 元组逐元素提升:算术/按位/次序比较对称,移位只许元组左;标量广播。
 *  次序比较逐位产生 bool 掩码元组;==/!= 不在此列,仍走整体内容相等。 */
internal fun Check.liftTupleBinary(
    expr: BinaryExpr,
    l: StandardExpr,
    r: StandardExpr,
    lTy: SemaType?,
    rTy: SemaType?,
): SemaType {
    val lt = Tuples.isTuple(lTy)
    val rt = Tuples.isTuple(rTy)
    val lElems = (lTy as? SemaType.Struct)?.name?.let { Tuples.elements(it) }
    val rElems = (rTy as? SemaType.Struct)?.name?.let { Tuples.elements(it) }
    val shift = expr.op == BinOp.Shl || expr.op == BinOp.Shr
    if (!lt && rt && shift) {
        diagnostics.error(Category.Type, expr.span, "移位量不能是元组(移位只支持元组左、标量右)")
        return SemaType.Error
    }
    val n = lElems?.size ?: rElems?.size ?: 0
    if (lt && rt && lElems!!.size != rElems!!.size) {
        diagnostics.error(
            Category.Type, expr.span,
            "元组逐元素运算的元数不一致:${TypeDisplay.type(lTy)} 与 ${TypeDisplay.type(rTy)}",
        )
        return SemaType.Error
    }
    val elements = (0 until n).map { i ->
        val li: StandardExpr = if (lt) FieldExpr(l, "v${i + 1}", expr.span) else l
        val ri: StandardExpr = if (rt) FieldExpr(r, "v${i + 1}", expr.span) else r
        val be = BinaryExpr(expr.op, li, ri, expr.span)
        TupleFieldExpr(null, be)
    }
    val tup = TupleExpr(null, elements, expr.span)
    val t = expr(tup)
    expr.type = t
    return t
}

/** 语法/符号上可确定为 bool 字面量常量的表达式(true/false 内建或值恰为 bool 字面量的常量)。 */
internal fun Check.isBoolLiteralConst(e: StandardExpr): Boolean = when (val u = unwrapGroup(e)) {
    is BoolLit -> true
    is NameExpr -> {
        val s = u.symbol
        s is ConstSymbol && s.type == SemaType.Bool && s.value is BoolLit
    }
    is GlobalPathExpr -> u.replacement?.let { isBoolLiteralConst(it) } == true
    is BuiltinPathExpr -> u.replacement?.let { isBoolLiteralConst(it) } == true
    is FieldExpr -> if (u.asNameRef) {
        val s = (u.receiver as? NameExpr)?.symbol
        s is ConstSymbol && s.type == SemaType.Bool && s.value is BoolLit
    } else false
    else -> false
}

/** 把 bool 字面量常量节点改写为 tribool 类型(值 true/false 编码与 tribool 对齐)。 */
internal fun Check.adaptBoolLiteralToTribool(e: StandardExpr) {
    when (val u = unwrapGroup(e)) {
        is BoolLit -> u.type = SemaType.Tribool
        is NameExpr -> u.type = SemaType.Tribool
        is GlobalPathExpr -> u.replacement?.let { adaptBoolLiteralToTribool(it) }
        is BuiltinPathExpr -> u.replacement?.let { adaptBoolLiteralToTribool(it) }
        is FieldExpr -> if (u.asNameRef) (u.receiver as? NameExpr)?.let { it.type = SemaType.Tribool }
        else -> {}
    }
    e.type = SemaType.Tribool
}

/** 逻辑非 / 按位非（`!x`）：bool 走逻辑非；支持按位的整数或整型伪值走按位非（补码 `!x = -x - 1`）。 */
internal fun Check.notExpr(expr: NotExpr, expected: SemaType?): SemaType {
    val exp = when {
        expected == SemaType.Bool -> SemaType.Bool
        expected == SemaType.Tribool -> SemaType.Tribool
        expected is SemaType.Bits && expected.bitwise -> expected
        else -> null
    }
    val t = expr(expr.inner, expected = exp)
    if (t == SemaType.Bool || t == SemaType.Tribool || t == SemaType.Error) return t
    // 伪值折叠：!x = -x - 1（补码恒等式，物化后与运行期一致）。
    if (t is SemaType.PseudoInt) {
        val folded = SemaType.PseudoInt(t.value.negate().subtract(BigInteger.ONE), t.sign)
        expr.type = folded
        return folded
    }
    if (t is SemaType.PhaseInt) {
        return if (t.sign == SemaType.PseudoSign.Unsigned) {
            diagnostics.error(Category.Type, expr.span, "uint 的按位非会产生负数，请改用 sint/int")
            SemaType.Error
        } else t
    }
    // 整数按位非要求 bitwise 能力（整数开、浮点关）。
    return if (t is SemaType.Bits && t.bitwise) {
        t
    } else {
        diagnostics.error(Category.Type, expr.span, "一元 ! 只支持 bool（逻辑非）或支持按位的整数（按位非）")
        SemaType.Error
    }
}

/** 转换规则全集:char 目标拒绝(走 chr());as? 可失败;char 源按标量值;其余要求数值域。 */
internal fun Check.castExpr(expr: CastExpr): SemaType {
    // as 的目标作为期望穿给内侧:泛型调用据此绑定返回位的类型参数
    // (foo(x) as i32 即"约束 T 为 i32");非泛型内侧对期望不敏感。
    val innerIsGenericCall = when (val d = unwrapGroup(expr.inner)) {
        is CallExpr -> (d.callee as? NameExpr)?.name in genericFuns
        else -> false
    }
    lastGenericExpectBound = false
    val from0 = if (innerIsGenericCall) expr(expr.inner, expected = resolveCastTarget(expr.target)) else expr(expr.inner)
    var from = from0
    // as (A | B):第一版只保证能解析——成员的值在联合处自动加宽,显式转换语义未定(取成员走 match)。
    if (expr.target.unwrapped is UnionType) {
        diagnostics.error(
            Category.Unimplemented, expr.span,
            "as 联合类型的转换第一版未实现(成员的值在联合处自动加宽;按类型取成员请用 match)",
        )
        return SemaType.Error
    }
    val to = resolveCastTarget(expr.target)
    // 同型 as 是合法恒等;记警告——除非它承担了实际工作:
    // 物化无后缀字面量(内侧原本是伪类型),或绑定了泛型返回位的类型参数。
    if (from == to && from != SemaType.Error) {
        val materializedLiteral = from0 is SemaType.PseudoInt
        val boundGeneric = innerIsGenericCall && lastGenericExpectBound
        if (!materializedLiteral && !boundGeneric) {
            diagnostics.warning(
                Category.Type, expr.span,
                "同型转换未承担约束或物化(值已是该类型),可直接省略",
            )
        }
        expr.type = from
        return from
    }
    if (from is SemaType.PhaseInt) {
        val target = to as? SemaType.Bits
        if (target != null && target.arith != NumArith.Float &&
            (expr.op == CastOp.As || expr.op == CastOp.To)
        ) {
            return to
        }
        diagnostics.error(
            Category.Type, expr.span,
            "编译期整数只能用 as/to 显式物化为 iN/uN（as 检查值保持，to 按目标宽度回绕）",
        )
        return SemaType.Error
    }
    if (to is SemaType.PhaseInt) {
        diagnostics.error(Category.Type, expr.span, "运行时/定宽整数不能隐式升级为编译期整数，请使用编译期字面量或 def")
        return SemaType.Error
    }
    // 伪源按值域梯子物化(不是转换目标!)——转换合法性由 cast 规则分类,
    // 例如 300 as u8 是 i32→u8 的域检查,而不是把 300 塞进 u8。
    if (from is SemaType.PseudoInt) {
        val srcTy = ladderOf(from.value, from.sign)
        materializeExpr(expr.inner, srcTy)
        from = srcTy
    }
    return when {
        to == SemaType.Char -> {
            diagnostics.error(Category.Char, expr.span, "构造 char 请用 chr()，标量值合法性由运行时检查")
            SemaType.Error
        }

        expr.op == CastOp.AsQ -> castFallible(expr, from, to)

        from == SemaType.Char && to.isNumeric -> {
            castOpMatches(expr, from, to)
            to
        }

        // 指针转换：&T <-> *T <-> i64/u64，由 castOpMatches 做严格规则检查
        (from is SemaType.Ptr || from is SemaType.Addr || to is SemaType.Ptr || to is SemaType.Addr) -> {
            castOpMatches(expr, from, to)
            to
        }

        !from.isNumeric || !to.isNumeric -> {
            diagnostics.error(
                Category.Type, expr.span,
                "只能在数值类型之间转换(as/to/bitcast)；char 到数值代表其标量值",
            )
            SemaType.Error
        }

        else -> {
            castOpMatches(expr, from, to)
            to
        }
    }
}

/** cast 目标类型解析:开启动态界捕获语境(`addr bitcast &[u8, size]`),
 *  并在解析后校验动态界不落在托管位。 */
internal fun Check.resolveCastTarget(target: TypeAst): SemaType {
    dynBoundValueScope = true
    val ty = try {
        resolveType(target)
    } finally {
        dynBoundValueScope = false
    }
    rejectMisplacedDynArray(ty, target.span)
    return ty
}

/**
 * 动态界视图的下标校验(读/写共用):负常量下标点编译期拒绝;下标表达式与
 * 界绑定同名且该绑定不可变(val)时必越界——界按值冻结于构造位点,同源
 * 不可变值恒等于界,合法区间是 0..N-1。
 */
internal fun Check.checkDynViewIndex(arr: SemaType.Array, index: StandardExpr, span: Span) {
    val lit = (index as? IntLit)?.value?.toInt()
    if (lit != null && lit < 0) {
        diagnostics.error(Category.Type, span, "负下标 $lit 越界:数组视图 [[动态${TypeDisplay.type(arr.elem)}]]")
        return
    }
    val bound = arr.dynBound ?: return
    val boundName = when (bound) {
        is DynBound.Local -> bound.name
        is DynBound.Ffi -> bound.name
        DynBound.View -> "view 界"
    }
    val idxName = (index as? NameExpr)?.name ?: return
    if (idxName != boundName) return
    val sym = lookupQuiet(boundName)
    val immutable = when (sym) {
        is LocalSymbol -> sym.kind == BindKind.Val
        is ParamSymbol -> sym.kind == BindKind.Val
        else -> false
    }
    if (immutable) {
        diagnostics.error(
            Category.Type, span,
            "下标 $idxName 与视图的界同值,必然越界(合法区间 0..$idxName-1;界在构造位点冻结,请用界减一或先收缩界)",
        )
    }
}

/** Volatile 下标读写共用的类型、效果与边界检查。 */
internal fun Check.volatileIndexType(recv: SemaType.Ptr, index: StandardExpr, span: Span, site: Any? = null): SemaType {
    if (recv.atomic) {
        diagnostics.error(Category.Type, span, "Atomic[T] 不使用下标；标量读写请用 a[] 或 load/store")
        expr(index)
        return SemaType.Error
    }
    requireActForVolatileAccess(span, "下标访问", site)
    val memory = recv.elem
    if (memory !is SemaType.Array) {
        val lit = (index as? IntLit)?.value?.toInt()
        if (lit != 0) {
            diagnostics.error(
                Category.Type, span,
                "Volatile 标量视图只接受 [0](≡ v[])；按位访问请使用 Volatile[[T, N]]",
            )
            return SemaType.Error
        }
        expect(index.span, SemaType.I32, expr(index, expected = SemaType.I32))
        return memory
    }

    requireRawmem(span, "Volatile 定长内存下标（物理连续内存的指针算术）")
    val n = memory.size ?: error("Volatile 的数组内存已由类型解析限定为定长")
    val lit = (index as? IntLit)?.value?.toInt()
    if (lit != null && lit !in 0..<n) {
        diagnostics.error(Category.Type, span, "下标 $lit 越界：Volatile 定长内存共有 $n 个元素")
        return SemaType.Error
    }
    expect(index.span, SemaType.I32, expr(index, expected = SemaType.I32))
    return memory.elem
}

internal fun Check.indexExpr(expr: IndexExpr): SemaType {
    // 链接期数组常量的唯二合法引用位就是下标接收位(整体引用未实施)。
    val saved = saveCtx()
    if (expr.receiver is NameExpr || isConstRefReceiver(expr.receiver)) linkedConstIndexCtx = true
    val recv = try {
        expr(expr.receiver)
    } finally {
        restoreCtx(saved)
    }
    // 括号律的 x[y]:指针域/身份域句柄上的选一。
    when (recv) {
        is SemaType.Ptr if recv.volatile -> return volatileIndexType(recv, expr.index, expr.span, expr)

        is SemaType.Ptr -> {
            val lit = (expr.index as? IntLit)?.value?.toInt()
            return when {
                // 单元素视图:&T 的 p[0] ≡ p[](仅常量 0;需要下标请用 &[T, N] 视图)。
                recv.elem !is SemaType.Array && lit == 0 -> recv.elem
                recv.elem !is SemaType.Array -> {
                    diagnostics.error(
                        Category.Type, expr.span,
                        "单元素指针 &${TypeDisplay.type(recv.elem)} 只接受 [0](≡ x[]);按下标访问请 bitcast 为 &[T, N] 数组视图",
                    )
                    SemaType.Error
                }

                // 数组视图 &[T, N]:q[y] 选一;常量越界编译期拒绝,变量运行期 trap。
                // 物理层操作 → @rawmem 能力域门禁(array-semantics.md §2)。
                recv.elem is SemaType.Array -> {
                    requireRawmem(expr.span, "数组视图下标(物理连续契约的指针算术)")
                    val arr = recv.elem as SemaType.Array
                    if (arr.dynBound != null) {
                        // 动态界视图:可证明越界(下标与界同源且不可变)编译期点名;
                        // 其余运行期 trap(rt_ptr_slot 带界检查)。
                        checkDynViewIndex(arr, expr.index, expr.span)
                    } else {
                        val n = arr.size
                            ?: run {
                                diagnostics.error(
                                    Category.Type, expr.span,
                                    "数组视图必须是定长 &[T, N](动态数组的指针暂不支持选一)",
                                )
                                return SemaType.Error
                            }
                        if (lit != null && (lit !in 0..<n)) {
                            diagnostics.error(
                                Category.Type, expr.span,
                                "下标 $lit 越界:数组视图 [[${n}${TypeDisplay.type(arr.elem)}]]",
                            )
                            return SemaType.Error
                        }
                    }
                    if (arr.elem.isObjType) {
                        diagnostics.error(
                            Category.Type, expr.span,
                            "FFI 数组视图暂只支持标量元素(对象元素的视图待后续)",
                        )
                        return SemaType.Error
                    }
                    expect(expr.index.span, SemaType.I32, expr(expr.index, expected = SemaType.I32))
                    arr.elem
                }

                else -> SemaType.Error
            }
        }

        is SemaType.Mut -> if (recv.elem is SemaType.Array) {
            // 盒内数组按位选一(身份域:读出共享,写原位、别名可见)。
            val arr = recv.elem as SemaType.Array
            expect(expr.index.span, SemaType.I32, expr(expr.index, expected = SemaType.I32))
            if (arr.dynBound == null) expr.indexRange = provenIntRangeOf(expr.index)
            return arr.elem
        } else {
            diagnostics.error(
                Category.Type, expr.span,
                "mut[${TypeDisplay.type(recv.elem)}] 盒是单槽句柄,按位选一需要盒内是数组(直接用 x[])",
            )
            return SemaType.Error
        }

        else -> {}
    }
    if (recv is SemaType.Map) {
        // Map 读下标:返回 V or MapErr(缺失经 or 机制处理;键型期望)。
        val key = expr(expr.index, expected = recv.key)
        expect(expr.index.span, recv.key, key)
        return SemaType.Or(recv.value, SemaType.Variant(lumos.builtin.BuiltinErrors.MAP))
    }
    expect(expr.index.span, SemaType.I32, expr(expr.index, expected = SemaType.I32))
    if (recv is SemaType.Array && recv.dynBound == null) {
        expr.indexRange = provenIntRangeOf(expr.index)
    }
    return if (recv !is SemaType.Array && recv != SemaType.Str) {
        diagnostics.error(Category.Type, expr.span, "只能对数组、string 或 Map 取下标")
        SemaType.Error
    } else elemType(recv)
}

/** 解引用 `ptr[]`:`&T` 指针与 `mut[T]` 身份盒(读穿单槽)。 */
internal fun Check.derefExpr(expr: DerefExpr): SemaType {
    val recv = expr(expr.receiver)
    return when (recv) {
        is SemaType.Ptr -> {
            if (isPinViewDeref(expr.receiver) && recv.elem is SemaType.Array) {
                // 经 pin 解引用读数组(len(xs[])、xs[][i]):此前 Check 放行,下降层按定长视图定址
                // 而崩溃(「数组视图必须是定长」)。标量与 struct 的读出有下降实现。
                diagnostics.error(
                    Category.Unimplemented, expr.span,
                    "暂不支持经 pin 解引用读取数组：pin 的解引用目前只支持标量读写与读出 struct",
                )
                SemaType.Error
            } else if (recv.atomic) {
                noteActEffect(
                    expr.span,
                    "fun 不能执行 Atomic load（原子访问具有实际访问与同步效果）",
                    kind = StatementEffectKind.AtomicRead,
                    atomicPlace = atomicPlaceKey(expr.receiver),
                    site = expr,
                )
                recv.elem
            } else if (recv.volatile) {
                requireActForVolatileAccess(expr.span, "读取", expr)
                // 整块数组访问采用显式物理分块，仍属 rawmem 通道。
                if (recv.elem is SemaType.Array) {
                    requireRawmem(expr.span, "Volatile 整块定长内存读取")
                }
                recv.elem
            } else if (recv.elem is SemaType.Array && (recv.elem as SemaType.Array).dynBound != null) {
                // 动态界视图不能取全体:Array(界冻结于运行期)不是合法的托管值。
                diagnostics.error(
                    Category.Unimplemented, expr.span,
                    "动态界视图暂不支持取全体 x[];请按下标访问,或 bitcast 定长视图",
                )
                SemaType.Error
            } else recv.elem
        }

        is SemaType.Mut -> recv.elem
        is SemaType.Addr -> {
            diagnostics.error(
                Category.Type, expr.span,
                "*T 不能直接解引用：先 bitcast 转为 &T，再用 ptr[] 读取",
            )
            SemaType.Error
        }
        else -> {
            diagnostics.error(
                Category.Type, expr.span,
                "x[] 取全体只定义于句柄(&T 指针或 mut[T] 盒),实际类型：$recv${if (recv is SemaType.Array || recv == SemaType.Str || recv is SemaType.Map) ";值本身就是全体,直接使用" else ""}",
            )
            SemaType.Error
        }
    }
}

/** 无后缀数值字面量(协同判定用)。 */
internal fun Check.unsuffixedLiteral(e: StandardExpr): Boolean =
    (e is IntLit && e.tag == null) || (e is FloatLit && e.tag == null)

/** 把无后缀字面量重解释到目标类型(值域检查后回填 type);不适用则返回 null。 */
internal fun Check.adaptLiteral(e: StandardExpr, target: SemaType.Bits): SemaType? = when (e) {
    is IntLit if e.tag == null && target.arith != NumArith.Float -> if (fitsInt(e.value, target)) {
        e.type = target
        target
    } else {
        diagnostics.error(Category.Type, e.span, "字面量 ${e.value} 超出 ${typeNameOf(target)} 值域")
        SemaType.Error
    }

    is FloatLit if e.tag == null && target.arith == NumArith.Float -> {
        e.type = target
        target
    }

    else -> null
}

/** `==`/`!=` 按内容比较的类型域:bool 与对象(string/数组/struct/variant/Map)
 *  加标量回退(数值对通常已走 promoteCompare,此处的标量是同型兜底)。
 *
 *  身份类型(identity struct、mut[T])出现在任何深处都不在内——内容相等对身份不成立。
 *  判定递归进行:struct 看每个字段、variant 看每个载荷、Map 看键与值、数组看元素。
 *  此前 struct 只看直接字段是不是身份类型,variant 与 Map 不看内部:
 *  `Deep{inner: Wrap{c: Cell}}` 被放行,两个不同的 Cell 按内容判为相等。
 *  进行中的类型再次出现(经数组/对象字段引用自身的递归类型)视为可比。 */
internal fun Check.comparableByContent(t: SemaType, visiting: MutableSet<String> = HashSet()): Boolean = when {
    t is SemaType.Map -> comparableByContent(t.key, visiting) && comparableByContent(t.value, visiting)
    t == SemaType.Bool || t == SemaType.Tribool || t == SemaType.Str || t == SemaType.Unit -> true
    t is SemaType.Array -> comparableByContent(t.elem, visiting)
    t is SemaType.Struct -> !identityType(t) && (t.name in visiting || fieldsComparable(t, visiting))
    // variants 按构造子名索引,按类型名取构造子列表(MatchDomain 同一惯例)。
    t is SemaType.Variant ->
        variants.values.flatten().filter { it.variantTypeName == t.name }
            .all { v -> v.payload?.let { comparableByContent(it, visiting) } ?: true }
    (t is SemaType.Bits && t.arith != NumArith.None) || t == SemaType.Char -> true
    else -> false
}

/** struct 的每个字段都能按内容比较;查不到声明的类型维持此前「可比」的判定。 */
private fun Check.fieldsComparable(t: SemaType.Struct, visiting: MutableSet<String>): Boolean {
    val fields = structs[t.name]?.fields ?: return true
    visiting += t.name
    try {
        return fields.all { f -> f.sema?.let { comparableByContent(it, visiting) } ?: true }
    } finally {
        visiting -= t.name
    }
}

/** 伪类型(int)归一的一侧:对侧是具体非浮点 Bits 时物化——比较走值域梯子
 *  (+promoteCompare 提升),其余运算物化到对侧;不适用返回 null。 */
private fun Check.materializePseudoSide(pseudo: SemaType.PseudoInt, side: StandardExpr, other: SemaType, isCompare: Boolean): SemaType? {
    if (other !is SemaType.Bits || other.arith == NumArith.Float) return null
    val target = if (isCompare) ladderOf(pseudo.value, pseudo.sign) else other
    materializeExpr(side, target)
    return target
}

internal fun Check.binary(expr: BinaryExpr, expected: SemaType? = null): SemaType {
    val isLogic = expr.op in LOGIC_OPS
    val logicExpected = isLogic && expected == SemaType.Tribool
    val (l0, lEffects) = probeEffects { expr(expr.left, expected = if (logicExpected) SemaType.Tribool else null) }
    val isCompare = expr.op in COMPARE_OPS
    // 比较运算在求值右操作数前记下左侧根绑定的写入版本号：若右侧改写了该绑定，放弃左侧细化。
    val leftTarget = if (isCompare) refineTargetOf(expr.left) else null
    val leftVerBeforeRight = leftTarget?.let { domainVersion[it.rootSym] ?: 0 } ?: 0
    // 短路逻辑（&& / ||）：右侧仅在左侧为真（&&）或为假（||）时求值，按对应分支态进入右侧。
    var logicLeftTrue: FlowState? = null
    var logicLeftFalse: FlowState? = null
    if (isLogic) {
        val afterLeft = snapshotDomains()
        val lc = condStates[expr.left]
        logicLeftTrue = lc?.whenTrue ?: afterLeft
        logicLeftFalse = lc?.whenFalse ?: afterLeft
        restoreDomains(if (expr.op == BinOp.BoolAnd) logicLeftTrue else logicLeftFalse)
    }
    // 双侧字面量协同:无后缀字面量按对侧数值类型适配(a + 1、1 + a_i64 同样工作)。
    // 仅算术与按位——移位量恒 i32、比较走自身的提升规则、逻辑是 bool,都不参与。
    val literalCoOp = expr.op in ARITH_BIT_OPS
    val rHint = when {
        isLogic && (l0 == SemaType.Tribool || expected == SemaType.Tribool) -> SemaType.Tribool
        else -> when (val hint = l0) {
            is SemaType.Bits -> hint.takeIf { literalCoOp && unsuffixedLiteral(expr.right) }
            is SemaType.PhaseInt -> hint.takeIf { literalCoOp && unsuffixedLiteral(expr.right) }
            else -> null
        }
    }
    val (rChecked, rEffects) = probeEffects { expr(expr.right, expected = rHint) }
    if (isLogic && l0 == SemaType.Bool) {
        val afterRight = snapshotDomains()
        val rc = condStates[expr.right]
        val rightTrue = rc?.whenTrue ?: afterRight
        val rightFalse = rc?.whenFalse ?: afterRight
        if (expr.op == BinOp.BoolAnd) {
            condStates[expr] = CondStates(rightTrue, mergeDomains(logicLeftFalse!!, rightFalse))
            restoreDomains(mergeDomains(logicLeftFalse, afterRight))
        } else {
            condStates[expr] = CondStates(mergeDomains(logicLeftTrue!!, rightTrue), rightFalse)
            restoreDomains(mergeDomains(logicLeftTrue, afterRight))
        }
    } else if (isLogic) {
        condStates.remove(expr)
    }
    var r = rChecked
    var l = l0
    // 兄弟效果(可读性):值运算的两侧并列组合副作用 → 建议一行一个,先 val
    // 绑定各效果再组合。&&/|| 不在此列(右侧条件性由短路门按语义意外点名);
    // 每行至多一条(嵌套组合不重复点名),fun/def 语境的 act 效果已被硬错覆盖。
    if (!isLogic && lEffects >= 1 && rEffects >= 1) {
        warnSiblingEffects(expr.span, "同一表达式组合了 ${lEffects + rEffects} 个副作用,建议一行一个:先 val 绑定各效果再组合")
    }
    if (literalCoOp && l0 != r && unsuffixedLiteral(expr.left) && r is SemaType.Bits) {
        adaptLiteral(expr.left, r)?.let { l = it }
    }
    phaseBinary(expr, l, r)?.let { return it }
    // 伪类型(int)归一:移位量恒 i32;一侧伪一侧具体 → 物化到具体侧;
    // 双伪的算术/按位折叠出新伪值(带值传播),比较按值定型 Bool。
    if ((expr.op == BinOp.Shl || expr.op == BinOp.Shr || expr.op == BinOp.Rol || expr.op == BinOp.Ror) &&
        r is SemaType.PseudoInt
    ) {
        materializeExpr(expr.right, SemaType.I32)
        r = SemaType.I32
    }
    (l as? SemaType.PseudoInt)?.let { p ->
        materializePseudoSide(p, expr.left, r, isCompare)?.let { l = it }
    }
    (r as? SemaType.PseudoInt)?.let { p ->
        materializePseudoSide(p, expr.right, l, isCompare)?.let { r = it }
    }
    if (l is SemaType.PseudoInt && r is SemaType.PseudoInt) {
        val folded = foldPseudo(expr, l, r)
        if (isCompare && folded == SemaType.Bool) {
            recordCompareCond(expr, expr.left.type, expr.right.type, leftTarget, leftVerBeforeRight)
        }
        return folded
    }
    // 元组逐元素提升:算术/按位/移位与次序比较;==/!= 仍走整体内容相等。
    if (Tuples.isTuple(l) || Tuples.isTuple(r)) {
        if (expr.op in TUPLE_LIFT_OPS) {
            return liftTupleBinary(expr, expr.left, expr.right, l, r)
        }
    }
    return when (expr.op) {
        BinOp.Add -> {
            if (l == SemaType.Str || r == SemaType.Str) {
                expect(expr.left.span, SemaType.Str, l)
                expect(expr.right.span, SemaType.Str, r)
                SemaType.Str
            } else {
                sameNumeric(expr, l, r)
            }
        }

        BinOp.Sub, BinOp.Mul, BinOp.Div -> sameNumeric(expr, l, r)
        BinOp.Mod -> {
            // 取模按补码余数语义;浮点无 % (Low 层只有 SRem/URem)。
            val t = sameNumeric(expr, l, r)
            if (t is SemaType.Bits && t.arith == NumArith.Float) {
                diagnostics.error(Category.Type, expr.span, "取模(%)仅支持整数,浮点请自行换算")
                SemaType.Error
            } else t
        }

        BinOp.Eq, BinOp.Ne -> {
            if (l == SemaType.Tribool || r == SemaType.Tribool) {
                if (l == SemaType.Bool && isBoolLiteralConst(expr.left)) {
                    adaptBoolLiteralToTribool(expr.left)
                    l = SemaType.Tribool
                }
                if (r == SemaType.Bool && isBoolLiteralConst(expr.right)) {
                    adaptBoolLiteralToTribool(expr.right)
                    r = SemaType.Tribool
                }
                if (l == SemaType.Tribool && r == SemaType.Tribool) {
                    recordCompareCond(expr, l, r, leftTarget, leftVerBeforeRight)
                    return SemaType.Bool
                }
                if (l == SemaType.Tribool) expect(expr.right.span, SemaType.Tribool, r)
                else expect(expr.left.span, SemaType.Tribool, l)
                return SemaType.Error
            }
            val res = if (promoteCompare(l, r) != null) SemaType.Bool
            else {
                // 数组的内容比较按运行时长度与元素(定长×动态字面量可比较;
                // 长度差异由 rt 深比较得出 false,不是类型错误)。
                if (l != r && !(l is SemaType.Array && r is SemaType.Array && l.elem == r.elem)) {
                    expect(expr.right.span, l, r)
                }
                // 数值/char 对在上方 promoteCompare 已走;此处是 bool 与
                // 按内容比较的对象域(与 low 层 eq 分派对应,深比较矩阵见
                // docs/object-model.md)。
                when {
                    identityType(l) || identityType(r) -> {
                        diagnostics.error(
                            Category.Type, expr.span,
                            "身份类型没有内容相等:用 same(a, b) 比较是否同一对象",
                        )
                        SemaType.Error
                    }

                    comparableByContent(l) -> SemaType.Bool
                    else -> {
                        diagnostics.error(Category.Type, expr.span, "该类型不能用 == 比较内容")
                        SemaType.Error
                    }
                }
            }
            if (res == SemaType.Bool) recordCompareCond(expr, l, r, leftTarget, leftVerBeforeRight)
            res
        }

        BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> {
            if (promoteCompare(l, r) == null) {
                diagnostics.error(Category.Type, expr.span, "比较两边必须是可提升的数值类型")
                SemaType.Error
            } else {
                recordCompareCond(expr, l, r, leftTarget, leftVerBeforeRight)
                SemaType.Bool
            }
        }

        BinOp.BoolAnd, BinOp.BoolOr -> {
            if (l == SemaType.Tribool || r == SemaType.Tribool || expected == SemaType.Tribool) {
                if (l == SemaType.Bool && isBoolLiteralConst(expr.left)) {
                    adaptBoolLiteralToTribool(expr.left)
                    l = SemaType.Tribool
                }
                if (r == SemaType.Bool && isBoolLiteralConst(expr.right)) {
                    adaptBoolLiteralToTribool(expr.right)
                    r = SemaType.Tribool
                }
                if (l != SemaType.Tribool || r != SemaType.Tribool) {
                    if (l != SemaType.Tribool) expect(expr.left.span, SemaType.Tribool, l)
                    if (r != SemaType.Tribool) expect(expr.right.span, SemaType.Tribool, r)
                    return SemaType.Error
                }
                if (rEffects > 0 && actEffectsLegal) {
                    statementEffectFrames.lastOrNull()?.nonLinear = true
                    val fired = reportDiag(
                        Diag.ShortCircuitEffect, expr.right.span,
                        "&&/|| 的右操作数含副作用,可能被短路跳过;条件副作用请写成 if 形态(如 val x = if (c) b() else false)",
                    )
                    if (fired) {
                        statementEffectFrames.lastOrNull()?.diagnosed = true
                        if (effectProbe.isNotEmpty()) effectProbe[effectProbe.size - 1] -= rEffects
                    }
                }
                return SemaType.Tribool
            }
            expect(expr.left.span, SemaType.Bool, l)
            expect(expr.right.span, SemaType.Bool, r)
            // 短路门:右操作数含副作用可能被短路跳过(act 语境;fun/def 语境的
            // act 效果已被"fun 不能调用 act"硬错覆盖,不重复点名)。条件副作用
            // 显式化为 if 形态;已点名的效果不再向上传播(每效果至多诊断一次)。
            if (rEffects > 0 && actEffectsLegal) {
                statementEffectFrames.lastOrNull()?.nonLinear = true
                val fired = reportDiag(
                    Diag.ShortCircuitEffect, expr.right.span,
                    "&&/|| 的右操作数含副作用,可能被短路跳过;条件副作用请写成 if 形态(如 val x = if (c) b() else false)",
                )
                if (fired) {
                    statementEffectFrames.lastOrNull()?.diagnosed = true
                    if (effectProbe.isNotEmpty()) effectProbe[effectProbe.size - 1] -= rEffects
                }
            }
            SemaType.Bool
        }

        BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor -> {
            // 按位:两边同一整数类型(bitwise 能力位已排除浮点);伪值一侧
            // 吸附到具体的按位侧(掩码惯用形态,吸附规则与 sameNumeric 同款)。
            if (l is SemaType.PseudoInt && r is SemaType.Bits && r.bitwise) {
                materializeExpr(expr.left, r)
                return r
            }
            if (r is SemaType.PseudoInt && l is SemaType.Bits && l.bitwise) {
                materializeExpr(expr.right, l)
                return l
            }
            if (l is SemaType.Bits && l.bitwise && l == r) return l
            // 混合宽度(具体整数两侧,l != r):按符号性值保持扩展统一到宽侧
            // (同宽取左)——逐位运算零语义差异,下降层 convertNumeric 出
            // zext/sext;纪律级别可调(--lint mixed-width-bitwise,默认
            // Error=维持拦截;算术运算不在此列,溢出语义要求同型)。
            if (l is SemaType.Bits && l.bitwise && r is SemaType.Bits && r.bitwise) {
                val unified = if (l.width >= r.width) l else r
                reportDiag(
                    Diag.MixedWidthBitwise, expr.span,
                    "按位运算混合宽度:${TypeDisplay.type(l)} 与 ${TypeDisplay.type(r)},窄侧按符号性扩展到 ${TypeDisplay.type(unified)}(--lint mixed-width-bitwise 调级)",
                )
                return unified
            }
            diagnostics.error(Category.Type, expr.span, "按位运算两边必须是同一支持按位的整数类型")
            SemaType.Error
        }

        BinOp.Shl, BinOp.Shr -> {
            // 移位:左操作数需 shift 能力,移位量恒为 i32(与数组下标同约定)。
            if (l !is SemaType.Bits || !l.shift) {
                diagnostics.error(Category.Type, expr.left.span, "该类型不支持移位")
                SemaType.Error
            } else {
                expect(expr.right.span, SemaType.I32, r)
                l
            }
        }

        BinOp.Rol, BinOp.Ror -> {
            // 循环移位:左操作数需按位能力(rotate 不改语义位,不要求 shift);
            // 移位量恒 i32,fshl/fshr 原语 mod 宽度——超界安全(与 << >> 的
            // poison 语义区分)。
            if (l !is SemaType.Bits || !l.bitwise) {
                diagnostics.error(Category.Type, expr.left.span, "循环移位的左操作数须是整数")
                SemaType.Error
            } else {
                expect(expr.right.span, SemaType.I32, r)
                l
            }
        }

        BinOp.Select -> selectExpr(expr, l, r)
    }
}

/** 有序数据视图(当前载体:托管数组与同质匿名元组;ArrayView 等新类型后续接入)。 */
private data class SelectViewInfo(val elem: SemaType, val size: Int?, val tupleName: String?)

/** 有限域选择子的域基数:bool=2、tribool=3、已声明 variant/表 enum=成员数(按 tag 顺序)。 */
private fun Check.selectDomainSize(t: SemaType): Int? = when (t) {
    SemaType.Bool -> 2
    SemaType.Tribool -> 3
    is SemaType.Variant -> variantTypes[t.name]?.variants?.size ?: enumTables[t.name]?.rows?.size
    else -> null
}

/** 元组选择子域:全 bool=2;全 bool/tribool 且含 tribool=3;同型 variant/enum=成员数。 */
private fun Check.tupleSelectDomain(elems: List<SemaType>): Int? {
    if (elems.isEmpty()) return null
    if (elems.all { it == SemaType.Bool }) return 2
    if (elems.any { it == SemaType.Tribool } && elems.all { it == SemaType.Bool || it == SemaType.Tribool }) return 3
    val first = elems.firstOrNull()
    if (first is SemaType.Variant && elems.all { it == first }) return selectDomainSize(first)
    return null
}

private fun isSelectIndexType(t: SemaType): Boolean = t == SemaType.I32 || t == SemaType.USIZE

/** 解析右侧有序数据视图:托管数组或同质匿名位置元组;异质/命名元组拒绝。 */
private fun Check.selectView(expr: BinaryExpr, r: SemaType, what: String): SelectViewInfo? {
    if (r is SemaType.Array && r.dynBound == null) return SelectViewInfo(r.elem, r.size, null)
    if (r is SemaType.Struct) {
        val fields = Tuples.fields(r.name)
        if (fields != null) {
            if (fields.any { it.label != null }) {
                diagnostics.error(
                    Category.Type, expr.span,
                    "$what 的右侧元组必须是匿名位置元组(得到 ${TypeDisplay.type(r)})",
                )
                return null
            }
            val elem = fields.firstOrNull()?.type
            if (elem == null || fields.any { it.type != elem }) {
                diagnostics.error(
                    Category.Type, expr.span,
                    "$what 的右侧同质元组要求所有元素类型一致(得到 ${TypeDisplay.type(r)})",
                )
                return null
            }
            return SelectViewInfo(elem, fields.size, r.name)
        }
    }
    diagnostics.error(
        Category.Type, expr.span,
        "$what 的右侧必须是有序数据视图(数组或同质匿名元组;得到 ${TypeDisplay.type(r)})",
    )
    return null
}

private fun Check.finiteSelectView(expr: BinaryExpr, r: SemaType, domain: Int): SemaType? {
    val view = selectView(expr, r, "有限域选择 ~>") ?: return null
    // 裸数组字面量的类型是动态数组(长度运行期检查);字面量元素数已知,编译期即可拒绝错配。
    val lit = unwrapGroup(expr.right) as? ArrayLit
    val knownSize = view.size ?: lit?.elements?.size
    if (knownSize != null && knownSize != domain) {
        diagnostics.error(
            Category.Type, expr.span,
            "有限域选择的候选视图长度必须等于域基数 $domain(得到长度 $knownSize)",
        )
        return null
    }
    return view.elem
}

/** `~>` 选择/聚合运算符(左选择子/索引、右有序数据视图):
 *  - 标量有限域选择:bool/tribool/variant/enum ~> 候选视图 → T(候选数须等于域基数);
 *  - 元组有限域选择:N 元选择子元组 ~> 候选视图 → N 元组;
 *  - 标量索引:i32/usize ~> 数据视图 → T;
 *  - 元组 gather:N 元 i32/usize 索引元组 ~> 数据视图 → N 元组;
 *  - 数组 gather:i32 索引数组 ~> 数组 → 结果数组(长度随索引数组)。 */
internal fun Check.selectExpr(expr: BinaryExpr, l0: SemaType, r: SemaType): SemaType {
    if (l0 == SemaType.Error || r == SemaType.Error) return SemaType.Error
    var l = l0
    if (l is SemaType.PseudoInt) {
        val target = if (l.unsigned) SemaType.USIZE else SemaType.I32
        materializeExpr(expr.left, target)
        l = expr.left.type
        if (l == SemaType.Error) return SemaType.Error
    }
    if (l is SemaType.PhaseInt) {
        diagnostics.error(
            Category.Type, expr.span,
            "~> 的左侧不能是编译期整数 ${TypeDisplay.type(l)},请先 as i32/usize 物化",
        )
        return SemaType.Error
    }
    val lFields = (l as? SemaType.Struct)?.let { Tuples.fields(it.name) }
    if (lFields != null) {
        if (lFields.any { it.label != null }) {
            diagnostics.error(
                Category.Type, expr.span,
                "~> 的左侧选择子/索引元组必须是匿名位置元组(得到 ${TypeDisplay.type(l)})",
            )
            return SemaType.Error
        }
        val lElems = lFields.map { it.type }
        val domain = tupleSelectDomain(lElems)
        if (domain != null) {
            val elem = finiteSelectView(expr, r, domain) ?: return SemaType.Error
            val name = tupleStruct(lElems.map { Tuples.TupleField(null, elem) }, expr.span)
            return SemaType.Struct(name)
        }
        if (lElems.isNotEmpty() && lElems.all { isSelectIndexType(it) }) {
            val elem = selectView(expr, r, "索引 ~>")?.elem ?: return SemaType.Error
            val name = tupleStruct(lElems.map { Tuples.TupleField(null, elem) }, expr.span)
            return SemaType.Struct(name)
        }
        diagnostics.error(
            Category.Type, expr.span,
            "~> 的左侧元组必须是同域选择子元组(bool/tribool/同型 variant)或 i32/usize 索引元组(得到 ${TypeDisplay.type(l)})",
        )
        return SemaType.Error
    }
    if (l is SemaType.Array) {
        if (l.dynBound != null) {
            diagnostics.error(
                Category.Type, expr.span,
                "~> 的左侧索引数组必须是托管数组(得到 ${TypeDisplay.type(l)})",
            )
            return SemaType.Error
        }
        if (l.elem != SemaType.I32) {
            diagnostics.error(
                Category.Type, expr.span,
                "~> 的左侧索引数组元素必须是 i32(得到 ${TypeDisplay.type(l)})",
            )
            return SemaType.Error
        }
        if (r !is SemaType.Array || r.dynBound != null) {
            diagnostics.error(
                Category.Type, expr.span,
                "~> 左侧为索引数组时,右侧必须是托管数组(得到 ${TypeDisplay.type(r)})",
            )
            return SemaType.Error
        }
        return SemaType.Array(r.elem, l.size)
    }
    val domain = selectDomainSize(l)
    if (domain != null) {
        return finiteSelectView(expr, r, domain) ?: SemaType.Error
    }
    if (isSelectIndexType(l)) {
        return selectView(expr, r, "索引 ~>")?.elem ?: SemaType.Error
    }
    diagnostics.error(
        Category.Type, expr.span,
        "~> 的左侧必须是选择子(bool/tribool/variant/enum)、索引(i32/usize)或它们的元组/索引数组(得到 ${TypeDisplay.type(l)})",
    )
    return SemaType.Error
}

internal fun Check.newExpr(expr: NewExpr): SemaType {
    // 文件语境:别名限定(list.Point#{...})拆解到内部名;裸名经短名表。
    var typeName = expr.typeName
    if (typeName.contains('.')) {
        val dot = typeName.indexOf('.')
        val alias = typeName.substring(0, dot)
        val member = typeName.substring(dot + 1)
        val target = fileImport(alias)
        // 全局根路径(::lib.ns.P#{...} 构造位剥前缀后的点接名):按清单语境解析,全段导航。
        if (target == null && currentRoot().containsKey(alias)) {
            val internal = globalResolve(typeName.split('.'))
            if (internal == null) {
                diagnostics.error(Category.Name, expr.span, globalPathMessage(typeName.split('.')))
                return SemaType.Error
            }
            typeName = internal
            expr.typeName = internal
        } else if (target == null) {
            diagnostics.error(Category.Name, expr.span, "未定义的导入别名 $alias")
            return SemaType.Error
        } else {
            val internal = (moduleMember(target, member) as? ModuleMember.Visible)?.internal
            if (internal == null) {
                diagnostics.error(Category.Name, expr.span, moduleAccessMessage(alias, target, member, "结构体"))
                return SemaType.Error
            }
            typeName = internal
            expr.typeName = internal
        }
    } else {
        // 裸名构造:显式短名 → use :: 注入 → (structs 命中才改写)。
        val fm = currentFileKey?.let { fileModules[it] }
        val short = fm?.shortNames?.get(typeName)
            ?: fm?.globalUses?.get(typeName)?.let { globalResolve(it) }
        if (short != null && short in structs) {
            typeName = short
            expr.typeName = short
        }
    }
    if (typeName in opaques) {
        diagnostics.error(
            Category.Type, expr.span,
            "不透明类型 ${typeName.sourceName()} 不能构造:它的值只能从外部函数得到",
        )
        return SemaType.Error
    }
    // 泛型构造:Box[i32]#{…} 的实参先实例化,typeName 回填为修饰名。
    if (expr.typeArgs.isNotEmpty()) {
        val template = genericStructs[typeName]
        if (template == null) {
            diagnostics.error(Category.Name, expr.span, "未知泛型结构体 $typeName")
            return SemaType.Error
        }
        val inst = instantiateStructByAst(template, expr.typeArgs, expr.span)
        if (inst !is SemaType.Struct) return SemaType.Error
        expr.typeName = inst.name
        expr.typeArgs = emptyList()
        typeName = inst.name
    }
    val st = structs[typeName]
    if (st == null && typeName in ffiStructs) {
        // ffi struct 构造:字段域为 C 可表示类型,值为 C 布局裸内存。
        val decl = ffiStructs.getValue(typeName)
        val provided = expr.fields.map { it.first }.toSet()
        val expected = decl.fields.map { it.name }.toSet()
        if (provided != expected) {
            diagnostics.error(Category.Type, expr.span, "ffi struct ${expr.typeName} 字段不匹配")
        }
        for ((name, value) in expr.fields) {
            val field = decl.fields.find { it.name == name } ?: continue
            val ty = field.sema ?: resolveType(field.type)
            expect(value.span, ty, expr(value, expected = ty))
        }
        return SemaType.FfiStruct(typeName)
    }
    if (st == null) {
        diagnostics.error(Category.Name, expr.span, "未知结构体 $typeName")
        return SemaType.Error
    }
    val provided = expr.fields.map { it.first }.toSet()
    val expected = st.fields.map { it.name }.toSet()
    if (provided != expected) {
        diagnostics.error(Category.Type, expr.span, "结构体 ${expr.typeName} 字段不匹配")
    }
    for ((name, value) in expr.fields) {
        val field = st.fields.find { it.name == name } ?: continue
        // 泛型实例化字段用 Check 回填的 sema(TypeAst 是模板原文)。
        val ty = field.sema ?: resolveType(field.type)
        expect(value.span, ty, expr(value, expected = ty))
    }
    return SemaType.Struct(expr.typeName)
}

/** 数组字面量:元素类型按 显式标注 > 上下文期望 > 首元素 推断;空数组必须可推断。 */
internal fun Check.mapLit(expr: MapLit, expected: SemaType?): SemaType {
    val expectedMap = expected as? SemaType.Map
    // #{ 与 struct 字面量共享门面后,裸 NAME 键易被误读为"字段名":
    // 键是表达式(取值语义),点名提示字面字符串键的写法。
    expr.entries.forEach { (k, _) ->
        if (k is NameExpr) {
            diagnostics.warning(
                Category.Name, k.span,
                "Map 字面量的键按表达式求值(${k.name} 按变量取值);字面字符串键请写 \"${k.name}\"",
            )
        }
    }
    val pairs = expr.entries.map { (k, v) ->
        // 期望传播仅取自标注的 Map 期望(键/值各自);字面量按期望协同。
        val kt0 = expr(k, expected = expectedMap?.key)
        val kt = if (kt0 is SemaType.PseudoInt) {
            settlePseudo(kt0) { t -> materializeExpr(k, t) }.also { k.type = it }
        } else kt0
        val vt0 = expr(v, expected = expectedMap?.value)
        val vt = if (vt0 is SemaType.PseudoInt) {
            settlePseudo(vt0) { t -> materializeExpr(v, t) }.also { v.type = it }
        } else vt0
        kt to vt
    }
    if (pairs.isEmpty()) {
        // 空表:有期望(标注/目标型)即按期望定型;无期望点名。
        if (expectedMap == null) {
            diagnostics.error(
                Category.Type, expr.span,
                "空 Map 字面量需要类型上下文(标注或期望)",
            )
            return SemaType.Error
        }
        return SemaType.Map(expectedMap.key, expectedMap.value)
    }
    val kt = pairs.first().first
    val vt = pairs.first().second
    // 同质约束:各键/值与首位一致(字面量已按首位协同,余者必须精确匹配)。
    for (i in 1 until pairs.size) {
        val kNode = expr.entries[i].first
        val vNode = expr.entries[i].second
        val kTy = pairs[i].first
        val vTy = pairs[i].second
        if (kTy != kt) {
            diagnostics.error(
                Category.Type, kNode.span,
                "Map 字面量的键类型不一致:${TypeDisplay.type(kt)} 与 ${TypeDisplay.type(kTy)}",
            )
            return SemaType.Error
        }
        if (vTy != vt) {
            diagnostics.error(
                Category.Type, vNode.span,
                "Map 字面量的值类型不一致:${TypeDisplay.type(vt)} 与 ${TypeDisplay.type(vTy)}",
            )
            return SemaType.Error
        }
    }
    if (!isMapKeySema(kt)) {
        diagnostics.error(
            Category.Type, expr.span,
            "Map 的键必须是标量或 string(得到 ${TypeDisplay.type(kt)};结构化键未支持)",
        )
        return SemaType.Error
    }
    if (!isMapValueSema(vt)) {
        diagnostics.error(
            Category.Type, expr.span,
            "Map 的值暂不支持 ${TypeDisplay.type(vt)}(≤64 位整型/string/对象;浮点与 i128 待 or 消费对齐)",
        )
        return SemaType.Error
    }
    return SemaType.Map(kt, vt)
}

internal fun Check.arrayLit(expr: ArrayLit, expected: SemaType?): SemaType {
    val annotated = expr.elemType?.let { resolveType(it) }
    if (annotated != null && annotated !is SemaType.Error && !annotated.isArrayElemAllowed) {
        diagnostics.error(
            Category.Unimplemented,
            expr.span,
            "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)"
        )
        return SemaType.Error
    }
    val expectedArray = expected as? SemaType.Array
    val expectedElem = expectedArray?.elem
    val elem: SemaType? = when {
        annotated != null -> annotated
        expectedElem != null && expectedElem.isArrayElemAllowed -> expectedElem
        else -> null
    }
    // 定长期望:元素数必须恰等于定长(构造位是定长不变量的唯一校验点)。
    val wantSize = expectedArray?.takeIf { it.isArrayElemAllowed }?.size
    if (wantSize != null && expr.elements.size != wantSize) {
        diagnostics.error(
            Category.Type, expr.span,
            "定长数组期望 ${wantSize} 个元素,字面量提供了 ${expr.elements.size} 个",
        )
        return SemaType.Error
    }
    // 元素类型未定且首元素是伪值:按首元素梯子凝固元素类型
    // (#[1, 2] 即 [i32];#[9999999999, 0] 即 [i64])。
    if (elem == null && expr.elements.isNotEmpty()) {
        val first = expr(expr.elements[0])
        if (first is SemaType.PseudoInt) {
            val target = ladderOf(first.value, first.sign)
            materializeExpr(expr.elements[0], target)
            return arrayLitElems(expr, target)
        }
    }
    // 若无法推断元素类型（无显式标注亦无上下文期望），空数组需报错。
    if (elem == null && expr.elements.isEmpty()) {
        diagnostics.error(
            Category.Type, expr.span, "空数组字面量无法推断元素类型:请显式标注(如 i32#[])或提供期望类型"
        )
        return SemaType.Array(SemaType.Error)
    }

    // 定长期望:结果类型携带长度(表示同构,长度是不变量)。
    if (elem != null) {
        val ty = arrayLitElems(expr, elem)
        return if (wantSize != null && ty is SemaType.Array) SemaType.Array(ty.elem, wantSize) else ty
    }

    // 首元素非伪但元素类型仍未定:按首元素定型(原推断路径)。
    val first0 = expr(expr.elements[0])
    if (first0 !is SemaType.Error && !first0.isArrayElemAllowed) {
        diagnostics.error(
            Category.Unimplemented,
            expr.elements[0].span,
            "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)"
        )
        return SemaType.Array(SemaType.Error)
    }
    return arrayLitElems(expr, first0)
}

/** 元素类型已定:逐元素按期望求值并对齐。 */
private fun Check.arrayLitElems(expr: ArrayLit, elem: SemaType): SemaType {
    expr.elements.forEach { e -> expect(e.span, elem, expr(e, expected = elem)) }
    return SemaType.Array(elem)
}

/**
 * or 处理链(`head or 环1 or 环2 …`:列表,没有结合律)。链首是 T or E(立即处理型调用或 Result 值);
 * 从左到右依次尝试,每一环在到此为止的链失败时求值(错误值在该环作用域里:隐式的 e,或带参块
 * `{ *name [: T] -> … }` 的参数),带着「剩余错误类型」这一个状态往前走:
 *  - 兜底值 / `fail x` / 裸 `fail`(重抛全部剩余错误) / 完全处理的块:链收束为 T;
 *  - 过滤块 `{ *e: E1 -> … }`(标注是剩余错误的真子集):减去覆盖的,其余重抛;
 *  - 其余返回 T or E' 的表达式(链站调用、存下的 Result、括号子链):它接住了到此为止的错误,
 *    剩余错误换成它自己的 E'。
 * 结果类型:T 或 T or (剩余错误)。链收束后其后的环不可达(lint)。fun/act/lambda 同律:链站
 * 不合成 or fail(见 [Check.immediateUseGate] 的链站规则)。
 */
internal fun Check.orChain(chain: OrChain, expected: SemaType?, allowImmediate: Boolean): SemaType {
    // 链内部(链首与各环)是 T or E 值的合法位置。
    val result = inOrValuePosition { orChainBody(chain, expected) }
    // 立即处理纪律:由立即处理型调用起头的链未收束时,它的 T or E 值只能继续被处理(作链首/一环)、
    // 经 return 传出,或显式 as Result——不能落变量、当实参或当语句丢弃(要保存须转换成 Result)。
    // 由 Result 值起头的链不受限:那本来就是可存储的值。
    val immediate = chain.immediateValue
    if (immediate && result is SemaType.Or) immediateNodes += chain else immediateNodes.remove(chain)
    if (immediate && result is SemaType.Or && !allowImmediate && orValueDepth == 0) {
        diagnostics.error(
            Category.Result, chain.span,
            "or 链上未处理的错误必须就地处理:继续向右接 or、经 return 传出,或用 as Result 保存" +
                "(不能直接绑定到变量、当实参传递或当语句丢弃)",
        )
        exprDomains.remove(chain)
        exprPayloads.remove(chain)
        return SemaType.Error
    }
    return result
}

private fun Check.orChainBody(chain: OrChain, expected: SemaType?): SemaType {
    // 期望透传给链首(or 的成功类型):构造形态的契约调用按期望定位实现。
    val head = chain.head
    val headTy = expr(head, allowImmediate = true, expected = expected?.takeIf { it !is SemaType.Or })
    if (headTy == SemaType.Error || headTy !is SemaType.Or) {
        if (headTy != SemaType.Error) {
            diagnostics.error(Category.Result, chain.span, "or 只能用于 T or E 调用或 Result")
        }
        chain.links.forEach { expr(it.expr) }
        return SemaType.Error
    }
    val okTy = headTy.ok
    // 到此为止的链值:类型、构造器名集合(ok/err;null = 未知)与载荷域——沿链逐环推进。
    var curOr: SemaType.Or = headTy
    var curCtorNames = (exprDomains[head] as? Domain.Ctor)?.names
    var curPayload = exprPayloads[head]
    val tracked = bareTrackedSym(head)
    var result: SemaType = headTy
    var resultDom: Domain? = null
    var closedAt = -1
    var failed = false
    // 最后一级的值是否立即处理型:链首起算;过滤块只是把未处理的错误继续传(沿用前一级),其余环
    // (链站调用、括号子链)取自身的来源。Result 值起头、末级也是 Result 值的链是可存储的值。
    var stageImmediate = isImmediateSource(head)

    loop@ for ((index, link) in chain.links.withIndex()) {
        val e = link.expr
        if (closedAt >= 0) {
            // 死尾巴:错误已被前面的环全部处理,这一环不可达(与 match 的不可达分支同为可调 lint)。
            // 照常检查(错误值绑到 Error 类型,避免死代码里引用 e 的名字级联),下降时跳过。
            reportDiag(Diag.UnreachableOrTail, link.span, "or 处理链的错误已被前面的环全部处理:这一环不可达")
            push()
            try {
                define(LocalSymbol("e", SemaType.Error, BindKind.Val), link.span)
                expr(e)
            } finally {
                pop()
            }
            continue
        }
        val afterLeft = snapshotDomains()
        val okState = copyFlowState(afterLeft)
        val errState = copyFlowState(afterLeft)
        // 链首是裸名字的 Result 值时,ok/err 两个分支下的值域细化(只在第一环有意义)。
        if (index == 0) tracked?.let { sym ->
            refineInPlace(okState, sym, curOr, Domain.Ctor(setOf("ok")))
            refineInPlace(errState, sym, curOr, Domain.Ctor(setOf("err")))
        }
        if (e is FailExpr && e.value == null) {
            // or fail:重抛全部剩余错误——外层函数的错误类型须与之兼容。链在此收束。
            val ret = currentReturn as? SemaType.Or
            if (ret == null) {
                diagnostics.error(Category.Result, link.span, "or fail 只能在返回 T or E 或 Result 的函数里")
                failed = true
                break@loop
            }
            if (!errWidensTo(curOr.err, ret.err)) expect(link.span, ret.err, curOr.err)
            e.type = okTy
            if (index == 0) tracked?.let { sym ->
                val st = snapshotDomains()
                if (refineInPlace(st, sym, curOr, Domain.Ctor(setOf("ok")))) restoreDomains(st)
            }
            result = okTy
            resultDom = domainForType(curPayload?.ok, okTy)
            closedAt = index
            continue
        }
        // 错误值的作用域:隐式的 e,或带参块的参数(未标注/全覆盖 = 完全处理;标注子集 = 过滤)。
        restoreDomains(errState)
        push()
        val errSym = handlerBinding(e, curOr.err, link.span)
        define(errSym, link.span)
        // 过滤块的参数类型是标注(收窄后的视图),到此为止的错误载荷域名空间不适用。
        if (handlerBlockOf(e)?.orFilter == null) updateSymbolDomain(errSym, curPayload?.err, mutated = false)
        // 环恰是调用(括号透明):登记为链站候选——与本环登记时的链同 T 时调用保持 or 类型透传。
        val outerStation = catchStation
        catchStation = (unwrapGroup(e) as? CallExpr)?.let { CatchStation(it, curOr) }
        val t = try {
            withStatementEffects(e.span, pipelineRoot = pipelineRoot(e)) {
                expr(e, expected = okTy)
            }
        } finally {
            catchStation = outerStation
            orErrParamBlock = null
        }
        pop()
        val afterRight = snapshotDomains()
        val exits = isDivergingType(t) || exprNeverFallsThrough(e)
        restoreDomains(if (exits) okState else mergeDomains(okState, afterRight))
        when {
            // 兜底值 / fail x / 完全处理的块:链收束为 T(成功类型本身可以是 Result/unit,先判)。
            t == okTy || t !is SemaType.Or -> {
                expect(e.span, okTy, t)
                val rDom = if (exits) Domain.Empty else exprDomains[e]
                resultDom = unionOrNull(curPayload?.ok, rDom)?.takeIf(::isBounded)
                result = okTy
                closedAt = index
            }

            // 下一站:这一环接住了到此为止的错误,自己的错误继续向右传(链站引入新错误;过滤块
            // 重抛未处理的部分)。链的成功值可能来自任何一环,值域逐环合并。
            t.ok == okTy -> {
                val canLeftOk = curCtorNames == null || "ok" in curCtorNames
                val rightCtor = (exprDomains[e] as? Domain.Ctor)?.names
                curCtorNames = if (rightCtor != null) {
                    val names = LinkedHashSet<String>()
                    if (canLeftOk) names += "ok"
                    names.addAll(rightCtor)
                    names
                } else {
                    null
                }
                val rp = exprPayloads[e]
                val okMerged = unionOrNull(if (canLeftOk) curPayload?.ok else Domain.Empty, rp?.ok)?.takeIf(::isBounded)
                val errFinal = rp?.err?.takeIf(::isBounded)
                curPayload = if (okMerged != null || errFinal != null) PayloadDomains(okMerged, errFinal) else null
                stageImmediate = if (unwrapGroup(e) is BlockExpr) stageImmediate else isImmediateSource(e)
                curOr = t
                result = t
            }

            t is SemaType.Or -> {
                // 门禁不点名(只透传/自动传播/让到这里),链上只报这一条。
                diagnostics.error(
                    Category.Result, e.span,
                    "or 两边的成功类型必须相同(链首 ${TypeDisplay.type(okTy)},这一环 ${TypeDisplay.type(t.ok)})",
                )
                failed = true
                break@loop
            }

        }
    }
    chain.liveLinks = if (closedAt >= 0) closedAt + 1 else chain.links.size
    chain.immediateValue = !failed && stageImmediate && result is SemaType.Or
    if (failed) {
        exprDomains.remove(chain)
        exprPayloads.remove(chain)
        return SemaType.Error
    }
    if (result is SemaType.Or) {
        val dom = curCtorNames?.let { Domain.Ctor(it) }
        if (dom != null && isBounded(dom)) exprDomains[chain] = dom else exprDomains.remove(chain)
        val payload = curPayload
        if (payload != null) exprPayloads[chain] = payload else exprPayloads.remove(chain)
    } else {
        if (resultDom != null && isBounded(resultDom)) exprDomains[chain] = resultDom else exprDomains.remove(chain)
        exprPayloads.remove(chain)
    }
    return result
}

/** while 单形态:产出 Void(值位门控在主分派;语句位经 ExprStmt 特判调用)。 */
/** while 单形态(语句位经 ExprStmt 特判调用——Void 被丢弃不点名;值位
 *  经 expr() 主分派,Void 门控点名「循环是语句」)。 */
/**
 * 循环的发散性判定:条件恒真且没有 break 指向本循环 → VoidNever(永不完成);
 * 否则 VoidUnit(会结束,产 Unit 的禁用版)。内层循环的 break 绑定内层;
 * 跨 lambda 的 break(体里的尾随 lambda 内)经 Check 的目标解析同样计入
 * ([LoopCtx.breakTargeted])。恒真只认字面量/预导入常量的 true(保守——
 * 条件含变量时按可结束处理);for 的 start 不是 bool 条件,恒按可结束处理。
 */
private fun Check.loopDivergence(cond: StandardExpr, loop: LoopCtx): SemaType {
    val alwaysTrue = when (val c = unwrapGroup(cond)) {
        is BoolLit -> c.value
        is NameExpr -> lumos.builtin.BuiltinValues.symbols[c.name]?.let { (it.value as? BoolLit)?.value } == true
        else -> false
    }
    return if (alwaysTrue && !loop.breakTargeted) SemaType.VoidNever else SemaType.VoidUnit
}

/**
 * 跳转表达式(return/leave/break/continue):产出 VoidNever(永不产出值)。
 * 合法位置 = 块尾表达式与独立语句(经 blockValue/CheckStmt 特判豁免点名);
 * 表达式中间直接消费经 expr() 主分派点名「跳转不产出值」。
 */

/** return:标签校验、值对齐返回类型(Or 返回即 Ok(x)),lambda 上下文标记。 */
internal fun Check.returnExpr(expr: ReturnExpr): SemaType {
    if (expr.label != null && expr.label != currentFun?.name) {
        diagnostics.error(
            Category.Syntax, expr.span,
            "return@${expr.label} 只能指向当前具名函数（跨具名函数暂不支持）",
        )
    }
    // pin 作用域内禁止返回 pinned 变量
    rejectPinnedEscape(expr.value, expr.span, "返回 ")
    // Or 返回函数的 return x 即 Ok(x)。期望仍穿完整 Or(Result 构造需要上下文),
    // 整型伪值在此后置沉淀:按 ok 侧物化。
    // 返回位是 T or E 值的合法位置(未收束的 or 链可以直接 return 传出)。
    var ty = inOrValuePosition { expr.value?.let { expr(it, expected = currentReturn) } } ?: SemaType.Unit
    if (ty is SemaType.FfiStruct) {
        // ffi struct 值是帧内存指针,不能跨函数边界返回(v1);C 结构返回经 ffi fun 物化。
        diagnostics.error(
            Category.Unimplemented, expr.span,
            "ffi struct 值不能作为普通函数返回值（值是帧内存指针）；请经由 C 接口或 *T/&T 传递",
        )
    }
    ty = settlePseudo(ty) { t ->
        val ok = (currentReturn as? SemaType.Or)?.ok as? SemaType.Bits
        val target = ok ?: t
        expr.value?.let { materializeExpr(it, target) }
    }
    if (ty is SemaType.Bits && currentReturn is SemaType.Or) ty = currentReturn
    expectReturn(expr.span, ty)
    lambdaCtxs.lastOrNull()?.let { ctx ->
        ctx.hasReturn = true
        ctx.expr.returnTarget = currentFun
    }
    expr.type = SemaType.VoidNever
    return SemaType.VoidNever
}

/** leave:定位目标 lambda 上下文,跨层退出时标记沿途帧,合并退出类型。 */
internal fun Check.leaveExpr(expr: LeaveExpr): SemaType {
    val explicit = expr.label?.let { name -> lambdaCtxs.lastOrNull { it.label == name } }
    if (expr.label != null && explicit == null) {
        diagnostics.error(Category.Syntax, expr.span, "找不到可跳转的 lambda 标签 ${expr.label}（leave）")
        expr.value?.let { expr(it) }
        return SemaType.VoidNever
    }
    val ctx = explicit ?: lambdaCtxs.lastOrNull()
    if (ctx == null) {
        diagnostics.error(Category.Syntax, expr.span, "leave 只能用在 lambda 里")
        expr.value?.let { expr(it) }
        return SemaType.VoidNever
    }
    // pin 作用域内禁止经非局部退出把 pinned 变量带出作用域
    rejectPinnedEscape(expr.value, expr.span, "经 leave 传出 ")
    if (ctx !== lambdaCtxs.last()) {
        // 跨 lambda 退出：当前 lambda 到目标 lambda（不含目标）之间的 lambda
        // 都会把控制流经目标帧带走，因此都不得逃逸（目标帧须存活）。
        for (i in lambdaCtxs.size - 1 downTo 0) {
            if (lambdaCtxs[i] === ctx) break
            lambdaCtxs[i].expr.hasLambdaExit = true
        }
    }
    // 期望返回联合:退出值按成员加宽(与具名函数的 return 同律)。
    var ty = inOrValuePosition { expr.value?.let { expr(it, expected = ctx.expectedUnionRet) } } ?: SemaType.Unit
    // 伪类型退出值按梯子凝固(合并类型里不能携带伪类型)。
    ty = settlePseudo(ty) { t -> expr.value?.let { materializeExpr(it, t) } }
    mergeLambdaExit(ctx, expr.span, ty, expr.value)
    // 节点类型同样是 VoidNever(return/break/continue 同款):块尾是 leave 时块值
    // 取 last.expr.type——不回填则停留在缺省的 Unit,lambda 里
    // `if c { leave 1 } else { 2 }` 被误报"期望 Unit,实际 i32"。
    expr.type = SemaType.VoidNever
    return SemaType.VoidNever
}

/**
 * break / continue 的目标解析:无标签取词法上最近的循环,有标签取最近的同名循环。
 * 循环表跨 lambda 可见——lambda 不是跳转边界,具名函数才是(进 lambda 时不清表)。
 * 解析不到返回 null(已点名)。
 */
internal fun Check.checkJump(span: Span, keyword: String, label: String?): LoopCtx? {
    if (label == null) {
        if (loopCtxs.isEmpty()) {
            diagnostics.error(Category.Syntax, span, "$keyword 只能用在循环里")
            return null
        }
        return loopCtxs.last()
    }
    val target = loopCtxs.lastOrNull { it.label == label }
    if (target == null) {
        diagnostics.error(Category.Syntax, span, "找不到可跳转的循环标签 $label（$keyword）")
    }
    return target
}

/**
 * 跨 lambda 的循环跳转:目标循环之后(不含)进入的 lambda 都要把该循环的控制帧指针
 * 经 env 逐层转发——这些 lambda 必须被同步调用(目标循环须存活,位置纪律在
 * [validateNonLocalReturns])。返回是否跨 lambda;局部的仍是结构化跳转。
 */
internal fun Check.markLoopCrossing(target: LoopCtx): Boolean {
    val crosses = lambdaCtxs.size > target.ownerLambdaDepth
    if (crosses) {
        for (i in target.ownerLambdaDepth until lambdaCtxs.size) lambdaCtxs[i].expr.forwardLoops += target.id
    }
    return crosses
}

internal fun Check.breakExpr(expr: BreakExpr): SemaType {
    checkJump(expr.span, "break", expr.label)?.let { target ->
        target.breakTargeted = true
        expr.targetLoopId = target.id
        expr.crossesLambda = markLoopCrossing(target)
    }
    expr.type = SemaType.VoidNever
    return SemaType.VoidNever
}

internal fun Check.continueExpr(expr: ContinueExpr): SemaType {
    checkJump(expr.span, "continue", expr.label)?.let { target ->
        expr.targetLoopId = target.id
        expr.crossesLambda = markLoopCrossing(target)
    }
    expr.type = SemaType.VoidNever
    return SemaType.VoidNever
}

internal fun Check.whileExpr(expr: WhileExpr): SemaType {
    // 循环存在回边：进循环前对闭域构造器 var 求有限集不动点，其余循环写点保守失效。
    val writes = collectLoopWrites(expr.cond, expr.body, expr.invariant)
    val loopInvariants = invalidateLoopWrites(writes)
    val beforeCond = snapshotDomains()
    val versionsBefore = snapshotVersions(beforeCond)
    expect(expr.cond.span, SemaType.Bool, expr(expr.cond))
    // 循环不变量条件必须是 Bool(专用语法:while cond invariant(cond) { body })。
    expr.invariant?.let { inv ->
        expect(inv.span, SemaType.Bool, expr(inv))
    }
    val afterCond = snapshotDomains()
    val cc = condStates[expr.cond]
    val trueEntry = cc?.whenTrue ?: afterCond
    val falseEntry = cc?.whenFalse ?: afterCond

    restoreDomains(trueEntry)
    val loop = enterLoop(expr.span, expr.label)
    expr.loopId = loop.id
    block(expr.body)
    exitLoop()
    val div = loopDivergence(expr.cond, loop)
    // 无 break 指向本循环且非恒真死循环时，离开循环只可能因条件为假（falseEntry）；
    // 否则恢复入循环前快照（已证闭域循环不变量保留，其余版本号增长者剔除）。
    if (!loop.breakTargeted && div != SemaType.VoidNever) {
        restoreDomains(falseEntry)
    } else {
        restoreDomains(dropMutatedSince(beforeCond, versionsBefore, loopInvariants))
    }
    return div
}

/** for 单形态(语句位/值位同上)。 */
internal fun Check.forExpr(expr: ForExpr): SemaType {
    val elemTy = if (expr.end != null) {
        expect(expr.start.span, SemaType.I32, expr(expr.start, expected = SemaType.I32))
        expect(expr.end.span, SemaType.I32, expr(expr.end, expected = SemaType.I32))
        expr.startRange = provenIntRangeOf(expr.start)
        expr.endRange = provenIntRangeOf(expr.end)
        SemaType.I32
    } else {
        val t = expr(expr.start)
        if (t !is SemaType.Array && t != SemaType.Str) {
            diagnostics.error(Category.Type, expr.start.span, "for-in 只支持数组或 string")
        }
        elemType(t)
    }
    // 先按循环头表达式算出循环变量范围（需确认体内未写入或 pin 该循环变量），再处理循环体内改写的外层绑定。
    val writes = collectLoopWrites(null, expr.body)
    val loopVarClean = expr.name !in writes.allWrittenNames
    val loopInitDom = if (!loopVarClean) null
    else if (expr.end != null) forRangeDomain(expr.start, expr.end)
    else forArrayLitDomain(expr.start, elemTy)

    val loopInvariants = invalidateLoopWrites(writes)
    val afterHeader = snapshotDomains()
    val versionsBefore = snapshotVersions(afterHeader)

    push()
    val loopSym = LocalSymbol(expr.name, elemTy, BindKind.Var)
    define(loopSym, expr.span)
    if (loopInitDom != null) updateSymbolDomain(loopSym, loopInitDom, mutated = false)
    val loop = enterLoop(expr.span, expr.label)
    expr.loopId = loop.id
    block(expr.body)
    exitLoop()
    pop()
    restoreDomains(dropMutatedSince(afterHeader, versionsBefore, loopInvariants))
    return loopDivergence(expr.start, loop)
}

/** `pin x { ... }` / `pin x = expr { ... }`：x 在块内冻结，禁止 mut 赋值/移动/释放/传给 mut 函数/返回。
 *  `pin x` 钉住已有本地绑定或参数；`pin x = expr` 先在外层求值 expr，再新建块级绑定 x 并钉住其槽。
 *  表达式值为块值。 */
internal fun Check.pinExpr(expr: PinExpr): SemaType {
    val value = expr.value
    if (value != null) {
        var ty = expr(value)
        ty = settlePseudo(ty) { t -> materializeExpr(value, t) }
        validatePhaseBinding(ty, expr.span)
        requireMarkVal(BindKind.Val, ty, expr.span)
        push()
        val sym = LocalSymbol(expr.name, ty, BindKind.Val)
        define(sym, expr.span)
        pinned += sym
        val bodyTy = blockValue(expr.body)
        pinned -= sym
        pop()
        return bodyTy
    }
    val sym = lookup(expr.name, expr.span) ?: return SemaType.Error
    // 检查 x 是否可被 pin：只允许 val/var 绑定的本地变量或参数
    when (sym) {
        is LocalSymbol, is ParamSymbol -> Unit
        else -> {
            diagnostics.error(Category.Type, expr.span, "只能 pin 本地变量或参数，实际：$sym")
            return SemaType.Error
        }
    }
    // 进入 pin 作用域：标记 x 为 pinned，检查块体；pin 期间可能经指针改写，立即断开别名并失效其值域。
    // 被 pin 的名字若是尚未物化的伪整数,先按值域梯子物化(见 settlePendingInt)。
    settlePendingInt(sym)
    invalidatePinnedSymbol(sym)
    pinned += sym
    // pin 即取址(&x.field 可经指针写):保守记为"被写",豁免 var-never-written 误报
    writtenSymbols += sym
    val ty = blockValue(expr.body)
    pinned -= sym
    return ty
}

internal fun Check.ifExpr(expr: IfExpr, expected: SemaType?): SemaType {
    expect(expr.cond.span, SemaType.Bool, expr(expr.cond))
    val afterCond = snapshotDomains()
    val cc = condStates[expr.cond]
    val trueEntry = cc?.whenTrue ?: afterCond
    val falseEntry = cc?.whenFalse ?: afterCond

    restoreDomains(trueEntry)
    var thenTy = blockValue(expr.thenBlock, expected)
    val thenOut = snapshotDomains()
    val thenExits = isDivergingType(thenTy) || blockNeverFallsThrough(expr.thenBlock)
    val thenValDom = if (thenExits) Domain.Empty else blockValueDomain(expr.thenBlock)
    val thenFields = if (thenExits) null else blockFieldDomain(expr.thenBlock)
    val thenPayload = if (thenExits) PayloadDomains(Domain.Empty, Domain.Empty) else blockPayloadDomain(expr.thenBlock)

    if (expr.elseBlock == null) {
        // 无 else 仅当 then 分支产出 Unit 或发散(return/fail/... → never;
        // VoidNever = 块尾跳转的禁用 never,同例)。
        if (thenTy != SemaType.Unit && thenTy != SemaType.Error && thenTy != SemaType.Never &&
            thenTy !is SemaType.VoidNever
        ) {
            diagnostics.error(Category.Syntax, expr.span, "if 表达式需要 else")
        }
        restoreDomains(if (thenExits) falseEntry else mergeDomains(thenOut, falseEntry))
        exprDomains.remove(expr)
        exprFieldDomains.remove(expr)
        exprPayloads.remove(expr)
        return SemaType.Unit
    }
    restoreDomains(falseEntry)
    var elseTy = blockValue(expr.elseBlock, expected)
    val elseOut = snapshotDomains()
    val elseExits = isDivergingType(elseTy) || blockNeverFallsThrough(expr.elseBlock)
    val elseValDom = if (elseExits) Domain.Empty else blockValueDomain(expr.elseBlock)
    val elseFields = if (elseExits) null else blockFieldDomain(expr.elseBlock)
    val elsePayload = if (elseExits) PayloadDomains(Domain.Empty, Domain.Empty) else blockPayloadDomain(expr.elseBlock)

    when {
        thenExits && elseExits -> restoreDomains(afterCond)
        thenExits -> restoreDomains(elseOut)
        elseExits -> restoreDomains(thenOut)
        else -> restoreDomains(mergeDomains(thenOut, elseOut))
    }

    if (thenTy is SemaType.PhaseInt && elseTy is SemaType.PseudoInt) {
        materializePhaseBlockValue(expr.elseBlock, thenTy)
        elseTy = thenTy
    } else if (elseTy is SemaType.PhaseInt && thenTy is SemaType.PseudoInt) {
        materializePhaseBlockValue(expr.thenBlock, elseTy)
        thenTy = elseTy
    }
    // 其余伪类型分支按值域梯子即刻凝固(阶段分支已在上方吸附)。
    thenTy = settlePseudo(thenTy) { materializeBlockValue(expr.thenBlock, it) }
    elseTy = settlePseudo(elseTy) { materializeBlockValue(expr.elseBlock, it) }
    val valDom = unionOrNull(thenValDom, elseValDom)
    if (valDom != null) exprDomains[expr] = valDom else exprDomains.remove(expr)
    val fieldDom = when {
        thenExits && elseExits -> null
        thenExits -> elseFields
        elseExits -> thenFields
        else -> mergeFieldMaps(thenFields, elseFields)
    }
    if (fieldDom != null) exprFieldDomains[expr] = fieldDom else exprFieldDomains.remove(expr)
    val payDom = mergePayloads(thenPayload, elsePayload)
    if (payDom != null) exprPayloads[expr] = payDom else exprPayloads.remove(expr)
    // 发散分支(never/VoidNever)不参与统一:if 的类型取另一分支(⊥ ∪ T = T)。
    if (thenTy == SemaType.Never || thenTy is SemaType.VoidNever) return elseTy
    if (elseTy == SemaType.Never || elseTy is SemaType.VoidNever) return thenTy
    expect(expr.span, thenTy, elseTy)
    return thenTy
}

/** 裸块意图猜测:该花括号是 lambda 还是立即求值块——按信号强度分层,只产生
 *  漏判(退化到 run 建议),不产生误导性误判:
 *  1. 参数哨兵非空:参数只对 lambda 有意义(确定性信号)。
 *  2. 期望类型是函数类型:该位置必须提供函数值,花括号只能是 lambda。
 *  3. 写了 ->(哪怕空参):箭头是 lambda 专属标记,写箭头的人在想 lambda。
 *  4. 体内出现无绑定的 it:it 是 lambda 专属概念(跳过内层 lambda——内层
 *     it 由内层自己提供;外层已有 it 绑定则按普通名字,不算信号)。
 *  5. 其余:run 意图(语句块是更保守的默认)。 */
internal fun Check.bareLambdaIntent(block: Block, expected: SemaType?): Boolean {
    if (block.params.isNotEmpty()) return true
    if (expected is SemaType.Fun) return true
    if (block.hasArrow) return true
    if (lookupQuiet("it") == null && mentionsImplicitIt(block)) return true
    return false
}

/** 裸块 lambda 意图的 it 容错绑定:期望函数类型提供参数时,镜像 lambdaExpr
 *  的隐式绑定(元数 1 为参数,元数 ≥2 为参数打包元组);显式参数与 it 互斥。 */
internal fun Check.bindBareLambdaIt(block: Block, expected: SemaType?) {
    if (block.params.isNotEmpty()) return
    val params = (expected as? SemaType.Fun)?.params?.takeIf { it.isNotEmpty() } ?: return
    val itType =
        if (params.size == 1) params[0]
        else SemaType.Struct(tupleStruct(params.map { Tuples.TupleField(null, it) }, block.span))
    define(LocalSymbol("it", itType, BindKind.Val), block.span)
}

/** 最佳努力扫描:块内是否出现名字 it(跳过内层 lambda——内层 it 由内层提供)。
 *  只服务意图猜测;漏判退化为 run 建议,不产生误导。 */
private fun mentionsImplicitIt(block: Block): Boolean = block.stmts.any { stmtMentionsIt(it) }

private fun stmtMentionsIt(stmt: Stmt): Boolean = when (stmt) {
    is ExprStmt -> exprMentionsIt(stmt.expr)
    is BindStmt -> exprMentionsIt(stmt.value)
    is AssignStmt -> lvalueMentionsIt(stmt.target) || exprMentionsIt(stmt.value)
    else -> false // Unsupported 等无表达式
}

private fun lvalueMentionsIt(lv: LValue): Boolean = when (lv) {
    is TupleLValue -> lv.targets.any { lvalueMentionsIt(it) }
    is FieldLValue -> lvalueMentionsIt(lv.receiver)
    is IndexLValue -> lvalueMentionsIt(lv.receiver) || exprMentionsIt(lv.index)
    is DerefLValue -> exprMentionsIt(lv.expr)
    else -> false // NameLValue 是名字绑定而非引用
}

private fun exprMentionsIt(expr: StandardExpr): Boolean = when (expr) {
    is NameExpr -> expr.name == "it"
    // 内层 lambda 自带 it 语境,不构成外层信号。
    is LambdaExpr -> false
    is BinaryExpr -> exprMentionsIt(expr.left) || exprMentionsIt(expr.right)
    is UnaryMinus -> exprMentionsIt(expr.inner)
    is NotExpr -> exprMentionsIt(expr.inner)
    is CastExpr -> exprMentionsIt(expr.inner)
    is FieldExpr -> exprMentionsIt(expr.receiver)
    is IndexExpr -> exprMentionsIt(expr.receiver) || exprMentionsIt(expr.index)
    is DerefExpr -> exprMentionsIt(expr.receiver)
    is MutNewExpr -> exprMentionsIt(expr.value)
    is MapLit -> expr.entries.any { exprMentionsIt(it.first) || exprMentionsIt(it.second) }
    is TupleExpr -> expr.elements.any { exprMentionsIt(it.expr) }
    is NamedArgExpr -> exprMentionsIt(expr.value)
    is CallExpr -> exprMentionsIt(expr.callee) || expr.args.any { exprMentionsIt(it) }
    is NewExpr -> expr.fields.any { exprMentionsIt(it.second) }
    is ArrayLit -> expr.elements.any { exprMentionsIt(it) }
    is GroupExpr -> exprMentionsIt(expr.inner)
    is WrapExpr -> exprMentionsIt(expr.inner)
    is ReturnExpr -> expr.value?.let { exprMentionsIt(it) } == true
    is LeaveExpr -> expr.value?.let { exprMentionsIt(it) } == true
    is ResultExpr -> expr.args.any { exprMentionsIt(it) }
    is BlockExpr -> mentionsImplicitIt(expr.block)
    is PinExpr -> (expr.value?.let { exprMentionsIt(it) } == true) || mentionsImplicitIt(expr.body)
    is WithEnvExpr -> exprMentionsIt(expr.value) || mentionsImplicitIt(expr.body)
    is IfExpr ->
        exprMentionsIt(expr.cond) || mentionsImplicitIt(expr.thenBlock) ||
            (expr.elseBlock?.let { mentionsImplicitIt(it) } == true)
    is WhileExpr ->
        exprMentionsIt(expr.cond) || (expr.invariant?.let { exprMentionsIt(it) } == true) ||
            mentionsImplicitIt(expr.body)
    is ForExpr ->
        exprMentionsIt(expr.start) || (expr.end?.let { exprMentionsIt(it) } == true) ||
            mentionsImplicitIt(expr.body)
    is MatchExpr ->
        exprMentionsIt(expr.scrutinee) ||
            expr.arms.any { (it.guard?.let { g -> exprMentionsIt(g) } == true) || exprMentionsIt(it.result) }
    is OrChain -> exprMentionsIt(expr.head) || expr.links.any { exprMentionsIt(it.expr) }
    else -> false // 字面量/路径等叶子节点
}

internal fun Check.blockValue(
    block: Block,
    expected: SemaType? = null,
    gated: Boolean = true,
    bareIt: Boolean = false,
): SemaType {
    // gated=false:调用方(裸块门)已点名,参数拒绝不重复;容错绑定照常。
    // or 的带参块:参数是错误值的名字,orChain 已按错误类型绑定——不走块位门与容错绑定。
    val errParam = orErrParamBlock === block
    if (gated && !errParam) braceBlockGate(block)
    push()
    // 容错绑定:被拒绝的参数哨兵按声明类型入作用域——体检查按"假设 lambda
    // 合法"继续,避免"未定义的名字"级联,体内其余错误照常点名。
    if (!errParam && block.params.isNotEmpty()) bindBraceParams(block)
    // 裸块 lambda 意图的 it 容错绑定(镜像 lambdaExpr 隐式绑定)。
    if (bareIt) bindBareLambdaIt(block, expected)
    block.stmts.forEachIndexed { i, s ->
        val last = i == block.stmts.lastIndex
        stmt(s, resultValue = last, expected = if (last) expected else null)
    }
    val last = block.stmts.lastOrNull()
    // 以发散语句结尾的块定型为 never(⊥):该路径不产出值,分支统一/调用实参
    // 等 expect 位由 Never 兼容规则吸收。此前折算 Unit,导致表达式位 if 的
    // 发散分支与另一分支统一失败。
    val ty = when {
        last is ExprStmt -> last.expr.type
        else -> SemaType.Unit
    }
    pop()
    return ty
}

internal fun Check.lambdaExpr(expr: LambdaExpr, expected: SemaType?): SemaType {
    validateAnnotations(expr.annotations)
    expr.annotations.firstOrNull { it.name == "checked" }?.let {
        diagnostics.error(Category.Unimplemented, it.span, "@checked 目前只支持 fun/act 声明，暂不支持 lambda")
    }
    expr.annotations.firstOrNull { it.name == "requires" }?.let {
        diagnostics.error(Category.Unimplemented, it.span, "@requires 只支持 @checked 的 fun/act 声明，暂不支持 lambda")
    }
    expr.annotations.firstOrNull { it.name == "ensures" }?.let {
        diagnostics.error(Category.Unimplemented, it.span, "@ensures 只支持 @checked 的 fun/act 声明，暂不支持 lambda")
    }
    rejectJvmBindings(expr.annotations, "lambda 表达式")
    // 冗余箭头 lint:空参数哨兵({ -> } ≡ { })——带参写法是 { *x -> … }(* 引出参数表,-> 分隔参数与体)。
    if (expr.hasArrow && expr.params.isEmpty()) {
        reportDiag(Diag.RedundantArrow, expr.span, "空参数的 -> 冗余({ } 与 { -> } 等价)")
    }
    // lambda 不能声明 env 依赖(捕获是值快照,线程化无从附着;v1 点名)。
    expr.annotations.firstOrNull { it.name == "env" }?.let {
        diagnostics.error(Category.Unimplemented, it.span, "lambda 暂不支持 @env（捕获是值快照）")
    }
    // lambda 被排除在自动失败传播之外(边界不穿越),注解无意义——警告提示。
    expr.annotations.firstOrNull { it.name == "noautofail" }?.let {
        diagnostics.warning(Category.Syntax, it.span, "lambda 不参与自动失败传播,@noautofail 无效果")
    }
    // 能力继承:lambda 默认持有外层函数的授予;自身可再加 @rawmem/@syscall(并集)。
    // 语境窗口:语境字段入 FunCtx 快照、结构栈(lambdaCtxs/作用域)finally 恢复
    // ——原为顺序恢复,异常路径整段泄漏(与 checkGenericFun 同款)。循环栈不属于
    //  窗口:它跨 lambda 延续(体内 enterLoop/exitLoop 成对)。
    val saved = saveCtx()
    if (expr.annotations.any { it.name == "rawmem" }) activeRawmem = true
    if (expr.annotations.any { it.name == "syscall" }) activeSyscall = true
    val parent = lambdaCtxs.lastOrNull()
    if (expr.label != null && lambdaCtxs.any { it.label == expr.label }) {
        diagnostics.error(Category.Syntax, expr.span, "标签 ${expr.label} 已在当前作用域内")
    }
    val ctx = LambdaCtx(expr, scopes.size, parent, expr.label)
    // 期望函数类型的返回位是联合:出口值按它加宽(leave n / 尾表达式直接写成员值)。
    ctx.expectedUnionRet = ((expected as? SemaType.Fun)?.ret as? SemaType.Variant)
        ?.takeIf { Unions.isUnionName(it.name) }
    lambdaCtxs.addLast(ctx)
    // 循环栈不清空:lambda 不是循环跳转的边界——体内的 break/continue 指向词法上最近的
    // 循环(哪怕循环在 lambda 外),跨 lambda 的经控制帧通道(CheckExpr.markLoopCrossing)。
    expr.forwardLoops.clear()

    push()
    // lambda 体是新的语境:T or E 值的合法位置不跨 lambda 边界(出口值另行进入合法位置)。
    val savedOrValueDepth = orValueDepth
    orValueDepth = 0
    // 隐式参数绑定 it:空参数表 lambda 从期望函数类型取得参数——元数 1 时
    // it 即该参数,元数 ≥2 时 it 为参数打包的元组;期望缺席/非函数类型则不
    // 产生绑定(it 按普通名字解析,未定义即点名)。显式参数与 it 互斥。
    var implicitItSym: LocalSymbol? = null
    val implicitParams = if (expr.params.isEmpty()) {
        (expected as? SemaType.Fun)?.params?.takeIf { it.isNotEmpty() }
    } else {
        null
    }
    val paramTypes = if (implicitParams != null) {
        expr.implicitParamTypes = implicitParams
        val itType = if (implicitParams.size == 1) {
            implicitParams[0]
        } else {
            SemaType.Struct(tupleStruct(implicitParams.map { Tuples.TupleField(null, it) }, expr.span))
        }
        val itSym = LocalSymbol("it", itType, BindKind.Val)
        implicitItSym = itSym
        implicitItSymbols += itSym
        define(itSym, expr.span)
        implicitParams
    } else {
        // 显式参数:类型可省略,省略的名字从期望函数类型按位推导;
        // 期望缺席/非函数类型/元数不符 → 无型可推,逐名点名。
        val expectedFun = expected as? SemaType.Fun
        val canInfer = expectedFun != null && expectedFun.params.size == expr.params.size
        expr.params.mapIndexed { i, (name, typeAst) ->
            val paramTy = if (typeAst != null) {
                resolveType(typeAst)
            } else if (canInfer) {
                expectedFun!!.params[i]
            } else {
                diagnostics.error(
                    Category.Type, expr.span,
                    "参数 $name 省略类型时期望函数类型未提供可推导的类型(请补类型注解)",
                )
                SemaType.Error
            }
            define(LocalSymbol(name, paramTy, BindKind.Val), Span.none)
            paramTy
        }
    }

    val savedVarBinds = enterBodyVarScope()
    val savedDomains = snapshotDomains()
    // 外层 val 的路径细化在 lambda 体内依然成立（val 不可变）；非 val 绑定不带入，离开后恢复外层态。
    dropMutableDomains()
    try {
        for (stmt in expr.body.stmts) stmt(stmt, expected = null)
        expr.tailExpr?.let { tail ->
            var t = withStatementEffects(tail.span, pipelineRoot = pipelineRoot(tail)) {
                inOrValuePosition { expr(tail, expected = ctx.expectedUnionRet) }
            }
            // 伪类型尾按梯子凝固(合并类型与尾节点都不能携带伪类型)。
            t = settlePseudo(t) { target -> materializeExpr(tail, target) }
            mergeLambdaExit(ctx, tail.span, t, tail)
        }

        // 没有尾表达式且可能自然落到末尾时，Unit 也是一个出口。
        if (expr.tailExpr == null && !blockAlwaysExits(expr.body)) {
            mergeLambdaExit(ctx, expr.span, SemaType.Unit)
        }
    } finally {
        restoreDomains(savedDomains)
        exitBodyVarScope(savedVarBinds)
        pop()
        lambdaCtxs.removeLast()
        restoreCtx(saved)
        orValueDepth = savedOrValueDepth
    }

    val ret = (ctx.retType as? SemaType.PseudoInt)?.let { ladderOf(it.value, it.sign) } ?: ctx.retType ?: SemaType.Unit
    val lamDom = if (!ctx.retDomainUnknown) domainForType(ctx.retDomain, ret)?.takeIf { isBounded(it) && !isEmpty(it) } else null
    if (lamDom != null) lambdaReturnDomains[expr] = lamDom else lambdaReturnDomains.remove(expr)
    // lambda 的函数类型:返回类型是 T or E 且出口值经由立即处理型值(未收束的 or 链)时是立即处理型
    // (与具名函数同律:调用结果必须就地处理);否则返回的是普通值——即使值本身是 Result(as Result
    // 得到的),也不继承立即处理契约。
    if (ret is SemaType.PhaseInt || paramTypes.any { it is SemaType.PhaseInt } ||
        ctx.captureOrder.any { it.type is SemaType.PhaseInt }
    ) {
        diagnostics.error(
            Category.Type, expr.span,
            "lambda/函数值不能携带编译期整数参数、返回值或捕获，请使用编译期专用 def 并直接调用",
        )
        return SemaType.Error
    }
    val funTy = SemaType.Fun(paramTypes, ret, ctx.color, immediate = ret is SemaType.Or && ctx.retImmediate)
    expr.inferredRetType = ret
    expr.inferredColor = ctx.color
    expr.inferredFunType = funTy
    expr.captures.clear()
    expr.captures.addAll(ctx.captureOrder)
    expr.itUsed = implicitItSym != null && implicitItSym in implicitItUsed
    expr.returnTarget = ctx.expr.returnTarget ?: currentFun
    expr.hasNonLocalExit = ctx.hasReturn || ctx.hasFail
    return funTy
}

/** 块是否保证发散出口(尾语句 return/leave/fail,if 双臂与 match 全臂同判)——
 *  lambda 的出口合并与函数体的"非 Unit 返回需要显式 return"覆盖检查共用。
 *  循环与缺 else 的 if 不构成出口兜底(与后端能力对齐:落尾即未终结)。 */
internal fun Check.blockAlwaysExits(block: Block): Boolean {
    val last = block.stmts.lastOrNull() ?: return false
    return when (last) {
        // pin/with 块透明:体内发散即整体发散(经 ExprStmt 进入 exprAlwaysExits)。
        is ExprStmt -> exprAlwaysExits(last.expr)
        else -> false
    }
}

/** 表达式是否保证发散出口:块尾跳转表达式(类型 VoidNever——永不产出值)、
 *  fail(never)、if 双臂同判、match 全臂同判;其余表达式可能产生值。 */
internal fun Check.exprAlwaysExits(e: StandardExpr): Boolean = when (e) {
    is LeaveExpr, is ReturnExpr -> true
    is FailExpr -> true
    is IfExpr -> {
        val elseBlock = e.elseBlock
        elseBlock != null && blockAlwaysExits(e.thenBlock) && blockAlwaysExits(elseBlock)
    }

    is BlockExpr -> blockAlwaysExits(e.block)
    is PinExpr -> blockAlwaysExits(e.body)
    is WithEnvExpr -> blockAlwaysExits(e.body)
    is MatchExpr -> matchAlwaysExits(e)
    else -> false
}

/** match 的全臂发散:控制流落不到 match 之后(链闭合,见 MatchDomain——末臂无守卫
 *  且已覆盖 scrutinee 的全部可能性),且每个可达的臂都发散。守卫失败与模式落空都会
 *  落到 match 之后,两者都不构成出口;不可达的臂不会执行,不计。 */
internal fun Check.matchAlwaysExits(e: MatchExpr): Boolean {
    if (e.arms.isEmpty() || !e.exhaustive) return false
    return e.arms.all { it.unreachable || exprAlwaysExits(it.result) }
}

/** 发散类型(不产出值):never(fail 出口/空 match)与 VoidNever(跳转表达式)。
 *  分支/臂统一时与任何类型兼容(⊥ ∪ T = T)。 */
internal fun isDivergingType(t: SemaType): Boolean =
    t == SemaType.Never || t is SemaType.VoidNever

internal fun Check.failExpr(expr: FailExpr): SemaType {
    if (expr.value == null) {
        diagnostics.error(Category.Result, expr.span, "裸 fail 只能写在 or 后面")
        return SemaType.Error
    }
    val ret = currentReturn as? SemaType.Or
    if (ret == null) {
        diagnostics.error(Category.Result, expr.span, "只有返回 T or E 或 Result 的函数才能 fail")
        expr(expr.value)
        return SemaType.Error
    }
    expect(expr.value.span, ret.err, expr(expr.value, expected = ret.err))

    // fail@label：失败穿透到标记的外层 lambda 边界；无标签则作用于当前 lambda。
    val targetCtx = expr.label?.let { name -> lambdaCtxs.lastOrNull { it.label == name } }
    if (expr.label != null && targetCtx == null) {
        diagnostics.error(Category.Syntax, expr.span, "找不到可跳转的 lambda 标签 ${expr.label}（fail）")
    }
    val ctx = targetCtx ?: lambdaCtxs.lastOrNull()
    if (ctx != null) {
        if (ctx !== lambdaCtxs.last()) {
            // 跨 lambda 失败穿透：当前 lambda 到目标 lambda（不含目标）之间的 lambda
            // 都会把控制流经目标帧带走，因此都不得逃逸（目标帧须存活）。
            for (i in lambdaCtxs.size - 1 downTo 0) {
                if (lambdaCtxs[i] === ctx) break
                lambdaCtxs[i].expr.hasLambdaExit = true
            }
        }
        ctx.hasFail = true
        ctx.expr.returnTarget = currentFun
    }
    // fail 的表达式类型是 never(⊥):所在路径必然已离开,值位与任何期望兼容
    // (expect 对 Never 全兼容);此前定型为 ret.ok 是有界的假底类型,只在
    // 期望恰为当前函数成功类型时成立。
    return SemaType.Never
}

internal fun Check.resultExpr(e: ResultExpr, expected: SemaType?): SemaType {
    val result = expected as? SemaType.Or
    if (e.qualifier != "Result" || e.variant !in setOf("ok", "err")) {
        diagnostics.error(Category.Result, e.span, "结果构造器必须是 Result.ok 或 Result.err")
    }
    if (result == null) {
        diagnostics.error(Category.Result, e.span, "Result 构造需要 Result[T, E] 上下文，请标注变量、参数或返回类型")
    }
    if (e.args.size != 1) diagnostics.error(Category.Result, e.span, "Result 构造器需要 1 个载荷；Unit 请写 ()")
    val payload = result?.let { if (e.variant == "ok") it.ok else it.err }
    for (arg in e.args) {
        val actual = expr(arg, expected = payload)
        if (payload != null) expect(arg.span, payload, actual)
    }
    return result ?: SemaType.Error
}

internal fun Check.requireMarkVal(kind: BindKind, ty: SemaType, span: Span) {
    if (ty is SemaType.Mark && kind != BindKind.Val) {
        reportDiag(Diag.MarkValOnly, span, "标记只能用 val 传递")
    }
}

internal fun Check.fieldType(recv: SemaType, name: String, span: Span): SemaType? {
    if (recv is SemaType.Variant && recv.name in enumTables) {
        // .name 行成员名:静态后备的 string(零分配共享,见 docs/enum-table.md)。
        if (name == "name") return SemaType.Str
        val col = enumTables.getValue(recv.name).columns.find { it.name == name }
        if (col == null) {
            diagnostics.error(Category.Name, span, "${recv.name} 没有列 $name")
            return null
        }
        return resolveType(col.type)
    }
    // variant 的 .name:变体名的静态后备 string(与表 enum 的 name 列同通道)。
    if (recv is SemaType.Variant && name == "name") return SemaType.Str
    if (recv is SemaType.Opaque) {
        diagnostics.error(Category.Type, span, "不透明类型 ${recv.name.sourceName()} 没有字段(lumos 看不到外部对象的内部)")
        return null
    }
    val st = recv as? SemaType.Struct
    if (st == null && recv !is SemaType.FfiStruct) {
        diagnostics.error(Category.Type, span, "只能对结构体取字段")
        return null
    }
    if (recv is SemaType.FfiStruct) {
        val field = ffiStructs[recv.name]?.fields?.find { it.name == name }
        if (field == null) {
            diagnostics.error(Category.Name, span, "ffi struct ${recv.name} 没有字段 $name")
            return null
        }
        return field.sema ?: resolveType(field.type)
    }
    val field = structs[st?.name]?.fields?.find { it.name == name }
    if (field == null) {
        diagnostics.error(Category.Name, span, "${st?.name} 没有字段 $name")
        return null
    }
    // 泛型实例化声明的字段 TypeAst 是模板原文(T),必须用 Check 回填的 sema。
    val ty = field.sema ?: resolveType(field.type)
    if (ty is SemaType.Mark) {
        reportDiag(Diag.MarkValOnly, span, "标记不能做字段，请用 val 参数传递")
        return SemaType.Error
    }
    return ty
}

internal fun Check.elemType(recv: SemaType): SemaType = when (recv) {
    SemaType.Str -> SemaType.Char
    is SemaType.Array -> recv.elem
    else -> SemaType.I32
}

internal fun Check.sameNumeric(expr: BinaryExpr, l: SemaType, r: SemaType): SemaType {
    // Error 与 Void 同例容忍:操作数已被点名(如 Void 门控),不级联。
    if (l == SemaType.Error || r == SemaType.Error) return SemaType.Error
    // 伪值吸附:无后缀字面量一侧物化为具体的整数侧(掩码/常数与变量混算
    // 的惯用形态——右操作数求值时无期望上下文,吸附在此收口)。
    if (l is SemaType.PseudoInt && r is SemaType.Bits && r.arith != NumArith.Float) {
        val t = ladderOf(l.value, l.sign)
        if (t.width > r.width) {
            diagnostics.error(Category.Type, expr.span, "字面量 ${l.value} 超出 ${typeNameOf(r)} 值域")
            return SemaType.Error
        }
        materializeExpr(expr.left, r)
        return r
    }
    if (r is SemaType.PseudoInt && l is SemaType.Bits && l.arith != NumArith.Float) {
        val t = ladderOf(r.value, r.sign)
        if (t.width > l.width) {
            diagnostics.error(Category.Type, expr.span, "字面量 ${r.value} 超出 ${typeNameOf(l)} 值域")
            return SemaType.Error
        }
        materializeExpr(expr.right, l)
        return l
    }
    if (!l.isNumeric || l != r) {
        diagnostics.error(Category.Type, expr.span, "运算两边必须是同一数值类型")
        return SemaType.Error
    }
    return l
}

/** 无后缀整数字面量在期望位置自适应期望类型(带值域检查);无期望时默认 i32。 */
internal fun Check.intLitType(lit: IntLit, expected: SemaType? = null): SemaType {
    if (expected is SemaType.PhaseInt) {
        val sign = when (lit.tag) {
            null -> SemaType.PseudoSign.Undecided
            "i" -> SemaType.PseudoSign.Signed
            "u" -> SemaType.PseudoSign.Unsigned
            else -> null
        }
        if (sign != null) {
            if (!phaseSignCompatible(sign, expected)) {
                diagnostics.error(Category.Type, lit.span, "字面量符号与 ${TypeDisplay.type(expected)} 冲突")
                return SemaType.Error
            }
            return if (validatePhaseValue(lit.span, lit.value, expected)) expected else SemaType.Error
        }
    }
    if (lit.tag == null) {
        val exp = expected as? SemaType.Bits
        if (exp != null && exp.arith != NumArith.Float) {
            if (!fitsInt(lit.value, exp)) {
                diagnostics.error(
                    Category.Type, lit.span,
                    "字面量 ${lit.value} 超出 ${typeNameOf(exp)} 值域",
                )
                return SemaType.Error
            }
            return exp
        }
        // 无约束:整型伪类型占位(int(value)),接触具体类型时物化,
        // 始终无约束则函数末尾按值域梯子凝固(见 materializePending)。
        return SemaType.PseudoInt(lit.value)
    }
    val t = lit.tag
    // 无宽度后缀 'i/'u:显式符号性、宽度仍待定;无后缀则是未定(可吸附任意符号)。
    if (t == "i") return SemaType.PseudoInt(lit.value, SemaType.PseudoSign.Signed)
    if (t == "u") return SemaType.PseudoInt(lit.value, SemaType.PseudoSign.Unsigned)
    val bits = bitsTypeOf(t)
    if (bits == null) {
        diagnostics.error(Category.Type, lit.span, numericWidthError(t))
        return SemaType.Error
    }
    if (bits.arith == NumArith.Float) {
        diagnostics.error(Category.Type, lit.span, "整数字面量的后缀须是整数类型(i/u 梯),$t 是浮点后缀")
        return SemaType.Error
    }
    return bits
}

/** 无后缀浮点字面量在期望位置自适应；上下溢在全部类型适配结束后统一检查。 */
internal fun Check.floatLitType(lit: FloatLit, expected: SemaType? = null): SemaType {
    pendingFloatLiterals[lit] = currentFileKey
    if (lit.tag == null) {
        val exp = expected as? SemaType.Bits
        if (exp != null && exp.arith == NumArith.Float) return exp
        return SemaType.F64
    }
    val t = lit.tag
    val bits = bitsTypeOf(t)
    return when {
        bits != null && bits.arith == NumArith.Float -> bits
        bits != null -> {
            diagnostics.error(Category.Type, lit.span, "浮点字面量的后缀须是浮点类型(f 梯),$t 是整数后缀")
            SemaType.Error
        }

        else -> {
            diagnostics.error(Category.Type, lit.span, numericWidthError(t))
            SemaType.Error
        }
    }
}

/** 以最终协同类型验证字面量；不能在对侧类型尚未确定时先按默认 f64 报错。 */
internal fun Check.validateFloatLiterals() {
    for (lit in pendingFloatLiterals.keys) {
        val bits = lit.type as? SemaType.Bits ?: continue
        if (bits.arith != NumArith.Float) continue
        val value = lit.value.materialize(IeeeFormat.fromWidth(bits.width))
        val fileName = pendingFloatLiterals[lit]
        if (lit.value is FloatLiteral.Finite) {
            val source = lit.value.value
            when {
                value.isInfinite -> diagnostics.error(
                    Category.Type, lit.span,
                    "浮点字面量超出 f${bits.width} 表示范围：$source",
                    fileName = fileName,
                )

                !source.isZero && value.isZero -> diagnostics.error(
                    Category.Type, lit.span,
                    "浮点字面量低于 f${bits.width} 最小可表示值：$source",
                    fileName = fileName,
                )
            }
        }
    }
    pendingFloatLiterals.clear()
}

/**
 * `x as? T`:可失败值保持。成功条件是值域包含——整数收缩(域内值保持)与
 * 有符→无符扩展(非负值保持);失败构造 CastErr::overflow。总成功方向直接用 as。
 */
internal fun Check.castFallible(expr: CastExpr, from: SemaType, to: SemaType): SemaType {
    val f = from as? SemaType.Bits
    val t = to as? SemaType.Bits
    if (f == null || t == null || f.arith == NumArith.Float || t.arith == NumArith.Float) {
        diagnostics.error(
            Category.Unimplemented, expr.span,
            "as? 第一版只支持整数之间的可失败值保持(浮点暂不支持)",
        )
        return SemaType.Error
    }
    val fallible = when {
        f.width > t.width -> true                       // 收缩:域内成功,溢出失败
        f.width == t.width -> f.arith != t.arith        // 同宽异符号:非负/全负域受限
        f.arith == NumArith.Signed && t.arith == NumArith.Unsigned -> true  // 有符→无符扩展
        else -> false                                   // 总成功:请直接 as
    }
    if (!fallible) {
        diagnostics.error(
            Category.Type, expr.span,
            "该转换总会成功,请直接写 as",
        )
        return to
    }
    return SemaType.Or(to, SemaType.Variant(lumos.builtin.BuiltinErrors.CAST))
}

/** as/to/bitcast 与转换语义分类的一致性:分类见 [ConversionClassify] 与 docs/conversions.md。 */
internal fun Check.castOpMatches(expr: CastExpr, from: SemaType, to: SemaType) {
    // 指针转换严格规则：
    // - &T <-> *U：允许，必须用 bitcast
    // - &T <-> Volatile[T]：同目标内存的访问属性转换，允许，必须用 bitcast
    // - *T <-> *U：允许，必须用 bitcast（同通道元素形状标注，
    //   如 *u8 → *[u8, 4]，承诺光谱内不重担保）
    // - *T <-> i64/u64：允许，必须用 bitcast
    // - &T <-> i64/u64：禁止
    // - 嵌套指针（如 *&T）：禁止
    // 一切指针通道转换都是 @rawmem 能力域操作（视图构造/担保降级/绝对地址）。
    if (from is SemaType.Ptr || from is SemaType.Addr || to is SemaType.Ptr || to is SemaType.Addr) {
        requireRawmem(expr.span, "指针通道转换($from -> $to)")
        val nested = when {
            from is SemaType.Ptr && from.elem is SemaType.Ptr -> true
            from is SemaType.Ptr && from.elem is SemaType.Addr -> true
            from is SemaType.Addr && from.elem is SemaType.Ptr -> true
            from is SemaType.Addr && from.elem is SemaType.Addr -> true
            to is SemaType.Ptr && to.elem is SemaType.Ptr -> true
            to is SemaType.Ptr && to.elem is SemaType.Addr -> true
            to is SemaType.Addr && to.elem is SemaType.Ptr -> true
            to is SemaType.Addr && to.elem is SemaType.Addr -> true
            else -> false
        }
        if (nested) {
            diagnostics.error(Category.Type, expr.span, "禁止嵌套指针类型：$from -> $to")
            return
        }
        val is64Bits = { t: SemaType -> t is SemaType.Bits && t.width == 64 }
        val allowed = when {
            // 同一目标的 &T / Volatile[T] / Atomic[T] 访问属性转换。
            from is SemaType.Ptr && to is SemaType.Ptr && from.elem == to.elem &&
                (from.volatile != to.volatile || from.atomic != to.atomic) -> true
            // Ptr <-> Addr
            (from is SemaType.Ptr && to is SemaType.Addr) ||
            (from is SemaType.Addr && to is SemaType.Ptr) -> true
            // Addr <-> Addr
            from is SemaType.Addr && to is SemaType.Addr -> true
            // Addr <-> i64/u64
            (from is SemaType.Addr && is64Bits(to)) ||
            (is64Bits(from) && to is SemaType.Addr) -> true
            else -> false
        }
        if (!allowed) {
            diagnostics.error(Category.Type, expr.span, "禁止的指针转换：$from -> $to")
            return
        }
        if (expr.op != CastOp.Bitcast) {
            val right = when (expr.op) {
                CastOp.As, CastOp.AsQ -> "as"
                CastOp.To -> "to"
                CastOp.Bitcast -> "bitcast"
            }
            diagnostics.error(
                Category.Type, expr.span,
                "指针转换只能用 bitcast；$from -> $to 请写 bitcast($from as $to) 的位重解释形式",
            )
            return
        }
        return
    }
    val kind = ConversionClassify.classify(from, to) ?: return // 同型:无转换
    // 同宽浮点↔整数的位重解释:bitcast 合法(位模式搬运,与 to 的取整/转浮
    // 并存——数值语义按语法位分派;浮点打印/位分解的基础通道)。
    if (expr.op == CastOp.Bitcast && ConversionClassify.isFloatIntBitcastPair(from, to)) return
    val expected = when (expr.op) {
        CastOp.As, CastOp.AsQ -> ConversionKind.ValuePreserving // AsQ 由 castFallible 处理,不到达
        CastOp.To -> ConversionKind.Canonicalizing
        CastOp.Bitcast -> ConversionKind.Reinterpretation
    }
    if (kind != expected) {
        val right = when (kind) {
            ConversionKind.ValuePreserving -> "as"
            ConversionKind.Canonicalizing -> "to"
            ConversionKind.Reinterpretation -> "bitcast"
            else -> "into"
        }
        val noun = when (expr.op) {
            CastOp.As, CastOp.AsQ -> "as 只做值保持转换(源类型的所有值保持到目标)"
            CastOp.To -> "to 是规范化转换(值可能改变,来回稳定)"
            CastOp.Bitcast -> "bitcast 是重解释(位不变)"
        }
        diagnostics.error(
            Category.Type, expr.span,
            "$noun;$from -> $to 是${kind.label},请写 $right",
        )
    }
}
