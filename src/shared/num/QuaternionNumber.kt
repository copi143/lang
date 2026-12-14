package lumos.shared.num

/**
 * 四元数(r + i + j + k,分量是精确有理数)。加減与数乘;
 * 乘法按哈密顿积(i² = j² = k² = ijk = -1)。
 */
data class QuaternionNumber(
    val r: RationalNumber,
    val i: RationalNumber,
    val j: RationalNumber,
    val k: RationalNumber,
) {
    constructor(r: RationalNumber, i: RationalNumber) : this(r, i, RationalNumber.ZERO, RationalNumber.ZERO)

    operator fun unaryMinus(): QuaternionNumber = QuaternionNumber(-r, -i, -j, -k)

    operator fun plus(other: QuaternionNumber): QuaternionNumber =
        QuaternionNumber(r + other.r, i + other.i, j + other.j, k + other.k)

    operator fun minus(other: QuaternionNumber): QuaternionNumber =
        QuaternionNumber(r - other.r, i - other.i, j - other.j, k - other.k)

    operator fun times(other: QuaternionNumber): QuaternionNumber = QuaternionNumber(
        r * other.r - i * other.i - j * other.j - k * other.k,
        r * other.i + i * other.r + j * other.k - k * other.j,
        r * other.j - i * other.k + j * other.r + k * other.i,
        r * other.k + i * other.j - j * other.i + k * other.r,
    )

    companion object {
        val ZERO = QuaternionNumber(RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ZERO)
        val ONE_R = QuaternionNumber(RationalNumber.ONE, RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ZERO)
        val ONE_I = QuaternionNumber(RationalNumber.ZERO, RationalNumber.ONE, RationalNumber.ZERO, RationalNumber.ZERO)
        val ONE_J = QuaternionNumber(RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ONE, RationalNumber.ZERO)
        val ONE_K = QuaternionNumber(RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ZERO, RationalNumber.ONE)

        fun of(real: RationalNumber, imag: RationalNumber): QuaternionNumber = QuaternionNumber(real, imag)

        fun of(real: Long, imag: Long): QuaternionNumber = of(RationalNumber.of(real), RationalNumber.of(imag))

        fun of(r: Long, i: Long, j: Long, k: Long): QuaternionNumber = QuaternionNumber(
            r = RationalNumber.of(r),
            i = RationalNumber.of(i),
            j = RationalNumber.of(j),
            k = RationalNumber.of(k),
        )

        /** 单位四元数：实部 1 或指定单位分量。 */
        fun unit(component: Char): QuaternionNumber = when (component) {
            'r' -> ONE_R
            'i' -> ONE_I
            'j' -> ONE_J
            'k' -> ONE_K
            else -> throw IllegalArgumentException("component must be r/i/j/k")
        }
    }
}
