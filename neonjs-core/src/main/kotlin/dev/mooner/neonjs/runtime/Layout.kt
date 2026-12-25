package dev.mooner.neonjs.runtime

/**
 * What the entries of property maps are, but for their values: keys, attributes and hashes in order.
 *
 * Those of a transition tree's shapes are shared ([Shape.layout]): a shape's are the first [Shape.size] entries of its
 * layout, which the shapes reached from it go on in. Entries are then only ever added, past those any shape has: by the
 * first shape that goes on from the last entry; another one starts a copy ([Shape.append]). A map whose shape is its own
 * (deleted entries, changed attributes, too many keys) has a layout of its own, which changes in place.
 *
 * Small layouts are searched linearly; larger ones through an open-addressing index.
 */
class Layout private constructor(
    @JvmField var keys: Array<Any?>,
    @JvmField var flags: IntArray,
    /** Key hash codes (parallel to [keys]) so that mismatching keys are rejected without a virtual equals call. */
    private var hashes: IntArray,
) {
    constructor(capacity: Int) : this(arrayOfNulls(capacity), IntArray(capacity), IntArray(capacity))

    /** Number of entries, including deleted ones. */
    @JvmField var used = 0

    /** Number of live entries. */
    @JvmField var count = 0

    /** True once an array index (an Int, or a string past the ints) was ever added as a key. */
    @JvmField var hasIndexKeys = false
    private var index: IntArray? = null

    /** What makes the values that are not made yet ([PropertyMap.LAZY]), by entry (none past its end): of a builtin object's; else null. */
    @JvmField internal var natives: Array<NativeDef?>? = null

    /** Whether several objects, of realms on any thread, may have the layout: it never changes again ([common]). */
    @JvmField internal var common = false

    /**
     * Whether the index is by [seededHash]: once keys were seen to pile up in it (strings of one `String.hashCode`
     * are easy to make: "Aa" and "BB", and their combinations), which made n properties cost n^2 probes: an object of
     * 65,536 such keys took 40 s to parse from JSON.
     */
    private var seeded = false

    private object Deleted

    /** A copy of the first [n] entries, with room for [capacity]. */
    fun copy(n: Int, capacity: Int): Layout {
        val l = Layout(keys.copyOf(capacity), flags.copyOf(capacity), hashes.copyOf(capacity))
        l.used = n
        l.seeded = seeded
        l.natives = natives?.copyOf(capacity)
        if (n == used) {
            l.count = count
            l.hasIndexKeys = hasIndexKeys
            l.index = index?.copyOf()
            return l
        }
        // (part of a shared one: none is deleted)
        for (i in n until minOf(used, capacity)) l.keys[i] = null
        l.count = n
        for (i in 0 until n) if (keys[i].let { it != null && PK.arrayIndex(it) >= 0 }) l.hasIndexKeys = true
        if (n > LINEAR) l.rebuildIndex(32)
        return l
    }

    /** The entry of [key] among the first [n], or -1. */
    fun find(key: Any, n: Int): Int {
        val ks = keys
        val idx = index
        if (idx == null) {
            val hs = hashes
            val h = keyHash(key)
            for (i in 0 until n) {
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
            val k = ks[e - 1]
            // (a key of a shared layout stands in it once: past the first n it is not among them)
            if (k === key || (k !== Deleted && k == key)) return if (e <= n) e - 1 else -1
            h = (h + 1) and mask
        }
    }

    /** [find] of the array index [key], for which no box is made. */
    fun findIndex(key: Int, n: Int): Int {
        val ks = keys
        val idx = index
        if (idx == null) {
            val hs = hashes
            for (i in 0 until n) if (hs[i] == key) {
                val k = ks[i]
                if (k is Int && k == key) return i
            }
            return -1
        }
        val mask = idx.size - 1
        var h = (if (seeded) mixed((SEED xor key) * -0x61c88647) else spread(key)) and mask
        while (true) {
            val e = idx[h]
            if (e == 0) return -1
            val k = ks[e - 1]
            if (k is Int && k == key) return if (e <= n) e - 1 else -1
            h = (h + 1) and mask
        }
    }

    /** Adds an entry (caller guarantees the key is absent). */
    fun add(key: Any, attrs: Int) {
        val i = used
        if (i == keys.size) {
            val n = maxOf(4, i * 2)
            flags = flags.copyOf(n)
            hashes = hashes.copyOf(n)
            keys = keys.copyOf(n)
        }
        keys[i] = key
        flags[i] = attrs
        hashes[i] = keyHash(key)
        if (PK.arrayIndex(key) >= 0) hasIndexKeys = true
        count++
        used = i + 1
        val idx = index
        if (idx != null) {
            if (used * 2 > idx.size) rebuildIndex(idx.size * 2)
            else if (insertIndex(idx, key, i) && !seeded) {
                seeded = true
                rebuildIndex(idx.size)
            }
        } else if (used > LINEAR) rebuildIndex(32)
    }

    /** Notes [def] as what makes entry [i]'s value. */
    internal fun define(i: Int, def: NativeDef) {
        val a = natives
        val b = if (a != null && i < a.size) a else (a?.copyOf(keys.size) ?: arrayOfNulls(keys.size)).also { natives = it }
        b[i] = def
    }

    fun isLive(i: Int): Boolean = keys[i] !== Deleted

    /** Deletes entry [i] (of a map's own layout), which stays used: an entry's number is the value's slot. */
    fun remove(i: Int) {
        keys[i] = Deleted
        count--
        if (count == 0) {
            keys.fill(null, 0, used)
            used = 0
            index = null
        }
    }

    /** Whether so many entries are deleted that the live ones should move together before another is added. */
    fun isSparse(): Boolean = used == keys.size && count < used && count <= used / 2

    /** Moves the live entries (of a map's own layout) together; [moved] is told each one's old and new number. */
    inline fun compact(moved: (Int, Int) -> Unit) {
        var j = 0
        for (i in 0 until used) if (isLive(i)) {
            move(i, j)
            moved(i, j)
            j++
        }
        compacted(j)
    }

    @PublishedApi
    internal fun move(i: Int, j: Int) {
        keys[j] = keys[i]
        flags[j] = flags[i]
        hashes[j] = hashes[i]
        natives?.let { if (j < it.size) it[j] = it.getOrNull(i) }
    }

    @PublishedApi
    internal fun compacted(n: Int) {
        keys.fill(null, n, used)
        used = n
        if (index != null) {
            if (n > LINEAR) rebuildIndex(32) else index = null
        }
    }

    /** Whether the entries of [l] are this one's, and what makes their values. */
    private fun same(l: Layout): Boolean {
        if (used != l.used || (natives == null) != (l.natives == null)) return false
        for (i in 0 until used) {
            if (flags[i] != l.flags[i] || keys[i] != l.keys[i]) return false
            val a = natives?.getOrNull(i)
            val b = l.natives?.getOrNull(i)
            if (a !== b && (a == null || b == null || !a.same(b))) return false
        }
        return true
    }

    private fun trim() {
        if (keys.size == used) return
        keys = keys.copyOf(used)
        flags = flags.copyOf(used)
        hashes = hashes.copyOf(used)
        natives = natives?.copyOf(used)
    }

    /** Hash of a property key without a megamorphic virtual call (keys are String, Int or an [IdentityKey]). */
    private fun keyHash(key: Any): Int = when (key) {
        is String -> key.hashCode()
        is Int -> key
        else -> (key as IdentityKey).hash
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
            else -> h = h xor (key as IdentityKey).hash
        }
        return mixed(h)
    }

    private fun mixed(hash: Int): Int {
        var h = hash
        h = (h xor (h ushr 16)) * -0x7a143595
        h = (h xor (h ushr 13)) * -0x3d4d51cb
        return h xor (h ushr 16)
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

    companion object {
        /** Entries a layout is searched linearly up to. */
        private const val LINEAR = 8

        /** Probes after which an index goes by [seededHash] (a table half full has runs of a few tens at most). */
        private const val MAX_PROBES = 128
        private val SEED = java.security.SecureRandom().nextInt()

        /** The layout of the empty shapes, which nothing is ever added to. */
        @JvmField val NONE = Layout(0)

        /** The [common] layouts in use, by what their keys and attributes hash to. */
        private val known = java.util.concurrent.ConcurrentHashMap<Int, java.lang.ref.WeakReference<Layout>>()

        /**
         * [l], a builtin object's as its realm starts with it, or the same one of a realm there was before; it changes no
         * more. (Weak: it may hold a realm, by a builtin that captures it. Such a layout is no other realm's.)
         */
        internal fun common(l: Layout): Layout {
            if (l.count != l.used) return l
            var h = 0
            for (i in 0 until l.used) h = (h * 31 + l.hashes[i]) * 31 + l.flags[i]
            // (the classes of Temporal have static methods of the same names)
            l.natives?.let { for (d in it) if (d != null) h = h * 31 + d.impl.javaClass.name.hashCode() }
            known[h]?.get()?.let { if (it.same(l)) return it }
            l.trim()
            l.common = true
            known[h] = java.lang.ref.WeakReference(l)
            return l
        }
    }
}
