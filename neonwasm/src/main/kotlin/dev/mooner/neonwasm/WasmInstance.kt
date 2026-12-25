package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.runtime.VmAgent
import dev.mooner.neonjs.runtime.VmConfig

/** What a module imports, by module and name: a [WasmFunction], [WasmTable], [WasmMemory] or [WasmGlobal], or null. */
fun interface WasmImports {
    fun resolve(module: String, name: String): Any?

    companion object {
        @JvmField val NONE = WasmImports { _, _ -> null }
    }
}

/**
 * Where modules are instantiated and their code runs: one thread's execution, within the limits of [config] (the
 * execution core's [VmAgent]: time, instructions counted at loops and calls, memory, interrupts, call depth). Not
 * thread-safe; instances of one context may import one another's exports.
 */
class WasmContext(@JvmField val config: VmConfig = defaultConfig()) {
    @JvmField val agent = VmAgent(config)

    /**
     * Whether functions are compiled ([config]'s execution mode is not the interpreter's): calls then ask the JIT's
     * policy for a function's code (Interpreter.enter), and loops go on in it (WasmRt.osr).
     */
    internal @JvmField val jit: Boolean

    init {
        MODE?.let { config.executionMode = it }
        jit = config.executionMode != Jit.MODE_INTERPRETER
    }

    /** The frames compiled code runs, by call depth: an activation's is its own until it returns (WasmRt.frame). */
    internal @JvmField var frames = arrayOfNulls<WasmFrame>(64)

    // the value stack all of this context's activations share: numbers' bits, and references in the slot beside them
    internal @JvmField var stack = LongArray(1024)
    internal @JvmField var refs = arrayOfNulls<Any>(1024)
    /** The first slot a call from the host may use (above the frames of the code that called the host). */
    internal @JvmField var top = 0
    /** Loop iterations left before the next interrupt check. */
    internal @JvmField var loopBudget = LOOP_BUDGET

    /**
     * Instantiates [module] (§4.5.4): imports resolved and matched ([WasmLinkException]), memories, tables and
     * globals made, active segments copied in order, the start function run. A trap there ([WasmTrap]) fails the
     * instantiation; what it changed in imported memories and tables stays.
     */
    fun instantiate(module: WasmModule, imports: WasmImports = WasmImports.NONE): WasmInstance {
        // (what instantiating allocates is charged within a window of its own, as a call's is)
        if (agent.depth == 0) agent.startLimits()
        val inst = WasmInstance(module, this)
        inst.link(imports)
        inst.initialize()
        return inst
    }

    /**
     * Makes the value stack [size] slots long. Its growth is charged before it is made, and capped at [MAX_STACK]
     * slots: frames of 50,000 locals 3,000 calls deep wanted 150 million, and the failure was the host's
     * OutOfMemoryError. Past either it is a trap.
     */
    internal fun ensure(size: Int) {
        if (size in 0..stack.size) return
        // (negative: past what an int counts)
        if (size < 0) throw WasmTrap("call stack exhausted")
        if (size > MAX_STACK) throw WasmTrap("call stack exhausted")
        var n = stack.size.toLong()
        while (n < size) n *= 2
        n = minOf(n, MAX_STACK.toLong())
        agent.reserveAllocation(n * SLOT_BYTES)
        try {
            stack = stack.copyOf(n.toInt())
            refs = refs.copyOf(n.toInt())
        } catch (_: OutOfMemoryError) {
            throw WasmTrap("call stack exhausted")
        }
    }

    /** A call from the host: [args] raw, written above the stack in use. */
    internal fun invoke(f: ModuleFunction, args: Array<Any?>): Array<Any?> {
        val t = f.type
        val fp = top
        val depth = agent.depth
        if (depth == 0) agent.startLimits()
        ensure(fp + maxOf(t.paramSlots, t.resultSlots) + 1)
        var k = fp
        for (i in args.indices) {
            val p = t.params[i]
            if (ValType.isRef(p)) refs[k] = args[i]
            else if (p == ValType.V128) {
                val v = args[i] as V128
                stack[k] = v.lo
                stack[++k] = v.hi
            } else stack[k] = args[i] as Long
            k++
        }
        try {
            Interpreter.enter(this, f, fp)
        } catch (e: HostIndexException) {
            throw e.thrown
        } catch (_: StackOverflowError) {
            throw WasmTrap("call stack exhausted")
        } catch (_: OutOfMemoryError) {
            throw WasmTrap("out of memory")
        } finally {
            agent.depth = depth
            top = fp
        }
        val res = arrayOfNulls<Any>(t.results.size)
        k = fp
        for (i in res.indices) {
            val r = t.results[i]
            res[i] = if (ValType.isRef(r)) refs[k] else if (r == ValType.V128) V128(stack[k], stack[++k]) else stack[k]
            k++
        }
        return res
    }

    /** A host function called by wasm code: its arguments at [base], its results written there. */
    internal fun callHost(f: WasmFunction, base: Int, sp: Int) {
        val t = f.type
        val args = arrayOfNulls<Any>(t.params.size)
        var k = base
        for (i in args.indices) {
            val p = t.params[i]
            args[i] = if (ValType.isRef(p)) refs[k] else if (p == ValType.V128) V128(stack[k], stack[++k]) else stack[k]
            k++
        }
        val savedTop = top
        top = sp
        val res = try {
            f.invokeRaw(args)
        } catch (e: IndexOutOfBoundsException) {
            // (not an access of wasm's out of its memory's bounds, which compiled code throws as one: WasmRt.outOfBounds)
            throw HostIndexException(e)
        } finally {
            top = savedTop
        }
        ensure(base + t.resultSlots)
        k = base
        for (i in res.indices) {
            val r = t.results[i]
            if (ValType.isRef(r)) refs[k] = res[i]
            else if (r == ValType.V128) {
                val v = res[i] as V128
                stack[k] = v.lo
                stack[++k] = v.hi
            } else stack[k] = res[i] as Long
            k++
        }
    }

    companion object {
        /** Loop iterations between interrupt checks, where a loop may also move to compiled code (one with `-Dneonjs.jit.osrStress`). */
        @JvmField internal val LOOP_BUDGET = if (Jit.OSR_STRESS) 1 else 4096
        /** Most slots of the value stack (16 bytes each: a number's bits and a reference). */
        internal const val MAX_STACK = 1 shl 23
        internal const val SLOT_BYTES = 16L

        /**
         * `-Dneonwasm.executionMode=interpreter|adaptive|compiled`: the execution mode of every context, whatever its
         * configuration says (testing: the same suites in each mode).
         */
        private val MODE: Int? = when (val m = System.getProperty("neonwasm.executionMode")) {
            null, "" -> null
            "interpreter" -> Jit.MODE_INTERPRETER
            "compiled" -> Jit.MODE_COMPILED
            "adaptive" -> Jit.MODE_ADAPTIVE
            else -> throw IllegalArgumentException("neonwasm.executionMode=$m")
        }

        /**
         * The configuration of a context given none: functions are interpreted first and compiled once hot (the
         * execution core's adaptive mode, as NeonJS's engines) with the optimizing tier's passes: the tier is on,
         * and a function's first compiled code is its only one (WasmDialect.speculates).
         * A context given a configuration runs as it says: a [VmConfig] as made is interpreted.
         */
        @JvmStatic
        fun defaultConfig(): VmConfig = VmConfig().apply {
            executionMode = Jit.MODE_ADAPTIVE
            tier2 = true
        }
    }
}

/**
 * A host function's IndexOutOfBoundsException on its way through the wasm code that called the function: thrown on
 * to the host that called that code as [thrown] itself ([WasmContext.invoke]).
 */
internal class HostIndexException(@JvmField val thrown: IndexOutOfBoundsException) : RuntimeException(null, thrown, false, false)

/** An instance of a module (§4.2.5): its functions, tables, memory, globals and segments, and its exports. */
class WasmInstance internal constructor(@JvmField val module: WasmModule, @JvmField val context: WasmContext) {
    internal lateinit var funcs: Array<WasmFunction>
    internal lateinit var tables: Array<WasmTable>
    /** memory 0, if there is one */
    @JvmField internal var memory: WasmMemory? = null
    internal lateinit var globals: Array<WasmGlobal>
    /** element segments' references; empty once dropped */
    internal lateinit var elems: Array<Array<Any?>>
    /** data segments' bytes; empty once dropped */
    internal lateinit var datas: Array<ByteArray>

    /** What the instance's functions run in, in its own context. */
    internal lateinit var env: WasmEnv

    /** The exports, by name: [WasmFunction], [WasmTable], [WasmMemory] or [WasmGlobal]. */
    lateinit var exports: Map<String, Any>
        private set

    fun function(name: String): WasmFunction? = exports[name] as? WasmFunction
    fun memory(name: String): WasmMemory? = exports[name] as? WasmMemory
    fun table(name: String): WasmTable? = exports[name] as? WasmTable
    fun global(name: String): WasmGlobal? = exports[name] as? WasmGlobal

    /** Imports resolved and matched (§4.5.4 steps 1-4), and the instance's own entities made. */
    internal fun link(imports: WasmImports) {
        val m = module
        val fs = ArrayList<WasmFunction>()
        val ts = ArrayList<WasmTable>()
        val ms = ArrayList<WasmMemory>()
        val gs = ArrayList<WasmGlobal>()
        for (imp in m.imports) {
            val v = imports.resolve(imp.module, imp.name) ?: throw WasmLinkException("unknown import ${imp.module}.${imp.name}")
            fun incompatible(): Nothing = throw WasmLinkException("incompatible import type ${imp.module}.${imp.name}")
            when (imp.kind) {
                ExternKind.FUNC -> {
                    if (v !is WasmFunction || v.type != m.types[imp.typeIndex]) incompatible()
                    fs.add(v)
                }
                ExternKind.TABLE -> {
                    val t = imp.type as TableType
                    if (v !is WasmTable || v.elemType != t.elemType || !Limits(v.size.toLong(), v.max).matches(t.limits)) incompatible()
                    ts.add(v)
                }
                ExternKind.MEMORY -> {
                    val t = imp.type as MemType
                    if (v !is WasmMemory || !Limits(v.pages.toLong(), v.max).matches(t.limits)) incompatible()
                    ms.add(v)
                }
                else -> {
                    val t = imp.type as GlobalType
                    if (v !is WasmGlobal || v.type.valType != t.valType || v.type.mutable != t.mutable) incompatible()
                    gs.add(v)
                }
            }
        }
        for (i in m.codes.indices) {
            val index = m.importedFuncs + i
            fs.add(ModuleFunction(m.funcType(index), this, m.codes[i]))
        }
        funcs = fs.toTypedArray()
        if (context.jit) Jit.backend(context.agent).let { b -> if (b is dev.mooner.neonjs.jit.ClassBackend) WasmShapes.install(m, b.definer, b.tierUp) }
        val agent = context.agent
        try {
            for (t in m.tables) ts.add(WasmTable(t, agent))
        } catch (_: OutOfMemoryError) {
            throw WasmException("out of memory: tables")
        }
        tables = ts.toTypedArray()
        for (t in m.memories) ms.add(WasmMemory(t, agent))
        memory = ms.firstOrNull()
        // globals' initializers read imported globals only, which are all there now
        globals = gs.toTypedArray()
        for (g in m.globals) {
            val w = WasmGlobal(g.type)
            evaluate(g.init, w)
            gs.add(w)
            globals = gs.toTypedArray()
        }
        elems = Array(m.elems.size) { i ->
            val e = m.elems[i]
            Array(e.init.size) { j -> WasmGlobal(GlobalType(e.elemType, false)).also { evaluate(e.init[j], it) }.ref }
        }
        datas = Array(m.datas.size) { m.datas[it].bytes }
        env = WasmEnv(context, this)
        for (f in funcs) if (f is ModuleFunction && f.instance === this) f.env = env
        val ex = LinkedHashMap<String, Any>()
        for (e in m.exports) ex[e.name] = when (e.kind) {
            ExternKind.FUNC -> funcs[e.index]
            ExternKind.TABLE -> tables[e.index]
            ExternKind.MEMORY -> ms[e.index]
            else -> globals[e.index]
        }
        exports = ex
    }

    /** Active segments copied in order, declarative ones dropped, then the start function (§4.5.4 steps 12-15). */
    internal fun initialize() {
        val m = module
        for ((i, e) in m.elems.withIndex()) {
            when (e.mode) {
                SegmentMode.ACTIVE -> {
                    val off = constI32(e.offset!!)
                    tableInit(tables[e.table], elems[i], off, 0, elems[i].size)
                    elems[i] = NO_REFS
                }
                SegmentMode.DECLARATIVE -> elems[i] = NO_REFS
            }
        }
        for ((i, d) in m.datas.withIndex()) {
            if (d.mode == SegmentMode.ACTIVE) {
                val off = constI32(d.offset!!)
                memoryInit(datas[i], off, 0, datas[i].size)
                datas[i] = NO_BYTES
            }
        }
        if (m.start >= 0) funcs[m.start].invokeRaw(arrayOfNulls(0))
    }

    private fun constI32(e: ConstExpr): Int {
        val g = WasmGlobal(GlobalType(ValType.I32, false))
        evaluate(e, g)
        return g.bits.toInt()
    }

    /** A constant expression's value, into [into]'s bits or reference. */
    private fun evaluate(e: ConstExpr, into: WasmGlobal) {
        when (e.op) {
            ConstExpr.I32_CONST, ConstExpr.I64_CONST, ConstExpr.F32_CONST, ConstExpr.F64_CONST -> into.bits = e.imm
            ConstExpr.V128_CONST -> {
                into.bits = e.imm
                into.hi = e.hi
            }
            ConstExpr.REF_NULL -> into.ref = null
            ConstExpr.REF_FUNC -> into.ref = funcs[e.imm.toInt()]
            else -> {
                val g = globals[e.imm.toInt()]
                into.bits = g.bits
                into.hi = g.hi
                into.ref = g.ref
            }
        }
    }

    // ------------------------------------------------------------------ the bulk instructions, shared with the interpreter

    /** table.init's copy ([d] and [s] unsigned), or the trap. */
    internal fun tableInit(t: WasmTable, seg: Array<Any?>, d: Int, s: Int, n: Int) {
        val dl = d.toLong() and MASK
        val sl = s.toLong() and MASK
        val nl = n.toLong() and MASK
        if (sl + nl > seg.size || dl + nl > t.size) throw WasmTrap("out of bounds table access")
        System.arraycopy(seg, s, t.elems, d, n)
    }

    internal fun memoryInit(seg: ByteArray, d: Int, s: Int, n: Int) {
        val mem = memory ?: throw WasmTrap("out of bounds memory access")
        val dl = d.toLong() and MASK
        val sl = s.toLong() and MASK
        val nl = n.toLong() and MASK
        if (sl + nl > seg.size || dl + nl > mem.bytes.size) throw WasmTrap("out of bounds memory access")
        System.arraycopy(seg, s, mem.bytes, d, n)
    }

    internal companion object {
        const val MASK = 0xFFFFFFFFL
        @JvmField val NO_REFS = arrayOfNulls<Any>(0)
        @JvmField val NO_BYTES = ByteArray(0)
    }
}
