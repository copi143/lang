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
        // Atomic[T] 默认 SeqCst：实际访问 + 原子性。具体 T 由特判检查从 Atomic 视图恢复。
        Decl(f(listOf(SemaType.AnyObj), SemaType.AnyObj, act = true), path("sync.atomic.load")),
        Decl(f(listOf(SemaType.AnyObj, SemaType.AnyObj), SemaType.Unit, act = true), path("sync.atomic.store")),
        Decl(f(listOf(SemaType.AnyObj, SemaType.AnyObj), SemaType.AnyObj, act = true), path("sync.atomic.exchange")),
        Decl(f(listOf(SemaType.AnyObj, SemaType.AnyObj), SemaType.AnyObj, act = true), path("sync.atomic.fetch_add")),
        Decl(f(listOf(SemaType.AnyObj, SemaType.AnyObj), SemaType.AnyObj, act = true), path("sync.atomic.fetch_sub")),
        // lambda(f):恒等返回函数值。lambda 只允许出现在调用尾部(语法层),
        // 经此内建把 lambda 值绑定/传递到其他位置(`val f = lambda { ... }`)。
        // 类型随实参流动——特判处理器检查;AnyObj 参数是壳(Check 分派)。
        Decl(f(listOf(SemaType.AnyObj), SemaType.AnyObj), path("lambda.lambda")),
        // run { }:立即求值的块通道(统一模型的内联块)。实参必须是无参尾随 lambda,
        // 体按普通块检查/下降(不建 lambda 帧)——var 直访外层槽、
        // return/break/continue/leave 透明穿透;AnyObj 参数是壳(Check 分派)。
        Decl(f(listOf(SemaType.AnyObj), SemaType.AnyObj), path("lambda.run")),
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

    /**
     * ffi 保留名：后端与运行时占用的外部符号。历史上与 LowToLlvm 的 libc
     * 预声明同源（重名声明会被 LLVM 静默改名,产生不可链接的符号）；
     * 步 3/4 起后端改直调 lm_* 原语(rt 运行时 C 侧定义),本集合冻结保留——
     * memcpy 系标准名符号由 lm_string.c 提供定义,printf/malloc 等名字
     * 继续占位（VarargTest 等依赖该拒绝行为;lm_* 不在此列,用户可经 ffi
     * 直调 §3.1 原语）。
     */
    val ffiLibcReserved: Set<String> = setOf(
        "printf", "puts", "fwrite", "putchar", "strcmp", "memcmp", "strlen",
        "malloc", "free", "memcpy", "abort", "stdout",
    )

}
