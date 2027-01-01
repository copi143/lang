package lumos

import kotlin.test.Test

/** 唯一性与移动：独占判定引发的 COW 省略、move 与所有权的 LLVM IR 证据。 */
class UniquenessTest : LumosTest() {
    @Test
    fun uniqueWritesSkipCow() = this run """
    act main() -> i32 {
        var a = array(3)
        a[0] = 1
        a[1] = 2
        a[2] = 3
        print(a[0] + a[1] + a[2])
        return 0
    }
    """ expect "6\n"

    @Test
    fun sharedWritesKeepCow() = this run """
    act main() -> i32 {
        var a = array(2)
        a[0] = 1
        var b = a
        b[0] = 9
        b[1] = 8
        print(a[0])
        print(b[0])
        return 0
    }
    """ expect "1\n9\n"

    // 下标读出的对象元素与接收者共享。此前 CoreOwnershipUniq 把下标读的提供者一律算作空集,
    // `var u = list[0]` 的 u 被判为新鲜唯一值,写 u 时省掉了写时复制——改动直接落在与 list
    // 共享的对象上(直接写字段、嵌套数组写、循环里逐个修改都穿透;Map 的值同理),值语义被破坏。
    // 对照:字段读出的 struct 此前就按「来源未知」视为共享,是安全的。
    @Test
    fun indexReadSharesWithReceiver() = this run """
    struct Row { n: i32, xs: [i32] }
    act main() -> i32 {
        val list = #[Row#{ n: 1, xs: #[1, 2] }, Row#{ n: 1, xs: #[1, 2] }]
        var u = list[0]
        u.n = 5
        u.xs[0] = 77
        print(list[0].n)
        print(list[0].xs[0])
        print(u.n)
        print(u.xs[0])
        var i = 0
        while i < 2 {
            var w = list[i]
            w.xs[0] = w.xs[0] + 10
            i = i + 1
        }
        print(list[0].xs[0])
        print(list[1].xs[0])
        val m: Map[string, Row] = #{ "k": Row#{ n: 1, xs: #[1, 2] } }
        var v = m["k"] or Row#{ n: 0, xs: #[0] }
        v.xs[0] = 77
        val r = m["k"] or Row#{ n: 0, xs: #[0] }
        print(r.xs[0])
        print(v.xs[0])
        return 0
    }
    """ expect "1\n1\n5\n77\n1\n1\n1\n77\n"

    @Test
    fun lastUseBindMoves() = this run """
    act main() -> i32 {
        var a = array(2)
        a[0] = 1
        var b = a
        b[1] = 5
        print(b[0] + b[1])
        return 0
    }
    """ expect "6\n"

    @Test
    fun nonLastUseKeepsRetain() = this run """
    act main() -> i32 {
        var a = array(1)
        a[0] = 1
        var b = a
        b[0] = 9
        print(a[0])
        print(b[0])
        return 0
    }
    """ expect "1\n9\n"

    @Test
    fun returnMoves() = this run """
    fun mk() -> [i32] {
        var a = array(2)
        a[0] = 7
        return a
    }
    act main() -> i32 {
        print(mk()[0])
        return 0
    }
    """ expect "7\n"

    @Test
    fun movedValArgKeepsResultUnique() = this run """
    fun take(xs: [i32]) -> [i32] {
        return xs
    }
    act main() -> i32 {
        var b = array(1)
        b[0] = 3
        var c = take(b)
        c[0] = 9
        print(c[0])
        return 0
    }
    """ expect "9\n"

    @Test
    fun loopBindNotMoved() = this run """
    act main() -> i32 {
        var xs = array(1)
        xs[0] = 7
        var i = 0
        while i < 3 {
            var b = xs
            i = i + 1
        }
        print(xs[0])
        return 0
    }
    """ expect "7\n"

    @Test
    fun paramNotMoved() = this run """
    variant Err {boom}
    fun f(inout p: [i32]) -> i32 or Err {
        var b = p
        b[0] = 1
        return b[0]
    }
    act main() -> i32 {
        var a = array(1)
        a[0] = 5
        print(f(a) or 0)
        print(a[0])
        return 0
    }
    """ expect "1\n5\n"

    @Test
    fun movedIntoStructField() = this run """
    struct Box {items: [i32]}
    act main() -> i32 {
        var a = array(1)
        a[0] = 4
        val box = Box#{ items: a }
        print(box.items[0])
        return 0
    }
    """ expect "4\n"

    @Test
    fun uniqueVariantCalledWhenArgUnique() = this run """
    fun set0(inout a: [i32]) {
        a[0] = 0
    }
    act main() -> i32 {
        var a = array(1)
        a[0] = 5
        set0(a)
        print(a[0])
        return 0
    }
    """ expect "0\n"

    @Test
    fun normalVariantCalledWhenArgShared() = this run """
    fun set0(inout a: [i32]) {
        a[0] = 0
    }
    act main() -> i32 {
        var a = array(1)
        a[0] = 1
        var b = a
        set0(a)
        print(a[0])
        print(b[0])
        return 0
    }
    """ expect "0\n1\n"

}
