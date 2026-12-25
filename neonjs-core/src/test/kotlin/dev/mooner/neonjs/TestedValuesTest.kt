package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.Attr
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.NativeFunction
import dev.mooner.neonjs.runtime.Null
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Values that are tested where the outcome is known (GraphBuilder.threadBranches), and arrays that are only read (ArrayPatterns). */
class TestedValuesTest {
    @Test
    fun tests() = Programs.assertAsTheInterpreter("tests.js", 4, 6, 40)

    /** Every kind of value as a condition, where the code saw only some of them; Node.js 24's results. */
    @Test
    fun conditions() {
        val source = javaClass.getResource("/conditions.js")!!.readText()
        val expected = javaClass.getResource("/conditions.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("conditions.js", 61, 6, 110)
    }

    /** An object that is falsy and loosely equal to null, though an object (Annex B's [[IsHTMLDDA]]), and Booleans the host made. */
    @Test
    fun conditionsOfTheHost() = Programs.context(ExecutionMode.ADAPTIVE, 6).use { ctx ->
        val fn = NativeFunction(ctx.realm, "all", 0, { _, _, _, _ -> Null })
        fn.special = fn.special or JSObject.HTMLDDA
        ctx.realm.globalObject.defineOwn("all", fn, Attr.WC)
        @Suppress("DEPRECATION", "removal") val no = java.lang.Boolean(false)
        ctx.realm.globalObject.defineOwn("no", no, Attr.WC)
        ctx.eval("function f(v) { return (v ? 1 : 2) + (v && 0 || 10) } function g(v) { return v ?? 5 } function h(v) { return v === undefined }")
        ctx.eval("for (var i = 0; i < 50; i++) { f({}); f(true); g({}); h({}) }")
        assertEquals("12,12,true,false,12", ctx.eval("[f(all), f(all), g(all) === all, h(all), f(no)].join()").asString())
    }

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
