package lang

import lang.low.CoreToLow
import lang.low.LowCheck
import lang.low.LowFunction
import lang.low.LowRelease
import lang.low.LowRetain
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
        val returnBlocks = f.blocks.filter { it.terminator is lang.low.LowReturn }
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
        assertTrue(insts.drop(releaseIdx).any { it is lang.low.LowStore })
    }

    @Test
    fun ownedTempArgumentIsReleasedAfterCall() {
        val main = lower(
            """
            act main -> i32 {
                print("hi")
                return 0
            }
            """.trimIndent(),
        ).single { it.name == "main" }

        val insts = main.blocks.single().instructions
        val callIdx = insts.indexOfFirst { it is lang.low.LowCall }
        val releaseIdx = insts.indexOfFirst { it is LowRelease }
        assertTrue(callIdx in 0 until releaseIdx, "owned 临时实参在调用后释放")
    }

    @Test
    fun resultPayloadFromBorrowRetainsOrMoves() {
        val f = lower(
            """
            fun f(p: string) -> i32 {
                val r: Result<i32, string> = Result::err(p)
                val y = r or -1
                return y
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        ).single { it.name == "f" }

        // p 是借用（参数不能 move）：构造 err 载荷时 retain 一份。
        assertEquals(1, retains(f).size)
    }
}
