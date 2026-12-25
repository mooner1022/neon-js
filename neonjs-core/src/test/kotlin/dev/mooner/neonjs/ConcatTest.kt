package dev.mooner.neonjs

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Strings made of several parts at once (runtime.Concat, the bytecode's CONCAT) and Number.prototype.toString in place. */
class ConcatTest {
    private fun context(mode: ExecutionMode, threshold: Int, t2: Boolean = true): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(threshold).backgroundCompilation(false).console(null).build().newContext()
        ctx.agent.config.tier2 = t2
        return ctx
    }

    /** The interpreter's results in both tiers, wherever an exit is taken. */
    @Test
    fun asTheInterpreter() {
        val src = javaClass.getResource("/concat.js")!!.readText()
        fun run(mode: ExecutionMode, threshold: Int, t2: Boolean = true) = context(mode, threshold, t2).use { it.eval(src).asString() }
        val expected = run(ExecutionMode.INTERPRETER, 1)
        assertTrue(expected.lines().size >= 80, "${expected.lines().size} lines")
        assertEquals(expected, run(ExecutionMode.COMPILED, 1, t2 = false))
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

    /** Operands are converted from left to right, each before the next one is evaluated. */
    @Test
    fun orderOfConversions() = context(ExecutionMode.INTERPRETER, 1).use { ctx ->
        ctx.eval("var log = ''; function o(k) { log += 'e' + k; return { valueOf: function () { log += 'v' + k; return k; }, toString: function () { log += 's' + k; return 't' + k; } }; }")
        assertEquals("x12:3 e1v1e2v2e3v3", ctx.eval("log = ''; var r = 'x' + o(1) + o(2) + ':' + o(3); r + ' ' + log").asString())
        assertEquals("1object e1e2v1", ctx.eval("log = ''; var r = o(1) + typeof o(2); r + ' ' + log").asString())
        assertEquals("t1t2 e1s1e2s2", ctx.eval("log = ''; var r = `\${o(1)}\${o(2)}`; r + ' ' + log").asString())
    }

    /** The parts are one instruction, and the number's method is neither read by name nor called. */
    @Test
    fun oneInstruction() = context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        ctx.eval("function f(n) { var r; for (var i = 0; i < n; i++) r = 'item' + i + ':' + (i * 7 % 11).toString(36); return r } for (var k = 0; k < 40; k++) f(20)")
        val ir = IrPrinter.print(IrBuilder((ctx.eval("f").raw as JSClosure).code, ints = true, elems = true).build())
        assertEquals(1, Regex("""\bCONCAT 4\b""").findAll(ir).count(), ir)
        assertTrue("NumberString 36" in ir, ir)
        assertFalse(Regex("""\b(CALL|GET_PROP|TO_PART)\b""").containsMatchIn(ir), ir)
    }

    /** A string that grows past the limit ends the script as before, whatever makes it. */
    @Test
    fun lengthLimit() {
        for (body in listOf("s = s + s + 'x' + 1", "s = `\${s}\${s}-`", "s += 'a' + s"))
            context(ExecutionMode.INTERPRETER, 1).use { ctx ->
                val e = assertThrows(NeonException::class.java) { ctx.eval("var s = 'abc'; for (;;) $body") }
                assertTrue("Invalid string length" in e.message!!, "$body: $e")
            }
    }
}
