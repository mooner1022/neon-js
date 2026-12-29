package dev.mooner.neonjs.runtime

/**
 * What the execution core reads of an engine's configuration, whatever the language (docs/IR_NEUTRALITY.md §10): the
 * limits of an execution and the JIT's settings. JavaScript's [RuntimeConfig] extends it.
 *
 * (Part of the core's interface for languages: public for NeonJS's language modules, not a stable API.)
 */
open class VmConfig {
    /** Maximum call depth before the language's stack overflow error is thrown. */
    @JvmField var maxCallDepth = 3000
    /** Execution time limit in milliseconds (0 = unlimited). */
    @JvmField var maxExecutionMillis = 0L
    /** Instruction budget (approximate, counted at loop back-edges and calls; 0 = unlimited). */
    @JvmField var maxStatements = 0L
    /**
     * Bytes the thread may allocate per top-level evaluation (0 = unlimited). Counted by HotSpot's per-thread counter;
     * where there is none (ART), approximated by the heap's growth since the evaluation started ([VmAgent]).
     */
    @JvmField var maxAllocatedBytes = 0L
    /** dev.mooner.neonjs.ExecutionMode ordinal: 0 interpreter, 1 compiled, 2 adaptive (dev.mooner.neonjs.jit.Jit). */
    @JvmField var executionMode = 0
    @JvmField var jitThreshold = 1000
    /**
     * Whether the optimizing tier is on, as it is by default (docs/OPTIMIZING_TIER.md; NeonEngine.Builder.optimizingTier,
     * [TIER2]): an interpreter may record value profiles in adaptive mode, and each block whose
     * baseline is installed is compiled again by the tier in the background (JitQueue). A block of a language whose
     * code does not speculate is compiled once, with the tier's passes (Dialect.speculates).
     */
    @JvmField var tier2 = TIER2
    /** Whether code is compiled by background threads (dev.mooner.neonjs.jit.JitQueue) rather than the calling thread. */
    @JvmField var backgroundJit = true
    /** Defines generated classes (JIT code, adapters); null = dev.mooner.neonjs.jit.CodeDefiners.default. */
    @JvmField var codeDefiner: dev.mooner.neonjs.jit.CodeDefiner? = null

    companion object {
        /** The default of [tier2]: `-Dneonjs.jit.tier2=false` turns the optimizing tier off. */
        @JvmField val TIER2: Boolean = System.getProperty("neonjs.jit.tier2") != "false"
    }
}

/**
 * What the execution core keeps of one thread's execution, whatever the language: the call depth, and the limits
 * (time, instructions, allocation) and interrupts that end an execution with a [TerminationException], checked at
 * calls and loops' back edges ([checkInterrupt]). JavaScript's [Agent] extends it. Not thread-safe but for
 * [requestInterrupt].
 *
 * (Part of the core's interface for languages: public for NeonJS's language modules, not a stable API.)
 */
open class VmAgent(config: VmConfig) {
    // (not declared in the constructor: the initializers below would then read an override, not set yet)
    open val config: VmConfig = config
    @JvmField var depth = 0
    /**
     * The depth at which a call is refused with the language's stack overflow error: the configuration's
     * [VmConfig.maxCallDepth], or less where the thread running the agent is known to hold fewer calls (the host
     * sets it on entering; NeonContext, [fitDepth]).
     */
    @JvmField var maxDepth = config.maxCallDepth
    /**
     * The deepest [depth] at which the thread's stack ran out since the host last looked (0: it did not), noted by
     * [stackRanOut]. A real StackOverflowError ends the execution, wherever in native code it was thrown; the depth it
     * came at tells how many calls that thread's stack holds, so that the next deep recursion there ends at
     * [maxDepth], in a call, with the error the language's code can catch. [UNCOUNTED] where it ran out in code
     * whose own recursion no depth counts ([stackRanOutUncounted]).
     */
    @JvmField var overflowDepth = 0

    /**
     * Notes [depth] as one the thread's stack did not hold: called where a StackOverflowError passes a call on its
     * way out, before the call's depth is given back. The innermost call it passes is the deepest, and what it does
     * is little, as the stack is all but used up there.
     */
    fun stackRanOut() {
        if (depth > overflowDepth) overflowDepth = depth
    }

    /**
     * Notes that the thread's stack ran out in code that recurses with no depth counted (a parser in text nested too
     * deep, the host's own code), where no call under that code noted its depth first: the depth of the calls above
     * says nothing of how many the stack holds, and is not taken for it.
     */
    fun stackRanOutUncounted() {
        if (overflowDepth == 0) overflowDepth = UNCOUNTED
    }
    @Volatile @JvmField var interruptRequested = false
    /** Calls left before the next interrupt check at function entry. */
    @JvmField var callBudget = 1024
    /**
     * What a direct call that returns a number (T2Code.number1 and the like) returned where it was none: the call gives
     * NaN then, and its caller takes the value from here at once (nothing runs in between). Null: NaN is the number.
     */
    @JvmField var notNumber: Any? = null
    @JvmField var deadlineNanos = 0L
    @JvmField var statementsLeft = Long.MAX_VALUE
    /** Blocks this agent queued for the background compiler that no thread took yet (dev.mooner.neonjs.jit.JitQueue). */
    @JvmField val jitQueued = java.util.concurrent.atomic.AtomicInteger()
    private var allocationBase = 0L

    /**
     * Charges a large allocation of about [bytes] against the allocation budget *before* it happens. The budget is
     * otherwise only sampled periodically, so a few huge allocations between two checks could exhaust the heap.
     *
     * Filling what is reserved takes time too, so a reservation of 64 KB or more is also charged as [work] of a unit
     * per 8 bytes, whether or not a memory limit is set: against the call budget, and through it the instruction
     * budget. The memory limit's refusal is an [AllocationLimitException]; the other limits that [work] reaches throw
     * their usual exceptions.
     */
    fun reserveAllocation(bytes: Long) {
        if (bytes < 65536) return
        // filling what is allocated takes time too: a byte is an eighth of an element's work
        work(bytes ushr 3)
        if (config.maxAllocatedBytes <= 0) return
        if (threadMX == null) {
            checkHeap(bytes)
            return
        }
        if (threadAllocatedBytes() - allocationBase + bytes > config.maxAllocatedBytes) throw AllocationLimitException()
    }

    /** When the heap was last collected by [checkHeap] (nanoTime). */
    private var lastHeapGc = 0L

    /**
     * The allocation budget where the runtime counts no thread's allocations (ART): the heap's growth since the
     * evaluation started (from the least seen in use since then), [extra] bytes about to be allocated included, may not
     * pass the budget, nor the heap come within a sixteenth of its maximum. What other threads allocate meanwhile
     * counts too, and garbage until it is collected: past the budget, the heap is collected (at most every 50 ms) and
     * measured again before the evaluation is stopped. Without this, the budget did nothing on ART, and a loop filling
     * an array took the host process down with an OutOfMemoryError.
     */
    private fun checkHeap(extra: Long) {
        if (!overHeap(extra)) return
        val now = System.nanoTime()
        if (now - lastHeapGc > 50_000_000L) {
            lastHeapGc = now
            Runtime.getRuntime().gc()
            if (!overHeap(extra)) return
        }
        throw AllocationLimitException()
    }

    private fun overHeap(extra: Long): Boolean {
        val rt = Runtime.getRuntime()
        val used = rt.totalMemory() - rt.freeMemory()
        // garbage from before the evaluation, collected since, is not room for more than the budget
        if (used < allocationBase) allocationBase = used
        val growth = used - allocationBase + extra
        return growth > config.maxAllocatedBytes || (growth > 0 && used + extra > rt.maxMemory() - rt.maxMemory() / 16)
    }

    /**
     * Counts one step of a loop that calls nothing that checks (a native function's call, a host callback) and checks
     * the limits once per 1,024 of them, as calls of the language's functions do at entry.
     */
    fun tick() {
        if (--callBudget < 0) {
            callBudget = 1024
            checkInterrupt()
        }
    }

    /** Units of [work] counted since the clock was last read by it. */
    private var workSinceClock = 0L

    /**
     * Counts work over about [n] elements (characters scanned or copied, array elements moved) that is about to run with
     * no check inside, as [tick] counts a call: 4,096 elements are one call, so the limits are checked at least once per
     * about four million elements, and before every operation larger than that. Without it a loop of such operations on
     * a large operand ran thousands of them (seconds each 4,096 back-edges) between two checks.
     *
     * Whatever the counters say, the clock and interrupts are also checked once per [CLOCK_EVERY] units, small calls
     * added up: an element can cost far more than a back edge (a BigInt digit, a code point encoded, a cloned
     * object), so the counters alone let some loops run seconds past the deadline. Long native loops call it as they
     * go, a chunk at a time ([workStep]), rather than once up front for the whole operation.
     */
    fun work(n: Long) {
        val since = workSinceClock + n
        if (since >= CLOCK_EVERY) {
            workSinceClock = 0
            checkWaitLimits()
        } else workSinceClock = since
        if (n < 4096) return
        val units = n ushr 12
        if (units >= callBudget) {
            callBudget = 1024
            checkInterrupt()
        } else {
            callBudget -= units.toInt()
        }
    }

    /**
     * For the [i]th step of a native loop (from 0): charges [WORK_CHUNK] units of [work] once per that many steps, each
     * step about an element's worth of work. Cheap enough to call on every step.
     *
     * A chunk is under the 4,096 units at which [work] starts to take from the call budget, so this reads the clock
     * and checks interrupts but charges no instructions: a policy with only `maxStatements` is not met by it.
     */
    fun workStep(i: Int) {
        if (i and (WORK_CHUNK - 1) == WORK_CHUNK - 1) work(WORK_CHUNK.toLong())
    }

    /**
     * Charges work of about [nanos] that will run with no check inside (a library call on large operands) *before* it
     * happens, as [reserveAllocation] does memory: throws the time limit's exception at once when the work would end
     * past the deadline, and takes it from the instruction budget (an instruction per 4 ns). Callers estimate low, so
     * that what is refused would have run past the limit anyway.
     */
    fun chargeWork(nanos: Long) {
        if (interruptRequested) throw InterruptedExecutionException("Execution interrupted")
        if (deadlineNanos != 0L && System.nanoTime() + nanos > deadlineNanos) throw ExecutionTimeoutException("Execution time limit exceeded")
        statementsLeft -= nanos / 4
        if (statementsLeft < 0) throw ResourceLimitException("Instruction limit exceeded")
    }

    fun startLimits() {
        interruptRequested = false
        restartLimits()
    }

    /** Gives what runs next the whole time, instruction and allocation budget, keeping a requested interrupt. */
    fun restartLimits() {
        deadlineNanos = if (config.maxExecutionMillis > 0) System.nanoTime() + config.maxExecutionMillis * 1_000_000 else 0L
        statementsLeft = if (config.maxStatements > 0) config.maxStatements else Long.MAX_VALUE
        if (config.maxAllocatedBytes > 0) allocationBase = if (threadMX != null) threadAllocatedBytes() else usedHeap()
    }

    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    /**
     * The state of the limits, for a thread that lets others evaluate meanwhile ([startLimits] replaces it; the
     * allocation base is that of the thread that started them).
     */
    fun saveLimits(): LongArray = longArrayOf(deadlineNanos, statementsLeft, allocationBase)

    fun restoreLimits(saved: LongArray) {
        deadlineNanos = saved[0]
        statementsLeft = saved[1]
        allocationBase = saved[2]
    }

    private val interrupts = java.util.concurrent.atomic.AtomicLong()

    /** How many interrupts were requested: a change shows one even after [startLimits] cleared [interruptRequested]. */
    val interruptCount: Long get() = interrupts.get()

    /** Sets [interruptRequested]; callable from any thread. */
    fun requestInterrupt() {
        interruptRequested = true
        interrupts.incrementAndGet()
    }

    private fun threadAllocatedBytes(): Long {
        val mx = threadMX ?: return 0L
        @Suppress("DEPRECATION") // threadId() needs JDK 19 / Android API 36
        return mx.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    /** Called periodically from loops; throws a [TerminationException] when limits are exceeded. */
    fun checkInterrupt() {
        // sticky until the next top-level evaluation (startLimits), so host code swallowing the exception inside a
        // callback cannot cancel the interrupt
        if (interruptRequested) throw InterruptedExecutionException("Execution interrupted")
        if (deadlineNanos != 0L && System.nanoTime() > deadlineNanos) throw ExecutionTimeoutException("Execution time limit exceeded")
        statementsLeft -= 4096
        if (statementsLeft < 0) throw ResourceLimitException("Instruction limit exceeded")
        if (config.maxAllocatedBytes > 0) {
            if (threadMX == null) checkHeap(0)
            else if (threadAllocatedBytes() - allocationBase > config.maxAllocatedBytes) throw ResourceLimitException("Memory allocation limit exceeded")
        }
    }

    /** The checks of [checkInterrupt] that apply while blocked waiting (no instruction / allocation accounting). */
    fun checkWaitLimits() {
        if (interruptRequested) throw InterruptedExecutionException("Execution interrupted")
        if (deadlineNanos != 0L && System.nanoTime() > deadlineNanos) throw ExecutionTimeoutException("Execution time limit exceeded")
    }

    companion object {
        /** Overflows at fewer calls than this are not taken for the stack's size ([fitDepth]). */
        const val MIN_FITTED_DEPTH = 64
        /** [overflowDepth] of an overflow that tells nothing of the calls ([stackRanOutUncounted]). */
        const val UNCOUNTED = Int.MAX_VALUE

        /**
         * The depth limit for a thread whose stack ran out at [overflowDepth] calls above where it entered, given its
         * limit so far [limit]: half that depth. The same recursion then ends in a call the next time, and so does
         * one whose calls take up to twice the stack: a call through a native (a callback of `map` or `sort`, a
         * proxy's trap, a generator) took 1.4 to 2 times a plain call's when measured, a callback of `replace` 3.8
         * times, and such a recursion runs out once more, halving the limit again. So does the same recursion while
         * the JVM compiles the engine's code, where a call's share of the stack grew threefold for a time (a 2 MB
         * thread ran out at 2,700 plain calls in a JVM just started and at 930 moments later). An overflow at under
         * [MIN_FITTED_DEPTH] calls says nothing of the calls (native code recursed with no call counted) and leaves
         * the limit as it is.
         */
        @JvmStatic
        fun fitDepth(limit: Int, overflowDepth: Int): Int =
            if (overflowDepth < MIN_FITTED_DEPTH) limit else minOf(limit, overflowDepth / 2)

        /** Units of [work] between two readings of the clock, however the instruction counters stand. */
        const val CLOCK_EVERY = 16384L
        /** Steps of a native loop charged at once by [workStep] (a power of two). */
        const val WORK_CHUNK = 1024

        /** HotSpot's per-thread allocation counter; none on ART, or with `-Dneonjs.allocationCounter=heap` (tests). */
        private val threadMX: com.sun.management.ThreadMXBean? = if (System.getProperty("neonjs.allocationCounter") == "heap") null else try {
            (java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)?.also {
                if (it.isThreadAllocatedMemorySupported && !it.isThreadAllocatedMemoryEnabled) it.isThreadAllocatedMemoryEnabled = true
            }
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Thrown to terminate execution (sandbox limits, interrupts). Not catchable by the language's code: its catch/finally
 * handlers rethrow it without running.
 */
open class TerminationException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class ExecutionTimeoutException(message: String) : TerminationException(message)
open class ResourceLimitException(message: String) : TerminationException(message)

/** The memory allocation limit refusing an allocation [VmAgent.reserveAllocation] was asked for before it happened. */
class AllocationLimitException : ResourceLimitException("Memory allocation limit exceeded")
class InterruptedExecutionException(message: String) : TerminationException(message)

/**
 * An exception the engine did not expect from its own code ([cause]: a bug, such as an index out of bounds): it ends
 * the execution, as a limit does, rather than reaching the language's code as an error it could catch and go on
 * after, in a state the failure may have left half updated.
 */
class EngineFaultException(cause: Throwable) : TerminationException("Internal engine error: $cause", cause)
