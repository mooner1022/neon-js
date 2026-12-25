package dev.mooner.neonjs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Loops in, around and next to exception handlers in the optimizing tier (GraphBuilder's Ir.TRY, Licm). */
class HandlerLoopsTest {
    /** What handlers read and change of the loops around them and in their blocks; Node.js 24's results. */
    @Test
    fun asTheInterpreter() {
        val source = javaClass.getResource("/handler-loops.js")!!.readText()
        val expected = javaClass.getResource("/handler-loops.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("handler-loops.js", 37)
    }

    /** The IR of [f], and the part of it from the first loop's header on. */
    private fun loop(src: String, f: String, warm: String): Pair<String, String> = Programs.ir(src, f, warm).let { ir ->
        assertTrue(" loop\n" in ir, ir)
        ir to ir.substring(ir.lastIndexOf('\n', ir.indexOf(" loop\n")) + 1)
    }

    /** What a loop with a handler left in it reads of the global object is read before it, once. */
    @Test
    fun aLoopWithAHandlerReadsOnce() {
        val (ir, loop) = loop(
            "var t = 3, list = [1, 2, 3, 4]; function f(n) { var s = 0; for (var i = 0; i < n; i++) { s += list[i & 3] * t; try { if (i % 5 === 4) throw i; s++; } catch (e) { s--; } } return s; }",
            "f", "f(10)")
        assertTrue("CatchValue" in loop, ir)
        assertFalse("GlobalObject" in loop || "CheckEpoch" in loop || "ElemData" in loop, ir)
    }

    /** The same for one whose handler has nothing left to catch. */
    @Test
    fun aLoopWhoseHandlerWentReadsOnce() {
        val (ir, loop) = loop(
            "var list = [1, 2, 3, 4]; function f(n) { var s = 0; for (var i = 0; i < n; i++) { try { s += list[i & 3]; } catch (e) { s = 0; } } return s; }",
            "f", "f(10)")
        assertFalse("CatchValue" in ir, ir)
        assertFalse("GlobalObject" in loop || "CheckEpoch" in loop || "ElemData" in loop, ir)
    }

    /** A loop in the block of a handler outside it. */
    @Test
    fun aLoopInABlockReadsOnce() {
        val (ir, loop) = loop(
            "var list = [1, 2, 3, 4]; function f(n) { var s = 0; try { for (var i = 0; i < n; i++) { s += list[i & 3]; if (s > 1000) throw s; } } catch (e) { s = -e; } return s; }",
            "f", "f(w === 3 ? 900 : 10)")
        assertTrue("CatchValue" in ir, ir)
        assertFalse("GlobalObject" in loop || "CheckEpoch" in loop || "ElemData" in loop, ir)
    }
}
