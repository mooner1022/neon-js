package dev.mooner.neonjs

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Builtins of arrays that call a function for each element, built in place with it (jit.opt.HostedSite). */
class HostedBuiltinsTest {
    private fun context(mode: ExecutionMode, threshold: Int, build: NeonEngine.Builder.() -> Unit = {}): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(threshold).backgroundCompilation(false).console(null).apply(build).build().newContext()
        ctx.agent.config.tier2 = true
        return ctx
    }

    /** The interpreter's results, whatever the callbacks do and wherever an exit is taken. */
    private fun asTheInterpreter(resource: String, lines: Int) {
        val src = javaClass.getResource(resource)!!.readText()
        fun run(mode: ExecutionMode, threshold: Int) = context(mode, threshold).use { it.eval(src).asString() }
        val expected = run(ExecutionMode.INTERPRETER, 1)
        assertTrue(expected.lines().size >= lines, "${expected.lines().size} lines")
        val saved = Jit.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 5)) {
                Jit.DEOPT_STRESS = stress
                assertEquals(expected, run(ExecutionMode.ADAPTIVE, 6), "deoptStress=$stress")
            }
        } finally {
            Jit.DEOPT_STRESS = saved
        }
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
    }

    @Test
    fun callbacksAsTheInterpreter() = asTheInterpreter("/hosted-builtins.js", 180)

    @Test
    fun sortsAsTheInterpreter() = asTheInterpreter("/hosted-sort.js", 100)

    /** The builtin and its callback are the caller's code: no call is left. */
    @Test
    fun noCallIsLeft() {
        val callbacks = mapOf(
            "forEach" to "x => { s += x }", "map" to "x => x * 2", "filter" to "x => x & 1", "some" to "x => x > 99", "every" to "x => x < 99",
            "find" to "x => x === 7", "findIndex" to "x => x === 7", "reduce" to "(p, x) => p + x", "sort" to "(x, y) => x - y", "toSorted" to "(x, y) => y - x",
            "findLast" to "x => x === 7", "findLastIndex" to "x => x === 7", "reduceRight" to "(p, x) => p + x",
        )
        for ((name, f) in callbacks) context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
            ctx.eval("var s = 0; function f(a) { return a.$name($f) } for (var i = 0; i < 40; i++) f([3, 1, 2, 5, 4])")
            val before = T2.inlinedCalls.get()
            val ir = IrPrinter.print(IrBuilder((ctx.eval("f").raw as JSClosure).code, ints = true, elems = true).build())
            // (the builtin itself, and its callback at each place that calls it)
            assertTrue(T2.inlinedCalls.get() - before >= 2, "$name: $ir")
            assertFalse(Regex("""(?m)\bCALL(_METHOD)?\b""").containsMatchIn(ir), "$name: $ir")
        }
    }

    /** The loops are the script's own for the limits: they end where one without a builtin does. */
    @Test
    fun limitsHoldInTheirLoops() {
        for (body in listOf("a.forEach(x => { s += x })", "s = a.reduce((p, x) => p + x, 0)", "s = a.every(x => x >= 0)", "s = a.reduceRight((p, x) => p + x, 0)", "a.sort((x, y) => (x * 7 % 11) - (y * 7 % 11))"))
            context(ExecutionMode.ADAPTIVE, 6) { sandbox(SandboxPolicy.builder().maxExecutionTime(300).build()) }.use { ctx ->
                val t0 = System.nanoTime()
                val e = assertThrows(NeonException::class.java, { ctx.eval("var a = [], s = 0; for (var i = 0; i < 5000; i++) a.push(i); function f() { $body } for (;;) f()") }, body)
                assertTrue(System.nanoTime() - t0 < 5_000_000_000, "$body: $e")
            }
    }
}
