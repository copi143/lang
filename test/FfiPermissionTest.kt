package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.fs.TempDirs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * FFI 指针权限注解(阶段 2,签名契约,见 docs/pointer-safety.md §3.2):
 * @readable/@writable/@notAlias 只对 ffi 指针参数位有意义,陈述被调方如何
 * 访问实参指向的数据——语法/类型/互斥校验 + 返回位拒绝。纯静态契约校验,
 * 不改变代码生成(权限是约定不是运行时检查)。
 */
class FfiPermissionTest {
    private fun rejects(src: String, expect: String) {
        val e = kotlin.test.assertFailsWith<CompileError> { Compiler().emitLlvm(src.trimIndent(), "test.lm") }
        assertTrue(
            e.diagnostics.any { expect in it.message },
            "诊断应含「$expect」,实际:${e.diagnostics.map { it.message }}",
        )
    }

    /** 合法的权限注解可编译(权限是静态契约,不影响代码生成)。 */
    private fun accepts(src: String) {
        Compiler().emitLlvm(src.trimIndent(), "test.lm")
    }

    @Test
    fun permissionAnnotationsOnFfiPtrParamsCompile() {
        accepts(
            """
            @normal ffi fun buf_read(@readable p: &[i32, 4]) -> i32
            @normal ffi fun buf_write(@writable p: &[i32, 4]) -> i32
            @normal ffi fun buf_noalias(@notAlias p: &[i32, 4]) -> i32
            @normal ffi fun buf_rw(@readable @notAlias p: &[i32, 4]) -> i32
            @rawmem act main -> i32 { return 0 }
            """,
        )
    }

    @Test
    fun permissionAnnotationsOnAddrParamsCompile() {
        accepts(
            """
            @rawmem ffi fun ptr_read(@readable p: *i32) -> i32
            @rawmem ffi fun ptr_write(@writable p: *i32) -> i32
            @rawmem act main -> i32 { return 0 }
            """,
        )
    }

    @Test
    fun readableWritableConflictRejected() {
        rejects(
            """
            @normal ffi fun buf_rw(@readable @writable p: &[i32, 4]) -> i32
            @rawmem act main -> i32 { return 0 }
            """,
            "@readable 与 @writable 冲突",
        )
    }

    @Test
    fun permissionOnNonPointerParamRejected() {
        rejects(
            """
            @normal ffi fun bad(@readable x: i32) -> i32
            @rawmem act main -> i32 { return 0 }
            """,
            "权限注解 @readable 只对指针通道",
        )
    }

    @Test
    fun permissionOnReturnRejected() {
        rejects(
            """
            @normal ffi fun bad(x: i32) -> @readable &[i32, 4]
            @rawmem act main -> i32 { return 0 }
            """,
            "权限注解 @readable 只对 ffi 参数位有意义",
        )
    }

    @Test
    fun permissionOnLumosFunctionRejected() {
        rejects(
            """
            @checked
            fun bad(@readable p: &[i32, 4]) -> i32 { return 0 }
            @rawmem act main -> i32 { return 0 }
            """,
            "参数/返回位注解(逃逸标记)只对 ffi 签名有意义",
        )
    }

    @Test
    fun writableCallArgMustBeWritable() {
        rejects(
            """
            @normal ffi fun fill_buf(@writable p: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val buf = view(#[0, 0, 0, 0], 4)
                return fill_buf(buf)
            }
            """,
            "@writable 实参必须是可写绑定",
        )
    }

    @Test
    fun writableCallArgAcceptsVar() {
        accepts(
            """
            @normal ffi fun fill_buf(@writable p: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                var buf = view(#[0, 0, 0, 0], 4)
                return fill_buf(buf)
            }
            """,
        )
    }

    @Test
    fun readableCallArgAcceptsVal() {
        accepts(
            """
            @normal ffi fun read_buf(@readable p: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val buf = view(#[0, 0, 0, 0], 4)
                return read_buf(buf)
            }
            """,
        )
    }

    @Test
    fun notAliasCallArgAcceptsSingle() {
        accepts(
            """
            @normal ffi fun scan_buf(@notAlias p: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val buf = view(#[0, 0, 0, 0], 4)
                return scan_buf(buf)
            }
            """,
        )
    }

    @Test
    fun notAliasArgAliasedWithOtherArgRejected() {
        rejects(
            """
            @normal ffi fun scan2(@notAlias p: &[i32, 4], q: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val buf = view(#[0, 0, 0, 0], 4)
                return scan2(buf, buf)
            }
            """,
            "@notAlias 实参 buf 与其他指针实参别名",
        )
    }

    @Test
    fun notAliasDistinctArgsAccepted() {
        accepts(
            """
            @normal ffi fun scan2(@notAlias p: &[i32, 4], q: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val a = view(#[0, 0, 0, 0], 4)
                val b = view(#[0, 0, 0, 0], 4)
                return scan2(a, b)
            }
            """,
        )
    }

    @Test
    fun notAliasWithEscRejected() {
        // 逃逸后 C 侧可留存实参,@notAlias 的别名性承诺无法跨调用维持——点名拒绝。
        rejects(
            """
            @normal ffi fun bad(@notAlias @esc p: &[i32, 4]) -> i32
            act main -> i32 { return 0 }
            """,
            "@notAlias 与 @esc 冲突",
        )
    }

    @Test
    fun notAliasWithOwnRejected() {
        rejects(
            """
            @normal ffi fun bad(@notAlias @own p: &[i32, 4]) -> i32
            act main -> i32 { return 0 }
            """,
            "@notAlias 与 @own 冲突",
        )
    }

    @Test
    fun readableWithEscAccepted() {
        // 只读 + 所有权转移:访问模式与所有权正交——合法组合。
        accepts(
            """
            @normal ffi fun keep_ref(@readable @esc p: &[i32, 4]) -> i32
            act main -> i32 { return 0 }
            """,
        )
    }

    @Test
    fun notAliasRejectsAliasedValBinding() {
        // val b = a 建立别名组,调用点两个实参同组。
        rejects(
            """
            @normal ffi fun scan2(@notAlias p: &[i32, 4], q: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val a = view(#[1, 2, 3, 4], 4)
                val b = a
                return scan2(a, b)
            }
            """,
            "@notAlias 实参 a 与其他指针实参别名",
        )
    }

    @Test
    fun notAliasAcceptsViewsOfSameArray() {
        // view 每次物化都分配并拷贝到新的连续缓冲:同一数组的两个 view 不别名。
        accepts(
            """
            @normal ffi fun scan2(@notAlias p: &[i32, 4], q: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val arr = #[1, 2, 3, 4]
                val a = view(arr, 4)
                val b = view(arr, 4)
                return scan2(a, b)
            }
            """,
        )
    }

    @Test
    fun notAliasAcceptsDirectViewExpressions() {
        // 直接传入的两个 view 调用各自新分配,互不别名。
        accepts(
            """
            @normal ffi fun scan2(@notAlias p: &[i32, 4], q: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val arr = #[1, 2, 3, 4]
                return scan2(view(arr, 4), view(arr, 4))
            }
            """,
        )
    }

    @Test
    fun notAliasRejectsAliasedCallSiteEvenIfReboundLater() {
        // 调用点 b 与 a 同组,调用后 b 重绑不能洗掉调用点的别名事实。
        rejects(
            """
            @normal ffi fun scan2(@notAlias p: &[i32, 4], q: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val a = view(#[1, 2, 3, 4], 4)
                var b = view(#[5, 6, 7, 8], 4)
                b = a
                val r = scan2(a, b)
                b = view(#[9, 9, 9, 9], 4)
                return r
            }
            """,
            "@notAlias 实参 a 与其他指针实参别名",
        )
    }

    @Test
    fun notAliasPermissionOrderIndependent() {
        // 权限注解顺序不影响 @notAlias 判定(不能只取第一个注解)。
        rejects(
            """
            @normal ffi fun scan2(@readable @notAlias p: &[i32, 4], q: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val a = view(#[1, 2, 3, 4], 4)
                return scan2(a, a)
            }
            """,
            "@notAlias 实参 a 与其他指针实参别名",
        )
    }

    @Test
    fun notAliasInsideLambdaWithCapturedDistinctViewsAccepted() {
        // lambda 捕获的独立 view 事实应带入 lambda 体,不能因空事实误报别名。
        accepts(
            """
            @normal ffi fun scan2(@notAlias p: &[i32, 4], q: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val a = view(#[1, 2, 3, 4], 4)
                val b = view(#[5, 6, 7, 8], 4)
                val f = lambda { -> scan2(a, b) }
                return f()
            }
            """,
        )
    }

    @Test
    fun notAliasInsideLambdaWithCapturedAliasedViewsRejected() {
        // 捕获的别名 view 在 lambda 体内仍应被识别为同组。
        rejects(
            """
            @normal ffi fun scan2(@notAlias p: &[i32, 4], q: &[i32, 4]) -> i32
            @rawmem act main -> i32 {
                val a = view(#[1, 2, 3, 4], 4)
                val b = a
                val f = lambda { -> scan2(a, b) }
                return f()
            }
            """,
            "@notAlias 实参 a 与其他指针实参别名",
        )
    }

    @Test
    fun writableWithOwnAccepted() {
        // 可写 + 所有权转移:C 侧写后拥有——合法组合。
        accepts(
            """
            @normal ffi fun consume_buf(@writable @own p: &[i32, 4]) -> i32
            act main -> i32 { return 0 }
            """,
        )
    }
}
