package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Copies of arrays, matches, splits and reads through Reflect, called directly by compiled code (builtins.Direct). */
class LibraryCallsTest {
    /** Whatever they are called with, and with the builtins they rely on changed; Node.js 24's results. */
    @Test
    fun asNode() {
        val source = javaClass.getResource("/library-calls.js")!!.readText()
        val expected = javaClass.getResource("/library-calls.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("library-calls.js", 300, 6, 100)
    }

    @Test
    fun calledDirectly() {
        for ((call, method) in listOf("[1, w].concat([2])" to "arrayConcat", "/a/.exec('ba')" to "exec", "'ba'.match(/a/)" to "match", "'a,b'.split(',')" to "split",
            "Reflect.get({ a: w }, 'a')" to "reflectGet", "new Uint8Array(4).slice(1, 2)" to "typedSlice")) {
            val ir = Programs.ir("function f(w) { return $call; }", "f", "f(w)")
            assertTrue(Regex("Direct.*\\b$method\\(").containsMatchIn(ir), "$call\n$ir")
            assertFalse(Regex("""\bCALL\b""").containsMatchIn(ir), "$call\n$ir")
        }
    }
}
