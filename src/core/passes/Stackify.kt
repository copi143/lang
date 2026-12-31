package lumos.core.passes

import lumos.ast.BinOp
import lumos.ast.BuiltinSymbol
import lumos.ast.FunSymbol
import lumos.ast.BindKind
import lumos.ast.NamedType
import lumos.ast.SemaType
import lumos.ast.StructDecl
import lumos.ast.VariantTypeDecl
import lumos.ast.VariantSymbol
import lumos.ast.core.*
import lumos.sema.isObjType
import lumos.shared.identitySet

/**
 * 栈化决策 pass（P1a，决策在 Core 层/执行在 Low 层）。
 *
 * 对不逃逸的纯标量聚合构造（与经 Val 转名的用户名）置 [CoreBindStmt.stackSlot]
 * 标记；CoreToLow 按标记走 alloca 栈槽（lowerStackBind 的机械执行）。
 * 栈化的收益（malloc/头/rc 账目消除、SROA 可见）与原理见 LowerStackify.kt 头注。
 *
 * v1 保守边界（与执行侧契约一致）：
 * - Val 绑定、函数内名字唯一（遮蔽跳过）；
 * - 全标量字段的非 identity struct（BLOB record）与 record 形态变体
 *   （载荷 i32 槽族；MIXED 变体/flat 不栈化）；
 * - 带对象字段的非 identity struct（MIXED 记录）:须先经逃逸分析证明不逃逸且不超过
 *   小对象阈值（[CoreProgram.stackPlaced],EscapeAnalysis 填充）——这是逃逸分析结果
 *   进入代码生成的通道;对象字段的所有权由帧尾逐字段释放接管
 *   （LowerStackify.lowerStackMixedRecord）,不支持单逃逸装箱;
 * - identity struct：仅当逃逸分析证明不逃逸且不超过小对象阈值时栈化（同 MIXED
 *   门槛），且只允许全本地使用（字段读写、`same`、纯丢弃、Val 转名）；不做
 *   单逃逸装箱——身份语义要求别名共享同一对象，逃出帧必须走堆对象。
 * - 使用白名单见 [LocalUseRules]——判定与 CoreVerifier 的契约检查共享它。
 */
class Stackify(
    private val program: CoreProgram,
    /** 无头版本化开关（lang.opt.constver=false 时 Versionize 整体关闭，
     *  identity 对象传参不能按无头借出放行）。 */
    allowRawVersions: Boolean = true,
) {
    private val rawInfo: IdentityRawAnalysis? = if (allowRawVersions) IdentityRawAnalysis(program) else null

    /** identity struct 名(真引用语义;非逃逸小对象可栈化,逃逸仍走 rt 堆对象)。 */
    private val identityStructs: Set<String> =
        program.decls.filterIsInstance<StructDecl>().filter { it.identity }.mapTo(mutableSetOf()) { it.name }

    /** record 形态变体名(载荷全 i32/bool;与 CoreToLow.variantMixed 的判定同逻辑)。 */
    private val variantMixedNames: Set<String> =
        program.decls.filterIsInstance<VariantTypeDecl>().filter { d ->
            d.variants.any { v ->
                val p = v.payload ?: return@any false
                val n = (p as? lumos.ast.NamedType)?.name ?: return@any true
                n != "i32" && n != "bool" && n !in program.flatVariants
            }
        }.mapTo(mutableSetOf()) { it.name }

    fun lower(): CoreProgram {
        val plan = decide()
        plan.binds.forEach { it.stackSlot = true }
        plan.escapes.forEach { it.escapeBox = true }
        return program
    }

    /**
     * 栈化判定集（纯读，标记不落树）：Stackify 置标记，CoreVerifier 断言
     * 已标记 ⊆ 判定集——执行层的安全前提由判定器单一事实源保证。
     */
    /** 栈化计划:标记的 bind 集 + 单逃逸装箱的逃点集(CoreVerifier 契约的判定源)。 */
    data class StackPlan(
        val binds: Set<CoreBindStmt>,
        val escapes: Set<CoreNameExpr>,
    )

    fun decide(): StackPlan {
        val marked = identitySet<CoreBindStmt>()
        val escapePoints = identitySet<CoreNameExpr>()
        program.functions.forEach { fn ->
            val candidates = collectCandidates(fn.body) ?: return@forEach
            val nameCount = collectBindNames(fn.body)
            val aliases = collectAliases(fn.body, nameCount)

            candidates.forEach { bind ->
                if ((nameCount[bind.name] ?: 0) != 1) return@forEach
                // 名字闭包:构造名 + 经 Val 转名可达的名(anf 的"构造→临时→
                // 用户名"双层绑定经此直通)。
                val names = mutableSetOf(bind.name)
                var grew = true
                while (grew) {
                    grew = false
                    for ((p, t) in aliases) if (t in names && p !in names) {
                        names += p
                        grew = true
                    }
                }
                val kind = localUseKind(bind.value)
                val usage = LocalUseRules.analyze(fn.body, names, kind, rawInfo)
                // v0 代价模型:全本地栈化;或唯一逃逸点为值拷贝语义(struct/
                // variant,非 Addr/Ptr 改写位——mut 的别名语义不装箱)时,
                // 栈化 + 逃点装箱(Val 不可变保证栈原值与装箱副本不分叉)。
                // MIXED 记录不做单逃逸装箱(装箱要复制对象字段并逐个 retain)。
                // identity struct 不做单逃逸装箱:身份别名必须共享同一对象,
                // 逃出帧的构造保留堆对象。
                val stackable = if (kind == LocalUseKind.IDENTITY_STRUCT) {
                    usage.allLocal
                } else {
                    usage.allLocal || (
                        usage.escapes.size == 1 && kind != LocalUseKind.MUT_BOX &&
                                kind != LocalUseKind.MIXED_STRUCT &&
                                usage.escapes.single().let { it.type !is SemaType.Addr && it.type !is SemaType.Ptr }
                        )
                }
                if (stackable) {
                    marked.add(bind)
                    usage.escapes.forEach { escapePoints.add(it) }
                    // 转名成员单独入集(下降时槽直通;仅限当前函数帧,不进 lambda 体)。
                    object : CoreWalk() {
                        override fun walkExpr(expr: CoreExpr) {
                            if (expr is CoreLambdaExpr) return
                            super.walkExpr(expr)
                        }
                        override fun walkStmt(stmt: CoreStmt) {
                            if (stmt is CoreBindStmt && stmt.name in names && stmt !== bind) marked.add(stmt)
                            super.walkStmt(stmt)
                        }
                    }.walkBlock(fn.body)
                }
            }
        }
        return StackPlan(marked, escapePoints)
    }

    // ----- 候选/名字/转名收集 -----

    private fun collectCandidates(body: CoreBlock): List<CoreBindStmt>? {
        val out = mutableListOf<CoreBindStmt>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.kind == BindKind.Val && isStackableCtor(stmt.value)) {
                    out += stmt
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(body)
        return out.takeIf { it.isNotEmpty() }
    }

    private fun collectBindNames(body: CoreBlock): Map<String, Int> {
        val names = mutableListOf<String>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt) names += stmt.name
                super.walkStmt(stmt)
            }
        }.walkBlock(body)
        return names.groupingBy { it }.eachCount()
    }

    private fun collectAliases(body: CoreBlock, nameCount: Map<String, Int>): Map<String, String> {
        val aliases = LinkedHashMap<String, String>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                // lambda 是独立栈帧，不能与外层共享栈槽；转名闭包不穿透 lambda。
                if (expr is CoreLambdaExpr) return
                super.walkExpr(expr)
            }
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.kind == BindKind.Val) {
                    val v = stmt.value as? CoreNameExpr
                    // v.name 可能是变体成员名(非绑定名)——不在 bind 名表,跳过。
                    if (v != null && (nameCount[stmt.name] ?: 0) == 1 && (nameCount[v.name] ?: 0) == 1) {
                        aliases[stmt.name] = v.name
                    }
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(body)
        return aliases
    }

    /** 候选构造形态:全标量字段的 struct、带对象字段的小对象 struct(逃逸分析证明不逃逸)、
     *  record 形态变体构造(含无载荷引用)、或标量元素的 mut[T] 盒构造(单别名下盒是多余的可变单元)。
     *  identity struct 两类 struct 路径都要求先被逃逸分析判为不逃逸的小对象。 */
    private fun isStackableCtor(value: CoreExpr): Boolean = when (value) {
        is CoreNewExpr -> isScalarStructCtor(value) || isMixedStructCtor(value)

        is CoreCallExpr -> {
            val sym = (value.callee as? CoreNameExpr)?.symbol
            sym is VariantSymbol && sym.variantTypeName !in program.flatVariants &&
                    sym.variantTypeName !in variantMixedNames &&
                    (sym.payload == null || !sym.payload.isObjType)
        }

        is CoreNameExpr -> {
            val sym = value.symbol
            sym is VariantSymbol && sym.variantTypeName !in program.flatVariants &&
                    sym.variantTypeName !in variantMixedNames
        }

        is CoreMutNewExpr -> {
            // v1:标量元素(obj 元素的盒有 rc/别名语义,不栈化);嵌套 mut 盒
            // 的元素本身是盒(别名语义,isObjType 粗口径不含 Mut,显式排除)。
            val elem = (value.type as? SemaType.Mut)?.elem
            elem != null && elem !is SemaType.Mut && !elem.isObjType && elem !is SemaType.FfiStruct
        }

        else -> false
    }

    private fun structDeclOf(value: CoreNewExpr): StructDecl? =
        program.decls.filterIsInstance<StructDecl>().firstOrNull { it.name == value.typeName }

    /** 全标量字段的 struct(BLOB record)；identity struct 须先经逃逸分析判为不逃逸小对象。 */
    private fun isScalarStructCtor(value: CoreNewExpr): Boolean {
        if (value.type is SemaType.FfiStruct) return false
        if (value.typeName in identityStructs && value.span !in program.stackPlaced) return false
        return structDeclOf(value)?.fields?.all { f ->
            val s = f.sema ?: SemaType.Unit
            !s.isObjType && s !is SemaType.FfiStruct
        } ?: false
    }

    /**
     * 带对象字段的 struct(MIXED 记录),同时满足才是候选:
     * - 逃逸分析证明不逃逸且不超过小对象阈值([CoreProgram.stackPlaced])——
     *   逃逸分析按源码位置记结果,泛型实例化共享位置时只会少栈化,不会多栈化;
     * - identity struct 也走此路径,但白名单更严(只允许全本地使用);
     * - 其余字段都是普通标量(与全标量路径同一口径;内联 ffi struct 等不走此路径)。
     * 安全性由使用白名单([LocalUseKind.MIXED_STRUCT]/[LocalUseKind.IDENTITY_STRUCT])
     * 保证,逃逸分析是额外的必要条件。
     */
    private fun isMixedStructCtor(value: CoreNewExpr): Boolean {
        if (value.type is SemaType.FfiStruct) return false
        if (value.span !in program.stackPlaced) return false
        val decl = structDeclOf(value) ?: return false
        var hasObj = false
        for (f in decl.fields) {
            val s = f.sema ?: SemaType.Unit
            if (isManagedObj(s, program.flatVariants)) hasObj = true
            else if (s.isObjType || s is SemaType.FfiStruct) return false
        }
        return hasObj
    }

    private fun hasObjFields(value: CoreNewExpr): Boolean =
        structDeclOf(value)?.fields?.any { isManagedObj(it.sema ?: SemaType.Unit, program.flatVariants) } ?: false

    /** 候选的使用白名单形态。 */
    private fun localUseKind(value: CoreExpr): LocalUseKind = when (value) {
        is CoreNewExpr -> when {
            value.typeName in identityStructs -> LocalUseKind.IDENTITY_STRUCT
            hasObjFields(value) -> LocalUseKind.MIXED_STRUCT
            else -> LocalUseKind.STRUCT
        }

        is CoreMutNewExpr -> LocalUseKind.MUT_BOX
        else -> LocalUseKind.VARIANT
    }
}

/**
 * 栈化绑定的使用白名单——判定（Stackify）与契约验证（CoreVerifier）共享的
 * 同一实现。白名单外的使用形态一律逃逸。
 *
 * 白名单按候选形态分派（LocalUseKind）：
 * - STRUCT：字段读、struct 的 ==/!=（字段比较纯读）；
 * - MIXED_STRUCT：只有字段读、纯丢弃与 Val 转名——带对象字段的 ==/!= 走 rt 深比较,
 *   需要真实的对象头与 rc 账目,不在列;
 * - IDENTITY_STRUCT：字段读、字段写（含嵌套字段/数组元素写）、`same(a,b)`、
 *   纯丢弃与 Val 转名——身份句柄的本地别名共享同一栈槽,写入对别名可见;
 * - VARIANT：tag/payload 读、match scrutinee（== 走 rt 深比较,不在列）；
 * - MUT_BOX：`x[]` 读（DerefExpr）与 `x[] = v` 写（DerefLValue）——单别名
 *   的可变单元,身份语义在单别名下退化,盒可消除。
 * 共通：纯丢弃、Val 转名。
 */
internal enum class LocalUseKind { STRUCT, MIXED_STRUCT, IDENTITY_STRUCT, VARIANT, MUT_BOX }

internal object LocalUseRules {

    /** 使用分析结果:是否全本地 + 逃逸点清单(白名单外/非豁免的名字到达点)。 */
    data class Usage(val allLocal: Boolean, val escapes: List<CoreNameExpr>)

    fun usesAllLocal(
        body: CoreBlock,
        names: Set<String>,
        kind: LocalUseKind,
        rawInfo: IdentityRawAnalysis? = null,
    ): Boolean = analyze(body, names, kind, rawInfo).allLocal

    fun analyze(
        body: CoreBlock,
        names: Set<String>,
        kind: LocalUseKind,
        rawInfo: IdentityRawAnalysis? = null,
    ): Usage {
        val uses = java.util.IdentityHashMap<CoreNameExpr, Boolean>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr && expr.name in names) uses[expr] = true
                super.walkExpr(expr)
            }
        }.walkBlock(body)
        if (uses.isEmpty()) return Usage(allLocal = false, escapes = emptyList()) // 无使用:构造即弃,保留 Obj 路径(丢弃语义)。

        val exempted = identitySet<CoreNameExpr>()
        var ok = true
        var lambdaDepth = 0
        val escapes = mutableListOf<CoreNameExpr>()
        object : CoreWalk() {
            /** 豁免仅在构造点的栈帧内有效:lambda 体(捕获后延迟执行)内的
             *  使用一律逃逸——白名单形态也不豁免(栈帧已离开构造点)。 */
            private fun exempt(e: CoreExpr) {
                if (lambdaDepth == 0 && e is CoreNameExpr && uses.containsKey(e)) exempted.add(e)
            }

            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) {
                    lambdaDepth++
                    try {
                        super.walkExpr(expr)
                    } finally {
                        lambdaDepth--
                    }
                    return
                }
                when (expr) {
                    is CoreBlockExpr -> {
                        // 块尾非 Unit 表达式语句是块值(转移出块)——其中的
                        // 名字使用是逃逸,不走语句级豁免路径。
                        expr.block.stmts.forEachIndexed { i, s ->
                            val isTailValue = i == expr.block.stmts.lastIndex &&
                                    s is CoreExprStmt && s.expr.type != SemaType.Unit
                            if (isTailValue) walkExpr((s as CoreExprStmt).expr) else walkStmt(s)
                        }
                    }

                    is CoreFieldExpr -> if (kind == LocalUseKind.STRUCT ||
                        kind == LocalUseKind.MIXED_STRUCT || kind == LocalUseKind.IDENTITY_STRUCT
                    ) {
                        exempt(expr.receiver)
                        super.walkExpr(expr)
                    } else {
                        super.walkExpr(expr)
                    }

                    is CoreCallExpr -> {
                        val callee = expr.callee as? CoreNameExpr
                        if (kind == LocalUseKind.IDENTITY_STRUCT && callee?.name == "same" &&
                            callee.symbol is BuiltinSymbol
                        ) {
                            expr.args.forEach { exempt(it) }
                        } else if (kind == LocalUseKind.IDENTITY_STRUCT && rawInfo != null) {
                            val rawName = (callee?.symbol as? FunSymbol)?.name
                            if (rawName != null) {
                                expr.args.forEachIndexed { i, arg ->
                                    if (arg is CoreNameExpr && arg.name in names &&
                                        rawInfo.isIdentityRawParam(rawName, i)
                                    ) exempt(arg)
                                }
                            }
                        }
                        super.walkExpr(expr)
                    }

                    is CoreTagExpr -> if (kind == LocalUseKind.VARIANT) {
                        exempt(expr.value)
                        super.walkExpr(expr)
                    } else {
                        super.walkExpr(expr)
                    }

                    is CorePayloadExpr -> if (kind == LocalUseKind.VARIANT) {
                        exempt(expr.value)
                        super.walkExpr(expr)
                    } else {
                        super.walkExpr(expr)
                    }

                    is CoreMatchExpr -> if (kind == LocalUseKind.VARIANT) {
                        exempt(expr.scrutinee)
                        super.walkExpr(expr)
                    } else {
                        super.walkExpr(expr)
                    }

                    // mut 盒的 `x[]` 读:单别名可变单元的读值。
                    is CoreDerefExpr -> if (kind == LocalUseKind.MUT_BOX) {
                        exempt(expr.receiver)
                        super.walkExpr(expr)
                    } else {
                        super.walkExpr(expr)
                    }

                    is CoreBinaryExpr -> if ((expr.op == BinOp.Eq || expr.op == BinOp.Ne) && kind == LocalUseKind.STRUCT) {
                        // struct 的 ==/!= 是字段比较(纯读);变体与 MIXED 记录的 == 走 rt 深比较,逃逸。
                        exempt(expr.left)
                        exempt(expr.right)
                        super.walkExpr(expr)
                    } else {
                        super.walkExpr(expr)
                    }

                    is CoreNameExpr -> if (uses.containsKey(expr) && expr !in exempted) {
                        ok = false
                        escapes += expr
                    }

                    else -> super.walkExpr(expr)
                }
            }

            override fun walkStmt(stmt: CoreStmt) {
                when {
                    stmt is CoreExprStmt -> {
                        // 纯丢弃(表达式语句):栈对象无 rc 账目,丢弃即无操作。
                        if (stmt.expr is CoreNameExpr && uses.containsKey(stmt.expr)) {
                            exempted.add(stmt.expr)
                        }
                    }

                    stmt is CoreBindStmt -> {
                        // Val 转名 bind(bind(p, NameExpr(t))):只有 p 也在转名闭包(names)里
                        // 才会置 stackSlot 走槽直通;若 p 同名出现多次(如守卫 match 的 FreshCopy
                        // 复制出多份 $match.scrut)未进闭包,p 走普通句柄槽——不得豁免,否则把
                        // 栈槽指针 Ptr(S$stk) 直接存进 Ptr(S) 槽(LowCheck 崩溃/运行期释放栈地址)。
                        val v = stmt.value as? CoreNameExpr
                        if (stmt.kind == BindKind.Val && stmt.name in names && v != null && v.name in names) exempt(v)
                    }
                }
                super.walkStmt(stmt)
            }

            override fun walkLValue(lv: CoreLValue) {
                // mut 盒的 `x[] = v` 写(单别名可变单元的原位写)。
                if (kind == LocalUseKind.MUT_BOX && lv is CoreDerefLValue) {
                    exempt(lv.expr)
                }
                super.walkLValue(lv)
            }
        }.walkBlock(body)
        return Usage(allLocal = ok, escapes = escapes)
    }
}
