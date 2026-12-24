package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** For-of loops of arrays in each other and around exception handlers in the optimizing tier (ArrayLoops, GraphBuilder.resolveHomes). */
class ArrayLoopsTest {
    /** Loops left from handlers, arrays that change, and iterators the program changed; Node.js 24's results. */
    @Test
    fun asTheInterpreter() {
        val source = javaClass.getResource("/array-loops.js")!!.readText()
        val expected = javaClass.getResource("/array-loops.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("array-loops.js", 23)
    }

    /** The outer loop has its iterator among the registers its inner loop's handler reads: neither makes one. */
    @Test
    fun loopsInEachOther() {
        val ir = Programs.ir("function f(m) { var s = 0; for (var r of m) for (var x of r) s += x; return s; }", "f", "f([[1, 2], [3.5]])")
        assertFalse("GET_ITERATOR" in ir || "ITER_STEP 4" in ir || "LoadHome" in ir, ir)
        // what iterating an array is: asked before the outer loop only
        val loop = ir.substring(ir.lastIndexOf('\n', ir.indexOf(" loop\n")) + 1)
        assertFalse("PlainIteration " in loop, ir)
    }

    /** A `try` in the loop: the array is the same after its handler, and the index what it was. */
    @Test
    fun aTryInALoop() {
        val ir = Programs.ir("function g(x) { if (x === 3) throw 'three'; return x; } function f(a) { var s = 0; for (var x of a) { try { s += g(x); } catch (e) { s += e.length; } } return s; }",
            "f", "f([1, 2, 3, 4])")
        assertTrue("CatchValue" in ir, ir)
        assertFalse("GET_ITERATOR" in ir || "ITER_STEP 4" in ir, ir)
        // (s alone is another after the call than before it)
        assertEquals(1, Regex("LoadHome").findAll(ir).count(), ir)
    }
}
