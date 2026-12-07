package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * env 隐式环境:`@env(t: T)` 声明直接依赖(struct 类型→值注册表,绑定名是
 * 隐式可变参数),间接依赖由推导 pass 求传递闭包(with 遮蔽位吸收不外传);
 * `with RngEnv#{seed: 42} { }` 遮蔽(更新不外泄);act 入口无提供即编译错误;
 * 泛型模板参与推导(env 类型一律具体 struct,实例继承模板依赖集)。
 * 穿参复用 var 参数的 inout ABI(Desugar 追加隐式参数与隐式实参),无依赖函数零成本。
 */
class EnvTest : LumosTest() {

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
    fun envTypeMustBeStruct() = this run """
        @env(r: i32)
        fun rand() -> i32 { return r }
        act main -> i32 { return 0 }
    """ compile "env 类型必须是 struct"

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
}
