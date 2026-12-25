package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Integer arithmetic made on ints that wrap around, for only its low 32 bits are used (IrBuilder.lowBits, intArith): what
 * holds a number for the interpreter (exits, suspensions, the records of calls compiled inlined) holds all of it.
 */
class LowBitsTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("low-bits.js", 80, 6, 40, 1000)

    /** An async function's, in default settings: the tier makes the code of what suspends without speculating too. */
    @Test
    fun acrossAnAwait() {
        NeonEngine.builder().console(null).build().newContext().use { c ->
            c.eval("var last; async function k(a, b) { let c = (a | 0) + (b | 0); let d = c | 0; await d; last = c } for (var i = 0; i < 20000; i++) k(i, 1)")
            c.runEventLoop(5_000)
            c.eval("k(2147483647, 5)")
            c.runEventLoop(5_000)
            assertEquals(2147483652.0, c.eval("last").asDouble())
        }
    }
}
