package dev.mooner.neonjs.runtime

import java.math.BigInteger

/**
 * BigInt operations that charge their cost before they run, of the [JSBigInt]s that are large (the others take no time to
 * speak of). java.math.BigInteger's multiplication, division, powers,
 * parsing and printing run to the end once called, with no interrupt check, in time superlinear in the operands'
 * size (a product of two 100M-bit numbers took 20 s, a power 95 s, a parse of 3M digits two minutes). Each is charged
 * first: its result's size against the allocation budget, an estimate of its time against the time limit and the
 * instruction budget ([VmAgent.chargeWork]). The estimates are a fast machine's, so that what is refused would have run
 * past the limit anyway. Parsing is linear for the radixes that are powers of two, and divide and conquer for the
 * others.
 */
internal object BigInts {
    /** BigInteger's Karatsuba and Burnikel-Ziegler thresholds, in ints. */
    private const val KARATSUBA = 80
    private const val BZ_OFFSET = 40

    /** Below this estimate (ns) and result size (bits), nothing is charged. */
    private const val CHARGE_NANOS = 50_000.0
    private const val CHARGE_BITS = 1L shl 19

    private fun ints(bits: Long): Long = maxOf(1L, (bits + 31) / 32)

    private fun ints(b: BigInteger): Long = ints(b.bitLength().toLong())

    private fun ints(b: JSBigInt): Long = ints(b.bitLength().toLong())

    /** Estimated time (ns) of a product of an [n]-int and an [m]-int number: schoolbook, or Karatsuba / Toom-Cook. */
    fun mulNanos(n: Long, m: Long): Double =
        if (minOf(n, m) < KARATSUBA) n.toDouble() * m * 0.25 else Math.pow(n.toDouble() * m, 0.7325)

    private fun divNanos(n: Long, m: Long): Double {
        val q = n - m + 1
        if (q <= 0) return 0.0
        return if (m < KARATSUBA || q < BZ_OFFSET) q.toDouble() * m * 0.25 else Math.pow(q.toDouble() * m, 0.7325)
    }

    fun charge(resultBits: Long, nanos: Double) {
        if (nanos < CHARGE_NANOS && resultBits < CHARGE_BITS) return
        val a = Agent.current.get() ?: return
        a.reserveAllocation(resultBits / 8)
        if (nanos >= CHARGE_NANOS) a.chargeWork(nanos.toLong())
    }

    private fun tooBig(): Nothing = throw JSException.rangeError("Maximum BigInt size exceeded")

    fun multiply(a: JSBigInt, b: JSBigInt): JSBigInt {
        if (!a.isLarge && !b.isLarge) return a.multiply(b)
        val bits = a.bitLength().toLong() + b.bitLength()
        if (bits > Ops.MAX_BIGINT_BITS) tooBig()
        charge(bits, mulNanos(ints(a), ints(b)))
        return a.multiply(b)
    }

    fun divide(a: JSBigInt, b: JSBigInt): JSBigInt {
        if (a.isLarge) charge(0, divNanos(ints(a), ints(b)))
        return a.divide(b)
    }

    fun rem(a: JSBigInt, b: JSBigInt): JSBigInt {
        if (a.isLarge) charge(0, divNanos(ints(a), ints(b)))
        return a.rem(b)
    }

    /** [base] to the power [e], for |base| > 1. */
    fun pow(base: JSBigInt, e: Int): JSBigInt {
        val bits = base.bitLength().toLong() * e
        if (bits > Ops.MAX_BIGINT_BITS) tooBig()
        // the last squaring is most of the time
        val half = ints(bits / 2)
        charge(bits, mulNanos(half, half))
        return base.pow(e)
    }

    fun shiftLeft(x: JSBigInt, n: Int): JSBigInt {
        val bits = x.bitLength().toLong() + n
        if (bits > Ops.MAX_BIGINT_BITS) tooBig()
        charge(bits, 0.0)
        return x.shiftLeft(n)
    }

    /** The lowest [n] bits of [b] (n at most [Ops.MAX_BIGINT_BITS]) as a number not negative, charged. */
    fun lowBits(b: JSBigInt, n: Int): JSBigInt {
        if (b.signum() >= 0 && b.bitLength() <= n) return b
        charge(n.toLong(), 0.0)
        return b.lowBits(n)
    }

    /** The lowest [n] bits of [b] (not none) as a two's complement, charged. */
    fun signedLowBits(b: JSBigInt, n: Int): JSBigInt {
        if (b.bitLength() < n) return b
        charge(n.toLong(), 0.0)
        return b.signedLowBits(n)
    }

    /**
     * Numbers over this many ints are printed in pieces ([printDigits]), the others by BigInteger in one call, which
     * takes a few ms on HotSpot at this size (about 40,000 decimal digits).
     */
    private const val PIECE_INTS = 4096L

    /** BigInteger's printing time (ns) for an [n]-int number: recursive above schoolbook, dividing at each level. */
    private fun printNanos(n: Long): Double {
        val levels = maxOf(1.0, Math.log(n / 20.0) / Math.log(2.0))
        return if (n < KARATSUBA) n.toDouble() * n * 0.25 else mulNanos(n, n) * levels
    }

    fun toString(v: JSBigInt, radix: Int = 10): String {
        val n = ints(v)
        if (n <= 16) return v.toString(radix)
        val chars = (v.bitLength() / (Math.log(radix.toDouble()) / Math.log(2.0))).toLong() + 2
        val agent = Agent.current.get()
        agent?.checkStringLength(chars)
        if (!v.isLarge) return v.toString(radix)
        val b = v.toBigInteger()
        if (Integer.bitCount(radix) == 1) return printPowerOfTwo(b, Integer.numberOfTrailingZeros(radix), chars, agent)
        // the whole conversion, charged before it starts
        charge(chars * 16, printNanos(n))
        if (n <= PIECE_INTS || agent == null) return b.toString(radix)
        // BigInteger prints recursively too, dividing by powers of the radix, but in one call: a million digits ran
        // past the deadline whatever the estimate said. Here the deadline is checked before every division.
        val sb = StringBuilder(chars.toInt())
        if (b.signum() < 0) sb.append('-')
        val powers = ArrayList<BigInteger>()
        val cached = powerCache[radix]
        if (cached != null) powers.addAll(cached) else powers.add(BigInteger.valueOf(radix.toLong()).pow(leafDigits(radix)))
        val known = powers.size
        printDigits(b.abs(), radix, sb, 0, powers, agent)
        if (powers.size > known) {
            val keep = powers.filter { it.bitLength() <= CACHED_POWER_BITS }
            if (keep.size > (cached?.size ?: 0)) powerCache = powerCache.copyOf().also { it[radix] = keep.toTypedArray() }
        }
        return sb.toString()
    }

    /** Digits of the first power of [radix] that divides a number printed in pieces: half a [PIECE_INTS] number's. */
    private fun leafDigits(radix: Int): Int = (PIECE_INTS * 16 / (Math.log(radix.toDouble()) / Math.log(2.0))).toInt()

    /** Powers of a radix kept between conversions, as BigInteger keeps its own: up to this size (bits). */
    private const val CACHED_POWER_BITS = 1 shl 22

    /** radix^(leafDigits * 2^i) for i = 0, 1, ..., by radix, of at most [CACHED_POWER_BITS] bits; replaced, never changed. */
    @Volatile private var powerCache = arrayOfNulls<Array<BigInteger>>(37)

    /**
     * The time limit's exception at once when a step of about [nanos] of a conversion charged as a whole would end past
     * the deadline, and the interrupt's when one was requested. The instruction budget was charged with the whole.
     */
    private fun beforeStep(a: Agent, nanos: Double) {
        a.checkWaitLimits()
        val deadline = a.deadlineNanos
        if (deadline != 0L && System.nanoTime() + nanos.toLong() > deadline) throw ExecutionTimeoutException("Execution time limit exceeded")
    }

    /**
     * Appends the digits of [x] (non-negative) to [sb], zero-padded to [pad] digits. [powers] are radix^(leafDigits
     * * 2^i), made as needed.
     */
    private fun printDigits(x: BigInteger, radix: Int, sb: StringBuilder, pad: Int, powers: ArrayList<BigInteger>, a: Agent) {
        if (x.bitLength() < powers[0].bitLength() * 2L) {
            beforeStep(a, printNanos(ints(x)))
            val s = x.toString(radix)
            for (k in s.length until pad) sb.append('0')
            sb.append(s)
            return
        }
        // the power nearest the square root of x, as BigInteger splits (x has at least twice the first power's bits)
        val i = Math.round(Math.log(x.bitLength() / 2.0 / powers[0].bitLength()) / Math.log(2.0)).toInt()
        while (powers.size <= i) {
            val p = powers[powers.size - 1]
            beforeStep(a, mulNanos(ints(p), ints(p)))
            powers.add(p.multiply(p))
        }
        val d = powers[i]
        val digits = leafDigits(radix) shl i
        beforeStep(a, divNanos(ints(x), ints(d)))
        val qr = x.divideAndRemainder(d)
        printDigits(qr[0], radix, sb, if (pad > 0) pad - digits else 0, powers, a)
        printDigits(qr[1], radix, sb, digits, powers, a)
    }

    /**
     * [b] in the radix 2^[bitsPerDigit], read off its bits: no division, linear time, charged as other linear work
     * ([VmAgent.work]) and checking the clock as it goes.
     */
    private fun printPowerOfTwo(b: BigInteger, bitsPerDigit: Int, chars: Long, a: Agent?): String {
        charge(chars * 16, 0.0)
        a?.work(chars)
        val mag = b.abs()
        val digits = (mag.bitLength() + bitsPerDigit - 1) / bitsPerDigit
        val bytes = mag.toByteArray()
        val negative = b.signum() < 0
        val out = CharArray(digits + if (negative) 1 else 0)
        val mask = (1 shl bitsPerDigit) - 1
        var acc = 0L
        var accBits = 0
        var k = bytes.size
        var at = out.size
        for (d in 0 until digits) {
            if (d and 0xFFFF == 0xFFFF) a?.checkWaitLimits()
            while (accBits < bitsPerDigit && k > 0) {
                acc = acc or ((bytes[--k].toLong() and 0xFF) shl accBits)
                accBits += 8
            }
            out[--at] = Character.forDigit((acc and mask.toLong()).toInt(), 1 shl bitsPerDigit)
            acc = acc ushr bitsPerDigit
            accBits -= bitsPerDigit
        }
        if (negative) out[0] = '-'
        return String(out)
    }

    /**
     * The non-negative integer of [s]'s digits in [from, to) in [radix], every one a digit of it (the caller checked);
     * [negative] negates it.
     */
    fun parse(cs: CharSequence, from: Int, to: Int, radix: Int, negative: Boolean = false): JSBigInt {
        val s = cs.toString() // once: a rope's pieces would each flatten it
        var i = from
        while (i < to - 1 && s[i] == '0') i++
        if (to - i <= FEW_DIGITS) return JSBigInt.parse(s, i, to, radix).let { if (negative) it.negate() else it }
        val bitsPerDigit = Math.log(radix.toDouble()) / Math.log(2.0)
        if ((to - i) * bitsPerDigit > Ops.MAX_BIGINT_BITS + 1) tooBig()
        val v = if (Integer.bitCount(radix) == 1) parsePowerOfTwo(s, i, to, Integer.numberOfTrailingZeros(radix))
        else parseDivided(s, i, to, radix, HashMap())
        return JSBigInt.of(if (negative) v.negate() else v)
    }

    private fun parsePowerOfTwo(s: String, from: Int, to: Int, bitsPerDigit: Int): BigInteger {
        val bits = (to - from).toLong() * bitsPerDigit
        charge(bits, 0.0)
        val bytes = ByteArray(((bits + 7) / 8).toInt())
        var at = bytes.size
        var acc = 0L
        var accBits = 0
        for (k in to - 1 downTo from) {
            acc = acc or (NumberConv.digitVal(s[k], 1 shl bitsPerDigit).toLong() shl accBits)
            accBits += bitsPerDigit
            while (accBits >= 8) {
                bytes[--at] = acc.toByte()
                acc = acc ushr 8
                accBits -= 8
            }
        }
        if (accBits > 0) bytes[--at] = acc.toByte()
        return BigInteger(1, bytes)
    }

    /** [JSBigInt.parse] takes these in some microseconds. */
    private const val FEW_DIGITS = 400

    /** BigInteger parses this many digits in a few ms, allocating less than the products that would replace it. */
    private const val SMALL_DIGITS = 20_000

    /** The two halves' numbers, the high one times radix^(the low one's length): O(M(n) log n), not BigInteger's n². */
    private fun parseDivided(s: String, from: Int, to: Int, radix: Int, powers: HashMap<Int, BigInteger>): BigInteger {
        val len = to - from
        if (len <= SMALL_DIGITS) return BigInteger(s.substring(from, to), radix)
        val low = len / 2
        val hi = parseDivided(s, from, to - low, radix, powers)
        val lo = parseDivided(s, to - low, to, radix, powers)
        val p = powers.getOrPut(low) { pow(JSBigInt.of(radix.toLong()), low).toBigInteger() }
        return multiply(JSBigInt.of(hi), JSBigInt.of(p)).toBigInteger().add(lo)
    }
}
