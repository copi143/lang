package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 元组:匿名位置 struct 的糖 + SIMD 式逐元素语义。
 *
 * - `(T1, T2)`(arity ≥ 2)合成匿名 struct;`(T)` ≡ T,一元元组不存在
 * - 构造/解构(含 `_` 与 var)/函数多返回/`==` 内容相等(继承 structEq)
 * - 逐元素提升:算术/按位/次序比较 + 标量广播;移位只许元组左
 * - 次序比较产生 bool 掩码元组;==/!= 保持整体内容比较(标量对元组仍拒绝)
 */
class TupleTest : LumosTest() {
    @Test
    fun multiReturnAndDestructure() = this run """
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
    """ expect "3\n2\n3\n11\n1\n0\n"

    // 逐元素 + 广播(对称)+ 一元负 + 移位(复合)+ 浮点 + 函数结果提升。
    @Test
    fun elementWiseLiftingAndBroadcast() = this run """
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
    """ expect "1122\n918\n1040\n916\n510\n510\n-1020\n832\n8\n2.5\n"

    @Test
    fun relationalComparisonProducesMaskAndBroadcasts() = this run """
    act main() -> i32 {
        val a = (1, 4)
        val b = (3, 2)
        val (lt0, lt1) = a < b
        print((if lt0 { 1 } else { 0 }) * 10 + if lt1 { 1 } else { 0 })
        val (br0, br1) = a < 3
        print((if br0 { 1 } else { 0 }) * 10 + if br1 { 1 } else { 0 })
        val (bl0, bl1) = 3 < a
        print((if bl0 { 1 } else { 0 }) * 10 + if bl1 { 1 } else { 0 })
        val (le0, le1) = a <= 1
        print((if le0 { 1 } else { 0 }) * 10 + if le1 { 1 } else { 0 })
        val (gt0, gt1) = b > 2
        print((if gt0 { 1 } else { 0 }) * 10 + if gt1 { 1 } else { 0 })
        val (ge0, ge1) = b >= 2
        print((if ge0 { 1 } else { 0 }) * 10 + if ge1 { 1 } else { 0 })
        val (mixed0, mixed1) = (1, 2.5) < (2, 2.0)
        print((if mixed0 { 1 } else { 0 }) * 10 + if mixed1 { 1 } else { 0 })
        // == 仍是掩码元组的整体内容比较，结果为单个 bool。
        print(if (a < b) == (true, false) { 1 } else { 0 })
        return 0
    }
    """ expect "10\n10\n1\n10\n10\n11\n10\n1\n"

    @Test
    fun broadcastDoesNotDuplicateScalarEvaluation() = this run """
    act next(inout n: i32) -> i32 {
        n += 1
        return n
    }
    act main() -> i32 {
        var n = 0
        val (m0, m1) = next(n) < (2, 2)
        print(n)
        print((if m0 { 1 } else { 0 }) * 10 + if m1 { 1 } else { 0 })
        return 0
    }
    """ expect "1\n11\n"

    @Test
    fun rejections() {
        // 元数不一致。
        this run "act main() -> i32 {\n    val (e1, e2) = (1, 2) + (3, 4, 5)\n    return 0\n}" compile "元组逐元素运算的元数不一致"
        // ==/!= 不做标量广播，仍要求整体类型相容。
        this run "act main() -> i32 {\n    print(if 1 == (1, 1) { 1 } else { 0 })\n    return 0\n}" compile "类型不匹配"
        // 移位只许元组左。
        this run "act main() -> i32 {\n    val (a, b) = 2 << (1, 4)\n    return 0\n}" compile "移位量不能是元组"
        // 次序比较的结果是掩码元组，不能直接作为单一 bool 条件。
        this run """
        act main() -> i32 {
            if (1, 2) < (3, 4) { print(1) }
            return 0
        }
        """ compile "类型不匹配"
        // 比较的两侧都是元组时，元数仍须一致。
        this run """
        act main() -> i32 {
            val mask = (1, 2) < (3, 4, 5)
            return 0
        }
        """ compile "元组逐元素运算的元数不一致"
        // 含身份元素:内容相等不适用。
        this run """
        identity struct C {v: i32}
        act main() -> i32 {
            val t = (C#{ v: 1 }, 2)
            print(if t == t { 1 } else { 0 })
            return 0
        }
        """ compile "该类型不能用 == 比较内容"
        // 解构目标不是元组。
        this run "act main() -> i32 {\n    val (a, b) = 5\n    return 0\n}" compile "元组解构的目标必须是元组类型"
        // 解构元数不匹配。
        this run "act main() -> i32 {\n    val (a, b, c) = (1, 2)\n    return 0\n}" compile "元组解构的位数(3)与元组元数(2)不一致"
    }

    // 元组模式:字面量+绑定混合/双字面量/嵌套/嵌套+守卫。
    @Test
    fun matchTuplePatterns() = this run """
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
    """ expect "20\n100\n123\n5\n"

    @Test
    fun nestedDestructure() = this run """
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
    """ expect "123\n508\n1104\n41\n"

    @Test
    fun parallelAssignment() {
        // 交换 / 元组值 / 混合位;val 门。
        this run """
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
        """ expect "21\n1112\n78\n5060\n"
        this run "act main() -> i32 {\n    val a = 1\n    (a, b) = (1, 2)\n    return 0\n}" compile "val 绑定不可重绑定"
        this run "act main() -> i32 {\n    (a, b) = 5\n    return 0\n}" compile "并行赋值的目标必须是元组"
    }

    @Test
    fun parallelCompoundAssignment() = this run """
    act main() -> i32 {
        var a = 1
        var b = 2
        (a, b) += 1
        print(a * 10 + b)
        (a, b) += (3, 4)
        print(a * 10 + b)
        (a, b) = (b, a)
        (a, b) += 1
        print(a * 10 + b)
        (a, b) <<= 1
        print(a * 10 + b)
        var arr = array(2)
        (a, arr[0]) = (5, 6)
        (a, arr[0]) += (2, 3)
        print(a * 100 + arr[0])
        return 0
    }
    """ expect "23\n57\n86\n172\n709\n"

    @Test
    fun parallelCompoundAssignmentRejectsImpureIndex() = this run """
    act idx() -> i32 { return 0 }
    act main() -> i32 {
        var a = 1
        var arr = array(2)
        (a, arr[idx()]) += 1
        return 0
    }
    """ compile "复合赋值的下标含调用"

    @Test
    fun defDomainNamedUnsupported() = this run "def f() -> (i32, i32) = (1, 2)\nval K = f()\nact main() -> i32 { return 0 }" compile "def 求值暂不支持"

    // (T) ≡ T:一元元组不存在,括号即分组。
    @Test
    fun parenTypeCollapsesToInner() = this run """
    fun id2(a: (i32), b: ((i32))) -> (i32) = a + b
    act main() -> i32 {
        print(id2(1, 2))
        val x = (5)
        print(x)
        return 0
    }
    """ expect "3\n5\n"

    // 匿名元组可用 v$i 点号访问(无需词法改动;从 v1 起编号)。
    @Test
    fun anonTupleVFieldAccess() = this run """
    act main() -> i32 {
        val t = (10, 20)
        print(t.v1 * 100 + t.v2)
        var u = (3, 4)
        u.v1 = 100
        print(u.v1 * 100 + u.v2)
        return 0
    }
    """ expect "1020\n10004\n"

    // 命名元组构造与点号访问。
    @Test
    fun namedTupleFieldAccess() = this run """
    act main() -> i32 {
        val p = (x: 10, y: 20)
        print(p.x * 100 + p.y)
        var q = (a: 1, b: 2)
        q.a = 100
        print(q.a * 100 + q.b)
        return 0
    }
    """ expect "1020\n10002\n"

    // 命名元组顺序无关:(x:i32, y:i32) 与 (y:i32, x:i32) 同一类型,直接兼容。
    @Test
    fun namedTupleOrderIndependent() = this run """
    fun takeXY(p: (x: i32, y: i32)) -> i32 = p.x + p.y
    fun takeYX(p: (y: i32, x: i32)) -> i32 = p.x + p.y
    act main() -> i32 {
        val a = (x: 1, y: 2)
        val b = (y: 3, x: 4)
        print(takeXY(a))
        print(takeYX(b))
        // 顺序调换的命名元组可直接互相赋值。
        val c: (y: i32, x: i32) = a
        print(c.x + c.y)
        return 0
    }
    """ expect "3\n7\n3\n"

    // 命名元组解构(位置解构,与匿名元组一致)。
    @Test
    fun namedTupleDestructure() = this run """
    act main() -> i32 {
        val (a, b) = (x: 10, y: 20)
        print(a * 100 + b)
        val (c, d) = (x: 30, y: 40)
        print(c * 100 + d)
        return 0
    }
    """ expect "1020\n3040\n"

    // 混合写法(部分匿名部分命名)被拒绝。
    @Test
    fun mixedTupleRejected() {
        this run "act main() -> i32 {\n    val t = (i32, x: i32)\n    return 0\n}" compile "不能混合匿名与命名字段"
        this run "act main() -> i32 {\n    val t = (x: i32, i32)\n    return 0\n}" compile "不能混合匿名与命名字段"
    }

    // 元组字面量的零大小元素:与元组类型位同一判据点名。此前字面量路径漏拦——
    // ()(unit)、fail(⊥)与全分支跳转的 if/match(VoidNever)作元素一路带到
    // CoreToLow 的布局计算,才以"非标量字段"内部错误现形。
    @Test
    fun tupleLiteralRejectsZeroSizedElements() {
        this compile """
        act main() -> i32 {
            val t = ((), 1)
            print(t.v2)
            return 0
        }
        """ compile "元组元素不能是 unit/never"

        this compile """
        act main() -> i32 {
            val k = 1
            val t = (if k < 1 { return 1 } else { return 2 }, 3)
            print(t.v2)
            return 0
        }
        """ compile "元组元素不能是 unit/never"

        val d = this compile """
        fun f() -> i32 or string {
            val t = (fail "bad", 1)
            return t.v2
        }
        act main() -> i32 { return 0 }
        """ compileDiagnostic "元组元素不能是 unit/never"
        assertEquals(Category.Type, d.category)
    }
}
