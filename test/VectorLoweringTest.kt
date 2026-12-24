package lumos

import lumos.ast.low.*
import lumos.low.LowToLlvm
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 向量 LLVM 翻译回归:Low 向量指令此前没有 CoreToLow 产生点与测试覆盖,
 * 存在多处潜伏错误(索引/mask 当裸 long 传给 LLVMValueRef、fshl 向量
 * intrinsic 名与宽度、浮点向量比较按结果 i1 类型选整数谓词、splat 把
 * 运行期值传给 LLVMConstVector)。这里直接构造 Low 模块并校验生成的 IR。
 */
class VectorLoweringTest {
    private val i32x4 = LowType.Vector(LowI32, 4)
    private val f32x4 = LowType.Vector(LowF32, 4)
    private val i1x4 = LowType.Vector(LowI1, 4)

    private fun temp(id: Int, t: LowType) = LowTemp(id, t)

    @Test
    fun vectorInstructionsEmitValidLlvm() {
        val v = LowParamRef(0, i32x4)
        val f = LowParamRef(1, f32x4)
        val s = LowParamRef(2, LowI32)
        val insts = listOf(
            LowVectorSplat(temp(0, i32x4), s, i32x4),
            LowVectorBin(temp(1, i32x4), LowBinOp.Add, v, temp(0, i32x4), i32x4),
            LowVectorInsert(temp(2, i32x4), temp(1, i32x4), s, 2),
            LowVectorExtract(temp(3, LowI32), temp(2, i32x4), 1),
            LowVectorShuffle(temp(4, i32x4), temp(1, i32x4), temp(2, i32x4), listOf(0, 1, 2, 3), i32x4),
            LowVectorExtract(temp(5, LowI32), temp(4, i32x4), 0),
            LowVectorBin(temp(6, i32x4), LowBinOp.FShl, temp(1, i32x4), temp(0, i32x4), i32x4),
            LowVectorExtract(temp(7, LowI32), temp(6, i32x4), 0),
            LowVectorCmp(temp(8, i1x4), LowCmpPred.Slt, f, f, i1x4),
            LowVectorSelect(temp(9, f32x4), temp(8, i1x4), f, f, f32x4),
            LowVectorCast(temp(10, i32x4), temp(9, f32x4), f32x4, i32x4, LowCastKind.BitCast),
            LowVectorExtract(temp(11, LowI32), temp(10, i32x4), 0),
            LowVectorReduce(temp(12, LowI32), temp(1, i32x4), LowVectorReduceKind.Add),
            LowBin(temp(13, LowI32), LowBinOp.Add, temp(3, LowI32), temp(5, LowI32)),
            LowBin(temp(14, LowI32), LowBinOp.Add, temp(13, LowI32), temp(7, LowI32)),
            LowBin(temp(15, LowI32), LowBinOp.Add, temp(14, LowI32), temp(11, LowI32)),
            LowBin(temp(16, LowI32), LowBinOp.Add, temp(15, LowI32), temp(12, LowI32)),
        )
        val fn = LowFunction(
            name = "vecOps",
            params = listOf(
                LowParam("v", i32x4, Ownership.Owned),
                LowParam("f", f32x4, Ownership.Owned),
                LowParam("s", LowI32, Ownership.Owned),
            ),
            ret = LowI32,
            frameId = null,
            blocks = listOf(LowBlock("vecOps.entry.0", emptyList(), insts, LowReturn(temp(16, LowI32)))),
            isClosureBody = false,
        )
        val ir = LowToLlvm(LowModule(emptyList(), listOf(fn))).emit()
        assertTrue("insertelement <4 x i32>" in ir, "insertElement 应生成合法索引常量:$ir")
        assertTrue("extractelement <4 x i32>" in ir, "extractElement 应生成合法索引常量:$ir")
        assertTrue("shufflevector <4 x i32>" in ir, "shuffleVector 应生成合法 mask 常量:$ir")
        assertTrue("llvm.fshl.v4i32" in ir, "向量 fshl intrinsic 名应为 llvm.fshl.v4i32:$ir")
        assertTrue("fcmp olt <4 x float>" in ir, "浮点向量比较应走 fcmp:$ir")
        assertTrue("select <4 x i1>" in ir, "向量 select 应保留 i1 掩码:$ir")
    }
}
