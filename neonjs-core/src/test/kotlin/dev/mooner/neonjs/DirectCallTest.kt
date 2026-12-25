package dev.mooner.neonjs

import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.runtime.Undefined
import dev.mooner.neonjs.vm.Frame
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Duration

/** Calls between functions the optimizing tier compiled that pass the arguments as JVM parameters (T2Code.direct). */
class DirectCallTest {
    private fun context(mode: ExecutionMode, build: NeonEngine.Builder.() -> Unit = {}): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(6).backgroundCompilation(false).console(null).apply(build).build().newContext()
        ctx.agent.config.tier2 = true
        return ctx
    }

    private fun NeonContext.direct(name: String): Boolean = ((eval(name).raw as JSClosure).code.compiled as? T2Code)?.direct == true

    @Test
    fun functionsAreCalledDirectly() = context(ExecutionMode.ADAPTIVE).use { ctx ->
        ctx.eval("function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2) } function args(a) { return a ? args(a - 1) : arguments.length } fib(18); args(3); for (var i = 0; i < 3000; i++) args(2)")
        assertTrue(ctx.direct("fib"))
        assertFalse(ctx.direct("args"))
        assertEquals(6765.0, ctx.eval("fib(20)").asDouble())
        assertEquals(0, ctx.agent.depth)
        assertNull(ctx.agent.topFrame)
    }

    /** Missing arguments, `this`, exceptions, stack traces, the depth limit, tail calls, closures: as the interpreter's. */
    @Test
    fun oddCallsAreTheInterpreters() = same("/direct-calls.js")

    /** Tail calls among all kinds of functions, chains of a million, exceptions out of nested ones, recursion around them. */
    @Test
    fun tailCallsAreTheInterpreters() = same("/tail-calls.js")

    /** Every kind of argument and result at sites and in functions that had numbers, passed and returned unboxed. */
    @Test
    fun numbersUnboxedAreTheInterpreters() = same("/number-calls.js")

    private fun same(script: String) {
        val src = javaClass.getResource(script)!!.readText()
        fun run(mode: ExecutionMode) = context(mode).use { it.eval(src); it.eval("done").asString() }
        val expected = run(ExecutionMode.INTERPRETER)
        assertTrue(expected.lines().size >= 40)
        assertEquals(expected, run(ExecutionMode.ADAPTIVE))
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
    }

    /** Recursion without a loop meets the limits too, and the context goes on after them. */
    @Test
    fun recursionIsInterrupted() = context(ExecutionMode.ADAPTIVE).use { ctx ->
        ctx.eval("function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2) } fib(18)")
        assertTrue(ctx.direct("fib"))
        val t = Thread { Thread.sleep(100); ctx.agent.interruptRequested = true }
        t.start()
        assertTimeoutPreemptively(Duration.ofSeconds(60)) { assertThrows(Throwable::class.java) { ctx.eval("fib(60)") } }
        t.join()
        assertEquals(0, ctx.agent.depth)
        assertEquals(6765.0, ctx.eval("fib(20)").asDouble())
    }

    /** A frame a debugger's hook keeps is not used for a later call. */
    @Test
    fun framesADebuggerKeepsAreTheirCalls() = context(ExecutionMode.ADAPTIVE).use { ctx ->
        ctx.eval("var on = 0; function h(x) { if (on) debugger; return x } function g(x) { return x ? h(x) + 1 : 0 } function f(x) { return x ? g(x) + h(x) : 0 } for (var i = 0; i < 3000; i++) f(2)")
        val kept = ArrayList<Pair<Frame, List<String>>>()
        fun names(f: Frame): List<String> = generateSequence(f) { it.parent }.map { it.fn?.debugName() ?: "" }.toList()
        ctx.agent.debuggerHook = { f -> kept.add(f to names(f)) }
        ctx.eval("on = 1; function k(x) { return f(x) } k(3); on = 0; for (var i = 0; i < 100; i++) f(2)")
        assertEquals(2, kept.size)
        for ((f, n) in kept) assertEquals(n, names(f))
    }

    /** A returned call's `this` is not kept by its frame. */
    @Test
    fun returnedFramesKeepNoReceiver() = context(ExecutionMode.ADAPTIVE).use { ctx ->
        ctx.eval("function P(v) { this.v = v } P.prototype.get = function (d) { return d ? this.get(d - 1) + this.v : 0 }; var p = new P(1); for (var i = 0; i < 3000; i++) p.get(3)")
        assertTrue(ctx.direct("P.prototype.get"))
        // (called by the host: a frame from the pool, which gets it and those of the calls from it back)
        val run = ctx.eval("function run() { return p.get(5) } for (var i = 0; i < 3000; i++) run(); run").raw as JSClosure
        assertEquals(5.0, ctx.agent.enter { run.call(Undefined, arrayOfNulls(0)) })
        val pool = ctx.agent.framePool.take(ctx.agent.framePoolSize)
        // (the tests run with -Dneonjs.framePool=true)
        assertTrue(pool.size > 1)
        for (f in pool) {
            assertNull(f!!.thisValue)
            assertNull(f.fn)
            assertNull(f.env)
            assertNull(f.next)
        }
    }
}
