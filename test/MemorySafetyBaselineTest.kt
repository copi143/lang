package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 内存安全的行为基线(docs/pointer-safety.md §5 阶段 0):
 * 锁定 mut[T] 盒在别名共享、深层写与 COW 交互下的既有语义——
 * 后续内存证明切片(盒初始化数据流/别名陈述)以这些行为为对照基准。
 */
class MemorySafetyBaselineTest : LumosTest() {

    // 读写与自增:盒是可变单元,m[] 读写同一槽。
    @Test
    fun boxReadAndWrite() = this run """
    act main -> i32 {
        val box = mut(41)
        box[] = box[] + 1
        print(box[])
        return 0
    }
    """ expect "42\n"

    // 别名共享:var 绑定别名同一盒,别名侧写对原别名可见(传递即共享)。
    @Test
    fun aliasSharesTheSameBox() = this run """
    act main -> i32 {
        val a = mut(7)
        var b: mut[i32] = a
        b[] = 100
        print(a[])
        print(b[])
        return 0
    }
    """ expect "100\n100\n"

    // 值域 var 的 COW:对象写产生副本,写后各自独立(值语义别名安全)。
    @Test
    fun cowKeepsValueSemantics() = this run """
    struct P { x: i32 }
    act main -> i32 {
        var p = P#{ x: 1 }
        var q = p
        q.x = 99
        print(p.x)
        print(q.x)
        return 0
    }
    """ expect "1\n99\n"

    // mut(v) 构造是拷贝:构造后与源独立(盒不共享源槽)。
    @Test
    fun boxConstructionCopies() = this run """
    act main -> i32 {
        var src = 5
        val box = mut(src)
        box[] = 6
        print(src)
        print(box[])
        return 0
    }
    """ expect "5\n6\n"

    @Test
    fun testCaseCount() = assertTestCaseCount(5)
}
