package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.CodeUnit
import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.CompiledCode
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.JitBailout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The optimizing tier's compiler (docs/OPTIMIZING_TIER.md): a code block's [Graph], then its class, defined by the
 * same [CodeDefiner] as the baseline's. One class per compiled block: its code is the block's own, never shared.
 */
object T2 {
    /**
     * Testing: with `-Dneonjs.jit.t2Stress`, every block whose baseline is installed is compiled by this tier right
     * after, when it can be, and its code installed over the baseline (Jit.install).
     */
    @JvmField val STRESS: Boolean = System.getProperty("neonjs.jit.t2Stress").let { it != null && it != "false" }

    /**
     * Whether the code speculates on the interpreter's value profiles (numbers) and on monomorphic property caches
     * (shapes); `-Dneonjs.jit.t2Speculate=false` turns that off.
     */
    @JvmField val SPECULATE: Boolean = System.getProperty("neonjs.jit.t2Speculate") != "false"

    /** Debugging: `-Dneonjs.jit.t2Print=name` prints the IR of every block compiled whose name contains `name`. */
    private val PRINT: String? = System.getProperty("neonjs.jit.t2Print")
    /** Debugging: `-Dneonjs.jit.t2Trace` tells of every version made, given up, left and entered. */
    @JvmField val TRACE = System.getProperty("neonjs.jit.t2Trace") != null
    fun trace(cb: CodeUnit, what: String) = System.err.println("T2 ${System.nanoTime() / 1000000 % 1000000} ${cb.name}: $what")
    /** Testing: `-Dneonjs.jit.t2Verify` checks every graph (IrVerifier) before its code is generated. */
    private val VERIFY = System.getProperty("neonjs.jit.t2Verify") != null

    /**
     * The most bytes of JVM code the tier's `run` may have (`-Dneonjs.jit.t2MaxCode`). HotSpot does not compile a
     * method of more than 8,000 (`-XX:+DontCompileHugeMethods`, the default), and ART not one of more than 10,000 dex
     * code units, which such a method stays under once translated (dx optimizes large classes, D8 all). Code past
     * that would run in the JVM's bytecode interpreter, far slower than the baseline's compiled code: the block keeps
     * its baseline.
     */
    @JvmField val MAX_CODE: Int = Integer.getInteger("neonjs.jit.t2MaxCode", dev.mooner.neonjs.jit.CodeDefiner.HOTSPOT_MAX)

    /** Whether `-Dneonjs.jit.t2MaxCode` set [MAX_CODE]: then it alone decides, not the definer (CodeDefiner.compilesMethod). */
    private val MAX_CODE_SET = System.getProperty("neonjs.jit.t2MaxCode") != null

    /**
     * Whether a `run` past [MAX_CODE] is split into methods under it (MethodSplitter) instead of the block keeping
     * the code it had: `-Dneonjs.jit.split=false` turns it off.
     */
    @JvmField val SPLIT: Boolean = System.getProperty("neonjs.jit.split") != "false"

    /**
     * Testing: `-Dneonjs.jit.splitStress=N` splits every `run` of more than N bytes into regions of N bytes or so, so
     * that the code of nearly every function crosses regions; a split class the JVM rejects ends the process (code 86).
     */
    @JvmField val SPLIT_STRESS: Int = Integer.getInteger("neonjs.jit.splitStress", 0)

    /**
     * The most bytes of a method with loops that leaves HotSpot room to inline what the loops call
     * (CodeDefiner.clipsInlining, Dialect.callsSmall): a larger one is split into regions of [ROOMY_REGION] bytes or
     * so, though it would be compiled whole. `nbody`, whose code was 7,900 bytes, called a method for each number read
     * or written: 2.1 s, and 0.9 s in regions. `-Dneonjs.jit.t2Roomy=0` turns it off.
     */
    @JvmField val ROOMY: Int = Integer.getInteger("neonjs.jit.t2Roomy", 5500)
    @JvmField val ROOMY_REGION: Int = Integer.getInteger("neonjs.jit.t2RoomyRegion", 4500)

    /** The bytes of code of method [method] of class file [bytes]. */
    fun codeLength(bytes: ByteArray, method: String): Int = IrCodegen.codeLength(bytes, method)

    /**
     * The bytes of [run], such a class's (`splitBaseline`), as one method: Int.MAX_VALUE where they are more than a method
     * holds. Found without its frames.
     */
    fun baselineSize(name: String, version: Int, run: org.objectweb.asm.tree.MethodNode, head: (org.objectweb.asm.ClassWriter) -> Unit): Int =
        IrCodegen.Companion.Emitted(name, version, null, emptyList(), run, head = head).size(0)

    /**
     * The class of a baseline compiler of a language's own (JavaScript's T1), whose method `run` is [run] and which
     * [head] writes the rest of, with `run` in regions of [region] bytes or so (MethodSplitter): where it is too large
     * for [definer]'s platform to compile, or to inline what it calls. A JitBailout where it cannot be split.
     */
    fun splitBaseline(name: String, version: Int, run: org.objectweb.asm.tree.MethodNode, region: Int, definer: CodeDefiner, head: (org.objectweb.asm.ClassWriter) -> Unit): ByteArray {
        val emitted = IrCodegen.Companion.Emitted(name, version, null, emptyList(), run, head = head)
        try {
            val most = minOf(MAX_CODE, definer.splitSize(false))
            return emitted.split(minOf(region, most), most, minOf(MAX_CODE, definer.splitSize(true))).also {
                splits.incrementAndGet()
                splitRegions.addAndGet(emitted.regions.toLong())
                if (SPLIT_STRESS > 0) splitNames.add(name.replace('/', '.'))
            }
        } catch (e: JitBailout) {
            splitsFailed.incrementAndGet()
            splitReasons.computeIfAbsent(reason(e)) { AtomicLong() }.incrementAndGet()
            throw e
        } catch (e: Throwable) {
            throw splitError(name, e)
        }
    }

    /**
     * Whether loops of the tier's code (not of baselines it has code to follow) leave it now and then and enter it again at once (VmDeopt.reenter;
     * `-Dneonjs.jit.reenter=true|false`; on where the platform is ART). ART compiles a method that is called once and runs
     * long while it runs, for the loop it is in, and that code is not what it makes of the method for the next call: every
     * loop counts as one that may be entered anywhere, so nothing is moved out of it and its values are in memory at each
     * turn. Such a loop ran 2 to 4 times as long as in the code of the next call, which the activation never got to
     * (docs/OPTIMIZING_TIER.md, "Loops that run on"). HotSpot's code for a loop that runs is as good as any.
     */
    @JvmField @Volatile var REENTER: Boolean =
        System.getProperty("neonjs.jit.reenter")?.toBoolean() ?: (System.getProperty("java.vm.name") == "Dalvik")

    /**
     * Testing: with `-Dneonjs.jit.reenterStress=N` (3 without a value), loops look at each turn whether to leave the code to
     * enter it again, and one look in N says so.
     */
    @JvmField @Volatile var REENTER_STRESS: Int = System.getProperty("neonjs.jit.reenterStress")?.let { it.toIntOrNull() ?: 3 } ?: 0

    /** Methods split and the regions they were split into; those that could not be, by reason. */
    @JvmField val splits = AtomicLong()
    @JvmField val splitRegions = AtomicLong()
    @JvmField val splitsFailed = AtomicLong()
    @JvmField val splitReasons = ConcurrentHashMap<String, AtomicLong>()
    /** The testing mode's: the classes split, by name. */
    private val splitNames: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * The splitter failed on class [name] other than by declining, or made a class the JVM rejects: its error [e],
     * reported; the testing mode ends the process, so that no run of it passes over one.
     */
    private fun splitError(name: String, e: Throwable): Throwable {
        System.err.println("T2 split: $name: $e")
        if (SPLIT_STRESS > 0) {
            e.printStackTrace()
            System.err.flush()
            Runtime.getRuntime().halt(86)
        }
        return e
    }

    /** [e] again, reported first where class [name] is one the testing mode split ([splitError]). */
    private fun defineFailed(name: String, e: Throwable): Throwable = if (name in splitNames) splitError(name, e) else e

    private val counter = AtomicLong()
    private val debugShown = AtomicLong()
    /** Blocks compiled, and those that could not be, by reason; code that deoptimized too often (T2Code.exit). */
    @JvmField val compiledCount = AtomicLong()
    @JvmField val reverted = AtomicLong()
    /** Calls compiled inlined (IrBuilder). */
    @JvmField val inlinedCalls = AtomicLong()
    @JvmField val failedCount = AtomicLong()
    @JvmField val failureReasons = ConcurrentHashMap<String, AtomicLong>()
    /** Baselines this tier compiled ([compileBaselines]), and those it could not, by reason. */
    @JvmField val baselines = AtomicLong()
    @JvmField val baselinesFailed = AtomicLong()
    /**
     * Baselines made with the tier's passes, the only code of their blocks ([ONCE]), and those made without after
     * all, for an entry at a loop header the passes took.
     */
    @JvmField val baselinesWhole = AtomicLong()
    @JvmField val baselinesNotWhole = AtomicLong()
    /**
     * Baselines whose class another block's code had defined already, those found by their graph's identity (not
     * generated again), and those whose class a graph of the same identity did not have (`-Dneonjs.jit.baselineCheck`).
     */
    @JvmField val baselinesShared = AtomicLong()
    @JvmField val baselinesByGraph = AtomicLong()
    @JvmField val baselineMismatches = AtomicLong()
    /** Time spent building graphs, generating classes (a build included after a retry), naming baselines, defining them. */
    @JvmField val buildNanos = AtomicLong()
    @JvmField val codegenNanos = AtomicLong()
    @JvmField val nameNanos = AtomicLong()
    @JvmField val defineNanos = AtomicLong()
    @JvmField val baselineReasons = ConcurrentHashMap<String, AtomicLong>()

    /**
     * Testing: with `-Dneonjs.jit.irBaseline`, the baseline of a JavaScript block is this tier's ([compileBaselines]),
     * the baseline compiler's (T1) only where this tier cannot compile the block: what a language without a compiler of
     * its own runs (docs/IR_NEUTRALITY.md §5).
     */
    /**
     * Whether generators' and async functions' code is compiled (`-Dneonjs.jit.suspendable=false`: interpreted, as
     * before): by this tier only (its baselines, then its speculating code), which suspends where the interpreter would
     * and resumes where a suspended activation does (docs/IR_NEUTRALITY.md, step 7).
     */
    @JvmField val SUSPENDABLE: Boolean = System.getProperty("neonjs.jit.suspendable") != "false"

    /** Whether [cb] is a generator's or an async function's that this tier compiles ([SUSPENDABLE]). */
    fun suspendable(cb: CodeUnit): Boolean =
        SUSPENDABLE && cb.flags and (CodeUnit.GENERATOR or CodeUnit.ASYNC) != 0 && cb.flags and CodeUnit.NO_JIT == 0

    @JvmField val IR_BASELINE: Boolean = System.getProperty("neonjs.jit.irBaseline").let { it != null && it != "false" }

    init {
        // Debugging: `-Dneonjs.jit.t2Stats` prints the counters when the process exits
        if (System.getProperty("neonjs.jit.t2Stats") != null) Runtime.getRuntime().addShutdownHook(Thread {
            System.err.println("T2 compiled=$compiledCount not compiled=$failedCount reverted=$reverted calls inlined=$inlinedCalls" +
                " tier-ups=${dev.mooner.neonjs.jit.VmDeopt.tierUps} entered again=${dev.mooner.neonjs.jit.VmDeopt.reentries} for calls=$forCalls for loops=$forLoops reasons=$failureReasons")
            System.err.println("T2 baselines=$baselines the only code=$baselinesWhole (not, for an entry: $baselinesNotWhole)" +
                " shared=$baselinesShared by graph=$baselinesByGraph mismatches=$baselineMismatches" +
                " not compiled=$baselinesFailed $baselineReasons ms: build=${buildNanos.get() / 1000000}" +
                " codegen=${codegenNanos.get() / 1000000} name=${nameNanos.get() / 1000000} define=${defineNanos.get() / 1000000}")
            System.err.println("T2 split=$splits regions=$splitRegions not split=$splitsFailed $splitReasons")
        })
    }

    /** [cb]'s code, compiled by this tier and defined by [definer], or null (counted, with the reason) when it cannot be. */
    fun compile(cb: CodeUnit, definer: CodeDefiner): CompiledCode? {
        try {
            if (cb.t2Off) throw JitBailout("deoptimized too often")
            val (g, c) = generate(cb, definer, baseline = false)
            val code = try {
                instantiate(definer.defineOnce(c.name, c.bytes, loaderOf(cb)), g, cb, definer)
            } catch (e: Throwable) {
                throw defineFailed(c.name, e)
            }
            compiledCount.incrementAndGet()
            if (TRACE) trace(cb, "made ${code.javaClass.simpleName.substringBefore('/')}, entries ${code.osrPcs.asList()}, without ${code.unseen.asList()}${if (code.closed) ", closed" else ""}")
            return code
        } catch (e: Throwable) {
            failedCount.incrementAndGet()
            failureReasons.computeIfAbsent(reason(e)) { AtomicLong() }.incrementAndGet()
            return null
        }
    }

    /**
     * Baselines (docs/IR_NEUTRALITY.md §5): the code of each of [blocks] made by this tier without speculations or exits
     * (but the stress mode's), the code a block runs before the tier's speculating code and goes back to when that
     * deoptimizes. Defined by [definer] in one batch, as the baseline compiler's are. Element i is `blocks[i]`'s code,
     * the baseline installed already, or null (counted, with the reason) where the tier cannot compile it. Never throws.
     */
    fun compileBaselines(blocks: List<CodeUnit>, definer: CodeDefiner, tierUp: Boolean = false): List<CompiledCode?> {
        val out = arrayOfNulls<CompiledCode>(blocks.size)
        val made = ArrayList<Int>()
        val graphs = ArrayList<Graph>()
        val ids = ArrayList<String>()
        val classes = ArrayList<dev.mooner.neonjs.jit.GeneratedClass>()
        val whole = BooleanArray(blocks.size)
        val byGraph = baselineGraphs(definer)
        for ((i, cb) in blocks.withIndex()) {
            (cb.baseline as CompiledCode?)?.let { out[i] = it; continue }
            try {
                // With the tier on, the block of a language whose code does not speculate gets the tier's passes
                // here, and this is its only code: a second, made right after, is a class more for the JVM to load,
                // run slowly at first and compile, for what the passes change.
                var once = tierUp && ONCE && !STRESS && !Dialects.of(cb).speculates
                var g = timedBuild(cb, unswitch = true, baseline = !once)
                g.tierUp = tierUp && !once
                // a graph of the same identity as one compiled before: its class (GraphIdentity), not generated again
                var id = GraphIdentity.of(g, definer.classFileVersion)
                val known = byGraph[id]
                val cls = known?.cls?.get()
                if (cls != null && !BASELINE_CHECK) {
                    g.osrPcs = known.osrPcs
                    out[i] = instantiate(cls, g, cb, definer).also { it.whole = once }
                    baselines.incrementAndGet()
                    baselinesShared.incrementAndGet()
                    baselinesByGraph.incrementAndGet()
                    if (once) baselinesWhole.incrementAndGet()
                    continue
                }
                var c = generateClass(g, cb, definer, BASELINE_NAME, baseline = true) { g }
                if (once && g.osrDeclined > 0) {
                    // a loop that would have no entry: an activation interpreted in it would stay so, with no other
                    // code to come. The block as before: its baseline, and the tier's code over it.
                    once = false
                    baselinesNotWhole.incrementAndGet()
                    g = timedBuild(cb, unswitch = true, baseline = true)
                    g.tierUp = tierUp
                    id = GraphIdentity.of(g, definer.classFileVersion)
                    val plain = g
                    c = generateClass(g, cb, definer, BASELINE_NAME, baseline = true) { plain }
                }
                whole[i] = once
                // (a hidden class's name ends with /its address)
                if (cls != null && cls.name.substringBefore('/') != c.name) {
                    baselineMismatches.incrementAndGet()
                    System.err.println("T2 baseline identity $id: ${cls.name} before, ${c.name} now (${cb.name})")
                }
                made.add(i)
                graphs.add(g)
                ids.add(id)
                classes.add(c)
            } catch (e: Throwable) {
                baselineFailed(e)
            }
        }
        if (classes.isEmpty()) return out.asList()
        val loader = loaderOf(blocks[0])
        val known = baselineClasses(definer)
        // the classes not defined yet, each once
        val fresh = LinkedHashMap<String, dev.mooner.neonjs.jit.GeneratedClass>()
        for (c in classes) if (known[c.name]?.get() == null) fresh.putIfAbsent(c.name, c)
        val news = fresh.values.toList()
        // one batch; class by class where the definer rejects it, so that one bad class fails alone
        val defined: List<Class<*>?> = if (news.isEmpty()) emptyList() else try {
            val t = System.nanoTime()
            definer.defineAll(news, loader).also { defineNanos.addAndGet(System.nanoTime() - t) }
        } catch (e: Throwable) {
            news.map { c -> try { definer.define(c.name, c.bytes, loader) } catch (e2: Throwable) { defineFailed(c.name, e2); null } }
        }
        for ((k, cls) in defined.withIndex()) if (cls != null) known[news[k].name] = java.lang.ref.WeakReference(cls)
        // (a class's first block in the batch that defined it is not a share)
        val first = HashSet<String>()
        for ((k, c) in classes.withIndex()) {
            val cls = known[c.name]?.get()
            val i = made[k]
            if (cls == null) {
                baselineFailed(JitBailout("class not defined"))
                continue
            }
            if (c.name !in fresh || !first.add(c.name)) baselinesShared.incrementAndGet()
            byGraph[ids[k]] = BaselineClass(java.lang.ref.WeakReference(cls), graphs[k].osrPcs)
            try {
                out[i] = instantiate(cls, graphs[k], blocks[i], definer).also { it.whole = whole[i] }
                baselines.incrementAndGet()
                if (whole[i]) baselinesWhole.incrementAndGet()
            } catch (e: Throwable) {
                baselineFailed(defineFailed(c.name, e))
            }
        }
        return out.asList()
    }

    /**
     * Whether a block of a language whose code does not speculate is compiled once, with the tier's passes, where the
     * tier is on ([Dialect.speculates]). `-Dneonjs.jit.t2Once=false`: its baseline without them first and the tier's
     * code over it, as for the others (and as in the stress mode, which is there to run both). A test of the move
     * between the two sets it.
     */
    @JvmField @Volatile var ONCE: Boolean = System.getProperty("neonjs.jit.t2Once") != "false"

    /** A baseline's class and its code's entries at loop headers, by the identity of its graph. */
    private class BaselineClass(@JvmField val cls: java.lang.ref.WeakReference<Class<*>>, @JvmField val osrPcs: IntArray)

    private val baselineGraphs = java.util.WeakHashMap<CodeDefiner, ConcurrentHashMap<String, BaselineClass>>()

    private fun baselineGraphs(definer: CodeDefiner) = synchronized(baselineGraphs) { baselineGraphs.getOrPut(definer) { ConcurrentHashMap() } }

    /**
     * Testing: `-Dneonjs.jit.baselineCheck` generates a baseline's class even where a graph of the same identity has one
     * (GraphIdentity), and reports where the two differ ([baselineMismatches]): an identity that missed something.
     */
    private val BASELINE_CHECK = System.getProperty("neonjs.jit.baselineCheck") != null

    private fun baselineFailed(e: Throwable) {
        baselinesFailed.incrementAndGet()
        baselineReasons.computeIfAbsent(reason(e)) { AtomicLong() }.incrementAndGet()
    }

    /** [cb]'s graph and class, within the JVM's size limits; a JitBailout (or another exception) where it has none. */
    private fun generate(cb: CodeUnit, definer: CodeDefiner, baseline: Boolean): Pair<Graph, dev.mooner.neonjs.jit.GeneratedClass> {
        val name = if (baseline) BASELINE_NAME else "dev/mooner/neonjs/jit/T2$" + sanitize(cb.name) + "$" + counter.incrementAndGet()
        var g = timedBuild(cb, unswitch = true, baseline = baseline)
        val c = generateClass(g, cb, definer, name, baseline) { build(cb, unswitch = false, baseline = baseline).also { g = it } }
        return g to c
    }

    /**
     * The class loader the code of [cb] is defined in: its dialect's, which sees the language's runtime (JavaScript's
     * is the engine's own).
     */
    private fun loaderOf(cb: CodeUnit): ClassLoader = Dialects.of(cb).javaClass.classLoader

    /** Debugging: `-Dneonjs.jit.dump=DIR` writes every generated class there. */
    private val DUMP_DIR: String? = System.getProperty("neonjs.jit.dump")

    /** A Java identifier made of [s]'s letters, digits and underscores (a class name's part). */
    private fun sanitize(s: String): String {
        val sb = StringBuilder()
        for (c in s) if (c.isLetterOrDigit() || c == '_') sb.append(c)
        return if (sb.isEmpty()) "anon" else sb.take(40).toString()
    }

    private fun timedBuild(cb: CodeUnit, unswitch: Boolean, baseline: Boolean): Graph {
        val t0 = System.nanoTime()
        return build(cb, unswitch, baseline).also { buildNanos.addAndGet(System.nanoTime() - t0) }
    }

    /**
     * The class of graph [g0] (of [cb]), named [name] (a baseline's after a hash of its code), within the JVM's size
     * limits: where loops copied (Unswitch) made it too large, again from the graph [again] builds without copies.
     */
    private fun generateClass(g0: Graph, cb: CodeUnit, definer: CodeDefiner, name: String, baseline: Boolean, again: () -> Graph): dev.mooner.neonjs.jit.GeneratedClass {
        var g = g0
        val t1 = System.nanoTime()
        var wasSplit = false
        val bytes = try {
            // (code split has no direct entry: MethodSplitter takes a `run`)
            var direct = SPLIT_STRESS == 0
            lateinit var emitted: IrCodegen.Companion.Emitted
            /** The bytes of `run` (where they are more than [MAX_CODE]: how many; Int.MAX_VALUE past what a method holds). */
            fun generate(): Int {
                g.baselineCode = baseline
                g.method = if (direct) g.dialect.entryMethod(g) else null
                if (!baseline && direct) {
                    g.direct = g.dialect.directParams(g)
                    // (a handler around the whole code keeps ART from optimizing its loops)
                    g.body = g.blocks.any { it.loopHeader }
                } else {
                    g.direct = -1
                    g.body = false
                    g.numbers = 0
                    g.numResult = false
                }
                emitted = IrCodegen.emit(g, name, definer.classFileVersion)
                return emitted.size(MAX_CODE)
            }
            var size = generate()
            // a direct entry's code made it too large: without one
            if ((g.direct >= 0 || g.method != null) && size > MAX_CODE) {
                direct = false
                size = generate()
            }
            // loops copied made the method too large: again without copies
            if (g.unswitched && size > MAX_CODE) {
                g = again()
                size = generate()
            }
            var bytes: ByteArray? = null
            // past the size every platform compiles, the platform decides (ART by the dex code a definer makes)
            fun whole(): Boolean = size != Int.MAX_VALUE && !MAX_CODE_SET && definer.compilesLargeMethods() &&
                definer.compilesMethod(name, emitted.bytes().also { bytes = it }, g.codeMethod, size)
            // (or only where the method cannot be split, for a dialect whose methods are as fast split)
            val later = SPLIT && !g.dialect.wholeIfCompiled
            var past = size > MAX_CODE && (later || !whole())
            val roomy = ROOMY in 1 until MAX_CODE && !baseline && g.dialect.callsSmall && definer.clipsInlining()
            var crowded = SPLIT && SPLIT_STRESS == 0 && !past && roomy && size > ROOMY && g.blocks.any { it.loopHeader }
            if (crowded && direct && (g.direct >= 0 || g.method != null)) {
                direct = false
                size = generate()
            }
            if (SPLIT_STRESS > 0 && emitted.estimate() > SPLIT_STRESS || past && SPLIT || crowded) {
                // the method in regions the JVM compiles (MethodSplitter): the testing mode's of every method, small ones
                try {
                    val most = if (MAX_CODE_SET) MAX_CODE else minOf(MAX_CODE, definer.splitSize(false))
                    val wide = if (MAX_CODE_SET) MAX_CODE else minOf(MAX_CODE, definer.splitSize(true))
                    bytes = emitted.split(if (SPLIT_STRESS > 0) SPLIT_STRESS else if (roomy) minOf(ROOMY_REGION, most) else most, most, wide)
                    splits.incrementAndGet()
                    splitRegions.addAndGet(emitted.regions.toLong())
                    wasSplit = true
                } catch (e: JitBailout) {
                    splitsFailed.incrementAndGet()
                    splitReasons.computeIfAbsent(reason(e)) { AtomicLong() }.incrementAndGet()
                    if (later && past) past = !whole()
                    if (crowded) {
                        // (whole after all, as it was)
                        direct = true
                        size = generate()
                        bytes = null
                    }
                    // (the testing mode's, of a method the JVM compiles: the method as it was)
                    if (past) throw e
                } catch (e: Throwable) {
                    throw splitError(name, e)
                }
            } else if (past) {
                emitted.tooLarge?.let { throw it }
                throw JitBailout("code of $size bytes: past what the JVM compiles")
            }
            bytes ?: emitted.bytes()
        } catch (e: JitBailout) {
            if (System.getProperty("neonjs.jit.t2Debug") != null && e.message!!.contains("no local") && debugShown.incrementAndGet() <= 2) {
                System.err.println("T2DEBUG ${cb.name}: ${e.message}\n${IrPrinter.print(g)}")
            }
            throw e
        }
        val t2 = System.nanoTime()
        codegenNanos.addAndGet(t2 - t1)
        val (final, out) = if (baseline) named(bytes) else name to bytes
        nameNanos.addAndGet(System.nanoTime() - t2)
        if (wasSplit && SPLIT_STRESS > 0) splitNames.add(final.replace('/', '.'))
        DUMP_DIR?.let { dir -> runCatching { java.io.File(dir, final.substringAfterLast('/') + ".class").writeBytes(out) } }
        return dev.mooner.neonjs.jit.GeneratedClass(final.replace('/', '.'), out)
    }

    /**
     * A baseline's class holds nothing of its block's (the block's objects are its instance's data, its constants are
     * read from the frame): blocks whose code is the same share one class. Generated as [BASELINE_NAME], the class is
     * named after a hash of its bytes, written over the placeholder's 16 digits in them (the name's every occurrence:
     * the same length, so the class file stays valid).
     */
    private fun named(bytes: ByteArray): Pair<String, ByteArray> {
        val hash = java.security.MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)
        val final = BASELINE_NAME.replace(BASELINE_HASH, hash)
        val from = BASELINE_NAME.toByteArray()
        val to = final.toByteArray()
        val out = bytes.copyOf()
        var k = 0
        while (k <= out.size - from.size) {
            var same = true
            for (j in from.indices) if (out[k + j] != from[j]) { same = false; break }
            if (same) {
                System.arraycopy(to, 0, out, k, to.size)
                k += from.size
            } else k++
        }
        return final to out
    }

    private const val BASELINE_HASH = "0000000000000000"
    private const val BASELINE_NAME = "dev/mooner/neonjs/jit/T2\$base\$" + BASELINE_HASH

    /** Baseline classes by name (a hash of their code), per definer, weakly: a class goes when no block's code uses it. */
    private val baselineClasses = java.util.WeakHashMap<CodeDefiner, ConcurrentHashMap<String, java.lang.ref.WeakReference<Class<*>>>>()

    private fun baselineClasses(definer: CodeDefiner) = synchronized(baselineClasses) { baselineClasses.getOrPut(definer) { ConcurrentHashMap() } }

    private fun instantiate(cls: Class<*>, g: Graph, cb: CodeUnit, definer: CodeDefiner): T2Code {
        val code = cls.getDeclaredConstructor(Array<Any?>::class.java, CodeUnit::class.java).newInstance(g.data.toTypedArray(), cb) as T2Code
        code.osrPcs = g.osrPcs
        code.unseen = g.unseen
        code.closed = g.closed
        code.params = g.direct
        code.numbers = g.numbers
        code.numResult = g.numResult
        code.direct = g.direct >= 0
        code.resumer = g.dialect.resumer
        code.definer = definer
        return code
    }

    private fun reason(e: Throwable): String = when (e) {
        is JitBailout -> (e.message ?: "bailout").replace(Regex("\\d+"), "N")
        is org.objectweb.asm.MethodTooLargeException -> "method too large"
        else -> {
            if (System.getProperty("neonjs.jit.debug") != null) e.printStackTrace()
            "${e.javaClass.simpleName}: ${e.message}"
        }
    }.take(120)

    private fun build(cb: CodeUnit, unswitch: Boolean, baseline: Boolean): Graph {
        val g = Dialects.of(cb).build(cb, stressExits = Jit.DEOPT_STRESS > 0, unswitch = unswitch, baseline = baseline)
        // (of a language that speculates on nothing, the code there is)
        g.reenters = (!baseline || !Dialects.of(cb).speculates) && (REENTER || REENTER_STRESS > 0)
        if (PRINT != null && cb.name.contains(PRINT)) System.err.println("T2 ${cb.name}:\n${IrPrinter.print(g)}")
        if (VERIFY) IrVerifier.verify(g)
        return g
    }

    /** Blocks compiled by [submit]'s thread, one at a time, in order; past 4096 waiting, more are dropped. */
    private val queue = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(4096),
        { r -> Thread(null, r, "neonjs-t2", 16L * 1024 * 1024).also { it.isDaemon = true } },
        { w, _ -> (w as Waiting).take() },
    ).also { it.allowCoreThreadTimeOut(true) }

    /** What is to be done for a block, which keeps it ([CodeUnit.t2Work]) until then; [next]: what else is. */
    private class Work(@JvmField val cb: CodeUnit, @JvmField val run: () -> Unit) {
        @JvmField var next: Work? = null
    }

    /** [Work] in the queue, which does not keep it, nor the block and its context (JitQueue's tasks wait the same way). */
    private class Waiting(w: Work) : java.lang.ref.WeakReference<Work>(w), Runnable {
        /** The work, no longer its block's; null where the block is gone. */
        fun take(): Work? {
            val w = get() ?: return null
            synchronized(w.cb) {
                val first = w.cb.t2Work as Work?
                if (first === w) w.cb.t2Work = w.next
                else {
                    var b = first
                    while (b != null && b.next !== w) b = b.next
                    b?.next = w.next
                }
            }
            return w
        }

        override fun run() {
            take()?.run?.invoke()
        }
    }

    private fun later(cb: CodeUnit, run: () -> Unit) {
        val w = Work(cb, run)
        synchronized(cb) {
            w.next = cb.t2Work as Work?
            cb.t2Work = w
        }
        queue.execute(Waiting(w))
    }

    /**
     * Compiles [cb] on the tier's background thread (on the calling thread without [background]) and installs the code
     * over its baseline, which runs meanwhile. [atLoops]: the version its predecessor had for that ([T2Code.atLoops]).
     */
    fun submit(cb: CodeUnit, definer: CodeDefiner, background: Boolean = true, atLoops: T2Code? = null) {
        if (cb.t2Off || !Jit.canCompile(cb)) return
        if (background) later(cb) { compileOver(cb, definer, atLoops) } else compileOver(cb, definer, atLoops)
    }

    /**
     * Compiles the block of [code] ([T2Code.startedAgain]) once more, not to be entered at loops, and installs that over
     * [code], which it names for them.
     */
    fun submitForCalls(code: T2Code, definer: CodeDefiner, background: Boolean) {
        val cb = code.block
        if (cb.t2Off) return
        fun run() {
            if (cb.compiled !== code) return
            cb.enteredAtLoops = false
            val c = compile(cb, definer) as T2Code? ?: return
            c.atLoops = code
            if (Jit.replace(cb, code, c)) forCalls.incrementAndGet()
        }
        if (background) later(cb, ::run) else run()
    }

    /** Compiles the block of [code] once more, a loop [code] left out having run now ([T2Code.seen]), and installs that over it. */
    fun submitSeen(code: T2Code, definer: CodeDefiner, background: Boolean) {
        val cb = code.block
        fun run() {
            if (cb.compiled !== code) return
            val c = compile(cb, definer) as T2Code?
            if (c == null) return code.giveWay()
            code.atLoops?.let { if (!it.reverted) c.atLoops = it }
            if (Jit.replace(cb, code, c)) forLoops.incrementAndGet()
        }
        if (background) later(cb, ::run) else run()
    }

    /** Versions made because a loop was reached that the one before had left out ([submitSeen]). */
    @JvmField val forLoops = AtomicLong()

    /** Versions made for calls after one made for loops ([submitForCalls]). */
    @JvmField val forCalls = AtomicLong()

    /** Compiles [cb] with [definer] and installs the code over its baseline (the stress mode). */
    fun compileOver(cb: CodeUnit, definer: CodeDefiner, atLoops: T2Code? = null) {
        val code = compile(cb, definer) ?: return
        if (atLoops != null && !atLoops.reverted) (code as T2Code).atLoops = atLoops
        Jit.install(cb, code)
    }
}
