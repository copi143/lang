package lang

import lang.low.LowBin
import lang.low.LowBinOp
import lang.low.LowBlock
import lang.low.LowBr
import lang.low.LowCondBr
import lang.low.LowConstFloat
import lang.low.LowConstInt
import lang.low.LowF64
import lang.low.LowFunction
import lang.low.LowI1
import lang.low.LowI32
import lang.low.LowI64
import lang.low.LowLoad
import lang.low.LowModule
import lang.low.LowReturn
import lang.low.LowTemp
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** LowCheck：非法 Low 模块必须被验证器拒绝。 */
class LowCheckTest {
    private fun fn(ret: lang.low.LowType?, vararg blocks: LowBlock) = LowFunction(
        name = "f",
        params = emptyList(),
        ret = ret,
        frameId = null,
        blocks = blocks.toList(),
        isClosureBody = false,
    )

    private fun block(label: String, insts: List<lang.low.LowInst> = emptyList(), term: lang.low.LowTerminator) =
        LowBlock(label, emptyList(), insts, term)

    private fun ret() = LowReturn(null)

    @Test
    fun undefinedTempUseIsRejected() {
        val ghost = LowTemp(999, LowI32)
        val insts = listOf(
            LowBin(LowTemp(0, LowI32), LowBinOp.Add, LowConstInt(1L, LowI32), ghost),
        )
        val module = LowModule(emptyList(), listOf(fn(null, block("f.entry.0", insts, ret()))))
        val err = assertFailsWith<IllegalStateException> { lang.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("未定义的 temp"))
    }

    @Test
    fun duplicateTempDefIsRejected() {
        val t = LowTemp(0, LowI32)
        val insts = listOf(
            LowBin(t, LowBinOp.Add, LowConstInt(1L, LowI32), LowConstInt(2L, LowI32)),
            LowBin(t, LowBinOp.Sub, LowConstInt(1L, LowI32), LowConstInt(2L, LowI32)),
        )
        val module = LowModule(emptyList(), listOf(fn(null, block("f.entry.0", insts, ret()))))
        val err = assertFailsWith<IllegalStateException> { lang.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("定义多次"))
    }

    @Test
    fun mismatchedBinOperandTypesAreRejected() {
        val insts = listOf(
            LowBin(LowTemp(0, LowI32), LowBinOp.Add, LowConstInt(1L, LowI32), LowConstInt(2L, LowI64)),
        )
        val module = LowModule(emptyList(), listOf(fn(null, block("f.entry.0", insts, ret()))))
        val err = assertFailsWith<IllegalStateException> { lang.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("两侧类型不一致"))
    }

    @Test
    fun branchToUnknownLabelIsRejected() {
        val module = LowModule(
            emptyList(),
            listOf(fn(null, block("f.entry.0", term = LowBr("f.nowhere.1", emptyList())))),
        )
        val err = assertFailsWith<IllegalStateException> { lang.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("不存在的块"))
    }

    @Test
    fun returnTypeMismatchIsRejected() {
        val module = LowModule(
            emptyList(),
            listOf(
                fn(LowI32, block("f.entry.0", term = LowReturn(LowConstFloat(1.0, LowF64)))),
            ),
        )
        val err = assertFailsWith<IllegalStateException> { lang.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("返回值"))
    }

    @Test
    fun nonBoolCondBrIsRejected() {
        val module = LowModule(
            emptyList(),
            listOf(
                fn(
                    null,
                    block("f.entry.0", term = LowCondBr(LowConstInt(3L, LowI32), "f.a.1", emptyList(), "f.b.2", emptyList())),
                    block("f.a.1", term = ret()),
                    block("f.b.2", term = ret()),
                ),
            ),
        )
        val err = assertFailsWith<IllegalStateException> { lang.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("条件必须是 i1"))
    }

    @Test
    fun loadFromNonPointerIsRejected() {
        val insts = listOf(
            LowLoad(LowTemp(0, LowI32), LowConstInt(7L, LowI32), LowI32),
        )
        val module = LowModule(emptyList(), listOf(fn(null, block("f.entry.0", insts, ret()))))
        val err = assertFailsWith<IllegalStateException> { lang.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("指针"))
    }

    @Test
    fun wellFormedModulePasses() {
        val t0 = LowTemp(0, LowI32)
        val insts = listOf(
            LowBin(t0, LowBinOp.Add, LowConstInt(1L, LowI32), LowConstInt(2L, LowI32)),
        )
        val module = LowModule(
            emptyList(),
            listOf(fn(LowI32, block("f.entry.0", insts, LowReturn(t0)))),
        )
        lang.low.LowCheck(module).check()
    }
}
