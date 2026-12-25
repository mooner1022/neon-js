package dev.mooner.neonjs

import dev.mooner.neonjs.builtins.Builtins
import dev.mooner.neonjs.interop.ContextGate
import dev.mooner.neonjs.interop.HostBridge
import dev.mooner.neonjs.interop.HostClassObject
import dev.mooner.neonjs.interop.HostObject
import dev.mooner.neonjs.runtime.*
import dev.mooner.neonjs.parser.JSSyntaxError
import dev.mooner.neonjs.vm.Evaluator
import dev.mooner.neonjs.vm.HostError
import dev.mooner.neonjs.vm.HostException
import dev.mooner.neonjs.vm.Interpreter
import dev.mooner.neonjs.vm.Frame
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock

/** A host function callable from JS (Java-friendly SAM). */
fun interface HostFunction {
    fun call(args: Array<NeonValue>): Any?
}

/** Receives the errors JS leaves uncaught while jobs run (see [NeonContext.setUncaughtErrorHandler]). */
fun interface UncaughtErrorHandler {
    /**
     * [error] carries the thrown value or the rejection reason as its [NeonException.guestValue]; [rejection] tells
     * which. Called on the thread running the jobs, inside the context.
     */
    fun uncaught(error: NeonException, rejection: Boolean)
}

/**
 * An isolated JS execution context: one realm (global object + intrinsics), one job queue and its own sandbox
 * limits. Contexts are single-threaded: concurrent use from several threads is serialized by an internal lock.
 */
class NeonContext internal constructor(val engine: NeonEngine) : AutoCloseable, ContextGate {
    internal val agent: Agent
    internal val realm: Realm
    internal val bridge: HostBridge
    private val lock = ReentrantLock()
    /** Signalled as threads leave the context, for a thread taking it back after [releasing] (see [reacquire]). */
    private val left: Condition = lock.newCondition()
    /**
     * The threads that let go of the context while in it ([releasing], [awaitReleased]), in the order they did; guarded
     * by [lock]. One that let go with calls running ([Release.callsRunning], [releasing]) has them on the agent's stack
     * above those of the threads before it, so those take the context back only after it has.
     */
    private val released = ArrayList<Release>()

    private class Release(val thread: Thread, val callsRunning: Boolean)
    private var depth = 0
    @Volatile private var closed = false

    init {
        val p = engine.sandbox
        val cfg = RuntimeConfig()
        cfg.maxCallDepth = p.maxCallDepth
        cfg.maxExecutionMillis = p.maxExecutionMillis
        cfg.maxStatements = p.maxStatements
        cfg.maxStringLength = p.maxStringLength
        cfg.maxAllocatedBytes = p.maxAllocatedBytes
        cfg.limitsPerTask = p.limitsPerTask
        cfg.maxTimers = p.maxTimers
        cfg.omittedGlobals = p.omittedGlobals
        cfg.allowCodeGeneration = p.allowEval
        cfg.timeZone = p.timeZone
        cfg.defaultLocale = p.defaultLocale
        cfg.intl = engine.intl
        cfg.codeDefiner = engine.codeDefiner
        cfg.executionMode = engine.executionMode.ordinal
        cfg.jitThreshold = engine.jitThreshold
        cfg.backgroundJit = engine.backgroundCompilation
        cfg.tier2 = engine.optimizingTier
        agent = Agent(cfg)
        p.randomSeed?.let { agent.randomSource = java.util.Random(it) }
        p.fixedTimeMillis?.let { t -> agent.clock = { t.toDouble() } }
        var r: Realm? = null
        var br: HostBridge? = null
        agent.enter {
            val realm = Realm(agent)
            // (an extension may run JavaScript: after it the realm is no longer being set up)
            realm.settingUp {
                Builtins.install(realm)
                r = realm
                val b = HostBridge(realm, engine.hostAccess, this, engine.directHostCalls)
                br = b
                realm.hostData = this
                agent.hostExceptionHandler = { e, rr -> hostErrorToJS(e, rr) }
                if (p.exposeJavaGlobal) realm.enter { installJavaGlobal(realm, b) }
                if (p.exposeJavaPackages) realm.enter { dev.mooner.neonjs.interop.JavaPackageObject.install(realm, b) { n -> packageClass(n) } }
                engine.console?.let { c -> realm.enter { dev.mooner.neonjs.ext.ConsoleBuiltins.install(realm, hostConsole(c)) } }
                if (p.exposePrint) realm.enter { installPrint(realm) }
                if (engine.webGlobals) realm.enter { dev.mooner.neonjs.ext.WebGlobals.install(realm, p.maxTimers) }
                if (engine.extensions.isEmpty()) Builtins.omitGlobals(realm)
            }
            if (engine.extensions.isNotEmpty()) {
                for (e in engine.extensions) realm.enter { e.install(realm) }
                Builtins.omitGlobals(realm)
            }
        }
        realm = r!!
        bridge = br!!
        // built-in modules an extension defined resolve without a loader of the host's
        if (dev.mooner.neonjs.vm.Modules.hasBuiltins(realm)) installLoader()
    }

    // ------------------------------------------------------------------ entering

    override fun <R> enter(block: () -> R): R {
        check(!closed) { "context is closed" }
        val ts = Agent.threadState()
        // already in this context on this thread (host code called from its JS calling back): the agent is current and
        // the limits run; only the realm may differ (host code reached from another realm of the agent)
        if (ts.context === this && lock.isHeldByCurrentThread) {
            lock.lock()
            val prevRealm = agent.currentRealm
            agent.currentRealm = realm
            depth++
            try {
                return block()
            } finally {
                depth--
                agent.currentRealm = prevRealm
                left.signalAll()
                lock.unlock()
            }
        }
        acquire()
        val outerContext = ts.context
        val outerAgent = ts.agent
        ts.context = this
        ts.agent = agent
        val prevRealm = agent.currentRealm
        agent.currentRealm = realm
        // The call depth this thread's stack holds, where it is known to hold less than the policy's: counted from the
        // depth of the calls other threads left running under this one (releasing), which are on their stacks.
        val baseDepth = agent.depth
        val outerMaxDepth = agent.maxDepth
        val outerOverflow = agent.overflowDepth
        val fitted = ts.currentDepthLimit()
        agent.maxDepth = if (fitted == Int.MAX_VALUE) agent.config.maxCallDepth
            else minOf(agent.config.maxCallDepth.toLong(), baseDepth.toLong() + fitted).toInt()
        agent.overflowDepth = 0
        try {
            val top = depth == 0
            if (top) agent.startLimits()
            depth++
            try {
                val r = block()
                if (top && engine.autoRunJobs) {
                    try {
                        agent.runJobs()
                    } catch (e: Throwable) {
                        // (a fault in a job ends the evaluation as one in the block does, dropping what is pending)
                        throw if (isEngineFault(e)) EngineFaultException(e) else e
                    }
                }
                return r
            } catch (e: TerminationException) {
                if (top) terminated()
                throw e
            } catch (e: StackOverflowError) {
                // (reaching here without passing a script's catch, which would have made it a TerminationException)
                if (top) terminated()
                throw e
            } catch (e: OutOfMemoryError) {
                if (top) terminated()
                throw e
            } finally {
                depth--
            }
        } finally {
            // the thread's stack ran out under this entry: the next deep recursion on this thread ends at a depth it
            // holds, with a RangeError the script can catch, not with the end of the evaluation again
            val ranOutAt = agent.overflowDepth
            if (ranOutAt != 0 && ranOutAt != VmAgent.UNCOUNTED) ts.stackRanOutAt(ranOutAt - baseDepth)
            agent.overflowDepth = outerOverflow
            agent.maxDepth = outerMaxDepth
            agent.currentRealm = prevRealm
            ts.agent = outerAgent
            ts.context = outerContext
            left.signalAll()
            lock.unlock()
        }
    }

    /**
     * A call ended with a limit's exception or an interrupt ([SandboxPolicy.cancelPendingOnTermination]): what the
     * stopped script left pending is dropped, so that it does not go on in the next call, with a new time window.
     */
    private fun terminated() {
        if (!engine.sandbox.cancelPendingOnTermination) return
        try {
            agent.dropPending()
            (realm.intrinsicsAny["%Timers%"] as? dev.mooner.neonjs.ext.WebGlobals.Timers)?.purge()
        } catch (_: Throwable) {
            // (out of memory still): the exception goes on
        }
    }

    /**
     * Lets other threads call into the context while the calling thread, running JS of it, blocks in host code until
     * they have: a host function waiting for the UI thread to run a JS function, for instance. Without this the wait
     * deadlocks, as the other thread can't enter the context the waiting thread holds.
     *
     * The calls other threads make meanwhile run nested in the JS this thread was running, as if it had made them: they
     * run no pending jobs (the microtasks stay queued for this thread) and count against this thread's limits instead of
     * starting their own. When [block] returns, this thread takes the context back once every call made meanwhile has
     * returned, including those of threads that released it in turn, so they end in the reverse order of their start,
     * as nested calls do.
     *
     * Call it from host code running inside [enter] on the thread holding the context, typically reached through
     * [current]. Throws [IllegalStateException] outside [enter], or when the context was closed meanwhile.
     */
    fun <R> releasing(block: () -> R): R {
        check(lock.isHeldByCurrentThread) { "releasing outside the context" }
        val holds = lock.holdCount
        val realm = agent.currentRealm
        // (the depth limit is this thread's stack's: a thread entering meanwhile sets its own, and may still be in its
        // calls, having let go in turn, when this one goes on)
        val maxDepth = agent.maxDepth
        release(holds, callsRunning = true)
        val result = try {
            block()
        } finally {
            reacquire()
            repeat(holds - 1) { lock.lock() }
            agent.currentRealm = realm
            agent.maxDepth = maxDepth
        }
        check(!closed) { "context is closed" }
        return result
    }

    /** Lets go of the context, [holds] times taken by this thread, recording it for [reacquire]. */
    private fun release(holds: Int, callsRunning: Boolean) {
        released += Release(Thread.currentThread(), callsRunning)
        left.signalAll()
        repeat(holds) { lock.unlock() }
    }

    /**
     * Takes the context back, once for this thread, after [release]. A thread that let go of it later with calls running
     * made them nested in this thread's, in calls made meanwhile: it takes the context back and returns first, so the
     * calls sharing the agent's stack end in the reverse order of their start. Threads that let go between calls, as a
     * waiting event loop does, don't hold anyone up.
     */
    private fun reacquire() {
        val self = Thread.currentThread()
        lock.lock()
        while (true) {
            val index = released.indexOfFirst { it.thread === self }
            if ((index + 1 until released.size).none { released[it].callsRunning }) {
                released.removeAt(index)
                return
            }
            left.awaitUninterruptibly()
        }
    }

    /**
     * Takes the context lock. A thread waits at most the sandbox time limit for another thread's use of the context,
     * so threads waiting on each other (JS blocking on host work that needs the same context) end with a
     * [NeonTimeoutException] instead of a deadlock, and a thread [NeonEngine.Builder.contextWaitLimit] selects at most
     * that limit. Without either the wait is unbounded.
     */
    private fun acquire() {
        if (lock.isHeldByCurrentThread) {
            lock.lock()
            return
        }
        // free (the usual case): taken without computing a wait limit
        if (lock.tryLock()) return
        val limit = waitLimit()
        if (limit <= 0) {
            lock.lock()
            return
        }
        val acquired = try {
            lock.tryLock(limit, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw NeonInterruptedException("interrupted while waiting for the context")
        }
        if (!acquired) throw NeonTimeoutException("context busy on another thread for longer than the time limit ($limit ms)")
    }

    /** The longest the calling thread waits for the context in use by another (milliseconds; 0 without a limit). */
    private fun waitLimit(): Long {
        val sandboxLimit = engine.sandbox.maxExecutionMillis
        val w = engine.contextWaitMillis
        val waitLimit = if (w > 0 && engine.contextWaitAppliesTo.test(Thread.currentThread())) w else 0L
        return when {
            sandboxLimit > 0 && waitLimit > 0 -> minOf(sandboxLimit, waitLimit)
            sandboxLimit > 0 -> sandboxLimit
            else -> waitLimit
        }
    }

    /**
     * Runs [block] translating engine exceptions into [NeonException]s. Nothing else reaches the host from the
     * engine: an exception it did not expect of its own code (a bug) is a [NeonEngineFaultException], made inside
     * the context so that, like a limit, it drops what the evaluation left pending.
     */
    private inline fun <R> guarded(crossinline block: () -> R): R {
        // (outside the translation: using a closed context is the host's error, not the engine's)
        check(!closed) { "context is closed" }
        try {
            return enter {
                try {
                    block()
                } catch (e: Throwable) {
                    throw if (isEngineFault(e)) EngineFaultException(e) else e
                }
            }
        } catch (e: JSException) {
            throw toHostException(e)
        } catch (e: ExecutionTimeoutException) {
            throw NeonTimeoutException(e.message ?: "timeout")
        } catch (e: ResourceLimitException) {
            throw NeonResourceLimitException(e.message ?: "resource limit")
        } catch (e: InterruptedExecutionException) {
            throw NeonInterruptedException(e.message ?: "interrupted")
        } catch (e: HostError) {
            throw e.error
        } catch (e: EngineFaultException) {
            throw NeonEngineFaultException(e.message ?: "internal engine error", e.cause ?: e)
        } catch (e: TerminationException) {
            throw NeonTerminatedException(e.message ?: "terminated", e)
        } catch (e: HostException) {
            throw NeonException("Host exception: ${e.hostCause}", e.hostCause)
        } catch (e: JSSyntaxError) {
            throw NeonSyntaxException(e.message, e.line, e.column, e.sourceName)
        } catch (_: StackOverflowError) {
            // (as a script's catch sees it, Rt.stackOverflow: the evaluation ends)
            throw NeonResourceLimitException("Maximum call stack size exceeded")
        } catch (_: OutOfMemoryError) {
            // (as a script's catch sees it, Rt.catchValue: the evaluation ends, not the host's thread)
            throw NeonResourceLimitException("Out of memory")
        } catch (e: Throwable) {
            // (raised while entering, outside the block and the jobs)
            if (isEngineFault(e)) throw NeonEngineFaultException("Internal engine error: $e", e)
            throw e
        }
    }

    /** Whether [t], reaching the context's boundary, is none of the exceptions the engine raises on purpose. */
    private fun isEngineFault(t: Throwable): Boolean = !(t is JSException || t is TerminationException || t is HostException ||
        t is NeonException || t is JSSyntaxError || t is VirtualMachineError)

    internal fun toHostException(e: JSException): NeonException {
        val v = e.value
        val hostCause = (v as? JSObject)?.let { hostCauseOf(it) }
        val at = (v as? JSErrorObject)?.location ?: e.location
        val ex = if (v is JSErrorObject && isSyntaxError(v)) NeonSyntaxException(e.describe(), at?.line ?: 0, at?.column ?: 0, at?.sourceName)
        else NeonException(e.describe(), hostCause)
        ex.guestValue = NeonValue(this, v)
        // (made text here, outside the evaluation's guard: what fails must not reach the host as an Error)
        ex.jsStack = try {
            e.jsStack
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: StackOverflowError) {
            null
        }
        if (at != null) {
            ex.line = at.line
            ex.column = at.column
            ex.sourceName = at.sourceName
        }
        return ex
    }

    private fun isSyntaxError(v: JSErrorObject): Boolean = v.proto === realm.errorPrototypes[ErrorKind.SYNTAX]

    private fun hostCauseOf(o: JSObject): Throwable? = bridge.hostCauseOf(o)

    /**
     * A host exception as JS catches it: an Error with its message, named after its Java class where the policy shows
     * the class at all (`java.io.IOException`, as GraalJS names it; else `HostError`), which `instanceof` a host class
     * tests ([HostClassObject]), with the exception's methods where the policy allows them
     * ([HostAccess.allowExceptionAccess]).
     */
    /**
     * A host exception's name in JS: its class's name where the policy lets JS use the class (its filter and denied
     * packages included), else that of its nearest superclass JS may use (a non-public exception shows as its public
     * superclass), else `HostError`.
     */
    private fun exceptionName(c: Class<*>, access: HostAccess): String {
        var k: Class<*>? = c
        while (k != null && k != Any::class.java) {
            if (access.isClassAccessible(k)) return k.name
            k = k.superclass
        }
        return "HostError"
    }

    private fun hostErrorToJS(e: HostException, r: Realm): Any? {
        val cause = e.hostCause
        val err = r.newError(ErrorKind.ERROR, cause.message ?: cause.javaClass.simpleName)
        val access = engine.hostAccess
        val shown = access.isInstanceAccessible(cause.javaClass)
        err.defineOwn("name", exceptionName(cause.javaClass, access), Attr.WC)
        err.hostCause = cause
        if (shown && access.allowExceptionAccess) bridge.exposeExceptionMembers(err, cause)
        return err
    }

    // ------------------------------------------------------------------ evaluation

    /** Evaluates script source code in the global scope. */
    @JvmOverloads
    fun eval(code: String, name: String = "<eval>"): NeonValue = guarded {
        NeonValue(this, Evaluator.evaluateScript(realm, code, name))
    }

    /** Runs a pre-compiled script. */
    fun eval(script: NeonScript): NeonValue {
        require(script.engine === engine) { "script was compiled by another engine" }
        return guarded { NeonValue(this, Evaluator.runScript(realm, script.code)) }
    }

    /** The global object. */
    val global: NeonValue get() = NeonValue(this, realm.globalObject)

    private var userLoader: NeonModuleLoader? = null

    /** Installs the loader used for `import` declarations and `import()`. Without one, only host modules resolve. */
    fun setModuleLoader(loader: NeonModuleLoader) {
        userLoader = loader
        installLoader()
    }

    /**
     * Defines an ES module that scripts can import by [specifier] (e.g. `"host:fs"`), with the given named exports
     * (converted to JS; use the key `"default"` for a default export). Host modules take precedence over the built-in
     * modules of extensions (so a host can replace `node:fs`) and over the loader.
     */
    fun defineModule(specifier: String, exports: Map<String, Any?>) = guarded {
        dev.mooner.neonjs.vm.Modules.defineHostModule(realm, specifier, exports.mapValues { bridge.toJS(it.value) })
        installLoader()
    }

    private fun installLoader() {
        dev.mooner.neonjs.vm.Modules.setLoader(realm, object : dev.mooner.neonjs.vm.ModuleLoader {
            override fun resolve(specifier: String, referrerKey: String?): String {
                if (dev.mooner.neonjs.vm.Modules.hostModule(realm, specifier) != null) return specifier
                dev.mooner.neonjs.vm.Modules.builtin(realm, specifier)?.let { return it.name }
                val l = userLoader ?: throw JSException.typeError("Cannot find module '$specifier'")
                return loaderCall(specifier) { l.resolve(specifier, referrerKey) }
            }
            override fun load(key: String, request: dev.mooner.neonjs.compiler.ModuleRequest): dev.mooner.neonjs.vm.ModuleSource {
                dev.mooner.neonjs.vm.Modules.hostModule(realm, key)?.let { ex ->
                    val src = dev.mooner.neonjs.vm.ModuleSource(key, "")
                    src.hostExports = ex
                    src.hostRealm = realm
                    return src
                }
                dev.mooner.neonjs.vm.Modules.builtin(realm, key)?.let { return dev.mooner.neonjs.vm.Modules.builtinSource(realm, it) }
                if (request.type == "bytes") {
                    val bytes = loaderCall(request.specifier) { userLoader?.loadBytes(key) } ?: throw JSException.typeError("Cannot find module '${request.specifier}'")
                    return dev.mooner.neonjs.vm.ModuleSource(key, "").also { it.bytes = bytes }
                }
                val text = loaderCall(request.specifier) { userLoader?.load(key) } ?: throw JSException.typeError("Cannot find module '${request.specifier}'")
                return dev.mooner.neonjs.vm.ModuleSource(key, text)
            }
            override fun importMetaProperties(key: String): Map<String, Any?> = mapOf("url" to key)
        })
    }

    /**
     * Host loader failures become JS TypeErrors (so `import()` rejects instead of a host exception escaping). An
     * `Error` of the loader's own, and a fault under a call it made into a context, go on as a host function's do
     * ([hostThrew]).
     */
    private inline fun <T> loaderCall(specifier: String, block: () -> T): T = try {
        block()
    } catch (e: JSException) {
        throw e
    } catch (e: TerminationException) {
        throw e
    } catch (e: NeonEngineFaultException) {
        throw hostThrew(e)
    } catch (e: RuntimeException) {
        throw JSException.typeError("Cannot load module '$specifier': ${e.message}")
    } catch (e: java.io.IOException) {
        throw JSException.typeError("Cannot load module '$specifier': ${e.message}")
    } catch (t: Throwable) {
        throw hostThrew(t)
    }

    /**
     * Evaluates [code] as an ES module named [name] (its key for resolving relative imports). Returns the module
     * namespace object once evaluation (including top-level await) has completed. Top-level await on host futures
     * waits for them up to [timeoutMillis] (and the sandbox's time limit); a module still pending after that, or
     * waiting on nothing that can settle it, is an error.
     */
    @JvmOverloads
    fun evalModule(code: String, name: String, timeoutMillis: Long = Long.MAX_VALUE): NeonValue = guarded {
        val (rec, p) = dev.mooner.neonjs.vm.Modules.runModule(realm, dev.mooner.neonjs.vm.ModuleSource(name, code))
        pumpUntil(timeoutMillis) { p.state != dev.mooner.neonjs.vm.JSPromise.PENDING }
        when (p.state) {
            dev.mooner.neonjs.vm.JSPromise.REJECTED -> throw JSException(p.result)
            dev.mooner.neonjs.vm.JSPromise.PENDING -> throw NeonException("module evaluation did not complete (pending top-level await)")
            else -> NeonValue(this, dev.mooner.neonjs.vm.Modules.namespaceOf(rec))
        }
    }

    /** Defines (or replaces) a global binding with a host value (converted to JS). */
    operator fun set(name: String, value: Any?) = guarded {
        realm.globalObject.defineOwnProperty(name, PropertyDescriptor.data(bridge.toJS(value), Attr.ALL))
        Unit
    }

    operator fun get(name: String): NeonValue = guarded {
        val g = realm.globalObject
        NeonValue(this, g.get(name, g))
    }

    /** Defines a global function implemented by the host. */
    fun setFunction(name: String, fn: HostFunction) {
        set(name, createFunction(name, fn))
    }

    /** Creates a JS function object backed by a host function (not bound to a global name). */
    fun createFunction(name: String, fn: HostFunction): NeonValue = guarded {
        val f = NativeFunction(realm, name, 0, { _, _, args, _ ->
            val wrapped = Array(args.size) { NeonValue(this, args[it]) }
            try {
                bridge.toJS(fn.call(wrapped))
            } catch (t: Throwable) {
                throw hostThrew(t)
            }
        })
        NeonValue(this, f)
    }

    /**
     * What [t] goes on as, thrown by a callback the host gave the engine (a [HostFunction], the [NeonConsole], the
     * [UncaughtErrorHandler]): the host's own exception, whatever its class, and so never a fault of the engine.
     */
    private fun hostThrew(t: Throwable): Throwable = when (t) {
        // a fault under a call the callback made into a context (a nested eval): still a fault here, not a host
        // exception the script catches
        is NeonEngineFaultException -> EngineFaultException(t.cause ?: t)
        is NeonException -> {
            val gv = t.guestValue
            if (gv != null && gv.context === this) JSException(gv.raw) else HostException(t)
        }
        is JSException, is HostException, is TerminationException -> t
        // a checked exception too (Kotlin and Java lambdas may throw an IOException): a host error, not an internal one
        is Exception -> HostException(t)
        is StackOverflowError -> {
            // (in the host's own code, unless a call it made into JS noted its depth first)
            agent.stackRanOutUncounted()
            t
        }
        is VirtualMachineError -> t
        // the host's own Error (a failed assertion in a callback): not an engine fault; it ends the evaluation and
        // reaches the host as it was thrown
        is Error -> HostError(t)
        else -> HostException(t)
    }

    /** [c] as the engine writes to it: what its write throws is the host's exception ([hostThrew]). */
    private fun hostConsole(c: NeonConsole) = NeonConsole { level, message ->
        try {
            c.write(level, message)
        } catch (t: Throwable) {
            throw hostThrew(t)
        }
    }

    /** Exposes a host class as a global constructor / static namespace (subject to [HostAccess]). */
    fun exposeClass(name: String, cls: Class<*>) = guarded {
        if (!engine.hostAccess.isClassAccessible(cls)) throw NeonException("Host access policy does not allow class ${cls.name}")
        realm.globalObject.defineOwn(name, bridge.classObject(cls), Attr.WC)
    }

    /** Converts a host value into a JS value of this context. */
    fun asValue(host: Any?): NeonValue = guarded { NeonValue(this, bridge.toJS(host)) }

    /** Runs pending Promise jobs (microtasks). */
    fun runJobs() = guarded { agent.runJobs() }

    /**
     * Sets what receives the errors JS leaves uncaught while jobs run, so an event loop can report them and go on: an
     * exception thrown by a task or a microtask (a timer or `queueMicrotask` callback; that job ends, the others still
     * run) and, at the end of each microtask checkpoint, the promises still rejected without a handler. Without one
     * (the default) such an exception ends the call running the jobs ([eval], [runEventLoop]...) with the rest left
     * queued, and rejections go unreported.
     */
    fun setUncaughtErrorHandler(handler: UncaughtErrorHandler?) = guarded {
        agent.uncaught = handler?.let { h ->
            object : Agent.UncaughtSink {
                override fun exception(e: RuntimeException) {
                    val cause = (e as? HostException)?.hostCause ?: e
                    report(if (e is JSException) toHostException(e) else NeonException("Host exception: $cause", cause), false)
                }

                override fun rejection(p: dev.mooner.neonjs.vm.JSPromise) {
                    report(toHostException(JSException(p.result)), true)
                }

                /** (what the handler itself throws is the host's exception, and ends the call running the jobs) */
                private fun report(error: NeonException, rejection: Boolean) {
                    try {
                        h.uncaught(error, rejection)
                    } catch (t: Throwable) {
                        throw hostThrew(t)
                    }
                }
            }
        }
    }

    /**
     * Sets what is told each time an external job is posted — a completion of a host future handed to JS, a fetch or
     * WebSocket event, a timer of the web globals, an Atomics.waitAsync wake-up — on the thread that posts it. It should
     * only arrange for [runEventLoop] with a timeout of 0 to be called on a thread of the host's, which runs the job,
     * so that no thread has to wait in [runEventLoop] for jobs to come. Null removes it.
     */
    fun setExternalJobListener(listener: Runnable?) {
        agent.externalJobListener = listener
    }

    /**
     * Runs pending jobs and waits for external events — completions of host futures handed to JS (they appear as
     * promises), Atomics.waitAsync wake-ups — until nothing is pending. Returns false if work was still pending after
     * [timeoutMillis]. Waiting counts against the sandbox's execution-time limit (unless [SandboxPolicy.limitsPerTask])
     * and can be stopped with [interrupt]. While it waits, other threads can use the context.
     */
    @JvmOverloads
    fun runEventLoop(timeoutMillis: Long = Long.MAX_VALUE): Boolean = guarded { pumpUntil(timeoutMillis, null) }

    /**
     * Runs jobs, waiting for external events while any are pending, until [done] holds (true), nothing more is
     * pending (true without [done], else false) or [timeoutMillis] elapses (false). Call inside [enter].
     */
    internal fun pumpUntil(timeoutMillis: Long, done: (() -> Boolean)?): Boolean {
        val start = System.nanoTime()
        while (true) {
            agent.runJobs()
            if (done != null && done()) return true
            if (!agent.hasPendingExternal()) return done == null
            val elapsed = (System.nanoTime() - start) / 1_000_000
            if (elapsed >= timeoutMillis) return false
            // a wait inside JS (a host function awaiting a promise) keeps the context: its frames are live
            if (depth == 1 && lock.holdCount == 1 && agent.topFrame == null) awaitReleased(timeoutMillis - elapsed)
            else agent.awaitExternal(timeoutMillis - elapsed)
        }
    }

    /**
     * [Agent.awaitExternal] without holding the context, so other threads can evaluate code and call into it
     * meanwhile (and run the tasks that arrive, as their calls run jobs). Their evaluations start their own limits;
     * this thread's are restored afterwards, and an interrupt requested meanwhile ends the wait even if their start
     * cleared it. Called at the top of [enter] only.
     */
    private fun awaitReleased(timeoutMillis: Long) {
        if (agent.interruptRequested) throw InterruptedExecutionException("Execution interrupted")
        val limits = agent.saveLimits()
        // other threads' enter / exit restore the current realm in their own order: an exit may clear it under this one
        // (JS calls set it again, but host code between tasks reads it)
        val realm = agent.currentRealm
        val interrupts = agent.interruptCount
        val deadline = if (agent.config.limitsPerTask) 0L else agent.deadlineNanos
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val maxDepth = agent.maxDepth
        depth = 0
        release(1, callsRunning = false)
        try {
            // another thread may run the last tasks meanwhile: then nothing will be posted
            while (!closed && agent.interruptCount == interrupts && agent.hasPendingExternal()) {
                // differences, not comparisons: end overflows for an unbounded timeout
                val now = System.nanoTime()
                var wait = end - now
                if (deadline != 0L) wait = minOf(wait, deadline - now)
                if (wait <= 0) break
                if (agent.waitForExternal(minOf(wait, Agent.WAIT_SLICE_NANOS))) break
            }
        } finally {
            // not acquire(): its time limit is for threads that may wait on each other, and this one holds nothing; and
            // after any thread that released the context in calls made meanwhile, as releasing does
            reacquire()
            depth = 1
            agent.currentRealm = realm
            agent.maxDepth = maxDepth
            agent.restoreLimits(limits)
        }
        if (agent.interruptCount != interrupts) throw InterruptedExecutionException("Execution interrupted")
        if (deadline != 0L) agent.checkWaitLimits()
    }

    /**
     * Requests termination of the currently running evaluation and of an event loop waiting in the context (callable
     * from any thread).
     */
    fun interrupt() {
        agent.requestInterrupt()
    }

    override fun close() {
        closed = true
        // withdraw pending Atomics.waitAsync waiters (unlink them, cancel their timers) so nothing outlives the context
        agent.closeExternal()
        // and code still waiting for the background compiler
        dev.mooner.neonjs.jit.JitQueue.cancel(agent)
    }

    // ------------------------------------------------------------------ ContextGate

    override fun wrapValue(v: Any?): Any = NeonValue(this, v)
    override fun unwrapValue(v: Any?): Any? = if (v is NeonValue && v.context === this) v.raw else NotFound
    override val valueClass: Class<*> get() = NeonValue::class.java
    override fun rejectionToHost(reason: Any?): Throwable = toHostException(JSException(reason))

    internal fun <R> call(block: () -> R): R = guarded { block() }

    // ------------------------------------------------------------------ Java global

    /**
     * `print` and `printErr`, as GraalJS has them: the arguments converted to strings (`String(x)`: an array's elements,
     * a host object's toString()) and joined by spaces, to the console's log and error levels; nowhere without a console.
     */
    private fun installPrint(realm: Realm) {
        for ((name, level) in listOf("print" to NeonConsole.Level.LOG, "printErr" to NeonConsole.Level.ERROR)) {
            realm.globalObject.defineOwn(name, NativeFunction(realm, name, 0, { _, _, args, _ ->
                val text = args.joinToString(" ") { Ops.toString(it) }
                try {
                    engine.console?.write(level, text)
                } catch (t: Throwable) {
                    throw hostThrew(t)
                }
                Undefined
            }), Attr.WC)
        }
    }

    private fun installJavaGlobal(realm: Realm, bridge: HostBridge) {
        val javaObj = JSObject(realm.objectPrototype)
        javaObj.defineOwn("type", NativeFunction(realm, "type", 1, { _, _, args, _ ->
            val n = Ops.toString(args.arg(0))
            val loader = Thread.currentThread().contextClassLoader ?: javaClass.classLoader
            val cached = typeCache[n]
            if (cached != null && cached.first === loader) cached.second
            else bridge.classObject(lookupClass(n, loader)).also { typeCache[n] = loader to it }
        }), Attr.WC)
        javaObj.defineOwn("from", NativeFunction(realm, "from", 1, { f, _, args, _ ->
            val v = args.arg(0) as? HostObject ?: throw JSException.typeError("Java.from requires a Java array or collection")
            // only what the policy shows as a collection: an opaque object's elements (HostAccess.NONE, a class denied by
            // name, a view not enabled) are not read through here either
            if (!v.info.arrayLike && !v.info.iterable) throw JSException.typeError("Java.from requires a Java array or collection")
            val t = v.target
            val out = ArrayList<Any?>()
            fun add(x: Any?) {
                if (out.size >= HostBridge.MAX_ARRAY_LENGTH) throw JSException.rangeError("Java.from: collection too large")
                out.add(bridge.toJS(x))
                if (out.size and 1023 == 0) f.realm.agent.checkInterrupt()
            }
            when {
                t is Iterable<*> -> for (x in t) add(x)
                t.javaClass.isArray -> for (i in 0 until java.lang.reflect.Array.getLength(t)) add(java.lang.reflect.Array.get(t, i))
                else -> throw JSException.typeError("Java.from requires a Java array or collection")
            }
            JSArray.of(f.realm, out)
        }), Attr.WC)
        javaObj.defineOwn("to", NativeFunction(realm, "to", 2, { _, _, args, _ ->
            // Java.to(jsArray, "int[]" | Java.type(...)) -> Java array or List
            val t: Class<*> = when (val ta = args.arg(1)) {
                is HostClassObject -> ta.cls
                Undefined -> Array<Any>::class.java
                else -> lookupClass(Ops.toString(ta))
            }
            bridge.toJS(bridge.convertTo(args.arg(0), t))
        }), Attr.WC)
        javaObj.defineOwn("extend", NativeFunction(realm, "extend", 1, { _, _, args, _ ->
            // Java.extend(Type..., [impl]): a subclass / implementation whose methods are JS functions
            if (!engine.hostAccess.allowImplementations) throw JSException.typeError("Host access policy does not allow Java.extend")
            val last = args.lastOrNull()
            val classImpl = if (last is JSObject && last !is HostClassObject) last else null
            val typeArgs = if (classImpl != null) args.copyOfRange(0, args.size - 1) else args
            if (typeArgs.isEmpty()) throw JSException.typeError("Java.extend requires at least one Java type")
            val types = typeArgs.map {
                val c = (it as? HostClassObject)?.cls ?: throw JSException.typeError("Java.extend: ${Ops.describe(it)} is not a Java type")
                if (!engine.hostAccess.isClassAccessible(c) || c.isArray || c.isPrimitive) throw JSException.typeError("Java.extend: ${c.name} cannot be extended")
                c
            }
            val adapter = adapterCache.getOrPut(types) { dev.mooner.neonjs.interop.Adapters.generate(types, agent.config.codeDefiner ?: dev.mooner.neonjs.jit.CodeDefiners.default) }
            dev.mooner.neonjs.interop.AdapterClassObject(bridge, adapter, classImpl, types.joinToString("+") { it.simpleName })
        }), Attr.WC)
        javaObj.defineOwn("super", NativeFunction(realm, "super", 1, { _, _, args, _ ->
            val o = args.arg(0) as? HostObject ?: throw JSException.typeError("Java.super requires a Java adapter instance")
            val entry = adapterCache.values.firstOrNull { it.cls.isInstance(o.target) }
                ?: throw JSException.typeError("Java.super requires an instance of a Java.extend adapter")
            dev.mooner.neonjs.interop.AdapterClassObject(bridge, entry, null, entry.cls.simpleName).superOf(o)
        }), Attr.WC)
        javaObj.defineOwn("isJavaObject", NativeFunction(realm, "isJavaObject", 1, { _, _, args, _ -> args.arg(0) is HostObject }), Attr.WC)
        javaObj.defineOwn("isType", NativeFunction(realm, "isType", 1, { _, _, args, _ -> args.arg(0) is HostClassObject }), Attr.WC)
        // the name of a host class (`int[]` for an array type), undefined for anything else, as in GraalJS
        javaObj.defineOwn("typeName", NativeFunction(realm, "typeName", 1, { _, _, args, _ ->
            (args.arg(0) as? HostClassObject)?.cls?.typeName ?: Undefined
        }), Attr.WC)
        realm.globalObject.defineOwn("Java", javaObj, Attr.WC)
    }

    /**
     * Java.type results by class name, with the class loader that resolved them: names resolve through the calling
     * thread's context class loader, which can differ between the threads using the context.
     */
    private val typeCache = HashMap<String, Pair<ClassLoader?, HostClassObject>>()

    /** Adapter classes generated by Java.extend in this context, by extended types. */
    private val adapterCache = HashMap<List<Class<*>>, dev.mooner.neonjs.interop.AdapterClass>()

    /** Resolves a class name for the Java global, applying the lookup filter and the class access policy. */
    /** The class [n] names where JS may load it (as [lookupClass] decides), else null: a package's name, for `java.x`. */
    private fun packageClass(name: String): Class<*>? {
        val n = HostBridge.lookupName(name)
        if (!engine.hostAccess.isLookupAllowed(n)) return null
        val c = try {
            HostBridge.classForName(n, Thread.currentThread().contextClassLoader ?: javaClass.classLoader)
        } catch (_: ClassNotFoundException) {
            return null
        } catch (_: LinkageError) {
            return null
        }
        return c.takeIf { engine.hostAccess.isClassAccessible(it) }
    }

    private fun lookupClass(name: String, loader: ClassLoader? = Thread.currentThread().contextClassLoader ?: javaClass.classLoader): Class<*> {
        val n = HostBridge.lookupName(name)
        if (!engine.hostAccess.isLookupAllowed(n)) throw JSException.typeError("Access to host class $n is not allowed")
        val c = try {
            HostBridge.classForName(n, loader)
        } catch (_: ClassNotFoundException) {
            throw JSException.typeError("Unknown host class $n")
        } catch (_: LinkageError) {
            throw JSException.typeError("Cannot load host class $n")
        }
        if (!engine.hostAccess.isClassAccessible(c)) throw JSException.typeError("Access to host class $n is not allowed")
        return c
    }

    companion object {
        @Suppress("unused") private val keepImports = listOf(Interpreter::class, Frame::class)

        /**
         * The context whose JS the calling thread is running, as host code called from JS sees it, or null outside
         * any: for [releasing] from host functions that don't know their context.
         */
        @JvmStatic fun current(): NeonContext? = Agent.threadState().context as NeonContext?
    }
}
