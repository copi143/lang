package lumos.util

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode

data class ComplexNumber(
    val r: RationalNumber,
    val i: RationalNumber,
    val j: RationalNumber,
    val k: RationalNumber,
) {
    constructor(r: RationalNumber, i: RationalNumber) : this(r, i, RationalNumber.ZERO, RationalNumber.ZERO)

    operator fun plus(other: ComplexNumber): ComplexNumber =
        ComplexNumber(r + other.r, i + other.i, j + other.j, k + other.k)

    operator fun minus(other: ComplexNumber): ComplexNumber =
        ComplexNumber(r - other.r, i - other.i, j - other.j, k - other.k)

    companion object {
        val ZERO = ComplexNumber(RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ZERO)
        val ONE_R = ComplexNumber(RationalNumber.ONE, RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ZERO)
        val ONE_I = ComplexNumber(RationalNumber.ZERO, RationalNumber.ONE, RationalNumber.ZERO, RationalNumber.ZERO)
        val ONE_J = ComplexNumber(RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ONE, RationalNumber.ZERO)
        val ONE_K = ComplexNumber(RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ONE)

        fun of(real: RationalNumber, imag: RationalNumber): ComplexNumber = ComplexNumber(real, imag)

        fun of(real: Long, imag: Long): ComplexNumber = of(RationalNumber.of(real), RationalNumber.of(imag))
    }
}

/**
 * 精确有理数。`den` 为 null 表示整数；否则为大于 1 的规范分母，
 * 且 `num` 与 `den` 互质。所有构造都经过 [of] 归一化，因此数学相等的
 * 值具有相同的 `equals` / `hashCode`。
 */
@ConsistentCopyVisibility
data class RationalNumber private constructor(
    val num: BigInteger,
    val den: BigInteger? = null,
) : Comparable<RationalNumber> {
    init {
        require(den == null || den > BigInteger.ONE) { "Denominator must be greater than one" }
    }

    /** 是否为整数（分母已被归一化为 null）。 */
    val isInteger: Boolean get() = den == null

    val isZero: Boolean get() = num.signum() == 0

    /** -1 / 0 / 1。 */
    val signum: Int get() = num.signum()

    operator fun unaryMinus(): RationalNumber = of(num.negate(), den)

    operator fun plus(other: RationalNumber): RationalNumber = when {
        den == null && other.den == null -> of(num + other.num)
        den == null -> of(num * other.den!! + other.num, other.den)
        other.den == null -> of(num + other.num * den, den)
        else -> {
            val gcd = den.gcd(other.den)
            val d1 = den / gcd
            val d2 = other.den / gcd
            of(num * d2 + other.num * d1, d1 * other.den)
        }
    }

    operator fun minus(other: RationalNumber): RationalNumber = when {
        den == null && other.den == null -> of(num - other.num)
        den == null -> of(num * other.den!! - other.num, other.den)
        other.den == null -> of(num - other.num * den, den)
        else -> {
            val gcd = den.gcd(other.den)
            val d1 = den / gcd
            val d2 = other.den / gcd
            of(num * d2 - other.num * d1, d1 * other.den)
        }
    }

    operator fun times(other: RationalNumber): RationalNumber = when {
        den == null && other.den == null -> of(num * other.num)
        else -> {
            val d1 = den ?: BigInteger.ONE
            val d2 = other.den ?: BigInteger.ONE
            of(num * other.num, d1 * d2)
        }
    }

    operator fun div(other: RationalNumber): RationalNumber {
        require(!other.isZero) { "Division by zero" }
        val d1 = den ?: BigInteger.ONE
        val d2 = other.den ?: BigInteger.ONE
        return of(num * d2, d1 * other.num)
    }

    override fun compareTo(other: RationalNumber): Int {
        val d1 = den ?: BigInteger.ONE
        val d2 = other.den ?: BigInteger.ONE
        return num.multiply(d2).compareTo(other.num.multiply(d1))
    }

    fun abs(): RationalNumber = if (signum < 0) -this else this

    /** 倒数；零没有倒数。 */
    fun reciprocal(): RationalNumber {
        require(!isZero) { "Zero has no reciprocal" }
        return of(den ?: BigInteger.ONE, num)
    }

    /** 整数次幂；`0^0` 定义为 1，负数次幂要求值非零。 */
    fun pow(exponent: Int): RationalNumber {
        if (exponent == 0) return ONE
        if (exponent > 0) return of(num.pow(exponent), den?.pow(exponent))
        require(!isZero) { "Zero cannot be raised to a negative power" }
        val positive = -(exponent.toLong())
        require(positive <= Int.MAX_VALUE) { "Exponent is too large" }
        return reciprocal().pow(positive.toInt())
    }

    /** 向零截断。 */
    fun truncate(): BigInteger {
        val d = den ?: return num
        return num.divide(d)
    }

    /** 向下取整。 */
    fun floor(): BigInteger {
        val d = den ?: return num
        val (quotient, remainder) = num.divideAndRemainder(d)
        return if (remainder.signum() < 0) quotient - BigInteger.ONE else quotient
    }

    /** 向上取整。 */
    fun ceil(): BigInteger {
        val d = den ?: return num
        val (quotient, remainder) = num.divideAndRemainder(d)
        return if (remainder.signum() > 0) quotient + BigInteger.ONE else quotient
    }

    /** 四舍五入到最近整数，恰好半值时取偶数（IEEE 的 ties-to-even）。 */
    fun roundHalfEven(): BigInteger {
        val d = den ?: return num
        val (quotient, remainder) = num.divideAndRemainder(d)
        val cmp = remainder.abs().shiftLeft(1).compareTo(d)
        if (cmp < 0) return quotient
        val away = if (num.signum() > 0) quotient + BigInteger.ONE else quotient - BigInteger.ONE
        return if (cmp > 0) away else if (quotient.testBit(0)) away else quotient
    }

    /** 必须为整数，否则抛 [ArithmeticException]。 */
    fun toBigIntegerExact(): BigInteger {
        val d = den ?: return num
        val (quotient, remainder) = num.divideAndRemainder(d)
        if (remainder != BigInteger.ZERO) {
            throw ArithmeticException("$this is not an integer")
        }
        return quotient
    }

    /** 必须为可放入 [Long] 的整数，否则抛 [ArithmeticException]。 */
    fun toLongExact(): Long = toBigIntegerExact().longValueExact()

    /** 必须为可放入 [Int] 的整数，否则抛 [ArithmeticException]。 */
    fun toIntExact(): Int = toBigIntegerExact().intValueExact()

    /**
     * 舍入到最近的 binary64（ties-to-even），包含次正规数与上下溢。
     * 使用整数运算完成，不经过十进制近似。
     */
    fun toDouble(): Double = Double.fromBits(toIeeeBits(52, 11, 1023, 1074))

    /** 舍入到最近的 binary32（ties-to-even），包含次正规数与上下溢。 */
    fun toFloat(): Float = Float.fromBits(toIeeeBits(23, 8, 127, 149).toInt())

    /**
     * 以指定十进制有效位数近似该有理数；除不尽的值会按 HALF_EVEN 舍入。
     * 整数始终精确返回，不受 [precision] 影响。仅用于显示/近似转换，
     * 需要 IEEE 精确舍入时使用 [toDouble] / [toFloat]。
     */
    fun toBigDecimal(precision: Int = 50): BigDecimal {
        require(precision > 0) { "Precision must be positive" }
        val d = den ?: return BigDecimal(num)
        return BigDecimal(num).divide(BigDecimal(d), MathContext(precision, RoundingMode.HALF_EVEN))
    }

    private fun toIeeeBits(
        significandBits: Int,
        exponentBits: Int,
        bias: Int,
        subnormalShift: Int,
    ): Long {
        if (isZero) return 0L

        val n = num.abs()
        val d = den ?: BigInteger.ONE
        val expMax = (1 shl exponentBits) - 1
        val implicitBit = BigInteger.ONE.shiftLeft(significandBits)
        val signBit = if (signum < 0) 1L shl (significandBits + exponentBits) else 0L

        var exponent = n.bitLength() - d.bitLength()
        if (compareToPowerOfTwo(n, d, exponent) < 0) exponent--

        if (exponent > bias) return signBit or (expMax.toLong() shl significandBits)

        if (exponent >= 1 - bias) {
            val (scaledNum, scaledDen) = scaleForIeee(n, d, significandBits - exponent)
            var significand = divideAndRound(scaledNum, scaledDen)
            var biased = exponent + bias
            if (significand == implicitBit.shiftLeft(1)) {
                significand = implicitBit
                biased++
            }
            if (biased >= expMax) return signBit or (expMax.toLong() shl significandBits)
            val fraction = significand - implicitBit
            return signBit or (biased.toLong() shl significandBits) or fraction.toLong()
        }

        val (scaledNum, scaledDen) = scaleForIeee(n, d, subnormalShift)
        val significand = divideAndRound(scaledNum, scaledDen)
        return if (significand >= implicitBit) {
            signBit or (1L shl significandBits)
        } else {
            signBit or significand.toLong()
        }
    }

    private fun compareToPowerOfTwo(n: BigInteger, d: BigInteger, exponent: Int): Int =
        if (exponent >= 0) n.compareTo(d.shiftLeft(exponent)) else n.shiftLeft(-exponent).compareTo(d)

    private fun scaleForIeee(n: BigInteger, d: BigInteger, shift: Int): Pair<BigInteger, BigInteger> =
        if (shift >= 0) n.shiftLeft(shift) to d else n to d.shiftLeft(-shift)

    /** 非负整数除法，恰好半值时取偶数。 */
    private fun divideAndRound(n: BigInteger, d: BigInteger): BigInteger {
        val (quotient, remainder) = n.divideAndRemainder(d)
        if (remainder.signum() == 0) return quotient
        val cmp = remainder.shiftLeft(1).compareTo(d)
        return when {
            cmp < 0 -> quotient
            cmp > 0 -> quotient + BigInteger.ONE
            quotient.testBit(0) -> quotient + BigInteger.ONE
            else -> quotient
        }
    }

    override fun toString(): String = if (den == null) num.toString() else "$num/$den"

    companion object {
        val ZERO = RationalNumber(BigInteger.ZERO)
        val ONE = RationalNumber(BigInteger.ONE)

        /**
         * 精确解析十进制文本，支持小数点和科学计数法：
         * `0.1` -> `1/10`，`-2.5e-3` -> `-1/400`。
         *
         * 不接受分数形式、空白、NaN/Infinity。失败时抛 [NumberFormatException]。
         */
        fun parse(raw: String): RationalNumber {
            if (raw.isEmpty()) throw NumberFormatException("Empty number")
            val decimal = try {
                BigDecimal(raw)
            } catch (_: NumberFormatException) {
                throw NumberFormatException("Invalid number: $raw")
            }
            return fromBigDecimal(decimal)
        }

        fun parseOrNull(raw: String): RationalNumber? = try {
            parse(raw)
        } catch (_: NumberFormatException) {
            null
        }

        /** 精确表示 finite double 的二进制值；NaN/Infinity 不可表示，`-0.0` 归一为 0。 */
        fun fromDouble(value: Double): RationalNumber {
            require(value.isFinite()) { "NaN or Infinity cannot be represented as a rational" }
            if (value == 0.0) return ZERO

            val bits = value.toRawBits()
            val negative = bits < 0
            val exponentBits = ((bits ushr 52) and 0x7FFL).toInt()
            val fraction = bits and 0x000F_FFFF_FFFF_FFFFL
            val significand = if (exponentBits == 0) fraction else fraction or (1L shl 52)
            val exponent = if (exponentBits == 0) -1074 else exponentBits - 1075
            return fromBinary(significand, exponent, negative)
        }

        /** 精确表示 finite float 的二进制值；NaN/Infinity 不可表示，`-0.0` 归一为 0。 */
        fun fromFloat(value: Float): RationalNumber {
            require(value.isFinite()) { "NaN or Infinity cannot be represented as a rational" }
            if (value == 0.0f) return ZERO

            val bits = value.toRawBits()
            val negative = bits < 0
            val exponentBits = (bits ushr 23) and 0xFF
            val fraction = bits and 0x007F_FFFF
            val significand = if (exponentBits == 0) fraction else fraction or (1 shl 23)
            val exponent = if (exponentBits == 0) -149 else exponentBits - 150
            return fromBinary(significand.toLong(), exponent, negative)
        }

        /** 归一化：分母为正且大于 1、分子分母互质、整数分母折叠为 null。 */
        fun of(num: BigInteger, den: BigInteger? = null): RationalNumber {
            if (den == null) return RationalNumber(num)
            require(den != BigInteger.ZERO) { "Denominator cannot be zero" }

            val negative = den.signum() < 0
            val n = if (negative) num.negate() else num
            val d = if (negative) den.negate() else den
            val gcd = n.gcd(d)
            val reducedNum = n / gcd
            val reducedDen = d / gcd
            return if (reducedDen == BigInteger.ONE) {
                RationalNumber(reducedNum)
            } else {
                RationalNumber(reducedNum, reducedDen)
            }
        }

        fun of(num: Long, den: Long? = null): RationalNumber =
            of(BigInteger.valueOf(num), den?.let { BigInteger.valueOf(it) })

        fun of(num: Int, den: Int? = null): RationalNumber = of(num.toLong(), den?.toLong())

        private fun fromBigDecimal(decimal: BigDecimal): RationalNumber {
            val scale = decimal.scale()
            return if (scale >= 0) {
                of(decimal.unscaledValue(), BigInteger.TEN.pow(scale))
            } else {
                val shift = -scale.toLong()
                if (shift > Int.MAX_VALUE) throw NumberFormatException("Exponent is too large")
                of(decimal.unscaledValue().multiply(BigInteger.TEN.pow(shift.toInt())))
            }
        }

        private fun fromBinary(significand: Long, exponent: Int, negative: Boolean): RationalNumber {
            val signed = if (negative) -significand else significand
            val num = BigInteger.valueOf(signed)
            return if (exponent >= 0) {
                of(num.shiftLeft(exponent))
            } else {
                of(num, BigInteger.ONE.shiftLeft(-exponent))
            }
        }
    }
}
