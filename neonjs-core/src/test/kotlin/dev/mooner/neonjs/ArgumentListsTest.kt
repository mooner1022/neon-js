package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Arguments given as lists (ArgumentLists), URI escapes, `a.at(k)` of a constant as an element, and numbers only compared. */
class ArgumentListsTest {
    @Test
    fun asTheInterpreter() {
        val source = javaClass.getResource("/argument-lists.js")!!.readText()
        val expected = javaClass.getResource("/argument-lists.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("argument-lists.js", expected.lines().size)
    }

    /** A typed array's own `length` is what CreateListFromArrayLike reads (V8 does not look at it), once. */
    @Test
    fun aTypedArraysOwnLength() = Programs.context(ExecutionMode.INTERPRETER, 1).use { ctx ->
        ctx.eval("var n = 0, a = new Uint8Array([65, 66, 67]); Object.defineProperty(a, 'length', { get() { n++; return this.many; } }); a.many = 2;")
        assertEquals("AB 66 2 3", ctx.eval("[String.fromCharCode.apply(null, a), Math.max.apply(null, a), (function () { return arguments.length; }).apply(null, a), n].join(' ')").asString())
        assertEquals("ABC\\u0000 NaN true", ctx.eval("a.many = 4; [String.fromCharCode.apply(null, a), Math.max.apply(null, a), (function () { return arguments[3] === undefined; }).apply(null, a)].join(' ')").asString().replace("\u0000", "\\u0000"))
    }

    @Test
    fun atOfAConstant() {
        val ir = Programs.ir("function f(a) { return a.at(-1) + a.at(0); }", "f", "f([1, 2])")
        assertFalse("Direct" in ir, ir)
        assertEquals(2, Regex("ElemLoad").findAll(ir).count(), ir)
        // where there was no such element the method is called, once
        val none = Programs.ir("function f(a) { return a.at(-1); }", "f", "f([])")
        assertTrue("ElemLoad" in none || "Direct" in none, none)
    }

    /** Such an element that was always a number is one from there on: the sum does not run code, and the read leaves the loop. */
    @Test
    fun atOfAConstantInALoop() {
        val ir = Programs.ir("function f(a, n) { var s = 0; for (var i = 0; i < n; i++) s += a.at(-1); return s; }", "f", "f([1, 2], 9)")
        val loop = ir.indexOf(" loop")
        assertTrue(ir.indexOf("ElemLoad") in 0 until loop, ir)
        assertFalse("CheckEpoch" in ir.substring(loop), ir)
    }

    /** An ordinary object as a dictionary of numbers: its entries are found and written without boxes, as the interpreter does. */
    @Test
    fun arrayIndicesOfObjects() {
        val source = javaClass.getResource("/index-keys.js")!!.readText()
        val expected = javaClass.getResource("/index-keys.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("index-keys.js", expected.lines().size)
    }

    /** Elements only compared stay the doubles they are; one compared with a counter is an int as that is. */
    @Test
    fun numbersOnlyCompared() {
        val ir = Programs.ir("function f(a) { var n = 0; for (var i = 1; i < a.length; i++) if (a[i - 1] < a[i]) n++; return n; }", "f", "f([1, 2, 3])")
        assertFalse("CheckInt32" in ir, ir)
        val both = Programs.ir("function f(a, n) { var s = 0; for (var i = 0; i < n; i++) s += a[i]; return s; }", "f", "f([1, 2, 3], 3)")
        assertTrue("CheckInt32" in both, both)
    }
}
