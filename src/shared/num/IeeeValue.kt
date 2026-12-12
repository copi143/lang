package lumos.shared.num

import java.math.BigInteger

/** LLVM/IEEE 754 二进制浮点格式；fractionBits 不含隐含位。 */
enum class IeeeFormat(
    val width: Int,
    val fractionBits: Int,
    val exponentBits: Int,
    val bias: Int,
) {
    F16(16, 10, 5, 15),
    F32(32, 23, 8, 127),
    F64(64, 52, 11, 1023),
    F128(128, 112, 15, 16383),
    ;

    val precision: Int get() = fractionBits + 1
    val subnormalShift: Int get() = fractionBits + bias - 1
    val signMask: BigInteger get() = BigInteger.ONE.shiftLeft(width - 1)
    val fractionMask: BigInteger get() = BigInteger.ONE.shiftLeft(fractionBits).subtract(BigInteger.ONE)
    val exponentMask: BigInteger get() = BigInteger.ONE.shiftLeft(exponentBits).subtract(BigInteger.ONE)
    val infinityBits: BigInteger get() = exponentMask.shiftLeft(fractionBits)
    val quietNaNBits: BigInteger get() = infinityBits.setBit(fractionBits - 1)
    val modulus: BigInteger get() = BigInteger.ONE.shiftLeft(width)

    companion object {
        fun fromWidth(width: Int): IeeeFormat = when (width) {
            16 -> F16
            32 -> F32
            64 -> F64
            128 -> F128
            else -> throw IllegalArgumentException("浮点宽度须为 16/32/64/128，实际 $width")
        }
    }
}

/**
 * 一个具体 IEEE 浮点值。位模式覆盖有限值、次正规数、NaN、Inf 与 signed zero；
 * 有限四则运算经精确有理数计算后只在操作末尾舍入一次，不经过宿主 Double。
 */
data class IeeeValue(val format: IeeeFormat, val bits: BigInteger) {
    init {
        require(bits.signum() >= 0 && bits < format.modulus) {
            "${format.width} 位浮点位模式越界：$bits"
        }
    }

    private val exponentField: Int
        get() = bits.shiftRight(format.fractionBits).and(format.exponentMask).toInt()
    private val fractionField: BigInteger get() = bits.and(format.fractionMask)
    private val maxExponent: Int get() = (1 shl format.exponentBits) - 1

    val negative: Boolean get() = bits.testBit(format.width - 1)
    val isNaN: Boolean get() = exponentField == maxExponent && fractionField.signum() != 0
    val isInfinite: Boolean get() = exponentField == maxExponent && fractionField.signum() == 0
    val isFinite: Boolean get() = !isNaN && !isInfinite
    val isZero: Boolean get() = exponentField == 0 && fractionField.signum() == 0

    operator fun unaryMinus(): IeeeValue = IeeeValue(format, bits.xor(format.signMask))
    fun abs(): IeeeValue = if (negative) unaryMinus() else this

    /** 有限值的精确数学值；NaN/Inf 没有有理数表示。 */
    fun toRational(): RationalNumber? {
        if (!isFinite) return null
        if (isZero) return RationalNumber.ZERO
        val exponent = exponentField
        val significand = if (exponent == 0) {
            fractionField
        } else {
            fractionField.setBit(format.fractionBits)
        }
        val signed = if (negative) significand.negate() else significand
        val shift = if (exponent == 0) -format.subnormalShift else exponent - format.bias - format.fractionBits
        return if (shift >= 0) {
            RationalNumber.of(signed.shiftLeft(shift))
        } else {
            RationalNumber.of(signed, BigInteger.ONE.shiftLeft(-shift))
        }
    }

    /** IEEE 相等：NaN 不自等，正负零相等。 */
    fun numericEquals(other: IeeeValue): Boolean {
        requireSameFormat(other)
        if (isNaN || other.isNaN) return false
        if (isZero && other.isZero) return true
        return orderedCompare(other) == 0
    }

    /** 有序三路比较；任一操作数为 NaN 时返回 null。 */
    fun orderedCompare(other: IeeeValue): Int? {
        requireSameFormat(other)
        if (isNaN || other.isNaN) return null
        if (isZero && other.isZero) return 0
        if (isInfinite || other.isInfinite) {
            return when {
                isInfinite && other.isInfinite -> when {
                    negative == other.negative -> 0
                    negative -> -1
                    else -> 1
                }

                isInfinite -> if (negative) -1 else 1
                else -> if (other.negative) 1 else -1
            }
        }
        return toRational()!!.compareTo(other.toRational()!!)
    }

    operator fun plus(other: IeeeValue): IeeeValue {
        requireSameFormat(other)
        if (isNaN || other.isNaN) return quietNaN(format)
        if (isInfinite || other.isInfinite) {
            if (isInfinite && other.isInfinite && negative != other.negative) return quietNaN(format)
            return if (isInfinite) this else other
        }
        if (isZero && other.isZero) return zero(format, negative && other.negative)
        val result = toRational()!! + other.toRational()!!
        // round-to-nearest 下，异号精确相消为 +0；同号零已在上面处理。
        return if (result.isZero) zero(format) else fromRational(format, result)
    }

    operator fun minus(other: IeeeValue): IeeeValue = this + (-other)

    operator fun times(other: IeeeValue): IeeeValue {
        requireSameFormat(other)
        val sign = negative xor other.negative
        if (isNaN || other.isNaN) return quietNaN(format)
        if ((isInfinite && other.isZero) || (isZero && other.isInfinite)) return quietNaN(format)
        if (isInfinite || other.isInfinite) return infinity(format, sign)
        if (isZero || other.isZero) return zero(format, sign)
        return fromRational(format, toRational()!! * other.toRational()!!)
    }

    operator fun div(other: IeeeValue): IeeeValue {
        requireSameFormat(other)
        val sign = negative xor other.negative
        if (isNaN || other.isNaN) return quietNaN(format)
        if ((isInfinite && other.isInfinite) || (isZero && other.isZero)) return quietNaN(format)
        if (isInfinite) return infinity(format, sign)
        if (other.isInfinite || isZero) return zero(format, sign)
        if (other.isZero) return infinity(format, sign)
        return fromRational(format, toRational()!! / other.toRational()!!)
    }

    /** 向零截断并饱和到整数域；NaN 为 0，±Inf 饱和到两端。 */
    fun toIntegerSaturated(width: Int, unsigned: Boolean): BigInteger {
        require(width >= 2) { "整数宽度至少为 2，实际 $width" }
        val upper = BigInteger.ONE.shiftLeft(if (unsigned) width else width - 1)
        val min = if (unsigned) BigInteger.ZERO else upper.negate()
        val max = upper.subtract(BigInteger.ONE)
        if (isNaN) return BigInteger.ZERO
        if (isInfinite) return if (negative) min else max
        val truncated = toRational()!!.truncate()
        return when {
            truncated < min -> min
            truncated > max -> max
            else -> truncated
        }
    }

    private fun requireSameFormat(other: IeeeValue) = require(format == other.format) {
        "浮点运算两侧格式不同：${format.width} 与 ${other.format.width}"
    }

    companion object {
        fun zero(format: IeeeFormat, negative: Boolean = false): IeeeValue =
            IeeeValue(format, if (negative) format.signMask else BigInteger.ZERO)

        fun infinity(format: IeeeFormat, negative: Boolean = false): IeeeValue =
            IeeeValue(format, if (negative) format.signMask.or(format.infinityBits) else format.infinityBits)

        fun quietNaN(format: IeeeFormat): IeeeValue = IeeeValue(format, format.quietNaNBits)

        fun fromBits(format: IeeeFormat, bits: BigInteger): IeeeValue = IeeeValue(format, bits)

        /** 精确有理数按 round-to-nearest, ties-to-even 舍入到目标格式。 */
        fun fromRational(format: IeeeFormat, value: RationalNumber): IeeeValue {
            if (value.isZero) return zero(format)
            val negative = value.signum < 0
            val sign = if (negative) format.signMask else BigInteger.ZERO
            val n = value.num.abs()
            val d = value.den ?: BigInteger.ONE
            val implicit = BigInteger.ONE.shiftLeft(format.fractionBits)

            var exponent = n.bitLength() - d.bitLength()
            if (compareToPowerOfTwo(n, d, exponent) < 0) exponent--
            if (exponent > format.bias) return IeeeValue(format, sign.or(format.infinityBits))

            if (exponent >= 1 - format.bias) {
                val (scaledNum, scaledDen) = scale(n, d, format.fractionBits - exponent)
                var significand = divideAndRound(scaledNum, scaledDen)
                var biased = exponent + format.bias
                if (significand == implicit.shiftLeft(1)) {
                    significand = implicit
                    biased++
                }
                if (biased >= maxExponent(format)) return IeeeValue(format, sign.or(format.infinityBits))
                val fraction = significand.subtract(implicit)
                val biasedBits = BigInteger.valueOf(biased.toLong()).shiftLeft(format.fractionBits)
                return IeeeValue(format, sign.or(biasedBits).or(fraction))
            }

            val (scaledNum, scaledDen) = scale(n, d, format.subnormalShift)
            val significand = divideAndRound(scaledNum, scaledDen)
            return if (significand >= implicit) {
                // 最大次正规数与最小正规数之间的舍入进位。
                IeeeValue(format, sign.or(implicit))
            } else {
                IeeeValue(format, sign.or(significand))
            }
        }

        fun fromInteger(format: IeeeFormat, value: BigInteger): IeeeValue =
            fromRational(format, RationalNumber.of(value))

        private fun maxExponent(format: IeeeFormat): Int = (1 shl format.exponentBits) - 1

        private fun compareToPowerOfTwo(n: BigInteger, d: BigInteger, exponent: Int): Int =
            if (exponent >= 0) n.compareTo(d.shiftLeft(exponent)) else n.shiftLeft(-exponent).compareTo(d)

        private fun scale(n: BigInteger, d: BigInteger, shift: Int): Pair<BigInteger, BigInteger> =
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
    }
}

/** 尚未确定目标类型的浮点字面量；raw bits 与精确数学值分开保存。 */
sealed interface FloatLiteral {
    fun materialize(format: IeeeFormat): IeeeValue

    data class Finite(val value: RationalNumber) : FloatLiteral {
        override fun materialize(format: IeeeFormat): IeeeValue = IeeeValue.fromRational(format, value)
        override fun toString(): String = value.toString()
    }

    data class Raw(val value: IeeeValue) : FloatLiteral {
        override fun materialize(format: IeeeFormat): IeeeValue {
            require(value.format == format) { "位字面量是 ${value.format.width} 位，目标却是 ${format.width} 位" }
            return value
        }

        override fun toString(): String = "0x${value.bits.toString(16)}"
    }
}
