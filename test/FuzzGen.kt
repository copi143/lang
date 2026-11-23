package lumos

import kotlin.random.Random

/**
 * 类型感知的 def 程序生成器（fuzz 用，seeded 可复现）。
 *
 * 生成的不变量：
 * - 语法/sema 合法（所有整数字面量带宽度后缀，二元运算两侧同宽，
 *   移位量在 0..width-1，无除法/取模——规避除零分叉）；
 * - 循环必有界（for-range 小上界；while 用只增计数器且循环体不碰计数器），递归深度 ≤ 9；
 * - 每个 def 至少一个参数：常量实参走 CoreEval 编译期折叠，
 *   经 id[T] 转手的实参走运行时——两条路径构成差分对。
 *
 * v1 覆盖：整数宽度域(i8..u32)、位/移位、比较、bool 组合、if/match、
 * for/while、def 调 def、有限递归。除法、数组、字符串、浮点留待后续。
 */
class FuzzGen(seed: Long) {
    private val rng = Random(seed)

    private data class IntTy(val name: String, val signed: Boolean, val width: Int) {
        val max: Long = if (signed) (1L shl (width - 1)) - 1 else (1L shl width) - 1
        fun lit(v: Long) = "$v'$name"
    }

    private val tys = listOf(
        IntTy("i8", true, 8), IntTy("i16", true, 16), IntTy("i32", true, 32),
        IntTy("u8", false, 8), IntTy("u16", false, 16), IntTy("u32", false, 32),
    )

    private inner class Fn(val idx: Int) {
        val ty: IntTy = tys.random(rng)
        val name = "f$idx"
        val params = (0 until rng.nextInt(1, 4)).map { "p$it" }

        /** 函数体顶层可见的整型变量（参数 + 顶层局部；块内局部不入列）。 */
        val vars = params.toMutableList()

        /** 可写的顶层局部（var 声明；参数与 val 只读）。 */
        val varVars = mutableListOf<String>()
        val body = StringBuilder()
        var localSeq = 0

        /** 排在自己之前的 def（可被调用）。 */
        var callees = listOf<Fn>()
        var recursive = false
    }

    /** 生成上下文：loopVars 为循环变量(i32,引用时经 to 转宽)；locked 为禁写变量(循环计数器)。 */
    private data class Ctx(val loopVars: List<String> = emptyList(), val locked: Set<String> = emptySet())

    fun genProgram(): String {
        val nDefs = rng.nextInt(2, 5)
        val defs = (0 until nDefs).map { Fn(it) }
        defs.forEachIndexed { i, f ->
            f.callees = defs.subList(0, i)
            f.recursive = f.params.size == 1 && rng.nextInt(5) == 0
            genFnBody(f)
        }
        return buildString {
            appendLine("fun id[T](x: T) -> T = x")
            for (f in defs) {
                val ps = f.params.joinToString(", ") { "$it: ${f.ty.name}" }
                appendLine("def ${f.name}($ps) -> ${f.ty.name} {")
                append(f.body)
                appendLine("}")
            }
            appendLine("act main() -> i32 {")
            for (f in defs) {
                val args = f.params.map { f.ty.lit(rng.nextLong(0, 10)) }
                val rtArgs = args.joinToString(", ") { "id($it)" }
                appendLine("    print(${f.name}(${args.joinToString(", ")}))")
                appendLine("    print(${f.name}($rtArgs))")
            }
            appendLine("    return 0")
            appendLine("}")
        }
    }

    private fun genFnBody(f: Fn) {
        if (f.recursive) {
            val n = f.params[0]
            f.body.appendLine("    if $n <= ${f.ty.lit(0)} { return ${f.ty.lit(0)} }")
            f.body.appendLine("    return ${f.name}($n - ${f.ty.lit(1)}) + ${genIntExpr(f, 1, Ctx())}")
            return
        }
        repeat(rng.nextInt(2, 6)) { genStmt(f, "    ", Ctx()) }
        f.body.appendLine("    return ${genIntExpr(f, rng.nextInt(1, 3), Ctx())}")
    }

    // ----- 语句 -----

    private fun genStmt(f: Fn, indent: String, ctx: Ctx) {
        when (rng.nextInt(10)) {
            // val/var 声明（顶层局部入可见集；块内局部不外泄）
            // 注:无副作用的表达式语句被 sema 拒绝,故语句位只产声明/赋值/控制流
            in 0..3 -> {
                val v = "v${f.localSeq++}"
                val isVar = rng.nextBoolean()
                val kw = if (isVar) "var" else "val"
                f.body.appendLine("$indent$kw $v = ${genIntExpr(f, rng.nextInt(1, 3), ctx)}")
                if (indent.length <= 4) {
                    f.vars += v
                    if (isVar) f.varVars += v
                }
            }
            // 赋值既有 var 局部（参数与 val 只读；不动循环计数器/循环变量）
            in 3..4 -> {
                val targets = f.varVars - ctx.locked
                if (targets.isNotEmpty()) {
                    f.body.appendLine("$indent${targets.random(rng)} = ${genIntExpr(f, rng.nextInt(1, 3), ctx)}")
                }
            }
            // if 语句
            5 -> {
                f.body.appendLine("${indent}if ${genBoolExpr(f, 1, ctx)} {")
                genStmt(f, "$indent    ", ctx)
                if (rng.nextBoolean()) {
                    f.body.appendLine("$indent} else {")
                    genStmt(f, "$indent    ", ctx)
                }
                f.body.appendLine("$indent}")
            }
            // for-range：循环变量是 i32，只在 i32 函数体内直引（跨宽窄/符号要 bitcast,规避）
            6 -> {
                val i = "i${f.localSeq++}"
                val hi = rng.nextInt(1, 9)
                f.body.appendLine("${indent}for $i in 0..$hi {")
                val loopCtx = Ctx(ctx.loopVars + i, ctx.locked + i)
                repeat(rng.nextInt(1, 3)) { genStmt(f, "$indent    ", loopCtx) }
                f.body.appendLine("$indent}")
            }
            // while：只增计数器保证终止，循环体不碰计数器
            7 -> {
                val c = "c${f.localSeq++}"
                val bound = rng.nextInt(1, 9).toLong()
                f.body.appendLine("${indent}var $c = ${f.ty.lit(0)}")
                f.body.appendLine("${indent}while $c < ${f.ty.lit(bound)} {")
                repeat(rng.nextInt(1, 3)) { genStmt(f, "$indent    ", Ctx(ctx.loopVars, ctx.locked + c)) }
                f.body.appendLine("$indent    $c = $c + ${f.ty.lit(1)}")
                f.body.appendLine("$indent}")
            }
            else -> {
                // 默认也产声明（无副作用表达式不是合法语句）
                val v = "v${f.localSeq++}"
                f.body.appendLine("${indent}val $v = ${genIntExpr(f, rng.nextInt(1, 3), ctx)}")
                if (indent.length <= 4) f.vars += v
            }
        }
    }

    // ----- 表达式 -----

    /** 函数宽度的整型表达式；depth 控制规模。 */
    private fun genIntExpr(f: Fn, depth: Int, ctx: Ctx): String {
        if (depth <= 0 || rng.nextInt(10) < 3) return leaf(f, ctx)
        return when (rng.nextInt(10)) {
            in 0..3 -> {
                val op = listOf("+", "-", "*", "&", "|", "^").random(rng)
                "(${genIntExpr(f, depth - 1, ctx)} $op ${genIntExpr(f, depth - 1, ctx)})"
            }
            4 -> {
                val op = if (rng.nextBoolean()) "<<" else ">>"
                "(${genIntExpr(f, depth - 1, ctx)} $op ${rng.nextInt(0, f.ty.width)})"
            }
            5 -> {
                // 循环变量是 i32:只在同宽函数里直接引用(跨宽窄/符号转换要 bitcast,规避)
                val lv = ctx.loopVars.randomOrNull(rng)
                if (lv != null && f.ty.name == "i32") lv else leaf(f, ctx)
            }
            6 -> "(if ${genBoolExpr(f, depth - 1, ctx)} { ${genIntExpr(f, depth - 1, ctx)} } else { ${genIntExpr(f, depth - 1, ctx)} })"
            // match 只在 i32 函数生成（模式字面量后缀规则未验证,规避）
            7 -> if (f.ty.name == "i32") matchExpr(f, depth - 1, ctx) else leaf(f, ctx)
            // 调用先定义的 def（实参用本函数叶子;编译期可折叠性由调用点决定）
            8 -> {
                val g = f.callees.randomOrNull(rng)
                if (g != null && g.ty == f.ty) {
                    // 递归 def 只给小实参（求值上限 64 层）
                    val args = if (g.recursive) {
                        g.params.joinToString(", ") { g.ty.lit(rng.nextLong(0, 10)) }
                    } else {
                        g.params.joinToString(", ") { leaf(f, ctx) }
                    }
                    "${g.name}($args)"
                } else {
                    leaf(f, ctx)
                }
            }
            else -> leaf(f, ctx)
        }
    }

    private fun matchExpr(f: Fn, depth: Int, ctx: Ctx): String {
        val arms = (0 until rng.nextInt(2, 4)).joinToString("\n") {
            "        ${rng.nextLong(0, 10)} => ${genIntExpr(f, 0, ctx)}"
        }
        return "match ${genIntExpr(f, 1, ctx)} {\n$arms\n        _ => ${genIntExpr(f, 0, ctx)}\n    }"
    }

    private fun genBoolExpr(f: Fn, depth: Int, ctx: Ctx): String {
        if (depth <= 0) {
            val op = listOf("<", "<=", ">", ">=", "==", "!=").random(rng)
            return "(${genIntExpr(f, 0, ctx)} $op ${genIntExpr(f, 0, ctx)})"
        }
        val op = if (rng.nextBoolean()) "&&" else "||"
        return "(${genBoolExpr(f, depth - 1, ctx)} $op ${genBoolExpr(f, depth - 1, ctx)})"
    }

    /** 叶子：字面量（70% 小值,30% 域边界）或可见变量。 */
    private fun leaf(f: Fn, ctx: Ctx): String {
        if (f.vars.isNotEmpty() && rng.nextInt(10) < 4) return f.vars.random(rng)
        val v = when (rng.nextInt(10)) {
            in 0..6 -> rng.nextLong(0, 10)
            7 -> f.ty.max
            8 -> f.ty.max - 1
            else -> rng.nextLong(0, f.ty.max + 1)
        }
        return f.ty.lit(v)
    }
}
