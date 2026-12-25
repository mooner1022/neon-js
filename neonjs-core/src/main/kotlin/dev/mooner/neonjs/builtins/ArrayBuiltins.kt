package dev.mooner.neonjs.builtins

import dev.mooner.neonjs.runtime.*
import dev.mooner.neonjs.vm.*

/** Array iterator instance. kind: 0 keys, 1 values, 2 entries. */
class ArrayIteratorObject(proto: JSObject?, @JvmField var iterated: JSObject?, @JvmField val kind: Int) : JSObject(proto) {
    @JvmField var index = 0L
}

internal object ArrayBuiltins {
    const val MAX_SAFE = 9007199254740991L

    /**
     * The property key of index [i]. Every generic loop over an array-like goes through here, and such a loop can run
     * up to 2^53 - 1 times without calling any JS (`Array.prototype.indexOf.call({ length: 2 ** 53 - 1 })`), so this
     * is also where those loops check the agent's limits: once per 1,024 consecutive indices.
     */
    fun key(i: Long): Any {
        if (i and 1023L == 1023L) Agent.current.get()?.checkInterrupt()
        return PK.fromIndex(i)
    }

    /**
     * HasProperty(o, k) then Get(o, k), as the callback loops do them, with [key]'s interrupt check: the value, or
     * [NotFound] if absent. An element of a dense array is read directly (for it neither step is observable); anything
     * else takes the generic steps. Called for each element anew, since a callback may change the array.
     */
    fun element(o: JSObject, k: Long): Any? {
        if (k and 1023L == 1023L) Agent.current.get()?.checkInterrupt()
        if (o is JSArray && !o.sparse && k < o.denseLen) {
            val v = o.boxedAt(k.toInt())
            if (v !== Hole) return v
        }
        val pk = PK.fromIndex(k)
        return if (o.hasProperty(pk)) o.get(pk, o) else NotFound
    }

    /** CreateDataPropertyOrThrow(a, k, v), an array element directly when [JSArray.createIndexFast] decides it. */
    fun createElement(a: JSObject, k: Long, v: Any?) {
        // a refusal (0) changed nothing: the generic steps refuse it again, with their error
        if (a is JSArray && k <= Int.MAX_VALUE && a.createIndexFast(k.toInt(), v) == 1) return
        a.createDataPropertyOrThrow(PK.fromIndex(k), v)
    }

    fun arrayCreate(realm: Realm, length: Long, proto: JSObject? = null): JSArray {
        if (length > JSArray.MAX_LENGTH) rangeErr("Invalid array length")
        val a = JSArray(proto ?: realm.arrayPrototype)
        a.length = length
        return a
    }

    /**
     * Whether ArraySpeciesCreate for [a] gives a plain array of [realm] with nothing a script could see: [a] has
     * Array.prototype as its prototype and no `constructor` of its own, Array.prototype's is the original Array, and
     * Array's @@species the original getter. Read from the property maps: no getter or trap runs.
     */
    fun defaultSpecies(realm: Realm, a: JSArray): Boolean {
        if (a.proto !== realm.arrayPrototype || a.special and JSObject.SPECIAL_ALL != JSObject.EXOTIC_OWN) return false
        val own = a.props
        if (own != null && own.find("constructor") >= 0) return false
        return PlainArrays.known(realm) || speciesIntact(realm)
    }

    /** The part of [defaultSpecies] that is of [realm] alone. */
    internal fun speciesIntact(realm: Realm): Boolean {
        val app = realm.arrayPrototype.props ?: return false
        val cp = realm.arrayConstructor.props ?: return false
        val known = realm.speciesSlots
        val i: Int
        val j: Int
        if (known != null && known.prototype === app.shape && known.constructor === cp.shape) {
            i = known.constructorSlot
            j = known.speciesSlot
        } else {
            i = app.find("constructor")
            if (i < 0 || app.flags[i] and Attr.ACCESSOR != 0) return false
            j = cp.find(JSSymbol.species)
            if (j < 0 || cp.flags[j] and Attr.ACCESSOR == 0) return false
            val s = app.shape!!
            val c = cp.shape!!
            if (s.cacheable && c.cacheable) realm.speciesSlots = SpeciesSlots(s, i, c, j)
        }
        if (app.at(i) !== realm.arrayConstructor) return false
        val acc = cp.at(j) as? Accessor ?: return false
        return realm.arraySpeciesGetter != null && acc.getter === realm.arraySpeciesGetter
    }

    /**
     * [o] as an array whose elements 0 until its length are all in its dense store (no holes there are checked by the
     * callers, over the range they read): the methods that only move elements then move them directly, where the
     * generic steps made a key, a lookup and a property write per element (pop 83 ns, shift of 50 elements 477 ns).
     */
    private fun plainDense(o: JSObject): JSArray? =
        if (o is JSArray && o.special and JSObject.SPECIAL_ALL == JSObject.EXOTIC_OWN && !o.sparse && o.length == o.denseLen.toLong()) o else null

    /**
     * Where [x] is among the elements of [a] from [from] on (not negative), a hole being undefined for
     * includes ([zero]); -1: nowhere; -2: not a plain dense array, whose elements are read one by one.
     */
    fun indexInDense(a: JSArray, x: Any?, from: Int, zero: Boolean): Int {
        val n = a.denseLen
        if (a.length != n.toLong() || !a.onlyDense()) return -2
        if (from >= n) return -1
        moved(n - from)
        return a.denseIndexOf(x, from, n, zero)
    }

    /** [indexInDense] for lastIndexOf of all of [a]. */
    fun lastIndexInDense(a: JSArray, x: Any?): Int {
        if (a.length != a.denseLen.toLong() || !a.onlyDense()) return -2
        moved(a.denseLen)
        for (i in a.denseLen - 1 downTo 0) if (!a.isHole(i) && Ops.strictEquals(a.denseAt(i), x)) return i
        return -1
    }

    /** Array.prototype.at of a plain dense array; null: of another, or of a hole. */
    fun atDense(a: JSArray, at: Double): Any? {
        val n = a.denseLen
        if (a.length != n.toLong() || a.special and JSObject.SPECIAL_ALL != JSObject.EXOTIC_OWN || a.sparse) return null
        val i = Ops.integerPart(at)
        val k = if (i >= 0) i else n + i
        if (k < 0 || k >= n) return Undefined
        return a.denseAt(k.toInt()).let { if (it === Hole) null else it }
    }

    /** A new array of the elements of [a] from [from] until [to], as slice makes one; null: not of a plain dense array. */
    fun sliceDense(realm: Realm, a: JSArray, from: Long, to: Long): JSArray? {
        if (plainDense(a) == null || to > a.denseLen || !defaultSpecies(realm, a) || !a.protoChainClean()) return null
        val n = maxOf(to - from, 0).toInt()
        moved(n)
        if (n >= 8192) Agent.current.get()?.reserveAllocation(n * 8L)
        return if (n == 0) JSArray(realm.arrayPrototype) else a.part(realm.arrayPrototype, from.toInt(), to.toInt())
    }

    /** Whether [a], a plain dense array, is spread by concat with nothing looked up that is not known: it and its prototypes have no Symbol.isConcatSpreadable. */
    private fun plainlySpread(realm: Realm, a: JSArray): Boolean {
        val p = realm.arrayPrototype
        val o = realm.objectPrototype
        if (a.proto !== p || p.proto !== o || o.proto != null) return false
        val own = a.props
        if (own != null && own.find(JSSymbol.isConcatSpreadable) >= 0) return false
        if (PlainArrays.known(realm)) return a.protoChainClean()
        val s = p.shape ?: return false
        val t = o.shape ?: return false
        if (s !== realm.concatArrayShape || t !== realm.concatObjectShape) {
            if (!s.cacheable || !t.cacheable || p.find(JSSymbol.isConcatSpreadable) >= 0 || o.find(JSSymbol.isConcatSpreadable) >= 0) return false
            realm.concatArrayShape = s
            realm.concatObjectShape = t
        }
        return a.protoChainClean()
    }

    /** `[a].concat([x])` where [a] is a plain dense array and [x] one too, or no object; else null. */
    fun concatDense(realm: Realm, a: JSArray, x: Any?): JSArray? {
        if (plainDense(a) == null || !defaultSpecies(realm, a) || !plainlySpread(realm, a)) return null
        if (x is JSArray) {
            if (plainDense(x) == null || !plainlySpread(realm, x) || a.denseLen.toLong() + x.denseLen > 1 shl 24) return null
            moved(a.denseLen)
            moved(x.denseLen)
            return a.joined(realm.arrayPrototype, x)
        }
        if (x is JSObject) return null
        moved(a.denseLen)
        if (a.denseLen >= 8192) Agent.current.get()?.reserveAllocation(a.denseLen * 8L)
        val r = JSArray(realm.arrayPrototype)
        r.appendAll(a)
        r.pushInit(x)
        return r
    }

    /** join of a plain dense array of few elements, none an object (whose conversion runs code) or a symbol; else null. */
    fun joinDense(a: JSArray, separator: String): String? {
        val n = a.denseLen
        if (n > 1024 || a.length != n.toLong() || !a.onlyDense()) return null
        if (n == 0) return ""
        val sb = StringBuilder()
        for (i in 0 until n) {
            val e = a.denseAt(i)
            if (e is JSObject || e is JSSymbol) return null
            if (i > 0) sb.append(separator)
            if (e is String) sb.append(e) else if (e !== Undefined && e !== Null && e !== Hole) sb.append(Ops.toString(e))
            if (sb.length > 65536) return null
        }
        return sb.toString()
    }

    /** The most elements fill adds to an array at once (more are added one by one, checked as they go). */
    private const val FILL_AT_ONCE = 1L shl 24

    /** Elements a builtin is about to move or look at with no check inside, counted against the limits (VmAgent.work). */
    private fun moved(n: Int) {
        if (n >= 4096) Agent.current.get()?.work(n.toLong())
    }

    /** The last element of [o], taken from it, where that is a plain array whose last element is there (undefined of an empty one; else null, nothing done). */
    fun popDense(o: JSArray): Any? {
        val a = plainDense(o) ?: return null
        val i = a.denseLen - 1
        if (!a.lengthWritable) return null
        if (i < 0) return Undefined
        if (a.isHole(i)) return null
        return a.takeLast()
    }

    /** Array.prototype.fill of all of [a] with a number; false: nothing done, the steps are to be taken. */
    fun fillNumbers(a: JSArray, v: Double): Boolean {
        val n = a.length
        if (n > a.denseLen + FILL_AT_ONCE) return false
        moved(n.toInt())
        return a.fillNumbers(v)
    }

    /** As [popDense], the first element, the others moved. */
    fun shiftDense(o: JSArray): Any? {
        val a = plainDense(o) ?: return null
        val m = a.denseLen - 1
        if (!a.lengthWritable) return null
        if (m < 0) return Undefined
        if (a.isHole(0) || !a.movable()) return null
        moved(m + 1)
        return a.takeFirst()
    }

    /** ArraySpeciesCreate */
    fun speciesCreate(realm: Realm, original: JSObject, length: Long): JSObject {
        if (original is JSArray && defaultSpecies(realm, original)) return arrayCreate(realm, length)
        if (!Ops.isArray(original)) return arrayCreate(realm, length)
        var c = original.get("constructor", original)
        if (Ops.isConstructor(c)) {
            val realmC = Ops.getFunctionRealm(c as JSObject)
            if (realmC !== realm && c === realmC.arrayConstructor) c = Undefined
        }
        if (c is JSObject) {
            c = c.get(JSSymbol.species, c)
            if (c === Null) c = Undefined
        }
        if (c === Undefined) return arrayCreate(realm, length)
        if (!Ops.isConstructor(c)) typeErr("object.constructor[Symbol.species] is not a constructor")
        return (c as JSObject).construct(arrayOf(length.toDouble()), c) as JSObject
    }

    fun len(o: JSObject): Long = Ops.lengthOfArrayLike(o)

    fun setLen(o: JSObject, n: Long) = o.setOrThrow("length", n.toDouble())

    /**
     * Whether [o] is a host array or List shown as a JS array: push, pop, shift, unshift and splice then change it
     * through [ForeignArray.spliceElements], all at once or not at all.
     */
    private fun isForeign(o: JSObject): Boolean = o.special and JSObject.FOREIGN_ARRAY != 0 && o is ForeignArray

    fun isConcatSpreadable(o: Any?): Boolean {
        if (o !is JSObject) return false
        val s = o.get(JSSymbol.isConcatSpreadable, o)
        if (s !== Undefined) return Ops.toBoolean(s)
        return Ops.isArray(o)
    }

    fun install(realm: Realm) {
        val proto = JSArray(realm.objectPrototype)
        realm.arrayPrototype = proto
        realm.arrayShape = Shape.emptyShapeOf(JSArray(proto))
        val ctor = makeCtor(realm, "Array", 1, proto) { f, _, args, nt ->
            val p = Ops.getPrototypeFromConstructor(nt ?: f) { it.arrayPrototype }
            when (args.size) {
                0 -> arrayCreate(f.realm, 0, p)
                1 -> {
                    val l = args[0]
                    if (l !is Double) {
                        val a = arrayCreate(f.realm, 0, p)
                        a.pushInit(l)
                        a
                    } else {
                        val il = Ops.toUint32(l)
                        if (il.toDouble() != l) rangeErr("Invalid array length")
                        arrayCreate(f.realm, il, p)
                    }
                }
                else -> {
                    val a = JSArray.of(p, args.copyOf())
                    a
                }
            }
        }
        ctor.intrinsic = Direct.NEW_ARRAY
        realm.arrayConstructor = ctor
        realm.global("Array", ctor)
        ctor.getter(realm, JSSymbol.species) { _, t, _, _ -> t }
        realm.arraySpeciesGetter = ctor.props?.let { pm -> (pm.at(pm.find(JSSymbol.species)) as? Accessor)?.getter }
        ctor.method(realm, "isArray", 1) { _, _, args, _ -> Ops.isArray(args.arg(0)) }.intrinsic = MathIntrinsic.IS_ARRAY
        ctor.method(realm, "of", 0) { f, t, args, _ ->
            val a: JSObject = if (Ops.isConstructor(t)) (t as JSObject).construct(arrayOf(args.size.toDouble()), t) as JSObject
            else arrayCreate(f.realm, args.size.toLong())
            for (i in args.indices) a.createDataPropertyOrThrow(i, args[i])
            setLen(a, args.size.toLong())
            a
        }
        ctor.method(realm, "from", 1) { f, t, args, _ -> from(f.realm, t, args.arg(0), args.arg(1), args.arg(2)) }.intrinsic = Direct.ARRAY_FROM
        ctor.method(realm, "fromAsync", 1) { f, t, args, _ -> ArrayFromAsync.start(f.realm, t, args.arg(0), args.arg(1), args.arg(2)) }

        // ---------------- prototype
        proto.method(realm, "at", 1) { _, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val rel = Ops.toIntegerOrInfinity(args.arg(0))
            val k = if (rel >= 0) rel else n + rel
            if (k < 0 || k >= n) Undefined else o.get(key(k.toLong()), o)
        }.intrinsic = Direct.ARRAY_AT
        proto.method(realm, "concat", 1) { f, t, args, _ ->
            if (t is JSArray && args.size == 1) concatDense(f.realm, t, args[0])?.let { return@method it }
            val o = Ops.toObject(t)
            val a = speciesCreate(f.realm, o, 0)
            // (a new array no code of the program has seen: elements are pushed to it, those of an array all at once)
            val fresh = if (a is JSArray && o is JSArray && a !== o && defaultSpecies(f.realm, o)) a else null
            var n = 0L
            for (x in -1 until args.size) {
                val e: Any? = if (x < 0) o else args[x]
                if (isConcatSpreadable(e)) {
                    e as JSObject
                    if (fresh != null && fresh.denseLen.toLong() == n && e is JSArray && e.length == e.denseLen.toLong() && e.onlyDense() && n + e.length < Int.MAX_VALUE / 2) {
                        moved(e.denseLen)
                        fresh.appendAll(e)
                        n += e.denseLen
                        continue
                    }
                    val l = len(e)
                    if (n + l > MAX_SAFE) typeErr("Invalid array length")
                    var k = 0L
                    while (k < l) {
                        val pk = key(k)
                        if (e.hasProperty(pk)) a.createDataPropertyOrThrow(key(n), e.get(pk, e))
                        n++
                        k++
                    }
                } else {
                    if (n >= MAX_SAFE) typeErr("Invalid array length")
                    if (fresh != null && fresh.denseLen.toLong() == n) fresh.pushInit(e) else a.createDataPropertyOrThrow(key(n), e)
                    n++
                }
            }
            if (fresh != null && fresh.length == n) return@method a
            setLen(a, n)
            a
        }.intrinsic = Direct.ARRAY_CONCAT
        proto.method(realm, "copyWithin", 2) { _, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            var to = relIndex(args.arg(0), n, 0)
            var from = relIndex(args.arg(1), n, 0)
            val fin = relIndex(args.arg(2), n, n)
            var count = minOf(fin - from, n - to)
            if (count > 0) {
                var dir = 1
                if (from < to && to < from + count) {
                    dir = -1
                    from += count - 1
                    to += count - 1
                }
                while (count > 0) {
                    val fk = key(from)
                    val tk = key(to)
                    if (o.hasProperty(fk)) o.setOrThrow(tk, o.get(fk, o)) else o.deleteOrThrow(tk)
                    from += dir
                    to += dir
                    count--
                }
            }
            o
        }
        proto.method(realm, "entries", 0) { f, t, _, _ -> ArrayIteratorObject(f.realm.arrayIteratorPrototype, Ops.toObject(t), 2) }
        proto.method(realm, "every", 1) { _, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            everyFrom(o, n, callable(args.arg(0)), args.arg(1), 0)
        }.intrinsic = MathIntrinsic.EVERY
        proto.method(realm, "fill", 1) { _, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val v = args.arg(0)
            var k = relIndex(args.arg(1), n, 0)
            val fin = relIndex(args.arg(2), n, n)
            if (o is JSArray && k < fin && fin <= minOf(o.length, o.denseLen + FILL_AT_ONCE)) {
                moved((fin - k).toInt())
                if (o.fillDense(v, k.toInt(), fin.toInt())) return@method o
            }
            while (k < fin) {
                o.setOrThrow(key(k), v)
                k++
            }
            o
        }.intrinsic = Direct.ARRAY_FILL
        proto.method(realm, "filter", 1) { f, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val cb = callable(args.arg(0))
            filterFrom(o, n, cb, args.arg(1), 0, speciesCreate(f.realm, o, 0), 0)
        }.intrinsic = MathIntrinsic.FILTER
        for ((name, fromEnd, wantIndex) in listOf(
            Triple("find", false, false), Triple("findIndex", false, true),
            Triple("findLast", true, false), Triple("findLastIndex", true, true),
        )) {
            proto.method(realm, name, 1) { _, t, args, _ ->
                val o = Ops.toObject(t)
                val n = len(o)
                val cb = callable(args.arg(0))
                findFrom(o, n, cb, args.arg(1), if (fromEnd) n - 1 else 0L, fromEnd, wantIndex)
            }.intrinsic = when {
                fromEnd -> if (wantIndex) MathIntrinsic.FIND_LAST_INDEX else MathIntrinsic.FIND_LAST
                else -> if (wantIndex) MathIntrinsic.FIND_INDEX else MathIntrinsic.FIND
            }
        }
        proto.method(realm, "flat", 0) { f, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            var depth = 1.0
            if (args.arg(0) !== Undefined) {
                depth = Ops.toIntegerOrInfinity(args.arg(0))
                if (depth < 0) depth = 0.0
            }
            val a = speciesCreate(f.realm, o, 0)
            flatten(a, o, n, 0, depth, null, null)
            a
        }
        proto.method(realm, "flatMap", 1) { f, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val cb = callable(args.arg(0))
            val a = speciesCreate(f.realm, o, 0)
            flatten(a, o, n, 0, 1.0, cb, args.arg(1))
            a
        }
        proto.method(realm, "forEach", 1) { _, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            forEachFrom(o, n, callable(args.arg(0)), args.arg(1), 0)
        }.intrinsic = MathIntrinsic.FOR_EACH
        proto.method(realm, "includes", 1) { _, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            if (n == 0L) false
            else {
                var k = startIndex(args.arg(1), n)
                var r = false
                if (o is JSArray && o.onlyDense()) {
                    val to = minOf(n, o.denseLen.toLong()).toInt()
                    if (k < to) {
                        moved(to - k.toInt())
                        if (o.denseIndexOf(args.arg(0), k.toInt(), to, true) >= 0) return@method true
                    }
                    // (past them the array has no elements: each is undefined)
                    return@method args.arg(0) === Undefined && maxOf(k, to.toLong()) < n
                }
                while (k < n) {
                    if (Ops.sameValueZero(o.get(key(k), o), args.arg(0))) { r = true; break }
                    k++
                }
                r
            }
        }.intrinsic = Direct.ARRAY_INCLUDES
        proto.method(realm, "indexOf", 1) { _, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            if (n == 0L) -1.0
            else {
                var k = startIndex(args.arg(1), n)
                var r = -1.0
                if (o is JSArray && o.onlyDense()) {
                    val to = minOf(n, o.denseLen.toLong()).toInt()
                    if (k >= to) return@method r
                    moved(to - k.toInt())
                    return@method o.denseIndexOf(args.arg(0), k.toInt(), to, false).toDouble()
                }
                while (k < n) {
                    val pk = key(k)
                    if (o.hasProperty(pk) && Ops.strictEquals(o.get(pk, o), args.arg(0))) { r = k.toDouble(); break }
                    k++
                }
                r
            }
        }.intrinsic = Direct.ARRAY_INDEX_OF
        /** [s] appended to [sb] [n] times, the length checked before. */
        fun appendRepeated(agent: Agent, sb: StringBuilder, s: String, n: Long) {
            if (s.isEmpty() || n <= 0) return
            // (no string is longer than an int: what counts is that the product does not wrap)
            agent.checkStringLength(sb.length + s.length.toLong() * n)
            for (i in 1..n) {
                if (i and 1023L == 0L) agent.checkInterrupt()
                sb.append(s)
            }
        }
        proto.method(realm, "join", 1) { f, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val sep = if (args.arg(0) === Undefined) "," else Ops.toString(args.arg(0))
            val sb = StringBuilder()
            var k = 0L
            while (k < n) {
                if (k > 0) sb.append(sep)
                val e: Any?
                if (o is JSArray && o.onlyDense()) {
                    if (k >= o.denseLen) {
                        // (nothing from here on: the separators, whose number is known)
                        appendRepeated(f.realm.agent, sb, sep, n - k - 1)
                        break
                    }
                    if (k and 1023L == 1023L) f.realm.agent.checkInterrupt()
                    e = o.boxedAt(k.toInt()).let { if (it === Hole) Undefined else it }
                } else e = o.get(key(k), o)
                // (an element that is an object is converted by a native as often as not, an array by this one: a level
                // of the call depth, as deep as the arrays nest; Agent.nested)
                if (e is JSObject) sb.append(f.realm.agent.nested { Ops.toString(e) })
                else if (e !== Undefined && e !== Null) sb.append(Ops.toString(e))
                if (sb.length > 65536) f.realm.agent.checkStringLength(sb.length.toLong())
                k++
            }
            sb.toString()
        }.intrinsic = Direct.ARRAY_JOIN
        proto.method(realm, "keys", 0) { f, t, _, _ -> ArrayIteratorObject(f.realm.arrayIteratorPrototype, Ops.toObject(t), 0) }
        proto.method(realm, "lastIndexOf", 1) { _, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            if (n == 0L) -1.0
            else {
                var k: Long = if (args.size > 1) {
                    val fi = Ops.toIntegerOrInfinity(args[1])
                    if (fi == Double.NEGATIVE_INFINITY) -1 else if (fi >= 0) minOf(fi, (n - 1).toDouble()).toLong() else (n + fi).toLong()
                } else n - 1
                var r = -1.0
                while (k >= 0) {
                    val pk = key(k)
                    if (o.hasProperty(pk) && Ops.strictEquals(o.get(pk, o), args.arg(0))) { r = k.toDouble(); break }
                    k--
                }
                r
            }
        }.intrinsic = Direct.ARRAY_LAST_INDEX_OF
        proto.method(realm, "map", 1) { f, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val cb = callable(args.arg(0))
            mapFrom(o, n, cb, args.arg(1), 0, speciesCreate(f.realm, o, n))
        }.intrinsic = MathIntrinsic.MAP
        proto.method(realm, "pop", 0) { _, t, _, _ ->
            if (t is JSArray) popDense(t)?.let { return@method it }
            val o = Ops.toObject(t)
            val n = len(o)
            if (isForeign(o)) {
                if (n == 0L) Undefined else (o as ForeignArray).spliceElements((n - 1).toInt(), 1, EMPTY_ARGS)[0]
            } else if (n == 0L) {
                setLen(o, 0)
                Undefined
            } else {
                val pk = key(n - 1)
                val e = o.get(pk, o)
                o.deleteOrThrow(pk)
                setLen(o, n - 1)
                e
            }
        }.intrinsic = Direct.ARRAY_POP
        proto.method(realm, "push", 1) { _, t, args, _ ->
            val o = Ops.toObject(t)
            var n = len(o)
            if (n + args.size > MAX_SAFE) typeErr("Pushing ${args.size} elements on an array-like of length $n is disallowed, as the total surpasses 2**53-1")
            if (isForeign(o)) {
                if (args.isNotEmpty()) (o as ForeignArray).spliceElements(n.toInt(), 0, args)
                (n + args.size).toDouble()
            } else if (o is JSArray && o.lengthWritable && !o.sparse && o.extensible && o.length == o.denseLen.toLong() && o.protoChainClean()) {
                for (a in args) o.pushInit(a)
                o.length.toDouble()
            } else {
                for (a in args) {
                    o.setOrThrow(key(n), a)
                    n++
                }
                setLen(o, n)
                n.toDouble()
            }
        }.intrinsic = dev.mooner.neonjs.runtime.MathIntrinsic.ARRAY_PUSH
        for ((name, right) in listOf("reduce" to false, "reduceRight" to true)) {
            proto.method(realm, name, 1) { _, t, args, _ ->
                val o = Ops.toObject(t)
                val n = len(o)
                val cb = callable(args.arg(0))
                var k = if (right) n - 1 else 0L
                var acc: Any?
                if (args.size >= 2) acc = args[1]
                else {
                    var found = false
                    acc = Undefined
                    while (if (right) k >= 0 else k < n) {
                        val pk = key(k)
                        if (o.hasProperty(pk)) {
                            acc = o.get(pk, o)
                            found = true
                            if (right) k-- else k++
                            break
                        }
                        if (right) k-- else k++
                    }
                    if (!found) typeErr("Reduce of empty array with no initial value")
                }
                reduceFrom(o, n, cb, acc, k, right)
            }.intrinsic = if (right) MathIntrinsic.REDUCE_RIGHT else MathIntrinsic.REDUCE
        }
        proto.method(realm, "reverse", 0) { _, t, _, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            if (o is JSArray && o.movable()) {
                moved(o.denseLen)
                o.reverseDense()
                return@method o
            }
            val mid = n / 2
            var lower = 0L
            while (lower != mid) {
                val upper = n - lower - 1
                val lk = key(lower)
                val uk = key(upper)
                val lowerExists = o.hasProperty(lk)
                val lowerValue = if (lowerExists) o.get(lk, o) else Undefined
                val upperExists = o.hasProperty(uk)
                val upperValue = if (upperExists) o.get(uk, o) else Undefined
                if (lowerExists && upperExists) {
                    o.setOrThrow(lk, upperValue)
                    o.setOrThrow(uk, lowerValue)
                } else if (upperExists) {
                    o.setOrThrow(lk, upperValue)
                    o.deleteOrThrow(uk)
                } else if (lowerExists) {
                    o.deleteOrThrow(lk)
                    o.setOrThrow(uk, lowerValue)
                }
                lower++
            }
            o
        }
        proto.method(realm, "shift", 0) { _, t, _, _ ->
            if (t is JSArray) shiftDense(t)?.let { return@method it }
            val o = Ops.toObject(t)
            val n = len(o)
            if (isForeign(o)) {
                if (n == 0L) Undefined else (o as ForeignArray).spliceElements(0, 1, EMPTY_ARGS)[0]
            } else if (n == 0L) {
                setLen(o, 0)
                Undefined
            } else {
                val first = o.get(0, o)
                var k = 1L
                while (k < n) {
                    val from = key(k)
                    val to = key(k - 1)
                    if (o.hasProperty(from)) o.setOrThrow(to, o.get(from, o)) else o.deleteOrThrow(to)
                    k++
                }
                o.deleteOrThrow(key(n - 1))
                setLen(o, n - 1)
                first
            }
        }.intrinsic = Direct.ARRAY_SHIFT
        proto.method(realm, "slice", 2) { f, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            var k = relIndex(args.arg(0), n, 0)
            val fin = relIndex(args.arg(1), n, n)
            val count = maxOf(fin - k, 0)
            val src = plainDense(o)
            if (src != null && fin <= src.denseLen && defaultSpecies(f.realm, src) && src.protoChainClean()) {
                moved(count.toInt())
                if (count >= 8192) Agent.current.get()?.reserveAllocation(count * 8)
                return@method if (count == 0L) JSArray(f.realm.arrayPrototype) else src.part(f.realm.arrayPrototype, k.toInt(), fin.toInt())
            }
            val a = speciesCreate(f.realm, o, count)
            var i = 0L
            while (k < fin) {
                val pk = key(k)
                if (o.hasProperty(pk)) a.createDataPropertyOrThrow(key(i), o.get(pk, o))
                k++
                i++
            }
            setLen(a, i)
            a
        }.intrinsic = Direct.ARRAY_SLICE
        proto.method(realm, "some", 1) { _, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            someFrom(o, n, callable(args.arg(0)), args.arg(1), 0)
        }.intrinsic = MathIntrinsic.SOME
        proto.method(realm, "sort", 1) { _, t, args, _ ->
            val cmp = args.arg(0)
            if (cmp !== Undefined && !Ops.isCallable(cmp)) typeErr("The comparison function must be either a function or undefined")
            val o = Ops.toObject(t)
            val n = len(o)
            val items = collectItems(o, n, true)
            putSorted(o, n, mergeSort(items, cmp))
        }.intrinsic = MathIntrinsic.SORT
        proto.method(realm, "splice", 2) { f, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val start = relIndex(args.arg(0), n, 0)
            val itemCount: Int
            val delCount: Long
            if (args.isEmpty()) {
                itemCount = 0
                delCount = 0
            } else if (args.size == 1) {
                itemCount = 0
                delCount = n - start
            } else {
                itemCount = args.size - 2
                val dc = Ops.toIntegerOrInfinity(args[1])
                delCount = minOf(maxOf(dc, 0.0), (n - start).toDouble()).toLong()
            }
            if (n + itemCount - delCount > MAX_SAFE) typeErr("Invalid array length")
            val a = speciesCreate(f.realm, o, delCount)
            if (isForeign(o)) {
                val removed = (o as ForeignArray).spliceElements(start.toInt(), delCount.toInt(), if (itemCount == 0) EMPTY_ARGS else args.copyOfRange(2, args.size))
                for (i in removed.indices) a.createDataPropertyOrThrow(key(i.toLong()), removed[i])
                setLen(a, delCount)
                return@method a
            }
            if (o is JSArray && a is JSArray && a !== o && a.length == delCount && a.denseLen == 0 && a.proto === f.realm.arrayPrototype && a.props == null && a.extensible &&
                n == o.length && n + itemCount < Int.MAX_VALUE / 2 && o.lengthWritable && o.movable()) {
                // (a: a new array of speciesCreate, or one like it)
                val from = start.toInt()
                val gone = delCount.toInt()
                moved(o.denseLen - from + itemCount)
                if (gone > 0) {
                    if (gone >= 8192) Agent.current.get()?.reserveAllocation(gone * 8L)
                    a.dense = o.dense.copyOfRange(from, from + gone)
                    a.denseLen = gone
                }
                o.replaceRange(from, gone, if (itemCount == 0) EMPTY_ARGS else args, if (itemCount == 0) 0 else 2)
                return@method a
            }
            var k = 0L
            while (k < delCount) {
                val from = key(start + k)
                if (o.hasProperty(from)) a.createDataPropertyOrThrow(key(k), o.get(from, o))
                k++
            }
            setLen(a, delCount)
            if (itemCount < delCount) {
                k = start
                while (k < n - delCount) {
                    val from = key(k + delCount)
                    val to = key(k + itemCount)
                    if (o.hasProperty(from)) o.setOrThrow(to, o.get(from, o)) else o.deleteOrThrow(to)
                    k++
                }
                k = n
                while (k > n - delCount + itemCount) {
                    o.deleteOrThrow(key(k - 1))
                    k--
                }
            } else if (itemCount > delCount) {
                k = n - delCount
                while (k > start) {
                    val from = key(k + delCount - 1)
                    val to = key(k + itemCount - 1)
                    if (o.hasProperty(from)) o.setOrThrow(to, o.get(from, o)) else o.deleteOrThrow(to)
                    k--
                }
            }
            for (i in 0 until itemCount) o.setOrThrow(key(start + i), args[i + 2])
            setLen(o, n - delCount + itemCount)
            a
        }
        proto.method(realm, "toLocaleString", 0) { f, t, _, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val sb = StringBuilder()
            var k = 0L
            while (k < n) {
                if (k > 0) sb.append(',')
                val e = o.get(key(k), o)
                // (a level of the call depth: an array's elements that are arrays, as deep as they nest; Agent.nested)
                if (e !== Undefined && e !== Null) sb.append(Ops.toString(f.realm.agent.nested { Ops.invoke(e, "toLocaleString", EMPTY_ARGS) }))
                k++
            }
            sb.toString()
        }
        proto.method(realm, "toReversed", 0) { f, t, _, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val a = arrayCreate(f.realm, n)
            var k = 0L
            while (k < n) {
                a.createDataPropertyOrThrow(key(k), o.get(key(n - k - 1), o))
                k++
            }
            a
        }
        proto.method(realm, "toSorted", 1) { f, t, args, _ ->
            val cmp = args.arg(0)
            if (cmp !== Undefined && !Ops.isCallable(cmp)) typeErr("The comparison function must be either a function or undefined")
            val o = Ops.toObject(t)
            val n = len(o)
            val a = arrayCreate(f.realm, n)
            val items = collectItems(o, n, false)
            val sorted = mergeSort(items, cmp)
            for (i in sorted.indices) createElement(a, i.toLong(), sorted[i])
            a
        }.intrinsic = MathIntrinsic.TO_SORTED
        proto.method(realm, "toSpliced", 2) { f, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val start = relIndex(args.arg(0), n, 0)
            val insertCount: Int
            val skip: Long
            if (args.isEmpty()) { insertCount = 0; skip = 0 }
            else if (args.size == 1) { insertCount = 0; skip = n - start }
            else {
                insertCount = args.size - 2
                val sc = Ops.toIntegerOrInfinity(args[1])
                skip = minOf(maxOf(sc, 0.0), (n - start).toDouble()).toLong()
            }
            val newLen = n + insertCount - skip
            if (newLen > MAX_SAFE) typeErr("Invalid array length")
            val a = arrayCreate(f.realm, newLen)
            var i = 0L
            var r = start + skip
            while (i < start) {
                a.createDataPropertyOrThrow(key(i), o.get(key(i), o))
                i++
            }
            for (j in 0 until insertCount) {
                a.createDataPropertyOrThrow(key(i), args[j + 2])
                i++
            }
            while (i < newLen) {
                a.createDataPropertyOrThrow(key(i), o.get(key(r), o))
                i++
                r++
            }
            a
        }
        proto.method(realm, "toString", 0) { _, t, _, _ ->
            val o = Ops.toObject(t)
            val join = o.get("join", o)
            if (Ops.isCallable(join)) (join as JSObject).call(o, EMPTY_ARGS)
            else ObjectBuiltins.objectToString(o)
        }
        proto.method(realm, "unshift", 1) { _, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val c = args.size
            if (isForeign(o)) {
                if (c > 0) (o as ForeignArray).spliceElements(0, 0, args)
                return@method (n + c).toDouble()
            }
            if (o is JSArray && c > 0 && n + c < Int.MAX_VALUE / 2 && o.lengthWritable && o.movable()) {
                moved(o.denseLen + c)
                o.replaceRange(0, 0, args, 0)
                return@method (n + c).toDouble()
            }
            if (c > 0) {
                if (n + c > MAX_SAFE) typeErr("Invalid array length")
                var k = n
                while (k > 0) {
                    val from = key(k - 1)
                    val to = key(k + c - 1)
                    if (o.hasProperty(from)) o.setOrThrow(to, o.get(from, o)) else o.deleteOrThrow(to)
                    k--
                }
                for (j in 0 until c) o.setOrThrow(key(j.toLong()), args[j])
            }
            setLen(o, n + c)
            (n + c).toDouble()
        }
        val values = proto.function(realm, "values", 0) { f, t, _, _ -> ArrayIteratorObject(f.realm.arrayIteratorPrototype, Ops.toObject(t), 1) }
        realm.arrayProtoValues = values
        proto.defineOwn(JSSymbol.iterator, values, Attr.WC)
        realm.arrayValues = values
        proto.method(realm, "with", 2) { f, t, args, _ ->
            val o = Ops.toObject(t)
            val n = len(o)
            val rel = Ops.toIntegerOrInfinity(args.arg(0))
            val actual = if (rel >= 0) rel else n + rel
            if (actual >= n || actual < 0) rangeErr("Invalid index")
            val a = arrayCreate(f.realm, n)
            var k = 0L
            while (k < n) {
                a.createDataPropertyOrThrow(key(k), if (k.toDouble() == actual) args.arg(1) else o.get(key(k), o))
                k++
            }
            a
        }
        val uns = BuiltinObject(realm, null)
        for (n in listOf("at", "copyWithin", "entries", "fill", "find", "findIndex", "findLast", "findLastIndex", "flat",
            "flatMap", "includes", "keys", "toReversed", "toSorted", "toSpliced", "values")) uns.createDataProperty(n, true)
        proto.defineOwn(JSSymbol.unscopables, uns, Attr.CONFIGURABLE)

        // ---------------- Array iterator
        val aip = BuiltinObject(realm, realm.iteratorPrototype)
        realm.arrayIteratorPrototype = aip
        val next = aip.function(realm, "next", 0) { f, t, _, _ ->
            val it = t as? ArrayIteratorObject ?: typeErr("next method called on incompatible receiver")
            val v = step(f.realm, it)
            if (v === NotFound) Iteration.createIterResult(f.realm, Undefined, true) else Iteration.createIterResult(f.realm, v, false)
        }
        realm.arrayIteratorNext = next
        aip.value(JSSymbol.toStringTag, "Array Iterator", Attr.CONFIGURABLE)
    }

    /**
     * %ArrayIteratorPrototype%.next of [it] without its result object: the next value, NotFound when done (for-of steps
     * through here when the iterator's next method is that intrinsic, see Iteration.stepValue).
     */
    @JvmStatic
    fun step(realm: Realm, it: ArrayIteratorObject): Any? {
        val o = it.iterated ?: return NotFound
        val idx = it.index
        // an array's dense element, of a values iterator: what the steps below read (JSArray.getIndexFast)
        if (o is JSArray && it.kind == 1 && !o.sparse && idx < o.denseLen) {
            val v = o.boxedAt(idx.toInt())
            if (v !== Hole) {
                it.index = idx + 1
                return v
            }
        }
        if (o.special and JSObject.FOREIGN_ARRAY != 0 && o is ForeignArray) {
            // a host List or array: its length and elements read directly
            if (idx >= o.foreignLength()) {
                it.iterated = null
                return NotFound
            }
            it.index = idx + 1
            return when (it.kind) {
                0 -> idx.toDouble()
                1 -> o.foreignElement(idx.toInt())
                else -> Builtins.arrayOf(realm, listOf(idx.toDouble(), o.foreignElement(idx.toInt())))
            }
        }
        val n = if (o is TypedArrayLike) {
            if (o.isOutOfBounds()) typeErr("Cannot perform %ArrayIteratorPrototype%.next on a detached or out-of-bounds TypedArray")
            o.typedLength()
        } else len(o)
        if (idx >= n) {
            it.iterated = null
            return NotFound
        }
        it.index = idx + 1
        return when (it.kind) {
            0 -> idx.toDouble()
            1 -> o.get(key(idx), o)
            else -> Builtins.arrayOf(realm, listOf(idx.toDouble(), o.get(key(idx), o)))
        }
    }

    private fun startIndex(v: Any?, n: Long): Long {
        val fi = Ops.toIntegerOrInfinity(v)
        if (fi == Double.POSITIVE_INFINITY) return n
        if (fi == Double.NEGATIVE_INFINITY) return 0
        return if (fi >= 0) fi.toLong() else maxOf(n + fi.toLong(), 0)
    }

    private fun flatten(target: JSObject, src: JSObject, srcLen: Long, start0: Long, depth: Double, mapper: JSObject?, thisArg: Any?): Long {
        var targetIndex = start0
        var si = 0L
        val agent = Agent.current()
        while (si < srcLen) {
            // (arrays that share their elements, a = [a, a] repeated, are walked once per path: 2^depth steps)
            agent.tick()
            var el = element(src, si)
            if (el !== NotFound) {
                if (mapper != null) el = mapper.call(thisArg, arrayOf(el, Ops.num(si), src))
                var shouldFlatten = false
                if (depth > 0) shouldFlatten = Ops.isArray(el)
                if (shouldFlatten) {
                    el as JSObject
                    val elLen = len(el)
                    // (a level of the call depth for each level of nesting: Agent.nested)
                    targetIndex = agent.nested { flatten(target, el, elLen, targetIndex, if (depth == Double.POSITIVE_INFINITY) depth else depth - 1, null, null) }
                } else {
                    if (targetIndex >= MAX_SAFE) typeErr("Invalid array length")
                    createElement(target, targetIndex, el)
                    targetIndex++
                }
            }
            si++
        }
        return targetIndex
    }

    /** SortIndexedProperties' first step: the elements of [o] below [n], those absent left out ([skipHoles]) or undefined. */
    private fun collectItems(o: JSObject, n: Long, skipHoles: Boolean): Array<Any?> {
        val a = plainDense(o)
        if (a != null && a.denseLen.toLong() == n && !a.holesIn(0, a.denseLen)) return a.boxes(0, a.denseLen)
        val items = ArrayList<Any?>()
        var k = 0L
        while (k < n) {
            val v = element(o, k)
            if (v !== NotFound) items.add(v) else if (!skipHoles) items.add(Undefined)
            k++
        }
        return items.toTypedArray()
    }

    /** sort's last steps: [items] written to [o] in order, and what is left below [n] deleted (a comparator may have changed it). */
    fun putSorted(o: JSObject, n: Long, items: Array<Any?>): JSObject {
        val a = plainDense(o)
        if (a != null && a.denseLen == items.size && !a.holesIn(0, a.denseLen)) {
            // (an array's dense elements are writable data properties)
            for (i in items.indices) a.putDense(i, items[i])
        } else for (i in items.indices) o.setOrThrow(key(i.toLong()), items[i])
        var k = items.size.toLong()
        while (k < n) o.deleteOrThrow(key(k++))
        return o
    }

    // The loops of the builtins with a callback, from element [from] on: all of a call's work after its arguments are
    // looked at, and what is left of it where compiled code that had the builtin in place left it (jit.opt.HostedSite).

    fun forEachFrom(o: JSObject, n: Long, cb: JSObject, thisArg: Any?, from: Long): Any? {
        var k = from
        while (k < n) {
            val v = element(o, k)
            if (v !== NotFound) cb.call(thisArg, arrayOf(v, Ops.num(k), o))
            k++
        }
        return Undefined
    }

    fun mapFrom(o: JSObject, n: Long, cb: JSObject, thisArg: Any?, from: Long, a: JSObject): Any? {
        var k = from
        while (k < n) {
            val v = element(o, k)
            if (v !== NotFound) createElement(a, k, cb.call(thisArg, arrayOf(v, Ops.num(k), o)))
            k++
        }
        return a
    }

    /** ([a] has [count] elements so far) */
    fun filterFrom(o: JSObject, n: Long, cb: JSObject, thisArg: Any?, from: Long, a: JSObject, count: Long): Any? {
        var to = count
        var k = from
        while (k < n) {
            val v = element(o, k)
            if (v !== NotFound && Ops.toBoolean(cb.call(thisArg, arrayOf(v, Ops.num(k), o)))) {
                createElement(a, to, v)
                to++
            }
            k++
        }
        return a
    }

    fun everyFrom(o: JSObject, n: Long, cb: JSObject, thisArg: Any?, from: Long): Any? {
        var k = from
        while (k < n) {
            val v = element(o, k)
            if (v !== NotFound && !Ops.toBoolean(cb.call(thisArg, arrayOf(v, Ops.num(k), o)))) return false
            k++
        }
        return true
    }

    fun someFrom(o: JSObject, n: Long, cb: JSObject, thisArg: Any?, from: Long): Any? {
        var k = from
        while (k < n) {
            val v = element(o, k)
            if (v !== NotFound && Ops.toBoolean(cb.call(thisArg, arrayOf(v, Ops.num(k), o)))) return true
            k++
        }
        return false
    }

    fun findFrom(o: JSObject, n: Long, cb: JSObject, thisArg: Any?, from: Long, fromEnd: Boolean, wantIndex: Boolean): Any? {
        var k = from
        while (if (fromEnd) k >= 0 else k < n) {
            val v = element(o, k).let { if (it === NotFound) Undefined else it }
            if (Ops.toBoolean(cb.call(thisArg, arrayOf(v, Ops.num(k), o)))) return if (wantIndex) k.toDouble() else v
            if (fromEnd) k-- else k++
        }
        return if (wantIndex) -1.0 else Undefined
    }

    fun reduceFrom(o: JSObject, n: Long, cb: JSObject, start: Any?, from: Long, right: Boolean): Any? {
        var acc = start
        var k = from
        while (if (right) k >= 0 else k < n) {
            val v = element(o, k)
            if (v !== NotFound) acc = cb.call(Undefined, arrayOf(acc, v, Ops.num(k), o))
            if (right) k-- else k++
        }
        return acc
    }

    /** SortCompare */
    fun sortCompare(x: Any?, y: Any?, cmp: Any?): Int {
        if (x === Undefined && y === Undefined) return 0
        if (x === Undefined) return 1
        if (y === Undefined) return -1
        if (cmp !== Undefined) {
            val v = Ops.toNumber((cmp as JSObject).call(Undefined, arrayOf(x, y)))
            return if (v.isNaN()) 0 else if (v < 0) -1 else if (v > 0) 1 else 0
        }
        val xs = Ops.toString(x)
        val ys = Ops.toString(y)
        return xs.compareTo(ys).let { if (it < 0) -1 else if (it > 0) 1 else 0 }
    }

    /** Stable merge sort tolerant of inconsistent comparators. [items] is written to. */
    fun mergeSort(items: Array<Any?>, cmp: Any?): Array<Any?> =
        if (items.size < 2) items else MergeSort(items, arrayOfNulls(items.size), cmp).runsFrom(0)

    /** Array.from */
    fun from(realm: Realm, c: Any?, items: Any?, mapfn: Any?, thisArg: Any?): Any? {
        val mapping = mapfn !== Undefined
        if (mapping && !Ops.isCallable(mapfn)) typeErr("${Ops.describe(mapfn)} is not a function")
        val usingIterator = Ops.getMethod(items, JSSymbol.iterator)
        if (usingIterator !== Undefined) {
            // (Array itself: a new array nothing of the program sees before it is returned, whose elements are pushed)
            val fresh = if (c is NativeFunction && c.intrinsic == Direct.NEW_ARRAY) JSArray(c.realm.arrayPrototype) else null
            val a: JSObject = fresh ?: if (Ops.isConstructor(c)) (c as JSObject).construct(EMPTY_ARGS, c) as JSObject else arrayCreate(realm, 0)
            if (fresh != null && !mapping && Iteration.appendArray(realm, items, fresh)) return a
            val rec = Iteration.fromMethod(items, usingIterator)
            if (fresh != null && !mapping && Iteration.appendRest(rec, fresh)) return a
            var k = 0L
            while (true) {
                if (k >= MAX_SAFE) {
                    val err = JSException.typeError("Invalid array length")
                    Iteration.closeAndRethrow(rec, err)
                }
                val v = Iteration.stepValue(rec)
                if (v === NotFound) {
                    if (fresh == null) setLen(a, k)
                    return a
                }
                try {
                    val mv = if (mapping) (mapfn as JSObject).call(thisArg, arrayOf(v, k.toDouble())) else v
                    if (fresh != null) fresh.pushInit(mv) else a.createDataPropertyOrThrow(key(k), mv)
                } catch (t: Throwable) {
                    Iteration.closeAndRethrow(rec, t)
                }
                k++
            }
        }
        val arrayLike = Ops.toObject(items)
        val n = len(arrayLike)
        val a: JSObject = if (Ops.isConstructor(c)) (c as JSObject).construct(arrayOf(n.toDouble()), c) as JSObject else arrayCreate(realm, n)
        var k = 0L
        while (k < n) {
            val v = arrayLike.get(key(k), arrayLike)
            a.createDataPropertyOrThrow(key(k), if (mapping) (mapfn as JSObject).call(thisArg, arrayOf(v, k.toDouble())) else v)
            k++
        }
        setLen(a, n)
        return a
    }
}

/** Where Array.prototype has its `constructor`, a data property, and Array its Symbol.species, an accessor, while they have these shapes. */
class SpeciesSlots(@JvmField val prototype: Shape, @JvmField val constructorSlot: Int, @JvmField val constructor: Shape, @JvmField val speciesSlot: Int)

/** Implemented by typed arrays so the array iterator can query their length. */
interface TypedArrayLike {
    fun typedLength(): Long
    fun isOutOfBounds(): Boolean
}

/**
 * The merge sort of `sort` and `toSorted` (the default order's and any comparator's), [src] the items and [dst] as much
 * room: insertion sort of runs of [RUN] ([runsFrom]), then merges of runs of twice the width each time ([mergeFrom]).
 * Compiled code with the sort in place does the very same steps on two such arrays (jit.opt.HostedSite), and leaves
 * the rest to these from any run or any point of a merge: what a comparator that contradicts itself results in does
 * not depend on who sorts.
 */
internal class MergeSort(private var src: Array<Any?>, private var dst: Array<Any?>, private val cmp: Any?) {
    private val n = src.size
    // the default order compares in Kotlin (strings of any length): the agent's limits are checked once per 1,024
    // comparisons (a comparator's calls check them too)
    private val agent = Agent.current.get()
    private var compares = 0

    private fun compare(x: Any?, y: Any?): Int {
        if (++compares and 1023 == 0) agent?.checkInterrupt()
        return ArrayBuiltins.sortCompare(x, y, cmp)
    }

    /** From the run at [from] on: the items sorted. */
    fun runsFrom(from: Int): Array<Any?> {
        var i = from
        while (i < n) {
            val end = minOf(i + RUN, n)
            for (j in i + 1 until end) {
                val v = src[j]
                var k = j - 1
                while (k >= i && compare(src[k], v) > 0) {
                    src[k + 1] = src[k]
                    k--
                }
                src[k + 1] = v
            }
            i = end
        }
        return merges(RUN, 0)
    }

    private fun merges(from: Int, start: Int): Array<Any?> {
        var width = from
        var lo = start
        while (width < n) {
            while (lo < n) {
                val mid = minOf(lo + width, n)
                val hi = minOf(lo + 2 * width, n)
                merge(mid, hi, lo, mid, lo)
                lo = hi
            }
            val t = src
            src = dst
            dst = t
            width *= 2
            lo = 0
        }
        return src
    }

    /** What is left of the runs up to [mid] and up to [hi] merged, from [a0] and [b0], to [o0] on. */
    private fun merge(mid: Int, hi: Int, a0: Int, b0: Int, o0: Int) {
        var a = a0
        var b = b0
        var o = o0
        while (a < mid && b < hi) {
            if (compare(src[b], src[a]) < 0) dst[o++] = src[b++] else dst[o++] = src[a++]
        }
        while (a < mid) dst[o++] = src[a++]
        while (b < hi) dst[o++] = src[b++]
    }

    /** From inside a merge of runs of [width] on: the items sorted. */
    fun mergeFrom(width: Int, mid: Int, hi: Int, a: Int, b: Int, o: Int): Array<Any?> {
        merge(mid, hi, a, b, o)
        return merges(width, hi)
    }

    companion object {
        const val RUN = 8
    }
}
