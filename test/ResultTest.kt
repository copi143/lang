package lang

import lang.diag.CompileError
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ResultTest {
    private val header = """
        enum Err { bad }
        fun f(n: i32) -> i32 or Err {
            if n < 0 { fail bad }
            return n
        }
    """.trimIndent()

    @Test
    fun immediateCallsCannotEscapeThroughOtherExpressions() {
        for (body in listOf(
            "val r = f(1)",
            "val r = ((f(1)))",
            "f(1)",
            "take(f(1))",
            "val r = if true { f(1) } else { f(2) }",
            "val r = { f(1) }",
            "val r = match f(1) { _ => 0 }",
            "val r = f(f(1)) or 0",
        )) {
            rejects(
                """
                $header
                fun take(r: Result<i32, Err>) -> i32 { return r or 0 }
                act main() -> i32 { $body return 0 }
                """ to "必须立即使用 or 或 wrap"
            )
        }
        rejects("$header fun g() -> i32 or Err { return f(1) }", "必须立即使用 or 或 wrap")
    }

    @Test
    fun wrapOnlyAcceptsImmediateCalls() {
        for (value in listOf("1", "r", "g(1)", "(wrap f(1))", "{ f(1) or 0 }")) {
            rejects(
                """
                $header
                fun g(n: i32) -> Result<i32, Err> { return wrap f(n) }
                act main() -> i32 {
                    val r = wrap f(1)
                    val s = wrap $value
                    return 0
                }
            """, "wrap 只能用于"
            )
        }
    }

    @Test
    fun orTypesOnlyAppearAtReturnPosition() {
        for (decl in listOf(
            "fun g(r: i32 or Err) {}",
            "struct Box { r: i32 or Err }",
            "fun g() -> Result<i32 or Err, Err> { return 1 }",
            "act main() -> i32 { val r: i32 or Err = wrap f(1) return 0 }",
        )) rejects("$header $decl", "只能用于函数返回位置")
        rejects("$header fun g(r: Result<i32>) {}", "必须有两个类型参数")
    }

    @Test
    fun functionValuesPreserveImmediateContract() {
        rejects(
            "$header act main() -> i32 { val p = f val r = p(1) return 0 }",
            "必须立即使用 or 或 wrap",
        )
        runs(
            "$header act main() -> i32 { val p = f print(p(1) or -1) print(p(-1) or -1) return 0 }",
            "1\n-1\n",
        )
    }

    @Test
    fun storedResultsAreNotSilentlyDiscarded() {
        rejects("$header act main() -> i32 { val r = wrap f(1) return 0 }", "未使用的 Result")
        rejects("$header act main() -> i32 { wrap f(1) return 0 }", "不能丢弃 Result")
        rejects(
            """
            $header
            act main() -> i32 {
                var r = wrap f(1)
                r = wrap f(2)
                print(r or 0)
                return 0
            }
        """, "不能覆盖未使用的 Result"
        )
    }

    @Test
    fun wrapStoresResultsAndOrWorksLater() {
        runs(
            """
            $header
            fun direct(n: i32) -> Result<i32, Err> {
                if n < 0 { fail bad }
                return n
            }
            fun saved(n: i32) -> Result<i32, Err> { return wrap f(n) }
            fun take(r: Result<i32, Err>) -> i32 { return r or -7 }
            act main() -> i32 {
                val a = wrap ((f(3)))
                val b = saved(-1)
                val c: Result<i32, Err> = direct(4)
                print(a or 0)
                print(a or 0)
                print(take(b))
                print(c or 0)
                print(wrap f(5) or 0)
                return 0
            }
        """, "3\n3\n-7\n4\n5\n"
        )
    }

    @Test
    fun wrapExecutesOnceAndFallbackIsLazy() {
        runs(
            """
            enum Err { bad }
            act fetch(n: i32) -> i32 or Err {
                print(n)
                if n < 0 { fail bad }
                return n
            }
            act fallback() -> i32 { print(90) return 8 }
            act forward(n: i32) -> Result<i32, Err> {
                return fetch(n) or fail
            }
            act main() -> i32 {
                val a = wrap fetch(3)
                print(10)
                print(a or fallback())
                val b = forward(-1)
                print(b or fallback())
                return 0
            }
        """, "3\n10\n3\n-1\n90\n8\n"
        )
    }

    @Test
    fun storedResultCopiesOwnTheirObjectPayloads() {
        runs(
            """
            fun text(n: i32) -> string or string {
                if n < 0 { fail "bad" }
                return "good"
            }
            fun copy(r: Result<string, string>) -> Result<string, string> { return r }
            act main() -> i32 {
                var a = wrap text(1)
                val b = copy(a)
                print(a or "fallback")
                a = wrap text(-1)
                print(b or "fallback")
                print(a or e => e)
                print(a or "fallback")
                val c = { val local = wrap text(1) local }
                print(c or "fallback")
                return 0
            }
        """, "good\ngood\nbad\nfallback\ngood\n"
        )
    }

    @Test
    fun resultPayloadDoesNotHideSharingFromCowAnalysis() {
        runs(
            """
            enum Err { bad }
            fun save(xs: []i32) -> Result<[]i32, Err> { return xs }
            act main() -> i32 {
                var xs = array(1)
                xs[0] = 1
                val r = save(xs)
                xs[0] = 9
                val old = r or array(1)
                print(old[0])
                print(xs[0])
                return 0
            }
        """, "1\n9\n"
        )
    }

    @Test
    fun returningStoredErrorRollsBackAllVarParameters() {
        runs(
            """
            enum Err { bad }
            fun status(n: i32) -> i32 or Err {
                if n < 0 { fail bad }
                return n
            }
            fun update(var xs: []i32, var n: i32, flag: i32) -> Result<i32, Err> {
                xs[0] = 9
                n = 8
                val r = wrap status(flag)
                return r
            }
            act main() -> i32 {
                var xs = array(1)
                xs[0] = 1
                var n = 2
                val r = update(xs, n, -1)
                print(r or -7)
                print(xs[0])
                print(n)
                val s = update(xs, n, 3)
                print(s or -7)
                print(xs[0])
                print(n)
                return 0
            }
        """, "-7\n1\n2\n3\n9\n8\n"
        )
    }

    @Test
    fun failedActPreservesMutEffectsButNotVarWrites() {
        runs(
            """
            enum Err { bad }
            act update(var xs: []i32, mut state: []i32) -> i32 or Err {
                xs[0] = 9
                state[0] = 8
                print(77)
                fail bad
            }
            act main() -> i32 {
                var xs = array(1)
                xs[0] = 1
                mut state = array(1)
                val r = wrap update(xs, state)
                print(r or -7)
                print(xs[0])
                print(state[0])
                return 0
            }
        """, "77\n-7\n1\n8\n"
        )
    }

    @Test
    fun returnFailDoesNotCommitVarParameters() {
        runs(
            """
            enum Err { bad }
            fun update(var xs: []i32, var n: i32, flag: i32) -> i32 or Err {
                xs[0] = 9
                n = 8
                if flag < 0 { return fail bad }
                return n
            }
            act main() -> i32 {
                var xs = array(1)
                xs[0] = 1
                var n = 2
                print(update(xs, n, -1) or -1)
                print(xs[0])
                print(n)
                print(update(xs, n, 3) or -1)
                print(xs[0])
                print(n)
                return 0
            }
        """, "-1\n1\n2\n8\n9\n8\n"
        )
    }

    @Test
    fun resultInoutCopiesAndRollbackManagePayloads() {
        runs(
            """
            enum Err { bad }
            fun value() -> Result<string, string> { return "before" }
            fun replacement() -> Result<string, string> { fail "after" }
            fun edit(var r: Result<string, string>, flag: i32) -> i32 or Err {
                r = replacement()
                if flag < 0 { fail bad }
                return 1
            }
            act main() -> i32 {
                var r = value()
                print(edit(r, -1) or -1)
                print(r or e => e)
                print(edit(r, 1) or -1)
                print(r or e => e)
                return 0
            }
        """, "-1\nbefore\n1\nafter\n"
        )
    }

    @Test
    fun nestedResultRemainsNested() {
        runs(
            """
            fun inner() -> Result<string, string> { fail "inner" }
            fun outer() -> Result<Result<string, string>, string> { return inner() }
            act main() -> i32 {
                val r = outer()
                val nested = r or inner()
                print(nested or e => e)
                print((r or inner()) or "fallback")
                return 0
            }
        """, "inner\nfallback\n"
        )
    }

    @Test
    fun flatAndUnitPayloadsWork() {
        runs(
            """
            struct Point { x: i32 y: i32 }
            enum Err { bad }
            fun point() -> Point or Err { return Point { x: 3, y: 4 } }
            fun done() -> Unit or Err { return }
            act main() -> i32 {
                val r = wrap point()
                val p = r or Point { x: 0, y: 0 }
                print(p.x)
                val u = wrap done()
                u or { print(0) }
                return 0
            }
        """, "3\n"
        )
    }

    private fun rejects(source: String, message: String) {
        val error = assertFailsWith<CompileError> { Compiler().emitC(source.trimIndent()) }
        assertTrue(error.diagnostics.any { message in it.message }, error.message)
    }

    private fun rejects(rejects: Pair<String, String>) {
        val error = assertFailsWith<CompileError> { Compiler().emitC(rejects.first.trimIndent()) }
        assertTrue(error.diagnostics.any { rejects.second in it.message }, error.message)
    }

    @Test
    fun constructorsInferFromBindingsAssignmentsReturnsAndArguments() {
        runs(
            """
            enum Err { bad }
            fun make(n: i32) -> i32 or Err {
                if n < 0 { return Result::err(bad) }
                return Result::ok(n)
            }
            fun take(r: Result<i32, Err>) -> i32 { return r or -1 }
            act main() -> i32 {
                var r: Result<i32, Err> = Result::ok(42)
                print(r or 0)
                r = Result::err(bad)
                print(r or -7)
                print(take(Result::ok(8)))
                print(take(Result::err(bad)))
                print(make(3) or 0)
                print(make(-1) or -9)
                return 0
            }
        """, "42\n-7\n8\n-1\n3\n-9\n"
        )
    }

    @Test
    fun constructorContextFlowsIntoGroupsBlocksAndBranches() {
        runs(
            """
            enum Err { bad }
            fun choose(n: i32) -> Result<i32, Err> {
                return if n > 0 { (Result::ok(n)) } else { Result::err(bad) }
            }
            fun select(n: i32) -> Result<i32, Err> {
                return match n {
                    0 => Result::err(bad)
                    _ => { Result::ok(n) }
                }
            }
            act main() -> i32 {
                val a: Result<i32, Err> = { Result::ok(4) }
                print(a or 0)
                print(choose(2) or -1)
                print(select(0) or -1)
                return 0
            }
        """, "4\n2\n-1\n"
        )
    }

    @Test
    fun nestedConstructorsAndUnitKeepTheirTags() {
        runs(
            """
            enum Err { bad }
            fun nested() -> Result<Result<string, Err>, Err> {
                return Result::ok(Result::err(bad))
            }
            fun done() -> Unit or Err { return Result::ok(()) }
            act main() -> i32 {
                val r = nested()
                val inner = r or Result::ok("fallback")
                print(inner or "inner error")
                done() or { print(99) }
                return 0
            }
        """, "inner error\n"
        )
    }

    @Test
    fun invalidConstructorsFailWithDiagnostics() {
        rejects(
            """
            act main() -> i32 { val r = Result::ok(1) return 0 }
        """, "需要 Result<T, E> 上下文"
        )
        rejects(
            """
            act main() -> i32 { val r: Result<i32, string> = Result::ok("wrong") return 0 }
        """, "类型不匹配"
        )
        rejects(
            """
            fun f() -> Result<i32, string> { return Result::ok() }
        """, "需要 1 个载荷"
        )
        rejects(
            """
            fun f() -> Result<i32, string> { return Result::err("a", "b") }
        """, "需要 1 个载荷"
        )
        rejects(
            """
            fun f() -> Result<i32, string> { return Result::other(1) }
        """, "结果构造器必须是"
        )
        rejects(
            """
            $header
            fun g() -> Result<i32, Err> { return Result::ok(f(1)) }
        """, "必须立即使用 or 或 wrap"
        )
    }

    @Test
    fun constructingResultPreservesCowCopies() {
        runs(
            """
            enum Err { bad }
            act main() -> i32 {
                var xs = array(1)
                xs[0] = 4
                val r: Result<[]i32, Err> = Result::ok(xs)
                xs[0] = 9
                val saved = r or array(1)
                print(saved[0])
                print(xs[0])
                return 0
            }
        """, "4\n9\n"
        )
    }

    @Test
    fun earlierArgumentsAreCleanedWhenLaterArgumentsFail() {
        runs(
            """
            fun stop() -> i32 or string { fail "error" }
            fun consume(s: string, n: i32) -> string { return s }
            fun consume_result(r: Result<string, string>, n: i32) -> string { return r or "bad" }
            fun first() -> Result<string, string> {
                return Result::ok(consume("owned", stop() or fail))
            }
            fun second() -> Result<string, string> {
                return Result::ok(consume_result(Result::ok("owned"), stop() or fail))
            }
            act main() -> i32 {
                print(first() or e => e)
                print(second() or e => e)
                return 0
            }
        """, "error\nerror\n"
        )
    }

    @Test
    fun overlappingWritableArgumentsAreRejected() {
        for (call in listOf("both(x, x)", "read_write(x, x)", "write_read(x, x)", "read_write(x, bump(x))")) {
            rejects(
                """
                fun both(var a: i32, var b: i32) {}
                fun read_write(a: i32, var b: i32) {}
                fun write_read(var a: i32, b: i32) {}
                fun bump(var a: i32) -> i32 { a = a + 1 return a }
                act main() -> i32 { var x = 0 $call return 0 }
            """, "重叠读写"
            )
        }
        rejects(
            """
            fun bump(var x: i32) { x = 1 }
            act main() -> i32 { val x = 0 bump(x) return 0 }
        """, "实参必须是可写绑定"
        )
        rejects(
            """
            fun read(a: i32, b: i32) -> i32 { return a + b }
            act main() -> i32 {
                var x = 1
                print(read(x, { x = 2 0 }))
                return 0
            }
        """, "重叠读写"
        )
    }

    @Test
    fun shadowedResultsUseDistinctCleanupBindings() {
        runs(
            """
            act early() -> Result<string, string> {
                val r: Result<string, string> = Result::ok("outer")
                print(r or "bad")
                if true {
                    val r: Result<string, string> = Result::err("inner")
                    print(r or e => e)
                    return Result::err("exit")
                }
                return r
            }
            act main() -> i32 {
                print(early() or e => e)
                val e = "outside"
                val r: Result<string, string> = Result::err("inside")
                print(r or e => e)
                print(e)
                print(match r {
                    Result::ok(e) => e
                    Result::err(e) => e
                })
                return 0
            }
        """, "outer\ninner\nexit\ninside\noutside\ninside\n"
        )
    }

    @Test
    fun explicitErrorRollsBackMultipleOutputsAndShadowedParameter() {
        runs(
            """
            fun change(var xs: []i32, var n: i32) -> Result<i32, string> {
                xs[0] = 9
                n = 8
                if true {
                    val n = 99
                    return Result::err("error")
                }
                return Result::ok(n)
            }
            fun success(var n: i32) -> Result<i32, string> {
                n = 7
                if true { val n = 99 return Result::ok(n) }
                return Result::ok(n)
            }
            act main() -> i32 {
                var xs = array(1)
                xs[0] = 1
                var n = 2
                print(change(xs, n) or -1)
                print(xs[0])
                print(n)
                print(success(n) or -1)
                print(n)
                return 0
            }
        """, "-1\n1\n2\n99\n7\n"
        )
    }

    @Test
    fun independentCopiesCanBeReadAndWrittenInOneCall() {
        runs(
            """
            fun change(old: []i32, var target: []i32) -> i32 {
                target[0] = 9
                return old[0]
            }
            act main() -> i32 {
                var xs = array(1)
                xs[0] = 1
                val old = xs
                print(change(old, ((xs))))
                print(xs[0])
                return 0
            }
        """, "1\n9\n"
        )
    }

    @Test
    fun iterationAndExpressionTempsAreCleanedOnFailure() {
        runs(
            """
            struct Pair { first: string second: string }
            fun stop() -> string or string { fail "error" }
            fun construct() -> Result<Pair, string> {
                return Result::ok(Pair { first: "owned", second: stop() or fail })
            }
            fun concat() -> Result<string, string> {
                return Result::ok("owned" + (stop() or fail))
            }
            fun iterate() -> Result<i32, string> {
                for c in "owned" { return Result::err("error") }
                return Result::ok(0)
            }
            act main() -> i32 {
                val r = construct()
                print(match r { Result::ok(p) => p.first Result::err(e) => e })
                print(concat() or e => e)
                print(iterate() or -1)
                return 0
            }
        """, "error\nerror\n-1\n"
        )
    }

    @Test
    fun matchResultPayloadsAndEarlyFailureReleaseOwnership() {
        runs(
            """
            fun text(n: i32) -> string or string {
                if n < 0 { fail "bad" }
                return "good"
            }
            fun handle(r: Result<string, string>) -> string {
                return match r {
                    Result::ok(value) => value
                    Result::err(error) => error
                }
            }
            fun propagate(r: Result<string, string>) -> string or string {
                return match r {
                    Result::ok(value) => value
                    Result::err(error) => fail error
                }
            }
            act main() -> i32 {
                val r = wrap text(-1)
                print(handle(r))
                print(propagate(r) or e => e)
                print(handle(wrap text(1)))
                print(match (wrap text(1)) {
                    Result::ok(value) => value
                    Result::err(_) => "unused"
                })
                return 0
            }
        """, "bad\nbad\ngood\ngood\n"
        )
        rejects(
            """
            $header
            act main() -> i32 {
                val r = wrap f(1)
                return match r { Result::ok(x) => x }
            }
        """, "必须覆盖 ok 和 err"
        )
    }

    @Test
    fun resultScopesAreCleanedOnBreak() {
        runs(
            """
            fun text() -> Result<string, string> { return "good" }
            act main() -> i32 {
                while true {
                    val r = text()
                    print(r or "bad")
                    if true { break }
                }
                for i in 0..2 {
                    val r = text()
                    print(r or "bad")
                    break
                }
                return 0
            }
        """, "good\ngood\n"
        )
    }

    // 存储 Result 引入分支载荷所有权；用 sanitizer 验证复制、覆盖和失败清理。
    private fun runs(source: String, expected: String) {
        val root = Files.createDirectories(Path.of(".tmp"))
        val dir = Files.createTempDirectory(root, "result-test-")
        try {
            val c = dir.resolve("out.c")
            val bin = dir.resolve("out")
            Files.writeString(c, Compiler().emitC(source.trimIndent()))
            val gcc = ProcessBuilder(
                "gcc",
                "-std=c11",
                "-O1",
                "-g",
                "-fsanitize=address,undefined",
                "-fno-pie",
                "-no-pie",
                "-o",
                bin.toString(),
                c.toString()
            ).redirectErrorStream(true).start()
            val buildOut = gcc.inputStream.readBytes().decodeToString()
            assertEquals(0, gcc.waitFor(), buildOut + "\n" + Files.readString(c))
            val command = ProcessBuilder(bin.toAbsolutePath().toString()).redirectErrorStream(true)
            command.environment()["ASAN_OPTIONS"] = "detect_leaks=1:halt_on_error=1"
            command.environment()["UBSAN_OPTIONS"] = "halt_on_error=1"
            val run = command.start()
            val out = run.inputStream.readBytes().decodeToString()
            assertEquals(0, run.waitFor(), out)
            assertEquals(expected, out)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
