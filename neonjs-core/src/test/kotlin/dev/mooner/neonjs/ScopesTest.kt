package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Scopes entered and closures made in the optimizing tier's code (docs/OPTIMIZING_TIER.md, "Environments as values"). */
class ScopesTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("scopes.js", 20, 6, 40, 1000)

    /** A function that enters a scope or makes a closure is made in place where it is called, and so is what it returns. */
    @Test
    fun inPlace() {
        val made = Programs.ir("function adder(a) { return function (b) { return a + b; }; } function f(i) { return adder(i)(1); }", "f", "f(w)")
        assertEquals(2, made.lines().count { "InlineEnter" in it }, made)
        assertFalse(" CALL" in made, made)
        val turn = Programs.ir("function sum(n) { let s = 0; for (let i = 0; i < n; i++) { let j = i; const g = () => j + i; s += g(); } return s; } function f(i) { return sum(3); }", "f", "f(w)")
        assertFalse(" CALL" in turn, turn)
    }
}
