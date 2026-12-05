package lumos.builtin

import lumos.ast.BuiltinSymbol
import lumos.ast.Color
import lumos.ast.SemaType

/**
 * 内建函数名录——**单一事实源**(名字体系 %% 根的函数面):
 * 一份声明(签名 + 树路径 + 表驱动检查规格)派生三张消费表——
 * Check 的符号物化([symbols])、%% 树的路径表([treeFuncs])、
 * builtinCall 的简单内建签名检查([simpleSigs])。
 *
 * 边界(docs/name-system.md):本包只收**名录与事实数据**;
 * 调用检查/下降发射的行为留在 sema/low。
 *
 * 注:parse 的注册表签名(展示/预导入用)与检查语义(表驱动，返回
 * `i32 or ParseErr` 的 immediate 形态)历史上就不同——合并时保真分离,
 * 两份数据都在本名录里。
 */
object BuiltinFuncs {

    /** 表驱动检查规格：位置实参期望 + 返回 + 元数报错的角色提示。 */
    data class SimpleSpec(val params: List<SemaType>, val ret: SemaType, val hint: String)

    data class Decl(
        val sig: SemaType.Fun,
        /** %% 树路径(如 [text, len])。 */
        val path: List<String>,
        val simple: SimpleSpec? = null,
    ) {
        val name get() = path.last()
    }

    private fun f(params: List<SemaType>, ret: SemaType, act: Boolean = false) =
        SemaType.Fun(params, ret, if (act) Color.Act else Color.Fun)

    private val str get() = SemaType.Str
    private val i32 get() = SemaType.I32
    private val u64 get() = SemaType.Bits(64, bitwise = true, shift = true, arith = lumos.ast.NumArith.Unsigned)

    val all: List<Decl> = listOf(
        Decl(f(listOf(i32), SemaType.Unit, act = true), path("io.print")),
        // same(a, b):身份同一性(指针相等);实参限定身份类型——特判处理器检查。
        Decl(f(listOf(SemaType.AnyObj, SemaType.AnyObj), SemaType.Bool), path("obj.same")),
        // keys(m):Map 键数组;has(m, k):成员判定——实参限定 Map(特判处理器)。
        Decl(f(listOf(SemaType.AnyObj), SemaType.AnyObj), path("obj.keys")),
        Decl(f(listOf(SemaType.AnyObj, SemaType.AnyObj), SemaType.Bool), path("obj.has")),
        Decl(f(listOf(i32), SemaType.Array(i32)), path("array.array")),
        Decl(f(listOf(SemaType.Array(i32)), i32), path("text.len")),
        // [std-migrate] 以下 text/num/array 纯库函数属 §6 出库面(std.text/
        // std.num/std.array),std 包落地时迁出内建名录;def 纯函数表与
        // CoreEval 的对齐关系随迁迁移。
        Decl(f(listOf(SemaType.Char), i32), path("text.codepoint"),
            SimpleSpec(listOf(SemaType.Char), i32, "")),
        Decl(f(listOf(i32), SemaType.Char), path("text.chr"),
            SimpleSpec(listOf(i32), SemaType.Char, "")),
        Decl(f(listOf(i32), i32), path("num.abs")),
        Decl(f(listOf(i32, i32), i32), path("num.min")),
        Decl(f(listOf(i32, i32), i32), path("num.max")),
        Decl(f(listOf(str, i32, i32), str), path("text.substr"),
            SimpleSpec(listOf(str, i32, i32), str, "(string, start, len)")),
        Decl(f(listOf(SemaType.Array(i32), i32), SemaType.Array(i32)), path("array.push")),
        Decl(f(listOf(SemaType.Array(i32), i32, i32), SemaType.Array(i32)), path("array.slice")),
        Decl(f(listOf(str), i32), path("text.parse"),
            SimpleSpec(listOf(str), SemaType.Or(i32, SemaType.Variant(BuiltinErrors.PARSE)), "")),
        Decl(f(listOf(SemaType.Array(i32), SemaType.Array(i32)), SemaType.Array(i32)), path("array.concat")),
        Decl(f(listOf(str), SemaType.Array(i32)), path("text.bytes"),
            SimpleSpec(listOf(str), SemaType.Array(i32), "")),
        Decl(f(listOf(SemaType.Char), str), path("text.str")),
        Decl(f(listOf(SemaType.Char), SemaType.Bool), path("text.is_ascii"),
            SimpleSpec(listOf(SemaType.Char), SemaType.Bool, "")),
        // view(xs, n):逻辑→物理的显式物化(array-semantics.md 的唯一通道);
        // 元素类型随实参流动——特判处理器检查。AnyObj 参数是壳(Check 分派)。
        Decl(f(listOf(SemaType.AnyObj, i32), SemaType.AnyObj), path("array.view")),
        // syscall(n, a0..a5):裸系统调用(x86_64 linux;@syscall 能力授予,
        // 1~7 个 u64 实参,返回原始 rax)——变长,特判处理器检查。
        Decl(f(listOf(u64), u64, act = true), path("sys.syscall")),
    )

    // 三张派生表（name/path 为键）都要求名录内唯一：重复会在 associate/toMap
    // 里静默覆盖，导致某个 %% 路径拿到另一条声明的签名。名录即事实源，在此兜底。
    init {
        val dupNames = all.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
        require(dupNames.isEmpty()) { "内建函数裸名重复：$dupNames" }
        val dupPaths = all.groupingBy { it.path }.eachCount().filterValues { it > 1 }.keys
        require(dupPaths.isEmpty()) { "内建函数路径重复：$dupPaths" }
    }

    /** Check 的符号物化(预导入别名；用户同名声明 shadow 之，真身经 %% 恒可达)。 */
    val symbols: Map<String, BuiltinSymbol> by lazy {
        all.associate { it.name to BuiltinSymbol(it.name, it.sig) }
    }

    /** %% 树的函数路径表(路径 → 符号本体)。 */
    val treeFuncs: Map<List<String>, BuiltinSymbol> by lazy {
        all.associate { it.path to symbols.getValue(it.name) }
    }

    /** builtinCall 的表驱动检查表(只收录类型完全固定的内建；其余单独分支)。 */
    val simpleSigs: Map<String, SimpleSpec> by lazy {
        all.mapNotNull { d -> d.simple?.let { d.name to it } }.toMap()
    }

    /** libc 声明 DSL：每行 `name(param1, param2, ...) -> ret`，`...` 表示可变参数。
     *  类型：i32/i64/ptr/void，ptr 即 i8*（opaque pointer）。stdout 作为外部全局变量单独处理。 */
    private val LIBC_DECLS_DSL = """
        |printf(i8ptr, ...) -> i32
        |puts(i8ptr) -> i32
        |fwrite(i8ptr, i64, i64, i8ptr) -> i64
        |putchar(i32) -> i32
        |strcmp(i8ptr, i8ptr) -> i32
        |memcmp(i8ptr, i8ptr, i64) -> i32
        |strlen(i8ptr) -> i64
        |malloc(i64) -> i8ptr
        |free(i8ptr) -> void
        |memcpy(i8ptr, i8ptr, i64) -> i8ptr
        |abort() -> void
    """.trimMargin()

    /** libc 声明条目：名、返回类型、参数类型、是否可变参数。 */
    data class LibcDecl(val name: String, val retType: String, val paramTypes: List<String>, val vararg: Boolean = false)

    /** libc 声明列表：由 DSL 字符串解析生成，供 ffiLibcReserved 与 LowToLlvm.declareLibcFunctions 共享。 */
    val libcDecls: List<LibcDecl> = parseLibcDecls(LIBC_DECLS_DSL)

    /**
     * libc 保留名：后端 LowToLlvm.declareLibcFunctions 固定声明的外部符号（含 stdout 全局）。
     * ffi 声明与之重名时 LLVM 会把用户声明静默改名（如 puts -> puts.1），产生无法链接的声明，
     * 因此在 sema 注册 ffi 时点名拒绝。本表与 declareLibcFunctions 共享同一份 libc 声明 DSL，
     * 消除镜像漂移风险。
     */
    val ffiLibcReserved: Set<String> = libcDecls.map { it.name }.toSet() + "stdout"

    /** 将 libc 声明 DSL 解析为 LibcDecl 列表。 */
    private fun parseLibcDecls(dsl: String): List<LibcDecl> =
        dsl.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") }
            .map { line ->
                val (lhs, retType) = line.split("->", limit = 2)
                val name = lhs.substringBefore('(').trim()
                val paramsDecl = lhs.substringAfter('(').substringBeforeLast(')').trim()
                val vararg = paramsDecl.contains("...")
                // 去掉尾部 "..." 及其前面的逗号/空格："i8ptr, ..." -> "i8ptr"
                val cleanParams = paramsDecl.removeSuffix("...").trim().removeSuffix(",").trim()
                val paramTypes = if (cleanParams.isEmpty()) emptyList() else splitTopLevel(cleanParams, ',')
                LibcDecl(name, retType.trim(), paramTypes, vararg)
            }

    /** 按顶层逗号分割（忽略括号内的逗号）。 */
    private fun splitTopLevel(s: String, delim: Char): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        var last = 0
        for (i in s.indices) {
            when (s[i]) {
                '(' -> depth++
                ')' -> depth--
                delim -> if (depth == 0) { parts.add(s.substring(last, i).trim()); last = i + 1 }
            }
        }
        parts.add(s.substring(last).trim())
        return parts
    }
}
