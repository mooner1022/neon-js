package dev.mooner.neonjs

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
}
