package lumos

import kotlin.test.Test

/**
 * 边界检查基线(P0):越界即 `rt: index out of bounds` trap,不靠未定义行为。
 *
 * 标量数组经 rt_array_slot 一直有检查;本文件锁定对象元素数组([]string 等)
 * 的动态下标读/写——它们此前走 rt_slot_obj/rt_set_slot_obj,缺按数组长度的
 * 边界检查(越界即堆外读写),P0 起切换到 rt_obj_array_get/rt_obj_array_set。
 */
class BoundsCheckTest : LumosTest() {

    @Test
    // 基线:合法变量下标的读/写/for-in 不受新检查影响。
    fun objArrayVariableIndexWorks() = this run """
    act main() -> i32 {
        var xs: []string = array(3)
        var i = 0
        while i < 3 {
            xs[i] = "x"
            i = i + 1
        }
        var t = ""
        for x in xs {
            t = t + x
        }
        print(t)
        i = 0
        while i < 3 {
            print(xs[i])
            i = i + 1
        }
        return 0
    }
    """ expect "xxx\nx\nx\nx\n"

    @Test
    fun objArrayReadOutOfBoundsTraps() = this run """
    act main() -> i32 {
        var xs: []string = array(2)
        var i = 2
        print(xs[i])
        return 0
    }
    """ trap "index out of bounds"

    @Test
    fun objArrayWriteOutOfBoundsTraps() = this run """
    act main() -> i32 {
        var xs: []string = array(2)
        var i = 2
        xs[i] = "boom"
        return 0
    }
    """ trap "index out of bounds"

    @Test
    fun objArrayNegativeIndexTraps() = this run """
    act main() -> i32 {
        var xs: []string = array(2)
        var i = 0 - 1
        print(xs[i])
        return 0
    }
    """ trap "index out of bounds"

    @Test
    // 盒内对象数组的元素写穿:n[][i],盒是身份,越界同样 trap。
    fun mutBoxObjArrayWriteOutOfBoundsTraps() = this run """
    act main() -> i32 {
        val n = mut(#["a", "b"])
        var i = 2
        n[][i] = "boom"
        return 0
    }
    """ trap "index out of bounds"

    @Test
    // 盒内对象数组的元素读穿:越界同样 trap。
    fun mutBoxObjArrayReadOutOfBoundsTraps() = this run """
    act main() -> i32 {
        val n = mut(#["a", "b"])
        var i = 2
        print(n[][i])
        return 0
    }
    """ trap "index out of bounds"

    @Test
    // 嵌套对象数组:外层是 []T 且元素仍是对象数组,两层下标都受检。
    fun nestedObjArrayOutOfBoundsTraps() = this run """
    act main() -> i32 {
        val n = #[#[1, 2], #[3, 4]]
        var i = 1
        var j = 2
        print(n[i][j])
        return 0
    }
    """ trap "index out of bounds"

    @Test
    // 标量数组的既有检查不回归(对照组)。
    fun scalarArrayStillChecked() = this run """
    act main() -> i32 {
        var xs: []i32 = array(2)
        var i = 5
        print(xs[i])
        return 0
    }
    """ trap "index out of bounds"

    @Test
    // P1:定长数组界内常量下标的检查消除后行为不变(读/写/for-in 全走过消除路径)。
    fun fixedArrayConstIndexStillWorks() = this run """
    act main() -> i32 {
        var a: [3]i32 = #[1, 2, 3]
        a[2] = a[0] + a[1]
        print(a[2])
        var t = 0
        for x in a {
            t = t + x
        }
        print(t)
        val names: [2]string = #["ab", "cd"]
        print(names[1])
        return 0
    }
    """ expect "3\n6\ncd\n"

    @Test
    // P1:界外常量下标不打标,运行期 trap 语义不变。
    fun fixedArrayConstIndexOutOfBoundsStillTraps() = this run """
    act main() -> i32 {
        var a: [3]i32 = #[1, 2, 3]
        print(a[3])
        return 0
    }
    """ trap "index out of bounds"

    @Test
    // P1:for-in 遍历对象数组走消除路径(rt_slot_obj),行为不变。
    fun forInOverObjArrayStillWorks() = this run """
    act main() -> i32 {
        var t = ""
        for s in #["a", "b", "c"] {
            t = t + s
        }
        print(t)
        return 0
    }
    """ expect "abc\n"
}
