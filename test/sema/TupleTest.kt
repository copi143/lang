package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 元组:匿名位置 struct 的糖 + SIMD 式逐元素语义。
 *
 * - `(T1, T2)`(arity ≥ 2)合成匿名 struct;`(T)` ≡ T,一元元组不存在
 * - 构造/解构(含 `_` 与 var)/函数多返回/`==` 内容相等(继承 structEq)
 * - 逐元素提升:算术/按位/次序比较 + 标量广播;移位只许元组左;嵌套元组递归提升;
 *   操作数(含一元负的)只求值一次
 * - 次序比较产生 bool 掩码元组;==/!= 保持整体内容比较(标量对元组仍拒绝)
 * - 字面量元素按期望元素类型物化;元组字面量与期望不匹配只报一次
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

    // 嵌套元组的逐元素提升:Check.liftTupleBinary 逐位重新定型(嵌套同样逐元素),Desugar 的
    // 按位装配此前只展开一层——嵌套元组的 +、一元负、<、广播在 sema 放行,下降成操作数为
    // 元组的 CoreBinaryExpr,到 LowCheck 才以内部错误现形(零诊断)。
    @Test
    fun nestedElementWiseLifting() = this run """
    act main() -> i32 {
        val a = ((1, 2), (3, 4))
        val b = ((10, 20), (30, 40))
        val (r0, r1) = a + b
        val (x0, x1) = r0
        val (x2, x3) = r1
        print(x0 * 1000 + x1 * 100 + x2 * 10 + x3)
        val (d0, d1) = b - a
        val (y0, y1) = d0
        val (y2, y3) = d1
        print(y0 * 1000 + y1 * 100 + y2 * 10 + y3)
        val (m0, m1) = a * b
        val (z0, z1) = m0
        val (z2, z3) = m1
        print(z0 + z1 + z2 + z3)
        val (s0, s1) = a * 2
        val (u0, u1) = s0
        val (u2, u3) = s1
        print(u0 * 1000 + u1 * 100 + u2 * 10 + u3)
        val (t0, t1) = 2 + a
        val (w0, w1) = t0
        val (w2, w3) = t1
        print(w0 * 1000 + w1 * 100 + w2 * 10 + w3)
        val (n0, n1) = -a
        val (k0, k1) = n0
        val (k2, k3) = n1
        print(k0 * 1000 + k1 * 100 + k2 * 10 + k3)
        val (q0, q1) = a << 2
        val (j0, j1) = q0
        val (j2, j3) = q1
        print(j0 * 1000 + j1 * 100 + j2 * 10 + j3)
        val (c0, c1) = a < b
        val (p0, p1) = c0
        val (p2, p3) = c1
        var r = 0
        if p0 { r = r + 1000 }
        if p1 { r = r + 100 }
        if p2 { r = r + 10 }
        if p3 { r = r + 1 }
        print(r)
        val (e0, e1) = a <= ((1, 20), (3, 2))
        val (h0, h1) = e0
        val (h2, h3) = e1
        var s = 0
        if h0 { s = s + 1000 }
        if h1 { s = s + 100 }
        if h2 { s = s + 10 }
        if h3 { s = s + 1 }
        print(s)
        val (num, text) = ((1, 2), "ab") + ((3, 4), "cd")
        val (f0, f1) = num
        print(f0 + f1)
        print(text)
        var acc = ((0, 0), (0, 0))
        var i = 0
        while i < 3 {
            acc = acc + ((1, 2), (3, 4))
            i = i + 1
        }
        val (g0, g1) = acc
        val (v0, v1) = g0
        val (v2, v3) = g1
        print(v0 * 1000 + v1 * 100 + v2 * 10 + v3)
        return 0
    }
    """ expect "13574\n11106\n300\n2468\n3456\n-1234\n4936\n1111\n1110\n10\nabcd\n3702\n"

    // 一元负的元组操作数只求值一次(与二元路径同律):此前每个 lane 各读一遍操作数表达式,
    // `-pair()` 这类调用被执行两次,副作用也随之重复。
    @Test
    fun unaryMinusEvaluatesOperandOnce() = this run """
    act pair() -> (i32, i32) {
        print(7)
        return (3, 4)
    }
    act main() -> i32 {
        val (n1, n2) = -pair()
        print(n1)
        print(n2)
        val (s1, s2) = pair() + pair()
        print(s1 + s2)
        return 0
    }
    """ expect "7\n-3\n-4\n7\n7\n14\n"

    // 元组字面量的元素按期望元素类型物化:期望是同元数的元组时,Bits 期望逐位下推(与标量位
    // `val x: f32 = 1.0` 同律),元组期望递归到内层元组字面量。此前元素不带期望检查:
    // `(1.0, 2.0)` 在 (f32, f32) 位被定成 f64、`(1, 2)` 在 (i64, i64) 位被定成 i32。
    // f32 用 (2^24 + 1) - 2^24 辨认(f32 下舍入为 0,f64 下为 1;大整数的打印只留 6 位有效数字,
    // 不能直接比较);i64 用超出 i32 的值辨认。
    @Test
    fun literalFollowsExpectedElementType() = this run """
    fun take(v: (f32, f32)) -> f32 { return (v.v1 + v.v2) - 16777216.0 }
    fun mk() -> (f32, f32) { return (16777216.0, 1.0) }
    act main() -> i32 {
        val v: (f32, f32) = (16777216.0, 1.0)
        print((v.v1 + v.v2) - 16777216.0)
        print(v.v2 * 2.0)
        val n: (i64, i64) = (3000000000, 2)
        val (c, d) = n
        print(c * d)
        print(take((16777216.0, 1.0)))
        val m = mk()
        print((m.v1 + m.v2) - 16777216.0)
        var w: (f32, f32) = (0.0, 0.0)
        w = (16777216.0, 1.0)
        print((w.v1 + w.v2) - 16777216.0)
        val (e, f): (f32, f32) = (16777216.0, 1.0)
        print((e + f) - 16777216.0)
        val (g, h): (i64, i64) = (1 + 2, 3000000000)
        print(g + h)
        val o: ((i64, i64), (f32, f32)) = ((3000000000, 1), (16777216.0, 1.0))
        val (o0, o1) = o
        val (i, j) = o0
        val (k, sp) = o1
        print(i * 2 + j)
        print((k + sp) - 16777216.0)
        val p: ((f32, f32), (f32, f32)) = ((16777216.0, 1.0), (16777216.0, 1.0))
        val (r0, r1) = p * 2.0
        val (q0, q1) = r0
        val (q2, q3) = r1
        print(q1 + q3)
        return 0
    }
    """ expect "0\n2\n6000000000\n0\n0\n0\n0\n3000000003\n6000000001\n0\n4\n"

    @Test
    fun literalFollowsExpectedElementTypeRejections() {
        // 值域按期望元素类型检查。
        this run "act main() -> i32 {\n    val v: (i8, i8) = (200, 1)\n    return 0\n}" compile "字面量 200 超出 i8 值域"
        // 元数不一致:不下推,整体报元组不匹配。
        this run "act main() -> i32 {\n    val v: (f32, f32) = (1.0, 2.0, 3.0)\n    return 0\n}" compile "类型不匹配"
        // 嵌套期望:内层元数不一致/元素类型不符,点名在内层元组。
        this run "act main() -> i32 {\n    val v: ((i64, i64), (i64, i64)) = ((1, 2), (1, 2, 3))\n    return 0\n}" compile "类型不匹配"
        this run "act main() -> i32 {\n    val v: ((i64, i64), (f32, f32)) = ((1, 2), (\"a\", \"b\"))\n    return 0\n}" compile "类型不匹配"
    }

    // 元组字面量与期望不匹配只报一次:tupleExpr 点名后凝固为 Error,绑定/实参/return/赋值位
    // 随后的 expect 走 Error 容忍通道(此前内外各报一次);解构位没有外层 expect,由 tupleExpr 兜底。
    @Test
    fun mismatchWithExpectedReportedOnce() {
        val bodies = listOf(
            "val v: (f32, f32) = (\"a\", \"b\")",
            "val (a, b): (f32, f32) = (\"a\", \"b\")",
            "var v: (f32, f32) = (0.0, 0.0)\n    v = (\"a\", \"b\")",
            "print(take((\"a\", \"b\")))",
        )
        for (body in bodies) {
            val result: Result = this run "fun take(v: (f32, f32)) -> i32 { return 1 }\nact main() -> i32 {\n    $body\n    return 0\n}"
            assertTrue(result is Result.Compile, result.msg)
            val hits = result.exception.diagnostics.filter { it.message.contains("类型不匹配") }
            assertEquals(1, hits.size, "$body\n${result.exception.diagnostics}")
        }
        val returns = listOf(
            "fun mk() -> (f32, f32) { return (\"a\", \"b\") }",
            "fun mk() -> (f32, f32) = (\"a\", \"b\")",
        )
        for (decl in returns) {
            val result: Result = this run "$decl\nact main() -> i32 { return 0 }"
            assertTrue(result is Result.Compile, result.msg)
            val hits = result.exception.diagnostics.filter { it.message.contains("类型不匹配") }
            assertEquals(1, hits.size, "$decl\n${result.exception.diagnostics}")
        }
        // 元素自身出错:外层不再叠一条整体不匹配。
        val cascaded: Result = this run "act main() -> i32 {\n    val v: (f32, f32) = (1.0, undefined_name)\n    return 0\n}"
        assertTrue(cascaded is Result.Compile, cascaded.msg)
        assertEquals(1, cascaded.exception.diagnostics.size, cascaded.exception.diagnostics.toString())
    }
}
