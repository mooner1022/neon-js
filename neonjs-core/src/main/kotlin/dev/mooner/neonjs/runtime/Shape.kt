package dev.mooner.neonjs.runtime

import java.util.concurrent.ConcurrentHashMap

/**
 * Structure token of a [PropertyMap], used by property inline caches.
 *
 * Invariant relied upon by the caches: two maps carrying the same *cacheable* shape have the same keys in the same
 * slots with the same attribute flags, and their owners have the same prototype and the same Java class. This holds
 * because
 *  - shared shapes form a transition tree whose root is specific to one (prototype object, owner class) pair, and a
 *    map only moves along tree edges when a property is appended;
 *  - every other structural change (delete, attribute change, prototype change of a non-replayable map, slot
 *    compaction) gives the map a fresh [unique] shape that no other map ever carries.
 *
 * Transition trees are per prototype object, so they are only touched by the agent that owns that object (contexts
 * are single-threaded) and never shared between contexts; they die with their prototype.
 *
 * Objects with overridden `[[Get]]`/`[[Set]]`/`[[HasProperty]]` (proxies, host objects, namespaces...) carry [UNCACHEABLE],
 * their maps an [uncacheable] shape.
 */
class Shape private constructor(
    /** Key appended by the edge from the parent (null for roots and unique shapes). */
    @JvmField val key: Any?,
    /** Attribute flags of [key]. */
    @JvmField val attrs: Int,
    /** Number of slots described (meaningful for shared shapes only). */
    @JvmField val size: Int,
    /** The tree's size counter, shared by its shapes (a root makes it); null for unique shapes. */
    tree: Tree?,
    /** Owner class (roots only). */
    @JvmField val ownerClass: Class<*>?,
    @JvmField val cacheable: Boolean,
    /**
     * The entries of the maps that have this shape: the first [size] of a shared shape's (see [Layout]), all of another's,
     * which has one map. (Null for [UNCACHEABLE] alone, which no map has.) Only the thread that runs the context reads it.
     */
    @JvmField val layout: Layout?,
    /** Whether an array index (an Int, or a string past the ints) is among the keys of a shared shape. */
    @JvmField val hasIndexKeys: Boolean,
) {
    /**
     * Not the root itself: a shape held elsewhere (an inline cache of code shared by the engine's contexts, the
     * optimizing tier's code) keeps the shapes below it alive, not its whole tree (with their layouts) once its context
     * is gone.
     */
    private val tree: Tree? = tree ?: if (ownerClass != null) Tree() else null

    /** True when the shape belongs to a transition tree (append transitions are deterministic). */
    @JvmField val shared: Boolean = ownerClass != null || tree != null

    /** The enumerable keys of the objects of this (cacheable) shape: an EnumCache.Entry, or null until asked (EnumCache). */
    @JvmField var enumCache: Any? = null

    /** The shape of this (shared) shape's objects once frozen (PropertyMap.freeze), or null until one was. */
    @JvmField var frozen: Shape? = null

    /** Whether it is that of the results iterators give, `value` and `done` alone (Iteration.createIterResult; a program's literal, too). */
    @JvmField var iterResult = false

    /** The Array.prototype to be told of changes of the object that has this (unique) shape ([PropertyMap.watch]); weak, since code holds shapes. */
    @JvmField var watch: java.lang.ref.WeakReference<JSObject>? = null

    /**
     * Single transition (Shape) or a map of them (ConcurrentHashMap<TransitionKey, Shape>: [appended] reads it on any
     * thread).
     */
    private var transitions: Any? = null

    /**
     * What sites that saw too many shapes for a cache of their own found for their keys in objects of this (shared) shape
     * (PropCache), each entry where its key's hash says, those of [[Set]] one further on.
     */
    private var found: Array<PropIC?>? = null

    fun found(site: PropSite, put: Boolean): PropIC? {
        val t = found ?: return null
        val e = t[(if (put) site.hash + 1 else site.hash) and t.size - 1]
        return if (e != null && e.key === site.key && e.kind >= PropCache.STORE == put) e else null
    }

    /** [e] is in [found] from here on, in place of what was there where the table is not to grow. */
    fun keep(e: PropIC) {
        var t = found
        if (t == null) {
            t = arrayOfNulls(4)
            if (!grow(4)) return
            found = t
        }
        while (true) {
            val at = at(e, t!!)
            val o = t[at]
            if (o == null || o.key === e.key && at(o, t) == at || t.size == MAX_FOUND || !grow(t.size)) {
                t[at] = e
                return
            }
            val wider = arrayOfNulls<PropIC>(t.size * 2)
            for (x in t) if (x != null) wider[at(x, wider)] = x
            t = wider
            found = t
        }
    }

    private fun at(e: PropIC, t: Array<PropIC?>) = (if (e.kind >= PropCache.STORE) e.hash + 1 else e.hash) and t.size - 1

    /** Whether the tree may take [n] entries more of [found] (a few to a shape's size). */
    private fun grow(n: Int): Boolean {
        val tr = tree ?: return false
        if (tr.size >= MAX_TREE_SIZE) return false
        tr.size += n shr 2
        return true
    }

    /** Number of shapes in a tree (a layout copied counts as some, by its size). */
    class Tree {
        @JvmField var size = 1
    }

    private data class TransitionKey(val key: Any, val attrs: Int)

    /** Shape after appending [key] with [attrs], or null where the map is to have a shape of its own: the tree is full, or the map too large. */
    fun append(key: Any, attrs: Int): Shape? {
        if (!shared || size >= MAX_SHARED_SIZE) return null
        val t = transitions
        if (t is Shape) {
            if (t.attrs == attrs && t.key == key) return t
        } else if (t != null) {
            @Suppress("UNCHECKED_CAST")
            (t as ConcurrentHashMap<TransitionKey, Shape>)[TransitionKey(key, attrs)]?.let { return it }
        }
        val tr = tree!!
        if (tr.size >= MAX_TREE_SIZE) return null
        // on in this shape's layout where no other shape did, else in a copy of its entries
        var l = layout!!
        if (l.used != size || size == 0) {
            l = l.copy(size, maxOf(4, size + 1))
            tr.size += size shr 2
        }
        l.add(key, attrs)
        tr.size++
        val child = Shape(key, attrs, size + 1, tr, null, true, l, hasIndexKeys || PK.arrayIndex(key) >= 0)
        when (t) {
            null -> transitions = child
            is Shape -> {
                val m = ConcurrentHashMap<TransitionKey, Shape>()
                m[TransitionKey(t.key!!, t.attrs)] = t
                m[TransitionKey(key, attrs)] = child
                transitions = m
            }
            else -> {
                @Suppress("UNCHECKED_CAST") val m = t as ConcurrentHashMap<TransitionKey, Shape>
                m[TransitionKey(key, attrs)] = child
            }
        }
        return child
    }

    /**
     * The shape [append] gave for [key] with [attrs] before; null where it was not asked yet. Changes nothing, and may be
     * called by any thread (a compiler's): it may miss what the thread that runs the context adds meanwhile.
     */
    fun appended(key: Any, attrs: Int): Shape? {
        val t = transitions ?: return null
        if (t is Shape) return if (t.attrs == attrs && t.key == key) t else null
        @Suppress("UNCHECKED_CAST")
        return (t as ConcurrentHashMap<TransitionKey, Shape>)[TransitionKey(key, attrs)]
    }

    /** The shape after appending [keys] (distinct) in order, key i with attributes `attrs[i]`; null as [append]'s. */
    fun appendAll(keys: Array<Any>, attrs: IntArray): Shape? {
        var s = this
        for (i in keys.indices) s = s.append(keys[i], attrs[i]) ?: return null
        return s
    }

    /** [appendAll] with every key's attributes [attrs]. */
    fun appendAll(keys: Array<Any>, attrs: Int = Attr.ALL): Shape? {
        var s = this
        for (k in keys) s = s.append(k, attrs) ?: return null
        return s
    }

    /**
     * Whether this shape is of the tree of [root] (an empty shape; null has none): what is made of a shape kept from
     * another object holds for one whose empty shape is [root].
     */
    fun isUnder(root: Shape?): Boolean = root != null && tree != null && tree === root.tree

    override fun toString(): String = when {
        !cacheable -> "Shape(uncacheable)"
        !shared -> "Shape(unique@${Integer.toHexString(System.identityHashCode(this))})"
        else -> "Shape(size=$size, key=$key)"
    }

    companion object {
        /** Maps with more properties than this are kept in dictionary mode. */
        const val MAX_SHARED_SIZE = 128

        /** Most entries of a shape's [found]. */
        private const val MAX_FOUND = 64

        /** Bound on the number of shapes per transition tree (bounds memory under adversarial key patterns). */
        const val MAX_TREE_SIZE = 16384

        /** Shape of an object without a map that has exotic `[[Get]]`/`[[Set]]`: never cached. */
        @JvmField val UNCACHEABLE = Shape(null, 0, 0, null, null, false, null, false)

        /** The shape of a map whose owner has [UNCACHEABLE], with its own layout [l]. */
        @JvmStatic fun uncacheable(l: Layout): Shape = Shape(null, 0, 0, null, null, false, l, false)

        /** A fresh token not shared with any other map, for one whose own layout is [l]. */
        @JvmStatic fun unique(l: Layout): Shape = Shape(null, 0, 0, null, null, true, l, false)

        @JvmStatic fun newRoot(cls: Class<*>): Shape = Shape(null, 0, 0, null, cls, true, Layout.NONE, false)

        private const val SPECIAL_ACCESS = JSObject.SPECIAL_GET or JSObject.SPECIAL_SET or JSObject.SPECIAL_HAS

        /**
         * Shape of an object that has no [PropertyMap] yet (or the root for a new map): the empty root of its
         * (prototype, class) tree. Null when the object has no prototype (such maps start in dictionary mode).
         */
        @JvmStatic
        fun emptyShapeOf(o: JSObject): Shape? {
            // (a typed array is exotic in its numeric keys only, which no cache takes: JSTypedArray.icSafeKey)
            if (o.special and SPECIAL_ACCESS != 0 && o !is dev.mooner.neonjs.builtins.JSTypedArray) return UNCACHEABLE
            val p = o.proto ?: return null
            val c = p.childShapes
            val cls = o.javaClass
            if (c is Shape) {
                if (c.ownerClass === cls) return c
            } else if (c is Roots && c.first.ownerClass === cls) return c.first
            return rootSlow(p, cls)
        }

        /**
         * The roots of a prototype whose objects are of several classes (Object.prototype's: plain objects, arguments
         * objects and others): the plain objects' (or else the first class's) found without a lookup, the others by class.
         */
        private class Roots(@JvmField val first: Shape, @JvmField val byClass: HashMap<Class<*>, Shape>)

        /** The empty shape of the plain objects whose prototype has [childShapes] (JSObject.childShapes), or null: none was made. */
        fun plainRoot(childShapes: Any?): Shape? = when (childShapes) {
            is Shape -> childShapes.takeIf { it.ownerClass === JSObject::class.java }
            is Roots -> childShapes.first.takeIf { it.ownerClass === JSObject::class.java }
            else -> null
        }

        private fun rootSlow(p: JSObject, cls: Class<*>): Shape {
            val c = p.childShapes
            if (c == null) {
                val r = newRoot(cls)
                p.childShapes = r
                return r
            }
            if (c is Shape) {
                if (c.ownerClass === cls) return c
                val m = HashMap<Class<*>, Shape>(4)
                m[c.ownerClass!!] = c
                val r = newRoot(cls)
                m[cls] = r
                p.childShapes = Roots(if (cls === JSObject::class.java) r else c, m)
                return r
            }
            val roots = c as Roots
            val r = roots.byClass.getOrPut(cls) { newRoot(cls) }
            if (cls === JSObject::class.java && roots.first !== r) p.childShapes = Roots(r, roots.byClass)
            return r
        }
    }
}
