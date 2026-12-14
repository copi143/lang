package lumos.core.passes

import lumos.ast.BindKind
import lumos.ast.SemaType
import lumos.ast.core.CoreFunction
import lumos.sema.isObjType
import lumos.sema.resultParts

/**
 * Core 分析共用的词法作用域栈。
 *
 * CoreOwnership 的各投影（LastUse / Uniq / FailOrder）原本各自维护一套同名
 * 机制（块、for 体、match 臂、lambda 体的进栈/出栈 + 由内向外查找），语义
 * 相同而实现各写一遍。本类把这套语义收拢到一处：查找由内向外、写入落在
 * 最内层包含该名的栈帧。
 *
 * 值类型 [T] 由分析给出：LastUse 投影用绑定 id，Uniq 投影用所有权格。
 * 快照/恢复（分支各自演化后按名恢复）供 forward 分析在条件分支上使用。
 */
internal class CoreScopes<T> {
    private val scopes = ArrayDeque<MutableMap<String, T>>()

    val depth: Int get() = scopes.size

    fun push() {
        scopes.addLast(HashMap())
    }

    fun pop() {
        scopes.removeLast()
    }

    fun clear() {
        scopes.clear()
    }

    /** 进入一层作用域执行 [body]，退出时恢复栈深度（异常安全）。 */
    inline fun <R> scoped(body: () -> R): R {
        push()
        try {
            return body()
        } finally {
            pop()
        }
    }

    /** 定义写入最内层栈帧。 */
    fun define(name: String, value: T) {
        scopes.last()[name] = value
    }

    fun lookup(name: String): T? {
        for (s in scopes.asReversed()) s[name]?.let { return it }
        return null
    }

    /** 最内层包含 [name] 的栈帧；供原地改写（delete / markShared）。 */
    fun frameOf(name: String): MutableMap<String, T>? {
        for (s in scopes.asReversed()) if (name in s) return s
        return null
    }

    fun delete(name: String) {
        frameOf(name)?.remove(name)
    }

    /** 扁平快照：外层帧被内层同名帧遮蔽，与查找顺序一致。 */
    fun snapshot(): Map<String, T> {
        val m = HashMap<String, T>()
        for (s in scopes) m.putAll(s)
        return m
    }

    /** 按快照恢复每个现存栈帧中的名字（保持原有的帧结构与遮蔽关系）。 */
    fun restore(snap: Map<String, T>) {
        for (s in scopes) for (k in s.keys) snap[k]?.let { s[k] = it }
    }
}

/** flat struct 是纯值，无 rc，不属于对象世界。 */
internal fun isCoreTrackableType(type: SemaType, flat: Set<String>): Boolean =
    type.isObjType && (type as? SemaType.Struct)?.name !in flat

/** 需要失败回滚计划：返回 Result 且接收可写对象参数。 */
fun coreNeedsFailPlan(coreFun: CoreFunction, flat: Set<String>): Boolean =
    coreFun.retType.resultParts != null && coreFun.params.any {
        (it.kind == BindKind.Var || it.kind == BindKind.Inout) && isCoreTrackableType(it.type, flat)
    }

/**
 * 是否需要唯一性变体。非 failable 的 var 对象函数总是需要；failable 时只有
 * 已证明"写后不会失败"的函数才需要。
 */
fun coreNeedsUniqueVariant(coreFun: CoreFunction, flat: Set<String>): Boolean {
    val hasVarObj = coreFun.params.any {
        (it.kind == BindKind.Var || it.kind == BindKind.Inout) && isCoreTrackableType(it.type, flat)
    }
    if (!hasVarObj) return false
    if (coreFun.retType.resultParts == null) return true
    return coreFun.failPlanViolation == false
}
