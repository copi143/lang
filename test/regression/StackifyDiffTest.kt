package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 栈化 pass 的开关差分：同一程序在默认（Stackify 标记）与关闭
 * （-Xno-stackify，全走 rt Obj 路径）两种配置下的可观察行为必须一致。
 *
 * 这是优化语义等价性的锁定——将来逃逸白名单的任何改动若引入错误，
 * 此处对照失败（而不是等用户代码在某个形态下崩）。
 */
class StackifyDiffTest : LumosTest() {
    private val cases = listOf(
        // 本地构造→读→死亡(栈化主场景)。
        "local-ctor-read" to """
            struct Point { x: i32, y: i32 }
            act main -> i32 {
                val p = Point#{ x: 3, y: 4 }
                print(p.x + p.y)
                return 0
            }
        """,
        // 构造→比较(structEq 字段直读)。
        "local-ctor-eq" to """
            struct Point { x: i32, y: i32 }
            act main -> i32 {
                val a = Point#{ x: 1, y: 2 }
                val b = Point#{ x: 1, y: 2 }
                val c = Point#{ x: 1, y: 3 }
                print(if a == b { 1 } else { 0 })
                print(if a == c { 1 } else { 0 })
                return 0
            }
        """,
        // match 构造即拆(record 变体)。
        "match-ctor" to """
            variant Opt { some(i32), none }
            act main -> i32 {
                print(match some(7) { some(v) => v none => 0 })
                print(match none { some(v) => v none => 0 })
                return 0
            }
        """,
        // 逃逸传参(白名单外,两种配置都走 Obj 路径)。
        "escape-param" to """
            struct Point { x: i32, y: i32 }
            fun getx(p: Point) -> i32 { return p.x }
            act main -> i32 {
                print(getx(Point#{ x: 9, y: 9 }))
                return 0
            }
        """,
        // 多聚合 flat(F3-B):dot(a, b) 两聚合实参都是栈化名——全拆分派
        // (原版保留,非常量/非常量位调用点走 Obj 装箱路径)。
        "multi-agg-flat" to """
            struct Point { x: i32, y: i32 }
            fun dot(a: Point, b: Point) -> i32 { return a.x * b.x + a.y * b.y }
            act main -> i32 {
                val p = Point#{ x: 3, y: 4 }
                val q = Point#{ x: 1, y: 2 }
                print(dot(p, q))
                print(dot(p, p))
                return 0
            }
        """,
        // 转名链(anf 双层绑定)。
        "alias-chain" to """
            struct Point { x: i32, y: i32 }
            act main -> i32 {
                val p = Point#{ x: 5, y: 6 }
                val q = p
                print(q.x)
                print(p.y)
                return 0
            }
        """,
        // 值语义拷贝(var 绑定不栈化,COW 路径)。
        "var-copy" to """
            struct Point { x: i32, y: i32 }
            act main -> i32 {
                val a = Point#{ x: 1, y: 2 }
                var b = a
                b.x = 10
                print(a.x)
                print(b.x)
                return 0
            }
        """,
        // 混合场景:栈化与逃逸并存。
        "mixed" to """
            struct Point { x: i32, y: i32 }
            variant Opt { some(i32), none }
            fun sum(p: Point) -> i32 { return p.x + p.y }
            act main -> i32 {
                val p = Point#{ x: 2, y: 3 }
                print(p.x * p.y)
                print(sum(Point#{ x: 4, y: 5 }))
                print(match some(p.x) { some(v) => v + 100 none => 0 })
                val q = Point#{ x: 7, y: 8 }
                print(if q == p { 1 } else { 0 })
                return 0
            }
        """,
        // mut 盒消除(单别名可变单元:读/写/读改写)。
        "mut-box" to """
            act main() -> i32 {
                val n = mut(3)
                n[] = n[] + 1
                print(n[] * 10)
                val d = mut(2.5)
                d[] = d[] * 2.0
                print(d[])
                return 0
            }
        """,
        // mut 盒逃逸场景(obj 元素/嵌套盒——白名单外,两态都走 Obj 路径)。
        "mut-box-escape" to """
            act main() -> i32 {
                val s = mut("ab")
                s[] = s[] + "cd"
                print(s[])
                val n = mut(mut(3))
                n[][] = n[][] + 1
                print(n[][] + 0)
                return 0
            }
        """,
        // 单逃逸装箱(F1b):构造即传参——栈化 + 逃位装箱。
        "escape-box" to """
            struct Point { x: i32, y: i32 }
            variant Opt { some(i32), none }
            fun getx(p: Point) -> i32 { return p.x }
            fun area(o: Opt) -> i32 {
                return match o { some(v) => v * v none => 0 }
            }
            act main -> i32 {
                print(getx(Point#{ x: 3, y: 4 }))
                print(area(some(7)))
                return 0
            }
        """,
        // 本地读 + 单次传参混合(栈化读收益 + 逃位装箱)。
        "mixed-local-escape" to """
            struct Point { x: i32, y: i32 }
            fun getx(p: Point) -> i32 { return p.x }
            act main -> i32 {
                val p = Point#{ x: 3, y: 4 }
                print(p.x + p.y)
                print(getx(p))
                print(p.y)
                return 0
            }
        """,
        // F3 flat 版本:构造即传参(拆字段直传 f$flat,零装箱)、
        // 多逃逸名走原版 Obj ABI(混合分派)。
        "flat-version" to """
            struct Point { x: i32, y: i32 }
            fun getx(p: Point) -> i32 { return p.x }
            fun gety(p: Point) -> i32 { return p.y }
            act main -> i32 {
                print(getx(Point#{ x: 3, y: 4 }))
                print(gety(Point#{ x: 3, y: 4 }))
                val a = Point#{ x: 10, y: 20 }
                print(getx(a) + gety(a))
                return 0
            }
        """,
        // 画像非 FIELD_READ 的函数(match scrut)不产生 flat 版(保守边界)。
        "flat-not-field-read" to """
            struct Span { lo: i32, hi: i32 }
            fun describe(s: Span) -> string {
                return match s {
                    Span#{ lo: 0, hi: h } if h < 10 => "head"
                    _ => "other"
                }
            }
            act main -> i32 {
                print(describe(Span#{ lo: 0, hi: 5 }))
                print(describe(Span#{ lo: 2, hi: 30 }))
                return 0
            }
        """,
        // 外层守卫 match 复制后续分支时，内层 match 的 scrutinee 临时名出现多次（不进 Stackify
        // 转名闭包）；LocalUseRules 不得将其豁免为槽直通，否则把栈槽指针存进普通 Obj 槽（LowCheck 崩溃）。
        "guarded-match-dup-scrut" to """
            struct S1 { fd0: i32 }
            fun pick(k: i32, g: bool) -> i32 {
                val x = S1#{ fd0: 7 }
                return match k {
                    2 if g => 10
                    6 => match x {
                        S1#{ fd0: v } => v
                        _ => 0
                    }
                    _ => 20
                }
            }
            act main -> i32 {
                print(pick(2, true))
                print(pick(2, false))
                print(pick(6, false))
                return 0
            }
        """,
        // 带对象字段的值 struct(MIXED 记录):不逃逸的本地构造走栈槽,对象字段帧尾释放。
        "mixed-record" to """
            struct Name { first: string, last: string, hits: i32 }
            act main -> i32 {
                val n = Name#{ first: "Ada", last: "Lovelace", hits: 3 }
                val m = n
                print(m.first + " " + n.last)
                print(m.hits)
                return 0
            }
        """,
        // 非逃逸 identity struct:本地别名共享同一栈槽,字段写穿与 same 两态等价。
        "identity-local" to """
            identity struct Cell { v: i32 }
            act main -> i32 {
                val a = Cell#{ v: 1 }
                val b = a
                b.v = 99
                print(a.v)
                print(if same(a, b) { 1 } else { 0 })
                val c = Cell#{ v: 1 }
                print(if same(a, c) { 0 } else { 1 })
                return 0
            }
        """,
        // 带对象字段的 identity struct:栈记录持有对象字段,写入与帧尾释放两态等价。
        "identity-mixed-local" to """
            identity struct Tag { name: string }
            act main -> i32 {
                val t = Tag#{ name: "x" }
                val u = t
                u.name = "y"
                print(t.name)
                u.name = t.name + "!"
                print(t.name)
                return 0
            }
        """,
        // MIXED 记录在循环里构造,continue/break 提前离开作用域(两态的释放路径必须等价)。
        "mixed-record-loop" to """
            struct Name { first: string, last: string, hits: i32 }
            act main -> i32 {
                var total = 0
                var i = 0
                while i < 6 {
                    val outer = Name#{ first: "o", last: "O", hits: i * 100 }
                    var j = 0
                    while j < 6 {
                        val inner = Name#{ first: "i", last: "I", hits: j }
                        if (i + j) % 4 == 0 { j = j + 1 ; continue }
                        if j == 5 { total = total + outer.hits ; break }
                        total = total + inner.hits
                        j = j + 1
                    }
                    i = i + 1
                }
                print(total)
                return 0
            }
        """,
    )

    @Test
    fun stackifyOnOffProduceSameBehavior() {
        for ((label, src) in cases) {
            val on = runProgram(src.trimIndent())
            System.setProperty("lang.opt.stackify", "false")
            val off = try {
                runProgram(src.trimIndent())
            } finally {
                System.clearProperty("lang.opt.stackify")
            }
            assertEquals(on, off, "$label: 栈化开关两态的行为必须一致")
        }
    }
}
