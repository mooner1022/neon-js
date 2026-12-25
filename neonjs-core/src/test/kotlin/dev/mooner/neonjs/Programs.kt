package dev.mooner.neonjs

import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.Failures
import dev.mooner.neonjs.jit.opt.IrBuilder
import dev.mooner.neonjs.jit.opt.IrPrinter
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.vm.JSClosure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

/** The test programs of the resources (each gives its lines of results), and the optimizing tier's IR. */
internal object Programs {
    fun context(mode: ExecutionMode, threshold: Int, t2: Boolean = true): NeonContext {
        val ctx = NeonEngine.builder().executionMode(mode).jitThreshold(threshold).backgroundCompilation(false).console(null).build().newContext()
        ctx.agent.config.tier2 = t2
        return ctx
    }

    /**
     * Program [name] gives the interpreter's results, at least [lines] of them, in both tiers, wherever an exit is taken or a loop
     * leaves its code to enter it again,
     * its functions compiled after so many ([thresholds]) calls and rounds of loops.
     */
    fun assertAsTheInterpreter(name: String, lines: Int, vararg thresholds: Int = intArrayOf(6)) {
        val src = javaClass.getResource("/$name")!!.readText()
        fun run(mode: ExecutionMode, threshold: Int, t2: Boolean = true) = context(mode, threshold, t2).use { it.eval(src).asString() }
        val expected = run(ExecutionMode.INTERPRETER, 1)
        assertTrue(expected.lines().size >= lines, "${expected.lines().size} lines")
        assertEquals(expected, run(ExecutionMode.COMPILED, 1, t2 = false))
        val saved = Jit.DEOPT_STRESS
        try {
            for (stress in intArrayOf(0, 5)) {
                Jit.DEOPT_STRESS = stress
                for (t in thresholds) assertEquals(expected, run(ExecutionMode.ADAPTIVE, t), "deoptStress=$stress, threshold $t")
            }
            Jit.DEOPT_STRESS = saved
            T2.REENTER_STRESS = 2
            for (t in thresholds) assertEquals(expected, run(ExecutionMode.ADAPTIVE, t), "reenterStress, threshold $t")
        } finally {
            Jit.DEOPT_STRESS = saved
            T2.REENTER_STRESS = 0
        }
        assertTrue(T2.failureReasons.keys.none { "VerifyError" in it || "gives kind" in it }, T2.failureReasons.keys.toString())
    }

    /**
     * The IR of the function [f] (an expression) of [src] after [warm] ran 40 times; with [found], as it is made again after
     * each access of an array's elements found them with boxes or without, where the code took it for the other.
     */
    fun ir(src: String, f: String, warm: String, found: Boolean = false): String = context(ExecutionMode.ADAPTIVE, 1 shl 30).use { ctx ->
        ctx.eval("$src; for (var w = 0; w < 40; w++) { $warm }")
        val code = (ctx.eval(f).raw as JSClosure).code
        if (found) code.t2Failed = Failures().also { for (pc in code.code.indices) it.add(ElemForm.noted(code, pc), null) }
        IrPrinter.print(IrBuilder(code, ints = true, elems = true).build())
    }
}
