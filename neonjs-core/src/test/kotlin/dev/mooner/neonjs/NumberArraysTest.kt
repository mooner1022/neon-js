package dev.mooner.neonjs

import dev.mooner.neonjs.runtime.JSArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Arrays of numbers without boxes ([JSArray.nums]), and elements read once in the optimizing tier (KnownShapes, Licm). */
class NumberArraysTest {
    /** Arrays that change how they hold their elements, under one name or two; Node.js 24's results. */
    @Test
    fun asTheInterpreter() {
        val source = javaClass.getResource("/number-arrays.js")!!.readText()
        val expected = javaClass.getResource("/number-arrays.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("number-arrays.js", 49)
    }

    private fun array(src: String, tier2: Boolean = true): JSArray =
        Programs.context(ExecutionMode.ADAPTIVE, 10, tier2).use { it.eval(src).raw as JSArray }

    /** Code of the optimizing tier alone unboxes elements, those of arrays it writes numbers to. */
    @Test
    fun whatUnboxes() {
        val store = "function f(a, n) { for (var i = 0; i < n; i++) a[i & 3] = i * 0.5; return a; } for (var k = 0; k < 200; k++) f([1, 2, 3, 4], 40);"
        assertNotNull(array("$store f([1, 2, 3, 4], 40)").nums)
        assertNull(array("$store f([1, 2, 3, 4], 40)", tier2 = false).nums)
        // an element of another sort: boxed for good
        assertNull(array("$store f([1, 2, 3, 4, 'x'], 40)").nums)
        assertNull(array("$store var a = f([1, 2, 3, 4], 40); a[1] = {}; a[1] = 2; f(a, 40)").nums)
        assertNotNull(array("function f(n) { var a = []; for (var i = 0; i < n; i++) a.push(i * 0.5); return a; } for (var k = 0; k < 200; k++) f(20); f(20)").nums)
        assertNotNull(array("function f(n) { return new Array(n).fill(0); } for (var k = 0; k < 200; k++) f(20); f(20)").nums)
    }

    /** A constant that is no number, stored where arrays of numbers without boxes came too: they get boxes. */
    @Test
    fun aConstantThatIsNoNumber() {
        for (v in listOf("undefined", "null", "'x'", "true")) {
            val a = array("function made(n, v) { return new Array(n).fill(v); } function put(a, k) { a[k] = $v; return a[k]; }" +
                "var u; for (var k = 0; k < 3000; k++) { if (put([1, 2, 3], 1) !== $v) throw 1; u = made(4, k); if (put(u, 2) !== $v) throw 2; } u")
            assertNull(a.nums)
            assertEquals(listOf<Any?>(2999.0, 2999.0, 2999.0), listOf(a.get(0), a.get(1), a.get(3)))
        }
    }

    /** The loop's part of the IR of [f]: from its innermost loop's header on. */
    private fun inner(src: String, f: String, warm: String): Pair<String, String> = Programs.ir(src, f, warm).let { ir ->
        assertTrue(" loop\n" in ir, ir)
        ir to ir.substring(ir.lastIndexOf('\n', ir.lastIndexOf(" loop\n")) + 1)
    }

    private fun count(s: String, of: String) = s.split(of).size - 1

    /** `a[i][k]` in a loop over k: the row is read before it, with where its elements lie; and a store of numbers is no reason to stay. */
    @Test
    fun aRowIsReadBeforeTheLoop() {
        val mul = "function f(A, B, C, n) { for (var i = 0; i < n; i++) for (var k = 0; k < n; k++) for (var j = 0; j < n; j++) C[i][j] += A[i][k] * B[k][j]; }"
        val m = "[[1, 2.5], [3, 4]]"
        val (ir, loop) = inner(mul, "f", "f($m, $m, $m, 2)")
        assertEquals(0, count(loop, "ElemObj"), ir)
        assertEquals(0, count(loop, "ElemData"), ir)
        // (C[i][j], A[i][k], B[k][j]: the last two may be what is written)
        assertEquals(3, count(loop, "ElemLoad"), ir)
        // a store of what may be a row
        val rows = "function f(A, B, r, n) { var s = 0; for (var i = 0; i < n; i++) for (var k = 0; k < n; k++) { s += A[i][k]; B[k] = r; } return s; }"
        val (ir2, loop2) = inner(rows, "f", "f($m, $m, [1, 2], 2)")
        assertEquals(2, count(loop2, "ElemLoad"), ir2)
    }

    /** An element read again is the one read, until one is written that may be it. */
    @Test
    fun anElementIsReadOnce() {
        fun loads(body: String, a: String = "[{ x: 1, y: 2 }, { x: 3, y: 4 }]") =
            Programs.ir("function f(a, b, i, v) { $body }", "f", "f($a, [1.5, 2, 3], w & 1, w)").let { count(it, "ElemLoad") to it }
        fun read(times: Int, body: String, a: String = "[{ x: 1, y: 2 }, { x: 3, y: 4 }]") = loads(body, a).let { (n, ir) -> assertEquals(times, n, ir) }
        read(1, "return a[i].x + a[i].y * a[i].x;")
        read(1, "a[i].x = v; return a[i].y;")
        // (an object is no number written)
        read(1, "var x = a[i].x; b[i] = v * 0.5; return x + a[i].y;")
        read(2, "var x = a[i]; b[i] = v * 0.5; return x === a[i];", "[w > 30 ? {} : 's', 't', 1]")
        read(2, "var x = b[1]; a[i] = v; return x + b[1];", "[1, 2]")
        read(1, "var x = b[1]; b[2] = v; return x + b[1];")
        read(1, "var x = b[i]; b[i + 1] = v; return x + b[i];")
        read(2, "var x = b[i]; b[v & 1] = v; return x + b[i];")
        read(0, "b[i] = v; return b[i];")
        read(2, "var x = b[1]; b.push(v); return x + b[1];")
    }

    /**
     * An array that may have boxes is asked to go without where numbers are stored to it, but only where nothing read of an
     * array before is used after: of two that a loop writes, the first.
     */
    @Test
    fun anArrayFoundWithBoxes() {
        fun asked(src: String, warm: String) = Programs.ir(src, "f", warm, found = true).let { ir -> ir to ir.lines().count { "ElemNums" in it && "known=1" in it } }
        val mixed = "(w & 1 ? [1, 2, 3] : [1, 'x', 3])"
        val (ir, n) = asked("function f(a, n) { for (var i = 0; i < n; i++) a[i] = i * 0.5; return a; }", "f($mixed, 3)")
        assertEquals(1, n, ir)
        assertTrue(ir.indexOf("ElemNums") < ir.indexOf(" loop"), ir)
        val (ir2, n2) = asked("function f(a, b, n) { for (var i = 0; i < n; i++) { a[i] = i * 0.5; b[i] = i * 0.25; } return a; }", "f($mixed, $mixed, 3)")
        assertEquals(1, n2, ir2)
        // (a constant has its box)
        val (ir3, n3) = asked("function f(a, n) { for (var i = 0; i < n; i++) a[i] = 0; return a; }", "f($mixed, 3)")
        assertEquals(0, n3, ir3)
    }

    /** What push and pop ask of the array is asked before the loop. */
    @Test
    fun pushesAndPopsInALoop() {
        val (ir, loop) = inner("function f(a, n) { for (var i = 0; i < n; i++) { a.push(i); a.pop(); } return a; }", "f", "f([1], 5)")
        assertTrue("arrayPush" in loop && "arrayPop" in loop, ir)
        assertFalse("Appendable" in loop || "CheckIntrinsic" in loop || "LoadSlot" in loop, ir)
    }
}
