package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Object literals made in place (MadeObjects), absent properties (JsIr.CHECK_ABSENT) and branches decided by what is known (KnownValues). */
class LiteralsTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("literals.js", 36)

    /** Literals that start with a spread (runtime.SpreadSite); the results are Node.js 24's. */
    @Test
    fun spreads() {
        Programs.assertAsTheInterpreter("spread-literals.js", 1100, 6, 40)
        val expected = javaClass.getResource("/spread-literals.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(javaClass.getResource("/spread-literals.js")!!.readText()).asString() })
    }

    /** Such literals are made of the sources' properties: nothing copied by a call, and no object where only its properties are read. */
    @Test
    fun spreadsInPlace() {
        for (literal in listOf("{ ...o, a: i }", "{ ...o, z: i, a: 1 }", "{ ...o, ...p }", "{ ...p, a: 0, ...o, a: i }", "{ ...{ ...o, a: i }, q: 1 }")) {
            val ir = Programs.ir("var o = { a: 1, b: 2 }, p = { a: 3, c: 4 }; function f(n) { var s = 0; for (var i = 0; i < n; i++) { var r = $literal; s += r.a + r.b } return s }", "f", "f(9)")
            val loop = loopOf(ir)
            assertFalse("SPREAD_OBJECT" in loop || "COPY_DATA_PROPS" in loop || "DEFINE_FIELD" in loop || "NewInstance" in loop, "$literal\n$ir")
        }
    }

    private fun loopOf(ir: String) = ir.substring(ir.indexOf(" loop\n"))

    /** An argument left out is undefined, one given is not: the defaults' tests go, with what only the other way reached. */
    @Test
    fun defaultsAreDecidedInACall() {
        val ir = Programs.ir("function d(a, b = 2, c = a + b) { return a + b + c } function f(n) { var s = 0; for (var i = 0; i < n; i++) s += d(i) + d(i, 1); return s }", "f", "f(9)")
        assertFalse("UNDEFINED" in ir || "CheckTdz" in ir || "CALL" in ir, ir)
        assertEquals(1, Regex("Branch").findAll(ir).count(), ir)
    }

    /** The options object nobody passed is not made, nor its properties looked for in the loop. */
    @Test
    fun optionsLeftOut() {
        val ir = Programs.ir("function o(x, { scale = 1, shift = 0 } = {}) { return x * scale + shift } function f(n) { var s = 0; for (var i = 0; i < n; i++) s += o(i); return s }", "f", "f(9)")
        val loop = loopOf(ir)
        assertFalse("NewInstance" in loop || "NEW_OBJECT" in loop || "GET_PROP" in loop || "CheckAbsent" in loop || "CheckChain" in loop, ir)
    }

    /** `?.` and `??` after a property that is absent: the shape is checked, once for the loop, and nothing read. */
    @Test
    fun absentProperty() {
        val ir = Programs.ir("var box = { x: 1 }; function f(o, n) { var s = 0; for (var i = 0; i < n; i++) s += o.y?.z ?? 2; return s }", "f", "f(box, 9)")
        assertTrue("CheckAbsent" in ir, ir)
        assertFalse("GET_PROP" in ir || "CheckAbsent" in loopOf(ir), ir)
    }

    /** A literal only some passes keep is made where it is kept. */
    @Test
    fun madeWhereItIsKept() {
        val ir = Programs.ir("var kept = []; function f(n) { for (var i = 0; i < n; i++) { var o = { i: i, sq: i * i }; if (o.sq % 5 === 1) kept.push(o) } }", "f", "f(9)")
        val made = ir.indexOf("NewInstance")
        assertTrue(made > ir.indexOf("SEQ") && made < ir.indexOf("arrayPush"), ir)
        assertFalse("NEW_OBJECT_LITERAL" in ir, ir)
    }

    /** One written and read again in a call and out of it, and never kept, is not made. */
    @Test
    fun notMade() {
        val ir = Programs.ir("function p(x, y) { return { x: x, y: y } } function f(i) { var o = p(i, 1); o.y += o.x; return o.x + o.y }", "f", "f(3)")
        assertFalse("NewInstance" in ir || "AddSlot" in ir || "LoadSlot v" in ir && "CALL" in ir, ir)
    }
}
