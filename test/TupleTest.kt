package lumos

import kotlin.test.Test

/**
 * 元组:匿名位置 struct 的糖 + SIMD 式逐元素语义。
 *
 * - `(T1, T2)`(arity ≥ 2)合成匿名 struct;`(T)` ≡ T,一元元组不存在
 * - 构造/解构(含 `_` 与 var)/函数多返回/`==` 内容相等(继承 structEq)
 * - 逐元素提升:算术/按位对称 + 标量广播;移位只许元组左;比较不广播
 *   (标量对元组是类型错;次序比较拒绝;含身份元素的 == 拒绝)
 */
class TupleTest : LumosTest() {
    @Test
    fun multiReturnAndDestructure() {
        runs(
            """
            fun divmod(a: i32, b: i32) -> (i32, i32) = (a / b, a % b)
            act main() -> i32 {
                val (q, r) = divmod(17, 5)
                print(q)
                print(r)
                val (x, _) = divmod(20, 6)
                print(x)
                var (m, n) = ((1, 2.5))
                m += 10
                print(m)
                print(if (1, 2) == (1, 2) { 1 } else { 0 })
                print(if (1, 2) == (1, 3) { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "3\n2\n3\n11\n1\n0\n",
        )
    }

    @Test
    fun elementWiseLiftingAndBroadcast() {
        // 逐元素 + 广播(对称)+ 一元负 + 移位(复合)+ 浮点 + 函数结果提升。
        runs(
            """
            fun pair() -> (i32, i32) = (3, 4)
            act main() -> i32 {
                val a = (10, 20)
                val b = (1, 2)
                val (s1, s2) = a + b
                print(s1 * 100 + s2)
                val (d1, d2) = a - b
                print(d1 * 100 + d2)
                val (m1, m2) = a * b
                print(m1 * 100 + m2)
                val (x, y) = pair() * pair()
                print(x * 100 + y)
                val (p1, p2) = 5 * b
                print(p1 * 100 + p2)
                val (q1, q2) = b * 5
                print(q1 * 100 + q2)
                val (n1, n2) = -a
                print(n1 * 100 + n2)
                var sh = (1, 4)
                sh <<= 3
                val (h1, h2) = sh
                print(h1 * 100 + h2)
                val (f1, f2) = (1.5, 2.5) * 2.0
                print(f1 + f2)
                val mixed = (1, 2.5)
                val (u, v) = mixed
                print(v)
                return 0
            }
            """.trimIndent(),
            "1122\n918\n1040\n916\n510\n510\n-1020\n832\n8\n2.5\n",
        )
    }

    @Test
    fun rejections() {
        // 元数不一致。
        assertDiagnostic(
            "act main() -> i32 {\n    val (e1, e2) = (1, 2) + (3, 4, 5)\n    return 0\n}",
            "元组逐元素运算的元数不一致",
        )
        // 规则四:标量对元组不比较(不广播)。
        assertDiagnostic(
            "act main() -> i32 {\n    print(if 1 == (1, 1) { 1 } else { 0 })\n    return 0\n}",
            "类型不匹配",
        )
        // 移位只许元组左。
        assertDiagnostic(
            "act main() -> i32 {\n    val (a, b) = 2 << (1, 4)\n    return 0\n}",
            "移位量不能是元组",
        )
        // 次序比较拒绝。
        assertDiagnostic(
            "act main() -> i32 {\n    print(if (1, 2) < (3, 4) { 1 } else { 0 })\n    return 0\n}",
            "比较两边必须是可提升的数值类型",
        )
        // 含身份元素:内容相等不适用。
        assertDiagnostic(
            """
            identity struct C { v: i32 }
            act main() -> i32 {
                val t = (C#{ v: 1 }, 2)
                print(if t == t { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "该类型不能用 == 比较内容",
        )
        // 解构目标不是元组。
        assertDiagnostic(
            "act main() -> i32 {\n    val (a, b) = 5\n    return 0\n}",
            "元组解构的目标必须是元组类型",
        )
        // 解构元数不匹配。
        assertDiagnostic(
            "act main() -> i32 {\n    val (a, b, c) = (1, 2)\n    return 0\n}",
            "元组解构的位数(3)与元组元数(2)不一致",
        )
    }

    @Test
    fun matchTuplePatterns() {
        // 元组模式:字面量+绑定混合/双字面量/嵌套/嵌套+守卫。
        runs(
            """
            fun divmod(a: i32, b: i32) -> (i32, i32) = (a / b, a % b)
            act main() -> i32 {
                print(match divmod(17, 5) {
                    (3, r) => r * 10
                    (q, _) => q
                })
                print(match divmod(7, 2) {
                    (3, 1) => 100
                    (q, r) => q * 10 + r
                })
                print(match ((1, 2), 3) {
                    ((a, b), c) => a * 100 + b * 10 + c
                    _ => 0
                })
                print(match ((1, 2), 3) {
                    ((1, b), c) if b == 2 => b + c
                    _ => 0
                })
                return 0
            }
            """.trimIndent(),
            "20\n100\n123\n5\n",
        )
    }

    @Test
    fun nestedDestructure() {
        runs(
            """
            fun pair3() -> ((i32, i32), i32) = ((1, 2), 3)
            act main() -> i32 {
                val ((a, b), c) = pair3()
                print(a * 100 + b * 10 + c)
                val (x, (_, y)) = (5, (7, 8))
                print(x * 100 + y)
                var (p, q) = (1, 2)
                p += 10
                q = q * q
                print(p * 100 + q)
                print(match pair3() {
                    ((i, _), 3) => i + 40
                    _ => 0
                })
                return 0
            }
            """.trimIndent(),
            "123\n508\n1104\n41\n",
        )
    }

    @Test
    fun parallelAssignment() {
        // 交换 / 元组值 / 混合位;val 门。
        runs(
            """
            act main() -> i32 {
                var a = 1
                var b = 2
                (a, b) = (b, a)
                print(a * 10 + b)
                (a, b) = (b + 100, a + 100)
                print(a * 10 + b)
                val t = (7, 8)
                (a, b) = t
                print(a * 10 + b)
                var arr = array(2)
                (a, arr[0]) = (50, 60)
                print(a * 100 + arr[0])
                return 0
            }
            """.trimIndent(),
            "21\n1112\n78\n5060\n",
        )
        assertDiagnostic(
            "act main() -> i32 {\n    val a = 1\n    (a, b) = (1, 2)\n    return 0\n}",
            "val 绑定不可重绑定",
        )
        assertDiagnostic(
            "act main() -> i32 {\n    (a, b) = 5\n    return 0\n}",
            "并行赋值的目标必须是元组",
        )
    }

    @Test
    fun defDomainNamedUnsupported() {
        assertDiagnostic(
            "def f() -> (i32, i32) = (1, 2)\nval K = f()\nact main() -> i32 { return 0 }",
            "def 求值暂不支持",
        )
    }

    @Test
    fun parenTypeCollapsesToInner() {
        // (T) ≡ T:一元元组不存在,括号即分组。
        runs(
            """
            fun id2(a: (i32), b: ((i32))) -> (i32) = a + b
            act main() -> i32 {
                print(id2(1, 2))
                val x = (5)
                print(x)
                return 0
            }
            """.trimIndent(),
            "3\n5\n",
        )
    }
}
