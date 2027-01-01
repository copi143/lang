package lumos

import kotlin.test.Test

/**
 * `~>` 选择/聚合运算符(左选择子/索引、右有序数据视图):
 * - 有限域选择:bool/tribool/variant/enum 选择子或选择子元组,按 true→0/false→1/unknown→2/声明序映射;
 * - 索引 gather:标量或元组索引逐车道取数据视图(数组或同质匿名元组),数组索引得结果数组;
 * - 越界 trap;有限域候选数须等于域基数;`<-`/`<~` 连写被词法拦截。
 */
class SelectOpTest : LumosTest() {
    @Test
    fun scalarFiniteDomainSelection() = this run """
    fun pick(t: bool) -> i32 = t ~> #[10, 20]
    act main() -> i32 {
        print(true ~> #[10, 20])
        print(false ~> #[10, 20])
        print(pick(true))
        val pair: [i32, 2] = #[7, 9]
        print(false ~> pair)
        print(true ~> (10, 20))
        val t: tribool = true
        val f: tribool = false
        val u: tribool = unknown
        print(t ~> #[10, 20, 30])
        print(f ~> #[10, 20, 30])
        print(u ~> #[10, 20, 30])
        print(u ~> (10, 20, 30))
        val pairs = #[#[1, 2], #[3, 4]]
        val picked = true ~> pairs
        print(picked[0]); print(picked[1])
        print(true ~> #["x", "y"])
        print(if false ~> #[true, false] { 1 } else { 0 })
        return 0
    }
    """ expect "10\n20\n10\n9\n10\n10\n20\n30\n30\n1\n2\nx\n0\n"

    @Test
    fun tupleFiniteDomainSelection() = this run """
    act main() -> i32 {
        val m = (1, 2, 3) < (2, 2, 2)
        val (a, b, c) = m ~> #[10, 20]
        print(a); print(b); print(c)
        val (d, e, f, g) = (true, false, unknown, true) ~> #[10, 20, 30]
        print(d); print(e); print(f); print(g)
        val (x, y) = (true, false) ~> ("a", "b")
        print(x); print(y)
        print(1 < 2 ~> (10, 20))
        print(2 < 1 ~> (10, 20))
        return 0
    }
    """ expect "10\n20\n20\n10\n20\n30\n10\na\nb\n10\n20\n"

    @Test
    fun scalarIndexSelection() = this run """
    act main() -> i32 {
        print(2 ~> #[10, 20, 30, 40])
        val i: i32 = 0
        print(i ~> #[10, 20, 30])
        print(1'u ~> #[10, 20, 30])
        print(1'usize ~> #[10, 20, 30])
        val j: usize = 3'usize
        print(j ~> (10, 20, 30, 40))
        val xs: [i32, 3] = #[7, 8, 9]
        print(1 ~> xs)
        return 0
    }
    """ expect "30\n10\n20\n20\n40\n8\n"

    @Test
    fun tupleGather() = this run """
    act main() -> i32 {
        val (a, b, c) = (3, 0, 2) ~> #[10, 20, 30, 40]
        print(a); print(b); print(c)
        val (d, e) = (2'usize, 0'usize) ~> #[10, 20, 30]
        print(d); print(e)
        val (s0, s1) = (1, 0) ~> ("x", "y", "z")
        print(s0); print(s1)
        val (p, q) = (1, 0) ~> (10, 20)
        print(p); print(q)
        return 0
    }
    """ expect "40\n10\n30\n30\n10\ny\nx\n20\n10\n"

    @Test
    fun arrayGatherAndChaining() = this run """
    act main() -> i32 {
        val xs = #[10, 20, 30, 40]
        val ys = #[2, 0, 1] ~> xs
        print(len(ys))
        print(ys[0]); print(ys[1]); print(ys[2])
        val idx = #[3, 3, 0]
        val zs = idx ~> xs
        print(zs[0]); print(zs[1]); print(zs[2])
        val chain = #[1, 0] ~> #[3, 1, 0] ~> xs
        print(chain[0]); print(chain[1])
        return 0
    }
    """ expect "3\n30\n10\n20\n40\n40\n10\n20\n40\n"

    @Test
    fun arrayGatherFixedAndObjectElements() = this run """
    act main() -> i32 {
        val xs: [i32, 4] = #[10, 20, 30, 40]
        val idx: [i32, 2] = #[3, 1]
        val ys: [i32, 2] = idx ~> xs
        print(ys[0]); print(ys[1])
        val dyn: [i32] = #[3, 1] ~> xs
        print(dyn[0]); print(dyn[1])
        val names = #["a", "b", "c"]
        val picked = #[2, 2, 0] ~> names
        print(picked[0]); print(picked[1]); print(picked[2])
        return 0
    }
    """ expect "40\n20\n40\n20\nc\nc\na\n"

    @Test
    fun primitiveArrayGather() = this run """
    act main() -> i32 {
        val longs = i64#[10'i64, 20'i64, 30'i64]
        val pickedLong = #[2, 0] ~> longs
        print(pickedLong[0]); print(pickedLong[1])
        val doubles = f64#[1.5, 2.5, 3.5]
        val pickedDouble = #[2, 0] ~> doubles
        print(pickedDouble[0]); print(pickedDouble[1])
        val floats = f32#[1.5'f32, 2.5'f32]
        val pickedFloat = #[1, 0] ~> floats
        print(pickedFloat[0]); print(pickedFloat[1])
        val flags = #[true, false, true]
        val pickedFlags = #[2, 1] ~> flags
        print(if pickedFlags[0] { 1 } else { 0 }); print(if pickedFlags[1] { 1 } else { 0 })
        return 0
    }
    """ expect "30\n10\n3.5\n1.5\n2.5\n1.5\n1\n0\n"

    @Test
    fun variantAndEnumTableSelectors() = this run """
    variant Direction { North, East, South, West }
    variant Choice { first(i32), second }
    enum Color {
      [name: enum, code: i32],
      [Red, 1],
      [Green, 2],
      [Blue, 3],
    }
    act main() -> i32 {
        print(North ~> #[10, 20, 30, 40])
        print(East ~> #[10, 20, 30, 40])
        print(South ~> (10, 20, 30, 40))
        val (a, b) = (North, West) ~> #[10, 20, 30, 40]
        print(a); print(b)
        print(Red ~> #[100, 200, 300])
        print(Blue ~> #[100, 200, 300])
        print(first(7) ~> #[10, 20])
        print(second ~> #[10, 20])
        val (u, v) = (first(7), second) ~> (10, 20)
        print(u); print(v)
        return 0
    }
    """ expect "10\n20\n30\n10\n40\n100\n300\n10\n20\n10\n20\n"

    @Test
    fun finiteDomainLengthRules() {
        this run """
        act main() -> i32 {
            val xs: [i32, 3] = #[1, 2, 3]
            val r = true ~> xs
            return 0
        }
        """ compile "有限域选择的候选视图长度必须等于域基数 2(得到长度 3)"
        this run """
        act main() -> i32 {
            val r = true ~> #[1, 2, 3]
            return 0
        }
        """ compile "有限域选择的候选视图长度必须等于域基数 2(得到长度 3)"
        this run """
        act main() -> i32 {
            val r = true ~> (1, 2, 3)
            return 0
        }
        """ compile "有限域选择的候选视图长度必须等于域基数 2(得到长度 3)"
        this run """
        act main() -> i32 {
            val m = (1, 2, 3) < (2, 2, 2)
            val r = m ~> #[10, 20, 30]
            return 0
        }
        """ compile "有限域选择的候选视图长度必须等于域基数 2(得到长度 3)"
        this runProc """
        act main() -> i32 {
            val xs: [i32] = #[1, 2, 3]
            val r = true ~> xs
            print(r)
            return 0
        }
        """ trap "selection candidate length mismatch"
        this runProc """
        act main() -> i32 {
            val xs: [i32] = #[1, 2]
            val t: tribool = unknown
            val r = t ~> xs
            print(r)
            return 0
        }
        """ trap "selection candidate length mismatch"
    }

    @Test
    fun boundsBehavior() {
        this runProc """
        act main() -> i32 {
            val xs = #[1, 2]
            val ys = #[2] ~> xs
            print(ys[0])
            return 0
        }
        """ trap "index out of bounds"
        this runProc """
        act main() -> i32 {
            val xs = #[1, 2]
            val (a, b) = (0, 2) ~> xs
            print(a); print(b)
            return 0
        }
        """ trap "index out of bounds"
        this runProc """
        act main() -> i32 {
            val (a, b) = (0, 2) ~> (1, 2)
            print(a); print(b)
            return 0
        }
        """ trap "index out of bounds"
        this runProc """
        act main() -> i32 {
            print(3 ~> #[1, 2])
            return 0
        }
        """ trap "index out of bounds"
        this runProc """
        act main() -> i32 {
            print(3000000000'usize ~> #[1, 2])
            return 0
        }
        """ trap "index out of bounds"
        this runProc """
        act main() -> i32 {
            print(-1 ~> #[1, 2])
            return 0
        }
        """ trap "index out of bounds"
        this runProc """
        act main() -> i32 {
            val (a, b) = (0'usize, 3000000000'usize) ~> #[1, 2]
            print(a); print(b)
            return 0
        }
        """ trap "index out of bounds"
        this run """
        act main() -> i32 {
            val xs = #[1, 2]
            val (a, b) = (1, 0) ~> xs
            print(a); print(b)
            return 0
        }
        """ expect "2\n1\n"
    }

    @Test
    fun evaluationOrderAndOnce() = this run """
    act bump(inout n: i32) -> i32 {
        n += 1
        return n
    }
    act main() -> i32 {
        var n = 0
        val xs = #[10, 20, 30]
        val ys = #[2, bump(n)] ~> xs
        print(n); print(ys[0]); print(ys[1])
        var k = 0
        val z = true ~> #[bump(k), bump(k)]
        print(k); print(z)
        var j = 0
        val w = (false, true) ~> #[bump(j), bump(j)]
        print(j); print(w.v1); print(w.v2)
        var m = 0
        val ordered = #[bump(m)] ~> #[bump(m), 20]
        print(m); print(ordered[0])
        return 0
    }
    """ expect "1\n30\n20\n2\n1\n2\n2\n1\n2\n20\n"

    @Test
    fun defEvaluation() = this run """
    def pick() -> i32 {
        val xs = #[10, 20, 30]
        val ys = #[2, 0, 1] ~> xs
        val a = true ~> #[10, 20]
        val t: tribool = unknown
        val b = t ~> xs
        val c = 1'usize ~> xs
        return ys[0] + a + b + c
    }
    act main() -> i32 {
        print(pick())
        return 0
    }
    """ expect "90\n"

    @Test
    fun rejections() {
        this run """
        act main() -> i32 {
            val x = 1.5 ~> #[1, 2]
            return 0
        }
        """ compile "~> 的左侧必须是选择子(bool/tribool/variant/enum)、索引(i32/usize)或它们的元组/索引数组"
        this run """
        act main() -> i32 {
            val idx = #[1.5]
            val xs = #[1, 2]
            val ys = idx ~> xs
            return 0
        }
        """ compile "~> 的左侧索引数组元素必须是 i32"
        this run """
        act main() -> i32 {
            val idx = #[0]
            val ys = idx ~> 5
            return 0
        }
        """ compile "~> 左侧为索引数组时,右侧必须是托管数组"
        this run """
        act main() -> i32 {
            val t = (1.0, 2.0)
            val xs = #[1, 2]
            val r = t ~> xs
            return 0
        }
        """ compile "~> 的左侧元组必须是同域选择子元组(bool/tribool/同型 variant)或 i32/usize 索引元组"
        this run """
        act main() -> i32 {
            val r = (x: true, y: false) ~> #[1, 2]
            return 0
        }
        """ compile "~> 的左侧选择子/索引元组必须是匿名位置元组"
        this run """
        act main() -> i32 {
            val r = (x: 0, y: 1) ~> #[10, 20]
            return 0
        }
        """ compile "~> 的左侧选择子/索引元组必须是匿名位置元组"
        this run """
        def f(k: uint) -> i32 = k ~> #[1, 2]
        act main() -> i32 { return 0 }
        """ compile "~> 的左侧不能是编译期整数"
        this run """
        act main() -> i32 {
            val (a, b) = (0, 1) ~> 5
            return 0
        }
        """ compile "索引 ~> 的右侧必须是有序数据视图"
        this run """
        act main() -> i32 {
            val r = true ~> (1, "x")
            return 0
        }
        """ compile "有限域选择 ~> 的右侧同质元组要求所有元素类型一致"
        this run """
        act main() -> i32 {
            val r = true ~> (x: 1, y: 2)
            return 0
        }
        """ compile "有限域选择 ~> 的右侧元组必须是匿名位置元组"
        this run """
        act main() -> i32 {
            var xs = #[1, 2]
            xs ~>= #[0]
            return 0
        }
        """ compile "选择/聚合运算符 ~> 不支持复合赋值"
    }

    @Test
    fun lexicalAdjacencyGuards() {
        this run """
        act main() -> i32 {
            val a = 1
            val b = 2
            if a<-b { print(1) }
            return 0
        }
        """ compile "`<-` 不是运算符"
        this run """
        act main() -> i32 {
            val a = 1
            val b = 2
            if a<~b { print(1) }
            return 0
        }
        """ compile "`<~` 不是运算符"
        // 同批单列的另外三个记号(词法器为消除歧义单列,不参与任何产生式):此前只有
        // ANTLR 的「mismatched input」加级联错误,`x<<-1` 从可编译变成晦涩报错。
        this run "act main() -> i32 { val x = 1'i32 ; print(x<<-1) ; return 0 }" compile "`<<-` 不是运算符"
        this run "act main() -> i32 { val b = 2 ; if 1<--b { print(1) } ; return 0 }" compile "`<--` 不是运算符"
        this run "act main() -> i32 { val b = 2 ; if 1<=>b { print(1) } ; return 0 }" compile "`<=>` 不是运算符"
        // 加空格后是普通比较/一元负;~>> / <<~ 循环移位不受影响。
        this run """
        act main() -> i32 {
            val a = 1
            val b = 2
            if a < -b { print(1) } else { print(2) }
            print(h'DEADBEEF'u64 <<~ 8)
            print(h'8000000000000000'u64 ~>> 1)
            return 0
        }
        """ expect "2\n956397711104\n4611686018427387904\n"
    }

    @Test
    fun testCaseCountGuard() {
        assertTestCaseCount(15)
    }
}
