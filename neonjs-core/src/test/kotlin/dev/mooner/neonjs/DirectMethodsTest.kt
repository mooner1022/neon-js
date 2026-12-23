package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Builtins that find what they need where it is kept: keys by shape, collections' tables, species and `exec` unchanged. */
class DirectMethodsTest {
    @Test
    fun keys() = Programs.assertAsTheInterpreter("keys.js", 20, 6, 40)

    @Test
    fun collectionLoops() = Programs.assertAsTheInterpreter("collection-loops.js", 18, 6, 40)

    @Test
    fun growingStrings() = Programs.assertAsTheInterpreter("growing-strings.js", 12, 6, 40)

    @Test
    fun methods() = Programs.assertAsTheInterpreter("direct-methods.js", 40, 6, 40)

    @Test
    fun copiedAtOnce() = Programs.assertAsTheInterpreter("copied-at-once.js", 12, 6, 40)

    @Test
    fun forInValues() = Programs.assertAsTheInterpreter("for-in-values.js", 1000, 6)

    /** `[k, v]` of a Map's entries is taken from its table: no array and no iterator result is made. */
    @Test
    fun entriesAreNotMade() {
        val src = "function f(m) { var s = 0; for (var [k, v] of m) s += k * v; return s } var m = new Map([[1, 2], [3, 4]]);"
        val ir = Programs.ir(src, "f", "f(m)")
        assertTrue("HeldEntry" in ir, ir)
        assertTrue("ArrayPattern" !in ir, ir)
    }

    @Test
    fun methodsAreCalledDirectly() {
        for ((call, name) in listOf("a.subarray(1, 3)" to "subarray(YNN)", "r.test('b')" to "test(RS)", "Object.keys(o)" to "keys(")) {
            val ir = Programs.ir("var a = new Uint8Array(9), r = /b/, o = { x: 1 }; function f() { return $call }", "f", "f()")
            assertTrue(name in ir, ir)
        }
    }

    /** A string appended to in one context goes on in another thread's: the versions of the first stay as they were. */
    @Test
    fun growingStringsAreNotSharedByThreads() {
        val out = java.util.Collections.synchronizedList(ArrayList<String>())
        Programs.context(ExecutionMode.ADAPTIVE, 6).use { ctx ->
            val s = ctx.eval("var s = ''; for (var i = 0; i < 100; i++) s += 'ab'; s")
            val threads = List(4) { n ->
                Thread {
                    Programs.context(ExecutionMode.ADAPTIVE, 6).use { c ->
                        c.setFunction("given") { _ -> s.raw }
                        out.add(c.eval("var u = given(); for (var i = 0; i < 200; i++) u += '$n'; u.length + u.slice(0, 200) + u.slice(-200)").asString())
                    }
                }.also { it.start() }
            }
            for (t in threads) t.join()
            for (n in 0..3) assertTrue("400" + "ab".repeat(100) + "$n".repeat(200) in out, out.toString())
            assertTrue(ctx.eval("s === 'ab'.repeat(100) && (s += 'x', s.length === 201)").asBoolean())
        }
    }
}
