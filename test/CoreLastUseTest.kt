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
import lang.diag.DiagnosticBag
import lang.parse.Load
import lang.sema.Check
import lang.sema.LastUse
import kotlin.test.Test
import kotlin.test.assertEquals

/** 验证 CoreLastUse 与 surface LastUse 在样本上给出一致的 move 数量。 */
class CoreLastUseTest {
    private val samples = listOf(
        """
        act main -> i32 {
            val a = array(2)
            val b = a
            print(b[0])
            return 0
        }
        """.trimIndent(),
        """
        act main -> i32 {
            val a = array(2)
            print(a[0])
            return 0
        }
        """.trimIndent(),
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
    )

    @Test
    fun coreMovesMatchSurfaceMovesOnSamples() {
        for (source in samples) {
            val surface = surfaceMoveCount(source)
            val core = coreMoveCount(Compiler().lowerToCore(source))
            assertEquals(surface, core, "move count mismatch for:\n$source")
        }
    }

    private fun surfaceMoveCount(source: String): Int {
        val diagnostics = DiagnosticBag()
        val program = Load.load(source, "<core-lastuse-test>", diagnostics)
        diagnostics.check()
        Check(diagnostics).check(program)
        diagnostics.check()
        return LastUse(program).analyze().size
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
    }

    private fun countLValue(lvalue: CoreLValue): Int = when (lvalue) {
        is CoreNameLValue -> 0
        is CoreFieldLValue -> countLValue(lvalue.receiver)
        is CoreIndexLValue -> countLValue(lvalue.receiver) + countExpr(lvalue.index)
        is CoreDerefLValue -> countExpr(lvalue.expr)
    }

    private fun countExpr(expr: CoreExpr): Int = when (expr) {
        is CoreNameExpr -> if (expr.move) 1 else 0
        is lang.core.CoreIntLit, is lang.core.CoreFloatLit, is lang.core.CoreStringLit,
        is lang.core.CoreCharLit, is lang.core.CoreBoolLit -> 0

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
