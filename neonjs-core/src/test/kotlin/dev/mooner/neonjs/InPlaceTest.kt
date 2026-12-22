package dev.mooner.neonjs

import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What the optimizing tier makes in place of strings, builtins, comparisons and arithmetic whose low bits are used. */
class InPlaceTest {
    private fun context(mode: ExecutionMode, threshold: Int = 1 shl 30): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(threshold).backgroundCompilation(false).console(null).build().newContext()
        ctx.agent.config.tier2 = true
        return ctx
    }

    private fun graph(src: String, name: String, warmUp: String): String = context(ExecutionMode.ADAPTIVE).use { ctx ->
        ctx.eval(src)
        ctx.eval(warmUp)
        IrPrinter.print(IrBuilder((ctx.eval(name).raw as JSClosure).code, ints = true, elems = true).build())
    }

    /** Edge cases of all of it: the interpreter's results. */
    @Test
    fun asTheInterpreter() {
        val src = javaClass.getResource("/in-place.js")!!.readText()
        fun run(mode: ExecutionMode, threshold: Int) = context(mode, threshold).use { it.eval(src); it.eval("done").asString() }
        val expected = run(ExecutionMode.INTERPRETER, 1)
        assertTrue(expected.lines().size >= 150)
        assertEquals(expected, run(ExecutionMode.ADAPTIVE, 6))
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
    }

    @Test
    fun aHashIsMadeOfInts() {
        val ir = graph("function hash(s) { var h = 0; for (var i = 0; i < s.length; i++) h = h * 31 + s.charCodeAt(i) | 0; return h }", "hash", "hash('some text to hash')")
        assertTrue(Regex("Mul.*:int wraps|MUL.*:int wraps").containsMatchIn(ir) && Regex("(?i) add .*:int wraps").containsMatchIn(ir), ir)
        // (`c` may be a string after all: the exit makes the exact product)
        assertTrue("HeldNumber" !in ir || "virtual" in ir, ir)
    }

    @Test
    fun charactersComparedMakeNoStrings() {
        val ir = graph("function digits(s) { var n = 0; for (var i = 0; i < s.length; i++) { var c = s[i]; if (c >= '0' && c <= '9') n++ } return n }", "digits", "digits('a1b22')")
        assertTrue("CharCode" in ir && "CharAt" !in ir, ir)
        val kept = graph("function f(s) { var r = 0; for (var i = 0; i < s.length; i++) { var c = s[i]; if (c === 'x') r = c } return r }", "f", "f('axb')")
        assertTrue("CharAt" in kept, kept)
    }

    /** `wrong + h * 65537 | 0` is not exact where the numbers may pass 2^53: checked, or a double. */
    @Test
    fun productsPastTheExactRangeDoNotWrap() {
        val ir = graph("function f(a, b) { var h = 1; for (var i = 0; i < a.length; i++) h = (a[i] | 0) * (b[i] | 0) + h | 0; return h }", "f", "f([1, 2], [3, 4])")
        assertTrue(Regex("(?i) mul .*wraps").find(ir) == null, ir)
    }
}
