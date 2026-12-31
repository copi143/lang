package lumos

import lumos.core.lowering.CoreToLow
import lumos.entry.Compiler
import kotlin.test.ExperimentalKotlinTestApi
import kotlin.test.Test
import kotlin.test.fail
import kotlin.test.assertTrue
import kotlin.test.assertEquals

/**
 * rtSigs 对照测试:CoreToLow.rtSigs 手工表与 resources/runtime/rt.c 的
 * 导出函数签名必须一致(与 .lm 接管/IR 生成名单互斥)。
 *
 * 治理动机:双边手工同步靠纪律——Map 轮的 value_bytes 栈粉碎就是这类债
 * (Kotlin 侧的槽宽假设与 C 侧实际布局漂移)。此测试把漂移变成编译红线。
 */
@OptIn(ExperimentalKotlinTestApi::class)
class RtSigsTest {
    /** 已由 .lm 内嵌运行时接管的函数(rt.c 已删,rtSigs 保留供 callRt 发 declare)。
     *  rt_str_find/rt_str_transform 族已迁为 prelude 直连内建(@runtime(%%path)),
     *  名字与签名随 fun 声明走——不再在此列。 */
    private val lmOwned = setOf(
        "rt_fabs", "rt_print_bool", "rt_print_tribool",
        "rt_print_i32", "rt_print_i64", "rt_print_char",
    )

    /** LowToLlvm.generateSimpleRuntime 的 IR 生成族(rt.c 无定义,
     *  定义由主模块 IR 生成;skipSimpleRuntime 时由 .lm 段提供同职责定义)。 */
    private val irGenerated = setOf("rt_print_str")

    /** rt.c 有定义但返回形态超出签名解析正则(函数指针返回):rt_closure_fn 族。 */
    private val complexCReturn = setOf("rt_closure_fn", "rt_closure_fn_raw")

    /** rt.c 有定义但无 callRt(rtSigs)调用,各走旁路:
     *  - rt.c 内部自用:rt_alloc/rt_free_obj/rt_map_clone/rt_len/rt_new_str(子串/拼接内部构造)
     *  - LowToLlvm 指令族内联签名(LowRelease/LowClone/LowCow 走 rtFunction 字面量):
     *    rt_release/rt_clone/rt_cow
     *  - 下降层内联 LowFuncRef 字面量:rt_new_closure(LowerLambda)。 */
    private val exempt = setOf(
        "rt_alloc", "rt_free_obj", "rt_map_clone", "rt_len",
        "rt_release", "rt_clone", "rt_cow",
        "rt_new_str", "rt_new_closure",
    )

    /** C 参数/返回形态 → LowType 映射(与 rt.c 实际使用的形态集对齐)。
     *  指针的 pointee 精确化:标量指针(int32_t *out → Ptr(Int32))与
     *  rtSigs 的精确登记一致;对象/字节指针为 Ptr(null)。 */
    private fun lowTypeOfC(decl: String): lumos.ast.low.LowType? {
        val t = decl.trim().removePrefix("const ").trim()
        val base = t.replace("*", "").trim()
        return when {
            t.contains("*") && (base == "int32_t" || base == "uint32_t") ->
                lumos.ast.low.LowType.Ptr(lumos.ast.low.LowType.Int(32))
            t.contains("*") && (base == "int64_t" || base == "uint64_t") ->
                lumos.ast.low.LowType.Ptr(lumos.ast.low.LowType.Int(64))
            t.startsWith("Obj") || t.contains("*") -> lumos.ast.low.LowType.Ptr(null)
            t == "int32_t" || t == "uint32_t" -> lumos.ast.low.LowType.Int(32)
            t == "int64_t" || t == "uint64_t" -> lumos.ast.low.LowType.Int(64)
            t == "float" -> lumos.ast.low.LowType.Float(32)
            t == "double" -> lumos.ast.low.LowType.Float(64)
            t == "void" -> null
            else -> throw IllegalStateException("RtSigsTest: 未映射的 C 形态: $decl")
        }
    }

    @Test
    fun rtSigsMatchRtC() {
        val rtC = Compiler::class.java.getResource("/runtime/rt.c")!!.readText()
        val funcRegex = Regex(
            """^(?:Obj|int32_t|uint32_t|int64_t|void|unsigned char|Region)\s+\*?(rt_[a-z_0-9]+)\(([^)]*)\)""",
            RegexOption.MULTILINE,
        )
        val rtFuncs = funcRegex.findAll(rtC).associate { m ->
            val retDecl = m.value.substringBefore(" rt_").trim()
            val retLow = lowTypeOfC(retDecl)
            val params: List<lumos.ast.low.LowType?> = m.groupValues[2].split(",").map { p ->
                val t = p.trim()
                // 指针形态("Obj *s"/"const char *s")含 * 即 Ptr;标量剥尾名("int32_t n")。
                when {
                    t.isEmpty() || t == "void" -> null
                    else -> {
                        // 剥尾形参名(保留 *):"const char *s" → "const char *","int32_t n" → "int32_t"。
                        val decl = t.replace(Regex("\\s*[A-Za-z_][A-Za-z_0-9]*$"), "").ifBlank { t }
                        lowTypeOfC(decl)
                    }
                }
            }.filterNotNull()
            m.groupValues[1] to Pair(retLow, params)
        }
        assertTrue(rtFuncs.isNotEmpty()) { "rt.c 解析失败" }

        val sigs = CoreToLow().rtSigs
        val rtPrefixed = sigs.filterKeys { it.startsWith("rt_") }

        // 双向完备:rt.c 的每个导出 rt_ 函数都在 rtSigs(除 .lm 接管)。
        for ((name, cSig) in rtFuncs) {
            if (name in lmOwned || name in exempt) continue
            val k = rtPrefixed[name] ?: fail("rtSigs 缺 $name(rt.c 有定义)")
            assertEquals(
                cSig.second, k.params,
                "$name 的参数形态:rt.c=${
                    cSig.second.joinToString { it.toString() }
                } rtSigs=${k.params}",
            )
            assertEquals(cSig.first, k.ret, "$name 的返回形态")
        }
        // rtSigs 的每个 rt_ 函数要么在 rt.c,要么是 .lm 接管/IR 生成。
        for (name in rtPrefixed.keys) {
            assertTrue(name in rtFuncs || name in lmOwned || name in irGenerated || name in complexCReturn) {
                "rtSigs 有 $name 但 rt.c 无定义且不在 .lm 接管/IR 生成名单"
            }
        }
    }

    @Test
    fun lmOwnedFunctionsHaveLmDefinitions() {
        // 接管名单的每个函数必须真的在 builtinLmResources 的源里 define。
        val allLm = Compiler().builtinLmResources.joinToString("\n") { name ->
            Compiler::class.java.getResource("/runtime/$name")!!.readText()
        }
        for (fn in lmOwned) {
            assertTrue("@runtime fun $fn" in allLm || "@runtime act $fn" in allLm) {
                "$fn 声称 .lm 接管但资源里没有定义"
            }
        }
    }
}
