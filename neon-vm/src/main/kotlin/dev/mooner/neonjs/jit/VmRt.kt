package dev.mooner.neonjs.jit

import dev.mooner.neonjs.vm.VmFrame

/**
 * The execution core's own helpers of generated code, whatever the language (a language's runtime has the rest:
 * JavaScript's [JitRt]).
 *
 * (Part of the core's interface for languages: public for NeonJS's language modules, not a stable API.)
 */
object VmRt {
    /** Returned by [CompiledCode.run] given an interpreted frame at a pc it cannot be entered at. */
    @JvmField val NO_OSR = Any()

    /**
     * The [dev.mooner.neonjs.vm.VmFrame.pc] a loop at pc 0 is entered with in the code of a generator or an async function
     * (Jit.osr), whose frames are interpreted ones from the start: pc 0 is the start of the activation there, which takes
     * its parameters from the arguments.
     */
    const val LOOP_AT_START = -1

    /**
     * Returned by [CompiledCode.run] given an interpreted frame, when the code left for the interpreter (an exit): the
     * frame holds the interpreter state to continue with.
     */
    @JvmField val DEOPTED = Any()

    /**
     * Returned by [CompiledCode.run] given an interpreted frame, when a loop left the code to be entered again at once
     * ([VmDeopt.reenter]): the frame is at the loop's header. [Jit] does so; nothing else sees it but what runs code that
     * suspends.
     */
    @JvmField val REENTER = Any()

    /** Whether a loop of [code] is to leave it now and enter it again (T2Code.reenter). */
    @JvmStatic fun reenter(code: Any?): Boolean = (code as dev.mooner.neonjs.jit.opt.T2Code).reenter()

    /**
     * Whether register [r] of an interpreted frame's [slots] holds [v]: the same object, number (NaN is NaN, -0 is not 0)
     * or string.
     */
    @JvmStatic fun slotIs(slots: Array<Any?>, r: Int, v: Any?): Boolean {
        val x = slots[r]
        return x === v || x is Number && x.equals(v) || x is CharSequence && v is CharSequence && x.length == v.length && x.toString() == v.toString()
    }

    /** An activation starts in [code] (Graph.forLoops). */
    @JvmStatic fun started(code: Any?, agent: dev.mooner.neonjs.runtime.VmAgent) = (code as dev.mooner.neonjs.jit.opt.T2Code).startedAgain(agent)

    /** Result [r] of a call from or in [f] as a direct call that returns a number gives it (VmAgent.notNumber). */
    @JvmStatic fun asNumber(r: Any?, f: VmFrame): Double {
        if (r is Double) return r
        f.agent.notNumber = r
        return Double.NaN
    }

    /**
     * Whether the code running [f] ([code]) finds, at a loop back edge, a later version of its unit's code installed
     * (the optimizing tier's) that it can be entered at the loop header [pc].
     */
    @JvmStatic fun canTierUp(f: VmFrame, code: Any?, pc: Int): Boolean {
        val c = f.unit.compiled
        if (c === code || c !is dev.mooner.neonjs.jit.opt.T2Code) return false
        if (c.enteredAt(pc).let { it != null && it !== code }) return true
        // (a loop the code leaves out: the interpreter has a look at it first)
        if (c.leavesOut(pc)) return !c.remaking && !c.reverted
        if (c.closed) c.missed(f, pc)
        return false
    }
}
