package dev.mooner.neonjs.runtime

/**
 * The enumerable own string keys of ordinary objects, read from their property maps without descriptors, and kept on
 * cacheable shapes (all objects of one have the same keys at the same slots): for-in, Object.keys / values /
 * entries and JSON.stringify of plain objects made a descriptor and a lookup per key, and for-in walked the prototype
 * chain's (non-enumerable) properties the same way.
 */
object EnumCache {
    /**
     * The keys in order, the slot of each in the property map, and whether one of them is an accessor. [complete]: the
     * object has no other key (no symbol, nothing that is not enumerable), so that copying these copies the object
     * (spread, Object.assign); [plain]: complete, and every one a data property with all attributes, as copying defines
     * them (a copy of the same prototype and class then has the same shape).
     */
    class Entry(@JvmField val keys: Array<Any?>, @JvmField val slots: IntArray, @JvmField val hasAccessor: Boolean,
                @JvmField val complete: Boolean, @JvmField val plain: Boolean) {
        private var members: Array<String?>? = null

        /** Key [j] (a String, as all of [keys]) as JSON.stringify writes it before its value: `"key":`. */
        fun member(j: Int): String {
            val m = members ?: arrayOfNulls<String>(keys.size).also { members = it }
            return m[j] ?: StringBuilder().also {
                dev.mooner.neonjs.builtins.JSONBuiltins.quote(keys[j] as String, it)
                it.append(':')
            }.toString().also { m[j] = it }
        }
    }

    /** Cached for shapes whose objects need the general steps. */
    @JvmField val NONE = Any()
    /** Of a shape of one map alone, asked once: its keys are kept when asked again (most such objects are enumerated once). */
    private val ONCE = Any()

    private val EMPTY = Entry(arrayOf(), IntArray(0), hasAccessor = false, complete = true, plain = true)

    /**
     * The enumerable own string keys of [o] in property order, or null where they need the general steps: an exotic
     * object, or integer-like keys (which come first, in numeric order).
     */
    @JvmStatic
    fun of(o: JSObject): Entry? {
        if (o.special and JSObject.SPECIAL_ALL != 0) return null
        val p = o.props ?: return EMPTY
        val c = p.shape!!.enumCache
        return if (c is Entry) c else if (c === NONE) null else read(p, c != null)
    }

    /** Reads [p]'s keys, and keeps them where its shape holds for good ([again], or shared: asked before, or likely again). */
    private fun read(p: PropertyMap, again: Boolean): Entry? {
        val sh = p.shape!!
        val e = compute(p)
        if (sh.cacheable) sh.enumCache = if (again || sh.shared || e == null) e ?: NONE else ONCE
        return e
    }

    private fun compute(p: PropertyMap): Entry? {
        if (p.hasIndexKeys) return null
        var n = 0
        var accessor = false
        var complete = true
        var plain = true
        for (i in 0 until p.used) {
            if (!p.isLive(i)) continue
            val k = p.keys[i]
            if (k !is String) {
                if (k is JSSymbol) {
                    complete = false
                    continue
                }
                if (k is dev.mooner.neonjs.vm.PrivateName) {
                    // (no property: copying the object leaves it out, a copy of its map would not)
                    plain = false
                    continue
                }
                return null
            }
            if (k.length == 10 && PK.arrayIndex(k) >= 0) return null
            val f = p.flags[i]
            if (f != Attr.ALL) plain = false
            if (f and Attr.ENUMERABLE != 0) {
                n++
                if (f and Attr.ACCESSOR != 0) accessor = true
            } else complete = false
        }
        val keys = arrayOfNulls<Any>(n)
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
        return Entry(keys, slots, accessor, complete, complete && plain)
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
                var c = pm.shape!!.enumCache
                if (c !is Entry && c !== NONE) c = read(pm, true)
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
