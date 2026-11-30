package dev.mooner.neonjs.runtime

import java.math.BigInteger

/**
 * BigInt operations that charge their cost before they run. java.math.BigInteger's multiplication, division, powers,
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

    fun multiply(a: BigInteger, b: BigInteger): BigInteger {
        val bits = a.bitLength().toLong() + b.bitLength()
        if (bits > Ops.MAX_BIGINT_BITS) tooBig()
        charge(bits, mulNanos(ints(a), ints(b)))
        return a.multiply(b)
    }

    fun divide(a: BigInteger, b: BigInteger): BigInteger {
        charge(0, divNanos(ints(a), ints(b)))
        return a.divide(b)
    }

    fun rem(a: BigInteger, b: BigInteger): BigInteger {
        charge(0, divNanos(ints(a), ints(b)))
        return a.rem(b)
    }

    /** [base] to the power [e], for |base| > 1. */
    fun pow(base: BigInteger, e: Int): BigInteger {
        val bits = base.bitLength().toLong() * e
        if (bits > Ops.MAX_BIGINT_BITS) tooBig()
        // the last squaring is most of the time
        val half = ints(bits / 2)
        charge(bits, mulNanos(half, half))
        return base.pow(e)
    }

    fun shiftLeft(x: BigInteger, n: Int): BigInteger {
        val bits = x.bitLength().toLong() + n
        if (bits > Ops.MAX_BIGINT_BITS) tooBig()
        charge(bits, 0.0)
        return x.shiftLeft(n)
    }

    /** 2^[n] (n at most [Ops.MAX_BIGINT_BITS]), charged. */
    fun powerOfTwo(n: Int): BigInteger {
        charge(n.toLong(), 0.0)
        return BigInteger.ONE.shiftLeft(n)
    }

    fun toString(b: BigInteger, radix: Int = 10): String {
        val n = ints(b)
        if (n > 16) {
            val chars = (b.bitLength() / (Math.log(radix.toDouble()) / Math.log(2.0))).toLong() + 2
            Agent.current.get()?.checkStringLength(chars)
            // BigInteger prints recursively, dividing at each level
            val levels = maxOf(1.0, Math.log(n / 20.0) / Math.log(2.0))
            charge(chars * 16, if (n < KARATSUBA) n.toDouble() * n * 0.25 else mulNanos(n, n) * levels)
        }
        return b.toString(radix)
    }

    /**
     * The non-negative integer of [s]'s digits in [from, to) in [radix], every one a digit of it (the caller checked);
     * [negative] negates it.
     */
    fun parse(cs: CharSequence, from: Int, to: Int, radix: Int, negative: Boolean = false): BigInteger {
        val s = cs.toString() // once: a rope's pieces would each flatten it
        var i = from
        while (i < to - 1 && s[i] == '0') i++
        val bitsPerDigit = Math.log(radix.toDouble()) / Math.log(2.0)
        if ((to - i) * bitsPerDigit > Ops.MAX_BIGINT_BITS + 1) tooBig()
        val v = if (Integer.bitCount(radix) == 1) parsePowerOfTwo(s, i, to, Integer.numberOfTrailingZeros(radix))
        else parseDivided(s, i, to, radix, HashMap())
        return if (negative) v.negate() else v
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

    /** BigInteger parses this many digits in a few ms, allocating less than the products that would replace it. */
    private const val SMALL_DIGITS = 20_000

    /** The two halves' numbers, the high one times radix^(the low one's length): O(M(n) log n), not BigInteger's n². */
    private fun parseDivided(s: String, from: Int, to: Int, radix: Int, powers: HashMap<Int, BigInteger>): BigInteger {
        val len = to - from
        if (len <= SMALL_DIGITS) return BigInteger(s.substring(from, to), radix)
        val low = len / 2
        val hi = parseDivided(s, from, to - low, radix, powers)
        val lo = parseDivided(s, to - low, to, radix, powers)
        val p = powers.getOrPut(low) { pow(BigInteger.valueOf(radix.toLong()), low) }
        return multiply(hi, p).add(lo)
    }
}
