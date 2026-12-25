package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * yield* of a generator: whoever asks the outer one for a value runs the innermost one alone (JSGenerator.advance), which
 * no program can tell from every one on the way being resumed.
 */
class DelegatingGeneratorsTest {
    /** The results are Node.js 24's. */
    @Test
    fun valuesErrorsReturnsAndStacksPassEveryGenerator() {
        val src = javaClass.getResource("/delegating-generators.js")!!.readText()
        val expected = javaClass.getResource("/delegating-generators.txt")!!.readText().trimEnd('\n')
        for (mode in ExecutionMode.entries) for (t2 in listOf(false, true)) {
            assertEquals(expected, Programs.context(mode, 6, t2).use { it.eval(src).asString() }, "$mode, tier 2: $t2")
        }
    }

    /** A value of the innermost generator takes no frame of those it passes: a walk of a tree by yield* takes a step's time at any depth. */
    @Test
    fun aStepDoesNotGetSlowerWithDepth() {
        fun time(depth: Int): Long = Programs.context(ExecutionMode.ADAPTIVE, 50).use { ctx ->
            ctx.eval("function* count(n) { for (var i = 0; i < n; i++) yield i } function* via(g) { yield* g } " +
                "var g = count(1e9); for (var i = 0; i < $depth; i++) { g = via(g); g.next() } " +
                "function run(n) { var s = 0; for (var i = 0; i < n; i++) s += g.next().value; return s }")
            ctx.eval("run(20000)")
            (1..5).minOf { val t = System.nanoTime(); ctx.eval("run(20000)"); System.nanoTime() - t }
        }
        val one = time(1)
        val many = time(60)
        // (each of 60 generators resumed took 60 times as long)
        assertTrue(many < one * 25, "$one ns through one generator, $many ns through 60")
    }
}
