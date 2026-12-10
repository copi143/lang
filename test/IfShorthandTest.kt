package lumos

import lumos.ast.FunDecl
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.standard.ast.BindStmt
import lumos.standard.ast.Block
import lumos.standard.ast.ExprStmt
import lumos.standard.ast.IfExpr
import lumos.standard.ast.IntLit
import lumos.standard.ast.NameExpr
import lumos.standard.ast.ReturnExpr
import lumos.standard.parse.Parse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * if 的逗号简写：`if c, a` ≡ `if c { a }`，`if c, a else b` ≡ `if c { a } else { b }`。
 * - 两个臂各是一条表达式；无 else 时 a 必须是 Unit 或发散（与花括号形态同一条规则）；
 * - 单行书写（逗号后换行即中断表达式），跨行用小括号；
 * - else 归最近的 if：then 位可以再嵌 if；简写的 else 位可以接简写 if（`else if c, b else c`），
 *   花括号形态的 if 要加括号（见 LumosParser.g4 的 shortElsePrimary）。
 */
class IfShorthandTest : LumosTest() {

    @Test
    fun statementForm() = this run """
        act main -> i32 {
            if true, print(1)
            if false, print(2) else print(3)
            var i = 0
            while i < 5 {
                if i == 2, print(i)
                i = i + 1
            }
            return 0
        }
    """ expect "1\n3\n2\n"

    @Test
    fun valueForm() = this run """
        fun idb(b: bool) -> bool { return b }
        fun pair(a: i32, b: i32) -> i32 { return a * 10 + b }
        act main -> i32 {
            val a = if idb(true), 4 else 5
            print(a)
            print(pair(if idb(false), 6 else 7, 8))
            print(#[if idb(true), 9 else 10, 11][0])
            val m = (if idb(true),
                12
            else
                13)
            print(m)
            print(1 + (if idb(true), 2 else 3) * 4)
            print(if idb(false), 2 else 3 * 4)
            return 0
        }
    """ expect "4\n78\n9\n12\n9\n12\n"

    @Test
    // 条件里的逗号在括号之内(调用实参、元组),与简写的分隔逗号不冲突。
    fun conditionMayContainCommas() = this run """
        fun both(a: i32, b: i32) -> bool { return a < b }
        act main -> i32 {
            if both(1, 2), print(1)
            if !both(2, 1), print(2) else print(3)
            val t = (1, 2)
            if t == (1, 2), print(4) else print(5)
            return 0
        }
    """ expect "1\n2\n4\n"

    @Test
    // else 归最近的 if：内层先取走紧随的 else，外层要有自己的 else（`if a, if b, 1 else 2`
    // 是 `if a, (if b, 1 else 2)`，外层无 else 而臂非 Unit——同样报"if 表达式需要 else"）。
    // then 位也可以嵌花括号 if：它接不了表达式形式的 else，那样的 else 就归外层。
    fun elseBindsToNearestIf() = this run """
        fun idb(b: bool) -> bool { return b }
        fun g() -> i32 {
            val a = if idb(true), if idb(false), 1 else 2 else 3
            val b = if idb(false), 3 else if idb(true), if idb(false), 4 else 5 else 6
            val c = if idb(true), if idb(false) { 6 } else { 7 } else 8
            val d = if idb(false), if idb(false) { 9 } else { 10 } else 11
            return a + b + c + d
        }
        act main -> i32 {
            print(g())
            if idb(true), if idb(false), print(20) else print(21)
            return 0
        }
    """ expect "25\n21\n"

    @Test
    // 简写的 else 位可以接简写 if（链）；花括号形态的 if 要加括号。
    fun elseIfChain() = this run """
        fun rate(n: i32) -> i32 {
            return if n > 10, 3 else if n > 5, 2 else 1
        }
        fun kind(n: i32) -> i32 {
            return if n > 0, 1 else (if n < 0 { 2 } else { 3 })
        }
        act main -> i32 {
            print(rate(20)); print(rate(7)); print(rate(1))
            print(kind(5)); print(kind(-5)); print(kind(0))
            return 0
        }
    """ expect "3\n2\n1\n1\n2\n3\n"

    @Test
    // 臂可以是任意表达式：带尾随 lambda 的调用、run 块、match、运算；跳转表达式是发散的，
    // 没有 else 也合法。
    fun armsTakeAnyExpression() = this run """
        fun each(xs: []i32, f: fun(i32) -> i32) -> i32 { return f(xs[0]) }
        fun run(f: fun() -> i32) -> i32 { return f() }
        fun idb(b: bool) -> bool { return b }
        fun g(k: i32) -> i32 {
            val a = if idb(true), each(#[1], lambda { *x: i32 -> x + 10 }) else 0
            val b = if idb(false), 0 else each(#[2]) { *x -> x + 20 }
            val c = if idb(true), run { -> 30 } else 31
            val d = if idb(true), match k {
                0 => 40
                _ => 41
            } else 42
            return a + b + c + d
        }
        fun find(xs: []i32, want: i32) -> i32 {
            var i = 0
            while i < len(xs) {
                if xs[i] == want, return xs[i]
                i = i + 1
            }
            return -1
        }
        act main -> i32 {
            print(g(0))
            print(find(#[5, 6], 6))
            var i = 0
            while true {
                i = i + 1
                if i == 3, break
            }
            print(i)
            return 0
        }
    """ expect "103\n6\n3\n"

    @Test
    // 按花括号形态的同构降级：两个臂各是只含一条表达式语句的块，无 else 时 elseBlock 为空。
    fun desugarsToTheBraceForm() {
        fun firstIf(src: String): IfExpr {
            val program = Parse.parse(src, "test.lm", DiagnosticBag())
            val fn = program.decls.filterIsInstance<FunDecl>().single { it.name == "g" }
            return assertIs<IfExpr>(fn.body.stmts.filterIsInstance<BindStmt>().first().value)
        }
        fun arm(block: Block): String = ((block.stmts.single() as ExprStmt).expr as IntLit).value.toString()

        val two = firstIf("fun g() -> i32 {\n    val a = if true, 1 else 2\n    return a\n}")
        assertIs<NameExpr>(two.cond)
        assertEquals("1", arm(two.thenBlock))
        assertEquals("2", arm(two.elseBlock!!))

        val none = firstIf("fun g() -> i32 {\n    val a = if true, return 7\n    return a\n}")
        assertNull(none.elseBlock)
        val stmt = none.thenBlock.stmts.single()
        assertIs<ReturnExpr>((stmt as ExprStmt).expr)
    }

    @Test
    // 无 else 的臂必须是 Unit 或发散——与花括号形态同一条诊断。
    fun armWithoutElseMustBeUnit() {
        this run "fun g() -> i32 { val a = if true, 1; return a }" compile "if 表达式需要 else"
        this run "fun g() -> i32 { val a = if true { 1 }; return a }" compile "if 表达式需要 else"
        // else 被内层取走,外层没有 else。
        this run "fun g() -> i32 { val a = if true, if false, 1 else 2; return a }" compile "if 表达式需要 else"
        // 臂是裸花括号块：与其它位置的裸块同一条拒绝（立即求值块用 run）。
        this run "fun g(c: bool) {\n    if c, { print(1) }\n}" compile "裸块被拒绝"
    }

    @Test
    // 单行书写：逗号后换行即中断表达式（同其它括号外的换行）；else 不另起一行。
    fun singleLineUnlessParenthesized() {
        this run "fun g(c: bool) {\n    if c,\n        print(1)\n}" compile "表达式在换行处被中断"
        this run "fun g(c: bool) -> i32 {\n    val a = if c, 1\n    else 2\n    return a\n}" compile "mismatched input 'else'"
    }

    @Test
    // 简写的 else 位不收花括号形态的 if：点名要加括号；括号起来即可。
    fun braceIfInElsePositionNeedsParentheses() {
        val d = this run """
            fun idb(b: bool) -> bool { return b }
            fun g() -> i32 {
                val a = if idb(true), 1 else if idb(false) { 2 } else { 3 }
                return a
            }
            act main -> i32 { return 0 }
        """ compileDiagnostic "简写的 else 位不能直接写花括号形态的 if"
        assertEquals(Category.Syntax, d.category)
        assertEquals(4, d.span.line, d.message)
        this run """
            fun idb(b: bool) -> bool { return b }
            fun g() -> i32 {
                return if idb(true), 1 else (if idb(false) { 2 } else { 3 })
            }
            act main -> i32 {
                print(g())
                return 0
            }
        """ expect "1\n"
    }

    @Test
    // 简写之后同一行紧跟语句：与其它语句一样缺分隔符（SYN-001，补分号重解析）。
    fun missingSeparatorAfterShorthand() {
        val d = this run "fun g(c: bool) {\n    if c, print(1) print(2)\n}\nact main -> i32 { return 0 }" compileDiagnostic "同一行的语句之间必须有分号"
        assertEquals(2, d.span.line, d.message)
    }
}
