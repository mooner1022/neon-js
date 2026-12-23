package dev.mooner.neonjs

import org.junit.jupiter.api.Test

/** 32-bit arithmetic of numbers past what an int, and past what a double, holds exactly (IrBuilder.lowBits, unwrap). */
class LowBitsTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("low-bits.js", 100, 3, 6, 40, 1000)
}
