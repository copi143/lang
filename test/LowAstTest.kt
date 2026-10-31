package lang

import lang.low.CoreToLow
import lang.low.LowAlloca
import lang.low.LowBin
import lang.low.LowCall
import lang.low.LowCondBr
import lang.low.LowConstInt
import lang.low.LowConstString
import lang.low.LowFuncRef
import lang.low.LowGep
import lang.low.LowI1
import lang.low.LowI32
import lang.low.LowI64
import lang.low.LowInt
import lang.low.LowLoad
import lang.low.LowResult
import lang.low.LowReturn
import lang.low.LowStore
import lang.low.LowVector
import lang.low.Ownership
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Low-level AST 骨架和 CoreToLow 的最小结构测试。 */
class LowAstTest {
    /** 下降后立即跑 LowCheck：所有正向用例同时也是验证器的回归。 */
    private fun lowerChecked(core: lang.core.CoreProgram): lang.low.LowModule {
        val low = lang.low.CoreToLow().lower(core)
        lang.low.LowCheck(low).check()
        return low
    }

    @Test
    fun coreToLowBuildsFunctionSignatures() {
        val core = Compiler().lowerToCore(
            """
            fun add(a: i32, b: i32) -> i32 { return a + b }
            act main -> i32 {
                return add(1, 2)
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        assertEquals(listOf("add", "main"), low.functions.map { it.name })

        val add = low.functions.single { it.name == "add" }
        assertEquals(listOf(LowI32, LowI32), add.params.map { it.type })
        assertEquals(LowI32, add.ret)
        assertEquals(Ownership.Borrowed, add.params.single { it.name == "a" }.ownership)
        assertEquals(1, add.blocks.size)

        val entry = add.blocks.single()
        assertTrue(entry.instructions.any { it is LowAlloca })
        assertTrue(entry.instructions.any { it is LowStore })
        assertTrue(entry.instructions.any { it is LowBin })
        assertIs<LowReturn>(entry.terminator)

        val frameIds = low.functions.mapNotNull { it.frameId }
        assertEquals(2, frameIds.distinct().size)
    }

    @Test
    fun coreMultiBranchLowersToCondBr() {
        val core = Compiler().lowerToCore(
            """
            fun pick(n: i32) -> i32 {
                if n > 0 { return 1 }
                return 0
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val pick = low.functions.single { it.name == "pick" }
        assertTrue(pick.blocks.size >= 3)
        assertTrue(pick.blocks.any { it.terminator is LowCondBr })
        assertTrue(pick.blocks.any { it.terminator is LowReturn })
    }

    @Test
    fun whileAndBreakLowerToBlocks() {
        val core = Compiler().lowerToCore(
            """
            fun sum(n: i32) -> i32 {
                var i = 0
                var s = 0
                while i < n {
                    s = s + i
                    i = i + 1
                }
                return s
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val sum = low.functions.single { it.name == "sum" }
        assertTrue(sum.blocks.size >= 3)
        assertTrue(sum.blocks.any { it.terminator is LowCondBr })
        assertTrue(sum.blocks.any { it.terminator is lang.low.LowBr })
    }

    @Test
    fun fieldAndIndexLowerToRuntimeSlots() {
        val core = Compiler().lowerToCore(
            """
            struct Box { n: i32 }
            fun get(b: Box) -> i32 { return b.n }
            fun first(xs: []i32) -> i32 { return xs[0] }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val get = low.functions.single { it.name == "get" }
        val getCalls = get.blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
        // 纯标量 record 的字段读取走 rt_i32_field。
        assertTrue(getCalls.any { (it.callee as? LowFuncRef)?.name == "rt_i32_field" })

        val first = low.functions.single { it.name == "first" }
        val firstCalls = first.blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
        // 数组下标读取走带边界检查的 rt_i32_at。
        assertTrue(firstCalls.any { (it.callee as? LowFuncRef)?.name == "rt_i32_at" })
    }

    @Test
    fun failExitBuildsErrResult() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or i32 {
                if n < 0 { fail 7 }
                return n
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val f = low.functions.single { it.name == "f" }
        val ret = assertIs<LowResult>(f.ret)
        assertEquals(LowI32, ret.ok)
        assertEquals(LowI32, ret.err)
        assertTrue(f.blocks.flatMap { it.instructions }.any { it is LowGep })
        assertTrue(f.blocks.flatMap { it.instructions }.any { it is LowStore })
    }

    @Test
    fun orLoweringReadsTagAndPayload() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or i32 {
                if n < 0 { fail 7 }
                return n
            }
            act main -> i32 {
                val x = f(3) or -1
                return x
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val insts = main.blocks.flatMap { it.instructions }
        // tag 读取与 payload 读取都是 GEP + load；错误分支走 CondBr。
        assertTrue(insts.filterIsInstance<LowGep>().size >= 2)
        assertTrue(insts.filterIsInstance<LowLoad>().size >= 2)
        assertTrue(main.blocks.any { it.terminator is LowCondBr })
    }

    @Test
    fun resultConstructorLowersToResultLayout() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                val r: Result<i32, i32> = Result::ok(42)
                val y = r or -1
                return y
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val insts = main.blocks.flatMap { it.instructions }
        // 构造：alloca LowResult 槽 + 写 tag=1 的 store；读取：GEP + load。
        assertTrue(insts.any { it is LowAlloca && it.type is LowResult })
        assertTrue(insts.any { it is LowStore && (it.value as? LowConstInt)?.value == 1L })
        assertTrue(insts.any { it is LowGep })
    }

    @Test
    fun resultPassthroughReturnLowersDirectly() {
        val core = Compiler().lowerToCore(
            """
            fun g(n: i32) -> i32 or i32 {
                if n < 0 { fail 1 }
                return n
            }
            fun h(n: i32) -> Result<i32, i32> {
                return wrap g(n)
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val h = low.functions.single { it.name == "h" }
        // 同类型 Result 的 return（wrap 透传）直接返回：无 tag 拆装，无 Result 构造。
        assertTrue(h.blocks.flatMap { it.instructions }.none { it is LowGep })
        assertTrue(h.blocks.all { it.terminator !is lang.low.LowUnreachable })
    }

    @Test
    fun vectorTypeIsFirstClassAndKeepsElementSignednessOut() {
        val i16x8 = LowVector(LowInt(16), 8)
        assertEquals(LowInt(16), i16x8.elem)
        assertEquals(8, i16x8.lanes)
        assertEquals(false, i16x8.scalable)

        val mask = LowVector(LowI1, 4)
        assertEquals(LowI1, mask.elem)
        assertEquals(4, mask.lanes)
    }

    @Test
    fun builtinsLowerToRuntimeCalls() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                print(41 + 1)
                val a = array(4)
                print(len(a))
                print("hi")
                return 0
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val calls = main.blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
        // print(i32) -> rt_print_i32；array -> rt_new_i32_array；len -> rt_len；字符串 -> rt_new_str + rt_print_str。
        assertTrue(calls.any { (it.callee as? LowFuncRef)?.name == "rt_print_i32" })
        assertTrue(calls.any { (it.callee as? LowFuncRef)?.name == "rt_new_i32_array" })
        assertTrue(calls.any { (it.callee as? LowFuncRef)?.name == "rt_len" })
        assertTrue(calls.any { (it.callee as? LowFuncRef)?.name == "rt_new_str" })
        assertTrue(calls.any { (it.callee as? LowFuncRef)?.name == "rt_print_str" })
        // 字符串字节进全局。
        assertEquals(1, low.globals.size)
        assertIs<LowConstString>(low.globals.single().init)
    }

    @Test
    fun shortCircuitLowerToBlocks() {
        val core = Compiler().lowerToCore(
            """
            fun f(a: i32, b: i32) -> bool {
                return a > 0 && b > 0
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val f = low.functions.single { it.name == "f" }
        // && 产生：短路槽 + 左侧 CondBr + 右侧求值块 + 合并块（label 带编号后缀）。
        assertTrue(f.blocks.any { it.label.contains("and.right") })
        assertTrue(f.blocks.any { it.label.contains("short.end") })
        assertTrue(f.blocks.count { it.terminator is LowCondBr } >= 1)
    }

    @Test
    fun castLowersToLowCast() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i64 {
                return n as i64
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val f = low.functions.single { it.name == "f" }
        val cast = f.blocks.flatMap { it.instructions }.filterIsInstance<lang.low.LowCast>().single()
        assertEquals(lang.low.LowCastKind.SExt, cast.kind)
        assertEquals(LowI64, cast.to)
    }

    @Test
    fun flatVariantValueLowersToTagConstant() {
        val core = Compiler().lowerToCore(
            """
            enum E {
              [name: enum, code: i32],
              [A, 1],
              [B, 2]
            }

            fun tagOf(e: E) -> i32 {
                return match e {
                    A => 10
                    B => 20
                }
            }

            act main -> i32 {
                val x = tagOf(B)
                return x
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val call = main.blocks.flatMap { it.instructions }.filterIsInstance<LowCall>().first()
        // B 的实参是行号常量 1。
        val arg = call.args.single()
        val const = assertIs<lang.low.LowConstInt>(arg)
        assertEquals(1L, const.value)
        assertEquals(LowI32, const.type)
    }

    @Test
    fun enumTableColumnAccessLowersToSwitch() {
        val core = Compiler().lowerToCore(
            """
            enum E {
              [name: enum, code: i32, tag2: string],
              [A, 1, "a"],
              [B, 2, "b"]
            }

            fun f(e: E) -> i32 { return e.code }

            act main -> i32 {
                print(f(A))
                if B.name == "B" { print(1) }
                return 0
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val f = low.functions.single { it.name == "f" }
        // 列访问按行号 switch 分派。
        assertTrue(f.blocks.any { it.terminator is lang.low.LowSwitch })
        val main = low.functions.single { it.name == "main" }
        // name 与 string 的比较走 rt_cstr_eq_str；name 列来自字符串全局。
        val calls = main.blocks.flatMap { it.instructions }
            .filterIsInstance<LowCall>()
            .map { (it.callee as? LowFuncRef)?.name }
        assertTrue("rt_cstr_eq_str" in calls)
        assertTrue(low.globals.isNotEmpty())
    }

    @Test
    fun boxedVariantLowersToRuntimeRecord() {
        val core = Compiler().lowerToCore(
            """
            variant Opt { none, some(i32) }

            fun unwrap(x: Opt) -> i32 {
                return match x {
                    none => 0
                    some(v) => v
                }
            }

            act main -> i32 {
                print(unwrap(some(7)))
                print(unwrap(none))
                return 0
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val calls = main.blocks.flatMap { it.instructions }
            .filterIsInstance<LowCall>()
            .map { (it.callee as? LowFuncRef)?.name }
        // 带载荷构造走 rt record + 槽写入；无载荷 boxed 同样是 rt 对象。
        assertTrue("rt_new_record" in calls)
        assertTrue(calls.count { it == "rt_set_i32_field" } >= 3)

        // match 的 tag 读取在槽 0。
        val unwrap = low.functions.single { it.name == "unwrap" }
        val unwrapCalls = unwrap.blocks.flatMap { it.instructions }
            .filterIsInstance<LowCall>()
            .map { (it.callee as? LowFuncRef)?.name }
        assertTrue("rt_i32_field" in unwrapCalls)

        // 构造的 variant 对象由帧释放。
        assertTrue(
            main.blocks.flatMap { it.instructions }.any { it is lang.low.LowRelease },
            "boxed variant 构造结果应进入所有权管理",
        )
    }
}
