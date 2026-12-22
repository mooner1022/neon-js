package dev.mooner.neonjs.runtime

/** Property attribute bits. */
object Attr {
    const val WRITABLE = 1
    const val ENUMERABLE = 2
    const val CONFIGURABLE = 4
    const val ACCESSOR = 8
    const val ALL = WRITABLE or ENUMERABLE or CONFIGURABLE
    /** writable + configurable, not enumerable (default for builtin methods). */
    const val WC = WRITABLE or CONFIGURABLE
    const val NONE = 0
}

/**
 * Insertion-ordered property storage. Keys are property keys as produced by [PK]: Int (array index), String or
 * JSSymbol. Small maps use linear search; larger maps use an open-addressing index.
 */
class PropertyMap private constructor(
    /**
     * Structure token for inline caches (see [Shape]). Changes on every structural modification; value writes keep
     * it. Structural changes must therefore only happen through this class's methods, never by writing [keys] or
     * [flags] directly.
     */
    @JvmField var shape: Shape,
    @JvmField var keys: Array<Any?>,
    /**
     * The entries' values, but for a [NumberCell]: read through [at] only (and by the optimizing tier's slot
     * instructions, which know the cells). A value written replaces a cell as any other value.
     */
    @JvmField var slots: Array<Any?>,
    @JvmField var flags: IntArray,
    /** Key hash codes (parallel to [keys]) so that mismatching keys are rejected without a virtual equals call. */
    private var hashes: IntArray,
    /** Number of used entry slots, including deleted ones. */
    @JvmField var used: Int,
    /**
     * True while [keys], [flags] and [hashes] are a layout shared with other maps of the same shape (object literals,
     * see [withLayout]); they are copied before the first structural change.
     */
    private var layoutShared: Boolean,
) {
    constructor(initialShape: Shape?, initialCapacity: Int = 4) : this(
        initialShape ?: Shape.unique(), arrayOfNulls(initialCapacity), arrayOfNulls(initialCapacity),
        IntArray(initialCapacity), IntArray(initialCapacity), 0, false,
    )

    /** Number of live entries. */
    @JvmField var count = used
    private var index: IntArray? = null
    /**
     * Whether the index is by [seededHash]: once keys were seen to pile up in it (strings of one `String.hashCode` are
     * easy to make: "Aa" and "BB", and their combinations), which made n properties cost n^2 probes: an object of 65,536
     * such keys took 40 s to parse from JSON.
     */
    private var seeded = false
    /** True once an Int key was ever added (to speed up ownKeys ordering). */
    @JvmField var hasIndexKeys = false

    private object Deleted

    /** Whether a slot ever held a [NumberCell] (few maps' do, and reading this costs less than the value's class). */
    @JvmField var cells = false

    /** The value of entry [i]. */
    fun at(i: Int): Any? = if (cells) valueAt(i) else slots[i]

    private fun valueAt(i: Int): Any? {
        val v = slots[i]
        return if (v is NumberCell) number(slots, i, v) else v
    }

    fun find(key: Any): Int {
        val idx = index
        if (idx == null) {
            val ks = keys
            val hs = hashes
            val h = keyHash(key)
            for (i in 0 until used) {
                if (hs[i] != h) continue
                val k = ks[i]
                if (k === key || k == key) return i
            }
            return -1
        }
        val mask = idx.size - 1
        var h = slot(key) and mask
        while (true) {
            val e = idx[h]
            if (e == 0) return -1
            val k = keys[e - 1]
            if (k === key || (k !== Deleted && k == key)) return e - 1
            h = (h + 1) and mask
        }
    }

    /** Hash of a property key without a megamorphic virtual call (keys are String, Int or JSSymbol). */
    private fun keyHash(key: Any): Int = when (key) {
        is String -> key.hashCode()
        is Int -> key
        else -> System.identityHashCode(key)
    }

    private fun spread(h: Int): Int = h xor (h ushr 16) xor (h ushr 7)

    /** Where [key] starts in the index (before the mask). */
    private fun slot(key: Any): Int = if (seeded) seededHash(key) else spread(keyHash(key))

    /** A hash of [key] no script can predict: of a string's characters and the process's seed. */
    private fun seededHash(key: Any): Int {
        var h = SEED
        when (key) {
            is String -> for (i in 0 until key.length) h = (h xor key[i].code) * -0x61c88647 + (h ushr 15)
            is Int -> h = (h xor key) * -0x61c88647
            else -> h = h xor System.identityHashCode(key)
        }
        h = (h xor (h ushr 16)) * -0x7a143595
        h = (h xor (h ushr 13)) * -0x3d4d51cb
        return h xor (h ushr 16)
    }

    /** Adds a new entry (caller guarantees the key is absent). Returns entry index. */
    fun add(key: Any, value: Any?, attrs: Int): Int {
        val before = shape
        if (sharesAlong(before)) {
            val next = before.append(key, attrs)
            if (next.shared) return addShared(next, key, attrs, value)
        }
        val i = append(key, value, attrs)
        val s = shape
        if (s.cacheable) shape = s.append(key, attrs)
        return i
    }

    /**
     * Appends [next].key with [next].attrs where [next] is the transition of the current (shared) shape for that key,
     * as computed earlier by an inline cache. Equivalent to [add].
     */
    fun addTransition(next: Shape, value: Any?) {
        if (sharesAlong(shape)) {
            addShared(next, next.key!!, next.attrs, value)
            return
        }
        val before = shape
        append(next.key!!, value, next.attrs)
        // a shared shape implies no deleted slots, so append cannot have compacted; stay safe regardless
        shape = if (shape === before) next else Shape.unique()
    }

    /**
     * Whether the map shares its keys, attributes and hashes with every map of its shape [s] (exactly [used] of them),
     * and may go on sharing those of the shape it moves to.
     */
    private fun sharesAlong(s: Shape): Boolean = layoutShared && s.shared && used == s.size && used < MAX_LAYOUT && index == null

    /**
     * Appends [key] ([attrs], [value]) moving to shared shape [next], whose layout ([Shape.layout], made here for the
     * first map) replaces the map's: a map made property by property owns its values only, as a literal's does.
     */
    private fun addShared(next: Shape, key: Any, attrs: Int, value: Any?): Int {
        var l = next.layout
        if (l == null) {
            val n = used + 1
            val ks = keys.copyOf(n)
            val fs = flags.copyOf(n)
            val hs = hashes.copyOf(n)
            ks[used] = key
            fs[used] = attrs
            hs[used] = keyHash(key)
            l = Layout(next, next, ks, fs, hs, hasIndexKeys || key is Int)
            next.layout = l
        }
        keys = l.keys
        flags = l.flags
        hashes = l.hashes
        if (l.hasIndexKeys) hasIndexKeys = true
        if (used == slots.size) slots = slots.copyOf(maxOf(4, slots.size * 2))
        val i = used++
        slots[i] = value
        count++
        shape = next
        return i
    }

    /**
     * A map with this one's keys, attributes and values, of the same shape: for an object of the same prototype and
     * class as the owner (Shape's invariant), as an object spread of a plain object into a new one makes (`{...o}`: the
     * properties defined one by one took the keys' list, a descriptor each and a transition each). Null where the shape
     * is not a shared one (a map with deleted entries, or too large: the general steps).
     */
    fun copyOfShared(): PropertyMap? {
        val s = shape
        if (!s.shared || used != s.size || count != used) return null
        val m = if (layoutShared) PropertyMap(s, keys, ownValues(maxOf(4, used)), flags, hashes, used, true)
        else PropertyMap(s, keys.copyOf(), ownValues(slots.size), flags.copyOf(), hashes.copyOf(), used, false)
        m.index = index?.copyOf()
        m.seeded = seeded
        m.hasIndexKeys = hasIndexKeys
        return m
    }

    /** The values for another map ([n] of them): a cell belongs to one slot. */
    private fun ownValues(n: Int): Array<Any?> {
        val vs = slots.copyOf(n)
        if (!cells) return vs
        for (i in vs.indices) {
            val v = vs[i]
            if (v is NumberCell) vs[i] = Ops.num(v.value)
        }
        return vs
    }

    /** Copies a shared layout before it is changed. */
    private fun ownLayout() {
        if (!layoutShared) return
        keys = keys.copyOf()
        flags = flags.copyOf()
        hashes = hashes.copyOf()
        layoutShared = false
    }

    /** Changes the attribute flags of entry [i]. */
    fun setFlags(i: Int, f: Int) {
        if (flags[i] == f) return
        ownLayout()
        flags[i] = f
        if (shape.cacheable) shape = Shape.unique()
    }

    /** Called after the owner's prototype changed: [newRoot] is the empty shape for the new (prototype, class). */
    fun reroot(newRoot: Shape?) {
        val s = shape
        if (!s.cacheable) return
        if (newRoot === Shape.UNCACHEABLE) {
            shape = newRoot
            return
        }
        if (newRoot == null || !s.shared || !newRoot.shared) {
            shape = Shape.unique()
            return
        }
        var t: Shape = newRoot
        for (i in 0 until used) {
            t = t.append(keys[i]!!, flags[i])
            if (!t.shared) break
        }
        shape = t
    }

    private fun append(key: Any, value: Any?, attrs: Int): Int {
        if (used == keys.size) grow()
        ownLayout()
        val i = used++
        keys[i] = key
        slots[i] = value
        flags[i] = attrs
        hashes[i] = keyHash(key)
        count++
        if (key is Int) hasIndexKeys = true
        val idx = index
        if (idx != null) {
            if (used * 2 > idx.size) rebuildIndex(idx.size * 2)
            else if (insertIndex(idx, key, i) && !seeded) {
                seeded = true
                rebuildIndex(idx.size)
            }
        } else if (used > 8) rebuildIndex(32)
        return i
    }

    /** Returns whether the key's place was more than [MAX_PROBES] from where it starts. */
    private fun insertIndex(idx: IntArray, key: Any, entry: Int): Boolean {
        val mask = idx.size - 1
        val h0 = slot(key) and mask
        var h = h0
        while (idx[h] != 0) h = (h + 1) and mask
        idx[h] = entry + 1
        return ((h - h0) and mask) > MAX_PROBES
    }

    private fun rebuildIndex(size: Int) {
        var sz = size
        while (sz < used * 2) sz *= 2
        var idx = IntArray(sz)
        var far = false
        for (i in 0 until used) {
            val k = keys[i]
            if (k !== Deleted && insertIndex(idx, k!!, i)) far = true
        }
        if (far && !seeded) {
            seeded = true
            idx = IntArray(sz)
            for (i in 0 until used) {
                val k = keys[i]
                if (k !== Deleted) insertIndex(idx, k!!, i)
            }
        }
        index = idx
    }

    private fun grow() {
        if (count < used && count <= used / 2) {
            compact()
            if (used < keys.size) return
        }
        val n = maxOf(4, keys.size * 2, slots.size)
        keys = keys.copyOf(n)
        slots = slots.copyOf(n)
        flags = flags.copyOf(n)
        hashes = hashes.copyOf(n)
        layoutShared = false
    }

    private fun compact() {
        var j = 0
        for (i in 0 until used) {
            val k = keys[i]
            if (k !== Deleted) {
                keys[j] = k
                slots[j] = slots[i]
                flags[j] = flags[i]
                hashes[j] = hashes[i]
                j++
            }
        }
        for (i in j until used) {
            keys[i] = null; slots[i] = null
        }
        used = j
        if (shape.cacheable) shape = Shape.unique()
        if (index != null) {
            if (used > 8) rebuildIndex(32) else index = null
        }
    }

    fun removeAt(i: Int) {
        ownLayout()
        if (shape.cacheable) shape = Shape.unique()
        keys[i] = Deleted
        slots[i] = null
        count--
        if (count == 0) {
            for (j in 0 until used) { keys[j] = null; slots[j] = null }
            used = 0
            index = null
        }
    }

    fun isLive(i: Int): Boolean = keys[i] !== Deleted

    inline fun forEachLive(f: (Int) -> Unit) {
        for (i in 0 until used) if (isLive(i)) f(i)
    }

    /** Immutable key layout of a shared shape, built once per object-literal site (see [withLayout]). */
    class Layout(
        /** The empty shape the keys were added to (identifies the prototype, class and context). */
        @JvmField val root: Shape,
        @JvmField val shape: Shape,
        @JvmField val keys: Array<Any?>,
        @JvmField val flags: IntArray,
        @JvmField val hashes: IntArray,
        @JvmField val hasIndexKeys: Boolean,
    )

    /**
     * A number property written again and again by the optimizing tier's code: the slot holds this, and the writes that
     * follow change [value] instead of allocating a box each. It belongs to one slot of one map and nothing else ever
     * sees it: whoever reads the slot as a value ([at]) gets the number, and the slot holds its box from then on, so
     * that reading it again allocates nothing (one box per write at most, as without cells).
     */
    class NumberCell(@JvmField var value: Double)

    companion object {
        /** `-Dneonjs.jit.numberCells=false`: every number written is a box. */
        @JvmField val CELLS = System.getProperty("neonjs.jit.numberCells") != "false"

        /** Slot [i] of [slots], which holds cell [c], read as a value. */
        @JvmStatic
        fun number(slots: Array<Any?>, i: Int, c: NumberCell): Any {
            val v = Ops.num(c.value)
            slots[i] = v
            return v
        }

        /** [number] for compiled code: slot [i] of [slots] holds a cell. */
        @JvmStatic
        fun cellAt(slots: Array<Any?>, i: Int): Any = number(slots, i, slots[i] as NumberCell)

        /** Writes the number [d] to slot [i] of [slots], [o]'s: into its cell, which a slot gets when it held a number before. */
        @JvmStatic
        fun putNumber(slots: Array<Any?>, i: Int, d: Double, o: Any) {
            val v = slots[i]
            if (v is NumberCell) v.value = d else newNumber(slots, i, d, o)
        }

        // (apart, so that ART inlines putNumber and at into their callers)
        private fun newNumber(slots: Array<Any?>, i: Int, d: Double, o: Any) {
            if (CELLS && slots[i] is Double) {
                (o as JSObject).props!!.cells = true
                slots[i] = NumberCell(d)
            } else slots[i] = Ops.num(d)
        }

        /** Probes after which an index goes by [seededHash] (a table half full has runs of a few tens at most). */
        private const val MAX_PROBES = 128
        private val SEED = java.security.SecureRandom().nextInt()

        /** Largest literal built from a [Layout] (larger maps need the hash index). */
        const val MAX_LAYOUT = 8

        /**
         * The layout of a map with [keys] (distinct, all with attributes [Attr.ALL]) added in order to the empty
         * shape [root]; null when the result would not be a shared shape.
         */
        @JvmStatic
        fun layoutOf(root: Shape?, keys: Array<Any>): Layout? = layoutOf(root, keys, Attr.ALL)

        /** [layoutOf] with every key's attributes [attrs]. */
        @JvmStatic
        fun layoutOf(root: Shape?, keys: Array<Any>, attrs: Int): Layout? = layoutOf(root, keys, IntArray(keys.size) { attrs })

        /** [layoutOf] with key i's attributes `attrs[i]`. */
        @JvmStatic
        fun layoutOf(root: Shape?, keys: Array<Any>, attrsOf: IntArray): Layout? {
            if (root == null || !root.shared || keys.size > MAX_LAYOUT) return null
            var s: Shape = root
            val ks = arrayOfNulls<Any?>(keys.size)
            val fs = IntArray(keys.size)
            val hs = IntArray(keys.size)
            var hasIndex = false
            for (i in keys.indices) {
                val k = keys[i]
                val attrs = attrsOf[i]
                s = s.append(k, attrs)
                if (!s.shared) return null
                ks[i] = k
                fs[i] = attrs
                hs[i] = when (k) {
                    is String -> k.hashCode()
                    is Int -> k
                    else -> System.identityHashCode(k)
                }
                if (k is Int) hasIndex = true
            }
            return Layout(root, s, ks, fs, hs, hasIndex)
        }

        private val NO_KEYS = arrayOfNulls<Any?>(0)
        private val NO_INTS = IntArray(0)

        /**
         * The map of an object without properties yet: with a shared empty [shape], one that shares the layouts of the
         * shapes it moves to ([addShared]) and owns only its values.
         */
        @JvmStatic
        fun empty(shape: Shape?): PropertyMap {
            if (shape == null || !shape.shared || shape.size != 0) return PropertyMap(shape)
            return PropertyMap(shape, NO_KEYS, arrayOfNulls(4), NO_INTS, NO_INTS, 0, true)
        }

        /** A map with [layout] and its [values] (used as the map's own values array). */
        @JvmStatic
        fun withLayout(layout: Layout, values: Array<Any?>): PropertyMap {
            val m = PropertyMap(layout.shape, layout.keys, values, layout.flags, layout.hashes, values.size, true)
            m.hasIndexKeys = layout.hasIndexKeys
            return m
        }
    }
}

/** A (possibly partial) property descriptor. */
class PropertyDescriptor {
    @JvmField var value: Any? = Undefined
    @JvmField var getter: Any? = Undefined
    @JvmField var setter: Any? = Undefined
    @JvmField var writable = false
    @JvmField var enumerable = false
    @JvmField var configurable = false
    @JvmField var present = 0

    val hasValue get() = present and HAS_VALUE != 0
    val hasWritable get() = present and HAS_WRITABLE != 0
    val hasGet get() = present and HAS_GET != 0
    val hasSet get() = present and HAS_SET != 0
    val hasEnumerable get() = present and HAS_ENUMERABLE != 0
    val hasConfigurable get() = present and HAS_CONFIGURABLE != 0
    val isAccessor get() = present and (HAS_GET or HAS_SET) != 0
    val isData get() = present and (HAS_VALUE or HAS_WRITABLE) != 0
    val isGeneric get() = !isAccessor && !isData

    fun value(v: Any?): PropertyDescriptor { value = v; present = present or HAS_VALUE; return this }
    fun writable(b: Boolean): PropertyDescriptor { writable = b; present = present or HAS_WRITABLE; return this }
    fun enumerable(b: Boolean): PropertyDescriptor { enumerable = b; present = present or HAS_ENUMERABLE; return this }
    fun configurable(b: Boolean): PropertyDescriptor { configurable = b; present = present or HAS_CONFIGURABLE; return this }
    fun getter(g: Any?): PropertyDescriptor { getter = g; present = present or HAS_GET; return this }
    fun setter(s: Any?): PropertyDescriptor { setter = s; present = present or HAS_SET; return this }

    /** Attribute bits for a complete descriptor (missing fields default to false). */
    fun attrs(): Int = (if (writable) Attr.WRITABLE else 0) or (if (enumerable) Attr.ENUMERABLE else 0) or
            (if (configurable) Attr.CONFIGURABLE else 0) or (if (isAccessor) Attr.ACCESSOR else 0)

    companion object {
        const val HAS_VALUE = 1
        const val HAS_WRITABLE = 2
        const val HAS_GET = 4
        const val HAS_SET = 8
        const val HAS_ENUMERABLE = 16
        const val HAS_CONFIGURABLE = 32

        fun data(value: Any?, attrs: Int): PropertyDescriptor {
            val d = PropertyDescriptor()
            d.value = value
            d.writable = attrs and Attr.WRITABLE != 0
            d.enumerable = attrs and Attr.ENUMERABLE != 0
            d.configurable = attrs and Attr.CONFIGURABLE != 0
            d.present = HAS_VALUE or HAS_WRITABLE or HAS_ENUMERABLE or HAS_CONFIGURABLE
            return d
        }

        fun accessor(getter: Any?, setter: Any?, attrs: Int): PropertyDescriptor {
            val d = PropertyDescriptor()
            d.getter = getter ?: Undefined
            d.setter = setter ?: Undefined
            d.enumerable = attrs and Attr.ENUMERABLE != 0
            d.configurable = attrs and Attr.CONFIGURABLE != 0
            d.present = HAS_GET or HAS_SET or HAS_ENUMERABLE or HAS_CONFIGURABLE
            return d
        }
    }
}

/** Property key helpers. Keys are Int (array index <= Int.MAX_VALUE), String, or JSSymbol. */
object PK {
    /** Converts a string into a canonical property key. */
    @JvmStatic
    fun fromString(s: String): Any {
        val n = s.length
        if (n == 0 || n > 10) return s
        val c0 = s[0]
        if (c0 !in '0'..'9') return s
        if (c0 == '0') return if (n == 1) 0 else s
        var v = 0L
        for (i in 0 until n) {
            val c = s[i]
            if (c !in '0'..'9') return s
            v = v * 10 + (c - '0')
        }
        return if (v <= Int.MAX_VALUE) v.toInt() else s
    }

    @JvmStatic
    fun fromIndex(i: Long): Any = if (i in 0..Int.MAX_VALUE.toLong()) i.toInt() else i.toString()

    /** Key for a numeric value (ToPropertyKey of a Number). */
    @JvmStatic
    fun fromDouble(d: Double): Any {
        val i = d.toInt()
        if (i.toDouble() == d && i >= 0 && !(d == 0.0 && 1.0 / d < 0)) return i
        return fromString(NumberConv.toString(d))
    }

    /** Converts a key to the JS value used for ownKeys results and for-in. */
    @JvmStatic
    fun toValue(key: Any): Any = if (key is Int) key.toString() else key

    @JvmStatic
    fun toStringKey(key: Any): String = when (key) {
        is Int -> key.toString()
        is String -> key
        is JSSymbol -> key.toString()
        else -> key.toString()
    }

    /** Array index value (0..2^32-2) or -1. */
    @JvmStatic
    fun arrayIndex(key: Any): Long {
        if (key is Int) return key.toLong()
        if (key is String) {
            val n = key.length
            if (n != 10) return -1
            if (key[0] == '0') return -1
            var v = 0L
            for (c in key) {
                if (c !in '0'..'9') return -1
                v = v * 10 + (c - '0')
            }
            return if (v < 4294967295L) v else -1
        }
        return -1
    }

    /** Function name derived from a property key (SetFunctionName). */
    @JvmStatic
    fun functionName(key: Any): String = when (key) {
        is JSSymbol -> key.functionName()
        else -> toStringKey(key)
    }
}
