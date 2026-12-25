package dev.mooner.neonjs.jit

import dev.mooner.neonjs.compiler.CodeUnit
import dev.mooner.neonjs.runtime.VmAgent
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater

/**
 * One code block's compilation, attached to the block ([CodeUnit.jitTask]) from the moment it is queued (or a thread
 * starts compiling it) until its code is installed. Exactly one thread compiles it: a background worker, or a thread
 * that needs the code now and takes it over from the queue ([JitQueue.claim]).
 */
class JitTask internal constructor(
    @JvmField val cb: CodeUnit,
    @JvmField val backend: JitBackend,
    /** The agent that queued the block; its queued tasks are withdrawn when its context closes. */
    @JvmField val owner: VmAgent?,
    claimed: Boolean,
) {
    internal val state = AtomicInteger(if (claimed) RUNNING else QUEUED)
    private val done = CountDownLatch(1)

    internal fun finish() = done.countDown()

    /** Waits up to [millis] for the code to be installed (or the task withdrawn); true if it was. */
    fun await(millis: Long): Boolean = done.await(millis, TimeUnit.MILLISECONDS)

    internal companion object {
        const val QUEUED = 0
        const val RUNNING = 1
        const val CANCELLED = 2
    }
}

/**
 * Background compilation: daemon worker threads take queued code blocks, as many as are waiting (up to a batch), and
 * compile them with one [JitBackend.compile] call per backend, so a batch shares the backend's fixed costs (one dex
 * file and class loader on Android). The JS thread keeps interpreting meanwhile (adaptive mode) or waits for its block
 * only (compiled mode, see [Jit.prepare]).
 *
 * System properties: `neonjs.jit.threads` (workers; 0 = no background compilation, everything is compiled on the
 * calling thread), `neonjs.jit.batch` (largest batch, default 32), `neonjs.jit.batchCode` (the instructions of a batch,
 * default 8192; a larger block is one by itself), `neonjs.jit.maxPending` (queued blocks beyond which callers compile
 * themselves, default 4096), `neonjs.jit.maxPendingPerContext` (the same for the blocks one context queued, default
 * 512: so that one cannot fill the queue the engines share). Work done by the workers is not charged to any context's
 * limits; what a caller compiles itself is.
 */
object JitQueue {
    @JvmField val THREADS: Int = Integer.getInteger("neonjs.jit.threads", (Runtime.getRuntime().availableProcessors() / 4).coerceIn(1, 2))
    private val BATCH: Int = Integer.getInteger("neonjs.jit.batch", 32).coerceAtLeast(1)
    /** The instructions of a batch, but for one block of more. */
    private val BATCH_CODE: Int = Integer.getInteger("neonjs.jit.batchCode", 8192)
    private val MAX_PENDING: Int = Integer.getInteger("neonjs.jit.maxPending", 4096)
    private val MAX_PENDING_PER_OWNER: Int = Integer.getInteger("neonjs.jit.maxPendingPerContext", 512)

    /** Batches compiled by the workers, the blocks in them, and queued blocks taken over by threads needing them. */
    @JvmField val batches = AtomicLong()
    @JvmField val batchedBlocks = AtomicLong()
    @JvmField val takenOver = AtomicLong()

    /**
     * A task that waits, which its block keeps ([CodeUnit.jitTask]) and the queue does not: a block goes with the program
     * that nobody runs any more, and with it, through what its code has seen, all of a context. One dropped without
     * NeonContext.close would otherwise stay until its blocks are compiled, for nobody.
     */
    private class Waiting(t: JitTask) : WeakReference<JitTask>(t) {
        val state = t.state
        val ownerQueued = t.owner?.jitQueued
    }

    private val queue = LinkedBlockingQueue<Waiting>()
    /** Tasks in state QUEUED. */
    private val pending = AtomicInteger()
    private val TASK: AtomicReferenceFieldUpdater<CodeUnit, Any> =
        AtomicReferenceFieldUpdater.newUpdater(CodeUnit::class.java, Any::class.java, "jitTask")
    @Volatile private var started = false

    /**
     * Queues [cb] for compilation with [backend]. True if the block is queued or being compiled now (by this call or
     * an earlier one); false if background compilation is off or the queue is full (the caller compiles it itself).
     */
    fun submit(cb: CodeUnit, backend: JitBackend, owner: VmAgent?): Boolean {
        if (THREADS <= 0) return false
        if (pending.incrementAndGet() > MAX_PENDING) {
            pending.decrementAndGet()
            return false
        }
        if (owner != null && owner.jitQueued.incrementAndGet() > MAX_PENDING_PER_OWNER) {
            owner.jitQueued.decrementAndGet()
            pending.decrementAndGet()
            return false
        }
        val t = JitTask(cb, backend, owner, claimed = false)
        if (!TASK.compareAndSet(cb, null, t)) {
            dequeued(t)
            return true
        }
        // installed in between (its task was detached just before ours was attached): withdraw ours
        if (cb.compiled != null || cb.jitFailed) {
            withdraw(t)
            return true
        }
        startWorkers()
        queue.add(Waiting(t))
        return true
    }

    /** [t] left state QUEUED (or was never queued): it counts no longer as pending, for everyone and for its owner. */
    private fun dequeued(t: JitTask) = dequeued(t.owner?.jitQueued)

    private fun dequeued(ownerQueued: AtomicInteger?) {
        pending.decrementAndGet()
        ownerQueued?.decrementAndGet()
    }

    /** The task of [w], or null where its block is gone: it is withdrawn then. */
    private fun task(w: Waiting): JitTask? {
        w.get()?.let { return it }
        if (w.state.compareAndSet(JitTask.QUEUED, JitTask.CANCELLED)) dequeued(w.ownerQueued)
        return null
    }

    /** Attaches [t], a task already claimed by the calling thread, to its block; false if the block has a task. */
    internal fun attach(t: JitTask): Boolean = TASK.compareAndSet(t.cb, null, t)

    /** Takes queued task [t] over for the calling thread; false if a worker has it already (or it was withdrawn). */
    internal fun claim(t: JitTask): Boolean {
        if (!t.state.compareAndSet(JitTask.QUEUED, JitTask.RUNNING)) return false
        dequeued(t)
        takenOver.incrementAndGet()
        return true
    }

    /** Compiles claimed tasks, a batch per backend, and installs their code. Never throws. */
    internal fun run(tasks: List<JitTask>) {
        for ((backend, ts) in tasks.groupBy { it.backend }) {
            val code = try {
                backend.compile(ts.map { it.cb })
            } catch (_: Throwable) {
                emptyList()
            }
            for ((i, t) in ts.withIndex()) install(t, code.getOrNull(i))
        }
    }

    private fun install(t: JitTask, code: CompiledCode?) {
        val cb = t.cb
        // the result first, then the task goes: a thread seeing neither would queue the block again. One that read
        // `compiled` just before it was set still can, and the baseline once installed stays: it goes with the block's
        // inlineTargets
        if (code != null) {
            if (cb.baseline == null) {
                cb.baseline = code
                cb.compiled = code
                // the optimizing tier's code over the baseline: at once for its stress mode, else in the background
                // (not where the baseline is the block's only code, made with the tier's passes: T2Code.whole)
                val definer = (t.backend as? ClassBackend)?.definer
                if (definer != null) {
                    if (dev.mooner.neonjs.jit.opt.T2.STRESS) dev.mooner.neonjs.jit.opt.T2.compileOver(cb, definer)
                    // (not where the baseline is the block's only code: made with the tier's passes, T2Code.whole)
                    else if ((code as? dev.mooner.neonjs.jit.opt.T2Code)?.whole != true) {
                        t.owner?.config?.let { c -> if (c.tier2) dev.mooner.neonjs.jit.opt.T2.submit(cb, definer, c.backgroundJit) }
                    }
                }
            }
        } else if (cb.baseline == null) cb.jitFailed = true
        TASK.compareAndSet(cb, t, null)
        t.finish()
    }

    private fun withdraw(t: JitTask) {
        if (!t.state.compareAndSet(JitTask.QUEUED, JitTask.CANCELLED)) return
        dequeued(t)
        TASK.compareAndSet(t.cb, t, null)
        t.finish()
    }

    /** Withdraws the queued tasks of [owner] (its context is closing); blocks being compiled are finished. */
    fun cancel(owner: VmAgent) {
        val it = queue.iterator()
        while (it.hasNext()) {
            val t = task(it.next())
            if (t == null) it.remove()
            else if (t.owner === owner) {
                it.remove()
                withdraw(t)
            }
        }
    }

    private fun startWorkers() {
        if (started) return
        synchronized(this) {
            if (started) return
            repeat(THREADS) { i ->
                val w = Thread(::work, "neonjs-jit-$i")
                w.isDaemon = true
                w.priority = Thread.NORM_PRIORITY - 1
                w.start()
            }
            started = true
        }
    }

    private fun work() {
        val batch = ArrayList<JitTask>(BATCH)
        val mine = ArrayList<JitTask>(BATCH)
        while (true) {
            batch.clear()
            mine.clear()
            try {
                batch.add(task(queue.take()) ?: continue)
            } catch (_: InterruptedException) {
                continue
            }
            // (a batch's code is installed once all of it is compiled, and all of it is held until then: large blocks go
            // by few, or alone)
            var size = batch[0].cb.code.size
            while (batch.size < BATCH) {
                val next = queue.peek() ?: break
                val nextSize = task(next)?.cb?.code?.size ?: 0
                if (size + nextSize > BATCH_CODE) break
                val t = task(queue.poll() ?: break) ?: continue
                batch.add(t)
                size += t.cb.code.size
            }
            for (t in batch) if (t.state.compareAndSet(JitTask.QUEUED, JitTask.RUNNING)) mine.add(t)
            if (mine.isEmpty()) continue
            for (t in mine) dequeued(t)
            batches.incrementAndGet()
            batchedBlocks.addAndGet(mine.size.toLong())
            run(ArrayList(mine))
        }
    }
}
