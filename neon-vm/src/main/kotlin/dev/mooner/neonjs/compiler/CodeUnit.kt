package dev.mooner.neonjs.compiler

/**
 * What the execution core (the JIT's policy, the optimizing tier, the frames it runs) reads of a unit of code, whatever
 * its language (docs/IR_NEUTRALITY.md §10): its bytecode and constants, exception handlers, registers and operand
 * stack, line table, flags, parameters, the code compiled for it and the tiers' state, and its language's dialect.
 * JavaScript's [CodeBlock] extends it; another language's code is one, or its own subclass.
 *
 * (Part of the core's interface for languages: public for NeonJS's language modules, not a stable API.)
 */
open class CodeUnit(@JvmField val name: String) {
    /** [GENERATOR], [ASYNC], [NO_JIT] and the language's own bits. */
    @JvmField var flags = 0
    /** [code], or as [pack] left it. */
    @Volatile private var bytecode: Any = PackedInts.NONE

    /** The bytecode: an opcode and its operands per instruction, in the language's encoding. */
    var code: IntArray
        get() = bytecode.let { if (it is IntArray) it else unpack() }
        set(v) { bytecode = v }

    /** (Of a unit [pack]ed, complete once [code] was read: whoever runs or compiles it reads that first.) */
    @JvmField var constants: Array<Any?> = arrayOfNulls(0)
    /**
     * Exception handlers: quadruples (startPc, endPc, handlerPc, stack depth at the handler), inner handlers first.
     */
    @JvmField var handlers: IntArray = PackedInts.NONE
    /** Registers, then the operand stack ([maxStack] at most), in a frame's slots. */
    @JvmField var numRegs = 0
    @JvmField var maxStack = 0
    /** The number of formal parameters. */
    @JvmField var formalCount = 0
    /** For each formal parameter, the register receiving the argument, or -1. */
    @JvmField var paramRegs: IntArray? = null
    /**
     * Pairs (pc, position) sorted by pc: where each statement starts (the optimizing tier stores its pc where something
     * can throw or call); the position is the language's (a source offset, a line).
     */
    var lineTable: IntArray
        get() = lines.let { if (it is IntArray) it else PackedInts.Reader(it as ByteArray).ints(2).also { t -> lines = t } }
        set(v) { lines = v }
    @Volatile private var lines: Any = PackedInts.NONE
    /**
     * JIT state (see dev.mooner.neonjs.jit.Jit): the code new activations of this unit run, once some is installed: the
     * [baseline], or a later version over it (docs/OPTIMIZING_TIER.md, "Code versions"), which can give way to the
     * baseline again. Every version runs a frame made for compiled code and answers on-stack replacement, so readers
     * need not care which one they get.
     */
    @JvmField @Volatile var compiled: Any? = null
    /** The first compiled code, once installed: never replaced. */
    @JvmField @Volatile var baseline: Any? = null
    /** Whether the optimizing tier's code for this unit deoptimized too often: it is not compiled by that tier again. */
    @JvmField var t2Off = false
    /**
     * The optimizing tier's dialect of the unit's language (a jit.opt.Dialect: its builder, ops, kinds and code
     * generator, how its baselines are compiled, docs/IR_NEUTRALITY.md).
     */
    @JvmField var dialect: Any? = null
    /** What the unit's language keeps of it besides its bytecode (another language's names of locals, say). */
    @JvmField var dialectData: Any? = null
    /**
     * The pcs where a speculation of the optimizing tier failed (an exit taken), which its next compilations of this
     * unit, or of units inlining it, do not make again (at [code].size: the parameters), but for what has moved on since
     * ([jit.opt.Grounds]); and how many times the unit was compiled again because of them.
     */
    @JvmField @Volatile var t2Failed: dev.mooner.neonjs.jit.opt.Failures? = null
    @JvmField var t2Recompiles = 0
    /**
     * How many times it was compiled again because a way was taken that had never been ([jit.opt.Speculation.cold]): not among
     * [t2Recompiles], for each is found once; past [jit.opt.T2Code.MOST_COLD] every way is built.
     */
    @JvmField var t2Cold = 0
    /** How many times because a loop was reached that had been left out ([jit.opt.T2Code.seen]). */
    @JvmField var t2Loops = 0

    /** Whether a speculation of the optimizing tier at [pc] failed before ([t2Failed]). */
    fun t2FailedAt(pc: Int): Boolean = t2Failed?.get(pc) ?: false

    /** [t2Failed], made where there is none. */
    fun failures(): dev.mooner.neonjs.jit.opt.Failures =
        t2Failed ?: synchronized(this) { t2Failed ?: dev.mooner.neonjs.jit.opt.Failures().also { t2Failed = it } }

    @JvmField var invocationCount = 0
    /**
     * What is left of [dev.mooner.neonjs.jit.Jit.LOOP_WORK] until the interpreter credits its loops toward compiling
     * the unit again. Kept from one activation to the next (a count that a race loses is not missed).
     */
    @JvmField var loopWork = dev.mooner.neonjs.jit.Jit.LOOP_WORK
    @JvmField @Volatile var jitFailed = false
    /** The pending dev.mooner.neonjs.jit.JitTask while the unit is queued or being compiled. */
    @JvmField @Volatile var jitTask: Any? = null
    /** What the optimizing tier's thread is to do for the unit (jit.opt.T2), which waits as long as the unit is there. */
    @JvmField internal var t2Work: Any? = null
    /** How much of [invocationCount] is loops', not calls'. */
    @JvmField var loopCount = 0
    /**
     * Whether the optimizing tier's code has to be enterable at its loops: the unit is called so seldom that the activation
     * running is what counts (Jit.loop), or one has been in a loop without an entry for long (T2Code.missed).
     */
    @JvmField @Volatile var enteredAtLoops = false
    /** Whether the functions this unit defines were queued for compilation (compiled mode). */
    @JvmField var childrenQueued = false

    /**
     * Keeps the bytecode and the line table small until something needs them, which for most units is never. [rest] is
     * given to [unpacked] then.
     */
    fun pack(rest: IntArray) {
        lines = PackedInts.pack(lineTable, 2)
        bytecode = PackedInts.pack(code, 0, rest)
    }

    @Synchronized
    private fun unpack(): IntArray {
        val b = bytecode
        if (b is IntArray) return b
        val r = PackedInts.Reader(b as ByteArray)
        val c = r.ints(0)
        unpacked(r.ints(0))
        // (last: who sees it sees the constants)
        bytecode = c
        return c
    }

    /** The unit is about to be run or compiled: makes what [pack] was told of in [rest]. */
    protected open fun unpacked(rest: IntArray) {}

    companion object {
        /** A generator's code (it suspends at yields), in every language. */
        const val GENERATOR = 4
        /** An async function's code (it suspends at awaits), in every language. */
        const val ASYNC = 8
        /** Code that stays interpreted. */
        const val NO_JIT = 4096
    }
}
