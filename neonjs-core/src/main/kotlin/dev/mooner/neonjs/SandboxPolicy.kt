package dev.mooner.neonjs

/**
 * Resource and capability limits applied to every context of an engine.
 *
 * Limits are enforced cooperatively by the engine at loop back-edges and calls, so a script cannot block the host
 * indefinitely. Host code always runs unrestricted.
 */
class SandboxPolicy private constructor(b: Builder) {
    /** Wall-clock limit for a single top-level evaluation (eval / call from host), in milliseconds. 0 = unlimited. */
    val maxExecutionMillis: Long = b.maxExecutionMillis
    /** Approximate instruction budget per top-level evaluation. 0 = unlimited. */
    val maxStatements: Long = b.maxStatements
    /** Maximum JS call depth. */
    val maxCallDepth: Int = b.maxCallDepth
    /** Maximum length of a JS string. */
    val maxStringLength: Int = b.maxStringLength
    /**
     * Maximum bytes the evaluating thread may allocate during one top-level evaluation; 0 = unlimited. HotSpot counts
     * the thread's allocations; on ART it is the heap's growth meanwhile (docs/SECURITY.md).
     */
    val maxAllocatedBytes: Long = b.maxAllocatedBytes
    /** Whether `eval` and the Function/GeneratorFunction/AsyncFunction constructors may compile code at runtime. */
    val allowEval: Boolean = b.allowEval
    /** Whether the `Java` global (Java.type etc.) is installed. Requires [HostAccess] permitting class lookup. */
    val exposeJavaGlobal: Boolean = b.exposeJavaGlobal
    /**
     * Whether `Packages` and the package globals `java`, `javax`, `com`, `org` and `edu` are installed, as GraalJS has
     * them: `java.util.ArrayList` is `Java.type('java.util.ArrayList')`. Classes resolve only where [HostAccess] allows
     * their lookup (`allowLookup`); any other name is a package. Off by default.
     */
    val exposeJavaPackages: Boolean = b.exposeJavaPackages
    /**
     * Whether `print(...)` and `printErr(...)` are installed, as GraalJS has them: the arguments as strings, joined by
     * spaces, written to the console's log and error levels (nowhere without a console). Off by default.
     */
    val exposePrint: Boolean = b.exposePrint
    /** Makes Math.random deterministic (seeded) and Date.now return [fixedTimeMillis] when set. */
    val randomSeed: Long? = b.randomSeed
    val fixedTimeMillis: Long? = b.fixedTimeMillis
    /** Default locale for Intl (BCP 47); null = the host's ("en-US" when [Builder.deterministic] is used). */
    val defaultLocale: String? = b.defaultLocale ?: if (b.randomSeed != null) "en-US" else null
    /** Local time zone seen by Date and Temporal.Now; null = the host's (UTC when [Builder.deterministic] is used). */
    val timeZone: java.time.ZoneId? = b.timeZone ?: if (b.randomSeed != null) java.time.ZoneOffset.UTC else null
    /**
     * Most timers (`setTimeout` / `setInterval`, see NeonEngine.Builder.webGlobals) a context may have pending,
     * counted together with its pending `Atomics.waitAsync` waiters and other sources of tasks (host futures awaited,
     * fetches); RangeError beyond.
     */
    val maxTimers: Int = b.maxTimers
    /**
     * Whether a call that ends with a limit's exception or an interrupt drops what the script left pending: its
     * queued jobs, its timers, its `Atomics.waitAsync` waiters and the tasks other APIs scheduled. On by default:
     * otherwise a stopped script goes on in the context's next call (any eval or event loop runs the jobs), with a new
     * time window each time. Off, the context keeps them, as a browser's tab keeps a page's timers.
     */
    val cancelPendingOnTermination: Boolean = b.cancelPendingOnTermination
    /**
     * Whether [maxExecutionMillis], [maxStatements] and [maxAllocatedBytes] apply to each task of the event loop (a
     * timer callback or a host future's completion, with the microtasks it queues) rather than to the whole
     * `runEventLoop` / `await` / `evalModule` call, and waiting for the next task counts against none of them. For
     * scripts serving events for a long time; the call's timeout or `NeonContext.interrupt` then bounds the loop.
     */
    val limitsPerTask: Boolean = b.limitsPerTask
    /**
     * Globals removed from every realm of a context (its own and those `new ShadowRealm()` makes) once everything is
     * installed, as if `delete globalThis[name]` ran first. For APIs untrusted code does not need and a host would
     * rather not audit: [OPTIONAL_GLOBALS] is a set of those. With `Temporal`, `Date.prototype.toTemporalInstant`
     * goes too. Only the names go: an object handed out some other way (by the host, or by another global) stays
     * usable.
     */
    val omittedGlobals: Set<String> = java.util.Collections.unmodifiableSet(LinkedHashSet(b.omittedGlobals))

    class Builder {
        var maxExecutionMillis = 0L
        var maxStatements = 0L
        var maxCallDepth = 3000
        var maxStringLength = (1 shl 30) - 25
        var maxAllocatedBytes = 0L
        var allowEval = true
        var exposeJavaGlobal = false
        var exposeJavaPackages = false
        var exposePrint = false
        var randomSeed: Long? = null
        var fixedTimeMillis: Long? = null
        var timeZone: java.time.ZoneId? = null
        var defaultLocale: String? = null
        var maxTimers = 10_000
        var limitsPerTask = false
        var cancelPendingOnTermination = true
        var omittedGlobals = LinkedHashSet<String>()

        fun maxExecutionTime(millis: Long) = apply { maxExecutionMillis = millis }
        fun maxStatements(n: Long) = apply { maxStatements = n }
        fun maxCallDepth(n: Int) = apply { maxCallDepth = n }
        fun maxStringLength(n: Int) = apply { maxStringLength = n }
        fun maxAllocatedBytes(n: Long) = apply { maxAllocatedBytes = n }
        fun allowEval(b: Boolean) = apply { allowEval = b }
        fun exposeJavaGlobal(b: Boolean) = apply { exposeJavaGlobal = b }
        /** See [SandboxPolicy.exposeJavaPackages]. */
        fun exposeJavaPackages(b: Boolean) = apply { exposeJavaPackages = b }
        /** See [SandboxPolicy.exposePrint]. */
        fun exposePrint(b: Boolean) = apply { exposePrint = b }
        fun deterministic(seed: Long, fixedTime: Long?) = apply { randomSeed = seed; fixedTimeMillis = fixedTime }
        /** Local time zone for scripts (e.g. "UTC", "Asia/Seoul", "+09:00"); hides the host's zone. */
        fun timeZone(id: String) = apply { timeZone = java.time.ZoneId.of(id) }
        /** Default locale for Intl (e.g. "en-US", "ko-KR"); hides the host's locale. */
        fun defaultLocale(tag: String) = apply { defaultLocale = tag }
        /** Caps the pending timers of a context (RangeError beyond); default 10,000. */
        fun maxTimers(n: Int) = apply { require(n >= 0) { "maxTimers must be >= 0" }; maxTimers = n }
        /** Applies the time, instruction and allocation limits to each task of the event loop (default: to each call). */
        fun limitsPerTask(b: Boolean) = apply { limitsPerTask = b }
        /** See [SandboxPolicy.cancelPendingOnTermination]; default true. */
        fun cancelPendingOnTermination(b: Boolean) = apply { cancelPendingOnTermination = b }
        /** See [SandboxPolicy.omittedGlobals]. */
        fun omitGlobals(vararg names: String) = apply { omittedGlobals.addAll(names) }
        /** See [SandboxPolicy.omittedGlobals]. */
        fun omitGlobals(names: Collection<String>) = apply { omittedGlobals.addAll(names) }
        /**
         * Limits for small untrusted widgets: 500 ms per evaluation, a call depth of 1,000, strings of up to 1 Mi
         * characters, 64 MB allocated per evaluation, 64 timers, and the [OPTIONAL_GLOBALS] removed. Each can be
         * changed after.
         */
        fun widgetProfile() = apply {
            maxExecutionTime(500)
            maxCallDepth(1000)
            maxStringLength(1 shl 20)
            maxAllocatedBytes(64L shl 20)
            maxTimers(64)
            omitGlobals(OPTIONAL_GLOBALS)
        }
        fun build() = SandboxPolicy(this)
    }

    companion object {
        /** No limits (trusted code). */
        @JvmField val UNRESTRICTED: SandboxPolicy = Builder().build()

        /** Reasonable defaults for untrusted code: 5s, depth 1000, no eval, no Java global. */
        @JvmField val STRICT: SandboxPolicy = Builder().maxExecutionTime(5000).maxCallDepth(1000).allowEval(false).build()

        @JvmStatic fun builder() = Builder()

        /**
         * Globals most untrusted scripts never use that each widen what the engine exposes: a realm factory, shared
         * memory and blocking waits, observable garbage collection, and Temporal's large surface.
         */
        @JvmField val OPTIONAL_GLOBALS: Set<String> = java.util.Collections.unmodifiableSet(
            linkedSetOf("ShadowRealm", "SharedArrayBuffer", "Atomics", "WeakRef", "FinalizationRegistry", "Temporal"))
    }
}
