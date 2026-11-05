package lumos

import kotlin.test.Test

/**
 * lambda 标签与 return@name / leave@name：
 * - `name@{ -> ... }` 给 lambda 命名；
 * - `return@name` 指定当前具名函数（名字即标签）；
 * - `leave@name` 退出当前 lambda（跨 lambda 的运行时暂不支持，报错）；
 * - 嵌套同名 lambda 标签、未知标签、跨具名函数 return 都报错。
 */
class LambdaLabelTest : LumosTest() {

    @Test
    fun returnTargetsCurrentFunctionByName() {
        runs(
            """
            fun f() -> i32 {
                var i = 0
                while true {
                    if i == 3 { return@f 7 }
                    i = i + 1
                }
                return 0
            }
            act main -> i32 {
                print(f())
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

    @Test
    fun returnByNameFromInsideLambda() {
        runs(
            """
            act run(f: act() -> Unit) -> Unit { f() }
            act f() -> i32 {
                run({ -> return@f 7 })
                return 9
            }
            act main -> i32 {
                print(f())
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

    @Test
    fun leaveTargetsCurrentLabeledLambda() {
        runs(
            """
            act main -> i32 {
                val g = L@{ x: i32 ->
                    if x < 0 { leave@L 0 }
                    x
                }
                print(g(-5))
                print(g(3))
                return 0
            }
            """.trimIndent(),
            "0\n3\n",
        )
    }

    @Test
    fun duplicateNestedLambdaLabelRejected() {
        assertDiagnostic(
            """
            act main -> i32 {
                val f = A@{ ->
                    val g = A@{ -> 1 }
                    g()
                }
                print(f())
                return 0
            }
            """.trimIndent(),
            "标签 A 已在当前作用域内",
        )
    }

    @Test
    fun unknownLambdaLabelRejected() {
        assertDiagnostic(
            """
            act main -> i32 {
                val f = { -> leave@nope 1 }
                print(f())
                return 0
            }
            """.trimIndent(),
            "找不到可跳转的 lambda 标签 nope",
        )
    }

    @Test
    fun labelDoesNotLeakToSiblingLambdaRejected() {
        assertDiagnostic(
            """
            act main -> i32 {
                val f = L@{ -> 1 }
                val g = { -> leave@L 2 }
                print(f())
                print(g())
                return 0
            }
            """.trimIndent(),
            "找不到可跳转的 lambda 标签 L",
        )
    }

    @Test
    fun crossLambdaLeaveWorks() {
        runs(
            """
            act run(f: act() -> Unit) -> Unit { f() }
            act main -> i32 {
                val outer = outer@{ ->
                    run({ -> leave@outer 7 })
                    print(99)
                    1
                }
                print(outer())
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

    @Test
    fun crossLambdaLeaveCarriesValue() {
        runs(
            """
            act run(f: act(i32) -> Unit) -> Unit { f(5) }
            act main -> i32 {
                val outer = L@{ x: i32 ->
                    run({ n: i32 -> if n > 3 { leave@L (n + 1) } })
                    x
                }
                print(outer(0))
                return 0
            }
            """.trimIndent(),
            "6\n",
        )
    }

    @Test
    fun crossLambdaLeaveThroughIntermediateLambda() {
        // 目标帧指针要经中间 lambda 的 env 逐层转发。
        runs(
            """
            act run(f: act() -> Unit) -> Unit { f() }
            act main -> i32 {
                val outer = L@{ ->
                    run({ ->
                        run({ -> leave@L 9 })
                    })
                    0
                }
                print(outer())
                return 0
            }
            """.trimIndent(),
            "9\n",
        )
    }

    @Test
    fun crossLambdaLeaveTargetsMiddleLambda() {
        // 目标是中间层 lambda:q 自身是目标(退出帧就地取),p 无需转发该帧。
        // 锁定 NlScan 曾把「本层自身目标」原样上报父层导致的不可达崩溃。
        runs(
            """
            act run(f: act() -> i32) -> i32 { return f() }
            act main -> i32 {
                print(run(p@ { -> run(q@ { -> run(x@ { ->
                    run({ -> leave@q 5 ; 0 })
                }) }) }))
                return 0
            }
            """.trimIndent(),
            "5\n",
        )
    }

    @Test
    fun multipleLeaveTargetsShareSubtree() {
        // 同一子树两个不同的 leave 目标:env 为每个目标留一个转发槽,先触发者退出。
        runs(
            """
            act run(f: act() -> i32) -> i32 { return f() }
            act main -> i32 {
                print(run(p@ { -> run(q@ { -> run(x@ { ->
                    run({ -> leave@p 7 ; 0 }) + run({ -> leave@q 5 ; 0 })
                }) }) }))
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

    @Test
    fun bothTargetsTakeEffectInOrder() {
        // 先 leave@q(q 以 5 返回),值送达后再 leave@p(p 以 7 退出);
        // 分支按 a==5 选择,证明 5 真实到达调用点而非默认零值。
        runs(
            """
            act run(f: act() -> i32) -> i32 { return f() }
            act main -> i32 {
                print(run(p@ { ->
                    val a = run(q@ { -> run(x@ { -> run({ -> leave@q 5 ; 0 }) }) })
                    val r = if a == 5 { run({ -> leave@p 7 ; 0 }) } else { run({ -> leave@p 70 ; 0 }) }
                    r
                }))
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

    @Test
    fun returnToOtherFunctionRejected() {
        assertDiagnostic(
            """
            fun f() -> i32 { return@g 1 }
            act main -> i32 { print(f()) ; return 0 }
            """.trimIndent(),
            "return@g 只能指向当前具名函数",
        )
    }
}
