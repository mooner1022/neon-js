package dev.mooner.neonjs.builtins

import dev.mooner.neonjs.runtime.*
import dev.mooner.neonjs.vm.*
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/**
 * Insertion-ordered hash table with tombstones, a Map's or (without [hasValues]) a Set's: the entries in arrays, in the
 * order they were added, chained by index within a bucket. An iterator finds its place again by the entries' numbers after a
 * compaction, so iteration observes additions and deletions as the spec requires.
 */
class OrderedTable(private val hasValues: Boolean) {
    /** The keys as [canon] gives them, [Tomb] where the entry was deleted. */
    private var keys: Array<Any?> = NONE
    private var values: Array<Any?> = NONE
    /** Of entry i its key's hash at 2i, and at 2i + 1 the next entry of its bucket + 1 (0: none). */
    private var links: IntArray = NO_BUCKETS
    /** The first entry of each bucket + 1 (0: none); a power of two, twice the entries the arrays have room for. */
    private var buckets: IntArray = NO_BUCKETS
    /** Entries used, the deleted ones with them. */
    private var used = 0
    private var tombstones = 0
    /**
     * Whether keys go by [seededHash]: from the first chain longer than [MAX_CHAIN] on. Keys of one hash are easy to
     * make (strings of "Aa" and "BB"), and n of them in one chain take n^2 steps.
     */
    private var seeded = false
    /**
     * Each entry has a number, one added later a larger one. A cursor keeps that of the last entry it gave
     * ([TableCursor.last]), and finds its place by it once entries were moved ([moves]). So the table knows of no cursor:
     * those dropped half way (`map.keys().next().value`, the oldest key of a cache) cost it nothing. Null while entry i's
     * number is [next] - [used] + i, as it is until entries are moved with a cursor about ([open]).
     */
    private var numbers: LongArray? = null
    /** The number of the entry added next. */
    private var next = 0L
    /** How often entries were moved. */
    private var moves = 0L
    /** No entry before this one is left: a queue's or a cache's oldest key is found without a look at those deleted. */
    private var first = 0
    /** The cursors that have not come to their end, those dropped among them. */
    private var open = 0L

    private object Tomb

    val size: Int get() = used - tombstones

    private fun hash(k: Any?): Int {
        if (seeded) return seededHash(k)
        return mixed(when (k) {
            is String -> k.hashCode()
            // (small integers by their value: the bits of their doubles differ in the high ones only)
            is Double -> { val i = k.toInt(); if (i.toDouble() == k) i else k.hashCode() }
            null -> 0
            else -> k.hashCode()
        })
    }

    private fun mixed(hash: Int): Int = (hash * -0x61c88647).let { it xor (it ushr 15) }

    /** The entry of key [k] ([canon]), whose hash is [h], or -1. */
    private fun find(k: Any?, h: Int): Int {
        val links = links
        var i = buckets[h and (buckets.size - 1)] - 1
        while (i >= 0) {
            if (links[2 * i] == h) {
                val key = keys[i]
                if (key === k || same(key, k)) return i
            }
            i = links[2 * i + 1] - 1
        }
        return -1
    }

    fun find(k: Any?): Int = when (k) {
        is JSObject -> search(hashOf(k)) { it === k }
        is String -> findString(k)
        is Double -> findNumber(k)
        else -> canon(k).let { find(it, hash(it)) }
    }

    fun get(k: Any?): Any? {
        val i = find(k)
        return if (i < 0) Undefined else valueAt(i)
    }

    private fun valueAt(i: Int): Any? = if (hasValues) values[i] else keys[i]

    fun has(k: Any?): Boolean = find(k) >= 0

    // Of keys known to be ints, numbers or strings, as they are, called by compiled code (JsCodegen.keyed): each finds its
    // entry in its own body, for ART makes a call of each method called that is more than a few instructions long.

    /** The entry whose hash is [h] and whose key is [same], or -1. */
    private inline fun search(h: Int, same: (Any?) -> Boolean): Int {
        val links = links
        var e = buckets[h and (buckets.size - 1)] - 1
        while (e >= 0) {
            if (links[2 * e] == h && same(keys[e])) return e
            e = links[2 * e + 1] - 1
        }
        return -1
    }

    private inline fun hashOf(k: JSObject): Int = if (seeded) seededHash(k) else mixed(k.hashCode())
    private inline fun hashOf(k: String): Int = if (seeded) seededHash(k) else mixed(k.hashCode())
    private inline fun hashOf(k: Int): Int = if (seeded) seededHash(k.toDouble()) else mixed(k)
    private inline fun hashOf(k: Double): Int {
        val i = k.toInt()
        // (-0 is the key 0)
        return if (seeded) seededHash(k + 0.0) else mixed(if (i.toDouble() == k) i else k.hashCode())
    }

    private inline fun sameNumber(key: Any?, k: Double): Boolean {
        if (key !is Double) return false
        val d: Double = key
        return d == k || d != d && k != k
    }

    /** (one character without String.equals, whose call takes ART longer than all the rest) */
    private inline fun sameString(key: Any?, k: String): Boolean {
        if (key === k) return true
        if (key !is String) return false
        val n = key.length
        return n == k.length && (n == 0 || key[0] == k[0] && (n == 1 || key == k))
    }

    private fun findNumber(k: Double): Int = search(hashOf(k)) { sameNumber(it, k) }
    private fun findString(k: String): Int = search(hashOf(k)) { sameString(it, k) }

    fun get(k: Int): Any? {
        val i = search(hashOf(k)) { it is Double && it == k.toDouble() }
        return if (i < 0) Undefined else values[i]
    }
    fun get(k: Double): Any? {
        val i = search(hashOf(k)) { sameNumber(it, k) }
        return if (i < 0) Undefined else values[i]
    }
    fun get(k: String): Any? {
        val i = search(hashOf(k)) { sameString(it, k) }
        return if (i < 0) Undefined else values[i]
    }
    fun has(k: Int): Boolean = search(hashOf(k)) { it is Double && it == k.toDouble() } >= 0
    fun has(k: Double): Boolean = search(hashOf(k)) { sameNumber(it, k) } >= 0
    fun has(k: String): Boolean = search(hashOf(k)) { sameString(it, k) } >= 0

    /** As [set]; the number is boxed where it is added. */
    fun set(k: Int, v: Any?) {
        val h = hashOf(k)
        val i = search(h) { it is Double && it == k.toDouble() }
        if (i < 0) append(Ops.num(k), h, v) else if (hasValues) values[i] = v
    }
    fun set(k: Double, v: Any?) {
        val h = hashOf(k)
        val i = search(h) { sameNumber(it, k) }
        if (i < 0) append(Ops.num(k + 0.0), h, v) else if (hasValues) values[i] = v
    }
    fun set(k: String, v: Any?) {
        val h = hashOf(k)
        val i = search(h) { sameString(it, k) }
        if (i < 0) append(k, h, v) else if (hasValues) values[i] = v
    }

    /** Sets the value of [k] (a Set's: adds [k], whatever [v] is). */
    fun set(k: Any?, v: Any?) {
        val key = canon(k)
        val h = hash(key)
        val i = find(key, h)
        if (i < 0) append(key, h, v) else if (hasValues) values[i] = v
    }

    /** A Set's add. */
    fun add(k: Any?) = set(k, k)

    private fun append(key: Any?, hash: Int, v: Any?) {
        var h = hash
        if (!seeded && longChain(h)) {
            seeded = true
            for (i in 0 until used) if (keys[i] !== Tomb) links[2 * i] = hash(keys[i])
            relink()
            h = hash(key)
        }
        if (used == keys.size) resize(maxOf(4, used * 2))
        val n = used++
        keys[n] = key
        if (hasValues) values[n] = v
        numbers?.let { it[n] = next }
        next++
        link(n, h)
    }

    private fun link(i: Int, h: Int) {
        val b = h and (buckets.size - 1)
        links[2 * i] = h
        links[2 * i + 1] = buckets[b]
        buckets[b] = i + 1
    }

    private fun longChain(h: Int): Boolean {
        var i = buckets[h and (buckets.size - 1)]
        var n = 0
        while (i != 0) {
            if (++n > MAX_CHAIN) return true
            i = links[2 * i - 1]
        }
        return false
    }

    /** Room for [n] entries, those there kept in their places. */
    private fun resize(n: Int) {
        if (n > MAX_CAPACITY) throw JSException.rangeError("${if (hasValues) "Map" else "Set"} maximum size exceeded")
        keys = keys.copyOf(n)
        if (hasValues) values = values.copyOf(n)
        links = links.copyOf(2 * n)
        numbers = numbers?.copyOf(n)
        buckets = IntArray(2 * n)
        relink()
    }

    /** Fills the buckets anew by the entries' hashes in [links]. */
    private fun relink() {
        buckets.fill(0)
        for (i in 0 until used) if (keys[i] !== Tomb) link(i, links[2 * i])
    }

    fun delete(k: Any?): Boolean {
        val i = find(k)
        if (i < 0) return false
        val b = links[2 * i] and (buckets.size - 1)
        if (buckets[b] == i + 1) buckets[b] = links[2 * i + 1]
        else {
            var p = buckets[b] - 1
            while (links[2 * p + 1] != i + 1) p = links[2 * p + 1] - 1
            links[2 * p + 1] = links[2 * i + 1]
        }
        keys[i] = Tomb
        if (hasValues) values[i] = null
        tombstones++
        if (i == first) {
            var f = i + 1
            while (f < used && keys[f] === Tomb) f++
            first = f
        }
        if (tombstones >= 16 && tombstones * 2 >= used) compact()
        return true
    }

    fun clear() {
        moves++
        numbers = null
        keys = NONE
        values = NONE
        links = NO_BUCKETS
        buckets = NO_BUCKETS
        used = 0
        first = 0
        tombstones = 0
    }

    /** Moves the entries over the deleted ones. */
    private fun compact() {
        val n = size
        var room = 4
        while (room <= n) room *= 2
        val ks = arrayOfNulls<Any?>(room)
        val vs = if (hasValues) arrayOfNulls<Any?>(room) else NONE
        val ls = IntArray(2 * room)
        val ns = if (open != 0L) LongArray(room) else null
        var to = 0
        for (i in 0 until used) {
            if (keys[i] === Tomb) continue
            ks[to] = keys[i]
            if (hasValues) vs[to] = values[i]
            ls[2 * to] = links[2 * i]
            if (ns != null) ns[to] = number(i)
            to++
        }
        numbers = ns
        moves++
        keys = ks
        values = vs
        links = ls
        buckets = IntArray(2 * room)
        used = n
        first = 0
        tombstones = 0
        relink()
    }

    fun cursor(): TableCursor {
        open++
        return TableCursor(this).also {
            it.pos = first
            it.moves = moves
        }
    }

    /** One at the place of [c]. */
    fun cursor(c: TableCursor): TableCursor = cursor().also {
        it.pos = c.pos
        it.last = c.last
        it.moves = c.moves
        if (c.done) end(it)
    }

    /** [c] is at its end for good. */
    private fun end(c: TableCursor) {
        c.done = true
        open--
    }

    private fun number(i: Int): Long = numbers.let { if (it != null) it[i] else next - used + i }

    /** The place of [c], from before entries were moved: the first entry after the last it gave. */
    private fun place(c: TableCursor) {
        c.moves = moves
        var from = 0
        var to = used
        while (from < to) {
            val m = (from + to) ushr 1
            if (number(m) <= c.last) from = m + 1 else to = m
        }
        c.pos = from
    }

    /** Advances [c]; returns false when exhausted. */
    fun advance(c: TableCursor): Boolean {
        if (c.done) return false
        if (c.moves != moves) place(c)
        while (c.pos < used) {
            val i = c.pos++
            if (keys[i] !== Tomb) {
                c.last = number(i)
                c.key = keys[i]
                c.value = valueAt(i)
                return true
            }
        }
        end(c)
        return false
    }

    /** The keys ([values]: the values) from [c] on, which is past the end then. */
    fun rest(c: TableCursor, values: Boolean): Array<Any?> {
        if (c.done) return NONE
        if (c.moves != moves) place(c)
        val from = if (values && hasValues) this.values else keys
        val out = arrayOfNulls<Any>(size)
        var n = 0
        for (i in c.pos until used) if (keys[i] !== Tomb) out[n++] = from[i]
        c.pos = used
        advance(c)
        return if (n == out.size) out else out.copyOf(n)
    }

    /** Snapshot-free forEach that tolerates mutation. */
    inline fun forEachLive(f: (Any?, Any?) -> Unit) {
        val c = cursor()
        while (advance(c)) f(c.key, c.value)
    }

    private companion object {
        /** Entries of one bucket after which the keys go by [seededHash] (a table has at most one for two buckets). */
        const val MAX_CHAIN = 64
        const val MAX_CAPACITY = 1 shl 29
        val NONE = arrayOfNulls<Any?>(0)
        /** The one bucket of a table without entries: never written. */
        val NO_BUCKETS = IntArray(1)
        val SEED = java.security.SecureRandom().nextInt()

        /** The key kept for [k]: +0 for -0, a string's characters in a String. */
        fun canon(k: Any?): Any? = when (k) {
            is String -> k
            is Double -> if (k == 0.0) 0.0 else k
            is CharSequence -> k.toString()
            else -> k
        }

        /** SameValueZero of two keys ([canon]). */
        fun same(a: Any?, b: Any?): Boolean = when (a) {
            is String -> b is String && a == b
            is Double, is JSBigInt -> Ops.sameValueZero(a, b)
            else -> a !== Tomb && Ops.sameValueZero(a, b)
        }

        /** A hash of [k] no script can predict, by the process's seed. */
        fun seededHash(k: Any?): Int {
            var h = SEED
            when (k) {
                is String -> for (i in 0 until k.length) h = mix(h, k[i].code)
                is Double -> { val b = java.lang.Double.doubleToLongBits(k); h = mix(mix(h, b.toInt()), (b ushr 32).toInt()) }
                is JSBigInt -> { h = mix(h, k.signum()); for (v in k.ints()) h = mix(h, v) }
                null -> {}
                else -> h = mix(h, k.hashCode())
            }
            h = (h xor (h ushr 16)) * -0x7a143595
            h = (h xor (h ushr 13)) * -0x3d4d51cb
            return h xor (h ushr 16)
        }

        private fun mix(h: Int, v: Int): Int = (h xor v) * -0x61c88647 + (h ushr 15)
    }
}

class TableCursor(@JvmField val table: OrderedTable) : HeldEntry() {
    /** The entry to look at next, while the table's are where they were ([moves]); [last]: the number of the last one given. */
    @JvmField var pos = 0
    @JvmField var last = -1L
    @JvmField var moves = 0L
    /** Past the end for good. */
    @JvmField var done = false
}

/** An entry `[key, value]` of a Map, or of an array's `entries()`, that is only taken apart: no array is made (Iteration.stepEntry). */
open class HeldEntry {
    @JvmField var key: Any? = null
    @JvmField var value: Any? = null
}

class JSMapObject(proto: JSObject?, @JvmField val isSet: Boolean) : JSObject(proto) {
    @JvmField val table = OrderedTable(!isSet)
}

class CollectionIterator(proto: JSObject?, @JvmField var cursor: TableCursor?, @JvmField val kind: Int) : JSObject(proto)

/** A Map iterator over a host Map ([ForeignMap.mapCursor]): [kind] 0 keys, 1 values, 2 entries. */
class ForeignMapIterator(proto: JSObject?, @JvmField var next: (() -> Array<Any?>?)?, @JvmField val kind: Int) : JSObject(proto)

class JSWeakCollection(proto: JSObject?, @JvmField val isSet: Boolean) : JSObject(proto) {
    @JvmField val table = WeakTable()
}

class JSWeakRef(proto: JSObject?, target: Any) : JSObject(proto) {
    @JvmField val ref = WeakReference(target)
}

class JSFinalizationRegistry(proto: JSObject?, @JvmField val cleanup: JSObject, @JvmField val realm: Realm) : JSObject(proto) {
    class Cell(target: Any, val held: Any?, val token: Any?, q: ReferenceQueue<Any>, val owner: JSFinalizationRegistry) : WeakReference<Any>(target, q)
    val registered = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Cell, Boolean>())
    val queue = ReferenceQueue<Any>()
}

internal object CollectionBuiltins {
    fun canBeHeldWeakly(v: Any?): Boolean = v is JSObject || (v is JSSymbol && v.registryKey == null)

    fun install(realm: Realm) {
        installMapSet(realm, false)
        installMapSet(realm, true)
        installWeak(realm, false)
        installWeak(realm, true)
        installWeakRef(realm)
        installFinalization(realm)
    }

    /** A step of Map or Set iterator [it] ([realm]: its next's): the next key, value or entry, or NotFound at the end (for good). */
    fun step(realm: Realm, it: CollectionIterator): Any? {
        val c = it.cursor
        if (c == null || !c.table.advance(c)) {
            it.cursor = null
            return NotFound
        }
        return when (it.kind) {
            0 -> c.key
            1 -> c.value
            else -> JSArray.of(realm.arrayPrototype, arrayOf(c.key, c.value))
        }
    }

    private val MAP = methods(false)
    private val SET = methods(true)

    private fun thisMap(t: Any?, m: String, isSet: Boolean): JSMapObject {
        if (t is JSMapObject && t.isSet == isSet) return t
        typeErr("Method ${if (isSet) "Set" else "Map"}.prototype.$m called on incompatible receiver ${Ops.describe(t)}")
    }

    /** A host Map shown as a JS Map (Map's methods only: GraalJS gives Java Sets no Set methods). */
    private fun foreign(t: Any?, isSet: Boolean): ForeignMap? =
        if (!isSet && t is JSObject && t.special and JSObject.FOREIGN_MAP != 0) t as? ForeignMap else null

    private fun mapIterator(realm: Realm, t: Any?, m: String, kind: Int): JSObject {
        val fm = foreign(t, false)
        return if (fm != null) ForeignMapIterator(realm.mapIteratorPrototype, fm.mapCursor(), kind)
        else CollectionIterator(realm.mapIteratorPrototype, thisMap(t, m, false).table.cursor(), kind)
    }

    /** What Map.prototype and Set.prototype have first. */
    private fun methods(isSet: Boolean) = NativeDefs {
        method("clear", 0) { _, t, _, _ ->
            val fm = foreign(t, isSet)
            if (fm != null) fm.mapClear() else thisMap(t, "clear", isSet).table.clear()
            Undefined
        }
        method("delete", 1) { _, t, args, _ -> foreign(t, isSet)?.mapDelete(args.arg(0)) ?: thisMap(t, "delete", isSet).table.delete(args.arg(0)) }.intrinsic =
            if (isSet) Direct.SET_DELETE else Direct.MAP_DELETE
        method("has", 1) { _, t, args, _ -> foreign(t, isSet)?.mapHas(args.arg(0)) ?: thisMap(t, "has", isSet).table.has(args.arg(0)) }.intrinsic =
            if (isSet) dev.mooner.neonjs.runtime.MathIntrinsic.SET_HAS else dev.mooner.neonjs.runtime.MathIntrinsic.MAP_HAS
        method("forEach", 1) { _, t, args, _ ->
            val fm = foreign(t, isSet)
            if (fm != null) {
                val cb = callable(args.arg(0))
                val next = fm.mapCursor()
                while (true) {
                    val e = next() ?: break
                    cb.call(args.arg(1), arrayOf(e[1], e[0], t))
                }
            } else {
                val m = thisMap(t, "forEach", isSet)
                val cb = callable(args.arg(0))
                m.table.forEachLive { k, v -> cb.call(args.arg(1), arrayOf(if (isSet) k else v, k, m)) }
            }
            Undefined
        }
        getter("size") { _, t, _, _ -> (foreign(t, isSet)?.mapSize() ?: thisMap(t, "size", isSet).table.size).toDouble() }.intrinsic = if (isSet) Direct.SET_SIZE else Direct.MAP_SIZE
        if (isSet) {
            method("add", 1) { _, t, args, _ ->
                val m = thisMap(t, "add", true)
                val v = args.arg(0)
                m.table.add(v)
                m
            }.intrinsic = dev.mooner.neonjs.runtime.MathIntrinsic.SET_ADD
        } else {
            method("get", 1) { _, t, args, _ -> foreign(t, false)?.mapGet(args.arg(0)) ?: thisMap(t, "get", false).table.get(args.arg(0)) }.intrinsic = dev.mooner.neonjs.runtime.MathIntrinsic.MAP_GET
            method("set", 2) { _, t, args, _ ->
                val fm = foreign(t, false)
                if (fm != null) {
                    fm.mapSet(args.arg(0), args.arg(1))
                    return@method t
                }
                val m = thisMap(t, "set", false)
                m.table.set(args.arg(0), args.arg(1))
                m
            }.intrinsic = dev.mooner.neonjs.runtime.MathIntrinsic.MAP_SET
            method("getOrInsert", 2) { _, t, args, _ ->
                val fm = foreign(t, false)
                if (fm != null) {
                    val k = args.arg(0)
                    if (!fm.mapHas(k)) fm.mapSet(k, args.arg(1))
                    return@method fm.mapGet(k)
                }
                val m = thisMap(t, "getOrInsert", false)
                val k = args.arg(0)
                if (!m.table.has(k)) m.table.set(k, args.arg(1))
                m.table.get(k)
            }
            method("getOrInsertComputed", 2) { _, t, args, _ ->
                val fm = foreign(t, false)
                if (fm != null) {
                    val cb = callable(args.arg(1))
                    var k = args.arg(0)
                    if (k is Double && k == 0.0) k = 0.0
                    if (fm.mapHas(k)) return@method fm.mapGet(k)
                    val v = cb.call(Undefined, arrayOf(k))
                    fm.mapSet(k, v)
                    return@method v
                }
                val m = thisMap(t, "getOrInsertComputed", false)
                val cb = callable(args.arg(1))
                var k = args.arg(0)
                if (k is Double && k == 0.0) k = 0.0
                if (m.table.has(k)) m.table.get(k)
                else {
                    val v = cb.call(Undefined, arrayOf(k))
                    m.table.set(k, v)
                    v
                }
            }
        }
    }

    private fun installMapSet(realm: Realm, isSet: Boolean) {
        val name = if (isSet) "Set" else "Map"
        val proto = BuiltinObject(realm, realm.objectPrototype)
        realm.intrinsics["%$name.prototype%"] = proto
        val ctor = makeCtor(realm, name, 0, proto) { f, _, args, nt ->
            if (nt == null) typeErr("Constructor $name requires 'new'")
            val o = JSMapObject(Ops.getPrototypeFromConstructor(nt) { it.intrinsic("%$name.prototype%") }, isSet)
            val iterable = args.arg(0)
            if (iterable !== Undefined && iterable !== Null) {
                val adder = o.get(if (isSet) "add" else "set", o)
                if (!Ops.isCallable(adder)) typeErr("'${if (isSet) "add" else "set"}' returned for property is not a function")
                val rec = Iteration.getIterator(f.realm, iterable, false)
                // (the original add or set: what it does to a new collection, without the call)
                val direct = adder is NativeFunction && adder.intrinsic == (if (isSet) MathIntrinsic.SET_ADD else MathIntrinsic.MAP_SET)
                while (true) {
                    val next = Iteration.stepValue(rec)
                    if (next === NotFound) break
                    try {
                        if (isSet) if (direct) o.table.add(next) else (adder as JSObject).call(o, arrayOf(next))
                        else {
                            if (next !is JSObject) typeErr("Iterator value ${Ops.toDisplayString(next)} is not an entry object")
                            val k = next.get(0, next)
                            val v = next.get(1, next)
                            if (direct) o.table.set(k, v) else (adder as JSObject).call(o, arrayOf(k, v))
                        }
                    } catch (t: Throwable) {
                        Iteration.closeAndRethrow(rec, t)
                    }
                }
            }
            o
        }
        ctor.intrinsic = if (isSet) Direct.NEW_SET else Direct.NEW_MAP
        if (isSet) realm.setPrototype = proto else realm.mapPrototype = proto
        realm.intrinsics["%$name%"] = ctor
        realm.global(name, ctor)
        ctor.getter(realm, JSSymbol.species) { _, t, _, _ -> t }
        (if (isSet) SET else MAP).installOn(proto, realm)
        val iterProto = BuiltinObject(realm, realm.iteratorPrototype)
        if (isSet) realm.setIteratorPrototype = iterProto else realm.mapIteratorPrototype = iterProto
        iterProto.function(realm, "next", 0) { f, t, _, _ ->
            if (t is ForeignMapIterator) {
                val e = t.next?.invoke()
                if (e == null) {
                    t.next = null
                    return@function Iteration.createIterResult(f.realm, Undefined, true)
                }
                val v: Any? = when (t.kind) {
                    0 -> e[0]
                    1 -> e[1]
                    else -> Builtins.arrayOf(f.realm, listOf(e[0], e[1]))
                }
                return@function Iteration.createIterResult(f.realm, v, false)
            }
            val it = t as? CollectionIterator ?: typeErr("next method called on incompatible receiver")
            val v = step(f.realm, it)
            if (v === NotFound) Iteration.createIterResult(f.realm, Undefined, true) else Iteration.createIterResult(f.realm, v, false)
        }.also { if (isSet) realm.setIteratorNext = it else realm.mapIteratorNext = it }
        iterProto.value(JSSymbol.toStringTag, "$name Iterator", Attr.CONFIGURABLE)
        if (isSet) {
            val values = proto.function(realm, "values", 0) { f, t, _, _ -> CollectionIterator(f.realm.setIteratorPrototype, thisMap(t, "values", true).table.cursor(), 0) }
            proto.defineOwn("keys", values, Attr.WC)
            proto.defineOwn(JSSymbol.iterator, values, Attr.WC)
            proto.method(realm, "entries", 0) { f, t, _, _ -> CollectionIterator(f.realm.setIteratorPrototype, thisMap(t, "entries", true).table.cursor(), 2) }
            SetMethods.install(realm, proto)
        } else {
            proto.method(realm, "keys", 0) { f, t, _, _ -> mapIterator(f.realm, t, "keys", 0) }
            proto.method(realm, "values", 0) { f, t, _, _ -> mapIterator(f.realm, t, "values", 1) }
            val entries = proto.function(realm, "entries", 0) { f, t, _, _ -> mapIterator(f.realm, t, "entries", 2) }
            proto.defineOwn(JSSymbol.iterator, entries, Attr.WC)
            ctor.method(realm, "groupBy", 2) { f, _, args, _ ->
                val groups = ObjectBuiltins.groupBy(f.realm, args.arg(0), args.arg(1), false)
                val m = JSMapObject(f.realm.intrinsic("%Map.prototype%"), false)
                for ((k, v) in groups) m.table.set(if (k is MapKey) k.value else k, Builtins.arrayOf(f.realm, v))
                m
            }
        }
        proto.value(JSSymbol.toStringTag, name, Attr.CONFIGURABLE)
    }

    private val WEAK_MAP = weakMethods(false)
    private val WEAK_SET = weakMethods(true)

    private fun weakMethods(isSet: Boolean) = NativeDefs {
        fun thisW(t: Any?, m: String): JSWeakCollection {
            if (t is JSWeakCollection && t.isSet == isSet) return t
            typeErr("Method ${if (isSet) "WeakSet" else "WeakMap"}.prototype.$m called on incompatible receiver ${Ops.describe(t)}")
        }
        method("delete", 1) { _, t, args, _ ->
            val w = thisW(t, "delete")
            val k = args.arg(0)
            canBeHeldWeakly(k) && w.table.remove(k!!)
        }
        method("has", 1) { _, t, args, _ ->
            val w = thisW(t, "has")
            val k = args.arg(0)
            canBeHeldWeakly(k) && w.table.has(k!!)
        }.also { if (!isSet) it.intrinsic = Direct.WEAK_HAS }
        if (isSet) {
            method("add", 1) { _, t, args, _ ->
                val w = thisW(t, "add")
                val k = args.arg(0)
                if (!canBeHeldWeakly(k)) typeErr("Invalid value used in weak set")
                w.table.set(k!!, true)
                w
            }.intrinsic = Direct.WEAK_ADD
        } else {
            method("get", 1) { _, t, args, _ ->
                val w = thisW(t, "get")
                val k = args.arg(0)
                if (canBeHeldWeakly(k)) w.table.get(k!!) else Undefined
            }.intrinsic = Direct.WEAK_GET
            method("set", 2) { _, t, args, _ ->
                val w = thisW(t, "set")
                val k = args.arg(0)
                if (!canBeHeldWeakly(k)) typeErr("Invalid value used as weak map key")
                w.table.set(k!!, args.arg(1))
                w
            }.intrinsic = Direct.WEAK_SET
            method("getOrInsert", 2) { _, t, args, _ ->
                val w = thisW(t, "getOrInsert")
                val k = args.arg(0)
                if (!canBeHeldWeakly(k)) typeErr("Invalid value used as weak map key")
                if (!w.table.has(k!!)) w.table.set(k, args.arg(1))
                w.table.get(k)
            }
            method("getOrInsertComputed", 2) { _, t, args, _ ->
                val w = thisW(t, "getOrInsertComputed")
                val k = args.arg(0)
                if (!canBeHeldWeakly(k)) typeErr("Invalid value used as weak map key")
                val cb = callable(args.arg(1))
                if (w.table.has(k!!)) w.table.get(k)
                else {
                    val v = cb.call(Undefined, arrayOf(k))
                    w.table.set(k, v)
                    v
                }
            }
        }
    }

    private fun installWeak(realm: Realm, isSet: Boolean) {
        val name = if (isSet) "WeakSet" else "WeakMap"
        val proto = BuiltinObject(realm, realm.objectPrototype)
        realm.intrinsics["%$name.prototype%"] = proto
        val ctor = makeCtor(realm, name, 0, proto) { f, _, args, nt ->
            if (nt == null) typeErr("Constructor $name requires 'new'")
            val o = JSWeakCollection(Ops.getPrototypeFromConstructor(nt) { it.intrinsic("%$name.prototype%") }, isSet)
            val iterable = args.arg(0)
            if (iterable !== Undefined && iterable !== Null) {
                val adder = o.get(if (isSet) "add" else "set", o)
                if (!Ops.isCallable(adder)) typeErr("adder is not a function")
                val rec = Iteration.getIterator(f.realm, iterable, false)
                while (true) {
                    val next = Iteration.stepValue(rec)
                    if (next === NotFound) break
                    try {
                        if (isSet) (adder as JSObject).call(o, arrayOf(next))
                        else {
                            if (next !is JSObject) typeErr("Iterator value is not an entry object")
                            (adder as JSObject).call(o, arrayOf(next.get(0, next), next.get(1, next)))
                        }
                    } catch (t: Throwable) {
                        Iteration.closeAndRethrow(rec, t)
                    }
                }
            }
            o
        }
        realm.global(name, ctor)
        (if (isSet) WEAK_SET else WEAK_MAP).installOn(proto, realm)
        proto.value(JSSymbol.toStringTag, name, Attr.CONFIGURABLE)
    }

    private fun installWeakRef(realm: Realm) {
        val proto = BuiltinObject(realm, realm.objectPrototype)
        realm.intrinsics["%WeakRef.prototype%"] = proto
        val ctor = makeCtor(realm, "WeakRef", 1, proto) { f, _, args, nt ->
            if (nt == null) typeErr("Constructor WeakRef requires 'new'")
            val target = args.arg(0)
            if (!canBeHeldWeakly(target)) typeErr("WeakRef: target must be an object or non-registered symbol")
            val o = JSWeakRef(Ops.getPrototypeFromConstructor(nt) { it.intrinsic("%WeakRef.prototype%") }, target!!)
            f.realm.agent.keptAlive.add(target)
            o
        }
        realm.global("WeakRef", ctor)
        proto.method(realm, "deref", 0) { f, t, _, _ ->
            val w = t as? JSWeakRef ?: typeErr("WeakRef.prototype.deref called on incompatible receiver")
            val v = w.ref.get()
            if (v == null) Undefined else {
                f.realm.agent.keptAlive.add(v)
                v
            }
        }
        proto.value(JSSymbol.toStringTag, "WeakRef", Attr.CONFIGURABLE)
    }

    private fun installFinalization(realm: Realm) {
        val proto = BuiltinObject(realm, realm.objectPrototype)
        realm.intrinsics["%FinalizationRegistry.prototype%"] = proto
        val ctor = makeCtor(realm, "FinalizationRegistry", 1, proto) { f, _, args, nt ->
            if (nt == null) typeErr("Constructor FinalizationRegistry requires 'new'")
            val cb = args.arg(0)
            if (!Ops.isCallable(cb)) typeErr("FinalizationRegistry: cleanup must be callable")
            JSFinalizationRegistry(Ops.getPrototypeFromConstructor(nt) { it.intrinsic("%FinalizationRegistry.prototype%") }, cb as JSObject, f.realm)
        }
        realm.global("FinalizationRegistry", ctor)
        fun thisFR(t: Any?): JSFinalizationRegistry = t as? JSFinalizationRegistry ?: typeErr("FinalizationRegistry method called on incompatible receiver")
        proto.method(realm, "register", 2) { _, t, args, _ ->
            val fr = thisFR(t)
            val target = args.arg(0)
            if (!canBeHeldWeakly(target)) typeErr("FinalizationRegistry.prototype.register: invalid target")
            val held = args.arg(1)
            if (Ops.sameValue(target, held)) typeErr("FinalizationRegistry.prototype.register: target and holdings must not be same")
            val token = args.arg(2)
            if (!canBeHeldWeakly(token) && token !== Undefined) typeErr("FinalizationRegistry.prototype.register: invalid unregister token")
            fr.registered.add(JSFinalizationRegistry.Cell(target!!, held, if (token === Undefined) null else token, fr.queue, fr))
            Undefined
        }
        proto.method(realm, "unregister", 1) { f, t, args, _ ->
            val fr = thisFR(t)
            val token = args.arg(0)
            if (!canBeHeldWeakly(token)) typeErr("Invalid unregisterToken")
            // every cell is scanned: a loop unregistering each of many cells was quadratic, unchecked
            f.realm.agent.work(fr.registered.size.toLong())
            var removed = false
            val it = fr.registered.iterator()
            while (it.hasNext()) {
                val c = it.next()
                if (c.token === token) {
                    it.remove()
                    removed = true
                }
            }
            removed
        }
        proto.method(realm, "cleanupSome", 0) { _, t, args, _ ->
            val fr = thisFR(t)
            val cb = args.arg(0)
            if (cb !== Undefined && !Ops.isCallable(cb)) typeErr("cleanupSome callback must be callable")
            cleanup(fr, if (cb === Undefined) fr.cleanup else cb as JSObject)
            Undefined
        }
        proto.value(JSSymbol.toStringTag, "FinalizationRegistry", Attr.CONFIGURABLE)
    }

    fun cleanup(fr: JSFinalizationRegistry, cb: JSObject) {
        while (true) {
            val r = fr.queue.poll() ?: break
            val c = r as JSFinalizationRegistry.Cell
            if (fr.registered.remove(c)) cb.call(Undefined, arrayOf(c.held))
        }
    }
}

/** Set methods (union, intersection, ...). */
internal object SetMethods {
    class SetRecord(val obj: JSObject, val size: Double, val has: JSObject, val keys: JSObject)

    fun getSetRecord(v: Any?): SetRecord {
        if (v !is JSObject) typeErr("Set operation argument must be an object")
        val rawSize = v.get("size", v)
        val numSize = Ops.toNumber(rawSize)
        if (numSize.isNaN()) typeErr("The 'size' property must be a number")
        val intSize = Ops.integerPart(numSize)
        if (intSize < 0) rangeErr("The 'size' property must not be negative")
        val has = v.get("has", v)
        if (!Ops.isCallable(has)) typeErr("The 'has' property must be callable")
        val keys = v.get("keys", v)
        if (!Ops.isCallable(keys)) typeErr("The 'keys' property must be callable")
        return SetRecord(v, intSize, has as JSObject, keys as JSObject)
    }

    private fun keysIter(r: SetRecord): IteratorRecord {
        val it = r.keys.call(r.obj, EMPTY_ARGS)
        if (it !is JSObject) typeErr("keys() result is not an object")
        return IteratorRecord(it, it.get("next", it))
    }

    private fun thisSet(t: Any?): JSMapObject = (t as? JSMapObject)?.takeIf { it.isSet } ?: typeErr("Set method called on incompatible receiver")

    private fun newSet(realm: Realm): JSMapObject = JSMapObject(realm.intrinsic("%Set.prototype%"), true)

    private fun copy(realm: Realm, s: JSMapObject): JSMapObject {
        val r = newSet(realm)
        s.table.forEachLive { k, _ -> r.table.add(k) }
        return r
    }

    private fun canon(v: Any?): Any? = if (v is Double && v == 0.0) 0.0 else v

    fun install(realm: Realm, proto: JSObject) {
        proto.method(realm, "union", 1) { f, t, args, _ ->
            val s = thisSet(t)
            val other = getSetRecord(args.arg(0))
            val it = keysIter(other)
            val r = copy(f.realm, s)
            while (true) {
                val v = Iteration.stepValue(it)
                if (v === NotFound) break
                val c = canon(v)
                r.table.add(c)
            }
            r
        }
        proto.method(realm, "intersection", 1) { f, t, args, _ ->
            val s = thisSet(t)
            val other = getSetRecord(args.arg(0))
            val r = newSet(f.realm)
            if (s.table.size <= other.size) {
                // live iteration over [[SetData]]: elements removed and re-added are visited again (spec index loop)
                val cur = s.table.cursor()
                while (s.table.advance(cur)) {
                    val e = cur.key
                    if (Ops.toBoolean(other.has.call(other.obj, arrayOf(e)))) r.table.add(e)
                }
            } else {
                val it = keysIter(other)
                while (true) {
                    val v = Iteration.stepValue(it)
                    if (v === NotFound) break
                    val c = canon(v)
                    if (s.table.has(c)) r.table.add(c)
                }
            }
            r
        }
        proto.method(realm, "difference", 1) { f, t, args, _ ->
            val s = thisSet(t)
            val other = getSetRecord(args.arg(0))
            val r = copy(f.realm, s)
            if (s.table.size <= other.size) {
                // iterates the result copy (not the live receiver), removing elements found in other
                val cur = r.table.cursor()
                while (r.table.advance(cur)) {
                    val e = cur.key
                    if (Ops.toBoolean(other.has.call(other.obj, arrayOf(e)))) r.table.delete(e)
                }
            } else {
                val it = keysIter(other)
                while (true) {
                    val v = Iteration.stepValue(it)
                    if (v === NotFound) break
                    r.table.delete(canon(v))
                }
            }
            r
        }
        proto.method(realm, "symmetricDifference", 1) { f, t, args, _ ->
            val s = thisSet(t)
            val other = getSetRecord(args.arg(0))
            val it = keysIter(other)
            val r = copy(f.realm, s)
            while (true) {
                val v = Iteration.stepValue(it)
                if (v === NotFound) break
                val c = canon(v)
                if (s.table.has(c)) r.table.delete(c) else r.table.add(c)
            }
            r
        }
        proto.method(realm, "isSubsetOf", 1) { _, t, args, _ ->
            val s = thisSet(t)
            val other = getSetRecord(args.arg(0))
            if (s.table.size > other.size) false
            else {
                var r = true
                // live iteration over [[SetData]]: elements removed and re-added are visited again (spec index loop)
                val cur = s.table.cursor()
                while (s.table.advance(cur)) {
                    val e = cur.key
                    if (!Ops.toBoolean(other.has.call(other.obj, arrayOf(e)))) { r = false; break }
                }
                r
            }
        }
        proto.method(realm, "isSupersetOf", 1) { _, t, args, _ ->
            val s = thisSet(t)
            val other = getSetRecord(args.arg(0))
            if (s.table.size < other.size) false
            else {
                val it = keysIter(other)
                var r = true
                while (true) {
                    val v = Iteration.stepValue(it)
                    if (v === NotFound) break
                    if (!s.table.has(v)) {
                        Iteration.closeNormal(it)
                        r = false
                        break
                    }
                }
                r
            }
        }
        proto.method(realm, "isDisjointFrom", 1) { _, t, args, _ ->
            val s = thisSet(t)
            val other = getSetRecord(args.arg(0))
            var r = true
            if (s.table.size <= other.size) {
                // live iteration over [[SetData]]: elements removed and re-added are visited again (spec index loop)
                val cur = s.table.cursor()
                while (s.table.advance(cur)) {
                    val e = cur.key
                    if (Ops.toBoolean(other.has.call(other.obj, arrayOf(e)))) { r = false; break }
                }
            } else {
                val it = keysIter(other)
                while (true) {
                    val v = Iteration.stepValue(it)
                    if (v === NotFound) break
                    if (s.table.has(v)) {
                        Iteration.closeNormal(it)
                        r = false
                        break
                    }
                }
            }
            r
        }
    }
}
