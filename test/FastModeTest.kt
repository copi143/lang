package lumos

import lumos.entry.Compiler
import lumos.entry.CompilerMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 代码生成档收缩(docs/pipeline.md §4 快速模式,--mode fast):Desugar 输入
 * = 外部可达闭包(根沿依赖边);检查档两模式同面——体检查全量,诊断不受
 * 影响。死代码停在体检查,机器码不发射;动态分派面(契约实现/泛型模板)
 * 保守全保留。
 */
class FastModeTest : LumosTest() {

    private fun ir(src: String, mode: CompilerMode): String =
        Compiler(mode = mode).emitLlvm(src.trimIndent())

    @Test
    fun fastDropsDeadChain() {
        val src = """
            def dead_def() -> i32 = 999
            fun dead_caller() -> i32 { return dead_def() }
            fun dead_fn() -> i32 { return 1 }
            fun live_helper(n: i32) -> i32 { return n * 2 }
            act main -> i32 {
                print(live_helper(21))
                return 0
            }
        """
        val fast = ir(src, CompilerMode.Fast)
        val full = ir(src, CompilerMode.Full)
        assertTrue(full.contains("fn_dead_caller"), "full(两档根全开)应发射死链")
        assertFalse(fast.contains("fn_dead_caller"), "fast 不应发射死链(调用边闭包外)")
        assertFalse(fast.contains("fn_dead_fn"))
        assertTrue(fast.contains("fn_live_helper"), "可达代码保留")
    }

    @Test
    fun fastKeepsRoots() {
        // 根面:入口 main、ffi(外部符号面)、@section 保留段、取地址面
        // (链接期常量 FP 引用 &ext_cb,目标经常量链可达)。
        val src = """
            @section(".keep") ffi val SectionKeep: u32 = h'7
            @normal ffi fun ext_cb() -> i32
            val FP = &ext_cb
            act main -> i32 { print(1); return 0 }
        """
        val fast = ir(src, CompilerMode.Fast)
        assertTrue(fast.contains("declare i32 @ext_cb()"), "ffi 面(取地址目标)保留")
        assertTrue(fast.contains(".keep"), "@section 保留段保留")
    }

    @Test
    fun fastKeepsConstantChain() {
        // 常量引用边:main 引用 K → K 的初值引用 def → def 经边可达;
        // def 在 CoreEval 后内联为字面量,两模式产物行为一致。
        val src = """
            def triple(n: i32) -> i32 = n * 3
            val K: i32 = triple(14)
            fun dead_fn() -> i32 { return 1 }
            act main -> i32 { print(K); return 0 }
        """
        val fast = ir(src, CompilerMode.Fast)
        assertTrue(fast.contains("i32 42"), "常量链(def 求值)落地")
        assertFalse(fast.contains("fn_dead_fn"), "死函数不发射")
    }

    @Test
    fun fastKeepsDynamicDispatch() {
        // 保守面:泛型模板与契约实现全保留(动态分派在单态化时才定形,
        // 误裁即产物缺符号)——fast 与 full 产物行为一致。
        val src = """
            fun id[T](x: T) -> T = x
            struct Vec2 {
                x: i32,
                y: i32,
            }
            contract Show {
                show(a: Self) -> string
            }
            fun Show.show(a: Vec2) -> string = "v"
            fun announce[T: Show](v: T) -> string = v.show()
            act main -> i32 {
                print(id(5))
                print(announce(Vec2#{x: 1, y: 2}))
                return 0
            }
        """
        val fast = LlvmTestSupport.runWithExitCode(src, lumos.shared.target.Target.host(), mode = CompilerMode.Fast)
        val full = LlvmTestSupport.runWithExitCode(src, lumos.shared.target.Target.host(), mode = CompilerMode.Full)
        assertEquals(full, fast, "动态分派面在 fast 下产物行为一致")
    }

    @Test
    fun fastKeepsNonLocalLoopJumpBehavior() {
        // 跨 lambda 的 break/continue 经循环控制帧接力:两模式产物行为一致。
        val src = """
            act dead() -> i32 { return 7 }
            act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
            act main -> i32 {
                var i = 0
                while i < 3 {
                    i = i + 1
                    val ii = i
                    each(#[1, 0]) { *x ->
                        if x == 0 { continue }
                        print(ii * 10 + x)
                    }
                }
                outer@while true {
                    each(#[5, 0]) { *x ->
                        if x == 0 { break@outer }
                        print(x)
                    }
                }
                return 0
            }
        """
        val fast = LlvmTestSupport.runWithExitCode(src, lumos.shared.target.Target.host(), mode = CompilerMode.Fast)
        val full = LlvmTestSupport.runWithExitCode(src, lumos.shared.target.Target.host(), mode = CompilerMode.Full)
        assertEquals(full, fast, "跨 lambda 循环跳转在 fast 下产物行为一致")
        assertEquals("11\n21\n31\n5\n" to 0, fast)
    }
}
