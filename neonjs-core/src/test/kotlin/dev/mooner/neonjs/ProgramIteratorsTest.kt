package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** for-of over iterators the program makes: the optimizing tier builds `next` into the loop (IrBuilder.iterNext). */
class ProgramIteratorsTest {
    @Test
    fun loopsAsTheInterpreter() = Programs.assertAsTheInterpreter("program-iterators.js", 100, 6, 40)

    /** The results are Node.js 24's. */
    @Test
    fun loopsAsNode() {
        val src = javaClass.getResource("/program-iterators.js")!!.readText()
        val expected = javaClass.getResource("/program-iterators.txt")!!.readText().trimEnd('\n')
        for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.ADAPTIVE)) {
            assertEquals(expected, Programs.context(mode, 6).use { it.eval(src).asString() }, "$mode")
        }
    }

    /** The entries of an array, taken apart by the loop, are not made (Iteration.stepEntry); the results are Node.js 24's. */
    @Test
    fun entriesOfArrays() {
        Programs.assertAsTheInterpreter("array-entries.js", 700, 6, 40)
        val expected = javaClass.getResource("/array-entries.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(javaClass.getResource("/array-entries.js")!!.readText()).asString() })
    }

    private fun ir(next: String) = Programs.ir(
        "var mk = (value, done) => ({ value, done }), r = {}; function make(n) { var i = 0; return { [Symbol.iterator]() { return this }, next() { $next } } } " +
            "function f(it) { var s = 0; for (var x of it) s += x; return s }", "f", "f(make(9))",
    )

    /** The objects `next` returns are not made: the loop has what they would be made of. */
    @Test
    fun resultObjectsAreNotMade() {
        for (next in listOf(
            "return i < n ? { value: i++, done: false } : { value: undefined, done: true }",
            "if (i >= n) return { done: true }; return { done: false, value: i++ }",
            "var v = i++; return { value: v, done: v >= n }",
            "if (i === n) return { value: 'end', done: 1 }; i++; if (i & 1) return { value: i, done: 0 }; return { value: -i, done: '' }",
            "return i < n ? mk(i++, false) : mk(0, true)",
        )) {
            val ir = ir(next)
            assertTrue("InlineEnter" in ir, ir)
            assertFalse("NewInstance" in ir || "ITER_RESULT_STEP" in ir || "ITER_STEP" in ir, ir)
        }
    }

    /** `done` that the object has not is its prototype's, and another object's is read when the step ends. */
    @Test
    fun otherResultsAreRead() {
        for (next in listOf("return i < n ? { value: i++ } : { done: true }", "r.value = i; r.done = i++ >= n; return r")) {
            val ir = ir(next)
            assertTrue("InlineEnter" in ir && "ITER_RESULT_STEP" in ir, ir)
        }
    }

    /** What throws in `next`, or in reading its result, does not close the iterator; what throws in the loop does. */
    @Test
    fun onlyTheLoopClosesTheIterator() {
        val src = "var closed; function make(at, how) { var i = 0; return { [Symbol.iterator]() { return this }, return() { closed++; return {} }, " +
            "next() { if (i === at) { if (how === 0) throw 'next'; if (how === 1) return 1; if (how === 2) return { get done() { throw 'done' } } } return { value: i++, done: false } } } } " +
            "function f(it, stop) { for (var x of it) if (x === stop) throw 'loop' } " +
            "function run(at, how, stop) { closed = 0; try { f(make(at, how), stop) } catch (e) { return (e.name ?? e) + closed } } "
        Programs.context(ExecutionMode.ADAPTIVE, 6).use { ctx ->
            ctx.eval(src + "for (var i = 0; i < 40; i++) run(9, i % 3, i & 1 ? 5 : -1)")
            assertEquals("next0 TypeError0 done0 loop1", ctx.eval("[run(30, 0, -1), run(30, 1, -1), run(30, 2, -1), run(30, 0, 20)].join(' ')").asString())
        }
    }
}
