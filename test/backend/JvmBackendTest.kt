package lumos.jvm

import lumos.JvmTestSupport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * JVM 字节码后端：按特性分组的端到端用例（固定期望输出；期望值取自原生后端的实际输出）。
 *
 * 这一层是默认 test 套件里的常规回归。与原生后端的逐字节差分是另一层：同一套语义用例
 * （LumosTest 家族）在 JVM 后端上重跑并比对，见 `./gradlew jvmTest`。
 */
class JvmBackendTest {
    private fun main(body: String) = "act main -> i32 {\n$body\n    return 0\n}\n"

    private fun check(expected: String, src: String) = assertEquals(expected, JvmTestSupport.run(src.trimIndent()))

    @Test
    fun hello() {
        check("hello\n", "act main -> i32 { print(\"hello\"); return 0 }")
    }

    @Test
    fun integerWidthsAndWraparound() = check(
        "-128\n0\n18446744073709551615\n-2\n-1\n",
        main(
            """
            var a: i8 = 127
            a = a + 1
            print(a as i32)
            var b: u8 = 255
            b = b + 1
            print(b as i32)
            val big: u64 = 18446744073709551615'u
            print(big)
            print(-5 / 2)
            print(-5 % 2)
            """,
        ),
    )

    @Test
    fun bitwiseOps() = check(
        "8\n14\n6\n-1\n1024\n-4\n",
        main(
            """
            print(12 & 10)
            print(12 | 10)
            print(12 ^ 10)
            print(!0)
            print(1 << 10)
            print(-16 >> 2)
            """,
        ),
    )

    @Test
    fun floatsPrintLikeCPrintfG() = check(
        "3.14159\n0.333333\n10\n-0.5\n100000\n0.3\n0.333333\n1\n",
        main(
            """
            print(3.14159)
            print(1.0 / 3.0)
            print(2.5'f32 * 4.0'f32)
            print(-0.5)
            print(100000.0)
            print(0.1 + 0.2)
            print(1.0'f128 / 3.0'f128)
            print(if 0.5'f16 > 0.4'f16 { 1 } else { 0 })
            """,
        ),
    )

    @Test
    fun f16SubnormalsAndRoundingMatchNative() = check(
        "3.05176e-05\n6.10352e-05\n1.52588e-05\n7.62939e-06\n3.8147e-06\n" +
            "5.96046e-08\n0\n65504\ninf\n-inf\n1\n1.00195\n2048\n2050\n6.10352e-05\n0.333252\n-0\nnan\n",
        main(
            """
            val a = 1.0'f16 / 32768.0'f16
            print(a)
            print(a * 2.0'f16)
            print(a / 2.0'f16)
            print(a / 4.0'f16)
            print(a / 8.0'f16)
            print(a / 512.0'f16)
            print(a / 1024.0'f16)
            print(65519.0'f32 to f16)
            print(65520.0'f32 to f16)
            print((-65520.0'f32) to f16)
            print(1.00048828125'f32 to f16)
            print(1.00146484375'f32 to f16)
            print(2048.0'f16 + 1.0'f16)
            print(2048.0'f16 + 2.0'f16)
            print(a + a)
            print(1.0'f16 / 3.0'f16)
            print((-0.0'f16))
            print(0.0'f16 / 0.0'f16)
            """,
        ),
    )

    @Test
    fun wideIntegersWrapWithinTheirWidth() = check(
        "170141183460469231731687303715884105727\n170141183460469231731687303715884105725\n340282366920938463463374607431768211455\n" +
            "-1\n0\n1\n0\n2\n",
        main(
            """
            val a: i128 = 170141183460469231731687303715884105727
            print(a)
            val b: i128 = a * 3
            print(b)
            val c: u128 = 1
            print(c - 2)
            val d: i200 = -1
            print(d)
            print(d / 3)
            print(0 - d)
            val e: u96 = 1
            print(e - 1)
            print(a - a - a - a)
            """,
        ),
    )

    @Test
    fun strings() = check(
        "hello, world\n12\ne\nworld\n7\nyes\nABCxyzt\nAB\n20013\n中\n1\n",
        main(
            """
            val s = "hello" + ", " + "world"
            print(s)
            print(len(s))
            print(s[1])
            print(substr(s, 7, 5))
            print(find(s, "world"))
            print(if contains(s, "lo,") { "yes" } else { "no" })
            print(upper("abc") + lower("XYZ") + trim("  t "))
            print(str('A) + str('B))
            print(codepoint('中))
            print(chr(20013))
            print(if "ab" == "ab" && "ab" != "ba" { 1 } else { 0 })
            """,
        ),
    )

    @Test
    fun arrays() = check(
        "4\n60\n7\n100\n7\n30\n5\n1\n5\n",
        main(
            """
            val xs = #[10, 20, 30, 40]
            print(len(xs))
            print(xs[1] + xs[3])
            var ys = array(3)
            ys[2] = 7
            print(ys[0] + ys[2])
            var sum = 0
            for x in xs { sum = sum + x }
            print(sum)
            print(len(concat(xs, ys)))
            print(slice(xs, 1, 2)[1])
            print(len(push(xs, 50)))
            print(if xs == #[10, 20, 30, 40] { 1 } else { 0 })
            val grid = #[#[1, 2], #[3, 4]]
            print(grid[1][0] + grid[0][1])
            """,
        ),
    )

    @Test
    fun structValueSemantics() = check(
        "1\n100\n103\n1\n",
        """
        struct Point { x: i32, y: i32 }
        fun shift(p: Point) -> Point { return Point#{ x: p.x + 1, y: p.y } }
        act main -> i32 {
            val p = Point#{ x: 1, y: 2 }
            var q = p
            q.x = 100
            print(p.x)
            print(q.x)
            val r = shift(q)
            print(r.x + r.y)
            print(if p == Point#{ x: 1, y: 2 } { 1 } else { 0 })
            return 0
        }
        """,
    )

    @Test
    fun variantsEnumsAndMatch() = check(
        "12\n25\n0\n200\nNot Found\nmid\n",
        """
        enum HttpStatus {
          [name: enum, code: i32, message: string],
          [OK,        200, "OK"        ],
          [NotFound,  404, "Not Found" ],
        }
        variant Shape {
            circle(i32),
            square(i32),
            point,
        }
        fun area(s: Shape) -> i32 = match s {
            circle(r) => 3 * r * r
            square(w) => w * w
            point => 0
        }
        act main -> i32 {
            print(area(circle(2)))
            print(area(square(5)))
            print(area(point))
            print(OK.code)
            print(NotFound.message)
            print(match 5 { 0 => "zero" 1 | 2 => "small" 3..9 => "mid" _ => "big" })
            return 0
        }
        """,
    )

    @Test
    fun resultOrFailAndMatch() = check(
        "25\n-1\n1000\n0\nzero\n",
        """
        variant MathErr { divZero, negRoot }
        fun recip(x: i64) -> i64 or MathErr {
            if x == 0 { fail MathErr.divZero }
            return 100'i64 / x
        }
        fun label(e: MathErr) -> string = match e { MathErr.divZero => "zero" MathErr.negRoot => "neg" }
        act main -> i32 {
            print(recip(4'i64) or -1'i64)
            print(recip(0'i64) or -1'i64)
            print(recip(0'i64) or (if e == MathErr.divZero { 1000'i64 } else { 2000'i64 }))
            val r = recip(0'i64) as Result
            print(match r { Result.ok(v) => v Result.err(e) => 0'i64 })
            print(match r { Result.ok(_) => "ok" Result.err(e) => label(e) })
            return 0
        }
        """,
    )

    @Test
    fun lambdasClosuresAndFunctionValues() = check(
        "5\n15\n8\n5\n42\n-1\n",
        """
        fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
        fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }
        fun addOne(n: i32) -> i32 { return n + 1 }
        fun combine(f: fun(i32, i32) -> i32) -> i32 { return f(6, 7) }
        act main -> i32 {
            print(twice(3) { *x: i32 -> x + 1 })
            val k = 10
            val addK = lambda { *y: i32 -> y + k }
            print(apply(addK, 5))
            print(apply(addOne, 0) + 7)
            print(twice(3) { -> it + 1 })
            print(combine { *a: i32, b: i32 -> a * b })
            print(combine { -> it.v1 - it.v2 })
            return 0
        }
        """,
    )

    @Test
    fun rwParamsCommitOnSuccessAndRollBackOnFailure() = check(
        "-1\n1\n2\n8\n9\n8\n21\n",
        """
        variant Err { bad }
        fun update(inout xs: [i32], inout n: i32, flag: i32) -> i32 or Err {
            xs[0] = 9
            n = 8
            if flag < 0 { return fail Err.bad }
            return n
        }
        fun swap(inout a: i32, inout b: i32) { val t = a; a = b; b = t }
        act main -> i32 {
            var xs = array(1)
            xs[0] = 1
            var n = 2
            print(update(xs, n, -1) or -1)
            print(xs[0])
            print(n)
            print(update(xs, n, 3) or -1)
            print(xs[0])
            print(n)
            var p = 1
            var q = 2
            swap(p, q)
            print(p * 10 + q)
            return 0
        }
        """,
    )

    @Test
    fun mapValueSemantics() = check(
        "1\n-1\n3\n1\n1\n100\n",
        main(
            """
            var m = #{"a": 1, "b": 2}
            print(m["a"] or 0)
            print(m["z"] or -1)
            m["c"] = 3
            print(len(m))
            print(if has(m, "b") { 1 } else { 0 })
            var copy = m
            copy["a"] = 100
            print(m["a"] or 0)
            print(copy["a"] or 0)
            """,
        ),
    )

    @Test
    fun mutBoxSharesIdentity() = check(
        "10\n99\n77\n77\n3\n88\n",
        main(
            """
            val a = mut(0)
            val b = a
            b[] = 10
            print(a[])
            val box = mut(#[1, 2, 3])
            box[1] = 99
            print(box[1])
            // box[i] = v 是按别名直接写:此前经 box[] 读出的数组快照看得到。
            val snapshot = box[]
            box[2] = 77
            print(snapshot[2])
            print(box[2])
            // 显式的 box[][i] = v 经解引用走写时复制:快照保持旧值。
            val box2 = mut(#[1, 2, 3])
            val snap2 = box2[]
            box2[][2] = 88
            print(snap2[2])
            print(box2[][2])
            """,
        ),
    )

    @Test
    fun tuplesDestructuringAndParallelAssignment() = check(
        "3\n2\n32\n21\n3\n1\n",
        """
        fun divmod(a: i32, b: i32) -> (i32, i32) {
            return (a / b, a % b)
        }
        act main -> i32 {
            val d = divmod(17, 5)
            print(d.v1)
            print(d.v2)
            val (q, r) = divmod(17, 5)
            print(q * 10 + r)
            var x = 1
            var y = 2
            (x, y) = (y, x)
            print(x * 10 + y)
            val t = (1, 2)
            print(t.v1 + t.v2)
            print(if t == (1, 2) { 1 } else { 0 })
            return 0
        }
        """,
    )

    @Test
    fun genericsAndContracts() = check(
        "42\nhey\n7\n42\npair\n",
        """
        struct Pair[K, V] { key: K, value: V }
        fun id[T](x: T) -> T = x
        fun first[T](xs: [T]) -> T = xs[0]
        contract Show { show(a: Self) -> string }
        fun Show.show(p: Pair[i32, i32]) -> string = "pair"
        act main -> i32 {
            print(id(42))
            print(id("hey"))
            print(first(#[7, 8, 9]))
            val p = Pair[i32, i32]#{ key: 1, value: 42 }
            print(p.value)
            print(p.show())
            return 0
        }
        """,
    )

    @Test
    fun erasedObjectDomainOfGenerics() = check(
        "41\nok\n3\n",
        """
        fun singleton[T](x: T) -> [T] { return #[x] }
        fun sumA[T](xs: [T], get: fun(T) -> i32) -> i32 {
            var s = 0
            for p in xs {
                s = s + get(p)
            }
            return s
        }
        struct Pair { a: i32, b: i32 }
        fun getA(p: Pair) -> i32 { return p.a }
        act main -> i32 {
            print(singleton(41)[0])
            print(singleton("ok")[0])
            print(sumA(#[Pair#{ a: 1, b: 9 }, Pair#{ a: 2, b: 9 }], getA))
            return 0
        }
        """,
    )

    @Test
    fun nonLocalExitsThroughLambdas() = check(
        "1\n2\n3\n903\n5\n0\n9\n",
        """
        act each(xs: [i32], f: act(i32) -> unit) { for x in xs { f(x) } }
        act main -> i32 {
            var i = 0
            outer@while i < 5 {
                i = i + 1
                val ii = i
                each(#[0, 1]) { *x ->
                    if x == 1 && ii == 3 { break@outer }
                    if x == 0 { print(ii) }
                }
            }
            print(900 + i)
            var found = -1
            var k = 0
            while k < 3 {
                val cur = #[4, 5, 6][k]
                val hit = lambda { *x: i32 -> if x == 5 { leave 1 }; 0 }
                found = found + hit(cur) * (cur - found)
                k = k + 1
            }
            print(found)
            val clamp = lambda { *x: i32 -> if x < 0 { leave 0 }; x }
            print(clamp(-7))
            print(clamp(9))
            return 0
        }
        """,
    )

    @Test
    fun leaveAcrossLambdas() = check(
        "5\n",
        """
        act run(f: act() -> i32) -> i32 { return f() }
        act main -> i32 {
            print(run p@ { -> run q@ { -> run x@ { ->
                run { -> leave@q 5 ; 0 }
            } } })
            return 0
        }
        """,
    )

    @Test
    fun implicitEnvDependency() = check(
        "5900995\n",
        """
        struct RngEnv { seed: i32 }
        @env(r: RngEnv)
        fun rand() -> i32 {
            r.seed = (r.seed * 11035 + 12345) % 1000
            return r.seed
        }
        fun next2() -> i32 {
            return rand() * 10000 + rand()
        }
        act main -> i32 {
            with RngEnv#{seed: 7} {
                print(next2())
            }
            return 0
        }
        """,
    )

    @Test
    fun defAndTopLevelConstants() = check(
        "720\n200\nnonzero\n",
        """
        def fact(n: i32) -> i32 {
            if n <= 1 { return 1 }
            return n * fact(n - 1)
        }
        val Limit: i32 = 100
        act main -> i32 {
            print(fact(6))
            print(Limit * 2)
            print(match 5 { 0 => "zero" _ => "nonzero" })
            return 0
        }
        """,
    )

    @Test
    fun forLoopStepRunsAfterABodyWhosePathsAllExit() = check(
        "3\n3\n",
        main(
            """
            // 循环体的各条路径都以 continue/break 离开:步进块仍是 continue 的汇合点,循环变量的写回必须生成。
            var s = 0
            for i in 0..3 {
                s = s + i
                if i >= 0 { continue } else { break }
            }
            print(s)
            var t = 0
            for j in 0..3 {
                t = t + j
                match j {
                    0 => continue
                    _ => { if t > 100 { break } else { continue } }
                }
            }
            print(t)
            """,
        ),
    )

    @Test
    fun nonLocalReturnCarryingAResultValuePassesItThrough() = check(
        "3\n-1\n",
        """
        variant E { bad(string) }
        fun find(k: i32) -> Result[i32, E] {
            run {
                if k == 0 { return Result.err(E.bad("zero")) }
            }
            return Result.ok(k)
        }
        act main -> i32 {
            print(find(3) or -1)
            print(find(0) or -1)
            return 0
        }
        """,
    )

    @Test
    fun exitCodeIsTheReturnValueOfMain() {
        val r = JvmTestSupport.runRaw("act main -> i32 {\n    print(\"bye\")\n    return 3\n}\n")
        assertEquals(3, r.code)
        assertEquals("bye\n", r.merged)
    }

    @Test
    fun trapsAreReportedLikeTheNativeRuntime() {
        // 越界与空对象:与原生 rt 同样的报告("rt: <msg>")与退出码 134。
        JvmTestSupport.runRaw(main("val xs = #[1, 2, 3]\nprint(xs[2])\nprint(xs[3])")).let {
            assertEquals(134, it.code)
            assertEquals("3\nrt: index out of bounds\n", it.merged)
        }
        JvmTestSupport.runRaw(main("val xs: [string] = array(2)\nprint(xs[0])")).let {
            assertEquals(134, it.code)
            assertEquals("rt: null obj\n", it.merged)
        }
        // 定长数组上的常量下标越界同样要 trap(免检只对确实在界内的常量下标成立)。
        JvmTestSupport.runRaw(main("val a: [i32, 3] = #[1, 2, 3]\nprint(a[3])")).let {
            assertEquals(134, it.code)
            assertEquals("rt: index out of bounds\n", it.merged)
        }
        // 运行期整数除零:设计文档(core-revision.md)定义为 trap。原生由 DivisionByZeroGuard 显式拦截,
        // 两后端的退出码与消息一致(原生两档优化级别的锁定见 DivisionByZeroTest)。
        JvmTestSupport.runRaw(main("val z = len(\"ab\") - 2\nprint(10 / z)")).let {
            assertEquals(134, it.code)
            assertEquals("rt: division by zero\n", it.merged)
        }
    }

    @Test
    fun targetDependentFeaturesAreRejectedExplicitly() {
        val ffi = assertFailsWith<JvmUnsupported> {
            JvmTestSupport.run("@normal ffi fun rt_fabs(x: f64) -> f64\nact main -> i32 { return 0 }")
        }
        assertTrue("ffi 函数" in ffi.message.orEmpty(), ffi.message)
        val pointer = assertFailsWith<JvmUnsupported> {
            JvmTestSupport.run("act main -> i32 {\n    var x: i32 = 1\n    pin x {\n        x[] = 2\n    }\n    return 0\n}")
        }
        assertTrue("指针" in pointer.message.orEmpty(), pointer.message)
    }
}
