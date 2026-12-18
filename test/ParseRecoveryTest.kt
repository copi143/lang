package lumos

import lumos.ast.FunDecl
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.standard.ast.UnsupportedDecl
import lumos.standard.parse.Parse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 解析错误恢复下的诊断:错误恢复产出的残缺树(没有 braceBody 的空 braceBlock
 * 等)必须落为诊断,不能是编译器异常——此前块内声明(嵌套函数/局部类型)在
 * LayoutCheck 空指针崩溃,用户看到的是 Java 堆栈。
 */
class ParseRecoveryTest : LumosTest() {

    // 语句块里的函数声明:文法已开放(语法树完整,外层函数不受影响),Check 点名未实现并给出
    // lambda 替代写法。
    @Test
    fun nestedFunIsDiagnosedWithLambdaHint() {
        val d = this run """
            fun outer(x: i32) -> i32 {
                fun helper(y: i32) -> i32 { return y * 2 }
                return helper(x)
            }
            act main -> i32 { return 0 }
        """ compileDiagnostic "块内函数尚未实现"
        assertEquals(Category.Unimplemented, d.category)
        assertTrue(d.message.contains("lambda"), d.message)
    }

    // 同一嵌套函数只点名一次。
    @Test
    fun declInBlockReportedOncePerPosition() {
        val result: Result = this run """
            act main -> i32 {
                if true {
                    def k() -> i32 { return 1 }
                }
                return 0
            }
        """
        assertTrue(result is Result.Compile, result.msg)
        val hits = result.exception.diagnostics.filter { it.message.contains("块内函数尚未实现") }
        assertEquals(1, hits.size, result.exception.diagnostics.toString())
    }

    // 各种语句块位置与三个函数关键字:全部是「未实现」这一条诊断,不是语法错误、不是编译器异常。
    // (简写臂 `else fun g() …` 不是花括号块,属表达式位,不在此列——理由见 LumosParser.g4 的 ifBranch 注释。)
    @Test
    fun nestedFunInEveryBlockPositionIsUnimplemented() {
        val cases = listOf(
            "act main -> i32 {\n    fun helper(y: i32) -> i32 = y * 2\n    return 0\n}" to "fun",
            "act main -> i32 {\n    val f = lambda { *n: i32 ->\n        fun g() -> i32 { return 1 }\n        n + g()\n    }\n    return 0\n}" to "fun",
            "act main -> i32 {\n    while true { fun g() {} }\n    return 0\n}" to "fun",
            "act main -> i32 {\n    act g() { print(1) }\n    return 0\n}" to "act",
            "act main -> i32 {\n    def k() -> i32 { return 1 }\n    return 0\n}" to "def",
            "act main -> i32 {\n    run { ->\n        def k() -> i32 { return 1 }\n        k()\n    }\n    return 0\n}" to "def",
            "act main -> i32 {\n    @inline fun k() -> i32 { return 1 }\n    return 0\n}" to "fun",
        )
        for ((src, keyword) in cases) {
            val result: Result = this run src
            assertTrue(result is Result.Compile, "块内 $keyword 函数应是诊断而非编译器异常:\n${result.msg}")
            val messages = result.exception.diagnostics.map { it.message }
            assertEquals(1, messages.count { "块内函数尚未实现" in it }, "$keyword: $messages")
            assertTrue(messages.none { "extraneous input" in it || "mismatched input" in it }, "$keyword: $messages")
        }
    }

    // 非函数的声明在语句块里仍是语法错误,关键字处点名(不受函数声明开放的影响)。
    @Test
    fun otherDeclsInBlockAreStillRejected() {
        val cases = listOf(
            "act main -> i32 {\n    struct T {}\n    return 0\n}" to "'struct'",
            "act main -> i32 {\n    variant V { a }\n    return 0\n}" to "'variant'",
            "act main -> i32 {\n    use x = \"y.lm\"\n    return 0\n}" to "'use'",
        )
        for ((src, keyword) in cases) {
            val result: Result = this run src
            assertTrue(result is Result.Compile, "块内声明 $keyword 应是诊断而非编译器异常:\n${result.msg}")
            assertTrue(
                result.exception.diagnostics.any { it.message.contains("声明不能出现在块内:$keyword") },
                result.msg,
            )
        }
    }

    // 同一缺陷的其它触发面:`if {` 缺条件同样产出空 braceBlock——照常是诊断。
    @Test
    fun ifWithoutConditionIsDiagnosed() {
        val result: Result = this run "act main -> i32 { if { return 1 } }"
        assertTrue(result is Result.Compile, result.msg)
    }

    // lenient 装载(LSP):嵌套函数解析成完整的 DeclStmt,外层函数的其余语句原样保留。
    @Test
    fun lenientParseKeepsNestedFunInTree() {
        val src = """
            fun outer(x: i32) -> i32 {
                fun helper(y: i32) -> i32 { return y * 2 }
                return helper(x)
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val bag = DiagnosticBag()
        val program = Parse.parse(src, "test.lm", bag, lenient = true)
        assertTrue(bag.all.isEmpty(), bag.all.toString())
        val outer = program.decls.filterIsInstance<FunDecl>().first { it.name == "outer" }
        val nested = outer.body.stmts.filterIsInstance<lumos.standard.ast.DeclStmt>().single().decl
        assertEquals("helper", (nested as FunDecl).name)
        assertEquals(2, outer.body.stmts.size, outer.body.stmts.toString())
    }

    // 尾随 lambda 的体内部有语法错误:报点在块内出错处,不是 lambda 的开括号;文件其余
    // 部分照常解析——前面的 h、后面的 main 各有自己的诊断,没有恢复级联。文法要求
    // 花括号块自身合法之后,ANTLR 的预测在体内部出错时会把 `{` 判成"不是 lambda"
    // (Parse.isolateBraceBlock 把块单独取出来解析,错误才回到块内)。
    @Test
    fun errorInsideTrailingLambdaStaysLocal() {
        val src = """fun each(xs: [i32], f: fun(i32) -> i32) -> i32 { return f(xs[0]) }
fun h() -> i32 { val a = }
act main -> i32 {
    val r = each(#[1]) { *x -> val y = }
    print(r)
    return 0
}
"""
        val bag = DiagnosticBag()
        val program = Parse.parse(src, "test.lm", bag, lenient = true)
        val lines = bag.all.map { it.span.line }.sorted()
        assertTrue(lines.contains(2), bag.all.toString())
        assertTrue(lines.contains(4), bag.all.toString())
        assertTrue(bag.all.none { it.message.startsWith("mismatched input '{'") }, bag.all.toString())
        assertTrue(bag.all.none { it.message.startsWith("extraneous input") }, bag.all.toString())
        // 声明都在(声明级的构建隔离照旧:h 的体里有语法错误,整条声明降级为"已跳过检查")。
        assertEquals(3, program.decls.size, program.decls.toString())
        val names = program.decls.filterIsInstance<FunDecl>().map { it.name }
        assertTrue(names.contains("each"), names.toString())
    }

    // 编辑中的残缺输入(lambda 体没写完):诊断落在文件尾,解析不抛异常,已有的声明照常构建。
    @Test
    fun incompleteLambdaBodyIsDiagnosedAtEof() {
        val src = "fun each(xs: [i32], f: fun(i32) -> i32) -> i32 { return f(xs[0]) }\n" +
            "act main -> i32 {\n" +
            "    val r = each(#[1]) { *x ->\n" +
            "        val y ="
        val bag = DiagnosticBag()
        val program = Parse.parse(src, "test.lm", bag, lenient = true)
        assertTrue(bag.all.isNotEmpty() && bag.all.all { it.span.line == 4 }, bag.all.toString())
        assertEquals(2, program.decls.size, program.decls.toString())
    }

    // 花括号块之外的嵌套位置同理:调用实参表里出错,报点在出错的 token 上并带期望集
    // (mismatched input … expecting {…}),没有恢复级联;其后声明里的错误各报各的。
    @Test
    fun errorInsideCallArgumentsStaysLocal() {
        val src = "fun g() -> i32 { return 1 }\n" +
            "act main -> i32 {\n" +
            "    print(g(1 +))\n" +
            "    return 0\n" +
            "}\n" +
            "fun h() -> i32 { return g(2 *) }\n"
        val bag = DiagnosticBag()
        val program = Parse.parse(src, "test.lm", bag, lenient = true)
        assertEquals(2, bag.all.size, bag.all.toString())
        assertEquals("3:15", bag.all[0].span.toString(), bag.all.toString())
        assertTrue(bag.all[0].message.startsWith("mismatched input ')' expecting {"), bag.all[0].message)
        assertEquals(6, bag.all[1].span.line, bag.all.toString())
        // 出错声明之前的声明照常构建;出错的声明降级为"已跳过检查"(声明级隔离,既有行为)。
        assertEquals(listOf("g"), program.decls.filterIsInstance<FunDecl>().map { it.name }, program.decls.toString())
        assertEquals(2, program.decls.filterIsInstance<UnsupportedDecl>().size, program.decls.toString())
    }

    // 诊断不随预测缓存的历史漂移:同一份出错的文件,前面解析过什么、解析过多少,报出来的
    // 都一样(SLL 的 DFA 缓存会让同一个判定在不同历史下给出不同形态的错误)。
    @Test
    fun diagnosticsDoNotDependOnParseHistory() {
        val bad = "fun each(xs: [i32], f: fun(i32) -> i32) -> i32 { return f(xs[0]) }\n" +
            "act main -> i32 {\n    val r = each(#[1]) { *x -> val y = }\n    return r\n}\n"
        val warm = listOf(
            "act warm -> i32 { return each(#[1]) { *x -> val y = x + 1\n y } }",
            bad.replace("val y = }", "val y = x }"),
            bad.replace("val y = }", "val y = }") + "fun more() -> i32 { return each(#[2]) { *x -> x } }\n",
        )
        fun diagsOf(src: String) = DiagnosticBag().also { Parse.parse(src, "test.lm", it, lenient = true) }.all.map { it.span.toString() + it.message }
        val first = diagsOf(bad)
        for (src in warm) Parse.parse(src, "test.lm", DiagnosticBag(), lenient = true)
        assertEquals(first, diagsOf(bad))
        assertEquals(1, first.size, first.toString())
    }

    // 错误落在顶层声明之外(游离 token):它之前的声明照常构建,报点在游离 token 上。
    @Test
    fun strayTopLevelTokenKeepsEarlierDecls() {
        val src = "fun g() -> i32 { return 1 }\n)\nact main -> i32 { return g() }\n"
        val bag = DiagnosticBag()
        val program = Parse.parse(src, "test.lm", bag, lenient = true)
        assertEquals(listOf("g", "main"), program.decls.filterIsInstance<FunDecl>().map { it.name }, program.decls.toString())
        assertTrue(bag.all.isNotEmpty() && bag.all.all { it.span.line == 2 }, bag.all.toString())
    }

    // 词法错误与语法错误按位置一起报出(词法错误在取 token 时就发现了,不能抢先报在前面)。
    // 词法错误之后的"两条语句并排"不当成缺分隔符:坏 token 没进 token 流,那只是它的余波
    // (`# 3` 只剩 `3`)——报语法错误,不补分号。
    @Test
    fun diagnosticsAreReportedByPosition() {
        val src = "act main -> i32 {\n    print(1) print(2)\n    val x = 5 # 3\n    return 0\n}\n"
        val bag = DiagnosticBag()
        Parse.parse(src, "test.lm", bag, lenient = true)
        assertEquals(listOf("2:13", "3:14", "3:16"), bag.all.map { it.span.toString() }, bag.all.toString())
        assertTrue(bag.all[0].message.contains("同一行的语句之间"), bag.all.toString())
        assertTrue(bag.all[1].message.contains("游离的 '#'"), bag.all.toString())
        assertTrue(bag.all[2].message.startsWith("mismatched input '3'"), bag.all.toString())
    }
}
