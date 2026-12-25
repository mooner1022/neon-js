package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

class Secret {
    @JvmField val password = "hunter2"
    fun reveal() = password
}

private fun secretFn(s: String) = "fn $s"

class Swallower {
    /** Badly behaved host code: swallows every runtime exception thrown by the callback. */
    fun run(r: Runnable) {
        try {
            r.run()
        } catch (_: RuntimeException) {
            // ignored
        }
    }
}

/** Host code that runs [work] on another thread and blocks until it is done. */
class OtherThread(private val pool: java.util.concurrent.ExecutorService, private val work: () -> Any?) {
    @Volatile var failure: Throwable? = null

    fun run() {
        try {
            pool.submit(java.util.concurrent.Callable { work() }).get()
        } catch (e: java.util.concurrent.ExecutionException) {
            failure = e.cause
        }
    }
}

/** A base class for Java.extend whose members the policies below hide. */
open class Guarded @HostExport constructor() {
    constructor(@Suppress("UNUSED_PARAMETER") tag: String) : this()
    @HostExport open fun hello() = "hello"
    protected open fun protectedSecret() = "protected"
    open fun filteredOut() = "filtered"
    open fun notExported() = "not exported"
}

/** An interface an embedder denies, and the ways a class may implement it. */
interface Danger { fun secret(): String }
interface SubDanger : Danger
open class DangerBase : Danger { override fun secret() = "base" }
class DangerSub : DangerBase()
class DangerOverride : DangerBase() { override fun secret() = "override" }
class DangerViaSub : SubDanger { override fun secret() = "via sub-interface" }

object InitFlags { @JvmField @Volatile var ran = false }

/** A class whose static initializer has an effect: it must not run for a lookup the policy refuses. */
class InitProbe {
    companion object {
        init {
            InitFlags.ran = true
        }
    }
}

/** A host object whose method calls back into the context, as a host function may. */
class NestedRunner(private val c: NeonContext) {
    fun run(code: String): String = c.eval(code).toString()
}

/** A host List whose reads fail, as a lazy one's do once its source is closed. */
class FailingList : java.util.AbstractList<Int>() {
    override val size: Int get() = 3
    override fun get(index: Int): Int = throw IllegalStateException("list closed")
}

class SecurityTest {
    private fun ctx(policy: SandboxPolicy = SandboxPolicy.STRICT, access: HostAccess = HostAccess.ALL, mode: ExecutionMode = ExecutionMode.INTERPRETER) =
        NeonEngine.builder().sandbox(policy).hostAccess(access).executionMode(mode).build().newContext()

    /** Found by the Test262 mutation fuzzer: built-in loops over huge array-likes that call no JS must still stop. */
    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun builtinLoopsOverHugeArrayLikesAreInterruptible() {
        val policy = SandboxPolicy.builder().maxExecutionTime(300).build()
        val cases = listOf(
            "Array.prototype.indexOf.call({ length: 2 ** 53 - 1 }, 1)",
            "Array.prototype.some.call({ 0: 11, length: 'Infinity' }, v => v > 65535)",
            "Array.prototype.reduceRight.call({ length: 2 ** 53 - 1, [2 ** 53 - 2]: 1 }, (a, b) => a)",
            "Array.prototype.join.call({ length: 2 ** 53 - 1 }, '')",
            "Array(2 ** 32 - 1).sort()",
            "JSON.stringify({}, new Proxy([], { get: (t, k) => k === 'length' ? 2 ** 32 - 1 : undefined }))",
            "String.raw({ raw: { length: 2 ** 53 - 1 } })",
            "var re = /a/; re.exec = function () { if (this.done) return null; this.done = true; return { length: 2 ** 53 - 1, 0: 'a', index: 0 } }; 'a'.replace(re, 'b')",
        )
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.COMPILED)) for (code in cases) ctx(policy, mode = mode).use { c ->
            val start = System.nanoTime()
            assertThrows<NeonTerminatedException>("$mode: $code") { c.eval(code) }
            assertTrue(System.nanoTime() - start < 10_000_000_000L, "$mode: stopped late: $code")
        }
    }

    /**
     * Found by the red-team sandbox: built-in loops that call no JS (a sort in the default order of long strings, a
     * typed array's join or scan) ran past every limit. Each must check them: under an instruction budget no check
     * passes, the operation is stopped where the setup alone (no loop, few calls) completes.
     */
    @Test
    fun builtinLoopsCallingNoJsCheckTheLimits() {
        val policy = SandboxPolicy.builder().maxStatements(100).build()
        val cases = listOf(
            // (fewer elements than the collecting loop checks for, more comparisons than the sort does)
            "var a = 'x'.repeat(1000).split('')" to "a.sort()",
            "var a = 'x'.repeat(1000).split('')" to "a.toSorted()",
            "var s = 'a'.repeat(5000)" to "s.replaceAll('a', 'bb')",
            "var t = new Uint8Array(5000)" to "t.join()",
            "var t = new Uint8Array(5000)" to "t.toLocaleString()",
            "var t = new Uint8Array(200000)" to "t.indexOf(1)",
            "var t = new Uint8Array(200000)" to "t.lastIndexOf(1)",
            "var t = new Uint8Array(200000)" to "t.includes(1)",
        )
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.COMPILED)) for ((setup, op) in cases) {
            ctx(policy, mode = mode).use { c -> c.eval(setup) }
            ctx(policy, mode = mode).use { c -> assertThrows<NeonResourceLimitException>("$mode: $op") { c.eval("$setup; $op") } }
        }
    }

    @Test
    fun outOfMemoryEndsTheEvaluation() {
        ctx().use { c ->
            c.setFunction("oom") { throw OutOfMemoryError("test") }
            assertThrows<NeonResourceLimitException> { c.eval("oom()") }
            assertEquals(2, c.eval("1 + 1").asInt())
        }
    }

    /** Inputs found by the fuzzer that used to fail with engine-internal exceptions. */
    @Test
    fun fuzzerRegressions() {
        ctx().use { c ->
            assertThrows<NeonSyntaxException> { c.eval($$"$v/[@@]/v;") }
            assertThrows<NeonSyntaxException> { c.eval("@ 1 class C {}") }
            assertEquals(2, c.eval("1 + 1").asInt())
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun deeplyNestedSourceDoesNotCrash() {
        ctx().use { c ->
            val deep = "(".repeat(100_000) + "1" + ")".repeat(100_000)
            val e = assertThrows<NeonException> { c.eval(deep) }
            assertTrue(e.message!!.contains("stack", ignoreCase = true) || e.message!!.contains("Syntax"), e.message)
            val arrays = "[".repeat(100_000) + "]".repeat(100_000)
            assertThrows<NeonException> { c.eval(arrays) }
            // the context is still usable
            assertEquals(2, c.eval("1 + 1").asInt())
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun waitAsyncTimeoutsResolveOnTheOwningContext() {
        ctx().use { c ->
            c.eval("var r = 'pending'; Atomics.waitAsync(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 20).value.then(v => { r = v })")
            assertEquals(1, c.agent.externalSourceCount)
            // the timer thread only posts the timeout job: nothing ran until the context drains its jobs again
            Thread.sleep(100)
            assertEquals("pending", c.eval("r").asString())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (c.agent.externalSourceCount > 0 && System.nanoTime() < deadline) {
                Thread.sleep(10)
                c.runJobs()
            }
            assertEquals("timed-out", c.eval("r").asString())
            assertEquals(0, c.agent.externalSourceCount)
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun waitAsyncWaitersAreCappedAndWithdrawnOnClose() {
        val c = ctx()
        val r = c.eval("var ia = new Int32Array(new SharedArrayBuffer(8)); var n = 0;" +
            "try { for (;;) { Atomics.waitAsync(ia, 0, 0, 1e7); n++ } } catch (e) { e.name + ' ' + n }").asString()
        assertEquals("RangeError 10000", r)
        assertEquals(10_000, c.agent.externalSourceCount)
        c.close()
        assertEquals(0, c.agent.externalSourceCount)
        assertFalse(c.agent.hasPendingExternal())
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun runawayRecursionInsideJsIsCatchable() {
        ctx().use { c ->
            assertEquals("RangeError", c.eval("function f(){ return f() } try { f() } catch (e) { e.name }").asString())
            assertEquals("RangeError", c.eval("var o = {}; o.toString = function () { return String(this) }; try { String(o) } catch (e) { e.name }").asString())
            assertEquals("ok", c.eval("var a = []; a[0] = a; try { JSON.stringify(a) } catch (e) { 'ok' }").asString())
        }
    }

    /** Runs [block] on a new thread with a stack of [stackBytes], and returns what it returned. */
    private fun <R> onThread(stackBytes: Long, block: () -> R): R {
        var result: Result<R>? = null
        val t = Thread(null, { result = runCatching(block) }, "small-stack", stackBytes)
        t.start()
        t.join()
        return result!!.getOrThrow()
    }

    /** How evaluating [code] ends: what it returned, or a resource limit's message. */
    private fun ending(c: NeonContext, code: String): String =
        try { "returned " + c.eval(code).asString() } catch (e: NeonResourceLimitException) { e.message!! } catch (e: NeonException) { "other: $e" }

    private val overflow = "Maximum call stack size exceeded"
    private val deepPolicy = SandboxPolicy.builder().maxCallDepth(10_000_000).maxExecutionTime(20_000).build()

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun runningOutOfTheThreadsStackEndsTheEvaluation() {
        // the thread's stack runs out before maxCallDepth: no RangeError for the script to catch, but the end of the
        // evaluation, from wherever in native code it ran out; the context stays usable. (A thread for each: the
        // next deep recursion on the same thread ends at a depth its stack holds.)
        for (code in listOf(
            "function f() { return f() + 1 } try { f() } catch (e) { 'caught' }",
            "var o = { get x() { return this.x } }; try { o.x } catch (e) { 'caught' } finally { 'finally' }",
            "var a = []; for (var i = 0; i < 1e6; i++) a = [a]; try { a.join() } catch (e) { 'caught' }",
            "async function g() { return g() } g().catch(e => globalThis.r = 'caught'); 'returned'",
        )) {
            val results = onThread(512L * 1024) {
                ctx(deepPolicy).use { c -> listOf(ending(c, code), c.eval("String(1 + 1)").asString()) }
            }
            assertEquals(listOf(overflow, "2"), results, code)
        }
        val compiled = onThread(512L * 1024) {
            try {
                NeonEngine.builder().build().compile("(".repeat(1_000_000) + "1" + ")".repeat(1_000_000))
                "compiled"
            } catch (e: NeonResourceLimitException) {
                e.message!!
            }
        }
        assertEquals(overflow, compiled)
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun runningOutOfTheThreadsStackDropsPendingJobs() {
        // as other terminations do, whether the overflow passed a script's catch on its way out or not
        for (call in listOf("f()", "try { f() } catch (e) {}")) {
            val results = onThread(512L * 1024) {
                ctx(deepPolicy).use { c ->
                    val first = ending(c, "Promise.resolve().then(() => { globalThis.ran = true }); function f() { return f() + 1 } $call")
                    c.eval("1")
                    listOf(first, c.eval("String(globalThis.ran)").asString())
                }
            }
            assertEquals(listOf(overflow, "undefined"), results, call)
        }
    }

    /**
     * Runs [code], a recursion with no end, with [run] until it ends in the RangeError its script catches, and returns
     * that ending. The stack may run out a few times first: what a call takes of it changes as the JVM compiles the
     * engine's code (the same recursion ran out at 2,700 calls in a JVM just started and at 930 moments later), and
     * differs from one kind of call to another. Each time it must lower the thread's limit, or the answer says so.
     */
    private fun untilCaught(code: String, run: (String) -> String): String {
        val state = dev.mooner.neonjs.runtime.Agent.state.get()
        repeat(6) {
            val limit = state.depthLimit
            val end = run(code)
            if (end != overflow) return end
            if (state.depthLimit >= limit) return "the stack ran out and the thread's limit stayed $limit"
        }
        return "the stack ran out 6 times"
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun aThreadWhoseStackRanOutIsHeldToADepthItHolds() {
        // the first recursion with no end on a small thread ends its evaluation and sets the thread a limit; from
        // then on a recursion, of whatever kind and in whatever context, ends at a depth the stack was seen to hold,
        // with the RangeError a script catches, once the limit has come down to what its calls take (untilCaught).
        // (2 MB: a stack that ran out under fewer than 64 calls sets no limit, and 512 KB holds no more than that of the
        // calls that take the most)
        val recursion = "function f() { return f() + 1 } try { f() } catch (e) { 'caught ' + e.name }"
        val caught = "returned caught RangeError"
        val results = onThread(2L shl 20) {
            val out = ArrayList<String>()
            ctx(deepPolicy).use { c -> out += ending(c, recursion) }
            out += if (dev.mooner.neonjs.runtime.Agent.state.get().depthLimit in 32 until 100_000) "fitted" else "not fitted"
            for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.COMPILED)) for (code in listOf(
                recursion,
                "var o = { get x() { return this.x } }; try { o.x } catch (e) { 'caught ' + e.name }",
                "var p = new Proxy({}, { get(t, k, r) { return r[k] } }); try { p.x } catch (e) { 'caught ' + e.name }",
                "function g() { return 'a'.replace(/a/, g) } try { g() } catch (e) { 'caught ' + e.name }",
                "var a = []; for (var i = 0; i < 1e5; i++) a = [a]; try { a.join() } catch (e) { 'caught ' + e.name }",
            )) {
                out += untilCaught(code) { ctx(deepPolicy, mode = mode).use { c -> ending(c, it) } }
            }
            // (and calls well within it go on as before)
            ctx(deepPolicy).use { c -> out += ending(c, "function h(n) { return n ? h(n - 1) + 1 : 0 } String(h(30))") }
            out
        }
        assertEquals(listOf(overflow, "fitted") + List(10) { caught } + "returned 30", results)
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun theDepthAThreadIsHeldToIsItsOwnAndIsForgotten() {
        val policy = SandboxPolicy.builder().maxCallDepth(4000).maxExecutionTime(20_000).build()
        val recursion = "function f() { return f() + 1 } try { f() } catch (e) { 'caught ' + e.name }"
        val counting = "var n = 0; function f() { n++; return f() + 1 } try { f() } catch (e) { String(n) }"
        val caught = "returned caught RangeError"
        ctx(policy).use { c ->
            // a small thread's stack runs out in the context; a thread with room then gets the policy's depth in it
            assertEquals(listOf(overflow, caught), onThread(512L * 1024) { listOf(ending(c, recursion), untilCaught(recursion) { ending(c, it) }) })
            assertEquals("returned 3999", onThread(64L shl 20) { ending(c, counting) })
        }
        // the limit lasts Agent.depthFitNanos: once that passed, the next recursion measures the stack again
        val agentClass = dev.mooner.neonjs.runtime.Agent
        val saved = agentClass.depthFitNanos
        try {
            val results = onThread(512L * 1024) {
                val out = ArrayList<String>()
                ctx(deepPolicy).use { c ->
                    out += ending(c, recursion)
                    out += untilCaught(recursion) { ending(c, it) }
                    agentClass.depthFitNanos = 0
                    out += ending(c, recursion)
                }
                out
            }
            assertEquals(listOf(overflow, caught, overflow), results)
        } finally {
            agentClass.depthFitNanos = saved
        }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun runningOutOfStackInTheParserOrTheHostSaysNothingOfTheCallDepth() {
        // text nested too deep for the parser, the host's own recursion: the stack ran out in code that counts no
        // depth, at whatever depth the calls above it were
        val results = onThread(1L shl 20) {
            val out = ArrayList<String>()
            for (code in listOf(
                "function f(n) { return n ? f(n - 1) : eval('('.repeat(1e5) + '1' + ')'.repeat(1e5)) } f(100)",
                "function f(n) { return n ? f(n - 1) : new Function('return ' + '['.repeat(1e5) + ']'.repeat(1e5)) } f(100)",
                "function f(n) { return n ? f(n - 1) : recurse() } f(100)",
            )) {
                ctx(deepPolicy).use { c ->
                    c.setFunction("recurse") { hostRecursion(0) }
                    out += ending(c, code)
                }
                out += if (dev.mooner.neonjs.runtime.Agent.state.get().depthLimit == Int.MAX_VALUE) "not fitted" else "fitted"
            }
            out
        }
        assertEquals(List(3) { listOf(overflow, "not fitted") }.flatten(), results)
    }

    private fun hostRecursion(n: Int): Int = if (n < 0) 0 else hostRecursion(n + 1) + 1

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun nestingInNativeCodeIsALevelOfTheCallDepth() {
        // values nested deeper than the call depth, walked by natives with no call of a JS function on the way: a
        // RangeError at the call depth, whatever the thread's stack holds
        val policy = SandboxPolicy.builder().maxCallDepth(400).maxExecutionTime(20_000).allowEval(true).build()
        val nested = "var a = [1]; for (var i = 0; i < 2000; i++) a = [a]; "
        NeonEngine.builder().sandbox(policy).webGlobals(true).build().newContext().use { c ->
            for (code in listOf(
                nested + "a.join()",
                nested + "String(a)",
                nested + "a + ''",
                nested + "a.toLocaleString()",
                nested + "a.flat(Infinity)",
                nested + "JSON.stringify(a)",
                nested + "structuredClone(a)",
                "var o = {}; for (var i = 0; i < 2000; i++) o = { o }; JSON.stringify(o)",
                "JSON.parse('['.repeat(2000) + ']'.repeat(2000))",
                "JSON.parse('{\"a\":'.repeat(2000) + '1' + '}'.repeat(2000))",
                "JSON.parse('['.repeat(2000) + ']'.repeat(2000), (k, v) => v)",
                "var f = function () { return 1 }; for (var i = 0; i < 2000; i++) f = f.bind(null); f()",
                "var f = function () {}; for (var i = 0; i < 2000; i++) f = f.bind(null); new f()",
                "var it = [1, 2].values(); for (var i = 0; i < 2000; i++) it = it.take(5); it.next()",
                "var p = {}; for (var i = 0; i < 2000; i++) p = new Proxy(p, {}); p.x",
            )) {
                assertEquals("RangeError: Maximum call stack size exceeded", c.eval("try { $code; 'no error' } catch (e) { e.name + ': ' + e.message }").asString(), code)
            }
            // and nesting within the depth is as before
            assertEquals("300,1", c.eval("var b = [1]; for (var i = 0; i < 300; i++) b = [b]; [JSON.parse(JSON.stringify(b)).flat(Infinity).length + 299, String(b)].join()").asString())
        }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun theEnginesThreadsHoldTheCallDepth() {
        assertEquals((1L shl 20) + 3000 * 8192L, NeonEngine.create().threadStackSize)
        assertEquals((1L shl 20) + 1000 * 8192L, NeonEngine.stackSizeFor(1000))
        assertEquals(256L shl 20, NeonEngine.stackSizeFor(Int.MAX_VALUE))
        val engine = NeonEngine.builder().sandbox(SandboxPolicy.builder().maxExecutionTime(20_000).build()).build()
        val results = java.util.concurrent.CopyOnWriteArrayList<String>()
        val t = engine.newThread("js") {
            for (code in listOf(
                "function f() { n++; return f() + 1 }; f()",
                "var o = { get x() { n++; return this.x } }; o.x",
                "var p = new Proxy({}, { get(t, k, r) { n++; return r[k] } }); p.x",
                "var o = { [Symbol.toPrimitive]() { n++; return +o } }; +o",
                "function g() { n++; return 'a'.replace(/a/, g) } g()",
                "function g() { n++; return JSON.parse('[1]', g) } g()",
                "function* g() { n++; yield* g() } g().next()",
            )) {
                engine.newContext().use { c -> results += ending(c, "var n = 0; try { $code } catch (e) { e.name + ' at ' + (n >= 1500) }") }
            }
            results += if (dev.mooner.neonjs.runtime.Agent.state.get().depthLimit == Int.MAX_VALUE) "not fitted" else "fitted"
        }
        t.start()
        t.join()
        assertEquals(List(7) { "returned RangeError at true" } + "not fitted", results.toList())
        val pooled = java.util.concurrent.Executors.newSingleThreadExecutor(engine.threadFactory("js-pool"))
        try {
            assertEquals("js-pool-1 true", pooled.submit<String> { Thread.currentThread().name + " " + Thread.currentThread().isDaemon }.get())
        } finally {
            pooled.shutdown()
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun anEngineBugEndsTheEvaluationAsAnEngineFault() {
        // `bug()` stands for a bug of the engine's own code: an exception it does not expect, as the
        // IllegalArgumentException of `new Uint8Array(a)` with a length of 2^32 - 1 was
        val bug = NeonExtension { realm ->
            realm.globalObject.defineOwn("bug", dev.mooner.neonjs.runtime.NativeFunction(realm, "bug", 0, { _, _, _, _ ->
                throw IndexOutOfBoundsException("Index 3 out of bounds for length 2")
            }), dev.mooner.neonjs.runtime.Attr.WC)
        }
        NeonEngine.builder().hostAccess(HostAccess.ALL).console(null).extension(bug).build().newContext().use { c ->
            c.setFunction("run") { args -> c.eval(args[0].asString()) }
            c["runner"] = NestedRunner(c)
            c.setModuleLoader(object : NeonModuleLoader {
                override fun resolve(specifier: String, referrer: String?): String = specifier
                override fun load(key: String): String? = c.eval("bug()").asString()
            })
            for (code in listOf(
                "bug()",
                "try { bug() } catch (e) { 'caught' } finally { 'finally' }",
                // in a job, after the block: it drops what is pending, as a fault in the block does
                "Promise.resolve().then(() => bug()); Promise.resolve().then(() => { globalThis.ran = true }); 'queued'",
                // through a ShadowRealm's wrapped functions, which make only what a script could catch a TypeError
                "var w = new ShadowRealm().evaluate('(f) => f()'); try { w(bug) } catch (e) { String(e) }",
                // under a call a host function, or a host object's method, made back into the context: the fault it
                // gets from that call and throws on is still a fault, not a host exception the script catches
                "run('bug()')",
                "Promise.resolve().then(() => { globalThis.ranNested = true }); try { run('bug()') } catch (e) { String(e) }",
                "try { run(\"run('bug()')\") } catch (e) { String(e) }",
                "runner.run('bug()')",
                "try { runner.run('bug()') } catch (e) { String(e) }",
                // no script runs after it: an iterator a built-in was reading is not closed, as it is not for a limit
                "var it = { [Symbol.iterator]() { return { next() { return { done: false, value: 1 } }, return() { globalThis.closed = true; return {} } } } }; " +
                    "try { Array.from(it, bug) } catch (e) { String(e) }",
                // nor are the resources left to dispose of disposed of
                "var s = new DisposableStack(); s.defer(() => { globalThis.disposed = true }); s.defer(bug); try { s.dispose() } catch (e) { String(e) }",
                // under a call the module loader made back into the context: not the TypeError its exceptions are
                "import('m').catch(e => { globalThis.importCaught = String(e) }); 0",
            )) {
                val e = assertThrows<NeonEngineFaultException>(code) { c.eval(code) }
                assertTrue(e.cause is IndexOutOfBoundsException, code)
                assertTrue(e.isTermination)
            }
            c.eval("1")
            assertEquals("undefined", c.eval("String(globalThis.ran)").asString())
            assertEquals("undefined", c.eval("String(globalThis.ranNested)").asString())
            assertEquals("undefined", c.eval("String(globalThis.closed)").asString())
            assertEquals("undefined", c.eval("String(globalThis.disposed)").asString())
            assertEquals("undefined", c.eval("String(globalThis.importCaught)").asString())
            // (what a script could catch from such a call, it still catches)
            assertEquals("TypeError: x", c.eval("try { run('throw new TypeError(\"x\")') } catch (e) { String(e) }").asString())
            assertEquals("dev.mooner.neonjs.NeonException: TypeError: x",
                c.eval("try { runner.run('throw new TypeError(\"x\")') } catch (e) { String(e) }").asString())
            assertEquals(2, c.eval("1 + 1").asInt())
            // a host function failing in a promise reaction rejects its promise, as it throws in a catch clause
            c.setFunction("read") { throw java.io.IOException("no file") }
            c.eval("globalThis.r = 'pending'; Promise.resolve().then(() => read()).catch(e => { r = String(e) })")
            assertEquals("java.io.IOException: no file", c.eval("r").asString())
            // an Error of the host's own function (a failed assertion in a callback) is not an engine fault: the host
            // gets it as it was thrown
            val failed = AssertionError("expected 1")
            c.setFunction("check") { throw failed }
            for (code in listOf("check()", "try { check() } catch (e) { 'caught' }", "Promise.resolve().then(() => check()); 'queued'")) {
                assertSame(failed, assertThrows<AssertionError>(code) { c.eval(code) }, code)
            }
            assertEquals("TypeError: Wrapped function threw an exception",
                c.eval("var w = new ShadowRealm().evaluate('(f) => f()'); try { w(() => { throw 1 }) } catch (e) { String(e) }").asString())
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun whatTheHostsOwnCodeThrowsIsNotAnEngineFault() {
        // the console, the uncaught error handler and a host collection are the host's code, as a host function is:
        // what they throw is a host exception, which a script can catch and the host gets with its own as the cause
        fun assertHostException(c: NeonContext, code: String) {
            val e = assertThrows<NeonException>(code) { c.eval(code) }
            assertFalse(e.isTermination, code)
            assertTrue(e.cause is IllegalStateException, "$code: ${e.cause}")
        }
        val console = NeonConsole { _, _ -> throw IllegalStateException("console closed") }
        val policy = SandboxPolicy.builder().exposePrint(true).build()
        NeonEngine.builder().hostAccess(HostAccess.ALL).sandbox(policy).console(console).webGlobals(true).build().newContext().use { c ->
            assertEquals("java.lang.IllegalStateException: console closed", c.eval("try { console.log(1); 'no throw' } catch (e) { String(e) }").asString())
            assertHostException(c, "console.log(1)")
            assertEquals("java.lang.IllegalStateException: console closed", c.eval("try { print(1); 'no throw' } catch (e) { String(e) }").asString())
            c["list"] = FailingList()
            c["items"] = Iterable { object : Iterator<Int> {
                override fun hasNext() = true
                override fun next(): Int = throw IllegalStateException("source closed")
            } }
            c["map"] = object : java.util.AbstractMap<String, Int>() {
                override val entries: MutableSet<MutableMap.MutableEntry<String, Int>> get() = throw IllegalStateException("map closed")
            }
            for (code in listOf("list[0]", "for (const x of list) {}", "[...items]", "Object.keys(map)")) {
                val caught = c.eval("try { $code; 'no throw' } catch (e) { String(e) }").asString()
                assertTrue(caught.startsWith("java.lang.IllegalStateException: "), "$code: $caught")
                assertHostException(c, code)
            }
            // (the handler's own failure ends the call running the jobs, as an uncaught error does without a handler)
            c.setUncaughtErrorHandler { _, _ -> throw IllegalStateException("handler failed") }
            assertHostException(c, "Promise.reject(1); 0")
            assertHostException(c, "queueMicrotask(() => { throw 1 }); 0")
            c.setUncaughtErrorHandler(null)
            // the module loader's exceptions are TypeErrors, as before; its Error is the host's, as a host function's is
            val failed = AssertionError("expected a module")
            c.setModuleLoader(object : NeonModuleLoader {
                override fun resolve(specifier: String, referrer: String?): String = if (specifier == "e") throw failed else throw IllegalStateException("no such module")
                override fun load(key: String): String? = null
            })
            c.eval("globalThis.r = 'pending'; import('x').catch(e => { r = String(e) })")
            assertEquals("TypeError: Cannot load module 'x': no such module", c.eval("r").asString())
            val code = "import('e').catch(e => { r = 'caught' }); 0"
            assertSame(failed, assertThrows<AssertionError>(code) { c.eval(code) })
            assertEquals(2, c.eval("1 + 1").asInt())
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun hugeAllocationsAreRejected() {
        val p = SandboxPolicy.builder().maxStringLength(10_000_000).maxExecutionTime(5000).build()
        ctx(p).use { c ->
            assertEquals("RangeError", c.eval("try { 'x'.repeat(2 ** 31) } catch (e) { e.name }").asString())
            assertEquals("RangeError", c.eval("try { 'abc'.padEnd(2 ** 40) } catch (e) { e.name }").asString())
            assertEquals("RangeError", c.eval("try { new Array(2 ** 32) } catch (e) { e.name }").asString())
            assertEquals("RangeError", c.eval("try { var s = 'ab'; while (true) s = s + s } catch (e) { e.name }").asString())
            assertEquals("RangeError", c.eval("try { Array(1e6).join('x'.repeat(100)) } catch (e) { e.name }").asString())
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun arrayLengthsPastIntMaxAreRangeErrors() {
        // these made a Java list or array of 2^32 - 1 elements: an IllegalArgumentException reached the host
        ctx(SandboxPolicy.builder().maxExecutionTime(5000).build()).use { c ->
            for (code in listOf("new Uint8Array(a)", "Float64Array.from(a)", "[...a]", "Math.max(...a)")) {
                assertEquals("RangeError", c.eval("var a = []; a.length = 2 ** 32 - 1; try { $code; 'no error' } catch (e) { e.name }").asString(), code)
            }
            assertEquals("3,0,1", c.eval("var b = [1, , 3]; [...new Uint8Array(b).reverse()].join()").asString())
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun allocationBudget() {
        val p = SandboxPolicy.builder().maxAllocatedBytes(64L * 1024 * 1024).build()
        ctx(p).use { c ->
            assertThrows<NeonResourceLimitException> { c.eval("var keep = []; for (;;) keep.push({a: 1, b: [1, 2, 3]})") }
        }
    }

    @Test
    fun contextsDoNotShareMutableState() {
        val engine = NeonEngine.builder().build()
        val a = engine.newContext()
        val b = engine.newContext()
        a.eval("Object.prototype.polluted = 1; Array.prototype.push = null; JSON.parse = () => 'evil'")
        assertEquals("undefined", b.eval("typeof ({}).polluted").asString())
        assertEquals(1, b.eval("[].push(1)").asInt())
        assertEquals(1, b.eval("JSON.parse('1')").asInt())
    }

    @Test
    fun hostReflectionIsUnreachable() {
        ctx(SandboxPolicy.UNRESTRICTED).use { c ->
            c["s"] = Secret()
            assertEquals("hunter2", c.eval("s.reveal()").asString())
            for (expr in listOf("s.getClass", "s.class", "s.wait", "s.notify", "s.constructor.constructor('return 1').getClass")) {
                assertEquals("undefined", c.eval("try { typeof $expr } catch (e) { 'undefined' }").asString(), expr)
            }
            // Function constructor reached through host objects is the JS one, still governed by policy
            assertEquals("function", c.eval("typeof s.constructor").asString())
            assertEquals("undefined", c.eval("typeof Java").asString())
            assertEquals("undefined", c.eval("typeof Packages").asString())
        }
    }

    @Test
    fun noHostAccessMeansOpaque() {
        ctx(access = HostAccess.NONE).use { c ->
            c["s"] = Secret()
            assertEquals("undefined", c.eval("typeof s.reveal").asString())
            assertEquals("undefined", c.eval("typeof s.password").asString())
            assertEquals(0, c.eval("Object.keys(s).length").asInt())
            // opaque includes not callable, and not array-like
            c["r"] = Runnable { }
            c["f"] = { x: Int -> x }
            c["l"] = java.util.List.of(1, 2)
            assertEquals("object,object,TypeError,undefined", c.eval("[typeof r, typeof f, (() => { try { r() } catch (e) { return e.name } })(), typeof l.size].join()").asString())
            assertCollectionsOpaque(c)
        }
    }

    /** Host collections under [c]'s policy show nothing of their contents and take no writes. */
    private fun assertCollectionsOpaque(c: NeonContext) {
        val list = java.util.ArrayList(listOf(1, 2))
        val array = intArrayOf(1, 2)
        val map = java.util.HashMap(mapOf("k" to "v", "gone" to "x"))
        val set = java.util.LinkedHashSet(listOf("a", "b"))
        c["l"] = list
        c["a"] = array
        c["m"] = map
        c["s"] = set
        c["i"] = set.iterator()
        val notIterable = "(x => { try { return [...x].join() } catch (e) { return e.name } })"
        assertEquals("undefined,undefined,undefined,undefined,undefined,0,0,{},TypeError,TypeError,TypeError,TypeError,false,[object Object]",
            c.eval("[l[0], l.length, a[0], a.length, m.k, Object.keys(m).length, Object.getOwnPropertyNames(l).length, " +
                "JSON.stringify(m), $notIterable(l), $notIterable(a), $notIterable(s), $notIterable(i), Array.isArray(l), " +
                "Object.prototype.toString.call(a)].map(String).join()").asString())
        c.eval("l[0] = 9; a[0] = 9; m.k = 'w'; m.added = 1; delete m.gone")
        assertEquals(listOf(1, 2), list)
        assertEquals(listOf(1, 2), array.toList())
        assertEquals(mapOf("k" to "v", "gone" to "x"), map)
    }

    @Test
    fun collectionViewsFollowGraalVMsPresets() {
        // EXPLICIT shows no collection's contents unless the embedder allows the view; ALL shows them
        ctx(access = HostAccess.EXPLICIT).use { assertCollectionsOpaque(it) }
        val list = java.util.ArrayList(listOf(1, 2))
        val map = java.util.HashMap(mapOf("k" to "v"))
        val opted = HostAccess.builder(HostAccess.Level.EXPLICIT).allowListAccess(true).allowMapAccess(true).build()
        for (access in listOf(opted, HostAccess.ALL)) ctx(access = access).use { c ->
            c["l"] = list
            c["m"] = map
            assertEquals("1,2,v", c.eval("[l[0], l.length, m.k].join()").asString())
        }
        // the views are the policy's: also under NONE when allowed (members stay hidden)
        ctx(access = HostAccess.builder(HostAccess.Level.NONE).allowListAccess(true).build()).use { c ->
            c["l"] = list
            assertEquals("1,2,undefined", c.eval("[...l, typeof l.size].join()").asString())
        }
        // a JS object passed for a Map parameter is a view of it whatever the policy shows of host Maps
        ctx(access = HostAccess.EXPLICIT).use { c ->
            c["f"] = MapTaker()
            assertEquals("1", c.eval("f.size({ a: 1 })").asString())
        }
    }

    class MapTaker {
        @HostExport fun size(m: Map<String, Any?>) = m.size.toString()
    }

    /** Found by the red-team sandbox: a class denied by name showed its contents when it was a collection. */
    @Test
    fun collectionsOfClassesDeniedByNameAreOpaque() {
        val access = HostAccess.builder(HostAccess.Level.ALL).denyClass(DeniedMap::class.java.name).denyClass(DeniedList::class.java.name).build()
        ctx(access = access).use { c ->
            val m = DeniedMap().apply { put("token", "s3cret") }
            val l = DeniedList().apply { add("s3cret") }
            c["m"] = m
            c["l"] = l
            assertEquals("undefined,undefined,{},0,TypeError", c.eval("[m.token, l[0], JSON.stringify(m), Object.keys(l).length, " +
                "(() => { try { return [...l] } catch (e) { return e.name } })()].map(String).join()").asString())
            c.eval("m.token = 'changed'; m.added = 1; l[0] = 'changed'")
            assertEquals(mapOf("token" to "s3cret"), m)
            assertEquals(listOf("s3cret"), l)
        }
    }

    class DeniedMap : java.util.HashMap<String, Any?>()
    class DeniedList : java.util.ArrayList<Any?>()

    @Test
    fun objectsOfDeniedPackagesShowOnlyUsableTypes() {
        ctx().use { c ->
            // a Method: its class, superclasses and interfaces are of a denied package (java.lang.reflect), so it shows
            // Object's members only (deliberately: they offer nothing)
            c["m"] = String::class.java.getMethod("length")
            assertEquals("undefined,undefined,undefined,function", c.eval("[typeof m.invoke, typeof m.getName, typeof m.setAccessible, typeof m.hashCode].join()").asString())
            // a class denied by name stays opaque in its subclasses: a ClassLoader
            c["cl"] = object : ClassLoader() {}
            assertEquals("undefined,undefined", c.eval("[typeof cl.loadClass, typeof cl.hashCode].join()").asString())
        }
    }

    @Test
    fun hostFunctionsFollowTheAccessPolicy() {
        ctx().use { c ->
            // a denied class implementing Runnable: neither callable nor showing members
            c["t"] = Thread { }
            assertEquals("object,TypeError,undefined,undefined", c.eval("[typeof t, (() => { try { t() } catch (e) { return e.name } })(), typeof t.run, typeof t.start].join()").asString())
            // a lambda implementing a denied interface: not callable, its method hidden
            c["pa"] = java.security.PrivilegedAction { "secret" }
            assertEquals("object,undefined", c.eval("[typeof pa, typeof pa.run].join()").asString())
            // Kotlin function references are callable, but their kotlin.jvm.internal base still hides its members
            c["fr"] = ::secretFn
            assertEquals("function,fn x,undefined,undefined", c.eval("[typeof fr, fr('x'), typeof fr.getOwner, typeof fr.getName].join()").asString())
            // a proxy from another context shows its interface's methods, not Proxy's
            val keeper = Keeper()
            ctx().use { other ->
                other["keeper"] = keeper
                other.eval("keeper.keep(s => s + '!')")
                c["p"] = keeper.transformer
                assertEquals("y!,undefined,undefined", c.eval("[p.transform('y'), typeof p.getInvocationHandler, typeof p.getClass].join()").asString())
            }
        }
        // under EXPLICIT, functions handed over by the host stay callable (they are the host's explicit choice) while
        // members of collections need annotations, and their contents allowListAccess (as in GraalVM)
        ctx(access = HostAccess.EXPLICIT).use { c ->
            c["r"] = Runnable { }
            c["l"] = java.util.List.of(1, 2)
            assertEquals("function,undefined,undefined", c.eval("[typeof r, typeof l.size, typeof l.length].join()").asString())
        }
    }

    /**
     * An adapter's override is a public method of a generated class: taken for itself it passed a member filter that
     * hides the method it overrides, and called with nothing implemented it ran the base class's. Its constructors took
     * every public and protected one of the base class, exported and filtered or not.
     */
    @Test
    fun adaptersShowAndConstructOnlyWhatThePolicyAllowsOfTheBaseClass() {
        val name = Guarded::class.java.name
        val p = SandboxPolicy.builder().exposeJavaGlobal(true).build()
        val members = "var A = Java.extend(Java.type('$name')); var o = new A({});" +
            "[typeof o.hello, typeof o.protectedSecret, typeof o.filteredOut, typeof o.notExported].join()"
        val byString = "(() => { try { new (Java.extend(Java.type('$name')))({}, 'x'); return 'made' } catch (e) { return e.name } })()"
        val filtered = HostAccess.builder(HostAccess.Level.ALL).allowLookup { it == name }
            .filterMembers { it.name != "filteredOut" && !(it is java.lang.reflect.Constructor<*> && it.parameterCount == 1) }.build()
        ctx(p, filtered).use { c ->
            assertEquals("function,undefined,undefined,function", c.eval(members).asString())
            assertEquals("TypeError", c.eval(byString).asString())
            // an override JS implements is still what the host calls, and what JS calls where the method is visible
            assertEquals("mine", c.eval("new A({ hello() { return 'mine' } }).hello()").asString())
        }
        val explicit = HostAccess.builder(HostAccess.Level.EXPLICIT).allowLookup { it == name }.build()
        ctx(p, explicit).use { c ->
            assertEquals("function,undefined,undefined,undefined", c.eval(members).asString())
            assertEquals("TypeError", c.eval(byString).asString())
        }
        ctx(p, HostAccess.builder(HostAccess.Level.ALL).allowLookup { it == name }.build()).use { c -> assertEquals("made", c.eval(byString).asString()) }
    }

    /** Java.from read the elements of what the policy shows as no collection: under NONE, a view not enabled, a denied class. */
    @Test
    fun javaFromReadsOnlyWhatIsShownAsACollection() {
        val p = SandboxPolicy.builder().exposeJavaGlobal(true).build()
        val script = "(() => { try { return Java.from(xs).join() } catch (e) { return e.name } })()"
        for (access in listOf(HostAccess.NONE, HostAccess.EXPLICIT, HostAccess.builder(HostAccess.Level.ALL).denyClass("java.util.ArrayList").build())) {
            ctx(p, access).use { c ->
                c["xs"] = java.util.ArrayList(listOf("secret"))
                assertEquals("TypeError", c.eval(script).asString())
            }
        }
        ctx(p, HostAccess.ALL).use { c ->
            c["xs"] = java.util.ArrayList(listOf("a", "b"))
            assertEquals("a,b", c.eval(script).asString())
        }
        ctx(p, HostAccess.builder(HostAccess.Level.NONE).allowListAccess(true).build()).use { c ->
            c["xs"] = java.util.ArrayList(listOf("a", "b"))
            assertEquals("a,b", c.eval(script).asString())
        }
    }

    /** A HostError kept its exception under a symbol, which Object.getOwnPropertySymbols found. */
    @Test
    fun hostErrorsDoNotCarryTheirExceptionAsAProperty() {
        ctx().use { c ->
            c["thrower"] = Runnable { throw IllegalStateException("boom", RuntimeException("cause")) }
            c["bag"] = java.util.ArrayList<Any?>()
            assertEquals("0,message,name|boom", c.eval("""(() => { try { thrower() } catch (e) {
                return Object.getOwnPropertySymbols(e).length + ',' + Reflect.ownKeys(e).filter(k => k !== 'stack').join() + '|' + e.message } })()""").asString())
            // and the host still gets it as the cause
            val ex = assertThrows<NeonException> { c.eval("thrower()") }
            assertTrue(ex.cause is IllegalStateException)
        }
    }

    /** Java.super gave every overridable method of the base class, whatever the policy said of it. */
    @Test
    fun javaSuperCallsOnlyWhatThePolicyAllows() {
        val name = Guarded::class.java.name
        val p = SandboxPolicy.builder().exposeJavaGlobal(true).build()
        val script = "var A = Java.extend(Java.type('$name')); var s = Java.super(new A({}));" +
            "[typeof s.hello, typeof s.protectedSecret, typeof s.filteredOut, typeof s.notExported].join()"
        val filtered = HostAccess.builder(HostAccess.Level.ALL).allowLookup { it == name }.filterMembers { it.name != "filteredOut" }.build()
        ctx(p, filtered).use { c -> assertEquals("function,undefined,undefined,function", c.eval(script).asString()) }
        val explicit = HostAccess.builder(HostAccess.Level.EXPLICIT).allowLookup { it == name }.build()
        ctx(p, explicit).use { c -> assertEquals("function,undefined,undefined,undefined", c.eval(script).asString()) }
        // what it gives still calls the base class's version
        ctx(p, filtered).use { c ->
            assertEquals("hello!", c.eval("var B = Java.extend(Java.type('$name'), { hello() { return Java.super(this).hello() + '!' } }); new B().hello()").asString())
        }
    }

    /** denyClass of an interface covered only classes implementing it themselves, by name. */
    @Test
    fun aDeniedInterfaceCoversItsSubInterfacesAndSubclasses() {
        val access = HostAccess.builder(HostAccess.Level.ALL).denyClass(Danger::class.java.name).build()
        ctx(access = access).use { c ->
            for (o in listOf(DangerBase(), DangerSub(), DangerOverride(), DangerViaSub())) {
                c["o"] = o
                assertEquals("undefined", c.eval("typeof o.secret").asString(), o.javaClass.simpleName)
            }
        }
    }

    @Test
    fun aRefusedClassIsNotInitialized() {
        val name = InitProbe::class.java.name
        val p = SandboxPolicy.builder().exposeJavaGlobal(true).build()
        val access = HostAccess.builder(HostAccess.Level.ALL).allowLookup { true }.denyClass(name).build()
        ctx(p, access).use { c -> assertThrows<NeonException> { c.eval("Java.type('$name')") } }
        assertFalse(InitFlags.ran, "the static initializer of a denied class ran")
        // the lookup filter judges the name that is loaded, blanks and all
        val filtered = HostAccess.builder(HostAccess.Level.ALL).allowLookup { !it.startsWith("java.lang.") }.build()
        ctx(p, filtered).use { c ->
            assertThrows<NeonException> { c.eval("Java.type(' java.lang.Math')") }
            assertThrows<NeonException> { c.eval("Java.type('java.lang.Math [] ')") }
            assertEquals(3, c.eval("Java.type(' java.util.ArrayList ') && Java.type('java.util.Collections').max(Java.type('java.util.List').of(1, 3, 2))").asInt())
        }
    }

    /** Object.freeze of a host Map or List returned as if it had frozen it; its entries stayed writable. */
    @Test
    fun freezingAHostCollectionThrows() {
        ctx().use { c ->
            c["m"] = HashMap(mapOf("a" to 1))
            c["l"] = ArrayList(listOf(1, 2))
            assertEquals("TypeError", c.eval("try { Object.freeze(m); 'frozen' } catch (e) { e.name }").asString())
            assertEquals("TypeError", c.eval("try { Object.freeze(l); 'frozen' } catch (e) { e.name }").asString())
            assertEquals("TypeError", c.eval("try { Object.defineProperty(m, 'a', { writable: false }); 'done' } catch (e) { e.name }").asString())
            // what they can do still works
            assertEquals(9, c.eval("Object.defineProperty(l, 0, { value: 9, writable: true, enumerable: true, configurable: true }); l.get(0)").asInt())
            assertEquals("7,7", c.eval("Array.prototype.fill.call(l, 7); [...l].join()").asString())
        }
    }

    @Test
    fun deniedClassesStayDenied() {
        val access = HostAccess.builder(HostAccess.Level.ALL).allowLookup { true }.build()
        val p = SandboxPolicy.builder().exposeJavaGlobal(true).build()
        ctx(p, access).use { c ->
            for (cls in listOf("java.lang.Class", "java.lang.System", "java.lang.Runtime", "java.lang.ProcessBuilder", "java.lang.Thread",
                "java.lang.reflect.Method", "java.lang.invoke.MethodHandles", "sun.misc.Unsafe", "java.lang.ClassLoader",
                // reflection by other means: calls by name, remote lookups, extension functions, in-process Java, native memory
                "java.beans.Expression", "java.beans.XMLDecoder", "javax.naming.InitialContext", "javax.management.MBeanServerFactory",
                "javax.xml.transform.TransformerFactory", "jdk.jshell.JShell", "java.lang.foreign.MemorySegment", "java.lang.foreign.Linker",
                "javax.tools.ToolProvider", "java.rmi.Naming")) {
                assertThrows<NeonException>(cls) { c.eval("Java.type('$cls')") }
            }
            // an allowed class still works
            assertEquals(3, c.eval("Java.type('java.lang.Math').max(1, 3)").asInt())
        }
    }

    @Test
    fun theEngineItselfIsDenied() {
        // compiled classes of the engine's package and subpackages: a new one must be denied or declared harmless here
        val harmless = setOf(
            "HostExport", "HostName", "HostFunction", "UncaughtErrorHandler", "NeonExtension", "NeonConsole", "NeonModuleLoader", "ExecutionMode", "NeonException",
            "NeonSyntaxException", "NeonTerminatedException", "NeonTimeoutException", "NeonResourceLimitException",
            "NeonInterruptedException", "NeonEngineFaultException", "TargetMappingPrecedence",
        )
        val names = engineClassNames()
        val loader = NeonEngine::class.java.classLoader
        val root = names.filter { it.lastIndexOf('.') == "dev.mooner.neonjs".length }
        assertTrue(root.size > 20, "$root")
        for (n in root) {
            val outer = n.substringAfterLast('.').substringBefore('$')
            assertTrue(outer in harmless || HostAccess.ALL.isClassDenied(Class.forName(n, false, loader)), n)
        }
        val packages = names.filter { it !in root }.groupBy { it.split('.')[3] }
        assertTrue(packages.keys.containsAll(listOf("interop", "jit", "builtins", "vm")), "${packages.keys}")
        for ((pkg, classes) in packages) assertTrue(HostAccess.ALL.isClassDenied(Class.forName(classes.first(), false, loader)), pkg)

        val access = HostAccess.builder(HostAccess.Level.ALL).allowLookup { true }.build()
        val p = SandboxPolicy.builder().exposeJavaGlobal(true).build()
        ctx(p, access).use { c ->
            for (cls in listOf("dev.mooner.neonjs.NeonEngine", "dev.mooner.neonjs.NeonEngine${'$'}Builder", "dev.mooner.neonjs.HostAccess",
                "dev.mooner.neonjs.SandboxPolicy${'$'}Builder", "dev.mooner.neonjs.interop.HostBridge", "dev.mooner.neonjs.jit.JvmCompiler")) {
                assertThrows<NeonException>(cls) { c.eval("Java.type('$cls')") }
            }
            // handed to JS by the host, engine objects are opaque: a context, and a value of another context
            c["self"] = c
            ctx(p, access).use { other ->
                c["foreign"] = other.eval("({ a: 1 })")
                assertEquals("object,undefined,object,undefined", c.eval("[typeof self, typeof self.eval, typeof foreign, typeof foreign.getMember].join()").asString())
            }
            // exceptions and annotations stay visible
            assertEquals("NeonTimeoutException", c.eval("Java.type('dev.mooner.neonjs.NeonTimeoutException').name").asString().substringAfterLast('.'))
        }
        // and the embedder can lift the denial
        val lifted = HostAccess.builder(HostAccess.Level.ALL).allowClass("dev.mooner.neonjs.NeonContext").build()
        ctx(access = lifted).use { c ->
            c["self"] = c
            assertEquals("function", c.eval("typeof self.eval").asString())
        }
    }

    /** Binary names of the classes compiled from neonjs-core's main sources. */
    private fun engineClassNames(): List<String> {
        val location = java.io.File(NeonEngine::class.java.protectionDomain.codeSource.location.toURI())
        val prefix = "dev/mooner/neonjs/"
        val paths = if (location.isDirectory) location.walk().filter { it.isFile }.map { it.relativeTo(location).invariantSeparatorsPath }.toList()
        else java.util.jar.JarFile(location).use { jar -> jar.entries().toList().map { it.name } }
        return paths.filter { it.startsWith(prefix) && it.endsWith(".class") }.map { it.removeSuffix(".class").replace('/', '.') }.sorted()
    }

    @Test
    fun builtInDenialsCanBeLifted() {
        val p = SandboxPolicy.builder().exposeJavaGlobal(true).build()
        val lifted = HostAccess.builder(HostAccess.Level.ALL).allowLookup { true }
            .allowClass("java.lang.System").allowClass("java.lang.reflect.Array").allowPackage("java.lang.management").build()
        ctx(p, lifted).use { c ->
            assertEquals(true, c.eval("Java.type('java.lang.System').currentTimeMillis() > 0").asBoolean())
            // a class of a denied package
            assertEquals(3, c.eval("Java.type('java.lang.reflect.Array').getLength(Java.to([1, 2, 3]))").asInt())
            assertEquals("java.lang:type=Runtime", c.eval("Java.type('java.lang.management.ManagementFactory').RUNTIME_MXBEAN_NAME").asString())
            // an object is reached through the types JS may use: the MXBean is of a sun.management class (denied), its
            // java.lang.management interface usable once lifted
            assertEquals("function", c.eval("typeof Java.type('java.lang.management.ManagementFactory').getRuntimeMXBean().getUptime").asString())
            // the rest of the list still applies
            for (cls in listOf("java.lang.Runtime", "java.lang.Class", "java.lang.reflect.Method", "sun.misc.Unsafe")) {
                assertThrows<NeonException>(cls) { c.eval("Java.type('$cls')") }
            }
            c["s"] = Secret()
            assertEquals("undefined", c.eval("typeof s.getClass").asString())
        }

        // the embedder's own denials win over lifted entries
        val both = HostAccess.builder(HostAccess.Level.ALL).allowLookup { true }
            .allowClass("java.lang.System").denyClass("java.lang.System").build()
        ctx(p, both).use { c -> assertThrows<NeonException> { c.eval("Java.type('java.lang.System')") } }

        // lifting java.lang.Class exposes getClass()
        val classes = HostAccess.builder(HostAccess.Level.ALL).allowClass("java.lang.Class").build()
        ctx(access = classes).use { c ->
            c["s"] = Secret()
            assertEquals("hunter2", c.eval("s.getClass() === undefined ? '' : s.reveal()").asString())
            assertEquals("function", c.eval("typeof s.getClass").asString())
        }

        // without the built-in list only the embedder's denials apply
        val trusted = HostAccess.builder(HostAccess.Level.ALL).allowLookup { true }.defaultDenyList(false)
            .denyClass("java.lang.ProcessBuilder").build()
        ctx(p, trusted).use { c ->
            assertEquals(true, c.eval("Java.type('java.lang.Runtime').getRuntime().availableProcessors() > 0").asBoolean())
            assertThrows<NeonException> { c.eval("Java.type('java.lang.ProcessBuilder')") }
            c["s"] = Secret()
            assertEquals("undefined", c.eval("typeof s.wait").asString())
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun terminationIsNotInterceptableByFinallyOrPromises() {
        val p = SandboxPolicy.builder().maxExecutionTime(300).build()
        ctx(p).use { c ->
            assertThrows<NeonTimeoutException> {
                c.eval("try { while (true) {} } finally { while (true) {} }")
            }
            assertThrows<NeonTimeoutException> {
                c.eval("Promise.resolve().then(function loop() { return Promise.resolve().then(loop) })")
            }
        }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun infiniteTailRecursionIsStillInterruptible() {
        // proper tail calls run in constant stack space, so only the time / statement limits can stop this
        val p = SandboxPolicy.builder().maxExecutionTime(300).build()
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.COMPILED)) {
            ctx(p, mode = mode).use { c ->
                assertThrows<NeonTimeoutException> { c.eval("'use strict'; function f(n) { return f(n + 1) } f(0)") }
                assertThrows<NeonTimeoutException> { c.eval("'use strict'; var g = n => g(n + 1); g(0)") }
            }
        }
        val s = SandboxPolicy.builder().maxStatements(100_000).build()
        ctx(s).use { c -> assertThrows<NeonResourceLimitException> { c.eval("'use strict'; function f(n) { return f(n + 1) } f(0)") } }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun compiledModeHonoursLimits() {
        val p = SandboxPolicy.builder().maxExecutionTime(300).maxCallDepth(500).build()
        ctx(p, mode = ExecutionMode.COMPILED).use { c ->
            assertThrows<NeonTimeoutException> { c.eval("(function () { for (;;) {} })()") }
            assertEquals("RangeError", c.eval("function f(){ return f() } try { f() } catch (e) { e.name }").asString())
            assertEquals(55, c.eval("function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2) } fib(10)").asInt())
        }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun catastrophicRegexBacktrackingIsInterruptible() {
        val p = SandboxPolicy.builder().maxExecutionTime(500).build()
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.COMPILED)) {
            ctx(p, mode = mode).use { c ->
                assertThrows<NeonTimeoutException> { c.eval("/^(a+)+$/.test('a'.repeat(40) + 'b')") }
                assertThrows<NeonTimeoutException> { c.eval("'a'.repeat(40).replace(/(a|aa)+b/g, 'x')") }
                // the context is still usable afterwards
                assertEquals(true, c.eval("/^(a+)+$/.test('aaa')").asBoolean())
            }
        }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun shapeTreeChurnStaysWithinAllocationBudget() {
        // objects with ever-new property names: shape trees are bounded and allocations are counted
        val p = SandboxPolicy.builder().maxAllocatedBytes(64L * 1024 * 1024).maxExecutionTime(20_000).build()
        ctx(p).use { c ->
            assertThrows<NeonResourceLimitException> {
                c.eval("var keep = []; for (var i = 0; ; i++) { var o = {}; o['k' + i] = i; o['j' + (i % 97)] = 1; keep.push(o) }")
            }
            assertEquals(3, c.eval("var o = {a: 1, b: 2}; o.a + o.b").asInt())
        }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun bufferAllocationsAreBounded() {
        val p = SandboxPolicy.builder().maxAllocatedBytes(64L * 1024 * 1024).build()
        ctx(p).use { c ->
            assertEquals("RangeError", c.eval("try { new ArrayBuffer(2 ** 40) } catch (e) { e.name }").asString())
            assertEquals("RangeError", c.eval("try { new SharedArrayBuffer(2 ** 40) } catch (e) { e.name }").asString())
            assertEquals("RangeError", c.eval("try { new ArrayBuffer(8, { maxByteLength: 2 ** 40 }) } catch (e) { e.name }").asString())
            assertThrows<NeonResourceLimitException> { c.eval("var bufs = []; for (;;) bufs.push(new ArrayBuffer(1024 * 1024))") }
        }
    }

    @Test
    @Timeout(60, unit = TimeUnit.SECONDS)
    fun atomicsWaitHonoursTimeLimit() {
        val p = SandboxPolicy.builder().maxExecutionTime(300).build()
        ctx(p).use { c ->
            assertThrows<NeonTimeoutException> { c.eval("Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0)") }
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun waitingForABusyContextIsBoundedByTheTimeLimit() {
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            ctx(SandboxPolicy.builder().maxExecutionTime(500).build()).use { c ->
                // JS blocks on host work that needs the same context on another thread: that thread gives up after
                // the time limit, instead of both threads waiting for each other forever
                val other = OtherThread(pool) { c.eval("1").asInt() }
                c["other"] = other
                val start = System.nanoTime()
                runCatching { c.eval("other.run()") }
                val ms = (System.nanoTime() - start) / 1_000_000
                assertInstanceOf(NeonTimeoutException::class.java, other.failure)
                assertTrue(ms in 400..10_000, "$ms ms")
                assertEquals(2, c.eval("1 + 1").asInt(), "the context is usable afterwards")
                // a shorter wait is just a wait
                val entered = java.util.concurrent.CountDownLatch(1)
                val later = pool.submit(java.util.concurrent.Callable { entered.await(); c.eval("2").asInt() })
                c["hold"] = Runnable { entered.countDown(); Thread.sleep(100) }
                c.eval("hold()")
                assertEquals(2, later.get(10, TimeUnit.SECONDS))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun terminationSurvivesHostCodeSwallowingIt() {
        ctx(SandboxPolicy.UNRESTRICTED).use { c ->
            c["s"] = Swallower()
            val t = Thread { Thread.sleep(300); c.interrupt() }
            t.start()
            assertThrows<NeonInterruptedException> { c.eval("s.run(() => { for (;;) {} }); for (;;) {}") }
            t.join()
            assertEquals(2, c.eval("1 + 1").asInt(), "the next evaluation starts fresh")
        }
        ctx(SandboxPolicy.builder().maxExecutionTime(300).build()).use { c ->
            c["s"] = Swallower()
            assertThrows<NeonTimeoutException> { c.eval("s.run(() => { for (;;) {} }); for (;;) {}") }
        }
    }

    @Test
    fun timeZoneIsPerContextAndHiddenInDeterministicMode() {
        ctx(SandboxPolicy.builder().deterministic(1, 0).build()).use { c ->
            assertEquals(0, c.eval("new Date(0).getTimezoneOffset()").asInt())
            assertEquals("UTC", c.eval("Temporal.Now.timeZoneId()").asString())
            assertEquals("1970-01-01T00:00:00Z", c.eval("Temporal.Now.instant().toString()").asString())
        }
        ctx(SandboxPolicy.builder().timeZone("+09:00").build()).use { c ->
            assertEquals(-540, c.eval("new Date(0).getTimezoneOffset()").asInt())
            assertEquals("+09:00", c.eval("Temporal.Now.timeZoneId()").asString())
        }
        ctx(SandboxPolicy.builder().timeZone("America/New_York").build()).use { c ->
            assertEquals(300, c.eval("new Date(Date.UTC(2020, 0, 15)).getTimezoneOffset()").asInt())
            assertEquals(240, c.eval("new Date(Date.UTC(2020, 6, 15)).getTimezoneOffset()").asInt())
        }
    }

    @Test
    fun aPolicyCanOmitGlobals() {
        val names = "['ShadowRealm', 'SharedArrayBuffer', 'Atomics', 'WeakRef', 'FinalizationRegistry', 'Temporal', 'Proxy', 'fetch']"
        NeonEngine.builder().webGlobals(true).sandbox(SandboxPolicy.builder().widgetProfile().omitGlobals("fetch").build()).build().newContext().use { c ->
            assertEquals("false,false,false,false,false,false,true,false", c.eval("$names.map(n => n in globalThis).join()").asString())
            assertEquals(500L, SandboxPolicy.builder().widgetProfile().build().maxExecutionMillis)
            // nor is Temporal reached through a Date
            assertEquals("undefined", c.eval("typeof new Date(0).toTemporalInstant").asString())
        }
        NeonEngine.builder().build().newContext().use { c ->
            assertEquals("function", c.eval("typeof new Date(0).toTemporalInstant").asString())
        }
        // the policy's sets can't be changed from Java
        assertThrows<UnsupportedOperationException> { (SandboxPolicy.OPTIONAL_GLOBALS as MutableSet<String>).clear() }
        assertThrows<UnsupportedOperationException> { (SandboxPolicy.builder().omitGlobals("x").build().omittedGlobals as MutableSet<String>).clear() }
        // the realms ShadowRealm makes omit them too
        NeonEngine.builder().sandbox(SandboxPolicy.builder().omitGlobals("WeakRef").build()).build().newContext().use { c ->
            assertEquals("false,false,true", c.eval("['WeakRef' in globalThis, new ShadowRealm().evaluate(\"'WeakRef' in globalThis\"), typeof ShadowRealm === 'function'].join()").asString())
        }
    }
}
