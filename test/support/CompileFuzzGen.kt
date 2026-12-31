package lumos

import kotlin.random.Random

/**
 * 编译期 fuzz 的程序生成器(seeded 可复现)——[CompileFuzzTest] 的输入源。
 *
 * 定位:oracle 只有一条(编译器不抛非 CompileError 的异常),被诊断拒绝的程序
 * 不算失败;但**合法率决定锻炼深度**——被拒的程序停在 Check,到不了去糖/
 * 下降/低层(存量内部错误几乎全在后半段)。所以本生成器与 [FuzzGen] 分家:
 * FuzzGen 服务 def 域双路径差分,不变量是无副作用/循环有界;本生成器按语言的
 * 检查规则产出"类型正确的特性组合"——
 * - 同型运算(具体类型变量不隐式提升,无后缀字面量只在期望位自适应);
 * - fun/act 颜色(fun 不调 act、不 print;条件位无效果——短路效果门);
 * - inout 实参可写,且同一调用内不与其余实参重叠;
 * - 立即处理契约(T or E 调用必经 or / as Result;Result 绑定必消费;
 *   `or fail` 与自动传播只在返回 T or E 的同错误类型函数内);
 * - lambda 只捕获 val 绑定;存储的 lambda 只能 leave,尾随回调可非局部 return;
 * - 语句位只放有效果的表达式;函数体恒 Unit(非 Unit 返回显式 return,或
 *   全臂/双臂跳转落尾);
 * - 类型先声明后使用;常量先声明后引用。
 *
 * 覆盖面:整数宽度域/浮点/bool/char/string、值 struct 与 identity struct、
 * variant、Result 全家、数组(动态/定长/对象元素)与 Map、元组与并行赋值、
 * inout 参数与写回、var 局部副本参数、mut[T] 盒、lambda(尾随回调/值化/捕获/嵌套/it)、match
 * (字面量/范围/or/守卫/变体/Result/struct/元组模式,臂尾跳转)、标签循环、
 * run 块、块尾值与值位 if、转换族(as/to/as?/bitcast)、轻量泛型。
 *
 * 嵌套有硬上界(语句深度/表达式深度/lambda 层数)并设语句预算,防生成爆炸。
 */
class CompileFuzzGen(seed: Long) {
    private val rng = Random(seed)
    private var seq = 0

    private fun fresh(prefix: String) = "$prefix${seq++}"
    private fun <T> List<T>.pick(): T = this[rng.nextInt(size)]
    private fun <T> List<T>.pickOrNull(): T? = if (isEmpty()) null else pick()
    private fun chance(percent: Int) = rng.nextInt(100) < percent
    private fun StringBuilder.line(ind: String, text: String): StringBuilder = append(ind).append(text).append('\n')

    /** 加权选择(选项表的每个分支是一个生成动作)。 */
    private fun <T> choose(vararg options: Pair<Int, () -> T>): T {
        var r = rng.nextInt(options.sumOf { it.first })
        for ((weight, gen) in options) {
            r -= weight
            if (r < 0) return gen()
        }
        error("unreachable")
    }

    // ====================== 类型模型 ======================

    private sealed interface Ty {
        /** 源码拼写。 */
        val name: String
        /** print 接受。 */
        val printable: Boolean
        /** 可作 struct 字段 / variant 载荷 / 数组元素。 */
        val storable: Boolean get() = true
        /** 可作 inout 参数(身份类型与 mut 盒只收 val;函数值/Result 不写回)。 */
        val rwAble: Boolean get() = false
    }

    private data class IntTy(val signed: Boolean, val width: Int) : Ty {
        override val name: String = (if (signed) "i" else "u") + width
        override val printable = true
        override val rwAble = true
        val min: Long get() = if (signed) -(1L shl (width - 1)) else 0L
        val max: Long get() = if (signed) (1L shl (width - 1)) - 1 else (if (width == 64) 1000L else (1L shl width) - 1)
    }

    private data object BoolTy : Ty {
        override val name = "bool"
        override val printable = true
        override val rwAble = true
    }

    private data object CharTy : Ty {
        override val name = "char"
        override val printable = true
        override val rwAble = true
    }

    private data object F32Ty : Ty {
        override val name = "f32"
        override val printable = true
        override val rwAble = true
    }

    private data object F64Ty : Ty {
        override val name = "f64"
        override val printable = true
        override val rwAble = true
    }

    private data object StrTy : Ty {
        override val name = "string"
        override val printable = true
        override val storable = true
        override val rwAble = true
    }

    private data object UnitTy : Ty {
        override val name = "unit"
        override val printable = false
        override val storable = false
    }

    private data class ArrTy(val elem: Ty, val size: Int? = null) : Ty {
        // 统一数组类型语法:切片 [T],定长数组 [T, N]。
        override val name: String = if (size == null) "[${elem.name}]" else "[${elem.name}, ${size}]"
        override val printable = false
        override val storable = true
        override val rwAble = true
    }

    private data class StructTy(val s: StructInfo) : Ty {
        override val name get() = s.name
        override val printable = false
        override val storable = true
        override val rwAble get() = !s.identity
    }

    private data class VariantTy(val v: VariantInfo) : Ty {
        override val name get() = v.name
        override val printable = false
        override val storable = true
        override val rwAble = true
    }

    private data class ResultTy(val ok: Ty, val err: VariantInfo) : Ty {
        override val name = "Result[${ok.name}, ${err.name}]"
        override val printable = false
        override val storable = false
    }

    private data class MutTy(val elem: Ty) : Ty {
        override val name = "mut[${elem.name}]"
        override val printable = false
        override val storable = false
    }

    private data class TupleTy(val elems: List<Ty>) : Ty {
        override val name = elems.joinToString(", ", "(", ")") { it.name }
        override val printable = false
        override val storable = false
        override val rwAble = true
    }

    private data class FunTy(val params: List<Ty>, val ret: Ty, val act: Boolean) : Ty {
        override val name: String =
            "${if (act) "act" else "fun"}(${params.joinToString(", ") { it.name }})${if (ret is UnitTy) "" else " -> ${ret.name}"}"
        override val printable = false
    }

    private data class MapTy(val key: Ty, val value: Ty) : Ty {
        override val name = "Map[${key.name}, ${value.name}]"
        override val printable = false
        override val storable = false
    }

    private class StructInfo(val name: String, val identity: Boolean, val fields: List<Pair<String, Ty>>)
    private class Member(val name: String, val payload: Ty?)
    private class VariantInfo(val name: String, val members: List<Member>)

    private enum class PKind { VAL, VAR, INOUT }

    private class Param(val name: String, val ty: Ty, val kind: PKind = PKind.VAL, val callback: Boolean = false)

    private sealed interface Ret
    private data object RetUnit : Ret
    private data class RetVal(val ty: Ty) : Ret
    private data class RetOr(val ok: Ty, val err: VariantInfo) : Ret

    private class FnInfo(
        val name: String,
        val act: Boolean,
        val params: List<Param>,
        val ret: Ret,
        /** 回调形参的下标(体内只同步调用——尾随 lambda 的非局部 return 合法前提)。 */
        val callbacks: Set<Int> = emptySet(),
    ) {
        /** 返回位的成功值类型(Unit 函数为 UnitTy)。 */
        val valueTy: Ty
            get() = when (ret) {
                RetUnit -> UnitTy
                is RetVal -> ret.ty
                is RetOr -> ret.ok
            }
    }

    // ====================== 程序级声明 ======================

    private val I32 = IntTy(true, 32)
    private lateinit var ints: List<IntTy>
    private val structs = mutableListOf<StructInfo>()
    private val variants = mutableListOf<VariantInfo>()
    private val errVariants = mutableListOf<VariantInfo>()
    private val fns = mutableListOf<FnInfo>()
    /** 顶层常量(名, 类型;省略类型的按梯子即 i32)。 */
    private val consts = mutableListOf<Pair<String, Ty>>()

    private val charPool = listOf('a', 'b', 'c', 'z', 'A', 'Z', '0', '9', '_', 'q')
    private val strPool = listOf("a", "ab", "hello", "x y", "", "AB", "中文", "😀", "k")

    private fun valueStructs() = structs.filter { !it.identity }
    private fun identityStructs() = structs.filter { it.identity }

    /** 字段/载荷的类型池(声明序保证先声明后使用)。 */
    private fun fieldType(): Ty = choose(
        5 to { ints.pick() },
        1 to { BoolTy },
        1 to { CharTy },
        2 to { StrTy },
        1 to { F64Ty },
        1 to { ArrTy(ints.pick()) },
        1 to { valueStructs().pickOrNull()?.let { StructTy(it) } ?: StrTy },
        1 to { variants.pickOrNull()?.let { VariantTy(it) } ?: BoolTy },
        1 to { if (chance(50)) FunTy(listOf(I32), I32, false) else I32 },
    )

    private fun declareTypes() {
        val pool = listOf(IntTy(true, 64), IntTy(false, 8), IntTy(false, 16), IntTy(false, 32), IntTy(true, 8))
        ints = (listOf(I32) + pool.shuffled(rng).take(rng.nextInt(1, 4))).distinct()
        repeat(rng.nextInt(1, 4)) {
            val fields = (0 until rng.nextInt(1, 4)).map { fresh("fd") to fieldType() }
            structs += StructInfo(fresh("S"), identity = false, fields = fields)
        }
        if (chance(45)) {
            val fields = (0 until rng.nextInt(1, 3)).map { fresh("fd") to if (chance(60)) ints.pick() else StrTy }
            structs += StructInfo(fresh("S"), identity = true, fields = fields)
        }
        repeat(rng.nextInt(1, 4)) {
            val members = (0 until rng.nextInt(2, 5)).map { fresh("m") to if (chance(35)) null else fieldType() }
            variants += VariantInfo(fresh("V"), members.map { Member(it.first, it.second) })
        }
        repeat(rng.nextInt(1, 3)) {
            val members = (0 until rng.nextInt(1, 4)).map {
                fresh("m") to when (rng.nextInt(4)) {
                    0 -> null
                    1, 2 -> I32
                    else -> StrTy
                }
            }
            errVariants += VariantInfo(fresh("E"), members.map { Member(it.first, it.second) })
        }
    }

    private fun paramType(act: Boolean): Ty = choose(
        6 to { ints.pick() },
        1 to { BoolTy },
        1 to { CharTy },
        2 to { StrTy },
        1 to { F64Ty },
        2 to { ArrTy(ints.pick()) },
        1 to { ArrTy(StrTy) },
        1 to { valueStructs().pickOrNull()?.let { StructTy(it) } ?: StrTy },
        1 to { identityStructs().pickOrNull()?.let { StructTy(it) } ?: StrTy },
        1 to { variants.pickOrNull()?.let { VariantTy(it) } ?: I32 },
        1 to { TupleTy(listOf(ints.pick(), StrTy)) },
        1 to { if (act) MutTy(I32) else StrTy },
        1 to { MapTy(listOf(I32, StrTy, IntTy(false, 8)).pick(), if (chance(60)) StrTy else I32) },
        1 to { errVariants.pickOrNull()?.let { ResultTy(I32, it) } ?: I32 },
        3 to { FunTy((0 until rng.nextInt(0, 3)).map { I32 }, if (chance(75)) I32 else BoolTy, act && chance(35)) },
    )

    private fun chooseRet(act: Boolean): Ret {
        val v: Ty = choose(
            6 to { I32 },
            2 to { ints.pick() },
            1 to { BoolTy },
            1 to { CharTy },
            3 to { StrTy },
            1 to { F64Ty },
            2 to { ArrTy(ints.pick()) },
            1 to { ArrTy(StrTy) },
            1 to { valueStructs().pickOrNull()?.let { StructTy(it) } ?: StrTy },
            2 to { variants.pickOrNull()?.let { VariantTy(it) } ?: I32 },
            1 to { TupleTy(listOf(I32, ints.pick())) },
            1 to { identityStructs().pickOrNull()?.let { StructTy(it) } ?: I32 },
            1 to { MapTy(I32, StrTy) },
            1 to { FunTy(listOf(I32), I32, false) },
        )
        return choose(
            5 to { RetUnit },
            7 to { RetVal(v) },
            4 to {
                val ok = listOf(I32, StrTy, BoolTy, valueStructs().pickOrNull()?.let { StructTy(it) } ?: I32).pick()
                RetOr(ok, errVariants.pick())
            },
            // 返回 mut 盒只有 act 函数合法(fun 创建的局部盒不可逃逸)。
            (if (act) 1 else 0) to { RetVal(MutTy(I32)) },
            2 to { RetVal(ResultTy(I32, errVariants.pick())) },
        )
    }

    /** 预写好的回调载体(体内只同步调用回调——尾随 lambda 的非局部 return 合法前提)。 */
    private val helperBodies: List<Pair<FnInfo, String>> = listOf(
        FnInfo(
            "each", act = false,
            params = listOf(
                Param("xs", ArrTy(I32)),
                Param("f", FunTy(listOf(I32), I32, false), PKind.VAL, callback = true),
            ),
            ret = RetVal(I32), callbacks = setOf(1),
        ) to ("""fun each(xs: [i32], f: fun(i32) -> i32) -> i32 {
    var s = 0'i32
    var i = 0'i32
    while i < len(xs) {
        s = s + f(xs[i])
        i = i + 1'i32
    }
    return s
}
"""),
        FnInfo(
            "apply", act = false,
            params = listOf(
                Param("f", FunTy(listOf(I32), I32, false), PKind.VAL, callback = true),
                Param("x", I32),
            ),
            ret = RetVal(I32), callbacks = setOf(0),
        ) to "fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }\n",
        FnInfo(
            "apply2", act = false,
            params = listOf(
                Param("f", FunTy(listOf(I32, I32), I32, false), PKind.VAL, callback = true),
                Param("x", I32),
                Param("y", I32),
            ),
            ret = RetVal(I32), callbacks = setOf(0),
        ) to "fun apply2(f: fun(i32, i32) -> i32, x: i32, y: i32) -> i32 { return f(x, y) }\n",
        FnInfo(
            "apply0", act = false,
            params = listOf(Param("f", FunTy(emptyList(), I32, false), PKind.VAL, callback = true)),
            ret = RetVal(I32), callbacks = setOf(0),
        ) to "fun apply0(f: fun() -> i32) -> i32 { return f() }\n",
        FnInfo(
            "eachAct", act = true,
            params = listOf(
                Param("xs", ArrTy(I32)),
                Param("f", FunTy(listOf(I32), I32, true), PKind.VAL, callback = true),
            ),
            ret = RetUnit, callbacks = setOf(1),
        ) to ("""act eachAct(xs: [i32], f: act(i32) -> i32) {
    var i = 0'i32
    while i < len(xs) {
        print(f(xs[i]))
        i = i + 1'i32
    }
}
"""),
    )

    private fun declareFns() {
        fns += helperBodies.map { it.first }
        repeat(rng.nextInt(2, 6)) {
            val act = chance(45)
            val params = (0 until rng.nextInt(0, 4)).map {
                val t = paramType(act)
                val kind = when {
                    !t.rwAble -> PKind.VAL
                    chance(22) -> PKind.INOUT
                    chance(18) -> PKind.VAR
                    else -> PKind.VAL
                }
                Param(fresh("a"), t, kind)
            }
            // 回调形参放末位(尾随 lambda 位);带回调的函数不返回 T or E(包装形态互扰)
            val ordered = params.sortedBy { if (it.ty is FunTy) 1 else 0 }
            val hasCb = ordered.any { it.ty is FunTy }
            val ret = if (hasCb) (if (chance(70)) RetVal(I32) else RetUnit) else chooseRet(act)
            fns += FnInfo(
                fresh("fn"), act, ordered, ret,
                callbacks = ordered.indices.filter { ordered[it].ty is FunTy }.toSet(),
            )
        }
    }

    // ====================== 生成上下文 ======================

    private class VarInfo(
        val name: String,
        val ty: Ty,
        val writable: Boolean,
        val capturable: Boolean,
        /** false = 初值是无后缀字面量(伪类型,按梯子即 i32;并行赋值目标位回避)。 */
        val declared: Boolean = true,
        /** true = 回调形参:体内只能直接调用(当值转发即逃逸,尾随 lambda 就不能非局部 return)。 */
        val directOnly: Boolean = false,
    )

    private class LambdaCtx(
        /** 尾随回调形态(无 lambda 关键字)。 */
        val trailing: Boolean,
        val ret: Ty,
        /** 体内必须无效果(fun(...) 回调 / 纯 lambda)。 */
        val pure: Boolean,
        /**
         * 允许非局部 return/fail:仅当 lambda 是具名函数的直接实参且对应形参不逃逸
         * (本生成器的回调载体与自生成函数体内的回调形参都只被直接调用),且外层
         * lambda 链全部安全。存储的 lambda 与嵌在实参表达式中间的 lambda 只能 leave。
         */
        val nonLocal: Boolean = trailing,
    )

    private data class Arm(val text: String, val binds: List<Pair<String, Ty>>)
    private class Scrut(val text: String, val ty: Ty)

    private inner class BodyCtx(val fn: FnInfo) {
        val scopes = ArrayDeque<MutableList<VarInfo>>()
        /** 循环标签栈("" = 无标签)。lambda 不是循环跳转的边界:可非局部跳转的 lambda
         *  沿用外层循环(体内的 break/continue 可以穿出去);不可非局部跳转的 lambda
         *  (存储的/非直接实参)内另起一套。 */
        val loops = ArrayList<String>()
        val lambdas = ArrayList<LambdaCtx>()
        /** 生成 inout 实参所在调用的其余实参时,被写回的绑定不可引用(读写重叠拒绝)。 */
        val hidden = HashSet<String>()
        var stmts = 0
        /** 当前路径上已打开的花括号块数(语句块与表达式块都计)。 */
        var braceDepth = 0
        /**
         * 当前路径上打开的表达式块数(lambda 体/if 表达式分支/run 块/值位 match 臂/or 块)。
         * 这些块位于括号之内或等价位置:行首的 `(` 会被解析成对上一行表达式的调用,
         * 语句行的换行分隔不可依赖——并行赋值(只能以 `(` 开头)只在没有表达式块时生成。
         */
        var exprBlocks = 0
        /**
         * 当前路径上打开的 run 块数。run 是内建调用而非具名函数实参位:run 块内的
         * 尾随 lambda 一律不安全(不能非局部 return/fail),嵌在其中的 lambda 亦然。
         */
        var runBlocks = 0
        /** 还能再开一层花括号块。 */
        fun canOpenBrace(): Boolean = braceDepth < maxBraceDepth

        fun push() = scopes.addLast(mutableListOf())
        fun pop() = scopes.removeLast()
        fun declare(
            name: String, ty: Ty, writable: Boolean, capturable: Boolean,
            declared: Boolean = true, directOnly: Boolean = false,
        ) {
            scopes.last() += VarInfo(name, ty, writable, capturable, declared, directOnly)
        }

        /** 可见绑定;lambda 内只剩可捕获的(val)绑定;回调形参只在函数体(非 lambda 内)可见。 */
        fun vars(): List<VarInfo> {
            val all = scopes.flatten()
            val visible = if (lambdas.isEmpty()) all.filter { !it.directOnly } else all.filter { it.capturable && !it.directOnly }
            // hidden:本次调用里被 inout 实参写回的绑定——其余实参一律不得读写(字段/下标/
            // Map 读取也算读:同一绑定不能在多个实参中同时读写)。
            return visible.filter { it.name !in hidden }
        }

        /** 当前函数体里可直接调用的回调形参及其调用签名(形参名无关紧要,只取类型)。 */
        fun callbackFns(): List<FnInfo> {
            if (lambdas.isNotEmpty()) return emptyList()
            return scopes.flatten().filter { it.directOnly }.map { v ->
                val ft = v.ty as FunTy
                FnInfo(
                    v.name, act = ft.act,
                    params = ft.params.mapIndexed { i, t -> Param("a$i", t) },
                    ret = if (ft.ret is UnitTy) RetUnit else RetVal(ft.ret),
                )
            }
        }

        fun visible(ty: Ty) = vars().filter { it.ty == ty }
        fun inLambda() = lambdas.isNotEmpty()
        fun curLambda() = lambdas.last()

        /** 无效果语境:fun 函数体,或 fun(...) 回调/纯 lambda 的体内。 */
        val pure: Boolean get() = !fn.act || (lambdas.lastOrNull()?.pure ?: false)
    }

    // ====================== 程序与函数 ======================

    fun genProgram(): String {
        // 幂等:同一实例重复调用不累积声明。
        seq = 0
        structs.clear()
        variants.clear()
        errVariants.clear()
        fns.clear()
        consts.clear()
        declareTypes()
        declareFns()
        val sb = StringBuilder()
        sb.append("// compile-fuzz generated program\n")
        for (s in structs) {
            val head = (if (s.identity) "identity " else "") + "struct ${s.name}"
            if (chance(20)) {
                sb.append(head).append(" { ").append(s.fields.joinToString(", ") { "${it.first}: ${it.second.name}" }).append(" }\n")
            } else {
                sb.append(head).append(" {\n")
                for ((n, t) in s.fields) sb.line("    ", "$n: ${t.name},")
                sb.append("}\n")
            }
        }
        for (v in variants + errVariants) {
            val members = v.members.map { it.name + (it.payload?.let { p -> "(${p.name})" } ?: "") }
            if (chance(20)) {
                sb.append("variant ${v.name} { ").append(members.joinToString(", ")).append(" }\n")
            } else {
                sb.append("variant ${v.name} {\n")
                members.forEach { sb.line("    ", "$it,") }
                sb.append("}\n")
            }
        }
        // 顶层常量:省略类型(按梯子即 i32)与带类型两种;后声明的函数可引用。
        if (chance(70)) {
            val n = fresh("c")
            sb.line("", "val $n = ${rng.nextInt(0, 11)}")
            consts += n to I32
        }
        if (chance(60)) {
            val n = fresh("c")
            val t = ints.pick()
            sb.line("", "val $n: ${t.name} = ${intLit(t)}")
            consts += n to t
        }
        if (chance(40)) {
            val n = fresh("c")
            sb.line("", "val $n = \"${strPool.pick()}\"")
            consts += n to StrTy
        }
        if (chance(30)) {
            val n = fresh("c")
            sb.line("", "val $n = true")
            consts += n to BoolTy
        }
        for ((_, text) in helperBodies) sb.append(text)
        sb.append("fun idf[T](x: T) -> T = x\n")
        for (f in fns.drop(helperBodies.size)) genFunction(f, sb)
        genMain(sb)
        return sb.toString()
    }

    private fun retText(ret: Ret): String = when (ret) {
        RetUnit -> ""
        is RetVal -> " -> ${ret.ty.name}"
        is RetOr -> " -> ${ret.ok.name} or ${ret.err.name}"
    }

    private fun genFunction(f: FnInfo, sb: StringBuilder) {
        sb.append(if (f.act) "act " else "fun ").append(f.name).append('(')
        sb.append(f.params.joinToString(", ") {
            when (it.kind) {
                PKind.INOUT -> "inout "
                PKind.VAR -> "var "
                PKind.VAL -> ""
            } + "${it.name}: ${it.ty.name}"
        })
        sb.append(')').append(retText(f.ret)).append(" {\n")
        val c = BodyCtx(f)
        c.push()
        for (p in f.params) {
            c.declare(p.name, p.ty, writable = p.kind != PKind.VAL, capturable = p.kind == PKind.VAL, directOnly = p.callback)
        }
        val terminated = genStmts(c, sb, "    ", 3, 1, 4)
        genTail(c, sb, terminated)
        c.pop()
        sb.append("}\n")
    }

    private fun genMain(sb: StringBuilder) {
        val unit = chance(30)
        val main = FnInfo("main", act = true, params = emptyList(), ret = if (unit) RetUnit else RetVal(I32))
        sb.append("act main()").append(if (unit) "" else " -> i32").append(" {\n")
        val c = BodyCtx(main)
        c.push()
        val terminated = genStmts(c, sb, "    ", 3, 2, 5)
        if (!terminated && !unit) sb.line("    ", "return 0'i32")
        genTail(c, sb, terminated)
        c.pop()
        sb.append("}\n")
    }

    /** 函数尾:非 Unit 返回补显式 return(或双臂跳转落尾——"缺 return 家族"的对照形态)。 */
    private fun genTail(c: BodyCtx, sb: StringBuilder, terminated: Boolean) {
        if (terminated) return
        when (val ret = c.fn.ret) {
            RetUnit -> if (chance(30)) sb.line("    ", "return")
            is RetVal -> if (ret.ty is ResultTy) {
                sb.line("    ", "return " + expr(c, ret.ty, 2, "    ", noPseudo = false))
            } else if (chance(15)) {
                val cond = pureBool(c, "    ")
                sb.line("    ", "if $cond {")
                sb.line("        ", "return " + expr(c, ret.ty, 1, "        ", noPseudo = false))
                sb.line("    ", "} else {")
                sb.line("        ", "return " + expr(c, ret.ty, 1, "        ", noPseudo = false))
                sb.line("    ", "}")
            } else {
                sb.line("    ", "return " + expr(c, ret.ty, 2, "    ", noPseudo = false))
            }
            is RetOr -> if (chance(20)) {
                sb.line("    ", "fail " + variantLit(c, ret.err))
            } else {
                sb.line("    ", "return " + expr(c, ret.ok, 2, "    ", noPseudo = false))
            }
        }
    }

    // ====================== 语句 ======================

    /** 每个函数体的语句预算(防生成爆炸)。 */
    private val maxStmts = 48

    /**
     * 花括号块沿一条路径的嵌套上限。生成爆炸之外还有一个解析器侧的已知问题:
     * `if/while/for/match cond {` 里 cond 后的 `{` 既是控制结构的块、也可能是
     * cond 的尾随 lambda,门控谓词 braceAllowed() 在 SLL 预测中不求值,这个
     * 歧义要模拟到块结束才消解;头部嵌套时单次预测的代价按层数指数增长
     * (值位嵌套 if 约 2.7 倍/层:7 层约 1s,9 层约 15s,带花括号条件 7 层
     * 即内存溢出;语句位嵌套较缓)。上限内的种子都在亚秒级;解析器修复后
     * 可放开——[CompileFuzzTest] 的看门狗会把超标种子判红。
     */
    private val maxBraceDepth = 6

    private inline fun <T> braces(c: BodyCtx, block: () -> T): T {
        c.braceDepth++
        return try {
            block()
        } finally {
            c.braceDepth--
        }
    }

    /** 表达式块(计入花括号深度与表达式块计数)。 */
    private inline fun <T> exprBlock(c: BodyCtx, block: () -> T): T {
        c.exprBlocks++
        return try {
            braces(c) { block() }
        } finally {
            c.exprBlocks--
        }
    }

    /**
     * 块尾值行。行首不能是 `(`:括号之内(lambda 实参、`(if …)`、调用实参)的换行
     * 不终止"表达式后跟 `(`"的解析,`val x = g(a)` 的下一行 `(a + 1)` 会被当成
     * `g(a)(a + 1)`(语法:只能调用函数…)。带括号开头的尾值先绑定到临时名。
     */
    /**
     * 作二元运算的操作数/内建实参的表达式文本。带 `or` 的调用表达式必须整体加括号:
     * `a == f(x) or (0)` 按优先级解析成 `(a == f(x)) or (0)`;多行 `or { }` 块更是
     * 直接报"裸块被拒绝"。已以括号开头的文本(if/match 控制表达式、括号分组)原样。
     */
    private fun operand(text: String): String =
        if (!text.startsWith("(") && (text.contains(" or ") || text.contains('\n'))) "($text)" else text

    private fun StringBuilder.tailLine(ind: String, text: String, ty: Ty): StringBuilder {
        if (!text.startsWith("(")) return line(ind, text)
        // 临时名带类型标注:无标注时发散表达式(全分支跳转的 if/match)绑出来的名字
        // 不是目标类型,后续使用全部错位;标注后它就是目标类型的普通绑定。
        // mut 盒例外:注解位 `mut[T]` 是非局部盒的声明,而 fun 里 mut(v) 建的是局部盒
        // (带注解即"局部 mut 盒不可逃逸");无注解时类型随初值推断,fun/act 都合法。
        val t = fresh("t")
        val decl = if (ty is UnitTy || ty is MutTy) "val $t = " else "val $t: ${ty.name} = "
        line(ind, decl + text)
        return line(ind, t)
    }

    /**
     * 语句序列。返回是否被无条件跳转终结(其后不再生成)。
     * 括号之内(表达式块里)块的第一条语句不能是赋值:`{` 后紧跟 `name = …` 会被
     * 解析成 lambda 参数表(诊断是莫名的"未定义的类型")。
     */
    private fun genStmts(c: BodyCtx, sb: StringBuilder, ind: String, depth: Int, lo: Int, hi: Int): Boolean {
        val n = rng.nextInt(lo, hi + 1)
        val noAssignFirst = c.exprBlocks > 0
        for (i in 0 until n) {
            if (c.stmts >= maxStmts) break
            if (genStmt(c, sb, ind, depth, allowAssign = !(noAssignFirst && i == 0))) return true
        }
        return false
    }

    /** 块 = 作用域内的语句序列 + 可选尾值(计入花括号嵌套深度)。 */
    private fun genBlock(c: BodyCtx, sb: StringBuilder, ind: String, depth: Int, value: Ty?, lo: Int = 1, hi: Int = 3): Boolean =
        braces(c) { genBlockCore(c, sb, ind, depth, value, lo, hi) }

    private fun genBlockCore(c: BodyCtx, sb: StringBuilder, ind: String, depth: Int, value: Ty?, lo: Int, hi: Int): Boolean {
        c.push()
        val terminated = try {
            val t = genStmts(c, sb, ind, depth, lo, hi)
            if (value != null && !t) sb.tailLine(ind, expr(c, value, 2, ind), value)
            t
        } finally {
            c.pop()
        }
        return terminated
    }

    private fun genStmt(c: BodyCtx, sb: StringBuilder, ind: String, depth: Int, allowAssign: Boolean = true): Boolean {
        c.stmts++
        val opts = ArrayList<Pair<Int, () -> Boolean>>()
        opts += 6 to { bindVal(c, sb, ind); false }
        if (!c.inLambda()) opts += 3 to { bindVar(c, sb, ind); false }
        val writable = c.vars().filter { it.writable }
        if (allowAssign && (writable.isNotEmpty() || (!c.pure && c.vars().any { it.ty is StructTy && it.ty.s.identity }))) {
            opts += 4 to { assign(c, sb, ind); false }
        }
        if (!c.pure) opts += 4 to { printStmt(c, sb, ind); false }
        opts += 3 to { stmtCallText(c, ind)?.let { sb.line(ind, it) }; false }
        if (depth > 0 && c.canOpenBrace()) {
            opts += 5 to { ifStmt(c, sb, ind, depth); false }
            // 逗号简写(语句位):臂是单条 Unit 或发散的表达式,不开新块。
            if (chance(40)) opts += 2 to { shortIf(c, sb, ind); false }
            opts += 4 to { sb.line(ind, genMatch(c, ind, null, depth)); false }
            if (c.lambdas.size < 2) opts += 3 to { lambdaStmt(c, sb, ind); false }
            if (depth > 1) {
                opts += 3 to { loop(c, sb, ind, depth); false }
            }
        }
        // 跳转:函数体/回调里的出口形态(函数体顶层略高权重)
        if (c.stmts > 1) jumpText(c, ind)?.let { j -> opts += (if (depth >= 3) 2 else 1) to { sb.line(ind, j); true } }
        if (orCallables(c).isNotEmpty()) opts += 3 to { resultStmt(c, sb, ind, depth); false }
        return choose(*opts.toTypedArray())
    }

    private fun bindableTypes(c: BodyCtx): List<Ty> = buildList {
        addAll(ints)
        addAll(ints)
        add(BoolTy)
        add(CharTy)
        add(F64Ty)
        add(F32Ty)
        add(StrTy)
        add(StrTy)
        valueStructs().forEach { add(StructTy(it)); add(StructTy(it)) }
        identityStructs().forEach { add(StructTy(it)) }
        variants.forEach { add(VariantTy(it)); add(VariantTy(it)) }
        add(ArrTy(ints.pick()))
        add(ArrTy(StrTy))
        valueStructs().firstOrNull()?.let { add(ArrTy(StructTy(it))) }
        add(TupleTy(listOf(ints.pick(), StrTy)))
        add(MapTy(listOf(I32, StrTy).pick(), if (chance(60)) StrTy else I32))
        add(FunTy(listOf(I32), I32, false))
        add(FunTy(listOf(I32, I32), I32, false))
        add(FunTy(emptyList(), I32, false))
        if (!c.inLambda()) {
            add(MutTy(I32))
            valueStructs().firstOrNull()?.let { add(MutTy(StructTy(it))) }
            add(ArrTy(ints.pick(), rng.nextInt(2, 4)))
        }
    }

    private fun bindVal(c: BodyCtx, sb: StringBuilder, ind: String) {
        val ty = bindableTypes(c).pick()
        val name = fresh("x")
        // 发散绑定(初值是全分支跳转的 if/match,值永不出现):必须带类型标注——
        // 无标注时绑定的类型不是目标类型。mut 盒不带标注(见 tailLine):发散形态不选它。
        val diverging = chance(8) && ty !is MutTy
        val annotated = diverging || (ty is ArrTy && ty.size != null)
        sb.append(ind).append("val ").append(name).append(if (annotated) ": ${ty.name}" else "").append(" = ")
        if (ty == I32 && chance(25)) {
            sb.line("", rng.nextInt(0, 11).toString())
            c.declare(name, ty, writable = false, capturable = true, declared = false)
        } else {
            sb.line("", expr(c, ty, 2, ind, diverging = diverging))
            c.declare(name, ty, writable = false, capturable = true)
        }
    }

    private fun bindVar(c: BodyCtx, sb: StringBuilder, ind: String) {
        val ty = choose<Ty>(
            4 to { ints.pick() },
            1 to { BoolTy },
            1 to { CharTy },
            2 to { StrTy },
            1 to { F64Ty },
            2 to { ArrTy(ints.pick()) },
            2 to { valueStructs().pickOrNull()?.let { StructTy(it) } ?: I32 },
            2 to { variants.pickOrNull()?.let { VariantTy(it) } ?: I32 },
            1 to { TupleTy(listOf(ints.pick(), I32)) },
            1 to { MapTy(I32, StrTy) },
        )
        val name = fresh("x")
        sb.line(ind, "var $name = " + expr(c, ty, 2, ind, noPseudo = true))
        c.declare(name, ty, writable = true, capturable = false)
    }

    private fun printableTy(): Ty = choose(
        3 to { I32 },
        2 to { ints.pick() },
        1 to { BoolTy },
        1 to { CharTy },
        3 to { StrTy },
        1 to { F64Ty },
        1 to { F32Ty },
    )

    private fun printStmt(c: BodyCtx, sb: StringBuilder, ind: String) {
        sb.line(ind, "print(" + expr(c, printableTy(), 2, ind) + ")")
    }

    private fun idxLeaf(c: BodyCtx): String {
        val v = c.visible(I32).pickOrNull()
        return if (v != null && chance(35)) v.name else "${rng.nextInt(0, 6)}'i32"
    }

    /** 赋值:整体/复合/字段链/下标/mut 盒/Map/并行(只走 Check 已支持的左值形态)。 */
    private fun assign(c: BodyCtx, sb: StringBuilder, ind: String) {
        val writable = c.vars().filter { it.writable }
        val declared = writable.filter { it.declared }
        if (declared.size >= 2 && c.exprBlocks == 0 && chance(18)) {
            // 并行赋值(目标显式定型;交换形态)
            val a = declared.pick()
            val b = declared.filter { it !== a }.pick()
            val swap = b.ty == a.ty && chance(50)
            val ra = if (swap) b.name else expr(c, a.ty, 1, ind, simple = true, noPseudo = true)
            val rb = if (swap) a.name else expr(c, b.ty, 1, ind, simple = true, noPseudo = true)
            sb.line(ind, "(${a.name}, ${b.name}) = ($ra, $rb)")
            return
        }
        // 身份 struct:任何句柄都可写字段(act 门已由选项条件保证)
        val identity = if (c.pure) null else c.vars().filter { it.ty is StructTy && it.ty.s.identity }.pickOrNull()
        if (identity != null && (writable.isEmpty() || chance(40))) {
            val (f, ft) = (identity.ty as StructTy).s.fields.pick()
            val compound = ft is IntTy && chance(40)
            // 复合赋值右值与字段同型(字面量带字段类型的后缀;整数运算不隐式提升)。
            val rhs = if (compound) "${rng.nextInt(1, 4)}'${(ft as IntTy).name}" else expr(c, ft, 1, ind, simple = true, noPseudo = false)
            sb.line(ind, if (compound) "${identity.name}.$f += $rhs" else "${identity.name}.$f = $rhs")
            return
        }
        val v = writable.pickOrNull() ?: return
        val t = v.ty
        when {
            t is MutTy -> sb.line(ind, "${v.name}[] = " + expr(c, t.elem, 2, ind, noPseudo = false))
            t is StructTy && chance(75) -> {
                val paths = fieldWritePaths(v)
                if (paths.isEmpty()) sb.line(ind, "${v.name} = " + expr(c, t, 2, ind, noPseudo = false))
                else {
                    val (path, ft) = paths.pick()
                    sb.line(ind, "$path = " + expr(c, ft, 1, ind, simple = true, noPseudo = false))
                }
            }
            t is ArrTy && chance(70) ->
                sb.line(ind, "${v.name}[${idxLeaf(c)}] = " + expr(c, t.elem, 1, ind, simple = true, noPseudo = false))
            t is MapTy && chance(70) ->
                sb.line(ind, "${v.name}[${keyLit(t.key)}] = " + expr(c, t.value, 1, ind, simple = true, noPseudo = false))
            (t is IntTy || t is F32Ty || t is F64Ty || t == StrTy) && chance(35) -> {
                val op = when (t) {
                    StrTy -> "+"
                    is IntTy -> listOf("+", "-", "*", "&", "|", "^", "<<", ">>").pick()
                    else -> listOf("+", "-", "*").pick()
                }
                // 循环移位(<<~ / ~>>)没有复合赋值。
                val shift = op == "<<" || op == ">>"
                val rhs = if (shift) "${rng.nextInt(0, (t as IntTy).width)}'i32" else nonZeroRhs(c, t)
                sb.line(ind, "${v.name} $op= $rhs")
            }
            else -> sb.line(ind, "${v.name} = " + expr(c, t, 2, ind, noPseudo = false))
        }
    }

    /** 复合赋值右值:变量或非零字面量(避开编译期除零)。 */
    private fun nonZeroRhs(c: BodyCtx, t: Ty): String {
        c.visible(t).pickOrNull()?.let { if (chance(60)) return it.name }
        return when (t) {
            is IntTy -> "${rng.nextInt(1, 4)}'${t.name}"
            StrTy -> "\"${strPool.pick()}\""
            F32Ty -> floatText() + "'f32"
            else -> floatText()
        }
    }

    /** 可写字段链(name.f / name.f.g / name.f[i])。 */
    private fun fieldWritePaths(v: VarInfo): List<Pair<String, Ty>> {
        val res = mutableListOf<Pair<String, Ty>>()
        val st = v.ty as StructTy
        for ((f, ft) in st.s.fields) {
            when {
                ft is StructTy && !ft.s.identity ->
                    for ((g, gt) in ft.s.fields) if (gt !is FunTy && gt !is MutTy) res += "${v.name}.$f.$g" to gt
                ft is ArrTy && ft.size == null && ft.elem !is FunTy ->
                    res += "${v.name}.$f[${rng.nextInt(0, 4)}'i32]" to ft.elem
                ft !is FunTy && ft !is MutTy -> res += "${v.name}.$f" to ft
            }
        }
        return res
    }

    private fun ifStmt(c: BodyCtx, sb: StringBuilder, ind: String, depth: Int) {
        sb.line(ind, "if " + pureBool(c, ind) + " {")
        genBlock(c, sb, ind + "    ", depth - 1, null)
        sb.append(ind).append("}")
        when {
            chance(55) -> {
                sb.append(" else {\n")
                genBlock(c, sb, ind + "    ", depth - 1, null)
                sb.line(ind, "}")
            }
            chance(30) -> {
                sb.append(" else if ").append(pureBool(c, ind)).append(" {\n")
                genBlock(c, sb, ind + "    ", depth - 1, null)
                sb.line(ind, "}")
            }
            else -> sb.append('\n')
        }
    }

    /**
     * 逗号简写 if(语句位):`if c, a` / `if c, a else b`。臂是单条 Unit 或发散的表达式
     * (Unit 调用、print、跳转),书写上分隔符 `,` 与 `else` 两侧不换行——臂里的尾随
     * lambda 可以是多行的,闭合的 `}` 与其后的 `else` 同行。
     */
    private fun shortIf(c: BodyCtx, sb: StringBuilder, ind: String) {
        fun arm(): String? =
            if (chance(25)) jumpText(c, ind) else unitCallText(c, ind) ?: if (c.pure) null else "print(" + expr(c, printableTy(), 1, ind, simple = true) + ")"
        val then = arm() ?: return
        sb.append(ind).append("if ").append(pureBool(c, ind)).append(", ").append(then)
        if (chance(50)) arm()?.let { sb.append(" else ").append(it) }
        sb.append('\n')
    }

    private fun loop(c: BodyCtx, sb: StringBuilder, ind: String, depth: Int) {
        val label = if (chance(30)) fresh("l") else ""
        val pre = if (label.isEmpty()) "" else "$label@"
        val name = fresh("i")
        val arr = c.vars().filter { it.ty is ArrTy }.pickOrNull()
        val str = c.vars().filter { it.ty == StrTy }.pickOrNull()
        val header: String
        val elemTy: Ty?
        when (rng.nextInt(3)) {
            0 -> {
                header = "$pre while ${pureBool(c, ind)} {"
                elemTy = null
            }
            1 -> {
                val a = rng.nextInt(0, 4)
                header = "$pre for $name in $a..${a + rng.nextInt(1, 5)} {"
                elemTy = I32
            }
            else -> if (arr != null && chance(70)) {
                header = "$pre for $name in ${arr.name} {"
                elemTy = (arr.ty as ArrTy).elem
            } else if (str != null) {
                header = "$pre for $name in ${str.name} {"
                elemTy = CharTy
            } else {
                val t = ints.pick()
                val a = rng.nextInt(0, 5)
                val b = rng.nextInt(0, 5)
                header = "$pre for $name in #[${a}'${t.name}, ${b}'${t.name}] {"
                elemTy = t
            }
        }
        sb.line(ind, header)
        c.push()
        // for 的循环变量在语言里是 var 绑定:lambda 不能捕获。
        if (elemTy != null) c.declare(name, elemTy, writable = false, capturable = false)
        c.loops.addLast(label)
        try {
            genBlock(c, sb, ind + "    ", depth - 1, null)
        } finally {
            c.loops.removeLast()
            c.pop()
        }
        sb.line(ind, "}")
    }

    // ====================== 跳转 ======================

    private fun failAllowed(c: BodyCtx): Boolean {
        val ret = c.fn.ret
        val carriesErr = ret is RetOr || (ret is RetVal && ret.ty is ResultTy)
        return carriesErr && (!c.inLambda() || c.curLambda().nonLocal)
    }

    private fun errVariant(c: BodyCtx): VariantInfo = when (val ret = c.fn.ret) {
        is RetOr -> ret.err
        is RetVal -> (ret.ty as ResultTy).err
        else -> errVariants.first()
    }

    /** 当前语境可用的跳转文本(无可用跳转返回 null)。 */
    private fun jumpText(c: BodyCtx, ind: String): String? {
        val opts = ArrayList<Pair<Int, () -> String>>()
        // 括号之内(表达式块里)的换行不终止"return 后跟表达式":裸 return 的下一行
        // 若是 `V.m(…) => …` 这类限定模式,会被粘成 return 的返回值。无值跳转在
        // 括号内写成显式 Unit(`return ()`),语义相同。
        val unitValue = if (c.exprBlocks > 0) " ()" else ""
        val nonLocal = !c.inLambda() || c.curLambda().nonLocal
        if (nonLocal) {
            opts += 3 to {
                val t = c.fn.valueTy
                if (t is UnitTy) "return$unitValue" else "return " + expr(c, t, 1, ind, simple = true, noPseudo = false)
            }
        }
        if (c.inLambda()) {
            opts += 3 to {
                val t = c.curLambda().ret
                if (t is UnitTy) "leave$unitValue" else "leave " + expr(c, t, 1, ind, simple = true)
            }
        }
        if (failAllowed(c)) opts += 2 to { "fail " + variantLit(c, errVariant(c)) }
        if (c.loops.isNotEmpty()) {
            opts += 2 to { if (chance(50)) "break" else "continue" }
            c.loops.filter { it.isNotEmpty() }.pickOrNull()?.let { l ->
                opts += 1 to { "${if (chance(50)) "break" else "continue"}@$l" }
            }
        }
        return if (opts.isEmpty()) null else choose(*opts.toTypedArray())
    }

    // ====================== 表达式 ======================

    /**
     * 类型指导的表达式生成。pure=条件位(无效果);simple=作二元操作数/默认值
     * (单行形态);noPseudo=false 允许整个表达式就是无后缀字面量——只在期望类型被
     * 位置强制定型的地方传 false(调用实参/return/赋值右值):无类型标注的绑定、
     * lambda 尾值、未带期望的 if/match 臂、块尾值里无后缀字面量按梯子凝固成 i32,
     * 与目标类型错位(块尾值经临时名绑定时期望链也会断),所以复合表达式的内部一律
     * 带类型。
     *
     * 返回的文本可直接作操作数:match/if 开头的多行控制表达式带括号
     * (`a == match x {` 不合法)。
     */
    private fun expr(
        c: BodyCtx, ty: Ty, d: Int, ind: String,
        pure: Boolean = false, simple: Boolean = false, noPseudo: Boolean = true,
        diverging: Boolean = false,
    ): String {
        val opts = ArrayList<Pair<Int, () -> String>>()
        c.visible(ty).takeIf { it.isNotEmpty() }?.let { vs -> opts += 5 to { vs.pick().name } }
        consts.filter { it.second == ty }.pickOrNull()?.let { opts += 1 to { it.first } }
        opts += 3 to { literal(c, ty, ind, noPseudo, pure) }
        if (d > 0) {
            callCandidates(c, ty, pure || c.pure).takeIf { it.isNotEmpty() }?.let { cs ->
                opts += 3 to { val cd = cs.pick(); callExpr(c, cd, d - 1, ind, pure, simple) }
            }
            if (!simple && c.canOpenBrace()) {
                opts += 2 to { ifExpr(c, ty, d - 1, ind, pure, diverging) }
                opts += 2 to { genMatch(c, ind, ty, 2, d - 1, pure, diverging = diverging) }
                if (!pure) opts += 1 to { runValue(c, ty, d - 1, ind) }
            }
            when (ty) {
                is IntTy -> {
                    opts += 3 to { intArith(c, ty, d - 1, ind, pure, simple) }
                    opts += 1 to { elemRead(c, ty) ?: fieldRead(c, ty) ?: intLit(ty) }
                    opts += 1 to { unaryInt(c, ty, ind, pure) ?: intLit(ty) }
                    opts += 1 to { castExpr(c, ty) ?: intLit(ty) }
                    opts += 1 to { numericBuiltin(c, ty, d - 1, ind, pure, simple) ?: intLit(ty) }
                    opts += 1 to { mapRead(c, ty) ?: intLit(ty) }
                    opts += 1 to { "idf(${leaf(c, ty, ind, pure)})" }
                }
                BoolTy -> {
                    opts += 4 to { compare(c, ind, pure, simple) }
                    opts += 3 to { logic(c, ind) }
                    opts += 1 to { "!(${operand(expr(c, BoolTy, 0, ind, pure = true, simple = true))})" }
                    opts += 2 to { eqExpr(c, ind, simple) }
                    opts += 1 to { predicate(c, ind) ?: (if (chance(50)) "true" else "false") }
                }
                CharTy -> opts += 1 to { elemRead(c, ty) ?: "'${charPool.pick()}" }
                F32Ty, F64Ty -> opts += 2 to { floatArith(c, ty, d - 1, ind, pure, simple) }
                StrTy -> {
                    opts += 3 to { "(${leaf(c, StrTy, ind, pure)} + ${operand(expr(c, StrTy, d - 1, ind, pure, simple))})" }
                    opts += 3 to { strBuiltin(c, ind, pure, simple) }
                    opts += 1 to { mapRead(c, ty) ?: "\"${strPool.pick()}\"" }
                    opts += 1 to { elemRead(c, ty) ?: fieldRead(c, ty) ?: "\"${strPool.pick()}\"" }
                }
                is ArrTy -> {
                    opts += 2 to { arrBuiltin(c, ty, d - 1, ind, pure, simple) ?: literal(c, ty, ind, true, pure) }
                    opts += 1 to { elemRead(c, ty) ?: fieldRead(c, ty) ?: literal(c, ty, ind, true, pure) }
                }
                is MapTy -> opts += 2 to { literal(c, ty, ind, true, pure) }
                else -> opts += 1 to { elemRead(c, ty) ?: fieldRead(c, ty) ?: literal(c, ty, ind, true, pure) }
            }
        }
        val text = choose(*opts.toTypedArray())
        return if (text.startsWith("match ") || text.startsWith("if ")) "($text)" else text
    }

    /** 叶子:可见变量或带类型的字面量。 */
    private fun leaf(c: BodyCtx, ty: Ty, ind: String, pure: Boolean = false): String {
        c.visible(ty).pickOrNull()?.let { if (chance(45)) return it.name }
        return literal(c, ty, ind, noPseudo = true, pure = pure)
    }

    private fun intValue(ty: IntTy): Long {
        val pool = mutableListOf(0L, 1L, 2L, 3L, 5L, 10L)
        if (ty.signed) { pool += -1L; pool += -2L }
        if (chance(12)) pool += ty.max
        if (ty.signed && ty.width <= 32 && chance(6)) pool += ty.min
        return pool.pick()
    }

    private fun intLit(ty: IntTy, noPseudo: Boolean = true): String {
        val v = intValue(ty)
        val untyped = !noPseudo && v in 0..10 && chance(40)
        return when {
            untyped -> v.toString()
            v < 0 -> "($v'${ty.name})"
            else -> "$v'${ty.name}"
        }
    }

    private fun floatText() = "${rng.nextInt(0, 9)}.${rng.nextInt(0, 10)}"

    private fun keyLit(t: Ty): String = when (t) {
        is IntTy -> intLit(t)
        StrTy -> "\"${strPool.pick()}\""
        else -> "true"
    }

    private fun patternLit(t: Ty): String = when (t) {
        is IntTy -> rng.nextInt(0, 6).toString()
        CharTy -> "'${charPool.pick()}"
        else -> if (chance(50)) "true" else "false"
    }

    private fun arrLit(c: BodyCtx, t: ArrTy): String {
        val n = t.size ?: rng.nextInt(1, 4)
        return "#[${(0 until n).joinToString(", ") { leaf(c, t.elem, "") }}]"
    }

    private fun structLit(c: BodyCtx, s: StructInfo): String =
        "${s.name}#{ ${s.fields.joinToString(", ") { "${it.first}: ${leaf(c, it.second, "")}" }} }"

    private fun variantLit(c: BodyCtx, v: VariantInfo): String {
        val m = v.members.pick()
        return v.name + "." + m.name + (m.payload?.let { "(${leaf(c, it, "")})" } ?: "")
    }

    private fun mapLit(c: BodyCtx, t: MapTy): String {
        val k0 = rng.nextInt(0, 5)
        val entries = (0 until rng.nextInt(1, 3)).joinToString(", ") { i ->
            val k = if (t.key is IntTy) "${k0 + i}'${t.key.name}" else "\"k$i\""
            "$k: ${leaf(c, t.value, "")}"
        }
        return "#{$entries}"
    }

    /** 字面量/构造。 */
    private fun literal(c: BodyCtx, ty: Ty, ind: String, noPseudo: Boolean, pure: Boolean): String = when (ty) {
        is IntTy -> intLit(ty, noPseudo)
        BoolTy -> if (chance(50)) "true" else "false"
        CharTy -> "'${charPool.pick()}"
        F32Ty -> floatText() + "'f32"
        F64Ty -> floatText()
        StrTy -> "\"${strPool.pick()}\""
        is ArrTy -> arrLit(c, ty)
        is StructTy -> structLit(c, ty.s)
        is VariantTy -> variantLit(c, ty.v)
        is ResultTy -> if (chance(70)) "Result.ok(${leaf(c, ty.ok, ind, pure)})" else "Result.err(${variantLit(c, ty.err)})"
        // fun/纯 lambda 里创建的 mut 盒是局部盒(不可逃逸:返回/传参/存储都是诊断)——
        // 纯语境只引用已有的共享盒(act 语境创建的)。
        is MutTy -> c.visible(ty).pickOrNull()?.name ?: "mut(${leaf(c, ty.elem, ind, pure)})"
        is TupleTy -> ty.elems.joinToString(", ", "(", ")") { leaf(c, it, ind, pure) }
        is MapTy -> mapLit(c, ty)
        // 函数值的颜色跟随类型:fun(...) 位的 lambda 必须无效果(act 函数值不能用于 fun 位置)。
        is FunTy -> lambdaText(c, ty, ind, trailing = false, pure = pure || !(ty as FunTy).act, inline = true)
        UnitTy -> "()"
    }

    // ----- 整数 -----

    private fun intArith(c: BodyCtx, ty: IntTy, d: Int, ind: String, pure: Boolean, simple: Boolean): String {
        val a = operand(expr(c, ty, d, ind, pure, simple, noPseudo = true))
        return when (rng.nextInt(10)) {
            in 0..5 -> {
                val op = listOf("+", "-", "*", "&", "|", "^").pick()
                "($a $op ${operand(expr(c, ty, d, ind, pure, simple))})"
            }
            6 -> "($a ${if (chance(50)) "/" else "%"} ${nonZeroRhs(c, ty)})"
            else -> "($a ${listOf("<<", ">>", "<<~", "~>>").pick()} ${rng.nextInt(0, ty.width)}'i32)"
        }
    }

    private fun unaryInt(c: BodyCtx, ty: IntTy, ind: String, pure: Boolean): String {
        val a = expr(c, ty, 0, ind, pure, simple = true, noPseudo = true)
        return if (ty.signed && chance(50)) "(-$a)" else "(!$a)"
    }

    /** 值保持拓宽(as)、规范化收缩(to)、可失败收缩(as?)。 */
    private fun castExpr(c: BodyCtx, ty: IntTy): String? {
        val from = c.vars().map { it.name to it.ty }.filter { it.second is IntTy && it.second != ty }
        val (n, f) = from.pickOrNull() ?: return null
        f as IntTy
        return when {
            f.width < ty.width && (f.signed == ty.signed || !f.signed) -> "($n as ${ty.name})"
            f.width > ty.width && chance(70) -> "($n to ${ty.name})"
            f.width > ty.width -> "($n as? ${ty.name} or ${intLit(ty)})"
            else -> null
        }
    }

    private fun numericBuiltin(c: BodyCtx, ty: IntTy, d: Int, ind: String, pure: Boolean, simple: Boolean): String? = when (rng.nextInt(5)) {
        0 -> if (ty == I32) "len(${strOrArr(c)})" else null
        1 -> if (ty == I32) "codepoint(${expr(c, CharTy, 0, ind, pure, simple = true)})" else null
        2 -> "abs(${operand(expr(c, ty, d, ind, pure, simple, noPseudo = true))})"
        3 -> "min(${operand(expr(c, ty, d, ind, pure, simple, noPseudo = true))}, ${operand(expr(c, ty, d, ind, pure, simple))})"
        else -> "max(${operand(expr(c, ty, d, ind, pure, simple, noPseudo = true))}, ${operand(expr(c, ty, d, ind, pure, simple))})"
    }

    private fun strOrArr(c: BodyCtx): String =
        c.vars().filter { it.ty == StrTy || it.ty is ArrTy }.pickOrNull()?.name ?: "\"${strPool.pick()}\""

    // ----- bool -----

    private fun compare(c: BodyCtx, ind: String, pure: Boolean, simple: Boolean): String {
        val numeric = c.vars().map { it.ty }.filter { it is IntTy || it is F32Ty || it is F64Ty }.distinct()
        val t = numeric.pickOrNull() ?: listOf(I32, F64Ty).pick()
        val op = listOf("<", "<=", ">", ">=", "==", "!=").pick()
        return "(${operand(expr(c, t, 1, ind, pure, simple, noPseudo = true))} $op ${operand(expr(c, t, 1, ind, pure, simple))})"
    }

    private fun eqExpr(c: BodyCtx, ind: String, simple: Boolean): String {
        val tys = c.vars().map { it.ty }.filter {
            it == StrTy || it == CharTy || it == BoolTy || it is ArrTy ||
                (it is StructTy && !it.s.identity) || it is VariantTy || it is F64Ty
        }.distinct()
        val t = tys.pickOrNull() ?: if (chance(50)) StrTy else CharTy
        val op = if (chance(60)) "==" else "!="
        return "(${operand(expr(c, t, 1, ind, simple = simple, noPseudo = true))} $op ${operand(expr(c, t, 1, ind, simple = simple))})"
    }

    private fun logic(c: BodyCtx, ind: String): String {
        val op = if (chance(50)) "&&" else "||"
        return "(${pureBool(c, ind, 0)}) $op (${pureBool(c, ind, 0)})"
    }

    private fun predicate(c: BodyCtx, ind: String): String {
        val maps = c.vars().filter { it.ty is MapTy }
        val ids = c.vars().filter { it.ty is StructTy && it.ty.s.identity }
        val options = ArrayList<Pair<Int, () -> String>>()
        options += 3 to {
            "${listOf("contains", "starts_with", "ends_with").pick()}(${expr(c, StrTy, 0, ind, simple = true)}, ${expr(c, StrTy, 0, ind, simple = true)})"
        }
        options += 1 to { "is_ascii(${expr(c, CharTy, 0, ind, simple = true)})" }
        maps.pickOrNull()?.let { options += 1 to { "has(${it.name}, ${keyLit((it.ty as MapTy).key)})" } }
        val samePair = ids.map { a -> a to ids.filter { it.ty == a.ty } }.firstOrNull { it.second.isNotEmpty() }
        samePair?.let { (a, bs) -> options += 1 to { "same(${a.name}, ${bs.pick().name})" } }
        return choose(*options.toTypedArray())
    }

    /** 条件位:无效果(短路效果门)。 */
    private fun pureBool(c: BodyCtx, ind: String, d: Int = 1): String {
        val e = expr(c, BoolTy, d, ind, pure = true)
        return if (e.startsWith("(")) e else if (e.startsWith("run ") || e.startsWith("lambda ")) "($e)" else e
    }

    // ----- string / float / array / map -----

    private fun strBuiltin(c: BodyCtx, ind: String, pure: Boolean, simple: Boolean): String {
        val s = { expr(c, StrTy, 0, ind, pure, simple = true) }
        return when (rng.nextInt(6)) {
            0 -> "substr(${s()}, ${idxLeaf(c)}, ${rng.nextInt(0, 4)}'i32)"
            1 -> "${listOf("upper", "lower", "trim").pick()}(${s()})"
            2 -> "str(${expr(c, CharTy, 0, ind, pure, simple = true)})"
            3 -> "(${leaf(c, StrTy, ind, pure)} + ${operand(expr(c, StrTy, 0, ind, pure, simple = true))})"
            4 -> "str(chr(${expr(c, I32, 0, ind, pure, simple = true)} + ${rng.nextInt(65, 91)}'i32))"
            else -> "(${leaf(c, StrTy, ind, pure)} + ${leaf(c, StrTy, ind, pure)})"
        }
    }

    private fun floatArith(c: BodyCtx, ty: Ty, d: Int, ind: String, pure: Boolean, simple: Boolean): String {
        val a = operand(expr(c, ty, d, ind, pure, simple))
        return "($a ${listOf("+", "-", "*").pick()} ${operand(expr(c, ty, d, ind, pure, simple))})"
    }

    private fun arrBuiltin(c: BodyCtx, t: ArrTy, d: Int, ind: String, pure: Boolean, simple: Boolean): String? {
        if (t.size != null) return null
        val a = { leaf(c, t, ind, pure) }
        return when (rng.nextInt(3)) {
            0 -> "push(${a()}, ${expr(c, t.elem, d, ind, pure, simple)})"
            1 -> "slice(${a()}, ${idxLeaf(c)}, ${rng.nextInt(0, 4)}'i32)"
            else -> "concat(${a()}, ${a()})"
        }
    }

    /** Map 读取带兜底:`m[k] or 兜底`——产出的是**值类型**的表达式(此前挂在"要一个 Map
     *  类型表达式"的选项下,实参位/绑定位一律类型不匹配,Map 读取从未真正生成过)。 */
    private fun mapRead(c: BodyCtx, valueType: Ty): String? {
        val v = c.vars().filter { it.ty is MapTy && it.ty.value == valueType }.pickOrNull() ?: return null
        val t = v.ty as MapTy
        return "(${v.name}[${keyLit(t.key)}] or ${literal(c, t.value, "", true, false)})"
    }

    // ----- 读取:x.f / x.f.g / x.v1 / x[i] -----

    private fun fieldRead(c: BodyCtx, ty: Ty): String? {
        val res = mutableListOf<String>()
        for (v in c.vars()) {
            when (val t = v.ty) {
                is StructTy -> for ((f, ft) in t.s.fields) {
                    if (ft == ty) res += "${v.name}.$f"
                    if (ft is StructTy && !ft.s.identity) ft.s.fields.filter { it.second == ty }.forEach { res += "${v.name}.$f.${it.first}" }
                }
                is TupleTy -> t.elems.forEachIndexed { i, e -> if (e == ty) res += "${v.name}.v${i + 1}" }
                else -> Unit
            }
        }
        return res.pickOrNull()
    }

    private fun elemRead(c: BodyCtx, ty: Ty): String? {
        val res = mutableListOf<String>()
        for (v in c.vars()) {
            when (val t = v.ty) {
                is ArrTy -> if (t.elem == ty) res += "${v.name}[${idxLeaf(c)}]"
                StrTy -> if (ty == CharTy) res += "${v.name}[${idxLeaf(c)}]"
                is StructTy -> for ((f, ft) in t.s.fields) if (ft is ArrTy && ft.elem == ty) res += "${v.name}.$f[${idxLeaf(c)}]"
                else -> Unit
            }
        }
        return res.pickOrNull()
    }

    // ----- if / run 块值 -----

    private fun ifExpr(c: BodyCtx, ty: Ty, d: Int, ind: String, pure: Boolean, diverging: Boolean): String {
        val sb = StringBuilder()
        val cond = pureBool(c, ind)
        val inner = ind + "    "
        sb.append("(if $cond {\n")
        // 臂尾跳转:发散分支不参与分支统一(if 的类型取另一分支)。双分支全跳转的
        // 块值是 VoidNever——只在位置强制定型的地方合法(带类型标注的绑定),由
        // diverging 放行(值位发散的对照形态)。
        val bothJump = !pure && diverging && chance(40)
        val thenJump = if (bothJump || (!pure && chance(14))) jumpText(c, inner) else null
        exprBlock(c) {
            val thenText = if (thenJump != null) thenJump else expr(c, ty, d, inner, pure)
            sb.tailLine(inner, thenText, ty)
        }
        sb.append(ind).append("} else {\n")
        exprBlock(c) {
            val elseJump = when {
                bothJump -> if (chance(70)) jumpText(c, inner) else null
                !pure && thenJump == null && chance(14) -> jumpText(c, inner)
                else -> null
            }
            sb.tailLine(inner, if (elseJump != null) elseJump else expr(c, ty, d, inner, pure), ty)
        }
        sb.append(ind).append("})")
        return sb.toString()
    }

    private fun runValue(c: BodyCtx, ty: Ty, d: Int, ind: String, noPseudo: Boolean = true): String {
        val sb = StringBuilder("run {\n")
        val inner = ind + "    "
        c.runBlocks++
        val terminated = try {
            exprBlock(c) { genBlock(c, sb, inner, 2, null, 1, 2) }
        } finally {
            c.runBlocks--
        }
        // run 块是内建调用的 lambda 实参:末语句是跳转时块类型是 Unit(不是发散的
        // VoidNever),作值位就与目标类型不符——尾值必须在(跳转之后的是死代码)。
        if (!terminated || ty !is UnitTy) sb.tailLine(inner, expr(c, ty, d, inner), ty)
        sb.append(ind).append("}")
        return sb.toString()
    }

    // ====================== 调用 ======================

    /** 返回形态:plain(直接用)/or(须立即处理)/result(as Result 取普通结果)。 */
    private enum class Form { PLAIN, OR, RESULT }

    private class Candidate(val fn: FnInfo, val form: Form) {
        val ty: Ty
            get() = when (form) {
                Form.PLAIN -> fn.valueTy
                Form.OR -> (fn.ret as RetOr).ok
                Form.RESULT -> fn.ret.let { r -> ResultTy((r as RetOr).ok, r.err) }
            }
    }

    private fun FnInfo.satisfiable(c: BodyCtx, pure: Boolean): Boolean {
        if (pure && (act || params.any { it.kind == PKind.INOUT })) return false
        val used = HashSet<String>()
        for (p in params) {
            if (p.kind == PKind.INOUT) {
                val v = c.vars().filter { it.writable && it.ty == p.ty && it.name !in used }.pickOrNull() ?: return false
                used += v.name
            }
        }
        return true
    }

    private fun candidates(c: BodyCtx, pure: Boolean, want: Ty?): List<Candidate> {
        val res = mutableListOf<Candidate>()
        for (fn in fns + c.callbackFns()) {
            if (!fn.satisfiable(c, pure)) continue
            when (val ret = fn.ret) {
                RetUnit -> if (want == null || want is UnitTy) res += Candidate(fn, Form.PLAIN)
                is RetVal -> if (want == null || ret.ty == want) res += Candidate(fn, Form.PLAIN)
                is RetOr -> {
                    if (want == null || ret.ok == want) res += Candidate(fn, Form.OR)
                    if (want is ResultTy && want.ok == ret.ok && want.err == ret.err) res += Candidate(fn, Form.RESULT)
                }
            }
        }
        return res
    }

    private fun callCandidates(c: BodyCtx, ty: Ty, pure: Boolean): List<Candidate> = candidates(c, pure, ty)

    /** 实参生成(inout 位先占,其余实参生成期间屏蔽被写回的绑定)。 */
    private fun argsFor(c: BodyCtx, fn: FnInfo, d: Int, ind: String, pure: Boolean, simple: Boolean, dropLast: Boolean): List<String>? {
        val inout = HashMap<Int, VarInfo>()
        for ((i, p) in fn.params.withIndex()) {
            if (p.kind == PKind.INOUT) {
                val taken = inout.values.map { it.name }.toSet()
                val v = c.vars().filter { it.writable && it.ty == p.ty && it.name !in taken }.pickOrNull() ?: return null
                inout[i] = v
            }
        }
        val saved = HashSet(c.hidden)
        inout.values.forEach { c.hidden += it.name }
        try {
            val args = mutableListOf<String>()
            for ((i, p) in fn.params.withIndex()) {
                val last = i == fn.params.lastIndex
                when {
                    dropLast && last -> Unit
                    inout.containsKey(i) -> args += inout.getValue(i).name
                    p.callback -> args += callbackArg(c, p.ty as FunTy, ind, pure)
                    else -> args += expr(c, p.ty, d - 1, ind, pure, simple, noPseudo = false)
                }
            }
            return args
        } finally {
            c.hidden.clear()
            c.hidden += saved
        }
    }

    /** 非尾随位的回调实参:函数值变量 / 具名纯函数 / lambda 字面量。 */
    private fun callbackArg(c: BodyCtx, ft: FunTy, ind: String, pure: Boolean): String {
        val named = fns.filter {
            !it.act && it.params.none { pg -> pg.kind == PKind.INOUT } && it.params.map { pg -> pg.ty } == ft.params &&
                it.ret is RetVal && (it.ret as RetVal).ty == ft.ret
        }
        val options = ArrayList<Pair<Int, () -> String>>()
        c.visible(ft).pickOrNull()?.let { options += 3 to { it.name } }
        named.pickOrNull()?.let { options += 1 to { it.name } }
        options += 3 to { lambdaText(c, ft, ind, trailing = false, pure = c.pure || pure || !ft.act || chance(50), inline = false) }
        return choose(*options.toTypedArray())
    }

    /** 原始调用文本(可选尾随 lambda);实参无法满足返回 null。 */
    private fun rawCall(c: BodyCtx, fn: FnInfo, d: Int, ind: String, pure: Boolean, simple: Boolean): String? {
        val last = fn.params.lastOrNull()?.takeIf { it.callback }
        val trailing = !simple && last != null && chance(65) && c.lambdas.size < 2
        val args = argsFor(c, fn, d, ind, pure, simple, dropLast = trailing) ?: return null
        val head = fn.name + "(" + args.joinToString(", ") + ")"
        if (!trailing || last == null) return head
        val cb = last.ty as FunTy
        val lambda = lambdaText(c, cb, ind, trailing = true, pure = c.pure || pure || !cb.act || chance(50), inline = false)
        return head + " " + lambda
    }

    /** 调用表达式(含立即处理包装)。 */
    private fun callExpr(c: BodyCtx, cd: Candidate, d: Int, ind: String, pure: Boolean, simple: Boolean): String {
        val call = rawCall(c, cd.fn, d, ind, pure, simple) ?: return leaf(c, cd.ty, ind, pure)
        return wrapCall(c, cd, call, d, ind, pure, simple)
    }

    private fun wrapCall(c: BodyCtx, cd: Candidate, call: String, d: Int, ind: String, pure: Boolean, simple: Boolean): String {
        val ret = cd.fn.ret
        if (cd.form == Form.PLAIN) return call
        if (cd.form == Form.RESULT) return "($call as Result)"
        val r = ret as RetOr
        val sameErr = c.fn.ret is RetOr && (c.fn.ret as RetOr).err == r.err
        return when {
            simple -> "$call or (${expr(c, r.ok, d, ind, pure, simple = true, noPseudo = false)})"
            !c.inLambda() && sameErr && chance(25) -> if (!c.fn.act && chance(50)) call else "$call or fail"
            !pure && chance(30) -> {
                val sb = StringBuilder("$call or {\n")
                val inner = ind + "    "
                val terminated = exprBlock(c) { genBlock(c, sb, inner, 2, null, 1, 2) }
                if (!terminated) sb.tailLine(inner, expr(c, r.ok, d, inner, noPseudo = false), r.ok)
                sb.append(ind).append("}")
                sb.toString()
            }
            else -> "$call or (${expr(c, r.ok, d, ind, pure, simple = true, noPseudo = false)})"
        }
    }

    /**
     * 语句位调用文本:act 调用(结果可丢弃)或带 inout 实参的调用——纯 fun 的值
     * 丢弃是"结果未被使用"诊断,不进候选。无候选返回 null。
     */
    /** Unit 返回的调用文本(match 语句臂的裸臂体——臂是非 Unit 值即"结果未被使用");无候选返回 null。 */
    private fun unitCallText(c: BodyCtx, ind: String): String? =
        candidates(c, c.pure, UnitTy).pickOrNull()?.let { rawCall(c, it.fn, 2, ind, c.pure, simple = false) }

    private fun stmtCallText(c: BodyCtx, ind: String): String? {
        val cs = candidates(c, c.pure, null).filter { cd ->
            val fn = cd.fn
            val discardsResultOk = fn.ret is RetUnit || (fn.ret is RetVal && (fn.ret as RetVal).ty !is ResultTy)
            discardsResultOk && cd.form == Form.PLAIN &&
                (fn.params.any { it.kind == PKind.INOUT } || (fn.act && !c.pure))
        }
        val cd = cs.pickOrNull() ?: return null
        val call = rawCall(c, cd.fn, 2, ind, c.pure, simple = false) ?: return null
        // 非 Unit 的返回值经通配绑定丢弃:裸调用作块的尾语句时块值就不是 Unit
        // (语句位 if/match 臂、Unit 返回的 lambda 体都要求 Unit)。
        return if (cd.fn.ret is RetUnit) call else "val ${fresh("u")} = $call"
    }

    // ====================== lambda ======================

    /**
     * lambda 文本。trailing=尾随回调形态(无 lambda 关键字);inline=单行形态
     * (作字面量嵌在实参/字段里)。体按目标返回类型生成;存储的 lambda 只 leave。
     */
    private fun lambdaText(c: BodyCtx, ft: FunTy, ind: String, trailing: Boolean, pure: Boolean, inline: Boolean): String {
        if (inline) {
            val p = ft.params.map { fresh("p") to it }
            val tail = exprBlock(c) {
                val savedLoops = ArrayList(c.loops)
                c.loops.clear()
                c.lambdas.addLast(LambdaCtx(trailing, ft.ret, pure, nonLocal = false))
                c.push()
                p.forEach { (n, t) -> c.declare(n, t, writable = false, capturable = true) }
                try {
                    expr(c, ft.ret, 1, ind, pure, simple = true)
                } finally {
                    c.pop()
                    c.lambdas.removeLast()
                    c.loops.clear()
                    c.loops.addAll(savedLoops)
                }
            }
            // 带参写法以 `*` 起头({ *p: T -> … });零参保留显式箭头形态(顺带覆盖冗余箭头 lint)。
            val body = if (p.isEmpty()) {
                "{ -> " + tail + " }"
            } else {
                "{ *" + p.joinToString(", ") { "${it.first}: ${it.second.name}" } + " -> " + tail + " }"
            }
            return (if (trailing) "" else "lambda ") + body
        }
        val implicitIt = trailing && ft.params.size == 1 && chance(40)
        val params = ft.params.map { fresh("p") to it }
        val sb = StringBuilder()
        sb.append(if (trailing) "{" else "lambda {")
        if (params.isNotEmpty() && !implicitIt) {
            sb.append(" *").append(params.joinToString(", ") { "${it.first}: ${it.second.name}" }).append(" ->")
        }
        sb.append('\n')
        val binds = if (implicitIt) listOf("it" to ft.params[0]) else params
        val shallow = c.lambdas.size >= 2
        // 非局部跳转的合法性沿嵌套链继承:外层 lambda 不安全(存储的/非直接实参),
        // 内层尾随回调同样不能 return/fail。
        val nonLocal = trailing && c.runBlocks == 0 && (!c.inLambda() || c.curLambda().nonLocal)
        exprBlock(c) {
            val savedLoops = ArrayList(c.loops)
            // 可非局部跳转的 lambda 对循环跳转透明(与 return/fail 受同一位置纪律约束);
            // 外层循环保持可见,体内即可生成跨 lambda 的 break/continue。
            if (!nonLocal) c.loops.clear()
            c.lambdas.addLast(LambdaCtx(trailing, ft.ret, pure, nonLocal))
            c.push()
            binds.forEach { (n, t) -> c.declare(n, t, writable = false, capturable = true) }
            try {
                val inner = ind + "    "
                var terminated = false
                if (!shallow) terminated = genStmts(c, sb, inner, 2, 1, 2)
                when {
                    // Unit 返回:体以语句收尾(尾值非 Unit 即返回类型不符)。
                    ft.ret is UnitTy -> if (!terminated && !shallow && chance(12)) sb.line(inner, "leave")
                    // 非 Unit 返回:值尾必须在(即便前面的语句已经跳转——死代码里的尾值
                    // 照样进返回类型合并;没有值尾的 lambda 返回类型是 Unit,与回调签名不符)。
                    !terminated && !shallow && chance(12) -> sb.line(inner, "leave " + expr(c, ft.ret, 1, inner, simple = true))
                    else -> sb.tailLine(inner, expr(c, ft.ret, if (shallow) 0 else 2, inner), ft.ret)
                }
            } finally {
                c.pop()
                c.lambdas.removeLast()
                c.loops.clear()
                c.loops.addAll(savedLoops)
            }
        }
        sb.append(ind).append("}")
        return sb.toString()
    }

    /** lambda 语句:存储的 lambda(值化后立刻用一次)或经回调载体的尾随回调。 */
    private fun lambdaStmt(c: BodyCtx, sb: StringBuilder, ind: String) {
        if (chance(55)) {
            val params = (0 until rng.nextInt(0, 3)).map { listOf(I32, I32, BoolTy, CharTy, ints.pick()).pick() }
            val ret = listOf(I32, I32, BoolTy, StrTy, CharTy, F64Ty, valueStructs().pickOrNull()?.let { StructTy(it) } ?: I32).pick()
            val pure = c.pure || chance(50)
            val ft = FunTy(params, ret, act = !pure)
            val name = fresh("g")
            sb.line(ind, "val $name = " + lambdaText(c, ft, ind, trailing = false, pure = pure, inline = false))
            c.declare(name, ft, writable = false, capturable = true)
            if (chance(80)) {
                val args = params.map { expr(c, it, 1, ind, c.pure, simple = true, noPseudo = false) }
                useValue(c, sb, ind, "$name(${args.joinToString(", ")})", ret)
            }
        } else {
            val helpers = fns.filter { it.callbacks.isNotEmpty() && (!it.act || !c.pure) }
            val fn = helpers.pickOrNull() ?: return
            val call = rawCall(c, fn, 2, ind, c.pure, simple = false) ?: return
            // 裸调用作语句只在有效果时合法(act,或带非 val 参数);纯 fun 即便返回 Unit
            // 也是"函数调用结果未被使用"——其值绑定丢弃。
            val effectful = (fn.act && !c.pure) || fn.params.any { it.kind == PKind.INOUT }
            if (fn.ret == RetUnit && effectful) sb.line(ind, call) else useValue(c, sb, ind, call, fn.valueTy)
        }
    }

    /** 消费一个有值的表达式:print(可打印且非纯语境)或绑定。 */
    private fun useValue(c: BodyCtx, sb: StringBuilder, ind: String, text: String, ty: Ty) {
        if (!c.pure && ty.printable && chance(60)) sb.line(ind, "print($text)")
        else {
            val name = fresh("x")
            sb.line(ind, "val $name = $text")
            c.declare(name, ty, writable = false, capturable = true)
        }
    }

    // ====================== Result / or ======================

    private fun isErrCarrier(ret: Ret) = ret is RetOr || (ret is RetVal && ret.ty is ResultTy)

    private fun errVariantOf(ret: Ret): VariantInfo = when (ret) {
        is RetOr -> ret.err
        is RetVal -> (ret.ty as ResultTy).err
        else -> errVariants.first()
    }

    private fun orCallables(c: BodyCtx): List<Candidate> =
        fns.filter { isErrCarrier(it.ret) && it.satisfiable(c, c.pure) }
            .map { Candidate(it, if (it.ret is RetOr) Form.OR else Form.PLAIN) }

    /** 把 T or E 调用包装成成功值(or 默认 / or fail / fun 内自动传播)。 */
    private fun immediate(c: BodyCtx, call: String, fn: FnInfo, ind: String): String {
        val r = fn.ret as RetOr
        val sameErr = c.fn.ret is RetOr && (c.fn.ret as RetOr).err == r.err
        return when {
            !c.inLambda() && sameErr && chance(25) -> if (!c.fn.act && chance(50)) call else "$call or fail"
            else -> "$call or (${literal(c, r.ok, ind, true, false)})"
        }
    }

    /** 绑定一个 Result 值并立刻消费(未使用的 Result 是诊断)。 */
    private fun bindAndConsume(c: BodyCtx, sb: StringBuilder, ind: String, text: String, rt: ResultTy, depth: Int) {
        val r = fresh("r")
        sb.line(ind, "val $r = $text")
        c.declare(r, rt, writable = false, capturable = true)
        consumeResult(c, sb, ind, r, rt, depth)
    }

    /** 立即处理契约的落地形态:or 默认值 / as Result 后消费 / or 块 / or fail·自动传播。 */
    private fun resultStmt(c: BodyCtx, sb: StringBuilder, ind: String, depth: Int) {
        val cd = orCallables(c).pick()
        val fn = cd.fn
        val call = rawCall(c, fn, 2, ind, c.pure, simple = true) ?: return
        if (cd.form == Form.PLAIN) {
            bindAndConsume(c, sb, ind, call, fn.valueTy as ResultTy, depth)
            return
        }
        val ok = fn.valueTy
        val rt = ResultTy(ok, errVariantOf(fn.ret))
        when (rng.nextInt(4)) {
            0 -> {
                val x = fresh("x")
                sb.line(ind, "val $x = ${immediate(c, call, fn, ind)}")
                c.declare(x, ok, writable = false, capturable = true)
            }
            1 -> bindAndConsume(c, sb, ind, "($call as Result)", rt, depth)
            2 -> {
                val x = fresh("x")
                val sb2 = StringBuilder("$call or {\n")
                val inner = ind + "    "
                val terminated = exprBlock(c) { genBlock(c, sb2, inner, (depth - 1).coerceAtLeast(0), null, 1, 2) }
                if (!terminated) sb2.tailLine(inner, expr(c, ok, 1, inner, noPseudo = false), ok)
                sb2.append(ind).append("}")
                sb.line(ind, "val $x = $sb2")
                c.declare(x, ok, writable = false, capturable = true)
            }
            else -> {
                val x = fresh("x")
                val ret = fn.ret as RetOr
                val sameErr = c.fn.ret is RetOr && (c.fn.ret as RetOr).err == ret.err
                val rhs = when {
                    !c.inLambda() && sameErr && !c.fn.act && chance(60) -> call
                    !c.inLambda() && sameErr -> "$call or fail"
                    else -> "$call or (${literal(c, ok, ind, true, false)})"
                }
                sb.line(ind, "val $x = $rhs")
                c.declare(x, ok, writable = false, capturable = true)
            }
        }
    }

    /** 消费一个 Result 值:or 默认值 / print / match 两臂。 */
    private fun consumeResult(c: BodyCtx, sb: StringBuilder, ind: String, r: String, rt: ResultTy, depth: Int) {
        when (rng.nextInt(3)) {
            0 -> {
                val y = fresh("x")
                sb.line(ind, "val $y = $r or (${literal(c, rt.ok, ind, true, false)})")
                c.declare(y, rt.ok, writable = false, capturable = true)
            }
            1 -> if (!c.pure && rt.ok.printable) {
                sb.line(ind, "print($r or ${literal(c, rt.ok, ind, true, false)})")
            } else {
                sb.line(ind, genMatch(c, ind, null, depth.coerceAtLeast(1), forced = Scrut(r, rt)))
            }
            else -> sb.line(ind, genMatch(c, ind, null, depth.coerceAtLeast(1), forced = Scrut(r, rt)))
        }
    }

    // ====================== match ======================

    private fun patternable(t: Ty) = t == I32 || t == BoolTy || t == CharTy

    /** 可作 scrutinee 的绑定,外加兜底字面量(i32/char/变体构造)。 */
    private fun scrutinees(c: BodyCtx): List<Scrut> {
        val res = mutableListOf<Scrut>()
        for (v in c.vars()) {
            val t = v.ty
            when {
                t == I32 || t == BoolTy || t == CharTy || t is VariantTy || t is ResultTy -> res += Scrut(v.name, t)
                t is StructTy && !t.s.identity && t.s.fields.any { patternable(it.second) } -> res += Scrut(v.name, t)
                t is TupleTy && t.elems.all { it == I32 } -> res += Scrut(v.name, t)
            }
        }
        res += Scrut(intLit(I32), I32)
        res += Scrut("'${charPool.pick()}", CharTy)
        variants.pickOrNull()?.let { res += Scrut(variantLit(c, it), VariantTy(it)) }
        return res
    }

    /** 模式臂:字面量臂在前、兜底 `_` 在后(bool/Result 是封闭域,可不带兜底)。 */
    private fun genArms(st: Ty): List<Arm> {
        val arms = mutableListOf<Arm>()
        when {
            st == I32 -> {
                val used = mutableSetOf<Long>()
                repeat(rng.nextInt(1, 4)) {
                    arms += when (rng.nextInt(4)) {
                        0, 1 -> {
                            var v = rng.nextInt(0, 10).toLong()
                            while (v in used) v = rng.nextInt(0, 10).toLong()
                            used += v
                            Arm("$v", emptyList())
                        }
                        2 -> {
                            val lo = rng.nextInt(0, 6)
                            Arm("$lo..${lo + rng.nextInt(1, 4)}", emptyList())
                        }
                        else -> Arm("${rng.nextInt(0, 10)} | ${rng.nextInt(0, 10)}", emptyList())
                    }
                }
                if (chance(90)) arms += Arm("_", emptyList())
            }
            st == BoolTy -> {
                arms += Arm("true", emptyList())
                arms += Arm("false", emptyList())
            }
            st == CharTy -> {
                charPool.shuffled(rng).take(rng.nextInt(1, 3)).forEach { arms += Arm("'$it", emptyList()) }
                if (chance(90)) arms += Arm("_", emptyList())
            }
            st is VariantTy -> {
                val ms = st.v.members.shuffled(rng).take(rng.nextInt(1, st.v.members.size + 1))
                for (m in ms) {
                    val p = m.payload
                    if (p == null) {
                        arms += Arm("${st.name}.${m.name}", emptyList())
                    } else if (chance(75)) {
                        val b = fresh("b")
                        arms += Arm("${st.name}.${m.name}($b)", listOf(b to p))
                    } else {
                        arms += Arm("${st.name}.${m.name}(_)", emptyList())
                    }
                }
                if (chance(60)) arms += Arm("_", emptyList())
            }
            st is ResultTy -> {
                val b1 = fresh("b")
                val b2 = fresh("b")
                arms += Arm("Result.ok($b1)", listOf(b1 to st.ok))
                arms += Arm("Result.err($b2)", listOf(b2 to VariantTy(st.err)))
            }
            st is StructTy -> {
                val binds = mutableListOf<Pair<String, Ty>>()
                val parts = st.s.fields.filter { patternable(it.second) }.shuffled(rng).take(rng.nextInt(1, 3)).map { (f, t) ->
                    when (rng.nextInt(3)) {
                        0 -> "$f: _"
                        1 -> {
                            val b = fresh("b")
                            binds += b to t
                            "$f: $b"
                        }
                        else -> "$f: ${patternLit(t)}"
                    }
                }
                arms += Arm("${st.name}#{ ${parts.joinToString(", ")} }", binds)
                if (chance(90)) arms += Arm("_", emptyList())
            }
            st is TupleTy -> {
                val binds = mutableListOf<Pair<String, Ty>>()
                val parts = st.elems.map { t ->
                    when (rng.nextInt(3)) {
                        0 -> "_"
                        1 -> {
                            val b = fresh("b")
                            binds += b to t
                            b
                        }
                        else -> patternLit(t)
                    }
                }
                arms += Arm("(${parts.joinToString(", ")})", binds)
                if (chance(90)) arms += Arm("_", emptyList())
            }
            else -> arms += Arm("_", emptyList())
        }
        return arms
    }

    /**
     * match 表达式(resultTy 非空)或 match 语句(resultTy = null)。臂值可落跳转
     * (never 类臂——发散臂统一与出口覆盖的对照形态);forced 指定 scrutinee。
     */
    private fun genMatch(
        c: BodyCtx,
        ind: String,
        resultTy: Ty?,
        depth: Int,
        d: Int = 0,
        pure: Boolean = false,
        forced: Scrut? = null,
        diverging: Boolean = false,
    ): String {
        val scrut = forced ?: scrutinees(c).pick()
        var arms = genArms(scrut.ty)
        val sb = StringBuilder()
        val ai = ind + "    "
        sb.append("match ").append(scrut.text).append(" {\n")
        // 所有位置的 match 都必须穷尽：非封闭域没有兜底臂时补一个 `_`（语句位可走 `_ => ()` 或普通语句臂）。
        val closedDomain = scrut.ty == BoolTy || scrut.ty is ResultTy
        if (!closedDomain && arms.last().text != "_") arms += Arm("_", emptyList())
        // 封闭域 scrutinee 的覆盖检查只计无守卫臂(bool 的 true/false、Result 的 ok/err 都不得带守卫);
        // 开放域的守卫只加在非末臂(末臂落空即 match 无值)。
        for ((index, arm) in arms.withIndex()) {
            val (pat, binds) = arm
            c.push()
            binds.forEach { (n, t) -> c.declare(n, t, writable = false, capturable = true) }
            try {
                sb.append(ai).append(pat)
                if (!closedDomain && index != arms.lastIndex && chance(18)) sb.append(" if ").append(pureBool(c, ai, 0))
                sb.append(" => ")
                braces(c) {
                    if (resultTy == null) {
                        armStmt(c, sb, ai, depth)
                    } else {
                        // 臂值落跳转即发散臂(不参与统一);末臂不落跳转——全臂发散的
                        // match 值是 VoidNever,只在位置强制定型的地方合法。
                        val armJump = !pure && (diverging || index != arms.lastIndex) && chance(15)
                        exprBlock(c) { sb.append(armValue(c, resultTy, d, ai, pure, armJump)) }
                    }
                }
                sb.append('\n')
            } finally {
                c.pop()
            }
        }
        sb.append(ind).append("}")
        return sb.toString()
    }

    private fun armValue(c: BodyCtx, ty: Ty, d: Int, ai: String, pure: Boolean, jump: Boolean): String {
        if (jump) jumpText(c, ai)?.let { return it }
        return expr(c, ty, d, ai, pure)
    }

    /** 语句位臂:跳转 / 调用 / print / 块。 */
    private fun armStmt(c: BodyCtx, sb: StringBuilder, ai: String, depth: Int) {
        if (chance(22)) jumpText(c, ai)?.let { sb.append(it); return }
        if (chance(45)) unitCallText(c, ai)?.let { sb.append(it); return }
        if (!c.pure && chance(50)) {
            sb.append("print(").append(expr(c, printableTy(), 1, ai)).append(")")
            return
        }
        sb.append("{\n")
        genBlock(c, sb, ai + "    ", (depth - 1).coerceAtLeast(0), null, 1, 2)
        sb.append(ai).append("}")
    }
}
