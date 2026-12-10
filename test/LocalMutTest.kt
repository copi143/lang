package lumos

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 不逃逸 mut:fun/def 内创建的局部 mut[T] 盒可读/写(写入对外不可见,纯度保持);
 * 逃逸通道(return/传参/lambda 捕获)由类型层拦截——盒的声明类型恒 non-local,
 * local 盒在逃逸通道上类型不匹配,点名"局部 mut 盒不可逃逸"。
 */
class LocalMutTest : LumosTest() {
    // ---- 合法面:fun 内的局部盒读写 ----

    @Test
    fun localBoxReadWriteInFun() = this run """
    fun counter() -> i32 {
        val n = mut(1)
        n[] += 1
        n[] = n[] + 10
        return n[]
    }
    act main() -> i32 { print(counter()) ; return 0 }
    """ expect "12\n"

    @Test
    // 别名共享:同一函数内的两个绑定是同一身份(写穿互见)——盒的内部语义不变。
    fun localBoxAliasSharesIdentity() = this run """
    fun run() -> i32 {
        val a = mut(5)
        val b = a
        b[] = 7
        return a[]
    }
    act main() -> i32 { print(run()) ; return 0 }
    """ expect "7\n"

    @Test
    // 循环累加器:不逃逸 mut 的典型场景(替代闭包捕获可变状态)。
    fun localBoxAccumulatorLoop() = this run """
    fun sum(n: i32) -> i32 {
        val acc = mut(0)
        var i = 0
        while i < n {
            acc[] += i
            i = i + 1
        }
        return acc[]
    }
    act main() -> i32 { print(sum(5)) ; return 0 }
    """ expect "10\n"

    // ---- 非法面:逃逸通道逐一拦截 ----

    @Test
    fun escapingViaReturnIsRejected() = this compile """
    fun leak() -> mut[i32] {
        val n = mut(1)
        return n
    }
    act main() -> i32 { return 0 }
    """ compile "局部 mut 盒不可逃逸"

    @Test
    fun escapingViaCallArgumentIsRejected() = this compile """
    act take(n: mut[i32]) -> i32 { return n[] }
    fun leak(n: mut[i32]) -> i32 {
        val m = mut(7)
        return take(m)
    }
    act main() -> i32 { return 0 }
    """ compile "局部 mut 盒不可逃逸"

    @Test
    fun escapingViaLambdaCaptureIsRejected() = this compile """
    fun cap() -> i32 {
        val n = mut(1)
        val f = lambda { -> n[] }
        return f()
    }
    act main() -> i32 { return 0 }
    """ compile "lambda 不能捕获局部 mut 盒"

    @Test
    // 盒存 identity struct 字段:声明期字段域限制先拦(Mut 不在字段类型集),
    // 读出盒值返回仍触发逃逸门(返回通道;局部衍生的盒带 local 标记)——
    // 断言语义锁逃逸消息本身(曾用 compile "" 空断言:字段域消息即满足,
    // 逃逸门被删也照绿)。字段存储通道由声明期拒绝覆盖,逃逸门在此不可达。
    fun escapingIntoContainerIsRejected() = this compile """
    identity struct Holder { m: mut[i32] }
    fun stash() -> i32 {
        val h = Holder#{ m: mut(0) }
        return h.m[]
    }
    act main() -> i32 { return 0 }
    """ compile "局部 mut 盒不可逃逸"

    // ---- act 兼容:现有共享语义不变 ----

    @Test
    // act 创建的盒是共享语义(non-local):返回、传参、写入照常。
    fun actBoxSemanticsUnchanged() = this run """
    act make() -> mut[i32] {
        val n = mut(41)
        n[] += 1
        return n
    }
    act main() -> i32 {
        val box = make()
        print(box[])
        box[] = 99
        print(box[])
        return 0
    }
    """ expect "42\n99\n"

    @Test
    // def 域:mut 盒是运行时堆对象,编译期无堆——构造位直接点名。
    fun defMutIsRejected() = this compile """
    def d() -> i32 {
        val n = mut(1)
        return n[]
    }
    act main() -> i32 { return 0 }
    """ compile "def 求值暂不支持 mut 盒"

    @Test
    // act 写共享盒:fun 调不了 act,转交链封死;act 域内的写入照常。
    fun actWritesSharedBox() = this run """
    act bump(n: mut[i32]) -> i32 {
        n[] += 5
        return n[]
    }
    act main() -> i32 {
        val box = mut(10)
        print(bump(box))
        print(box[])
        return 0
    }
    """ expect "15\n15\n"

    @Test
    // 臂结果直接写盒构造(没有前导语句):构造是惰性位置的复合表达式,ANF 把它包进惰性块——
    // 此前原样透传,验证器即拒(core-anf-atomic"match 臂结果 仍是复合表达式 CoreMutNewExpr")。
    fun boxConstructorAsMatchArm() = this run """
    act main() -> i32 {
        val k = '0
        val n: mut[i32] = match k {
            '0 => mut(1)
            _ => mut(2)
        }
        n[] += 10
        print(n[])
        return 0
    }
    """ expect "11\n"
}
