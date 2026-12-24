package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Async functions that await nothing, compiled as functions that return a promise (CodeBlock.PROMISES, Op.PROMISE_OF). */
class PlainAsyncTest {
    private fun run(mode: ExecutionMode, threshold: Int, t2: Boolean): String = Programs.context(mode, threshold, t2).use { c ->
        c.eval(javaClass.getResource("/plain-async.js")!!.readText())
        c.eval("var ended = false; all().then(() => { ended = true })")
        c.runJobs()
        assertTrue(c.eval("ended").asBoolean())
        c.eval("log.join('\\n')").asString()
    }

    /** What the calls give and the order of the steps: Node.js 24's. */
    @Test
    fun asNode() {
        val expected = javaClass.getResource("/plain-async.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, run(ExecutionMode.INTERPRETER, 1, false))
        assertEquals(expected, run(ExecutionMode.COMPILED, 1, false))
        val saved = Jit.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 5)) {
                Jit.DEOPT_STRESS = stress
                for (t2 in listOf(false, true)) assertEquals(expected, run(ExecutionMode.ADAPTIVE, 6, t2), "deoptStress=$stress, t2=$t2")
            }
        } finally {
            Jit.DEOPT_STRESS = saved
        }
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
    }

    /** Which functions are such: not one that awaits in any way, nor one with a loop, whose code ART leaves slow inside a handler. */
    @Test
    fun whichFunctions() = Programs.context(ExecutionMode.INTERPRETER, 1).use { ctx ->
        fun code(src: String) = (ctx.eval("($src)").raw as JSClosure).code
        for (s in listOf("async x => x", "async function () { return 1; }", "async function () { async function g() { await 1; } return g; }", "async (x = 1, { y } = {}) => { try { return y; } finally { x++; } }")) {
            val c = code(s)
            assertTrue(c.flags and CodeBlock.PROMISES != 0 && c.isAsync && !c.suspends, s)
        }
        for (s in listOf("async x => await x", "async () => { for await (var x of []) ; }", "async () => { await using x = null; }", "async () => { for (var i = 0; i < 3; i++) ; }", "async o => { for (var k in o) return k; }",
            "async () => { do { } while (false); }", "async (x = await1()) => { while (x) x--; }", "async () => { eval('1'); }", "async function* () { }", "async () => { for (await using x of []) ; }")) {
            val c = code(s)
            assertTrue(c.flags and CodeBlock.PROMISES == 0 && c.isAsync && c.suspends, s)
        }
        for (s in listOf("x => x", "function* () { }")) assertFalse(code(s).isAsync, s)
    }

    /** Inlined where it is called; a promise nobody has is not made. */
    @Test
    fun inlined() {
        val used = Programs.ir("async function g(x) { return x + 1; } function f(i) { return g(i); }", "f", "f(w)")
        assertTrue("PROMISE_OF" in used && !Regex("""\bCALL\b""").containsMatchIn(used), used)
        val unused = Programs.ir("async function g(x) { return typeof x; } function f(i) { g(i); return i; }", "f", "f(w)")
        assertFalse(Regex("""\bCALL\b|PROMISE_OF""").containsMatchIn(unused), unused)
    }
}
