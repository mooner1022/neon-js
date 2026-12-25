package dev.mooner.neonjs

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Number properties the optimizing tier reads and writes through their slots' cells (jit.opt.IrBuilder.cells). */
class NumberCellsTest {
    private fun context(mode: ExecutionMode, threshold: Int): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(threshold).backgroundCompilation(false).console(null).build().newContext()
        ctx.agent.config.tier2 = true
        return ctx
    }

    /** The interpreter's results, whatever else reads or writes the slots and wherever an exit is taken. */
    @Test
    fun asTheInterpreter() {
        val src = javaClass.getResource("/number-cells.js")!!.readText()
        fun run(mode: ExecutionMode, threshold: Int) = context(mode, threshold).use { it.eval(src).asString() }
        val expected = run(ExecutionMode.INTERPRETER, 1)
        assertTrue(expected.lines().size >= 50, "${expected.lines().size} lines")
        val saved = Jit.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 5)) {
                Jit.DEOPT_STRESS = stress
                assertEquals(expected, run(ExecutionMode.ADAPTIVE, 6), "deoptStress=$stress")
            }
        } finally {
            Jit.DEOPT_STRESS = saved
        }
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it }, T2.failureReasons.keys.toString())
    }

    private fun ir(source: String, warm: String): String = context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        ctx.eval("$source for (var k = 0; k < 40; k++) $warm")
        IrPrinter.print(IrBuilder((ctx.eval("f").raw as JSClosure).code, ints = true, elems = true).build())
    }

    /** The cell is found once, before the loop, for all the accesses in it. */
    @Test
    fun foundOnceBeforeTheLoop() {
        val ir = ir("function f(o, n) { for (var i = 0; i < n; i++) { o.x += i; o.x *= 0.5; } }", "f({ x: 1 }, 20);")
        assertEquals(1, Regex("SlotCell").findAll(ir).count(), ir)
        val loop = ir.lines().indexOfFirst { "loop" in it }
        assertTrue(ir.lines().indexOfFirst { "SlotCell" in it } < loop, ir)
        assertFalse("StoreSlot" in ir || "LoadSlot" in ir, ir)
    }

    /** Where the loop writes another value to that slot of an object that may be the same one, it is found again. */
    @Test
    fun foundAgainAfterAnotherValue() {
        val ir = ir("function f(o, p, n) { for (var i = 0; i < n; i++) { o.x += i; p.x = 's'; p.x = i; o.x += 1; } }", "f({ x: 1 }, { x: 1 }, 20);")
        val lines = ir.lines()
        assertEquals(2, lines.count { "SlotCell" in it }, ir)
        assertTrue(lines.indexOfFirst { "SlotCell" in it } > lines.indexOfFirst { "loop" in it }, ir)
    }
}
