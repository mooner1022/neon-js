package dev.mooner.neonjs.runtime

/**
 * A named property access site (GET_PROP / PUT_PROP operand). Holds the key and the site's inline cache.
 *
 * Code blocks (and therefore sites) are shared by all contexts of an engine and may run on several threads at once.
 * Cache entries are immutable and published with a single reference write, so a racing reader always sees a
 * self-consistent entry; a lost update only costs another miss. Shapes are per prototype object, hence per context,
 * so an entry filled by one context can never hit in another.
 */
class PropSite(key: Any) {
    /**
     * The property key; a string interned (once, when the code is compiled), so that comparing it with a builtin's key
     * or another site's (`key == "length"`, PropertyMap.find) is decided by identity.
     */
    @JvmField val key: Any = if (key is String) key.intern() else key
    @JvmField var entry: PropIC? = null
    @JvmField var fills = 0
    /** Where [Shape.found] looks for the key. */
    @JvmField val hash: Int = (if (this.key is IdentityKey) this.key.hash else this.key.hashCode()).let { it xor (it ushr 15) }
    /**
     * An exotic receiver's own cache for this site (JSObject.getAt; a host object's: the member the key names in its
     * class): an immutable record, written with a single write.
     */
    @JvmField var aux: Any? = null

    override fun toString(): String = PK.toStringKey(key)
}

/**
 * Immutable inline-cache entry.
 *
 * [shape] is the receiver's shape. [chain] holds the shapes of the prototypes visited after the receiver, up to the
 * holder of the property (or up to the end of the chain for [PropCache.ABSENT] and for [PropCache.ADD] when no
 * prototype has the key); null means the property is an own property of the receiver.
 */
class PropIC(
    @JvmField val shape: Shape,
    @JvmField val chain: Array<Shape>?,
    @JvmField val slot: Int,
    @JvmField val kind: Int,
    @JvmField val next: Shape?,
    @JvmField val link: PropIC?,
    /** For [PropCache.GETTER] and [PropCache.SETTER]: the code of the function there then, a closure's (a hint); else null. */
    @JvmField val target: dev.mooner.neonjs.compiler.CodeBlock? = null,
    /** In a shape's own table of what was found ([Shape.found]): the key, and where the key's sites look ([PropSite.hash]). */
    @JvmField val key: Any? = null,
    @JvmField val hash: Int = 0,
    /** For [PropCache.GETTER]: the builtin the function there then was (NativeFunction.intrinsic, a hint), or 0. */
    @JvmField val builtin: Int = 0,
) {
    fun withLink(l: PropIC?) = PropIC(shape, chain, slot, kind, next, l, target, null, 0, builtin)
    fun of(site: PropSite) = PropIC(shape, chain, slot, kind, next, null, target, site.key, site.hash, builtin)
}

object PropCache {
    // get kinds
    const val DATA = 0
    const val GETTER = 1
    const val ABSENT = 2
    // put kinds
    const val STORE = 3
    const val ADD = 4
    const val SETTER = 5

    /** Most shapes a site's cache holds. */
    const val MAX_POLY = 8
    private const val MAX_FILLS = 32
    private const val MAX_DEPTH = 8
    private const val SPECIAL_ACCESS = JSObject.SPECIAL_GET or JSObject.SPECIAL_SET or JSObject.SPECIAL_HAS

    @JvmStatic
    fun shapeOf(o: JSObject): Shape? {
        return o.shape ?: Shape.emptyShapeOf(o)
    }

    /** Walks [chain] from [o]'s prototype; returns the last object if every shape matches, else null. */
    @JvmStatic
    private fun walk(o: JSObject, chain: Array<Shape>): JSObject? {
        var h = o
        for (s in chain) {
            h = h.proto ?: return null
            val hs = h.shape ?: Shape.emptyShapeOf(h)
            if (hs !== s) return null
        }
        return h
    }

    // ------------------------------------------------------------------ [[Get]]

    @JvmStatic
    fun get(o: JSObject, site: PropSite): Any? {
        val sh = o.shape ?: Shape.emptyShapeOf(o)
        var e = site.entry
        while (e != null) {
            if (e.shape === sh) {
                val c = e.chain
                if (c == null) {
                    val v = o.at(e.slot)
                    return if (e.kind == DATA) v else callGetter(v, o)
                }
                val h = walk(o, c)
                if (h != null) {
                    if (e.kind == ABSENT) return Undefined
                    val v = h.at(e.slot)
                    return if (e.kind == DATA) v else callGetter(v, o)
                }
            }
            e = e.link
        }
        return if (site.fills >= MAX_FILLS && sh != null) getFound(o, site, sh) else getMiss(o, site, sh)
    }

    /**
     * [[Get]] at a site that saw more shapes than its cache holds: what was found for the key in an object of shape [sh]
     * before is kept with the shape. It holds as a cache's entry does: while the prototypes have the shapes they had.
     */
    private fun getFound(o: JSObject, site: PropSite, sh: Shape): Any? {
        val e = sh.found(site, false)
        if (e != null) {
            val c = e.chain
            val h = if (c == null) o else walk(o, c)
            if (h != null) {
                if (e.kind == ABSENT) return Undefined
                val v = h.at(e.slot)
                return if (e.kind == DATA) v else callGetter(v, o)
            }
        }
        if (o is JSArray && site.key == "length") return Ops.num(o.length)
        if (sh.shared) buildGet(o, site.key, sh)?.let { sh.keep(it.of(site)) }
        return o.getAt(site)
    }

    /**
     * As [get] for string primitive [v] in [realm]: its entries have the receiver shape [Realm.stringShape] (a string has
     * no own named property but `length`) and a chain from String.prototype; a getter gets [v] as `this`.
     */
    @JvmStatic
    fun getString(realm: Realm, v: CharSequence, site: PropSite): Any? {
        if (site.key == "length") return Ops.num(v.length)
        return getFrom(realm, v, site, realm.stringShape, realm.stringPrototype)
    }

    /** As [getString] for number [v]. */
    @JvmStatic
    fun getNumber(realm: Realm, v: Double, site: PropSite): Any? = getFrom(realm, v, site, realm.numberShape, realm.numberPrototype)

    /** As [getString] for symbol [v]. */
    @JvmStatic
    fun getSymbol(realm: Realm, v: JSSymbol, site: PropSite): Any? = getFrom(realm, v, site, realm.symbolShape, realm.symbolPrototype)

    /** [[Get]] of [site]'s key on primitive [v] without such an own property, whose entries have shape [sh], from its prototype [proto] on. */
    private fun getFrom(realm: Realm, v: Any, site: PropSite, sh: Shape, proto: JSObject): Any? {
        var e = site.entry
        while (e != null) {
            if (e.shape === sh) {
                val c = e.chain!!
                val h = if (c.size == 1 && proto.shape === c[0]) proto else walkFrom(proto, c)
                if (h != null) {
                    if (e.kind == ABSENT) return Undefined
                    val x = h.at(e.slot)
                    if (e.kind == DATA) return x
                    if (v is JSSymbol && (x as? Accessor)?.getter.let { it is NativeFunction && it.intrinsic == dev.mooner.neonjs.builtins.Direct.DESCRIPTION }) return v.description ?: Undefined
                    return callGetter(x, v)
                }
            }
            e = e.link
        }
        val key = site.key
        if (key is String && site.fills < MAX_FILLS) {
            site.fills++
            buildGetFrom(proto, key, sh)?.let { install(site, it) }
        }
        return Ops.getV(realm, v, key)
    }

    /** As [walk] for a receiver without own properties whose prototype is [first]: the last object, or null. */
    private fun walkFrom(first: JSObject, chain: Array<Shape>): JSObject? {
        var h = first
        for ((k, s) in chain.withIndex()) {
            if (k > 0) h = h.proto ?: return null
            val hs = h.shape ?: Shape.emptyShapeOf(h)
            if (hs !== s) return null
        }
        return h
    }

    /** As [buildGet] for a receiver of shape [sh] without own properties whose prototype is [first]. */
    private fun buildGetFrom(first: JSObject, key: Any, sh: Shape): PropIC? {
        var h = first
        val chain = ArrayList<Shape>(4)
        while (true) {
            var hs = shapeOf(h)
            if (hs == null) {
                h.ensureProps()
                hs = h.props!!.shape
            }
            if (!cacheableFor(h, key, hs) || chain.size >= MAX_DEPTH) return null
            chain.add(hs!!)
            val pm = h.props
            val i = pm?.find(key) ?: -1
            if (i >= 0) {
                val kind = if (pm!!.flags[i] and Attr.ACCESSOR != 0) GETTER else DATA
                return PropIC(sh, chain.toTypedArray(), i, kind, null, null)
            }
            h = h.proto ?: return PropIC(sh, chain.toTypedArray(), -1, ABSENT, null, null)
        }
    }

    /**
     * `super.key`: [[Get]] of [site]'s key on [base] (the home object's prototype) with [receiver] as `this` of a getter.
     * As [get], whose cache of how the key resolves on an object of a shape does not depend on the receiver: a method
     * of the parent class is read from its slot (the lookup by name took most of the 50 ns of a `super.f()`).
     */
    @JvmStatic
    fun getSuper(base: JSObject, site: PropSite, receiver: Any?): Any? {
        val sh = base.shape ?: Shape.emptyShapeOf(base)
        var e = site.entry
        while (e != null) {
            if (e.shape === sh) {
                val c = e.chain
                if (c == null) {
                    val v = base.at(e.slot)
                    return if (e.kind == DATA) v else callGetter(v, receiver)
                }
                val h = walk(base, c)
                if (h != null) {
                    if (e.kind == ABSENT) return Undefined
                    val v = h.at(e.slot)
                    return if (e.kind == DATA) v else callGetter(v, receiver)
                }
            }
            e = e.link
        }
        val key = site.key
        if (sh != null && sh.cacheable && site.fills < MAX_FILLS && !(base is JSArray && key == "length")) {
            site.fills++
            buildGet(base, key, sh)?.let { install(site, it) }
        }
        return base.get(key, receiver)
    }

    private fun callGetter(acc: Any?, receiver: Any?): Any? {
        val g = acc.cast<Accessor>().getter
        return if (g is JSObject) g.call(receiver, EMPTY_ARGS) else Undefined
    }

    private fun getMiss(o: JSObject, site: PropSite, sh: Shape?): Any? {
        val key = site.key
        // an array's length is not an IC-able slot; read it directly (`i < arr.length` in loops)
        if (o is JSArray && key == "length") return Ops.num(o.length)
        if (sh != null && sh.cacheable && site.fills < MAX_FILLS) {
            site.fills++
            buildGet(o, key, sh)?.let { install(site, it) }
        }
        return o.getAt(site)
    }

    private fun cacheableFor(h: JSObject, key: Any, hs: Shape?): Boolean =
        hs != null && hs.cacheable && if (h.special and SPECIAL_ACCESS == 0) h.special and JSObject.EXOTIC_OWN == 0 || h.icSafeKey(key)
        else h is dev.mooner.neonjs.builtins.JSTypedArray && h.icSafeKey(key)

    /** Computes the entry describing how `[[Get]]` of [key] resolves on [o], without running any guest code. */
    private fun buildGet(o: JSObject, key: Any, sh: Shape): PropIC? {
        var h = o
        var hs: Shape? = sh
        var chain: ArrayList<Shape>? = null
        while (true) {
            if (!cacheableFor(h, key, hs)) return null
            val pm = h.props
            val i = pm?.find(key) ?: -1
            if (i >= 0) {
                if (pm!!.flags[i] and Attr.ACCESSOR == 0) return PropIC(sh, chain?.toTypedArray(), i, DATA, null, null)
                val getter = (pm.at(i) as Accessor).getter
                return PropIC(sh, chain?.toTypedArray(), i, GETTER, null, null, codeOf(getter), builtin = (getter as? NativeFunction)?.intrinsic ?: 0)
            }
            val p = h.proto ?: return PropIC(sh, chain?.toTypedArray() ?: EMPTY_CHAIN, -1, ABSENT, null, null)
            if (chain == null) chain = ArrayList(4)
            if (chain.size >= MAX_DEPTH) return null
            hs = shapeOf(p)
            if (hs == null) {
                // a prototype without properties and without its own prototype: give it a map so it has a token
                p.ensureProps()
                hs = p.props!!.shape
            }
            chain.add(hs!!)
            h = p
        }
    }

    private fun codeOf(fn: Any?) = (fn as? dev.mooner.neonjs.vm.JSClosure)?.code

    /** Puts [e] first, keeping up to MAX_POLY - 1 previous entries for other receiver shapes. */
    private fun install(site: PropSite, e: PropIC) {
        val olds = ArrayList<PropIC>(MAX_POLY)
        var x = site.entry
        while (x != null && olds.size < MAX_POLY - 1) {
            if (x.shape !== e.shape) olds.add(x)
            x = x.link
        }
        var tail: PropIC? = null
        for (i in olds.indices.reversed()) tail = olds[i].withLink(tail)
        site.entry = if (tail != null) e.withLink(tail) else e
    }

    // ------------------------------------------------------------------ [[Set]]

    /** Performs `o[key] = v` with `o` as receiver; returns false when the assignment failed (strict-mode error). */
    @JvmStatic
    fun put(o: JSObject, site: PropSite, v: Any?): Boolean {
        val sh = o.shape ?: Shape.emptyShapeOf(o)
        var e = site.entry
        while (e != null) {
            if (e.shape === sh) {
                when (e.kind) {
                    STORE -> {
                        o.put(e.slot, v)
                        return true
                    }
                    ADD -> if (o.extensible) {
                        val c = e.chain
                        if (c == null || walk(o, c) != null) {
                            o.ensureProps().addTransition(e.next!!, v)
                            return true
                        }
                    }
                    SETTER -> {
                        val h = walk(o, e.chain!!)
                        if (h != null) {
                            // the setter itself can be replaced without a shape change
                            val setter = h.at(e.slot).cast<Accessor>().setter
                            if (setter is JSObject) {
                                setter.call(o, arrayOf(v))
                                return true
                            }
                        }
                    }
                }
            }
            e = e.link
        }
        return if (site.fills >= MAX_FILLS && sh != null) putFound(o, site, v, sh) else putMiss(o, site, v, sh)
    }

    /** As [getFound]. */
    private fun putFound(o: JSObject, site: PropSite, v: Any?, sh: Shape): Boolean {
        val e = sh.found(site, true)
        if (e != null) {
            if (e.kind == STORE) {
                o.put(e.slot, v)
                return true
            }
            if (e.kind == ADD && o.extensible && (e.chain == null || walk(o, e.chain) != null)) {
                o.ensureProps().addTransition(e.next!!, v)
                return true
            }
        }
        if (sh.shared) buildPut(o, site.key, sh)?.let { if (it.kind != SETTER) sh.keep(it.of(site)) }
        return o.set(site.key, v, o)
    }

    private fun putMiss(o: JSObject, site: PropSite, v: Any?, sh: Shape?): Boolean {
        val key = site.key
        if (sh != null && sh.cacheable && site.fills < MAX_FILLS) {
            site.fills++
            buildPut(o, key, sh)?.let { install(site, it) }
        }
        return o.set(key, v, o)
    }

    private fun buildPut(o: JSObject, key: Any, sh: Shape): PropIC? {
        if (!cacheableFor(o, key, sh)) return null
        val pm = o.props
        val i = pm?.find(key) ?: -1
        if (i >= 0) {
            val f = pm!!.flags[i]
            if (f and Attr.ACCESSOR != 0) {
                val setter = pm.at(i).cast<Accessor>().setter
                return if (setter is JSObject) PropIC(sh, EMPTY_CHAIN, i, SETTER, null, null, codeOf(setter)) else null
            }
            if (f and (Attr.ACCESSOR or Attr.WRITABLE) != Attr.WRITABLE) return null
            if (o.special and JSObject.WATCHED != 0) return null
            return PropIC(sh, null, i, STORE, null, null)
        }
        if (!o.extensible || !sh.shared) return null
        var h = o
        val chain = ArrayList<Shape>(4)
        while (true) {
            val p = h.proto ?: break
            if (chain.size >= MAX_DEPTH) return null
            val ps = shapeOf(p) ?: return null
            if (!cacheableFor(p, key, ps)) return null
            chain.add(ps)
            val pp = p.props
            val j = pp?.find(key) ?: -1
            if (j >= 0) {
                val f = pp!!.flags[j]
                if (f and Attr.ACCESSOR != 0) {
                    val setter = pp.at(j).cast<Accessor>().setter
                    if (setter !is JSObject) return null
                    return PropIC(sh, chain.toTypedArray(), j, SETTER, null, null, codeOf(setter))
                }
                if (f and Attr.WRITABLE == 0) return null
                break // writable data on a prototype: the receiver gets a new own property
            }
            h = p
        }
        val next = sh.append(key, Attr.ALL) ?: return null
        return PropIC(sh, if (chain.isEmpty()) null else chain.toTypedArray(), -1, ADD, next, null)
    }

    private val EMPTY_CHAIN = arrayOf<Shape>()
}

/** A global variable access site (LOAD_GLOBAL / LOAD_GLOBAL_TYPEOF / STORE_GLOBAL operand). */
class GlobalSite(@JvmField val name: String) {
    @JvmField var cache: GlobalIC? = null
    /** Number of cache fills; past a limit the site stops caching (megamorphic, e.g. globals added in a loop). */
    @JvmField var fills = 0

    override fun toString(): String = name
}

/**
 * Immutable global-access cache entry: either lexical binding [index] of the global environment identified by
 * [token], or data property [slot] of a global object whose map has [shape] while the environment's lexical epoch is
 * [epoch] (a newer lexical declaration could shadow the property). Holds no realm objects.
 */
class GlobalIC(@JvmField val token: Any?, @JvmField val index: Int, @JvmField val shape: Shape?, @JvmField val slot: Int, @JvmField val epoch: Int,
    /** A lexical binding that is a constant. */
    @JvmField val constant: Boolean = false,
    /** That constant's value where the optimizing tier compiles it in ([known]), else null: a primitive, which retains nothing. */
    @JvmField val value: Any? = null) {
    companion object {
        /** [v], a constant's value, if compiled code may hold it as one of its own: a number, a boolean, a BigInt of 64 bits. */
        fun known(v: Any?): Any? = if (v is Double || v is Boolean || v is JSBigInt && (v.isLong() || v.isUnsignedLong())) v else null
    }
}

object GlobalCache {
    @JvmStatic
    fun load(realm: Realm, site: GlobalSite, forTypeof: Boolean): Any? {
        val ge = realm.globalEnv
        val ic = site.cache
        if (ic != null) {
            if (ic.shape == null) {
                if (ic.token === ge.token) {
                    val v = ge.lexicalSlots[ic.index]!!.value
                    if (v !== Uninitialized) return v
                }
            } else {
                val pm = ge.global
                if (pm.shape === ic.shape && ge.lexicalEpoch == ic.epoch) return pm.at(ic.slot)
            }
        }
        fill(ge, site, false)
        return dev.mooner.neonjs.vm.Rt.loadGlobal(realm, site.name, forTypeof)
    }

    @JvmStatic
    fun store(realm: Realm, site: GlobalSite, value: Any?, strict: Boolean) {
        val ge = realm.globalEnv
        val ic = site.cache
        if (ic != null) {
            if (ic.shape == null) {
                if (ic.token === ge.token) {
                    val b = ge.lexicalSlots[ic.index]!!
                    if (b.mutable && b.value !== Uninitialized) {
                        b.value = value
                        return
                    }
                }
            } else {
                val pm = ge.global
                if (pm.shape === ic.shape && ge.lexicalEpoch == ic.epoch) {
                    pm.put(ic.slot, value)
                    return
                }
            }
        }
        fill(ge, site, true)
        dev.mooner.neonjs.vm.Rt.storeGlobal(realm, site.name, value, strict)
    }

    private const val MAX_FILLS = 32

    private fun fill(ge: GlobalEnv, site: GlobalSite, forStore: Boolean) {
        if (site.fills >= MAX_FILLS) return
        site.fills++
        val name = site.name
        val b = ge.lexical[name]
        if (b != null) {
            val i = ge.lexicalList.indexOf(b)
            if (i >= 0) site.cache = GlobalIC(ge.token, i, null, -1, 0, !b.mutable, if (b.mutable) null else GlobalIC.known(b.value))
            return
        }
        val g = ge.global
        if (g.special and JSObject.SPECIAL_ALL != 0) return
        val pm = g.props ?: return
        if (!pm.shape!!.cacheable) return
        val i = pm.find(name)
        if (i < 0) return
        val f = pm.flags[i]
        if (f and Attr.ACCESSOR != 0) return
        if (forStore && f and Attr.WRITABLE == 0) return
        site.cache = GlobalIC(null, -1, pm.shape, i, ge.lexicalEpoch)
    }
}

/**
 * A constructor's `prototype` (CodeBlock.instances): its [slot] in closures of [shape], and the empty shape [root] of
 * the plain objects whose prototype it is, which are those a construction makes: while the prototype's
 * [JSObject.childShapes] are [roots]. Null both where that changed more than a few times ([changes]: a class evaluated
 * again and again, a prototype each).
 */
class InstanceStart(
    @JvmField val shape: Shape, @JvmField val slot: Int, @JvmField val root: Shape?, @JvmField val roots: Any?, @JvmField val changes: Int,
)
