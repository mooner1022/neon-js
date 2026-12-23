package dev.mooner.neonjs.builtins

import dev.mooner.neonjs.runtime.Agent

/**
 * The replacement template of a regular expression's replace (GetSubstitution), taken apart once for all its matches:
 * pieces of three ints each, a kind and its operands. [captures]: the program's capture groups, [names] their names.
 */
internal class ReplacementTemplate(private val text: String, captures: Int, names: Array<String?>?) {
    private var ops = IntArray(3)
    private var used = 0

    init {
        var i = 0
        var from = 0 // of the text not taken yet
        val n = text.length
        while (true) {
            i = text.indexOf('$', i)
            if (i < 0 || i + 1 >= n) break
            val d = text[i + 1]
            var kind = 0
            var a = 0
            var b = 0
            var next = i + 2
            when (d) {
                '$' -> { kind = TEXT; a = i; b = i + 1 }
                '&' -> kind = CAPTURE
                '`' -> kind = BEFORE
                '\'' -> kind = AFTER
                in '0'..'9' -> {
                    a = d - '0'
                    if (next < n && text[next] in '0'..'9') {
                        val two = a * 10 + (text[next] - '0')
                        if (two in 1..captures) {
                            a = two
                            next++
                        }
                    }
                    if (a in 1..captures) kind = CAPTURE
                }
                '<' -> if (names != null) {
                    val close = text.indexOf('>', next)
                    if (close >= 0) {
                        val name = text.substring(next, close)
                        // the groups of this name (at most one takes part in a match), or none: an empty string
                        for (g in 1..captures) if (names[g] == name) {
                            if (kind == 0) take(from, i)
                            kind = CAPTURE
                            add(CAPTURE, g, 0)
                        }
                        if (kind == 0) take(from, i)
                        kind = 0
                        next = close + 1
                        from = next
                    }
                }
            }
            if (kind != 0) {
                take(from, i)
                add(kind, a, b)
                from = next
            }
            // (a dollar that stands for nothing is text, and so is what follows it)
            i = if (from == next) next else i + 1
        }
        take(from, n)
    }

    private fun take(from: Int, to: Int) {
        if (from < to) add(TEXT, from, to)
    }

    private fun add(kind: Int, a: Int, b: Int) {
        if (used == ops.size) ops = ops.copyOf(used * 2)
        ops[used++] = kind
        ops[used++] = a
        ops[used++] = b
    }

    /** Appends the replacement of the match of [s] with the positions [caps] (start and end of each capture, or -1). */
    fun append(out: CharBuffer, s: String, caps: IntArray) {
        var i = 0
        while (i < used) {
            val a = ops[i + 1]
            when (ops[i]) {
                TEXT -> out.append(text, a, ops[i + 2])
                CAPTURE -> if (caps[2 * a] >= 0 && caps[2 * a + 1] >= 0) out.append(s, caps[2 * a], caps[2 * a + 1])
                BEFORE -> out.append(s, 0, caps[0])
                else -> out.append(s, caps[1], s.length)
            }
            i += 3
        }
    }

    private companion object {
        const val TEXT = 1
        const val CAPTURE = 2
        const val BEFORE = 3
        const val AFTER = 4
    }
}

/**
 * A string being put together of pieces of others. (Not a StringBuilder: what it appends from a string's middle it
 * copies a character at a time, on Android and before JDK 21.) Checks the length limit before each piece.
 */
internal class CharBuffer(private val agent: Agent, expected: Int) {
    private var chars = CharArray(minOf(expected, 1 shl 20) + 16)
    private var length = 0

    fun append(s: String, from: Int, to: Int) {
        val n = to - from
        if (n <= 0) return
        val total = length.toLong() + n
        if (total > agent.config.maxStringLength) agent.checkStringLength(total)
        if (total > chars.size) {
            val size = maxOf(total, minOf(chars.size * 2L, Int.MAX_VALUE - 8L))
            agent.reserveAllocation(size * 2)
            chars = chars.copyOf(size.toInt())
        }
        (s as java.lang.String).getChars(from, to, chars, length)
        length = total.toInt()
    }

    override fun toString(): String = String(chars, 0, length)
}
