package lumos

import lumos.entry.Compiler
import lumos.ast.BindKind
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreProgram
import lumos.core.passes.CoreWalk
import lumos.entry.lsp.SymbolQuery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 泛型函数(fun/act,单态化通道):推断、实例化键、对象域共享、高阶与 UFCS。 */
class GenericTest : LumosTest() {
    @Test
    fun identityAcrossScalarWidths() {
        runs(
            """
            fun id[T](x: T) -> T { return x }
            act main -> i32 {
                print(id(5))
                print(id(2'i64))
                print(id(7'u8))
                return 0
            }
            """.trimIndent(),
            "5\n2\n7\n",
        )
    }

    @Test
    fun conditionalPickInfersFromBranches() {
        runs(
            """
            fun pick[T](c: bool, a: T, b: T) -> T { return if c { a } else { b } }
            act main -> i32 {
                print(pick(false, 10, 20))
                print(pick(true, 1'i64, 2'i64))
                return 0
            }
            """.trimIndent(),
            "20\n1\n",
        )
    }

    @Test
    fun higherOrderGenericWithLambda() {
        runs(
            """
            fun twice[T](x: T, f: fun(T) -> T) -> T { return f(f(x)) }
            act main -> i32 {
                val inc = { v: i32 -> v + 1 }
                print(twice(5, inc))
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

    @Test
    fun objectDomainSharesOneBody() {
        // string 与 struct 实例共享 id$Obj 体:IR 中该修饰名只出现一次。
        val src = """
            fun id[T](x: T) -> T { return x }
            struct P { n: i32 }
            act main -> i32 {
                print(id("hey"))
                val p = id(P#{ n: 3 })
                print(p.n)
                return 0
            }
        """.trimIndent()
        runs(src, "hey\n3\n")
        val ir = Compiler().emitLlvm(src)
        val defines = ir.lines().count { it.startsWith("define") && it.contains("fn_id") && it.contains("Obj") }
        assertEquals(1, defines)
        val core = Compiler().lowerToCore(src)
        assertTrue(core.functions.any { it.name == "id\$Obj" })
        assertTrue(core.functions.none { it.name == "id\$string" || it.name == "id\$P" })
    }

    @Test
    fun arrayElementGeneric() {
        runs(
            """
            fun first[T](a: []T, d: T) -> T { return if len(a) > 0 { a[0] } else { d } }
            act main -> i32 {
                print(first(#[10, 20], -1))
                print(first(i32#[], -1))
                return 0
            }
            """.trimIndent(),
            "10\n-1\n",
        )
    }

    @Test
    fun pseudoWildcardMaterializesIntoInference() {
        // 无后缀字面量作通配:id(5) 的 5 物化进推断结果 i32。
        runs(
            """
            fun add[T](a: T, b: T) -> T { val s: T = b ; return a }
            act main -> i32 {
                print(add(1, 2'i64))
                return 0
            }
            """.trimIndent(),
            "1\n",
        )
    }

    @Test
    fun inferenceConflictAndUninferrableAreNamed() {
        assertDiagnostic(
            "fun f[T](a: T, b: T) -> T { return a } act main -> i32 { print(f(1'i32, 2'i64)) ; return 0 }",
            "类型实参推断冲突",
        )
        assertDiagnostic(
            "fun f[T](a: bool) -> i32 { return 0 } act main -> i32 { print(f(true)) ; return 0 }",
            "无法推断 T",
        )
    }

    @Test
    fun literalRangeCheckedAtInstantiation() {
        // 伪值吸收进 Var 后,替换期做值域检查:u8 实例装不下 300。
        assertDiagnostic(
            "fun g[T](x: T) -> T { val z: T = 300 ; return x } act main -> i32 { print(g(1'u8)) ; return 0 }",
            "实例化 g" + "\$u8:字面量 300 超出 u8 值域",
        )
    }

    @Test
    fun unconstrainedOperationsOnTAreRejected() {
        assertDiagnostic(
            "fun bad[T](a: T, b: T) -> T { return a + b } act main -> i32 { print(bad(1, 2)) ; return 0 }",
            "运算两边必须是同一数值类型",
        )
    }

    @Test
    fun genericFunctionValueAndStructAndDefRejected() {
        assertDiagnostic(
            "fun g[T](x: T) -> T { return x } act main -> i32 { val f = g ; return 0 }",
            "泛型函数不能作为函数值",
        )
        assertDiagnostic("struct S[T] { x: i32 } act main -> i32 { return 0 }", "泛型参数 T 未使用")
        assertDiagnostic("def d[T](x: T) -> T { return x } act main -> i32 { return 0 }", "def 不支持泛型")
    }

    @Test
    fun ufcsOnGenericFunction() {
        runs(
            """
            fun sealed[T](v: T, salt: i32) -> i32 { return salt }
            act main -> i32 {
                print(5.sealed(9))
                return 0
            }
            """.trimIndent(),
            "9\n",
        )
    }

    @Test
    fun nestedGenericCalls() {
        runs(
            """
            fun id[T](x: T) -> T { return x }
            act main -> i32 {
                print(id(id(5)))
                return 0
            }
            """.trimIndent(),
            "5\n",
        )
    }

    @Test
    fun castThenComparisonDoesNotAmbiguate() {
        // 裸 cast 目标后的 < 无闭合 > 自然回退为比较:x as i32 < y 即 (x as i32) < y。
        // (同型 cast 会被点名拒绝,用 i64 目标构造真实转换。)
        runs(
            """
            act main -> i32 {
                val a: i32 = 1
                val b: i64 = 2
                print(if a as i64 < b { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "1\n",
        )
        // 同型 as 合法但记警告——除非承担物化(无后缀字面量)或泛型绑定。
        runs("act main -> i32 { print(5 as i32) ; return 0 }", "5\n")
        val warn = Compiler()
        warn.emitLlvm("act main -> i32 { val a: i32 = 1 ; print(a as i32) ; return 0 }")
        assertTrue(warn.warnings.any { it.message.contains("同型转换未承担约束或物化") }, warn.warnings.toString())
    }

    @Test
    fun postfixAsConstrainsReturnTypeGeneric() {
        // 后置 as 约束:返回位 T 经 as 目标绑定(foo(x) as T 的机制——
        // 与数字字面量的期望自适应同构)。
        runs(
            """
            fun zero[T]() -> T { return 0 }
            act main -> i32 {
                val a = zero() as i32
                val b: i64 = zero()
                print(a + a)
                print(b + 1)
                return 0
            }
            """.trimIndent(),
            "0\n1\n",
        )
    }

    @Test
    fun unconstrainedAndUnusedGenericsAreNamed() {
        assertDiagnostic(
            "fun z[T]() -> T { return 0 } act main -> i32 { print(z()) ; return 0 }",
            "无法推断 T(实参/期望位都未约束,可用 as 约束或标注期望)",
        )
        assertDiagnostic(
            "fun f[T](x: i32) -> i32 { return x } act main -> i32 { return 0 }",
            "泛型参数 T 未使用(必须出现在参数或返回类型,否则无法约束)",
        )
    }

    @Test
    fun sameTypeAsWarnsOnlyWhenRedundant() {
        // 物化豁免:5 as i32 的 5 原本是伪类型,as 承担了物化。
        val m = Compiler()
        m.emitLlvm("act main -> i32 { print(5 as i32) ; print(0 as i32) ; return 0 }")
        assertTrue(m.warnings.none { it.message.contains("同型转换") }, m.warnings.toString())
        // 泛型绑定豁免:zero() 的 T 正是由 as 绑定的。
        val g = Compiler()
        g.emitLlvm("fun zero[T]() -> T { return 0 }\nact main -> i32 { print(zero() as i32) ; return 0 }")
        assertTrue(g.warnings.none { it.message.contains("同型转换") }, g.warnings.toString())
        // 不豁免:T 已由实参绑定,as 冗余 → 警告。
        val r = Compiler()
        r.emitLlvm("fun echo[T](v: T) -> T { return v }\nact main -> i32 { print(echo(5) as i32) ; return 0 }")
        assertTrue(r.warnings.any { it.message.contains("同型转换未承担") }, r.warnings.toString())
    }

    @Test
    fun genericTemplateDefiningLambdaUsesInstanceFrames() {
        runs(
            """
            fun apply[T](x: T, f: fun(T) -> T) -> T {
                val g = { y: T -> f(y) }
                return g(x)
            }
            act main -> i32 {
                print(apply(5, { v: i32 -> v + 1 }))
                return 0
            }
            """.trimIndent(),
            "6\n",
        )
    }

    @Test
    fun genericResultInstanceKeepsImmediateAndParameterMetadata() {
        val core = Compiler().lowerToCore(
            """
            variant Err { bad }
            fun choose[T](var x: T) -> T or Err { return x }
            act main -> i32 {
                var value = 5
                print(choose(value) or 0)
                return 0
            }
            """.trimIndent(),
        )

        val instance = core.functions.single { it.name == "choose\$i32" }
        assertTrue(instance.immediate)
        assertEquals(listOf(SemaType.I32), instance.params.map { it.type })
        assertEquals(listOf(BindKind.Var), instance.params.map { it.kind })

        var call: CoreCallExpr? = null
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreCallExpr && (expr.callee as? CoreNameExpr)?.name == instance.name) {
                    call = expr
                }
                super.walkExpr(expr)
            }
        }.also { walker -> core.functions.forEach { walker.walkBlock(it.body) } }

        val callExpr = assertNotNull(call)
        val symbol = assertIs<FunSymbol>((callExpr.callee as? CoreNameExpr)?.symbol)
        assertTrue(symbol.type.immediate)
        assertEquals(listOf(SemaType.I32), symbol.type.params)
        assertEquals(instance.params.map { it.kind }, symbol.paramKinds)
    }

    @Test
    fun genericMarkParameterKeepsCallAndRuntimeSignaturesAligned() {
        val src = """
            mark Read
            fun f[T](x: T, r: Read) -> T { return x }
            act main -> i32 {
                print(f(41, Read))
                return 0
            }
        """.trimIndent()
        runs(src, "41\n")

        val core = Compiler().lowerToCore(src)
        val instance = core.functions.single { it.name == "f\$i32" }
        assertEquals(listOf(SemaType.I32), instance.params.map { it.type })
        val call = findCall(core, instance.name)
        val symbol = assertIs<FunSymbol>((call.callee as? CoreNameExpr)?.symbol)
        assertEquals(listOf(SemaType.I32, SemaType.Mark("Read")), symbol.type.params)
        assertEquals(listOf(BindKind.Val, BindKind.Val), symbol.paramKinds)
        assertEquals(2, call.args.size)
    }

    @Test
    fun genericTypeVariableBoundToMarkIsErasedAtRuntimeBoundary() {
        val src = """
            mark Read
            fun ident[T](x: T) -> T { return x }
            act main -> i32 {
                val ignored: Read = ident(Read)
                return 0
            }
        """.trimIndent()
        runs(src, "")

        val core = Compiler().lowerToCore(src)
        // 修饰键是注入性编码(名字承载类型带种类字母+长度前缀,见 mangleTypeKey):mark Read → M4:Read。
        val instance = core.functions.single { it.name == "ident\$M4:Read" }
        assertEquals(emptyList(), instance.params)
        assertEquals(SemaType.Mark("Read"), instance.retType)
        val call = findCall(core, instance.name)
        val symbol = assertIs<FunSymbol>((call.callee as? CoreNameExpr)?.symbol)
        assertEquals(listOf(SemaType.Mark("Read")), symbol.type.params)
        assertEquals(SemaType.Mark("Read"), symbol.type.ret)
        assertEquals(listOf(BindKind.Val), symbol.paramKinds)
        assertEquals(1, call.args.size)
        assertEquals(SemaType.Mark("Read"), call.args.single().type)
    }

    @Test
    fun genericTypeVariableInsidePointerIsSubstituted() {
        val core = Compiler().lowerToCore(
            """
            ffi fun getRawAddr() -> Addr[i32]
            fun consume[T](p: [T], a: Addr[T]) -> i32 { return 1 }
            fun forward[T](p: [T], a: Addr[T]) -> i32 { return consume(p, a) }
            act main -> i32 {
                val address = getRawAddr()
                val pointer: [i32] = address bitcast [i32]
                print(forward(pointer, address))
                return 0
            }
            """.trimIndent(),
        )

        val expectedParams = listOf(SemaType.Ptr(SemaType.I32), SemaType.Addr(SemaType.I32))
        assertEquals(expectedParams, core.functions.single { it.name == "consume\$i32" }.params.map { it.type })
        assertEquals(expectedParams, core.functions.single { it.name == "forward\$i32" }.params.map { it.type })
    }

    @Test
    fun genericCallAsStatementReportsUnusedResult() {
        assertDiagnostic(
            """
            fun ident[T](x: T) -> T { return x }
            act main -> i32 {
                ident(1)
                return 0
            }
            """.trimIndent(),
            "函数调用结果未被使用",
        )
    }

    @Test
    fun genericTemplateNestedCompositeCallInfersInstance() {
        runs(
            """
            fun first[T](a: []T, d: T) -> T {
                return if len(a) > 0 { a[0] } else { d }
            }
            fun outer[T](a: []T, d: T) -> T {
                return first(a, d)
            }
            act main -> i32 {
                print(outer(#[1], 2))
                return 0
            }
            """.trimIndent(),
            "1\n",
        )
    }

    @Test
    fun genericTemplateNestedResultAndFunctionCallInfersInstance() {
        runs(
            """
            variant Err { bad }
            fun accept[T](r: Result[T, Err], f: fun(T) -> T) -> i32 { return 1 }
            fun forward[T](r: Result[T, Err], f: fun(T) -> T) -> i32 {
                return accept(r, f)
            }
            act main -> i32 {
                val result: Result[i32, Err] = Result::ok(1)
                val callback = { value: i32 -> value + 1 }
                print(forward(result, callback))
                return 0
            }
            """.trimIndent(),
            "1\n",
        )
    }

    @Test
    fun recursiveGenericInstanceIsReservedBeforeBodyCopy() {
        val core = Compiler().lowerToCore(
            """
            fun loop[T](x: T) -> T { return loop(x) }
            act main -> i32 {
                print(loop(1))
                return 0
            }
            """.trimIndent(),
        )

        assertTrue(core.functions.any { it.name == "loop\$i32" })
        findCall(core, "loop\$i32")
    }

    @Test
    fun lambdaReturningStoredResultKeepsImmediateFalse() {
        val src = """
            variant Err { bad }
            fun make() -> Result[i32, Err] { return Result::ok(1) }
            fun take(r: Result[i32, Err]) -> i32 { return r or 0 }
            act main -> i32 {
                val f: fun(Result[i32, Err]) -> Result[i32, Err] = ({ r: Result[i32, Err] -> r })
                print(take(f(make())))
                return 0
            }
        """.trimIndent()
        runs(src, "1\n")

        val core = Compiler().lowerToCore(src)
        assertFalse(core.functions.single { it.name == "make" }.immediate)
    }

    @Test
    fun genericImmediateResultMustBeHandledAtCallSite() {
        assertDiagnostic(
            """
            variant Err { bad }
            fun f[T](x: T) -> T or Err { return x }
            act main -> i32 {
                val saved = f(1)
                return 0
            }
            """.trimIndent(),
            "返回 T or E 的调用必须立即使用 or 或 wrap",
        )
    }

    @Test
    fun genericTemplateLambdaLeaveUsesInstanceFrame() {
        runs(
            """
            fun apply[T](x: T) -> T {
                val g = L@{ y: T -> leave@L y }
                return g(x)
            }
            act main -> i32 {
                print(apply(5))
                return 0
            }
            """.trimIndent(),
            "5\n",
        )
    }

    @Test
    fun hoverShowsSubstitutedReturnType() {
        val src = "fun id[T](x: T) -> T { return x }\nact main -> i32 {\n    val a = id(5)\n    print(a)\n    return 0\n}"
        // 悬停引用处(3 行 0 基的 print(a)):a 的类型是替换后的 i32。
        val h = SymbolQuery.hover(src, "t.lm", 3, 10)
        assertTrue(h != null && h.contains("val a: i32"), h ?: "")
    }

    private fun findCall(core: CoreProgram, calleeName: String): CoreCallExpr {
        var call: CoreCallExpr? = null
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreCallExpr && (expr.callee as? CoreNameExpr)?.name == calleeName) {
                    call = expr
                }
                super.walkExpr(expr)
            }
        }.also { walker -> core.functions.forEach { walker.walkBlock(it.body) } }
        return assertNotNull(call)
    }
}
