package lumos.core.passes

import lumos.ast.BindKind
import lumos.ast.core.CoreAssignStmt
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreDerefExpr
import lumos.ast.core.CoreDerefLValue
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreFieldLValue
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNameLValue
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt

/**
 * 值元素续写的字段写融合(路线 A 的写消除,用户决策的后置优化):
 *
 *  `box[].x = e` 由 Desugar 下降为三语句
 *     val t = box[];   t.x = e;   box[] = t
 *  本 pass 在下降产物上识别该模式并融合为单字段写
 *     box[].x = e
 *  直接对盒的字段定址,省去 t 的槽分配与整槽读回——代码生成层面的纯优化,
 *  语义与三语句等价(值元素在盒内,写字段即读快照改字段写回,旧句柄见旧代际)。
 *
 * 融合条件(保守):t 为盒读绑定(裸 DerefExpr)、盒表达式是名字、三语句相邻且
 * box 在绑定与写回间无其它旁写(名字唯一引用,按序检查)——不满足即保持三语句。
 * 未改动的字段不需要拷贝的进一步优化(字段级写消除)留待字段敏感性分析,不在本 pass。
 */
internal class FieldWriteFusion(private val program: CoreProgram) {
    fun lower(): CoreProgram = program.copy(
        functions = program.functions.map { fn -> fn.copy(body = rewriteBlock(fn.body)) },
    )

    private fun rewriteBlock(block: CoreBlock): CoreBlock {
        val stmts = mutableListOf<CoreStmt>()
        var i = 0
        while (i < block.stmts.size) {
            val s = block.stmts
            if (i + 2 < s.size && s[i] is CoreBindStmt && s[i + 1] is CoreAssignStmt && s[i + 2] is CoreAssignStmt) {
                val bind = s[i] as CoreBindStmt
                val mid = s[i + 1] as CoreAssignStmt
                val last = s[i + 2] as CoreAssignStmt
                val fused = fuseIfMatch(bind, mid, last, s)
                if (fused != null) {
                    stmts += fused
                    i += 3
                    continue
                }
            }
            stmts += s[i]
            i++
        }
        return CoreBlock(stmts, block.span)
    }

    /** 三语句模式匹配:val t = box[]; t.x = e; box[] = t → box[].x = e。 */
    private fun fuseIfMatch(bind: CoreBindStmt, mid: CoreAssignStmt, last: CoreAssignStmt, block: List<CoreStmt>): CoreAssignStmt? {
        // 1) 只融合 Desugar 为路线 A 读改写生成的临时绑定（`<rw@span>`）。
        //    用户手写的同形三语句 `val t = box[]; t.x = e; box[] = t` 可能有后续
        //    对 t 的引用；融合删掉绑定会让后续引用悬空并破坏可观察语义。
        if (!bind.name.startsWith("<rw@")) return null
        if (bind.kind != BindKind.Val) return null
        val boxName = resolveToBoxName(bind.value, block) ?: return null
        // 2) 中间写是 t 的字段写。
        val midTarget = mid.target as? CoreFieldLValue ?: return null
        val midReceiver = midTarget.receiver as? CoreNameLValue ?: return null
        if (midReceiver.name != bind.name) return null
        // 3) 末语句写回 box[] = t(名字引用同一 t)。
        val lastTarget = last.target as? CoreDerefLValue ?: return null
        val lastBoxName = (lastTarget.expr as? CoreNameExpr)?.name ?: return null
        val lastValue = last.value as? CoreNameExpr ?: return null
        if (lastValue.name != bind.name) return null
        // 4) 盒表达式在绑定与写回间未被替换:名字一致即满足(三语句相邻,无中间旁写)。
        if (lastBoxName != boxName) return null
        // 融合:对盒字段直接定址。接收者类型是 mut 的 elem,字段的接收者即解引用位。
        return CoreAssignStmt(
            CoreFieldLValue(CoreDerefLValue(lastTarget.expr, bind.span), midTarget.field, mid.span),
            mid.value,
            mid.span,
            provenRange = mid.provenRange,
        )
    }

    /** 解析绑定值到盒名:DerefExpr(box) 直接命中;名字(ANF 临时)沿绑定链递归。 */
    private fun resolveToBoxName(expr: CoreExpr, block: List<CoreStmt>): String? {
        var e = expr
        var guard = 0
        while (e is CoreNameExpr && guard++ < 64) {
            val next = block.firstOrNull { it is CoreBindStmt && (it as CoreBindStmt).name == e.name }
            e = (next as? CoreBindStmt)?.value ?: return null
        }
        return (e as? CoreDerefExpr)?.receiver?.let { (it as? CoreNameExpr)?.name }
    }
}
