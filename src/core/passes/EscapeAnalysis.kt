package lumos.core.passes

import lumos.ast.BindKind
import lumos.ast.core.CoreArrayLit
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreMapLit
import lumos.ast.core.CoreMutNewExpr
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNewExpr
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.ast.core.CoreFunction
import lumos.shared.diag.Span

/**
 * 逃逸分析(值对象 per-use-site 表示优化,档 A 的静态证明,纯分析不改代码生成):
 *
 * 判定每个值 struct 构造点(`CoreNewExpr`)的结果是否逃逸。逃逸位置 = 名字引用
 * 出现在:mut 盒构造值、数组/Map 元素、调用实参、struct 字段值、函数出口返回值。
 * 名字在任一处逃逸位置出现即判该构造逃逸;不逃逸者免堆对象化(栈上平铺,零 rc)。
 *
 * 实现:构造点绑定名 → 收集函数内所有逃逸容器(MutNew/ArrayLit/MapLit/Call 实参/
 * New 字段/Exit 值),任一容器子树含该名字即逃逸。名字绑定为 var(可重绑)也判逃逸。
 * 保守:闭包捕获(env)未建模,涉及闭包的构造在 Core 形态少见,保守不判(保持堆对象)。
 *
 * 输出:不逃逸的构造点 span 集合。纯分析,不改变代码生成——证据先于决策。
 */
internal class EscapeAnalysis(private val program: CoreProgram) {
    private val nonEscaping = HashSet<Span>()

    fun analyze(): Set<Span> {
        for (fn in program.functions) {
            analyzeFunction(fn)
        }
        return nonEscaping.toSet()
    }

    private fun analyzeFunction(fn: CoreFunction) {
        val newToName = HashMap<Span, String>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.value is CoreNewExpr && stmt.kind == BindKind.Val) {
                    newToName[stmt.value.span] = stmt.name
                }
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        for ((span, name) in newToName) {
            if (!isEscapedName(fn, name)) nonEscaping += span
        }
    }

    private fun isEscapedName(fn: CoreFunction, name: String): Boolean {
        var escaped = false
        // var 重绑判逃逸(保守)。
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.name == name && stmt.kind != BindKind.Val) escaped = true
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        // 逃逸容器子树含该名字即逃逸。
        val contains = object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr && expr.name == name) escaped = true
                super.walkExpr(expr)
            }
        }
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                when (expr) {
                    is CoreMutNewExpr -> contains.walkExpr(expr.value)
                    is CoreArrayLit -> expr.elements.forEach { contains.walkExpr(it) }
                    is CoreMapLit -> expr.entries.forEach { (k, v) -> contains.walkExpr(k); contains.walkExpr(v) }
                    is CoreCallExpr -> expr.args.forEach { contains.walkExpr(it) }
                    is CoreNewExpr -> expr.fields.forEach { (_, v) -> contains.walkExpr(v) }
                    else -> Unit
                }
                super.walkExpr(expr)
            }
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreExitStmt && stmt.value != null) contains.walkExpr(stmt.value)
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        return escaped
    }
}
