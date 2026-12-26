package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 运行时分配器的区大小：按请求量定大小的区（进程的第一次分配，或请求超过上一区的 4 倍）要按
 * TLSF 取整后的块大小留余量。回归：此前这样的区只多留两页，取整后的块装不进为它建的区，
 * 进程的第一次分配超过 1 MiB 即 `rt: oom`（`array(262145)` 起就中招）。
 */
class RtArenaTest : LumosTest() {
    @Test
    fun firstAllocationLargerThanFirstArenaSucceeds() {
        // 262145 * 4 = 1 MiB + 4 字节：刚超过首区；更大的取值覆盖不同的取整粒度
        for (n in listOf(262145, 300000, 500000, 1572865)) {
            val src = """
                act main() -> i32 {
                    var a = array($n)
                    a[$n - 1] = 7
                    a[0] = a[$n - 1] + 1
                    print(a[0])
                    print(len(a))
                    return 0
                }
            """.trimIndent()
            assertEquals("8\n$n\n", runProgram(src), "array($n) 是进程的第一次分配")
        }
    }

    @Test
    fun requestBeyondFourTimesExistingArenasSucceeds() {
        // 先做小分配让首区（1 MiB）建立，再申请超过它 4 倍的量：新区同样按请求量定大小
        val src = """
            act main() -> i32 {
                val small = array(16)
                var big = array(2000000)
                big[1999999] = len(small)
                print(big[1999999])
                return 0
            }
        """.trimIndent()
        assertEquals("16\n", runProgram(src))
    }
}
