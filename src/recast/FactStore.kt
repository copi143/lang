package lumos.recast

/** 语义事实存储：按 (predicate, args) 建表，同一事实多次登记时保留最高优先级的状态。
 *
 * 优先级：proven > derived > assumed > unknown。
 */
internal class FactStore {

    private val facts = mutableMapOf<String, SemanticFact>()

    private fun key(predicate: String, args: List<String>): String =
        predicate + ":" + args.joinToString(",")

    /** 注册一个事实。返回是否实际更新（优先级更高或新事实）。 */
    fun register(fact: SemanticFact): Boolean {
        val k = key(fact.predicate, fact.args)
        val existing = facts[k]
        // Proven ordinal 最小，优先级最高：用 < 表示新事实优先级更高
        if (existing == null || fact.status.ordinal < existing.status.ordinal) {
            facts[k] = fact
            return true
        }
        return false
    }

    /** 查询给定谓词的事实状态，找不到返回 Unknown。 */
    fun statusOf(predicate: String, vararg args: String): FactStatus {
        return facts[key(predicate, args.toList())]?.status ?: FactStatus.Unknown
    }

    /** 查询给定谓词的事实是否满足（status != unknown）。 */
    fun isSatisfied(predicate: String, vararg args: String): Boolean {
        return statusOf(predicate, *args) != FactStatus.Unknown
    }

    /** 清空所有事实（测试用）。 */
    internal fun clear() {
        facts.clear()
    }

    /** 列出所有事实。 */
    fun allFacts(): List<SemanticFact> = facts.values.toList()

    companion object {
        /** 默认事实存储（单例，供全局使用）。 */
        @JvmStatic val Default = FactStore()
    }
}
