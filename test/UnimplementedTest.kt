package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 未实现：核心子集的能力限制类报错（Result 字段布局等）。 */
class UnimplementedTest : LumosTest() {
    // 带附带的类型错误也会一起报告；这里只关心布局限制这条
    @Test
    fun resultFieldLayoutIsRejected() = this run "variant Err {boom}\nstruct Box {r: i32 or Err}\nact main -> i32 { return 0 }" compile "Result 字段布局尚未实现"

    // ----- 下标取出的元素不能再续写(x[i].f = e / x[i][j] = e) -----
    //
    // 与 Map 写下标的"嵌套容器暂不支持"是同一条 v1 边界:下降按绑定槽/字段槽
    // 定址,接收者是下标表达式就落为内部错误(LowerOwnership"字段接收者不是
    // struct"的 IllegalStateException、CoreVerifier"仍带编译期伪整数类型"的
    // InternalCompilerError)——Check 点名并给出改写方式。

    @Test
    fun nestedElementFieldWriteIsRejected() {
        val header = "struct S {\n    v: i32,\n}\n"
        val cases = listOf(
            // 局部数组元素的字段写
            "$header act main() -> i32 {\n    var xs = #[S#{ v: 7 }]\n    xs[0].v = 9\n    print(xs[0].v)\n    return 0\n}",
            // 经 rw 数组形参
            "$header fun bump(rw xs: []S, i: i32) {\n    xs[i].v = xs[i].v + 1\n}\n" +
                "act main() -> i32 {\n    var xs = #[S#{ v: 1 }]\n    bump(xs, 0)\n    print(xs[0].v)\n    return 0\n}",
            // 变量下标
            "$header act main() -> i32 {\n    var xs = #[S#{ v: 1 }]\n    val i = 0\n    xs[i].v = 5\n    print(xs[0].v)\n    return 0\n}",
            // 复合赋值(展开为读-改-写后同一条边界)
            "$header act main() -> i32 {\n    var xs = #[S#{ v: 1 }]\n    xs[0].v += 1\n    print(xs[0].v)\n    return 0\n}",
        )
        for (src in cases) {
            val d = this run src compileDiagnostic "下标取出的元素不能再续写"
            assertEquals(Category.Unimplemented, d.category, src)
            assertTrue(d.message.contains("x[i] = e"), d.message)
        }
    }

    @Test
    fun nestedElementIndexWriteIsRejected() {
        val cases = listOf(
            "act main() -> i32 {\n    var xss = #[#[1, 2]]\n    xss[0][0] = 9\n    print(xss[0][0])\n    return 0\n}",
            "fun bump(rw xss: []([]i32)) {\n    xss[0][0] = 9\n}\n" +
                "act main() -> i32 {\n    var xss = #[#[1, 2]]\n    bump(xss)\n    print(xss[0][0])\n    return 0\n}",
        )
        for (src in cases) {
            this run src compile "下标取出的元素不能再续写"
        }
    }

    @Test
    // 并行赋值的目标位同一条边界。
    fun nestedElementWriteInParallelTargetIsRejected() {
        val result: Result = this run """
            struct S {
                v: i32,
            }
            act main() -> i32 {
                var xs = #[S#{ v: 1 }]
                var y = 0
                (xs[0].v, y) = (5, 6)
                print(y)
                return 0
            }
        """
        assertTrue(result is Result.Compile, result.msg)
        assertTrue(
            result.exception.diagnostics.any { it.message.contains("下标取出的元素不能再续写") },
            result.msg,
        )
    }

    @Test
    // 改写方式:元素绑定到局部变量,改完整体写回——照常编译运行。
    fun nestedElementUpdateViaWholeWriteBack() = this run """
        struct S {
            v: i32,
        }
        fun bump(rw xs: []S, i: i32) {
            var e = xs[i]
            e.v = e.v + 1
            xs[i] = e
        }
        act main() -> i32 {
            var xs = #[S#{ v: 1 }]
            bump(xs, 0)
            print(xs[0].v)
            return 0
        }
    """ expect "2\n"

    @Test
    // 边界只拦"下标之下还有下标":下标在最外层(x[i] = e)、字段链在下标之上
    // (b.xs[0] = e)、struct 字段链(o.inner.n = e)照常。
    fun outermostIndexAndFieldChainWritesStillWork() = this run """
        struct Box {
            xs: []i32,
        }
        struct Outer {
            inner: Box,
        }
        act main() -> i32 {
            var a = #[1, 2]
            a[0] = 7
            print(a[0])
            var b = Box#{ xs: #[1, 2] }
            b.xs[0] = 5
            print(b.xs[0])
            var o = Outer#{ inner: Box#{ xs: #[1] } }
            o.inner.xs[0] = 9
            print(o.inner.xs[0])
            return 0
        }
    """ expect "7\n5\n9\n"
}
