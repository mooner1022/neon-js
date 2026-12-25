package dev.mooner.neonjs

import dev.mooner.neonjs.jit.Jit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What compiled generators read of their frames where they resume: checked to be of the kind they were left with (Graph.resumeKinds). */
class ResumedTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("resumed.js", 53, 6, 40, 1000)

    @Test
    fun numbersStayNumbers() {
        val src = "function* f(n) { for (var i = 0; i < n; i++) yield i; } function sum(n) { var s = 0; for (var x of f(n)) s += x; return s }"
        val ir = Programs.ir(src, "f", "sum(9)")
        assertTrue("ResumeSlot :num" in ir, ir)
    }

    /**
     * A variable put aside in another around a loop and given its value back: where the activation came into the code in
     * the middle of that loop, its frame has what the variable was there, and the suspension after it has to write it.
     */
    @Test
    fun valuePutAsideAroundALoopEntered() {
        val loop = "var t = a; a = 5; for (var i = 0; i < n; i++) a = a + i | 0; var k = a; a = t;"
        val src = """
            function* g(o, n) { var a = o; yield 1; $loop yield k; return a }
            async function h(o, n) { var a = o; await 1; $loop await k; return a }
            // (the loop is what has them compiled: they resume before it in the interpreter)
            var wrong = 0, o = {}, it = g(o, 20000);
            it.next(); it.next(); if (it.next().value !== o) wrong++;
            h(o, 20000).then(v => { if (v !== o) wrong++ });
        """
        val entered = Jit.osrEntered.get()
        NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(100).backgroundCompilation(false).console(null).build().newContext().use {
            it.eval(src)
            it.runJobs()
            assertEquals(0, it.eval("wrong").asInt())
            assertTrue(Jit.osrEntered.get() > entered)
        }
    }
}
