package dev.mooner.neonjs

import org.junit.jupiter.api.Test

/** Element accesses by one key, compiled as the property's (compiler.KeyedSite), and template objects. */
class KeyedAccessTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("keyed-access.js", 35, 6, 40, 1000)
}
