package dev.mooner.neonjs.runtime

import java.math.BigInteger

/**
 * A BigInt. One that is a long is held as that, one whose magnitude is an unsigned long as this and the sign: of these, 64
 * bits, no array is made. One of up to [MOST] ints is held as its sign and magnitude, with the arithmetic here; a larger one as a [BigInteger], whose algorithms are better there. Each value has one form, by its size.
 *
 * BigInteger alone was enough on HotSpot. Older Androids' is a number in native memory: making one, whatever its size, took
 * about a microsecond with the garbage collector's part, so that a product of two small BigInts took 40 times what it takes here.
 */
class JSBigInt private constructor(
    /** The value; the magnitude, where [mag] is [PLUS] or [MINUS]; the sign (1 or -1) with another [mag]; with [big], nothing. */
    private val small: Long,
    /** The magnitude's ints, the lowest first, the last not 0. Never written once here. Of a magnitude of 64 bits [PLUS] or [MINUS]. */
    private val mag: IntArray?,
    private val big: BigInteger?,
) : Number(), Comparable<JSBigInt> {
    private val isSmall: Boolean get() = mag == null && big == null

    /** Whether the magnitude is an unsigned long: [word]. */
    private val isWord: Boolean get() = big == null && (mag == null || mag === PLUS || mag === MINUS)
    private val word: Long get() = if (mag == null && small < 0) -small else small

    fun signum(): Int = if (mag == null) (if (big != null) big.signum() else java.lang.Long.signum(small)) else if (mag === PLUS) 1 else if (mag === MINUS) -1 else small.toInt()

    /** Whether operations are [BigInteger]'s, whose time and size are to be charged ([BigInts]); below this none takes 50 us. */
    val isLarge: Boolean get() = big != null

    val isZero: Boolean get() = small == 0L && isSmall
    val isOdd: Boolean get() = toLong() and 1L != 0L

    /** The low 64 bits of the two's complement (BigInteger.toLong). */
    override fun toLong(): Long {
        if (big != null) return big.toLong()
        val m = mag ?: return small
        val low = if (isWord) small else low(m)
        return if (signum() < 0) -low else low
    }

    /** Whether [toLong] is the value. */
    fun isLong(): Boolean = isSmall

    /** Whether [toLong] is the value taken for unsigned. */
    fun isUnsignedLong(): Boolean = mag === PLUS || isSmall && small >= 0

    fun toBigInteger(): BigInteger {
        if (big != null) return big
        if (mag == null) return BigInteger.valueOf(small)
        val m = magnitude()
        val bytes = ByteArray(m.size * 4)
        for (i in m.indices) {
            val at = bytes.size - 4 * i
            val v = m[i]
            bytes[at - 1] = v.toByte()
            bytes[at - 2] = (v shr 8).toByte()
            bytes[at - 3] = (v shr 16).toByte()
            bytes[at - 4] = (v shr 24).toByte()
        }
        return BigInteger(signum(), bytes)
    }

    /** The bits of the shortest two's complement, without the sign (BigInteger.bitLength). */
    fun bitLength(): Int {
        if (big != null) return big.bitLength()
        if (mag == null) return 64 - java.lang.Long.numberOfLeadingZeros(if (small < 0) small.inv() else small)
        // (-2^63, whose bit length would be 63, is a long)
        if (isWord) return 64
        val m = mag
        val bits = bits(m)
        if (small > 0) return bits
        // (-2^k has k)
        if (Integer.bitCount(m[m.size - 1]) != 1) return bits
        for (i in 0 until m.size - 1) if (m[i] != 0) return bits
        return bits - 1
    }

    override fun toInt(): Int = toLong().toInt()
    override fun toShort(): Short = toLong().toShort()
    override fun toByte(): Byte = toLong().toByte()
    override fun toFloat(): Float = toBigInteger().toFloat()

    /** The nearest double, ties to even. */
    override fun toDouble(): Double {
        if (big != null) return big.toDouble()
        if (mag == null) return small.toDouble()
        val m = magnitude()
        val negative = signum() < 0
        val bits = bits(m)
        if (bits > 1024) return if (negative) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
        // the highest 62 bits, and one that tells whether any below is set: rounded as all of them are
        val below = bits - 62
        val high = shiftedRight(m, below)
        val top = low(high) shl 1 or if (lost(m, below)) 1L else 0L
        val d = Math.scalb(top.toDouble(), below - 1)
        return if (negative) -d else d
    }

    override fun compareTo(other: JSBigInt): Int {
        if (isSmall && other.isSmall) return small.compareTo(other.small)
        val s = signum()
        val t = other.signum()
        if (s != t) return s.compareTo(t)
        // (of one sign: the form that takes more is the larger number)
        if (big != null || other.big != null) return if (big == null) -s else if (other.big == null) s else big.compareTo(other.big)
        if (isWord && other.isWord) return s * (word + Long.MIN_VALUE).compareTo(other.word + Long.MIN_VALUE)
        return s * compare(magnitude(), other.magnitude())
    }

    override fun equals(other: Any?): Boolean = other is JSBigInt && small == other.small &&
        (mag === other.mag || !isWord && !other.isWord && mag != null && mag.contentEquals(other.mag)) && (big === other.big || big != null && big == other.big)

    override fun hashCode(): Int = if (!isWord && mag != null) mag.contentHashCode() * small.toInt() else big?.hashCode() ?: (small xor (small ushr 32)).toInt()

    override fun toString(): String = toString(10)

    fun toString(radix: Int): String {
        if (big != null) return big.toString(radix)
        if (mag == null) return java.lang.Long.toString(small, radix)
        // as many digits at a time as an int has room for
        var digits = 1
        var power = radix.toLong()
        while (power * radix <= Int.MAX_VALUE) {
            power *= radix
            digits++
        }
        // (not to be written, where it is this number's own)
        val rest = magnitude().copyOf()
        var n = rest.size
        // (at least so many bits a digit)
        val out = CharArray(n * 32 / (31 - Integer.numberOfLeadingZeros(radix)) + digits + 1)
        var at = out.size
        while (n > 0) {
            var piece = divideInPlace(rest, n, power)
            while (n > 0 && rest[n - 1] == 0) n--
            var k = digits
            while (if (n > 0) k > 0 else piece != 0) {
                val q = if (radix == 10) piece / 10 else piece / radix
                val d = piece - q * radix
                out[--at] = if (d < 10) '0' + d else 'a' + (d - 10)
                piece = q
                k--
            }
        }
        if (signum() < 0) out[--at] = '-'
        return String(out, at, out.size - at)
    }

    // ------------------------------------------------------------------ arithmetic

    fun negate(): JSBigInt = when {
        big != null -> of(big.negate())
        isWord -> ofWord(-signum(), word)
        mag != null -> JSBigInt(-small, mag, null)
        else -> this
    }

    fun not(): JSBigInt = if (isSmall) of(small.inv()) else negate().subtract(ONE)

    fun add(o: JSBigInt): JSBigInt {
        if (isSmall && o.isSmall) {
            val r = small + o.small
            if ((small xor r) and (o.small xor r) >= 0) return of(r)
        }
        if (big != null || o.big != null) return of(toBigInteger().add(o.toBigInteger()))
        return if (isWord && o.isWord) sum(signum(), word, o.signum(), o.word) else sum(this, o, o.signum())
    }

    fun subtract(o: JSBigInt): JSBigInt {
        if (isSmall && o.isSmall) {
            val r = small - o.small
            if ((small xor o.small) and (small xor r) >= 0) return of(r)
        }
        if (big != null || o.big != null) return of(toBigInteger().subtract(o.toBigInteger()))
        return if (isWord && o.isWord) sum(signum(), word, -o.signum(), o.word) else sum(this, o, -o.signum())
    }

    fun multiply(o: JSBigInt): JSBigInt {
        if (isSmall && o.isSmall) {
            val a = if (small < 0) small.inv() else small
            val b = if (o.small < 0) o.small.inv() else o.small
            // (a product of an n-bit and an m-bit number has at most n + m bits)
            if (java.lang.Long.numberOfLeadingZeros(a) + java.lang.Long.numberOfLeadingZeros(b) > 65) return of(small * o.small)
        }
        if (big != null || o.big != null) return of(toBigInteger().multiply(o.toBigInteger()))
        val s = signum() * o.signum()
        return if (s == 0) ZERO else if (isWord && o.isWord) product(s, word, o.word) else made(s, product(magnitude(), o.magnitude()))
    }

    /** The quotient, truncated; [o] is not 0. */
    fun divide(o: JSBigInt): JSBigInt {
        if (isSmall && o.isSmall) return if (o.small == -1L) negate() else of(small / o.small)
        if (big != null || o.big != null) return of(toBigInteger().divide(o.toBigInteger()))
        val a = magnitude()
        val b = o.magnitude()
        if (compare(a, b) < 0) return ZERO
        return made(signum() * o.signum(), divided(a, b, null))
    }

    /** The remainder of [divide], of this one's sign; [o] is not 0. */
    fun rem(o: JSBigInt): JSBigInt {
        if (isSmall && o.isSmall) return if (o.small == -1L) ZERO else of(small % o.small)
        if (big != null || o.big != null) return of(toBigInteger().rem(o.toBigInteger()))
        val a = magnitude()
        val b = o.magnitude()
        if (compare(a, b) < 0) return this
        val rest = IntArray(b.size)
        divided(a, b, rest)
        return made(signum(), rest)
    }

    /** This to the power [e], which the caller found to have a size it takes. */
    fun pow(e: Int): JSBigInt {
        if (big != null || bitLength().toLong() * e > MOST * 32L) return of(toBigInteger().pow(e))
        var r = ONE
        var base = this
        var left = e
        while (true) {
            if (left and 1 != 0) r = r.multiply(base)
            left = left shr 1
            if (left == 0) return r
            base = base.multiply(base)
        }
    }

    // ------------------------------------------------------------------ bits (of the two's complement)

    /** ([n] is not negative, here and in the others) */
    fun shiftLeft(n: Int): JSBigInt {
        if (isSmall) {
            if (small == 0L) return this
            if (n < 63) (small shl n).let { if (it shr n == small) return of(it) }
        }
        if (big != null || bitLength().toLong() + n > MOST * 32L) return of(toBigInteger().shiftLeft(n))
        return made(signum(), shiftedLeft(magnitude(), n))
    }

    /** Towards minus infinity. */
    fun shiftRight(n: Int): JSBigInt {
        if (big != null) return of(big.shiftRight(n))
        if (mag == null) return of(small shr minOf(n, 63))
        val s = signum()
        if (s > 0 && isWord) return if (n >= 64) ZERO else ofWord(1, small ushr n)
        val m = magnitude()
        if (n >= bits(m)) return if (s < 0) MINUS_ONE else ZERO
        val r = shiftedRight(m, n)
        return if (s < 0 && lost(m, n)) made(s, added(r, INT_ONE)) else made(s, r)
    }

    fun and(o: JSBigInt): JSBigInt = if (isSmall && o.isSmall) of(small and o.small) else if (big != null || o.big != null) of(toBigInteger().and(o.toBigInteger())) else bitwise(o) { a, b -> a and b }
    fun or(o: JSBigInt): JSBigInt = if (isSmall && o.isSmall) of(small or o.small) else if (big != null || o.big != null) of(toBigInteger().or(o.toBigInteger())) else bitwise(o) { a, b -> a or b }
    fun xor(o: JSBigInt): JSBigInt = if (isSmall && o.isSmall) of(small xor o.small) else if (big != null || o.big != null) of(toBigInteger().xor(o.toBigInteger())) else bitwise(o) { a, b -> a xor b }

    /** This modulo 2^[n], not negative. */
    fun lowBits(n: Int): JSBigInt {
        if (n == 0) return ZERO
        if (n < 64) return of(toLong() and (1L shl n) - 1)
        if (n == 64) return ofUnsigned(toLong())
        if (signum() >= 0 && bitLength() <= n) return this
        if (big != null || n > MOST * 32) return of(toBigInteger().and(BigInteger.ONE.shiftLeft(n).subtract(BigInteger.ONE)))
        val m = twos(magnitude(), signum(), (n + 31) / 32)
        if (n and 31 != 0) m[m.size - 1] = m[m.size - 1] and (1 shl (n and 31)) - 1
        return made(1, m)
    }

    /** The number whose two's complement the lowest [n] bits of this one's are; [n] is not 0. */
    fun signedLowBits(n: Int): JSBigInt {
        if (bitLength() < n) return this
        if (n <= 64) return of(toLong() shl (64 - n) shr (64 - n))
        val low = lowBits(n)
        return if (low.bitLength() == n) low.subtract(ONE.shiftLeft(n)) else low
    }

    /** The ints of the magnitude, the lowest first; not to be written. */
    internal fun ints(): IntArray = if (big != null) magnitude(big) else magnitude()

    private inline fun bitwise(o: JSBigInt, op: (Int, Int) -> Int): JSBigInt {
        if (isWord && o.isWord) {
            // (the two's complement is the low 64 bits and copies of the sign: of the result too)
            val a = toLong()
            val b = o.toLong()
            val low = (op((a ushr 32).toInt(), (b ushr 32).toInt()).toLong() shl 32) or (op(a.toInt(), b.toInt()).toLong() and M)
            if (op(signum() shr 31, o.signum() shr 31) == 0) return ofUnsigned(low)
            // (-2^64 has a magnitude of more)
            if (low < 0) return of(low)
            if (low != 0L) return JSBigInt(-low, MINUS, null)
        }
        val x = magnitude()
        val y = o.magnitude()
        // (an int more, for the signs)
        val n = maxOf(x.size, y.size) + 1
        val r = twos(x, signum(), n)
        val s = twos(y, o.signum(), n)
        for (i in r.indices) r[i] = op(r[i], s[i])
        if (r[n - 1] >= 0) return made(1, r)
        negated(r)
        return made(-1, r)
    }

    private fun magnitude(): IntArray = if (isWord) magnitude(word) else mag!!

    companion object {
        /**
         * The most ints of a magnitude here. Beyond them [BigInteger] multiplies faster: with instructions made for it on
         * HotSpot, in native code on older Androids, which takes longer to start. (At least 4, what two of 64 bits give.)
         */
        internal val MOST: Int = Integer.getInteger("neonjs.bigInt.ints", if (System.getProperty("java.vm.name") == "Dalvik") 32 else 16)
        private const val M = 0xFFFFFFFFL

        /** [mag] of the numbers from 2^63 to 2^64 - 1, and of those from -2^63 - 1 to -2^64 + 1. */
        private val PLUS = IntArray(0)
        private val MINUS = IntArray(0)

        private val INT_ONE = intArrayOf(1)
        private val CACHE = Array(16 + 257) { JSBigInt(it - 16L, null, null) }
        @JvmField val ZERO: JSBigInt = of(0)
        @JvmField val ONE: JSBigInt = of(1)
        @JvmField val MINUS_ONE: JSBigInt = of(-1)

        @JvmStatic fun of(v: Long): JSBigInt = if (v >= -16 && v <= 256) CACHE[v.toInt() + 16] else JSBigInt(v, null, null)

        /** The 64 bits of [v] as an unsigned number. */
        @JvmStatic fun ofUnsigned(v: Long): JSBigInt = if (v >= 0) of(v) else JSBigInt(v, PLUS, null)

        /** The number of magnitude [v], unsigned, and [sign]. */
        private fun ofWord(sign: Int, v: Long): JSBigInt = if (sign >= 0) ofUnsigned(v) else if (v >= 0 || v == Long.MIN_VALUE) of(-v) else JSBigInt(v, MINUS, null)

        @JvmStatic fun of(b: BigInteger): JSBigInt {
            val bits = b.bitLength()
            if (bits < 64) return of(b.toLong())
            if (bits > MOST * 32) return JSBigInt(0, null, b)
            return made(b.signum(), magnitude(b))
        }

        /** The integer [d], a finite one. */
        @JvmStatic fun of(d: Double): JSBigInt {
            if (d > -9.0E18 && d < 9.0E18) return of(d.toLong())
            val bits = java.lang.Double.doubleToRawLongBits(d)
            val v = of((bits and 0xFFFFFFFFFFFFFL) or 0x10000000000000L).shiftLeft(Math.getExponent(d) - 52)
            return if (d < 0) v.negate() else v
        }

        /** The number of the digits (every one a digit of [radix]) in [from, to) of [s]: a time quadratic in them. */
        fun parse(s: String, from: Int, to: Int, radix: Int): JSBigInt {
            val bitsPerDigit = 32 - Integer.numberOfLeadingZeros(radix - 1)
            val m = IntArray(((to - from).toLong() * bitsPerDigit / 32).toInt() + 2)
            var n = 0
            var at = from
            while (at < to) {
                // as many digits at a time as an int has room for
                var power = 1L
                var v = 0L
                while (at < to && power * radix <= Int.MAX_VALUE) {
                    power *= radix
                    v = v * radix + Character.digit(s[at++], radix)
                }
                for (i in 0 until n) {
                    v += (m[i].toLong() and M) * power
                    m[i] = v.toInt()
                    v = v ushr 32
                }
                if (v != 0L) m[n++] = v.toInt()
            }
            return made(1, m)
        }

        /** The number of [sign] and magnitude [m], in the form of its size. */
        private fun made(sign: Int, m: IntArray): JSBigInt {
            var n = m.size
            while (n > 0 && m[n - 1] == 0) n--
            if (n == 0) return ZERO
            if (n <= 2) {
                return ofWord(sign, (if (n == 2) m[1].toLong() shl 32 else 0L) or (m[0].toLong() and M))
            }
            val r = JSBigInt(sign.toLong(), if (n == m.size) m else m.copyOf(n), null)
            return if (n <= MOST) r else JSBigInt(0, null, r.toBigInteger())
        }

        // ------------------------------------------------------------------ magnitudes

        private fun magnitude(b: BigInteger): IntArray {
            val bytes = b.abs().toByteArray()
            val m = IntArray((bytes.size + 3) / 4)
            for (i in bytes.indices) {
                val at = bytes.size - 1 - i
                m[i shr 2] = m[i shr 2] or ((bytes[at].toInt() and 0xFF) shl ((i and 3) * 8))
            }
            return m
        }

        /** Of an unsigned long. */
        private fun magnitude(v: Long): IntArray = if (v ushr 32 == 0L) (if (v == 0L) IntArray(0) else intArrayOf(v.toInt())) else intArrayOf(v.toInt(), (v ushr 32).toInt())

        private fun low(m: IntArray): Long = if (m.isEmpty()) 0L else (m[0].toLong() and M) or (if (m.size > 1) m[1].toLong() shl 32 else 0L)

        private fun bits(m: IntArray): Int = m.size * 32 - Integer.numberOfLeadingZeros(m[m.size - 1])

        /** (without zeros on top) */
        private fun compare(a: IntArray, b: IntArray): Int {
            if (a.size != b.size) return a.size.compareTo(b.size)
            for (i in a.indices.reversed()) if (a[i] != b[i]) return if (a[i].toLong() and M < b[i].toLong() and M) -1 else 1
            return 0
        }

        /** The sum of the numbers of signs [sa] and [sb] and magnitudes [a] and [b]. */
        private fun sum(sa: Int, a: Long, sb: Int, b: Long): JSBigInt {
            if (sa * sb >= 0) {
                val r = a + b
                // (past 2^64)
                if (r + Long.MIN_VALUE < a + Long.MIN_VALUE) return JSBigInt((if (sa == 0) sb else sa).toLong(), intArrayOf(r.toInt(), (r ushr 32).toInt(), 1), null)
                return ofWord(if (sa == 0) sb else sa, r)
            }
            return if (a + Long.MIN_VALUE >= b + Long.MIN_VALUE) ofWord(sa, a - b) else ofWord(sb, b - a)
        }

        /** The product of two magnitudes, not 0, with sign [s]. */
        private fun product(s: Int, a: Long, b: Long): JSBigInt {
            val al = a and M
            val ah = a ushr 32
            val bl = b and M
            val bh = b ushr 32
            val low = al * bl
            // (at most (2^32 - 1)^2 + 2 (2^32 - 1) each)
            val mid = ah * bl + (low ushr 32)
            val mid2 = al * bh + (mid and M)
            val high = ah * bh + (mid ushr 32) + (mid2 ushr 32)
            if (high == 0L) return ofWord(s, (mid2 shl 32) or (low and M))
            val top = (high ushr 32).toInt()
            return JSBigInt(s.toLong(), if (top == 0) intArrayOf(low.toInt(), mid2.toInt(), high.toInt()) else intArrayOf(low.toInt(), mid2.toInt(), high.toInt(), top), null)
        }

        /** [a] + [b] with [b]'s sign being [sb]. */
        private fun sum(a: JSBigInt, b: JSBigInt, sb: Int): JSBigInt {
            val sa = a.signum()
            if (sb == 0) return a
            if (sa == 0) return if (sb == b.signum()) b else b.negate()
            val x = a.magnitude()
            val y = b.magnitude()
            if (sa == sb) return made(sa, added(x, y))
            val c = compare(x, y)
            return if (c == 0) ZERO else if (c > 0) made(sa, subtracted(x, y)) else made(sb, subtracted(y, x))
        }

        private fun added(a: IntArray, b: IntArray): IntArray {
            if (a.size < b.size) return added(b, a)
            val r = IntArray(a.size + 1)
            var carry = 0L
            for (i in a.indices) {
                carry += (a[i].toLong() and M) + (if (i < b.size) b[i].toLong() and M else 0L)
                r[i] = carry.toInt()
                carry = carry ushr 32
            }
            r[a.size] = carry.toInt()
            return r
        }

        /** [a] - [b], of [a] >= [b]. */
        private fun subtracted(a: IntArray, b: IntArray): IntArray {
            val r = IntArray(a.size)
            var borrow = 0L
            for (i in a.indices) {
                val d = (a[i].toLong() and M) - (if (i < b.size) b[i].toLong() and M else 0L) + borrow
                r[i] = d.toInt()
                borrow = d shr 32
            }
            return r
        }

        private fun product(a: IntArray, b: IntArray): IntArray {
            val r = IntArray(a.size + b.size)
            for (i in a.indices) {
                val x = a[i].toLong() and M
                var carry = 0L
                for (j in b.indices) {
                    // (at most (2^32 - 1)^2 + 2 (2^32 - 1), which is 2^64 - 1)
                    carry += x * (b[j].toLong() and M) + (r[i + j].toLong() and M)
                    r[i + j] = carry.toInt()
                    carry = carry ushr 32
                }
                r[i + b.size] = carry.toInt()
            }
            return r
        }

        private fun shiftedLeft(m: IntArray, n: Int): IntArray {
            val ints = n ushr 5
            val by = n and 31
            val r = IntArray(m.size + ints + 1)
            if (by == 0) System.arraycopy(m, 0, r, ints, m.size)
            else {
                var below = 0
                for (i in m.indices) {
                    r[i + ints] = (m[i] shl by) or below
                    below = m[i] ushr (32 - by)
                }
                r[m.size + ints] = below
            }
            return r
        }

        private fun shiftedRight(m: IntArray, n: Int): IntArray {
            val ints = n ushr 5
            val by = n and 31
            if (ints >= m.size) return IntArray(0)
            val r = IntArray(m.size - ints)
            for (i in r.indices) {
                val v = m[i + ints]
                r[i] = if (by == 0) v else (v ushr by) or (if (i + ints + 1 < m.size) m[i + ints + 1] shl (32 - by) else 0)
            }
            return r
        }

        /** Whether [shiftedRight] by [n] leaves out a bit that is set. */
        private fun lost(m: IntArray, n: Int): Boolean {
            val ints = n ushr 5
            for (i in 0 until minOf(ints, m.size)) if (m[i] != 0) return true
            return ints < m.size && n and 31 != 0 && m[ints] shl (32 - (n and 31)) != 0
        }

        /** The two's complement, in [n] ints, of the number of [sign] and magnitude [m]. */
        private fun twos(m: IntArray, sign: Int, n: Int): IntArray {
            val r = m.copyOf(n)
            if (sign < 0) negated(r)
            return r
        }

        private fun negated(r: IntArray) {
            var carry = true
            for (i in r.indices) {
                r[i] = if (carry) -r[i] else r[i].inv()
                if (r[i] != 0) carry = false
            }
        }

        /**
         * [n] / [d] of an unsigned long and an int's worth of one, whose inverse is [inverse], for a quotient below 2^34. In
         * doubles it is less than one off, and takes a quarter of the time of a division of longs.
         */
        private fun unsignedDivide(n: Long, d: Long, inverse: Double): Long {
            val q = ((n ushr 1).toDouble() * 2.0 * inverse).toLong()
            val rest = n - q * d
            return if (rest < 0) q - 1 else if (rest >= d) q + 1 else q
        }

        /** The lowest [n] ints of [m] divided by [d] in their place; the remainder. */
        private fun divideInPlace(m: IntArray, n: Int, d: Long): Int {
            var rest = 0L
            val inverse = 1.0 / d
            for (i in n - 1 downTo 0) {
                val v = (rest shl 32) or (m[i].toLong() and M)
                val q = unsignedDivide(v, d, inverse)
                m[i] = q.toInt()
                rest = v - q * d
            }
            return rest.toInt()
        }

        /** The quotient of [a] and [b], [a] >= [b], and in [rest] (of [b]'s size) the remainder (Knuth's algorithm D). */
        private fun divided(a: IntArray, b: IntArray, rest: IntArray?): IntArray {
            val n = b.size
            if (n == 1) {
                val q = a.copyOf()
                val r = divideInPlace(q, q.size, b[0].toLong() and M)
                if (rest != null) rest[0] = r
                return q
            }
            // [b] with its highest bit set, and [a] as much larger
            val by = Integer.numberOfLeadingZeros(b[n - 1])
            val v = shiftedLeft(b, by)
            val u = shiftedLeft(a, by)
            val top = v[n - 1].toLong() and M
            val next = v[n - 2].toLong() and M
            val inverse = 1.0 / top
            val q = IntArray(a.size - n + 1)
            for (j in q.indices.reversed()) {
                val high = (u[j + n].toLong() shl 32) or (u[j + n - 1].toLong() and M)
                var guess = unsignedDivide(high, top, inverse)
                var left = high - guess * top
                val third = u[j + n - 2].toLong() and M
                while (guess ushr 32 != 0L || (guess * next) + Long.MIN_VALUE > ((left shl 32) or third) + Long.MIN_VALUE) {
                    guess--
                    left += top
                    if (left ushr 32 != 0L) break
                }
                var carry = 0L
                for (i in 0 until n) {
                    val p = guess * (v[i].toLong() and M)
                    val t = (u[i + j].toLong() and M) - carry - (p and M)
                    u[i + j] = t.toInt()
                    carry = (p ushr 32) - (t shr 32)
                }
                val t = (u[j + n].toLong() and M) - carry
                u[j + n] = t.toInt()
                if (t < 0) {
                    // (one too many: about twice in 2^32)
                    guess--
                    carry = 0L
                    for (i in 0 until n) {
                        carry += (u[i + j].toLong() and M) + (v[i].toLong() and M)
                        u[i + j] = carry.toInt()
                        carry = carry ushr 32
                    }
                    u[j + n] += carry.toInt()
                }
                q[j] = guess.toInt()
            }
            if (rest != null) shiftedRight(u, by).let { System.arraycopy(it, 0, rest, 0, n) }
            return q
        }
    }
}
