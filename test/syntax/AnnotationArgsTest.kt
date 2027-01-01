package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import lumos.shared.diag.CompileError

/**
 * 注解实参与调用实参的统一文法(docs/system-programming.md §2.1):
 * 值参(表达式,按序)在前、命名参(name = 表达式)在后;注解实参在 Check
 * 折常量并就地字面化;调用点命名实参按形参名绑定。
 */
class AnnotationArgsTest : LumosTest() {
    @Test
    fun callSiteNamedArgumentsBind() {
        // 全命名:按形参名绑定,顺序无关。
        this run "act add(a: i32, b: i32) -> i32 { return a + b }\nact main -> i32 { print(add(b = 20, a = 22)); return 0 }" expect "42\n"
        // 位置 + 命名混用:位置在前。
        this run "act sub(a: i32, b: i32) -> i32 { return a - b }\nact main -> i32 { print(sub(10, b = 3)); return 0 }" expect "7\n"
    }

    @Test
    fun callSiteNamedArgumentsRejected() {
        // 未知形参点名。
        val unknown = assertFailsWith<CompileError> {
            Compiler().lowerToCore("act f(a: i32) -> i32 { return a }\nact main -> i32 { return f(x = 1) }")
        }
        assertContains(unknown.message!!, "f 没有形参 x")
        // 命名实参后跟位置实参点名。
        val order = assertFailsWith<CompileError> {
            Compiler().lowerToCore("act f(a: i32, b: i32) -> i32 { return a }\nact main -> i32 { return f(a = 1, 2) }")
        }
        assertContains(order.message!!, "命名实参后不能跟位置实参")
        // 重复形参点名。
        val dup = assertFailsWith<CompileError> {
            Compiler().lowerToCore("act f(a: i32) -> i32 { return a }\nact main -> i32 { return f(a = 1, a = 2) }")
        }
        assertContains(dup.message!!, "形参 a 重复传参")
    }

    @Test
    fun annotationConstantExpressionsFold() {
        // 值实参是表达式:拼接在 Check 折常量,段名落地。
        val ir = Compiler().emitLlvm(
            """
            @section(".boot" + ".ext", sealed = true) ffi val Magic: u32 = h'12345678
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        assertContains(ir, ".boot.ext")
        // 命名参 sealed = true 经预导入常量解析(Bool)。
        assertContains(ir, "llvm.used")
    }

    // 注解文法放开空括号(@name())之后:@requires()/@ensures() 的形态诊断照常报出,但 checkFun
    // 随后仍用 single() 取条件——空列表与多元素都直接抛异常,已报的诊断随 Java 堆栈丢失
    // (fun/act/def、带不带 @checked 都崩)。checkFun 现在跳过形态不对的契约注解。
    @Test
    fun malformedContractAnnotationsAreDiagnosticsNotCrashes() {
        val cases = listOf(
            "@checked @requires()\nfun f(x: i32) -> i32 { return x + 1 }" to "@requires 需要恰一个布尔表达式",
            "@checked @ensures()\nfun f(x: i32) -> i32 { return x + 1 }" to "@ensures 需要恰一个布尔表达式",
            "@checked @requires(x > 0, x < 10)\nfun f(x: i32) -> i32 { return x + 1 }" to "@requires 需要恰一个布尔表达式",
            "@checked @ensures(result > 0, result < 100)\nfun f(x: i32) -> i32 { return x + 1 }" to "@ensures 需要恰一个布尔表达式",
            "@checked @ensures() act h(x: i32) -> i32 { return x + 1 }" to "@ensures 需要恰一个布尔表达式",
            "@checked @requires() def e(x: i32) -> i32 { return x + 1 }" to "@requires 需要恰一个布尔表达式",
        )
        for ((decl, expected) in cases) {
            val e = assertFailsWith<CompileError> { Compiler().lowerToCore("$decl\nact main -> i32 { return 0 }") }
            assertContains(e.message!!, expected)
        }
    }

    // 实参个数的校验此前只在带体函数上做(validateAnnotations 的调用点):常量、无体 ffi 声明
    // 与 use 上的 @when() 被静默接受——同一条注解写在 fun 上报「需要恰一个条件表达式」。
    // 校验抽成 DiagnosticBag 的扩展,三处各补一个调用点;放置(哪些声明允许哪些注解)不在此列。
    @Test
    fun annotationArityCheckedOnEveryDeclKind() {
        this run "@when()\nval x = 1\nact main -> i32 { print(x); return 0 }" compile "@when 需要恰一个条件表达式"
        this run "@when()\n@normal ffi fun abs(x: i32) -> i32\nact main -> i32 { return 0 }" compile "@when 需要恰一个条件表达式"
        // use 的注解在装载阶段(Load)校验。
        val entry = "examples/no-manifest/algorithms/user.lm"
        val onUse = assertFailsWith<CompileError> {
            Compiler().emitLlvm("@when()\nuse list = \"list.lm\"\nact main -> i32 { return 0 }", entry)
        }
        assertContains(onUse.message!!, "@when 需要恰一个条件表达式")
        // 对照:形态正确的注解在这些位置照常工作。
        this run "@when(true)\nval x = 1\n@section(\".boot\") ffi val Magic: u32 = h'12345678\nact main -> i32 { print(x) ; print(Magic) ; return 0 }" expect "1\n305419896\n"
        Compiler().emitLlvm("@when(true)\nuse list = \"list.lm\"\nact main -> i32 { return 0 }", entry)
    }

    @Test
    fun whenConditionsAreExpressions() {
        // @when 条件是普通常量表达式:逻辑组合、%%manifest 路径、预导入
        // 常量(true)混合。
        val out = Compiler().emitLlvm(
            """
            @when(%%manifest.arch == "amd64" && true)
            act main -> i32 { print("amd64"); return 0 }
            """.trimIndent(),
        )
        assertContains(out, "amd64")
    }

    @Test
    fun memLevelTakesString() {
        // @mem 级别迁移为字符串实参。
        val unknown = assertFailsWith<CompileError> {
            Compiler().lowerToCore(
                "@mem(\"fast\")\nfun f() -> i32 { return 0 }\nact main -> i32 { return 0 }",
            )
        }
        assertContains(unknown.message!!, "未知的 @mem 级别 fast")
    }

    @Test
    fun annotationDefCallsEvaluate() {
        // 注解实参的 def 直呼(RFC §6 切片 2):被调体按需拉过体检查后受限
        // 解释——嵌套调用、形参绑定、拼接全链。
        val ir = Compiler().emitLlvm(
            """
            def id(s: string) -> string = s
            def base() -> string = "boot"
            def seg() -> string = id(base() + ".ext")
            @section(seg()) ffi val Magic: u32 = h'12345678
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        assertContains(ir, "section \"boot.ext\"")
    }

    @Test
    fun annotationDefValueCycleRejected() {
        // def 值互指(RFC §2:值循环非法,运行时互递归不受影响)——环点名。
        val e = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                def a() -> string = b()
                def b() -> string = a()
                @section(a()) ffi val Magic: u32 = h'12345678
                act main -> i32 { return 0 }
                """.trimIndent(),
            )
        }
        assertContains(e.message!!, "编译期循环")
    }

    @Test
    fun annotationNonDefCalleeRejected() {
        // 注解实参 v1 只开放 def 直呼:运行时函数被调点名。
        val e = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                fun f() -> string = "x"
                @section(f()) ffi val Magic: u32 = h'12345678
                act main -> i32 { return 0 }
                """.trimIndent(),
            )
        }
        assertContains(e.message!!, "不是用户 def 函数")
    }

    @Test
    fun annotationDefDiagnosticsDeduped() {
        // 体检查统一通道(RFC §6 切片 3):同一有错 def 被两个注解调用,
        // 体错误只点名一次(ensure 相位去重),且带错 def 不进求值器——
        // 无「运算两侧种类不匹配」的求值器次生。
        val e = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                def bad() -> string = "x" + 1
                @section(bad()) ffi val A: u32 = h'1
                @section(bad()) ffi val B: u32 = h'2
                act main -> i32 { return 0 }
                """.trimIndent(),
            )
        }
        val msgs = e.diagnostics.map { it.message }
        assertContains(msgs.joinToString(), "类型不匹配：期望 Str")
        assertEquals(1, msgs.count { it.contains("类型不匹配：期望 Str") }, "体错误应只点名一次")
        assertEquals(0, msgs.count { it.contains("运算两侧种类不匹配") }, "带错 def 不应进求值器")
    }
}
