package dev.mooner.neonjs.builtins

import dev.mooner.neonjs.runtime.Agent
import dev.mooner.neonjs.runtime.NumberConv
import dev.mooner.neonjs.runtime.Ops
import dev.mooner.neonjs.runtime.Rope
import dev.mooner.neonjs.runtime.Undefined
import kotlin.math.abs

/**
 * Builtins the optimizing tier calls as static methods, with the values themselves (JsIr.DIRECT): no array of
 * arguments, no box, and a result whose kind is known. A builtin called through its function object costs 70 to 150 ns
 * on ART before it does anything.
 *
 * The code checks that the function called is the builtin (NativeFunction.intrinsic, an id here) and that every value
 * is of the kind the method takes, and leaves before the call where one is not. A method computes what the builtin
 * does for such values and has no other effect, but for the limits (Agent.work); what it does not do for them (an
 * error to throw, a result past what is made at once) it answers with null, or a negative int, and the code leaves
 * before the call as well. So whatever is unusual is the builtin's own, made by the interpreter.
 */
object Direct {
    /**
     * [method] of builtin [id] for calls whose `this` and arguments are of the kinds [params]: `S` a string, `N` a
     * number, `-` not looked at (`this` of a function that has none). [result]: `S` a string (null: leave), `D` a
     * number, `I` an int (negative: leave, where [leaves]), `Z` a boolean.
     */
    class Entry(@JvmField val index: Int, @JvmField val id: Int, @JvmField val method: String, @JvmField val params: String, @JvmField val result: Char, @JvmField val leaves: Boolean) {
        @JvmField val descriptor: String = buildString {
            append('(')
            for (c in params) if (c == 'S') append("Ljava/lang/String;") else if (c == 'N') append('D')
            append(')').append(if (result == 'S') "Ljava/lang/String;" else result.toString())
        }
        override fun toString() = "$method($params)$result"
    }

    const val FIRST = 64
    const val SLICE = 64
    const val SUBSTRING = 65
    const val SUBSTR = 66
    const val INDEX_OF = 67
    const val LAST_INDEX_OF = 68
    const val INCLUDES = 69
    const val STARTS_WITH = 70
    const val ENDS_WITH = 71
    const val CODE_POINT_AT = 72
    const val AT = 73
    const val TRIM = 74
    const val TRIM_START = 75
    const val TRIM_END = 76
    const val TO_UPPER = 77
    const val TO_LOWER = 78
    const val PAD_START = 79
    const val PAD_END = 80
    const val REPEAT = 81
    const val REPLACE = 82
    const val LOCALE_COMPARE = 83
    const val STRING_VALUE = 84
    const val FROM_CHAR_CODE = 85
    const val PARSE_INT = 86
    const val PARSE_FLOAT = 87
    const val IS_NAN = 88
    const val IS_FINITE = 89
    const val IS_INTEGER = 90
    const val IS_SAFE_INTEGER = 91
    const val NUMBER = 92
    const val STRING = 93
    const val TO_FIXED = 94
    const val RANDOM = 95
    const val DATE_NOW = 96
    const val SIGN = 97
    const val CBRT = 98
    const val LOG2 = 99
    const val LOG10 = 100
    const val LOG1P = 101
    const val EXPM1 = 102
    const val SINH = 103
    const val COSH = 104
    const val TANH = 105
    const val ASIN = 106
    const val ACOS = 107
    const val FROUND = 108
    const val CLZ32 = 109
    const val HYPOT = 110
    private const val LAST = 110

    /** Every entry, by [Entry.index] (JsIr.DIRECT's a). */
    @JvmField val entries: Array<Entry>
    private val byId = arrayOfNulls<Array<Entry>>(LAST - FIRST + 1)

    init {
        val all = ArrayList<Entry>()
        fun def(id: Int, method: String, vararg forms: String) {
            byId[id - FIRST] = Array(forms.size) {
                val f = forms[it]
                val colon = f.indexOf(':')
                Entry(all.size, id, method, f.substring(0, colon), f[colon + 1], f.endsWith('?')).also { e -> all.add(e) }
            }
        }
        def(SLICE, "slice", "SN:S", "SNN:S")
        def(SUBSTRING, "substring", "SN:S", "SNN:S")
        def(SUBSTR, "substr", "SN:S", "SNN:S")
        def(INDEX_OF, "indexOf", "SS:I", "SSN:I")
        def(LAST_INDEX_OF, "lastIndexOf", "SS:I")
        def(INCLUDES, "includes", "SS:Z", "SSN:Z")
        def(STARTS_WITH, "startsWith", "SS:Z", "SSN:Z")
        def(ENDS_WITH, "endsWith", "SS:Z")
        def(CODE_POINT_AT, "codePointAt", "SN:I?")
        def(AT, "at", "SN:S?")
        def(TRIM, "trim", "S:S")
        def(TRIM_START, "trimStart", "S:S")
        def(TRIM_END, "trimEnd", "S:S")
        def(TO_UPPER, "toUpperCase", "S:S?")
        def(TO_LOWER, "toLowerCase", "S:S?")
        def(PAD_START, "padStart", "SN:S?", "SNS:S?")
        def(PAD_END, "padEnd", "SN:S?", "SNS:S?")
        def(REPEAT, "repeat", "SN:S?")
        def(REPLACE, "replace", "SSS:S?")
        def(LOCALE_COMPARE, "localeCompare", "SS:D")
        def(STRING_VALUE, "string", "S:S")
        def(FROM_CHAR_CODE, "fromCharCode", "-N:S")
        def(PARSE_INT, "parseInt", "-S:D", "-N:D", "-SN:D")
        def(PARSE_FLOAT, "parseFloat", "-S:D")
        def(IS_NAN, "isNaN", "-N:Z")
        def(IS_FINITE, "isFinite", "-N:Z")
        def(IS_INTEGER, "isInteger", "-N:Z")
        def(IS_SAFE_INTEGER, "isSafeInteger", "-N:Z")
        def(NUMBER, "number", "-S:D", "-N:D")
        def(STRING, "string", "-N:S", "-S:S")
        def(TO_FIXED, "toFixed", "NN:S?")
        def(RANDOM, "random", "-:D")
        def(DATE_NOW, "dateNow", "-:D")
        def(SIGN, "sign", "-N:D")
        def(CBRT, "cbrt", "-N:D")
        def(LOG2, "log2", "-N:D")
        def(LOG10, "log10", "-N:D")
        def(LOG1P, "log1p", "-N:D")
        def(EXPM1, "expm1", "-N:D")
        def(SINH, "sinh", "-N:D")
        def(COSH, "cosh", "-N:D")
        def(TANH, "tanh", "-N:D")
        def(ASIN, "asin", "-N:D")
        def(ACOS, "acos", "-N:D")
        def(FROUND, "fround", "-N:D")
        def(CLZ32, "clz32", "-N:I")
        def(HYPOT, "hypot", "-NN:D")
        entries = all.toTypedArray()
    }

    /**
     * The entry for a call of builtin [id] with [argc] arguments, `this` and they known to be of [kinds] (`S`, `N`, or
     * 0 where nothing is known: then any fits); null: there is none.
     */
    fun entry(id: Int, argc: Int, kinds: CharArray): Entry? {
        for (e in byId.getOrNull(id - FIRST) ?: return null) {
            if (e.params.length != argc + 1) continue
            if (e.params.indices.all { e.params[it] == '-' || kinds[it] == 0.toChar() || kinds[it] == e.params[it] }) return e
        }
        return null
    }

    /** Longest string made in place where the builtin checks the length first (Agent.checkStringLength), and [over]. */
    private const val AT_ONCE = 1 shl 12
    private fun over(length: Int): Boolean = Agent.current().let { length > it.config.maxStringLength }

    /** The builtins' own accounting for a long string (StringBuiltins.thisStr). */
    private fun scanned(s: String) {
        if (s.length >= 4096) Agent.current.get()?.work(s.length.toLong())
    }

    private fun relative(v: Double, len: Int): Int {
        val i = v.toInt()
        if (i.toDouble() == v) return if (i >= 0) minOf(i, len) else maxOf(0, len + i)
        val r = Ops.integerPart(v)
        return if (r < 0) maxOf(0.0, len + r).toInt() else minOf(r, len.toDouble()).toInt()
    }

    private fun clamp(v: Double, len: Int): Int = StringBuiltins.clamp(Ops.integerPart(v), len)

    @JvmStatic fun slice(s: String, from: Double): String {
        scanned(s)
        val a = relative(from, s.length)
        return if (a >= s.length) "" else s.substring(a)
    }
    @JvmStatic fun slice(s: String, from: Double, to: Double): String {
        scanned(s)
        val a = relative(from, s.length)
        val b = relative(to, s.length)
        return if (a >= b) "" else s.substring(a, b)
    }
    @JvmStatic fun substring(s: String, from: Double): String {
        scanned(s)
        return s.substring(clamp(from, s.length))
    }
    @JvmStatic fun substring(s: String, from: Double, to: Double): String {
        scanned(s)
        val a = clamp(from, s.length)
        val b = clamp(to, s.length)
        return s.substring(minOf(a, b), maxOf(a, b))
    }
    @JvmStatic fun substr(s: String, from: Double): String = slice(s, from)
    @JvmStatic fun substr(s: String, from: Double, count: Double): String {
        scanned(s)
        val a = relative(from, s.length)
        val end = minOf(a + Ops.integerPart(count), s.length.toDouble())
        return if (a >= end) "" else s.substring(a, end.toInt())
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun find(s: String, x: String, from: Int): Int {
        scanned(s)
        // (one character: String.indexOf(int), which ART compiles as an intrinsic)
        return if (x.length == 1) (s as java.lang.String).indexOf(x[0].code, from) else (s as java.lang.String).indexOf(x, from)
    }
    @JvmStatic fun indexOf(s: String, x: String): Int = find(s, x, 0)
    @JvmStatic fun indexOf(s: String, x: String, from: Double): Int = find(s, x, clamp(from, s.length))
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @JvmStatic fun lastIndexOf(s: String, x: String): Int {
        scanned(s)
        return (s as java.lang.String).lastIndexOf(x, s.length)
    }
    @JvmStatic fun includes(s: String, x: String): Boolean = find(s, x, 0) >= 0
    @JvmStatic fun includes(s: String, x: String, from: Double): Boolean = find(s, x, clamp(from, s.length)) >= 0
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @JvmStatic fun startsWith(s: String, x: String): Boolean = (s as java.lang.String).startsWith(x)
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @JvmStatic fun startsWith(s: String, x: String, from: Double): Boolean = (s as java.lang.String).startsWith(x, clamp(from, s.length))
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @JvmStatic fun endsWith(s: String, x: String): Boolean = (s as java.lang.String).endsWith(x)

    @JvmStatic fun codePointAt(s: String, at: Double): Int {
        val p = Ops.integerPart(at)
        return if (p < 0 || p >= s.length) -1 else s.codePointAt(p.toInt())
    }
    @JvmStatic fun at(s: String, at: Double): String? {
        val r = Ops.integerPart(at)
        val k = if (r >= 0) r else s.length + r
        return if (k < 0 || k >= s.length) null else Ops.charString(s[k.toInt()])
    }

    @JvmStatic fun trim(s: String): String {
        scanned(s)
        var a = 0
        var b = s.length
        while (a < b && space(s[a])) a++
        while (b > a && space(s[b - 1])) b--
        return if (b - a == s.length) s else s.substring(a, b)
    }
    @JvmStatic fun trimStart(s: String): String {
        scanned(s)
        var a = 0
        while (a < s.length && space(s[a])) a++
        return if (a == 0) s else s.substring(a)
    }
    @JvmStatic fun trimEnd(s: String): String {
        scanned(s)
        var b = s.length
        while (b > 0 && space(s[b - 1])) b--
        return if (b == s.length) s else s.substring(0, b)
    }
    /** (letters, digits and most punctuation without the table of spaces) */
    private fun space(c: Char): Boolean = (c <= ' ' || c > '\u007F') && NumberConv.isJSWhitespace(c)

    @JvmStatic fun toUpperCase(s: String): String? = if (s.length > AT_ONCE) null else StringBuiltins.toUpperCase(s).takeUnless { over(it.length) }
    @JvmStatic fun toLowerCase(s: String): String? = if (s.length > AT_ONCE) null else StringBuiltins.toLowerCase(s).takeUnless { over(it.length) }

    @JvmStatic fun padStart(s: String, n: Double): String? = padStart(s, n, " ")
    @JvmStatic fun padEnd(s: String, n: Double): String? = padEnd(s, n, " ")
    @JvmStatic fun padStart(s: String, n: Double, fill: String): String? {
        if (!(n > s.length) || fill.isEmpty()) return s
        if (n > AT_ONCE) return null
        val count = n.toInt() - s.length
        if (count == 0) return s
        if (over(n.toInt())) return null
        val sb = StringBuilder(n.toInt())
        fill(sb, count, fill)
        return sb.append(s).toString()
    }
    @JvmStatic fun padEnd(s: String, n: Double, fill: String): String? {
        if (!(n > s.length) || fill.isEmpty()) return s
        if (n > AT_ONCE) return null
        val count = n.toInt() - s.length
        if (count == 0) return s
        if (over(n.toInt())) return null
        val sb = StringBuilder(n.toInt()).append(s)
        fill(sb, count, fill)
        return sb.toString()
    }
    /** [count] characters of [fill] over and over. */
    private fun fill(sb: StringBuilder, count: Int, fill: String) {
        if (fill.length == 1) {
            val c = fill[0]
            repeat(count) { sb.append(c) }
            return
        }
        var left = count
        while (left >= fill.length) {
            sb.append(fill)
            left -= fill.length
        }
        sb.append(fill, 0, left)
    }
    @JvmStatic fun repeat(s: String, n: Double): String? {
        val k = Ops.integerPart(n)
        if (k < 0 || k * s.length > AT_ONCE || k > AT_ONCE) return null
        val count = k.toInt()
        if (count == 0 || s.isEmpty()) return ""
        if (over(count * s.length)) return null
        if (count == 1) return s
        val sb = StringBuilder(count * s.length)
        fill(sb, count * s.length, s)
        return sb.toString()
    }

    /** Of a string for the first of another, where the replacement has no `$`. */
    @JvmStatic fun replace(s: String, x: String, by: String): String? {
        if (s.length + by.length > AT_ONCE || by.indexOf('$') >= 0) return null
        val p = find(s, x, 0)
        if (p < 0) return s
        return StringBuilder(s.length - x.length + by.length).append(s, 0, p).append(by).append(s, p + x.length, s.length).toString()
    }

    @JvmStatic fun localeCompare(s: String, x: String): Double = StringBuiltins.localeCompare(s, x)
    @JvmStatic fun string(s: String): String = s
    @JvmStatic fun string(v: Double): String = NumberConv.toString(v)
    @JvmStatic fun fromCharCode(v: Double): String = Ops.charString(Ops.toInt32(v).toChar())

    @JvmStatic fun parseInt(s: String): Double = parseInt(s, 0.0)
    /** (radix 0 is none given: 10, or 16 after a `0x`) */
    @JvmStatic fun parseInt(s: String, radix: Double): Double {
        if ((radix == 0.0 || radix == 10.0) && s.length in 1..9) {
            var v = 0
            var i = 0
            while (i < s.length) {
                val d = s[i] - '0'
                if (d !in 0..9) return parse(s, radix)
                v = v * 10 + d
                i++
            }
            return v.toDouble()
        }
        return parse(s, radix)
    }
    private fun parse(s: String, radix: Double): Double {
        Agent.current.get()?.work(s.length.toLong())
        return GlobalBuiltins.parseInt(s, radix)
    }
    /** Of a number: of the string it is in decimal, which is its integer part unless it is written with an exponent. */
    @JvmStatic fun parseInt(v: Double): Double {
        val a = abs(v)
        if (a < 1e21 && a >= 1e-6) return if (v < 0) Math.ceil(v) else Math.floor(v)
        return if (v == 0.0) 0.0 else GlobalBuiltins.parseInt(NumberConv.toString(v), Undefined)
    }
    @JvmStatic fun parseFloat(s: String): Double {
        Agent.current.get()?.work(s.length.toLong())
        return GlobalBuiltins.parseFloat(s)
    }
    @JvmStatic fun number(s: String): Double = Ops.toNumber(s)
    @JvmStatic fun number(v: Double): Double = v
    @JvmStatic fun isNaN(v: Double): Boolean = v != v
    @JvmStatic fun isFinite(v: Double): Boolean = v - v == 0.0
    @JvmStatic fun isInteger(v: Double): Boolean = v.toInt().toDouble() == v || Ops.isIntegral(v)
    @JvmStatic fun isSafeInteger(v: Double): Boolean = isInteger(v) && abs(v) <= 9007199254740991.0
    @JvmStatic fun toFixed(v: Double, digits: Double): String? {
        val f = Ops.integerPart(digits)
        return if (f < 0 || f > 100) null else NumberConv.toFixed(v, f.toInt())
    }

    @JvmStatic fun random(): Double = Agent.current().nextRandom()
    @JvmStatic fun dateNow(): Double = DateTime.now()

    @JvmStatic fun sign(v: Double): Double = MathBuiltins.sign(v)
    @JvmStatic fun cbrt(v: Double): Double = Math.cbrt(v)
    @JvmStatic fun log2(v: Double): Double = MathBuiltins.log2(v)
    @JvmStatic fun log10(v: Double): Double = Math.log10(v)
    @JvmStatic fun log1p(v: Double): Double = Math.log1p(v)
    @JvmStatic fun expm1(v: Double): Double = Math.expm1(v)
    @JvmStatic fun sinh(v: Double): Double = Math.sinh(v)
    @JvmStatic fun cosh(v: Double): Double = Math.cosh(v)
    @JvmStatic fun tanh(v: Double): Double = Math.tanh(v)
    @JvmStatic fun asin(v: Double): Double = Math.asin(v)
    @JvmStatic fun acos(v: Double): Double = Math.acos(v)
    @JvmStatic fun fround(v: Double): Double = v.toFloat().toDouble()
    @JvmStatic fun clz32(v: Double): Int = Integer.numberOfLeadingZeros(Ops.toInt32(v))
    @JvmStatic fun hypot(a: Double, b: Double): Double = MathBuiltins.hypot(doubleArrayOf(a, b))
}
