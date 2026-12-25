package lumos

import lumos.ast.low.*
import lumos.core.lowering.CoreToLow
import lumos.entry.Compiler
import lumos.low.LowCheck
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * P1（docs/ownership.md §9）：LowCheck 的所有权配对与支配检查。
 *
 * 正向：真实程序下降出的 Low IR 全部通过（COW / var 写回 / match / lambda /
 * Result / identity 等所有权路径都 emit 在 IR 里）。
 * 负向：注入漏释放、双重释放、借用释放与定义不支配均被 LowCheck 捕获。
 */
class LowOwnershipCheckTest {
    private fun lower(src: String): LowModule = CoreToLow().lower(Compiler().lowerToCore(src))

    private fun moduleWithout(low: LowModule, target: Triple<Int, Int, Int>, drop: (LowInst) -> List<LowInst>) =
        low.copy(
            functions = low.functions.mapIndexed { fi, fn ->
                if (fi != target.first) fn else fn.copy(
                    blocks = fn.blocks.mapIndexed { bi, b ->
                        if (bi != target.second) b else b.copy(
                            instructions = b.instructions.flatMapIndexed { ii, inst ->
                                if (ii != target.third) listOf(inst) else drop(inst)
                            },
                        )
                    },
                )
            },
        )

    @Test
    fun realProgramsPassPairing() {
        val files = listOf(
            "examples/no-manifest/basics/rich.lm",
            "examples/no-manifest/types/mut.lm",
            "examples/no-manifest/misc/patterns.lm",
            "examples/no-manifest/errors/errors.lm",
        )
        for (f in files) {
            LowCheck(lower(java.io.File(f).readText())).check()
        }
    }

    @Test
    fun droppedReleaseIsCaught() {
        val low = lower(java.io.File("examples/no-manifest/basics/rich.lm").readText())
        val sites = low.functions.flatMapIndexed { fi, fn ->
            fn.blocks.flatMapIndexed { bi, b ->
                b.instructions.mapIndexedNotNull { ii, inst ->
                    if (inst is LowRelease) Triple(fi, bi, ii) else null
                }
            }
        }
        check(sites.isNotEmpty()) { "rich.lm 应含 release" }
        val caught = sites.any { site ->
            val mutated = moduleWithout(low, site) { emptyList() }
            runCatching { LowCheck(mutated).check() }
                .exceptionOrNull()?.message?.contains("未释放的引用") == true
        }
        assertTrue(caught, "任意一处漏 release 都应被配对检查捕获")
    }

    @Test
    fun doubleReleaseIsCaught() {
        val low = lower(java.io.File("examples/no-manifest/basics/rich.lm").readText())
        val site = low.functions.flatMapIndexed { fi, fn ->
            fn.blocks.flatMapIndexed { bi, b ->
                b.instructions.mapIndexedNotNull { ii, inst ->
                    if (inst is LowRelease) Triple(fi, bi, ii) else null
                }
            }
        }.first()
        val mutated = moduleWithout(low, site) { listOf(it, it) }
        val err = assertFailsWith<IllegalStateException> { LowCheck(mutated).check() }
        assertTrue(err.message.orEmpty().contains("释放两次"), "重复 release 应被捕获：${err.message}")
    }

    @Test
    fun releaseOfBorrowIsCaught() {
        val low = lower(java.io.File("examples/no-manifest/basics/rich.lm").readText())
        // 找一个二元运算结果（纯借用值），在其后注入 release。
        val fnIdx = low.functions.indexOfFirst { f ->
            f.blocks.any { b -> b.instructions.any { it is LowBin } }
        }
        check(fnIdx >= 0) { "rich.lm 应含二元运算" }
        val injected = low.copy(
            functions = low.functions.mapIndexed { fi, fn ->
                if (fi != fnIdx) fn else fn.copy(
                    blocks = fn.blocks.map { b ->
                        val idx = b.instructions.indexOfFirst { it is LowBin }
                        if (idx < 0) b else {
                            val bin = b.instructions[idx] as LowBin
                            val rel = LowRelease(bin.result, bin.result.type)
                            b.copy(instructions = b.instructions.toMutableList().apply { add(idx + 1, rel) })
                        }
                    },
                )
            },
        )
        val err = assertFailsWith<IllegalStateException> { LowCheck(injected).check() }
        assertTrue(
            err.message.orEmpty().contains("没有对应的引用产出"),
            "借用释放应被捕获：${err.message}",
        )
    }

    @Test
    fun useBeforeDefIsCaught() {
        // 菱形 CFG：%v 定义在 then 分支，merge 处使用（定义不支配使用点）。
        val cond = LowTemp(1, LowI1)
        val v = LowTemp(2, LowI32)
        val u = LowTemp(3, LowI32)
        val entry = LowBlock(
            "entry", emptyList(),
            listOf(LowCmp(cond, LowCmpPred.Eq, LowConstInt(1L, LowI32), LowConstInt(1L, LowI32))),
            LowCondBr(cond, "then", emptyList(), "else", emptyList()),
        )
        val then = LowBlock(
            "then", emptyList(),
            listOf(LowBin(v, LowBinOp.Add, LowConstInt(1L, LowI32), LowConstInt(2L, LowI32))),
            LowBr("merge", emptyList()),
        )
        val elseB = LowBlock("else", emptyList(), emptyList(), LowBr("merge", emptyList()))
        val merge = LowBlock(
            "merge", emptyList(),
            listOf(LowBin(u, LowBinOp.Add, v, LowConstInt(10L, LowI32))),
            LowReturn(u),
        )
        val fn = LowFunction(
            "dominance.f", emptyList(), LowI32, null,
            listOf(entry, then, elseB, merge), isClosureBody = false,
        )
        val err = assertFailsWith<IllegalStateException> { LowCheck(LowModule(emptyList(), listOf(fn))).check() }
        assertTrue(err.message.orEmpty().contains("不支配使用点"), "支配违规应被捕获：${err.message}")
    }
}
