package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.CompiledCode
import dev.mooner.neonjs.jit.SplitProfile
import dev.mooner.neonjs.jit.opt.T2Code
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.WeakHashMap

/**
 * One class for the functions of different modules that are the same code but for constants (docs/NEONWASM.md §2,
 * "Sharing"). A program that makes modules as it runs, as an emulator does for its guest's code, makes the same
 * function again and again with other addresses in it: each would be a class of its own, built, generated, and run by the
 * JVM's interpreter and its first compiler before its code is any good.
 *
 * A function's *shape* is all its code depends on but the values of its constants and of its accesses' offsets
 * ([Shape]). The first function of a shape is compiled as any other. The second, of another module, tells which of the
 * constants differ: its class has a field for each value that does ([WasmUnit.values], WasmIr.VARYING), given to its
 * instance. The next whose constants differ in no more than those get an instance of that class, when their module is
 * instantiated ([install]) or when they are compiled. One that differs in more is compiled with those as well.
 *
 * Functions of one module are never made to share: there a constant that differs is what tells two functions apart, and
 * is worth more as a constant. A code's instance holds the values it runs with, so nothing of one module is in the code
 * of another's.
 */
internal object WasmShapes {
    /** `-Dneonwasm.jit.shapes=false`: every function is compiled for itself. */
    private val ENABLED = System.getProperty("neonwasm.jit.shapes") != "false"

    /** Most fields of a class; most times a shape is compiled for constants not seen to differ. */
    private const val MAX_FIELDS = 2000
    private const val MAX_TRIES = 6
    /** What is kept of each definer's functions, the least lately used going first: constants, and ints of the code of classes. */
    private const val MAX_CONSTANTS = 1L shl 19
    private const val MAX_CODE = 1L shl 21

    /** Functions given a class made before, and classes made with fields. */
    @JvmField val shared = java.util.concurrent.atomic.AtomicLong()
    @JvmField val varying = java.util.concurrent.atomic.AtomicLong()

    /** What [key] says, a hash of all but [constants], in the order of the code. */
    class Shape(@JvmField val key: ByteBuffer, @JvmField val constants: LongArray)

    /** A class for functions whose constants are [base] but where [slots] names a field (-1: none), [first] the first constant of each. */
    private class Made(
        code: T2Code, @JvmField val base: LongArray, @JvmField val slots: IntArray?, @JvmField val first: IntArray, @JvmField val size: Int,
    ) {
        private val weak = WeakReference<Class<*>>(code.javaClass)
        /** (held where functions of several modules use it: between two of them there may be none) */
        private val held: Class<*>? = if (slots != null) code.javaClass else null
        private val traits = T2Code.Traits(code)
        val holds: Int get() = if (held != null) size else 0

        fun fits(c: LongArray): Boolean {
            if (slots == null) return c.contentEquals(base)
            for (k in c.indices) if (c[k] != (if (slots[k] < 0) base[k] else c[first[slots[k]]])) return false
            return true
        }

        fun code(unit: WasmUnit, c: LongArray): T2Code? {
            val cls = held ?: weak.get() ?: return null
            val data: Array<Any?> = if (slots == null) emptyArray() else arrayOf(LongArray(first.size) { c[first[it]] })
            val code = cls.getDeclaredConstructor(Array<Any?>::class.java, dev.mooner.neonjs.compiler.CodeUnit::class.java).newInstance(data, unit) as T2Code
            return if (traits.give(code)) code else null
        }
    }

    /** A shape seen: the module of its last function compiled, and which constants were the same in all so far. */
    private class Known(module: WasmModule, @JvmField val base: LongArray) {
        @JvmField val signature = module.signature
        @JvmField var module = WeakReference(module)
        /** Constants of one group had one value in each function; [differs]: not the same one in all. */
        @JvmField var group: IntArray? = null
        @JvmField val differs = java.util.BitSet()
        @JvmField var tries = 0
        @JvmField var made: Made? = null
    }

    private class Registry {
        @JvmField val shapes = LinkedHashMap<ByteBuffer, Known>(16, 0.75f, true)
        /** The signatures of the modules of [shapes]' functions. */
        @JvmField val modules = HashSet<ByteBuffer>()
        @JvmField var constants = 0L
        @JvmField var code = 0L

        /** Where there is more than may be kept, leaves three quarters of it (so that this is not done at every function). */
        fun trim() {
            if (constants <= MAX_CONSTANTS && code <= MAX_CODE) return
            val it = shapes.values.iterator()
            while ((constants > MAX_CONSTANTS / 4 * 3 || code > MAX_CODE / 4 * 3) && it.hasNext()) {
                val k = it.next()
                it.remove()
                constants -= k.base.size + 16
                code -= k.made?.holds ?: 0
            }
            modules.clear()
            for (k in shapes.values) modules.add(k.signature)
        }
    }

    private val registries = WeakHashMap<CodeDefiner, Registry>()

    private fun registry(definer: CodeDefiner) = synchronized(registries) { registries.getOrPut(definer) { Registry() } }

    // ------------------------------------------------------------------ what a function is

    /** Of [m], all that its functions' code depends on besides the functions: types, and how many of what there are. */
    fun signature(m: WasmModule): ByteBuffer {
        val out = java.io.ByteArrayOutputStream()
        val d = java.io.DataOutputStream(out)
        fun types(t: IntArray) {
            d.writeInt(t.size)
            for (x in t) d.writeInt(x)
        }
        d.writeInt(m.types.size)
        for (t in m.types) {
            types(t.params)
            types(t.results)
        }
        d.writeInt(m.importedFuncs)
        types(m.funcTypes)
        types(IntArray(m.allTables.size) { m.allTables[it].elemType })
        types(IntArray(m.allGlobals.size) { m.allGlobals[it].valType * 2 + (if (m.allGlobals[it].mutable) 1 else 0) })
        d.writeInt(m.allMemories.size)
        return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(out.toByteArray()))
    }

    private fun shape(u: WasmUnit, tierUp: Boolean): Shape {
        val c = u.wasm
        val code = c.code
        val buf = ByteBuffer.allocate(4 * (code.size + c.nLocals + 16))
        buf.put(u.module.signature.duplicate())
        buf.putInt(c.index).putInt(c.nLocals).putInt(c.frameSize).putInt(SplitProfile.state).putInt(if (!tierUp) 0 else if (dev.mooner.neonjs.jit.opt.T2.ONCE) 1 else 2)
        for (r in 0 until c.nLocals) buf.putInt(u.localType(r))
        var constants = LongArray(32)
        var n = 0
        var pc = 0
        while (pc < code.size) {
            val op = code[pc]
            val next = pc + Op.length(code, pc)
            buf.putInt(op)
            val k = constantAt(code, pc)
            if (k) {
                if (n == constants.size) constants = constants.copyOf(2 * n)
                constants[n++] = valueAt(code, pc)
            } else for (i in pc + 1 until next) buf.putInt(code[i])
            pc = next
        }
        val md = MessageDigest.getInstance("SHA-256")
        md.update(buf.array(), 0, buf.position())
        return Shape(ByteBuffer.wrap(md.digest()), constants.copyOf(n))
    }

    /** Whether the instruction at [pc] has a constant that is not its function's shape: a number's, or an access's offset. */
    private fun constantAt(code: IntArray, pc: Int): Boolean = code[pc].let { it in Op.I32_CONST..Op.F64_CONST || it in Op.I32_LOAD..Op.I64_STORE32 }

    private fun valueAt(code: IntArray, pc: Int): Long = when (code[pc]) {
        Op.I64_CONST, Op.F64_CONST -> (code[pc + 1].toLong() and 0xFFFFFFFFL) or (code[pc + 2].toLong() shl 32)
        else -> code[pc + 1].toLong()
    }

    // ------------------------------------------------------------------ sharing

    /** The code of [u] by a class made before; null where none fits. [tierUp] as the JIT compiles with. */
    fun known(u: WasmUnit, definer: CodeDefiner, tierUp: Boolean): CompiledCode? {
        if (!ENABLED) return null
        val s = shape(u, tierUp)
        u.shape = s
        return known(u, s, definer)?.also { u.shape = null }
    }

    private fun known(u: WasmUnit, s: Shape, definer: CodeDefiner): CompiledCode? {
        val r = registry(definer)
        val made = synchronized(r) { r.shapes[s.key]?.made } ?: return null
        return if (made.fits(s.constants)) made.code(u, s.constants)?.also { shared.incrementAndGet() } else null
    }

    /** Before [u] is compiled: which of its constants its class has fields for ([WasmUnit.values]). */
    fun prepare(u: WasmUnit, definer: CodeDefiner) {
        val s = u.shape ?: return
        val r = registry(definer)
        synchronized(r) {
            val k = r.shapes[s.key] ?: return
            if (k.module.get() === u.module || k.tries >= MAX_TRIES) return
            // the groups split by the values here
            val at = HashMap<Pair<Int, Long>, Int>()
            val had = k.group ?: IntArray(k.base.size).also { g ->
                val by = HashMap<Long, Int>()
                for (i in g.indices) g[i] = by.getOrPut(k.base[i]) { by.size }
            }
            k.group = IntArray(had.size) { i ->
                if (s.constants[i] != k.base[i]) k.differs.set(i)
                at.getOrPut(had[i] to s.constants[i]) { at.size }
            }
            k.module = WeakReference(u.module)
            // (the same constants again: the class is gone, and is made as it was)
            if (k.differs.isEmpty) return
            k.tries++
            val slotOf = HashMap<Int, Int>()
            val first = IntList()
            val slots = IntArray(had.size) { i ->
                if (!k.differs.get(i)) -1 else slotOf.getOrPut(k.group!![i]) { first.add(i); first.size - 1 }
            }
            if (first.size > MAX_FIELDS) return
            val f = first.toArray()
            u.slots = slots
            u.first = f
            u.values = LongArray(f.size) { s.constants[f[it]] }
            // by position in the code, for the builder
            val code = u.wasm.code
            val slotAt = IntArray(code.size)
            var pc = 0
            var n = 0
            while (pc < code.size) {
                if (constantAt(code, pc)) slotAt[pc] = slots[n++] + 1
                pc += Op.length(code, pc)
            }
            u.slotAt = slotAt
        }
    }

    /** [code], or null, is what compiling [u] made. */
    fun made(u: WasmUnit, code: CompiledCode?, definer: CodeDefiner, tierUp: Boolean) {
        val s = u.shape ?: return
        val slots = u.slots
        val first = u.first
        u.shape = null
        u.slots = null
        u.first = null
        u.slotAt = null
        u.values = null
        if (code !is T2Code || tierUp && !code.whole || code.data.size != (if (slots == null) 0 else 1)) return
        val r = registry(definer)
        synchronized(r) {
            val k = r.shapes.getOrPut(s.key) {
                r.constants += s.constants.size + 16
                r.modules.add(u.module.signature)
                Known(u.module, s.constants)
            }
            if (k.made != null && slots == null) return
            r.code -= k.made?.holds ?: 0
            k.made = Made(code, s.constants, slots, first ?: IntArray(0), u.wasm.code.size)
            r.code += k.made!!.holds
            if (slots != null) varying.incrementAndGet()
            r.trim()
        }
    }

    /** At the start of the first instance of [m]: its functions that have a class made before get their code. */
    fun install(m: WasmModule, definer: CodeDefiner, tierUp: Boolean) {
        if (!ENABLED || m.shared) return
        m.shared = true
        val r = registry(definer)
        if (synchronized(r) { m.signature !in r.modules }) return
        for (c in m.codes) {
            val u = c.unit
            if (u.baseline != null || !dev.mooner.neonjs.jit.Jit.canCompile(u)) continue
            val code = known(u, shape(u, tierUp), definer)
            if (code != null) synchronized(u) {
                if (u.baseline == null) {
                    u.baseline = code
                    u.compiled = code
                }
            }
        }
    }
}
