package lumos

import kotlin.test.Test

/** 定长数组 [n]T:编译期定长不变量 + 托管数组表示(与 []T 同构,COW 值语义)。 */
class FixedArrayTest : LumosTest() {
    @Test
    fun declarationIndexingAndLenFolding() = this run """
    act main -> i32 {
        var a: [3]i32 = #[1, 2, 3]
        print(len(a))
        print(a[0] + a[2])
        a[1] = 20
        print(a[1])
        return 0
    }
    """ expect "3\n4\n20\n"

    @Test
    fun forInAndNested() = this run """
    act main -> i32 {
        val a: [3]i32 = #[1, 2, 3]
        var s = 0
        for v in a { s = s + v }
        print(s)
        val m: [2][2]i32 = #[#[1, 2], #[3, 4]]
        print(m[1][0])
        return 0
    }
    """ expect "6\n3\n"

    @Test
    fun equalityWithDynamicLiteralComparesContent() = this run """
    act main -> i32 {
        val a: [3]i32 = #[1, 2, 3]
        if a == #[1, 2, 3] { print(1) } else { print(0) }
        if a == #[1, 2] { print(2) } else { print(3) }
        return 0
    }
    """ expect "1\n3\n"

    @Test
    fun countMismatchIsNamed() {
        this run "act main -> i32 { val a: [3]i32 = #[1, 2] ; return 0 }" compile "定长数组期望 3 个元素,字面量提供了 2 个"
        this run "act main -> i32 { val a: [2]i32 = #[1, 2, 3] ; return 0 }" compile "定长数组期望 2 个元素,字面量提供了 3 个"
    }

    @Test
    fun namedSizeAndNonPositive() {
        // def/顶层 val 整数常量作静态界:与字面量同通道(编译期常量折叠)。
        this run "val N: i32 = 3\nact main -> i32 { val a: [N]i32 = #[1, 2, 3] ; print(a[2]) ; return 0 }" expect "3\n"
        this run "act main -> i32 { val a: [0]i32 = #[] ; return 0 }" compile "定长数组的尺寸必须为正"
        this run "act main -> i32 { val a: [1 - 1]i32 = #[] ; return 0 }" compile "定长数组的尺寸必须为正"
        this run "act main -> i32 { val a: [\"x\"]i32 = #[] ; return 0 }" compile "定长数组的尺寸必须是整数"
        // 非常量绑定不是编译期界(托管位没有动态界;动态界只在 bitcast/ffi 语境)。
        this run "act main -> i32 { val n: i32 = 3 ; val a: [n]i32 = #[1, 2, 3] ; return 0 }" compile "动态界只在 bitcast 构造位与 ffi 签名可用"
        this run "act main -> i32 { val n: i32 = 3 ; val a: [n + 1]i32 = #[1, 2, 3] ; return 0 }" compile "非编译期常量"
    }

    @Test
    fun constantExpressionSizes() = this run """
    val N: i32 = 2
    def twice(n: i32) -> i32 { return n * 2 }
    act main -> i32 {
        val a: [N + 1]i32 = #[1, 2, 3]
        val b: [twice(N)]i32 = #[4, 5, 6, 7]
        val c: [(1 + 1) * 2]i32 = #[8, 9, 10, 11]
        print(len(a)); print(len(b)); print(len(c))
        print(a[2] + b[3] + c[0])
        return 0
    }
    """ expect "3\n4\n4\n18\n"

    @Test
    fun pushRejectedSliceConcatProduceDynamic() {
        this run "act main -> i32 { var a: [3]i32 = #[1, 2, 3] ; val b = push(a, 4) ; return 0 }" compile "定长数组(长度 3)不支持 push"
        this run """
        act main -> i32 {
            val a: [3]i32 = #[1, 2, 3]
            val mid = slice(a, 1, 2)
            print(len(mid)); print(mid[0])
            val joined = concat(a, a)
            print(len(joined))
            return 0
        }
        """ expect "2\n2\n6\n"
    }

    @Test
    fun objectElementFixedArrays() = this run """
    act main -> i32 {
        val names: [2]string = #["ab", "cd"]
        print(len(names[1]))
        return 0
    }
    """ expect "2\n"

    @Test
    fun genericsComposeWithFixedArrays() = this run """
    fun sum3[T](a: [3]T) -> i32 { return 0 }
    fun first[T](a: [3]T, d: T) -> T { return if len(a) > 0 { a[0] } else { d } }
    act main -> i32 {
        val a: [3]i32 = #[7, 8, 9]
        print(first(a, -1))
        return 0
    }
    """ expect "7\n"

    @Test
    fun defDomainComposes() = this run """
    val Nums: [3]i32 = #[10, 20, 30]
    def total() -> i32 {
        var s = 0
        for x in Nums { s = s + x }
        return s
    }
    act main -> i32 { print(total()) ; return 0 }
    """ expect "60\n"
}
