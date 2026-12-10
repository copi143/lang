package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Severity
import lumos.standard.parse.Parse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 声明层逗号列表的布局规范化：成员间必须逗号；闭合括号与最后内容同行禁
 *  尾逗号,闭合括号独立一行必须尾逗号。表达式换行:括号外换行即中断,小括号与
 *  方括号内任意换行,花括号内的换行一律有效(即使花括号嵌在实参表里)。语句分隔:
 *  同一行必须写分号(文法强制,报点在第二条语句开头,级别可调),分号前后都必须
 *  有语句。 */
class LayoutTest : LumosTest() {
    private val main = "act main -> i32 { return 0 }"

    @Test
    fun closingBraceOnOwnLineRequiresTrailingComma() {
        val d = this run """
        variant Err {
            bad,
            timeout
        }
        $main
        """ compileDiagnostic "闭合括号独立一行时,必须以尾逗号结束"
        assertTrue(d.message.contains("variant 成员"))
    }

    @Test
    fun trailingCommaRulesAcceptValidForms() {
        // 合法书写形态一次编译通过即满足(规则是书写层约束,无运行时行为)。
        // 每段独立编译;失败时栈定位到对应调用行。
        // 多行 variant + 闭合独立 + 全尾逗号
        Compiler().emitLlvm(
            """
            variant Err {
                bad,
                timeout,
            }
            $main
            """.trimIndent(),
        )
        // 单行 variant 无尾逗号
        Compiler().emitLlvm("variant Err {bad, timeout} $main")
        // 多行、闭合与最后内容同行:禁尾逗号
        Compiler().emitLlvm(
            """
            variant Err { bad,
                timeout }
            $main
            """.trimIndent(),
        )
        // 多行 enum:表头/行闭合独立 + 全尾逗号
        Compiler().emitLlvm(
            """
            enum E {
              [name: enum,
               code: i32],
              [A, 1],
            }
            $main
            """.trimIndent(),
        )
        // 单行 enum 无尾逗号
        Compiler().emitLlvm("enum E { [name: enum, code: i32], [A, 1] } $main")
        // 多行 struct:闭合独立 + 全尾逗号
        Compiler().emitLlvm(
            """
            struct P {
                x: i32,
                y: i32,
            }
            $main
            """.trimIndent(),
        )
        // 空列表豁免
        Compiler().emitLlvm("variant Err { }\n$main")
    }

    @Test
    fun closingBraceOnContentLineRejectsTrailingComma() = this run """
    variant Err {bad, timeout,}
    $main
    """ compile "收括号与内容同行,不能有尾逗号"

    @Test
    fun membersMustBeCommaSeparated() {
        val d = this run """
        variant Err {
            bad
            timeout,
        }
        $main
        """ compileDiagnostic "之间必须用逗号分隔"
        assertTrue(d.message.contains("variant 成员"))
    }

    @Test
    fun multilineEnumRowsRequireTrailingComma() {
        val d = this run """
        enum E {
            [name: enum, code: i32],
            [A, 1],
            [B, 2]
        }
        $main
        """ compileDiagnostic "必须以尾逗号结束"
        assertTrue(d.message.contains("enum 行"))
    }

    @Test
    fun multilineEnumHeaderCommaSeparatedInside() = this run """
    enum E {
        [name: enum
         code: i32],
        [A, 1],
    }
    $main
    """ compile "之间必须用逗号分隔"

    // ----- 表达式换行:括号外换行即中断,括号内任意换行 -----

    @Test
    // val c = a + 后换行:读到 a + 即不完整,点名提示用括号包裹。
    fun expressionBreaksAtNewlineOutsideBrackets() = this run """
    act main -> i32 {
        val a = 1
        val b = 2
        val c = a +
                b
        return 0
    }
    """ compile "表达式在换行处被中断"

    // val c = a 读到 a 即完整;下一行 + b 不是合法语句。
    @Test
    fun leadingOperatorOnNextLineIsRejected() = this compile """
    act main -> i32 {
        val a = 1
        val b = 2
        val c = a
                + b
        return 0
    }
    """ compile null

    @Test
    fun parenthesizedExpressionSpansLinesFreely() = this compile """
    act main -> i32 {
        val a = 1
        val b = 2
        val c = (a
                + b)
        print(c)
        return 0
    }
    """ expect null

    @Test
    fun callAndIndexArgumentsSpanLinesInsideBrackets() = this compile """
    fun add(a: i32, b: i32) -> i32 { return a + b }
    act main -> i32 {
        var xs = array(2)
        xs[0] = add(1,
                    2)
        xs[1 +
             0] = 5
        print(xs[0] + xs[1])
        return 0
    }
    """ expect null

    @Test
    fun structLiteralFieldsSpanLines() = this compile """
    struct Point { x: i32,
        y: i32 }
    act main -> i32 {
        val p = Point#{
            x: 1,
            y: 2,
        }
        print(p.x + p.y)
        return 0
    }
    """ expect null

    // 所有数值类型(i2..u65536 / f32/f64)与 char/bool 平等合法作 struct 字段:
    // 构造、写入、读取走完整流程(Check→Layout→Core→Low,含 LowCheck)。
    // 字段按真实宽度自然对齐存储，任意宽度构造/写入/读取三路径类型一致。
    @Test
    fun allNumericFieldsRoundTrip() = this compile """
    struct All {
        a: i8,
        b: i16,
        c: i32,
        d: i64,
        e: i128,
        f: u8,
        g: u16,
        h: u32,
        i: u64,
        j: u128,
        w: i24,
        v: i72,
        x: u256,
        fa: f32,
        fb: f64,
    }
    act main -> i32 {
        var s = All#{ a: -1, b: 2, c: 3, d: 4, e: 5, f: 6, g: 7, h: 8, i: 9, j: 10, w: 100, v: 200, x: 300, fa: 1.5'f32, fb: 2.5 }
        s.b = 9
        s.d = 44
        val r1 = s.a
        val r2 = s.b
        val r3 = s.c
        val r4 = s.d
        val r5 = s.e
        val r6 = s.f
        val r7 = s.g
        val r8 = s.h
        val r9 = s.i
        val r10 = s.j
        val r11 = s.w
        val r12 = s.v
        val r13 = s.x
        val r14 = s.fa
        val r15 = s.fb
        return 0
    }
    """ expect null

    // 泛型实例 T=i64 / T=f64 / T=i72 与普通 struct 字段同规则。
    @Test
    fun wideGenericInstanceField() = this compile """
    struct Box[T] {item: T}
    act main -> i32 {
        val b = Box[i64]#{ item: 5 }
        val c = Box[f64]#{ item: 1.5 }
        val d = Box[i72]#{ item: 7 }
        val r1 = b.item
        val r2 = c.item
        val r3 = d.item
        return 0
    }
    """ expect null

    // ----- 语句分隔:同一行必须写分号;花括号内的换行一律有效 -----

    @Test
    // 同一行的相邻语句必须用分号分隔:报点在第二条语句的开头(Syntax 类,SYN-001)。
    fun sameLineStatementsNeedSeparator() {
        val src = "act main -> i32 {\n    print(1) print(2)\n    return 0\n}"
        val result: Result = this run src
        assertTrue(result is Result.Compile, result.msg)
        val d = result.exception.diagnostics.single()
        assertEquals("同一行的语句之间必须有分号(或换行分隔)", d.message)
        assertEquals(Category.Syntax, d.category)
        assertEquals("SYN-001", d.code)
        assertEquals(2 to 13, d.span.line to d.span.left, d.span.toString())
    }

    @Test
    // 尾随 lambda 体里、嵌套块里同样生效:每处缺分隔符各报一条,都落在第二句开头
    // (第二句以名字开头时预测会多吃进这个名字,报点仍回到名字上)。
    fun separatorRequiredInsideLambdaAndNestedBlocks() {
        val src = "fun each(xs: []i32, f: fun(i32) -> i32) -> i32 { return f(xs[0]) }\n" +
            "act main -> i32 {\n" +
            "    run { -> print(1) print(2) }\n" +
            "    if true { val x = 1 return x }\n" +
            "    return each(#[1]) { *x -> val y = x y }\n" +
            "}\n"
        val result: Result = this run src
        assertTrue(result is Result.Compile, result.msg)
        val diags = result.exception.diagnostics
        assertEquals(3, diags.size, diags.toString())
        fun at(line: Int, needle: String) = line to src.lines()[line - 1].indexOf(needle)
        assertEquals(
            listOf(at(3, "print(2)"), at(4, "return x"), at(5, "y }")),
            diags.map { it.span.line to it.span.left },
        )
    }

    @Test
    // 缺分隔符藏在尾随 lambda 体内的嵌套块里:同样只有一条诊断,位置在第二句开头
    // (lambda 体整体出错时,解析器的首条错误落在 lambda 的开括号上)。
    fun separatorInsideNestedBlockInLambda() {
        val src = "fun each(xs: []i32, f: fun(i32) -> i32) -> i32 { return f(xs[0]) }\n" +
            "act main -> i32 {\n" +
            "    val r = each(#[1]) { *x ->\n" +
            "        if x > 0 { val y = 1 print(y) }\n" +
            "        x\n" +
            "    }\n" +
            "    return r\n" +
            "}\n"
        val result: Result = this run src
        assertTrue(result is Result.Compile, result.msg)
        val diags = result.exception.diagnostics
        assertEquals(1, diags.size, diags.toString())
        assertEquals(4 to src.lines()[3].indexOf("print(y)"), diags.single().span.line to diags.single().span.left)
    }

    @Test
    // 级别照旧可调:降为警告/忽略时,按"补上分号"的完整语法树继续编译。
    fun separatorLevelIsAdjustable() {
        val src = "act main -> i32 {\n    print(1) print(2)\n    return 0\n}"
        Compiler(lint = LintSettings(mapOf("layout-separator" to LintLevel.Ignore))).emitLlvm(src)
        val bag = DiagnosticBag()
        Parse.parse(src, "test.lm", bag, lenient = true, lint = LintSettings(mapOf("layout-separator" to LintLevel.Warning)))
        assertEquals(1, bag.all.size, bag.all.toString())
        assertEquals(Severity.Warning, bag.all.single().severity)
    }

    @Test
    // 分号纪律不变:前后都必须有语句(打头/尾随/连续分号非法);分号后换行再接语句有效。
    fun semicolonMustBeEffective() {
        this run "act main -> i32 { ; return 0 }" compile "无效的分号"
        this run "act main -> i32 { print(1); }" compile "无效的分号"
        this run "act main -> i32 { print(1);; print(2); return 0 }" compile "无效的分号"
        this compile "act main -> i32 {\n    print(1);\n    return 0\n}" expect null
    }

    @Test
    // 花括号内的换行一律有效,花括号嵌在实参表里也一样:实参位 lambda 的语句各占一行照常;
    // 表达式跨行要加括号,不加括号即"表达式在换行处被中断"(报点在换行处)。
    fun newlineIsSignificantInsideBracesWithinParens() {
        val pre = "fun each(xs: []i32, f: fun(i32) -> i32) -> i32 { return f(xs[0]) }\n" +
            "act main -> i32 {\n" +
            "    print(each(#[1]) { *x ->\n"
        val post = "        y\n    })\n    return 0\n}\n"
        this compile pre + "        val y = x + 1\n" + post expect null
        this compile pre + "        val y = (x +\n            1)\n" + post expect null
        val d = this compile pre + "        val y = x +\n            1\n" + post compileDiagnostic "表达式在换行处被中断"
        assertEquals(4, d.span.line, d.message)
    }

    @Test
    // struct 字面量嵌在实参表里:字段各占一行照常;字段值跨行同样要加括号。
    fun structLiteralInCallArgumentsFollowsTheSameRule() {
        val pre = "struct P { x: i32, y: i32 }\nfun take(p: P) -> i32 { return p.x + p.y }\n" +
            "act main -> i32 {\n    print(take(P#{\n"
        val post = "        y: 3,\n    }))\n    return 0\n}\n"
        this compile pre + "        x: (1 +\n            2),\n" + post expect null
        val d = this compile pre + "        x: 1 +\n            2,\n" + post compileDiagnostic "表达式在换行处被中断"
        assertEquals(5, d.span.line, d.message)
    }
}
