package dev.mooner.neonjs.runtime

/**
 * The order collators give strings of ASCII letters and digits only, whichever changes neither of them (the root
 * collation, java.text's root rules): digits before letters, letters by the alphabet whatever their case, a string
 * before one it starts. A collator takes 100 to 200 ns for two short words.
 */
object AsciiOrder {
    /** Of [compare]: another character in one of them, or the same but for case. */
    const val UNKNOWN = 2

    /** -1, 0, 1 or [UNKNOWN]. */
    @JvmStatic
    fun compare(a: String, b: String): Int {
        val n = minOf(a.length, b.length)
        var r = 0
        var i = 0
        var same = true
        while (i < n) {
            val x = a[i]
            val y = b[i]
            val fx = folded(x)
            val fy = folded(y)
            if (fx < 0 || fy < 0) return UNKNOWN
            if (r == 0) r = fx - fy
            if (x != y) same = false
            i++
        }
        val rest = if (a.length > n) a else b
        while (i < rest.length) if (folded(rest[i++]) < 0) return UNKNOWN
        if (r == 0) r = a.length - b.length
        return if (r != 0) Integer.signum(r) else if (same) 0 else UNKNOWN
    }

    /** Whether [s] has only characters [compare] orders. */
    @JvmStatic
    fun covers(s: String): Boolean = s.all { folded(it) >= 0 }

    /** An ASCII digit, or letter in lower case; -1 for another character. */
    private fun folded(c: Char): Int = when (c) {
        in '0'..'9', in 'a'..'z' -> c.code
        in 'A'..'Z' -> c.code + 32
        else -> -1
    }
}
