package dev.mooner.neonjs.jit

import dev.mooner.neonjs.jit.opt.Dialects
import dev.mooner.neonjs.vm.VmFrame
import java.util.concurrent.atomic.AtomicLong

/**
 * What the execution core does of deoptimization, whatever the language: a frame given the interpreter's state
 * ([write]), and a loop moving to a later version of its code ([tierUp]). How an exit continues in the interpreter is
 * the language's (its dialect's resumer: JavaScript's [Deopt]).
 *
 * (Part of the core's interface for languages: public for NeonJS's language modules, not a stable API.)
 */
object VmDeopt {
    /** Loops moved to a later version of their code ([tierUp]). */
    @JvmField val tierUps = AtomicLong()

    /**
     * Continues [f], whose code found a later version of its unit's code installed at a loop back edge
     * (VmRt.canTierUp), in that version: the frame becomes interpreted at the loop header [pc] with the registers
     * [values], then enters the new code there by on-stack replacement; where that code declines the entry or
     * deoptimizes, the language's interpreter goes on (Dialect.interpret). Returns the frame's result, or
     * [VmRt.DEOPTED] when the code was given [f] interpreted.
     */
    @JvmStatic
    fun tierUp(f: VmFrame, pc: Int, values: Array<Any?>): Any? {
        tierUps.incrementAndGet()
        val entered = !f.isCompiled
        val dialect = Dialects.of(f.unit)
        dialect.dropInlined(f)
        write(f, values)
        f.pc = pc
        if (dev.mooner.neonjs.jit.opt.T2.TRACE) dev.mooner.neonjs.jit.opt.T2.trace(f.unit, "tier-up at $pc")
        // (a loop that code leaves out goes on in the interpreter, which notes what it sees: VmRt.canTierUp)
        val later = f.unit.compiled
        val r = if (later is dev.mooner.neonjs.jit.opt.T2Code && later.leavesOut(pc) && later.enteredAt(pc) == null) VmRt.NO_OSR else Jit.osr(f)
        if (r !== VmRt.NO_OSR && r !== VmRt.DEOPTED) return r
        return if (entered) VmRt.DEOPTED else dialect.interpret(f)
    }

    /** Loops that left their code to enter it again ([reenter]). */
    @JvmField val reentries = AtomicLong()

    /**
     * Continues [f], one of whose loops left [code] at the header [pc] with the registers [values], in the same code: the
     * activation calls it anew, and so runs what the platform made of the method meanwhile (T2Code.reenter). The first
     * time in an activation that started in the code from here, under it; from then on, and in one the interpreter gave the
     * code, from where that is done ([VmRt.REENTER]): activations do not nest, however long the loop runs. Returns the
     * frame's result, or [VmRt.REENTER].
     */
    @JvmStatic
    fun reenter(f: VmFrame, pc: Int, values: Array<Any?>, code: CompiledCode): Any? {
        reentries.incrementAndGet()
        val entered = !f.isCompiled
        val dialect = Dialects.of(f.unit)
        dialect.dropInlined(f)
        write(f, values)
        f.pc = pc
        if (entered) return VmRt.REENTER
        val r = Jit.reenter(code, f)
        return if (r === VmRt.DEOPTED) dialect.interpret(f) else r
    }

    /** Among the values of an exit taken as an activation enters a loop: the register stays as the frame has it. */
    @JvmField val KEEP: Any = Any()

    /** Gives [f] slots (it keeps them if it has some) holding [values]: its registers, then its operand stack. */
    @JvmStatic
    fun write(f: VmFrame, values: Array<Any?>) {
        val code = f.unit
        if (values.size < code.numRegs || values.size > code.numRegs + code.maxStack) {
            throw IllegalStateException("deoptimization state of ${values.size} values for ${code.numRegs} registers")
        }
        var s = f.slots
        if (s === VmFrame.NO_SLOTS) {
            s = VmFrame.slotsFor(code)
            f.interpreted()
            f.slots = s
        }
        for (k in values.indices) values[k].let { if (it !== KEEP) s[k] = it }
        java.util.Arrays.fill(s, values.size, s.size, null)
        f.sp = values.size
    }
}
