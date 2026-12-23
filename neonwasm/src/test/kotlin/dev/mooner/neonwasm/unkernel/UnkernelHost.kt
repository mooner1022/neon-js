package dev.mooner.neonwasm.unkernel

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.runtime.VmConfig
import dev.mooner.neonwasm.ExternKind
import dev.mooner.neonwasm.FuncType
import dev.mooner.neonwasm.HostFunction
import dev.mooner.neonwasm.Limits
import dev.mooner.neonwasm.MemType
import dev.mooner.neonwasm.ModuleFunction
import dev.mooner.neonwasm.Op
import dev.mooner.neonwasm.ValType
import dev.mooner.neonwasm.WasmContext
import dev.mooner.neonwasm.WasmFunction
import dev.mooner.neonwasm.WasmImports
import dev.mooner.neonwasm.WasmInstance
import dev.mooner.neonwasm.WasmMemory
import dev.mooner.neonwasm.WasmModule
import dev.mooner.neonwasm.WasmTable
import dev.mooner.neonwasm.WasmTrap
import java.io.OutputStream
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Paths
import java.security.SecureRandom
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

/**
 * An experiment: a host for unkernel's kernel bundle (`unkernel.wasm`: Linux compiled to one wasm module, with the
 * aarch64 CPU of its user space linked in; https://github.com/pithings/unkernel) on NeonWasm. A port
 * of the part of unkernel's JavaScript host (js/core/kernel.ts, wasi.ts, block.ts, net.ts) that a boot to a shell
 * needs: one CPU, the console, the bundled initramfs, disks (a distro image, which the initramfs mounts under an
 * overlay; a data disk for what the guest changes, or the guest's memory without one) and a network ([UserNet]); no
 * other device. The emulator's JIT is answered: the wasm modules it compiles hot guest code to are instantiated here
 * too (jitCompile).
 *
 * The kernel runs each task on a wasm stack of its own and switches between them through the import
 * `wasm_switch_to`, which unkernel's host answers with JSPI (the calling stack is suspended on a promise). NeonWasm
 * has no stack switching: a wasm call is a JVM call. So here **every kernel task is a JVM thread with a
 * [WasmContext] of its own** (its value stack and call depth), all on the one instance, and a switch hands the one
 * baton from thread to thread: exactly one runs at a time, so the instance's memory, globals and table are never
 * touched by two.
 *
 * The bundle is not part of this repository (the kernel is GPL-2.0-only): its path is the first argument.
 */
class UnkernelHost(
    private val wasm: ByteArray,
    private val memoryMiB: Int,
    private val console: OutputStream,
    private val log: PrintStream,
    /** How the kernel's code runs: "adaptive" (interpreted, then compiled where it is hot), "compiled" or "interpreter". */
    private val jit: String = "adaptive",
    /** Whether the kernel's emulator may compile hot guest code to wasm modules of its own ([jitCompile]). */
    private val guestJit: Boolean = true,
    /** Where each module the emulator compiles is written (block-NNNNN.wasm), or null. */
    private val guestJitDump: java.io.File? = null,
    /**
     * The guest's disks (/dev/wda, wdb, ...). The bundled initramfs finds a distro image by its label (an erofs or
     * ext4 file system labelled `kwroot`), and a data disk by its (`kwdata`), on which the distro keeps what the guest
     * changes.
     */
    disks: List<UnkernelDisk> = emptyList(),
    /** Whether the guest has a network ([UserNet]: the host's sockets behind a network of its own). */
    network: Boolean = false,
) {
    /** What ended the kernel: its exit code, or 254 for a trap. */
    @Volatile var exitCode = -1
        private set
    @Volatile private var exited = false
    private val done = Semaphore(0)

    private lateinit var module: WasmModule
    private lateinit var instance: WasmInstance
    private lateinit var memory: WasmMemory
    private lateinit var retFromFork: ModuleFunction
    private var cmdline = ""
    private var initrd = ByteArray(0)

    // ---------------------------------------------------------------- counters (read by the watchdog)
    val switches = AtomicLong()
    val forks = AtomicLong()
    val idles = AtomicLong()
    val hostCalls = AtomicLong()
    val consoleBytes = AtomicLong()
    @Volatile var lastImport = ""
    @Volatile var liveThreads = 0
    private val startNanos = System.nanoTime()
    fun seconds() = (System.nanoTime() - startNanos) / 1e9

    // ---------------------------------------------------------------- console input
    private val inputLock = Object()
    private val input = ArrayDeque<Byte>()

    /** Queues console input; an idle kernel wakes. */
    fun sendInput(bytes: ByteArray) {
        synchronized(inputLock) {
            for (b in bytes) input.addLast(b)
            inputLock.notifyAll()
        }
    }

    /** Called when the kernel idles with no input queued (on the kernel's thread): a script feeds its next line here. */
    @Volatile var onIdle: (() -> Unit)? = null

    // ---------------------------------------------------------------- tasks

    /** A kernel task's parked stack: the thread waits on [baton] for the task that switches back to it. */
    private class Parked {
        val baton = Semaphore(0)
        var from = 0L
        var dropped = false
    }

    /** What unwinds a stack that never runs again (unkernel's STACK_DROPPED): no kernel code runs on the way. */
    private class StackDropped : Throwable(null, null, false, false)

    // (touched by the thread that holds the baton only)
    private val parked = HashMap<Long, Parked>()

    private fun newContext(): WasmContext {
        val config = VmConfig()
        config.maxCallDepth = 20_000
        config.executionMode = when (jit) {
            "interpreter" -> Jit.MODE_INTERPRETER
            "compiled" -> Jit.MODE_COMPILED
            "adaptive" -> Jit.MODE_ADAPTIVE
            else -> throw IllegalArgumentException("--jit $jit")
        }
        config.tier2 = true
        return WasmContext(config)
    }

    /** Starts a thread for a wasm stack: it runs [f] on a context of its own. */
    private fun startStack(name: String, f: ModuleFunction, args: Array<Any?>) {
        val t = Thread(null, {
            liveThreads++
            try {
                newContext().invoke(f, args)
                fatal("$name returned")
            } catch (_: StackDropped) {
            } catch (e: Throwable) {
                trap(name, e)
            } finally {
                liveThreads--
            }
        }, name, STACK_BYTES)
        t.isDaemon = true
        t.start()
    }

    /**
     * `wasm_switch_to(prev, next, isNew, prevDead)`: parks the calling stack as [prev]'s and runs [next], on a fresh
     * stack through `ret_from_fork(prev, next)` if [isNew]. Returns, when some task switches back to [prev], that
     * task. The order is kernel.ts's: [prev] is registered before [next] runs.
     */
    private fun switchTo(prev: Long, next: Long, isNew: Boolean, prevDead: Boolean): Long {
        if (exited) throw StackDropped()
        switches.incrementAndGet()
        val me = if (prevDead) null else Parked().also { parked[prev] = it }
        if (isNew) {
            // a parked task resumes on a fresh stack too (park.c): its old one never runs again
            parked.remove(next)?.let { it.dropped = true; it.baton.release() }
            forks.incrementAndGet()
            startStack("task-${java.lang.Long.toHexString(next)}", retFromFork, arrayOf(prev, next))
        } else {
            val p = parked.remove(next) ?: run {
                fatal("switch to unknown task 0x${java.lang.Long.toHexString(next)}")
                throw StackDropped()
            }
            p.from = prev
            p.baton.release()
        }
        if (me == null) throw StackDropped()
        me.baton.acquireUninterruptibly()
        if (me.dropped || exited) throw StackDropped()
        return me.from
    }

    private fun exit(code: Int, why: String) {
        if (exited) return
        exited = true
        exitCode = code
        log.printf("[host %.1fs] %s%n", seconds(), why)
        synchronized(inputLock) { inputLock.notifyAll() }
        done.release()
    }

    private fun fatal(what: String) = exit(255, "fatal: $what")

    private fun trap(where: String, e: Throwable) {
        if (e is WasmTrap) exit(254, "wasm trap in $where: ${e.message} (last import: $lastImport)")
        else {
            exit(254, "host error in $where: $e (last import: $lastImport)")
            e.printStackTrace(log)
        }
    }

    // ---------------------------------------------------------------- memory

    private fun buf(): ByteBuffer = ByteBuffer.wrap(memory.bytes).order(ByteOrder.LITTLE_ENDIAN)
    private fun u32(v: Any?): Int = v as Int
    /** A pointer the kernel passes as i64 (RAM is below 4 GiB, and below 2 GiB here). */
    private fun ptr(v: Any?): Int = Math.toIntExact(v as Long)

    // ---------------------------------------------------------------- WASI (unkernel's js/core/wasi.ts)

    private sealed class Fd
    private object Stdin : Fd()
    private object Stdout : Fd()
    private object Stderr : Fd()
    private class Dir(val name: ByteArray, val files: Map<String, ByteArray>) : Fd()
    private class File(val data: ByteArray, var pos: Int = 0) : Fd()

    private val fds = HashMap<Int, Fd>()
    private val stderrText = StringBuilder()
    private val random = SecureRandom()
    private val monoBase = System.nanoTime()

    private fun clockNs(id: Int): Long = if (id == 0) System.currentTimeMillis() * 1_000_000L else System.nanoTime() - monoBase

    private fun stdinQueued(): Int = synchronized(inputLock) { input.size }

    private class Sub(val userdata: Long, val tag: Int, val clock: Int, val deadline: Long, val fd: Int)
    private class Event(val userdata: Long, val type: Int, val error: Int, val nbytes: Long)

    private fun subscriptions(inp: Int, n: Int): List<Sub> {
        val b = buf()
        return List(n) { i ->
            val at = inp + 48 * i
            val userdata = b.getLong(at)
            val tag = b.get(at + 8).toInt() and 0xFF
            if (tag == EVENTTYPE_CLOCK) {
                val clock = b.getInt(at + 16)
                val timeout = b.getLong(at + 24)
                val abs = b.getShort(at + 40).toInt() and 1
                Sub(userdata, tag, clock, if (abs != 0) timeout else clockNs(clock) + timeout, -1)
            } else Sub(userdata, tag, 0, 0, b.getInt(at + 16))
        }
    }

    private fun ready(subs: List<Sub>): List<Event> {
        val events = ArrayList<Event>()
        for (s in subs) {
            if (s.tag == EVENTTYPE_CLOCK) {
                if (clockNs(s.clock) >= s.deadline) events.add(Event(s.userdata, s.tag, 0, 0))
                continue
            }
            val f = fds[s.fd]
            var error = 0
            var nbytes = 0L
            if (f == null || f is Dir) error = BADF
            else if (s.tag == EVENTTYPE_FD_READ) {
                when (f) {
                    is Stdin -> {
                        val q = stdinQueued()
                        if (q == 0) continue
                        nbytes = q.toLong()
                    }
                    is File -> nbytes = (f.data.size - f.pos).toLong()
                    else -> error = BADF
                }
            } else if (s.tag != EVENTTYPE_FD_WRITE || f is Stdin) error = BADF
            events.add(Event(s.userdata, s.tag, error, nbytes))
        }
        return events
    }

    private fun writeEvents(out: Int, nevents: Int, events: List<Event>) {
        val b = buf()
        for ((i, ev) in events.withIndex()) {
            val at = out + 32 * i
            for (j in 0 until 32 step 8) b.putLong(at + j, 0)
            b.putLong(at, ev.userdata)
            b.putShort(at + 8, ev.error.toShort())
            b.put(at + 10, ev.type.toByte())
            b.putLong(at + 16, ev.nbytes)
        }
        b.putInt(nevents, events.size)
    }

    /** `poll_oneoff`: what is ready now, or the wait for the nearest deadline or console input (the kernel's idle). */
    private fun pollOneoff(inp: Int, out: Int, nsubs: Int, nevents: Int): Int {
        if (exited) throw StackDropped()
        if (nsubs == 0) return INVAL
        val subs = subscriptions(inp, nsubs)
        val now = ready(subs)
        if (now.isNotEmpty()) {
            writeEvents(out, nevents, now)
            return 0
        }
        idles.incrementAndGet()
        onIdle?.invoke()
        var deadline = Long.MAX_VALUE
        for (s in subs) if (s.tag == EVENTTYPE_CLOCK) deadline = minOf(deadline, System.nanoTime() + (s.deadline - clockNs(s.clock)))
        synchronized(inputLock) {
            while (!exited && input.isEmpty() && pendingIrqs.get() == 0) {
                val left = if (deadline == Long.MAX_VALUE) 60_000_000_000L else deadline - System.nanoTime()
                if (left <= 0) break
                inputLock.wait(left / 1_000_000, (left % 1_000_000).toInt())
                if (deadline == Long.MAX_VALUE) break
            }
        }
        if (exited) throw StackDropped()
        deliverIrqs()
        writeEvents(out, nevents, ready(subs))
        return 0
    }

    private fun iovecs(iovs: Int, n: Int): List<IntArray> {
        val b = buf()
        return List(n) { intArrayOf(b.getInt(iovs + 8 * it), b.getInt(iovs + 8 * it + 4)) }
    }

    private fun wasi(name: String): ((Array<Any?>) -> Any?)? = when (name) {
        "args_sizes_get" -> { a ->
            val b = buf()
            b.putInt(u32(a[0]), args.size)
            b.putInt(u32(a[1]), args.sumOf { it.size })
            0
        }
        "args_get" -> { a ->
            val b = buf()
            var at = u32(a[1])
            for ((i, arg) in args.withIndex()) {
                b.putInt(u32(a[0]) + 4 * i, at)
                System.arraycopy(arg, 0, memory.bytes, at, arg.size)
                at += arg.size
            }
            0
        }
        "clock_time_get" -> { a ->
            val id = u32(a[0])
            if (id > 3) INVAL else {
                buf().putLong(u32(a[2]), clockNs(id))
                0
            }
        }
        "random_get" -> { a ->
            val bytes = ByteArray(u32(a[1]))
            random.nextBytes(bytes)
            System.arraycopy(bytes, 0, memory.bytes, u32(a[0]), bytes.size)
            0
        }
        "fd_write" -> { a ->
            val f = fds[u32(a[0])]
            if (f !is Stdout && f !is Stderr) BADF else {
                var total = 0
                for ((p, len) in iovecs(u32(a[1]), u32(a[2])).map { it[0] to it[1] }) {
                    if (len == 0) continue
                    if (f is Stdout) {
                        console.write(memory.bytes, p, len)
                        consoleBytes.addAndGet(len.toLong())
                    } else {
                        stderrText.append(String(memory.bytes, p, len, Charsets.UTF_8))
                        if (stderrText.length > 4096) stderrText.delete(0, stderrText.length - 4096)
                    }
                    total += len
                }
                if (f is Stdout) console.flush()
                buf().putInt(u32(a[3]), total)
                0
            }
        }
        "fd_read" -> { a ->
            val f = fds[u32(a[0])]
            val n = u32(a[2])
            var total = 0
            when (f) {
                is Stdin -> {
                    synchronized(inputLock) {
                        for (v in iovecs(u32(a[1]), n)) {
                            var got = 0
                            while (got < v[1] && input.isNotEmpty()) memory.bytes[v[0] + got++] = input.removeFirst()
                            total += got
                            if (got < v[1]) break
                        }
                    }
                    if (total == 0 && n != 0) AGAIN else {
                        buf().putInt(u32(a[3]), total)
                        0
                    }
                }
                is File -> {
                    for (v in iovecs(u32(a[1]), n)) {
                        val take = minOf(v[1], f.data.size - f.pos)
                        System.arraycopy(f.data, f.pos, memory.bytes, v[0], take)
                        f.pos += take
                        total += take
                        if (take < v[1]) break
                    }
                    buf().putInt(u32(a[3]), total)
                    0
                }
                else -> BADF
            }
        }
        "fd_close" -> { a -> if (fds[u32(a[0])] is File) { fds.remove(u32(a[0])); 0 } else BADF }
        "fd_filestat_get" -> { a ->
            val f = fds[u32(a[0])]
            if (f == null) BADF else {
                val b = buf()
                val at = u32(a[1])
                for (j in 0 until 64 step 8) b.putLong(at + j, 0)
                b.put(at + 16, (if (f is File) 4 else if (f is Dir) 3 else 2).toByte())
                b.putLong(at + 24, 1)
                if (f is File) b.putLong(at + 32, f.data.size.toLong())
                0
            }
        }
        "fd_prestat_get" -> { a ->
            val f = fds[u32(a[0])]
            if (f !is Dir) BADF else {
                val b = buf()
                b.putInt(u32(a[1]), 0)
                b.putInt(u32(a[1]) + 4, f.name.size)
                0
            }
        }
        "path_open" -> { a ->
            val d = fds[u32(a[0])]
            val oflags = u32(a[4])
            if (d == null) BADF
            else if (d !is Dir) NOTDIR
            else if (oflags and (1 or 8) != 0) ROFS
            else {
                val name = String(memory.bytes, u32(a[2]), u32(a[3]), Charsets.UTF_8).replace(Regex("^(\\.?/)+"), "")
                val data = d.files[name]
                if (data == null) NOENT
                else if (oflags and 2 != 0) NOTDIR
                else {
                    var fd = 4
                    while (fds.containsKey(fd)) fd++
                    fds[fd] = File(data)
                    buf().putInt(u32(a[8]), fd)
                    0
                }
            }
        }
        "poll_oneoff" -> { a -> pollOneoff(u32(a[0]), u32(a[1]), u32(a[2]), u32(a[3])) }
        "sched_yield" -> { _ -> if (exited) throw StackDropped() else 0 }
        "proc_exit" -> { a ->
            val code = u32(a[0])
            exit(code, when (code) {
                0 -> "power off"
                1 -> "halt"
                2 -> "restart"
                253 -> "kernel panic: ${stderrText.toString().trim()}"
                else -> "exit $code"
            })
            throw StackDropped()
        }
        else -> null
    }

    // ---------------------------------------------------------------- module "unkernel"

    // ---------------------------------------------------------------- the emulator's JIT (unkernel's js/core/jit.ts)

    // The kernel's aarch64 emulator interprets guest code (kw_run) and compiles the blocks that are hot to wasm: it
    // writes a module into its memory and asks the host to put the module's function `f` in a slot of the kernel's
    // function table, which the emulator then calls in place of interpreting the block. Here such a module is one
    // more NeonWasm module on the kernel's memory and table, and its function is compiled to JVM code like any
    // other once it is hot.

    /** Blocks the emulator had compiled, those it freed or replaced, requests that failed, and the modules' bytes. */
    val guestCompiled = AtomicLong()
    val guestFreed = AtomicLong()
    val guestFailed = AtomicLong()
    val guestBytes = AtomicLong()
    private var guestNanos = 0L
    private var guestSlow = false
    private var guestLogged = 0
    private var table: WasmTable? = null
    /** The context the blocks' modules are instantiated on (their functions run on the calling task's). */
    private val guestContext by lazy { newContext() }
    /** By slot: the table's entry before its first block, and the block's module there now. */
    private val guestSaved = HashMap<Int, Any?>()
    private val guestLive = HashMap<Int, WasmModule>()
    // what became of the blocks' functions, counted as each block leaves its slot (and at the end, those still there)
    private val blockSizes = intArrayOf(64, 256, 1024, 4096, Int.MAX_VALUE)
    private val blocksBySize = LongArray(blockSizes.size)
    private val blocksCompiledBySize = LongArray(blockSizes.size)
    private var blocksTooLarge = 0L
    private var blocksNotHot = 0L
    private var blockInts = 0L
    private var blocksWithVectors = 0L
    private var blockVectorOps = 0L

    private fun jitWarn(what: String) {
        if (guestLogged++ < 5) log.println("[host] guest jit: $what")
    }

    private fun jitCaps(): Int {
        if (!guestJit) return 0
        if (table == null) {
            jitWarn("the kernel exports no __indirect_function_table: off")
            return 0
        }
        // (no fused multiply-add or shared memory here; the vector instructions and what the emitted modules may
        // use besides: guestCaps)
        return CAP_AVAILABLE or CAP_MEM32 or CAP_TABLE or guestCaps
    }

    private fun validSlot(table: WasmTable, slot: Int) =
        slot > 0 && slot < table.size && (guestSaved.containsKey(slot) || table.elems[slot] is WasmFunction)

    /**
     * `kw_host_jit_compile(ptr, len, slot, flags)`: instantiates the module of [len] bytes at [ptr] on the kernel's
     * memory and table and puts its function `f` in [slot]. The cost of compiling as the kernel is told it (0 not
     * known yet, 1 normal, 2 slow), or -1 where it failed.
     */
    private fun jitCompile(ptr: Long, len: Long, slot: Int, flags: Int): Int {
        val t0 = System.nanoTime()
        try {
            val table = table
            if (!guestJit || table == null) throw IllegalStateException("not enabled")
            if (!validSlot(table, slot)) throw IllegalStateException("bad slot $slot")
            if (len <= 0 || len > MAX_BLOCK_MODULE || ptr < 0 || ptr + len > memory.bytes.size) throw IllegalStateException("bad module range $ptr+$len")
            val bytes = memory.bytes.copyOfRange(ptr.toInt(), (ptr + len).toInt())
            guestJitDump?.let { java.io.File(it, "block-%05d.wasm".format(guestCompiled.get() + guestFailed.get())).writeBytes(bytes) }
            val m = WasmModule.decode(bytes)
            val f = guestContext.instantiate(m) { mod, name ->
                if (mod != "env") null else when (name) {
                    "memory" -> memory
                    "table" -> table
                    else -> null
                }
            }.function("f") ?: throw IllegalStateException("the module exports no function f")
            if (flags and JIT_WARM != 0) {
                f.call(*Array<Any?>(f.type.params.size) { k ->
                    when (f.type.params[k]) {
                        ValType.I32 -> 0
                        ValType.I64 -> 0L
                        ValType.F32 -> 0f
                        ValType.F64 -> 0.0
                        else -> null
                    }
                })
            }
            val prev = table.elems[slot]
            table.elems[slot] = f
            if (guestSaved.containsKey(slot)) {
                guestFreed.incrementAndGet()
                guestLive[slot]?.let { retired(it) }
            } else guestSaved[slot] = prev
            guestLive[slot] = m
            guestCompiled.incrementAndGet()
            guestBytes.addAndGet(len)
            guestNanos += System.nanoTime() - t0
            return jitCost()
        } catch (e: StackDropped) {
            throw e
        } catch (e: Exception) {
            guestFailed.incrementAndGet()
            guestNanos += System.nanoTime() - t0
            jitWarn("compiling into slot $slot failed: ${e.message ?: e}")
            return -1
        }
    }

    /** As unkernel's host measures it: slow from 68 us for a KiB of module, and normal again below 54. */
    private fun jitCost(): Int {
        guestCostPin?.let { return it }
        val bytes = guestBytes.get()
        if (guestCompiled.get() < 64 || bytes <= 0) return 0
        val us = guestNanos / 1e3 / (bytes / 1024.0)
        guestSlow = us >= (if (guestSlow) 54 else 68)
        return if (guestSlow) 2 else 1
    }

    /** `kw_host_jit_free(slot)`: the slot's entry is what it was before its first block. */
    private fun jitFree(slot: Int) {
        val table = table
        if (table == null || !guestSaved.containsKey(slot)) {
            guestFailed.incrementAndGet()
            jitWarn("free of slot $slot, which holds no block")
            return
        }
        table.elems[slot] = guestSaved.remove(slot)
        guestLive.remove(slot)?.let { retired(it) }
        guestFreed.incrementAndGet()
    }

    /** Counts what became of a block's functions: compiled to JVM code, too large for it, or never hot enough. */
    private fun retired(m: WasmModule) {
        for (c in m.codes) {
            val k = blockSizes.indexOfFirst { c.code.size < it }
            blocksBySize[k]++
            blockInts += c.code.size
            // (the vector instructions among them: what the emulator emits with `simd` among its capabilities)
            var vectors = 0
            var pc = 0
            while (pc < c.code.size) {
                if (c.code[pc] >= Op.SIMD) vectors++
                pc += Op.length(c.code, pc)
            }
            if (vectors > 0) blocksWithVectors++
            blockVectorOps += vectors
            val unit = c.unit
            when {
                unit.baseline != null -> blocksCompiledBySize[k]++
                !Jit.canCompile(unit) || unit.jitFailed -> blocksTooLarge++
                else -> blocksNotHot++
            }
        }
    }

    /** The emulator's JIT in a line, for the end of a run. */
    fun guestJitSummary(): String {
        for (m in guestLive.values) retired(m)
        guestLive.clear()
        val sizes = StringBuilder()
        var from = 0
        for (k in blockSizes.indices) {
            if (blocksBySize[k] > 0) {
                val range = if (blockSizes[k] == Int.MAX_VALUE) "$from+" else "$from-${blockSizes[k] - 1}"
                sizes.append(" $range: ${blocksCompiledBySize[k]}/${blocksBySize[k]}")
            }
            from = blockSizes[k]
        }
        return "blocks ${guestCompiled.get()} (${guestBytes.get()} bytes of wasm, ${guestNanos / 1_000_000} ms to instantiate), " +
            "freed or replaced ${guestFreed.get()}, failed ${guestFailed.get()}; their functions compiled to JVM code, by ints of code:" +
            "$sizes; too large $blocksTooLarge, not hot enough $blocksNotHot; $blockInts ints in all" +
            (if (blockVectorOps > 0) "; $blocksWithVectors with vector instructions, $blockVectorOps of those" else "")
    }

    // ---------------------------------------------------------------- disks (unkernel's js/core/block.ts)

    private class Disk(spec: UnkernelDisk) {
        val name: String = spec.file.name
        val readOnly = spec.readOnly
        val channel: java.nio.channels.FileChannel = java.nio.channels.FileChannel.open(
            spec.file.toPath(),
            *(if (readOnly) arrayOf(java.nio.file.StandardOpenOption.READ)
            else arrayOf(java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)),
        )
        /** In whole sectors. */
        val size = channel.size() / 512 * 512
    }

    private val disks = disks.map { Disk(it) }
    val diskReads = AtomicLong()
    val diskBytesRead = AtomicLong()
    val diskWrites = AtomicLong()
    val diskBytesWritten = AtomicLong()
    val diskFlushes = AtomicLong()

    /** kwblk's probe of disk [dev]: its size, flags and block size at [info], or -ENODEV past the last one. */
    private fun blockInfo(dev: Int, info: Int): Int {
        val d = disks.getOrNull(dev) ?: return -ENODEV
        val b = buf()
        b.putLong(info, d.size)
        b.putInt(info + 8, if (d.readOnly) BLK_F_RO else BLK_F_FLUSH)
        b.putInt(info + 12, 512)
        return 0
    }

    /**
     * One request of kwblk's at [req]: {dev u32, op u32, sector u64, bytes u64, nseg u32, status i32, nseg x {address
     * u64, length u64}}. It is done before this returns (0: done; unkernel's host answers 1 for one it finishes
     * later, and the driver then reaps it), from or into the guest's pages as the request lists them. A flush reaches
     * the host's disk (the file's data is forced).
     */
    private fun blockSubmit(req: Int): Int {
        val b = buf()
        val d = disks.getOrNull(b.getInt(req)) ?: return -ENODEV
        val op = b.getInt(req + 4)
        val off = b.getLong(req + 8) * 512
        val bytes = b.getLong(req + 16)
        val nseg = b.getInt(req + 24)
        try {
            if (op == BLK_FLUSH) {
                if (!d.readOnly) d.channel.force(false)
                diskFlushes.incrementAndGet()
                return 0
            }
            if (off < 0 || bytes < 0 || off + bytes > d.size) return -EIO
            if (op == BLK_WRITE && d.readOnly) return -EROFS
            if (op != BLK_READ && op != BLK_WRITE) return -EOPNOTSUPP
            var at = off
            for (i in 0 until nseg) {
                val a = b.getLong(req + BLK_SEGS + 16 * i)
                val l = b.getLong(req + BLK_SEGS + 16 * i + 8)
                if (a < 0 || l < 0 || a + l > memory.bytes.size || at + l > off + bytes) return -EIO
                val pages = ByteBuffer.wrap(memory.bytes, a.toInt(), l.toInt())
                while (pages.hasRemaining()) {
                    val filePos = at + pages.position() - a.toInt()
                    if (op == BLK_READ) {
                        if (d.channel.read(pages, filePos) < 0) return -EIO
                    } else d.channel.write(pages, filePos)
                }
                at += l
            }
        } catch (e: java.io.IOException) {
            log.println("[host] disk ${d.name}: op $op at $off, $bytes bytes: $e")
            return -EIO
        }
        if (op == BLK_READ) {
            diskReads.incrementAndGet()
            diskBytesRead.addAndGet(bytes)
        } else {
            diskWrites.incrementAndGet()
            diskBytesWritten.addAndGet(bytes)
        }
        return 0
    }

    // ---------------------------------------------------------------- interrupts and the network (kernel.ts, net.ts)

    /**
     * What other threads ask the kernel's attention for (the bits of its `wasm_host_irqs` word): they never write the
     * guest's memory. The thread that runs the kernel moves them into the word where it enters the host
     * ([deliverIrqs]), and an idle kernel wakes for them ([pollOneoff]).
     */
    private val pendingIrqs = java.util.concurrent.atomic.AtomicInteger()
    private var irqAddr = -1

    private fun raiseIrq(bits: Int) {
        pendingIrqs.getAndUpdate { it or bits }
        synchronized(inputLock) { inputLock.notifyAll() }
    }

    /** On the thread that runs the kernel only. */
    private fun deliverIrqs() {
        if (irqAddr < 0) return
        val bits = pendingIrqs.getAndSet(0)
        if (bits == 0) return
        val b = buf()
        b.putInt(irqAddr, b.getInt(irqAddr) or bits)
    }

    /** Frames for the guest, until its driver takes them (wasm_driver_net_recv). */
    private val netRx = java.util.concurrent.ConcurrentLinkedDeque<ByteArray>()
    internal val net: UserNet? = if (network) UserNet({ log.println(it) }) { frame ->
        netRx.addLast(frame)
        raiseIrq(IRQ_NET)
    } else null

    /** Ends what the host holds for the guest: its disks are forced and closed, its sockets closed. */
    fun close() {
        net?.close()
        for (d in disks) {
            try {
                if (!d.readOnly) d.channel.force(true)
                d.channel.close()
            } catch (e: java.io.IOException) {
                log.println("[host] disk ${d.name}: $e")
            }
        }
    }

    /** The devices that are not there: each probe's answer for "not there" is the one its host gives in unkernel's js/core. */
    private fun unkernel(name: String): ((Array<Any?>) -> Any?)? = when (name) {
        "wasm_switch_to" -> { a -> switchTo(a[0] as Long, a[1] as Long, u32(a[2]) != 0, u32(a[3]) != 0) }
        "wasm_dump_stacktrace" -> { a -> memory.bytes[ptr(a[0])] = 0; null }
        "wasm_driver_console_size" -> { _ -> 0 }
        "wasm_driver_fb_init", "wasm_driver_input_init", "wasm_driver_sound_init", "wasm_driver_camera_init" -> { _ -> -ENODEV.toLong() }
        "wasm_driver_serial_init", "wasm_driver_usb_init", "wasm_driver_bt_init", "wasm_driver_shm_init",
        "wasm_driver_vsock_init" -> { _ -> -ENODEV }
        "wasm_driver_block_info" -> { a -> blockInfo(u32(a[0]), ptr(a[1])) }
        "wasm_driver_block_submit" -> { a -> blockSubmit(ptr(a[0])) }
        "wasm_driver_virtio_init" -> { _ -> 0 }
        "wasm_driver_net_init" -> { a ->
            val n = net
            if (n == null) -1L else {
                n.mac.copyInto(memory.bytes, ptr(a[0]))
                0L
            }
        }
        "wasm_driver_net_send" -> { a ->
            val at = ptr(a[0])
            net?.send(memory.bytes.copyOfRange(at, at + ptr(a[1])))
            a[1]
        }
        "wasm_driver_net_rx_len" -> { _ -> (netRx.peekFirst()?.size ?: 0).toLong() }
        "wasm_driver_net_recv" -> { a ->
            val f = netRx.pollFirst()
            if (f == null) 0L else {
                val at = ptr(a[0])
                if (at != 0) f.copyInto(memory.bytes, at, 0, minOf(f.size, ptr(a[1])))
                f.size.toLong()
            }
        }
        "wasm_driver_block_reap" -> { _ -> 0L }
        "kw_host_jit_caps" -> { _ -> jitCaps() }
        "kw_host_jit_compile" -> { a -> jitCompile(a[0] as Long, a[1] as Long, u32(a[2]), u32(a[3])) }
        "kw_host_jit_free" -> { a -> jitFree(u32(a[0])); null }
        else -> null
    }

    // ---------------------------------------------------------------- boot

    private lateinit var args: List<ByteArray>

    fun boot(cmdlineOverride: String?) {
        var t = System.nanoTime()
        module = WasmModule.decode(wasm)
        log.printf("[host] decoded and validated %d bytes in %d ms%n", wasm.size, (System.nanoTime() - t) / 1_000_000)
        val sections = customSections(wasm)
        initrd = sections["unkernel.initrd"] ?: ByteArray(0)
        cmdline = cmdlineOverride ?: sections["unkernel.cmdline"]?.toString(Charsets.UTF_8) ?: ""
        log.println("[host] cmdline \"$cmdline\", initrd ${initrd.size} bytes, memory $memoryMiB MiB")
        args = listOf("vmlinux", cmdline).map { (it + "\u0000").toByteArray(Charsets.UTF_8) }
        fds[0] = Stdin
        fds[1] = Stdout
        fds[2] = Stderr
        fds[3] = Dir("/".toByteArray(), if (initrd.isNotEmpty()) mapOf("initrd" to initrd) else emptyMap())

        val pages = memoryMiB * 16L
        memory = WasmMemory(MemType(Limits(pages, pages)))
        val unresolved = ArrayList<String>()
        val imports = HashMap<String, Any>()
        for (imp in module.imports) {
            val key = "${imp.module}.${imp.name}"
            if (imp.kind == ExternKind.MEMORY) {
                imports[key] = memory
                continue
            }
            if (imp.kind != ExternKind.FUNC) throw IllegalStateException("import $key")
            val type: FuncType = module.types[imp.typeIndex]
            val impl = when (imp.module) {
                "wasi_snapshot_preview1" -> wasi(imp.name)
                "unkernel" -> unkernel(imp.name)
                else -> null
            }
            if (impl == null) unresolved.add(key)
            val f = impl ?: { _ -> throw IllegalStateException("unresolved kernel import $key called") }
            imports[key] = HostFunction(type) { a ->
                hostCalls.incrementAndGet()
                lastImport = imp.name
                if (pendingIrqs.get() != 0) deliverIrqs()
                val r = f(a)
                if (type.results.isEmpty()) null else arrayOf(r)
            }
        }
        log.println("[host] ${unresolved.size} imports answer with a trap if called (devices that are not there)")

        // the start function (__wasm_init_memory) runs here, on this thread's context
        t = System.nanoTime()
        instance = newContext().instantiate(module) { m, n -> imports["$m.$n"] }
        log.printf("[host] instantiated in %d ms%n", (System.nanoTime() - t) / 1_000_000)
        val banner = instance.global("linux_banner")?.let { g ->
            val at = (g.value as Long).toInt()
            var e = at
            while (memory.bytes[e] != 0.toByte()) e++
            String(memory.bytes, at, e - at, Charsets.UTF_8).trim()
        }
        log.println("[host] $banner")
        irqAddr = (instance.global("wasm_host_irqs")!!.value as Long).toInt()
        table = instance.table("__indirect_function_table")
        retFromFork = instance.function("ret_from_fork") as ModuleFunction
        startStack("boot", instance.function("_start") as ModuleFunction, arrayOfNulls(0))
    }

    /** Waits for the kernel to end, at most [millis]; whether it did. */
    fun await(millis: Long): Boolean = done.tryAcquire(millis, java.util.concurrent.TimeUnit.MILLISECONDS)

    private companion object {
        /** A task thread's JVM stack: a wasm call is two JVM calls of the interpreter. */
        const val STACK_BYTES = 64L shl 20
        const val ENODEV = 19
        const val EIO = 5
        const val EROFS = 30
        const val EOPNOTSUPP = 95
        const val BLK_READ = 0
        const val BLK_WRITE = 1
        const val BLK_FLUSH = 2
        const val BLK_F_RO = 1
        const val BLK_F_FLUSH = 2
        const val IRQ_NET = 4
        const val BLK_SEGS = 32
        const val AGAIN = 6
        const val BADF = 8
        const val INVAL = 28
        const val NOENT = 44
        const val NOTDIR = 54
        const val ROFS = 69
        const val EVENTTYPE_CLOCK = 0
        const val EVENTTYPE_FD_READ = 1
        const val EVENTTYPE_FD_WRITE = 2
        // kw_host_jit_caps' bits, and kw_host_jit_compile's flag for a first call of the function
        const val CAP_AVAILABLE = 1
        const val CAP_MEM32 = 2
        const val CAP_TABLE = 16
        const val CAP_SIMD = 32
        const val CAP_TAIL = 128
        const val CAP_V2 = 256
        const val CAP_CHAIN = 512
        const val JIT_WARM = 1
        const val MAX_BLOCK_MODULE = 1L shl 20
        /** `-Dunkernel.jitCost=0|1|2`: the cost every compile reports (unkernel's KW_JIT_COST), in place of the measured one. */
        val guestCostPin: Int? = Integer.getInteger("unkernel.jitCost")

        /**
         * What the emulator's JIT is told it may emit besides plain modules (unkernel's jitcore.zig): the vector
         * instructions (v128), as the JS host tells it where the engine has them, and with
         * `-Dunkernel.jitCaps=tail,chain,v2` also `tail`, tail calls (`return_call`); `chain`, a module that leaves
         * towards a compiled block enters that block's module itself, by a tail call through the table (needs
         * `tail`); `v2`, the module format of a function for each cluster of a region's blocks. `nosimd` takes
         * the vector instructions out, for comparison.
         */
        val guestCaps: Int = (System.getProperty("unkernel.jitCaps") ?: "").split(',').filter { it.isNotBlank() }.fold(CAP_SIMD) { bits, name ->
            when (name.trim()) {
                "tail" -> bits or CAP_TAIL
                "chain" -> bits or CAP_CHAIN
                "v2" -> bits or CAP_V2
                "simd" -> bits or CAP_SIMD
                "nosimd" -> bits and CAP_SIMD.inv()
                else -> throw IllegalArgumentException("unkernel.jitCaps: $name")
            }
        }
    }
}

/** The bundle's custom sections by name (the kernel's initramfs and command line are two of them). */
private fun customSections(wasm: ByteArray): Map<String, ByteArray> {
    val out = HashMap<String, ByteArray>()
    var p = 8
    fun leb(): Int {
        var r = 0
        var shift = 0
        while (true) {
            val b = wasm[p++].toInt()
            r = r or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) return r
            shift += 7
        }
    }
    while (p < wasm.size) {
        val id = wasm[p++].toInt()
        val size = leb()
        val end = p + size
        if (id == 0) {
            val n = leb()
            val name = String(wasm, p, n, Charsets.UTF_8)
            out[name] = wasm.copyOfRange(p + n, end)
        }
        p = end
    }
    return out
}

/** A disk of the guest's: an image file, read-only or written through to. */
class UnkernelDisk(val file: java.io.File, val readOnly: Boolean)

/**
 * A new data disk at [file], from the template the bundle carries (its `unkernel.datadisk` section: unkernel's sparse
 * image format, gzipped: "KWSPARS1", the image's size, a block size and the indices of the blocks that follow). An
 * ext4 file system labelled `kwdata`, empty. Written beside [file] and moved there whole.
 */
fun createDataDisk(wasm: ByteArray, file: java.io.File) {
    var img = customSections(wasm)["unkernel.datadisk"] ?: throw IllegalStateException("the bundle carries no data disk template")
    if (img.size >= 2 && img[0] == 0x1f.toByte() && img[1] == 0x8b.toByte()) {
        img = java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(img)).use { it.readBytes() }
    }
    val b = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)
    if (img.size < 24 || String(img, 0, 8, Charsets.ISO_8859_1) != "KWSPARS1") throw IllegalStateException("the data disk template is not a kwsparse image")
    val size = b.getLong(8)
    val blockSize = b.getInt(16)
    val n = b.getInt(20)
    val dataAt = 24 + 8L * n
    if (size <= 0 || blockSize < 512 || n < 0 || img.size.toLong() != dataAt + n.toLong() * blockSize) {
        throw IllegalStateException("the data disk template: $size bytes, $n blocks of $blockSize in ${img.size} bytes")
    }
    val tmp = java.io.File(file.path + ".tmp")
    java.io.RandomAccessFile(tmp, "rw").use { f ->
        f.setLength(0)
        f.setLength(size)
        for (i in 0 until n) {
            val index = b.getLong(24 + 8 * i)
            if (index < 0 || (index + 1) * blockSize > size) throw IllegalStateException("the data disk template: block $index")
            f.seek(index * blockSize)
            f.write(img, (dataAt + i.toLong() * blockSize).toInt(), blockSize)
        }
        f.fd.sync()
    }
    Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
}

private fun imageFile(path: String, option: String): java.io.File {
    val f = java.io.File(path)
    // (an image file only: never a device of the host's)
    if (!Files.isRegularFile(f.toPath())) throw IllegalArgumentException("$option $path: not a regular file")
    return f
}

/** A terminal is asked where its cursor is with this (ESC [ 6 n), and answers on its input. */
private val CURSOR_QUERY = byteArrayOf(0x1b, '['.code.toByte(), '6'.code.toByte(), 'n'.code.toByte())

/**
 * Boots the bundle: `UnkernelHostKt <unkernel.wasm> [--mem MiB] [--timeout seconds] [--append cmdline]
 * [--script lines] [--prompt text] [--stdin [--local-echo]] [--jit adaptive|compiled|interpreter] [--guest-jit on|off]
 * [--guest-jit-dump DIR] [--distro IMAGE] [--data IMAGE] [--net] [--profile FILE] [--record-profile FILE]`.
 * - `--distro` is a distro image of unkernel's release (debian.erofs, alpine.erofs), read-only. What the guest
 *   changes is kept in its memory (give it more of that: `--mem 1024`), unless there is a data disk.
 * - `--data` is a data disk, written through to: the guest's /data, where each distro keeps what changes of its root
 *   file system. A file that is not there is made from the bundle's template ([createDataDisk]).
 * - `--net` gives the guest a network ([UserNet]): what it connects to, the host connects to.
 * - `--record-profile` counts how often the blocks of the kernel's largest functions run (SplitProfile) and writes
 *   the counts when the run ends; the run is about twice as slow. `--profile` is such a file: the blocks that ran
 *   seldom are put apart, which makes the emulator's loop faster with `--guest-jit off` (a seventh, with a file
 *   recorded so). The loop does other work with the emulator's JIT on, where no gain was measured: of what it
 *   runs then, more than half is in blocks a file recorded with the JIT off puts apart. Record and use a file
 *   with the same `--guest-jit`.
 *
 * - `--stdin` gives the guest's console what is read from stdin, as it is. `--local-echo` with it is for a terminal
 *   that shows what is typed itself and sends it a line at a time (one in line mode, which is what there is under
 *   gradle: a process it starts has no terminal whose mode it could set): the guest's echo of a typed line is not
 *   shown a second time, and the guest's question where the cursor is does not reach the terminal, whose answer
 *   would show as if typed. Not for input through a pipe, where the guest's echo is the only one.
 *
 * The console goes to stdout, the host's notes to stderr with the seconds since the start: each line of the console
 * again and the kernel's state every ten seconds too, but not with `--stdin`, where they would land in what is being
 * typed. A script's lines are typed one at a time, each when the kernel is idle and the console's last output ends
 * with the prompt.
 */
fun main(argv: Array<String>) {
    fun opt(name: String): String? = argv.indexOf("--$name").let { if (it >= 0 && it + 1 < argv.size) argv[it + 1] else null }
    val wasm = Files.readAllBytes(Paths.get(argv[0]))
    val timeout = (opt("timeout") ?: "600").toLong()
    val prompt = opt("prompt") ?: "# "
    val script = ArrayDeque((opt("script") ?: "").split('\n').filter { it.isNotBlank() })
    val log = System.err
    // Somebody is at the console: the notes that come while the kernel runs (each console line again with its time,
    // the state every ten seconds) would land in what they are typing, where stderr is the same terminal.
    val stdin = argv.contains("--stdin")
    // What was typed that the terminal has shown already (--local-echo): the guest's echo of it is not shown again.
    val localEcho = argv.contains("--local-echo")
    val shown = java.util.ArrayDeque<Byte>()

    // the console, raw to stdout; its tail kept for the script, and each line's time noted for the log
    val tail = StringBuilder()
    val line = java.io.ByteArrayOutputStream()
    lateinit var host: UnkernelHost
    val console = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (!localEcho) return show(b, off, off + len)
            var from = off
            synchronized(shown) {
                // (the echo is what comes next, a byte for a byte; anything else, and what is left of it is shown)
                while (from < off + len && shown.isNotEmpty()) {
                    if (shown.peekFirst() == b[from]) { shown.removeFirst(); from++ } else shown.clear()
                }
            }
            // The question where the cursor is (busybox's shell asks it at each prompt) is not passed on: a terminal
            // in line mode shows its answer as if it were typed, and sends it with the next line.
            val kept = java.io.ByteArrayOutputStream(off + len - from)
            for (i in from until off + len) {
                if (b[i] == CURSOR_QUERY[asked]) {
                    if (++asked == CURSOR_QUERY.size) asked = 0
                    continue
                }
                kept.write(CURSOR_QUERY, 0, asked)   // (not that question: what was held of it is shown)
                asked = 0
                if (b[i] == CURSOR_QUERY[0]) asked = 1 else kept.write(b[i].toInt())
            }
            show(kept.toByteArray(), 0, kept.size())
        }
        private var asked = 0
        private fun show(b: ByteArray, from: Int, end: Int) {
            if (from == end) return
            System.out.write(b, from, end - from)
            for (i in from until end) {
                tail.append((b[i].toInt() and 0xFF).toChar())
                if (stdin) continue
                if (b[i] == '\n'.code.toByte()) {
                    log.printf("[console %.1fs] %s%n", host.seconds(), line.toByteArray().toString(Charsets.UTF_8).trimEnd())
                    line.reset()
                } else line.write(b[i].toInt())
            }
            if (tail.length > 256) tail.delete(0, tail.length - 256)
        }
        override fun flush() = System.out.flush()
    }
    val disks = ArrayList<UnkernelDisk>()
    opt("distro")?.let { disks.add(UnkernelDisk(imageFile(it, "--distro"), readOnly = true)) }
    opt("data")?.let {
        val f = java.io.File(it)
        if (!f.exists()) {
            createDataDisk(wasm, f)
            log.println("[host] made the data disk $f (${f.length() shr 20} MiB, sparse)")
        }
        disks.add(UnkernelDisk(imageFile(it, "--data"), readOnly = false))
    }
    opt("record-profile")?.let {
        val f = java.io.File(it)
        dev.mooner.neonjs.jit.SplitProfile.record()
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { dev.mooner.neonjs.jit.SplitProfile.save(f) } })
        log.println("[host] counting how often blocks run, for $f: this run is slower")
    }
    opt("profile")?.let {
        val f = imageFile(it, "--profile")
        log.println("[host] the block counts of $f: ${dev.mooner.neonjs.jit.SplitProfile.load(f)} methods")
    }
    host = UnkernelHost(
        wasm, (opt("mem") ?: "256").toInt(), console, log, opt("jit") ?: "adaptive",
        guestJit = opt("guest-jit") != "off", guestJitDump = opt("guest-jit-dump")?.let { java.io.File(it).apply { mkdirs() } },
        disks = disks, network = argv.contains("--net"),
    )
    host.onIdle = {
        if (script.isNotEmpty() && tail.endsWith(prompt)) {
            val next = script.removeFirst()
            log.printf("[host %.1fs] typing: %s%n", host.seconds(), next)
            tail.setLength(0)
            host.sendInput((next + "\n").toByteArray())
        }
    }
    if (stdin) {
        Thread({
            val b = ByteArray(256)
            while (true) {
                val n = System.`in`.read(b)
                if (n < 0) break
                if (localEcho) synchronized(shown) {
                    // (a line's end is echoed as CR LF)
                    for (i in 0 until n) {
                        if (b[i] == '\n'.code.toByte()) shown.addLast('\r'.code.toByte())
                        shown.addLast(b[i])
                    }
                }
                host.sendInput(b.copyOf(n))
            }
        }, "stdin").apply { isDaemon = true }.start()
    }
    if (!stdin) Thread({
        while (true) {
            Thread.sleep(10_000)
            log.printf("[host %.1fs] switches %d, tasks started %d, threads %d, idles %d, host calls %d (last %s), console %d bytes%n",
                host.seconds(), host.switches.get(), host.forks.get(), host.liveThreads, host.idles.get(), host.hostCalls.get(),
                host.lastImport, host.consoleBytes.get())
        }
    }, "watchdog").apply { isDaemon = true }.start()

    host.boot(opt("append"))
    val ended = host.await(timeout * 1000)
    System.out.flush()
    if (!ended) log.printf("[host %.1fs] timeout: the kernel is still running%n", host.seconds())
    log.println("[host] guest jit: " + host.guestJitSummary())
    host.close()
    if (host.diskReads.get() > 0) {
        log.println("[host] disks: ${host.diskReads.get()} reads, ${host.diskBytesRead.get()} bytes; ${host.diskWrites.get()} writes, " +
            "${host.diskBytesWritten.get()} bytes; ${host.diskFlushes.get()} flushes")
    }
    host.net?.let { n ->
        log.println("[host] net: ${n.framesFromGuest.get()} frames from the guest, ${n.framesToGuest.get()} to it; ${n.tcpOpened.get()} TCP " +
            "connections, ${n.udpOpened.get()} UDP flows, ${n.dnsQueries.get()} DNS queries; ${n.bytesToHost.get()} bytes out, ${n.bytesFromHost.get()} in")
    }
    log.printf("[host] jit: %d functions compiled, %d not %s; the tier's version of %d, not of %d %s; %d loops continued compiled%n",
        T2.baselines.get(), T2.baselinesFailed.get(), T2.baselineReasons, T2.compiledCount.get(), T2.failedCount.get(), T2.failureReasons,
        Jit.osrEntered.get())
    System.exit(if (ended) host.exitCode else 124)
}
