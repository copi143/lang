package lumos.sema

import lumos.ast.SemaType
import java.util.concurrent.ConcurrentHashMap

/**
 * 联合类型 `(A | B | C)`:以类型为构造器的匿名 variant。Check 解析类型位时去糖——规范名即
 * 人读形 `(A | B)`(成员按类型显示名排序:顺序无关),同名即同类型(跨文件签名天然可用)。
 * 表示与具名 variant 完全相同(tag + 载荷),布局/所有权/穷尽性/下降全部复用 variant 机制。
 *
 * 成员符号的内部名带所属联合后缀(`A@(A | B)`):LowerMatch 等下游按成员名建全局表,同一类型
 * 出现在多个联合里时不能撞名;给人看的形态一律经 [display] 或成员的载荷类型。
 */
internal object Unions {
    /** 联合类型名 → 成员类型(规范序)。跨编译累积无害:键确定性(同元组的注册表)。 */
    private val registry = ConcurrentHashMap<String, List<SemaType>>()

    fun isUnion(t: SemaType?): Boolean = t is SemaType.Variant && registry.containsKey(t.name)

    fun isUnionName(name: String): Boolean = registry.containsKey(name)

    /** 规范名:成员须已按显示名排序、去重。 */
    fun name(members: List<SemaType>): String =
        members.joinToString(" | ", "(", ")") { TypeDisplay.type(it) }

    fun register(name: String, members: List<SemaType>) {
        registry.putIfAbsent(name, members)
    }

    fun members(name: String): List<SemaType>? = registry[name]

    /** 人读形态 `(A | B)`;不是联合返回 null。 */
    fun display(name: String): String? =
        registry[name]?.joinToString(" | ", "(", ")") { TypeDisplay.type(it) }

    /** 成员符号的内部名:全局唯一(同类型出现在多个联合里不撞名,也不可能撞上用户构造器名)。 */
    fun memberName(unionName: String, member: SemaType): String = "${TypeDisplay.type(member)}@$unionName"

    /** 成员名 → 给人看的形态:联合成员显示为成员类型(诊断的未覆盖/可能性描述用)。 */
    fun memberDisplay(name: String): String {
        val at = name.lastIndexOf('@')
        if (at <= 0) return name
        val owner = name.substring(at + 1)
        return if (owner.startsWith("(") && owner.endsWith(")")) name.substring(0, at) else name
    }
}
