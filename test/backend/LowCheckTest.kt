package lumos

import lumos.ast.low.*
import lumos.shared.num.IeeeFormat
import lumos.shared.num.IeeeValue
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** LowCheck：非法 Low 模块必须被验证器拒绝。 */
class LowCheckTest {
    private fun fn(ret: LowType?, vararg blocks: LowBlock) = LowFunction(
        name = "f",
        params = emptyList(),
        ret = ret,
        frameId = null,
        blocks = blocks.toList(),
        isClosureBody = false,
    )

    private fun block(label: String, insts: List<LowInst> = emptyList(), term: LowTerminator) =
        LowBlock(label, emptyList(), insts, term)

    private fun ret() = LowReturn(null)

    @Test
    fun undefinedTempUseIsRejected() {
        val ghost = LowTemp(999, LowI32)
        val insts = listOf(
            LowBin(LowTemp(0, LowI32), LowBinOp.Add, LowConstInt(1L, LowI32), ghost),
        )
        val module = LowModule(emptyList(), listOf(fn(null, block("f.entry.0", insts, ret()))))
        val err = assertFailsWith<IllegalStateException> { lumos.low.LowCheck(module).check() }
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
        val err = assertFailsWith<IllegalStateException> { lumos.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("定义多次"))
    }

    @Test
    fun mismatchedBinOperandTypesAreRejected() {
        val insts = listOf(
            LowBin(LowTemp(0, LowI32), LowBinOp.Add, LowConstInt(1L, LowI32), LowConstInt(2L, LowI64)),
        )
        val module = LowModule(emptyList(), listOf(fn(null, block("f.entry.0", insts, ret()))))
        val err = assertFailsWith<IllegalStateException> { lumos.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("两侧类型不一致"))
    }

    @Test
    fun branchToUnknownLabelIsRejected() {
        val module = LowModule(
            emptyList(),
            listOf(fn(null, block("f.entry.0", term = LowBr("f.nowhere.1", emptyList())))),
        )
        val err = assertFailsWith<IllegalStateException> { lumos.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("不存在的块"))
    }

    @Test
    fun returnTypeMismatchIsRejected() {
        val module = LowModule(
            emptyList(),
            listOf(
                fn(LowI32, block("f.entry.0", term = LowReturn(LowConstFloat(IeeeValue.fromInteger(IeeeFormat.F64, BigInteger.ONE), LowF64)))),
            ),
        )
        val err = assertFailsWith<IllegalStateException> { lumos.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("返回值"))
    }

    @Test
    fun nonBoolCondBrIsRejected() {
        val module = LowModule(
            emptyList(),
            listOf(
                fn(
                    null,
                    block(
                        "f.entry.0",
                        term = LowCondBr(LowConstInt(3L, LowI32), "f.a.1", emptyList(), "f.b.2", emptyList())
                    ),
                    block("f.a.1", term = ret()),
                    block("f.b.2", term = ret()),
                ),
            ),
        )
        val err = assertFailsWith<IllegalStateException> { lumos.low.LowCheck(module).check() }
        assertTrue(err.message.orEmpty().contains("条件必须是 i1"))
    }

    @Test
    fun loadFromNonPointerIsRejected() {
        val insts = listOf(
            LowLoad(LowTemp(0, LowI32), LowConstInt(7L, LowI32), LowI32),
        )
        val module = LowModule(emptyList(), listOf(fn(null, block("f.entry.0", insts, ret()))))
        val err = assertFailsWith<IllegalStateException> { lumos.low.LowCheck(module).check() }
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
        lumos.low.LowCheck(module).check()
    }

    // 不透明指针(pointee 为 null)的兼容穿得过一层指针:泛型对象域擦除后,形参 [AnyObj]
    // (Ptr(Ptr(null)))与调用点的 [Pair(Ptr(Ptr(Struct)]))同布局;但不是标量数组
    // ([i32] 是 Ptr(Int))。顶层规则不变(与任何类型兼容)。
    @Test
    fun nestedOpaquePointerAcceptsObjectPointersOnly() {
        /** 一个 [slot] 类型的槽里存入一个 [value] 类型的值(值从同类型的槽读出)。 */
        fun store(slot: LowType, value: LowType) {
            val slotAddr = LowTemp(0, LowType.Ptr(slot))
            val srcAddr = LowTemp(1, LowType.Ptr(value))
            val loaded = LowTemp(2, value)
            val insts = listOf(
                LowAlloca(slotAddr, slot, null),
                LowAlloca(srcAddr, value, null),
                LowLoad(loaded, srcAddr, value),
                LowStore(slotAddr, loaded),
            )
            val module = LowModule(emptyList(), listOf(fn(null, block("f.entry.0", insts, ret()))))
            lumos.low.LowCheck(module).check()
        }
        val struct = LowType.Struct("Pair", listOf(LowI32, LowI32))
        val erasedObjArray = LowType.Ptr(LowType.Ptr(null))
        store(erasedObjArray, LowType.Ptr(LowType.Ptr(struct)))
        store(erasedObjArray, erasedObjArray)
        // 顶层:不透明指针与任何类型兼容(字符串 / unit 不自带类型)。
        store(LowType.Ptr(null), LowI32)
        // 对象数组的槽不接受标量数组:布局不同。
        val err = assertFailsWith<IllegalStateException> { store(erasedObjArray, LowType.Ptr(LowI32)) }
        assertTrue(err.message.orEmpty().contains("store"))
    }
}
