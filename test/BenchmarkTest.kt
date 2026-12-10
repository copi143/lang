package lumos

import lumos.entry.Compiler
import lumos.shared.fs.TempDirs
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 优化收益基准（F4 代价模型的数据地基）。
 *
 * 每个基准一对变体，只差一个优化开关（系统属性）或注解；二进制经
 * `compileToBinary(optLevel = 2)` 发射（用户 IR 过 LLVM opt——SROA/折叠
 * 是栈化与常量版本化的收益机制，rt.o 同级优化），JVM 侧对进程整体计时
 * （启动 ~1ms，热点循环压过）。
 *
 * 设计纪律：
 * - 热点循环用 LCG 链（乘加无闭式）+ 数组内存访问，防 LLVM 把纯计算
 *   循环折叠成闭式（const-version 首版被 -O2 折成 0ms 的教训）；
 * - 被测成本的占比要放大（高频创建/高频分配——lambda 首版创建只占
 *   0.1% 迭代，两态测平）；
 * - flat 场景用**栈化名实参**（装箱点变分派点的设计场景；构造即传参
 *   的实参本就是堆对象，无装箱可省）。
 *
 * 断言只锁行为等价（变体输出一致）；性能数据仅打印（CI 机器抖动不可
 * 作为断言依据），供人工对比与 F4 的静态代价估计校准。
 */
class BenchmarkTest : LumosTest() {

    /** 单变体计时:编译(opt2)→ warmup → timed 轮次,返回中位毫秒(3 位小数)。 */
    private fun benchVariant(
        label: String,
        src: String,
        property: Pair<String, String>? = null,
        warmup: Int = 3,
        rounds: Int = 9,
    ): Pair<String, Double> {
        val dir = TempDirs.create("bench-")
        try {
            property?.let { System.setProperty(it.first, it.second) }
            val bin: Path = try {
                val srcFile = dir.resolve("src.lm")
                srcFile.toFile().writeText(src)
                Compiler(optLevel = 2).compileToBinary(srcFile, dir.resolve("out"))
                dir.resolve("out")
            } finally {
                property?.let { System.clearProperty(it.first) }
            }
            fun runOnce(): Pair<String, Double> {
                val start = System.nanoTime()
                val proc = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
                val out = proc.inputStream.readBytes().decodeToString()
                val code = proc.waitFor()
                check(code == 0) { "[$label] 程序失败 (exit $code):\n$out" }
                return out to (System.nanoTime() - start) / 1e6
            }
            val expected = runOnce().first
            repeat(warmup) { runOnce() }
            val times = mutableListOf<Double>()
            repeat(rounds) { times += runOnce().second }
            return expected to times.sorted()[times.size / 2]
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** 一对变体的基准:行为等价断言 + 收益打印。 */
    private fun benchPair(label: String, src: String, property: String) {
        val (outOff, msOff) = benchVariant("$label/off", src, property to "false")
        val (outOn, msOn) = benchVariant("$label/on", src, property to "true")
        assertEquals(outOff, outOn, "$label: 开关两态的行为必须一致")
        val speedup = if (msOn > 0) msOff / msOn else Double.NaN
        println("[bench] $label: off=%.3fms on=%.3fms speedup=%.2fx".format(msOff, msOn, speedup))
    }

    /** 注解对(region 标注 vs 无标注)的基准:文本同构,只差注解。 */
    private fun benchPairAnnotated(label: String, plain: String, annotated: String) {
        val (outPlain, msPlain) = benchVariant("$label/plain", plain)
        val (outRegion, msRegion) = benchVariant("$label/region", annotated)
        assertEquals(outPlain, outRegion, "$label: 标注与无标注的行为必须一致")
        val speedup = if (msRegion > 0) msPlain / msRegion else Double.NaN
        println("[bench] $label: plain=%.3fms region=%.3fms speedup=%.2fx".format(msPlain, msRegion, speedup))
    }

    /** B1 栈化:struct 构造-读-丢弃循环(堆 rt_new_record + rc vs 栈槽+SROA)。 */
    @Test
    fun benchStackifyStruct() {
        benchPair(
            "stackify-struct",
            """
            struct Point { x: i32, y: i32 }
            act main -> i32 {
                var s: i64 = 0
                var i = 0
                while i < 3000000 {
                    val p = Point#{ x: i, y: i + 1 }
                    s = s * -1103515245'i64 + (p.x + p.y) as i64 + 12345'i64
                    i = i + 1
                }
                print(s)
                return 0
            }
            """.trimIndent(),
            "lang.opt.stackify",
        )
    }

    /** B2 flat 分派:栈化名实参循环(escapeBox 装箱 = rt_new_record 拷贝 vs 拆字段直传)。 */
    @Test
    fun benchFlatDispatch() {
        benchPair(
            "flat-dispatch",
            """
            struct Point { x: i32, y: i32 }
            fun getx(p: Point) -> i32 { return p.x }
            act main -> i32 {
                var s: i64 = 0
                var i = 0
                while i < 3000000 {
                    val p = Point#{ x: i, y: i + 1 }
                    s = s * -1103515245'i64 + getx(p) as i64 + 12345'i64
                    i = i + 1
                }
                print(s)
                return 0
            }
            """.trimIndent(),
            "lang.opt.stackify",
        )
    }

    /** B3 lambda 栈化:高频创建 + 本帧调用(每轮 rt_new_closure+calloc+释放 vs 栈 alloca)。 */
    @Test
    fun benchStackLambda() {
        benchPair(
            "stack-lambda",
            """
            act main -> i32 {
                var xs: []i32 = array(1000)
                var j = 0
                while j < 1000 { xs[j] = j ; j = j + 1 }
                val one = 1
                var s: i64 = 0
                var r = 0
                while r < 100000 {
                    val f = lambda { *n: i32 -> n + one }
                    s = s * -1103515245'i64 + f(xs[r % 1000]) as i64 + 12345'i64
                    r = r + 1
                }
                print(s)
                return 0
            }
            """.trimIndent(),
            "lang.opt.stackify",
        )
    }

    /**
     * B4 region:一轮内多次分配摊销一块(6 万次短命数组的 calloc/free vs
     * 2000 个 region 的 bump)。首版"每轮单次大分配"测平(0.95x)——单次
     * 分配无共享收益,64KB chunk 与 80KB calloc 打平;region 的收益形态
     * 是"函数域内 N 个分配共享一块,一次释放"。
     */
    @Test
    fun benchRegion() {
        val body = """
            fun round(n: i32) -> i64 {
                var s: i64 = 0
                var r = 0
                while r < 30 {
                    var a: []i32 = array(n)
                    a[r % n] = r
                    s = s * -1103515245'i64 + a[r % n] as i64 + 12345'i64
                    r = r + 1
                }
                return if s < 0 { -s } else { s }
            }
            act main -> i32 {
                var s: i64 = 0
                var r = 0
                while r < 2000 { s = s + round(1000) % 97'i64 ; r = r + 1 }
                print(s)
                return 0
            }
        """.trimIndent()
        benchPairAnnotated(
            "region-alloc",
            body,
            body.replaceFirst("fun sumTo", "@mem(\"region\")\nfun sumTo"),
        )
    }

    /**
     * B5 常量版本化:常量实参调用循环(LCG 链防折叠;常量固化进版本体)。
     * 首版实测 ~1.0x——小函数场景 LLVM 内联已把常量折叠做完,**常量版本
     * 化的净收益只在被调不可内联时存在**(体积/调用点数/地址逃逸)——
     * 这是 F4 代价模型的启动判据:内联器覆盖的场景不启动版本化。
     */
    @Test
    fun benchConstVersion() {
        benchPair(
            "const-version",
            """
            fun blend(n: i64, k: i64) -> i64 {
                if k > 5 { return n * k + k }
                return n - k * k
            }
            act main -> i32 {
                var s: i64 = 1
                var i = 0
                while i < 3000000 {
                    s = s * -1103515245 + blend(s, 7) + 12345
                    i = i + 1
                }
                print(s)
                return 0
            }
            """.trimIndent(),
            "lang.opt.constver",
        )
    }

    /** B6 工作负载基准(非开关对,绝对计时):字符串 concat 接管(S4 热点
     *  形状)、Map 读写(COW 路径)、变体构造+match——S2/S4/S6 收益的
     *  载体与 F4 静态代价估计的校准数据。无开关可变,只打印 ms。 */
    @Test
    fun benchWorkloadShapes() {
        // 字符串:每轮一次新鲜 concat + 接管/释放;LCG 链防折叠。
        val (outStr, msStr) = benchVariant(
            "string-concat",
            """
            act main -> i32 {
                val strs = #["ab", "cd", "ef"]
                var s: i64 = 0
                var i = 0
                while i < 1000000 {
                    val t = "v" + strs[i % 3]
                    s = s * -1103515245'i64 + len(t) as i64 + 12345'i64
                    i = i + 1
                }
                print(s)
                return 0
            }
            """.trimIndent(),
        )
        // Map:LCG 键的写入(COW)+ 读回;键空间有界(97)防无限增长。
        val (outMap, msMap) = benchVariant(
            "map-ops",
            """
            act main -> i32 {
                var s: i64 = 0
                var m = #{1'i64: 1'i64}
                var i = 0
                while i < 300000 {
                    val k = (i as i64) * 2654435761'i64 % 97'i64
                    m[k] = i as i64
                    s = s * -1103515245'i64 + (m[k] or 0'i64) + 12345'i64
                    i = i + 1
                }
                print(s)
                return 0
            }
            """.trimIndent(),
        )
        // 变体:运行期二选一构造 + match 解包(boxed 载荷路径)。
        val (outVar, msVar) = benchVariant(
            "variant-match",
            """
            variant Boxed { Wrap(string), Empty }
            fun unwrap(b: Boxed) -> i32 {
                return match b {
                    Wrap(s) => len(s)
                    Empty => -1
                }
            }
            act main -> i32 {
                var s: i64 = 0
                var i = 0
                while i < 1000000 {
                    val b = if i % 2 == 0 { Wrap("ab") } else { Empty }
                    s = s * -1103515245'i64 + unwrap(b) as i64 + 12345'i64
                    i = i + 1
                }
                print(s)
                return 0
            }
            """.trimIndent(),
        )
        println("[bench] workload/string-concat: %.3fms (out=%s)".format(msStr, outStr.trim()))
        println("[bench] workload/map-ops: %.3fms (out=%s)".format(msMap, outMap.trim()))
        println("[bench] workload/variant-match: %.3fms (out=%s)".format(msVar, outVar.trim()))
        assertTrue(
            outStr.isNotBlank() && outMap.isNotBlank() && outVar.isNotBlank(),
            "三个工作负载都必须正常退出",
        )
    }
}
