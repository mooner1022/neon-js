package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.Decimals
import dev.mooner.neonjs.runtime.NumberConv
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.SplittableRandom
import kotlin.math.nextDown
import kotlin.math.nextUp

/** Numbers written as decimals and read from them, against the platform's. */
class DecimalsTest {
    /** The digits without the zeros around them, and their exponent. */
    private fun digits(s: String): String = BigDecimal(s).stripTrailingZeros().let { "${it.unscaledValue()}e${-it.scale()}" }

    /** (Double.toString gives the shortest digits since JDK 19) */
    private val shortest = Runtime.version().feature() >= 19

    private fun write(d: Double) {
        if (d.isNaN() || d.isInfinite()) return
        val s = NumberConv.toString(d)
        assertEquals(s, StringBuilder().also { NumberConv.append(it, d) }.toString())
        assertEquals(d + 0.0, s.toDouble() + 0.0, s)
        // (Java's has two digits at least, of which the nearest may be longer: 2.0E-3, but 4.9E-324)
        val j = d.toString()
        if (shortest && BigDecimal(j).stripTrailingZeros().precision() > 2) assertEquals(digits(j), digits(s))
        read(s)
        read(j)
    }

    private fun read(s: String) =
        assertEquals(java.lang.Double.doubleToRawLongBits(s.toDouble()), java.lang.Double.doubleToRawLongBits(Decimals.read(s, 0, s.length)), s)

    @Test
    fun powersAndTheirNeighbours() {
        for (e in -1074..1023) Math.scalb(1.0, e).let { write(it); write(it.nextUp()); write(it.nextDown()); write(-it) }
        for (e in -323..308) for (m in intArrayOf(1, 2, 5, 9, 17, 99)) "${m}e$e".toDouble().let { write(it); write(it.nextUp()); write(it.nextDown()) }
    }

    @Test
    fun edges() {
        for (i in 1L..500L) {
            for (b in longArrayOf(i, (1L shl 52) - i, (1L shl 52) + i)) write(java.lang.Double.longBitsToDouble(b))
            write(((1L shl 53) - i).toDouble())
            write(i / 1000.0)
        }
        for (s in listOf("0", "-0", "0.0", ".5", "5.", "5.e3", "9007199254740993", "9007199254740992.9999999999", "1.7976931348623157e308", "1.7976931348623159e308",
            "2.4703282292062327e-324", "2.4703282292062328e-324", "2.2250738585072011e-308", "2.2250738585072014e-308", "123456789012345678901234567890",
            "18446744073709551615", "18446744073709551616", "1e400", "1e-400", "0e999999999999", "1e99999999999999", "9999999999999999999")) read(s)
    }

    @Test
    fun randomNumbers() {
        val r = SplittableRandom(20261224)
        repeat(60_000) {
            write(java.lang.Double.longBitsToDouble(r.nextLong()))
            write(r.nextDouble())
            write(r.nextInt(1_000_000) / 100.0)
            write(r.nextLong().toDouble())
        }
    }

    @Test
    fun asJavaScriptWritesThem() {
        val expected = mapOf(0.0 to "0", -0.0 to "0", 1e21 to "1e+21", 1e20 to "100000000000000000000", 1e-6 to "0.000001", 1e-7 to "1e-7", 123.456 to "123.456", 5e-324 to "5e-324",
            1.7976931348623157e308 to "1.7976931348623157e+308", 2e-3 to "0.002", -1.5e-9 to "-1.5e-9", 4503599627370495.5 to "4503599627370495.5", 0.1 + 0.2 to "0.30000000000000004")
        for ((d, s) in expected) assertEquals(s, NumberConv.toString(d))
    }
}
