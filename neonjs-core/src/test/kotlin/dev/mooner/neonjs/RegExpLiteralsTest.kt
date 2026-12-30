package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** `/x/.test(s)` without the literal's object (IrBuilder.literalTests), and patterns of one character without a matcher (RegExpProgram.findOne). */
class RegExpLiteralsTest {
    @Test
    fun asTheInterpreter() = Programs.assertAsTheInterpreter("tests-of-literals.js", 60, 6, 110)

    /** Node.js 24's results. */
    @Test
    fun asNode() {
        val source = javaClass.getResource("/tests-of-literals.js")!!.readText()
        val expected = javaClass.getResource("/tests-of-literals.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() }.trimEnd('\n'))
    }

    @Test
    fun noObject() {
        for (r in arrayOf("/[a-z]/", "/^a+$/i")) {
            val ir = Programs.ir("function f(s) { return $r.test(s) }", "f", "f('ab')")
            assertTrue("testLiteral" in ir && "NEW_REGEXP" !in ir, ir)
        }
        // (these write `lastIndex`, or are seen by something else)
        for (body in arrayOf("return /a/g.test(s)", "return /a/y.test(s)", "var r = /a/; return r.test(s) + r.source")) {
            val ir = Programs.ir("function f(s) { $body }", "f", "f('ab')")
            assertTrue("NEW_REGEXP" in ir, ir)
        }
    }

    /** Each context of an engine asks its own `test` and `exec`, and has its own RegExp.lastMatch. */
    @Test
    fun byContext() {
        for (t2 in arrayOf(false, true)) {
            val engine = NeonEngine.builder().executionMode(ExecutionMode.ADAPTIVE).jitThreshold(120).backgroundCompilation(false).optimizingTier(t2).console(null).build()
            engine.newContext().use { a ->
                engine.newContext().use { b ->
                    // (one script: its code is the engine's)
                    val f = engine.compile("function f(s) { return /[a-c]/.test(s) + ' ' + /^[a-c]+$/.test(s) } for (var i = 0; i < 300; i++) f('b' + i)")
                    for (c in arrayOf(a, b)) c.eval(f)
                    assertEquals("true false x|c", a.eval("f('xc') + ' ' + RegExp.leftContext + '|' + RegExp.lastMatch").toString())
                    assertEquals("true true |abc", b.eval("f('abc') + ' ' + RegExp.leftContext + '|' + RegExp.lastMatch").toString())
                    assertEquals("x|c", a.eval("RegExp.leftContext + '|' + RegExp.lastMatch").toString())
                    a.eval("RegExp.prototype.test = function (s) { return this.source + (this instanceof RegExp) }")
                    b.eval("RegExp.prototype.exec = function (s) { return s === 'z' ? {} : null }")
                    assertEquals($$"[a-c]true ^[a-c]+$true", a.eval("f('a')").toString())
                    assertEquals("false false", b.eval("f('a')").toString())
                    assertEquals("true true", b.eval("f('z')").toString())
                }
            }
        }
    }
}
