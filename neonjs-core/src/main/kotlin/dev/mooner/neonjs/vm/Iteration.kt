package dev.mooner.neonjs.vm

import dev.mooner.neonjs.builtins.ArrayBuiltins
import dev.mooner.neonjs.builtins.ArrayIteratorObject
import dev.mooner.neonjs.builtins.CollectionIterator
import dev.mooner.neonjs.builtins.StringBuiltins
import dev.mooner.neonjs.builtins.StringIteratorObject
import dev.mooner.neonjs.builtins.HeldEntry
import dev.mooner.neonjs.runtime.*

/** Iterator Record. */
class IteratorRecord {
    private var made: JSObject?
    @JvmField val nextMethod: Any?
    @JvmField var done: Boolean

    constructor(iterator: JSObject, nextMethod: Any?, done: Boolean = false) {
        made = iterator
        this.nextMethod = nextMethod
        this.done = done
    }

    /**
     * Of [array] iterated by the original iterator and next method ([Iteration.getIterator]'s direct case), at [index]:
     * the iterator object is made when something asks for it, which only a `return` method found on its prototypes does.
     */
    constructor(realm: Realm, array: JSArray, index: Int) {
        made = null
        nextMethod = realm.arrayIteratorNext
        done = false
        this.array = array
        this.index = index
    }

    /**
     * In the direct case the array until it is done, null else; [index] is then the iterator's, and a step reads the
     * dense element there in place ([Iteration.stepInLoop]).
     */
    @JvmField var array: JSArray? = null
    @JvmField var index: Int = 0

    /** [iterator] where it is a Map's or a Set's and [nextMethod] the original one, of the current realm ([Iteration.fromMethod]). */
    @JvmField var collection: CollectionIterator? = null

    /** What [Iteration.stepEntry] holds the entries of an array's `entries()` in, one after the other. */
    @JvmField internal var entry: HeldEntry? = null

    val iterator: JSObject get() = made ?: make()

    /** [iterator] where there is one: null in the direct case, whose [nextMethod] is no function of the program. */
    internal val existing: JSObject? get() = made

    private fun make(): JSObject {
        // (without an array: at its end)
        val it = ArrayIteratorObject((nextMethod as NativeFunction).realm.arrayIteratorPrototype, array, 1)
        it.index = index.toLong()
        array = null
        made = it
        return it
    }

    /** [stepValue][Iteration.stepValue] in the direct case, past the dense elements: a hole, what lies past them, the end. */
    internal fun stepArray(a: JSArray): Any? {
        val i = index
        if (i >= a.length) {
            done = true
            array = null
            return NotFound
        }
        index = i + 1
        try {
            val v = a.get(ArrayBuiltins.key(i.toLong()), a)
            // (an index past the ints is the iterator object's to count)
            if (index == Int.MAX_VALUE) make()
            return v
        } catch (e: Throwable) {
            done = true
            throw e
        }
    }

    /** Whether no iterator object was made yet. */
    internal val direct: Boolean get() = made == null
}

/**
 * for-in key enumeration (EnumerateObjectProperties). [fast]: the usual case, an ordinary object whose prototypes have no
 * enumerable property: its enumerable keys as they were at the start (EnumCache), each still visited only while it is an
 * enumerable own property; [fastShape]: the shape they are of.
 */
class ForInIterator private constructor(start: JSObject, private val fast: EnumCache.Entry?, private val fastShape: Shape?) {
    private var obj: JSObject? = start
    private var keys: List<Any>? = null
    private var idx = 0
    private var visited: HashSet<Any>? = null

    /**
     * `o[key]`, [key] the one [next] gave last: where [o] is of the shape whose keys are enumerated (the object itself, in
     * most loops) the value of its slot; NotFound where the property is to be looked up.
     */
    fun valueIn(o: Any?, key: Any?): Any? {
        val s = fastShape
        if (s == null || o !is JSObject || o.shape !== s || o.special and JSObject.SPECIAL_ALL != 0) return NotFound
        val f = fast!!
        val i = idx - 1
        if (i < 0 || f.keys[i] !== key || f.hasAccessor) return NotFound
        return PropertyMap.cellValueAt(o, f.slots[i])
    }

    /** Returns the next key as a JS string value, or null when exhausted. */
    fun next(): Any? {
        val f = fast
        if (f != null) {
            val o = obj!!
            while (idx < f.keys.size) {
                val i = idx++
                val k = f.keys[i]!!
                val p = o.props ?: continue
                // unchanged shape: the key is still there, enumerable; else it may have been deleted or redefined
                if (p.shape === fastShape) return k
                val at = p.find(k)
                if (at >= 0 && p.flags[at] and Attr.ENUMERABLE != 0) return k
            }
            return null
        }
        while (true) {
            val o = obj ?: return null
            var ks = keys
            if (ks == null) {
                ks = o.ownPropertyKeys()
                keys = ks
                idx = 0
            }
            while (idx < ks.size) {
                val k = ks[idx++]
                if (k is JSSymbol) continue
                val seen = visited ?: HashSet<Any>().also { visited = it }
                if (seen.contains(k)) continue
                val d = o.getOwnProperty(k) ?: continue
                seen.add(k)
                if (d.enumerable) return PK.toValue(k)
            }
            obj = o.getPrototypeOf()
            keys = null
        }
    }

    companion object {
        /** The iterator of `for (k in v)`. */
        @JvmStatic
        fun of(v: Any?, realm: Realm): ForInIterator {
            if (v is JSObject && v.special and JSObject.SPECIAL_ALL == 0) {
                // (as below, all in one place: an object of a shape enumerated before, over prototypes that were too)
                val s = v.shape
                val e = s?.enumCache
                if (e is EnumCache.Entry && s.cacheable) {
                    var p = v.proto
                    var depth = 0
                    while (p != null && p.special and JSObject.SPECIAL_ALL == 0 && ++depth < 8) {
                        val c = (p.shape ?: break).enumCache
                        if (c !is EnumCache.Entry || c.keys.isNotEmpty()) break
                        p = p.proto
                    }
                    if (p == null) return ForInIterator(v, e, s)
                }
            }
            val o = Ops.toObject(realm, v)
            val e = EnumCache.of(o)
            if (e == null || !EnumCache.chainWithoutEnumerables(o.proto)) return ForInIterator(o, null, null)
            // (an uncacheable shape stays the same object as keys go: no shortcut then)
            return ForInIterator(o, e, o.shape?.takeIf { it.cacheable })
        }
    }
}

object Iteration {
    @JvmStatic
    fun getIterator(realm: Realm, obj: Any?, async: Boolean): IteratorRecord {
        // an array of this realm iterated by the original iterator: made directly (no lookup of @@iterator and next, no
        // call), as destructuring (`const [a, b] = arr`), spread and for-of start
        if (!async && obj is JSArray && obj.javaClass === JSArray::class.java && obj.proto === realm.arrayPrototype &&
            (obj.props?.find(JSSymbol.iterator) ?: -1) < 0 && (PlainArrays.known(realm) || arrayIterationIntact(realm))) {
            return IteratorRecord(realm, obj, 0)
        }
        if (async) {
            val m = Ops.getMethod(obj, JSSymbol.asyncIterator)
            if (m === Undefined) {
                val sm = Ops.getMethod(obj, JSSymbol.iterator)
                if (sm === Undefined) throw JSException.typeError("${Ops.describe(obj)} is not async iterable")
                val syncRec = fromMethod(obj, sm)
                return AsyncFromSyncIterator.create(realm, syncRec)
            }
            return fromMethod(obj, m)
        }
        val m = Ops.getMethod(obj, JSSymbol.iterator)
        if (m === Undefined) throw JSException.typeError("${Ops.describe(obj)} is not iterable")
        return fromMethod(obj, m)
    }

    @JvmStatic
    fun fromMethod(obj: Any?, method: Any?): IteratorRecord {
        val it = Ops.call(method, obj, EMPTY_ARGS)
        if (it !is JSObject) throw JSException.typeError("Result of the Symbol.iterator method is not an object")
        val next = it.get("next", it)
        val rec = IteratorRecord(it, next)
        if (it is CollectionIterator && next is NativeFunction) {
            val realm = next.realm
            if ((next === realm.mapIteratorNext || next === realm.setIteratorNext) && realm.agent.currentRealm === realm) rec.collection = it
        }
        return rec
    }

    /**
     * A step of [rec], an iterator of a Map or a Set ([IteratorRecord.collection]): its next's result object would be
     * fresh, reading it unobservable. The value, or NotFound at the end; an entry is the table's cursor where [raw], which
     * holds its key and value until the next step.
     */
    private fun stepCollection(rec: IteratorRecord, it: CollectionIterator, raw: Boolean): Any? {
        // (the program may have the iterator too, and have come to its end)
        val c = it.cursor
        if (c == null || !c.table.advance(c)) {
            it.cursor = null
            rec.done = true
            return NotFound
        }
        return if (it.kind == 0) c.key else if (it.kind == 1) c.value else if (raw) c
        else JSArray.of((rec.nextMethod as NativeFunction).realm.arrayPrototype, arrayOf(c.key, c.value))
    }

    /**
     * What iterating [v] gives added to [out], an array no code of the program has seen, at once; false where [v] is not a
     * plain array iterated as one (nothing done).
     */
    fun appendArray(realm: Realm, v: Any?, out: JSArray): Boolean {
        if (v !is JSArray || v.length != v.denseLen.toLong() || !v.onlyDense() || !isPristineArrayIteration(realm, v)) return false
        val from = out.denseLen
        val n = v.denseLen
        if (out.sparse || out.length != from.toLong() || from + n.toLong() > MOST_AT_ONCE) return false
        realm.agent.work(n.toLong())
        out.appendAll(v)
        for (i in from until from + n) if (out.isHole(i)) out.putDense(i, Undefined)
        return true
    }

    /** [appendArray] of what is left of [rec], a Map's or a Set's iterator; false where it is another's. */
    fun appendRest(rec: IteratorRecord, out: JSArray): Boolean {
        val it = rec.collection ?: return false
        val c = it.cursor
        if (c != null) {
            val realm = (rec.nextMethod as NativeFunction).realm
            val n = c.table.size
            if (out.sparse || out.length != out.denseLen.toLong() || out.denseLen + n.toLong() > MOST_AT_ONCE) return false
            realm.agent.work(n.toLong())
            if (it.kind == 0 || it.kind == 1) {
                if (n >= 8192) realm.agent.reserveAllocation(n * 8L)
                val values = c.table.rest(c, it.kind == 1)
                out.appendInit(values, values.size)
            } else {
                var i = 0
                while (c.table.advance(c)) {
                    realm.agent.workStep(i++)
                    out.pushInit(JSArray.of(realm.arrayPrototype, arrayOf(c.key, c.value)))
                }
            }
        }
        it.cursor = null
        rec.done = true
        return true
    }

    private const val MOST_AT_ONCE = 1 shl 28

    /**
     * [stepInLoop] for code that only takes the value apart, `[k, v]`: an entry of a Map or of an array's `entries()` is a
     * [HeldEntry], the same at each step, no array.
     */
    @JvmStatic
    fun stepEntry(rec: IteratorRecord): Any? {
        val c = rec.collection
        if (c != null) return stepCollection(rec, c, true)
        val it = rec.existing
        if (it !is ArrayIteratorObject || it.kind != 2) return stepInLoop(rec)
        val nm = rec.nextMethod
        val a = it.iterated
        val i = it.index
        // (as ArrayBuiltins.step for a dense element, the next method being the original one of the current realm)
        if (a !is JSArray || i >= a.denseLen || nm !is NativeFunction || nm !== nm.realm.arrayIteratorNext || nm.realm.agent.currentRealm !== nm.realm) return stepInLoop(rec)
        if (a.sparse || a.isHole(i.toInt())) return stepInLoop(rec)
        val v = a.boxedAt(i.toInt())
        it.index = i + 1
        val e = rec.entry ?: HeldEntry().also { rec.entry = it }
        e.key = Ops.num(i.toInt())
        e.value = v
        return e
    }

    /**
     * [stepValue] for the loops of interpreted and compiled code (for-of, destructuring), whose back edges check the
     * limits: an array's dense element (IteratorRecord.array) is read in place, with no check counted and none of the
     * steps that find out what is iterated; anything else is [stepValue]'s. A for-of over an array took 20 ns an element.
     */
    @JvmStatic
    fun stepInLoop(rec: IteratorRecord): Any? {
        val a = rec.array
        if (a != null) {
            val i = rec.index
            if (i < a.denseLen) {
                val v = a.boxedAt(i)
                if (v !== Hole) {
                    rec.index = i + 1
                    return v
                }
            }
        } else rec.collection?.let { return stepCollection(rec, it, false) }
        return stepValue(rec)
    }

    /** IteratorStepValue: returns the next value or [NotFound] when done. */
    @JvmStatic
    fun stepValue(rec: IteratorRecord): Any? {
        val nm = rec.nextMethod
        val array = rec.array
        if (array != null) {
            // the direct case (an intrinsic next's result object would be fresh, reading it unobservable)
            (nm as NativeFunction).realm.agent.tick()
            val i = rec.index
            if (i < array.denseLen) {
                val v = array.boxedAt(i)
                if (v !== Hole) {
                    rec.index = i + 1
                    return v
                }
            }
            return rec.stepArray(array)
        }
        rec.collection?.let {
            (nm as NativeFunction).realm.agent.tick()
            return stepCollection(rec, it, false)
        }
        val it = rec.iterator
        if (it is ArrayIteratorObject && nm is NativeFunction && nm === nm.realm.arrayIteratorNext && nm.realm.agent.currentRealm === nm.realm) {
            // the intrinsic next of an array iterator of the current realm: its result object would be fresh, reading it
            // unobservable
            nm.realm.agent.tick()
            val v = try {
                ArrayBuiltins.step(nm.realm, it)
            } catch (e: Throwable) {
                rec.done = true
                throw e
            }
            if (v === NotFound) rec.done = true
            return v
        }
        if (it is JSGenerator && nm is NativeFunction && nm === nm.realm.generatorNext && nm.realm.agent.currentRealm === nm.realm) {
            // a generator's intrinsic next: its result object unmade (JSGenerator.step), but one yield* passes through
            val v = try {
                it.step(Undefined)
            } catch (e: Throwable) {
                rec.done = true
                throw e
            }
            if (v !== NotFound && v !== JSGenerator.RAW) return v
            val raw = it.result
            it.result = null
            if (v === JSGenerator.RAW) return resultValue(rec, raw)
            rec.done = true
            return NotFound
        }
        if (it is StringIteratorObject) {
            val v = builtinStep(it, nm)
            if (v === NotFound) rec.done = true
            if (v != null) return v
        }
        // A native next (or one bound, or behind a proxy) checks nothing, and neither do the loops consuming it (spread,
        // new Set, Promise.all, …): a matchAll or a segmenter's iterator would run them past every limit.
        agentOf(rec)?.tick()
        val r: Any?
        try {
            r = Ops.call(rec.nextMethod, rec.iterator, EMPTY_ARGS)
        } catch (e: Throwable) {
            rec.done = true
            throw e
        }
        return resultValue(rec, r)
    }

    /**
     * A step of string iterator [it] whose next method [nm] is the intrinsic one, of the current realm: its
     * result object would be fresh, reading it unobservable. The value, NotFound at the end; null where [nm] is another.
     */
    private fun builtinStep(it: StringIteratorObject, nm: Any?): Any? {
        if (nm !is NativeFunction) return null
        val realm = nm.realm
        if (realm.agent.currentRealm !== realm) return null
        if (nm !== realm.stringIteratorNext) return null
        realm.agent.tick()
        return StringBuiltins.step(it)
    }

    /**
     * The agent whose limits a step of [rec] counts against: the next method's (a function's realm's: no thread-local
     * lookup, which costs ~37 ns a step on ART), else the current thread's.
     */
    @Suppress("NOTHING_TO_INLINE")
    private inline fun agentOf(rec: IteratorRecord): Agent? = (rec.nextMethod as? JSFunction)?.realm?.agent ?: Agent.current.get()

    /** The value of iterator result [r] of [rec] as for-of reads it, or NotFound (and [rec] done) where it is done. */
    private fun resultValue(rec: IteratorRecord, r: Any?): Any? {
        if (r !is JSObject) {
            rec.done = true
            throw JSException.typeError("Iterator result ${Ops.toDisplayString(r)} is not an object")
        }
        val done: Boolean
        try {
            done = Ops.toBoolean(r.get("done", r))
        } catch (e: Throwable) {
            rec.done = true
            throw e
        }
        if (done) {
            rec.done = true
            return NotFound
        }
        try {
            return r.get("value", r)
        } catch (e: Throwable) {
            rec.done = true
            throw e
        }
    }

    @JvmStatic
    fun callNext(rec: IteratorRecord, v: Any?): Any? {
        agentOf(rec)?.tick()
        try {
            return Ops.call(rec.nextMethod, rec.iterator, if (v === Undefined) EMPTY_ARGS else arrayOf(v))
        } catch (e: Throwable) {
            rec.done = true
            throw e
        }
    }

    @JvmStatic
    fun complete(rec: IteratorRecord, r: JSObject): Boolean {
        if (r.shape?.iterResult == true) return Ops.toBoolean(r.at(1))
        try {
            return Ops.toBoolean(r.get("done", r))
        } catch (e: Throwable) {
            rec.done = true
            throw e
        }
    }

    @JvmStatic
    fun value(rec: IteratorRecord, r: JSObject): Any? {
        if (r.shape?.iterResult == true) return r.at(0)
        try {
            return r.get("value", r)
        } catch (e: Throwable) {
            rec.done = true
            throw e
        }
    }

    @JvmStatic
    fun rest(realm: Realm, rec: IteratorRecord): JSArray {
        var a: JSArray? = null
        val from = rec.array
        if (from != null && from.length == from.denseLen.toLong()) {
            // an array's elements left, copied at once up to the first hole
            val n = from.denseLen
            var end = rec.index
            while (end < n && !from.isHole(end)) end++
            val count = end - rec.index
            if (count > 0) {
                realm.agent.work(count.toLong())
                if (count >= 8192) realm.agent.reserveAllocation(count * 8L)
                a = from.part(realm.arrayPrototype, rec.index, end)
                rec.index = end
            }
        }
        if (a == null) a = JSArray(realm.arrayPrototype)
        while (!rec.done) {
            val v = stepValue(rec)
            if (v === NotFound) break
            a.pushInit(v)
        }
        return a
    }

    /** Whether Array.prototype[@@iterator] and %ArrayIteratorPrototype%.next of [realm] are the original functions. */
    internal fun arrayIterationIntact(realm: Realm): Boolean {
        val ap = realm.arrayPrototype.props ?: return false
        val aip = realm.arrayIteratorPrototype.props ?: return false
        val values = realm.arrayValues ?: return false
        if (ap.shape === realm.iterApShape && aip.shape === realm.iterAipShape &&
            ap.at(realm.iterApSlot) === values && aip.at(realm.iterAipSlot) === realm.arrayIteratorNext) return true
        // (an uncacheable shape stays the same object as properties change: never trusted)
        if (!ap.shape!!.cacheable || !aip.shape!!.cacheable) return false
        val s1 = ap.find(JSSymbol.iterator)
        val s2 = aip.find("next")
        if (s1 < 0 || s2 < 0 || ap.flags[s1] and Attr.ACCESSOR != 0 || aip.flags[s2] and Attr.ACCESSOR != 0) return false
        if (ap.at(s1) !== values || aip.at(s2) !== realm.arrayIteratorNext) return false
        realm.iterApShape = ap.shape
        realm.iterApSlot = s1
        realm.iterAipShape = aip.shape
        realm.iterAipSlot = s2
        return true
    }

    /**
     * Whether closing [rec] does nothing observable: an array iterator of its realm without own properties, on the
     * original prototype chain (%ArrayIteratorPrototype%, %IteratorPrototype%, Object.prototype), none with a `return`.
     */
    private fun closesQuietly(rec: IteratorRecord): Boolean {
        val nm = rec.nextMethod as? NativeFunction ?: return false
        if (rec.direct) return PlainArrays.known(nm.realm) || closesQuietly(nm.realm)
        val it = rec.iterator
        if (it !is ArrayIteratorObject || it.props != null) return false
        val realm = nm.realm
        return nm === realm.arrayIteratorNext && it.proto === realm.arrayIteratorPrototype && closesQuietly(realm)
    }

    /** Whether no prototype of array iterators of [realm] has a `return` property. */
    internal fun closesQuietly(realm: Realm): Boolean {
        val aip = realm.arrayIteratorPrototype
        val ip = realm.iteratorPrototype
        val op = realm.objectPrototype
        val a = aip.props ?: return false
        val i = ip.props ?: return false
        val o = op.props ?: return false
        if (a.shape === realm.closeAipShape && i.shape === realm.closeIpShape && o.shape === realm.closeOpShape) return true
        if (!a.shape!!.cacheable || !i.shape!!.cacheable || !o.shape!!.cacheable) return false
        if (aip.proto !== ip || ip.proto !== op || op.proto != null) return false
        if (aip.special and JSObject.SPECIAL_ALL != 0 || ip.special and JSObject.SPECIAL_ALL != 0 || op.special and JSObject.SPECIAL_ALL != 0) return false
        if (a.find("return") >= 0 || i.find("return") >= 0 || o.find("return") >= 0) return false
        realm.closeAipShape = a.shape
        realm.closeIpShape = i.shape
        realm.closeOpShape = o.shape
        return true
    }

    /**
     * [v] where it is an array of [realm] that [getIterator] iterates directly and whose iterator, closed, does nothing:
     * destructuring that runs no code of the program then only reads its elements. Null: anything else.
     */
    @JvmStatic
    fun plainIterable(realm: Realm, v: Any?): JSArray? =
        if (v is JSArray && v.javaClass === JSArray::class.java && v.proto === realm.arrayPrototype &&
            (v.props?.find(JSSymbol.iterator) ?: -1) < 0 && plainIteration(realm)) v else null

    /** [plainIterable] for an array the code just made. */
    @JvmStatic
    fun plainIteration(realm: Realm): Boolean = PlainArrays.known(realm) || arrayIterationIntact(realm) && closesQuietly(realm)

    /** IteratorClose with a normal completion. */
    @JvmStatic
    fun closeNormal(rec: IteratorRecord) {
        if (rec.done) return
        rec.done = true
        if (closesQuietly(rec)) return
        val it = rec.iterator
        val ret = Ops.getMethod(it, "return")
        if (ret === Undefined) return
        val r = Ops.call(ret, it, EMPTY_ARGS)
        if (r !is JSObject) throw JSException.typeError("Iterator result ${Ops.toDisplayString(r)} is not an object")
    }

    /** IteratorClose with a throw completion: errors from return() are ignored. */
    @JvmStatic
    fun closeOnThrow(rec: IteratorRecord) {
        if (rec.done) return
        rec.done = true
        if (closesQuietly(rec)) return
        try {
            val it = rec.iterator
            val ret = Ops.getMethod(it, "return")
            if (ret === Undefined) return
            Ops.call(ret, it, EMPTY_ARGS)
        } catch (t: Throwable) {
            ignore(t)
        }
    }

    /** The completion [t] gives way to one that was pending; what ends the evaluation does so whatever was pending. */
    private fun ignore(t: Throwable) {
        if (catchable(t)) return
        // (as Rt.catchValue makes it)
        if (t is StackOverflowError) throw Rt.stackOverflow()
        throw t
    }

    /**
     * Whether [t] is a completion a script could catch ([Rt.catchValue] makes it a value). Only such a one closes
     * iterators on its way: closing calls the script's `return`, and anything else (a limit, the stack or the heap
     * running out, an exception the engine did not expect of its own code) ends the evaluation with no script run
     * after it.
     */
    @JvmStatic
    fun catchable(t: Throwable): Boolean = t is JSException || t is HostException || t is dev.mooner.neonjs.parser.JSSyntaxError

    /**
     * Close helper for host/builtin code: IteratorClose(rec, completion) where [t] is the pending throwable, closed
     * for only where a script could catch [t] ([catchable]).
     */
    @JvmStatic
    fun closeAndRethrow(rec: IteratorRecord, t: Throwable): Nothing {
        if (!catchable(t)) throw t
        closeOnThrow(rec)
        throw t
    }

    /**
     * AsyncIteratorClose: calls return(); returns the call result (to be awaited) or [NotFound], also where [rec] was closed
     * already: what throws while a loop left by a `break` is closed gets to the loop's handler.
     */
    @JvmStatic
    fun asyncCloseCall(rec: IteratorRecord, isThrow: Boolean): Any? {
        if (rec.done) return NotFound
        rec.done = true
        val it = rec.iterator
        if (isThrow) {
            return try {
                val ret = Ops.getMethod(it, "return")
                if (ret === Undefined) NotFound else Ops.call(ret, it, EMPTY_ARGS)
            } catch (t: Throwable) {
                ignore(t)
                NotFound
            }
        }
        val ret = Ops.getMethod(it, "return")
        if (ret === Undefined) return NotFound
        return Ops.call(ret, it, EMPTY_ARGS)
    }

    class YStarDone(@JvmField val value: Any?, @JvmField val isReturn: Boolean)

    /**
     * One step of yield* (sync generators): the result to pass on as it is, or a [YStarDone]. Where a generator is asked by
     * its intrinsic next, no result is made for the value it yields: [rec] is the answer, the value in the generator's
     * [JSGenerator.result], and until the yield* is done the generator it is in runs that one in its place
     * ([JSGenerator.step]): resumed, this gets what that ended with.
     */
    @JvmStatic
    fun yieldStarStep(rec: IteratorRecord, received: Any?, mode: Int): Any? {
        val it = rec.iterator
        when (mode) {
            Frame.MODE_THROW -> {
                val th = Ops.getMethod(it, "throw")
                if (th === Undefined) {
                    rec.done = false
                    closeNormal(rec)
                    throw JSException.typeError("The iterator does not provide a 'throw' method")
                }
                val r = Ops.call(th, it, arrayOf(received))
                if (r !is JSObject) throw JSException.typeError("Iterator result ${Ops.toDisplayString(r)} is not an object")
                if (Ops.toBoolean(r.get("done", r))) return YStarDone(r.get("value", r), false)
                return r
            }
            Frame.MODE_RETURN -> {
                val ret = Ops.getMethod(it, "return")
                if (ret === Undefined) return YStarDone(received, true)
                val r = Ops.call(ret, it, arrayOf(received))
                if (r !is JSObject) throw JSException.typeError("Iterator result ${Ops.toDisplayString(r)} is not an object")
                if (Ops.toBoolean(r.get("done", r))) return YStarDone(r.get("value", r), true)
                return r
            }
            else -> {
                if (received is JSGenerator.Outcome) {
                    if (received.thrown != null) throw received.thrown
                    if (!received.passed) return YStarDone(received.value, false)
                }
                if (received === JSGenerator.RUNNING) throw JSException.typeError("Generator is already running")
                val nm = rec.nextMethod
                val r = if (received is JSGenerator.Outcome) received.value
                else if (it is JSGenerator && nm is NativeFunction && nm === nm.realm.generatorNext &&
                    nm.realm.agent.currentRealm === nm.realm && it.frame.let { f -> f == null || f.realm === nm.realm }) {
                    val v = it.step(received)
                    if (v !== NotFound && v !== JSGenerator.RAW) {
                        it.result = v
                        return rec
                    }
                    val result = it.result
                    it.result = null
                    if (v === NotFound) return YStarDone(result, false)
                    result
                } else Ops.call(nm, it, arrayOf(received))
                if (r !is JSObject) throw JSException.typeError("Iterator result ${Ops.toDisplayString(r)} is not an object")
                if (Ops.toBoolean(r.get("done", r))) return YStarDone(r.get("value", r), false)
                return r
            }
        }
    }

    /**
     * yield* in async generators, call part: returns the value to await, or [YStarDone] (return without return
     * method -> isReturn; throw without throw method -> not return, mode becomes 3).
     */
    @JvmStatic
    fun yieldStarAsyncCall(rec: IteratorRecord, received: Any?, mode: Int): Any? {
        val it = rec.iterator
        return when (mode) {
            Frame.MODE_THROW -> {
                val th = Ops.getMethod(it, "throw")
                if (th === Undefined) YStarDone(Undefined, false) else Ops.call(th, it, arrayOf(received))
            }
            Frame.MODE_RETURN -> {
                val ret = Ops.getMethod(it, "return")
                if (ret === Undefined) YStarDone(received, true) else Ops.call(ret, it, arrayOf(received))
            }
            else -> Ops.call(rec.nextMethod, it, arrayOf(received))
        }
    }

    /** True if iterating [arr] with the default iterator is unobservable. */
    @JvmStatic
    fun isPristineArrayIteration(realm: Realm, arr: JSArray): Boolean {
        if (arr.proto !== realm.arrayPrototype) return false
        val pm = arr.props
        if (pm != null && pm.find(JSSymbol.iterator) >= 0) return false
        if (PlainArrays.known(realm)) return arr.protoChainClean()
        val app = realm.arrayPrototype.props ?: return false
        val aip = realm.arrayIteratorPrototype.props ?: return false
        val known = realm.iterationSlots
        val i: Int
        val j: Int
        if (known != null && known.prototype === app.shape && known.iterator === aip.shape) {
            i = known.valuesSlot
            j = known.nextSlot
        } else {
            i = app.find(JSSymbol.iterator)
            if (i < 0 || app.flags[i] and Attr.ACCESSOR != 0) return false
            j = aip.find("next")
            if (j < 0) return false
            val s = app.shape!!
            val t = aip.shape!!
            if (s.cacheable && t.cacheable) realm.iterationSlots = IterationSlots(s, i, t, j)
        }
        return app.at(i) === realm.arrayProtoValues && aip.at(j) === realm.arrayIteratorNext && arr.protoChainClean()
    }

    /** A new array of what iterating [v] gives, where that runs no code; else null. */
    fun copyOf(realm: Realm, v: JSArray): JSArray? {
        val n = v.denseLen
        if (v.length != n.toLong() || v.sparse || v.special and JSObject.SPECIAL_ALL != JSObject.EXOTIC_OWN || n > MOST_AT_ONCE || !isPristineArrayIteration(realm, v)) return null
        if (n >= 4096) {
            realm.agent.work(n.toLong())
            realm.agent.reserveAllocation(n * 8L)
        }
        val a = v.part(realm.arrayPrototype, 0, n)
        a.fillHoles()
        return a
    }

    /** Iterates an iterable into a list (host helper). */
    @JvmStatic
    fun toList(realm: Realm, iterable: Any?): ArrayList<Any?> {
        val out = ArrayList<Any?>()
        if (iterable is JSArray && !iterable.sparse && isPristineArrayIteration(realm, iterable)) {
            val n = iterable.intLength()
            for (i in 0 until n) {
                realm.agent.workStep(i)
                out.add(iterable.get(i, iterable))
            }
            return out
        }
        val rec = getIterator(realm, iterable, false)
        while (true) {
            val v = stepValue(rec)
            if (v === NotFound) break
            out.add(v)
        }
        return out
    }

    @JvmStatic
    fun createIterResult(realm: Realm, value: Any?, done: Boolean): JSObject {
        val o = JSObject(realm.objectPrototype)
        // both properties at once, in the shape kept for the prototype's empty one
        val root = Shape.emptyShapeOf(o)
        var s = realm.iterResultShape
        if (s == null || !s.isUnder(root)) {
            s = root?.append("value", Attr.ALL)?.append("done", Attr.ALL)
            if (s != null) {
                s.iterResult = true
                realm.iterResultShape = s
            }
        }
        if (s != null) {
            o.s0 = value
            o.s1 = done
            o.shape = s
            return o
        }
        val pm = o.ensureProps()
        pm.add("value", value, Attr.ALL)
        pm.add("done", done, Attr.ALL)
        return o
    }
}

/** With shapes [prototype] of Array.prototype and [iterator] of %ArrayIteratorPrototype%, the slots of its Symbol.iterator, a data property, and of `next`. */
class IterationSlots(@JvmField val prototype: Shape, @JvmField val valuesSlot: Int, @JvmField val iterator: Shape, @JvmField val nextSlot: Int)
