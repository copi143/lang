package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 名称与模块：UFCS、标记、use 装载与名称解析类报错。 */
class NameModuleTest : LumosTest() {
    @Test
    fun ufcsIsSugar() {
        val src = """
            fun twice(x: i32) -> i32 { return x + x }
            act main -> i32 {
                print(3.twice())
                print(len("ab"))
                print("ab".len())
                return 0
            }
        """.trimIndent()
        assertEquals("6\n2\n2\n", runProgram(src))
    }

    @Test
    fun omitEmptyParamList() {
        val src = """
            fun answer -> i32 { return 42 }
            act main -> i32 {
                print(answer())
                return 0
            }
        """.trimIndent()
        assertEquals("42\n", runProgram(src))
    }

    @Test
    fun markIsCompileTimeOnly() {
        val src = """
            mark Read
            fun f(n: i32, r: Read) -> i32 { return n + 1 }
            act main -> i32 {
                val r = Read
                print(f(41, r))
                print(f(1, Read))
                return 0
            }
        """.trimIndent()
        assertEquals("42\n2\n", runProgram(src))
        val ir = Compiler().emitLlvm(src)
        assertTrue("Read" !in ir)
    }

    @Test
    fun markMustBeVal() {
        val src = """
            mark Read
            act main -> i32 {
                var r = Read
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("标记只能用 val") })
    }

    @Test
    fun underscoreIsAName() {
        val src = """
            fun f(_: i32) -> i32 { return 1 }
            act main -> i32 {
                print(f(0))
                return 0
            }
        """.trimIndent()
        assertEquals("1\n", runProgram(src))
    }

    @Test
    fun useImportsDecls() {
        // 文件根语义:use 经别名限定访问(pub 面);裸名不再平铺。
        val src = """
            use list = "list.lm"
            act main -> i32 {
                var xs = list.ListI32#{ buf: array(2), len: 0 }
                list.add(xs, 7)
                print(xs.len)
                print(xs.buf[0])
                return 0
            }
        """.trimIndent()
        assertEquals("1\n7\n", runProgram(src, "examples/user.lm"))
    }

    @Test
    fun privateNamesNotExported() {
        // 非 pub 声明不可经别名访问(点名额)。
        val src = """
            use list = "list.lm"
            act main -> i32 { val x = list.helper(1) ; return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src, "examples/user.lm") }
        assertTrue(err.diagnostics.any { it.message.contains("未导出") })
    }

    @Test
    fun moduleConstAndTypeQualifiedAccess() {
        // pub val 常量与类型位的限定访问(lib.Limit / lib.Point 标注与构造)。
        val dir = Files.createTempDirectory("langns")
        dir.resolve("lib.lm").toFile().writeText(
            """pub val Limit: i32 = 99
pub struct Point { x: i32 }
"""
        )
        val main = dir.resolve("main.lm")
        main.toFile().writeText(
            """use lib = "lib.lm"
act main() -> i32 {
    print(lib.Limit)
    val p: lib.Point = lib.Point#{ x: 5 }
    print(p.x)
    return 0
}
"""
        )
        assertEquals("99\n5\n", runProgram(main.toFile().readText(), main.toString()))
        // 非 pub 常量拒绝。
        main.toFile().writeText(
            """use lib = "lib.lm"
act main() -> i32 { print(lib.secret) ; return 0 }
"""
        )
        dir.resolve("lib.lm").toFile().writeText("val secret: i32 = 7\npub val Limit: i32 = 99\n")
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(main.toFile().readText(), main.toString())
        }
        assertTrue(err.diagnostics.any { it.message.contains("未导出") })
    }

    @Test
    fun globImportAndPatternRename() {
        val dir = Files.createTempDirectory("langglob")
        dir.resolve("lib.lm").toFile().writeText(
            """pub val Limit: i32 = 99
pub fun double(x: i32) -> i32 = x * 2
"""
        )
        val main = dir.resolve("main.lm")
        // 裸通导:目标 pub 面展平进文件根。
        main.toFile().writeText(
            """use "lib.lm.*"
act main() -> i32 { print(Limit) ; print(double(21)) ; return 0 }
"""
        )
        assertEquals("99\n42\n", runProgram(main.toFile().readText(), main.toString()))
        // 模式改名(前缀):每名 n → "L" + n。
        main.toFile().writeText(
            """use L* = "lib.lm.*"
act main() -> i32 { print(LLimit) ; print(Ldouble(5)) ; return 0 }
"""
        )
        assertEquals("99\n10\n", runProgram(main.toFile().readText(), main.toString()))
        // 显式声明 shadow 通导(显式优先于 glob)。
        main.toFile().writeText(
            """use "lib.lm.*"
pub val Limit: i32 = 77
act main() -> i32 { print(Limit) ; return 0 }
"""
        )
        assertEquals("77\n", runProgram(main.toFile().readText(), main.toString()))
        // 通导同名冲突:使用点点名,指向限定式。
        dir.resolve("lib3.lm").toFile().writeText("pub val Limit: i32 = 55\n")
        main.toFile().writeText(
            """use "lib.lm.*"
use "lib3.lm.*"
act main() -> i32 { print(Limit) ; return 0 }
"""
        )
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(main.toFile().readText(), main.toString())
        }
        assertTrue(err.diagnostics.any { it.message.contains("来自多个通配导入") })
    }

    @Test
    fun directoryImportEndToEnd() {
        val dir = Files.createTempDirectory("langdir")
        val mod = dir.resolve("mymod").let { Files.createDirectories(it); it }
        Files.createDirectories(mod.resolve("mydir"))
        mod.resolve("a.lm").toFile().writeText(
            """pub fun fa() -> i32 = 1
pub fun usesB() -> i32 = b.fb()
"""
        )
        mod.resolve("b.lm").toFile().writeText("pub fun fb() -> i32 = 2\n")
        mod.resolve("mydir").resolve("c.lm").toFile().writeText("pub fun fc() -> i32 = 30\n")
        val main = dir.resolve("main.lm")
        main.toFile().writeText(
            """use mymod = "mymod"
act main() -> i32 {
    print(mymod.fa())
    print(mymod.fb())
    print(mymod.usesB())
    print(mymod.fc())
    return 0
}
"""
        )
        // 虚拟模块 = 成员 pub 面并集;成员互见(a 里裸 b.fb);子目录递归并入。
        assertEquals("1\n2\n2\n30\n", runProgram(main.toFile().readText(), main.toString()))
        // 隐藏成员排除。
        Files.createDirectories(mod.resolve(".hidden"))
        mod.resolve(".hidden").resolve("x.lm").toFile().writeText("pub fun h() -> i32 = 9\n")
        main.toFile().writeText(
            """use mymod = "mymod"
act main() -> i32 { print(mymod.h()) ; return 0 }
"""
        )
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(main.toFile().readText(), main.toString())
        }
        assertTrue(err.diagnostics.any { it.message.contains("未导出") })
    }

    @Test
    fun directoryScanDiscipline() {
        // 预导入冲突点名;非法目录名点名。
        val dir = Files.createTempDirectory("langdir2")
        val mod = Files.createDirectories(dir.resolve("m1"))
        mod.resolve("i32.lm").toFile().writeText("pub fun f() -> i32 = 1\n")
        val main = dir.resolve("main.lm")
        main.toFile().writeText("use m1 = \"m1\"\nact main() -> i32 { return 0 }\n")
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(main.toFile().readText(), main.toString())
        }
        assertTrue(err.diagnostics.any { it.message.contains("与默认预导入同名") })
        Files.createDirectories(dir.resolve("x.lm"))
        main.toFile().writeText("use m2 = \"x.lm\"\nact main() -> i32 { return 0 }\n")
        val err2 = assertFailsWith<CompileError> {
            Compiler().emitLlvm(main.toFile().readText(), main.toString())
        }
        assertTrue(err2.diagnostics.any { it.message.contains("目录名不能带后缀") })
    }

    @Test
    fun useMissingFile() {
        val src = """
            use "nope.lm"
            act main -> i32 { return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src, "examples/user.lm") }
        assertTrue(err.diagnostics.any { it.message.contains("找不到文件") })
    }

    @Test
    fun useCycleShieldsNotRejects() {
        // 契约翻转:深环静默装载(折返名由屏蔽规则处理),编译通过。
        val dir = Files.createTempDirectory("languse")
        dir.resolve("a.lm").toFile().writeText(
            """pub fun fa() -> i32 = 1
use b = "b.lm"
act main -> i32 { return 0 }
"""
        )
        dir.resolve("b.lm").toFile().writeText(
            """use a = "a.lm"
pub fun fb() -> i32 = 2
"""
        )
        val a = dir.resolve("a.lm")
        Compiler().emitLlvm(a.toFile().readText(), a.toString())
    }

    @Test
    fun ringNamesAreShielded() {
        // a→b→a:在 a 中经 b 访问折返名 b.fa 报"被屏蔽"。
        val dir = Files.createTempDirectory("languse")
        dir.resolve("a.lm").toFile().writeText(
            """pub fun fa() -> i32 = 1
use b = "b.lm"
act main -> i32 { return b.fa() }
"""
        )
        dir.resolve("b.lm").toFile().writeText(
            """pub use a = "a.lm"
pub fun fb() -> i32 = a.fa()
"""
        )
        val a = dir.resolve("a.lm")
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(a.toFile().readText(), a.toString()) }
        assertTrue(err.diagnostics.any { it.message.contains("被屏蔽") })
    }

    @Test
    fun useSelfCycleRejected() {
        val dir = Files.createTempDirectory("languse")
        dir.resolve("a.lm").toFile().writeText(
            """use a = "a.lm"
act main -> i32 { return 0 }
"""
        )
        val a = dir.resolve("a.lm")
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(a.toFile().readText(), a.toString()) }
        assertTrue(err.diagnostics.any { it.message.contains("自环") })
    }

    @Test
    fun duplicateStructIsRejected() {
        assertDiagnostic(
            "struct Point { x: i32 y: i32 }\nstruct Point { x: i32 }\nact main -> i32 { return 0 }",
            "重复的结构体 Point",
        )
    }

    @Test
    fun duplicateFunIsRejected() {
        assertDiagnostic(
            "fun f() -> i32 { return 1 }\nfun f() -> i32 { return 2 }\nact main -> i32 { print(f()) }",
            "重复的函数 f",
        )
    }

    @Test
    fun duplicateLocalNameIsRejected() {
        assertDiagnostic("act main -> i32 { val a = 1; val a = 2;  print(a) }", "重复的名字 a")
    }

    @Test
    fun unknownStructIsRejected() {
        assertDiagnostic("act main -> i32 { val p = Nope#{ x: 1 } }", "未知结构体 Nope")
    }

    @Test
    fun structFieldNotFoundIsRejected() {
        assertDiagnostic(
            "struct Point { x: i32 y: i32 }\nact main -> i32 { val a = Point#{ x: 1, y: 2 } ; print(a.z) }",
            "Point 没有字段 z",
        )
    }

    @Test
    fun unknownVariantInMatchIsRejected() {
        assertDiagnostic(
            """variant Err { boom }
            fun f(e: Err) -> i32 {
                return match e {
                    boom => 1
                    nope(3) => 2
                    _ => 0
                }
            }
            act main -> i32 { }
            """.trimIndent(),
            "未知变体 nope",
        )
    }

    @Test
    fun patternNeedsPayloadBinding() {
        assertDiagnostic(
            """variant Val { none, some(i32) }
            fun f(v: Val) -> i32 {
                return match v {
                    none => 0
                    some => 2
                }
            }
            act main -> i32 { print(f(some(1))) }
            """.trimIndent(),
            "some 需要绑定载荷",
        )
    }
}
