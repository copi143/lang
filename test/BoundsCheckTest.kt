package lumos

import kotlin.test.Test

/**
 * 边界检查基线(P0):越界即 `rt: index out of bounds` trap,不靠未定义行为。
 *
 * 标量数组经 rt_array_slot 一直有检查;本文件锁定对象元素数组([string] 等)
 * 的动态下标读/写——它们此前走 rt_slot_obj/rt_set_slot_obj,缺按数组长度的
 * 边界检查(越界即堆外读写),P0 起切换到 rt_obj_array_get/rt_obj_array_set。
 */
class BoundsCheckTest : LumosTest() {

    // 基线:合法变量下标的读/写/for-in 不受新检查影响。
    @Test
    fun objArrayVariableIndexWorks() = this run """
    act main() -> i32 {
        var xs: [string] = array(3)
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
    fun objArrayReadOutOfBoundsTraps() = this runProc """
    act main() -> i32 {
        var xs: [string] = array(2)
        var i = 2
        print(xs[i])
        return 0
    }
    """ trap "index out of bounds"

    @Test
    fun objArrayWriteOutOfBoundsTraps() = this runProc """
    act main() -> i32 {
        var xs: [string] = array(2)
        var i = 2
        xs[i] = "boom"
        return 0
    }
    """ trap "index out of bounds"

    @Test
    fun objArrayNegativeIndexTraps() = this runProc """
    act main() -> i32 {
        var xs: [string] = array(2)
        var i = 0 - 1
        print(xs[i])
        return 0
    }
    """ trap "index out of bounds"

    // 盒内对象数组的元素写穿:n[][i],盒是身份,越界同样 trap。
    @Test
    fun mutBoxObjArrayWriteOutOfBoundsTraps() = this runProc """
    act main() -> i32 {
        val n = mut(#["a", "b"])
        var i = 2
        n[][i] = "boom"
        return 0
    }
    """ trap "index out of bounds"

    // 盒内对象数组的元素读穿:越界同样 trap。
    @Test
    fun mutBoxObjArrayReadOutOfBoundsTraps() = this runProc """
    act main() -> i32 {
        val n = mut(#["a", "b"])
        var i = 2
        print(n[][i])
        return 0
    }
    """ trap "index out of bounds"

    // 嵌套对象数组:外层是 [T] 且元素仍是对象数组,两层下标都受检。
    @Test
    fun nestedObjArrayOutOfBoundsTraps() = this runProc """
    act main() -> i32 {
        val n = #[#[1, 2], #[3, 4]]
        var i = 1
        var j = 2
        print(n[i][j])
        return 0
    }
    """ trap "index out of bounds"

    // 标量数组的既有检查不回归(对照组)。
    @Test
    fun scalarArrayStillChecked() = this runProc """
    act main() -> i32 {
        var xs: [i32] = array(2)
        var i = 5
        print(xs[i])
        return 0
    }
    """ trap "index out of bounds"

    // P1:定长数组界内常量下标的检查消除后行为不变(读/写/for-in 全走过消除路径)。
    @Test
    fun fixedArrayConstIndexStillWorks() = this runProc """
    act main() -> i32 {
        var a: [i32, 3] = #[1, 2, 3]
        a[2] = a[0] + a[1]
        print(a[2])
        var t = 0
        for x in a {
            t = t + x
        }
        print(t)
        val names: [string, 2] = #["ab", "cd"]
        print(names[1])
        return 0
    }
    """ expect "3\n6\ncd\n"

    // P1:界外常量下标不打标,运行期 trap 语义不变。
    @Test
    fun fixedArrayConstIndexOutOfBoundsStillTraps() = this runProc """
    act main() -> i32 {
        var a: [i32, 3] = #[1, 2, 3]
        print(a[3])
        return 0
    }
    """ trap "index out of bounds"

    // P1:for-in 遍历对象数组走消除路径(rt_slot_obj),行为不变。
    @Test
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

    // P2:手写 while i < len(xs) 与 for i in 0..len(xs) 的归纳证明,行为不变。
    @Test
    fun inductionLoopsStillWork() = this run """
    act main() -> i32 {
        val xs = #[10, 20, 30, 40]
        var t = 0
        var i = 0
        while i < len(xs) {
            t = t + xs[i]
            i = i + 1
        }
        print(t)
        var u = 0
        for j in 0..len(xs) {
            u = u + xs[j]
        }
        print(u)
        var ss: [string] = #["a", "bb", "ccc"]
        var n = 0
        var k = 0
        while k < len(ss) {
            n = n + len(ss[k])
            k = k + 1
        }
        print(n)
        return 0
    }
    """ expect "100\n100\n6\n"

    // P2:归纳循环内写路径(COW)行为不变。
    @Test
    fun inductionWriteStillWorks() = this run """
    act main() -> i32 {
        var xs = #[0, 0, 0]
        var i = 0
        while i < len(xs) {
            xs[i] = i + 1
            i = i + 1
        }
        print(xs[0] + xs[1] + xs[2])
        return 0
    }
    """ expect "6\n"

    // P2:步长泛化(i = i + k,k ≥ 0 字面量)后归纳证明与打标行为不变:
    // 步长 2 遍历免边界检查,访问值与预期一致(10 + 30)。
    @Test
    fun inductionStrideStillWorks() = this run """
    act main() -> i32 {
        val xs = #[10, 20, 30, 40]
        var t = 0
        var i = 0
        while i < len(xs) {
            t = t + xs[i]
            i = i + 2
        }
        print(t)
        return 0
    }
    """ expect "40\n"

    // P2:val 命名步长(值域可证 ≥ 0 且循环域内未重绑):打标与行为不变(10 + 30)。
    @Test
    fun inductionValStrideStillWorks() = this run """
    act main() -> i32 {
        val xs = #[10, 20, 30, 40]
        val k = 2
        var t = 0
        var i = 0
        while i < len(xs) {
            t = t + xs[i]
            i = i + k
        }
        print(t)
        return 0
    }
    """ expect "40\n"

    // P2:归纳证明不影响越界语义——循环外越界访问仍 trap。
    @Test
    fun outOfBoundsAfterInductionStillTraps() = this runProc """
    act main() -> i32 {
        val xs = #[1, 2, 3]
        var i = 0
        while i < len(xs) {
            i = i + 1
        }
        print(xs[i])
        return 0
    }
    """ trap "index out of bounds"
}
