package lumos

import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.entry.Compiler
import lumos.sema.unifyGeneric
import lumos.shared.diag.CompileError
import lumos.shared.target.Target
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Atomic[T] 第一版：实际访问 + 原子性，所有公开操作默认 SeqCst。 */
class AtomicTest {
    private fun reject(src: String, expected: String, target: Target? = null) {
        val error = assertFailsWith<CompileError> {
            (if (target == null) Compiler() else Compiler(target = target)).emitLlvm(src.trimIndent(), "test.lm")
        }
        assertTrue(
            error.diagnostics.any { expected in it.message },
            "诊断应包含「$expected」，实际：${error.diagnostics.map { it.message }}",
        )
    }

    private val runtimeSource = """
        fun id[T](value: T) -> T { return value }
        @rawmem act main -> i32 {
            val storage: [i32, 1] = i32#[41]
            val physical = view(storage, 1)
            val raw = physical bitcast *i32
            val counter = id(raw bitcast Atomic[i32])

            print(load(counter))
            store(counter, 9)
            print(load(counter))
            val old = fetch_add(counter, 3)
            print(old)
            print(load(counter))
            print(physical[0])
            return 0
        }
    """.trimIndent()

    @Test
    fun defaultOperationsAreSeqCstVolatileAndRun() {
        val ir = Compiler().emitLlvm(runtimeSource, "test.lm")
        val main = LlvmText.function(ir, "fn_main")
        val ordered = main.lines().map { it.trim() }.filter { "seq_cst" in it }
        assertEquals(5, ordered.size, main)
        assertEquals(3, ordered.count { Regex("""\bload\b""").containsMatchIn(it) }, ordered.toString())
        assertEquals(1, ordered.count { Regex("""\bstore\b""").containsMatchIn(it) }, ordered.toString())
        assertEquals(1, ordered.count { it.startsWith("%") && "atomicrmw" in it }, ordered.toString())
        assertTrue(ordered.all { "volatile" in it }, ordered.toString())
        assertEquals("41\n9\n9\n12\n12\n", LlvmTestSupport.run(runtimeSource))
    }

    @Test
    fun derefSugarIsSeqCstVolatileAndRuns() {
        val src = """
            @rawmem act explicit(a: Atomic[i32], value: i32) -> i32 {
                store(a, value)
                return load(a)
            }
            @rawmem act sugar(a: Atomic[i32], value: i32) -> i32 {
                a[] = value
                return a[]
            }
            @rawmem act main -> i32 {
                val storage: [i32, 1] = i32#[41]
                val counter = (view(storage, 1) bitcast *i32) bitcast Atomic[i32]
                print(counter[])
                counter[] = 9
                print(counter[])
                return 0
            }
        """.trimIndent()
        val ir = Compiler().emitLlvm(src, "test.lm")
        fun operations(name: String): List<String> = LlvmText.function(ir, name).lines()
            .map { it.trim() }
            .filter { "seq_cst" in it }
            .map { it.replace(Regex("%[A-Za-z0-9_.]+"), "%") }
        assertEquals(operations("fn_explicit"), operations("fn_sugar"))
        val main = LlvmText.function(ir, "fn_main")
        val ordered = main.lines().map { it.trim() }.filter { "seq_cst" in it }
        assertEquals(3, ordered.size, main)
        assertEquals(2, ordered.count { Regex("""\bload\b""").containsMatchIn(it) }, main)
        assertEquals(1, ordered.count { Regex("""\bstore\b""").containsMatchIn(it) }, main)
        assertTrue(ordered.all { "volatile" in it }, main)
        assertEquals("41\n9\n", LlvmTestSupport.run(src))
    }

    @Test
    fun derefReadModifyWriteIsTwoSeqCstAccessesRatherThanRmw() {
        val ir = Compiler().emitLlvm(
            """
            act increment(counter: Atomic[i32]) {
                counter[] = counter[] + 1
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        val increment = LlvmText.function(ir, "fn_increment")
        val ordered = increment.lines().map { it.trim() }.filter { "seq_cst" in it }
        assertEquals(2, ordered.size, increment)
        assertEquals(1, ordered.count { Regex("""\bload\b""").containsMatchIn(it) }, increment)
        assertEquals(1, ordered.count { Regex("""\bstore\b""").containsMatchIn(it) }, increment)
        assertTrue(ordered.all { "volatile" in it }, increment)
        assertTrue(increment.lines().none { "atomicrmw" in it }, increment)
    }

    @Test
    fun fetchAddIsOneAtomicRmwRatherThanLoadPlusStore() {
        val ir = Compiler().emitLlvm(runtimeSource, "test.lm")
        val main = LlvmText.function(ir, "fn_main")
        val rmw = main.lines().single { "atomicrmw" in it }
        assertTrue(" add " in rmw, rmw)
        assertTrue("volatile" in rmw, rmw)
        assertTrue("seq_cst" in rmw, rmw)
    }

    @Test
    fun exchangeAndFetchSubUseCorrectSeqCstVolatileRmwAndRun() {
        val src = """
            @rawmem act main -> i32 {
                val storage: [i32, 1] = i32#[20]
                val counter = (view(storage, 1) bitcast *i32) bitcast Atomic[i32]
                val exchanged = exchange(counter, 7)
                val oldSub = fetch_sub(counter, 3)
                print(exchanged)
                print(oldSub)
                print(load(counter))
                return 0
            }
        """.trimIndent()
        val ir = Compiler().emitLlvm(src, "test.lm")
        val main = LlvmText.function(ir, "fn_main")
        val rmw = main.lines().map { it.trim() }.filter { "atomicrmw" in it }
        assertEquals(2, rmw.size, main)
        assertTrue(" xchg " in rmw[0], rmw[0])
        assertTrue(" sub " in rmw[1], rmw[1])
        assertTrue(rmw.all { "volatile" in it && "seq_cst" in it }, rmw.toString())
        assertEquals("20\n7\n4\n", LlvmTestSupport.run(src))
    }

    @Test
    fun atomicLambdaCaptureInfersActAndRuns() {
        val src = """
            @rawmem act main -> i32 {
                val storage: [i32, 1] = i32#[41]
                val counter = (view(storage, 1) bitcast *i32) bitcast Atomic[i32]
                val read: act() -> i32 = lambda { -> load(counter) }
                print(read())
                return 0
            }
        """.trimIndent()
        assertEquals("41\n", LlvmTestSupport.run(src))
    }

    @Test
    fun atomicOperationsRequireAct() {
        reject("fun f(a: Atomic[i32]) -> i32 { return load(a) }\nact main -> i32 { return 0 }", "fun 不能执行 Atomic load")
        reject("fun f(a: Atomic[i32]) { store(a, 1) }\nact main -> i32 { return 0 }", "fun 不能执行 Atomic store")
        reject("fun f(a: Atomic[i32]) -> i32 { return fetch_add(a, 1) }\nact main -> i32 { return 0 }", "fun 不能执行 Atomic fetch_add")
        reject("fun f(a: Atomic[i32]) -> i32 { return exchange(a, 1) }\nact main -> i32 { return 0 }", "fun 不能执行 Atomic exchange")
        reject("fun f(a: Atomic[i32]) -> i32 { return fetch_sub(a, 1) }\nact main -> i32 { return 0 }", "fun 不能执行 Atomic fetch_sub")
        reject("fun f(a: Atomic[i32]) -> i32 { return a[] }\nact main -> i32 { return 0 }", "fun 不能执行 Atomic load")
        reject("fun f(a: Atomic[i32]) { a[] = 1 }\nact main -> i32 { return 0 }", "fun 不能执行 Atomic store")
    }

    @Test
    fun atomicIndexAndCompoundSyntaxCannotBypassAtomicOperations() {
        reject("act f(a: Atomic[i32]) -> i32 { return a[0] }\nact main -> i32 { return 0 }", "Atomic[T] 不使用下标")
        reject("act f(a: Atomic[i32]) { a[] += 1 }\nact main -> i32 { return 0 }", "Atomic[T] 不使用普通复合赋值")
        reject("act f(a: Atomic[i32]) { a[] -= 1 }\nact main -> i32 { return 0 }", "Atomic[T] 不使用普通复合赋值")
    }

    @Test
    fun atomicOperandTypesAreChecked() {
        reject("act main -> i32 { print(load(1)) ; return 0 }", "第一个参数必须是 Atomic[T]")
        reject("act f(a: Atomic[i32]) { store(a, \"bad\") }\nact main -> i32 { return 0 }", "类型不匹配")
        reject("act f(a: Atomic[i32]) { a[] = \"bad\" }\nact main -> i32 { return 0 }", "类型不匹配")
        reject("act f(a: Atomic[i32]) { store(a) }\nact main -> i32 { return 0 }", "store 期望 2 个参数")
    }

    @Test
    fun atomicMemoryDomainIsChecked() {
        reject("fun f(a: Atomic[string]) {}\nact main -> i32 { return 0 }", "Atomic[T] 第一版只支持")
        reject("fun f(a: Atomic[f32]) {}\nact main -> i32 { return 0 }", "Atomic[T] 第一版只支持")
        reject("fun f(a: Atomic[[i32, 1]]) {}\nact main -> i32 { return 0 }", "Atomic[T] 第一版只支持")
    }

    @Test
    fun atomicWidthFollowsTargetCapability() {
        val src = "act f(a: Atomic[i64]) { store(a, 1'i64) }\nact main -> i32 { return 0 }"
        for (arch in listOf("amd64", "arm64")) {
            val ir = Compiler(target = Target.byKey(arch)!!).emitLlvm(src, "test.lm")
            assertTrue("seq_cst" in ir, ir)
        }
        for (arch in listOf("ia32", "thumbv7m")) {
            reject(src, "当前目标最多 32 位", Target.byKey(arch))
        }
    }

    @Test
    fun atomicFlagParticipatesInGenericUnification() {
        val volatile = SemaType.Ptr(SemaType.I32, volatile = true)
        val atomic = SemaType.Ptr(SemaType.I32, volatile = true, atomic = true)
        assertFalse(unifyGeneric(atomic, volatile, mutableMapOf()))
        assertTrue(unifyGeneric(atomic, atomic, mutableMapOf()))
    }

    @Test
    fun atomicFfiSignatureIsRejected() {
        reject("@normal ffi act touch(a: Atomic[i32])\nact main -> i32 { return 0 }", "暂不作为 FFI 签名类型")
        reject("@rawmem ffi act touch(a: *Atomic[i32])\nact main -> i32 { return 0 }", "暂不作为 FFI 签名类型")
    }

    @Test
    fun atomicSupportsSignedAndUnsignedIntegerViews() {
        val signed = SemaType.Bits(32, bitwise = true, shift = true, arith = NumArith.Signed)
        val unsigned = SemaType.Bits(32, bitwise = true, shift = true, arith = NumArith.Unsigned)
        assertTrue(signed.width == unsigned.width)
        val ir = Compiler().emitLlvm(
            """
            act f(a: Atomic[u32]) -> u32 {
                store(a, 1'u32)
                return fetch_add(a, 2'u32)
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        assertTrue("seq_cst" in ir, ir)
    }
}
