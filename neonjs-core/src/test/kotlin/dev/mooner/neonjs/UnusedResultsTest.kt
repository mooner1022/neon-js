package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** What the optimizing tier leaves out because nothing uses it, and the checks that stay (Inst.relied, OpInfo.REMOVABLE). */
class UnusedResultsTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("unused-results.js", 110)

    /** A property read for nothing may be a getter's of another object, or an error: its check stays. */
    @Test
    fun loadStays() {
        val ir = Programs.ir("function f(p) { p.x; return 1 }", "f", "f({ x: 1 })")
        assertTrue("LoadSlot" in ir, ir)
    }

    /** Arithmetic nothing uses goes, the checks that its operands are numbers do not. */
    @Test
    fun arithmeticGoes() {
        val ir = Programs.ir("function f(a, b) { a * b + 1; return 1 }", "f", "f(1, 2)")
        assertFalse("MUL" in ir || "ADD" in ir, ir)
        assertEquals(2, Regex("CheckNumber").findAll(ir).count(), ir)
    }

    /** A check that nothing took for granted goes. */
    @Test
    fun checkGoes() {
        val ir = Programs.ir("function f(a) { var b = a; return 1 }", "f", "f(1)")
        assertFalse("Check" in ir, ir)
    }

    /** One that decided a branch stays. */
    @Test
    fun checkDecides() {
        val ir = Programs.ir("function f(a) { if (a === undefined) return 0; return 1 }", "f", "f(1)")
        assertTrue("CheckNumber" in ir && "Branch" !in ir, ir)
    }
}
