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
