package lumos

import lumos.entry.Compiler
import lumos.ast.low.*
import lumos.core.lowering.CoreToLow
import lumos.low.LowCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * P2 所有权下降（基线）：绑定 retain、move 转移、块结束 / 退出路径释放、
 * 赋值覆盖先释放旧值、owned 临时实参调用后释放。
 */
class LowOwnershipTest {
    private fun lower(src: String): List<LowFunction> {
        val low = CoreToLow().lower(Compiler().lowerToCore(src))
        LowCheck(low).check()
        return low.functions
    }

    private fun retains(f: LowFunction) = f.blocks.flatMap { it.instructions }.filterIsInstance<LowRetain>()
    private fun releases(f: LowFunction) = f.blocks.flatMap { it.instructions }.filterIsInstance<LowRelease>()

    @Test
    fun borrowCopyRetainsAndBothFramesRelease() {
        val f = lower(
            """
            fun f() -> i32 {
                val a = "xx"
                val c = a
                val d = len(a) + len(c)
                return d
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        ).single { it.name == "f" }

        // c = a 是值语义拷贝：retain 一次。
        assertEquals(1, retains(f).size)
        // 两个 owned 绑定各有一条帧释放路径（load 槽 + release；move 后槽为 null，release 安全）。
        assertTrue(releases(f).size >= 2)
    }

    @Test
    fun moveTransferSkipsRetain() {
        val f = lower(
            """
            fun f() -> i32 {
                val a = "xx"
                val b = a
                return len(b)
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        ).single { it.name == "f" }

        // b = a 是末次使用 move：不产生 retain。
        assertEquals(0, retains(f).size)
        assertTrue(releases(f).isNotEmpty())
    }

    @Test
    fun earlyReturnReleasesOnBothPaths() {
        val f = lower(
            """
            fun f(c: bool) -> i32 {
                val s = "x"
                if c { return 1 }
                return len(s)
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        ).single { it.name == "f" }

        // return 分支与正常路径各释放一次。
        val returnBlocks = f.blocks.filter { it.terminator is LowReturn }
        assertEquals(2, returnBlocks.size)
        returnBlocks.forEach { b ->
            assertTrue(
                b.instructions.any { it is LowRelease },
                "返回块 ${b.label} 应包含释放",
            )
        }
    }

    @Test
    fun assignReleasesOldValueBeforeStore() {
        val f = lower(
            """
            fun f() -> i32 {
                var s = "a"
                s = "b"
                return len(s)
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        ).single { it.name == "f" }

        val insts = f.blocks.flatMap { it.instructions }
        val releaseIdx = insts.indexOfFirst { it is LowRelease }
        // 新值构造 -> 释放旧值 -> store 新值。
        assertTrue(releaseIdx > 0, "赋值应先释放旧值")
        assertTrue(insts.drop(releaseIdx).any { it is LowStore })
    }

    @Test
    fun ownedTempArgumentIsReleasedAfterCall() {
        // 动态字符串(+ 拼接堆分配):静态 Obj 的 release 已编译期消除,
        // owned 生命周期规则用动态值验证。
        val main = lower(
            """
            act main -> i32 {
                print("a" + "b")
                return 0
            }
            """.trimIndent(),
        ).single { it.name == "main" }

        val insts = main.blocks.single().instructions
        val callIdx = insts.indexOfFirst { it is LowCall }
        val releaseIdx = insts.indexOfFirst { it is LowRelease }
        assertTrue(callIdx in 0 until releaseIdx, "owned 临时实参在调用后释放")
    }

    @Test
    fun resultPayloadFromBorrowRetainsOrMoves() {
        val f = lower(
            """
            fun f(p: string) -> i32 {
                val r: Result[i32, string] = Result.err(p)
                val y = r or -1
                return y
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        ).single { it.name == "f" }

        // p 是借用（参数不能 move）：构造 err 载荷时 retain 一份；
        // Result 绑定接管按值拷贝语义另 retain 有效载荷。
        assertTrue(retains(f).size >= 1)
    }

    @Test
    fun structConstructionLowersToRuntimeRecord() {
        val f = lower(
            """
            struct Box {n: i32}
            fun get(n: i32) -> i32 {
                val b = Box#{ n: n }
                return b.n
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        ).single { it.name == "get" }

        val insts = f.blocks.flatMap { it.instructions }
        // P1a 栈化:本地构造(构造→读→死亡)不进 rt 世界——无 new_record、
        // 无 release(rc 账目结构性消除);字段访问是编译期 offset 的 GEP。
        val calls = insts.filterIsInstance<LowCall>().map { (it.callee as LowFuncRef).name }
        assertTrue("rt_new_record" !in calls)
        assertTrue("rt_field_slot" !in calls)
        assertTrue(insts.filterIsInstance<LowGep>().any { it.byteIndexed })
        assertTrue(insts.filterIsInstance<LowRelease>().isEmpty())
    }

    @Test
    fun mutationPointCowsAndWritesBack() {
        // 使用动态下标参数 i（已知常量下标 0 在 array(2) 别名上已被 BoundsProve 消掉 rt_array_slot）。
        val f = lower(
            """
            fun f(i: i32) -> i32 {
                val a = array(2)
                var b = a
                b[i] = 1
                return b[i] + a[i]
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        ).single { it.name == "f" }

        val insts = f.blocks.flatMap { it.instructions }
        // b = a 值语义拷贝（retain），变异点 COW 并写回绑定槽。
        assertEquals(1, retains(f).size)
        val cow = insts.filterIsInstance<LowCow>().single()
        assertTrue(insts.indexOf(cow) < insts.indexOfFirst { it is LowCall && (it.callee as? LowFuncRef)?.name == "rt_array_slot" })
        assertTrue(
            "rt_array_slot" in insts.filterIsInstance<LowCall>().map { (it.callee as LowFuncRef).name })
    }

    @Test
    fun resultOrChainReleasesPayload() {
        val f = lower(
            """
            fun g() -> i32 or string { fail "e" }
            fun f() -> i32 {
                val x = g() or -1
                return x
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        ).single { it.name == "f" }

        // or 的两个 Result 绑定（调用结果与 scrutinee）按 tag 分支释放有效载荷。
        val releaseBlocks = f.blocks.filter { b -> b.instructions.any { it is LowRelease } }
        assertTrue(releaseBlocks.isNotEmpty(), "应有按分支释放载荷的块")
        assertTrue(releases(f).isNotEmpty())
    }

    @Test
    fun skipAnalysisSkipsCow() {
        val f = lower(
            """
            fun f() -> i32 {
                var a = array(2)
                a[0] = 1
                return a[0]
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        ).single { it.name == "f" }

        // a 唯一引用：唯一性分析的 skip 命中，变异点不产生 COW。
        assertTrue(f.blocks.flatMap { it.instructions }.none { it is LowCow })
    }

    @Test
    fun failableVarParamClonesAtEntryAndCommitsOnSuccess() {
        val f = lower(
            """
            fun setv(n: i32, inout a: [i32]) -> i32 or i32 {
                a[0] = n
                if n < 0 { fail 1 }
                return n
            }
            act main -> i32 {
                var xs = array(2)
                val r1 = setv(5, xs) or -1
                print(xs[0])
                return 0
            }
            """.trimIndent(),
        ).single { it.name == "setv" }

        val insts = f.blocks.flatMap { it.instructions }
        // 可失败函数的 var 对象参数：入口克隆（变异独立于调用方）。
        assertTrue(insts.filterIsInstance<LowClone>().isNotEmpty())
        val returns = f.blocks.filter { it.terminator is LowReturn }

        // 成功路径的提交模式：load 本地 -> load 调用方槽 -> release 旧值 -> store 写回。
        val committed = returns.single { b ->
            val rel = b.instructions.indexOfFirst { it is LowRelease }
            rel >= 2 && b.instructions[rel - 1] is LowLoad && b.instructions[rel - 2] is LowLoad && b.instructions.drop(
                rel + 1
            ).any { it is LowStore }
        }
        assertTrue(committed.terminator is LowReturn)

        // 失败路径：release（归还克隆）后没有对调用方槽的写回（随后的 store 是 Result 构造）。
        val rolledBack = returns.single { b -> b !== committed }
        val rel = rolledBack.instructions.indexOfFirst { it is LowRelease }
        assertTrue(rel >= 0, "失败路径应归还克隆")
        assertTrue(rolledBack.instructions.getOrNull(rel - 2) !is LowLoad)
    }

    @Test
    fun inoutCallPassesSlotAddress() {
        val main = lower(
            """
            fun setv(n: i32, inout a: [i32]) -> i32 {
                a[0] = n
                return n
            }
            act main -> i32 {
                var xs = array(2)
                setv(5, xs)
                return xs[0]
            }
            """.trimIndent(),
        ).single { it.name == "main" }

        // F3-D:调用点实参 array(2) + 被调 a[0](0 < 2 可证)——分派到
        // 边界可信版本 setv$trusted(同一调用点的 inout 语义不变)。
        val call = main.blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
            .single { ((it.callee as? LowFuncRef)?.name ?: "").startsWith("setv") }
        // inout 实参是绑定槽地址（alloca 结果），不是 load 出的数组指针。
        val arrArg = call.args[1]
        val slotTemps = main.blocks.flatMap { it.instructions }.filterIsInstance<LowAlloca>().map { it.result }
        assertTrue(slotTemps.contains(arrArg), "var 实参应传槽地址")
    }
}
