package lumos.jvm.rt

import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode

/**
 * lumos 的 JVM 运行时：生成的字节码调用的辅助例程。
 *
 * 可观察行为与 C 运行时（resources/runtime）对齐——输出格式（浮点是 C 的 `%g`，默认精度 6）、
 * trap 的报告方式与退出码；值表示则用 JVM 原生形态：整数按位宽落在 int/long 上，浮点落在
 * float/double 上，字符串是 [String]，数组是 Java 数组，struct 与变体是后端生成的类。
 */
object Rt {
    /** 标准输出：UTF-8 直写 fd 1（与 rt 的 lm_write 一致，不走平台默认编码）。测试可以替换。 */
    @JvmField
    var out: PrintStream = utf8(FileDescriptor.out)

    /** 标准错误：trap 的报告走这里。 */
    @JvmField
    var err: PrintStream = utf8(FileDescriptor.err)

    /** 进程退出：入口在 lumos 的 main 返回后调用。测试替换成不杀 JVM 的动作。 */
    @JvmField
    var exitHook: ExitHook = ExitHook { code -> System.exit(code) }

    fun interface ExitHook {
        fun exit(code: Int)
    }

    // ---------- 输出（与 rt_print_* / lm_* 对齐） ----------

    @JvmStatic
    fun printI32(v: Int) {
        out.print(v.toInt())
        nl()
    }

    @JvmStatic
    fun printI64(v: Long) {
        out.print(v)
        nl()
    }

    @JvmStatic
    fun printU64(v: Long) {
        out.print(v.toULong().toString())
        nl()
    }

    @JvmStatic
    fun printBool(v: Int) {
        out.print(if (v != 0) 1 else 0)
        nl()
    }

    @JvmStatic
    fun printTribool(v: Int) {
        out.print(
            when (v) {
                1 -> "true"
                0 -> "false"
                else -> "unknown"
            },
        )
        nl()
    }

    /** char 按标量值输出 UTF-8（CodePoint → String，代理区/超界在构造时已 trap）。 */
    @JvmStatic
    fun printChar(cp: Int) {
        out.print(String(Character.toChars(cp)))
        nl()
    }

    @JvmStatic
    fun printStr(s: String) {
        out.print(s)
        nl()
    }

    /** 浮点统一走 f64 通道：`%g` 六位有效数字（与原生 `lm_f64_g6` 对齐，见 [formatF64]）。 */
    @JvmStatic
    fun printF64(v: Double) {
        out.print(formatF64(v))
        nl()
    }

    private fun nl() {
        out.print('\n')
    }

    // ---------- 浮点格式：C 的 %g（精度 6） ----------

    private val G_CONTEXT = MathContext(6, RoundingMode.HALF_EVEN)

    /**
     * C 的 `printf("%g")`（精度 P = 6）：按 P 位有效数字舍入后指数为 X，`-4 <= X < P` 用定点，
     * 否则用科学计数法（指数至少两位）；两种形式都去掉小数部分尾随的 0，小数部分为空时连小数点
     * 一起去掉。Java 自带的 `%g` 不去尾随 0，所以在这里自己写。
     */
    @JvmStatic
    fun formatF64(v: Double): String {
        if (v.isNaN()) return if (v.toString().startsWith("-")) "-nan" else "nan"
        if (v.isInfinite()) return if (v < 0) "-inf" else "inf"
        if (v == 0.0) return if (v.toRawBits() < 0) "-0" else "0"
        val negative = v < 0
        // BigDecimal(double) 是该 double 的精确十进制展开，舍入按 glibc 的做法取半偶。
        val rounded = BigDecimal(v).abs().round(G_CONTEXT)
        val digits = rounded.unscaledValue().toString()
        val x = rounded.precision() - rounded.scale() - 1
        val p = 6
        val body = if (x < -4 || x >= p) {
            val fraction = digits.substring(1).trimEnd('0')
            digits.substring(0, 1) + (if (fraction.isEmpty()) "" else ".$fraction") + "e" + exponent(x)
        } else if (x >= 0) {
            val intPart = digits.substring(0, (x + 1).coerceAtMost(digits.length)) +
                "0".repeat((x + 1 - digits.length).coerceAtLeast(0))
            val fraction = digits.substring((x + 1).coerceAtMost(digits.length)).trimEnd('0')
            intPart + (if (fraction.isEmpty()) "" else ".$fraction")
        } else {
            val fraction = ("0".repeat(-x - 1) + digits).trimEnd('0')
            "0.$fraction"
        }
        return if (negative) "-$body" else body
    }

    private fun exponent(x: Int): String {
        val mag = if (x < 0) -x else x
        return (if (x < 0) "-" else "+") + (if (mag < 10) "0$mag" else mag.toString())
    }

    // ---------- 整数：按位宽回绕 ----------

    /** 有符号 w 位回绕（符号扩展），w ≤ 32。 */
    @JvmStatic
    fun sext(v: Int, w: Int): Int = if (w >= 32) v else (v shl (32 - w)) shr (32 - w)

    /** 无符号 w 位回绕（零扩展），w ≤ 32。 */
    @JvmStatic
    fun zext(v: Int, w: Int): Int = if (w >= 32) v else (v and ((1 shl w) - 1))

    /** 有符号 w 位回绕（符号扩展），32 < w ≤ 64。 */
    @JvmStatic
    fun sextL(v: Long, w: Int): Long = if (w >= 64) v else (v shl (64 - w)) shr (64 - w)

    /** 无符号 w 位回绕（零扩展），32 < w ≤ 64。 */
    @JvmStatic
    fun zextL(v: Long, w: Int): Long = if (w >= 64) v else v and ((1L shl w) - 1)

    @JvmStatic
    fun remU32(a: Int, b: Int): Int = (a.toUInt() % b.toUInt()).toInt()

    @JvmStatic
    fun divU32(a: Int, b: Int): Int = (a.toUInt() / b.toUInt()).toInt()

    @JvmStatic
    fun cmpU64(a: Long, b: Long): Int = a.toULong().compareTo(b.toULong())

    @JvmStatic
    fun divU64(a: Long, b: Long): Long = (a.toULong() / b.toULong()).toLong()

    @JvmStatic
    fun remU64(a: Long, b: Long): Long = (a.toULong() % b.toULong()).toLong()

    /** 无符号 64 位 → 浮点（Java 的强制转换按有符号解释）。 */
    @JvmStatic
    fun u64ToDouble(v: Long): Double = v.toULong().toDouble()

    @JvmStatic
    fun u64ToFloat(v: Long): Float = v.toULong().toFloat()

    /** 位宽不足一个 JVM 字的循环移位:在低 w 位内旋转(n 已按 w 取模)。 */
    @JvmStatic
    fun rotl(v: Int, n: Int, w: Int): Int {
        val mask = if (w >= 32) -1 else (1 shl w) - 1
        val u = v and mask
        return (u shl n or (u ushr (w - n))) and mask
    }

    @JvmStatic
    fun rotr(v: Int, n: Int, w: Int): Int = rotl(v, w - n, w)

    @JvmStatic
    fun rotlL(v: Long, n: Int, w: Int): Long {
        val mask = if (w >= 64) -1L else (1L shl w) - 1
        val u = v and mask
        return (u shl n or (u ushr (w - n))) and mask
    }

    @JvmStatic
    fun rotrL(v: Long, n: Int, w: Int): Long = rotlL(v, w - n, w)

    /** 浮点 → 整数:向零截断、越界/Inf 饱和到目标宽度、NaN→0(与原生 LowToLlvm 的
     *  emitSaturatingFpToInt 同语义)。JVM 的 F2I/D2I 只饱和到 int/long 域,窄于 32 位的
     *  目标(如 128.0'f32 to i8 应得 127)与宽于 64 位的目标(BIG)必须由这里精确裁决。
     */
    @JvmStatic
    fun floatToSatInt(v: Float, w: Int, unsigned: Boolean): Int = satToInteger(v.toDouble(), w, unsigned).toInt()

    @JvmStatic
    fun doubleToSatInt(v: Double, w: Int, unsigned: Boolean): Int = satToInteger(v, w, unsigned).toInt()

    @JvmStatic
    fun floatToSatLong(v: Float, w: Int, unsigned: Boolean): Long = satToInteger(v.toDouble(), w, unsigned).toLong()

    @JvmStatic
    fun doubleToSatLong(v: Double, w: Int, unsigned: Boolean): Long = satToInteger(v, w, unsigned).toLong()

    @JvmStatic
    fun floatToSatBig(v: Float, w: Int, unsigned: Boolean): BigInteger = satToInteger(v.toDouble(), w, unsigned)

    @JvmStatic
    fun doubleToSatBig(v: Double, w: Int, unsigned: Boolean): BigInteger = satToInteger(v, w, unsigned)

    /** 精确饱和:BigDecimal(v) 是该 double 的精确二进制展开,setScale(0, DOWN) 即向零截断。 */
    private fun satToInteger(v: Double, w: Int, unsigned: Boolean): BigInteger {
        if (v.isNaN()) return BigInteger.ZERO
        val min = if (unsigned) BigInteger.ZERO else -(BigInteger.ONE.shiftLeft(w - 1))
        val max = if (unsigned) BigInteger.ONE.shiftLeft(w).subtract(BigInteger.ONE) else BigInteger.ONE.shiftLeft(w - 1).subtract(BigInteger.ONE)
        if (v.isInfinite()) return if (v > 0) max else min
        val truncated = BigDecimal(v).setScale(0, RoundingMode.DOWN).toBigIntegerExact()
        return if (truncated < min) min else if (truncated > max) max else truncated
    }

    /** 浮点 NaN 规范化:运算/转换的 NaN 结果统一为正 quiet-NaN(与原生 LowToLlvm 的
     *  canonicalFloat 同语义)。JVM 的 FP 指令保留 NaN 的 payload 与符号,而 Lumos 语义
     *  要求算术与格式转换的 NaN 结果收敛到唯一正 quiet-NaN;位字面量(f'7FC00000)与
     *  bitcast 不经此通道。
     */
    @JvmStatic
    fun canonF(v: Float): Float = if (v.isNaN()) Float.NaN else v

    @JvmStatic
    fun canonD(v: Double): Double = if (v.isNaN()) Double.NaN else v

    /** 把 float 舍入到 f16 精度(半精度,11 位有效位)。JVM 端 f16 用 float 承载,
     *  运算在 float 精度下进行,结果必须量化回 f16——否则 f16 语义(2048+1=2048)
     *  被 float 的更高精度破坏。JDK 的 float16ToFloat/floatToFloat16 在 Kotlin
     *  API 元数据里不可见,这里手写:按 IEEE 754 binary16 的 round-to-nearest-even
     *  舍入(含次正规数、次正规进位到最小正规、溢出到无穷),再展开回 float。
     */
    @JvmStatic
    fun roundF16(v: Float): Float = halfBitsToFloat(floatToHalfBits(v))

    /** double → f16 精度(用于 f64/f128 到 f16 的收缩转换,避免经 float 的二次舍入)。 */
    @JvmStatic
    fun roundF16D(v: Double): Float = halfBitsToFloat(doubleToHalfBits(v))

    private fun floatToHalfBits(v: Float): Int {
        val bits = v.toRawBits()
        val sign = (bits ushr 16) and 0x8000
        val exp = (bits ushr 23) and 0xFF
        val mant = bits and 0x7FFFFF
        if (exp == 0xFF) return if (mant != 0) 0x7E00 else (sign or 0x7C00)
        if (exp == 0) return sign // float 零/次正规远小于 f16 最小次正规 2^-24
        val unbiased = exp - 127
        if (unbiased > 15) return sign or 0x7C00
        if (unbiased >= -14) {
            var m = mant ushr 13
            val rem = mant and 0x1FFF
            if (rem > 0x1000 || (rem == 0x1000 && (m and 1) != 0)) m++
            var he = unbiased + 15
            if (m == 0x400) { m = 0; he++ }
            if (he >= 0x1F) return sign or 0x7C00
            return sign or (he shl 10) or m
        }
        if (unbiased >= -25) {
            val full = 0x800000 or mant
            val shift = -unbiased - 1 // 14..24
            var m = full ushr shift
            val rem = full and ((1 shl shift) - 1)
            val half = 1 shl (shift - 1)
            if (rem > half || (rem == half && (m and 1) != 0)) m++
            // m == 0x400 时 sign|0x400 恰为最小正规(exp=1, mant=0)。
            return sign or m
        }
        return sign
    }

    private fun doubleToHalfBits(v: Double): Int {
        val bits = v.toRawBits()
        val sign = ((bits ushr 48) and 0x8000L).toInt()
        val exp = ((bits ushr 52) and 0x7FFL).toInt()
        val mant = bits and 0xFFFFFFFFFFFFFL
        if (exp == 0x7FF) return if (mant != 0L) 0x7E00 else (sign or 0x7C00)
        if (exp == 0) return sign
        val unbiased = exp - 1023
        if (unbiased > 15) return sign or 0x7C00
        if (unbiased >= -14) {
            var m = (mant ushr 42).toInt()
            val rem = mant and ((1L shl 42) - 1)
            val half = 1L shl 41
            if (rem > half || (rem == half && (m and 1) != 0)) m++
            var he = unbiased + 15
            if (m == 0x400) { m = 0; he++ }
            if (he >= 0x1F) return sign or 0x7C00
            return sign or (he shl 10) or m
        }
        if (unbiased >= -25) {
            val full = (1L shl 52) or mant
            val shift = 28 - unbiased // 43..53
            var m = (full ushr shift).toInt()
            val rem = full and ((1L shl shift) - 1)
            val half = 1L shl (shift - 1)
            if (rem > half || (rem == half && (m and 1) != 0)) m++
            return sign or m
        }
        return sign
    }

    private fun halfBitsToFloat(h: Int): Float {
        val sign = (h and 0x8000) shl 16
        val exp = (h ushr 10) and 0x1F
        val mant = h and 0x3FF
        if (exp == 0) {
            if (mant == 0) return java.lang.Float.intBitsToFloat(sign)
            var m = mant
            var e = -14
            while ((m and 0x400) == 0) { m = m shl 1; e-- }
            m = m and 0x3FF
            return java.lang.Float.intBitsToFloat(sign or ((e + 127) shl 23) or (m shl 13))
        }
        if (exp == 0x1F) return java.lang.Float.intBitsToFloat(sign or 0x7F800000 or (mant shl 13))
        return java.lang.Float.intBitsToFloat(sign or ((exp + 112) shl 23) or (mant shl 13))
    }

    /** 宽整数除法的除零检查(JVM 的 BigInteger 会抛算术异常,这里换成 trap)。 */
    @JvmStatic
    fun checkBig(b: BigInteger): BigInteger {
        if (b.signum() == 0) trap("division by zero")
        return b
    }

    // ---------- 字符串：码点语义 ----------

    /** `len(s)`：标量个数。 */
    @JvmStatic
    fun cpLen(s: String): Int = s.codePointCount(0, s.length)

    /** `s[i]`：第 i 个标量；越界 trap（与 rt_str_at 同）。 */
    @JvmStatic
    fun cpAt(s: String, i: Int): Int {
        if (i < 0) trap("index out of bounds")
        var pos = 0
        var idx = 0
        while (pos < s.length) {
            if (idx == i) return s.codePointAt(pos)
            pos += Character.charCount(s.codePointAt(pos))
            idx++
        }
        trap("index out of bounds")
        return 0
    }

    /** `substr(s, start, len)`：按标量计数；越界 trap（与 rt_sub_str 同）。 */
    @JvmStatic
    fun substr(s: String, start: Int, len: Int): String {
        if (start < 0 || len < 0) trap("substring bounds")
        var pos = 0
        var cp = 0
        while (pos < s.length && cp < start) {
            pos += Character.charCount(s.codePointAt(pos))
            cp++
        }
        if (cp < start) trap("substring bounds")
        val from = pos
        var bytes = 0
        while (pos < s.length && cp < start + len) {
            pos += Character.charCount(s.codePointAt(pos))
            cp++
        }
        if (cp < start + len) trap("substring bounds")
        return s.substring(from, pos)
    }

    /** `chr(v)`：非标量值 trap（代理区/超界，与 rt_chr 同）。 */
    @JvmStatic
    fun chr(v: Int): Int {
        if (v < 0 || v > 0x10FFFF || v in 0xD800..0xDFFF) trap("invalid codepoint")
        return v
    }

    /** `str(c)`：单标量字符串。 */
    @JvmStatic
    fun strFromChar(cp: Int): String = String(Character.toChars(chr(cp)))

    /** `str(bs)`：UTF-8 字节值构造；整体必须是合法 UTF-8（与 rt_str_from_bytes 同）。 */
    @JvmStatic
    fun strFromBytes(bs: IntArray): String {
        val buf = ByteArray(bs.size)
        for (i in bs.indices) {
            val v = bs[i]
            if (v < 0 || v > 255) trap("invalid utf8")
            buf[i] = v.toByte()
        }
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return try {
            dec.decode(java.nio.ByteBuffer.wrap(buf)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            trap("invalid utf8")
        }
    }

    /** `bytes(s)`：各字节的无符号值。 */
    @JvmStatic
    fun bytesOf(s: String): IntArray {
        val b = s.toByteArray(Charsets.UTF_8)
        val out = IntArray(b.size)
        for (i in b.indices) out[i] = b[i].toInt() and 0xFF
        return out
    }

    // ---------- 聚合值的公共操作 ----------

    /** 数组下标检查（与 rt 的 "index out of bounds" 同）；返回下标本身，便于内联在表达式里。 */
    @JvmStatic
    fun checkIndex(i: Int, n: Int): Int {
        if (i < 0 || i >= n) trap("index out of bounds")
        return i
    }

    /** 整数除法/取模的除零（JVM 抛 ArithmeticException；这里换成 trap，与原生一致地中止）。 */
    @JvmStatic
    fun checkDiv(b: Int): Int {
        if (b == 0) trap("division by zero")
        return b
    }

    @JvmStatic
    fun checkDivL(b: Long): Long {
        if (b == 0L) trap("division by zero")
        return b
    }

    @JvmStatic
    fun printU32(v: Int) {
        out.print(v.toUInt().toString())
        nl()
    }

    /** 超过 64 位的整数：槽里恒为数学值（无符号类型是非负值），十进制直出。 */
    @JvmStatic
    fun printBig(v: BigInteger) {
        out.print(v.toString())
        nl()
    }

    // ---------- 深相等（struct、变体、数组、Map 的 ==） ----------

    /**
     * 值相等：生成的 struct/变体类实现 [LmEq]；数组逐元素；Map 按键值集；其余交给 equals。
     * 同一引用直接相等（与原生 memcmp 的结果一致）。
     */
    @JvmStatic
    fun valueEq(a: Any?, b: Any?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        if (a is LmEq) return a.`lm$eq`(b)
        return when (a) {
            is IntArray -> b is IntArray && a.contentEquals(b)
            is LongArray -> b is LongArray && a.contentEquals(b)
            is FloatArray -> b is FloatArray && a.contentEquals(b)
            is DoubleArray -> b is DoubleArray && a.contentEquals(b)
            is Array<*> -> b is Array<*> && a.size == b.size && a.indices.all { valueEq(a[it], b[it]) }
            // Map 按键值集等价(与顺序无关),值逐个按值相等。此前落进下面的 else(Java 的
            // equals):数组值与 struct 值比的是引用,两个内容相同的 Map 被判为不等。
            is Map<*, *> ->
                b is Map<*, *> && a.size == b.size &&
                    a.all { (k, v) -> b.containsKey(k) && valueEq(v, b[k]) }
            else -> a == b
        }
    }

    // ---------- Map ----------

    @JvmStatic
    fun cloneMap(m: Map<Any?, Any?>): LinkedHashMap<Any?, Any?> = LinkedHashMap(m)

    /** `m[k]`：缺失返回 null（lumos 的值不为 null，null 即 missing，由生成的代码包成 Result）。 */
    @JvmStatic
    @Suppress("UNCHECKED_CAST")
    fun mapGet(m: Map<Any?, Any?>, k: Any?): Any? = (m as Map<Any?, Any?>)[k]

    @JvmStatic
    fun mapKeys(m: Map<Any?, Any?>): Array<Any?> = m.keys.toTypedArray()

    @JvmStatic
    fun toInts(a: Array<Any?>): IntArray = IntArray(a.size) { (a[it] as Int) }

    @JvmStatic
    fun toLongs(a: Array<Any?>): LongArray = LongArray(a.size) { (a[it] as Long) }

    @JvmStatic
    fun toStrings(a: Array<Any?>): Array<String?> = Array(a.size) { a[it] as String? }

    // ---------- 数组 ----------

    /** `slice(xs, start, len)` 的边界（与 rt_slice_* 同：负长度/越界 trap）。 */
    @JvmStatic
    fun checkSlice(len: Int, start: Int, n: Int) {
        if (start < 0 || n < 0 || start > len - n) trap("slice bounds")
    }

    /** `索引 ~> 数组` 的逐元素选择：长度随索引数组，索引越界 trap（与 rt_gather_* 同）。 */
    @JvmStatic
    fun gatherInts(xs: IntArray, idx: IntArray): IntArray = IntArray(idx.size) { i ->
        val j = idx[i]
        if (j < 0 || j >= xs.size) trap("index out of bounds")
        xs[j]
    }

    @JvmStatic
    fun gatherLongs(xs: LongArray, idx: IntArray): LongArray = LongArray(idx.size) { i ->
        val j = idx[i]
        if (j < 0 || j >= xs.size) trap("index out of bounds")
        xs[j]
    }

    @JvmStatic
    fun gatherFloats(xs: FloatArray, idx: IntArray): FloatArray = FloatArray(idx.size) { i ->
        val j = idx[i]
        if (j < 0 || j >= xs.size) trap("index out of bounds")
        xs[j]
    }

    @JvmStatic
    fun gatherDoubles(xs: DoubleArray, idx: IntArray): DoubleArray = DoubleArray(idx.size) { i ->
        val j = idx[i]
        if (j < 0 || j >= xs.size) trap("index out of bounds")
        xs[j]
    }

    @JvmStatic
    fun gatherObjects(xs: Array<Any?>, idx: IntArray): Array<Any?> = Array(idx.size) { i ->
        val j = idx[i]
        if (j < 0 || j >= xs.size) trap("index out of bounds")
        xs[j]
    }

    // ---------- 其它内建 ----------

    /** `parse(s)`：严格 `[+-]?[0-9]+` 且落在 i32 域（与 rt_parse_i32_str 同）。 */
    @JvmStatic
    fun parse(s: String): lumos.jvm.rt.Res {
        var i = 0
        var sign = 1
        if (i < s.length && (s[i] == '+' || s[i] == '-')) {
            if (s[i] == '-') sign = -1
            i++
        }
        if (i >= s.length) return lumos.jvm.rt.Res.errInt(0)
        var v = 0L
        while (i < s.length) {
            val c = s[i]
            if (c < '0' || c > '9') return lumos.jvm.rt.Res.errInt(0)
            v = v * 10 + (c - '0')
            if (v > 2147483648L) return lumos.jvm.rt.Res.errInt(0)
            i++
        }
        if (v > 2147483647L && sign > 0) return lumos.jvm.rt.Res.errInt(0)
        return lumos.jvm.rt.Res.okInt((sign * v).toInt())
    }

    /** 零值的失败结果（`T or E` 的零初始化占位：err 侧、载荷零值）。 */
    @JvmStatic
    fun resErrZero(): lumos.jvm.rt.Res = lumos.jvm.rt.Res(false, 0L, 0.0, null)

    // ---------- 宽整数（超过 64 位） ----------

    @JvmStatic
    fun big(digits: String): BigInteger = BigInteger(digits)

    @JvmStatic
    fun bigZero(): BigInteger = BigInteger.ZERO

    /**
     * 宽整数的表示约定：有符号类型存数学值，无符号类型存非负值。每个运算之后按位宽归一化
     * （取低 w 位再按最高位解释符号）。[signed] 为 false 即无符号。
     */
    @JvmStatic
    fun bigNorm(v: BigInteger, w: Int, signed: Boolean): BigInteger {
        // 非负且不超过 w 位的值已经落在域内;其余(包括负数——无符号的 1 - 2 要回绕成 2^w - 1)取低 w 位,
        // 有符号再按最高位解释符号。注意不能对负数直接 testBit:BigInteger 里负数的所有位都是 1。
        val low = if (v.signum() >= 0 && v.bitLength() <= w) v else v.and(BigInteger.ONE.shiftLeft(w).subtract(BigInteger.ONE))
        return if (signed && low.testBit(w - 1)) low.subtract(BigInteger.ONE.shiftLeft(w)) else low
    }

    @JvmStatic
    fun bigFromInt(v: Int, unsigned: Boolean): BigInteger =
        if (unsigned) BigInteger.valueOf(v.toLong() and 0xFFFFFFFFL) else BigInteger.valueOf(v.toLong())

    @JvmStatic
    fun bigFromLong(v: Long, unsigned: Boolean): BigInteger =
        if (unsigned && v < 0) BigInteger.valueOf(v).and(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)) else BigInteger.valueOf(v)

    /** 低 64 位（调用方按目标位宽再归一化）。 */
    @JvmStatic
    fun bigToLong(v: BigInteger): Long = v.toLong()

    @JvmStatic
    fun bigToFloat(v: BigInteger): Float = v.toFloat()

    @JvmStatic
    fun bigToDouble(v: BigInteger): Double = v.toDouble()

    /** 无符号比较：两边按位宽取无符号幅值再比。 */
    @JvmStatic
    fun bigCmpUnsigned(a: BigInteger, b: BigInteger, w: Int): Int {
        val mask = BigInteger.ONE.shiftLeft(w).subtract(BigInteger.ONE)
        return a.and(mask).compareTo(b.and(mask))
    }

    @JvmStatic
    fun bigRol(v: BigInteger, n: Int, w: Int): BigInteger {
        val mask = BigInteger.ONE.shiftLeft(w).subtract(BigInteger.ONE)
        val u = v.and(mask)
        val k = n.mod(w)
        return u.shiftLeft(k).or(u.shiftRight(w - k)).and(mask)
    }

    @JvmStatic
    fun bigRor(v: BigInteger, n: Int, w: Int): BigInteger {
        val mask = BigInteger.ONE.shiftLeft(w).subtract(BigInteger.ONE)
        val u = v.and(mask)
        val k = n.mod(w)
        return u.shiftRight(k).or(u.shiftLeft(w - k)).and(mask)
    }

    /** 无符号除法/取余：按位宽取无符号幅值。 */
    @JvmStatic
    fun bigDivUnsigned(a: BigInteger, b: BigInteger, w: Int): BigInteger {
        val mask = BigInteger.ONE.shiftLeft(w).subtract(BigInteger.ONE)
        return a.and(mask).divide(b.and(mask))
    }

    @JvmStatic
    fun bigRemUnsigned(a: BigInteger, b: BigInteger, w: Int): BigInteger {
        val mask = BigInteger.ONE.shiftLeft(w).subtract(BigInteger.ONE)
        return a.and(mask).remainder(b.and(mask))
    }

    /** 无符号逻辑右移。 */
    @JvmStatic
    fun bigShrUnsigned(v: BigInteger, n: Int, w: Int): BigInteger {
        val mask = BigInteger.ONE.shiftLeft(w).subtract(BigInteger.ONE)
        return v.and(mask).shiftRight(n)
    }

    // ---------- trap ----------

    /** 运行期不变量违规：与 rt 的 die() 同样的报告与退出码（"rt: <msg>" + 134）。 */
    @JvmStatic
    fun trap(message: String): Nothing = throw Trap(message)

    /** JVM 绑定的转发点用：引用类型的返回值是 null（lumos 没有 null）——按 trap 报告；非 null 原样返回。 */
    @JvmStatic
    fun nonNull(v: Any?, what: String): Any = v ?: throw Trap("$what 返回了 null")

    /** JVM 绑定的转发点用：lumos 的 char 是 Unicode 标量，Java 的 char 只有 16 位；超出范围在此 trap。 */
    @JvmStatic
    fun checkBmp(v: Int): Int {
        if (v < 0 || v > 0xFFFF) throw Trap("char 超出 Java char 的范围(0..65535): $v")
        return v
    }

    /** JVM 绑定的转发点用：Java 方法抛出的异常转成 trap（Trap 原样放行）。 */
    @JvmStatic
    fun trapOf(e: Throwable): Trap = if (e is Trap) e else Trap(failureOf(e))

    /** Java 异常的一行说明：类名加消息；控制字符换成空格，过长截断（rt: <消息> 只报一行）。 */
    private fun failureOf(e: Throwable): String {
        val text = e.message?.let { "${e.javaClass.name}: $it" } ?: e.javaClass.name
        val oneLine = text.map { if (it.isISOControl()) ' ' else it }.joinToString("")
        return if (oneLine.length > 400) oneLine.take(400) + "…" else oneLine
    }

    /** 入口用：lumos 的 main 返回后刷新输出并以返回码退出。 */
    @JvmStatic
    fun finish(code: Int) {
        out.flush()
        exitHook.exit(code)
    }

    /** 入口用：按 rt 的方式报告 trap。 */
    @JvmStatic
    fun reportTrap(t: Trap) {
        out.flush()
        err.println("rt: " + t.message)
        err.flush()
        exitHook.exit(134)
    }
}

/** 生成的 struct / 变体类实现的值相等（`==`）；见 [Rt.valueEq]。 */
interface LmEq {
    fun `lm$eq`(other: Any?): Boolean
}

/** 运行期不变量违规（下标越界、非法标量、非法 UTF-8……）：与 rt 的 die() 对应。 */
class Trap(message: String) : RuntimeException(message, null, false, false)

/**
 * 非局部退出的载体：return / fail 跨 lambda、break / continue 跨 lambda 时抛出，由目标帧
 * （[target] 标识）识别并消费；途经的帧原样放行。同一函数内的退出不走这里（直接用字节码跳转）。
 */
class Exit(@JvmField val kind: Int, @JvmField val target: Any, @JvmField val value: Any?) :
    RuntimeException(null, null, false, false) {
    companion object {
        const val RETURN = 1
        const val FAIL = 2
        const val BREAK = 3
        const val CONTINUE = 4
    }
}

private fun utf8(fd: FileDescriptor): PrintStream =
    PrintStream(FileOutputStream(fd), true, Charsets.UTF_8)

/**
 * `T or E` 的值：成功或失败各一。载荷放在联合槽里——32/64 位整数存进 [i]（32 位类型按符号扩展
 * 存、取出时截回），浮点存进 [d]，引用（string、数组、struct、变体……）存进 [o]——整数与浮点
 * 载荷不必装箱。
 */
class Res(@JvmField val isOk: Boolean, @JvmField val i: Long, @JvmField val d: Double, @JvmField val o: Any?) {
    companion object {
        @JvmStatic
        fun okInt(v: Int): Res = Res(true, v.toLong(), 0.0, null)

        @JvmStatic
        fun okLong(v: Long): Res = Res(true, v, 0.0, null)

        @JvmStatic
        fun okDouble(v: Double): Res = Res(true, 0L, v, null)

        @JvmStatic
        fun okRef(v: Any?): Res = Res(true, 0L, 0.0, v)

        @JvmStatic
        fun errInt(v: Int): Res = Res(false, v.toLong(), 0.0, null)

        @JvmStatic
        fun errLong(v: Long): Res = Res(false, v, 0.0, null)

        @JvmStatic
        fun errDouble(v: Double): Res = Res(false, 0L, v, null)

        @JvmStatic
        fun errRef(v: Any?): Res = Res(false, 0L, 0.0, v)
    }
}

/** `mut[T]` 身份盒：传递即共享。载荷槽同 [Res]。 */
class Mut(@JvmField var i: Long, @JvmField var d: Double, @JvmField var o: Any?)

/** 元组：元素按位置装在数组里（标量装箱）；同一元组类型的所有值共用这一种表示。 */
class Tup(@JvmField val items: Array<Any?>) {
    override fun equals(other: Any?): Boolean = other is Tup && items.contentEquals(other.items)

    override fun hashCode(): Int = items.contentHashCode()
}
