package dev.mooner.neonjs.vm

import dev.mooner.neonjs.runtime.*

/** Promise instance with `[[PromiseState]]` etc. */
class JSPromise(proto: JSObject?) : JSObject(proto) {
    @JvmField var state = PENDING
    @JvmField var result: Any? = Undefined
    /** What waits for a pending promise, in order: null, one [PromiseReaction] (most have one), or an ArrayList of them. */
    @JvmField var reactions: Any? = null
    @JvmField var isHandled = false

    override val className: String get() = "Promise"

    companion object {
        const val PENDING = 0
        const val FULFILLED = 1
        const val REJECTED = 2
    }
}

/**
 * PromiseCapability Record. One of the realm's own Promise constructor starts without its resolving functions: nearly
 * all are settled by the engine alone ([resolveWith], [rejectWith]), and nobody sees functions that are not made. They
 * are made, once, where they are read ([resolve], [reject]), and share the capability's alreadyResolved.
 */
class PromiseCapability private constructor(
    @JvmField val promise: JSObject,
    private var resolveFn: Any?,
    private var rejectFn: Any?,
    /** The realm of the resolving functions not made yet; null where they were given. */
    private val realm: Realm?,
) {
    constructor(promise: JSObject, resolve: Any?, reject: Any?) : this(promise, resolve, reject, null)
    constructor(realm: Realm, promise: JSPromise) : this(promise, null, null, realm)

    private var alreadyResolved = false

    val resolve: Any? get() {
        if (realm != null && resolveFn == null) resolveFn = resolvingFunction(realm, RESOLVE)
        return resolveFn
    }

    val reject: Any? get() {
        if (realm != null && rejectFn == null) rejectFn = resolvingFunction(realm, REJECT)
        return rejectFn
    }

    /** Calls the resolve function with [value]. */
    fun resolveWith(value: Any?): Any? = if (realm == null) Ops.call(resolveFn, Undefined, arrayOf(value)) else settleAsCall(realm, value, true)

    /** Calls the reject function with [value]. */
    fun rejectWith(value: Any?): Any? = if (realm == null) Ops.call(rejectFn, Undefined, arrayOf(value)) else settleAsCall(realm, value, false)

    /** What a call of the resolving function does (NativeFunction.call): it counts against the limits, in its realm. */
    private fun settleAsCall(realm: Realm, value: Any?, ok: Boolean): Any? {
        if (alreadyResolved) realm.agent.tick() else {
            alreadyResolved = true
            Promises.settle(realm, promise as JSPromise, ok, value)
        }
        return Undefined
    }

    private fun resolvingFunction(realm: Realm, impl: NativeImpl) = NativeFunction(realm, "", 1, impl).also { it.slot0 = this }

    private companion object {
        val RESOLVE = NativeImpl { f, _, args, _ ->
            unresolved(f)?.let { Promises.resolvePromise(f.realm, it, args.arg(0)) }
            Undefined
        }
        val REJECT = NativeImpl { f, _, args, _ ->
            unresolved(f)?.let { Promises.rejectPromise(f.realm, it, args.arg(0)) }
            Undefined
        }

        /** The promise that [f], a resolving function, resolves: null after the first time. */
        private fun unresolved(f: NativeFunction): JSPromise? {
            val c = f.slot0 as PromiseCapability
            if (c.alreadyResolved) return null
            c.alreadyResolved = true
            return c.promise as JSPromise
        }
    }
}

/**
 * What waits for a promise, however it settles, and then the job of that: a promise settles once and a reaction waits
 * for one at a time, so that the reaction itself is queued, with what the promise settled with.
 */
abstract class PromiseReaction : Runnable {
    private var realm: Realm? = null
    private var argument: Any? = null
    private var fulfilled = false

    /** Queues the job, for a promise that is or was [fulfilled] (or rejected) with [argument]; [realm] is that of who found it so. */
    internal fun enqueue(realm: Realm, fulfilled: Boolean, argument: Any?) {
        this.realm = realm
        this.fulfilled = fulfilled
        this.argument = argument
        realm.agent.enqueueJob(this)
    }

    override fun run() {
        val r = realm!!
        val a = argument
        realm = null
        argument = null
        react(r, fulfilled, a)
    }

    protected abstract fun react(realm: Realm, fulfilled: Boolean, value: Any?)
}

/**
 * Promise.prototype.then's: its handlers are functions, or Undefined for what goes on as it is. What comes of them settles
 * [derived], a promise of [home] that nothing else settles, or [capability], or nothing.
 */
private class ThenReaction(
    private val onFulfilled: Any?, private val onRejected: Any?,
    private val home: Realm?, private val derived: JSPromise?, private val capability: PromiseCapability?,
) : PromiseReaction() {
    override fun react(realm: Realm, fulfilled: Boolean, value: Any?) {
        val handler = if (fulfilled) onFulfilled else onRejected
        var ok = fulfilled
        var v = value
        if (handler !== Undefined) {
            ok = true
            try {
                v = (handler as JSObject).call(Undefined, arrayOf(value))
            } catch (e: JSException) {
                ok = false
                v = e.value
            } catch (e: HostException) {
                // (as a catch clause sees it: an error of the script's, not an exception out of the job)
                ok = false
                v = realm.agent.hostExceptionToJS(e, realm)
            } catch (_: StackOverflowError) {
                throw Rt.stackOverflow()
            }
        }
        if (derived != null) Promises.settle(home!!, derived, ok, v)
        else if (capability != null) if (ok) capability.resolveWith(v) else capability.rejectWith(v)
    }
}

/** A reaction of the engine's own, which settles nothing: an error of the program or the host that it lets out is dropped. */
abstract class HostReaction : PromiseReaction() {
    final override fun react(realm: Realm, fulfilled: Boolean, value: Any?) {
        try {
            settled(fulfilled, value)
        } catch (_: JSException) {
        } catch (_: HostException) {
        } catch (_: StackOverflowError) {
            throw Rt.stackOverflow()
        }
    }

    protected abstract fun settled(fulfilled: Boolean, value: Any?)
}

/** A [frame] suspended at its AWAITs, one after the other: this waits for each in turn. */
abstract class AwaitReaction(@JvmField val frame: Frame) : HostReaction() {
    /** Has [frame], which suspended at an AWAIT, go on once that settles: a promise, or a value there is one of already ([Promises.awaited]). */
    fun await(realm: Realm) {
        val v = frame.suspendValue
        frame.suspendValue = null
        if (v is JSPromise) Promises.add(realm, v, this) else enqueue(realm, true, v)
    }

    final override fun settled(fulfilled: Boolean, value: Any?) {
        Generators.prepareAwaitResume(frame, value, !fulfilled)
        goOn()
    }

    protected abstract fun goOn()
}

/**
 * Where %Promise% of a realm and its prototype have what [Promises.plain] reads, as they last were when seen intact: a
 * shape is a structural fact, the slots' values are compared each time.
 */
internal class PromiseSlots(
    @JvmField val prototype: Shape, @JvmField val constructorAt: Int, @JvmField val thenAt: Int,
    @JvmField val constructor: Shape, @JvmField val speciesAt: Int,
)

object Promises {

    /** Creates a new pending promise with the intrinsic prototype. */
    @JvmStatic
    fun newPromise(realm: Realm): JSPromise = JSPromise(realm.promisePrototype)

    @JvmStatic
    fun rejected(realm: Realm, reason: Any?): JSPromise {
        val p = newPromise(realm)
        rejectPromise(realm, p, reason)
        return p
    }

    @JvmStatic
    fun resolved(realm: Realm, value: Any?): JSPromise {
        val p = newPromise(realm)
        resolvePromise(realm, p, value)
        return p
    }

    /**
     * Whether [p] is one of [realm]'s own promises whose `then` and `constructor`, and the constructor's @@species, are the
     * original ones: reading them runs nothing of the program's, and what `then` makes of it is such a promise again.
     */
    @JvmStatic
    fun plain(realm: Realm, p: JSPromise): Boolean =
        p.proto === realm.promisePrototype && (p.shape == null || p.find("then") < 0 && p.find("constructor") < 0) && intact(realm)

    private fun intact(realm: Realm): Boolean {
        val pp = realm.promisePrototype
        val pc = realm.promiseConstructor
        var k = realm.promiseSlots
        if (k == null || pp.shape !== k.prototype || pc.shape !== k.constructor) {
            // (an uncacheable shape stays the same object as properties change: never trusted)
            if (pp.shape?.cacheable != true || pc.shape?.cacheable != true) return false
            val c = pp.find("constructor")
            val t = pp.find("then")
            val s = pc.find(JSSymbol.species)
            if (c < 0 || t < 0 || s < 0 || (pp.flags[c] or pp.flags[t]) and Attr.ACCESSOR != 0 || pc.flags[s] and Attr.ACCESSOR == 0) return false
            k = PromiseSlots(pp.shape!!, c, t, pc.shape!!, s)
            realm.promiseSlots = k
        }
        return pp.at(k.constructorAt) === pc && pp.at(k.thenAt) === realm.promiseThen &&
            (pc.at(k.speciesAt) as Accessor).getter === realm.promiseSpeciesGetter
    }

    /** What a call of a resolving function of [p], a promise of [realm], does: it counts against the limits, in its realm. */
    @JvmStatic
    fun settle(realm: Realm, p: JSPromise, ok: Boolean, value: Any?) {
        val ag = realm.agent
        ag.tick()
        val prev = ag.currentRealm
        if (prev === realm) {
            if (ok) resolvePromise(realm, p, value) else rejectPromise(realm, p, value)
            return
        }
        ag.currentRealm = realm
        try {
            if (ok) resolvePromise(realm, p, value) else rejectPromise(realm, p, value)
        } finally {
            ag.currentRealm = prev
        }
    }

    /** The `[[Resolve]]` steps of promise resolve functions. */
    @JvmStatic
    fun resolvePromise(realm: Realm, promise: JSPromise, resolution: Any?) {
        if (resolution !is JSObject) {
            fulfillPromise(realm, promise, resolution)
            return
        }
        if (resolution === promise) {
            rejectPromise(realm, promise, realm.newError(ErrorKind.TYPE, "Chaining cycle detected for promise"))
            return
        }
        if (resolution is JSPromise && plain(realm, resolution)) {
            realm.agent.enqueueJob(Adoption(realm, promise, resolution))
            return
        }
        val then: Any?
        try {
            then = PropCache.get(resolution, realm.then)
        } catch (e: JSException) {
            rejectPromise(realm, promise, e.value)
            return
        } catch (e: HostException) {
            // (as in ThenReaction; thrown out of the job, it would leave the promise pending for good)
            rejectPromise(realm, promise, realm.agent.hostExceptionToJS(e, realm))
            return
        }
        if (!Ops.isCallable(then)) {
            fulfillPromise(realm, promise, resolution)
            return
        }
        realm.agent.enqueueJob { callThen(realm, promise, resolution, then as JSObject) }
    }

    /** NewPromiseResolveThenableJob's steps */
    private fun callThen(realm: Realm, promise: JSPromise, thenable: JSObject, then: JSObject) {
        val c = PromiseCapability(realm, promise)
        try {
            then.call(thenable, arrayOf(c.resolve, c.reject))
        } catch (e: JSException) {
            c.rejectWith(e.value)
        } catch (e: HostException) {
            // (as in ThenReaction)
            c.rejectWith(realm.agent.hostExceptionToJS(e, realm))
        } catch (_: StackOverflowError) {
            throw Rt.stackOverflow()
        }
    }

    /**
     * [promise] resolved with [inner], one [plain] when it was: first the job that calls `then` of it, then what waits for
     * it. The resolving functions `then` would be given, and the promise it would make, nobody sees.
     */
    private class Adoption(private val realm: Realm, private val promise: JSPromise, private var inner: JSPromise?) : PromiseReaction() {
        override fun run() {
            val p = inner ?: return super.run()
            inner = null
            // (what `then` reads of it, it reads now)
            if (plain(realm, p)) add(realm, p, this) else callThen(realm, promise, p, realm.promiseThen)
        }

        override fun react(realm: Realm, fulfilled: Boolean, value: Any?) = settle(this.realm, promise, fulfilled, value)
    }

    @JvmStatic
    fun fulfillPromise(realm: Realm, p: JSPromise, value: Any?) {
        if (p.state != JSPromise.PENDING) return
        val waiting = p.reactions
        p.result = value
        p.reactions = null
        p.state = JSPromise.FULFILLED
        if (waiting != null) start(realm, waiting, true, value)
    }

    @JvmStatic
    fun rejectPromise(realm: Realm, p: JSPromise, reason: Any?) {
        if (p.state != JSPromise.PENDING) return
        val waiting = p.reactions
        p.result = reason
        p.reactions = null
        p.state = JSPromise.REJECTED
        if (!p.isHandled) realm.agent.trackRejection(p, false)
        if (waiting != null) start(realm, waiting, false, reason)
    }

    private fun start(realm: Realm, waiting: Any, fulfilled: Boolean, value: Any?) {
        if (waiting is PromiseReaction) waiting.enqueue(realm, fulfilled, value)
        else for (r in waiting as ArrayList<*>) (r as PromiseReaction).enqueue(realm, fulfilled, value)
    }

    /** NewPromiseCapability(C) */
    @JvmStatic
    fun newPromiseCapability(realm: Realm, c: Any?): PromiseCapability {
        if (c === realm.promiseConstructor) {
            return PromiseCapability(realm, newPromise(realm))
        }
        if (!Ops.isConstructor(c)) throw JSException.typeError("Promise resolve or reject function is not callable")
        val slots = arrayOfNulls<Any?>(2)
        slots[0] = Undefined
        slots[1] = Undefined
        val executor = NativeFunction(realm, "", 2, { _, _, args, _ ->
            if (slots[0] !== Undefined) throw JSException.typeError("Promise executor has already been invoked with non-undefined arguments")
            if (slots[1] !== Undefined) throw JSException.typeError("Promise executor has already been invoked with non-undefined arguments")
            slots[0] = args.arg(0)
            slots[1] = args.arg(1)
            Undefined
        })
        val promise = (c as JSObject).construct(arrayOf(executor), c)
        if (!Ops.isCallable(slots[0])) throw JSException.typeError("Promise resolve function is not callable")
        if (!Ops.isCallable(slots[1])) throw JSException.typeError("Promise reject function is not callable")
        return PromiseCapability(promise as JSObject, slots[0], slots[1])
    }

    /** PromiseResolve(C, x) */
    @JvmStatic
    fun promiseResolve(realm: Realm, c: JSObject, x: Any?): JSObject {
        val native = c === realm.promiseConstructor
        if (x is JSPromise) {
            if (native && plain(realm, x) || x.get("constructor", x) === c) return x
        }
        if (native) return newPromise(realm).also { settle(realm, it, true, x) }
        val cap = newPromiseCapability(realm, c)
        cap.resolveWith(x)
        return cap.promise
    }

    /**
     * What an AWAIT of [v] waits for: PromiseResolve's promise, or [v] itself where that would be one made for it, fulfilled
     * with it, which nothing sees.
     */
    @JvmStatic
    fun awaited(realm: Realm, v: Any?): Any? {
        if (v !is JSObject) return v
        if (v is JSPromise) return promiseResolve(realm, realm.promiseConstructor, v)
        val then = try {
            PropCache.get(v, realm.then)
        } catch (e: JSException) {
            return rejected(realm, e.value)
        } catch (e: HostException) {
            return rejected(realm, realm.agent.hostExceptionToJS(e, realm))
        }
        if (!Ops.isCallable(then)) return v
        val p = newPromise(realm)
        realm.agent.enqueueJob { callThen(realm, p, v, then as JSObject) }
        return p
    }

    /** `then` of a [plain] promise [p]: the promise it gives. */
    @JvmStatic
    fun then(realm: Realm, p: JSPromise, onFulfilled: Any?, onRejected: Any?): JSPromise {
        val derived = newPromise(realm)
        add(realm, p, ThenReaction(handler(onFulfilled), handler(onRejected), realm, derived, null))
        return derived
    }

    private fun handler(f: Any?): Any? = if (Ops.isCallable(f)) f else Undefined

    /** PerformPromiseThen with JS handlers. */
    @JvmStatic
    fun performThen(realm: Realm, p: JSPromise, onFulfilled: Any?, onRejected: Any?, cap: PromiseCapability?): Any? {
        add(realm, p, ThenReaction(handler(onFulfilled), handler(onRejected), null, null, cap))
        return cap?.promise ?: Undefined
    }

    /** PerformPromiseThen with host callbacks (internal plumbing). */
    @JvmStatic
    fun thenHost(realm: Realm, p: JSPromise, onFulfilled: (Any?) -> Any?, onRejected: (Any?) -> Any?) =
        add(realm, p, object : HostReaction() {
            override fun settled(fulfilled: Boolean, value: Any?) {
                if (fulfilled) onFulfilled(value) else onRejected(value)
            }
        })

    /** Has [r] wait for [p]: queued at once where that is settled. */
    @JvmStatic
    fun add(realm: Realm, p: JSPromise, r: PromiseReaction) {
        when (p.state) {
            JSPromise.PENDING -> when (val w = p.reactions) {
                null -> p.reactions = r
                is PromiseReaction -> p.reactions = ArrayList<Any?>(4).also { it.add(w); it.add(r) }
                else -> @Suppress("UNCHECKED_CAST") (w as ArrayList<Any?>).add(r)
            }
            JSPromise.FULFILLED -> r.enqueue(realm, true, p.result)
            else -> {
                if (!p.isHandled) realm.agent.trackRejection(p, true)
                r.enqueue(realm, false, p.result)
            }
        }
        p.isHandled = true
    }
}
