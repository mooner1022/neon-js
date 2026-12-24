package dev.mooner.neonjs.runtime

import dev.mooner.neonjs.compiler.RegExpSite
import dev.mooner.neonjs.vm.Frame

/** Engine-level configuration consulted by the runtime: the core's ([VmConfig]) and JavaScript's. */
class RuntimeConfig : VmConfig() {
    /** Default locale for Intl (BCP 47 tag; null = the host default). */
    @JvmField var defaultLocale: String? = null
    /** Whether `Intl` is installed when the neonjs-intl module is available. */
    @JvmField var intl: Boolean = true
    /** Local time zone for Date / Temporal.Now (null = the host zone, see DateTime.hostZone). */
    @JvmField var timeZone: java.time.ZoneId? = null
    /** Rethrow engine-internal errors (debugging) instead of converting them to JS errors. */
    @JvmField var propagateInternalErrors = false
    /** Maximum string length / array length allowed (memory guard). */
    @JvmField var maxStringLength = Rope.MAX_LENGTH
    /** Enable Annex B legacy features (html comments, __proto__, escape, ...). */
    @JvmField var annexB = true
    /** Whether the limits above restart for each task [Agent.runJobs] runs, and do not run while it waits for one. */
    @JvmField var limitsPerTask = false
    /** Whether eval / Function constructors may compile code at runtime. */
    @JvmField var allowCodeGeneration = true
    /** Most timers, Atomics.waitAsync waiters and other pending sources of tasks together (SandboxPolicy.maxTimers). */
    @JvmField var maxTimers = 10_000
    /** Globals deleted from every realm once it is set up (SandboxPolicy.omittedGlobals). */
    @JvmField var omittedGlobals: Set<String> = emptySet()
}

/** Module loader hooks used by import() and import.meta. */
interface ModuleLoaderHooks {
    fun importMeta(f: Frame): JSObject
    fun dynamicImport(f: Frame, specifier: Any?, options: Any?): Any?
}

/**
 * Agent: per-thread execution state of one engine context (job queue, call depth, current realm, interrupts).
 * Not thread-safe; a context must be used from one thread at a time. Exception: the external-job API
 * ([postExternalJob], [addExternalSource], [removeExternalSource], [closeExternal]) may be called from any thread.
 */
/** Frames Agent.framePool keeps at most, and arguments arrays of each length Agent.argsPool. */
const val FRAME_POOL = 64
const val ARGS_POOL = 16
/** Frames Agent.asyncPool keeps at most. */
const val ASYNC_POOL = 16
/** Places of Agent.matchers (a power of two). */
private const val MATCHERS = 16

/**
 * Whether calls of compiled code reuse the frames of returned ones (Agent.framePool): on ART, where allocating and
 * collecting frames took about 45% of a recursive call; not on HotSpot, whose compilers remove the allocation of a frame
 * that does not escape, which a pool defeats (calls of closures 40% slower there). `-Dneonjs.framePool=true|false`
 * decides instead (the core tests run with it on). A constant: off, the call paths compile as before (HotSpot folds it).
 */
@JvmField val FRAME_POOLING: Boolean =
    System.getProperty("neonjs.framePool")?.toBoolean() ?: (System.getProperty("java.vm.name") == "Dalvik")

class Agent(override val config: RuntimeConfig = RuntimeConfig()) : VmAgent(config) {
    @JvmField var currentRealm: Realm? = null
    @JvmField var topFrame: Frame? = null
    /**
     * Frames of calls of compiled code that returned, for the next such calls (Interpreter.invokeClosure, with
     * [FRAME_POOLING]): a frame is a call's largest allocation.
     */
    @JvmField val framePool = arrayOfNulls<Frame>(FRAME_POOL)
    @JvmField var framePoolSize = 0
    /** The same of async functions that returned, whose frames have slots (Generators.call). */
    @JvmField val asyncPool = arrayOfNulls<Frame>(ASYNC_POOL)
    @JvmField var asyncPoolSize = 0
    /** Arguments arrays of 1 to 4 entries (by length) of returned calls, for the next calls (JitRt.call1 and the like). */
    @JvmField val argsPool = Array(5) { arrayOfNulls<Array<Any?>>(ARGS_POOL) }
    @JvmField val argsPoolSize = IntArray(5)
    /**
     * The proper tail call a frame ended in (Interpreter.TAIL): the function to call, its `this` and its arguments, taken
     * by what called the frame before anything else runs.
     */
    @JvmField var tailFn: dev.mooner.neonjs.vm.JSClosure? = null
    @JvmField var tailThis: Any? = null
    @JvmField var tailArgs: Array<Any?>? = null
    /**
     * Set by compiled code's element fast paths (JitRt.elemNumI and the like) when they do not apply; the generated code
     * clears it and takes the full [[Get]]. A stale true only costs a slow path.
     */
    @JvmField var elemMiss = false
    /** The deopt stress mode's pseudo-random state (dev.mooner.neonjs.jit.JitRt.stressExit). */
    @JvmField var stressExits = 0
    @JvmField val jobs = ArrayDeque<Runnable>()
    @JvmField val symbolRegistry = HashMap<String, JSSymbol>()


    /** Hook for `debugger` statements. */
    @JvmField var debuggerHook: ((Frame) -> Unit)? = null

    /**
     * Matchers of regular expressions, by their program's id, between matches (RegExpBuiltins.newMatcher): a short match
     * costs less than its matcher's arrays do (on ART most).
     */
    @JvmField internal val matchers = arrayOfNulls<dev.mooner.neonjs.regexp.RegExpMatcher>(MATCHERS)
    /** [checkInterrupt], as they call it. */
    @JvmField internal val interruptCheck = Runnable { checkInterrupt() }

    /** Creates RegExp objects for literals (installed by the RegExp builtin). */
    @JvmField var regexpFactory: (Realm, RegExpSite) -> JSObject = { _, _ -> throw JSException.syntaxError("RegExp not supported") }

    @JvmField var moduleLoader: ModuleLoaderHooks = object : ModuleLoaderHooks {
        override fun importMeta(f: Frame): JSObject = dev.mooner.neonjs.vm.Modules.importMeta(f)
        override fun dynamicImport(f: Frame, specifier: Any?, options: Any?): Any? = dev.mooner.neonjs.vm.Modules.dynamicImport(f, specifier, options)
    }

    /** Converts host exceptions to JS values (installed by the interop layer). */
    @JvmField var hostExceptionHandler: ((dev.mooner.neonjs.vm.HostException, Realm) -> Any?)? = null

    /** Weak references kept alive until the end of the current job (WeakRef semantics). */
    @JvmField val keptAlive = ArrayList<Any>()

    /** Host hook invoked for unhandled promise rejections. */
    @JvmField var rejectionTracker: ((JSObject, Boolean) -> Unit)? = null

    /** Receives what jobs leave uncaught. */
    interface UncaughtSink {
        /** An exception a job threw: a [JSException] or a [dev.mooner.neonjs.vm.HostException]. */
        fun exception(e: RuntimeException)

        /** A promise still rejected without a handler at the end of a microtask checkpoint. */
        fun rejection(p: dev.mooner.neonjs.vm.JSPromise)
    }

    /**
     * Where exceptions thrown by jobs go (the job ends, the others run) and promises rejected without a handler are
     * reported. Null: an exception ends [runJobs], leaving the rest queued, and rejections are not tracked.
     */
    @JvmField var uncaught: UncaughtSink? = null

    /**
     * Consulted first, and even without [uncaught], for what jobs leave uncaught (an engine module's listeners, as
     * Node's `process.on('uncaughtException')`): returns true when it handled it, else it goes on to [uncaught] (or
     * propagates without one). Gets the exception, or null and the promise rejected without a handler.
     */
    @JvmField var uncaughtInterceptor: ((RuntimeException?, dev.mooner.neonjs.vm.JSPromise?) -> Boolean)? = null

    /** Promises rejected without a handler during the current microtask checkpoint (with a sink or interceptor only). */
    private val unhandledRejections = LinkedHashSet<dev.mooner.neonjs.vm.JSPromise>()

    /** HostPromiseRejectionTracker: [handled] false when [p] is rejected with no handler, true when one is added later. */
    fun trackRejection(p: dev.mooner.neonjs.vm.JSPromise, handled: Boolean) {
        rejectionTracker?.invoke(p, handled)
        if (uncaught == null && uncaughtInterceptor == null) return
        if (handled) unhandledRejections.remove(p) else unhandledRejections.add(p)
    }

    /** Deterministic random source (sandbox), or null for ThreadLocalRandom. */
    @JvmField var randomSource: java.util.Random? = null
    /** Clock override for Date.now (sandbox), or null for the system clock. */
    @JvmField var clock: (() -> Double)? = null
    fun nextRandom(): Double = randomSource?.nextDouble() ?: java.util.concurrent.ThreadLocalRandom.current().nextDouble()
    fun currentTimeMillis(): Double = clock?.invoke() ?: System.currentTimeMillis().toDouble()

    /**
     * Runs [block] as a level of recursion in native code that no call of a JS function counts (an array inside an
     * array being serialized, an operation a proxy forwards to its target): a level of the call depth, so that deep
     * nesting ends in the RangeError of [maxDepth], thrown here where nothing is half done, before the thread's
     * stack runs out somewhere inside. Where it does run out, the depth it did so at is noted ([stackRanOut]).
     */
    inline fun <R> nested(block: () -> R): R {
        if (++depth > maxDepth) {
            depth--
            throw JSException.rangeError("Maximum call stack size exceeded")
        }
        try {
            return block()
        } catch (e: StackOverflowError) {
            stackRanOut()
            throw e
        } finally {
            depth--
        }
    }

    /**
     * Runs [block], native code that recurses as deep as its input nests with no depth counted (the parser and the
     * compiler): where the thread's stack runs out in it, that is not taken for the number of calls the stack holds
     * ([stackRanOutUncounted]).
     */
    inline fun <R> uncounted(block: () -> R): R {
        try {
            return block()
        } catch (e: StackOverflowError) {
            stackRanOutUncounted()
            throw e
        }
    }

    fun checkStringLength(len: Long) {
        if (len > config.maxStringLength) throw JSException.rangeError("Invalid string length")
        if (len > 1 shl 20) reserveAllocation(len * 2)
    }

    /** [s], made at once, within the string-length limit. */
    fun checkedString(s: String): String {
        checkStringLength(s.length.toLong())
        return s
    }

    fun hostExceptionToJS(e: dev.mooner.neonjs.vm.HostException, realm: Realm): Any? {
        val h = hostExceptionHandler
        if (h != null) return h(e, realm)
        val cause = e.hostCause
        return realm.newError(ErrorKind.ERROR, "${cause.javaClass.name}: ${cause.message}")
    }

    fun onDebugger(f: Frame) {
        val h = debuggerHook ?: return
        // (the hook may keep the frames: none is used again for another call)
        var p: Frame? = f
        while (p != null) {
            p.next = null
            p = p.parent
        }
        h(f)
    }

    fun enqueueJob(job: Runnable) {
        jobs.addLast(job)
    }

    /** Jobs that run before the pending jobs at each microtask checkpoint (Node's `process.nextTick`). */
    private val ticks = ArrayDeque<Runnable>()

    /**
     * Queues [job] in the tick lane: at a microtask checkpoint the ticks run first, then the pending jobs, then the
     * ticks those queued, and so on until both are empty (the order of Node's `process.nextTick`).
     */
    fun enqueueTick(job: Runnable) {
        ticks.addLast(job)
    }

    // ------------------------------------------------------------------ external jobs
    //
    // Jobs originating outside this agent's thread, e.g. an Atomics.waitAsync waiter resolved by Atomics.notify on
    // another agent or by its timeout timer. Other threads only ever *post* such a job; the thread running [runJobs]
    // takes it from the queue and runs it there (under the context lock), so no foreign thread runs guest code. Each
    // external job is a task of the event loop: [runJobs] runs the microtasks it queues before the next task. While an
    // [ExternalSource] is registered the agent still expects an external job, and a host event loop should keep
    // waiting ([hasPendingExternal] / [awaitExternal]) instead of concluding that nothing is pending.

    /** A registered producer of a future external job (e.g. a pending Atomics.waitAsync waiter). */
    fun interface ExternalSource {
        /** Withdraws the source (cancels timers, unlinks waiters); called by [closeExternal], from any thread. */
        fun cancel()
    }

    /**
     * Guards [externalJobs]. [externalPosted] is signalled when a job is posted, when a source goes (a thread waiting
     * for one may find nothing pending any more) and when the queue is closed.
     */
    private val externalLock = java.util.concurrent.locks.ReentrantLock()
    private val externalPosted = externalLock.newCondition()
    private val externalJobs = ArrayDeque<Runnable>()
    /** The size of [externalJobs], readable without the lock. */
    @Volatile private var externalCount = 0
    private val externalSources: MutableSet<ExternalSource> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Sources that do not keep an event loop waiting (an unref'd timer): only [closeExternal] needs them. */
    private val idleSources: MutableSet<ExternalSource> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var externalClosed = false

    /**
     * Registers [s] as pending; false after [closeExternal]. With [keepsAlive] false the source does not count as
     * pending work ([hasPendingExternal]): an event loop may end before its job comes, which then waits in the queue
     * for the next run of jobs. Thread-safe.
     */
    fun addExternalSource(s: ExternalSource, keepsAlive: Boolean = true): Boolean {
        if (externalClosed) return false
        val set = if (keepsAlive) externalSources else idleSources
        set.add(s)
        if (externalClosed) {
            set.remove(s)
            return false
        }
        return true
    }

    /**
     * Makes a registered source keep an event loop waiting or not (Node's `ref()` / `unref()`); no effect on a source
     * that is not registered. Thread-safe.
     */
    fun setKeepsAlive(s: ExternalSource, keepsAlive: Boolean) {
        if (externalClosed) return
        if (keepsAlive) {
            if (idleSources.remove(s)) externalSources.add(s)
            return
        }
        if (!externalSources.remove(s)) return
        idleSources.add(s)
        if (externalSources.isEmpty()) {
            externalLock.lock()
            try {
                externalPosted.signalAll()
            } finally {
                externalLock.unlock()
            }
        }
    }

    /** Unregisters [s] (its job has run, or it was withdrawn). Thread-safe. */
    fun removeExternalSource(s: ExternalSource) {
        if (idleSources.remove(s)) return
        if (!externalSources.remove(s) || externalSources.isNotEmpty()) return
        externalLock.lock()
        try {
            externalPosted.signalAll()
        } finally {
            externalLock.unlock()
        }
    }

    /** Number of registered external sources (used to cap per-agent host resources). */
    val externalSourceCount: Int get() = externalSources.size + idleSources.size

    /** Told, on the posting thread, of each job [postExternalJob] queues (the host's cue to run jobs). */
    @Volatile @JvmField var externalJobListener: Runnable? = null

    /** Posts [job] to run on the owner thread at its next [runJobs]; dropped after [closeExternal]. Thread-safe. */
    fun postExternalJob(job: Runnable) {
        externalLock.lock()
        try {
            if (externalClosed) return
            externalJobs.addLast(job)
            externalCount = externalJobs.size
            externalPosted.signalAll()
        } finally {
            externalLock.unlock()
        }
        try {
            externalJobListener?.run()
        } catch (_: RuntimeException) {
            // the job is queued whatever the listener does
        }
    }

    /** True while posted external jobs await the owner thread or registered sources may still post one. */
    fun hasPendingExternal(): Boolean = externalCount > 0 || externalSources.isNotEmpty()

    /** The next posted external job, or null (owner thread). */
    private fun pollExternal(): Runnable? {
        if (externalCount == 0) return null
        externalLock.lock()
        try {
            val j = externalJobs.removeFirstOrNull()
            externalCount = externalJobs.size
            return j
        } finally {
            externalLock.unlock()
        }
    }

    /**
     * Blocks the owner thread until an external job has been posted (true; [runJobs] runs it) or [timeoutMillis]
     * elapse (false). Waits in slices of at most 50 ms and checks [checkWaitLimits] between slices, so an interrupt or
     * the execution deadline still terminates the wait (with [RuntimeConfig.limitsPerTask], only an interrupt: the
     * wait is no task's); a Java interrupt of the thread ends it as an interrupted execution.
     */
    fun awaitExternal(timeoutMillis: Long): Boolean {
        val end = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(maxOf(timeoutMillis, 0L))
        while (true) {
            if (externalCount > 0) return true
            if (!config.limitsPerTask) checkWaitLimits()
            else if (interruptRequested) throw InterruptedExecutionException("Execution interrupted")
            val remaining = end - System.nanoTime()
            if (remaining <= 0) return false
            if (waitForExternal(minOf(remaining, WAIT_SLICE_NANOS))) return true
        }
    }

    /**
     * Waits at most [nanos] for an external job to be posted (less when woken otherwise); true if one is queued.
     * Reads no other state of the agent, so it may be called without the context lock. A Java interrupt of the
     * thread ends it as an interrupted execution.
     */
    fun waitForExternal(nanos: Long): Boolean {
        externalLock.lock()
        try {
            if (externalJobs.isEmpty() && !externalClosed && nanos > 0) externalPosted.awaitNanos(nanos)
            return externalJobs.isNotEmpty()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedExecutionException("Execution interrupted")
        } finally {
            externalLock.unlock()
        }
    }

    /**
     * Withdraws all external sources and drops queued external jobs; later posts are ignored. Called when the agent's
     * context is closed or its host is done with it, so pending waiters and their timers do not outlive it. Thread-safe.
     */
    fun closeExternal() {
        externalLock.lock()
        try {
            externalClosed = true
            externalJobs.clear()
            externalCount = 0
            externalPosted.signalAll()
        } finally {
            externalLock.unlock()
        }
        for (s in externalSources.toList() + idleSources.toList()) {
            externalSources.remove(s)
            idleSources.remove(s)
            try {
                s.cancel()
            } catch (_: RuntimeException) {
                // a failing withdrawal must not prevent closing the others
            }
        }
    }

    /**
     * Drops all that is pending: the jobs and ticks queued, the external jobs posted and the sources that would post
     * more (timers, waiters), which are withdrawn. Unlike [closeExternal], sources may be added again afterwards.
     * Owner thread.
     */
    fun dropPending() {
        jobs.clear()
        ticks.clear()
        externalLock.lock()
        try {
            externalJobs.clear()
            externalCount = 0
        } finally {
            externalLock.unlock()
        }
        for (s in externalSources.toList() + idleSources.toList()) {
            removeExternalSource(s)
            try {
                s.cancel()
            } catch (_: RuntimeException) {
                // a failing withdrawal must not prevent the others'
            }
        }
    }

    /**
     * Runs what is ready, as turns of an event loop: the pending jobs (microtasks), then each posted external job as a
     * task followed by the microtasks it queued, until neither is left. With [RuntimeConfig.limitsPerTask] each task
     * starts with the whole budget of [restartLimits]. A job that throws ends the call, leaving the rest queued.
     */
    fun runJobs() {
        try {
            runMicrotasks()
            while (true) {
                val task = pollExternal() ?: return
                if (config.limitsPerTask) restartLimits()
                if (interruptRequested) throw InterruptedExecutionException("Execution interrupted")
                if (--callBudget < 0) {
                    callBudget = 1024
                    checkInterrupt()
                }
                runJob(task)
                runMicrotasks()
            }
        } finally {
            keptAlive.clear()
        }
    }

    /**
     * Runs jobs until the queue is empty (a microtask checkpoint); WeakRef targets are kept alive until its end, and
     * then the promises it left rejected without a handler are reported.
     */
    private fun runMicrotasks() {
        while (true) {
            while (true) {
                val t = ticks.removeFirstOrNull() ?: break
                if (--callBudget < 0) {
                    callBudget = 1024
                    checkInterrupt()
                }
                runJob(t)
            }
            if (jobs.isEmpty()) break
            while (true) {
                val j = jobs.removeFirstOrNull() ?: break
                if (--callBudget < 0) {
                    callBudget = 1024
                    checkInterrupt()
                }
                runJob(j)
            }
            if (ticks.isEmpty()) break
        }
        keptAlive.clear()
        if (unhandledRejections.isNotEmpty()) reportRejections()
    }

    private fun runJob(j: Runnable) {
        if (uncaught == null && uncaughtInterceptor == null) {
            j.run()
            return
        }
        try {
            j.run()
        } catch (e: JSException) {
            uncaughtException(e)
        } catch (e: dev.mooner.neonjs.vm.HostException) {
            uncaughtException(e)
        }
    }

    private fun uncaughtException(e: RuntimeException) {
        if (uncaughtInterceptor?.invoke(e, null) == true) return
        val sink = uncaught ?: throw e
        sink.exception(e)
    }

    private fun reportRejections() {
        val rejected = unhandledRejections.toList()
        unhandledRejections.clear()
        for (p in rejected) {
            if (p.isHandled) continue
            if (uncaughtInterceptor?.invoke(null, p) == true) continue
            uncaught?.rejection(p)
        }
    }

    /** Captures a JS stack trace string from the active interpreter frames. */
    fun captureStack(): String = captureStack(null, 50)

    /**
     * Gives [o] the JS stack of the active frames and their location (JSErrorObject.location). Only the frames are
     * recorded here; their text is made when first read (JSErrorObject.stackTrace), as most errors caught are never
     * shown: making it took a lookup and a string per frame, so creating an error 50 calls deep cost ~65 µs on ART.
     */
    fun captureStack(o: JSErrorObject) {
        val st = CapturedStack()
        walkStack(null, 50, st)
        o.location = st.firstLocation()
        o.pendingStack = st
    }

    /**
     * A JS stack trace of at most [limit] frames. With [skipThrough], the frames down to the call of that function are
     * left out (V8's `Error.captureStackTrace(target, constructorOpt)`), and the trace is empty when it is not on the
     * stack.
     */
    fun captureStack(skipThrough: JSObject?, limit: Int, into: JSErrorObject? = null): String {
        val st = CapturedStack()
        walkStack(skipThrough, limit, st)
        if (into != null && into.location == null) into.location = st.firstLocation()
        return st.format()
    }

    /** Records in [out] at most [limit] frames of the active stack, innermost first ([captureStack]'s skipping). */
    private fun walkStack(skipThrough: JSObject?, limit: Int, out: CapturedStack) {
        var skipping = skipThrough != null
        var f = topFrame
        var n = 0
        // (what the frame, or the body in it, is in a call of)
        var callee: dev.mooner.neonjs.compiler.CodeBlock? = null
        while (f != null && n < limit) {
            // a call compiled code runs inlined in this frame is a frame of its own here, as are the calls it is inlined
            // in (the optimizing tier's)
            val inl = f.inlineFn
            if (inl != null) {
                val e = f.ext
                var level = e?.inlineCount ?: 0
                var fn: dev.mooner.neonjs.vm.JSClosure = inl
                var pc = f.inlinePc
                while (true) {
                    if (dev.mooner.neonjs.vm.Rt.replaced(fn.code, pc, callee)) {
                        // (a tail call took its place)
                    } else if (skipping) {
                        if (fn === skipThrough) skipping = false
                    } else {
                        out.add(fn, fn.code, pc)
                        if (++n >= limit) break
                    }
                    callee = fn.code
                    if (level == 0) break
                    level--
                    fn = e!!.inlineFns!![level]!!
                    pc = e.inlinePcs!![level]
                }
                if (n >= limit) break
            }
            if (dev.mooner.neonjs.vm.Rt.replaced(f.code, f.pc, callee)) {
                // (nor is there a frame of it)
            } else if (skipping) {
                if (f.fn != null && f.fn === skipThrough) skipping = false
            } else if (f.code.flags and dev.mooner.neonjs.compiler.CodeBlock.HOSTED == 0) {
                out.add(f.fn ?: f.code.name, f.code, f.pc)
                n++
            }
            callee = f.code
            f = f.parent
        }
    }

    inline fun <R> enter(block: () -> R): R {
        val ts = threadState()
        val prev = ts.agent
        if (prev === this) return block()
        ts.agent = this
        try {
            return block()
        } finally {
            ts.agent = prev
        }
    }

    /**
     * What a thread is running JS of: the agent ([current]) and the host's context (NeonContext.current). One
     * thread-local for both, read once on entering a context: a thread-local access costs ~37 ns on ART, and entering
     * took nine of them.
     */
    class ThreadState {
        /** The thread this is the state of: what [threadState] compares, final for the threads that read it unordered. */
        @JvmField val thread: Thread = Thread.currentThread()
        /** While it is set, the state is also in [running], where [threadState] finds it without the thread-local. */
        var agent: Agent? = null
            set(value) {
                field = value
                val i = slotOf(thread)
                if (value != null) running[i] = this else if (running[i] === this) running[i] = null
            }
        @JvmField var context: Any? = null
        /**
         * The calls this thread's stack is taken to hold above where a context is entered: no limit until its stack
         * ran out under one, then half the depth it ran out at ([VmAgent.fitDepth]), and less again each time it
         * runs out under that. A thread's stack is as large as whoever made the thread asked, which
         * nothing tells; a configured call depth it cannot hold otherwise made every deep recursion there end the
         * evaluation, where a larger stack ends it with a RangeError.
         */
        @JvmField var depthLimit = Int.MAX_VALUE
        /** System.nanoTime() when the stack last ran out and set [depthLimit]. */
        @JvmField var depthFittedAt = 0L

        /**
         * [depthLimit], forgotten once it is [DEPTH_FIT_NANOS] old. The depth a stack holds is not a constant of
         * the thread: calls take several times less of it once the JVM has compiled the engine's code than they did
         * early on (a 1 MB thread that ran out at 500 calls held 2,300 once warm), and one kind of
         * recursion takes a few times more than another. A limit kept for good refused, from then on, calls the
         * thread holds; forgotten, the next recursion with no end measures the stack again, ending its evaluation.
         */
        fun currentDepthLimit(): Int {
            val limit = depthLimit
            if (limit != Int.MAX_VALUE && System.nanoTime() - depthFittedAt > depthFitNanos) {
                depthLimit = Int.MAX_VALUE
                return Int.MAX_VALUE
            }
            return limit
        }

        /** The stack ran out [overflowDepth] calls above where the thread entered ([VmAgent.fitDepth]). */
        fun stackRanOutAt(overflowDepth: Int) {
            val fitted = VmAgent.fitDepth(depthLimit, overflowDepth)
            if (fitted == depthLimit) return
            depthLimit = fitted
            depthFittedAt = System.nanoTime()
        }
    }

    companion object {
        init {
            // a regular expression's program is charged to the evaluation compiling it, and its growth is a step
            dev.mooner.neonjs.regexp.RegExpEngine.onGrow = { ints ->
                current.get()?.let {
                    it.reserveAllocation(ints * 4L)
                    it.tick()
                }
            }
        }

        /** The calling thread's [ThreadState] (never null). */
        @JvmField val state: ThreadLocal<ThreadState> = ThreadLocal.withInitial { ThreadState() }

        /**
         * The states of threads that run an agent, each at its thread's [slotOf]; a thread whose slot another one took
         * finds its own by [state]. Written on entering an agent and on leaving the last one, not on a lookup: threads
         * that share a slot do not write it in turns. No thread that left is held.
         */
        private val running = arrayOfNulls<ThreadState>(64)

        @Suppress("DEPRECATION") // threadId() needs JDK 19 / Android API 36
        private fun slotOf(t: Thread): Int = t.id.toInt() and 63

        /**
         * [state]'s value, without the thread-local where the thread runs an agent: a builtin asks for the agent at
         * each call, and a thread-local's get is 40 to 250 ns on ART (its map holds weak references, read through JNI),
         * half the time of a short builtin.
         */
        @JvmStatic fun threadState(): ThreadState {
            val t = Thread.currentThread()
            val s = running[slotOf(t)]
            return if (s != null && s.thread === t) s else state.get()
        }

        /** How long a thread keeps the depth limit its stack's running out set ([ThreadState.currentDepthLimit]). */
        const val DEPTH_FIT_NANOS = 60_000_000_000L
        /** [DEPTH_FIT_NANOS], or what a test set. */
        @JvmField @Volatile internal var depthFitNanos = DEPTH_FIT_NANOS

        /** The agent running on the calling thread: a view of [state]'s `agent`. */
        @JvmField val current: ThreadLocal<Agent> = object : ThreadLocal<Agent>() {
            override fun get(): Agent? = threadState().agent
            override fun set(value: Agent?) {
                threadState().agent = value
            }
            override fun remove() {
                threadState().agent = null
            }
        }

        /** Longest uninterrupted wait for an external job ([awaitExternal]) between interrupt / deadline checks. */
        @JvmField val WAIT_SLICE_NANOS = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(50)

        /**
         * Classes used on error paths are initialized eagerly. A class whose static initializer first runs while the
         * thread stack is nearly exhausted (e.g. deep recursion ending in StackOverflowError) fails with an error
         * and stays unusable for the whole JVM ("NoClassDefFoundError: Could not initialize class"), which would let
         * one script break every context.
         */
        init {
            val loader = Agent::class.java.classLoader
            if (preinitsAll()) preinitAll(loader)
            for (name in listOf(
                "dev.mooner.neonjs.runtime.JSException", "dev.mooner.neonjs.runtime.JSErrorObject", "dev.mooner.neonjs.runtime.ErrorKind",
                "dev.mooner.neonjs.runtime.TerminationException", "dev.mooner.neonjs.runtime.ExecutionTimeoutException",
                "dev.mooner.neonjs.runtime.ResourceLimitException", "dev.mooner.neonjs.runtime.AllocationLimitException",
                "dev.mooner.neonjs.runtime.InterruptedExecutionException",
                "dev.mooner.neonjs.runtime.PropertyDescriptor", "dev.mooner.neonjs.runtime.Ops", "dev.mooner.neonjs.runtime.NumberConv",
                "dev.mooner.neonjs.runtime.PK", "dev.mooner.neonjs.runtime.Shape", "dev.mooner.neonjs.runtime.PropCache", "dev.mooner.neonjs.runtime.GlobalCache",
                "dev.mooner.neonjs.vm.Interpreter", "dev.mooner.neonjs.vm.Rt", "dev.mooner.neonjs.vm.Frame", "dev.mooner.neonjs.vm.DerivedResult",
                "dev.mooner.neonjs.vm.HostException", "dev.mooner.neonjs.vm.Iteration", "dev.mooner.neonjs.vm.Promises", "dev.mooner.neonjs.vm.Generators",
                "dev.mooner.neonjs.vm.Disposal", "dev.mooner.neonjs.jit.JitRt", "dev.mooner.neonjs.builtins.ErrorBuiltins",
            )) {
                try {
                    Class.forName(name, true, loader)
                } catch (_: ClassNotFoundException) {
                    // optional / renamed class
                }
            }
        }

        /**
         * Whether every class of the engine with a static initializer is initialized up front, not only those of the
         * error paths: on ART by default (`-Dneonjs.preinit=all|errors`). HotSpot checks for a few dozen KB of stack
         * at each method's entry, so a static initializer that starts also finishes; ART does not, and a script
         * recursing to the end of a 1 MB thread stack through a native callback (forEach, sort, a reviver) made the
         * first use of `runtime.Null` fail there, and every context of the process after it.
         */
        private fun preinitsAll(): Boolean = when (System.getProperty("neonjs.preinit")) {
            "all" -> true
            "errors" -> false
            else -> System.getProperty("java.vm.name")?.let { it.contains("Dalvik") || it.contains("ART") } == true
        }

        /** Initializes the classes the build listed (dev/mooner/neonjs/preinit/<module>.list). */
        private fun preinitAll(loader: ClassLoader?) {
            for (module in listOf("neon-vm", "neonjs-core")) {
                val names = try {
                    Agent::class.java.getResourceAsStream("/dev/mooner/neonjs/preinit/$module.list")?.use { it.reader().readLines() }
                } catch (_: java.io.IOException) {
                    null
                } ?: continue
                for (name in names) {
                    if (name.isEmpty()) continue
                    try {
                        Class.forName(name, true, loader)
                    } catch (_: Throwable) {
                        // a class of another platform (its dependencies missing): never used here
                    }
                }
            }
        }

        @JvmStatic fun current(): Agent = current.get() ?: throw IllegalStateException("No active NeonJS context on this thread")
        @JvmStatic fun currentRealm(): Realm = current().currentRealm ?: throw IllegalStateException("No current realm")
        @JvmStatic fun currentRealmOrNull(): Realm? = current.get()?.currentRealm
    }
}
