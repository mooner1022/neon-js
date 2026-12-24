package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Reads where there is no element, past the end mostly, made in place by the optimizing tier (IrBuilder.openElement). */
class NoElementTest {
    /** Every kind of array and string at any index, loops that end there, prototypes that get such an element; Node.js 24's results. */
    @Test
    fun asTheInterpreter() {
        val source = javaClass.getResource("/no-element.js")!!.readText()
        val expected = javaClass.getResource("/no-element.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("no-element.js", 1957, 6, 110)
    }

    private fun inPlace(ir: String, vararg ops: String) {
        for (op in ops) assertTrue(op in ir, "$op in $ir")
        assertFalse("GET_ELEM" in ir, ir)
    }

    /** `a[i] || 0`: what an element is stays a number, with no value that is one or undefined. */
    @Test
    fun aDefaultIsANumber() {
        val ir = Programs.ir("function f(a, n) { var s = 0; for (var i = 0; i < n; i++) s += a[i] || 0; return s }", "f", "f([1, 2.5, 3], 5)")
        inPlace(ir, "ElemIn", "ElemAbsent")
        assertTrue(Regex("""ElemLoad .*:num""").containsMatchIn(ir), ir)
        assertFalse(Regex("""phi .*undefined""").containsMatchIn(ir), ir)
    }

    /** The end of a loop found by `=== undefined`: the way out of it is taken from the test of the index. */
    @Test
    fun aLoopUntilUndefined() {
        val ir = Programs.ir("function f(a) { var s = 0, x; for (var i = 0; (x = a[i]) !== undefined; i++) s += x; return s }", "f", "f([1, 2.5, 3])")
        inPlace(ir, "ElemIn", "ElemAbsent")
        assertFalse("SNE" in ir || "SEQ" in ir, ir)
    }

    /** Characters compared past the end too: code units, none of them equal to one or above or below it. */
    @Test
    fun charactersPastTheEnd() {
        val ir = Programs.ir("function f(s) { var i = 0; while (s[i] >= '0' && s[i] <= '9') i++; return i }", "f", "f('12'); f('3x')")
        inPlace(ir, "CharCode")
        assertFalse("CharAt" in ir, ir)
    }

    @Test
    fun holesAndTypedArrays() {
        inPlace(Programs.ir("function f(a, i) { return a[i] === undefined }", "f", "f([1, , 3], w % 5)"), "ElemPresent", "ElemAbsent")
        val typed = Programs.ir("function f(a, i) { return a[i] ?? -1 }", "f", "f(new Int32Array(3), w % 5)")
        inPlace(typed, "ElemIn")
        assertFalse("ElemAbsent" in typed, typed)
        // before the start as past the end
        inPlace(Programs.ir("function f(a, i) { return (a[i - 1] || 0) + a[i] }", "f", "f([1, 2, 3], w % 3)"), "ElemIn", "ElemAbsent")
    }

    /** What is read past the end by the elements of a prototype: found once, the code takes no such reads in place again. */
    @Test
    fun aPrototypeWithTheElement() {
        val src = """
            function f(a, i) { return a[i] === undefined ? 'none' : a[i] }
            function g(s, i) { return s[i] === undefined ? 'none' : s[i] }
            var r = [], a = [1, 2]
            for (var i = 0; i < 40; i++) { f(a, i % 4); g('ab', i % 4) }
            r.push(f(a, 3), g('ab', 3), f(a, -1), g('ab', -1))
            Object.prototype[3] = 'x'; Object.prototype[-1] = 'y'
            for (i = 0; i < 40; i++) { f(a, i % 4); g('ab', i % 4) }
            r.push(f(a, 3), g('ab', 3), f(a, -1), g('ab', -1), f(a, 1), g('ab', 1))
            delete Object.prototype[3]; delete Object.prototype[-1]
            r.push(f(a, 3), g('ab', 3), f(a, -1), g('ab', -1)); r.join()
        """.trimIndent()
        for (mode in ExecutionMode.entries) assertEquals(
            "none,none,none,none,x,x,y,y,2,b,none,none,none,none", Programs.context(mode, 6).use { it.eval(src).asString() }, mode.name,
        )
    }
}
