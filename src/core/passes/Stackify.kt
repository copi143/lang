package lumos.core.passes

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.NamedType
import lumos.ast.SemaType
import lumos.ast.StructDecl
import lumos.ast.VariantTypeDecl
import lumos.ast.VariantSymbol
import lumos.ast.core.*
import lumos.sema.isObjType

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
 *   （载荷 i32 槽族；MIXED/flat 不栈化）；
 * - 使用白名单见 [LocalUseRules]——判定与 CoreVerifier 的契约检查共享它。
 */
class Stackify(private val program: CoreProgram) {

    /** identity struct 名(真引用语义,别名穿透走 rt 世界,不栈化)。 */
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
        decide().forEach { it.stackSlot = true }
        return program
    }

    /**
     * 栈化判定集（纯读，标记不落树）：Stackify 置标记，CoreVerifier 断言
     * 已标记 ⊆ 判定集——执行层的安全前提由判定器单一事实源保证。
     */
    fun decide(): Set<CoreBindStmt> {
        val marked = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CoreBindStmt, Boolean>())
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
                if (LocalUseRules.usesAllLocal(fn.body, names, bind.value is CoreNewExpr)) {
                    marked.add(bind)
                    // 转名成员单独入集(下降时槽直通)。
                    object : CoreWalk() {
                        override fun walkStmt(stmt: CoreStmt) {
                            if (stmt is CoreBindStmt && stmt.name in names && stmt !== bind) marked.add(stmt)
                            super.walkStmt(stmt)
                        }
                    }.walkBlock(fn.body)
                }
            }
        }
        return marked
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

    /** 候选构造形态:全标量字段的非 identity struct,或 record 形态变体构造(含无载荷引用)。 */
    private fun isStackableCtor(value: CoreExpr): Boolean = when (value) {
        is CoreNewExpr -> value.type !is SemaType.FfiStruct && value.typeName !in identityStructs &&
                (program.decls.filterIsInstance<StructDecl>().firstOrNull { it.name == value.typeName }
                    ?.fields?.all { f ->
                        val s = f.sema ?: SemaType.Unit
                        !s.isObjType && s !is SemaType.FfiStruct
                    } ?: false)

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

        else -> false
    }
}

/**
 * 栈化绑定的使用白名单——判定（Stackify）与契约验证（CoreVerifier）共享的
 * 同一实现。白名单外的使用形态（传参/二次绑定进 var/存储/返回/捕获/deref/
 * 下标/块尾值/变体的 ==）一律逃逸。
 */
internal object LocalUseRules {

    fun usesAllLocal(body: CoreBlock, names: Set<String>, isStruct: Boolean): Boolean {
        val uses = java.util.IdentityHashMap<CoreNameExpr, Boolean>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr && expr.name in names) uses[expr] = true
                super.walkExpr(expr)
            }
        }.walkBlock(body)
        if (uses.isEmpty()) return false // 无使用:构造即弃,保留 Obj 路径(丢弃语义)。

        val exempted = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CoreNameExpr, Boolean>())
        var ok = true
        object : CoreWalk() {
            private fun exempt(e: CoreExpr) {
                if (e is CoreNameExpr && uses.containsKey(e)) exempted.add(e)
            }

            override fun walkExpr(expr: CoreExpr) {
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

                    is CoreFieldExpr -> {
                        exempt(expr.receiver)
                        super.walkExpr(expr)
                    }

                    is CoreTagExpr -> {
                        exempt(expr.value)
                        super.walkExpr(expr)
                    }

                    is CorePayloadExpr -> {
                        exempt(expr.value)
                        super.walkExpr(expr)
                    }

                    is CoreMatchExpr -> {
                        exempt(expr.scrutinee)
                        super.walkExpr(expr)
                    }

                    is CoreBinaryExpr -> if ((expr.op == BinOp.Eq || expr.op == BinOp.Ne) && isStruct) {
                        // struct 的 ==/!= 是字段比较(纯读);变体的 == 走 rt 深比较,逃逸。
                        exempt(expr.left)
                        exempt(expr.right)
                        super.walkExpr(expr)
                    } else {
                        super.walkExpr(expr)
                    }

                    is CoreNameExpr -> if (uses.containsKey(expr) && expr !in exempted) ok = false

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
                        // Val 转名 bind(bind(p, NameExpr(t))):槽直通,豁免该使用。
                        // var bind 不豁免——var 槽存句柄(类型是 Ptr(Struct)),栈指针不能进。
                        val v = stmt.value as? CoreNameExpr
                        if (stmt.kind == BindKind.Val && v != null && v.name in names) exempt(v)
                    }
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(body)
        return ok
    }
}
