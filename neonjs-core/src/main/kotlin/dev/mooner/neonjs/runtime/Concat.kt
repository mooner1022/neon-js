package dev.mooner.neonjs.runtime

/**
 * String concatenation of several parts at once (the bytecode's CONCAT): `"item" + i + ":" + x` and templates, which the
 * compiler gives as one instruction. A part is a string or a number ([part] made it one, in the order JavaScript
 * converts them); short results are made in one step, a number written into them without a string of its own.
 *
 * The one-line functions are `StringBuilder` chains on purpose: ART compiles a chain of appends of strings and ints to
 * one call that makes the result in one allocation (its StringBuilderAppend, API 30), and HotSpot does the like (its
 * OptimizeStringConcat). `String.concat` for each `+` and `Integer.toString` took four times as long on ART.
 */
object Concat {
    /** The most parts of one CONCAT: a longer chain goes on with the result as its first part. */
    const val MAX_PARTS = 8

    /** Up to here (chars) several parts are copied into a flat string; [LONG]: a part that stays one in a rope. */
    private const val FLAT = 256
    private const val LONG = 64

    /** [Rope.concat]'s, for two parts. */
    private const val FLAT2 = 32
    /** The digits of an int32 and its sign, at most. */
    private const val INT = 11

    /**
     * Operand [v] of a concatenation, as a string or a number: a number stays one (its string is the result's part), an
     * object is made a primitive with the hint of `+` ([kind] 0) or of a template (1). Throws for a symbol.
     */
    @JvmStatic
    fun part(v: Any?, kind: Int): Any {
        if (v is CharSequence || v is Double) return v
        val p = if (v is JSObject) Ops.toPrimitive(v, if (kind == 0) Ops.HINT_DEFAULT else Ops.HINT_STRING) else v
        return if (p is CharSequence || p is Double) p else Ops.toString(p)
    }

    // ------------------------------------------------------------------ parts of any kind

    @JvmStatic
    fun concat1(a: Any?): Any = if (a is Double) NumberConv.toString(a) else a!!

    @JvmStatic
    fun concat2(a: Any?, b: Any?): Any = when {
        b is Double -> concat2At1(a, b)
        a is Double -> concat2At0(a, b)
        else -> Rope.concat(a as CharSequence, b as CharSequence)
    }

    @JvmStatic
    fun concat3(a: Any?, b: Any?, c: Any?): Any = when {
        grows(a) -> Rope.concat(a as CharSequence, concat2(b, c) as CharSequence)
        b is Double -> concat3At1(a, b, c)
        a is Double -> concat3At0(a, b, c)
        c is Double -> concat3At2(a, b, c)
        a is String && b is String && c is String && a.length + b.length + c.length <= FLAT -> sss(a, b, c)
        else -> pieces(arrayOf(a, b, c))
    }

    @JvmStatic
    fun concat4(a: Any?, b: Any?, c: Any?, d: Any?): Any = when {
        grows(a) -> Rope.concat(a as CharSequence, concat3(b, c, d) as CharSequence)
        b is Double -> concat4At1(a, b, c, d)
        a is Double -> concat4At0(a, b, c, d)
        c is Double -> concat4At2(a, b, c, d)
        d is Double -> concat4At3(a, b, c, d)
        a is String && b is String && c is String && d is String && fits(a, b, c, d) -> ssss(a, b, c, d)
        else -> pieces(arrayOf(a, b, c, d))
    }

    /** The parts in [parts], which it may change. */
    @JvmStatic
    fun concatN(parts: Array<Any?>): Any = when (parts.size) {
        1 -> concat1(parts[0])
        2 -> concat2(parts[0], parts[1])
        3 -> concat3(parts[0], parts[1], parts[2])
        4 -> concat4(parts[0], parts[1], parts[2], parts[3])
        else -> pieces(parts)
    }

    /** The interpreter's: the [n] parts from [at] on in [s]. */
    @JvmStatic
    fun concat(s: Array<Any?>, at: Int, n: Int): Any = when (n) {
        1 -> concat1(s[at])
        2 -> concat2(s[at], s[at + 1])
        3 -> concat3(s[at], s[at + 1], s[at + 2])
        4 -> concat4(s[at], s[at + 1], s[at + 2], s[at + 3])
        else -> pieces(s.copyOfRange(at, at + n))
    }

    // ------------------------------------------------------------------ one part a number (compiled code has it unboxed)

    @JvmStatic
    fun concat1At0(a: Double): Any = NumberConv.toString(a)

    @JvmStatic
    fun concat2At0(a: Double, b: Any?): Any {
        val i = a.toInt()
        if (i.toDouble() == a && b is String && b.length < FLAT2 - INT) return ns(i, b)
        return concat2(NumberConv.toString(a), text(b))
    }

    @JvmStatic
    fun concat2At1(a: Any?, b: Double): Any {
        val i = b.toInt()
        if (i.toDouble() == b && a is String && a.length < FLAT2 - INT) return sn(a, i)
        return concat2(text(a), NumberConv.toString(b))
    }

    @JvmStatic
    fun concat3At0(a: Double, b: Any?, c: Any?): Any {
        val i = a.toInt()
        if (i.toDouble() == a && b is String) {
            if (c is String && b.length + c.length <= FLAT) return nss(i, b, c)
            if (c is Double && b.length <= FLAT) c.toInt().let { if (it.toDouble() == c) return nsn(i, b, it) }
        }
        return concat3(NumberConv.toString(a), text(b), text(c))
    }

    @JvmStatic
    fun concat3At1(a: Any?, b: Double, c: Any?): Any {
        if (grows(a)) return Rope.concat(a as CharSequence, concat2At0(b, c) as CharSequence)
        val i = b.toInt()
        if (i.toDouble() == b && a is String && c is String && a.length + c.length <= FLAT) return sns(a, i, c)
        return concat3(text(a), NumberConv.toString(b), text(c))
    }

    @JvmStatic
    fun concat3At2(a: Any?, b: Any?, c: Double): Any {
        if (grows(a)) return Rope.concat(a as CharSequence, concat2At1(b, c) as CharSequence)
        val i = c.toInt()
        if (i.toDouble() == c && a is String && b is String && a.length + b.length <= FLAT) return ssn(a, b, i)
        return concat3(text(a), text(b), NumberConv.toString(c))
    }

    @JvmStatic
    fun concat4At0(a: Double, b: Any?, c: Any?, d: Any?): Any {
        val i = a.toInt()
        if (i.toDouble() == a && b is String && d is String) {
            if (c is String && fits("", b, c, d)) return nsss(i, b, c, d)
            if (c is Double && fits("", b, "", d)) c.toInt().let { if (it.toDouble() == c) return nsns(i, b, it, d) }
        }
        return concat4(NumberConv.toString(a), text(b), text(c), text(d))
    }

    @JvmStatic
    fun concat4At1(a: Any?, b: Double, c: Any?, d: Any?): Any {
        if (grows(a)) return Rope.concat(a as CharSequence, concat3At0(b, c, d) as CharSequence)
        val i = b.toInt()
        if (i.toDouble() == b && a is String && c is String) {
            if (d is String && fits(a, "", c, d)) return snss(a, i, c, d)
            if (d is Double && fits(a, "", c, "")) d.toInt().let { if (it.toDouble() == d) return snsn(a, i, c, it) }
        }
        return concat4(text(a), NumberConv.toString(b), text(c), text(d))
    }

    @JvmStatic
    fun concat4At2(a: Any?, b: Any?, c: Double, d: Any?): Any {
        if (grows(a)) return Rope.concat(a as CharSequence, concat3At1(b, c, d) as CharSequence)
        val i = c.toInt()
        if (i.toDouble() == c && a is String && b is String && d is String && fits(a, b, "", d)) return ssns(a, b, i, d)
        return concat4(text(a), text(b), NumberConv.toString(c), text(d))
    }

    @JvmStatic
    fun concat4At3(a: Any?, b: Any?, c: Any?, d: Double): Any {
        if (grows(a)) return Rope.concat(a as CharSequence, concat3At2(b, c, d) as CharSequence)
        val i = d.toInt()
        if (i.toDouble() == d && a is String && b is String && c is String && fits(a, b, c, "")) return sssn(a, b, c, i)
        return concat4(text(a), text(b), text(c), NumberConv.toString(d))
    }

    // ------------------------------------------------------------------ the results

    /** [v]'s string where it is a number. */
    private fun text(v: Any?): Any? = if (v is Double) NumberConv.toString(v) else v

    /** Whether [a], the first part, is long already: a string that grows (`s = s + a + b`), which is not copied each time. */
    private fun grows(a: Any?) = a is Rope || a is String && a.length >= LONG

    private fun fits(a: String, b: String, c: String, d: String) = a.length + b.length + c.length + d.length <= FLAT

    private fun ns(a: Int, b: String): String = StringBuilder().append(a).append(b).toString()
    private fun sn(a: String, b: Int): String = StringBuilder().append(a).append(b).toString()
    private fun sss(a: String, b: String, c: String): String = StringBuilder().append(a).append(b).append(c).toString()
    private fun nss(a: Int, b: String, c: String): String = StringBuilder().append(a).append(b).append(c).toString()
    private fun sns(a: String, b: Int, c: String): String = StringBuilder().append(a).append(b).append(c).toString()
    private fun ssn(a: String, b: String, c: Int): String = StringBuilder().append(a).append(b).append(c).toString()
    private fun ssss(a: String, b: String, c: String, d: String): String =
        StringBuilder().append(a).append(b).append(c).append(d).toString()
    private fun nsss(a: Int, b: String, c: String, d: String): String =
        StringBuilder().append(a).append(b).append(c).append(d).toString()
    private fun snss(a: String, b: Int, c: String, d: String): String =
        StringBuilder().append(a).append(b).append(c).append(d).toString()
    private fun ssns(a: String, b: String, c: Int, d: String): String =
        StringBuilder().append(a).append(b).append(c).append(d).toString()
    private fun nsn(a: Int, b: String, c: Int): String = StringBuilder().append(a).append(b).append(c).toString()
    private fun nsns(a: Int, b: String, c: Int, d: String): String =
        StringBuilder().append(a).append(b).append(c).append(d).toString()
    private fun snsn(a: String, b: Int, c: String, d: Int): String =
        StringBuilder().append(a).append(b).append(c).append(d).toString()
    private fun sssn(a: String, b: String, c: String, d: Int): String =
        StringBuilder().append(a).append(b).append(c).append(d).toString()
    private fun eight(a: String, b: String, c: String, d: String, e: String, f: String, g: String, h: String): String =
        StringBuilder().append(a).append(b).append(c).append(d).append(e).append(f).append(g).append(h).toString()

    /** The parts in one flat string, numbers among them written into it: null where there are none, or it is not short. */
    private fun short(parts: Array<Any?>): String? {
        var total = 0
        var numbers = 0
        for (p in parts) {
            when (p) {
                is Double -> {
                    numbers++
                    total += INT
                }
                is String if p.length < FLAT -> total += p.length
                else -> return null
            }
            if (total > FLAT) return null
        }
        if (numbers == 0 || parts[0].let { it is String && it.length >= LONG }) return null
        val sb = StringBuilder(total)
        for (p in parts) if (p is Double) NumberConv.append(sb, p) else sb.append(p as String)
        return sb.toString()
    }

    /**
     * Any number of parts: one flat string where it is short; else a rope of the long parts and of the short ones between
     * them, each run of those one flat string.
     */
    private fun pieces(parts: Array<Any?>): CharSequence {
        val n = parts.size
        short(parts)?.let { return it }
        var total = 0L
        var flat = true
        for (k in 0 until n) {
            var p = parts[k]
            if (p is Double) {
                p = NumberConv.toString(p)
                parts[k] = p
            }
            total += (p as CharSequence).length
            if (p !is String || k == 0 && grows(p)) flat = false
        }
        if (flat && total <= FLAT) {
            if (n <= 8) {
                fun s(k: Int) = if (k < n) parts[k] as String else ""
                return eight(s(0), s(1), s(2), s(3), s(4), s(5), s(6), s(7))
            }
            val sb = StringBuilder(total.toInt())
            for (p in parts) sb.append(p as String)
            return sb.toString()
        }
        var r: CharSequence = ""
        var short: StringBuilder? = null
        for (p in parts) {
            p as CharSequence
            if (p is String && p.length < LONG) {
                val sb = short ?: StringBuilder().also { short = it }
                sb.append(p)
                continue
            }
            short?.let { r = Rope.concat(r, it.toString()) }
            short = null
            r = Rope.concat(r, p)
        }
        short?.let { r = Rope.concat(r, it.toString()) }
        return r
    }
}
