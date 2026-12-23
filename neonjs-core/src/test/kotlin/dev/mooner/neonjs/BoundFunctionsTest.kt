package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Calls of bound functions, compiled as the calls of their targets (JsIr.CHECK_BOUND). */
class BoundFunctionsTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("bound-functions.js", 24, 6, 40, 1000)

    /** The target's body is in place, and nothing of the bound function is left in the loop. */
    @Test
    fun targetsAreInPlace() {
        val src = "function add(a, b) { return a + b } function f(k, n) { var g = add.bind(null, k), s = 0; for (var i = 0; i < n; i++) s += g(i); return s }"
        val ir = Programs.ir(src, "f", "f(1, 9)")
        val loop = ir.substringAfter(" loop\n")
        assertTrue("CheckBound" in ir && "ADD" in loop, ir)
        assertFalse("CheckBound" in loop || "BoundPart" in loop || "CALL" in loop || "CheckClosure" in loop, ir)
    }
}
