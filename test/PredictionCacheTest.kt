package lumos

import lumos.shared.diag.DiagnosticBag
import lumos.standard.parse.Parse
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ANTLR 预测缓存必须有界。ANTLR 生成的解析器把 DFA 与共享预测上下文缓存放在解析器类
 * 的静态字段里,跨所有解析器实例共享且从不清退。花括号控制头嵌套的程序(`if cond {` 的
 * `{` 既是控制结构的块、又可能是 cond 的尾随 lambda)会让判定落到按调用栈上下文键控的
 * 预测——此前约 150 个这样的程序即耗尽 2GB 堆(长驻进程如 LSP 边输入边解析残缺程序
 * 同样累积)。Parse 现在给缓存设预算,超限整体换代。
 *
 * 程序只用两种文法下都合法的形态(if/match/run 块层层嵌套、无参 lambda),每条语句独占
 * 一行——换行在括号内是否有效不影响它的合法性。
 */
class PredictionCacheTest {

    /** 花括号控制头层层嵌套的程序:值位 if/match、条件位的 if/match/run、语句位的控制头。 */
    private fun pathological(seed: Int): String {
        val rng = Random(seed)
        fun cond(): String = when (rng.nextInt(5)) {
            0 -> "k < ${rng.nextInt(5)}'i32"
            1 -> "(if k < 2'i32 { true } else { false })"
            2 -> "(match k { ${rng.nextInt(4)} => true _ => false })"
            3 -> "(run { k > 0'i32 })"
            else -> "!(k == ${rng.nextInt(4)}'i32)"
        }

        fun value(d: Int): String = when {
            d == 0 -> "${rng.nextInt(9)}'i32"
            rng.nextBoolean() -> "(if ${cond()} {\n${value(d - 1)}\n} else {\n${value(d - 1)}\n})"
            else -> "(match k {\n${rng.nextInt(4)} => ${value(d - 1)}\n_ => ${value(d - 1)}\n})"
        }

        fun stmts(d: Int, indent: String): String {
            if (d == 0) return ""
            val out = StringBuilder()
            repeat(rng.nextInt(1, 4)) {
                val name = "x${rng.nextInt(1000)}"
                when (rng.nextInt(6)) {
                    0 -> out.append(indent).append("val $name = ").append(value(3)).append('\n')
                    1 -> out.append(indent).append("if ").append(cond()).append(" {\n")
                        .append(stmts(d - 1, "$indent    ")).append(indent).append("}\n")
                    2 -> out.append(indent).append("while ").append(cond()).append(" {\n")
                        .append(stmts(d - 1, "$indent    ")).append(indent).append("break\n").append(indent).append("}\n")
                    3 -> out.append(indent).append("match k {\n")
                        .append("$indent    ${rng.nextInt(4)} => {\n").append(stmts(d - 1, "$indent        "))
                        .append("$indent    }\n$indent    _ => {\n").append(stmts(d - 1, "$indent        "))
                        .append("$indent    }\n$indent}\n")
                    4 -> out.append(indent).append("val $name = run {\n").append(stmts(d - 1, "$indent    "))
                        .append("$indent    ").append(value(2)).append('\n').append(indent).append("}\n")
                    else -> out.append(indent).append("val $name = each(#[k]) { ->\n")
                        .append(stmts(d - 1, "$indent    ")).append("$indent    ").append(value(2)).append('\n')
                        .append(indent).append("}\n")
                }
            }
            return out.toString()
        }
        return "fun each(xs: []i32, f: fun() -> i32) -> i32 { return f() }\n" +
            "fun f(k: i32) -> i32 {\n" + stmts(4, "    ") + "    return k\n}\n" +
            "act main() -> i32 {\n    print(f(1'i32))\n    return 0\n}\n"
    }

    @Test
    fun predictionCacheStaysBoundedAcrossPathologicalPrograms() {
        repeat(80) { seed ->
            Parse.parse(pathological(seed), "pathological$seed.lm", DiagnosticBag(), lenient = true)
        }
        val states = Parse.predictionCacheStates()
        assertTrue(states <= 8192, "预测缓存状态数 $states 超出预算(静态缓存泄漏回归)")
    }
}
