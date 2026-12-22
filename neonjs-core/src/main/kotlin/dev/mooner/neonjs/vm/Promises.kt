package dev.mooner.neonjs.vm

import dev.mooner.neonjs.runtime.*

/** Promise instance with `[[PromiseState]]` etc. */
class JSPromise(proto: JSObject?) : JSObject(proto) {
    @JvmField var state = PENDING
    @JvmField var result: Any? = Undefined
    /** The reactions of a pending promise (null: none yet). */
    @JvmField var fulfillReactions: ArrayList<PromiseReaction>? = null
    @JvmField var rejectReactions: ArrayList<PromiseReaction>? = null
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
        if (realm != null && resolveFn == null) resolveFn = NativeFunction(realm, "", 1, { f, _, args, _ -> settle(f.realm, args.arg(0), true) })
        return resolveFn
    }

    val reject: Any? get() {
        if (realm != null && rejectFn == null) rejectFn = NativeFunction(realm, "", 1, { f, _, args, _ -> settle(f.realm, args.arg(0), false) })
        return rejectFn
    }

    /** Calls the resolve function with [value]. */
    fun resolveWith(value: Any?): Any? = if (realm == null) Ops.call(resolveFn, Undefined, arrayOf(value)) else settleAsCall(realm, value, true)

    /** Calls the reject function with [value]. */
    fun rejectWith(value: Any?): Any? = if (realm == null) Ops.call(rejectFn, Undefined, arrayOf(value)) else settleAsCall(realm, value, false)

    /** What a call of the resolving function does (NativeFunction.call): it counts against the limits, in its realm. */
    private fun settleAsCall(realm: Realm, value: Any?, ok: Boolean): Any? {
        val ag = realm.agent
        ag.tick()
        val prev = ag.currentRealm
        if (prev === realm) return settle(realm, value, ok)
        ag.currentRealm = realm
        try {
            return settle(realm, value, ok)
        } finally {
            ag.currentRealm = prev
        }
    }

    private fun settle(realm: Realm, value: Any?, ok: Boolean): Any? {
        if (!alreadyResolved) {
            alreadyResolved = true
            if (ok) Promises.resolvePromise(realm, promise as JSPromise, value) else Promises.rejectPromise(realm, promise as JSPromise, value)
        }
        return Undefined
    }
}

/** Reaction; [handler] is a JS callable, Undefined, or a Kotlin callback ([hostHandler]). */
class PromiseReaction(
    @JvmField val capability: PromiseCapability?,
    @JvmField val isFulfill: Boolean,
    @JvmField val handler: Any?,
    @JvmField val hostHandler: ((Any?) -> Any?)? = null,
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

    /** CreateResolvingFunctions */
    @JvmStatic
    fun createResolvingFunctions(realm: Realm, promise: JSPromise): Pair<NativeFunction, NativeFunction> {
        val c = PromiseCapability(realm, promise)
        return (c.resolve as NativeFunction) to (c.reject as NativeFunction)
    }

    /** The `[[Resolve]]` steps of promise resolve functions. */
    @JvmStatic
    fun resolvePromise(realm: Realm, promise: JSPromise, resolution: Any?) {
        if (resolution === promise) {
            rejectPromise(realm, promise, realm.newError(ErrorKind.TYPE, "Chaining cycle detected for promise"))
            return
        }
        if (resolution !is JSObject) {
            fulfillPromise(realm, promise, resolution)
            return
        }
        val then: Any?
        try {
            then = resolution.get("then", resolution)
        } catch (e: JSException) {
            rejectPromise(realm, promise, e.value)
            return
        }
        if (!Ops.isCallable(then)) {
            fulfillPromise(realm, promise, resolution)
            return
        }
        // NewPromiseResolveThenableJob
        realm.agent.enqueueJob {
            val (res, rej) = createResolvingFunctions(realm, promise)
            try {
                (then as JSObject).call(resolution, arrayOf(res, rej))
            } catch (e: JSException) {
                rej.call(Undefined, arrayOf(e.value))
            } catch (_: StackOverflowError) {
                rej.call(Undefined, arrayOf(realm.newError(ErrorKind.RANGE, "Maximum call stack size exceeded")))
            }
        }
    }

    @JvmStatic
    fun fulfillPromise(realm: Realm, p: JSPromise, value: Any?) {
        if (p.state != JSPromise.PENDING) return
        val reactions = p.fulfillReactions
        p.result = value
        p.fulfillReactions = null
        p.rejectReactions = null
        p.state = JSPromise.FULFILLED
        if (reactions != null) for (r in reactions) enqueueReaction(realm, r, value)
    }

    @JvmStatic
    fun rejectPromise(realm: Realm, p: JSPromise, reason: Any?) {
        if (p.state != JSPromise.PENDING) return
        val reactions = p.rejectReactions
        p.result = reason
        p.fulfillReactions = null
        p.rejectReactions = null
        p.state = JSPromise.REJECTED
        if (!p.isHandled) realm.agent.trackRejection(p, false)
        if (reactions != null) for (r in reactions) enqueueReaction(realm, r, reason)
    }

    private fun enqueueReaction(realm: Realm, r: PromiseReaction, argument: Any?) {
        realm.agent.enqueueJob { runReaction(realm, r, argument) }
    }

    /** NewPromiseReactionJob body. */
    private fun runReaction(realm: Realm, r: PromiseReaction, argument: Any?) {
        val cap = r.capability
        var ok = true
        var value: Any?
        val hh = r.hostHandler
        try {
            value = if (hh != null) hh(argument)
            else if (r.handler === Undefined || r.handler == null) {
                if (!r.isFulfill) ok = false
                argument
            } else (r.handler as JSObject).call(Undefined, arrayOf(argument))
        } catch (e: JSException) {
            ok = false
            value = e.value
        } catch (_: StackOverflowError) {
            ok = false
            value = realm.newError(ErrorKind.RANGE, "Maximum call stack size exceeded")
        }
        // without a capability there is nothing to settle (a failing host handler's error is dropped)
        if (cap == null) return
        if (ok) cap.resolveWith(value)
        else cap.rejectWith(value)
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
        if (x is JSPromise) {
            val ctor = x.get("constructor", x)
            if (ctor === c) return x
        }
        val cap = newPromiseCapability(realm, c)
        cap.resolveWith(x)
        return cap.promise
    }

    /** PerformPromiseThen with JS handlers. */
    @JvmStatic
    fun performThen(realm: Realm, p: JSPromise, onFulfilled: Any?, onRejected: Any?, cap: PromiseCapability?): Any? {
        val f = if (Ops.isCallable(onFulfilled)) onFulfilled else Undefined
        val r = if (Ops.isCallable(onRejected)) onRejected else Undefined
        addReactions(realm, p, PromiseReaction(cap, true, f), PromiseReaction(cap, false, r))
        return cap?.promise ?: Undefined
    }

    /** PerformPromiseThen with host callbacks (await, internal plumbing). */
    @JvmStatic
    fun thenHost(realm: Realm, p: JSPromise, onFulfilled: (Any?) -> Any?, onRejected: (Any?) -> Any?) {
        addReactions(realm, p, PromiseReaction(null, true, null, onFulfilled), PromiseReaction(null, false, null, onRejected))
    }

    private fun addReactions(realm: Realm, p: JSPromise, fr: PromiseReaction, rr: PromiseReaction) {
        when (p.state) {
            JSPromise.PENDING -> {
                (p.fulfillReactions ?: ArrayList<PromiseReaction>(1).also { p.fulfillReactions = it }).add(fr)
                (p.rejectReactions ?: ArrayList<PromiseReaction>(1).also { p.rejectReactions = it }).add(rr)
            }
            JSPromise.FULFILLED -> enqueueReaction(realm, fr, p.result)
            else -> {
                if (!p.isHandled) realm.agent.trackRejection(p, true)
                enqueueReaction(realm, rr, p.result)
            }
        }
        p.isHandled = true
    }
}
