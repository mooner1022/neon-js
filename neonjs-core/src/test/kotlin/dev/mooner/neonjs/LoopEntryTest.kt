package dev.mooner.neonjs

import org.junit.jupiter.api.Test

/** Code compiled while a loop runs: what it takes for granted of the registers there, and of what comes after. */
class LoopEntryTest {
    /** An activation enters a loop's code with registers that hold what the code was not compiled for. */
    @Test
    fun registers() = Programs.assertAsTheInterpreter("loop-entry.js", 55, 6, 100, 300)
}
