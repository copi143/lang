package lumos.core.passes

/**
 * Core 分析共用的词法作用域栈。
 *
 * `CoreLastUse` / `CoreUniq` 各自维护一套同名机制（块、for 体、match 臂、
 * lambda 体的进栈/出栈 + 由内向外查找），语义相同而实现各写一遍。本类把
 * 这套语义收拢到一处：查找由内向外、写入落在最内层包含该名的栈帧
 * （与两个分析原有的 delete / markShared 语义一致）。
 *
 * 值类型 [T] 由分析给出：`CoreLastUse` 用绑定 id，`CoreUniq` 用所有权格。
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