package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.CodeUnit
import dev.mooner.neonjs.jit.CompiledCode
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.VmRt
import dev.mooner.neonjs.vm.VmFrame

/**
 * The superclass of the optimizing tier's classes: the code of one block ([block]) with what it was compiled against
 * ([data]: objects the code compares with or reads, which a class cannot hold as constants), and the count of its
 * deoptimizations. Code that deoptimizes too often gives way to the baseline for good ([exit]).
 */
abstract class T2Code(@JvmField val data: Array<Any?>, @JvmField val block: CodeUnit) : CompiledCode {
    @JvmField var deopts = 0

    /** How often a loop of the code looked whether to leave it ([reenter]), and the time that says yes. */
    private var looks = 0L
    private var leaveAt = 2L

    /**
     * Whether a loop of the code, a few thousand turns after the last look, is to leave it and enter it again ([T2.REENTER]):
     * at the second look of the code's activations, and then each time half as many again have been made as there were. So a
     * loop that runs on is in the method the platform compiled whole at the latest half as long again after it was there as
     * the code had run until then, and leaves the code a few dozen times in an hour.
     */
    fun reenter(): Boolean {
        val stress = T2.REENTER_STRESS
        if (stress > 0) return ++looks % stress == 0L
        if (++looks < leaveAt) return false
        leaveAt = looks + maxOf(1L, looks shr 1)
        return true
    }

    /** Exits by speculation (indexed as [data]), made when the first is taken; whether the code gave way already. */
    @JvmField var specExits: IntArray? = null
    @JvmField var reverted = false
    /** The definer the code came from, which its block's next compilation uses. */
    @JvmField var definer: dev.mooner.neonjs.jit.CodeDefiner? = null
    /** How an exit continues in the interpreter (the block's language's: T2.compile sets it). */
    @JvmField var resumer: Resumer = Resumer.NONE
    /**
     * Whether the code is its block's only code: a baseline made with the tier's passes, of a language whose code
     * does not speculate (T2.compileBaselines). The tier does not compile the block again.
     */
    @JvmField var whole = false
    /** The loop headers the code can be entered at by on-stack replacement, sorted. */
    @JvmField var osrPcs: IntArray = IntArray(0)

    /** The headers of the loops the code does not have, for no activation had been in them or got to them ([Graph.unseen]). */
    @JvmField var unseen: IntArray = IntArray(0)
    /** Whether the block is being compiled again as one of them ran ([seen]). */
    @JvmField @Volatile var remaking = false

    fun leavesOut(pc: Int): Boolean = java.util.Arrays.binarySearch(unseen, pc) >= 0

    /** An activation has been in a loop the code leaves out for a while, in the interpreter, which noted what it saw: once more, with it. */
    fun seen(f: VmFrame) {
        if (remaking || reverted) return
        remaking = true
        block.t2Loops++
        if (T2.TRACE) T2.trace(block, "${javaClass.simpleName.substringBefore('/')} has no loop ${f.pc}")
        T2.submitSeen(this, definer ?: return, f.agent.config.backgroundJit)
    }

    /** New activations run the block's baseline again. */
    fun giveWay() {
        reverted = true
        Jit.revert(block, this)
    }

    /**
     * Whether the code has loops it cannot be entered at because what is live there is not made (GraphBuilder.forgetEntries);
     * how often a loop looked for an entry in vain, since.
     */
    @JvmField var closed = false
    private var misses = 0

    /** Of a version for calls ([startedAgain]): the one it was made after, which activations in a loop of theirs enter. */
    @JvmField var atLoops: T2Code? = null
    private var again = false

    /** What is said of [code] besides its data and its block, and holds for any instance of its class: how it is entered, called and left. */
    class Traits(code: T2Code) {
        private val definer = java.lang.ref.WeakReference(code.definer)
        private val resumer = code.resumer
        private val whole = code.whole
        private val osrPcs = code.osrPcs
        private val unseen = code.unseen
        private val closed = code.closed
        private val params = code.params
        private val numbers = code.numbers
        private val numResult = code.numResult
        private val direct = code.direct

        /** Says it of [code], another instance; false where the definer is gone. */
        fun give(code: T2Code): Boolean {
            code.definer = definer.get() ?: return false
            code.resumer = resumer
            code.whole = whole
            code.osrPcs = osrPcs
            code.unseen = unseen
            code.closed = closed
            code.params = params
            code.numbers = numbers
            code.numResult = numResult
            code.direct = direct
            return true
        }
    }

    /**
     * Whether other compiled code may call the block with its arguments as JVM parameters ([direct0] to [direct4], by
     * their number): [f] is the caller's frame, [fn] the function called, [t] its `this`; the code makes its own frame.
     */
    @JvmField var direct = false
    open fun direct0(f: VmFrame, fn: Any?, t: Any?): Any? = throw IllegalStateException()
    open fun direct1(f: VmFrame, fn: Any?, t: Any?, a: Any?): Any? = throw IllegalStateException()
    open fun direct2(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Any?): Any? = throw IllegalStateException()
    open fun direct3(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Any?, c: Any?): Any? = throw IllegalStateException()
    open fun direct4(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Any?, c: Any?, d: Any?): Any? = throw IllegalStateException()

    // The same calls with numbers unboxed: `directN` with a double for each argument the caller has a number for (then
    // `odd` is null; the code's own entries give it the arguments that are no numbers after all), and `numberN` giving the
    // result as a double (VmRt.asNumber). A function's code has the forms that suit it (Graph.numbers, Graph.numResult);
    // any other goes through its boxed one, as these do.
    open fun number0(f: VmFrame, fn: Any?, t: Any?): Double = VmRt.asNumber(direct0(f, fn, t), f)
    open fun number1(f: VmFrame, fn: Any?, t: Any?, a: Any?): Double = VmRt.asNumber(direct1(f, fn, t, a), f)
    open fun direct1(f: VmFrame, fn: Any?, t: Any?, a: Double, odd: Any?): Any? = direct1(f, fn, t, arg(a, odd, 0))
    open fun number1(f: VmFrame, fn: Any?, t: Any?, a: Double, odd: Any?): Double = VmRt.asNumber(direct1(f, fn, t, arg(a, odd, 0)), f)
    open fun number2(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Any?): Double = VmRt.asNumber(direct2(f, fn, t, a, b), f)
    open fun direct2(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Any?, odd: Any?): Any? = direct2(f, fn, t, arg(a, odd, 0), b)
    open fun number2(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Any?, odd: Any?): Double = VmRt.asNumber(direct2(f, fn, t, arg(a, odd, 0), b), f)
    open fun direct2(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Double, odd: Any?): Any? = direct2(f, fn, t, a, arg(b, odd, 1))
    open fun number2(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Double, odd: Any?): Double = VmRt.asNumber(direct2(f, fn, t, a, arg(b, odd, 1)), f)
    open fun direct2(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Double, odd: Any?): Any? = direct2(f, fn, t, arg(a, odd, 0), arg(b, odd, 1))
    open fun number2(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Double, odd: Any?): Double = VmRt.asNumber(direct2(f, fn, t, arg(a, odd, 0), arg(b, odd, 1)), f)
    open fun number3(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Any?, c: Any?): Double = VmRt.asNumber(direct3(f, fn, t, a, b, c), f)
    open fun direct3(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Any?, c: Any?, odd: Any?): Any? = direct3(f, fn, t, arg(a, odd, 0), b, c)
    open fun number3(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Any?, c: Any?, odd: Any?): Double = VmRt.asNumber(direct3(f, fn, t, arg(a, odd, 0), b, c), f)
    open fun direct3(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Double, c: Any?, odd: Any?): Any? = direct3(f, fn, t, a, arg(b, odd, 1), c)
    open fun number3(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Double, c: Any?, odd: Any?): Double = VmRt.asNumber(direct3(f, fn, t, a, arg(b, odd, 1), c), f)
    open fun direct3(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Double, c: Any?, odd: Any?): Any? = direct3(f, fn, t, arg(a, odd, 0), arg(b, odd, 1), c)
    open fun number3(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Double, c: Any?, odd: Any?): Double = VmRt.asNumber(direct3(f, fn, t, arg(a, odd, 0), arg(b, odd, 1), c), f)
    open fun direct3(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Any?, c: Double, odd: Any?): Any? = direct3(f, fn, t, a, b, arg(c, odd, 2))
    open fun number3(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Any?, c: Double, odd: Any?): Double = VmRt.asNumber(direct3(f, fn, t, a, b, arg(c, odd, 2)), f)
    open fun direct3(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Any?, c: Double, odd: Any?): Any? = direct3(f, fn, t, arg(a, odd, 0), b, arg(c, odd, 2))
    open fun number3(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Any?, c: Double, odd: Any?): Double = VmRt.asNumber(direct3(f, fn, t, arg(a, odd, 0), b, arg(c, odd, 2)), f)
    open fun direct3(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Double, c: Double, odd: Any?): Any? = direct3(f, fn, t, a, arg(b, odd, 1), arg(c, odd, 2))
    open fun number3(f: VmFrame, fn: Any?, t: Any?, a: Any?, b: Double, c: Double, odd: Any?): Double = VmRt.asNumber(direct3(f, fn, t, a, arg(b, odd, 1), arg(c, odd, 2)), f)
    open fun direct3(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Double, c: Double, odd: Any?): Any? = direct3(f, fn, t, arg(a, odd, 0), arg(b, odd, 1), arg(c, odd, 2))
    open fun number3(f: VmFrame, fn: Any?, t: Any?, a: Double, b: Double, c: Double, odd: Any?): Double = VmRt.asNumber(direct3(f, fn, t, arg(a, odd, 0), arg(b, odd, 1), arg(c, odd, 2)), f)

    /** Argument [k] of a call that has it as a double: [d], or what is in [odd] for it. */
    private fun arg(d: Double, odd: Any?, k: Int): Any? = if (odd == null) d else (odd as Array<*>)[k] ?: d

    /** With [direct]: the parameters the code takes, those of them it takes as doubles, and whether it returns one. */
    @JvmField var params = -1
    @JvmField var numbers = 0
    @JvmField var numResult = false

    fun hasEntry(pc: Int): Boolean = java.util.Arrays.binarySearch(osrPcs, pc) >= 0

    /** The version that can be entered at the loop header [pc]: this one, or the one made for that. */
    fun enteredAt(pc: Int): T2Code? {
        if (hasEntry(pc)) return this
        val l = atLoops
        return if (l != null && !l.reverted && l.hasEntry(pc)) l else null
    }

    /**
     * An activation starts in the code, which was made to be entered at loops and makes for that what it would not
     * (Graph.forLoops): the block is called again after all, and compiled once more for the calls. This version stays,
     * for activations that are in a loop.
     */
    fun startedAgain(agent: dev.mooner.neonjs.runtime.VmAgent) {
        if (again) return
        again = true
        T2.submitForCalls(this, definer ?: return, agent.config.backgroundJit)
    }

    /**
     * The code declined a frame at the loop header [pc] (a register without the kind it speculated on: an int sum that
     * overflowed in the interpreter, say): that entry is not offered again (Jit.osr goes to the baseline there).
     */
    fun declined(pc: Int) {
        if (T2.TRACE) T2.trace(block, "${javaClass.simpleName.substringBefore('/')} declined at $pc")
        osrPcs = osrPcs.filter { it != pc }.toIntArray()
    }

    /**
     * A loop of [f], in the baseline, found no entry in the code, which is [closed]. One that goes on ([MISSES] looks, a few
     * thousand iterations each) is worth more than what the calls save: the block is compiled again, to be entered there.
     */
    fun missed(f: VmFrame, pc: Int) {
        val l = atLoops
        // (the version for loops has it, or cannot; but one made before the loop first ran)
        val before = l != null && !l.reverted && l.leavesOut(pc)
        if (block.enteredAtLoops || l != null && !l.reverted && !before || ++misses < MISSES) return
        block.enteredAtLoops = true
        if (before) block.t2Loops++
        definer?.let { T2.submit(block, it, f.agent.config.backgroundJit) }
    }

    companion object {
        private const val MISSES = 4

        /**
         * Deoptimizations after which a version of a block's code gives way to its baseline (and the block is compiled
         * again without the speculations that failed, [RECOMPILES] times at most, then not at all).
         */
        @JvmField val DEOPT_LIMIT = Integer.getInteger("neonjs.jit.t2DeoptLimit", 16)
        /**
         * Exits of one speculation after which the code gives way as well: one that keeps failing (an int sum that
         * overflows once a call) does not wait for [DEOPT_LIMIT] calls.
         */
        @JvmField val SPEC_LIMIT = Integer.getInteger("neonjs.jit.t2SpecLimit", 4)
        const val RECOMPILES = 3
        /** How many times a block is compiled again for ways taken at last, before its code has every way. */
        @JvmField val MOST_COLD = Integer.getInteger("neonjs.jit.t2MostCold", 4)
        /** How many times a block is compiled again for loops reached at last, before its code has every loop. */
        @JvmField val MOST_LOOPS = Integer.getInteger("neonjs.jit.t2MostLoops", 8)

        /**
         * An exit of [code] running [f] (its resumer) where the speculation [data] names (a [Speculation]) failed: it is
         * noted on its code block, and past [DEOPT_LIMIT] exits (or [SPEC_LIMIT] of this one) the block's baseline runs
         * new activations again (Jit.revert) while the block is compiled again, without the speculations that failed, or
         * with them made on what the caches hold now ([Grounds]: the exits before had the interpreter fill them).
         */
        @JvmStatic
        fun exit(code: T2Code, f: VmFrame, pc: Int, values: Array<Any?>, inner: Any?, spec: Int): Any? {
            failed(code, f, spec)
            return code.resumer.resume(f, pc, values, inner)
        }

        /**
         * [f] resumes in [code] with a register that is not of the kind it had where the code suspends (the interpreter,
         * or an earlier version, suspended it): nothing done yet, its baseline goes on with it (which takes any), or the
         * interpreter ([VmRt.NO_OSR]). Counted as an exit is: the code made after some of them takes any too.
         */
        @JvmStatic
        fun resumeDeclined(code: T2Code, f: VmFrame, spec: Int): Any? {
            failed(code, f, spec)
            val b = code.block.baseline as CompiledCode?
            return if (b != null && b !== code) b.run(f) else VmRt.NO_OSR
        }

        private fun failed(code: T2Code, f: VmFrame, spec: Int) {
            val s = code.data[spec] as Speculation
            if (!s.loop && !s.early) s.code.failures().add(s.pc, s.grounds)
            val counts = code.specExits ?: IntArray(code.data.size).also { code.specExits = it }
            val n = ++counts[spec]
            if (T2.TRACE) T2.trace(code.block, "exit $n of ${code.javaClass.simpleName.substringBefore('/')} at ${s.code.name}:${s.pc}${if (s.loop) " (loop)" else if (s.cold) " (way)" else ""}")
            if ((++code.deopts >= DEOPT_LIMIT || n >= SPEC_LIMIT && !code.remaking) && !code.reverted) {
                code.reverted = true
                Jit.revert(code.block, code)
                T2.reverted.incrementAndGet()
                val b = code.block
                val cold = s.cold && b.t2Cold < MOST_COLD
                if (cold) b.t2Cold++
                if (s.loop) b.t2Loops++
                val moved = s.grounds?.now()?.same(s.grounds) == false
                val again = moved && b.failures().moved < Failures.MOST_MOVED
                if (again) b.failures().moved++
                else if (s.early) {
                    // (asked where the program may not have: from now on where it does)
                    s.code.failures().setLate(s.pc)
                    b.failures().early++
                } else if (moved) s.code.failures().add(s.pc, s.grounds, last = true)
                if (!cold && !s.loop && !again && !s.early && ++b.t2Recompiles > RECOMPILES) b.t2Off = true
                else code.definer?.let { T2.submit(b, it, f.agent.config.backgroundJit, code.atLoops) }
            }
        }
    }
}

/**
 * How an exit of the optimizing tier's code continues the activation in its language's interpreter: [f], the frame the
 * code runs, at [pc] with [values] (its registers, then its operand stack), the calls compiled inlined around the exit
 * in [inner] (the language's records, innermost first, as its code generator made them). Returns the frame's result,
 * or VmRt.DEOPTED for a frame the interpreter gave the code (on-stack replacement), which goes on with it.
 */
fun interface Resumer {
    fun resume(f: VmFrame, pc: Int, values: Array<Any?>, inner: Any?): Any?

    companion object {
        /** Before the code's dialect gave its own (T2.instantiate): none. */
        @JvmField val NONE = Resumer { _, _, _, _ -> throw IllegalStateException("compiled code without its dialect's resumer") }
    }
}

/**
 * A speculation an exit stands for: made at [pc] of [code] (pc [CodeUnit.code].size: the parameters; the one after: what
 * suspended activations resume with, [Graph.resumeKinds]). [cold]: that the program goes on the way it always went there;
 * [loop]: that it does not get to a loop there, which the code leaves out ([Ir.LEAVE]). [grounds]: what it was made on,
 * where that may move on. [early]: made before a loop that may not get to it ([Inst.early]).
 */
class Speculation(
    @JvmField val code: dev.mooner.neonjs.compiler.CodeUnit,
    @JvmField val pc: Int,
    @JvmField val cold: Boolean = false,
    @JvmField val loop: Boolean = false,
    @JvmField val grounds: Grounds? = null,
    @JvmField val early: Boolean = false
)
