package dev.mooner.neonjs.runtime

import java.math.BigInteger
import kotlin.math.abs

/**
 * Doubles written as decimals and read from them, in 64-bit integer arithmetic.
 *
 * The platform's are not what JavaScript asks for: Double.toString gives the shortest decimal since JDK 19 only (on
 * Android, and before, one number in fifty is a digit longer than it has to be, or not the closest), and it, as
 * Double.parseDouble, takes up to 2 µs on ART. Powers of ten are made when first used, with BigInteger.
 */
internal object Decimals {
    /** An approximation of a power of ten: its first 126 ([forWriting]) or 128 ([forReading]) bits, in two longs. */
    private class Power(@JvmField val hi: Long, @JvmField val lo: Long)

    private const val LOW63 = Long.MAX_VALUE
    private const val LOW32 = 0xFFFFFFFFL

    /** The high 64 bits of the 128 of the product of [a] and [b], unsigned. (Math.multiplyHigh is Android 12's.) */
    private fun mulHigh(a: Long, b: Long): Long {
        val a1 = a ushr 32
        val a0 = a and LOW32
        val b1 = b ushr 32
        val b0 = b and LOW32
        val t = a1 * b0 + (a0 * b0 ushr 32)
        val u = a0 * b1 + (t and LOW32)
        return a1 * b1 + (t ushr 32) + (u ushr 32)
    }

    /** floor(log2(10^[k])). */
    private fun log2Pow10(k: Int): Int = (k * 913_124_641_741L shr 38).toInt()

    // ------------------------------------------------------------------ writing

    /** The most chars [write] writes: a sign, 17 digits, a point, `e-308`; or 21 digits. */
    const val MOST = 32

    private const val HIDDEN = 1L shl 52
    private const val LEAST = -1074 // the binary exponent of the least doubles
    private const val FIRST = -324 // the decimal exponents of the digits of doubles
    private const val LAST = 292
    private val writing = arrayOfNulls<Power>(LAST - FIRST + 1)

    /** 10^-[k] as g * 2^(floor(log2(10^-k)) - 125), g = hi * 2^63 + lo the next integer above. */
    private fun forWriting(k: Int): Power = writing[k - FIRST] ?: run {
        val r = log2Pow10(-k) - 125
        val g = (if (k > 0) BigInteger.ONE.shiftLeft(-r).divide(BigInteger.TEN.pow(k))
            else BigInteger.TEN.pow(-k).let { if (r >= 0) it.shiftRight(r) else it.shiftLeft(-r) }).add(BigInteger.ONE)
        Power(g.shiftRight(63).toLong(), g.toLong() and LOW63).also { writing[k - FIRST] = it }
    }

    /** g * [cp] / 2^127, its last bit set where it is not exact. */
    private fun scaled(g: Power, cp: Long): Long {
        val z = (g.hi * cp ushr 1) + mulHigh(g.lo, cp)
        return mulHigh(g.hi, cp) + (z ushr 63) or ((z and LOW63) + LOW63 ushr 63)
    }

    /**
     * The decimal exponent of the digits [digits] gives for the double of [bits] (positive, finite, not 0): the largest
     * power of ten no larger than the distance between the doubles there.
     */
    private fun exponent(bits: Long): Int {
        val e = (bits ushr 52).toInt()
        val q = if (e == 0) LEAST else e - 1 + LEAST
        // (floor(log10(2^q)), and of 3/4 of it where the doubles below are closer than those above)
        return if (bits and (HIDDEN - 1) == 0L && e > 1) (q * 661_971_961_083L - 274_743_187_321L shr 41).toInt()
        else (q * 661_971_961_083L shr 41).toInt()
    }

    /**
     * The integer f for which f * 10^[k] reads back as the double of [bits], of those the one with the most zeros at its
     * end, and then the closest to it: its shortest decimal (Raffaello Giulietti, "The Schubfach way to render doubles").
     */
    private fun digits(bits: Long, k: Int): Long {
        val e = (bits ushr 52).toInt()
        val low = bits and (HIDDEN - 1)
        val c = if (e == 0) low else low or HIDDEN
        val q = if (e == 0) LEAST else e - 1 + LEAST
        // the double and the ends of what reads back as it, four times each; the ends are of it where c is even
        val odd = c and 1
        val h = q + log2Pow10(-k) + 2
        val g = forWriting(k)
        val v = scaled(g, c shl 2 shl h)
        val left = scaled(g, (c shl 2) - (if (low == 0L && e > 1) 1 else 2) shl h) + odd
        val right = scaled(g, (c shl 2) + 2 shl h) - odd
        val s = v ushr 2
        // one digit fewer: at most one multiple of ten is there
        val below = s / 10 * 10
        if (left <= below shl 2) return below
        if (below + 10 shl 2 <= right) return below + 10
        val under = left <= s shl 2
        val over = s + 1 shl 2 <= right
        if (under != over) return if (under) s else s + 1
        val nearer = v - (s + s + 1 shl 1)
        return if (nearer < 0 || nearer == 0L && s and 1 == 0L) s else s + 1
    }

    /** Writes [v] (finite) as Number::toString does to the start of [out] ([MOST] long); returns how many chars. */
    fun write(v0: Double, out: CharArray): Int {
        var at = 0
        var v = v0
        if (v < 0) {
            out[at++] = '-'
            v = -v
        }
        if (v < 9007199254740992.0) {
            val i = v.toLong()
            // (integers up to there are a distance of one or less apart: no shorter decimal reads back as one)
            if (i.toDouble() == v) return whole(i, out, at)
        }
        var f = 0L
        var e = 0
        // a few decimals ("0.25", "12.5", a coordinate): of at most 15 digits, only one decimal reads back as the double
        if (v >= 1e-3 && v < 1e9) {
            f = (v * 1e3 + 0.5).toLong()
            if (f.toDouble() / 1e3 == v) e = -3 else {
                f = (v * 1e6 + 0.5).toLong()
                if (f.toDouble() / 1e6 == v) e = -6
            }
        }
        if (e == 0) {
            val bits = java.lang.Double.doubleToRawLongBits(v)
            e = exponent(bits)
            f = digits(bits, e)
        }
        if (f % 100_000_000 == 0L) {
            f /= 100_000_000
            e += 8
        }
        while (true) {
            val t = f / 10
            if (t * 10 != f) break
            f = t
            e++
        }
        val k = length(f)
        val n = k + e // where the point is: 0.f * 10^n
        if (e >= 0 && n <= 21) {
            at = whole(f, out, at)
            repeat(e) { out[at++] = '0' }
            return at
        }
        if (n in 1..21) {
            // the digits one place on, then those before the point back
            whole(f, out, at + 1)
            for (j in at until at + n) out[j] = out[j + 1]
            out[at + n] = '.'
            return at + k + 1
        }
        if (n > -6 && n <= 0) {
            out[at++] = '0'
            out[at++] = '.'
            repeat(-n) { out[at++] = '0' }
            return whole(f, out, at)
        }
        whole(f, out, at + 1)
        out[at] = out[at + 1]
        if (k > 1) {
            out[at + 1] = '.'
            at += k + 1
        } else at++
        out[at++] = 'e'
        out[at++] = if (n > 0) '+' else '-'
        return whole(abs(n - 1).toLong(), out, at)
    }

    private fun length(f: Long): Int {
        var n = 1
        var p = 10L
        // (f has at most 17 digits)
        while (f >= p) {
            p *= 10
            n++
        }
        return n
    }

    /** The digits of [f] (not negative) into [out] from [at] on; returns where they end. */
    private fun whole(f: Long, out: CharArray, at: Int): Int {
        val end = at + length(f)
        var p = end
        var r = f
        while (r > Int.MAX_VALUE) {
            val q = r / 10
            out[--p] = '0' + (r - q * 10).toInt()
            r = q
        }
        var i = r.toInt()
        while (true) {
            val q = i / 10
            out[--p] = '0' + (i - q * 10)
            i = q
            if (i == 0) break
        }
        return end
    }

    /** The digits of the shortest decimal of [v] (positive, finite), and where its point is. */
    fun shortest(v: Double): NumberConv.Decimal {
        val bits = java.lang.Double.doubleToRawLongBits(v)
        var e = exponent(bits)
        var f = digits(bits, e)
        while (f % 10 == 0L) {
            f /= 10
            e++
        }
        val s = f.toString()
        return NumberConv.Decimal(s, s.length + e)
    }

    // ------------------------------------------------------------------ reading

    private const val FROM = -342 // below, 19 digits give 0; above, Infinity
    private const val TO = 308
    private val reading = arrayOfNulls<Power>(TO - FROM + 1)

    /** 10^[q] as t * 2^(floor(log2(10^q)) - 127), t = hi * 2^64 + lo (unsigned) the next integer below, or it. */
    private fun forReading(q: Int): Power = reading[q - FROM] ?: run {
        val r = log2Pow10(q) - 127
        val t = if (q < 0) BigInteger.ONE.shiftLeft(-r).divide(BigInteger.TEN.pow(-q))
            else BigInteger.TEN.pow(q).let { if (r >= 0) it.shiftRight(r) else it.shiftLeft(-r) }
        Power(t.shiftRight(64).toLong(), t.toLong()).also { reading[q - FROM] = it }
    }

    /**
     * [w] * 10^[q] rounded to a double, or NaN where that takes more than the first 128 bits of the product to say, or
     * the double is not a normal one ([w], not 0, is read as unsigned).
     */
    private fun scale(w: Long, q: Int): Double {
        if (q !in FROM..TO) return Double.NaN
        val lz = java.lang.Long.numberOfLeadingZeros(w)
        val n = w shl lz
        val t = forReading(q)
        val mid = n * t.hi
        val low = mid + mulHigh(n, t.lo)
        var high = mulHigh(n, t.hi)
        // (unsigned: the sum went over)
        if (low + Long.MIN_VALUE < mid + Long.MIN_VALUE) high++
        // the product is at least high:low, and less than two above it (t is one below at most, n below 2^64)
        val shift = if (high < 0) 11 else 10
        val rest = high and ((1L shl shift) - 1)
        val half = 1L shl shift - 1
        if (rest == half && low == 0L || rest == half - 1 && (low == -1L || low == -2L)) return Double.NaN
        var m = high ushr shift
        var e = shift + 128 + log2Pow10(q) - 127 - lz
        if (rest >= half) {
            m++
            if (m == HIDDEN shl 1) {
                m = HIDDEN
                e++
            }
        }
        val biased = e + 1075
        if (biased !in 1..<2047) return Double.NaN
        return java.lang.Double.longBitsToDouble(biased.toLong() shl 52 or (m and HIDDEN - 1))
    }

    private val POW10 = DoubleArray(23) { java.lang.Double.parseDouble("1e$it") }

    /**
     * The chars of [s] in [from, to), a decimal literal ("-12.5e3": a sign, digits with a point among them or not, an
     * exponent), as a number: Double.parseDouble of them.
     */
    fun read(s: CharSequence, from: Int, to: Int): Double {
        var i = from
        var negative = false
        if (i < to && (s[i] == '-' || s[i] == '+')) negative = s[i++] == '-'
        var w = 0L
        var digits = 0 // after the zeros at the start
        var e = 0
        var point = false
        while (i < to) {
            val c = s[i]
            if (c in '0'..'9') {
                if (digits < 19) {
                    w = w * 10 + (c - '0')
                    if (w != 0L) digits++
                    if (point) e--
                } else {
                    // more than a long holds: zeros only count, another digit is for the platform to round by
                    if (c != '0') return platform(s, from, to)
                    if (!point) e++
                }
            } else if (c == '.' && !point) point = true
            else break
            i++
        }
        if (i < to) {
            if (s[i] != 'e' && s[i] != 'E') return platform(s, from, to)
            i++
            var minus = false
            if (i < to && (s[i] == '-' || s[i] == '+')) minus = s[i++] == '-'
            var x = 0
            if (i == to) return platform(s, from, to)
            while (i < to) {
                val c = s[i++]
                if (c !in '0'..'9') return platform(s, from, to)
                if (x < 100_000) x = x * 10 + (c - '0')
            }
            e += if (minus) -x else x
        }
        if (w == 0L) return if (negative) -0.0 else 0.0
        // (both exact: rounded once)
        val v = if (w in 0..(HIDDEN shl 1) && e >= -22 && e <= 22) (if (e < 0) w.toDouble() / POW10[-e] else w.toDouble() * POW10[e])
            else scale(w, e)
        if (v != v) return platform(s, from, to)
        return if (negative) -v else v
    }

    private fun platform(s: CharSequence, from: Int, to: Int): Double = java.lang.Double.parseDouble(s.subSequence(from, to).toString())
}
