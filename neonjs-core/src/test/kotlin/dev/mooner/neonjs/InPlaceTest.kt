package dev.mooner.neonjs

import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What the optimizing tier makes in place of strings, builtins, comparisons and arithmetic whose low bits are used. */
class InPlaceTest {
    private fun context(mode: ExecutionMode, threshold: Int = 1 shl 30): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(threshold).backgroundCompilation(false).console(null).build().newContext()
        ctx.agent.config.tier2 = true
        return ctx
    }

    private fun graph(src: String, name: String, warmUp: String): String = context(ExecutionMode.ADAPTIVE).use { ctx ->
        ctx.eval(src)
        ctx.eval(warmUp)
        IrPrinter.print(IrBuilder((ctx.eval(name).raw as JSClosure).code, ints = true, elems = true).build())
    }

    /** Edge cases of all of it: the interpreter's results. */
    @Test
    fun asTheInterpreter() {
        val src = javaClass.getResource("/in-place.js")!!.readText()
        fun run(mode: ExecutionMode, threshold: Int) = context(mode, threshold).use { it.eval(src); it.eval("done").asString() }
        val expected = run(ExecutionMode.INTERPRETER, 1)
        assertTrue(expected.lines().size >= 150)
        assertEquals(expected, run(ExecutionMode.ADAPTIVE, 6))
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
    }

    @Test
    fun aHashIsMadeOfInts() {
        val ir = graph("function hash(s) { var h = 0; for (var i = 0; i < s.length; i++) h = h * 31 + s.charCodeAt(i) | 0; return h }", "hash", "hash('some text to hash')")
        assertTrue(Regex("Mul.*:int wraps|MUL.*:int wraps").containsMatchIn(ir) && Regex("(?i) add .*:int wraps").containsMatchIn(ir), ir)
        // (`c` may be a string after all: the exit makes the exact product)
        assertTrue("HeldNumber" !in ir || "virtual" in ir, ir)
    }

    @Test
    fun charactersComparedMakeNoStrings() {
        val ir = graph("function digits(s) { var n = 0; for (var i = 0; i < s.length; i++) { var c = s[i]; if (c >= '0' && c <= '9') n++ } return n }", "digits", "digits('a1b22')")
        assertTrue("CharCode" in ir && "CharAt" !in ir, ir)
        val kept = graph("function f(s) { var r = 0; for (var i = 0; i < s.length; i++) { var c = s[i]; if (c === 'x') r = c } return r }", "f", "f('axb')")
        // (compared as a code unit all the same)
        assertTrue("CharAt" in kept && "CharCode" in kept, kept)
    }

    /** Characters and strings compared with one character by every operator, from both sides, with values of every kind; Node.js 24's results. */
    @Test
    fun comparedWithACharacter() {
        val source = javaClass.getResource("/characters.js")!!.readText()
        val expected = javaClass.getResource("/characters.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("characters.js", 180, 6, 110)
    }

    /** Two characters compared, there or not, and numbers only stored: every way and operator; Node.js 24's results. */
    @Test
    fun comparedWithEachOther() {
        val source = javaClass.getResource("/pairs.js")!!.readText()
        val expected = javaClass.getResource("/pairs.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() }.trimEnd('\n'))
        Programs.assertAsTheInterpreter("pairs.js", 240, 6, 110)
    }

    @Test
    fun pairsOfCharactersMakeNoStrings() {
        for (op in arrayOf("===", "!=", "<", ">=")) {
            val ir = Programs.ir("function f(s, t, i) { return s.charAt(i) $op t.charAt(i + 1) }", "f", "f('ab', 'ba', w % 4)")
            assertTrue("CharCode" in ir && "CharAt" !in ir, ir)
        }
        // (two that are both undefined are equal, which no code unit is to itself then)
        val open = Programs.ir("function f(s, t, i) { return s[i] === t[i] }", "f", "f('ab', 'ba', w % 4)")
        assertTrue("CharAt" in open && "CharCode" !in open, open)
    }

    /** What is a number by every way, and only stored, is not checked to be an int; what is an index or a counter is one. */
    @Test
    fun numbersOnlyStored() {
        val stored = Programs.ir("function f(a, l, i, k) { var x = k ? a[i] : a[i + 1]; l[i] = x }", "f", "f([1, 2, 3], [1, 2, 3], w % 2, w % 3)")
        assertFalse("CheckInt32" in stored.substringAfter("ElemLoad"), stored)
        val index = Programs.ir("function f(a, l, i, k) { var x = k ? a[i] : a[i + 1]; return l[x] }", "f", "f([1, 2, 3], [1, 2, 3, 4], w % 2, w % 3)")
        assertTrue("CheckInt32" in index.substringAfter("ElemLoad"), index)
    }

    /** Characters past the end, once the code was made for those within: "" of charAt, equal to another, and undefined of `s[i]`. */
    @Test
    fun charactersThatAreNotThere() {
        val src = """
            function same(s, i, j) { return [s.charAt(i) === s.charAt(j), s.charAt(i) !== s.charAt(j), s.charAt(i) == s.charAt(j), s.charAt(i) != s.charAt(j), s.charAt(i) === s[j], s[i] === s[j]].map(Number).join('') }
            function count(s, d) { var n = 0; for (var i = 0; i < 6; i++) if (s.charAt(i) === s.charAt(i + d)) n++; return n }
            function none(s, i) { return s[i] === undefined ? 'none' : 'some' }
            function nullish(s, i) { return s[i] == null ? 'none' : 'some' }
            function past(s, i) { var r = 1; if (s[i] !== undefined) r = 2; for (var j = 0; j < 3; j++) r += j; return r }
            for (var k = 0; k < 40; k++) { same('abba', k & 3, k + 1 & 3); count('abbaab', k % 3); none('abc', k % 3); nullish('abc', k % 3); past('abc', k % 3) }
            [same('abba', 0, 3), same('abba', 0, 9), same('abba', 9, 0), same('abba', 7, 9), count('ab', 1), count('', 2), none('abc', 1), none('abc', 7), nullish('abc', 7), past('abc', 2), past('abc', 3)].join()
        """.trimIndent()
        val expected = "101011,010100,010100,101001,4,6,some,none,none,5,4"
        for (mode in ExecutionMode.entries) assertEquals(expected, context(mode, 6).use { it.eval(src).asString() }, mode.name)
    }

    /** `wrong + h * 65537 | 0` is not exact where the numbers may pass 2^53: checked, or a double. */
    @Test
    fun productsPastTheExactRangeDoNotWrap() {
        val ir = graph("function f(a, b) { var h = 1; for (var i = 0; i < a.length; i++) h = (a[i] | 0) * (b[i] | 0) + h | 0; return h }", "f", "f([1, 2], [3, 4])")
        assertTrue(Regex("(?i) mul .*wraps").find(ir) == null, ir)
    }

    /** A counter stays an int when the kinds are inferred again (a property read twice is one read: Facts). */
    @Test
    fun countersStayInts() {
        val ir = graph("function f(a) { var s = 0; for (var i = 0; i < a.length; i++) { var o = a[i]; s += o.x * o.y + o.x } return s }", "f", "var a = []; for (var i = 0; i < 50; i++) a.push({ x: i + 0.5, y: 2 }); f(a); f(a)")
        assertTrue(Regex("INC .*:int").containsMatchIn(ir) && Regex("phi .*:int").containsMatchIn(ir), ir)
    }

    /** What is known of an object before a loop is known in it: `o`'s shape is checked once, `p`'s for each `p`. */
    @Test
    fun factsHoldInLoops() {
        val warmUp = "var o = { x: 1, y: 2 }, a = []; for (var i = 0; i < 50; i++) a.push({ x: i, y: 0.5 }); f(a, o); f(a, o)"
        val ir = graph("function f(a, o) { var s = o.x; for (var i = 0; i < a.length; i++) { var p = a[i]; p.y = s; s += o.y + p.x; o.x = s } return s }", "f", warmUp)
        assertEquals(1, Regex("StoreSlot .*known=5").findAll(ir).count { "StoreSlot v1" in it.value || "StoreSlot v2" in it.value }, ir)
    }

    /**
     * A loop entered from the interpreter, after an exit before it: what the code checked before the loop was not checked
     * of that activation. (`o.y` was read from the slot of the shape the first loop's object had.)
     */
    @Test
    fun aLoopEnteredFromTheInterpreterChecksItsObjects() {
        val src = """
            function f(o, n) { var t = o.x, s = 0; for (var i = 0; i < n; i++) s += o.y; return s + t }
            function g(o, p, n) { var t = o.x, s = 0; for (var i = 0; i < n; i++) { for (var j = 0; j < 3; j++) s += o.y + p.y; p.y = i } return s + t }
            var a = { x: 1, y: 2 }, others = [{ y: 10, x: 100 }, { x: 5, z: 7, y: 1000 }, { x: 1 }, { y: 1 }, 'str', { get x() { return 3 }, get y() { return 4 } }]
            for (var k = 0; k < 40; k++) { f(a, 100); g(a, { y: 1 }, 100) }
            others.map(o => [f(o, 20000), g(o, { y: 1 }, 20000), g(a, Object.assign({}, o), 20000)].join()).join(';')
        """.trimIndent()
        fun run(mode: ExecutionMode, threshold: Int) = context(mode, threshold).use { it.eval(src).asString() }
        assertEquals(run(ExecutionMode.INTERPRETER, 1), run(ExecutionMode.ADAPTIVE, 6))
    }
}
