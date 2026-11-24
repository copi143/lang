package lumos

import kotlin.random.Random

/**
 * 类型感知的 def 程序生成器（fuzz 用，seeded 可复现）。
 *
 * 生成的不变量：
 * - 语法/sema 合法（整数字面量带宽度后缀，二元运算两侧同型）；
 * - 无「编译期 abort vs 运行时 trap」分叉——除法/取模只在无符号宽度出现且
 *   除数恒奇（`| 1`），数组下标恒掩码在界内，浮点无除法（不会产 NaN/Inf，
 *   也就避开了 compareTo 与 fcmp 的 NaN 语义差异）；
 * - 循环必有界（for-range 小上界；while 用只增计数器且循环体不碰计数器），递归深度 ≤ 9；
 * - 每个 def 至少一个参数：常量实参走 CoreEval 编译期折叠，
 *   经 id[T] 转手的实参走运行时——两条路径构成差分对。
 *
 * v2 覆盖：整数宽度域(i8..u32)、位/移位、比较、bool 组合、if/match、
 * for/while、def 调 def、有限递归、无符号除/模、定长数组（掩码下标/len）、
 * 字符串（拼接/upper/lower/trim/contains/starts_with/len）、f64 加减乘。
 */
class FuzzGen(seed: Long) {
    private val rng = Random(seed)

    // ----- 类型模型 -----

    private sealed interface GT {
        val name: String
    }

    private data class IntTy(override val name: String, val signed: Boolean, val width: Int) : GT {
        val max: Long = if (signed) (1L shl (width - 1)) - 1 else (1L shl width) - 1
        fun lit(v: Long) = "$v'$name"
    }

    private object StrTy : GT {
        override val name = "string"
    }

    private object F64Ty : GT {
        override val name = "f64"
    }

    private data class ArrTy(val elem: IntTy) : GT {
        override val name = "[]${elem.name}"
    }

    private val intTys = listOf(
        IntTy("i8", true, 8), IntTy("i16", true, 16), IntTy("i32", true, 32),
        IntTy("u8", false, 8), IntTy("u16", false, 16), IntTy("u32", false, 32),
    )
    private val unsignedTys = intTys.filter { !it.signed }

    /** 字符串字面量池：含多码点与首尾空白（len 码点计数与 trim 的差分目标）。 */
    private val strPool = listOf("ab", "xy", "Hello", "中ab", "😀z", "  sp  ", "")

    // ----- 函数模型 -----

    private inner class Fn(val idx: Int) {
        /** 返回类型：整数宽度 / string / f64。 */
        val retTy: GT = when (rng.nextInt(10)) {
            in 0..5 -> intTys.random(rng)
            in 6..7 -> StrTy
            else -> F64Ty
        }
        val name = "f$idx"

        /** 参数：1..3 个，类型独立抽取（数组参数的 elem 取函数整宽或 i32）。 */
        val params: List<Pair<String, GT>>

        /** 顶层可见变量（名, 类型）；块内局部不入列。 */
        val vars = mutableListOf<Pair<String, GT>>()

        /** 可写的顶层局部（var 声明）。 */
        val varVars = mutableSetOf<String>()
        val body = StringBuilder()
        var localSeq = 0
        var callees = listOf<Fn>()
        var recursive = false

        init {
            val nParams = rng.nextInt(1, 4)
            params = (0 until nParams).map { i ->
                val t: GT = when (rng.nextInt(10)) {
                    in 0..5 -> intTys.random(rng)
                    6 -> StrTy
                    7 -> F64Ty
                    // 数组只进整型函数（元素读取要与函数宽度一致）
                    8 -> if (retTy is IntTy) ArrTy(retTy) else ArrTy(IntTy("i32", true, 32))
                    else -> intTys.random(rng)
                }
                "p$i" to t
            }
            vars += params
        }

        fun varsOf(t: GT): List<String> = vars.filter { it.second == t }.map { it.first }
        fun intWidth(): IntTy? = retTy as? IntTy
    }

    /** 生成上下文：loopVars 为 i32 循环变量；locked 为禁写变量（循环计数器）。 */
    private data class Ctx(val loopVars: List<String> = emptyList(), val locked: Set<String> = emptySet())

    fun genProgram(): String {
        val nDefs = rng.nextInt(2, 5)
        val defs = (0 until nDefs).map { Fn(it) }
        defs.forEachIndexed { i, f ->
            f.callees = defs.subList(0, i)
            // 递归形态仅保留 v1 的单参数整型(参数类型必须与返回类型一致)
            f.recursive = f.retTy is IntTy && f.params.size == 1 &&
                f.params[0].second == f.retTy && rng.nextInt(6) == 0
            genFnBody(f)
        }
        return buildString {
            appendLine("fun id[T](x: T) -> T = x")
            for (f in defs) {
                val ps = f.params.joinToString(", ") { "${it.first}: ${it.second.name}" }
                appendLine("def ${f.name}($ps) -> ${f.retTy.name} {")
                append(f.body)
                appendLine("}")
            }
            appendLine("act main() -> i32 {")
            for (f in defs) {
                val args = f.params.map { constArg(it.second) }
                val rtArgs = args.joinToString(", ") { "id($it)" }
                appendLine("    print(${f.name}(${args.joinToString(", ")}))")
                appendLine("    print(${f.name}($rtArgs))")
            }
            appendLine("    return 0")
            appendLine("}")
        }
    }

    /** 主调用点的常量实参。 */
    private fun constArg(t: GT): String = when (t) {
        is IntTy -> t.lit(rng.nextLong(0, 10))
        StrTy -> "\"${strPool.random(rng)}\""
        F64Ty -> "${rng.nextInt(0, 10)}.${rng.nextInt(0, 10)}"
        is ArrTy -> "#[${(0 until 4).joinToString(", ") { t.elem.lit(rng.nextLong(0, 10)) }}]"
    }

    private fun genFnBody(f: Fn) {
        if (f.recursive) {
            val ty = f.intWidth()!!
            val n = f.params[0].first
            f.body.appendLine("    if $n <= ${ty.lit(0)} { return ${ty.lit(0)} }")
            f.body.appendLine("    return ${f.name}($n - ${ty.lit(1)}) + ${genIntExpr(f, ty, 1, Ctx())}")
            return
        }
        repeat(rng.nextInt(2, 6)) { genStmt(f, "    ", Ctx()) }
        f.body.appendLine("    return ${genExpr(f, f.retTy, rng.nextInt(1, 3), Ctx())}")
    }

    // ----- 语句 -----

    private fun genStmt(f: Fn, indent: String, ctx: Ctx) {
        // 语句位只产声明/赋值/控制流（无副作用的表达式语句被 sema 拒绝）
        when (rng.nextInt(10)) {
            // val/var 声明（类型取函数返回类型,块内局部不外泄）
            in 0..3 -> {
                val v = "v${f.localSeq++}"
                val isVar = rng.nextBoolean()
                val kw = if (isVar) "var" else "val"
                f.body.appendLine("$indent$kw $v = ${genExpr(f, f.retTy, rng.nextInt(1, 3), ctx)}")
                if (indent.length <= 4) {
                    f.vars += v to f.retTy
                    if (isVar) f.varVars += v
                }
            }
            // 赋值既有 var 局部
            in 4..5 -> {
                val targets = f.varVars - ctx.locked
                if (targets.isNotEmpty()) {
                    val name = targets.random(rng)
                    val ty = f.vars.first { it.first == name }.second
                    f.body.appendLine("$indent$name = ${genExpr(f, ty, rng.nextInt(1, 3), ctx)}")
                }
            }
            // if 语句
            6 -> {
                f.body.appendLine("${indent}if ${genBoolExpr(f, 1, ctx)} {")
                genStmt(f, "$indent    ", ctx)
                if (rng.nextBoolean()) {
                    f.body.appendLine("$indent} else {")
                    genStmt(f, "$indent    ", ctx)
                }
                f.body.appendLine("$indent}")
            }
            // for-range：上界小;循环变量 i32,只在 i32 函数体内直引
            7 -> {
                val i = "i${f.localSeq++}"
                val hi = rng.nextInt(1, 9)
                f.body.appendLine("${indent}for $i in 0..$hi {")
                val loopCtx = Ctx(ctx.loopVars + i, ctx.locked + i)
                repeat(rng.nextInt(1, 3)) { genStmt(f, "$indent    ", loopCtx) }
                f.body.appendLine("$indent}")
            }
            // while：i32 只增计数器（与函数返回类型无关），循环体不碰计数器
            8 -> {
                val c = "c${f.localSeq++}"
                val bound = rng.nextInt(1, 9)
                f.body.appendLine("${indent}var $c = 0")
                f.body.appendLine("${indent}while $c < $bound {")
                repeat(rng.nextInt(1, 3)) { genStmt(f, "$indent    ", Ctx(ctx.loopVars, ctx.locked + c)) }
                f.body.appendLine("$indent    $c = $c + 1")
                f.body.appendLine("$indent}")
            }
            else -> {
                val v = "v${f.localSeq++}"
                f.body.appendLine("${indent}val $v = ${genExpr(f, f.retTy, rng.nextInt(1, 3), ctx)}")
                if (indent.length <= 4) f.vars += v to f.retTy
            }
        }
    }

    // ----- 表达式（类型指导） -----

    private fun genExpr(f: Fn, t: GT, depth: Int, ctx: Ctx): String = when (t) {
        is IntTy -> genIntExpr(f, t, depth, ctx)
        StrTy -> genStrExpr(f, depth, ctx)
        F64Ty -> genF64Expr(f, depth, ctx)
        is ArrTy -> arrExpr(f, t, ctx)
    }

    private fun genIntExpr(f: Fn, ty: IntTy, depth: Int, ctx: Ctx): String {
        if (depth <= 0 || rng.nextInt(10) < 3) return intLeaf(f, ty, ctx)
        return when (rng.nextInt(12)) {
            in 0..2 -> {
                val op = listOf("+", "-", "*", "&", "|", "^").random(rng)
                "(${genIntExpr(f, ty, depth - 1, ctx)} $op ${genIntExpr(f, ty, depth - 1, ctx)})"
            }
            // 无符号除/模：除数恒奇（| 1 保证非零;无符号无溢出）
            3 -> if (!ty.signed) {
                val op = if (rng.nextBoolean()) "/" else "%"
                "(${genIntExpr(f, ty, depth - 1, ctx)} $op (${genIntExpr(f, ty, depth - 1, ctx)} | ${ty.lit(1)}))"
            } else {
                intLeaf(f, ty, ctx)
            }
            4 -> {
                val op = if (rng.nextBoolean()) "<<" else ">>"
                "(${genIntExpr(f, ty, depth - 1, ctx)} $op ${rng.nextInt(0, ty.width)})"
            }
            // 循环变量(i32)只在同宽函数直引(跨宽窄/符号要 bitcast,规避)
            5 -> {
                val lv = ctx.loopVars.randomOrNull(rng)
                if (lv != null && ty.name == "i32") lv else intLeaf(f, ty, ctx)
            }
            // len() 返 i32,只在 i32 函数参与表达式
            6 -> if (ty.name == "i32") "len(${ctxStringSource(f, ctx)})" else intLeaf(f, ty, ctx)
            7 -> "(if ${genBoolExpr(f, depth - 1, ctx)} { ${genIntExpr(f, ty, depth - 1, ctx)} } else { ${genIntExpr(f, ty, depth - 1, ctx)} })"
            // match 只在 i32 函数生成（模式字面量后缀规则未验证,规避）
            8 -> if (ty.name == "i32") matchExpr(f, ty, depth - 1, ctx) else intLeaf(f, ty, ctx)
            // 数组元素读取:4 元素,下标恒 i32(语言约定)且在界内(掩码或字面量)
            9 -> {
                val arr = f.vars.filter { it.second == ArrTy(ty) }.randomOrNull(rng)?.first
                if (arr != null && ty.name == "i32") "$arr[(${genIntExpr(f, ty, depth - 1, ctx)}) & 3'i32]"
                else if (arr != null) "$arr[${rng.nextInt(0, 4)}'i32]"
                else intLeaf(f, ty, ctx)
            }
            // 调用先定义的同型 def（递归 def 只给小实参）
            10 -> {
                val g = f.callees.filter { it.retTy == ty }.randomOrNull(rng)
                if (g != null) {
                    val args = g.params.joinToString(", ") { (_, pt) ->
                        if (g.recursive && pt is IntTy) pt.lit(rng.nextLong(0, 10)) else constLeafOf(f, pt, ctx)
                    }
                    "${g.name}($args)"
                } else {
                    intLeaf(f, ty, ctx)
                }
            }
            else -> intLeaf(f, ty, ctx)
        }
    }

    private fun genStrExpr(f: Fn, depth: Int, ctx: Ctx): String {
        if (depth <= 0 || rng.nextInt(10) < 4) return strLeaf(f)
        return when (rng.nextInt(8)) {
            // 拼接左侧恒为字面量:若允许 var + var,循环里 v = v + v 指数膨胀打爆堆
            in 0..2 -> "(\"${strPool.random(rng)}\" + ${genStrExpr(f, depth - 1, ctx)})"
            3 -> "upper(${genStrExpr(f, depth - 1, ctx)})"
            4 -> "lower(${genStrExpr(f, depth - 1, ctx)})"
            5 -> "trim(${genStrExpr(f, depth - 1, ctx)})"
            6 -> "(if ${genBoolExpr(f, depth - 1, ctx)} { ${genStrExpr(f, depth - 1, ctx)} } else { ${genStrExpr(f, depth - 1, ctx)} })"
            else -> {
                val g = f.callees.filter { it.retTy == StrTy }.randomOrNull(rng)
                if (g != null) {
                    val args = g.params.joinToString(", ") { (_, pt) -> constLeafOf(f, pt, ctx) }
                    "${g.name}($args)"
                } else {
                    strLeaf(f)
                }
            }
        }
    }

    private fun genF64Expr(f: Fn, depth: Int, ctx: Ctx): String {
        if (depth <= 0 || rng.nextInt(10) < 4) return f64Leaf(f)
        return when (rng.nextInt(6)) {
            in 0..2 -> {
                // 无除法:不产生 NaN/Inf
                val op = listOf("+", "-", "*").random(rng)
                "(${genF64Expr(f, depth - 1, ctx)} $op ${genF64Expr(f, depth - 1, ctx)})"
            }
            3 -> "(0.0 - ${genF64Expr(f, depth - 1, ctx)})"
            4 -> "(if ${genBoolExpr(f, depth - 1, ctx)} { ${genF64Expr(f, depth - 1, ctx)} } else { ${genF64Expr(f, depth - 1, ctx)} })"
            else -> {
                val g = f.callees.filter { it.retTy == F64Ty }.randomOrNull(rng)
                if (g != null) {
                    val args = g.params.joinToString(", ") { (_, pt) -> constLeafOf(f, pt, ctx) }
                    "${g.name}($args)"
                } else {
                    f64Leaf(f)
                }
            }
        }
    }

    private fun genBoolExpr(f: Fn, depth: Int, ctx: Ctx): String {
        if (depth > 0 && rng.nextInt(10) < 3) {
            val op = if (rng.nextBoolean()) "&&" else "||"
            return "(${genBoolExpr(f, depth - 1, ctx)} $op ${genBoolExpr(f, depth - 1, ctx)})"
        }
        return when (rng.nextInt(10)) {
            // 字符串条件
            0 -> "contains(${strLeaf(f)}, ${strLeaf(f)})"
            1 -> "starts_with(${strLeaf(f)}, ${strLeaf(f)})"
            2 -> "(${strLeaf(f)} == ${strLeaf(f)})"
            // f64 比较(无 NaN 来源,语义唯一)
            3 -> {
                val op = listOf("<", "<=", ">", ">=", "==", "!=").random(rng)
                "(${f64Leaf(f)} $op ${f64Leaf(f)})"
            }
            // len 比较
            4 -> {
                val op = listOf("<", ">=", "==").random(rng)
                "(len(${strLeaf(f)}) $op ${rng.nextInt(0, 6)})"
            }
            // 整数比较:用函数整宽(若有)否则 i32
            else -> {
                val ty = f.intWidth() ?: IntTy("i32", true, 32)
                val op = listOf("<", "<=", ">", ">=", "==", "!=").random(rng)
                "(${genIntExpr(f, ty, 0, ctx)} $op ${genIntExpr(f, ty, 0, ctx)})"
            }
        }
    }

    // ----- 叶子 -----

    private fun intLeaf(f: Fn, ty: IntTy, ctx: Ctx): String {
        f.varsOf(ty).randomOrNull(rng)?.let { if (rng.nextInt(10) < 4) return it }
        val v = when (rng.nextInt(10)) {
            in 0..6 -> rng.nextLong(0, 10)
            7 -> ty.max
            8 -> ty.max - 1
            else -> rng.nextLong(0, ty.max + 1)
        }
        return ty.lit(v)
    }

    private fun strLeaf(f: Fn): String {
        val v = f.varsOf(StrTy).randomOrNull(rng)
        return if (v != null && rng.nextInt(10) < 4) v else "\"${strPool.random(rng)}\""
    }

    private fun f64Leaf(f: Fn): String {
        val v = f.varsOf(F64Ty).randomOrNull(rng)
        return if (v != null && rng.nextInt(10) < 4) v else "${rng.nextInt(0, 10)}.${rng.nextInt(0, 10)}"
    }

    /** 任意类型的常量叶子（def 间调用的实参用;不引用当前函数变量以免类型错位）。 */
    private fun constLeafOf(f: Fn, t: GT, ctx: Ctx): String = when (t) {
        is IntTy -> intLeaf(f, t, ctx)
        StrTy -> "\"${strPool.random(rng)}\""
        F64Ty -> f64Leaf(f)
        is ArrTy -> "#[${(0 until 4).joinToString(", ") { t.elem.lit(rng.nextLong(0, 10)) }}]"
    }

    /** 当前可用的字符串来源（len() 的实参）：本函数字符串变量或字面量。 */
    private fun ctxStringSource(f: Fn, ctx: Ctx): String {
        val vs = f.varsOf(StrTy)
        return if (vs.isNotEmpty() && rng.nextBoolean()) vs.random(rng) else "\"${strPool.random(rng)}\""
    }

    private fun arrExpr(f: Fn, t: ArrTy, ctx: Ctx): String =
        f.varsOf(t).randomOrNull(rng)
            ?: "#[${(0 until 4).joinToString(", ") { t.elem.lit(rng.nextLong(0, 10)) }}]"

    private fun matchExpr(f: Fn, ty: IntTy, depth: Int, ctx: Ctx): String {
        val arms = (0 until rng.nextInt(2, 4)).joinToString("\n") {
            "        ${rng.nextLong(0, 10)} => ${genIntExpr(f, ty, 0, ctx)}"
        }
        return "match ${genIntExpr(f, ty, 1, ctx)} {\n$arms\n        _ => ${genIntExpr(f, ty, 0, ctx)}\n    }"
    }
}
