package dev.mooner.neonjs.runtime

/**
 * Array exotic object. Elements live in [dense] (with [Hole] for missing entries, all with default attributes)
 * until an element with non-default attributes or a very sparse write occurs, after which all indexed elements are
 * stored as Int keys in [props] ([sparse] mode).
 */
class JSArray(proto: JSObject?, capacity: Int = 0) : JSObject(proto) {
    /** The elements as they lie, boxed: none while [nums] has them. For this class and compiled code; others read [dense]. */
    @JvmField var elems: Array<Any?> = if (capacity == 0) EMPTY else arrayOfNulls(capacity)
    /**
     * The elements of an array of numbers alone, without a hole, unboxed: the first [denseLen] of it; null: [elems] has them.
     * Only what stores numbers it has no box of (the optimizing tier's code) keeps an array so ([unbox]); one that is given
     * something else, or read by code that takes its elements as they lie ([dense]), has boxes again ([box]).
     */
    @JvmField var nums: DoubleArray? = null
    @JvmField var denseLen = 0
    /** How many of [nums] were read by code that takes a box for each ([boxedAt]). */
    private var boxings = 0
    /** The elements in an array of boxes, which native code may read and write until it runs other code. */
    var dense: Array<Any?>
        get() {
            if (nums != null) box()
            return elems
        }
        set(d) {
            nums = null
            elems = d
        }
    @JvmField var length: Long = 0
    var lengthWritable: Boolean
        get() = special and LENGTH_FIXED == 0
        set(b) { special = if (b) special and LENGTH_FIXED.inv() else special or LENGTH_FIXED }

    /** Whether the elements are in [props]: [dense] is empty then. */
    var sparse: Boolean
        get() = special and SPARSE != 0
        private set(b) { special = if (b) special or SPARSE else special and SPARSE.inv() }

    init {
        special = special or EXOTIC_OWN
    }

    companion object {
        /** `-Dneonjs.jit.eagerUnbox=true`: [wanted] at once, to test it. */
        private val EAGER = System.getProperty("neonjs.jit.eagerUnbox") == "true"

        private val EMPTY = arrayOfNulls<Any?>(0)
        const val MAX_LENGTH = 4294967295L

        /** Whether [p], an array or an ordinary object, and its prototypes have no property [key], a number's that is no index. */
        fun absentIn(p: JSObject?, key: Any): Boolean {
            var o = p
            while (o != null) {
                if (o !is JSArray && o.special and (EXOTIC_OWN or SPECIAL_GET or SPECIAL_HAS) != 0 || (o.props?.find(key) ?: -1) >= 0) return false
                o = o.proto
            }
            return true
        }

        /** The longest array whose elements all get their room at the first one. */
        private const val FIRST_MOST = 1024L

        /** The room an array without elements gets for its first. */
        const val FIRST_ROOM = 8

        /** How much room is made for elements where [size] is full. */
        fun roomAfter(size: Int): Int = if (size < 64) maxOf(FIRST_ROOM, size * 2) else size + (size shr 1) + 1

        @JvmStatic
        fun of(proto: JSObject?, values: Array<Any?>): JSArray {
            val a = JSArray(proto)
            a.elems = values
            a.denseLen = values.size
            a.length = values.size.toLong()
            return a
        }

        @JvmStatic
        fun of(realm: Realm, values: List<Any?>): JSArray = of(realm.arrayPrototype, values.toTypedArray())
    }

    override val className: String get() = "Array"

    // ------------------------------------------------------------------ numbers without boxes

    /** The element at [i], one of the first [denseLen]: a [Hole] as it is. */
    fun denseAt(i: Int): Any? {
        val n = nums
        return if (n != null) Ops.num(n[i]) else elems[i]
    }

    /**
     * [denseAt] for code that reads elements one by one, each in a box: where it has read as many as there are, all are
     * boxed at last. Not for what compiled code takes for only a read ([dense]).
     */
    fun boxedAt(i: Int): Any? {
        val n = nums ?: return elems[i]
        if (++boxings <= denseLen) return Ops.num(n[i])
        box()
        return elems[i]
    }

    /** The elements [from] until [to], of the first [denseLen], in a new array. */
    fun boxes(from: Int, to: Int): Array<Any?> {
        val n = nums ?: return copy(elems, from, to)
        val d = arrayOfNulls<Any?>(to - from)
        for (i in d.indices) d[i] = Ops.num(n[from + i])
        return d
    }

    /** A new array of the elements [from] until [to], of the first [denseLen], with prototype [proto]. */
    fun part(proto: JSObject?, from: Int, to: Int): JSArray {
        val n = nums ?: return of(proto, if (from == to) EMPTY else copy(elems, from, to))
        val a = JSArray(proto)
        if (from == to) return a
        a.nums = n.copyOfRange(from, to)
        a.denseLen = to - from
        a.length = (to - from).toLong()
        return a
    }

    /** (Arrays.copyOfRange makes the array by its class: on ART half as long again) */
    private fun copy(a: Array<Any?>, from: Int, to: Int): Array<Any?> {
        val r = arrayOfNulls<Any?>(to - from)
        System.arraycopy(a, from, r, 0, to - from)
        return r
    }

    /** A new array of the elements of this one, then those of [b], all of which are in their stores; holes stay holes. */
    fun joined(proto: JSObject?, b: JSArray): JSArray {
        val n = denseLen
        val m = n + b.denseLen
        if (m >= 8192) Agent.current.get()?.reserveAllocation(m * 8L)
        if (nums == null && b.nums == null) {
            val r = arrayOfNulls<Any?>(m)
            System.arraycopy(elems, 0, r, 0, n)
            System.arraycopy(b.elems, 0, r, n, m - n)
            return of(proto, r)
        }
        val r = JSArray(proto)
        r.appendAll(this)
        r.appendAll(b)
        return r
    }

    /** Makes the holes among the elements of this array, which is new, undefined. */
    fun fillHoles() {
        if (nums != null) return
        val d = elems
        for (i in 0 until denseLen) if (d[i] === Hole) d[i] = Undefined
    }

    /** Whether there is a hole among the elements [from] until [to], of the first [denseLen]. */
    fun holesIn(from: Int, to: Int): Boolean {
        if (nums != null) return false
        val d = elems
        for (i in from until to) if (d[i] === Hole) return true
        return false
    }

    /** Writes [v] at [i], one of the first [denseLen]. */
    fun putDense(i: Int, v: Any?) {
        val n = nums
        if (n != null) {
            if (v is Double) {
                n[i] = v
                return
            }
            box(true)
        }
        elems[i] = v
    }

    /** The elements in boxes; [forGood] where one is to be no number, or else the fourth time: each costs as much as there are. */
    private fun box(forGood: Boolean = false) {
        val n = nums!!
        val m = denseLen
        if (m >= 8192) Agent.current.get()?.reserveAllocation(m * 24L)
        val d = arrayOfNulls<Any?>(m)
        for (i in 0 until m) d[i] = Ops.num(n[i])
        elems = d
        nums = null
        boxings = 0
        special = if (forGood || special and 3 * REBOXED == 3 * REBOXED) special or BOXED else special + REBOXED
    }

    /**
     * Moves the elements to [nums] where all are numbers, a few times at most in the life of an array ([box]), so that its
     * cost is that of making it. Returns [nums]. The boxes' old place is emptied: compiled code that still has it finds
     * holes there, and leaves.
     */
    fun unbox(): DoubleArray? = unbox(elems.size)

    /** [unbox] into an array with room for [room] elements. */
    private fun unbox(room: Int): DoubleArray? {
        val had = nums
        if (had != null || special and (SPARSE or BOXED) != 0) return had
        val d = elems
        val m = denseLen
        for (i in 0 until m) if (d[i] !is Double) {
            special = special or BOXED
            return null
        }
        if (room >= 8192) Agent.current.get()?.reserveAllocation(room * 8L)
        val n = DoubleArray(room)
        for (i in 0 until m) n[i] = d[i] as Double
        java.util.Arrays.fill(d, 0, m, Hole)
        boxings = 0
        elems = EMPTY
        nums = n
        return n
    }

    /**
     * [unbox] for code that has numbers to store, again and again: an array that has its elements in boxes for good is
     * looked at once more after it was asked twice for each element. That pays for moving them there and back, and for the
     * look, and an array that lives long is not held to what it was while its program started.
     */
    fun wanted(): DoubleArray? {
        val had = nums
        if (had != null) return had
        // ([boxings] counts something else while they are unboxed)
        if (++boxings / 2 <= denseLen + 8 && !EAGER || special and SPARSE != 0) return null
        boxings = 0
        special = special and (BOXED or 3 * REBOXED).inv()
        return unbox()
    }

    /** [pushInit] of a number without a box: an array without elements has them unboxed, one that is full from here on. */
    fun pushNumber(v: Double, room: ArrayRoom? = null) {
        if (nums == null) {
            if (denseLen == 0 && special and BOXED == 0) {
                nums = DoubleArray(if (elems.size == 0) moreRoom(0, room) else elems.size)
                elems = EMPTY
            } else if ((if (denseLen == elems.size) unbox(moreRoom(denseLen, room)) else wanted()) == null) return pushInit(Ops.num(v), room)
        }
        appendNumber(v, room)
        length = denseLen.toLong()
    }

    private fun appendNumber(v: Double, room: ArrayRoom?) {
        var n = nums!!
        if (denseLen == n.size) {
            n = n.copyOf(moreRoom(n.size, room))
            nums = n
        }
        n[denseLen++] = v
    }

    /** How much room is made for elements where [size] is full, in an array made at the place [room] is of. */
    private fun moreRoom(size: Int, room: ArrayRoom?): Int {
        // (the first of an array made with a length, `new Array(n)`: the rest are likely to follow)
        if (size == 0 && length in 1..FIRST_MOST) return length.toInt()
        if (room != null) {
            // (the first, or the first after those of a literal)
            if (size < FIRST_ROOM) return maxOf(room.first(), if (size < FIRST_ROOM / 2) FIRST_ROOM else 2 * FIRST_ROOM)
            room.outgrew(size)
        }
        return roomAfter(size)
    }

    /**
     * [trySetIndexFast] of a number without a box. One that goes past the end where there is no more room takes the elements
     * out of their boxes as they are moved, an array's first with them.
     */
    fun trySetNumber(i: Int, v: Double, room: ArrayRoom? = null): Boolean {
        val n = nums
        if (n != null) {
            if (i < denseLen) {
                n[i] = v
                return true
            }
            // (one after another, where there is room: without the calls [setNumber] makes, which ART makes each)
            if (i == denseLen && i < n.size && special and (SPECIAL_ALL or LENGTH_FIXED or NOT_EXTENSIBLE or SPARSE) == EXOTIC_OWN && plainPrototypes()) {
                n[i] = v
                denseLen = i + 1
                if (i >= length) length = i + 1L
                return true
            }
        }
        return setNumber(i, v, room)
    }

    /**
     * `a[i] = v` of an [appendable] array where [i] is one of its elements or the next after them (compiled code's
     * JsIr.ELEM_NEXT, which does the most common of it in place); false: another store, and nothing done.
     */
    fun putNext(i: Int, v: Any?, room: ArrayRoom?): Boolean = i >= 0 && i <= denseLen && trySetIndexFast(i, v, room)
    fun putNext(i: Int, v: Double, room: ArrayRoom?): Boolean = i >= 0 && i <= denseLen && trySetNumber(i, v, room)

    private fun setNumber(i: Int, v: Double, room: ArrayRoom?): Boolean {
        nums ?: (if (i == denseLen && i == elems.size) unbox(moreRoom(i, room)) else null) ?: return trySetIndexFast(i, Ops.num(v), room)
        if (i != denseLen || !extensible || !lengthWritable || !protoChainClean()) return false
        appendNumber(v, room)
        if (denseLen.toLong() > length) length = denseLen.toLong()
        return true
    }

    // ------------------------------------------------------------------ fast paths

    /**
     * True if no object on the prototype chain has indexed properties or exotic behaviour. An array there (Array.prototype
     * is one) is exotic only through its elements and `length`: it qualifies without elements.
     */
    fun protoChainClean(): Boolean = plainPrototypes() || cleanChain()

    /** [protoChainClean] of an array whose prototypes are Array.prototype and Object.prototype, without a call: ART makes each. */
    @Suppress("NOTHING_TO_INLINE")
    private inline fun plainPrototypes(): Boolean {
        val p = proto
        if (p != null && p.special and (JSObject.INTACT or SPARSE) == JSObject.INTACT) return p.cast<JSArray>().denseLen == 0
        if (p is JSArray && p.special and (SPECIAL_GET or SPECIAL_SET or SPECIAL_HAS or SPARSE) == 0 && p.denseLen == 0) {
            val q = p.proto
            if (q != null && q.proto == null && q.special and SPECIAL_ALL == 0) {
                val s = p.shape
                val t = q.shape
                return s != null && t != null && !(if (s.shared) s.hasIndexKeys else s.layout!!.hasIndexKeys) &&
                    !(if (t.shared) t.hasIndexKeys else t.layout!!.hasIndexKeys)
            }
        }
        return false
    }

    /** Whether reading [i] gives undefined and does nothing else: no element of this array, nor of a prototype. */
    fun absentAt(i: Int): Boolean {
        if (sparse) return false
        if (i < 0) return absentIn(this, PK.fromString(i.toString()))
        return (i >= denseLen || nums == null && elems[i] === Hole) && protoChainClean()
    }

    private fun cleanChain(): Boolean {
        var p = proto
        while (p != null) {
            if (p is JSArray) {
                if (p.special and (SPECIAL_GET or SPECIAL_SET or SPECIAL_HAS) != 0 || p.sparse || p.denseLen != 0) return false
            } else if (p.special and SPECIAL_ALL != 0) return false
            val pm = p.props
            if (pm != null && pm.hasIndexKeys) return false
            p = p.proto
        }
        return true
    }

    /** Whether elements may be pushed to it and popped as they lie: writable, extensible, and no prototype has a say in it. */
    fun appendable(): Boolean {
        if (special and (SPECIAL_ALL or LENGTH_FIXED or NOT_EXTENSIBLE or SPARSE) != EXOTIC_OWN) return false
        return plainPrototypes() || cleanChain()
    }

    fun getIndexFast(i: Int): Any? {
        if (!sparse && i < denseLen) {
            val v = boxedAt(i)
            if (v !== Hole) return v
        }
        return get(i, this)
    }

    /** Direct element store; returns false if the slow path must be used. */
    fun trySetIndexFast(i: Int, v: Any?, room: ArrayRoom? = null): Boolean {
        if (sparse) return false
        if (i < denseLen) {
            if (nums != null) {
                putDense(i, v)
                return true
            }
            if (elems[i] !== Hole) {
                elems[i] = v
                return true
            }
            if (!extensible || !protoChainClean()) return false
            elems[i] = v
            return true
        }
        if (i == denseLen && extensible && lengthWritable && protoChainClean()) {
            appendDense(v, room)
            if (denseLen.toLong() > length) length = denseLen.toLong()
            return true
        }
        return false
    }

    /**
     * CreateDataProperty(this, [i], [v]) without a property descriptor: 1 (defined), 0 (refused) or -1 (not decided
     * here: sparse arrays, keys past the dense end). The same steps as [defineOwnProperty] with a writable,
     * enumerable, configurable data descriptor, taken on the current state, so a callback that changed the array
     * since the last call (froze it, made it sparse, set its length read-only) is seen.
     */
    internal fun createIndexFast(i: Int, v: Any?): Int {
        if (sparse || i < 0) return -1
        if (i >= length && !lengthWritable) return 0
        if (i < denseLen && !isHole(i)) {
            // dense elements are all writable, enumerable and configurable (others make the array sparse)
            putDense(i, v)
        } else {
            if (!extensible) return 0
            if (i < denseLen) elems[i] = v
            else if (i == denseLen) appendDense(v)
            else return -1
        }
        if (i >= length) length = i + 1L
        return 1
    }

    /** Whether there is a hole at [i], one of the first [denseLen]. */
    fun isHole(i: Int): Boolean = nums == null && elems[i] === Hole

    private fun appendDense(v: Any?, room: ArrayRoom? = null) {
        if (nums != null) {
            if (v is Double) return appendNumber(v, room)
            box(true)
        }
        val n = denseLen
        if (n == elems.size) {
            val d = arrayOfNulls<Any?>(moreRoom(n, room))
            System.arraycopy(elems, 0, d, 0, n)
            elems = d
        }
        elems[n] = v
        denseLen = n + 1
    }

    /** Pushes during array construction (literals, Array.from on fresh arrays). */
    fun pushInit(v: Any?, room: ArrayRoom? = null) {
        if (sparse) {
            val idx = length
            ensureProps().add(PK.fromIndex(idx), v, Attr.ALL)
            length = idx + 1
            return
        }
        if (denseLen.toLong() == length) {
            appendDense(v, room)
            length = denseLen.toLong()
        } else {
            defineOwnProperty(PK.fromIndex(length), PropertyDescriptor.data(v, Attr.ALL))
        }
    }

    fun pushHoleInit() {
        if (!sparse && denseLen.toLong() == length) {
            appendDense(Hole)
            length = denseLen.toLong()
        } else {
            length++
        }
    }

    // ------------------------------------------------------------------ elements moved at once, for the builtins

    /**
     * Whether an element that is not in [dense] is nowhere: no index property here or on the prototype chain, nothing
     * exotic about reading one. What a builtin reads of the elements is then [dense], a [Hole] an absent one.
     */
    fun onlyDense(): Boolean = special and SPECIAL_ALL == EXOTIC_OWN && !sparse && protoChainClean()

    /**
     * Whether the elements may be moved as they lie in [dense], holes included: the steps of the specification (Get and
     * Set, or HasProperty and Delete, of each) do the same and nothing can see them.
     */
    fun movable(): Boolean = length == denseLen.toLong() && extensible && onlyDense()

    /** Of a [movable] array whose length may change: [del] elements at [start] replaced by [items]' from [first] on. */
    fun replaceRange(start: Int, del: Int, items: Array<Any?>, first: Int) {
        val n = denseLen
        val ins = items.size - first
        val m = n - del + ins
        val d = dense
        if (m > d.size) {
            val size = m + (m shr 1) + 8
            if (size >= 8192) Agent.current.get()?.reserveAllocation(size * 8L)
            val to = arrayOfNulls<Any?>(size)
            System.arraycopy(d, 0, to, 0, start)
            System.arraycopy(d, start + del, to, start + ins, n - start - del)
            dense = to
        } else if (ins != del) {
            System.arraycopy(d, start + del, d, start + ins, n - start - del)
            if (m < n) java.util.Arrays.fill(d, m, n, null)
        }
        if (ins != 0) System.arraycopy(items, first, dense, start, ins)
        denseLen = m
        length = m.toLong()
    }

    /** The last element of a [movable] array whose length may change, that has one, no hole: taken from it. */
    fun takeLast(): Any? {
        val i = denseLen - 1
        val e = denseAt(i)
        if (nums == null) elems[i] = null
        denseLen = i
        length = i.toLong()
        return e
    }

    /** As [takeLast], the first element, the others moved. */
    fun takeFirst(): Any? {
        val m = denseLen - 1
        val e = denseAt(0)
        val n = nums
        if (n != null) System.arraycopy(n, 1, n, 0, m)
        else {
            System.arraycopy(elems, 1, elems, 0, m)
            elems[m] = null
        }
        denseLen = m
        length = m.toLong()
        return e
    }

    /** [appendInit] of all of [a]'s dense elements. */
    fun appendAll(a: JSArray) {
        val n = a.nums ?: return appendInit(a.elems, a.denseLen)
        val had = nums
        if (had == null && denseLen != 0) return appendInit(a.boxes(0, a.denseLen), a.denseLen)
        val m = denseLen + a.denseLen
        var to = had ?: DoubleArray(0)
        if (m > to.size) {
            val size = if (denseLen == 0) m else m + (m shr 1)
            if (size >= 8192) Agent.current.get()?.reserveAllocation(size * 8L)
            to = to.copyOf(size)
        }
        System.arraycopy(n, 0, to, denseLen, a.denseLen)
        elems = EMPTY
        nums = to
        denseLen = m
        length = m.toLong()
    }

    /** Pushes the first [n] of [values] (holes stay holes) to an array just made, its elements all in [dense]. */
    fun appendInit(values: Array<Any?>, n: Int) {
        val m = denseLen + n
        if (m > dense.size) {
            val size = if (denseLen == 0) m else m + (m shr 1)
            if (size >= 8192) Agent.current.get()?.reserveAllocation(size * 8L)
            dense = dense.copyOf(size)
        }
        System.arraycopy(values, 0, dense, denseLen, n)
        denseLen = m
        length = m.toLong()
    }

    /**
     * The index of the first of the elements [from] until [to] of [dense] that is [x] (strict equality, or
     * SameValueZero with [zero], where a hole is undefined), or -1.
     */
    fun denseIndexOf(x: Any?, from: Int, to: Int, zero: Boolean): Int {
        nums?.let { n ->
            if (x !is Double) return -1
            val v: Double = x
            if (v != v) {
                if (zero) for (i in from until to) if (n[i].isNaN()) return i
            } else for (i in from until to) if (n[i] == v) return i
            return -1
        }
        val d = elems
        if (x is Double) {
            val v: Double = x
            if (v != v) {
                if (zero) for (i in from until to) { val e = d[i]; if (e is Double && e.isNaN()) return i }
            } else for (i in from until to) { val e = d[i]; if (e is Double && e == v) return i }
        } else if (x is String) {
            for (i in from until to) {
                val e = d[i]
                if (e === x) return i
                if (e is String) {
                    if (e.length == x.length && e == x) return i
                } else if (e !is Double && e is CharSequence && Ops.contentEquals(x, e)) return i
            }
        } else if (x is JSObject || x === Undefined || x === Null || x is JSSymbol) {
            for (i in from until to) { val e = d[i]; if (e === x) return i }
            if (zero && x === Undefined) for (i in from until to) if (d[i] === Hole) return i
        } else for (i in from until to) if (Ops.strictEquals(d[i], x)) return i
        return -1
    }

    /** Array.prototype.fill's [v] at [from] until [to], at most [length], where the steps do no more; false: they are to be taken. */
    fun fillDense(v: Any?, from: Int, to: Int): Boolean {
        if (from > denseLen || !extensible || !onlyDense()) return false
        val n = nums
        if (to > (n?.size ?: elems.size) && to >= 8192) Agent.current.get()?.reserveAllocation(to * 8L)
        if (n != null && v is Double) {
            val into = if (to > n.size) n.copyOf(to).also { nums = it } else n
            java.util.Arrays.fill(into, from, to, v)
        } else {
            // (nothing is left of what the numbers were)
            if (n != null && from == 0 && to >= denseLen) dense = EMPTY
            if (to > dense.size) dense = dense.copyOf(to)
            java.util.Arrays.fill(dense, from, to, v)
        }
        if (to > denseLen) denseLen = to
        return true
    }

    /** [fillDense] of all there is with a number, without boxes where the array has not been given them for good. */
    fun fillNumbers(v: Double): Boolean {
        val to = length.toInt()
        if (special and BOXED != 0) return fillDense(Ops.num(v), 0, to)
        if (!extensible || !onlyDense()) return false
        var n = nums
        if (n == null || n.size < to) {
            if (to >= 8192) Agent.current.get()?.reserveAllocation(to * 8L)
            n = DoubleArray(to)
            // (made of zeros)
            if (v.toRawBits() != 0L) java.util.Arrays.fill(n, v)
            elems = EMPTY
            nums = n
        } else java.util.Arrays.fill(n, 0, to, v)
        denseLen = to
        return true
    }

    fun reverseDense() {
        nums?.let { return it.reverse(0, denseLen) }
        val d = elems
        var i = 0
        var j = denseLen - 1
        while (i < j) {
            val e = d[i]
            d[i++] = d[j]
            d[j--] = e
        }
    }

    private fun toSparse() {
        if (sparse) return
        val pm = ensureProps()
        val d = dense
        // Move indexed elements into props preserving their order before other keys (order is computed on demand).
        for (i in 0 until denseLen) {
            val v = d[i]
            if (v !== Hole) pm.add(i, v, Attr.ALL)
        }
        dense = EMPTY
        denseLen = 0
        sparse = true
    }

    // ------------------------------------------------------------------ internal methods

    override fun getOwnProperty(key: Any): PropertyDescriptor? {
        if (key is Int && !sparse) {
            if (key < denseLen) {
                val v = denseAt(key)
                if (v !== Hole) return PropertyDescriptor.data(v, Attr.ALL)
            }
            return null
        }
        if (key == "length") return PropertyDescriptor.data(length.toDouble(), if (lengthWritable) Attr.WRITABLE else 0)
        return ordinaryGetOwnProperty(key)
    }

    override fun getOwnValue(key: Any, receiver: Any?): Any? {
        if (key is Int && !sparse) {
            if (key < denseLen) {
                val v = denseAt(key)
                if (v !== Hole) return v
            }
            return NotFound
        }
        if (key == "length") return length.toDouble()
        return super.getOwnValue(key, receiver)
    }

    override fun icSafeKey(key: Any): Boolean = key is String && key != "length" && PK.arrayIndex(key) < 0

    override fun hasOwnProperty(key: Any): Boolean {
        if (key is Int && !sparse) return key < denseLen && !isHole(key)
        if (key == "length") return true
        val p = props ?: return false
        return p.find(key) >= 0
    }

    override fun get(key: Any, receiver: Any?): Any? {
        if (key is Int && !sparse && key < denseLen) {
            val v = denseAt(key)
            if (v !== Hole) return v
        }
        return super.get(key, receiver)
    }

    override fun set(key: Any, value: Any?, receiver: Any?): Boolean {
        return (key is Int && receiver === this && trySetIndexFast(key, value)) || ordinarySet(key, value, receiver)
    }

    override fun defineOwnProperty(key: Any, desc: PropertyDescriptor): Boolean {
        if (key == "length") return setLength(desc)
        val idx = PK.arrayIndex(key)
        if (idx >= 0) {
            if (idx >= length && !lengthWritable) return false
            if (!defineIndex(key, desc)) return false
            if (idx >= length) length = idx + 1
            return true
        }
        return ordinaryDefineOwnProperty(key, desc)
    }

    private fun defineIndex(key: Any, desc: PropertyDescriptor): Boolean {
        if (!sparse && key !is Int && extensible) {
            // (an index past the ints, a string among the properties: an array that is not sparse has all it has in [dense])
            toSparse()
        } else if (!sparse && key is Int) {
            val exists = key < denseLen && !isHole(key)
            val defaultAttrs = !desc.isAccessor &&
                    (if (exists) (!desc.hasWritable || desc.writable) && (!desc.hasEnumerable || desc.enumerable) && (!desc.hasConfigurable || desc.configurable)
                    else desc.hasWritable && desc.writable && desc.hasEnumerable && desc.enumerable && desc.hasConfigurable && desc.configurable)
            if (defaultAttrs) {
                if (exists) {
                    if (desc.hasValue) putDense(key, desc.value)
                    return true
                }
                if (!extensible) return false
                if (key < denseLen) {
                    elems[key] = if (desc.hasValue) desc.value else Undefined
                    return true
                }
                if (key.toLong() - denseLen < 1024 || key < denseLen * 2) {
                    while (denseLen < key) appendDense(Hole)
                    appendDense(if (desc.hasValue) desc.value else Undefined)
                    return true
                }
            }
            if (!exists && !extensible) return false
            toSparse()
        }
        return ordinaryDefineOwnProperty(key, desc)
    }

    /** ArraySetLength */
    private fun setLength(desc: PropertyDescriptor): Boolean {
        if (!desc.hasValue) {
            return validateLengthAttrs(desc).also { ok -> if (ok && desc.hasWritable && !desc.writable) lengthWritable = false }
        }
        val newLen = Ops.toUint32(desc.value)
        val numberLen = Ops.toNumber(desc.value)
        if (newLen.toDouble() != numberLen) throw JSException.rangeError("Invalid array length")
        if (!validateLengthAttrs(desc)) return false
        if (newLen >= length) {
            if (!lengthWritable && newLen != length) return false
            length = newLen
            if (desc.hasWritable && !desc.writable) lengthWritable = false
            return true
        }
        if (!lengthWritable) return false
        val newWritable = !(desc.hasWritable && !desc.writable)
        val ok = truncate(newLen)
        if (!newWritable) lengthWritable = false
        return ok
    }

    private fun validateLengthAttrs(desc: PropertyDescriptor): Boolean {
        if (desc.hasConfigurable && desc.configurable) return false
        if (desc.hasEnumerable && desc.enumerable) return false
        if (desc.isAccessor) return false
        if (!lengthWritable && desc.hasWritable && desc.writable) return false
        return true
    }

    /** Deletes elements >= newLen (descending); stops at a non-configurable element. */
    private fun truncate(newLen: Long): Boolean {
        if (!sparse) {
            if (newLen < denseLen) {
                val n = nums
                if (n == null) for (i in newLen.toInt() until denseLen) elems[i] = null
                denseLen = newLen.toInt()
                if (n != null) {
                    if (n.size > 64 && denseLen < n.size / 4) nums = n.copyOf(maxOf(denseLen, 8))
                } else if (elems.size > 64 && denseLen < elems.size / 4) elems = elems.copyOf(maxOf(denseLen, 8))
            }
            // big-index string keys may exist in props
            val pm = props
            if (pm != null) {
                val bigKeys = ArrayList<String>()
                pm.forEachLive { i -> val k = pm.keys[i]; if (k is String && PK.arrayIndex(k) >= newLen) bigKeys.add(k) }
                bigKeys.sortByDescending { PK.arrayIndex(it) }
                for (k in bigKeys) {
                    if (!delete(k)) {
                        length = PK.arrayIndex(k) + 1
                        return false
                    }
                }
            }
            length = newLen
            return true
        }
        val pm = props
        if (pm != null) {
            val keys = ArrayList<Any>()
            pm.forEachLive { i ->
                val k = pm.keys[i]!!
                val ai = PK.arrayIndex(k)
                if (ai >= newLen) keys.add(k)
            }
            keys.sortByDescending { PK.arrayIndex(it) }
            for (k in keys) {
                if (!delete(k)) {
                    length = PK.arrayIndex(k) + 1
                    return false
                }
            }
        }
        length = newLen
        return true
    }

    override fun delete(key: Any): Boolean {
        if (key is Int && !sparse) {
            if (key < denseLen) {
                if (nums != null && key == denseLen - 1) {
                    denseLen = key
                    return true
                }
                val d = dense
                d[key] = Hole
                if (key == denseLen - 1) {
                    var n = denseLen - 1
                    while (n > 0 && d[n - 1] === Hole) n--
                    for (j in n until denseLen) d[j] = null
                    denseLen = n
                }
            }
            return true
        }
        if (key == "length") return false
        return super.delete(key)
    }

    override fun preventExtensions(): Boolean {
        extensible = false
        return true
    }

    override fun ownPropertyKeys(): MutableList<Any> {
        val out = ArrayList<Any>()
        val pm = props
        if (!sparse) {
            for (i in 0 until denseLen) if (!isHole(i)) out.add(i)
            if (pm != null) {
                val big = ArrayList<String>()
                pm.forEachLive { i -> val k = pm.keys[i]; if (k is String && PK.arrayIndex(k) >= 0) big.add(k) }
                if (big.isNotEmpty()) {
                    big.sortBy { PK.arrayIndex(it) }
                    out.addAll(big)
                }
            }
        } else if (pm != null) {
            val idx = ArrayList<Any>()
            pm.forEachLive { i -> val k = pm.keys[i]!!; if (PK.arrayIndex(k) >= 0) idx.add(k) }
            idx.sortWith { a, b -> PK.arrayIndex(a).compareTo(PK.arrayIndex(b)) }
            out.addAll(idx)
        }
        out.add("length")
        if (pm != null) {
            pm.forEachLive { i -> val k = pm.keys[i]!!; if (k is String && PK.arrayIndex(k) < 0) out.add(k) }
            pm.forEachLive { i -> val k = pm.keys[i]!!; if (k is JSSymbol) out.add(k) }
        }
        return out
    }

    /**
     * [length] for native code that makes a list or a Java array of the elements: a RangeError past Int.MAX_VALUE,
     * which no Java array holds (the length would wrap to a negative capacity and fail as a host exception). Charges
     * the list about to be made against the allocation budget.
     */
    fun intLength(): Int {
        val n = length
        if (n > Int.MAX_VALUE) throw JSException.rangeError("Invalid array length")
        if (n >= 8192) Agent.current.get()?.reserveAllocation(n * 8)
        return n.toInt()
    }

    /** Snapshot of elements `[0, length)` for internal use (holes become Undefined via `[[Get]]`). */
    fun toList(): List<Any?> {
        val n = intLength()
        val out = ArrayList<Any?>(n)
        val agent = if (n > VmAgent.WORK_CHUNK) Agent.current.get() else null
        for (i in 0 until n) {
            agent?.workStep(i)
            out.add(get(i, this))
        }
        return out
    }
}

/** String exotic object. */
open class JSStringObject(proto: JSObject?, @JvmField val value: String) : JSObject(proto) {
    init {
        special = special or EXOTIC_OWN
    }

    override val className: String get() = "String"

    companion object {
        /** Whether reading [i], where a string has no character, gives undefined and does nothing else: no prototype has it. */
        fun absentAt(realm: Realm, i: Int): Boolean {
            val p = realm.stringPrototype as? JSStringObject ?: return false
            if (p.value.isNotEmpty() || p.special and SPECIAL_ALL != EXOTIC_OWN) return false
            if (i < 0) {
                val key = PK.fromString(i.toString())
                return (p.props?.find(key) ?: -1) < 0 && JSArray.absentIn(p.proto, key)
            }
            var o: JSObject? = p
            while (o != null) {
                if (o !== p && o.special and SPECIAL_ALL != 0 || o.props?.hasIndexKeys == true) return false
                o = o.proto
            }
            return true
        }
    }

    override fun getOwnProperty(key: Any): PropertyDescriptor? {
        if (key is Int && key < value.length) return PropertyDescriptor.data(Ops.charString(value[key]), Attr.ENUMERABLE)
        if (key == "length") return PropertyDescriptor.data(value.length.toDouble(), 0)
        return ordinaryGetOwnProperty(key)
    }

    override fun getOwnValue(key: Any, receiver: Any?): Any? {
        if (key is Int && key < value.length) return Ops.charString(value[key])
        if (key == "length") return value.length.toDouble()
        return super.getOwnValue(key, receiver)
    }

    override fun icSafeKey(key: Any): Boolean = key is String && key != "length"

    override fun hasOwnProperty(key: Any): Boolean {
        if (key is Int && key < value.length) return true
        if (key == "length") return true
        val p = props ?: return false
        return p.find(key) >= 0
    }

    override fun defineOwnProperty(key: Any, desc: PropertyDescriptor): Boolean {
        if ((key is Int && key < value.length) || key == "length") {
            val cur = getOwnProperty(key)
            return Ops.isCompatiblePropertyDescriptor(extensible, desc, cur)
        }
        return ordinaryDefineOwnProperty(key, desc)
    }

    override fun delete(key: Any): Boolean {
        return !((key is Int && key < value.length) || key == "length") && super.delete(key)
    }

    override fun ownPropertyKeys(): MutableList<Any> {
        if (value.length >= 4096) Agent.current.get()?.let { it.reserveAllocation(value.length * 24L); it.work(value.length.toLong()) }
        val extra = ArrayList<Any>(value.length)
        for (i in value.indices) extra.add(i)
        val keys = ordinaryOwnKeys(extra)
        // "length" goes after indices, before other string keys
        var firstNonIndex = 0
        while (firstNonIndex < keys.size && PK.arrayIndex(keys[firstNonIndex]) >= 0) firstNonIndex++
        keys.add(firstNonIndex, "length")
        return keys
    }
}
