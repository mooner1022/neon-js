package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Array literals and array patterns without the objects between them (jit.opt.ArrayPatterns). */
class ArrayPatternsTest {
    private fun ir(src: String, name: String, warm: String) = Programs.ir(src, name, warm)

    private val made = Regex("""= (ArrayLiteral|NEW_ARRAY|ARRAY_PUSH|GET_ITERATOR|ITER_STEP_U)\b(?!.*virtual)""")
    private fun assertNothingMade(ir: String) = assertFalse(made.containsMatchIn(ir), ir)

    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("array-patterns.js", 90)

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

    /**
     * A loop that writes what iterating an array depends on (a `next` of any object, a Symbol.iterator, a `return`), or that
     * runs code, checks the iteration in each turn; writes of other properties leave it as it is.
     */
    @Test
    fun theCheckStaysInALoopThatMayChangeIteration() {
        fun loop(ir: String) = ir.substringAfter(" loop\n").substringBefore("Goto")
        val src = "function f(a, b, o) { for (var i = 0; i < 9; i++) { %s[a, b] = [b, a] } return a }"
        assertFalse("PlainIteration" in loop(ir(src.format(""), "f", "f(1, 2)")))
        fun inLoop(statement: String, o: String) = ir(src.format(statement), "f", "f(1, 2, $o)").let { "PlainIteration" in it.substringAfter(" loop\n") }
        assertFalse(inLoop("o.n = a; ", "{ n: 1 }"))
        for (key in listOf("next", "return", "[Symbol.iterator]"))
            assertTrue(inLoop(if (key[0] == '[') "o$key = a; " else "o.$key = a; ", "{ $key: 1 }"), key)
        assertTrue(inLoop("o(); ", "() => Math.random().toFixed()"))
    }

    /** Iterables that are no arrays: the code leaves once, then uses the iterator. */
    @Test
    fun anotherIterable() = Programs.context(ExecutionMode.ADAPTIVE, 4).use { ctx ->
        ctx.eval("function f(x) { var [a, b] = x; return a + '-' + b } for (var i = 0; i < 100; i++) f([i, 1])")
        assertEquals("p-q 1-undefined 5-6", ctx.eval("var r = []; for (var i = 0; i < 100; i++) r = [f('pq'), f([1]), f(new Set([5, 6]))]; r.join(' ')").asString())
        assertThrows(NeonException::class.java) { ctx.eval("f(5)") }
    }
}
