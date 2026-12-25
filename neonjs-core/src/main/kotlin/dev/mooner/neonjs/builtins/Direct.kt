package dev.mooner.neonjs.builtins

import dev.mooner.neonjs.runtime.Agent
import dev.mooner.neonjs.runtime.ArrayRoom
import dev.mooner.neonjs.runtime.AsciiOrder
import dev.mooner.neonjs.runtime.EnumCache
import dev.mooner.neonjs.runtime.JSArray
import dev.mooner.neonjs.runtime.JSBigInt
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.NativeFunction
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
     * number, `*` any value, `B` one expected to be a BigInt (the method leaves for others), `J` any object, a letter of [CLASSES] an object of that class, `-` not looked at (`this` of a function that
     * has none), `F` in its place the function called itself, for its realm. [result]: `S` a string (null: leave), `O` any value (null: leave), `D` a number ([LEAVE], where
     * [leaves]), `I` an int (negative: leave, where [leaves]), `Z` a boolean (of one that [leaves] an int: negative),
     * `U` undefined (false: leave). [writes]: it changes what no other instruction reads in place; [array]: its array;
     * [heap]: any object.
     */
    class Entry(@JvmField val index: Int, @JvmField val id: Int, @JvmField val method: String, @JvmField val params: String, @JvmField val result: Char, @JvmField val leaves: Boolean,
        @JvmField val writes: Boolean, @JvmField val array: Boolean, @JvmField val heap: Boolean,
        /** Whether the function called is passed last, for its realm or what it keeps. */
        @JvmField val function: Boolean) {
        @JvmField val descriptor: String = buildString {
            append('(')
            for (c in params) when (c) {
                'S' -> append("Ljava/lang/String;")
                'N' -> append('D')
                '*', 'B' -> append("Ljava/lang/Object;")
                '-' -> {}
                else -> append('L').append(className(c)).append(';')
            }
            if (function) append('L').append(className('F')).append(';')
            append(')').append(when (result) { 'S' -> "Ljava/lang/String;"; 'O' -> "Ljava/lang/Object;"; 'U' -> "Z"; 'Z' -> if (leaves) "I" else "Z"; else -> result.toString() })
        }
        override fun toString() = "$method($params)$result"
    }

    /** The classes of objects a method takes, by the letter in [Entry.params]. */
    private const val CLASSES = "MWAVTFJYR"
    private val CLASS_NAMES = arrayOf("dev/mooner/neonjs/builtins/JSMapObject", "dev/mooner/neonjs/builtins/JSWeakCollection", "dev/mooner/neonjs/runtime/JSArray",
        "dev/mooner/neonjs/builtins/JSDataView", "dev/mooner/neonjs/builtins/JSDate", "dev/mooner/neonjs/runtime/NativeFunction", "dev/mooner/neonjs/runtime/JSObject",
        "dev/mooner/neonjs/builtins/JSTypedArray", "dev/mooner/neonjs/builtins/JSRegExp")
    fun isClass(c: Char): Boolean = c in CLASSES
    fun className(c: Char): String = CLASS_NAMES[CLASSES.indexOf(c)]

    /** The bits of [LEAVE], a NaN no arithmetic gives. */
    const val LEAVE_BITS = 0x7FF8DEAD00000001L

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
    const val MAP_GET = 111
    const val MAP_HAS = 112
    const val MAP_SET = 113
    const val SET_HAS = 114
    const val SET_ADD = 115
    const val WEAK_GET = 116
    const val WEAK_HAS = 117
    const val WEAK_SET = 118
    const val WEAK_ADD = 119
    const val ARRAY_POP = 120
    const val ARRAY_SHIFT = 121
    const val GET_TIME = 122
    /** DataView.prototype.get and set of the types of [VIEW_TYPES], in their order. */
    const val VIEW_GET = 123
    const val VIEW_SET = 131
    /** Date.prototype.get and getUTC of the fields of [DATE_FIELDS], in their order. */
    const val DATE_GET = 139
    const val DATE_GET_UTC = 147
    const val ARRAY_PUSH = 155
    /** Constructors: what `new` of them makes ([constructs]). */
    const val NEW_ARRAY = 156
    const val NEW_MAP = 157
    const val NEW_SET = 158
    const val NEW_DATE = 159
    /** Object's functions of one object. */
    const val KEYS = 160
    const val VALUES = 161
    const val ENTRIES = 162
    const val FREEZE = 163
    const val SUBARRAY = 164
    /** RegExp.prototype.test. */
    const val TEST = 165
    /** String.prototype.localeCompare of the Intl module (its own: [LOCALE_COMPARE]). */
    const val INTL_COMPARE = 166
    const val ARRAY_INCLUDES = 167
    const val ARRAY_INDEX_OF = 168
    const val ARRAY_LAST_INDEX_OF = 169
    const val ARRAY_AT = 170
    const val ARRAY_SLICE = 171
    const val ARRAY_JOIN = 172
    const val ARRAY_FROM = 173
    /** Object.prototype.hasOwnProperty and propertyIsEnumerable, Object.hasOwn. */
    const val HAS_OWN_PROPERTY = 174
    const val IS_ENUMERABLE = 175
    const val HAS_OWN = 176
    const val CREATE = 177
    const val PROTOTYPE_OF = 178
    /** Object.prototype.toString. */
    const val OBJECT_STRING = 179
    const val MAP_DELETE = 180
    const val SET_DELETE = 181
    /** The getters of Map.prototype and Set.prototype ([gets]). */
    const val MAP_SIZE = 182
    const val SET_SIZE = 183
    const val STRING_CONCAT = 184
    const val ARRAY_FILL = 185
    const val ENCODE_COMPONENT = 186
    const val ENCODE_URI = 187
    const val DECODE_COMPONENT = 188
    const val DECODE_URI = 189
    const val BIG_INT = 190
    const val AS_INT_N = 191
    const val AS_UINT_N = 192
    const val ARRAY_CONCAT = 193
    /** RegExp.prototype.exec, and String.prototype.match with a regexp. */
    const val EXEC = 194
    const val MATCH = 195
    /** String.prototype.split with a string. */
    const val SPLIT = 196
    const val REFLECT_GET = 197
    const val TYPED_SLICE = 198
    /** The getter of Symbol.prototype (PropCache.getFrom's, not called by compiled code). */
    const val DESCRIPTION = 199
    /** `test` of a regexp literal that nothing else sees (IrBuilder.literalTests): no builtin has this id. */
    const val TEST_LITERAL = 200
    private const val LAST = 200

    /**
     * Whether [id] is a builtin's as a constructor, not as a function called (Number and String, whose ids are of calls).
     * A call of Array makes what `new` of it does.
     */
    fun constructs(id: Int): Boolean = id in NEW_ARRAY..NEW_DATE
    fun calls(id: Int): Boolean = id <= NEW_ARRAY || id > NEW_DATE
    /** Whether [id] is a getter: called where the property is read. */
    fun gets(id: Int): Boolean = id == MAP_SIZE || id == SET_SIZE

    @JvmField val VIEW_TYPES = arrayOf("Int8", "Uint8", "Int16", "Uint16", "Int32", "Uint32", "Float32", "Float64")
    @JvmField val DATE_FIELDS = arrayOf("Date", "Day", "FullYear", "Hours", "Milliseconds", "Minutes", "Month", "Seconds")

    /** Every entry, by [Entry.index] (JsIr.DIRECT's a). */
    @JvmField val entries: Array<Entry>
    private val byId = arrayOfNulls<Array<Entry>>(LAST - FIRST + 1)

    init {
        val all = ArrayList<Entry>()
        fun def(id: Int, method: String, vararg forms: String) {
            byId[id - FIRST] = Array(forms.size) {
                val f = forms[it]
                val colon = f.indexOf(':')
                Entry(all.size, id, method, f.substring(0, colon), f[colon + 1], '?' in f, '=' in f, '!' in f, '#' in f, '@' in f).also { e -> all.add(e) }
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
        def(NUMBER, "number", "-S:D", "-N:D", "-B:D?")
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
        def(MAP_GET, "mapGet", "MN:O?", "MS:O?")
        def(MAP_HAS, "mapHas", "MN:Z?", "MS:Z?")
        def(MAP_SET, "mapSet", "MN*:O?=", "MS*:O?=")
        def(SET_HAS, "setHas", "MN:Z?", "MS:Z?")
        def(SET_ADD, "setAdd", "MN:O?=", "MS:O?=")
        def(WEAK_GET, "weakGet", "W*:O?")
        def(WEAK_HAS, "weakHas", "W*:Z?")
        def(WEAK_SET, "weakSet", "W**:O?=")
        def(WEAK_ADD, "weakAdd", "W*:O?=")
        def(ARRAY_PUSH, "arrayPush", "A*:D?!")
        def(ARRAY_POP, "arrayPop", "A:O?!")
        def(ARRAY_SHIFT, "arrayShift", "A:O?!")
        def(GET_TIME, "getTime", "T:D")
        def(NEW_ARRAY, "newArray", "F:O", "FN:O?")
        def(NEW_MAP, "newMap", "F:O")
        def(NEW_SET, "newSet", "F:O")
        def(NEW_DATE, "newDate", "F:O", "FN:O")
        def(KEYS, "keys", "FJ:O?")
        def(VALUES, "values", "FJ:O?")
        def(ENTRIES, "entries", "FJ:O?")
        def(FREEZE, "freeze", "-J:O?#")
        def(SUBARRAY, "subarray", "YN:O?#@", "YNN:O?#@")
        def(TEST, "test", "RS:Z?#@")
        def(TEST_LITERAL, "testLiteral", "**S:Z?#@")
        def(INTL_COMPARE, "intlCompare", "SS:D@")
        def(ARRAY_FILL, "arrayFill", "AN:U?!")
        def(ARRAY_INCLUDES, "arrayIncludes", "A*:Z?", "A*N:Z?")
        def(ARRAY_INDEX_OF, "arrayIndexOf", "A*:D?", "A*N:D?")
        def(ARRAY_LAST_INDEX_OF, "arrayLastIndexOf", "A*:D?")
        def(ARRAY_AT, "arrayAt", "AN:O?")
        def(ARRAY_SLICE, "arraySlice", "A:O?@", "AN:O?@", "ANN:O?@")
        def(ARRAY_JOIN, "arrayJoin", "A:S?", "AS:S?")
        def(ARRAY_FROM, "arrayFrom", "*A:O?@")
        def(HAS_OWN_PROPERTY, "hasOwn", "J*:Z?")
        def(IS_ENUMERABLE, "isEnumerable", "J*:Z?")
        def(HAS_OWN, "hasOwn", "-J*:Z?")
        def(CREATE, "create", "F*:O?")
        def(PROTOTYPE_OF, "prototypeOf", "-J:O?")
        def(OBJECT_STRING, "objectString", "*:S?@")
        def(ARRAY_CONCAT, "arrayConcat", "A*:O?@")
        def(EXEC, "exec", "RS:O?#@")
        def(MATCH, "match", "SR:O?#@")
        def(SPLIT, "split", "SS:O?@")
        def(REFLECT_GET, "reflectGet", "-J*:O?")
        def(TYPED_SLICE, "typedSlice", "YN:O?@", "YNN:O?@")
        def(MAP_DELETE, "mapDelete", "M*:Z?=")
        def(SET_DELETE, "setDelete", "M*:Z?=")
        def(MAP_SIZE, "mapSize", "M:I?")
        def(SET_SIZE, "setSize", "M:I?")
        def(STRING_CONCAT, "concat", "SS:S?")
        def(ENCODE_COMPONENT, "encodeComponent", "-S:S?")
        def(ENCODE_URI, "encodeURI", "-S:S?")
        def(DECODE_COMPONENT, "decodeComponent", "-S:S?")
        def(DECODE_URI, "decodeURI", "-S:S?")
        for ((k, t) in VIEW_TYPES.withIndex()) {
            def(VIEW_GET + k, "get$t", "VN:D?", "VN*:D?")
            def(VIEW_SET + k, "set$t", "VNN:U?=", "VNN*:U?=")
        }
        for ((k, f) in DATE_FIELDS.withIndex()) {
            def(DATE_GET + k, "get$f", "T:D")
            def(DATE_GET_UTC + k, "getUTC$f", "T:D")
        }
        def(BIG_INT, "bigInt", "-N:O?", "-*:O?")
        def(AS_INT_N, "asIntN", "-N*:O?")
        def(AS_UINT_N, "asUintN", "-N*:O?")
        entries = all.toTypedArray()
    }

    /**
     * The entry for a call of builtin [id] with [argc] arguments, `this` and they known to be of [kinds] (`S`, `N`, `B`, or
     * 0 where nothing is known: then any fits); null: there is none.
     */
    /** The entry of [TEST_LITERAL]. */
    val testLiteral: Entry get() = byId[TEST_LITERAL - FIRST]!![0]

    fun entry(id: Int, argc: Int, kinds: CharArray): Entry? {
        for (e in byId.getOrNull(id - FIRST) ?: return null) {
            if (e.params.length != argc + 1) continue
            if (e.params.indices.all { e.params[it] == '-' || e.params[it] == 'F' || e.params[it] == '*' || kinds[it] == 0.toChar() && e.params[it] != 'B' || kinds[it] == e.params[it] }) return e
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
    @JvmStatic fun startsWith(s: String, x: String): Boolean {
        scanned(x)
        return (s as java.lang.String).startsWith(x)
    }
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @JvmStatic fun startsWith(s: String, x: String, from: Double): Boolean {
        scanned(x)
        return (s as java.lang.String).startsWith(x, clamp(from, s.length))
    }
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @JvmStatic fun endsWith(s: String, x: String): Boolean {
        scanned(x)
        return (s as java.lang.String).endsWith(x)
    }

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

    @JvmStatic fun localeCompare(s: String, x: String): Double {
        scanned(s)
        scanned(x)
        return StringBuiltins.localeCompare(s, x)
    }
    /** (without a locale; strings its collator is not known to order as [AsciiOrder] does: the function itself) */
    @JvmStatic fun intlCompare(s: String, x: String, f: NativeFunction): Double {
        if (f.slot0 === AsciiOrder) {
            scanned(s)
            scanned(x)
            val r = AsciiOrder.compare(s, x)
            if (r != AsciiOrder.UNKNOWN) return r.toDouble()
        }
        return f.call(s, arrayOf(x)) as Double
    }

    @JvmStatic fun subarray(a: JSTypedArray, from: Double, f: NativeFunction): Any? = subarray(a, from, Double.POSITIVE_INFINITY, f)
    /** (another constructor than its type's, or a buffer that may change its length or is gone: null) */
    @JvmStatic fun subarray(a: JSTypedArray, from: Double, to: Double, f: NativeFunction): Any? {
        val n = a.lengthOrOOB()
        if (n < 0 || !a.isFixedLength() || !TypedArrayBuiltins.defaultSpecies(f.realm, a)) return null
        val start = relative(from, n)
        return JSTypedArray(a.proto, a.type, a.buffer, a.byteOffset + (start shl a.type.shift), maxOf(relative(to, n) - start, 0))
    }

    @JvmStatic fun typedSlice(a: JSTypedArray, from: Double, f: NativeFunction): Any? = typedSlice(a, from, Double.POSITIVE_INFINITY, f)
    @JvmStatic fun typedSlice(a: JSTypedArray, from: Double, to: Double, f: NativeFunction): Any? {
        val n = a.lengthOrOOB()
        if (n < 0) return null
        val start = relative(from, n)
        return TypedArrayBuiltins.plainSlice(f.realm, a, start, maxOf(relative(to, n) - start, 0))
    }

    @JvmStatic fun split(s: String, separator: String, f: NativeFunction): Any? = if (separator.isEmpty()) null else StringBuiltins.split(f.realm, s, separator, 4294967295L)
    @JvmStatic fun exec(r: JSRegExp, s: String, f: NativeFunction): Any? = RegExpBuiltins.plainMatch(f.realm, r, s, false)
    @JvmStatic fun match(s: String, r: JSRegExp, f: NativeFunction): Any? = RegExpBuiltins.plainMatch(f.realm, r, s, true)
    /** (an `exec` or a `lastIndex` that may run code or throw: leave) */
    @JvmStatic fun test(r: JSRegExp, s: String, f: NativeFunction): Int = RegExpBuiltins.plainTest(f.realm, r, s)
    @JvmStatic fun testLiteral(site: Any?, proto: Any?, s: String, f: NativeFunction): Int =
        RegExpBuiltins.testLiteral(f.realm, proto, site as dev.mooner.neonjs.compiler.RegExpSite, s)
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
    @JvmStatic fun number(v: Any?): Double = if (v is JSBigInt) v.toDouble() else LEAVE

    /** (a string is read, an object's value asked for, by the builtin; so are the lowest bits of a large one) */
    @JvmStatic fun bigInt(v: Any?): Any? = if (v is JSBigInt) v else if (v is Double) bigInt(v) else null
    @JvmStatic fun bigInt(v: Double): Any? = if (Ops.isIntegral(v)) JSBigInt.of(v) else null
    @JvmStatic fun asIntN(bits: Double, v: Any?): Any? {
        val n = bits.toInt()
        return if (v !is JSBigInt || v.isLarge || n.toDouble() != bits || n < 1 || n > 4096) null else v.signedLowBits(n)
    }
    @JvmStatic fun asUintN(bits: Double, v: Any?): Any? {
        val n = bits.toInt()
        return if (v !is JSBigInt || v.isLarge || n.toDouble() != bits || n < 0 || n > 4096) null else v.lowBits(n)
    }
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

    // ------------------------------------------------------------------ Map, Set, WeakMap, WeakSet

    // (a builtin constructor's `prototype` is for good: the one its realm has)
    @JvmStatic fun newArray(f: NativeFunction): Any? = JSArray(f.realm.arrayPrototype)
    @JvmStatic fun newArray(f: NativeFunction, length: Double): Any? {
        val n = length.toLong()
        if (n.toDouble() != length || n < 0 || n > JSArray.MAX_LENGTH) return null
        val a = JSArray(f.realm.arrayPrototype)
        a.length = n
        return a
    }
    @JvmStatic fun newMap(f: NativeFunction): Any? = JSMapObject(f.realm.mapPrototype, false)
    @JvmStatic fun newSet(f: NativeFunction): Any? = JSMapObject(f.realm.setPrototype, true)
    @JvmStatic fun newDate(f: NativeFunction): Any? = JSDate(f.realm.datePrototype, DateTime.now())
    @JvmStatic fun newDate(f: NativeFunction, time: Double): Any? = JSDate(f.realm.datePrototype, DateTime.timeClip(time))

    /** (null, to leave, where a proxy's or a host object's code would run, or a getter) */
    private fun own(f: NativeFunction, o: JSObject, kind: Int): Any? {
        val e = EnumCache.of(o)
        return if (e == null || kind != 0 && e.hasAccessor) null else ObjectBuiltins.enumerableOwn(f.realm, o, e, kind)
    }
    @JvmStatic fun keys(f: NativeFunction, o: JSObject): Any? = own(f, o, 0)
    @JvmStatic fun values(f: NativeFunction, o: JSObject): Any? = own(f, o, 1)
    @JvmStatic fun entries(f: NativeFunction, o: JSObject): Any? = own(f, o, 2)
    @JvmStatic fun freeze(o: JSObject): Any? =
        if (o.javaClass === JSObject::class.java && o.special and JSObject.SPECIAL_ALL == 0 && Builtins.setIntegrityLevel(o, true)) o else null

    @JvmStatic fun mapGet(m: JSMapObject, k: Double): Any? = if (m.isSet) null else m.table.get(k)
    @JvmStatic fun mapGet(m: JSMapObject, k: String): Any? = if (m.isSet) null else m.table.get(k)
    @JvmStatic fun mapHas(m: JSMapObject, k: Double): Int = if (m.isSet) -1 else if (m.table.has(k)) 1 else 0
    @JvmStatic fun mapHas(m: JSMapObject, k: String): Int = if (m.isSet) -1 else if (m.table.has(k)) 1 else 0
    @JvmStatic fun mapSet(m: JSMapObject, k: Double, v: Any?): Any? = if (m.isSet) null else { m.table.set(k, v); m }
    @JvmStatic fun mapSet(m: JSMapObject, k: String, v: Any?): Any? = if (m.isSet) null else { m.table.set(k, v); m }
    @JvmStatic fun setHas(m: JSMapObject, k: Double): Int = if (!m.isSet) -1 else if (m.table.has(k)) 1 else 0
    @JvmStatic fun setHas(m: JSMapObject, k: String): Int = if (!m.isSet) -1 else if (m.table.has(k)) 1 else 0
    @JvmStatic fun setAdd(m: JSMapObject, k: Double): Any? = if (!m.isSet) null else { m.table.set(k, null); m }
    @JvmStatic fun setAdd(m: JSMapObject, k: String): Any? = if (!m.isSet) null else { m.table.set(k, null); m }

    @JvmStatic fun weakGet(w: JSWeakCollection, k: Any?): Any? = if (w.isSet) null else if (CollectionBuiltins.canBeHeldWeakly(k)) w.table.get(k!!) else Undefined
    @JvmStatic fun weakHas(w: JSWeakCollection, k: Any?): Int = if (w.isSet) -1 else if (CollectionBuiltins.canBeHeldWeakly(k) && w.table.has(k!!)) 1 else 0
    @JvmStatic fun weakSet(w: JSWeakCollection, k: Any?, v: Any?): Any? {
        if (w.isSet || !CollectionBuiltins.canBeHeldWeakly(k)) return null
        w.table.set(k!!, v)
        return w
    }
    @JvmStatic fun weakAdd(w: JSWeakCollection, k: Any?): Any? {
        if (!w.isSet || !CollectionBuiltins.canBeHeldWeakly(k)) return null
        w.table.set(k!!, true)
        return w
    }

    // ------------------------------------------------------------------ arrays

    /** Array.prototype.push of one element (MathIntrinsic.ARRAY_PUSH): the array's new length. */
    @JvmStatic fun arrayPush(a: JSArray, v: Any?): Double {
        if (!a.lengthWritable || a.sparse || !a.extensible || a.length != a.denseLen.toLong() || !a.protoChainClean()) return LEAVE
        a.pushInit(v)
        return a.denseLen.toDouble()
    }
    /** [arrayPush] of a number without a box. */
    @JvmStatic fun arrayPush(a: JSArray, v: Double): Double {
        if (!a.lengthWritable || a.sparse || !a.extensible || a.length != a.denseLen.toLong() || !a.protoChainClean()) return LEAVE
        a.pushNumber(v)
        return a.denseLen.toDouble()
    }
    /** ... of an array made at the place [room] is of. */
    @JvmStatic fun arrayPush(a: JSArray, v: Any?, room: ArrayRoom): Double {
        if (!a.lengthWritable || a.sparse || !a.extensible || a.length != a.denseLen.toLong() || !a.protoChainClean()) return LEAVE
        a.pushInit(v, room)
        return a.denseLen.toDouble()
    }
    @JvmStatic fun arrayPush(a: JSArray, v: Double, room: ArrayRoom): Double {
        if (!a.lengthWritable || a.sparse || !a.extensible || a.length != a.denseLen.toLong() || !a.protoChainClean()) return LEAVE
        a.pushNumber(v, room)
        return a.denseLen.toDouble()
    }
    @JvmStatic fun arrayPop(a: JSArray): Any? = ArrayBuiltins.popDense(a)
    /** Array.prototype.fill of a whole array with a number. */
    @JvmStatic fun arrayFill(a: JSArray, v: Double): Boolean = ArrayBuiltins.fillNumbers(a, v)

    /** The entries whose result, where it has to be a number, comes without a box from the method with `Number` after its name. */
    fun givesNumber(id: Int): Boolean = id == ARRAY_POP || id == ARRAY_SHIFT || id == ARRAY_AT

    // ... of an array that has its elements unboxed, or whose element is a number; else LEAVE, nothing done. (Any NaN is the
    // NaN: one with the bits of LEAVE may have come from a buffer.)
    private fun plain(v: Double) = if (v != v) Double.NaN else v
    @JvmStatic fun arrayPopNumber(a: JSArray): Double {
        val i = a.denseLen - 1
        val n = a.nums
        if (n != null) {
            if (i < 0 || !a.lengthWritable || a.length != a.denseLen.toLong() || a.special and JSObject.SPECIAL_ALL != JSObject.EXOTIC_OWN) return LEAVE
            a.denseLen = i
            a.length = i.toLong()
            return plain(n[i])
        }
        return if (i >= 0 && a.elems[i] is Double) (ArrayBuiltins.popDense(a) as Double?)?.let { plain(it) } ?: LEAVE else LEAVE
    }
    @JvmStatic fun arrayShiftNumber(a: JSArray): Double {
        if (a.denseLen == 0 || a.nums == null && a.elems[0] !is Double) return LEAVE
        return (ArrayBuiltins.shiftDense(a) as Double?)?.let { plain(it) } ?: LEAVE
    }
    @JvmStatic fun arrayAtNumber(a: JSArray, k: Double): Double {
        val n = a.nums ?: return ArrayBuiltins.atDense(a, k).let { if (it is Double) plain(it) else LEAVE }
        val i = Ops.integerPart(k).let { if (it >= 0) it else a.denseLen + it }
        if (a.length != a.denseLen.toLong() || a.special and JSObject.SPECIAL_ALL != JSObject.EXOTIC_OWN || i < 0 || i >= a.denseLen) return LEAVE
        return plain(n[i.toInt()])
    }
    @JvmStatic fun arrayIncludes(a: JSArray, x: Any?): Int = ArrayBuiltins.indexInDense(a, x, 0, true).let { if (it == -1) 0 else if (it < 0) -1 else 1 }
    @JvmStatic fun arrayIncludes(a: JSArray, x: Any?, from: Double): Int = ArrayBuiltins.indexInDense(a, x, relative(from, a.denseLen), true).let { if (it == -1) 0 else if (it < 0) -1 else 1 }
    @JvmStatic fun arrayIndexOf(a: JSArray, x: Any?): Double = ArrayBuiltins.indexInDense(a, x, 0, false).let { if (it < -1) LEAVE else it.toDouble() }
    @JvmStatic fun arrayIndexOf(a: JSArray, x: Any?, from: Double): Double = ArrayBuiltins.indexInDense(a, x, relative(from, a.denseLen), false).let { if (it < -1) LEAVE else it.toDouble() }
    @JvmStatic fun arrayLastIndexOf(a: JSArray, x: Any?): Double = ArrayBuiltins.lastIndexInDense(a, x).let { if (it < -1) LEAVE else it.toDouble() }
    @JvmStatic fun arrayAt(a: JSArray, k: Double): Any? = ArrayBuiltins.atDense(a, k)
    @JvmStatic fun arraySlice(a: JSArray, f: NativeFunction): Any? = ArrayBuiltins.sliceDense(f.realm, a, 0, a.length)
    @JvmStatic fun arraySlice(a: JSArray, from: Double, f: NativeFunction): Any? = ArrayBuiltins.sliceDense(f.realm, a, relIndex(from, a.length, 0), a.length)
    @JvmStatic fun arraySlice(a: JSArray, from: Double, to: Double, f: NativeFunction): Any? =
        ArrayBuiltins.sliceDense(f.realm, a, relIndex(from, a.length, 0), relIndex(to, a.length, a.length))
    @JvmStatic fun arrayJoin(a: JSArray): String? = ArrayBuiltins.joinDense(a, ",")
    @JvmStatic fun arrayJoin(a: JSArray, separator: String): String? = ArrayBuiltins.joinDense(a, separator)
    /** Array.from([items]) of Array itself, one that is iterated as an array is. */
    @JvmStatic fun arrayFrom(c: Any?, items: JSArray, f: NativeFunction): Any? {
        if (c !== f.realm.arrayConstructor) return null
        return dev.mooner.neonjs.vm.Iteration.copyOf(f.realm, items)
    }
    @JvmStatic fun arrayConcat(a: JSArray, x: Any?, f: NativeFunction): Any? = ArrayBuiltins.concatDense(f.realm, a, x)

    // ------------------------------------------------------------------ objects

    /** Whether [v] is a key as it is: no object, whose conversion runs code. */
    private fun isKey(v: Any?) = v is String || v is Double || v is dev.mooner.neonjs.runtime.JSSymbol
    private fun ordinary(o: JSObject) = o.special and JSObject.SPECIAL_ALL == 0 || o is JSArray && o.special and JSObject.SPECIAL_ALL == JSObject.EXOTIC_OWN
    @JvmStatic fun hasOwn(o: JSObject, k: Any?): Int = if (!isKey(k) || !ordinary(o)) -1 else if (o.hasOwnProperty(Ops.toPropertyKey(k))) 1 else 0
    @JvmStatic fun isEnumerable(o: JSObject, k: Any?): Int {
        if (!isKey(k) || o.special and JSObject.SPECIAL_ALL != 0) return -1
        val p = o.props ?: return 0
        val i = p.find(Ops.toPropertyKey(k))
        return if (i >= 0 && p.flags[i] and dev.mooner.neonjs.runtime.Attr.ENUMERABLE != 0) 1 else 0
    }
    /** (of a data property of ordinary objects, or of none: a getter leaves, and an exotic object that may have the key) */
    @JvmStatic fun reflectGet(o: JSObject, k: Any?): Any? {
        if (!isKey(k)) return null
        val key = Ops.toPropertyKey(k)
        var p = o
        while (true) {
            if (p.special and JSObject.SPECIAL_ALL != 0 && !(p is JSArray && p.special and JSObject.SPECIAL_ALL == JSObject.EXOTIC_OWN && p.icSafeKey(key))) return null
            val m = p.props
            if (m != null) {
                val i = m.find(key)
                if (i >= 0) return if (m.flags[i] and dev.mooner.neonjs.runtime.Attr.ACCESSOR != 0) null else m.at(i)
            }
            p = p.proto ?: return Undefined
        }
    }
    @JvmStatic fun create(f: NativeFunction, p: Any?): Any? = if (p is JSObject) JSObject(p) else if (p === dev.mooner.neonjs.runtime.Null) f.realm.bareObject() else null
    @JvmStatic fun prototypeOf(o: JSObject): Any? = if (o.special and JSObject.SPECIAL_ALL and JSObject.EXOTIC_OWN.inv() != 0) null else o.proto ?: dev.mooner.neonjs.runtime.Null
    @JvmStatic fun objectString(v: Any?, f: NativeFunction): String? = ObjectBuiltins.plainString(f.realm, v)

    @JvmStatic fun mapDelete(m: JSMapObject, k: Any?): Int = if (m.isSet) -1 else if (m.table.delete(k)) 1 else 0
    @JvmStatic fun setDelete(m: JSMapObject, k: Any?): Int = if (!m.isSet) -1 else if (m.table.delete(k)) 1 else 0
    @JvmStatic fun mapSize(m: JSMapObject): Int = if (m.isSet) -1 else m.table.size
    @JvmStatic fun setSize(m: JSMapObject): Int = if (!m.isSet) -1 else m.table.size

    @JvmStatic fun concat(a: String, b: String): String? = if (b.isEmpty()) a else if (a.length.toLong() + b.length > AT_ONCE) null else a + b
    // (a character is three bytes at most, three characters each)
    @JvmStatic fun encodeComponent(s: String): String? = if (s.length > AT_ONCE || over(s.length * 9)) null else URICoding.encode(s, URICoding.COMPONENT, Agent.current())
    @JvmStatic fun encodeURI(s: String): String? = if (s.length > AT_ONCE || over(s.length * 9)) null else URICoding.encode(s, URICoding.URI, Agent.current())
    @JvmStatic fun decodeComponent(s: String): String? = if (s.length > AT_ONCE) null else URICoding.decode(s, URICoding.NONE)
    @JvmStatic fun decodeURI(s: String): String? = if (s.length > AT_ONCE) null else URICoding.decode(s, URICoding.RESERVED)
    @JvmStatic fun arrayShift(a: JSArray): Any? = ArrayBuiltins.shiftDense(a)

    // ------------------------------------------------------------------ DataView

    /** Where the [size] bytes at [index] of [v] are in its buffer; -1: an error, or an index to be converted. */
    private fun place(v: JSDataView, index: Double, size: Int): Int {
        val i = index.toInt()
        if (i < 0 || i.toDouble() != index) return -1
        val n = v.byteLengthOrOOB()
        return if (n < size || i > n - size) -1 else i + v.byteOffset
    }
    /** A number read from bytes: a NaN of any bits as the one NaN (another's bits are [LEAVE]). */
    private fun canonical(v: Double): Double = if (v == v) v else Double.NaN
    /** The answer of a method giving numbers that leaves. */
    @JvmField val LEAVE: Double = java.lang.Double.longBitsToDouble(LEAVE_BITS)
    private fun order(le: Any?): Boolean = if (le is Boolean) le else Ops.toBoolean(le)
    @JvmStatic fun getInt8(v: JSDataView, index: Double): Double = getInt8(v, index, null)
    @JvmStatic fun getInt8(v: JSDataView, index: Double, little: Any?): Double {
        val p = place(v, index, 1)
        if (p < 0) return LEAVE
        val a = v.buffer.data
        return a[p].toDouble()
    }
    @JvmStatic fun setInt8(v: JSDataView, index: Double, x: Double): Boolean = setInt8(v, index, x, null)
    @JvmStatic fun setInt8(v: JSDataView, index: Double, x: Double, little: Any?): Boolean {
        val p = place(v, index, 1)
        if (p < 0 || v.buffer.immutable) return false
        val a = v.buffer.data
        a[p] = Ops.toInt32(x).toByte()
        return true
    }
    @JvmStatic fun getUint8(v: JSDataView, index: Double): Double = getUint8(v, index, null)
    @JvmStatic fun getUint8(v: JSDataView, index: Double, little: Any?): Double {
        val p = place(v, index, 1)
        if (p < 0) return LEAVE
        val a = v.buffer.data
        return (a[p].toInt() and 0xFF).toDouble()
    }
    @JvmStatic fun setUint8(v: JSDataView, index: Double, x: Double): Boolean = setUint8(v, index, x, null)
    @JvmStatic fun setUint8(v: JSDataView, index: Double, x: Double, little: Any?): Boolean {
        val p = place(v, index, 1)
        if (p < 0 || v.buffer.immutable) return false
        val a = v.buffer.data
        a[p] = Ops.toInt32(x).toByte()
        return true
    }
    @JvmStatic fun getInt16(v: JSDataView, index: Double): Double = readInt16(v, index, false)
    @JvmStatic fun getInt16(v: JSDataView, index: Double, little: Any?): Double = readInt16(v, index, order(little))
    private fun readInt16(v: JSDataView, index: Double, le: Boolean): Double {
        val p = place(v, index, 2)
        if (p < 0) return LEAVE
        val a = v.buffer.data
        return BufferOps.getI16(a, p, le).toDouble()
    }
    @JvmStatic fun setInt16(v: JSDataView, index: Double, x: Double): Boolean = writeInt16(v, index, x, false)
    @JvmStatic fun setInt16(v: JSDataView, index: Double, x: Double, little: Any?): Boolean = writeInt16(v, index, x, order(little))
    private fun writeInt16(v: JSDataView, index: Double, x: Double, le: Boolean): Boolean {
        val p = place(v, index, 2)
        if (p < 0 || v.buffer.immutable) return false
        val a = v.buffer.data
        BufferOps.setI16(a, p, Ops.toInt32(x).toShort(), le)
        return true
    }
    @JvmStatic fun getUint16(v: JSDataView, index: Double): Double = readUint16(v, index, false)
    @JvmStatic fun getUint16(v: JSDataView, index: Double, little: Any?): Double = readUint16(v, index, order(little))
    private fun readUint16(v: JSDataView, index: Double, le: Boolean): Double {
        val p = place(v, index, 2)
        if (p < 0) return LEAVE
        val a = v.buffer.data
        return (BufferOps.getI16(a, p, le).toInt() and 0xFFFF).toDouble()
    }
    @JvmStatic fun setUint16(v: JSDataView, index: Double, x: Double): Boolean = writeUint16(v, index, x, false)
    @JvmStatic fun setUint16(v: JSDataView, index: Double, x: Double, little: Any?): Boolean = writeUint16(v, index, x, order(little))
    private fun writeUint16(v: JSDataView, index: Double, x: Double, le: Boolean): Boolean {
        val p = place(v, index, 2)
        if (p < 0 || v.buffer.immutable) return false
        val a = v.buffer.data
        BufferOps.setI16(a, p, Ops.toInt32(x).toShort(), le)
        return true
    }
    @JvmStatic fun getInt32(v: JSDataView, index: Double): Double = readInt32(v, index, false)
    @JvmStatic fun getInt32(v: JSDataView, index: Double, little: Any?): Double = readInt32(v, index, order(little))
    private fun readInt32(v: JSDataView, index: Double, le: Boolean): Double {
        val p = place(v, index, 4)
        if (p < 0) return LEAVE
        val a = v.buffer.data
        return BufferOps.getI32(a, p, le).toDouble()
    }
    @JvmStatic fun setInt32(v: JSDataView, index: Double, x: Double): Boolean = writeInt32(v, index, x, false)
    @JvmStatic fun setInt32(v: JSDataView, index: Double, x: Double, little: Any?): Boolean = writeInt32(v, index, x, order(little))
    private fun writeInt32(v: JSDataView, index: Double, x: Double, le: Boolean): Boolean {
        val p = place(v, index, 4)
        if (p < 0 || v.buffer.immutable) return false
        val a = v.buffer.data
        BufferOps.setI32(a, p, Ops.toInt32(x), le)
        return true
    }
    @JvmStatic fun getUint32(v: JSDataView, index: Double): Double = readUint32(v, index, false)
    @JvmStatic fun getUint32(v: JSDataView, index: Double, little: Any?): Double = readUint32(v, index, order(little))
    private fun readUint32(v: JSDataView, index: Double, le: Boolean): Double {
        val p = place(v, index, 4)
        if (p < 0) return LEAVE
        val a = v.buffer.data
        return (BufferOps.getI32(a, p, le).toLong() and 0xFFFFFFFFL).toDouble()
    }
    @JvmStatic fun setUint32(v: JSDataView, index: Double, x: Double): Boolean = writeUint32(v, index, x, false)
    @JvmStatic fun setUint32(v: JSDataView, index: Double, x: Double, little: Any?): Boolean = writeUint32(v, index, x, order(little))
    private fun writeUint32(v: JSDataView, index: Double, x: Double, le: Boolean): Boolean {
        val p = place(v, index, 4)
        if (p < 0 || v.buffer.immutable) return false
        val a = v.buffer.data
        BufferOps.setI32(a, p, Ops.toInt32(x), le)
        return true
    }
    @JvmStatic fun getFloat32(v: JSDataView, index: Double): Double = readFloat32(v, index, false)
    @JvmStatic fun getFloat32(v: JSDataView, index: Double, little: Any?): Double = readFloat32(v, index, order(little))
    private fun readFloat32(v: JSDataView, index: Double, le: Boolean): Double {
        val p = place(v, index, 4)
        if (p < 0) return LEAVE
        val a = v.buffer.data
        return canonical(java.lang.Float.intBitsToFloat(BufferOps.getI32(a, p, le)).toDouble())
    }
    @JvmStatic fun setFloat32(v: JSDataView, index: Double, x: Double): Boolean = writeFloat32(v, index, x, false)
    @JvmStatic fun setFloat32(v: JSDataView, index: Double, x: Double, little: Any?): Boolean = writeFloat32(v, index, x, order(little))
    private fun writeFloat32(v: JSDataView, index: Double, x: Double, le: Boolean): Boolean {
        val p = place(v, index, 4)
        if (p < 0 || v.buffer.immutable) return false
        val a = v.buffer.data
        BufferOps.setI32(a, p, java.lang.Float.floatToRawIntBits(x.toFloat()), le)
        return true
    }
    @JvmStatic fun getFloat64(v: JSDataView, index: Double): Double = readFloat64(v, index, false)
    @JvmStatic fun getFloat64(v: JSDataView, index: Double, little: Any?): Double = readFloat64(v, index, order(little))
    private fun readFloat64(v: JSDataView, index: Double, le: Boolean): Double {
        val p = place(v, index, 8)
        if (p < 0) return LEAVE
        val a = v.buffer.data
        return canonical(java.lang.Double.longBitsToDouble(BufferOps.getI64(a, p, le)))
    }
    @JvmStatic fun setFloat64(v: JSDataView, index: Double, x: Double): Boolean = writeFloat64(v, index, x, false)
    @JvmStatic fun setFloat64(v: JSDataView, index: Double, x: Double, little: Any?): Boolean = writeFloat64(v, index, x, order(little))
    private fun writeFloat64(v: JSDataView, index: Double, x: Double, le: Boolean): Boolean {
        val p = place(v, index, 8)
        if (p < 0 || v.buffer.immutable) return false
        val a = v.buffer.data
        BufferOps.setI64(a, p, java.lang.Double.doubleToRawLongBits(x), le)
        return true
    }

    // ------------------------------------------------------------------ Date

    @JvmStatic fun getTime(d: JSDate): Double = d.timeValue
    @JvmStatic fun getDate(d: JSDate): Double = d.localTime().let { if (it == it) DateTime.dateFromTime(it) else it }
    @JvmStatic fun getUTCDate(d: JSDate): Double = d.timeValue.let { if (it == it) DateTime.dateFromTime(it) else it }
    @JvmStatic fun getDay(d: JSDate): Double = d.localTime().let { if (it == it) DateTime.weekDay(it) else it }
    @JvmStatic fun getUTCDay(d: JSDate): Double = d.timeValue.let { if (it == it) DateTime.weekDay(it) else it }
    @JvmStatic fun getFullYear(d: JSDate): Double = d.localTime().let { if (it == it) DateTime.yearFromTime(it) else it }
    @JvmStatic fun getUTCFullYear(d: JSDate): Double = d.timeValue.let { if (it == it) DateTime.yearFromTime(it) else it }
    @JvmStatic fun getHours(d: JSDate): Double = d.localTime().let { if (it == it) DateTime.hourFromTime(it) else it }
    @JvmStatic fun getUTCHours(d: JSDate): Double = d.timeValue.let { if (it == it) DateTime.hourFromTime(it) else it }
    @JvmStatic fun getMilliseconds(d: JSDate): Double = d.localTime().let { if (it == it) DateTime.msFromTime(it) else it }
    @JvmStatic fun getUTCMilliseconds(d: JSDate): Double = d.timeValue.let { if (it == it) DateTime.msFromTime(it) else it }
    @JvmStatic fun getMinutes(d: JSDate): Double = d.localTime().let { if (it == it) DateTime.minFromTime(it) else it }
    @JvmStatic fun getUTCMinutes(d: JSDate): Double = d.timeValue.let { if (it == it) DateTime.minFromTime(it) else it }
    @JvmStatic fun getMonth(d: JSDate): Double = d.localTime().let { if (it == it) DateTime.monthFromTime(it) else it }
    @JvmStatic fun getUTCMonth(d: JSDate): Double = d.timeValue.let { if (it == it) DateTime.monthFromTime(it) else it }
    @JvmStatic fun getSeconds(d: JSDate): Double = d.localTime().let { if (it == it) DateTime.secFromTime(it) else it }
    @JvmStatic fun getUTCSeconds(d: JSDate): Double = d.timeValue.let { if (it == it) DateTime.secFromTime(it) else it }
}
