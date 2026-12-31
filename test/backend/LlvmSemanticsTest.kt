package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import lumos.shared.diag.CompileError

/** LLVM 后端的端到端语义覆盖。 */
class LlvmSemanticsTest {
    private fun runs(src: String, expected: String) {
        assertEquals(expected, LlvmTestSupport.jitRun(src))
    }

    @Test
    fun floatAndCharBuiltins() {
        runs(
            """
            act main -> i32 {
                print(2.5'f64 + 0.5)
                print(codepoint('A))
                print(chr(20013))
                return 0
            }
            """.trimIndent(),
            "3\n65\n中\n",
        )
    }

    @Test
    fun structDeepEqualityCoversObjectFields() {
        // 回归:struct 的对象字段必须递归深比较(对象数组/嵌套 struct/MIXED
        // 变体字段),平铺 memcmp 会退化成指针比较,内容相等的不同对象误判不等。
        runs(
            """
            struct Inner {
                tag: i32,
                name: string,
            }
            struct Outer {
                words: [string],
                inner: Inner,
            }
            variant Opt {
                some(string),
                none,
            }
            struct Holder {
                v: Opt,
                flag: bool,
            }
            act main -> i32 {
                val a = Outer#{ words: #["x", "y"], inner: Inner#{ tag: 1, name: "n" } }
                val b = Outer#{ words: #["x", "y"], inner: Inner#{ tag: 1, name: "n" } }
                print(if a == b { 1 } else { 0 })
                val c = Outer#{ words: #["x", "z"], inner: Inner#{ tag: 1, name: "n" } }
                print(if a == c { 1 } else { 0 })
                val h1 = Holder#{ v: some("q"), flag: true }
                val h2 = Holder#{ v: some("q"), flag: true }
                val h3 = Holder#{ v: some("r"), flag: true }
                print(if h1 == h2 { 1 } else { 0 })
                print(if h1 == h3 { 1 } else { 0 })
                print(if h1.flag { 7 } else { 8 })
                return 0
            }
            """.trimIndent(),
            "1\n0\n1\n0\n7\n",
        )
    }

    @Test
    fun boolStructFieldsRoundTrip() {
        // record 与 MIXED(含对象字段)两种 struct 的 bool 字段都按 i32 槽
        // 存取(zext 入槽 / 截断读出)。
        runs(
            """
            struct T {
                b: bool,
                x: i32,
            }
            struct M {
                s: string,
                b: bool,
            }
            act main -> i32 {
                val t = T#{ b: true, x: 7 }
                print(if t.b { 1 } else { 0 })
                val m = M#{ s: "w", b: false }
                print(if m.b { 1 } else { 0 })
                print(m.s)
                var u = T#{ b: true, x: 1 }
                u.b = false
                u.x = 9
                print(if u.b { 1 } else { 0 })
                print(u.x)
                return 0
            }
            """.trimIndent(),
            "1\n0\nw\n0\n9\n",
        )
    }

    @Test
    fun recursionAndShortCircuit() {
        runs(
            """
            fun fact(n: i32) -> i32 {
                if n <= 1 { return 1 }
                return n * fact(n - 1)
            }
            fun dead() -> i32 { return 1 }
            act main -> i32 {
                print(fact(5))
                print(if false && dead() == 1 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "120\n0\n",
        )
    }

    @Test
    fun flatStructVarWriteback() {
        runs(
            """
            struct Point { x: i32, y: i32 }
            fun add(inout p: Point, n: i32) {
                p.x = p.x + n
                p.y = p.y + n
            }
            act main -> i32 {
                var p = Point#{ x: 1, y: 2 }
                add(p, 10)
                print(p.x)
                print(p.y)
                return 0
            }
            """.trimIndent(),
            "11\n12\n",
        )
    }

    @Test
    fun mixedStructCopyOnWrite() {
        runs(
            """
            struct Box {n: i32, s: string}
            act main -> i32 {
                var a = Box#{ n: 1, s: "a" }
                var b = a
                b.s = "b"
                b.n = 2
                print(a.s)
                print(a.n)
                print(b.s)
                print(b.n)
                return 0
            }
            """.trimIndent(),
            "a\n1\nb\n2\n",
        )
    }

    @Test
    fun payloadVariantMatch() {
        runs(
            """
            variant Val {none, some(i32)}
            fun get(v: Val) -> i32 {
                return match v {
                    none => 0
                    some(x) => x
                }
            }
            act main -> i32 {
                print(get(some(42)))
                print(get(none))
                return 0
            }
            """.trimIndent(),
            "42\n0\n",
        )
    }

    @Test
    fun arrayCowAndForEachBreak() {
        runs(
            """
            act main -> i32 {
                var a = array(4)
                a[0] = 1
                a[1] = 2
                a[2] = 3
                a[3] = 4
                var b = a
                b[0] = 9
                var s = 0
                for x in a {
                    if x == 3 { break }
                    s = s + x
                }
                print(a[0])
                print(b[0])
                print(s)
                return 0
            }
            """.trimIndent(),
            "1\n9\n3\n",
        )
    }

    @Test
    fun resultWrapAndFail() {
        runs(
            """
            variant Err {bad}
            fun f(n: i32) -> i32 or Err {
                if n < 0 { fail bad }
                return n * 2
            }
            act main -> i32 {
                print(f(4) or -1)
                print(f(-1) or -1)
                val r = f(3) as Result
                print(r or -1)
                return 0
            }
            """.trimIndent(),
            "8\n-1\n6\n",
        )
    }

    @Test
    fun nestedClosureCapture() {
        runs(
            """
            act main -> i32 {
                val x = 10
                val f = lambda { *y: i32 ->
                    val g = lambda { *z: i32 -> x + y + z }
                    g(1)
                }
                print(f(2))
                return 0
            }
            """.trimIndent(),
            "13\n",
        )
    }

    @Test
    fun returnedLambdaKeepsCapture() {
        runs(
            """
            fun maker(n: i32) -> fun(i32) -> i32 {
                return lambda { *x: i32 -> n + x }
            }
            act main -> i32 {
                val f = maker(5)
                print(f(3))
                return 0
            }
            """.trimIndent(),
            "8\n",
        )
    }

    @Test
    fun nonLocalFailThroughForEach() {
        runs(
            """
            act forEach(xs: [i32], f: act(i32) -> unit) -> unit {
                var i = 0
                val n = len(xs)
                while i < n {
                    f(xs[i])
                    i = i + 1
                }
            }
            variant Err {bad}
            act check(xs: [i32]) -> i32 or Err {
                forEach(xs) { *n: i32 -> if n < 0 { fail bad } }
                return 0
            }
            act main -> i32 {
                var xs = array(3)
                xs[0] = 1
                xs[1] = -2
                xs[2] = 3
                print(check(xs) or -1)
                return 0
            }
            """.trimIndent(),
            "-1\n",
        )
    }

    @Test
    fun unicodeStringIndexAndBytes() {
        runs(
            """
            act main -> i32 {
                val s = "hé"
                print(len(s))
                print(s[1])
                print(len(bytes(s)))
                val t = "中"
                for ch in t {
                    print(codepoint(ch))
                }
                return 0
            }
            """.trimIndent(),
            "2\né\n3\n20013\n",
        )
    }

    @Test
    fun unitEarlyReturnStopsLoop() {
        runs(
            """
            act stopAt(n: i32) -> unit {
                var i = 0
                while true {
                    if i == n { return }
                    i = i + 1
                }
            }
            act main -> i32 {
                stopAt(3)
                print(3)
                return 0
            }
            """.trimIndent(),
            "3\n",
        )
    }

    @Test
    fun shadowedVarParameterStillWritesBackParameter() {
        runs(
            """
            act set(inout n: i32) -> unit {
                n = 7
                if true {
                    val n = 99
                    return
                }
            }
            act main -> i32 {
                var n = 2
                set(n)
                print(n)
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

    @Test
    fun ffiAbsCall() {
        runs(
            """
            @normal ffi fun abs(x: i32) -> i32

            act main -> i32 {
                print(abs(-42))
                return 0
            }
            """.trimIndent(),
            "42\n",
        )
    }

    @Test
    fun ffiWidthAlignment() {
        // i9~i15 对齐到 i16，i17~i31 对齐到 i32；仅验证编译生成符合 C ABI 的 LLVM IR
        val src = """
            @normal ffi fun narrow(x: i12) -> i12
            @normal ffi fun wide(x: i20) -> i20
            act main -> i32 { return 0 }
        """.trimIndent()
        val ir = LlvmTestSupport.emit(src)
        assertTrue(ir.contains("declare i16 @narrow(i16)"))
        assertTrue(ir.contains("declare i32 @wide(i32)"))
    }

    @Test
    fun ffiReturnPtrRejected() {
        // ffi 返回不能是 &T，只能是 *T
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                @rawmem ffi fun bad() -> &i32 { return 0'i64 bitcast &i32 }
                act main -> i32 { return 0 }
                """.trimIndent(),
                "test.lm",
            )
        }
        val msgs = err.diagnostics.map { it.message }.joinToString("\n")
        assertTrue(msgs.contains("ffi 返回不能是 &T"), "消息: $msgs")
    }

    @Test
    fun ffiReturnAddrOk() {
        // ffi 返回 *T 应该成功
        val src = """
            @rawmem ffi fun getAddr() -> *i32
            act main -> i32 { return 0 }
        """.trimIndent()
        val ir = LlvmTestSupport.emit(src)
        assertTrue(ir.contains("declare ptr @getAddr()"))
    }

    @Test
    fun ptrAddrBitcast() {
        // &T <-> *T bitcast 允许
        val src = """
            @rawmem act main -> i32 {
                val a: *i32 = 0'i64 bitcast *i32
                val p: &i32 = a bitcast &i32
                return 0
            }
        """.trimIndent()
        // 编译成功且无错误即通过
        val ir = LlvmTestSupport.emit(src)
        assertTrue(ir.isNotEmpty())
    }

    @Test
    fun addrI64Bitcast() {
        // *T <-> i64 bitcast 允许
        val src = """
            @rawmem act main -> i32 {
                val a: *i32 = 0'i64 bitcast *i32
                val v: i64 = a bitcast i64
                return v to i32
            }
        """.trimIndent()
        val ir = LlvmTestSupport.emit(src)
        assertTrue(ir.contains("bitcast") || ir.contains("inttoptr") || ir.contains("ptrtoint"))
    }

    @Test
    fun ptrI64BitcastRejected() {
        // &T <-> i64 禁止
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                @rawmem act main -> i32 {
                    val p: &i32 = 0'i64 bitcast &i32
                    val v: i64 = p bitcast i64
                    return v to i32
                }
                """.trimIndent(),
                "test.lm",
            )
        }
        val msgs = err.diagnostics.map { it.message }.joinToString("\n")
        assertTrue(msgs.contains("禁止的指针转换"), "消息: $msgs")
    }

    @Test
    fun nestedPtrRejected() {
        // 嵌套指针禁止
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                @rawmem act main -> i32 {
                    val a: *&i32 = 0'i64 bitcast *&i32
                    return 0
                }
                """.trimIndent(),
                "test.lm",
            )
        }
        val msgs = err.diagnostics.map { it.message }.joinToString("\n")
        assertTrue(msgs.contains("禁止嵌套指针类型"), "消息: $msgs")
    }

    @Test
    fun ptrDerefRead() {
        // &T ptr[] 解引用读取：*T -> bitcast &T -> ptr[]
        val src = """
            @rawmem ffi fun getRawAddr() -> *i32
            @rawmem act main -> i32 {
                val a: *i32 = getRawAddr()
                val p: &i32 = a bitcast &i32
                val x: i32 = p[]
                return x
            }
        """.trimIndent()
        val ir = LlvmTestSupport.emit(src)
        assertTrue(ir.contains("load"), "IR 应该包含 load 指令: $ir")
    }

    @Test
    fun addrCannotDerefDirectly() {
        // *T 不能直接 ptr[] 解引用
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                @rawmem act main -> i32 {
                    val a: *i32 = 0'i64 bitcast *i32
                    val x: i32 = a[]
                    return x
                }
                """.trimIndent(),
                "test.lm",
            )
        }
        val msgs = err.diagnostics.map { it.message }.joinToString("\n")
        assertTrue(msgs.contains("*T 不能直接解引用"), "消息: $msgs")
    }

    @Test
    fun addrThenDeref() {
        // *T -> bitcast &T -> ptr[] 解引用
        val src = """
            @rawmem ffi fun getRawAddr() -> *i32
            @rawmem act main -> i32 {
                val a: *i32 = getRawAddr()
                val p: &i32 = a bitcast &i32
                val x: i32 = p[]
                return x
            }
        """.trimIndent()
        val ir = LlvmTestSupport.emit(src)
        assertTrue(ir.contains("bitcast") || ir.contains("load"), "IR 应该包含 bitcast 或 load: $ir")
    }

    @Test
    fun failableVarStringWritebackRollsBack() {
        runs(
            """
            struct Box {s: string}
            variant Err {bad}
            fun set(inout b: Box) -> i32 or Err {
                b.s = "new"
                fail bad
            }
            act main -> i32 {
                var b = Box#{ s: "old" }
                print(set(b) or -1)
                print(b.s)
                return 0
            }
            """.trimIndent(),
            "-1\nold\n",
        )
    }

    @Test
    fun pinBasicRead() {
        // pin 块内读取 pinned 变量的地址，再解引用
        val src = """
            act main -> i32 {
                var x: i32 = 42
                pin x {
                    val y: i32 = x[]
                    print(y)
                    return 0
                }
            }
        """.trimIndent()
        assertEquals("42\n", LlvmTestSupport.jitRun(src))
    }

    @Test
    fun pinNoMutAssign() {
        // pin 块内禁止对 pinned 变量赋值
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                act main -> i32 {
                    var x: i32 = 42
                    pin x {
                        x = 99
                        return 0
                    }
                }
                """.trimIndent(),
                "test.lm",
            )
        }
        val msgs = err.diagnostics.map { it.message }.joinToString("\n")
        assertTrue(msgs.contains("pin 作用域内禁止对"), "消息: $msgs")
    }

    @Test
    fun pinNoPassToMutParam() {
        // pin 块内禁止将 pinned 变量传给 mut 参数
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                fun setVar(inout n: i32) { n = 99 }
                act main -> i32 {
                    var x: i32 = 42
                    pin x {
                        setVar(x)
                        return 0
                    }
                }
                """.trimIndent(),
                "test.lm",
            )
        }
        val msgs = err.diagnostics.map { it.message }.joinToString("\n")
        assertTrue(msgs.contains("pin 作用域内禁止将"), "消息: $msgs")
    }

    @Test
    fun pinNoReturnPinned() {
        // pin 块内禁止返回 pinned 变量
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                act main -> i32 {
                    var x: i32 = 42
                    pin x {
                        return x
                    }
                }
                """.trimIndent(),
                "test.lm",
            )
        }
        val msgs = err.diagnostics.map { it.message }.joinToString("\n")
        assertTrue(msgs.contains("pin 作用域内禁止返回"), "消息: $msgs")
    }

    @Test
    fun pinValueBindingEvaluatesOnceAndIsFrozen() {
        runs(
            """
            act main -> i32 {
                var n = 41
                pin x = n + 1 {
                    n = 10
                    print(x[])
                    x[] = 7
                    print(x[])
                    print(pin y = x[] + 1 { y[] })
                }
                print(n)
                return 0
            }
            """.trimIndent(),
            "42\n7\n8\n10\n",
        )
    }

    @Test
    fun pinValueBindingPassesAddressToFfi() {
        runs(
            """
            @rawmem ffi fun memset(s: *i32, c: i32, n: i64) -> *i8
            @rawmem act main -> i32 {
                pin x = 42 {
                    memset(x bitcast *i32, 0, 4)
                    print(x[])
                    return 0
                }
            }
            """.trimIndent(),
            "0\n",
        )
    }

    @Test
    fun pinValueBindingCannotRebind() {
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                act main -> i32 {
                    pin x = 42 {
                        x = 99
                        return 0
                    }
                }
                """.trimIndent(),
                "test.lm",
            )
        }
        val msgs = err.diagnostics.map { it.message }.joinToString("\n")
        assertTrue(msgs.contains("pin 作用域内禁止对"), "消息: $msgs")
    }

    @Test
    fun narrowStructFieldRoundTrip() {
        // 窄整字段(i8)构造、写入、读取三路径往返无损。
        runs(
            """
            struct N {b: i8}
            act main -> i32 {
                var s = N#{ b: -1 }
                print(s.b)
                s.b = -3
                print(s.b)
                return 0
            }
            """.trimIndent(),
            "-1\n-3\n",
        )
    }

    @Test
    fun wideStructFieldValues() {
        // 任意宽度字段值语义:i64/i72/i128/u256 字段构造→读取→写入→再读取,
        // 值域不受 32/64 位槽影响(2..65536 位全部平等)。
        runs(
            """
            struct Wide {a: i64, b: i72, c: i128, d: u256}
            act main -> i32 {
                var s = Wide#{ a: -5000000000, b: 1000000000000, c: 12345678901234567890, d: 1 }
                print(s.a)
                print(s.b)
                print(s.c)
                s.b = 99999999999999999999
                print(s.b)
                print(s.d)
                return 0
            }
            """.trimIndent(),
            "-5000000000\n1000000000000\n12345678901234567890\n99999999999999999999\n1\n",
        )
    }

    @Test
    fun floatStructFields() {
        // 浮点字段(f32/f64)与整型字段平等。
        runs(
            """
            struct F {x: f32, y: f64}
            act main -> i32 {
                var s = F#{ x: 1.5, y: 2.25 }
                print(s.y)
                s.x = 0.5'f32
                print(s.x)
                return 0
            }
            """.trimIndent(),
            "2.25\n0.5\n",
        )
    }

    @Test
    fun wideArrayElements() {
        // 宽元素数组(i72 → 16 字节槽、i256 → 32 字节槽),下标读写值语义正常。
        runs(
            """
            act main -> i32 {
                val a: [i72, 2] = #[1000000000000, 2000000000000]
                print(a[0])
                print(a[1])
                val b: [i256, 2] = #[1, -1]
                print(b[0])
                print(b[1])
                return 0
            }
            """.trimIndent(),
            "1000000000000\n2000000000000\n1\n-1\n",
        )
    }

    @Test
    fun wideVariantPayload() {
        // >64 位变体载荷:MIXED 多单元槽,构造→match→读取值语义正常。
        runs(
            """
            variant V {Small(i8), Big(i72)}
            act main -> i32 {
                val a = Big(123456789012345)
                match a {
                    Big(v) => print(v)
                    Small(v) => print(v)
                }
                val b = Small(-7)
                match b {
                    Big(v) => print(v)
                    Small(v) => print(v)
                }
                return 0
            }
            """.trimIndent(),
            "123456789012345\n-7\n",
        )
    }

    @Test
    fun pointerValueFlowsThroughBinding() {
        // 指针值经绑定与 ANF 物化后仍是指针值(而非绑定槽地址):
        // null 地址往返 i64 必须是 0;经 ANF 临时中转同理。
        runs(
            """
            @rawmem act main -> i32 {
                val p: *i32 = 0'i64 bitcast *i32
                val n = p bitcast i64
                print(n to i32)
                val q: *i32 = p
                print(q bitcast i64 to i32)
                return 0
            }
            """.trimIndent(),
            "0\n0\n",
        )
    }

    @Test
    fun pinAddressReachesFfi() {
        // pin 的核心用例:pin 作用域内把本地变量的地址交给 FFI,写入对变量可见。
        // memset 把 x 的 4 字节清零,读回应为 0(此前会双重取址,清的是 ANF 临时槽)。
        runs(
            """
            @rawmem ffi fun memset(s: *i32, c: i32, n: i64) -> *i8
            @rawmem act main -> i32 {
                var x: i32 = 42
                pin x {
                    memset(x bitcast *i32, 0, 4)
                    print(x[])
                    return 0
                }
            }
            """.trimIndent(),
            "0\n",
        )
    }

    @Test
    fun pinInnerShadowedBindingIsIndependent() {
        // pin 按符号身份跟踪:内层同名新绑定不受外层 pin 影响。
        runs(
            """
            act main -> i32 {
                var x: i32 = 1
                pin x {
                    val x: i32 = 2
                    print(x)
                    return 0
                }
            }
            """.trimIndent(),
            "2\n",
        )
    }

    @Test
    fun pinOnParamCanPassAddress() {
        // pin 参数:val 参数同样有稳定槽地址,可交给 FFI。
        runs(
            """
            @rawmem ffi fun memset(s: *i32, c: i32, n: i64) -> *i8
            act main -> i32 {
                print(clear(7))
                return 0
            }
            @rawmem fun clear(v: i32) -> i32 {
                pin v {
                    memset(v bitcast *i32, 0, 4)
                    return v[]
                }
            }
            """.trimIndent(),
            "0\n",
        )
    }

    @Test
    fun strToAddrCastRejected() {
        // Lumos string 是堆上 Obj(头部 + 非 NUL 结尾 payload),bitcast 成 *T
        // 得到的是头部地址而非 C 字符串,语义不健全,点名拒绝。
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                @rawmem act main -> i32 {
                    val s = "hello"
                    val p = s bitcast *i8
                    return 0
                }
                """.trimIndent(),
                "test.lm",
            )
        }
        val msgs = err.diagnostics.map { it.message }.joinToString("\n")
        assertTrue(msgs.contains("禁止的指针转换"), "消息: $msgs")
    }
}
