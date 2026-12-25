package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Global variables read and written in compiled code (JsIr.GLOBAL_BINDING, GLOBAL_OBJECT). */
class GlobalVariablesTest {
    @Test
    fun program() = Programs.assertAsTheInterpreter("globals.js", 41, 6, 40, 1000)

    /** Scripts run one after another in one context: declarations of later ones hide what code compiled before reads. */
    private fun plain(vararg scripts: String): List<String> {
        fun one(ctx: NeonContext, s: String) = try { ctx.eval(s).asString() } catch (e: Exception) { e.message!!.substringBefore(':') }
        fun run(mode: ExecutionMode) = Programs.context(mode, 6).use { ctx -> scripts.map { one(ctx, it) } }
        val expected = run(ExecutionMode.INTERPRETER)
        assertEquals(expected, run(ExecutionMode.ADAPTIVE))
        return expected
    }

    @Test
    fun aLaterLexicalVariableHidesAProperty() {
        val r = plain(
            "globalThis.x = 1; function f(n) { let s = 0; for (let i = 0; i < n; i++) { s += x; x = x + 1; } return s; } for (let r = 0; r < 60; r++) f(5); '' + x",
            "let x = 1000; '' + f(3) + ' ' + x + ' ' + globalThis.x",
            "for (let r = 0; r < 60; r++) f(5); '' + x + ' ' + globalThis.x",
            "let other = 1; '' + f(2) + ' ' + x + ' ' + other",
        )
        assertEquals(listOf("301", "3003 1003 301", "1303 301", "2607 1305 1"), r)
    }

    @Test
    fun aScriptThatStopsLeavesItsVariablesUninitialized() {
        val r = plain(
            "function f() { return y; } function g(v) { y = v; return 'set'; } for (let r = 0; r < 60; r++) { try { f(); } catch (e) {} } 'ready'",
            "null.x; let y = 1;",
            "let n = 0; for (let r = 0; r < 60; r++) { try { f(); } catch (e) { n += e instanceof ReferenceError; } try { g(1); } catch (e) { n += e instanceof ReferenceError; } } '' + n",
        )
        assertEquals("120", r[2])
    }

    @Test
    fun aFrozenGlobalObject() {
        val r = plain(
            "var z = 1; let w = 1; function f(v) { z = v; w = v; return z + ' ' + w; } for (let r = 0; r < 60; r++) f(r); f(5)",
            "Object.freeze(globalThis); f(6)",
            "for (let r = 0; r < 60; r++) f(r); f(7)",
        )
        assertEquals(listOf("5 5", "5 6", "5 7"), r)
    }

    /** One engine's code runs in each of its contexts: their global variables are their own. */
    @Test
    fun contextsHaveTheirOwn() {
        val src = "var a = 0; let b = 0; function f(n) { for (let i = 0; i < n; i++) { a += 1; b += 2; } return a + ' ' + b; } for (let r = 0; r < 60; r++) f(3); f(1)"
        val engine = NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(6).backgroundCompilation(false).console(null).build()
        engine.newContext().use { one ->
            one.agent.config.tier2 = true
            engine.newContext().use { two ->
                two.agent.config.tier2 = true
                assertEquals("181 362", one.eval(src).asString())
                assertEquals("181 362", two.eval("let first = 1; $src").asString())
                assertEquals("182 364", one.eval("f(1)").asString())
                assertEquals("183 366", two.eval("f(2)").asString())
                assertEquals("183 366", one.eval("f(1)").asString())
            }
        }
    }

    /** The checks leave the loop, and numbers are read and written without boxes. */
    @Test
    fun loopsKeepNoChecks() {
        val ir = Programs.ir("var a = 0; let b = 0; function f(n) { for (let i = 0; i < n; i++) { a += i; b += i; } }", "f", "f(9)")
        val loop = ir.substringAfter(" loop\n")
        assertFalse("CheckEpoch" in loop || "GlobalObject" in loop || "GlobalBinding" in loop, ir)
        assertTrue("CellStore" in loop && "StoreGlobalLex" in loop && "GlobalObject" in ir, ir)
    }

    /** The values of constants are the code's own (GlobalIC.value); Node.js 24's results. */
    @Test
    fun constants() {
        val source = javaClass.getResource("/global-constants.js")!!.readText()
        val expected = javaClass.getResource("/global-constants.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("global-constants.js", 40, 6, 20)
        val ir = Programs.ir("const M = 0.25, N = 8; function f(n) { let s = 0; for (let i = 0; i < n; i++) s += (i % N) * M; return s; }", "f", "f(9)")
        assertTrue("0.25" in ir && "GlobalBinding" in ir && "LoadGlobalLex" !in ir, ir)
    }

    /** ... of the context the code runs in: another one's leave it. */
    @Test
    fun contextsHaveTheirOwnConstants() {
        val src = "const C = k, D = k + k; function f(n) { let s = C; for (let i = 0; i < n; i++) s += D; return s + ' ' + C; } function g() { C; return D; } for (let r = 0; r < 60; r++) { f(3); g(); } f(1) + ' ' + g()"
        val engine = NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(6).backgroundCompilation(false).console(null).build()
        val values = listOf("3", "0.5", "7n", "true", "'s'", "3")
        val results = listOf("9 3 6", "1.5 0.5 1", "21 7 14", "3 true 2", "sss s ss", "9 3 6")
        val contexts = values.map { v -> engine.newContext().also { it.agent.config.tier2 = true; it.eval("var k = $v") } }
        try {
            assertEquals(results, contexts.map { it.eval(src).asString() })
            assertEquals(results, contexts.map { it.eval("f(1) + ' ' + g()").asString() })
        } finally {
            contexts.forEach { it.close() }
        }
    }
}
