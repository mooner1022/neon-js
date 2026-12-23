package dev.mooner.neonjs

import org.junit.jupiter.api.Test

/** Built-in constructors the optimizing tier calls as static methods (builtins.Direct). */
class BuiltinConstructorsTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("builtin-constructors.js", 30, 6, 40, 1000)
}
