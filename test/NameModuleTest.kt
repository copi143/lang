package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.fs.TempDirs
import java.nio.file.Files
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 名称与模块：UFCS、标记、use 装载与名称解析类报错。 */
class NameModuleTest : LumosTest() {
    @Test
    fun ufcsIsSugar() = this run """
    fun twice(x: i32) -> i32 { return x + x }
    act main -> i32 {
        print((3).twice())
        print(len("ab"))
        print("ab".len())
        return 0
    }
    """ expect "6\n2\n2\n"

    @Test
    fun omitEmptyParamList() = this run """
    fun answer -> i32 { return 42 }
    act main -> i32 {
        print(answer())
        return 0
    }
    """ expect "42\n"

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
        this run src expect "42\n2\n"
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
    fun underscoreIsAName() = this run """
    fun f(_: i32) -> i32 { return 1 }
    act main -> i32 {
        print(f(0))
        return 0
    }
    """ expect "1\n"

    @Test
    fun useImportsDecls() = this fileName "examples/no-manifest/algorithms/user.lm" run """
    use list = "list.lm"
    act main -> i32 {
        var xs = list.ListI32#{ buf: array(2), len: 0 }
        list.add(xs, 7)
        print(xs.len)
        print(xs.buf[0])
        return 0
    }
    """ expect "1\n7\n"

    @Test
    fun privateNamesNotExported() {
        // prv 声明不可经别名访问(点名额);什么都不写的声明是包内可见,同包的导入者看得到。
        val src = """
            use list = "list.lm"
            act main -> i32 { val x = list.helper(1) ; return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src, "examples/no-manifest/algorithms/user.lm") }
        assertTrue(err.diagnostics.any { it.message.contains("未导出") })
    }

    @Test
    fun moduleConstAndTypeQualifiedAccess() {
        // pub val 常量与类型位的限定访问(lib.Limit / lib.Point 标注与构造)。
        val dir = TempDirs.create("langns")
        dir.resolve("lib.lm").toFile().writeText(
            """pub val Limit: i32 = 99
pub struct Point {x: i32}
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
        main.toFile().writeText(
            """use lib = "lib.lm"
act main() -> i32 { print(lib.secret) ; return 0 }
"""
        )
        // prv 常量拒绝(没写 prv 的常量按默认是包内可见,同包导入者能访问)。
        dir.resolve("lib.lm").toFile().writeText("prv val secret: i32 = 7\npub val Limit: i32 = 99\n")
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(main.toFile().readText(), main.toString())
        }
        assertTrue(err.diagnostics.any { it.message.contains("未导出") })
    }

    @Test
    fun globImportAndPatternRename() {
        val dir = TempDirs.create("langglob")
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
        val dir = TempDirs.create("langdir")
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
        val dir = TempDirs.create("langdir2")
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
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src, "examples/no-manifest/algorithms/user.lm") }
        assertTrue(err.diagnostics.any { it.message.contains("找不到文件") })
    }

    @Test
    fun useCycleShieldsNotRejects() {
        // 契约翻转:深环静默装载(折返名由屏蔽规则处理),编译通过。
        val dir = TempDirs.create("languse")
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
        val dir = TempDirs.create("languse")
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
        val dir = TempDirs.create("languse")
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
    fun duplicateStructIsRejected() = this run "struct Point { x: i32, y: i32 }\nstruct Point {x: i32}\nact main -> i32 { return 0 }" compile "重复的结构体 Point"

    @Test
    fun duplicateFunIsRejected() = this run "fun f() -> i32 { return 1 }\nfun f() -> i32 { return 2 }\nact main -> i32 { print(f()) }" compile "重复的函数 f"

    @Test
    fun duplicateLocalNameIsRejected() = this run "act main -> i32 { val a = 1; val a = 2;  print(a) }" compile "重复的名字 a"

    @Test
    fun unknownStructIsRejected() = this run "act main -> i32 { val p = Nope#{ x: 1 } }" compile "未知结构体 Nope"

    @Test
    fun structFieldNotFoundIsRejected() = this run "struct Point { x: i32, y: i32 }\nact main -> i32 { val a = Point#{ x: 1, y: 2 } ; print(a.z) }" compile "Point 没有字段 z"

    @Test
    fun unknownVariantInMatchIsRejected() = this run """variant Err {boom}
            fun f(e: Err) -> i32 {
                return match e {
                    boom => 1
                    nope(3) => 2
                    _ => 0
                }
            }
            act main -> i32 { }
            """ compile "未知变体 nope"

    @Test
    fun patternNeedsPayloadBinding() = this run """variant Val {none, some(i32)}
            fun f(v: Val) -> i32 {
                return match v {
                    none => 0
                    some => 2
                }
            }
            act main -> i32 { print(f(some(1))) }
            """ compile "some 需要绑定载荷"
    // 重写后的限定引用在重查时幂等:省略类型的顶层常量先推导、后体检查,同一初值检查两遍。
    // 模块常量(lib.N)的引用经 Check 重写为名字引用,此前第二遍又按字段访问解析,
    // 误报「只能对结构体取字段」。
    @Test
    fun qualifiedConstRefSurvivesRecheck() {
        val dir = TempDirs.create("langrecheck")
        dir.resolve("lib.lm").toFile().writeText("pub val N: i32 = 7\n")
        val main = dir.resolve("main.lm")
        main.toFile().writeText(
            """use lib = "lib.lm"
val K = lib.N
val K2 = K + 1
act main() -> i32 {
    print(K)
    print(K2)
    return 0
}
"""
        )
        assertEquals("7\n8\n", runProgram(main.toFile().readText(), main.toString()))
    }
}
