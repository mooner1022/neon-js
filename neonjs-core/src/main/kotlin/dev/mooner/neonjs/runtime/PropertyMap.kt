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
 * JSSymbol, or a private name of a class ([dev.mooner.neonjs.vm.PrivateName]: a private element, which is no property and
 * which whatever lists the keys leaves out). What the entries are, but for their values, is the shape's ([Shape.layout]).
 *
 * Every object is its own map ([JSObject] extends this), and holds the values of its first [INLINE] properties itself,
 * so that an object of a few properties is one allocation; one without properties has no map yet ([shape] null,
 * [JSObject.props] null).
 */
abstract class PropertyMap {
    /**
     * Structure token for inline caches (see [Shape]) and what the entries are; null while the object has no map.
     * Changes on every structural modification; value writes keep it. Structural changes must therefore only happen
     * through this class's methods (and where the optimizing tier's code adds a property, which does what
     * [addTransition] does).
     */
    @JvmField var shape: Shape? = null

    /**
     * The values of the entries 0 to 3, but for a [NumberCell]: read through [at] only (and by the optimizing tier's
     * slot instructions, which know the cells). A value written replaces a cell as any other value.
     */
    @JvmField var s0: Any? = null
    @JvmField var s1: Any? = null
    @JvmField var s2: Any? = null
    @JvmField var s3: Any? = null

    /** The values of the entries from [INLINE] on, as [s0]; null while there are none. */
    @JvmField var more: Array<Any?>? = null

    /** The bits of [JSObject]'s companion. */
    @JvmField var special = 0

    private val layout: Layout get() = shape!!.layout!!

    /** The entries' keys (of the first [used]; some deleted: [isLive]) and attributes, to be read only. */
    val keys: Array<Any?> get() = layout.keys
    val flags: IntArray get() = layout.flags

    /** Number of used entry slots, including deleted ones. */
    val used: Int get() {
        val s = shape!!
        return if (s.shared) s.size else s.layout!!.used
    }

    /** Number of live entries. */
    val count: Int get() {
        val s = shape!!
        return if (s.shared) s.size else s.layout!!.count
    }

    /** True once an Int key was ever added (to speed up ownKeys ordering). */
    val hasIndexKeys: Boolean get() {
        val s = shape!!
        return if (s.shared) s.hasIndexKeys else s.layout!!.hasIndexKeys
    }

    /** Whether a slot ever held a [NumberCell] (few maps' do, and reading this costs less than the value's class). */
    val cells: Boolean get() = special and JSObject.CELLS != 0

    /** The value of entry [i]. */
    fun at(i: Int): Any? {
        val v = slot(i)
        return if (special and JSObject.CELLS != 0 && v is NumberCell) number(i, v) else v
    }

    /** What entry [i]'s slot holds: its value or a [NumberCell]. */
    fun slot(i: Int): Any? =
        // (compared in halves: as a `when` of five it was 10% of an inline cache's read on ART)
        if (i >= INLINE) more!![i - INLINE]
        else if (i < 2) { if (i == 0) s0 else s1 }
        else if (i == 2) s2 else s3

    /** Writes the value of entry [i]. */
    fun put(i: Int, v: Any?) {
        if (special and JSObject.WATCHED != 0) changed()
        if (i >= INLINE) {
            if (i == INLINE && more === LAZY_MORE) more = arrayOfNulls(1)
            more!![i - INLINE] = v
        } else if (i < 2) { if (i == 0) s0 = v else s1 = v }
        else if (i == 2) s2 = v else s3 = v
    }

    /** Writes the value of entry [i], about to be added as one of layout [l]'s. */
    private fun putNew(i: Int, v: Any?, l: Layout) {
        if (i >= INLINE) {
            val m = more
            if (m == null || i - INLINE >= m.size) more = grown(m, i - INLINE, l)
        }
        put(i, v)
    }

    /** Room for value [k] of [more], past those [m] has: where other objects went on in layout [l], as many as they have. */
    private fun grown(m: Array<Any?>?, k: Int, l: Layout): Array<Any?> {
        val known = l.used - INLINE
        val n = if (known > k + 1) minOf(known, k * 2 + 12) else maxOf(4, k * 2)
        return m?.copyOf(n) ?: arrayOfNulls(n)
    }

    fun find(key: Any): Int {
        val s = shape!!
        val l = s.layout!!
        return l.find(key, if (s.shared) s.size else l.used)
    }

    /** [find] of the array index [key], for which no box is made. */
    fun findIndex(key: Int): Int {
        val s = shape!!
        val l = s.layout!!
        return l.findIndex(key, if (s.shared) s.size else l.used)
    }

    /** Starts the map of an object without one, whose empty shape is [root] (null: a map of a shape of its own). */
    protected fun start(root: Shape?) {
        shape = when {
            root == null -> Shape.unique(Layout(4))
            root.cacheable -> root
            else -> Shape.uncacheable(Layout(4))
        }
    }

    /** Gives an object without a map an empty one of shape [root], no property in it. */
    internal fun startEmpty(root: Shape) {
        shape = root
    }

    /** Gives an object without a map all the properties of shared shape [s] (of its root's tree), with [values]. */
    fun start(s: Shape, values: Array<Any?>) = start(s, values, 0)

    /** [start] with the values from [from] on in [values]. */
    fun start(s: Shape, values: Array<Any?>, from: Int) {
        val n = s.size
        if (n > INLINE) more = values.copyOfRange(from + INLINE, from + n)
        if (n > 3) s3 = values[from + 3]
        if (n > 2) s2 = values[from + 2]
        if (n > 1) s1 = values[from + 1]
        if (n > 0) s0 = values[from]
        shape = s
    }

    /** Moves on to shared shape [next], reached from this one's by appending the keys of [values] in order. */
    fun addAll(next: Shape, values: Array<Any?>) {
        val from = next.size - values.size
        if (from == 0) return start(next, values)
        if (next.size > INLINE) {
            val m = more
            val n = next.size - INLINE
            if (m == null || m.size < n) more = grown(m, n - 1, next.layout!!)
        }
        for (i in values.indices) put(from + i, values[i])
        shape = next
    }

    /**
     * Gives an object without a map the properties of shared shape [s] (of its root's tree), without their values: the
     * caller [put]s each before anything else sees the object.
     */
    fun startUnset(s: Shape) {
        if (s.size > INLINE) more = arrayOfNulls(s.size - INLINE)
        shape = s
    }

    /**
     * Gives an object without a map the keys, attributes and values of [from], and its shape: for an object of the same
     * prototype and class (Shape's invariant), as an object spread of a plain object into a new one makes (`{...o}`: the
     * properties defined one by one took the keys' list, a descriptor each and a transition each). False where the shape
     * is not a shared one (a map with deleted entries, or too large: the general steps).
     */
    fun startAs(from: PropertyMap): Boolean {
        val s = from.shape!!
        if (!s.shared) return false
        s0 = from.s0
        s1 = from.s1
        s2 = from.s2
        s3 = from.s3
        val m = from.more
        if (m != null) more = m.copyOf(maxOf(0, s.size - INLINE))
        if (from.cells) {
            // (a cell belongs to one slot)
            for (i in 0 until s.size) {
                val v = slot(i)
                if (v is NumberCell) put(i, if (v === LAZY) from.at(i) else Ops.num(v.value))
            }
        }
        shape = s
        return true
    }

    /** Adds a new entry (caller guarantees the key is absent). Returns entry index. */
    fun add(key: Any, value: Any?, attrs: Int): Int {
        val s = shape!!
        if (s.shared) {
            val next = s.append(key, attrs)
            if (next != null) {
                addTransition(next, value)
                return s.size
            }
        }
        val l = own()
        if (l.isSparse()) compact(l)
        val i = l.used
        putNew(i, value, l)
        l.add(key, attrs)
        restructured(l)
        return i
    }

    /**
     * Appends [next].key with [next].attrs where [next] is the transition of the current (shared) shape for that key,
     * as computed earlier by an inline cache. Equivalent to [add].
     */
    fun addTransition(next: Shape, value: Any?) {
        putNew(next.size - 1, value, next.layout!!)
        shape = next
    }

    /** The map's own layout, a copy of the shared one where it has none, to be changed and then passed to [restructured]. */
    private fun own(): Layout {
        val s = shape!!
        val l = s.layout!!
        return if (s.shared) l.copy(s.size, maxOf(4, s.size + (s.size shr 1)))
        else if (l.common) l.copy(l.used, maxOf(4, l.used + (l.used shr 1)))
        else l
    }

    /**
     * From here to [settle] the map's properties are defined without a shape for each: nothing has a cache of an object
     * of a realm that is being set up. (Each prototype's shapes, one to a property, were a quarter of what a context
     * keeps, and no other object ever had them.)
     */
    internal fun build() {
        shape = Shape.uncacheable(if (shape == null) Layout(8) else own())
    }

    /** The map has the properties it starts with: a shape of its own, the layout of every realm's object that has the same. */
    internal fun settle() {
        val s = shape!!
        if (s.cacheable) return
        if (count != used) compact(s.layout!!)
        val l = Layout.common(s.layout!!)
        val m = more
        if (m != null && m.size > l.used - INLINE) more = m.copyOf(maxOf(0, l.used - INLINE))
        shape = Shape.unique(l)
    }

    /** Defines [key], of a map in [build], as what [def] makes when it is read. */
    internal fun defineLater(key: Any, def: NativeDef, attrs: Int) {
        var i = find(key)
        if (i >= 0) {
            setFlags(i, attrs)
            put(i, LAZY)
        } else i = add(key, LAZY, attrs)
        layout.define(i, def)
        special = special or JSObject.CELLS
    }

    /** What makes the value of entry [i], which holds [LAZY]. */
    protected fun definition(i: Int): NativeDef = layout.natives!![i]!!

    /** Writes [v], entry [i]'s value all along, in place of the [LAZY] there: no change of the property ([put]). */
    protected fun made(i: Int, v: Any) {
        if (i >= INLINE) more!![i - INLINE] = v
        else if (i == 0) s0 = v
        else if (i == 1) s1 = v
        else if (i == 2) s2 = v
        else s3 = v
    }

    /** After a change to the map's structure, now [l]'s: no cache of the shape before holds of it. */
    private fun restructured(l: Layout) {
        val s = shape!!
        if (s.cacheable) shape = fresh(l)
        if (s.watch != null) changed()
    }

    /** A shape of this map's own, of layout [l]. */
    private fun fresh(l: Layout): Shape = Shape.unique(l).also { it.watch = shape!!.watch }

    /**
     * From here on [array], a realm's Array.prototype, is told of every change of this object's properties: it loses what
     * was found out of its arrays ([PlainArrays]). A map watched has a shape of its own, and caches have no writes of it
     * (PropCache.buildPut): each comes by [put], [restructured] or [reroot].
     */
    fun watch(array: java.lang.ref.WeakReference<JSObject>) {
        if (special and JSObject.WATCHED != 0) return
        val s = shape!!
        shape = Shape.unique(if (s.shared) own() else s.layout!!).also { it.watch = array }
        special = special or JSObject.WATCHED
    }

    private fun changed() {
        val a = shape!!.watch?.get() ?: return
        a.special = a.special and (JSObject.INTACT or JSObject.BROKEN).inv()
    }

    /** Changes the attribute flags of entry [i]. */
    fun setFlags(i: Int, f: Int) {
        if (layout.flags[i] == f) return
        val l = own()
        l.flags[i] = f
        restructured(l)
    }

    /**
     * Makes every property (but private names, which are none) one that cannot be deleted, redefined or, a data property,
     * written, as Object.freeze does. [root]: the empty shape of the owner's (prototype, class), whose tree gives objects
     * frozen alike one shape. (A definition each took 100 ns a property on ART, and left every frozen object a shape of
     * its own: reading one was a cache miss at every site that saw a few.)
     */
    fun freeze(root: Shape?) {
        val s = shape!!
        val shared = s.shared && root != null && root.cacheable
        if (shared) {
            var f = s.frozen
            if (f == null) {
                val l = s.layout!!
                f = root
                for (i in 0 until s.size) f = f?.append(l.keys[i]!!, frozen(l.keys[i]!!, l.flags[i]))
                s.frozen = f
            }
            if (f != null) {
                shape = f
                return
            }
        }
        for (i in 0 until used) if (isLive(i)) {
            val l = layout
            setFlags(i, frozen(l.keys[i]!!, l.flags[i]))
        }
    }

    private fun frozen(key: Any, f: Int): Int =
        if (key is dev.mooner.neonjs.vm.PrivateName) f else if (f and Attr.ACCESSOR != 0) f and Attr.CONFIGURABLE.inv()
        else f and (Attr.CONFIGURABLE or Attr.WRITABLE).inv()

    /** Called after the owner's prototype changed: [newRoot] is the empty shape for the new (prototype, class). */
    fun reroot(newRoot: Shape?) {
        val s = shape!!
        if (!s.cacheable) return
        if (s.watch != null) changed()
        if (newRoot != null && !newRoot.cacheable) {
            shape = Shape.uncacheable(own())
            return
        }
        if (newRoot != null && s.shared) {
            val l = s.layout!!
            var t: Shape? = newRoot
            for (i in 0 until s.size) t = t?.append(l.keys[i]!!, l.flags[i])
            if (t != null) {
                shape = t
                return
            }
        }
        shape = fresh(own())
    }

    private fun compact(l: Layout) {
        val before = l.used
        // (a value made when read is made for its key's place: lazyValue)
        if (cells && l.natives == null) for (i in 0 until before) if (slot(i) === LAZY) at(i)
        l.compact { i, j -> put(j, slot(i)) }
        for (i in l.used until before) put(i, null)
    }

    fun removeAt(i: Int) {
        val l = own()
        val before = l.used
        l.remove(i)
        restructured(l)
        put(i, null)
        if (l.used == 0) for (j in 0 until before) put(j, null)
    }

    fun isLive(i: Int): Boolean = layout.isLive(i)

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

    /**
     * The value of entry [i], whose slot holds [LAZY], made now: the slot holds it from then on. For an object of a class
     * that starts with such a slot (a closure's `prototype`, a builtin object's functions).
     */
    protected open fun lazyValue(i: Int): Any = throw IllegalStateException()

    /** Entry [i], whose slot holds cell [c], read as a value. */
    private fun number(i: Int, c: NumberCell): Any {
        if (c === LAZY) return lazyValue(i)
        val v = Ops.num(c.value)
        put(i, v)
        return v
    }

    /** Writes the number [d] to entry [i]: into its slot's cell, which it gets when it held a number before. */
    fun putNumber(i: Int, d: Double) {
        val v = slot(i)
        if (v is NumberCell && v !== LAZY) v.value = d else newNumber(i, d, v)
    }

    // (apart, so that ART inlines putNumber and at into their callers)
    private fun newNumber(i: Int, d: Double, before: Any?) {
        if (CELLS && before is Double) {
            special = special or JSObject.CELLS
            put(i, NumberCell(d))
        } else put(i, Ops.num(d))
    }

    companion object {
        /** The entries whose values the object itself holds ([s0] to [s3]). */
        const val INLINE = 4

        /** `-Dneonjs.jit.numberCells=false`: every number written is a box. */
        @JvmField val CELLS = System.getProperty("neonjs.jit.numberCells") != "false"

        /**
         * In a slot, for a value nothing has read yet, which the object then makes ([lazyValue]): what tells a slot's
         * value from what it holds ([at], and the optimizing tier's reads) is the test for a cell, so this costs no
         * other. No number cell of any slot: never written. The optimizing tier takes no cell of a closure's `prototype`
         * (IrBuilder.lazySlot), and has none of a builtin object's functions: its shape is its own, and what the tier
         * knows of a slot of it was read or written before, which this never is again.
         */
        @JvmField val LAZY = NumberCell(Double.NaN)

        /** [more] of an object whose entry [INLINE] is [LAZY] and its last: one for all, never written ([put]). */
        @JvmField val LAZY_MORE = arrayOf<Any?>(LAZY)

        /**
         * [at] for compiled code, which saw a cell in entry [i]'s slot of [o] (or in an array of its slots it read before:
         * [LAZY_MORE], where the value may have been made since).
         */
        @JvmStatic
        fun cellAt(o: PropertyMap, i: Int): Any? = o.slot(i).let { if (it is NumberCell) o.number(i, it) else it }

        /** The number in entry [i]'s cell, which stays there: for code that holds the cell. */
        @JvmStatic
        fun cellValueAt(o: PropertyMap, i: Int): Any? = o.slot(i).let { if (it !is NumberCell) it else if (it === LAZY) o.lazyValue(i) else Ops.num(it.value) }

        /** A cell for entry [i] of [o] in place of the box it holds, or null where it holds no number. */
        @JvmStatic
        fun makeCell(o: PropertyMap, i: Int): Any? {
            val v = o.slot(i) as? Double ?: return null
            o.special = o.special or JSObject.CELLS
            return NumberCell(v).also { o.put(i, it) }
        }

        /** [putNumber] for compiled code, the first slots each without a choice. */
        @JvmStatic
        fun putNumberAt(o: PropertyMap, d: Double, i: Int) = o.putNumber(i, d)

        @JvmStatic
        fun putNumber0(o: PropertyMap, d: Double) {
            val v = o.s0
            if (v is NumberCell && v !== LAZY) v.value = d else o.newNumber(0, d, v)
        }

        @JvmStatic
        fun putNumber1(o: PropertyMap, d: Double) {
            val v = o.s1
            if (v is NumberCell && v !== LAZY) v.value = d else o.newNumber(1, d, v)
        }

        @JvmStatic
        fun putNumber2(o: PropertyMap, d: Double) {
            val v = o.s2
            if (v is NumberCell && v !== LAZY) v.value = d else o.newNumber(2, d, v)
        }

        @JvmStatic
        fun putNumber3(o: PropertyMap, d: Double) {
            val v = o.s3
            if (v is NumberCell && v !== LAZY) v.value = d else o.newNumber(3, d, v)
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
