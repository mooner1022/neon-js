package dev.mooner.neonjs.runtime

/**
 * The enumerable own string keys of ordinary objects, read from their property maps without descriptors, and kept on
 * shared shapes (all objects of a shared shape have the same keys at the same slots): for-in, Object.keys / values /
 * entries and JSON.stringify of plain objects made a descriptor and a lookup per key, and for-in walked the prototype
 * chain's (non-enumerable) properties the same way.
 */
object EnumCache {
    /** The keys in order, the slot of each in the property map, and whether one of them is an accessor. */
    class Entry(@JvmField val keys: Array<String>, @JvmField val slots: IntArray, @JvmField val hasAccessor: Boolean)

    /** Cached for shapes whose objects need the general steps. */
    @JvmField val NONE = Any()

    private val EMPTY = Entry(arrayOf(), IntArray(0), false)

    /**
     * The enumerable own string keys of [o] in property order, or null where they need the general steps: an exotic
     * object, or integer-like keys (which come first, in numeric order).
     */
    @JvmStatic
    fun of(o: JSObject): Entry? {
        if (o.special and JSObject.SPECIAL_ALL != 0) return null
        val p = o.props ?: return EMPTY
        val sh = p.shape
        if (sh.shared) {
            val c = sh.enumCache
            if (c != null) return if (c === NONE) null else c as Entry
        }
        val e = compute(p)
        if (sh.shared) sh.enumCache = e ?: NONE
        return e
    }

    private fun compute(p: PropertyMap): Entry? {
        if (p.hasIndexKeys) return null
        var n = 0
        var accessor = false
        for (i in 0 until p.used) {
            if (!p.isLive(i)) continue
            val k = p.keys[i]
            if (k !is String) {
                if (k is JSSymbol) continue
                return null
            }
            if (k.length == 10 && PK.arrayIndex(k) >= 0) return null
            val f = p.flags[i]
            if (f and Attr.ENUMERABLE != 0) {
                n++
                if (f and Attr.ACCESSOR != 0) accessor = true
            }
        }
        val keys = arrayOfNulls<String>(n)
        val slots = IntArray(n)
        var j = 0
        for (i in 0 until p.used) {
            if (!p.isLive(i)) continue
            val k = p.keys[i] as? String ?: continue
            if (p.flags[i] and Attr.ENUMERABLE != 0) {
                keys[j] = k
                slots[j] = i
                j++
            }
        }
        @Suppress("UNCHECKED_CAST")
        return Entry(keys as Array<String>, slots, accessor)
    }

    /**
     * Whether no object on the prototype chain from [p] has an enumerable property, each being ordinary (for-in then
     * enumerates just the object's own keys: a prototype's non-enumerable keys only hide enumerable ones further up).
     */
    @JvmStatic
    fun chainWithoutEnumerables(p0: JSObject?): Boolean {
        var p = p0
        var depth = 0
        while (p != null) {
            if (p.special and JSObject.SPECIAL_ALL != 0 || ++depth > 32) return false
            val pm = p.props
            if (pm != null) {
                val sh = pm.shape
                val c = if (sh.shared) sh.enumCache else null
                if (c is Entry) {
                    if (c.keys.isNotEmpty()) return false
                } else {
                    for (i in 0 until pm.used) {
                        if (!pm.isLive(i)) continue
                        val k = pm.keys[i]
                        if (k is JSSymbol) continue
                        if (pm.flags[i] and Attr.ENUMERABLE != 0) return false
                    }
                }
            }
            p = p.proto
        }
        return true
    }
}
