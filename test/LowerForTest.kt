package lumos

import lumos.ast.BuiltinSymbol
import lumos.ast.SemaType
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreScopeStmt
import lumos.ast.core.CoreWhileStmt
import lumos.core.passes.CoreWalk
import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertTrue

/** for 下降成 CoreScopeStmt + CoreWhileStmt。 */
class LowerForTest {
    @Test
    fun rangeForBecomesScopedWhile() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var s = 0
                for i in 0..3 {
                    s = s + i
                }
                print(s)
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.name == "main" }
        val scope = main.body.stmts.filterIsInstance<CoreScopeStmt>().single()
        assertTrue(scope.block.stmts.filterIsInstance<CoreBindStmt>().any { it.name == "i" })
        assertTrue(scope.block.stmts.any { it is CoreWhileStmt })
    }

    @Test
    fun forInBecomesScopedIndexedWhile() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var s = 0
                for ch in "ab" {
                    print(ch)
                    s = s + 1
                }
                print(s)
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.name == "main" }
        val scope = main.body.stmts.filterIsInstance<CoreScopeStmt>().single()
        assertTrue(scope.block.stmts.filterIsInstance<CoreBindStmt>().any { it.name == "ch" })
        assertTrue(scope.block.stmts.any { it is CoreWhileStmt })
    }

    @Test
    // 泛型函数体里的 for-in:LowerFor 合成的 len 调用带模板类型([]T)的内建符号,Monomorphize
    // 须一并替换——此前内建符号不在替换之列,实例体的符号仍含类型变量,验证器拒绝
    // (泛型函数体里的 for x in xs 一律编译失败)。
    fun forInInsideGenericFunctionIsMonomorphised() {
        val core = Compiler().lowerToCore(
            """
            fun count[T](xs: []T) -> i32 {
                var n = 0
                for x in xs { n = n + 1 }
                return n
            }
            act main -> i32 {
                print(count(#[1, 2, 3]))
                return 0
            }
            """.trimIndent(),
        )
        val lenParamTypes = mutableListOf<List<SemaType>>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr && expr.name == "len") {
                    lenParamTypes += (expr.symbol as BuiltinSymbol).type.params
                }
                super.walkExpr(expr)
            }
        }.also { walker -> core.functions.filter { it.name.startsWith("count") }.forEach { walker.walkBlock(it.body) } }
        // 实例体里 len 的符号已是具体类型 []i32。
        assertTrue(lenParamTypes.isNotEmpty())
        assertTrue(lenParamTypes.all { it == listOf(SemaType.Array(SemaType.I32)) })
    }
}
