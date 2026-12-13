package lumos

import lumos.entry.Compiler
import kotlin.test.Test

/**
 * 能力域:ffi 声明强制域表态(@normal/@rawmem 恰好其一)、一致性校验
 * (@normal 禁 Addr 签名)、直呼门禁(ffi 看声明域,lumos 函数看签名类型通道)、
 * 操作门禁(指针通道 bitcast)、能力函数不能作函数值、lambda 继承外层授予、
 * 能力域块语法(并集/不可嵌套/只收函数类声明)。
 */
class CapabilityDomainTest : LumosTest() {

    /** 编译通过即断言(能力域正例不需要链接运行)。 */
    private fun compileOk(src: String) {
        Compiler().emitLlvm(src.trimIndent(), "test.lm")
    }

    // ---- 强制表态 ----

    @Test
    fun ffiDeclWithoutDomainRejected() = this run """
        ffi fun abs(x: i32) -> i32
        act main -> i32 { return 0 }
    """ compile "必须标注能力域"

    @Test
    fun ffiDeclWithBothDomainsRejected() = this run """
        @normal @rawmem ffi fun abs(x: i32) -> i32
        act main -> i32 { return 0 }
    """ compile "只能标注一个能力域"

    // ---- 一致性校验(防撒谎) ----

    @Test
    fun normalWithAddrSignatureRejected() = this run """
        @normal ffi fun get_addr() -> Addr[i32]
        act main -> i32 { return 0 }
    """ compile "@normal 声明的签名不能含 Addr"

    @Test
    fun lumosFunWithAddrSignatureNeedsRawmem() = this run """
        fun take(p: Addr[i32]) -> i32 { return 0 }
        act main -> i32 { return 0 }
    """ compile "必须标注 @rawmem"

    @Test
    fun normalOnLumosFunRejected() = this run """
        @normal fun f(x: i32) -> i32 { return x }
        act main -> i32 { return 0 }
    """ compile "只对 ffi 声明有意义"

    // ---- 直呼门禁 ----

    @Test
    fun callingRawmemFfiFromPlainFunRejected() = this run """
        @rawmem ffi fun get_addr() -> Addr[i32]
        act main -> i32 {
            val a = get_addr()
            return 0
        }
    """ compile "属于 @rawmem 能力域"

    @Test
    fun callingAddrSignatureLumosFunNeedsRawmem() = this run """
        @rawmem fun take(p: Addr[i32]) -> i32 { return 0 }
        @rawmem ffi fun get_addr() -> Addr[i32]
        act main -> i32 {
            take(get_addr())
            return 0
        }
    """ compile "属于 @rawmem 能力域"

    // ---- 操作门禁(指针通道 bitcast) ----

    @Test
    fun pointerBitcastNeedsRawmem() = this run """
        act main -> i32 {
            val a: Addr[i32] = 0'i64 bitcast Addr[i32]
            return 0
        }
    """ compile "属于 @rawmem 能力域"

    @Test
    fun bitsBitcastStaysFree() {
        // 标量位重解释不是指针通道,无需能力。
        compileOk(
            """
            act main -> i32 {
                val d = 1'u32 bitcast i32
                return d
            }
            """,
        )
    }

    // ---- 正例:授予与封装 ----

    @Test
    fun rawmemGrantCoversOps() {
        compileOk(
            """
            @rawmem ffi fun get_addr() -> Addr[i32]
            @rawmem act main -> i32 {
                val a = get_addr()
                val p: &i32 = a bitcast &i32
                return 0
            }
            """,
        )
    }

    @Test
    fun cleanSignatureWrapperEncapsulates() {
        // 包装一次、使用免费:@rawmem 函数的签名不含 Addr 时,常规域调用零注解。
        compileOk(
            """
            @rawmem ffi fun test_buf() -> Addr[i32]
            @rawmem fun buf4() -> &[i32, 4] {
                return test_buf() bitcast &[i32, 4]
            }
            act main -> i32 {
                val q = buf4()
                return 0
            }
            """,
        )
    }

    @Test
    fun normalFfiCallableFromPlainFun() {
        compileOk(
            """
            @normal ffi fun abs(x: i32) -> i32
            act main -> i32 {
                print(abs(-1))
                return 0
            }
            """,
        )
    }

    // ---- 函数值门禁 ----

    @Test
    fun rawmemFunAsValueRejected() = this run """
        @rawmem ffi fun get_addr() -> Addr[i32]
        act main -> i32 {
            val f = get_addr
            return 0
        }
    """ compile "不能作为函数值"

    // ---- lambda 继承 ----

    @Test
    fun lambdaInheritsOuterGrant() {
        compileOk(
            """
            @rawmem act main -> i32 {
                val f = lambda { ->
                    val a: Addr[i32] = 0'i64 bitcast Addr[i32]
                    a bitcast i64
                }
                return f() to i32
            }
            """,
        )
    }

    @Test
    fun lambdaInPlainFunNeedsOwnGrant() = this run """
        act main -> i32 {
            val f = lambda { ->
                val a: Addr[i32] = 0'i64 bitcast Addr[i32]
                a bitcast i64
            }
            return f() to i32
        }
    """ compile "属于 @rawmem 能力域"

    // ---- 块语法 ----

    @Test
    fun blockGrantsDomainToAllDecls() {
        compileOk(
            """
            @rawmem {
                ffi fun test_buf() -> Addr[i32]
                fun buf4() -> &[i32, 4] {
                    return test_buf() bitcast &[i32, 4]
                }
            }
            act main -> i32 {
                val q = buf4()
                return 0
            }
            """,
        )
    }

    @Test
    fun normalBlockWorks() {
        compileOk(
            """
            @normal {
                ffi fun abs(x: i32) -> i32
                ffi act my_putchar(c: i32) -> i32
            }
            act main -> i32 {
                print(abs(-1))
                return 0
            }
            """,
        )
    }

    @Test
    fun blockUnionWithDeclLevel() = this run """
        @normal {
            @rawmem ffi fun get_addr() -> Addr[i32]
        }
        act main -> i32 { return 0 }
    """ compile "@normal 声明的签名不能含 Addr"

    @Test
    fun nestedBlockRejected() = this run """
        @rawmem {
            @rawmem {
                ffi fun get_addr() -> Addr[i32]
            }
        }
        act main -> i32 { return 0 }
    """ compile "不可嵌套"

    @Test
    fun blockRejectsNonFunctionDecls() = this run """
        @rawmem {
            struct S { x: i32 }
        }
        act main -> i32 { return 0 }
    """ compile "只支持 fun/act/ffi/顶层 val 声明"

    // ---- 逃逸标记注解(参数/返回位;语义见 docs/ownership.md §7) ----

    @Test
    fun escapeAnnotationsOnFfiSignatureOk() = compileOk(
        """
        @rawmem {
            ffi act c_take(@esc p: Addr[i8], q: Addr[i8])
            ffi act c_own() -> @own Addr[i8]
            ffi act c_io(@esc p: Addr[i8]) -> @end Addr[i8]
            ffi act c_borrow(@borrow p: Addr[i8])
        }
        act main -> i32 { return 0 }
        """,
    )

    @Test
    fun escapeAnnotationOutsideFfiRejected() = this run """
        fun take(@esc p: Addr[i32]) -> i32 { return 0 }
        act main -> i32 { return 0 }
    """ compile "只对 ffi 签名有意义"

    @Test
    fun escapeAnnotationReturnPositionRules() = this run """
        @rawmem ffi act c_src() -> @esc Addr[i8]
        act main -> i32 { return 0 }
    """ compile "逃逸标记 @esc 不能用于返回位"

    @Test
    fun escapeAnnotationParamEndRejected() = this run """
        @rawmem ffi act c_take(@end p: Addr[i8])
        act main -> i32 { return 0 }
    """ compile "逃逸标记 @end 不能用于参数位"

    @Test
    fun escapeAnnotationRequiresPointerChannel() = this run """
        @rawmem ffi act c_take(@esc n: i32)
        act main -> i32 { return 0 }
    """ compile "逃逸标记只对指针通道"

    @Test
    fun escapeAnnotationDuplicateRejected() = this run """
        @rawmem ffi act c_take(@esc @own p: Addr[i8])
        act main -> i32 { return 0 }
    """ compile "只能有一个逃逸标记"
}
