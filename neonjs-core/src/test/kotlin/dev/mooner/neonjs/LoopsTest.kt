package dev.mooner.neonjs

import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What is made once instead of at every turn of a loop: strings that grow (Appends), and scopes (T2Code.startedAgain). */
class LoopsTest {
    @Test
    fun appendedStrings() = Programs.assertAsTheInterpreter("appended-strings.js", 250, 6, 40)

    @Test
    fun stringsAreClosedBeforeOthersHaveThem() {
        val ir = Programs.ir("var a = []; function f(n) { var s = ''; for (var i = 0; i < n; i++) { s += 'x'; if (i & 1) a.push(s) } return s }", "f", "f(9)")
        val lines = ir.lines()
        assertTrue(lines.any { "ADD in place" in it }, ir)
        for (use in listOf("arrayPush", "Return")) assertTrue("CloseString" in lines[lines.indexOfFirst { use in it } - 1], ir)
    }

    /** The string before the last turn's is still to be read: a new one is made then. */
    @Test
    fun aStringReadLaterIsNotAppendedTo() {
        val ir = Programs.ir("function f(n) { var s = '', p; for (var i = 0; i < n; i++) { p = s; s += 'x' } return p }", "f", "f(9)")
        val at = ir.lines().indexOfFirst { "ADD in place" in it }
        assertTrue(at > 0 && "CloseString" in ir.lines()[at - 1], ir)
    }

    /**
     * A function whose loops asked for its code gets one they can be entered at, which makes the scope its closures have;
     * called again, one for the calls, which does not. A loop goes on in the first, whichever is installed.
     */
    @Test
    fun aFunctionCalledAgainGetsCodeForItsCalls() {
        val src = "function f(n, o) { var s = 0; for (var i = 0; i < n; i++) { [i, 1].forEach(x => { s += x }); if (i === 9) s += o.v } return s }"
        fun run(mode: ExecutionMode): String = Programs.context(mode, 200).use { ctx ->
            val before = T2.forCalls.get()
            ctx.eval(src)
            val out = ArrayList<String>()
            for (call in listOf("f(200000, { v: 1 })", "f(20, { v: 1 })", "f(20, { v: 1 })")) out.add(ctx.eval(call).toString())
            if (mode == ExecutionMode.ADAPTIVE) {
                assertTrue(T2.forCalls.get() > before)
                val code = (ctx.eval("f").raw as JSClosure).code.compiled as T2Code
                val loops = code.atLoops!!
                assertTrue(loops.osrPcs.isNotEmpty() && loops.osrPcs.all { code.enteredAt(it) != null })
            }
            // (exits in either, and what is compiled after them)
            for (call in listOf("f(100000, { v: 1 })", "f(100000, { get v() { return 2.5 } })", "f(100000, { v: 'x' }).slice(-40)", "f(20, { v: 1 })")) {
                out.add(ctx.eval(call).toString())
            }
            out.joinToString()
        }
        assertEquals(run(ExecutionMode.INTERPRETER), run(ExecutionMode.ADAPTIVE))
    }
}
