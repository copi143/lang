package lumos.sema

import lumos.ast.FieldDecl
import lumos.ast.NamedType
import lumos.ast.SemaType
import lumos.ast.StructDecl
import lumos.shared.diag.Span
import java.util.concurrent.ConcurrentHashMap

/**
 * 元组:匿名位置 struct 的糖(docs/language-design.md 类型与表达式)。
 *
 * - `(T1, T2, ...)`(arity ≥ 2)合成 `TupN$T1$...$TN` 的 struct,字段名 `"v1".."vN"`
 *   (`v` 前缀保证可直接点号访问 `t.v1`，无需词法改动);
 * - `(x: T1, y: T2, ...)` 命名元组,字段名为用户标签,类型名按标签字母序规范化,
 *   顺序调换的声明指向同一类型;
 * - `(T)` 是 ParenType ≡ T,一元元组不存在;
 * - 构造 `(e1, e2)`、解构 `val (a, _) = e`、`==`/`!=` 内容相等(继承 structEq);
 * - 逐元素提升:算术/按位/次序比较对称提升与标量广播,移位只许元组左;
 *   次序比较产生同元数的 bool 掩码元组,==/!= 仍是整体内容相等(单个 bool)。
 *
 * 混合写法 `(T, x: U)`(部分匿名部分命名)被点名拒绝。
 *
 * 名录注册表:合成名 → 字段列表(显示与解构回查;程序内合成名确定性唯一)。
 */
internal object Tuples {
    private val regex = Regex("""^Tup(\d+)\$(.+)$""")

    /** 元组字段:label 为 null 表示匿名位置字段,非 null 表示命名字段。 */
    data class TupleField(val label: String?, val type: SemaType)

    /** 合成名 → 字段列表(跨编译累积无害:键确定性)。 */
    private val registry = ConcurrentHashMap<String, List<TupleField>>()

    /**
     * 合成类型名。
     * 匿名元组:按原顺序编码,Tup2$i32$i32;
     * 命名元组:按 label 字母序排序后编码,Tup2$x$i32$y$i32,确保顺序无关。
     * 混合写法在 Check 阶段已被拒绝,此处不再出现。
     */
    fun name(fields: List<TupleField>): String {
        val sorted = if (fields.all { it.label == null }) fields else fields.sortedBy { it.label!! }
        return "Tup${sorted.size}$" + sorted.joinToString("$") { (label, ty) ->
            (label ?: "") + mangleTypeKey(ty)
        }
    }

    fun isTupleName(name: String): Boolean = regex.matches(name)

    fun isTuple(t: SemaType?): Boolean = t is SemaType.Struct && isTupleName(t.name)

    /** 位置元素类型列表(用于逐元素运算、解构回查)。 */
    fun elements(name: String): List<SemaType>? = registry[name]?.map { it.type }

    /** 带标签的字段列表(用于点号访问 t.x / t.v1)。 */
    fun fields(name: String): List<TupleField>? = registry[name]

    fun register(name: String, fields: List<TupleField>) {
        registry.putIfAbsent(name, fields)
    }

    /** 人读形态:(x: T1, y: T2) 或 (T1, T2)。 */
    fun display(name: String): String? {
        val flds = fields(name) ?: return null
        return "(" + flds.joinToString(", ") { (label, ty) ->
            val shown = label?.let { "$it: " + TypeDisplay.type(ty) } ?: TypeDisplay.type(ty)
            shown
        } + ")"
    }

    /** 合成 struct 声明(匿名字段名 "v${i+1}"(从 v1 起编号),命名字段名为用户标签;type 位是占位,消费方走 sema)。 */
    fun decl(mangled: String, fields: List<TupleField>, span: Span): StructDecl =
        StructDecl(
            mangled,
            fields.mapIndexed { i, f ->
                val fieldName = f.label ?: "v${i + 1}"
                FieldDecl(fieldName, NamedType(mangled, emptyList(), span), span, f.type)
            },
            span,
        )
}
