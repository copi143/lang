package lang

import lang.core.CoreAssignStmt
import lang.core.CoreBinaryExpr
import lang.core.CoreBindStmt
import lang.core.CoreBlock
import lang.core.CoreBlockExpr
import lang.core.CoreCallExpr
import lang.core.CoreCastExpr
import lang.core.CoreCatchExpr
import lang.core.CoreDerefLValue
import lang.core.CoreExpr
import lang.core.CoreExprStmt
import lang.core.CoreFailExpr
import lang.core.CoreFieldExpr
import lang.core.CoreFieldLValue
import lang.core.CoreForStmt
import lang.core.CoreIfExpr
import lang.core.CoreIfStmt
import lang.core.CoreIndexExpr
import lang.core.CoreIndexLValue
import lang.core.CoreLambdaExpr
import lang.core.CoreLeaveStmt
import lang.core.CoreLValue
import lang.core.CoreMatchExpr
import lang.core.CoreNameExpr
import lang.core.CoreNameLValue
import lang.core.CoreNewExpr
import lang.core.CoreResultExpr
import lang.core.CoreReturnStmt
import lang.core.CoreStmt
import lang.core.CoreUnaryMinus
import lang.core.CoreWhileStmt
import kotlin.test.Test
import kotlin.test.assertEquals

/** 验证 CoreLastUse 在样本上的 move 数量。 */
class CoreLastUseTest {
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
            0,
        ),
        Sample(
            """
            fun id(a: []i32) -> []i32 {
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
    )

    @Test
    fun coreMoveCountsMatchExpected() {
        for (sample in samples) {
            assertEquals(sample.moves, coreMoveCount(Compiler().lowerToCore(sample.source)), "move count mismatch for:\n${sample.source}")
        }
    }

    private fun coreMoveCount(program: lang.core.CoreProgram): Int =
        program.functions.sumOf { countBlock(it.body) }

    private fun countBlock(block: CoreBlock): Int =
        block.stmts.sumOf(::countStmt)

    private fun countStmt(stmt: CoreStmt): Int = when (stmt) {
        is CoreBindStmt -> countExpr(stmt.value)
        is CoreAssignStmt -> countLValue(stmt.target) + countExpr(stmt.value)
        is CoreIfStmt -> countExpr(stmt.cond) + countBlock(stmt.thenBlock) + (stmt.elseBlock?.let(::countBlock) ?: 0)
        is CoreWhileStmt -> countExpr(stmt.cond) + countBlock(stmt.body)
        is CoreForStmt -> countExpr(stmt.start) + (stmt.end?.let(::countExpr) ?: 0) + countBlock(stmt.body)
        is CoreReturnStmt -> stmt.value?.let(::countExpr) ?: 0
        is CoreLeaveStmt -> stmt.value?.let(::countExpr) ?: 0
        is lang.core.CoreBreakStmt -> 0
        is CoreExprStmt -> countExpr(stmt.expr)
        is lang.core.CoreScopeStmt -> countBlock(stmt.block)
        is lang.core.CoreMultiBranch -> stmt.branches.sumOf { countExpr(it.cond) + countBlock(it.block) } +
            (stmt.elseBlock?.let(::countBlock) ?: 0)
    }

    private fun countLValue(lvalue: CoreLValue): Int = when (lvalue) {
        is CoreNameLValue -> 0
        is CoreFieldLValue -> countLValue(lvalue.receiver)
        is CoreIndexLValue -> countLValue(lvalue.receiver) + countExpr(lvalue.index)
        is CoreDerefLValue -> countExpr(lvalue.expr)
    }

    private fun countExpr(expr: CoreExpr): Int = when (expr) {
        is CoreNameExpr -> if (expr.move && !expr.name.startsWith("__anf\$")) 1 else 0
        is lang.core.CoreIntLit, is lang.core.CoreFloatLit, is lang.core.CoreStringLit,
        is lang.core.CoreCharLit, is lang.core.CoreBoolLit, is lang.core.CoreZeroExpr -> 0
        is lang.core.CoreTagExpr -> countExpr(expr.value)
        is lang.core.CorePayloadExpr -> countExpr(expr.value)

        is CoreBinaryExpr -> countExpr(expr.left) + countExpr(expr.right)
        is CoreUnaryMinus -> countExpr(expr.inner)
        is CoreCastExpr -> countExpr(expr.inner)
        is CoreFieldExpr -> countExpr(expr.receiver)
        is CoreIndexExpr -> countExpr(expr.receiver) + countExpr(expr.index)
        is CoreCallExpr -> countExpr(expr.callee) + expr.args.sumOf(::countExpr)
        is CoreNewExpr -> expr.fields.sumOf { countExpr(it.second) }
        is CoreMatchExpr -> countExpr(expr.scrutinee) + expr.arms.sumOf { countExpr(it.result) }
        is CoreCatchExpr -> countExpr(expr.left) + countExpr(expr.right)
        is CoreIfExpr -> countExpr(expr.cond) + countBlock(expr.thenBlock) + (expr.elseBlock?.let(::countBlock) ?: 0)
        is CoreBlockExpr -> countBlock(expr.block)
        is CoreFailExpr -> expr.value?.let(::countExpr) ?: 0
        is CoreLambdaExpr -> countBlock(expr.body) + (expr.tailExpr?.let(::countExpr) ?: 0)
        is CoreResultExpr -> expr.args.sumOf(::countExpr)
    }
}
