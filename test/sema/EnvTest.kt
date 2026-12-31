package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * env 隐式环境:`@env([val|var] t: T)` 声明直接依赖(值类型→值注册表,不得拥有身份;
 * 绑定名是隐式参数),块头 `@env { ... }` 与声明级注解合并;间接依赖由推导 pass
 * 求传递闭包(with 遮蔽位吸收不外传);`with RngEnv#{seed: 42} { }` 遮蔽(更新不外泄);
 * act 入口无提供即编译错误;泛型模板参与推导(env 类型一律具体,实例继承模板依赖集)。
 * 穿参复用 var 参数的 inout ABI(Desugar 追加隐式参数与隐式实参),无依赖函数零成本。
 */
class EnvTest : LumosTest() {
    private fun diagnosticsOf(src: String, lint: LintSettings = LintSettings()): List<Diagnostic> {
        val c = Compiler(lint = lint)
        return try {
            c.emitLlvm(src.trimIndent(), "test.lm")
            c.warnings
        } catch (e: CompileError) {
            e.diagnostics
        }
    }

    private fun lintOf(slug: String, level: LintLevel): LintSettings =
        LintSettings().with(slug, level)!!

    private val prng = """
        struct RngEnv { seed: i32 }

        @env(r: RngEnv)
        fun rand() -> i32 {
            r.seed = (r.seed * 11035 + 12345) % 1000
            return r.seed
        }
    """

    @Test
    fun deterministicSequenceFromSeed() = this run """
        $prng
        act main -> i32 {
            with RngEnv#{seed: 42} {
                print(rand())
                print(rand())
                print(rand())
            }
            return 0
        }
    """ expect "815\n870\n795\n"

    @Test
    fun indirectDependencyInferred() = this run """
        $prng
        fun next2() -> i32 {
            return rand() * 10000 + rand()
        }
        act main -> i32 {
            with RngEnv#{seed: 7} {
                print(next2())
            }
            return 0
        }
    """ expect "5900995\n"

    @Test
    fun nestedUpdatesVisibleToCaller() = this run """
        $prng
        @env(q: RngEnv)
        fun current() -> i32 { return q.seed }
        act main -> i32 {
            with RngEnv#{seed: 42} {
                print(rand())
                print(current())
            }
            return 0
        }
    """ expect "815\n815\n"

    @Test
    fun withShadowingDoesNotEscape() = this run """
        $prng
        act main -> i32 {
            with RngEnv#{seed: 42} {
                print(rand())
                with RngEnv#{seed: 1} {
                    print(rand())
                }
                print(rand())
            }
            return 0
        }
    """ expect "815\n380\n870\n"

    @Test
    fun actEntryWithoutProviderRejected() = this run """
        $prng
        act main -> i32 {
            print(rand())
            return 0
        }
    """ compile "act 入口必须经 `with RngEnv#{...} { }` 提供初值"

    // ---- 声明位校验 ----

    @Test
    fun envOnFfiRejected() = this run """
        struct RngEnv { seed: i32 }
        @env(r: RngEnv)
        @normal ffi fun c_rand() -> i32
        act main -> i32 { return 0 }
    """ compile "ffi 声明不能带 @env"

    @Test
    fun envOnActRejected() = this run """
        struct RngEnv { seed: i32 }
        @env(r: RngEnv)
        act main -> i32 { return 0 }
    """ compile "act 不能带 @env"

    // ---- 泛型 env(env 类型一律具体 struct,实例原样继承模板依赖集) ----

    @Test
    fun genericFunWithEnv() = this run """
        $prng
        @env(r: RngEnv)
        fun pick[T](x: T, y: T) -> T {
            return if rand() % 2 == 0 { x } else { y }
        }
        act main -> i32 {
            with RngEnv#{seed: 42} {
                print(pick(10, 20))
                print(pick("x", "y"))
            }
            return 0
        }
    """ expect "20\nx\n"

    @Test
    fun genericInferredEnvDep() = this run """
        $prng
        fun twice[T](x: T) -> i32 {
            return rand() + rand()
        }
        act main -> i32 {
            with RngEnv#{seed: 7} {
                print(twice(1))
                print(twice("a"))
            }
            return 0
        }
    """ expect "1585\n465\n"

    @Test
    fun nestedGenericEnvCalls() = this run """
        $prng
        fun inner[T](x: T) -> i32 { return rand() }
        fun outer[T](x: T) -> i32 { return inner(x) * 10 + rand() }
        act main -> i32 {
            with RngEnv#{seed: 3} {
                print(outer(0))
            }
            return 0
        }
    """ expect "4595\n"

    @Test
    fun genericEnvMissingProviderRejected() = this run """
        struct RngEnv { seed: i32 }
        @env(r: RngEnv)
        fun rand[T](x: T) -> i32 {
            r.seed = (r.seed * 11035 + 12345) % 1000
            return r.seed
        }
        act main -> i32 {
            print(rand(1))
            return 0
        }
    """ compile "act 入口必须经 `with RngEnv#{...} { }` 提供初值"

    // with 遮蔽位吸收依赖:函数内部自给自足,不强迫调用方携带。
    @Test
    fun withAbsorbsDependency() = this run """
        $prng
        fun seeded[T](x: T) -> i32 {
            with RngEnv#{seed: 1} {
                return rand()
            }
        }
        act main -> i32 {
            print(seeded(0))
            print(seeded("b"))
            return 0
        }
    """ expect "380\n380\n"

    // env 类型不能是类型参数(注册位解析,类型参数名不在作用域)。
    @Test
    fun genericEnvTypeParamRejected() = this run """
        @env(t: T)
        fun f[T](x: T) -> T { return x }
        act main -> i32 { return 0 }
    """ compile "未定义"

    @Test
    fun builtinEnvTypeIsLintErrorByDefault() {
        val src = """
            @env(r: i32)
            fun rand() -> i32 { return r }
            act main -> i32 { return 0 }
        """.trimIndent()
        val defaultDiags = diagnosticsOf(src)
        val hit = defaultDiags.filter { it.code == "TYP-008" }
        assertEquals(1, hit.size, defaultDiags.joinToString("\n") { it.toString() })
        assertEquals(Severity.Error, hit.single().severity)
        assertTrue("内建类型" in hit.single().message, hit.single().message)

        val warn = diagnosticsOf(src, lintOf("env-builtin-type", LintLevel.Warning))
        val warned = warn.single { it.code == "TYP-008" }
        assertEquals(Severity.Warning, warned.severity)
        assertTrue(warn.none { it.severity == Severity.Error }, warn.joinToString("\n") { it.toString() })

        val ignored = diagnosticsOf(src, lintOf("env-builtin-type", LintLevel.Ignore))
        assertTrue(ignored.none { it.code == "TYP-008" }, ignored.joinToString("\n") { it.toString() })
        assertTrue(ignored.none { it.severity == Severity.Error }, ignored.joinToString("\n") { it.toString() })
    }

    @Test
    fun duplicateEnvTypeRejected() = this run """
        struct RngEnv { seed: i32 }
        @env(a: RngEnv, b: RngEnv)
        fun rand() -> i32 { return a.seed }
        act main -> i32 { return 0 }
    """ compile "重复声明"

    @Test
    fun envBindNameCollidesWithParam() = this run """
        struct RngEnv { seed: i32 }
        @env(seed: RngEnv)
        fun rand(seed: i32) -> i32 { return seed }
        act main -> i32 { return 0 }
    """ compile "重名"

    @Test
    fun nonEnvAnnotationWithArgsRejected() = this run """
        @rawmem(x: i32)
        fun f() -> i32 { return 0 }
        act main -> i32 { return 0 }
    """ compile "不接受参数"

    // ---- 门禁 ----

    @Test
    fun envFunAsValueRejected() = this run """
        $prng
        act main -> i32 {
            val f = rand
            return 0
        }
    """ compile "不能作为函数值"

    @Test
    fun lambdaEnvDependencyRejected() = this run """
        $prng
        act main -> i32 {
            with RngEnv#{seed: 42} {
                val f = lambda { -> rand() }
                print(f())
            }
            return 0
        }
    """ compile "lambda 暂不支持 env 依赖"

    @Test
    fun lambdaEnvAnnotationRejected() = this run """
        struct RngEnv { seed: i32 }
        act main -> i32 {
            val f = lambda @env(r: RngEnv) { -> 0 }
            return f()
        }
    """ compile "lambda 暂不支持 @env"

    // ---- 递归环 fixpoint ----

    @Test
    fun recursionCycleInferred() = this run """
        struct RngEnv { seed: i32 }
        @env(r: RngEnv)
        fun rand() -> i32 {
            r.seed = (r.seed * 11035 + 12345) % 1000
            return r.seed
        }
        fun even(n: i32) -> i32 {
            return if n <= 0 { rand() } else { odd(n - 1) }
        }
        fun odd(n: i32) -> i32 {
            return if n <= 0 { rand() } else { even(n - 1) }
        }
        act main -> i32 {
            with RngEnv#{seed: 3} {
                print(even(3))
            }
            return 0
        }
    """ expect "450\n"

    // ---- 零成本 ----

    @Test
    fun genericEnvInstanceAbi() {
        val ir = Compiler().emitLlvm(
            """
            struct RngEnv { seed: i32 }
            @env(r: RngEnv)
            fun grand[T](x: T) -> i32 {
                r.seed = (r.seed * 11035 + 12345) % 1000
                return r.seed
            }
            fun gid[T](x: T) -> T { return x }
            act main -> i32 {
                with RngEnv#{seed: 1} {
                    print(grand(0))
                }
                print(gid(1))
                return 0
            }
            """.trimIndent(),
            "test.lm",
        )
        // 带 env 的实例签名携带 inout 槽;无 env 的实例签名不变。
        val grandLine = ir.lines().first { it.contains("define") && it.contains("fn_grand") }
        assertTrue(grandLine.contains("ptr"), "env 实例签名携带 inout 槽: $grandLine")
        val gidLine = ir.lines().first { it.contains("define") && it.contains("fn_gid") }
        assertTrue(!gidLine.contains("ptr"), "无 env 实例签名不变: $gidLine")
    }

    @Test
    fun envFreeFunctionAbiUnchanged() {
        val ir = Compiler().emitLlvm(
            """
            struct RngEnv { seed: i32 }
            @env(r: RngEnv)
            fun rand() -> i32 {
                r.seed = (r.seed * 11035 + 12345) % 1000
                return r.seed
            }
            fun add(a: i32, b: i32) -> i32 { return a + b }
            act main -> i32 { return 0 }
            """.trimIndent(),
            "test.lm",
        )
        // 无依赖函数签名不变;env 函数追加一个 inout 指针参数。
        assertTrue(ir.contains("define i32 @fn_add(i32 %0, i32 %1)"), "IR: $ir")
        val randLine = ir.lines().first { it.contains("define i32 @fn_rand(") }
        assertTrue(randLine.contains("ptr"), "env 隐式参数(inout 槽地址): $randLine")
    }

    // ---- 部分遮蔽(两种 env 类型) ----

    @Test
    fun partialShadowingKeepsOtherEntries() = this run """
        struct RngEnv { seed: i32 }
        struct LogEnv { level: i32 }

        @env(r: RngEnv)
        fun rand() -> i32 {
            r.seed = (r.seed * 11035 + 12345) % 1000
            return r.seed
        }
        @env(l: LogEnv)
        fun level() -> i32 { return l.level }
        fun both() -> i32 { return rand() * 10 + level() }
        act main -> i32 {
            with RngEnv#{seed: 42} {
                with LogEnv#{level: 7} {
                    print(both())
                }
                with LogEnv#{level: 9} {
                    print(both())
                }
            }
            return 0
        }
    """ expect "8157\n8709\n"

    // ---- 注解形态:块合并、裸 @env、空括号与相邻 lint ----

    @Test
    fun bareEnvAndBlockFormsAccepted() = this run """
        struct RngEnv { seed: i32 }
        @env(r: RngEnv) {
            fun rand() -> i32 {
                r.seed = (r.seed * 11035 + 12345) % 1000
                return r.seed
            }
            fun peek() -> i32 { return r.seed }
        }
        @env {
            @env(q: RngEnv)
            fun read() -> i32 { return q.seed }
        }
        @env
        fun plain() -> i32 { return 5 }
        @env {
            @env
            fun nestedBare() -> i32 { return 2 }
        }
        act main -> i32 {
            with RngEnv#{seed: 42} {
                print(rand())
                print(peek())
                print(read())
            }
            print(plain())
            print(nestedBare())
            return 0
        }
    """ expect "815\n815\n815\n5\n2\n"

    @Test
    fun duplicateEnvTypeAcrossMergedAnnotationsRejected() = this run """
        struct RngEnv { seed: i32 }
        @env(r: RngEnv) {
            @env(q: RngEnv)
            fun read() -> i32 { return r.seed + q.seed }
        }
        act main -> i32 { return 0 }
    """ compile "重复声明"

    @Test
    fun emptyEnvAnnotationIsWarningLint() {
        val src = """
            @env()
            fun f() -> i32 { return 1 }
            act main -> i32 { print(f()); return 0 }
        """.trimIndent()
        val ds = diagnosticsOf(src)
        val hit = ds.filter { it.code == "SYN-006" }
        assertEquals(1, hit.size, ds.joinToString("\n") { it.toString() })
        assertEquals(Severity.Warning, hit.single().severity)
        assertTrue(ds.none { it.severity == Severity.Error }, ds.joinToString("\n") { it.toString() })

        val strict = diagnosticsOf(src, lintOf("env-empty-args", LintLevel.Error))
        assertTrue(strict.any { it.code == "SYN-006" && it.severity == Severity.Error }, strict.joinToString("\n") { it.toString() })

        val ignored = diagnosticsOf(src, lintOf("env-empty-args", LintLevel.Ignore))
        assertTrue(ignored.none { it.code == "SYN-006" }, ignored.joinToString("\n") { it.toString() })

        val bare = diagnosticsOf(
            """
            @env
            fun f() -> i32 { return 1 }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        assertTrue(bare.none { it.code == "SYN-006" }, bare.joinToString("\n") { it.toString() })
    }

    @Test
    fun consecutiveEnvAnnotationsWarnButBlockPlusInnerDoesNot() {
        val src = """
            struct RngEnv { seed: i32 }
            struct LogEnv { level: i32 }
            @env(r: RngEnv)
            @env(l: LogEnv)
            fun both() -> i32 { return r.seed + l.level }
            act main -> i32 {
                with RngEnv#{seed: 1} {
                    with LogEnv#{level: 2} {
                        print(both())
                    }
                }
                return 0
            }
        """.trimIndent()
        val ds = diagnosticsOf(src)
        val hit = ds.filter { it.code == "SYN-007" }
        assertEquals(1, hit.size, ds.joinToString("\n") { it.toString() })
        assertEquals(Severity.Warning, hit.single().severity)
        assertTrue(ds.none { it.severity == Severity.Error }, ds.joinToString("\n") { it.toString() })

        val strict = diagnosticsOf(src, lintOf("env-consecutive", LintLevel.Error))
        assertTrue(strict.any { it.code == "SYN-007" && it.severity == Severity.Error }, strict.joinToString("\n") { it.toString() })

        val nested = diagnosticsOf(
            """
            struct RngEnv { seed: i32 }
            @env {
                @env(r: RngEnv)
                fun f() -> i32 { return r.seed }
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        assertTrue(nested.none { it.code == "SYN-007" }, nested.joinToString("\n") { it.toString() })
        assertTrue(nested.none { it.severity == Severity.Error }, nested.joinToString("\n") { it.toString() })

        val blockConsecutive = diagnosticsOf(
            """
            struct RngEnv { seed: i32 }
            struct LogEnv { level: i32 }
            @env(r: RngEnv) @env(l: LogEnv) {
                fun f() -> i32 { return r.seed + l.level }
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        assertTrue(blockConsecutive.any { it.code == "SYN-007" }, blockConsecutive.joinToString("\n") { it.toString() })
    }

    @Test
    fun envValueArgsRejected() = this run """
        struct RngEnv { seed: i32 }
        @env(RngEnv)
        fun f() -> i32 { return 0 }
        act main -> i32 { return 0 }
    """ compile "只接受绑定参数"

    // ---- 绑定名与类型同名:合法 + 默认 Warning;值位/类型位各归其位 ----

    @Test
    fun sameNameBindingValueAndTypePositions() = this run """
        struct Foo { x: i32 }
        @env(Foo: Foo)
        fun get() -> i32 {
            val copy: Foo = Foo
            return copy.x
        }
        act main -> i32 {
            with Foo#{ x: 7 } {
                print(get())
            }
            return 0
        }
    """ expect "7\n"

    @Test
    fun sameNameBindingTypeLint() {
        val src = """
            struct Foo { x: i32 }
            @env(Foo: Foo)
            fun get() -> i32 { return Foo.x }
            act main -> i32 { return 0 }
        """.trimIndent()
        val ds = diagnosticsOf(src)
        val hit = ds.filter { it.code == "NAM-005" }
        assertEquals(1, hit.size, ds.joinToString("\n") { it.toString() })
        assertEquals(Severity.Warning, hit.single().severity)
        assertTrue(ds.none { it.severity == Severity.Error }, ds.joinToString("\n") { it.toString() })

        val strict = diagnosticsOf(src, lintOf("env-bind-type-same-name", LintLevel.Error))
        assertTrue(strict.any { it.code == "NAM-005" && it.severity == Severity.Error }, strict.joinToString("\n") { it.toString() })

        val lowercase = diagnosticsOf(
            """
            struct Foo { x: i32 }
            @env(foo: Foo)
            fun get() -> i32 { return foo.x }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        assertTrue(lowercase.none { it.code == "NAM-005" }, lowercase.joinToString("\n") { it.toString() })
    }

    // ---- env 类型必须是值类型、不得拥有身份 ----

    @Test
    fun identityEnvTypeRejected() = this run """
        identity struct Cell { v: i32 }
        @env(c: Cell)
        fun f() -> i32 { return c.v }
        act main -> i32 { return 0 }
    """ compile "env 变量必须是值类型、不得拥有身份"

    @Test
    fun nestedIdentityEnvTypeRejected() {
        val d = (this run """
            identity struct Cell { v: i32 }
            struct Wrap { c: Cell }
            @env(w: Wrap)
            fun f() -> i32 { return w.c.v }
            act main -> i32 { return 0 }
        """) compileDiagnostic "env 变量必须是值类型、不得拥有身份"
        assertTrue("Wrap.c" in d.message, d.message)
    }

    @Test
    fun mutEnvTypeRejected() = this run """
        @env(n: mut[i32])
        fun f() -> i32 { return 0 }
        act main -> i32 { return 0 }
    """ compile "env 变量必须是值类型、不得拥有身份"

    @Test
    fun opaqueEnvTypeRejected() = this run """
        opaque Handle
        @env(h: Handle)
        fun f() -> i32 { return 0 }
        act main -> i32 { return 0 }
    """ compile "env 变量必须是值类型、不得拥有身份"

    @Test
    fun pointerEnvTypeRejected() = this run """
        @env(p: *i32)
        fun f() -> i32 { return 0 }
        act main -> i32 { return 0 }
    """ compile "无法证明不含身份"

    @Test
    fun nonStructValueEnvTypeAllowed() = this run """
        @env(xs: [i32])
        fun f() -> i32 { return 0 }
        act main -> i32 { return 0 }
    """ expect ""

    @Test
    fun nonStructValueEnvTypePropagates() = this run """
        @env(xs: [i32])
        fun first() -> i32 { return xs[0] }
        fun middle() -> i32 { return first() }
        @env(ys: [i32])
        fun wrapper() -> i32 { return middle() }
        act main -> i32 { return 0 }
    """ expect ""

    @Test
    fun ignoredBuiltinEnvTypePropagates() {
        val src = """
            @env(x: i32)
            fun get() -> i32 { return x }
            fun middle() -> i32 { return get() }
            @env(y: i32)
            fun wrap() -> i32 { return middle() }
            act main -> i32 { return 0 }
        """.trimIndent()
        val ignored = diagnosticsOf(src, lintOf("env-builtin-type", LintLevel.Ignore))
        assertTrue(ignored.none { it.severity == Severity.Error }, ignored.joinToString("\n") { it.toString() })
    }

    @Test
    fun markEnvTypeRejected() = this run """
        mark Tag
        @env(t: Tag)
        fun f() -> i32 { return 0 }
        act main -> i32 { return 0 }
    """ compile "env 类型不能是 mark"

    @Test
    fun withIdentityValueRejected() = this run """
        identity struct Cell { v: i32 }
        act main -> i32 {
            with Cell#{ v: 1 } {
                print(1)
            }
            return 0
        }
    """ compile "env 变量必须是值类型、不得拥有身份"

    // ---- 绑定可变性语法(val/var 前缀)与失败回滚 ----

    @Test
    fun explicitValAndVarEnvBindingsAccepted() = this run """
        struct RngEnv { seed: i32 }
        @env(val r: RngEnv)
        fun nextVal() -> i32 {
            r.seed = r.seed + 1
            return r.seed
        }
        @env(var q: RngEnv)
        fun nextVar() -> i32 {
            q.seed = q.seed + 1
            return q.seed
        }
        act main -> i32 {
            with RngEnv#{seed: 10} {
                print(nextVal())
                print(nextVar())
            }
            return 0
        }
    """ expect "11\n12\n"

    @Test
    fun envFailureRollsBackAllEntries() = this run """
        struct RngEnv { seed: i32 }
        struct LogEnv { level: i32 }
        @env(val r: RngEnv, var l: LogEnv)
        fun failAfterWrite() -> i32 or string {
            r.seed = 99
            l.level = 88
            fail "boom"
        }
        @env(r: RngEnv, l: LogEnv)
        fun peek() -> i32 { return r.seed * 100 + l.level }
        act main -> i32 {
            with RngEnv#{seed: 7} {
                with LogEnv#{level: 6} {
                    print(failAfterWrite() or -1)
                    print(peek())
                }
            }
            return 0
        }
    """ expect "-1\n706\n"
}
