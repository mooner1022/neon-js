package dev.mooner.neonjs.runtime

/*
 * Value representation (invariant, used by both interpreter and compiled code):
 *   undefined -> [Undefined]
 *   null      -> [Null]
 *   boolean   -> java.lang.Boolean
 *   number    -> java.lang.Double (never Int/Long/Float; host values are converted at the boundary)
 *   string    -> java.lang.String or [Rope] (both CharSequence); never other CharSequence types
 *   symbol    -> [JSSymbol]
 *   bigint    -> java.math.BigInteger
 *   object    -> [JSObject]
 * Internal sentinels ([Uninitialized], [Hole], [NotFound]) never escape to user code.
 */

object Undefined {
    override fun toString() = "undefined"
}

object Null {
    override fun toString() = "null"
}

/** TDZ marker stored in uninitialized lexical bindings. */
object Uninitialized {
    override fun toString() = "<uninitialized>"
}

/** Array hole marker used in dense element storage. */
object Hole {
    override fun toString() = "<hole>"
}

/** Lookup miss marker. */
object NotFound {
    override fun toString() = "<not found>"
}

/** A property key that is only itself (a symbol, a private name), with its hash (the runtime's costs a native call on ART). */
abstract class IdentityKey {
    @JvmField val hash: Int = System.identityHashCode(this)
}

class JSSymbol(val description: String?, val registryKey: String? = null) : IdentityKey() {
    override fun toString(): String = "Symbol(${description ?: ""})"

    /** "[description]" name used for function names keyed by symbols. */
    fun functionName(): String = if (description == null) "" else "[$description]"

    companion object {
        @JvmField val asyncIterator = JSSymbol("Symbol.asyncIterator")
        @JvmField val hasInstance = JSSymbol("Symbol.hasInstance")
        @JvmField val isConcatSpreadable = JSSymbol("Symbol.isConcatSpreadable")
        @JvmField val iterator = JSSymbol("Symbol.iterator")
        @JvmField val match = JSSymbol("Symbol.match")
        @JvmField val matchAll = JSSymbol("Symbol.matchAll")
        @JvmField val replace = JSSymbol("Symbol.replace")
        @JvmField val search = JSSymbol("Symbol.search")
        @JvmField val species = JSSymbol("Symbol.species")
        @JvmField val split = JSSymbol("Symbol.split")
        @JvmField val toPrimitive = JSSymbol("Symbol.toPrimitive")
        @JvmField val toStringTag = JSSymbol("Symbol.toStringTag")
        @JvmField val unscopables = JSSymbol("Symbol.unscopables")
        @JvmField val dispose = JSSymbol("Symbol.dispose")
        @JvmField val asyncDispose = JSSymbol("Symbol.asyncDispose")
        /** Decorator metadata (Stage 3). */
        @JvmField val metadata = JSSymbol("Symbol.metadata")

        val wellKnown = listOf(
            "asyncIterator" to asyncIterator, "hasInstance" to hasInstance, "isConcatSpreadable" to isConcatSpreadable,
            "iterator" to iterator, "match" to match, "matchAll" to matchAll, "replace" to replace, "search" to search,
            "species" to species, "split" to split, "toPrimitive" to toPrimitive, "toStringTag" to toStringTag,
            "unscopables" to unscopables, "dispose" to dispose, "asyncDispose" to asyncDispose, "metadata" to metadata,
        )
    }
}

/**
 * Rope string produced by concatenation; flattened lazily. Implements CharSequence so it can be used as a JS string
 * value. Use [toString] to obtain the flat String.
 *
 * A string that many short ones were appended to in a row (`s += x` in a loop) goes on in one [Growing] buffer its
 * versions share: each is the start of it, as long as it is, and the longest appends in place. A chain of ropes took
 * four times as long on ART, most of it the collector's, which has to follow it.
 */
class Rope private constructor(left: CharSequence, right: CharSequence?, length: Int, depth: Int) : CharSequence {
    constructor(left: CharSequence, right: CharSequence) : this(left, right, left.length + right.length, maxOf(depthOf(left), depthOf(right)) + 1)

    /** The parts, or a [Growing] whose start this is, and no other; null once [flat]. */
    private var left: CharSequence? = left
    private var right: CharSequence? = right
    private var flat: String? = null

    override var length: Int = length
        private set
    @JvmField internal var depth: Int = depth

    /**
     * The activation of compiled code that made this and may append to it in place, by an object of its own: only its loop
     * has it (jit.opt.Appends). Null once anything else may: from then on this is as immutable as any string.
     */
    private var owner: Any? = null

    fun close() {
        owner = null
    }

    /** Appends [b] to this very string if [by] owns it, and it has or gets a buffer that takes it; false: nothing done. */
    fun append(b: String, by: Any): Boolean {
        if (owner !== by || b.length > SHORT) return false
        val n = length + b.length
        var g = left
        if (g !is Growing) {
            g = grown(n) ?: return false
            left = g
            right = null
            depth = 1
        } else if (g.chars.length != length || n > g.most) return false
        if (b.length == 1) g.chars.append(b[0]) else g.chars.append(b)
        length = n
        return true
    }

    /** A buffer this is all of, for [n] chars and more; null where that is too long a string for one, or this [flat]. */
    private fun grown(n: Int): Growing? {
        val most = minOf(MOST_GROWN, Agent.current.get()?.config?.maxStringLength ?: MOST_GROWN)
        if (n > most || flat != null) return null
        val chars = StringBuilder(n * 2)
        appendTo(chars)
        return Growing(chars, Thread.currentThread(), most)
    }

    /**
     * What strings are appended to: [chars], of which each version is a start; only [thread], which made it, appends (a
     * value may be handed to another), and nothing is written that a version holds. [most]: the length it may have.
     */
    private class Growing(@JvmField val chars: StringBuilder, @JvmField val thread: Thread, @JvmField val most: Int) : CharSequence {
        override val length: Int get() = chars.length
        override fun get(index: Int): Char = chars[index]
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = chars.substring(startIndex, endIndex)
    }

    override fun get(index: Int): Char = toString()[index]
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = toString().substring(startIndex, endIndex)

    override fun toString(): String {
        val f = flat
        if (f != null) return f
        val l = left
        val s = if (l is Growing) l.chars.substring(0, length) else StringBuilder(length).also { appendTo(it) }.toString()
        flat = s
        left = null
        right = null
        return s
    }

    private fun appendTo(sb: StringBuilder) {
        // iterative traversal to avoid deep recursion on left-leaning ropes
        val stack = ArrayDeque<CharSequence>()
        stack.addLast(this)
        while (stack.isNotEmpty()) {
            val cs = stack.removeLast()
            if (cs is Rope) {
                val f = cs.flat
                val l = cs.left
                if (f != null) sb.append(f)
                else if (l is Growing) sb.append(l.chars, 0, cs.length)
                else {
                    stack.addLast(cs.right!!)
                    stack.addLast(l!!)
                }
            } else sb.append(cs)
        }
    }

    /** This and [b], short, in a buffer: the one this is all of, or, after [GROWS] appended one by one, a new one; null: neither. */
    private fun appended(b: String): Rope? {
        val at = left
        if (at is Growing) {
            val n = length + b.length
            if (at.chars.length != length || n > at.most || at.thread !== Thread.currentThread()) return null
            if (b.length == 1) at.chars.append(b[0]) else at.chars.append(b)
            return Rope(at, null, n, 1)
        }
        if (depth < GROWS || flat != null || right.let { it !is String || it.length > SHORT }) return null
        val n = length + b.length
        val g = grown(n) ?: return null
        g.chars.append(b)
        return Rope(g, null, n, 1)
    }

    override fun equals(other: Any?): Boolean = other is CharSequence && toString() == other.toString()
    override fun hashCode(): Int = toString().hashCode()

    companion object {
        private fun depthOf(cs: CharSequence) = if (cs is Rope) cs.depth else 0

        /** Maximum string length (matches common engine limits, keeps memory bounded). */
        const val MAX_LENGTH = (1 shl 30) - 25

        /** A string of this many ropes one on the other goes on in a buffer, with strings up to [SHORT] long, up to [MOST_GROWN] chars. */
        private const val GROWS = 8
        private const val SHORT = 256
        private const val MOST_GROWN = 1 shl 20

        /** [r], or its text where it is short enough to be appended to a buffer. */
        fun text(r: Rope): CharSequence = if (r.length <= SHORT) r.toString() else r

        /** [a] and [b] as one string, [owner]'s where a new one is made that can be appended to. */
        fun owned(a: CharSequence, b: CharSequence, owner: Any): CharSequence {
            if (a is Rope) a.owner = null
            val r = concat(a, b)
            if (r is Rope && r !== a && r !== b) r.owner = owner
            return r
        }

        @JvmStatic
        fun concat(a: CharSequence, b: CharSequence): CharSequence {
            if (a is Rope && b is String && b.length <= SHORT) {
                if (b.isEmpty()) return a
                a.appended(b)?.let { return it }
            }
            if (a.isEmpty()) return b
            if (b.isEmpty()) return a
            val len = a.length.toLong() + b.length
            if (len > MAX_LENGTH) throw JSException.rangeErrorNoRealm("Invalid string length")
            if (len > 65536) Agent.current.get()?.checkStringLength(len)
            if (len < 32 || (a is Rope && a.depth > 2000) || (b is Rope && b.depth > 2000)) {
                // (String.concat: one string made, where `+` went through a StringBuilder)
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                return (a.toString() as java.lang.String).concat(b.toString())
            }
            return Rope(a, b)
        }
    }
}

/** Getter/setter pair stored in a property slot. Fields hold a callable JSObject or Undefined. */
class Accessor(@JvmField var getter: Any?, @JvmField var setter: Any?)

/** Helpers for argument access in builtins. */
@Suppress("NOTHING_TO_INLINE")
inline fun Array<Any?>.arg(i: Int): Any? = if (i < size) this[i] else Undefined

@JvmField
val EMPTY_ARGS = arrayOfNulls<Any?>(0)
