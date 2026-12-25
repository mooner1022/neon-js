package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Scopes and closures that only the code compiled sees are not made (docs/OPTIMIZING_TIER.md, "Scopes and functions that are not made"). */
class UnmadeScopesTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("unmade-scopes.js", 80, 6, 40, 1000)

    private fun assertUnmade(src: String, vararg made: String) {
        val ir = Programs.ir(src, "f", "f(w)")
        for (op in listOf("NewEnv", "CopyEnv", "MAKE_CLOSURE", "EnvLoad", "STORE_ENV", " CALL")) assertEquals(op in made, op in ir, "$op\n$ir")
    }

    /** What is called in place, a callback of an array method, and a loop's environment for each turn: numbers in registers. */
    @Test
    fun notMade() {
        assertUnmade("function adder(a) { return function (b) { return a + b; }; } function f(i) { return adder(i)(1); }")
        assertUnmade("var A = [1, 2, 3]; function f(i) { let s = 0; A.forEach(x => { s += x; }); return s; }")
        assertUnmade("function f(i) { let s = 0; for (let k = 0; k < 3; k++) { const g = () => k * 2; s += g(); } return s; }")
        assertUnmade("function f(i) { let c = 0; const inc = () => { c++; }; for (var k = 0; k < 3; k++) inc(); return c; }")
    }

    /** What something else takes is made, with what it holds; the rest is not. */
    @Test
    fun made() {
        assertUnmade("function f(i) { let c = 0; const inc = () => { c++; }; inc(); return inc; }", "NewEnv", "MAKE_CLOSURE", "EnvLoad", "STORE_ENV")
        assertUnmade("function f(i) { let c = 0; { let d = i; const g = () => d; c += g(); } return () => i; }", "NewEnv", "MAKE_CLOSURE", "STORE_ENV")
    }
}
