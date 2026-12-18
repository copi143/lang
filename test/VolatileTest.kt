package lumos

import lumos.ast.SemaType
import lumos.entry.Compiler
import lumos.sema.unifyGeneric
import lumos.shared.diag.CompileError
import lumos.shared.fs.TempDirs
import lumos.shared.target.Target
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Volatile[T]：非拥有的 volatile 内存视图。
 * 标量用 v[]，定长标量内存用 v[i]；每次读写都生成 volatile load/store。
 */
class VolatileTest : LumosTest() {
    private val helperC = """
        #include <stdint.h>
        int32_t g_cell = 41;
        int32_t g_cells[4] = {1, 2, 3, 4};
        int32_t g_overlap[6] = {0, 1, 2, 3, 4, 5};
        int32_t* cell_addr(void) { return &g_cell; }
        int32_t* cells_addr(void) { return g_cells; }
        int32_t* overlap_addr(int32_t offset) { return g_overlap + offset; }
    """.trimIndent()

    private val declarations = """
        @rawmem ffi fun cell_addr() -> *i32
        @rawmem ffi fun cells_addr() -> *i32
        @rawmem ffi fun overlap_addr(offset: i32) -> *i32
    """.trimIndent()

    private fun runWithHelper(src: String, expectFail: Boolean = false, optimization: String = "-O0"): String {
        val dir = TempDirs.create("lumos-volatile-test")
        try {
            val irFile = dir.resolve("out.ll")
            val bin = dir.resolve("out")
            val irText = try {
                Compiler().emitLlvm(src, "test.lm")
            } catch (error: CompileError) {
                throw AssertionError(error.diagnostics.joinToString("\n") { it.message }, error)
            }
            irFile.toFile().writeText(irText)
            val rt = LlvmTestSupport.writeRtSources(dir)
            val helper = dir.resolve("helper.c")
            helper.toFile().writeText(helperC)
            val clang = ProcessBuilder(
                listOf("clang", "-std=c11", optimization, "-Wno-override-module", "-I", dir.toString(), "-o", bin.toString(), irFile.toString(), helper.toString()) +
                    rt.map { it.toString() } + LlvmTestSupport.builtinObjects.map { it.toString() },
            ).redirectErrorStream(true).start()
            val clangOut = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
            val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            if (!expectFail) check(process.waitFor() == 0) { "run failed:\n$out" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun reject(src: String, expected: String) {
        val error = assertFailsWith<CompileError> { Compiler().emitLlvm(src.trimIndent(), "test.lm") }
        assertTrue(
            error.diagnostics.any { expected in it.message },
            "诊断应包含「$expected」，实际：${error.diagnostics.map { it.message }}",
        )
    }

    @Test
    fun everyVolatileReadWriteGeneratesAnActualAccess() {
        val src = """
            $declarations
            fun id[T](value: T) -> T { return value }
            @rawmem act main -> i32 {
                val cell = id(cell_addr() bitcast Volatile[i32])
                val first = cell[]
                val second = cell[]
                print(first)
                print(second)
                cell[] = 9
                print(cell[])

                val cells = cells_addr() bitcast Volatile[[i32, 4]]
                cells[1] = cells[0] + 7
                print(cells[1])
                cells[2] += 4
                print(cells[2])
                return 0
            }
        """.trimIndent()
        val ir = Compiler().emitLlvm(src, "test.lm")
        val main = LlvmText.function(ir, "fn_main")
        // 标量 3 读 1 写；定长内存 4 读 2 写（含 += 的一对读写）。
        assertEquals(7, Regex("""\bload volatile i32\b""").findAll(main).count(), main)
        assertEquals(3, Regex("""\bstore volatile i32\b""").findAll(main).count(), main)
        assertEquals("41\n41\n9\n8\n7\n", runWithHelper(src, optimization = "-O2"))
    }

    @Test
    fun volatileLambdaCaptureInfersActAndRuns() {
        val src = """
            $declarations
            @rawmem act main -> i32 {
                val cell = cell_addr() bitcast Volatile[i32]
                val read: act() -> i32 = lambda { -> cell[] }
                print(read())
                return 0
            }
        """.trimIndent()
        assertEquals("41\n", runWithHelper(src))
    }

    @Test
    fun ordinaryPointerAccessDoesNotBecomeVolatile() {
        val ir = Compiler().emitLlvm(
            """
            $declarations
            @rawmem act main -> i32 {
                val cell = cell_addr() bitcast &i32
                print(cell[])
                return 0
            }
            """.trimIndent(),
        )
        val main = LlvmText.function(ir, "fn_main")
        assertTrue("load volatile" !in main, main)
        assertTrue("store volatile" !in main, main)
    }

    @Test
    fun volatileReadAndWriteRequireAct() {
        reject(
            """
            fun read(v: Volatile[i32]) -> i32 { return v[] }
            act main -> i32 { return 0 }
            """,
            "fun 不能执行 volatile 读取",
        )
        reject(
            """
            fun write(v: Volatile[i32]) { v[] = 1 }
            act main -> i32 { return 0 }
            """,
            "fun 不能执行 volatile 写入",
        )
    }

    @Test
    fun volatileMemoryDomainIsChecked() {
        reject("fun f(v: Volatile[string]) {}\nact main -> i32 { return 0 }", "只支持标量或定长标量数组")
        reject("fun f(v: Volatile[[i32]]) {}\nact main -> i32 { return 0 }", "只支持标量或定长标量数组")
    }

    @Test
    fun volatileWholeArrayUsesDeterministicForwardChunks() {
        val ir = Compiler().emitLlvm(
            """
            @rawmem act main -> i32 {
                val src = 0'u64 bitcast *i32 bitcast Volatile[[i32, 3]]
                val dst = 0'u64 bitcast *i32 bitcast Volatile[[i32, 3]]
                dst[] = src[]
                return 0
            }
            """.trimIndent(),
        )
        val main = LlvmText.function(ir, "fn_main")
        val accesses = main.lines().map { it.trim() }.filter { Regex("""\b(load|store) volatile""").containsMatchIn(it) }
        // 12 字节按 8 + 4 拆分；所有源读取先于任何目标写入。
        assertEquals(4, accesses.size, main)
        assertTrue(accesses[0].contains("load volatile i64"), accesses.toString())
        assertTrue(accesses[1].contains("load volatile i32"), accesses.toString())
        assertTrue(accesses[2].contains("store volatile i64"), accesses.toString())
        assertTrue(accesses[3].contains("store volatile i32"), accesses.toString())
    }

    @Test
    fun volatileWholeArrayUsesWidestPlannedAccess() {
        val src = """
            @rawmem act main -> i32 {
                val src = 0'u64 bitcast *i32 bitcast Volatile[[i32, 4]]
                val dst = 0'u64 bitcast *i32 bitcast Volatile[[i32, 4]]
                dst[] = src[]
                return 0
            }
        """.trimIndent()
        for (arch in listOf("amd64", "arm64")) {
            val ir = Compiler(target = Target.byKey(arch)!!).emitLlvm(src, "test.lm")
            val main = LlvmText.function(ir, "fn_main")
            assertEquals(1, Regex("""\bload volatile i128\b""").findAll(main).count(), main)
            assertEquals(1, Regex("""\bstore volatile i128\b""").findAll(main).count(), main)
        }
        for (arch in listOf("ia32", "thumbv7m")) {
            val ir = Compiler(target = Target.byKey(arch)!!).emitLlvm(src, "test.lm")
            val main = LlvmText.function(ir, "fn_main")
            assertEquals(4, Regex("""\bload volatile i32\b""").findAll(main).count(), main)
            assertEquals(4, Regex("""\bstore volatile i32\b""").findAll(main).count(), main)
        }
    }

    @Test
    fun volatileWholeCopyUsesFullSourceSnapshotWhenOverlapping() {
        val out = runWithHelper(
            """
            $declarations
            @rawmem act main -> i32 {
                val src = overlap_addr(0) bitcast Volatile[[i32, 3]]
                val dst = overlap_addr(1) bitcast Volatile[[i32, 3]]
                dst[] = src[]

                val result = overlap_addr(0) bitcast &[i32, 6]
                for i in 0..6 { print(result[i]) }
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("0\n0\n1\n2\n4\n5\n", out)
    }

    @Test
    fun volatileScalarOnlyAcceptsZeroSubscript() {
        reject(
            """
            act f(v: Volatile[i32]) -> i32 { return v[1] }
            act main -> i32 { return 0 }
            """,
            "只接受 [0]",
        )
    }

    @Test
    fun volatileArrayConstantOobIsRejected() {
        reject(
            """
            act f(v: Volatile[[i32, 4]]) -> i32 { return v[4] }
            act main -> i32 { return 0 }
            """,
            "下标 4 越界",
        )
    }

    @Test
    fun volatileArrayRuntimeOobUsesExistingBoundsCheck() {
        val out = runWithHelper(
            """
            $declarations
            @rawmem act main -> i32 {
                val cells = cells_addr() bitcast Volatile[[i32, 4]]
                val i: i32 = 7
                print(cells[i])
                return 0
            }
            """.trimIndent(),
            expectFail = true,
        )
        assertTrue("rt: index out of bounds" in out, out)
    }

    @Test
    fun volatileConstructionUsesRawmemBitcast() {
        reject(
            """
            act convert(p: &i32) { val v = p bitcast Volatile[i32] }
            act main -> i32 { return 0 }
            """,
            "属于 @rawmem 能力域",
        )
        reject(
            """
            @rawmem act convert(p: &i32) { val v = p as Volatile[i32] }
            act main -> i32 { return 0 }
            """,
            "指针转换只能用 bitcast",
        )
    }

    @Test
    fun parallelVolatileAssignmentUsesTheSameChecks() {
        reject(
            """
            fun f(v: Volatile[i32]) {
                var x: i32 = 0
                (v[0], x) = (7, 8)
            }
            act main -> i32 { return 0 }
            """,
            "fun 不能执行 volatile 下标访问",
        )
        reject(
            """
            act f(v: Volatile[i32]) {
                var x: i32 = 0
                (v[1], x) = (7, 8)
            }
            act main -> i32 { return 0 }
            """,
            "只接受 [0]",
        )
        reject(
            """
            @rawmem act f(v: Volatile[[i32, 4]]) {
                var x: i32 = 0
                (v[4], x) = (7, 8)
            }
            act main -> i32 { return 0 }
            """,
            "下标 4 越界",
        )
    }

    @Test
    fun parallelVolatileAssignmentWritesTheSelectedElement() {
        val out = runWithHelper(
            """
            $declarations
            @rawmem act main -> i32 {
                val cell = cell_addr() bitcast Volatile[i32]
                var x: i32 = 0
                (cell[0], x) = (7, 8)
                print(cell[])
                print(x)
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("7\n8\n", out)
    }

    @Test
    fun mutRejectsPointerViewsInsteadOfReachingBackend() {
        reject(
            """
            $declarations
            @rawmem act main -> i32 {
                val cell = cell_addr() bitcast Volatile[i32]
                val box = mut(cell)
                return 0
            }
            """,
            "mut[T] 暂不支持指针视图元素",
        )
        reject(
            """
            $declarations
            @rawmem act main -> i32 {
                val cell = cell_addr() bitcast &i32
                val box = mut(cell)
                return 0
            }
            """,
            "mut[T] 暂不支持指针视图元素",
        )
    }

    @Test
    fun volatileFlagParticipatesInGenericUnification() {
        val ordinary = SemaType.Ptr(SemaType.I32)
        val volatile = SemaType.Ptr(SemaType.I32, volatile = true)
        assertFalse(unifyGeneric(volatile, ordinary, mutableMapOf()))
        assertTrue(unifyGeneric(volatile, volatile, mutableMapOf()))
    }

    @Test
    fun volatileAccessIsTargetIndependent() {
        val src = """
            @rawmem act main -> i32 {
                val status = 0'u64 bitcast *u32 bitcast Volatile[u32]
                status[] = 1'u32
                return 0
            }
        """.trimIndent()
        for (arch in listOf("amd64", "arm64", "ia32", "thumbv7m")) {
            val target = Target.byKey(arch)!!
            val ir = Compiler(target = target).emitLlvm(src, "test.lm")
            val main = LlvmText.function(ir, "fn_main")
            assertEquals(1, Regex("""\bstore volatile i32\b""").findAll(main).count(), "$arch:\n$main")
        }
    }

    @Test
    fun volatileViewIsNotAnFfiSignatureType() {
        reject(
            """
            @normal ffi act touch(p: Volatile[i32])
            act main -> i32 { return 0 }
            """,
            "暂不作为 FFI 签名类型",
        )
    }
}
