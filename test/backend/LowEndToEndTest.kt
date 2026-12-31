package lumos

import lumos.entry.Compiler
import lumos.shared.fs.TempDirs
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 端到端测试：经 Low -> LLVM 编译并运行，断言固定期望输出。
 * （原为与旧 Core emitter 的双路径差分，差分清零后旧 emitter 已删除。）
 */
class LowEndToEndTest : LumosTest() {
    private fun runViaLow(src: String, fileName: String): String {
        val ir = Compiler().emitLlvmViaLow(src, fileName)
        val dir = TempDirs.create("low-e2e")
        try {
            val irFile = dir.resolve("out.ll")
            irFile.toFile().writeText(ir)
            val rt = LlvmTestSupport.writeRtSources(dir)
            val bin = dir.resolve("out")
            val clang = ProcessBuilder(
                listOf(
                    "clang", "-std=c11", "-O0", "-Wno-override-module",
                    "-I", dir.toString(), "-o", bin.toString(), irFile.toString(),
                ) + rt.map { it.toString() } + LlvmTestSupport.builtinObjects.map { it.toString() },
            ).redirectErrorStream(true).start()
            val out = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor() == 0) { "clang failed:\n$out\n$ir" }
            val run = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val ro = run.inputStream.readBytes().decodeToString()
            check(run.waitFor() == 0) { "program failed:\n$ro\n$ir" }
            return ro
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun resultAndClosureSemanticsViaLow() {
        assertEquals(
            "3\n-1\n15\n",
            runViaLow(
                """
                fun f(n: i32) -> i32 or i32 {
                    if n < 0 { fail 7 }
                    return n
                }
                act main -> i32 {
                    print(f(3) or -1)
                    print(f(-1) or -1)
                    val k = 10
                    val g = lambda { *x: i32 -> x + k }
                    print(g(5))
                    return 0
                }
                """.trimIndent(),
                "sem.lm",
            ),
        )
    }

    /** 值语义隔离与 inout 提交：副本修改不得污染源。 */
    @Test
    fun valueSemanticsIsolationViaLow() {
        assertEquals(
            "1\n1\n2\n",
            runViaLow(
                """
                struct Box { n: [i32],
                    len: i32 }
                fun put(inout b: Box, x: i32) {
                    b.n[b.len] = x
                    b.len = b.len + 1
                }
                act main -> i32 {
                    var a = Box#{ n: array(4), len: 0 }
                    put(a, 1)
                    print(a.len)
                    var c = a
                    put(c, 2)
                    print(a.len)
                    print(c.len)
                    return 0
                }
                """.trimIndent(),
                "iso.lm",
            ),
        )
    }

    /** 显式 Result 构造与透传返回（构造 owned 的引用计数路径）。 */
    @Test
    fun explicitResultConstructionViaLow() {
        assertEquals(
            "5\n5\n-1\n",
            runViaLow(
                """
                variant Err {bad}
                fun make() -> Result[i32, Err] {
                    return Result.ok(5)
                }
                fun makeErr() -> Result[i32, Err] {
                    return Result.err(bad)
                }
                fun pass() -> Result[i32, Err] {
                    return make()
                }
                act main -> i32 {
                    print(make() or -1)
                    print(pass() or -1)
                    print(makeErr() or -1)
                    return 0
                }
                """.trimIndent(),
                "res.lm",
            ),
        )
    }

    /** P4：非局部 return 穿透高阶调用返回目标函数。 */
    @Test
    fun nonLocalReturnViaLow() {
        assertEquals(
            "7\n-1\n",
            runViaLow(
                """
                act each(xs: [i32], f: fun(i32) -> unit) {
                    var i = 0
                    while i < len(xs) {
                        f(xs[i])
                        i = i + 1
                    }
                }
                act lookup(xs: [i32], want: i32) -> i32 {
                    each(xs) { *n: i32 ->
                        if n == want { return want }
                    }
                    return -1
                }
                fun mk() -> [i32] {
                    var a = array(3)
                    a[0] = 3
                    a[1] = 7
                    a[2] = 9
                    return a
                }
                act main -> i32 {
                    print(lookup(mk(), 7))
                    print(lookup(mk(), 5))
                    return 0
                }
                """.trimIndent(),
                "nlr.lm",
            ),
        )
    }

    /** P4：非局部 fail 穿透（Result 打包语义与目标一致）。 */
    @Test
    fun nonLocalFailViaLow() {
        assertEquals(
            "3\n42\n",
            runViaLow(
                """
                variant Err {boom}
                act each(n: i32, f: fun(i32) -> unit) {
                    f(n)
                }
                act guard(n: i32) -> i32 or Err {
                    each(n) { *x: i32 ->
                        if x > 10 { fail boom }
                    }
                    return n
                }
                act main -> i32 {
                    print(guard(3) or 42)
                    print(guard(11) or 42)
                    return 0
                }
                """.trimIndent(),
                "nlf.lm",
            ),
        )
    }

    /** P4：非局部 return 穿透后目标函数按成功提交 var 写回并返回真实结果。 */
    @Test
    fun nonLocalReturnCommitsVarWritebackViaLow() {
        assertEquals(
            "11\n11\nb\n",
            runViaLow(
                """
                struct Point { x: i32,
                    name: string }
                variant Err {boom}
                act run(f: act() -> unit) -> unit { f() }
                act bump(inout p: Point) -> i32 or Err {
                    p.x = p.x + 10
                    p.name = "b"
                    val n = p.x
                    run { -> return n }
                    return 0
                }
                act main -> i32 {
                    var p = Point#{ x: 1, name: "a" }
                    print(bump(p) or -1)
                    print(p.x)
                    print(p.name)
                    return 0
                }
                """.trimIndent(),
                "wb.lm",
            ),
        )
    }

    /** P4：非局部 return 的值来自局部槽（borrow）：须越过本地释放存活到目标帧消费。 */
    @Test
    fun nonLocalReturnOfLocalObjectViaLow() {
        assertEquals(
            "found\nnone\n",
            runViaLow(
                """
                act each(xs: [i32], f: fun(i32) -> unit) {
                    var i = 0
                    while i < len(xs) {
                        f(xs[i])
                        i = i + 1
                    }
                }
                act lookup(xs: [i32], want: i32) -> string {
                    val msg = "found"
                    each(xs) { *n: i32 ->
                        if n == want { return msg }
                    }
                    return "none"
                }
                fun mk() -> [i32] {
                    var a = array(2)
                    a[0] = 3
                    a[1] = 7
                    return a
                }
                act main -> i32 {
                    print(lookup(mk(), 7))
                    print(lookup(mk(), 9))
                    return 0
                }
                """.trimIndent(),
                "nlo.lm",
            ),
        )
    }

    /** P4：非局部 fail 到达目标帧时按失败回滚 var 参数（对齐 emit 的 ok 位分支写回）。 */
    @Test
    fun nonLocalFailRollsBackVarWritebackViaLow() {
        assertEquals(
            "-1\n1\na\n",
            runViaLow(
                """
                struct Point { x: i32,
                    name: string }
                variant Err {boom}
                act run(f: act() -> unit) -> unit { f() }
                act bump(inout p: Point) -> i32 or Err {
                    val local = p.name
                    p.x = p.x + 10
                    p.name = "b"
                    run { -> if len(local) > 0 { fail boom } }
                    return 0
                }
                act main -> i32 {
                    var p = Point#{ x: 1, name: "a" }
                    print(bump(p) or -1)
                    print(p.x)
                    print(p.name)
                    return 0
                }
                """.trimIndent(),
                "wbf.lm",
            ),
        )
    }
}
