package dev.mooner.neonjs.builtins

import dev.mooner.neonjs.runtime.*
import dev.mooner.neonjs.vm.*

internal object PromiseBuiltins {
    fun install(realm: Realm) {
        val proto = BuiltinObject(realm, realm.objectPrototype)
        realm.promisePrototype = proto
        val ctor = makeCtor(realm, "Promise", 1, proto) { f, _, args, nt ->
            if (nt == null) typeErr("Promise constructor cannot be invoked without 'new'")
            val executor = args.arg(0)
            if (!Ops.isCallable(executor)) typeErr("Promise resolver ${Ops.describe(executor)} is not a function")
            val p = JSPromise(Ops.getPrototypeFromConstructor(nt) { it.promisePrototype })
            val c = PromiseCapability(f.realm, p)
            try {
                // (the function that rejects is not made for an executor that cannot see it)
                if (executor is JSClosure && !executor.code.seesSecondArgument()) executor.call(Undefined, arrayOf(c.resolve))
                else (executor as JSObject).call(Undefined, arrayOf(c.resolve, c.reject))
            } catch (e: Throwable) {
                c.rejectWith(Rt.thrownValue(e, f.realm))
            }
            p
        }
        realm.promiseConstructor = ctor
        realm.global("Promise", ctor)
        ctor.getter(realm, JSSymbol.species) { _, t, _, _ -> t }
        realm.promiseSpeciesGetter = (ctor.at(ctor.find(JSSymbol.species)) as Accessor).getter

        ctor.method(realm, "all", 1) { f, t, args, _ -> combinator(f.realm, t, args.arg(0), ALL) }
        ctor.method(realm, "allSettled", 1) { f, t, args, _ -> combinator(f.realm, t, args.arg(0), ALL_SETTLED) }
        ctor.method(realm, "allKeyed", 1) { f, t, args, _ -> keyedCombinator(f.realm, t, args.arg(0), false) }
        ctor.method(realm, "allSettledKeyed", 1) { f, t, args, _ -> keyedCombinator(f.realm, t, args.arg(0), true) }
        ctor.method(realm, "any", 1) { f, t, args, _ -> combinator(f.realm, t, args.arg(0), ANY) }
        ctor.method(realm, "race", 1) { f, t, args, _ -> combinator(f.realm, t, args.arg(0), RACE) }
        ctor.method(realm, "reject", 1) { f, t, args, _ ->
            val cap = Promises.newPromiseCapability(f.realm, t)
            cap.rejectWith(args.arg(0))
            cap.promise
        }
        val resolve = ctor.function(realm, "resolve", 1) { f, t, args, _ ->
            if (t !is JSObject) typeErr("PromiseResolve called on non-object")
            Promises.promiseResolve(f.realm, t, args.arg(0))
        }
        realm.promiseResolve = resolve
        ctor.method(realm, "withResolvers", 0) { f, t, _, _ ->
            val cap = Promises.newPromiseCapability(f.realm, t)
            val o = JSObject(f.realm.objectPrototype)
            o.createDataPropertyOrThrow("promise", cap.promise)
            o.createDataPropertyOrThrow("resolve", cap.resolve)
            o.createDataPropertyOrThrow("reject", cap.reject)
            o
        }
        ctor.method(realm, "try", 1) { f, t, args, _ ->
            if (t !is JSObject) typeErr("Promise.try called on non-object")
            val r = try {
                Ops.call(args.arg(0), Undefined, if (args.size > 1) args.copyOfRange(1, args.size) else EMPTY_ARGS)
            } catch (e: Throwable) {
                val thrown = Rt.thrownValue(e, f.realm)
                val cap = Promises.newPromiseCapability(f.realm, t)
                cap.rejectWith(thrown)
                return@method cap.promise
            }
            // a returned promise of the same constructor is not wrapped
            Promises.promiseResolve(f.realm, t, r)
        }

        realm.promiseThen = proto.function(realm, "then", 2) { f, t, args, _ ->
            val p = t as? JSPromise ?: typeErr("Method Promise.prototype.then called on incompatible receiver ${Ops.describe(t)}")
            if (Promises.plain(f.realm, p)) return@function Promises.then(f.realm, p, args.arg(0), args.arg(1))
            val c = Ops.speciesConstructor(p, f.realm.promiseConstructor)
            val cap = Promises.newPromiseCapability(f.realm, c)
            Promises.performThen(f.realm, p, args.arg(0), args.arg(1), cap)
        }
        proto.method(realm, "catch", 1) { f, t, args, _ ->
            if (t is JSPromise && Promises.plain(f.realm, t)) Promises.then(f.realm, t, Undefined, args.arg(0))
            else Ops.invoke(t, "then", arrayOf(Undefined, args.arg(0)))
        }
        proto.method(realm, "finally", 1) { f, t, args, _ ->
            if (t !is JSObject) typeErr("Promise.prototype.finally called on non-object")
            val c = Ops.speciesConstructor(t, f.realm.promiseConstructor)
            val onFinally = args.arg(0)
            val thenFinally: Any?
            val catchFinally: Any?
            if (!Ops.isCallable(onFinally)) {
                thenFinally = onFinally
                catchFinally = onFinally
            } else {
                thenFinally = NativeFunction(f.realm, "", 1, { ff, _, a, _ ->
                    val value = a.arg(0)
                    val result = (onFinally as JSObject).call(Undefined, EMPTY_ARGS)
                    val promise = Promises.promiseResolve(ff.realm, c, result)
                    val valueThunk = NativeFunction(ff.realm, "", 0, { _, _, _, _ -> value })
                    Ops.invoke(promise, "then", arrayOf(valueThunk))
                })
                catchFinally = NativeFunction(f.realm, "", 1, { ff, _, a, _ ->
                    val reason = a.arg(0)
                    val result = (onFinally as JSObject).call(Undefined, EMPTY_ARGS)
                    val promise = Promises.promiseResolve(ff.realm, c, result)
                    val thrower = NativeFunction(ff.realm, "", 0, { _, _, _, _ -> throw JSException(reason) })
                    Ops.invoke(promise, "then", arrayOf(thrower))
                })
            }
            Ops.invoke(t, "then", arrayOf(thenFinally, catchFinally))
        }
        proto.value(JSSymbol.toStringTag, "Promise", Attr.CONFIGURABLE)
    }

    /** [kind]: [ALL], [ALL_SETTLED], [ANY] or [RACE]. */
    private fun combinator(realm: Realm, c: Any?, iterable: Any?, kind: Int): Any? {
        val cap = Promises.newPromiseCapability(realm, c)
        c as JSObject
        val promiseResolve: Any?
        try {
            promiseResolve = c.get("resolve", c)
            if (!Ops.isCallable(promiseResolve)) typeErr("Promise resolve is not a function")
        } catch (t: Throwable) {
            cap.rejectWith(Rt.thrownValue(t, realm))
            return cap.promise
        }
        val rec: IteratorRecord
        try {
            rec = Iteration.getIterator(realm, iterable, false)
        } catch (t: Throwable) {
            cap.rejectWith(Rt.thrownValue(t, realm))
            return cap.promise
        }
        try {
            return performCombinator(realm, rec, c, cap, promiseResolve, kind)
        } catch (t: Throwable) {
            val thrown = Rt.thrownValue(t, realm)
            if (!rec.done) Iteration.closeOnThrow(rec)
            cap.rejectWith(thrown)
            return cap.promise
        }
    }

    /** Promise.allKeyed ([settled] false) and Promise.allSettledKeyed ([settled] true), proposal-await-dictionary. */
    private fun keyedCombinator(realm: Realm, c: Any?, promises: Any?, settled: Boolean): Any? {
        val cap = Promises.newPromiseCapability(realm, c)
        c as JSObject
        val promiseResolve: Any?
        try {
            promiseResolve = c.get("resolve", c)
            if (!Ops.isCallable(promiseResolve)) typeErr("Promise resolve is not a function")
        } catch (t: Throwable) {
            cap.rejectWith(Rt.thrownValue(t, realm))
            return cap.promise
        }
        if (promises !is JSObject) {
            val name = if (settled) "allSettledKeyed" else "allKeyed"
            cap.rejectWith(realm.newError(ErrorKind.TYPE, "Promise.$name requires an object argument"))
            return cap.promise
        }
        try {
            performKeyed(realm, promises, c, cap, promiseResolve, settled)
        } catch (t: Throwable) {
            cap.rejectWith(Rt.thrownValue(t, realm))
        }
        return cap.promise
    }

    /** Shared state of one PerformPromiseAllKeyed: the entries list and `[[RemainingElements]]`. */
    private class KeyedState(@JvmField val cap: PromiseCapability) {
        @JvmField val keys = ArrayList<Any>()
        @JvmField val values = ArrayList<Any?>()
        @JvmField var remaining = 1

        /** Decrements `[[RemainingElements]]`; at zero resolves with CreateKeyedPromiseCombinatorResultObject(entries). */
        fun elementDone(): Any? {
            if (--remaining != 0) return Undefined
            val obj = JSObject(null)
            for (i in keys.indices) obj.createDataPropertyOrThrow(keys[i], values[i])
            return cap.resolveWith(obj)
        }
    }

    /** PerformPromiseAllKeyed(variant, promises, ctor, resultCapability, promiseResolve) */
    private fun performKeyed(realm: Realm, promises: JSObject, c: JSObject, cap: PromiseCapability, promiseResolve: Any?, settled: Boolean) {
        val st = KeyedState(cap)
        var steps = 0
        for (key in promises.ownPropertyKeys()) {
            if (++steps and 1023 == 0) realm.agent.checkInterrupt()
            val desc = promises.getOwnProperty(key) ?: continue
            if (!desc.enumerable) continue
            val propertyValue = promises.get(key, promises)
            val index = st.keys.size
            st.keys.add(key)
            st.values.add(Undefined)
            val nextPromise = Ops.call(promiseResolve, c, arrayOf(propertyValue))
            val alreadyCalled = BooleanArray(1)
            val onFulfilled = keyedElement(realm, st, index, alreadyCalled, if (settled) "fulfilled" else null)
            val onRejected = if (settled) keyedElement(realm, st, index, alreadyCalled, "rejected") else cap.reject
            st.remaining++
            Ops.invoke(nextPromise, "then", arrayOf(onFulfilled, onRejected))
        }
        st.elementDone()
    }

    /**
     * A keyed combinator element function: stores the value (or, with a [status], a settlement record) at [index]
     * once, sharing [alreadyCalled] with its sibling.
     */
    private fun keyedElement(realm: Realm, st: KeyedState, index: Int, alreadyCalled: BooleanArray, status: String?): NativeFunction =
        NativeFunction(realm, "", 1, { ff, _, a, _ ->
            if (alreadyCalled[0]) Undefined
            else {
                alreadyCalled[0] = true
                val v = a.arg(0)
                st.values[index] = if (status == null) v else {
                    val o = JSObject(ff.realm.objectPrototype)
                    o.createDataPropertyOrThrow("status", status)
                    o.createDataPropertyOrThrow(if (status == "fulfilled") "value" else "reason", v)
                    o
                }
                st.elementDone()
            }
        })

    /** What Promise.all, allSettled and any gather for [cap]: a value for each promise, by its place, until none is left. */
    private class Gathered(private val realm: Realm, val cap: PromiseCapability, val kind: Int) {
        private val values = ArrayList<Any?>()
        /** How many are still to settle, and one until all were asked. */
        private var remaining = 1

        /** The place of one more. */
        fun place(): Int {
            if (kind == RACE) return 0
            values.add(Undefined)
            remaining++
            return values.size - 1
        }

        /** The one at place [i] settled. */
        fun settled(i: Int, fulfilled: Boolean, value: Any?) {
            when (kind) {
                ALL -> if (!fulfilled) return reject(value)
                ANY -> if (fulfilled) return resolve(value)
                RACE -> return if (fulfilled) resolve(value) else reject(value)
            }
            values[i] = if (kind != ALL_SETTLED) value else JSObject(realm.objectPrototype).also {
                it.createDataPropertyOrThrow("status", if (fulfilled) "fulfilled" else "rejected")
                it.createDataPropertyOrThrow(if (fulfilled) "value" else "reason", value)
            }
            done()
        }

        private fun resolve(value: Any?) {
            cap.resolveWith(value)
        }

        private fun reject(value: Any?) {
            cap.rejectWith(value)
        }

        /** One less to wait for. */
        fun done() {
            if (kind == RACE || --remaining != 0) return
            if (kind != ANY) resolve(Builtins.arrayOf(realm, values)) else {
                val err = realm.newError(ErrorKind.AGGREGATE, "All promises were rejected")
                err.defineOwn("errors", Builtins.arrayOf(realm, values), Attr.WC)
                reject(err)
            }
        }
    }

    /** The promise at place [at] of those of [all], one of the realm's own: what `then` would be given, nobody sees. */
    private class Gathering(private val all: Gathered, private val at: Int) : HostReaction() {
        override fun settled(fulfilled: Boolean, value: Any?) = all.settled(at, fulfilled, value)
    }

    private fun performCombinator(realm: Realm, rec: IteratorRecord, c: JSObject, cap: PromiseCapability, promiseResolve: Any?, kind: Int): Any? {
        val all = Gathered(realm, cap, kind)
        val native = c === realm.promiseConstructor && promiseResolve === realm.promiseResolve
        while (true) {
            val next = Iteration.stepValue(rec)
            if (next === NotFound) {
                all.done()
                return cap.promise
            }
            val i = all.place()
            val p = if (native) Promises.promiseResolve(realm, c, next) else Ops.call(promiseResolve, c, arrayOf(next))
            if (native && p is JSPromise && Promises.plain(realm, p)) {
                Promises.add(realm, p, Gathering(all, i))
                continue
            }
            var called = false
            fun element(fulfilled: Boolean) = NativeFunction(realm, "", 1, { _, _, a, _ ->
                if (!called) {
                    called = true
                    all.settled(i, fulfilled, a.arg(0))
                }
                Undefined
            })
            val onFulfilled = if (kind == ALL || kind == ALL_SETTLED) element(true) else cap.resolve
            Ops.invoke(p, "then", arrayOf(onFulfilled, if (kind == ALL_SETTLED || kind == ANY) element(false) else cap.reject))
        }
    }

    private const val ALL = 0
    private const val ALL_SETTLED = 1
    private const val ANY = 2
    private const val RACE = 3
}

internal object GlobalBuiltins {
    fun install(realm: Realm) {
        val g = realm.globalObject
        g.defineOwn("globalThis", g, Attr.WC)
        g.defineOwn("Infinity", Double.POSITIVE_INFINITY, Attr.NONE)
        g.defineOwn("NaN", Double.NaN, Attr.NONE)
        g.defineOwn("undefined", Undefined, Attr.NONE)
        realm.evalFunction = g.function(realm, "eval", 1) { f, _, args, _ -> Evaluator.indirectEval(f.realm, args.arg(0)) }
        g.method(realm, "isFinite", 1) { _, _, args, _ -> val d = Ops.toNumber(args.arg(0)); !d.isNaN() && !d.isInfinite() }.intrinsic = Direct.IS_FINITE
        g.method(realm, "isNaN", 1) { _, _, args, _ -> Ops.toNumber(args.arg(0)).isNaN() }.intrinsic = Direct.IS_NAN
        val pf = g.function(realm, "parseFloat", 1) { f, _, args, _ -> parseFloat(Ops.toString(args.arg(0)).also { f.realm.agent.work(it.length.toLong()) }) }.also { it.intrinsic = Direct.PARSE_FLOAT }
        val pi = g.function(realm, "parseInt", 2) { f, _, args, _ -> parseInt(Ops.toString(args.arg(0)).also { f.realm.agent.work(it.length.toLong()) }, args.arg(1)) }.also { it.intrinsic = Direct.PARSE_INT }
        val numCtor = g.get("Number") as JSObject
        numCtor.defineOwn("parseFloat", pf, Attr.WC)
        numCtor.defineOwn("parseInt", pi, Attr.WC)
        g.method(realm, "decodeURI", 1) { _, _, args, _ -> URICoding.decode(Ops.toString(args.arg(0)), URICoding.RESERVED) ?: throw JSException.uriError("URI malformed") }.intrinsic = Direct.DECODE_URI
        g.method(realm, "decodeURIComponent", 1) { _, _, args, _ -> URICoding.decode(Ops.toString(args.arg(0)), URICoding.NONE) ?: throw JSException.uriError("URI malformed") }.intrinsic = Direct.DECODE_COMPONENT
        // (an encoding is up to 9 times as long as the string encoded)
        g.method(realm, "encodeURI", 1) { f, _, args, _ -> URICoding.encode(Ops.toString(args.arg(0)), URICoding.URI, f.realm.agent) ?: throw JSException.uriError("URI malformed") }.intrinsic = Direct.ENCODE_URI
        g.method(realm, "encodeURIComponent", 1) { f, _, args, _ -> URICoding.encode(Ops.toString(args.arg(0)), URICoding.COMPONENT, f.realm.agent) ?: throw JSException.uriError("URI malformed") }.intrinsic = Direct.ENCODE_COMPONENT
        // (up to 6 times as long)
        g.method(realm, "escape", 1) { f, _, args, _ -> f.realm.agent.checkedString(URICoding.escape(Ops.toString(args.arg(0)))) }
        g.method(realm, "unescape", 1) { _, _, args, _ -> URICoding.unescape(Ops.toString(args.arg(0))) }
    }

    fun parseFloat(input: String): Double {
        // a short decimal, whatever follows it but an exponent ("3.25px")
        var k = 0
        while (k < input.length && k < 18) {
            val c = input[k]
            if (c !in '0'..'9' && c != '.' && (k > 0 || c != '-' && c != '+')) break
            k++
        }
        if (k in 1..17 && (k == input.length || input[k] != 'e' && input[k] != 'E')) {
            val d = NumberConv.decimal(input, k)
            if (d == d) return d
        }
        val s = trimStart(input)
        val n = s.length
        var i = 0
        var neg = false
        if (i < n && (s[i] == '+' || s[i] == '-')) { neg = s[i] == '-'; i++ }
        if (s.startsWith("Infinity", i)) return if (neg) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
        val numStart = i
        var intDigits = 0
        while (i < n && s[i] in '0'..'9') { i++; intDigits++ }
        var fracDigits = 0
        var end = i
        if (i < n && s[i] == '.') {
            var j = i + 1
            while (j < n && s[j] in '0'..'9') { j++; fracDigits++ }
            if (intDigits > 0 || fracDigits > 0) { i = j; end = j }
        }
        if (intDigits == 0 && fracDigits == 0) return Double.NaN
        if (i < n && (s[i] == 'e' || s[i] == 'E')) {
            var j = i + 1
            if (j < n && (s[j] == '+' || s[j] == '-')) j++
            var ed = 0
            while (j < n && s[j] in '0'..'9') { j++; ed++ }
            if (ed > 0) end = j
        }
        val v = Decimals.read(s, numStart, end)
        return if (neg) -v else v
    }

    private fun trimStart(s: String): String {
        var i = 0
        while (i < s.length && NumberConv.isJSWhitespace(s[i])) i++
        return s.substring(i)
    }

    fun parseInt(input: String, radixArg: Any?): Double {
        var s = trimStart(input)
        var sign = 1
        if (s.isNotEmpty() && (s[0] == '-' || s[0] == '+')) {
            if (s[0] == '-') sign = -1
            s = s.substring(1)
        }
        var r = Ops.toInt32(radixArg)
        var stripPrefix = true
        if (r != 0) {
            if (r !in 2..36) return Double.NaN
            if (r != 16) stripPrefix = false
        } else r = 10
        if (stripPrefix && s.length >= 2 && s[0] == '0' && (s[1] == 'x' || s[1] == 'X')) {
            s = s.substring(2)
            r = 16
        }
        var end = 0
        while (end < s.length && NumberConv.digitVal(s[end], r) >= 0) end++
        if (end == 0) return Double.NaN
        val v = if (r == 10 && end > 15) {
            Decimals.read(s, 0, end)
        } else NumberConv.radixToDouble(s, 0, end, r)
        return sign * v
    }
}

internal object URICoding {
    private const val ALNUM = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private const val HEX = "0123456789ABCDEF"

    private fun set(chars: String) = BooleanArray(128).also { for (c in chars) it[c.code] = true }
    /** What encodeURI and encodeURIComponent leave as it is, and the escapes decodeURI and decodeURIComponent do. */
    @JvmField val URI = set(ALNUM + ";/?:@&=+$,-_.!~*'()#")
    @JvmField val COMPONENT = set("$ALNUM-_.!~*'()")
    @JvmField val RESERVED = set(";/?:@&=+$,#")
    @JvmField val NONE = set("")

    /** Units of work charged per character coded, once per [CHUNK] of them: up to 12 characters are appended for it. */
    private const val CHAR_WORK = 16L
    private const val CHUNK = 4096

    /** [s] with all but the characters [kept] escaped; null where it has half a surrogate pair. Its length is held to [agent]'s limit. */
    fun encode(s: String, kept: BooleanArray, agent: Agent): String? {
        val n = s.length
        if (n >= CHUNK) agent.work(n.toLong())
        var k = 0
        while (k < n && s[k].code.let { it < 128 && kept[it] }) k++
        if (k == n) return s
        var mark = k + CHUNK
        var out = CharArray(minOf(n * 2L + 16, n + 4096L).toInt())
        s.toCharArray(out, 0, 0, k)
        var m = k
        while (k < n) {
            if (k >= mark) {
                agent.work(CHUNK * CHAR_WORK)
                mark = k + CHUNK
            }
            // (four bytes at most)
            if (m + 12 > out.size) {
                agent.checkStringLength(m.toLong())
                out = out.copyOf(minOf(out.size * 2L + 16, Int.MAX_VALUE - 16L).toInt())
            }
            val c = s[k++]
            val v = c.code
            when {
                v < 128 && kept[v] -> out[m++] = c
                v < 0x80 -> m = escape(out, m, v)
                v < 0x800 -> m = escape(out, escape(out, m, 0xC0 or (v shr 6)), 0x80 or (v and 0x3F))
                !c.isSurrogate() -> m = escape(out, escape(out, escape(out, m, 0xE0 or (v shr 12)), 0x80 or (v shr 6 and 0x3F)), 0x80 or (v and 0x3F))
                else -> {
                    if (c.isLowSurrogate() || k >= n || !s[k].isLowSurrogate()) return null
                    val p = Character.toCodePoint(c, s[k++])
                    m = escape(out, escape(out, m, 0xF0 or (p shr 18)), 0x80 or (p shr 12 and 0x3F))
                    m = escape(out, escape(out, m, 0x80 or (p shr 6 and 0x3F)), 0x80 or (p and 0x3F))
                }
            }
        }
        agent.checkStringLength(m.toLong())
        return String(out, 0, m)
    }

    private fun escape(out: CharArray, at: Int, byte: Int): Int {
        out[at] = '%'
        out[at + 1] = HEX[byte shr 4]
        out[at + 2] = HEX[byte and 15]
        return at + 3
    }

    /** ASCII hex digit value or -1 (Character.digit would also accept non-ASCII digits such as U+0661). */
    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /** [s] with its escapes undone, but for those of [reserved]; null where one is malformed. */
    fun decode(s: String, reserved: BooleanArray): String? {
        val n = s.length
        val agent = if (n >= CHUNK) Agent.current.get() else null
        agent?.work(n.toLong())
        var k = s.indexOf('%')
        if (k < 0) return s
        var mark = k + CHUNK
        // (never longer than it was)
        val out = CharArray(n)
        s.toCharArray(out, 0, 0, k)
        var m = k
        while (k < n) {
            if (k >= mark) {
                agent?.work(CHUNK * CHAR_WORK)
                mark = k + CHUNK
            }
            val c = s[k]
            if (c != '%') {
                out[m++] = c
                k++
                continue
            }
            val start = k
            if (k + 2 >= n) return null
            val h1 = hexVal(s[k + 1])
            val h2 = hexVal(s[k + 2])
            if (h1 < 0 || h2 < 0) return null
            val b = (h1 shl 4) or h2
            k += 3
            if (b and 0x80 == 0) {
                val ch = b.toChar()
                if (reserved[b]) for (j in start until k) out[m++] = s[j] else out[m++] = ch
                continue
            }
            val nBytes = when {
                b and 0xE0 == 0xC0 -> 2
                b and 0xF0 == 0xE0 -> 3
                b and 0xF8 == 0xF0 -> 4
                else -> return null
            }
            val octets = IntArray(nBytes)
            octets[0] = b
            for (j in 1 until nBytes) {
                if (k + 2 >= n || s[k] != '%') return null
                val a1 = hexVal(s[k + 1])
                val a2 = hexVal(s[k + 2])
                if (a1 < 0 || a2 < 0) return null
                val bb = (a1 shl 4) or a2
                if (bb and 0xC0 != 0x80) return null
                octets[j] = bb
                k += 3
            }
            val cp = when (nBytes) {
                2 -> ((octets[0] and 0x1F) shl 6) or (octets[1] and 0x3F)
                3 -> ((octets[0] and 0x0F) shl 12) or ((octets[1] and 0x3F) shl 6) or (octets[2] and 0x3F)
                else -> ((octets[0] and 0x07) shl 18) or ((octets[1] and 0x3F) shl 12) or ((octets[2] and 0x3F) shl 6) or (octets[3] and 0x3F)
            }
            val min = when (nBytes) { 2 -> 0x80; 3 -> 0x800; else -> 0x10000 }
            if (cp !in min..0x10FFFF || cp in 0xD800..0xDFFF) return null
            m += Character.toChars(cp, out, m)
        }
        return String(out, 0, m)
    }

    fun escape(s: String): String {
        val ok = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789@*_+-./"
        if (s.length >= 1024) Agent.current.get()?.work(s.length * CHAR_WORK)
        val sb = StringBuilder()
        for (c in s) {
            if (ok.indexOf(c) >= 0) sb.append(c)
            else if (c.code < 256) sb.append('%').append(HEX[c.code shr 4]).append(HEX[c.code and 15])
            else sb.append("%u").append(HEX[c.code shr 12]).append(HEX[(c.code shr 8) and 15]).append(HEX[(c.code shr 4) and 15]).append(HEX[c.code and 15])
        }
        return sb.toString()
    }

    fun unescape(s: String): String {
        if (s.length >= 1024) Agent.current.get()?.work(s.length * CHAR_WORK)
        val sb = StringBuilder()
        var k = 0
        val n = s.length
        while (k < n) {
            val c = s[k]
            if (c == '%') {
                if (k + 6 <= n && s[k + 1] == 'u') {
                    val v = s.substring(k + 2, k + 6)
                    if (v.all { hexVal(it) >= 0 }) {
                        sb.append(v.toInt(16).toChar())
                        k += 6
                        continue
                    }
                }
                if (k + 3 <= n) {
                    val v = s.substring(k + 1, k + 3)
                    if (v.all { hexVal(it) >= 0 }) {
                        sb.append(v.toInt(16).toChar())
                        k += 3
                        continue
                    }
                }
            }
            sb.append(c)
            k++
        }
        return sb.toString()
    }
}
