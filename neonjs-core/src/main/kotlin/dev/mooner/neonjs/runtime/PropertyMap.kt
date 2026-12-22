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
 *
 * Every object is its own map ([JSObject] extends this, so that an object with properties is two allocations: itself
 * and [slots]); one without properties has none of the three fields yet ([shape] null, [JSObject.props] null).
 */
abstract class PropertyMap {
    /**
     * Structure token for inline caches (see [Shape]); null while the object has no map. Changes on every structural
     * modification; value writes keep it. Structural changes must therefore only happen through this class's methods,
     * never by writing [layout] or what it holds.
     */
    @JvmField var shape: Shape? = null
    /**
     * The entries' values, but for a [NumberCell]: read through [at] only (and by the optimizing tier's slot
     * instructions, which know the cells). A value written replaces a cell as any other value. At least as many as the
     * layout's keys; (null while there is no map).
     */
    @JvmField var slots: Array<Any?> = null.cast()
    /** The entries' keys and attributes, the map's own or shared with others of its shape (null while there is no map). */
    @JvmField var layout: Layout = null.cast()

    /** Whether a slot ever held a [NumberCell] (few maps' do, and reading this costs less than the value's class). */
    @JvmField var cells = false

    /** The entries' keys (some deleted: [isLive]) and attributes, to be read only. */
    val keys: Array<Any?> get() = layout.keys
    val flags: IntArray get() = layout.flags
    /** Number of used entry slots, including deleted ones. */
    val used: Int get() = layout.used
    /** Number of live entries. */
    val count: Int get() = layout.count
    /** True once an Int key was ever added (to speed up ownKeys ordering). */
    val hasIndexKeys: Boolean get() = layout.hasIndexKeys

    private object Deleted

    /**
     * What the entries are, but for their values: keys, attributes and hashes in order. [shared] by the maps of a shape
     * (object literals', [layoutOf]; those grown property by property, [addShared]) it never changes: a map makes its own
     * before it changes the structure ([own]).
     */
    class Layout(
        /** The empty shape the keys were added to (identifies the prototype, class and context); a shared layout's. */
        @JvmField val root: Shape?,
        /** The shape reached (a shared layout's). */
        @JvmField val shape: Shape?,
        @JvmField var keys: Array<Any?>,
        @JvmField var flags: IntArray,
        /** Key hash codes (parallel to [keys]) so that mismatching keys are rejected without a virtual equals call. */
        @JvmField var hashes: IntArray,
        @JvmField var used: Int,
        @JvmField var hasIndexKeys: Boolean,
        @JvmField val shared: Boolean,
    ) {
        @JvmField var count = used
        @JvmField var index: IntArray? = null
        /**
         * Whether the index is by [seededHash]: once keys were seen to pile up in it (strings of one `String.hashCode`
         * are easy to make: "Aa" and "BB", and their combinations), which made n properties cost n^2 probes: an object of
         * 65,536 such keys took 40 s to parse from JSON.
         */
        @JvmField var seeded = false

        /** A copy for one map, with room for [n] entries. */
        fun copy(n: Int): Layout {
            val l = Layout(null, null, keys.copyOf(n), flags.copyOf(n), hashes.copyOf(n), used, hasIndexKeys, false)
            l.count = count
            l.index = index?.copyOf()
            l.seeded = seeded
            return l
        }
    }

    /** The value of entry [i]. */
    fun at(i: Int): Any? = if (cells) valueAt(i) else slots[i]

    private fun valueAt(i: Int): Any? {
        val v = slots[i]
        return if (v is NumberCell) number(slots, i, v) else v
    }

    fun find(key: Any): Int {
        val l = layout
        val ks = l.keys
        val idx = l.index
        if (idx == null) {
            val hs = l.hashes
            val h = keyHash(key)
            for (i in 0 until l.used) {
                if (hs[i] != h) continue
                val k = ks[i]
                if (k === key || k == key) return i
            }
            return -1
        }
        val mask = idx.size - 1
        var h = slot(l, key) and mask
        while (true) {
            val e = idx[h]
            if (e == 0) return -1
            val k = ks[e - 1]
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

    /** Where [key] starts in the index of [l] (before the mask). */
    private fun slot(l: Layout, key: Any): Int = if (l.seeded) seededHash(key) else spread(keyHash(key))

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

    /** Starts the map of an object without one, whose empty shape is [root] (null: a map of a shape of its own). */
    protected fun start(root: Shape?) {
        // (slots for four values: objects made property by property mostly have a few)
        slots = arrayOfNulls(4)
        layout = if (root != null && root.shared && root.size == 0) NO_ENTRIES
        else Layout(null, null, arrayOfNulls(4), IntArray(4), IntArray(4), 0, false, false)
        shape = root ?: Shape.unique()
    }

    /** Gives an object without a map all of [l]'s properties, with [values] (used as the map's own values array). */
    fun start(l: Layout, values: Array<Any?>) {
        slots = values
        layout = l
        shape = l.shape
    }

    /**
     * Gives an object without a map the keys, attributes and values of [from], and its shape: for an object of the same
     * prototype and class (Shape's invariant), as an object spread of a plain object into a new one makes (`{...o}`: the
     * properties defined one by one took the keys' list, a descriptor each and a transition each). False where the shape
     * is not a shared one (a map with deleted entries, or too large: the general steps).
     */
    fun startAs(from: PropertyMap): Boolean {
        val s = from.shape!!
        val l = from.layout
        if (!s.shared || l.used != s.size || l.count != l.used) return false
        slots = from.ownValues(if (l.shared) maxOf(4, l.used) else from.slots.size)
        layout = if (l.shared) l else l.copy(l.keys.size)
        shape = s
        return true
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

    /** Adds a new entry (caller guarantees the key is absent). Returns entry index. */
    fun add(key: Any, value: Any?, attrs: Int): Int {
        val before = shape!!
        if (sharesAlong(before)) {
            val next = before.append(key, attrs)
            if (next.shared) return addShared(next, key, attrs, value)
        }
        val i = append(key, value, attrs)
        val s = shape!!
        if (s.cacheable) shape = s.append(key, attrs)
        return i
    }

    /**
     * Appends [next].key with [next].attrs where [next] is the transition of the current (shared) shape for that key,
     * as computed earlier by an inline cache. Equivalent to [add].
     */
    fun addTransition(next: Shape, value: Any?) {
        val before = shape!!
        if (sharesAlong(before)) {
            addShared(next, next.key!!, next.attrs, value)
            return
        }
        append(next.key!!, value, next.attrs)
        // a shared shape implies no deleted slots, so append cannot have compacted; stay safe regardless
        shape = if (shape === before) next else Shape.unique()
    }

    /**
     * Whether the map shares its layout with every map of its shape [s] (exactly its entries), and may go on sharing
     * those of the shape it moves to.
     */
    private fun sharesAlong(s: Shape): Boolean {
        val l = layout
        return l.shared && s.shared && l.used == s.size && l.used < MAX_LAYOUT
    }

    /**
     * Appends [key] ([attrs], [value]) moving to shared shape [next], whose layout ([Shape.layout], made here for the
     * first map) replaces the map's: a map made property by property owns its values only, as a literal's does.
     */
    private fun addShared(next: Shape, key: Any, attrs: Int, value: Any?): Int {
        val l = next.layout ?: layoutAfter(next, key, attrs)
        val i = l.used - 1
        var vs = slots
        if (i == vs.size) {
            vs = vs.copyOf(maxOf(4, i * 2))
            slots = vs
        }
        vs[i] = value
        layout = l
        shape = next
        return i
    }

    private fun layoutAfter(next: Shape, key: Any, attrs: Int): Layout {
        val l = layout
        val i = l.used
        val n = i + 1
        val ks = l.keys.copyOf(n)
        val fs = l.flags.copyOf(n)
        val hs = l.hashes.copyOf(n)
        ks[i] = key
        fs[i] = attrs
        hs[i] = keyHash(key)
        val r = Layout(next, next, ks, fs, hs, n, l.hasIndexKeys || key is Int, true)
        next.layout = r
        return r
    }

    /** The map's own layout, a copy of the shared one from here on, before it is changed. */
    private fun own(): Layout {
        var l = layout
        if (l.shared) {
            l = l.copy(l.keys.size)
            layout = l
        }
        return l
    }

    /** Changes the attribute flags of entry [i]. */
    fun setFlags(i: Int, f: Int) {
        if (layout.flags[i] == f) return
        own().flags[i] = f
        if (shape!!.cacheable) shape = Shape.unique()
    }

    /** Called after the owner's prototype changed: [newRoot] is the empty shape for the new (prototype, class). */
    fun reroot(newRoot: Shape?) {
        val s = shape!!
        if (!s.cacheable) return
        if (newRoot === Shape.UNCACHEABLE) {
            shape = newRoot
            return
        }
        if (newRoot == null || !s.shared || !newRoot.shared) {
            shape = Shape.unique()
            return
        }
        val l = layout
        var t: Shape = newRoot
        for (i in 0 until l.used) {
            t = t.append(l.keys[i]!!, l.flags[i])
            if (!t.shared) break
        }
        shape = t
    }

    private fun append(key: Any, value: Any?, attrs: Int): Int {
        if (layout.used == layout.keys.size) grow()
        val l = own()
        val i = l.used++
        l.keys[i] = key
        slots[i] = value
        l.flags[i] = attrs
        l.hashes[i] = keyHash(key)
        l.count++
        if (key is Int) l.hasIndexKeys = true
        val idx = l.index
        if (idx != null) {
            if (l.used * 2 > idx.size) rebuildIndex(l, idx.size * 2)
            else if (insertIndex(l, idx, key, i) && !l.seeded) {
                l.seeded = true
                rebuildIndex(l, idx.size)
            }
        } else if (l.used > 8) rebuildIndex(l, 32)
        return i
    }

    /** Returns whether the key's place was more than [MAX_PROBES] from where it starts. */
    private fun insertIndex(l: Layout, idx: IntArray, key: Any, entry: Int): Boolean {
        val mask = idx.size - 1
        val h0 = slot(l, key) and mask
        var h = h0
        while (idx[h] != 0) h = (h + 1) and mask
        idx[h] = entry + 1
        return ((h - h0) and mask) > MAX_PROBES
    }

    private fun rebuildIndex(l: Layout, size: Int) {
        var sz = size
        while (sz < l.used * 2) sz *= 2
        var idx = IntArray(sz)
        var far = false
        for (i in 0 until l.used) {
            val k = l.keys[i]
            if (k !== Deleted && insertIndex(l, idx, k!!, i)) far = true
        }
        if (far && !l.seeded) {
            l.seeded = true
            idx = IntArray(sz)
            for (i in 0 until l.used) {
                val k = l.keys[i]
                if (k !== Deleted) insertIndex(l, idx, k!!, i)
            }
        }
        l.index = idx
    }

    /** Room for another entry, in a layout of the map's own. */
    private fun grow() {
        val l = layout
        if (l.count < l.used && l.count <= l.used / 2) {
            compact(own())
            if (layout.used < layout.keys.size) return
        }
        val n = maxOf(4, l.keys.size * 2, slots.size)
        slots = slots.copyOf(n)
        if (l.shared) layout = l.copy(n)
        else {
            l.flags = l.flags.copyOf(n)
            l.hashes = l.hashes.copyOf(n)
            l.keys = l.keys.copyOf(n)
        }
    }

    private fun compact(l: Layout) {
        var j = 0
        for (i in 0 until l.used) {
            val k = l.keys[i]
            if (k !== Deleted) {
                l.keys[j] = k
                slots[j] = slots[i]
                l.flags[j] = l.flags[i]
                l.hashes[j] = l.hashes[i]
                j++
            }
        }
        for (i in j until l.used) {
            l.keys[i] = null; slots[i] = null
        }
        l.used = j
        if (shape!!.cacheable) shape = Shape.unique()
        if (l.index != null) {
            if (l.used > 8) rebuildIndex(l, 32) else l.index = null
        }
    }

    fun removeAt(i: Int) {
        val l = own()
        if (shape!!.cacheable) shape = Shape.unique()
        l.keys[i] = Deleted
        slots[i] = null
        l.count--
        if (l.count == 0) {
            for (j in 0 until l.used) { l.keys[j] = null; slots[j] = null }
            l.used = 0
            l.index = null
        }
    }

    fun isLive(i: Int): Boolean = layout.keys[i] !== Deleted

    inline fun forEachLive(f: (Int) -> Unit) {
        for (i in 0 until used) if (isLive(i)) f(i)
    }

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
                (o as PropertyMap).cells = true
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
            return Layout(root, s, ks, fs, hs, ks.size, hasIndex, true)
        }

        /**
         * The layout of a map without entries yet whose shape is a shared one: it goes on to those of the shapes it moves
         * to ([addShared]).
         */
        private val NO_ENTRIES = Layout(null, null, arrayOfNulls(0), IntArray(0), IntArray(0), 0, false, true)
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
