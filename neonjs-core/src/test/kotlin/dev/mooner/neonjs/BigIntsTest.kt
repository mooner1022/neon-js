package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.JSBigInt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Random
import kotlin.math.floor

/** BigInts: their own arithmetic ([JSBigInt]) against BigInteger's, and in programs. */
class BigIntsTest {
    /** Every operation on numbers of all sizes, the edges between the forms and quotients guessed too high among them. */
    @Test
    fun asBigIntegers() {
        val r = Random(20_261_224)
        repeat(30_000) {
            val a = number(r)
            val b = if (r.nextInt(10) == 0) a.add(BigInteger.valueOf(r.nextInt(3) - 1L)) else number(r)
            val x = JSBigInt.of(a)
            val y = JSBigInt.of(b)
            val by = when (r.nextInt(4)) { 0 -> r.nextInt(5) * 32; 1 -> r.nextInt(70); else -> r.nextInt(4500) }
            val what = { "$a $b $by" }
            fun same(expected: BigInteger, actual: JSBigInt) {
                assertEquals(expected, actual.toBigInteger(), what)
                // (one form for each value)
                val again = JSBigInt.of(expected)
                assertTrue(again == actual && again.hashCode() == actual.hashCode() && again.compareTo(actual) == 0, what)
                assertEquals(expected.bitLength() < 64, actual.isLong(), what)
                assertEquals(expected.abs().bitLength() > JSBigInt.MOST * 32, actual.isLarge, what)
            }
            same(a, x)
            same(a.add(b), x.add(y))
            same(a.subtract(b), x.subtract(y))
            same(a.multiply(b), x.multiply(y))
            if (b.signum() != 0) {
                same(a.divide(b), x.divide(y))
                same(a.rem(b), x.rem(y))
            }
            same(a.and(b), x.and(y))
            same(a.or(b), x.or(y))
            same(a.xor(b), x.xor(y))
            same(a.not(), x.not())
            same(a.negate(), x.negate())
            same(a.shiftLeft(by), x.shiftLeft(by))
            same(a.shiftRight(by), x.shiftRight(by))
            val low = a.mod(BigInteger.ONE.shiftLeft(by))
            same(low, x.lowBits(by))
            if (by != 0) same(if (low.testBit(by - 1)) low.subtract(BigInteger.ONE.shiftLeft(by)) else low, x.signedLowBits(by))
            assertEquals(a.compareTo(b), Integer.signum(x.compareTo(y)), what)
            assertEquals(a == b, x == y, what)
            assertEquals(a.bitLength(), x.bitLength(), what)
            assertEquals(a.toLong(), x.toLong(), what)
            assertEquals(a.toDouble().toRawBits(), x.toDouble().toRawBits(), what)
            // halfway between two doubles, or next to it
            val tie = BigInteger.valueOf(r.nextLong() ushr 11 or (1L shl 52)).shiftLeft(1).add(BigInteger.ONE).shiftLeft(10 + r.nextInt(960)).add(BigInteger.valueOf(r.nextInt(3) - 1L))
            assertEquals(tie.toDouble().toRawBits(), JSBigInt.of(tie).toDouble().toRawBits()) { "$tie" }
            if (it % 8 == 0) {
                val radix = if (r.nextBoolean()) 10 else 2 + r.nextInt(35)
                assertEquals(a.toString(radix), x.toString(radix), what)
                val digits = a.abs().toString(radix)
                same(a.abs(), JSBigInt.parse("x00${digits}y", 1, 3 + digits.length, radix))
                val e = r.nextInt(if (a.bitLength() < 40) 130 else 5)
                same(a.pow(e), x.pow(e))
                val d = if (r.nextBoolean()) a.toDouble() else Double.fromBits(r.nextLong())
                if (d - d == 0.0 && d == floor(d)) same(BigDecimal(d).toBigIntegerExact(), JSBigInt.of(d))
            }
        }
    }

    private fun number(r: Random): BigInteger {
        val bits = when (r.nextInt(12)) {
            0 -> 0
            1 -> r.nextInt(6)
            2, 3 -> 28 + r.nextInt(8)
            4, 5 -> 58 + r.nextInt(12)
            6, 7 -> 60 + r.nextInt(80)
            8 -> r.nextInt(300)
            9 -> r.nextInt(1200)
            10 -> JSBigInt.MOST * 32 - 40 + r.nextInt(60)
            else -> r.nextInt(5000)
        }
        val b = when (r.nextInt(8)) {
            0 -> BigInteger.ONE.shiftLeft(bits)
            1 -> BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)
            // ints of all ones, of none and of the highest
            2, 3 -> (0..bits / 32).fold(BigInteger.ZERO) { v, _ -> v.shiftLeft(32).or(BigInteger.valueOf(longArrayOf(0, 0xFFFFFFFFL, 0x80000000L, 1)[r.nextInt(4)])) }
            else -> BigInteger(bits, r)
        }
        return if (r.nextInt(3) == 0) b.negate() else b
    }

    /** In programs, the conversions called directly and given what they do not take among them; Node.js 24's results. */
    @Test
    fun inPrograms() {
        val source = javaClass.getResource("/bigints.js")!!.readText()
        val expected = javaClass.getResource("/bigints.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("bigints.js", 122, 6, 100)
    }

    /** What a host gives and gets are BigIntegers and Longs. */
    @Test
    fun ofTheHost() = Programs.context(ExecutionMode.ADAPTIVE, 1).use { ctx ->
        val huge = BigInteger.TEN.pow(40)
        ctx["huge"] = huge
        ctx["long"] = Long.MAX_VALUE
        assertEquals("bigint bigint true", ctx.eval("typeof huge + ' ' + typeof long + ' ' + (huge === 10n ** 40n && long === 2n ** 63n - 1n)").asString())
        assertEquals(huge, ctx.eval("huge").asBigInteger())
        assertEquals(huge.negate(), ctx.eval("-huge").to<BigInteger>())
        assertEquals(huge, ctx.eval("huge").to<Any>())
        assertEquals(5L, ctx.eval("5n").to<Any>())
        assertEquals(BigDecimal(huge), ctx.eval("huge").to<BigDecimal>())
        assertEquals(5L, ctx.eval("5n").asLong())
        assertEquals(listOf(5L, huge), ctx.eval("[5n, huge]").to<List<Any>>().toList())
    }
}
