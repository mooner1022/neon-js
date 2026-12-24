package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Ways of conditional jumps that no activation went, which the optimizing tier leaves to the interpreter (IrBuilder.neverTaken). */
class ColdWaysTest {
    /** Such ways taken at last, by calls, in loops, generators and code compiled inlined; Node.js 24's results. */
    @Test
    fun asTheInterpreter() {
        val source = javaClass.getResource("/cold-ways.js")!!.readText()
        val expected = javaClass.getResource("/cold-ways.txt")!!.readText().trimEnd('\n')
        assertEquals(expected, Programs.context(ExecutionMode.INTERPRETER, 1).use { it.eval(source).asString() })
        Programs.assertAsTheInterpreter("cold-ways.js", 48, 6, 100, 390)
    }

    private val tryIn = "function f(a) { var s = 0; for (var i = 0; i < a.length; i++) { try { var x = a[i]; if (x < 0) throw new Error('neg'); s += x; } catch (e) { s = -1; } } return s; }"

    /** An error never thrown is not in the loop, and the handler that has nothing left to catch goes. */
    @Test
    fun anErrorNeverThrown() {
        val ir = Programs.ir(tryIn, "f", "f([1, 2, 3])")
        assertEquals(1, Regex("CheckWay").findAll(ir).count(), ir)
        assertFalse("Throw" in ir || "CatchValue" in ir || "LOAD_GLOBAL" in ir, ir)
        val seen = Programs.ir(tryIn, "f", "f([1, 2, -3])")
        assertFalse("CheckWay" in seen, seen)
        assertTrue("CatchValue" in seen, seen)
    }

    /** What a few activations did says nothing. */
    @Test
    fun aFewTimesAreNotEnough() {
        val ir = Programs.ir("function f(x) { if (x) return 1; return 2; }", "f", "f(1)")
        assertFalse("CheckWay" in ir, ir)
    }

    /** Code made to be entered at its loops has what follows them, but not an error in them. */
    @Test
    fun whatComesAfterTheLoop() = Programs.context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        ctx.eval("function g(i) { if (i === 200) throw 1; return i; } function f(n) { var s = 0; for (var i = 0; i < n; i++) { if (s < 0) throw s; if (i < 0) s += 3; s += g(i); } return s; }; try { f(1e9); } catch (e) { }")
        val cb = (ctx.eval("f").raw as JSClosure).code
        fun ir() = IrPrinter.print(IrBuilder(cb, ints = true, elems = true).build())
        val called = ir()
        assertEquals(3, Regex("CheckWay").findAll(called).count(), called)
        assertFalse("Return" in called, called)
        cb.enteredAtLoops = true
        val entered = ir()
        assertEquals(2, Regex("CheckWay").findAll(entered).count(), entered)
        assertTrue("Return" in entered, entered)
    }

    /** Ways found one after another: compiled again for some of them, then with all, and never given up for them. */
    @Test
    fun manyWays() = Programs.context(ExecutionMode.ADAPTIVE, 100).use { ctx ->
        val ways = (1..12).joinToString(" ") { "if (n === $it) s += $it;" }
        ctx.eval("function f(n) { var s = 0; $ways return s; } var r = 0; for (var k = 0; k < 300; k++) r += f(0);")
        for (n in 1..12) assertEquals(300.0 * n, ctx.eval("r = 0; for (var k = 0; k < 300; k++) r += f($n); r").asDouble())
        val cb: CodeBlock = (ctx.eval("f").raw as JSClosure).code
        assertEquals(T2Code.MOST_COLD, cb.t2Cold)
        assertEquals(0, cb.t2Recompiles)
        assertFalse(cb.t2Off)
        assertTrue(cb.compiled is T2Code)
    }
}
