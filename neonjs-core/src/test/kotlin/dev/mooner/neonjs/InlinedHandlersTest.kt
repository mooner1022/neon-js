package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Functions with exception handlers compiled in place where they are called, and for-of loops of arrays without an iterator. */
class InlinedHandlersTest {
    /** Values, objects, strings and calls around handlers, and iterators changed in the middle of loops; Node.js 24's results. */
    @Test
    fun asTheInterpreter() {
        val source = javaClass.getResource("/inlined-handlers.js")!!.readText()
        val expected = javaClass.getResource("/inlined-handlers.txt")!!.readText().trimEnd('\n')
        // (how a stack trace names the script's own code is not compared)
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("inlined-handlers.js", 38)
    }

    @Test
    fun aHandlerIsPartOfTheCaller() {
        val ir = Programs.ir(
            "function g(o) { try { if (o.a > 1) throw o.a; return 0; } catch (e) { return e * 3; } } function f(o, k) { var s = k * 2; s += g(o); return s + k; }",
            "f", "f({ a: w % 4 }, 2)",
        )
        assertTrue("InlineEnter" in ir && "Try" in ir && "CatchValue" in ir, ir)
        assertFalse("CALL " in ir, ir)
    }

    /** What reads properties of known shapes, leaving the code where they are not, throws nothing: the call leaves no trace. */
    @Test
    fun aHandlerThatNothingReachesGoes() {
        val ir = Programs.ir("function g(o) { try { return o.a.b; } catch (e) { return -1; } } function f(o) { return g(o) + 1; }", "f", "f({ a: { b: 1 } })")
        assertTrue("InlineEnter quiet" in ir, ir)
        assertFalse("CALL " in ir || "Try" in ir || "CatchValue" in ir || "SET_ENV" in ir, ir)
    }

    /** A pattern's reads of an array throw nothing: neither the iterator nor its handler is left. */
    @Test
    fun aPatternOfAParameterLeavesNoHandler() {
        val ir = Programs.ir("function g([a, b]) { return a + b; } function f(p) { return g(p) * 2; }", "f", "f([1, 2])")
        assertTrue("ArrayItem" in ir, ir)
        assertFalse("CatchValue" in ir || "Try" in ir || "GET_ITERATOR" in ir || "CALL " in ir, ir)
    }

    /** What a finally block goes on to is known where it is reached in one way only; so is the call's result, a number. */
    @Test
    fun aFinallyBlockReachedInOneWay() {
        val ir = Programs.ir("var c = 0; function g(o, i) { try { o.v = i; return o.v; } finally { c++; } } function f(o, i) { return g(o, i * 2) + 1; }", "f", "f({ v: 1 }, 2)")
        assertTrue("InlineEnter quiet" in ir && "StoreSlot" in ir && "CellStore" in ir, ir)
        assertFalse("Switch" in ir || "CatchValue" in ir || "Throw " in ir, ir)
    }

    /** An array literal given to a function compiled in place that takes it apart is not made; nor is that call recorded, its loop or not. */
    @Test
    fun aLiteralTakenApartByTheCalleeIsNotMade() {
        val ir = Programs.ir("function g([a, b]) { return a - b; } function f(i) { return g([i, 1]) * 2; }", "f", "f(3)")
        assertFalse(Regex("ArrayLiteral (?!.*virtual)").containsMatchIn(ir) || "PlainIterable" in ir || "CALL " in ir, ir)
        val loop = Programs.ir("function g(a) { var s = 0; for (var x of a) s += x; return s; } function f(a) { return g(a) + 1; }", "f", "f([1, 2])")
        assertTrue("InlineEnter quiet" in loop && "ArrayStep" in loop, loop)
    }

    @Test
    fun aLoopOfAnArrayMakesNoIterator() {
        val ir = Programs.ir("function f(a) { var s = 0; for (const x of a) { if (x > 90) break; s += x; } return s; }", "f", "f([1, 2, 3])")
        assertTrue("ArrayStep" in ir, ir)
        assertFalse("GET_ITERATOR" in ir || "ITER_STEP " in ir || "ITER_CLOSE " in ir, ir)
        assertFalse(Regex("HeldIterator (?!.*virtual)").containsMatchIn(ir), ir)
    }

    /** Where something else was iterated, the iterator stays. */
    @Test
    fun aLoopOfOtherThingsKeepsItsIterator() {
        val ir = Programs.ir("function f(a) { var s = ''; for (const x of a) s += x; return s; }", "f", "f(i % 2 ? [1, 2] : new Set([3]))".replace("i % 2", "Math.random() < 0.5"))
        assertTrue("GET_ITERATOR" in ir, ir)
        assertFalse("ArrayStep" in ir, ir)
    }
}
