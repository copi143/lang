package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.builtin.BuiltinTypes

// 表示决策：哪些 struct 是 flat（C 值语义结构体，无堆无 rc），哪些保持 boxed（Obj*）。
// flat 条件：全标量字段、字段数不超预算、不被其它 struct 嵌套、非 identity
//（identity 是真引用语义，值拷贝会破坏共享可见性）。
// 需要后置 Check（依赖表达式的类型标注）。
class Layout(private val program: Program) {

    private val computed: Pair<Set<String>, Set<String>> = compute()

    val flat: Set<String> = computed.first

    val flatVariants: Set<String> = computed.second

    private fun compute(): Pair<Set<String>, Set<String>> {
        val structs = program.decls.filterIsInstance<StructDecl>()
        val names = structs.mapTo(mutableSetOf()) { it.name }
        val variantTypeNames = program.decls.filterIsInstance<VariantTypeDecl>().mapTo(mutableSetOf()) { it.name }
        variantTypeNames += program.decls.filterIsInstance<EnumDecl>().map { it.name }
        if (names.isEmpty() && variantTypeNames.isEmpty()) return emptySet<String>() to emptySet()

        val nested = mutableSetOf<String>()
        for (s in structs) {
            for (f in s.fields) {
                val n = (f.type.unwrapped as? NamedType)?.name
                if (n != null && n in names) nested += n
            }
        }

        // mut 绑定退役:身份 struct 由 !s.identity 排除,值域不再有别名触碰顾虑。
        val flatVariants = program.decls.filterIsInstance<VariantTypeDecl>()
            .filter { it.variants.all { v -> v.payload == null } }
            .mapTo(linkedSetOf()) { it.name }
        // 表 enum 实例是行号（i32），一律 flat。
        flatVariants += program.decls.filterIsInstance<EnumDecl>().map { it.name }

        val flatStructs = structs.filter { s ->
            !s.identity && s.name !in nested && s.fields.size in 1..MAX_FLAT_FIELDS && s.fields.all {
                // 合成声明(元组)的 type 位是占位:按 Check 回填的 sema 判定标量。
                isScalarAst(
                    it.type
                ) || isFlatVariantAst(it.type, flatVariants) ||
                        it.sema is SemaType.Bits || it.sema == SemaType.Bool || it.sema == SemaType.Tribool || it.sema == SemaType.Char
            }
        }.mapTo(linkedSetOf()) { it.name }

        return flatStructs to flatVariants
    }

    private fun isFlatVariantAst(ast: TypeAst?, flatVariants: Set<String>): Boolean {
        val n = (ast.unwrapped as? NamedType)?.name ?: return false
        return n in flatVariants
    }

    private fun isScalarAst(ast: TypeAst?): Boolean {
        val name = (ast.unwrapped as? NamedType)?.name ?: return false
        // 固定标量白名单；任意宽度整数(i2..∞/u2..∞)不在固定名录中，按名解析后同样视为标量。
        return name in scalarTypeNames || isLayoutInt(name)
    }

    /** 任意宽度整数名(i2/i24/u256…)、f32/f64 等浮点不在此列。 */
    private fun isLayoutInt(name: String): Boolean =
        BuiltinTypes.parseWidth(name)?.let { (_, arith) -> arith != NumArith.Float } == true

    companion object {
        const val MAX_FLAT_FIELDS = 8
    }
}
