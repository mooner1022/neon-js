package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Variables of environments, `this` and guards, read once where nothing changes them (jit.opt.KnownShapes, Licm). */
class EnvironmentsTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("environments.js", 50)

    private fun loop(ir: String) = ir.substringAfter(" loop\n").substringBefore("Goto")
    private fun count(ir: String, op: String) = Regex("\\b$op\\b").findAll(ir).count()

    /** A constant is read before a loop, whatever the loop calls; a variable is read again after a call. */
    @Test
    fun constantsLeaveLoops() {
        val src = "var f = (() => { const K = 3; let n = 0; function f(k, g) { var s = 0; for (var i = 0; i < k; i++) { g(i); s += K + n } return s } f.set = v => { n = v }; return f })()"
        val ir = Programs.ir(src, "f", "f(9, encodeURI)")
        assertEquals(1, count(ir, "constant"), ir)
        assertTrue("constant" !in ir.substringAfter(" loop\n"), ir)
        assertTrue("EnvLoad" in ir.substringAfter(" loop\n"), ir)
    }

    @Test
    fun aVariableIsReadOnce() {
        val src = "var f = (() => { let n = 1; return (a, g) => { var r = n + n * n; g(a); return r + n } })()"
        val ir = Programs.ir(src, "f", "f(9, encodeURI)")
        assertEquals(2, count(ir, "EnvLoad"), ir)
        // what was stored is what is read
        val stored = Programs.ir("var f = (() => { var n = 1; return a => { n = a; return n + n } })()", "f", "f(9)")
        assertEquals(0, count(stored, "EnvLoad"), stored)
    }

    /** A scope made in the loop: its constants are of the turn. */
    @Test
    fun aTurnsConstantsStay() {
        val ir = Programs.ir("function f(k) { var s = 0; for (let i = 0; i < k; i++) { const c = i; var g = () => c; s += c } return s }", "f", "f(9)")
        assertTrue("EnvLoad" !in ir.substringBefore(" loop\n"), ir)
    }

    /** The shape of `this` is checked once, and before a loop that keeps it. */
    @Test
    fun thisIsOneObject() {
        val src = "class P { constructor() { this.a = 1; this.b = 2 } sum(k) { var s = 0; for (var i = 0; i < k; i++) s += this.a * this.b; return s } }"
        val ir = Programs.ir(src, "P.prototype.sum", "new P().sum(9)")
        assertEquals(1, count(ir, "LOAD_THIS"), ir)
        assertTrue("LoadSlot" !in ir.substringAfter(" loop\n"), ir)
    }
}
