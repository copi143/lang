package lumos

import lumos.ast.core.*
import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals

/** 验证 CoreLastUse 在样本上的 move 数量。 */
class CoreLastUseTest : LumosTest() {
    private data class Sample(val source: String, val moves: Int)

    private val samples = listOf(
        Sample(
            """
            act main -> i32 {
                val a = array(2)
                val b = a
                print(b[0])
                return 0
            }
            """.trimIndent(),
            1,
        ),
        Sample(
            """
            act main -> i32 {
                val a = array(2)
                print(a[0])
                return 0
            }
            """.trimIndent(),
            0,
        ),
        Sample(
            """
            act main -> i32 {
                var i = 0
                while (i < 2) {
                    val a = array(1)
                    val b = a
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
            // 循环内**每迭代临时**(a 在循环体内绑定、唯一使用即 b = a、
            // 其后无活性):不动点收敛后 move 成立——S4 的接管 retain 与
            // 临时死后 release 冗余对由此可消(两遍法的记录遍见
            // CoreOwnershipLastUse 循环处理器的注释)。
            1,
        ),
        Sample(
            """
            fun id(a: [i32]) -> [i32] {
                return a
            }
            act main -> i32 {
                val a = array(2)
                val b = id(a)
                print(b[0])
                return 0
            }
            """.trimIndent(),
            1,
        ),
        // 循环体"先改写、后读取"且循环后还要用:体内的读取不是末次使用(循环头活性
        // = after ∪ 体内活性,每轮入口并回 after;曾经漏并,被当成 move 清空槽)。
        Sample(
            """
            act main -> i32 {
                var v0 = "abcd"
                var c = 0
                while c < 2 {
                    v0 = ""
                    var v3 = v0
                    c = c + 1
                }
                print(len(v0))
                return 0
            }
            """.trimIndent(),
            // 唯一的 move 是循环后 len(v0) 这处真正的末次使用;体内 v3 = v0 不 move(误判时是 2)。
            1,
        ),
        Sample(
            """
            act main -> i32 {
                var v0 = "abcd"
                for i in 0..2 {
                    v0 = ""
                    var v3 = v0
                }
                print(len(v0))
                return 0
            }
            """.trimIndent(),
            1,
        ),
        // 循环前的使用点看得到循环头活性(零次迭代时循环后用的是原值,条件的首次求值
        // 读的也是原值):t = v0 不是末次使用。
        Sample(
            """
            fun isBig(x: i32) -> bool { return x > 5 }
            act main -> i32 {
                var v0 = "abcd"
                var t = v0
                var c = 0
                while isBig(c) {
                    v0 = ""
                    var v3 = v0
                    c = c + 1
                }
                print(len(v0))
                print(len(t))
                return 0
            }
            """.trimIndent(),
            // 两处 move 都是循环后的末次使用;循环前 t = v0 不 move(误判时是 4)。
            2,
        ),
        Sample(
            """
            act main -> i32 {
                var s = "xx"
                var t = s
                var k = 0
                while len(s) < 5 {
                    s = "abcdef"
                    k = k + 1
                }
                print(len(s))
                print(len(t))
                return 0
            }
            """.trimIndent(),
            // 同上:循环前 t = s 不 move(误判时是 3)。
            2,
        ),
        // 对照:循环后不再用 v0,体内读取之后 v0 即死——体内的 move 照常成立(S4 不受影响)。
        Sample(
            """
            act main -> i32 {
                var v0 = "abcd"
                var c = 0
                while c < 2 {
                    v0 = ""
                    var v3 = v0
                    c = c + 1
                }
                return 0
            }
            """.trimIndent(),
            1,
        ),
    )

    // 循环体"先改写、后读取"的 var 在循环后还要用:体内读取被误判末次使用时,槽被
    // 清空——len/传参即 rt: null obj,print 静默打出空(def fuzz 种子 1875)。
    @Test
    fun loopWriteThenReadStaysLiveAfterLoop() {
        this run """
        act main -> i32 {
            var v0 = "abcd"
            var c = 0
            while c < 2 {
                v0 = ""
                var v3 = v0
                c = c + 1
            }
            print(len(v0))
            var w = "abcd"
            for i in 0..2 {
                w = ""
                var v4 = w
            }
            print(len(w))
            return 0
        }
        """ expect "0\n0\n"
    }

    // 循环前的使用点必须看得到循环头活性:零次迭代时循环后用的是原值。
    @Test
    fun useBeforeLoopStaysLiveOnZeroIterationPath() {
        this run """
        fun isBig(x: i32) -> bool { return x > 5 }
        act main -> i32 {
            var v0 = "abcd"
            var t = v0
            var c = 0
            while isBig(c) {
                v0 = ""
                var v3 = v0
                c = c + 1
            }
            print(v0)
            print(t)
            return 0
        }
        """ expect "abcd\nabcd\n"
    }

    // 只在条件里读、循环体开头改写:条件的首次求值读的是循环前的原值。
    @Test
    fun conditionReadKeepsValueLiveBeforeLoop() {
        this run """
        act main -> i32 {
            var s = "xx"
            var t = s
            var k = 0
            while len(s) < 5 {
                s = "abcdef"
                k = k + 1
            }
            print(len(s))
            print(len(t))
            return 0
        }
        """ expect "6\n2\n"
    }

    @Test
    fun erasedMarkArgumentDoesNotShiftRuntimeArgumentAnalysis() = this run """
    mark Read
    fun id[T](r: T, xs: [i32]) -> [i32] { return xs }
    act main -> i32 {
        var xs = array(1)
        xs[0] = 1
        var ys = id(Read, xs)
        ys[0] = 9
        print(xs[0])
        print(ys[0])
        return 0
    }
    """ expect "1\n9\n"

    @Test
    fun explicitMarkArgumentDoesNotShiftRuntimeArgumentAnalysis() = this run """
    mark Read
    fun id(r: Read, xs: [i32]) -> [i32] { return xs }
    act main -> i32 {
        var xs = array(1)
        xs[0] = 1
        var ys = id(Read, xs)
        ys[0] = 9
        print(xs[0])
        print(ys[0])
        return 0
    }
    """ expect "1\n9\n"

    @Test
    fun coreMoveCountsMatchExpected() {
        for (sample in samples) {
            assertEquals(
                sample.moves,
                coreMoveCount(Compiler().lowerToCore(sample.source)),
                "move count mismatch for:\n${sample.source}"
            )
        }
    }

    private fun coreMoveCount(program: CoreProgram): Int =
        program.functions.filter { it.name !in lumos.builtin.BuiltinPrelude.coreNames }.sumOf { countBlock(it.body) }

    private fun countBlock(block: CoreBlock): Int = block.stmts.sumOf(::countStmt)

    private fun countStmt(stmt: CoreStmt): Int = when (stmt) {
        is CoreBindStmt -> countExpr(stmt.value)
        is CoreAssignStmt -> countLValue(stmt.target) + countExpr(stmt.value)
        is CoreWhileStmt ->
            countExpr(stmt.cond) + countBlock(stmt.body) + (stmt.step?.let(::countBlock) ?: 0)
        is CoreForStmt -> countExpr(stmt.start) + (stmt.end?.let(::countExpr) ?: 0) + countBlock(stmt.body)
        is CoreExitStmt -> stmt.value?.let(::countExpr) ?: 0
        is CoreBreakStmt -> 0
        is CoreContinueStmt -> 0
        is CoreExprStmt -> countExpr(stmt.expr)
        is CoreScopeStmt -> countBlock(stmt.block)
        is CoreMultiBranch -> stmt.branches.sumOf {
            countExpr(it.cond) + countBlock(it.block)
        } + (stmt.elseBlock?.let(::countBlock) ?: 0)
    }

    private fun countLValue(lvalue: CoreLValue): Int = when (lvalue) {
        is CoreNameLValue -> 0
        is CoreFieldLValue -> countLValue(lvalue.receiver)
        is CoreIndexLValue -> countLValue(lvalue.receiver) + countExpr(lvalue.index)
        is CoreDerefLValue -> countExpr(lvalue.expr)
    }

    private fun countExpr(expr: CoreExpr): Int = when (expr) {
        is CoreNameExpr -> if (expr.move && !expr.name.startsWith("__anf$")) 1 else 0
        is CoreIntLit, is CoreFloatLit, is CoreStringLit, is CoreCharLit, is CoreBoolLit, is CoreTriboolLit, is CoreZeroExpr, is CoreFnAddrExpr, is CoreTrapExpr -> 0
        is CoreTagExpr -> countExpr(expr.value)
        is CorePayloadExpr -> countExpr(expr.value)
        is CoreMutNewExpr -> countExpr(expr.value)
        is CoreMapLit -> expr.entries.sumOf { countExpr(it.first) + countExpr(it.second) }

        is CoreBinaryExpr -> countExpr(expr.left) + countExpr(expr.right)
        is CoreUnaryMinus -> countExpr(expr.inner)
        is CoreCastExpr -> countExpr(expr.inner)
        is CoreFieldExpr -> countExpr(expr.receiver)
        is CoreIndexExpr -> countExpr(expr.receiver) + countExpr(expr.index)
        is CoreDerefExpr -> countExpr(expr.receiver)
        is CoreCallExpr -> countExpr(expr.callee) + expr.args.sumOf(::countExpr)
        is CoreDispatchCall -> expr.args.sumOf { countExpr(it) }
        is CoreNewExpr -> expr.fields.sumOf { countExpr(it.second) }
        is CoreArrayLit -> expr.elements.sumOf(::countExpr)
        is CoreMatchExpr -> countExpr(expr.scrutinee) + expr.arms.sumOf { countExpr(it.result) }
        is CoreCatchExpr -> countExpr(expr.left) + countExpr(expr.right)
        is CoreIfExpr -> countExpr(expr.cond) + countBlock(expr.thenBlock) + (expr.elseBlock?.let(::countBlock) ?: 0)
        is CoreBlockExpr -> countBlock(expr.block)
        is CoreFailExpr -> expr.value?.let(::countExpr) ?: 0
        is CoreLambdaExpr -> countBlock(expr.body) + (expr.tailExpr?.let(::countExpr) ?: 0)
        is CoreResultExpr -> expr.args.sumOf(::countExpr)
    }
}
