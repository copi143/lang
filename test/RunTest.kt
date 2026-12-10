package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * run 内建(立即求值块通道,统一模型的内联块形态):
 * - run { -> ... } 体按普通块检查/下降(不建 lambda 帧)
 * - var 直接读写外层槽(引用捕获);return/break/continue/leave 透明穿透
 * - 块值 = 尾表达式;空块 Unit;语句位合法(豁免未使用 lint)
 * - 参数/标签/注解点名拒绝;箭头维持强制(D 阶段后 run { } 无箭头可用)
 */
class RunTest : LumosTest() {
    @Test
    // var 引用捕获(run 的核心语义:块读写外层 var 直效)与多块语句值。
    fun varCaptureByReference() = this run """
        act main -> i32 {
            var i = 0
            run { -> i = 42 }
            print(i)
            val x = run { ->
                val a = 1
                a + 2
            }
            print(x)
            return 0
        }
    """ expect "42\n3\n"

    @Test
    // 期望类型传播进块尾(伪整型按期望物化)。
    fun expectedTypePropagation() = this run """
        act main -> i32 {
            val y: i64 = run { -> 5 }
            print(y)
            return 0
        }
    """ expect "5\n"

    @Test
    // return 透明穿透:run 块里的 return 返回外层函数。
    fun returnTransparent() = this run """
        fun f(n: i32) -> i32 {
            run { -> if n > 0 { return 7 } }
            return n
        }
        act main -> i32 {
            print(f(3))
            print(f(0))
            return 0
        }
    """ expect "7\n0\n"

    @Test
    // break/continue 透明穿透:run 块里的 break 打外层循环。
    fun breakTransparent() = this run """
        act main -> i32 {
            var j = 0
            while j < 5 {
                run { -> if j == 2 { break } }
                j = j + 1
            }
            print(j)
            return 0
        }
    """ expect "2\n"

    @Test
    // 空块 Unit;语句位 run 合法当且仅当值未被丢弃(var 写入收尾/空块)。
    fun emptyRunAndStatementPosition() = this run """
        act main -> i32 {
            var i = 0
            run { -> }
            run { -> i = 1 }
            print(i)
            return 0
        }
    """ expect "1\n"

    @Test
    // 语句位 run 的值被丢弃是冗余(没有免检通行证):点名绑定或删除。
    fun discardedRunValueRejected() {
        val d = this run "act main -> i32 { run { -> 5 }; return 0 }" compileDiagnostic "值被丢弃"
        assertEquals(Category.Effect, d.category)
    }

    @Test
    // leave 透明穿透(v1 语义):run 块里的 leave 打外层 lambda,产出其返回值。
    fun leavePassthroughToOuterLambda() = this run """
        act main -> i32 {
            val f = lambda { ->
                run { -> leave 9 }
                0
            }
            print(f())
            return 0
        }
    """ expect "9\n"

    @Test
    // 以跳转收尾的 run 块是发散的(没有值可丢弃):语句位的"run 块的值被丢弃"不适用——
    // leave 的节点类型是 VoidNever 后,这类块的类型从 Unit 变为发散,丢弃检查须同列豁免。
    // 函数体与 lambda 体各一处(lambda 体里的 run 块不在尾值位)。
    fun runBlockEndingWithJumpIsNotADiscardedValue() = this run """
        act g() -> i32 {
            run { -> return 4 }
            print(1)
            return 0
        }
        act main -> i32 {
            val f = lambda { ->
                run { -> leave 9 }
                0
            }
            print(f())
            print(g())
            return 0
        }
    """ expect "9\n4\n"

    @Test
    // 块作用域:内层绑定遮蔽外层,出块恢复。
    fun blockScopeShadowing() = this run """
        act main -> i32 {
            val a = 1
            val b = run { ->
                val a = 2
                a
            }
            print(a)
            print(b)
            return 0
        }
    """ expect "1\n2\n"

    @Test
    fun paramsRejected() {
        val d = this run "act main -> i32 { val x = run { *n: i32 -> n }; return 0 }" compileDiagnostic "不接受参数"
        assertEquals(Category.Syntax, d.category)
    }

    @Test
    fun nonLambdaArgRejected() {
        val d = this run "act main -> i32 { val x = run(5); return 0 }" compileDiagnostic "必须是尾随 lambda"
        assertEquals(Category.Type, d.category)
    }

    @Test
    // run 块作返回值、块内 if 的一臂发散(return):块值永不出现,其后的下降处在发散
    // 吞没态——辅助函数(retainResult 的 tag 分支)新建的块没有存活前驱,不能借 position
    // 退出吞没态(此前前半段指令已丢弃、后半段却落进不可达块,引用从未定义的临时:
    // LowCheck"使用了未定义的 temp")。
    fun runBlockAsReturnValueWithDivergingArm() = this run """
        variant Err { bad(string) }
        fun f(n: i32) -> Result[i32, Err] {
            return run {
                if true {
                    return Result.err(Err.bad("x"))
                } else {
                    Result.ok(n)
                }
            }
        }
        fun show(r: Result[i32, Err]) -> i32 {
            return match r {
                Result.ok(x) => x
                Result.err(e) => -1
            }
        }
        act main -> i32 {
            print(show(f(1)))
            return 0
        }
    """ expect "-1\n"

    @Test
    // 块值取自末尾的值位 if:这一句须按表达式下降(LowerIf 用临时接各臂的值)。此前按
    // 语句位下降成没有值语义的分支语句,各臂的值无人接——`run { if c { a } else { b } }`
    // 一律得到零值;返回类型是 Result 时更早地在下降层报内部错误。
    fun trailingIfProvidesTheRunBlockValue() = this run """
        variant Err { bad(string) }
        fun sign(n: i32) -> i32 {
            return run {
                val base = 100
                if n > 0 {
                    n
                } else {
                    base
                }
            }
        }
        fun grade(n: i32) -> Result[i32, Err] {
            return run {
                if n < 0 {
                    return Result.err(Err.bad("neg"))
                } else {
                    Result.ok(n)
                }
            }
        }
        fun show(r: Result[i32, Err]) -> i32 {
            return match r {
                Result.ok(x) => x
                Result.err(e) => -1
            }
        }
        act main -> i32 {
            val a = run {
                if 3 > 5 { 1 } else { 2 }
            }
            print(sign(5))
            print(sign(-5))
            print(a)
            print(show(grade(5)))
            print(show(grade(-5)))
            return 0
        }
    """ expect "5\n100\n2\n5\n-1\n"

    @Test
    fun testCaseCountGuard() {
        // 用例数核对(见 LumosTest.assertTestCaseCount):新增测试必须同步 +1。
        assertTestCaseCount(14)
    }
}
