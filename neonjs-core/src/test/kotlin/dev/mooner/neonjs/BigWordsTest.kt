package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** BigInts of 64 bits held as longs by the optimizing tier (jit.opt.BigWords), and arrays of them. */
class BigWordsTest {
    /** At the bounds of 64 bits, in loops and exits; Node.js 24's results. */
    @Test
    fun asNode() {
        val source = javaClass.getResource("/big-words.js")!!.readText()
        val expected = javaClass.getResource("/big-words.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("big-words.js", 2000, 6, 20)
    }

    /** No object is made in the loop of a 64-bit hash, but for what an exit holds. */
    @Test
    fun aHashIsMadeOfLongs() {
        val ir = Programs.ir("function f(n) { var h = 0xcbf29ce484222325n; for (var i = 0; i < n; i++) h = BigInt.asUintN(64, (h ^ BigInt(i & 255)) * 0x100000001b3n); return h; }", "f", "f(w)")
        val body = ir.substringBeforeLast("BigBox")
        assertTrue("BigOp MUL" in body && "phi" in body && ":u64" in body, ir)
        assertFalse(Regex("""BigBox|\bMUL v|Direct|\bBXOR v""").containsMatchIn(body.replace("BigOp MUL", "").replace("BigOp BXOR", "")), ir)
    }

    /** Elements of arrays of BigInts are read and written as longs. */
    @Test
    fun elements() {
        val ir = Programs.ir("var a = new BigInt64Array(8); function f(n) { var s = 1n; for (var i = 0; i < n; i++) { s = BigInt.asIntN(64, s * 5n + a[i & 7]); a[i + 1 & 7] = s ^ s >> 7n; } return s; }", "f", "f(w)")
        val body = ir.substringBeforeLast("BigBox")
        assertTrue("ElemLoad" in body && "ElemStore" in body && ":s64" in body, ir)
        assertFalse("BigBox" in body || "GET_ELEM" in body || "PUT_ELEM" in body, ir)
    }

    /** What may be larger than 64 bits, and is used as such, stays an object. */
    @Test
    fun largerOnes() {
        for (f in listOf("function f(n) { var a = 1n; for (var i = 0; i < n; i++) a = a * 3n; return a; }", "function f(n) { return BigInt(n) * 0xffffffffffffn * 0xffffffffffffn >> 1n; }"))
            assertTrue(Regex("""\b(MUL|SAR) """).containsMatchIn(Programs.ir(f, "f", "f(w)").replace(Regex("BigOp \\w+"), "")), f)
    }

    /** Generators that differ in such constants only do not share their code, which holds their bits (GraphIdentity). */
    @Test
    fun generatorsWithOtherConstants() {
        val source = listOf("3n & 0xffffffffn", "5n & 0xfffffffn", "3n & 0xfffffffn").withIndex().joinToString(" ") { (k, c) ->
            "function* f$k(n) { var h = 1n; for (var i = 0; i < n; i++) { h = h * $c; if (i % 50 === 49) yield h; } }"
        } + " for (var i = 0; i < 60; i++) for (var f of [f0, f1, f2]) for (var x of f(60)); [...f0(100), ...f1(100), ...f2(100)].join()"
        for (t2 in listOf(false, true)) for (mode in listOf(ExecutionMode.INTERPRETER, ExecutionMode.ADAPTIVE))
            assertEquals("3500008393,3476558801,222260569,176351473,10347465,255333329", Programs.context(mode, 6, t2).use { it.eval(source).asString() })
    }
}
