package lumos.core.passes

import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.core.CoreArrayLit
import lumos.ast.core.CoreAssignStmt
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBlockExpr
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreDispatchCall
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreFailExpr
import lumos.ast.core.CoreLambdaExpr
import lumos.ast.core.CoreMapLit
import lumos.ast.core.CoreMutNewExpr
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNewExpr
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreResultExpr
import lumos.ast.core.CoreStmt
import lumos.ast.core.CoreFunction
import lumos.shared.diag.Span

/**
 * 逃逸分析(值对象 per-use-site 表示优化,档 A 的静态证明,纯分析不改代码生成):
 *
 * 判定每个值 struct 构造点(`CoreNewExpr`)的结果是否逃逸。逃逸位置 = 名字引用
 * 出现在:mut 盒构造值、数组/Map 元素、调用/分发调用实参、Result 构造实参、
 * struct 字段值、赋值 RHS、失败值、函数出口返回值、lambda 捕获(env 生命周期
 * 超过本帧)。名字在任一处逃逸位置出现即判该构造逃逸;不逃逸者免堆对象化
 * (栈上平铺,零 rc)。
 *
 * 实现:构造点绑定名(含 `val q = p` 别名链)→ 收集函数内所有逃逸容器
 * (MutNew/ArrayLit/MapLit/Call/DispatchCall 实参/Result 实参/New 字段/
 * Assign RHS/Fail 值/Exit 值/Block 尾值/lambda 捕获),任一容器子树含该名字
 * 即逃逸。名字绑定为 var(可重绑)也判逃逸。
 *
 * 输出:不逃逸的构造点 span 集合。[lower] 把其中估算不超过 [SMALL_OBJECT_BYTES] 的写入
 * [CoreProgram.stackPlaced],由 [Stackify] 消费:带对象字段的 struct(MIXED 记录)只有
 * 在这里判为「不逃逸的小对象」才进入栈化候选。本分析枚举逃逸位置、其余一律算不逃逸,
 * 且按源码位置记结果——它只是栈化的必要条件;决定代码生成是否安全的依据是 Stackify
 * 的使用白名单与 CoreVerifier 的契约检查(不在白名单里的使用形态一律按逃逸处理)。
 */
internal class EscapeAnalysis(
    private val program: CoreProgram,
    /** 无头版本化开关（lang.opt.constver=false 时整个 Versionize 关闭，
     *  传给被调的 identity 对象必须按逃逸处理，不能依赖不存在的 $raw 版本）。 */
    allowRawVersions: Boolean = true,
) {
    private val rawInfo: IdentityRawAnalysis? = if (allowRawVersions) IdentityRawAnalysis(program) else null
    /** 小对象阈值(字节):<= 阈值判「小对象栈上」,> 阈值判「大对象堆上」。 */
    private val SMALL_OBJECT_BYTES = 64
    private val nonEscaping = HashSet<Span>()
    private val smallStack = HashSet<Span>()
    private val largeHeap = HashSet<Span>()

    fun analyze(): Set<Span> {
        for (fn in program.functions) {
            analyzeFunction(fn)
        }
        return nonEscaping.toSet()
    }

    /** 分析后写回 CoreProgram.stackPlaced(不逃逸的小对象构造点);Stackify 据此放行 MIXED 栈化候选。 */
    fun lower(): CoreProgram {
        for (fn in program.functions) {
            analyzeFunction(fn)
        }
        return program.copy(stackPlaced = smallStack.toSet())
    }

    /** 小对象(<= 阈值)且不逃逸的构造点:可栈上分配。 */
    fun stackAllocated(): Set<Span> = smallStack.toSet()

    /** 大对象(> 阈值)且不逃逸的构造点:仍在堆上(连续空间),按堆分配。 */
    fun heapAllocated(): Set<Span> = largeHeap.toSet()

    private fun analyzeFunction(fn: CoreFunction) {
        val newBindings = ArrayList<Pair<Span, Pair<String, CoreNewExpr>>>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.value is CoreNewExpr && stmt.kind == BindKind.Val) {
                    newBindings += stmt.value.span to (stmt.name to stmt.value)
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        // 别名链:val q = p 让 q 与 p 指向同一对象;q 的逃逸即 p 的逃逸。
        val aliasesOf = HashMap<String, MutableSet<String>>()
        for ((_, pair) in newBindings) aliasesOf[pair.first] = mutableSetOf(pair.first)
        var changed = true
        while (changed) {
            changed = false
            object : CoreWalk() {
                override fun walkStmt(stmt: CoreStmt) {
                    if (stmt is CoreBindStmt) {
                        val v = stmt.value
                        if (v is CoreNameExpr) {
                            for (names in aliasesOf.values) {
                                if (v.name in names && stmt.name !in names) {
                                    names += stmt.name
                                    changed = true
                                }
                            }
                        }
                    }
                    super.walkStmt(stmt)
                }
            }.walkBlock(fn.body)
        }
        for ((span, pair) in newBindings) {
            val (name, newExpr) = pair
            if (!isEscaped(fn, aliasesOf.getValue(name))) {
                nonEscaping += span
                val size = sizeOfNewExpr(newExpr)
                if (size <= SMALL_OBJECT_BYTES) smallStack += span else largeHeap += span
            }
        }
    }

    /** 构造点 payload 大小估算:字段类型字节和(对象字段按指针宽 8)。 */
    private fun sizeOfNewExpr(expr: CoreNewExpr): Int {
        var total = 0
        for ((_, v) in expr.fields) total += sizeOfType(v.type)
        return total
    }

    private fun sizeOfType(t: SemaType): Int = when (t) {
        is SemaType.Bits -> (t.width + 7) / 8
        is SemaType.Str, is SemaType.Array, is SemaType.Mut, is SemaType.Map, is SemaType.Fun, is SemaType.AnyObj -> 8
        is SemaType.Struct -> 8 // 嵌套 struct 字段是对象引用(8 字节);内部大小未知,按对象槽估
        is SemaType.Bool -> 4
        is SemaType.Char -> 4
        else -> 8
    }

    private fun isEscaped(fn: CoreFunction, names: Set<String>): Boolean {
        var escaped = false
        // var 重绑判逃逸(保守):同名绑定有非 Val 声明。
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.name in names && stmt.kind != BindKind.Val) escaped = true
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        if (escaped) return true
        // 逃逸容器子树含该名字即逃逸。
        val contains = object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr && expr.name in names) escaped = true
                super.walkExpr(expr)
            }
        }
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                when (expr) {
                    is CoreMutNewExpr -> contains.walkExpr(expr.value)
                    is CoreArrayLit -> expr.elements.forEach { contains.walkExpr(it) }
                    is CoreMapLit -> expr.entries.forEach { (k, v) -> contains.walkExpr(k); contains.walkExpr(v) }
                    is CoreCallExpr -> {
                        val callee = expr.callee as? CoreNameExpr
                        // same 是身份句柄的纯读借用（不存储/不返回），不算逃逸。
                        if (callee?.name == "same" && callee.symbol is BuiltinSymbol) {
                            // 不进入 contains：身份比较只读句柄。
                        } else {
                            val rawName = (callee?.symbol as? FunSymbol)?.name
                            expr.args.forEachIndexed { i, arg ->
                                // 传给有无头版本的被调：无头借出不转移所有权、不逃逸。
                                val borrowedRaw = rawName != null && rawInfo?.isIdentityRawParam(rawName, i) == true &&
                                    arg is CoreNameExpr && arg.name in names
                                if (!borrowedRaw) contains.walkExpr(arg)
                            }
                        }
                    }
                    is CoreDispatchCall -> expr.args.forEach { contains.walkExpr(it) }
                    is CoreResultExpr -> expr.args.forEach { contains.walkExpr(it) }
                    is CoreNewExpr -> expr.fields.forEach { (_, v) -> contains.walkExpr(v) }
                    is CoreFailExpr -> expr.value?.let { contains.walkExpr(it) }
                    is CoreBlockExpr -> {
                        val tail = expr.block.stmts.lastOrNull()
                        if (tail is CoreExprStmt) contains.walkExpr(tail.expr)
                    }
                    is CoreLambdaExpr -> {
                        if (expr.captures.any { it.name in names }) escaped = true
                    }
                    else -> Unit
                }
                super.walkExpr(expr)
            }
            override fun walkStmt(stmt: CoreStmt) {
                when (stmt) {
                    is CoreExitStmt -> stmt.value?.let { contains.walkExpr(it) }
                    is CoreAssignStmt -> contains.walkExpr(stmt.value)
                    else -> Unit
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        return escaped
    }
}
