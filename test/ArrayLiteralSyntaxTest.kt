package lumos

import kotlin.test.Test

/** 数组字面量的完整类型前缀与尾逗号。 */
class ArrayLiteralSyntaxTest : LumosTest() {
    @Test
    fun fullTypePrefixes() = this run """
    struct Box[T] { item: T }
    act main -> i32 {
        val empty = Box[i32]#[]
        print(len(empty))
        val one = Box[i32]#[Box[i32]#{ item: 7 },]
        print(one[0].item)
        val nested = [i32, 2]#[#[1, 2], #[3, 4]]
        print(nested[1][0]); print(len(nested)); print(len(nested[0]))
        val slice = [i32]#[#[5], #[6]]
        print(slice[1][0])
        val fs = fun(i32) -> i32#[lambda { *x: i32 -> x + 1 },]
        print(fs[0](4))
        return 0
    }
    """ expect "0\n7\n3\n2\n2\n6\n5\n"

    @Test
    fun trailingCommaWithAndWithoutTypeAnnotation() = this run """
    act main -> i32 {
        val a = i32#[1, 2,]
        val b = #[3, 4,]
        print(len(a)); print(a[1] + b[0])
        return 0
    }
    """ expect "2\n5\n"
}
