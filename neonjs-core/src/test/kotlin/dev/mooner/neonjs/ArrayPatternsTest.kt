package dev.mooner.neonjs

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Array literals and array patterns without the objects between them (jit.opt.ArrayPatterns). */
class ArrayPatternsTest {
    private fun context(mode: ExecutionMode, threshold: Int, t2: Boolean = true): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(threshold).backgroundCompilation(false).console(null).build().newContext()
        ctx.agent.config.tier2 = t2
        return ctx
    }

    /** The IR of function [name] of [src] after [warm] ran 40 times. */
    private fun ir(src: String, name: String, warm: String): String = context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        ctx.eval("$src; for (var w = 0; w < 40; w++) { $warm }")
        IrPrinter.print(IrBuilder((ctx.eval(name).raw as JSClosure).code, ints = true, elems = true).build())
    }

    private val made = Regex("""= (ArrayLiteral|NEW_ARRAY|ARRAY_PUSH|GET_ITERATOR|ITER_STEP_U)\b(?!.*virtual)""")
    private fun assertNothingMade(ir: String) = assertFalse(made.containsMatchIn(ir), ir)

    /** The interpreter's results in both tiers, wherever an exit is taken. */
    @Test
    fun asTheInterpreter() {
        val src = javaClass.getResource("/array-patterns.js")!!.readText()
        fun run(mode: ExecutionMode, threshold: Int, t2: Boolean = true) = context(mode, threshold, t2).use { it.eval(src).asString() }
        val expected = run(ExecutionMode.INTERPRETER, 1)
        assertTrue(expected.lines().size >= 90, "${expected.lines().size} lines")
        assertEquals(expected, run(ExecutionMode.COMPILED, 1, t2 = false))
        val saved = Jit.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 5)) {
                Jit.DEOPT_STRESS = stress
                assertEquals(expected, run(ExecutionMode.ADAPTIVE, 6), "deoptStress=$stress")
            }
        } finally {
            Jit.DEOPT_STRESS = saved
        }
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
    }

    @Test
    fun aSwapMakesNothing() {
        assertNothingMade(ir("function f(a, b) { for (var i = 0; i < 9; i++) [a, b] = [b, a]; return a }", "f", "f(1, 2)"))
        assertNothingMade(ir("function f(a, i, j) { [a[i], a[j]] = [a[j], a[i]]; return a }", "f", "f([1, 2, 3], 0, 2)"))
        assertNothingMade(ir("function f(o) { [o.x, o.y] = [o.y, o.x]; return o }", "f", "f({ x: 1, y: 2 })"))
    }

    @Test
    fun aPatternReadsTheArray() {
        val ir = ir("function f(a) { var [x, , y] = a; return x + y }", "f", "f([1, 2, 3])")
        assertNothingMade(ir)
        assertEquals(1, Regex("PlainIterable").findAll(ir).count(), ir)
        assertEquals(3, Regex("ArrayItem").findAll(ir).count(), ir)
        assertNothingMade(ir("function pair(i) { return [i, i + 1] } function f(i) { var [q, r] = pair(i); return q * r }", "f", "f(w)"))
    }

    /** The iterator stays where the program may see it: a target or default that runs code. */
    @Test
    fun codeInThePatternKeepsTheIterator() {
        val ir = ir("var o = { set v(x) {} }; function f(a) { var x; [o.v, x] = a; return x }", "f", "f([1, 2])")
        assertTrue("GET_ITERATOR" in ir && "ArrayItem" !in ir, ir)
    }

    /** A loop that writes objects checks the iteration in each turn: a write may change the iterator's method. */
    @Test
    fun theCheckStaysInALoopThatWritesObjects() {
        fun loop(ir: String) = ir.substringAfter(" loop\n").substringBefore("Goto")
        val src = "function f(a, b, o) { for (var i = 0; i < 9; i++) { %s[a, b] = [b, a] } return a }"
        assertFalse("PlainIteration" in loop(ir(src.format(""), "f", "f(1, 2)")))
        val writes = ir(src.format("o.n = a; "), "f", "f(1, 2, { n: 1 })")
        assertTrue("PlainIteration" in writes.substringAfter(" loop\n"), writes)
    }

    /** Iterables that are no arrays: the code leaves once, then uses the iterator. */
    @Test
    fun anotherIterable() = context(ExecutionMode.ADAPTIVE, 4).use { ctx ->
        ctx.eval("function f(x) { var [a, b] = x; return a + '-' + b } for (var i = 0; i < 100; i++) f([i, 1])")
        assertEquals("p-q 1-undefined 5-6", ctx.eval("var r = []; for (var i = 0; i < 100; i++) r = [f('pq'), f([1]), f(new Set([5, 6]))]; r.join(' ')").asString())
        assertThrows(NeonException::class.java) { ctx.eval("f(5)") }
    }
}
