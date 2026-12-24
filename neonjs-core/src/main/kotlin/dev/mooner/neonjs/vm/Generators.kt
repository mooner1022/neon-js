package dev.mooner.neonjs.vm

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.runtime.*

/** Generator instance. */
class JSGenerator(proto: JSObject?, @JvmField var frame: Frame?) : JSObject(proto) {
    @JvmField var state = SUSPENDED_START

    companion object {
        const val SUSPENDED_START = 0
        const val SUSPENDED_YIELD = 1
        const val EXECUTING = 2
        const val COMPLETED = 3

        /** [step]'s answer for a result passed through as it came (in [result]). */
        @JvmField val RAW = Any()

        /** What a yield* is resumed with where the generator it goes through is running (Iteration.yieldStarStep). */
        @JvmField val RUNNING = Any()
    }

    /**
     * What a yield* is resumed with where [advance] ran the generator it goes through alone, and that returned [value],
     * threw [thrown] or, [passed], gave a result of another iterator ([RAW]), which every yield* on the way looks at.
     */
    class Outcome(@JvmField val value: Any?, @JvmField val thrown: Throwable?, @JvmField val passed: Boolean)

    /** With [step]'s answer [RAW] the result passed through (YIELD_RAW), with NotFound the value returned, until read. */
    @JvmField var result: Any? = null

    /**
     * Set while this is suspended in a yield* of a generator by its intrinsic next: that yield*'s record. Whatever asks
     * this for its next value asks that generator (and so on), whose frame alone runs then ([advance]).
     */
    private var inner: IteratorRecord? = null

    /** The generator whose [inner] this is, while [advance] runs this for it. */
    private var outer: JSGenerator? = null

    /**
     * `next(value)` for for-of (Iteration.stepValue) and yield* (Iteration.yieldStarStep), where the generator's next is
     * its realm's intrinsic one: the value yielded, or NotFound where the generator is done (in [result] what it returned),
     * without the iterator result object next would make: that object would be fresh, so reading it is unobservable. A
     * result yield* passes through as it came (YIELD_RAW: that of an iterator that is no generator) comes back as [RAW],
     * the result in [result], to be read as any iterator's.
     */
    fun step(value: Any?): Any? = when (state) {
        EXECUTING -> throw JSException.typeError("Generator is already running")
        COMPLETED -> {
            result = Undefined
            NotFound
        }
        else -> advance(value)
    }

    /**
     * [step] of a suspended generator. Where it is in a yield* of another ([inner]), that one is run in its place, and the
     * innermost of a chain of them, whose value goes to the caller past the others: a walk of a tree by `yield*` takes a
     * step's time at any depth. All of them are executing meanwhile, and their frames are below the one that runs, for
     * the stack of an error. Where it ends, or throws, the yield* it was run for goes on with that.
     */
    private fun advance(value: Any?): Any? {
        val agent = frame!!.realm.agent
        val top = agent.topFrame
        var g = this
        var received = value
        try {
            while (true) {
                while (true) {
                    val d = (g.inner ?: break).iterator as JSGenerator
                    if (d.state == EXECUTING || d.state == COMPLETED) {
                        received = if (d.state == EXECUTING) RUNNING else Outcome(Undefined, null, false)
                        g.inner = null
                        break
                    }
                    g.state = EXECUTING
                    val f = g.frame!!
                    f.parent = agent.topFrame
                    agent.topFrame = f
                    d.outer = g
                    g = d
                }
                val f = g.frame!!
                if (g.state != SUSPENDED_START) {
                    f.slots[f.sp++] = received
                    f.resumeMode = Frame.MODE_NEXT
                }
                g.state = EXECUTING
                var r: Any? = null
                var thrown: Throwable? = null
                try {
                    r = Interpreter.execute(f)
                } catch (t: Throwable) {
                    thrown = t
                }
                var passed = false
                if (r === Interpreter.SUSPENDED) {
                    var v = f.suspendValue
                    f.suspendValue = null
                    if (f.suspendKind == Frame.SUSPEND_YIELD_RAW) {
                        if (v is IteratorRecord) {
                            g.inner = v
                            val d = v.iterator as JSGenerator
                            v = d.result
                            d.result = null
                        } else passed = true
                    }
                    if (!passed) {
                        g.suspended(this)
                        return v
                    }
                    g.state = SUSPENDED_YIELD
                    r = v
                } else {
                    g.state = COMPLETED
                    g.frame = null
                }
                if (g === this) {
                    if (thrown != null) throw thrown
                    result = r
                    return if (passed) RAW else NotFound
                }
                val o = g.outer!!
                g.outer = null
                o.inner = null
                agent.topFrame = o.frame!!.parent
                received = Outcome(r, thrown, passed)
                g = o
            }
        } finally {
            agent.topFrame = top
        }
    }

    /** This and those it was run for, up to [last], wait for the next step. */
    private fun suspended(last: JSGenerator) {
        var g = this
        while (true) {
            g.state = SUSPENDED_YIELD
            if (g === last) return
            val o = g.outer!!
            g.outer = null
            g = o
        }
    }

    fun resume(realm: Realm, value: Any?, mode: Int): Any? {
        if (mode == Frame.MODE_NEXT) {
            val v = step(value)
            if (v !== RAW && v !== NotFound) return Iteration.createIterResult(if (inner != null) frame!!.realm else realm, v, false)
            val r = result
            result = null
            return if (v === RAW) r else Iteration.createIterResult(realm, r, true)
        }
        when (state) {
            EXECUTING -> throw JSException.typeError("Generator is already running")
            COMPLETED -> {
                if (mode == Frame.MODE_THROW) throw JSException(value)
                return Iteration.createIterResult(realm, value, true)
            }
            SUSPENDED_START -> {
                state = COMPLETED
                frame = null
                if (mode == Frame.MODE_THROW) throw JSException(value)
                return Iteration.createIterResult(realm, value, true)
            }
        }
        val f = frame!!
        f.slots[f.sp++] = value
        f.resumeMode = mode
        // (a yield* passes it on itself, by the methods the generator has for it)
        inner = null
        state = EXECUTING
        val r: Any?
        try {
            r = Interpreter.execute(f)
        } catch (t: Throwable) {
            state = COMPLETED
            frame = null
            throw t
        }
        if (r === Interpreter.SUSPENDED) {
            state = SUSPENDED_YIELD
            val v = f.suspendValue
            f.suspendValue = null
            if (f.suspendKind != Frame.SUSPEND_YIELD_RAW) return Iteration.createIterResult(realm, v, false)
            if (v !is IteratorRecord) return v
            inner = v
            val d = v.iterator as JSGenerator
            val yielded = d.result
            d.result = null
            return Iteration.createIterResult(f.realm, yielded, false)
        }
        state = COMPLETED
        frame = null
        return Iteration.createIterResult(realm, r, true)
    }
}

class AsyncGenRequest(@JvmField val mode: Int, @JvmField val value: Any?, @JvmField val capability: PromiseCapability)

/** Async generator instance. */
class JSAsyncGenerator(proto: JSObject?, @JvmField var frame: Frame?) : JSObject(proto) {
    @JvmField var state = SUSPENDED_START
    @JvmField val queue = ArrayDeque<AsyncGenRequest>()
    /** What waits for the AWAITs of [frame]; made at the first. */
    internal var run: Run? = null

    /** [realm] is that of the step that awaits: whose `next` started it. */
    internal class Run(private val gen: JSAsyncGenerator, frame: Frame) : AwaitReaction(frame) {
        lateinit var realm: Realm
        override fun goOn() = Generators.asyncGenStep(realm, gen, frame)
    }

    companion object {
        const val SUSPENDED_START = 0
        const val SUSPENDED_YIELD = 1
        const val EXECUTING = 2
        const val AWAITING_RETURN = 3
        const val COMPLETED = 4
    }
}

object Generators {

    /** A call of [fn], a generator or an async function. */
    @JvmStatic
    fun call(fn: JSClosure, thisValue: Any?, args: Array<Any?>): Any? {
        val code = fn.code
        val realm = fn.realm
        val agent = realm.agent
        if (code.flags and CodeBlock.ASYNC != 0 && agent.asyncPoolSize > 0) {
            val f = agent.asyncPool[--agent.asyncPoolSize]!!
            f.restart(fn, code, realm, thisValue, args, fn.env)
            return start(f)
        }
        return start(Frame(fn, code, realm, thisValue, args, Undefined, fn.env, null))
    }

    private fun start(frame: Frame): Any? {
        val code = frame.code
        val realm = frame.realm
        // the JIT's policy as for any call: its code, compiled when due, is what the frame starts and resumes in
        // (Interpreter.execute)
        if (code.compiled == null) dev.mooner.neonjs.jit.Jit.prepare(code, realm.agent)
        if (code.isAsync && !code.isGenerator) return asyncFunctionStart(frame)
        // run parameter initialization up to GENERATOR_INIT
        val r = Interpreter.execute(frame)
        if (r !== Interpreter.SUSPENDED) throw IllegalStateException("generator prologue did not suspend")
        val fn = frame.fn!!
        if (code.isAsync) {
            val proto = protoOf(fn, realm.asyncGeneratorPrototype)
            val g = JSAsyncGenerator(proto, frame)
            frame.generator = g
            return g
        }
        val proto = protoOf(fn, realm.generatorPrototype)
        val g = JSGenerator(proto, frame)
        frame.generator = g
        return g
    }

    private fun protoOf(fn: JSObject, default: JSObject): JSObject {
        val p = fn.get("prototype", fn)
        if (p is JSObject) return p
        return if (fn is JSFunction) {
            if (default === fn.realm.generatorPrototype || default === fn.realm.asyncGeneratorPrototype) default else default
        } else default
    }

    // ------------------------------------------------------------------ async functions

    private fun asyncFunctionStart(frame: Frame): Any? {
        val realm = frame.realm
        val p = Promises.newPromise(realm)
        asyncStep(frame, realm, p, null)
        return p
    }

    private class AsyncFunctionRun(frame: Frame, private val promise: JSPromise) : AwaitReaction(frame) {
        override fun goOn() = asyncStep(frame, frame.realm, promise, this)
    }

    /**
     * An async function returned: its [frame] is for the next call of one (as calls of compiled code reuse theirs,
     * Interpreter.invokeClosure, and under the same conditions). What waited for its AWAITs, and is done, alone held it.
     */
    private fun returned(frame: Frame, agent: Agent) {
        if (!FRAME_POOLING || agent.debuggerHook != null || agent.asyncPoolSize == ASYNC_POOL || frame.slots.size > POOLED_SLOTS) return
        val next = frame.next
        frame.finish()
        agent.asyncPool[agent.asyncPoolSize++] = frame
        if (next != null) dev.mooner.neonjs.jit.JitRt.poolDirect(agent, next)
    }

    /** The most slots a frame kept for another call has. */
    private const val POOLED_SLOTS = 64

    /** Runs the body in [frame] to its next AWAIT ([run] waits for it, made at the first) or its end, which settles [p]. */
    private fun asyncStep(frame: Frame, realm: Realm, p: JSPromise, run: AsyncFunctionRun?) {
        val r: Any?
        try {
            r = Interpreter.execute(frame)
        } catch (e: JSException) {
            Promises.rejectPromise(realm, p, e.value)
            return
        } catch (t: TerminationException) {
            throw t
        } catch (t: Throwable) {
            Promises.rejectPromise(realm, p, Rt.catchValue(t, realm, null, 0))
            return
        }
        if (r === Interpreter.SUSPENDED) {
            (run ?: AsyncFunctionRun(frame, p)).await(realm)
            return
        }
        returned(frame, realm.agent)
        Promises.resolvePromise(realm, p, r)
    }

    private class AsyncBodyRun(frame: Frame, private val realm: Realm, private val cap: PromiseCapability) : AwaitReaction(frame) {
        override fun goOn() = runAsyncBody(frame, realm, cap, this)
    }

    /** Runs an async module body, settling [cap] when it completes. */
    @JvmStatic
    fun runAsyncBody(frame: Frame, realm: Realm, cap: PromiseCapability) = runAsyncBody(frame, realm, cap, null)

    private fun runAsyncBody(frame: Frame, realm: Realm, cap: PromiseCapability, run: AsyncBodyRun?) {
        val r: Any?
        try {
            r = Interpreter.execute(frame)
        } catch (e: JSException) {
            cap.rejectWith(e.value)
            return
        } catch (t: TerminationException) {
            throw t
        } catch (t: Throwable) {
            cap.rejectWith(Rt.catchValue(t, realm, null, 0))
            return
        }
        if (r === Interpreter.SUSPENDED) {
            (run ?: AsyncBodyRun(frame, realm, cap)).await(realm)
            return
        }
        cap.resolveWith(Undefined)
    }

    /** Pushes the await result onto the frame according to the await variant at [Frame.awaitPc]. */
    @JvmStatic
    fun prepareAwaitResume(f: Frame, v: Any?, isThrow: Boolean) {
        val code = f.code.code
        when (code[f.awaitPc]) {
            Op.AWAIT_IGNORE -> {
                f.slots[f.sp++] = if (isThrow) Undefined else v
                f.resumeMode = Frame.MODE_NEXT
            }
            Op.AWAIT_CATCH -> {
                if (isThrow) f.slots[code[f.awaitPc + 1]] = Ops.num(Frame.MODE_THROW)
                f.slots[f.sp++] = v
                f.resumeMode = Frame.MODE_NEXT
            }
            else -> {
                f.slots[f.sp++] = v
                f.resumeMode = if (isThrow) Frame.MODE_THROW else Frame.MODE_NEXT
            }
        }
        f.suspendKind = Frame.SUSPEND_AWAIT
    }

    // ------------------------------------------------------------------ async generators

    @JvmStatic
    fun asyncGenEnqueue(realm: Realm, gen: Any?, mode: Int, value: Any?): Any? {
        val cap = Promises.newPromiseCapability(realm, realm.promiseConstructor)
        if (gen !is JSAsyncGenerator) {
            cap.rejectWith(realm.newError(ErrorKind.TYPE, "not an AsyncGenerator"))
            return cap.promise
        }
        var state = gen.state
        when (mode) {
            Frame.MODE_NEXT -> {
                if (state == JSAsyncGenerator.COMPLETED) {
                    cap.resolveWith(Iteration.createIterResult(realm, Undefined, true))
                    return cap.promise
                }
                gen.queue.addLast(AsyncGenRequest(mode, value, cap))
                if (state == JSAsyncGenerator.SUSPENDED_START || state == JSAsyncGenerator.SUSPENDED_YIELD) asyncGenResume(realm, gen, mode, value)
            }
            Frame.MODE_RETURN -> {
                gen.queue.addLast(AsyncGenRequest(mode, value, cap))
                if (state == JSAsyncGenerator.SUSPENDED_START || state == JSAsyncGenerator.COMPLETED) {
                    gen.state = JSAsyncGenerator.AWAITING_RETURN
                    asyncGenAwaitReturn(realm, gen)
                } else if (state == JSAsyncGenerator.SUSPENDED_YIELD) asyncGenResume(realm, gen, mode, value)
            }
            else -> {
                if (state == JSAsyncGenerator.SUSPENDED_START) {
                    gen.state = JSAsyncGenerator.COMPLETED
                    gen.frame = null
                    state = JSAsyncGenerator.COMPLETED
                }
                if (state == JSAsyncGenerator.COMPLETED) {
                    cap.rejectWith(value)
                    return cap.promise
                }
                gen.queue.addLast(AsyncGenRequest(mode, value, cap))
                if (state == JSAsyncGenerator.SUSPENDED_YIELD) asyncGenResume(realm, gen, mode, value)
            }
        }
        return cap.promise
    }

    private fun asyncGenResume(realm: Realm, gen: JSAsyncGenerator, mode: Int, value: Any?) {
        val f = gen.frame!!
        if (gen.state == JSAsyncGenerator.SUSPENDED_YIELD) {
            f.slots[f.sp++] = value
            f.resumeMode = mode
        }
        gen.state = JSAsyncGenerator.EXECUTING
        asyncGenStep(realm, gen, f)
    }

    internal fun asyncGenStep(realm: Realm, gen: JSAsyncGenerator, f: Frame) {
        val frame = f
        while (true) {
            val r: Any?
            try {
                r = Interpreter.execute(frame)
            } catch (e: TerminationException) {
                throw e
            } catch (t: Throwable) {
                val v = if (t is JSException) t.value else Rt.catchValue(t, realm, null, 0)
                gen.state = JSAsyncGenerator.COMPLETED
                gen.frame = null
                completeStep(realm, gen, true, v, true)
                drainQueue(realm, gen)
                return
            }
            if (r === Interpreter.SUSPENDED) {
                if (frame.suspendKind == Frame.SUSPEND_AWAIT) {
                    val run = gen.run ?: JSAsyncGenerator.Run(gen, frame).also { gen.run = it }
                    run.realm = realm
                    run.await(realm)
                    return
                }
                // yield
                val v = frame.suspendValue
                frame.suspendValue = null
                gen.state = JSAsyncGenerator.SUSPENDED_YIELD
                completeStep(realm, gen, false, v, false)
                val next = gen.queue.firstOrNull() ?: return
                // resume immediately with the next queued request
                frame.slots[frame.sp++] = next.value
                frame.resumeMode = next.mode
                gen.state = JSAsyncGenerator.EXECUTING
                continue
            }
            gen.state = JSAsyncGenerator.COMPLETED
            gen.frame = null
            completeStep(realm, gen, false, r, true)
            drainQueue(realm, gen)
            return
        }
    }

    private fun completeStep(realm: Realm, gen: JSAsyncGenerator, isThrow: Boolean, value: Any?, done: Boolean) {
        val next = gen.queue.removeFirstOrNull() ?: return
        val cap = next.capability
        if (isThrow) cap.rejectWith(value)
        else cap.resolveWith(Iteration.createIterResult(realm, value, done))
    }

    private fun drainQueue(realm: Realm, gen: JSAsyncGenerator) {
        while (true) {
            val next = gen.queue.firstOrNull() ?: return
            if (next.mode == Frame.MODE_RETURN) {
                gen.state = JSAsyncGenerator.AWAITING_RETURN
                asyncGenAwaitReturn(realm, gen)
                return
            }
            if (next.mode == Frame.MODE_THROW) completeStep(realm, gen, true, next.value, true)
            else completeStep(realm, gen, false, Undefined, true)
        }
    }

    private fun asyncGenAwaitReturn(realm: Realm, gen: JSAsyncGenerator) {
        val next = gen.queue.first()
        val promise: JSObject
        try {
            promise = Promises.promiseResolve(realm, realm.promiseConstructor, next.value)
        } catch (e: JSException) {
            gen.state = JSAsyncGenerator.COMPLETED
            completeStep(realm, gen, true, e.value, true)
            drainQueue(realm, gen)
            return
        }
        Promises.thenHost(realm, promise as JSPromise, { v ->
            gen.state = JSAsyncGenerator.COMPLETED
            completeStep(realm, gen, false, v, true)
            drainQueue(realm, gen)
            Undefined
        }, { e ->
            gen.state = JSAsyncGenerator.COMPLETED
            completeStep(realm, gen, true, e, true)
            drainQueue(realm, gen)
            Undefined
        })
    }
}

/** %AsyncFromSyncIteratorPrototype% support. */
object AsyncFromSyncIterator {
    class Obj(proto: JSObject?, @JvmField val syncRec: IteratorRecord) : JSObject(proto)

    @JvmStatic
    fun create(realm: Realm, syncRec: IteratorRecord): IteratorRecord {
        val o = Obj(realm.asyncFromSyncIteratorPrototype, syncRec)
        val next = realm.asyncFromSyncIteratorPrototype.get("next", o)
        return IteratorRecord(o, next)
    }

    /** Implements next/return/throw. which: 0 next, 1 return, 2 throw. */
    @JvmStatic
    fun method(realm: Realm, thisV: Any?, args: Array<Any?>, which: Int): Any? {
        val o = thisV as Obj
        val cap = Promises.newPromiseCapability(realm, realm.promiseConstructor)
        val rec = o.syncRec
        val sync = rec.iterator
        val result: Any?
        try {
            when (which) {
                0 -> result = Ops.call(rec.nextMethod, sync, if (args.isNotEmpty()) arrayOf(args[0]) else EMPTY_ARGS)
                1 -> {
                    val ret = Ops.getMethod(sync, "return")
                    if (ret === Undefined) {
                        cap.resolveWith(Iteration.createIterResult(realm, args.arg(0), true))
                        return cap.promise
                    }
                    result = Ops.call(ret, sync, if (args.isNotEmpty()) arrayOf(args[0]) else EMPTY_ARGS)
                }
                else -> {
                    val th = Ops.getMethod(sync, "throw")
                    if (th === Undefined) {
                        // close the sync iterator and reject with TypeError
                        rec.done = false
                        try {
                            Iteration.closeNormal(rec)
                        } catch (e: JSException) {
                            cap.rejectWith(e.value)
                            return cap.promise
                        }
                        cap.rejectWith(realm.newError(ErrorKind.TYPE, "The iterator does not provide a 'throw' method"))
                        return cap.promise
                    }
                    result = Ops.call(th, sync, arrayOf(args.arg(0)))
                }
            }
            if (result !is JSObject) throw JSException.typeError("Iterator result ${Ops.toDisplayString(result)} is not an object")
        } catch (e: JSException) {
            cap.rejectWith(e.value)
            return cap.promise
        }
        continuation(realm, result, cap, rec, which != 1)
        return cap.promise
    }

    private fun continuation(realm: Realm, result: JSObject, cap: PromiseCapability, rec: IteratorRecord, closeOnRejection: Boolean) {
        val done: Boolean
        val value: Any?
        try {
            done = Ops.toBoolean(result.get("done", result))
            value = result.get("value", result)
        } catch (e: JSException) {
            cap.rejectWith(e.value)
            return
        }
        val wrapper: JSObject
        try {
            wrapper = Promises.promiseResolve(realm, realm.promiseConstructor, value)
        } catch (e: JSException) {
            if (!done && closeOnRejection) {
                rec.done = false
                Iteration.closeOnThrow(rec)
            }
            cap.rejectWith(e.value)
            return
        }
        val onFul = NativeFunction(realm, "", 1, { _, _, a, _ -> Iteration.createIterResult(realm, a.arg(0), done) })
        val onRej: Any = if (done || !closeOnRejection) Undefined else NativeFunction(realm, "", 1, { _, _, a, _ ->
            rec.done = false
            Iteration.closeOnThrow(rec)
            throw JSException(a.arg(0))
        })
        Promises.performThen(realm, wrapper as JSPromise, onFul, onRej, cap)
    }
}
