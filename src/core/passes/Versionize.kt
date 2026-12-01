package lumos.core.passes

import lumos.ast.BindKind
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.StructDecl
import lumos.ast.core.*
import lumos.shared.diag.Span

/**
 * 函数版本化决策（F3 v1：flat 版本——同签名函数按调用上下文分裂 ABI）。
 *
 * 对满足条件的函数产生 f$flat 版本（struct 参数拆字段传递）：
 * - 恰一个可拆 struct 参数（全标量字段、非 identity/ffi——栈化候选同款），
 *   其余参数全标量、全 Val（inout 不拆）；
 * - 该参数的使用画像 ⊆ {FIELD_READ, DROPPED}（CallFacts——体内只字段读/
 *   丢弃，无存储/转发/逃逸形态）；
 * - 存在至少一个调用点的该实参位是栈化名（Versionize 树判——实参是
 *   CoreNameExpr 且其名字在调用方的 stackSlot 绑定中）；
 * - 函数体无 lambda（NL/捕获通道 v1 排除）、非 ffi、非编译器生成名
 *   （泛型实例/闭包 thunk 不拆）。
 *
 * 产物（无结构变化，标记型）：
 * - CoreProgram.flatFuns：函数名 → struct 参数下标（CoreToLow 产生版本）；
 * - 调用点 CoreCallExpr.flatCallee = true（lowerCall 分派到 f$flat，
 *   优先于实参的 escapeBox 装箱——装箱点变分派点）。
 *
 * 边界不变量（与设计定稿一致）：原版 f 保留（OBJ 调用点/递归边走原版）；
 * flat 版与原版语义等价——参数栈槽组装是字段值拷贝，Val 借用无写回。
 */
class Versionize(private val program: CoreProgram) {

    fun lower(): CoreProgram {
        val facts = program.callFacts ?: return program
        val flatFuns = linkedMapOf<String, Int>()
        val flatCalls = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<CoreCallExpr, Boolean>()
        )

        for (fn in program.functions) {
            val structIdx = flatCandidate(fn, facts) ?: continue
            // 扫描全部函数体内的调用点:该函数该参数位的实参是栈化名 → flat。
            var anyFlat = false
            for (caller in program.functions) {
                val stackNames = stackNamesOf(caller)
                object : CoreWalk() {
                    override fun walkExpr(expr: CoreExpr) {
                        if (expr is CoreCallExpr) {
                            val callee = (expr.callee as? CoreNameExpr)?.symbol
                            if (callee is FunSymbol && callee.name == fn.name &&
                                expr.args.getOrNull(structIdx)?.let { isStackedName(it, stackNames) } == true
                            ) {
                                flatCalls.add(expr)
                                anyFlat = true
                            }
                        }
                        super.walkExpr(expr)
                    }
                }.walkBlock(caller.body)
            }
            if (anyFlat) flatFuns[fn.name] = structIdx
        }

        flatCalls.forEach { it.flatCallee = true }
        if (flatFuns.isEmpty()) return program
        return program.copy(flatFuns = flatFuns)
    }

    /** v1 候选条件;不满足返回 null。Versionize 与 NoHeap(约束驱动 flat)共用。 */
    internal fun flatCandidate(fn: CoreFunction, facts: CallFacts): Int? {
        if (fn.isFfi || '$' in fn.name) return null
        // lambda 体(NL/捕获)v1 排除。
        var hasLambda = false
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) hasLambda = true
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)
        if (hasLambda) return null

        val structIdxs = fn.params.filter { it.type is SemaType.Struct }
        if (structIdxs.size != 1) return null
        val idx = fn.params.indexOfFirst { it.type is SemaType.Struct }
        val structParam = fn.params[idx]

        // 全 Val(拆字段后无写回通道)。
        if (fn.params.any { it.kind != BindKind.Val }) return null
        // 其余参数全标量。
        if (fn.params.withIndex().any { (i, p) -> i != idx && p.type.isObjTypeish }) return null

        // struct 可拆:全标量字段、非 identity、非 ffi。
        val decl = program.decls.filterIsInstance<StructDecl>().firstOrNull { it.name == (structParam.type as SemaType.Struct).name }
            ?: return null
        if (decl.fields.isEmpty() || decl.fields.any { f ->
                val s = f.sema ?: SemaType.Unit
                s.isObjTypeish || s is SemaType.FfiStruct
            }) return null
        // v1 flat 版字段数上限(签名膨胀控制)。
        if (decl.fields.size > 4) return null

        // 使用画像:全 FIELD_READ/DROPPED。
        val uses = facts.paramUses[fn.name]?.getOrNull(idx) ?: return null
        if (uses.forms.any { it != ParamUseForm.FIELD_READ && it != ParamUseForm.DROPPED }) return null

        return idx
    }

    /** 标量判定(obj/ffi/mut 之外——含 Mut 盒/数组/Map 等)。 */
    private val SemaType.isObjTypeish: Boolean
        get() = when (this) {
            is SemaType.Struct, is SemaType.Variant, is SemaType.Array, is SemaType.Map,
            is SemaType.Mut, is SemaType.Fun, SemaType.Str, SemaType.AnyObj,
            is SemaType.FfiStruct -> true
            else -> false
        }

    private fun isStackedName(arg: CoreExpr, stackNames: Set<String>): Boolean =
        arg is CoreNameExpr && arg.name in stackNames

    private fun stackNamesOf(fn: CoreFunction): Set<String> {
        val names = mutableSetOf<String>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.stackSlot) names += stmt.name
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        return names
    }
}

/** 调用点来源(span 供诊断/审计)。 */
private fun Span.human(): String = "$line:$left"
