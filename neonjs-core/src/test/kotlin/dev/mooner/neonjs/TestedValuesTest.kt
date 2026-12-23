package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Values that are tested where the outcome is known (GraphBuilder.threadBranches), and arrays that are only read (ArrayPatterns). */
class TestedValuesTest {
    @Test
    fun tests() = Programs.assertAsTheInterpreter("tests.js", 4, 6, 40)

    @Test
    fun readArrays() = Programs.assertAsTheInterpreter("read-arrays.js", 30, 6, 40)

    /** `a?.b ?? c`: a number read is not asked again whether it is one, and stays unboxed where the ways meet. */
    @Test
    fun knownOutcomesAreNotTested() {
        val ir = Programs.ir("function f(o) { return (o?.n ?? 1) + 2 } var o = { n: 3.5 }", "f", "f(o); f(null)")
        assertTrue(ir.lines().count { "Branch(" in it } == 1, ir)
        assertTrue(ir.lines().any { "= phi" in it && ":num" in it }, ir)
    }

    @Test
    fun arraysOnlyReadAreNotMade() {
        val src = "function rest(...a) { return a.length + a[1] } function add(a, b) { return a + b } function pass(...a) { return add(...a) }"
        for (call in listOf("rest(1, 2, 3)", "pass(1, 2)", "[4, 5, 6][1]")) {
            val ir = Programs.ir("$src function f() { return $call }", "f", "f()")
            assertTrue(ir.lines().none { "ArrayLiteral" in it && "virtual" !in it || "ElemLoad" in it }, ir)
        }
    }
}
