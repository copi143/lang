package lumos

import lumos.entry.Compiler
import lumos.shared.fs.TempDirs
import kotlin.test.Test

/**
 * 括号律:后缀括号从句柄取元素——`x[]` 取全体,`x[y]` 按位选一。
 *
 * place 两行律:出现在赋值位 = 原位写;出现在读位 = 读出值(按三纪元分派:
 * FFI 域边界拷贝 / 身份域盒内容共享 / 值域既有读取)。place 不能保存——
 * 任何接住它的语法都是读即拷贝,引用逃不出单个表达式(无需借用检查)。
 *
 * 与其它语言的 deref 不同:不是 C 的单目 `*`(与 p[i] 共享指针算术语义),
 * 不是 Rust 的 `*p`/Deref(引用可流转、需借用检查)——`[]` 是括号律的
 * "取全体"实例,`[y]` 是"选一";语言没有引用类型。
 */
class PlaceTest : LumosTest() {
    /** C 辅助:静态缓冲区(FFI 内存的真实来源)。 */
    private val helperC = """
        #include <stdint.h>
        int32_t g_buf[4] = {0, 0, 0, 0};
        int32_t* test_buf(void) { return g_buf; }
    """.trimIndent()

    private fun runWithHelper(src: String): String {
        val dir = TempDirs.create("lumos-place-test")
        try {
            val irFile = dir.resolve("out.ll")
            val bin = dir.resolve("out")
            irFile.toFile().writeText(Compiler().emitLlvm(src, "test.lm"))
            val rt = LlvmTestSupport.writeRtSources(dir)
            val helper = dir.resolve("helper.c")
            helper.toFile().writeText(helperC)
            val clang = ProcessBuilder(
                // clang 驱动接受混合输入:编译 .ll/rt.c/helper.c 并链接对象级 .lm 内置运行时。
                listOf("clang", "-std=c11", "-O0", "-Wno-override-module",
                    "-I", dir.toString(), "-o", bin.toString(), irFile.toString(), helper.toString()) + rt.map { it.toString() } +
                    LlvmTestSupport.builtinObjects.map { it.toString() },
            ).redirectErrorStream(true).start()
            val clangOut = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
            val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            check(process.waitFor() == 0) { "run failed:\n$out" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun pinScalarDerefReadWrite() = this run """
        act main() -> i32 {
            var x: i32 = 1
            pin x {
                x[] = 99
                print(x[])
            }
            print(x)
            return 0
        }
    """ expect "99\n99\n"

    @Test
    fun pinScalarIndexZeroIsDeref() = this run """
        act main() -> i32 {
            var x: i32 = 7
            pin x {
                print(x[0])
                x[0] = 8
            }
            print(x)
            return 0
        }
    """ expect "7\n8\n"

    // pin 槽只在块内有效:lambda 捕获是值快照,快照下来的不是槽的当前值。此前块内调用读到
    // 捕获瞬间的陈旧值(`x[] = 7` 之后 lambda 里仍是 42),逃逸出块的闭包被放行,pin 已有的
    // 数组名再被捕获则编译器崩溃。与「禁止返回/传 inout/经非局部退出带出」是同一条规则。
    @Test
    fun lambdaCannotCapturePinnedSlot() {
        val progs = listOf(
            // 块内调用:此前输出 42。
            "fun apply(f: fun() -> i32) -> i32 { return f() }\n" +
                "act main -> i32 { print(pin x = 42 { val g = lambda { x[] } ; x[] = 7 ; apply(g) }) ; return 0 }",
            // 逃逸出 pin 块:此前被放行,输出 42。
            "fun apply(f: fun() -> i32) -> i32 { return f() }\n" +
                "act main -> i32 { var g = lambda { -> 0 } ; pin x = 42 { g = lambda { x[] } } ; print(apply(g)) ; return 0 }",
            // pin 已有的数组名:此前编译器崩溃(CoreToLow: 数组视图必须是定长)。
            "act main -> i32 { val r = #[1, 2] ; print(pin r { val g = lambda { len(r[]) } ; g() }) ; return 0 }",
        )
        for (src in progs) {
            this run src compile "pin 作用域内禁止用 lambda 捕获"
        }
        // 对照:捕获别的名字不受影响;pin 块内仍可创建并调用不涉及 x 的 lambda。
        this run """
            fun apply(f: fun() -> i32) -> i32 { return f() }
            act main() -> i32 {
                val y = 5
                print(pin x = 42 {
                    val g = lambda { y }
                    x[] = 7
                    apply(g) + x[]
                })
                return 0
            }
        """ expect "12\n"
    }

    // 经 pin 解引用的支持范围:标量读写、读出 struct(整体/字段/==)。其余组合此前在 Check 层
    // 被放行,到下降层才出事——写字段/下标(含复合赋值)与读数组崩溃(「字段接收者不是 struct」
    // 「数组视图必须是定长」),整体替换 struct 编译通过但静默不生效。现在点名「未实现」。
    @Test
    fun pinDerefUnsupportedFormsAreDiagnosticsNotCrashes() {
        val structDecl = "struct P { a: i32, b: i32 }\n"
        val rejected = listOf(
            "act main -> i32 { var r = P#{ a: 1, b: 2 } ; pin q = r { q[].a = 5 } ; print(r.a) ; return 0 }" to
                "暂不支持经 pin 解引用写字段或数组元素",
            "act main -> i32 { var r = P#{ a: 1, b: 2 } ; pin q = r { q[].a += 5 } ; print(r.a) ; return 0 }" to
                "暂不支持经 pin 解引用写字段或数组元素",
            "act main -> i32 { var r = P#{ a: 1, b: 2 } ; pin q = r { q[] = P#{ a: 5, b: 6 } } ; print(r.a) ; return 0 }" to
                "暂不支持经 pin 解引用整体替换 P",
            "act main -> i32 { val xs = #[1] ; pin xs { xs[][0] = 5 } ; return 0 }" to
                "暂不支持经 pin 解引用写字段或数组元素",
            "act main -> i32 { val xs = #[1, 2] ; pin xs { print(xs[][1]) } ; return 0 }" to
                "暂不支持经 pin 解引用读取数组",
            "act main -> i32 { val xs = #[1, 2] ; pin xs { print(len(xs[])) } ; return 0 }" to
                "暂不支持经 pin 解引用读取数组",
        )
        for ((src, expected) in rejected) {
            this run (structDecl + src) compile expected
        }
        // 受支持的形态不变:读出 struct(字段/整体/==)与标量整体写。
        this run """
            struct P { a: i32, b: i32 }
            act main() -> i32 {
                var r = P#{ a: 1, b: 2 }
                pin q = r {
                    print(q[].a)
                    val s = q[]
                    print(s.b)
                    print(if q[] == r { 1 } else { 0 })
                }
                var x: i32 = 1
                pin x { x[] = 99 }
                print(x)
                return 0
            }
        """ expect "1\n2\n1\n99\n"
    }

    // pin 作用域遇到「待物化」的伪整数。pin x = e { … } 会把初值物化,但块值没传期望:裸整数
    // 字面量作块值时停在伪整数,落进「该位置的整数值无法物化为」。pin 已有的名字时不看它的类型
    // 是否已物化:`var x = 1; pin x { x[] = 99 }` 读 x[] 报同样的误报,写是 Desugar 内部错误。
    // 现在 pin/with 块的值与普通块同律物化;钉住已有名字前先按值域梯子物化它。
    @Test
    fun pinScopeSettlesPendingIntegers() {
        this run """
        act main() -> i32 {
            val v = pin x = 42 { 0 }
            val w = pin x = 42 { x[] + 1 }
            val u = run { 0 }
            print(v)
            print(w)
            print(u)
            return 0
        }
        """ expect "0\n43\n0\n"
        this run """
        act main() -> i32 {
            var x = 1
            pin x { x[] = 99 }
            print(x)
            val y = 42
            pin y { print(y[]) }
            var z = 3000000000
            pin z { print(z[]) }
            var n = 3
            val acc = pin n {
                var i = 0
                var t = 0
                while i < n[] { t = t + i ; i = i + 1 }
                t
            }
            print(acc)
            return 0
        }
        """ expect "99\n42\n3000000000\n3\n"
    }

    @Test
    fun singleElemIndexBeyondZeroRejected() = this run """
        act main() -> i32 {
            var x: i32 = 1
            pin x {
                print(x[1])
            }
            return 0
        }
    """ compile "单元素指针"

    @Test
    fun arrayViewSelectAllAndByIndex() {
        val out = runWithHelper(
            """
            @rawmem ffi fun test_buf() -> *i32
            @rawmem act main() -> i32 {
                val q: &[i32, 4] = test_buf() bitcast &[i32, 4]
                q[0] = 10
                q[1] = 20
                q[2] = q[0] + q[1]
                print(q[2])
                val whole: [i32, 4] = q[]
                print(len(whole))
                q[] = #[7, 8, 9, 10]
                print(q[3])
                q[3] += 5
                print(q[3])
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("30\n4\n10\n15\n", out)
    }

    @Test
    fun arrayViewConstOutOfBoundsRejected() = this run """
        @rawmem ffi fun test_buf() -> *i32
        @rawmem act main() -> i32 {
            val q: &[i32, 4] = test_buf() bitcast &[i32, 4]
            print(q[4])
            return 0
        }
    """ compile "越界"

    @Test
    fun arrayViewRuntimeOutOfBoundsTraps() {
        val dir = TempDirs.create("lumos-place-trap")
        try {
            val irFile = dir.resolve("out.ll")
            val bin = dir.resolve("out")
            irFile.toFile().writeText(
                Compiler().emitLlvm(
                    """
                    @rawmem ffi fun test_buf() -> *i32
                    @rawmem act main() -> i32 {
                        val q: &[i32, 4] = test_buf() bitcast &[i32, 4]
                        val i: i32 = 7
                        print(q[i])
                        return 0
                    }
                    """.trimIndent(),
                    "test.lm",
                ),
            )
            val rt = LlvmTestSupport.writeRtSources(dir)
            val helper = dir.resolve("helper.c")
            helper.toFile().writeText(helperC)
            val clang = ProcessBuilder(
                // clang 驱动接受混合输入:编译 .ll/rt.c/helper.c 并链接对象级 .lm 内置运行时。
                listOf("clang", "-std=c11", "-O0", "-Wno-override-module",
                    "-I", dir.toString(), "-o", bin.toString(), irFile.toString(), helper.toString()) + rt.map { it.toString() } +
                    LlvmTestSupport.builtinObjects.map { it.toString() },
            ).redirectErrorStream(true).start()
            check(clang.waitFor() == 0) { clang.inputStream.readBytes().decodeToString() }
            val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            check(process.waitFor() != 0) { "应非零退出" }
            kotlin.test.assertTrue(out.contains("rt: index out of bounds"), out)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun boxArrayByIndexAliasVisible() = this run """
        act main() -> i32 {
            val box = mut(#[1, 2, 3])
            val alias = box
            box[1] = 99
            print(alias[1])
            print(box[2])
            box[2] += 5
            print(alias[2])
            return 0
        }
    """ expect "99\n3\n8\n"

    @Test
    fun valueDerefRejected() = this run """
        act main() -> i32 {
            val a = #[1, 2]
            print(a[])
            return 0
        }
    """ compile "值本身就是全体"

    @Test
    fun funCannotWritePointerTarget() = this run """
        @rawmem ffi fun test_buf() -> *i32
        fun pure(q: &[i32, 4]) -> i32 {
            q[0] = 9
            return 0
        }
        @rawmem act main() -> i32 { return 0 }
    """ compile "fun 不能写指针目标"

    @Test
    fun singleSlotBoxIndexRejected() = this run """
        act main() -> i32 {
            val box = mut(3)
            print(box[0])
            return 0
        }
    """ compile "单槽句柄"

    @Test
    fun addrCannotDerefDirectly() = this run """
        @rawmem act main() -> i32 {
            val a: *i32 = 0'i64 bitcast *i32
            val x: i32 = a[]
            return x
        }
    """ compile "*T 不能直接解引用"
}
