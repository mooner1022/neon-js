package dev.mooner.neonjs.regexp

/**
 * Bytecode of the backtracking regular expression matcher (design after QuickJS libregexp).
 *
 * Instructions are stored in an IntArray: the opcode followed by its operands. Jump offsets are always the last
 * operand of an instruction and are relative to the end of that instruction.
 */
internal object Op {
    const val CHAR = 1                        // c: match one character
    const val CHAR_I = 2                      // c: match one character, case-insensitive (c is canonical)
    const val DOT = 3                         // any character except line terminators
    const val ANY = 4                         // any character
    const val SPACE = 5                       // \s
    const val NOT_SPACE = 6                   // \S
    const val LINE_START = 7
    const val LINE_START_M = 8
    const val LINE_END = 9
    const val LINE_END_M = 10
    const val GOTO = 11                       // off
    const val SPLIT_GOTO_FIRST = 12           // off: try the jump target first
    const val SPLIT_NEXT_FIRST = 13           // off: try the next instruction first
    const val MATCH = 14
    const val LOOKAHEAD_MATCH = 15
    const val NEGATIVE_LOOKAHEAD_MATCH = 16
    const val SAVE_START = 17                 // capture index
    const val SAVE_END = 18                   // capture index
    const val SAVE_RESET = 19                 // first, last capture index: reset to undefined
    const val LOOP = 20                       // reg, off: decrement counter and jump if not zero
    const val LOOP_SPLIT_GOTO_FIRST = 21      // reg, limit, off
    const val LOOP_SPLIT_NEXT_FIRST = 22      // reg, limit, off
    const val LOOP_CHECK_ADV_SPLIT_GOTO_FIRST = 23 // reg, limit, off (reg + 1 holds the iteration start position)
    const val LOOP_CHECK_ADV_SPLIT_NEXT_FIRST = 24 // reg, limit, off
    const val SET_I32 = 25                    // reg, value
    const val WORD_BOUNDARY = 26
    const val WORD_BOUNDARY_I = 27
    const val NOT_WORD_BOUNDARY = 28
    const val NOT_WORD_BOUNDARY_I = 29
    const val BACK_REFERENCE = 30             // n, capture indices...
    const val BACK_REFERENCE_I = 31
    const val BACKWARD_BACK_REFERENCE = 32
    const val BACKWARD_BACK_REFERENCE_I = 33
    const val RANGE = 34                      // n, ASCII bitmap (4 ints), (lo, hi inclusive) * n
    const val RANGE_I = 35
    const val LOOKAHEAD = 36                  // off (to the instruction after the matching LOOKAHEAD_MATCH)
    const val NEGATIVE_LOOKAHEAD = 37         // off
    const val SET_CHAR_POS = 38               // reg
    const val CHECK_ADVANCE = 39              // reg
    const val PREV = 40                       // move to the previous character
    const val STRING_SET = 41                 // index into RegExpProgram.stringGroups

    /** Size in ints of the instruction at [pc]. */
    fun size(code: IntArray, pc: Int): Int = when (code[pc]) {
        CHAR, CHAR_I, GOTO, SPLIT_GOTO_FIRST, SPLIT_NEXT_FIRST, SAVE_START, SAVE_END, LOOKAHEAD, NEGATIVE_LOOKAHEAD,
        SET_CHAR_POS, CHECK_ADVANCE, STRING_SET -> 2
        SAVE_RESET, LOOP, SET_I32 -> 3
        LOOP_SPLIT_GOTO_FIRST, LOOP_SPLIT_NEXT_FIRST, LOOP_CHECK_ADV_SPLIT_GOTO_FIRST, LOOP_CHECK_ADV_SPLIT_NEXT_FIRST -> 4
        BACK_REFERENCE, BACK_REFERENCE_I, BACKWARD_BACK_REFERENCE, BACKWARD_BACK_REFERENCE_I -> 2 + code[pc + 1]
        RANGE, RANGE_I -> 6 + 2 * code[pc + 1]
        else -> 1
    }
}

/**
 * Alternatives of a class string set (`v` flag) that have the same length in code points: matches one of [strings]
 * (UTF-16 encoded, canonicalized when [ignoreCase]) at the current position, forward or [backward].
 */
internal class StringGroup(
    @JvmField val length: Int,
    @JvmField val strings: Set<String>,
    @JvmField val ignoreCase: Boolean,
    @JvmField val backward: Boolean,
)

/** A compiled regular expression. Immutable and safe to share between threads and realms. */
class RegExpProgram internal constructor(
    @JvmField internal val code: IntArray,
    /** Number of capture groups including the implicit group 0. */
    @JvmField val captureCount: Int,
    @JvmField internal val registerCount: Int,
    /** Group name of each capture index (index 0 is always null), or null if the pattern has no named groups. */
    @JvmField val groupNames: Array<String?>?,
    @JvmField val flags: Int,
    @JvmField internal val stringGroups: Array<StringGroup>,
) {
    val isUnicode: Boolean get() = flags and (FLAG_UNICODE or FLAG_UNICODE_SETS) != 0

    /** How a non-sticky search can skip start positions: one of the START_ constants. */
    @JvmField internal val startKind: Int
    /** START_CHAR(_I): the character; START_RANGE(_I): the pc of the RANGE instruction. */
    @JvmField internal val startArg: Int
    /**
     * START_SET: the characters below 128 a match can start with, a bit each ([startLow]: 0-63), and whether one can
     * start with any other ([startOther]; not told apart).
     */
    @JvmField internal var startLow = 0L
    @JvmField internal var startHigh = 0L
    @JvmField internal var startOther = false
    /**
     * Whether what the pattern matches is one character, of those START_SET's fields have (`[A-Za-z_]`, `\\d`), without
     * captures or anything around it: [findOne] finds it.
     */
    @JvmField internal val single: Boolean

    init {
        // find the first instruction that consumes input or asserts, skipping capture/register bookkeeping
        var pc = 0
        while (code[pc] == Op.SAVE_START || code[pc] == Op.SAVE_END || code[pc] == Op.SET_I32 || code[pc] == Op.SET_CHAR_POS) {
            pc += Op.size(code, pc)
        }
        var kind = START_ANY
        var arg = 0
        when (code[pc]) {
            Op.LINE_START -> kind = START_ANCHOR
            Op.CHAR -> {
                val c = code[pc + 1]
                // a lone surrogate could be found inside a surrogate pair in unicode mode
                if (c >= 0 && (!isUnicode || c !in 0xD800..0xDFFF)) {
                    kind = START_CHAR
                    arg = c
                }
            }
            Op.CHAR_I -> {
                kind = START_CHAR_I
                arg = code[pc + 1]
            }
            Op.RANGE, Op.RANGE_I -> {
                kind = if (code[pc] == Op.RANGE) START_RANGE else START_RANGE_I
                arg = pc
            }
        }
        val set = if (kind == START_ANY) firstSet(pc) else null
        // (a set of everything skips nothing)
        if (set != null && (set.low != -1L || set.high != -1L || !set.other)) {
            kind = START_SET
            startLow = set.low
            startHigh = set.high
            startOther = set.other
        }
        startKind = kind
        startArg = arg
        single = captureCount == 1 && isSingle()
        if (single) FirstSet().also { addFirstOf(it, singleAt()) }.let {
            startLow = it.low
            startHigh = it.high
            startOther = it.other
        }
    }

    /** Where the instruction is that matches the first character, past the start of the whole match. */
    private fun singleAt(): Int = if (code[0] == Op.SAVE_START) Op.size(code, 0) else 0

    private fun isSingle(): Boolean {
        val at = singleAt()
        when (code[at]) {
            Op.CHAR, Op.CHAR_I, Op.DOT, Op.ANY, Op.SPACE, Op.NOT_SPACE, Op.RANGE, Op.RANGE_I -> {}
            else -> return false
        }
        var pc = at + Op.size(code, at)
        if (code[pc] == Op.SAVE_END) pc += Op.size(code, pc)
        return code[pc] == Op.MATCH
    }

    /** Of a [single] program: where the first match in [s] is, -1 for none, or -2 where it is to be matched as any program. */
    internal fun findOne(s: String): Int {
        for ((i, ch) in s.withIndex()) {
            val c = ch.code
            if (c < 128) {
                if ((if (c < 64) startLow else startHigh) ushr c and 1L != 0L) return i
            } else if (startOther) return -2
        }
        return -1
    }

    /**
     * The characters some match can start with: those below 128 a bit each ([low]: 0-63), and whether it can be any
     * other ([other]; not told apart).
     */
    internal class FirstSet(@JvmField var low: Long = 0, @JvmField var high: Long = 0, @JvmField var other: Boolean = false)

    /** What a match of the program from [pc] on starts with; null where it may consume nothing, or it cannot be told. */
    internal fun firstSet(pc: Int): FirstSet? {
        val r = FirstSet()
        return if (addFirst(r, pc, HashSet(), intArrayOf(MAX_START_STEPS))) r else null
    }

    /**
     * Adds to [r] the characters the first consuming instruction of any path from [from] can match, taking assertions
     * as passed (they only rule matches out). False where a path consumes nothing, or one cannot be told.
     */
    private fun addFirst(r: FirstSet, from: Int, seen: HashSet<Int>, steps: IntArray): Boolean {
        var pc = from
        while (true) {
            if (!seen.add(pc)) return true
            if (--steps[0] < 0) return false
            val next = pc + Op.size(code, pc)
            when (code[pc]) {
                Op.CHAR, Op.CHAR_I, Op.DOT, Op.ANY, Op.SPACE, Op.NOT_SPACE, Op.RANGE, Op.RANGE_I -> {
                    addFirstOf(r, pc)
                    return true
                }
                Op.SAVE_START, Op.SAVE_END, Op.SAVE_RESET, Op.SET_I32, Op.SET_CHAR_POS, Op.CHECK_ADVANCE, Op.LINE_START, Op.LINE_START_M,
                Op.LINE_END, Op.LINE_END_M, Op.WORD_BOUNDARY, Op.WORD_BOUNDARY_I, Op.NOT_WORD_BOUNDARY, Op.NOT_WORD_BOUNDARY_I -> pc = next
                Op.GOTO, Op.LOOKAHEAD, Op.NEGATIVE_LOOKAHEAD -> pc = next + code[next - 1]
                Op.SPLIT_GOTO_FIRST, Op.SPLIT_NEXT_FIRST, Op.LOOP, Op.LOOP_SPLIT_GOTO_FIRST, Op.LOOP_SPLIT_NEXT_FIRST,
                Op.LOOP_CHECK_ADV_SPLIT_GOTO_FIRST, Op.LOOP_CHECK_ADV_SPLIT_NEXT_FIRST -> {
                    if (!addFirst(r, next + code[next - 1], seen, steps)) return false
                    pc = next
                }
                else -> return false
            }
        }
    }

    /** Adds the characters the one-character instruction at [pc] matches to [r]. */
    internal fun addFirstOf(r: FirstSet, pc: Int) {
        val ic = code[pc] == Op.CHAR_I || code[pc] == Op.RANGE_I
        val set = RegExpJit.charSet(code, pc)!!
        for (c in 0 until 128) {
            val x = if (!ic) c else if (isUnicode) (if (c in 'A'.code..'Z'.code) c + 32 else c) else (if (c in 'a'.code..'z'.code) c - 32 else c)
            if (!dev.mooner.neonjs.unicode.CharRanges.contains(set, x)) continue
            if (c < 64) r.low = r.low or (1L shl c) else r.high = r.high or (1L shl (c - 64))
        }
        if (ic || set.isNotEmpty() && set[set.size - 1] > 128) r.other = true
    }

    /** How much the program was matched, interpreted (attempts; not exact: shared by threads). [RegExpJit] compiles hot ones. */
    @JvmField internal var heat = 0
    /** The program's generated code, once made; [jitAsked]: asked for (it may have failed: there is none then). */
    @JvmField @Volatile internal var compiled: RegExpCode? = null
    @JvmField internal val jitAsked = java.util.concurrent.atomic.AtomicBoolean()

    /** Tells programs apart cheaply (Agent.matchers). */
    @JvmField internal val id = ids.getAndIncrement()

    /**
     * Creates a matcher for [input]; [interrupt] is called periodically during long matches. [compiled]: the program's
     * generated code to match with ([RegExpJit.codeFor]).
     */
    fun matcher(input: String, interrupt: Runnable? = null, compiled: RegExpCode? = null): RegExpMatcher = RegExpMatcher(this, input, interrupt, compiled)

    companion object {
        private val ids = java.util.concurrent.atomic.AtomicInteger()

        internal const val START_ANY = 0
        internal const val START_ANCHOR = 1
        internal const val START_CHAR = 2
        internal const val START_CHAR_I = 3
        internal const val START_RANGE = 4
        internal const val START_RANGE_I = 5
        internal const val START_SET = 6
        /** Instructions looked at for the start set. */
        private const val MAX_START_STEPS = 200

        const val FLAG_GLOBAL = 1
        const val FLAG_IGNORECASE = 2
        const val FLAG_MULTILINE = 4
        const val FLAG_DOTALL = 8
        const val FLAG_UNICODE = 16
        const val FLAG_STICKY = 32
        const val FLAG_INDICES = 64
        const val FLAG_UNICODE_SETS = 128

        /** Parses a flags string; returns -1 if it contains an unknown or repeated flag or both `u` and `v`. */
        @JvmStatic
        fun parseFlags(flags: String): Int {
            var mask = 0
            for (c in flags) {
                val f = when (c) {
                    'd' -> FLAG_INDICES
                    'g' -> FLAG_GLOBAL
                    'i' -> FLAG_IGNORECASE
                    'm' -> FLAG_MULTILINE
                    's' -> FLAG_DOTALL
                    'u' -> FLAG_UNICODE
                    'v' -> FLAG_UNICODE_SETS
                    'y' -> FLAG_STICKY
                    else -> return -1
                }
                if (mask and f != 0) return -1
                mask = mask or f
            }
            if (mask and FLAG_UNICODE != 0 && mask and FLAG_UNICODE_SETS != 0) return -1
            return mask
        }
    }
}
