package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.jit.*
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.tree.IincInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.util.BitSet


/**
 * Generates `CompiledCode.run` for a [Graph], whatever its language: every value used gets a JVM local of its kind's
 * representation ([KindSystem.rep]), blocks become labels, and a phi's inputs are copied into its local at the end of
 * each predecessor (all loaded, then all stored: a parallel copy through the JVM stack). The JVM operand stack is
 * empty at every block boundary. The language's subclass gives each instruction its code ([inst]) and the tests of
 * branches; exits, on-stack replacement entries, interrupt checks on back edges and the size of the code are the
 * core's.
 *
 * Like the baseline, the code takes a frame made for compiled code from the start, and an interpreted one at a loop
 * header with an empty operand stack (on-stack replacement), where each register's value is loaded from the frame's
 * slots into the local of the value the register holds there; `f.pc` is the current statement whenever something can
 * throw or call; loop back edges count down the interrupt budget.
 */
abstract class IrCodegen(
    protected val g: Graph,
    mv: MethodVisitor,
    protected val kinds: Kinds,
    /**
     * Not written to: the class is written once `run` is known to fit a method or has been split ([Emitted]), from
     * `run`'s tree and the exit methods' ([exitMethods]).
     */
    @Suppress("UNUSED_PARAMETER") cw: org.objectweb.asm.ClassWriter,
    protected val className: String,
) : JvmEmitter(mv) {
    // (a direct entry's parameters come in the first locals)
    private var next = firstLocal(g)
    override fun alloc(n: Int): Int = next.also { next += n }

    protected val local = HashMap<Value, Int>()
    protected val label = HashMap<Block, Label>()
    protected val index = HashMap<Block, Int>()
    /** The language's kinds: how each value is held. */
    protected val ks = kinds.system
    /** The statement position stored in Frame.pc since the current block started (-2: none). */
    protected var storedPc = -2
    /** The inlined call whose body the block being generated belongs to (null: the function compiled). */
    protected var curSite: InlineSite? = null
    /** The locals holding T2Code.data and each code block's constants (the function compiled's: L_CONSTS). */
    protected var dataLocal = -1
    protected val constsLocal = HashMap<dev.mooner.neonjs.compiler.CodeUnit, Int>()

    /** The exits reached from `run`: the label of each, its state, and whether an assumption failed there. */
    /** An exit, or ([suspend]) a suspension, which writes the state to the frame and returns SUSPENDED instead. */
    protected class Exit(
        val label: Label, val state: FrameState, val counted: Boolean, val spec: Int = -1, val suspend: Inst? = null,
        /** A move to a later version of the code at a loop header (Graph.tierUp), with the header's registers. */
        val tierUp: Boolean = false,
        /** A loop that leaves the code to enter it again (Graph.reenters), with the registers of its header. */
        val reenter: Boolean = false,
    )

    /** The exit of a speculation [i] makes (counted, and noted where it failed: T2Code.exit). */
    protected fun specExit(l: Label, i: Inst, state: FrameState = i.state!!, cold: Boolean = false, loop: Boolean = false): Exit {
        val code = i.origin ?: i.block!!.site?.code ?: g.code
        val grounds = if (onGrounds(i)) g.grounds[code]?.get(i.pc) else null
        return Exit(l, state, counted = true, spec = g.dataIndex(Speculation(code, i.place(code), cold, loop, grounds, i.early)))
    }

    /** Whether [i] checks what its place's [Grounds] say (Graph.grounds), and nothing else. */
    protected open fun onGrounds(i: Inst): Boolean = false
    protected val exits = ArrayList<Exit>()

    /** The exit methods, in the order of [exits]: written to the class before `run` ([Emitted]). */
    internal val exitMethods = ArrayList<MethodNode>()

    /**
     * A dialect's other form of its code, for a method whose blocks that ran most are put together ([hotCode]): it
     * changes the instructions of `run` before [until] (null: all of them) to the form that needs no call the JVM
     * would have to put in place, without adding or taking a label or a jump, and gives the places it changed.
     */
    fun interface HotCode {
        fun apply(run: MethodNode, until: org.objectweb.asm.tree.AbstractInsnNode?): Int
    }

    /**
     * Where this code is split and an earlier run counted its blocks, the blocks that ran most are put together as
     * one region that calls the others (MethodSplitter.outline, the core), if the dialect has a form of its code for
     * that (null: it has none, and there is no core). The core is most of what runs as one method of the JVM's,
     * which pays only where its instructions are not calls: the JVM's compiler puts few calls in place in a method
     * that large, and code that calls for each access of memory runs slower so than cut by size.
     */
    protected open val hotCode: HotCode? get() = null

    /** The end of each block's code, and the local and kind of each register's home (exception handlers). */
    private val endLabel = HashMap<Block, Label>()
    protected val homeLocal = HashMap<Int, Int>()
    protected val homeKind = HashMap<Int, Byte>()

    fun emit() {
        for ((k, b) in g.blocks.withIndex()) {
            index[b] = k
            label[b] = Label()
            endLabel[b] = Label()
        }
        // each block a handler's range covers is in the JVM's exception table (an inlined body's: its call's handler);
        // exits come after the body, out of every range
        for (b in g.blocks) b.handler?.let { h -> mv.visitTryCatchBlock(label[b], endLabel[b], label[h], "java/lang/Throwable") }
        for (b in g.blocks) for (i in b.insts) if (i.op == Ir.SET_HOME) {
            val k = kindOf(i.inputs[0])
            homeKind[i.a] = homeKind[i.a]?.let { ks.join(it, k) } ?: k
        }
        allocate()
        prologue()
        osrEntries()
        if (g.forLoops && !g.baselineCode) {
            mv.visitVarInsn(ALOAD, 0)
            mv.visitVarInsn(ALOAD, L_AGENT)
            mv.visitMethodInsn(INVOKESTATIC, VM_RT, "started", "(${OBJ}Ldev/mooner/neonjs/runtime/VmAgent;)V", false)
        }
        for (b in g.blocks) emitBlock(b)
        emitExits()
        otherKind?.let {
            mv.visitLabel(it)
            if (g.baselineCode) osrDeclined() else {
                mv.visitVarInsn(ALOAD, 0)
                frame()
                iconst(g.dataIndex(Speculation(g.code, g.code.code.size + 1)))
                mv.visitMethodInsn(INVOKESTATIC, SUPER, "resumeDeclined", "(L$SUPER;${VM_FRAME_D}I)$OBJ", false)
                returnValue()
            }
        }
        end()
    }

    /** Returns the value on the stack, an Object, from the function compiled. */
    protected fun returnValue() {
        if (g.numResult) {
            frame()
            mv.visitMethodInsn(INVOKESTATIC, VM_RT, "asNumber", "($OBJ$VM_FRAME_D)D", false)
        }
        returnResult()
    }

    /** [returnValue] of the value as the method returns it (Graph.numResult: a double). */
    protected open fun returnResult() = mv.visitInsn(if (g.numResult) DRETURN else ARETURN)

    /** The code at an exit that enters the code again with the registers [s], where the language has its own (else false). */
    protected open fun reenter(s: FrameState): Boolean = false

    /** After all other code of the method. */
    protected open fun end() {}

    // ------------------------------------------------------------------ exits

    /**
     * The code at an exit, after the body: `this.exitN(f, values...)` with the state's values as they are held (its
     * constants are the method's own), returning what it returns. The method (built after `run`, which stays smaller
     * for it) boxes them into the interpreter's registers and stack and leaves for the interpreter: T2Code.exit for an
     * assumption that failed (counted against the code), JitRt.deopt for the stress mode's.
     */
    private fun emitExit(n: Int, e: Exit, spec: Int = -1) {
        val params = expand(e.state.values.asList() + (e.state.site?.values() ?: emptyList()) + (e.suspend?.inputs?.asList() ?: emptyList()))
        if (e.reenter && reenter(e.state)) return
        mv.visitVarInsn(ALOAD, 0)
        frame()
        for (v in params) load(v, v.kind)
        if (spec >= 0) mv.visitVarInsn(ILOAD, spec)
        val desc = "($frameDesc" + params.joinToString("") { typeOf(it.kind) } + (if (spec >= 0) "I" else "") + ")$OBJ"
        mv.visitMethodInsn(INVOKESPECIAL, className, "exit$n", desc, false)
        returnValue()
        exitMethod(n, e, params, desc, spec >= 0)
    }

    /** What makes the exits of failed assumptions the same but for the assumption: the state, by its values. */
    private class ExitState(private val s: FrameState) {
        override fun hashCode(): Int = s.values.fold(s.pc) { h, v -> h * 31 + System.identityHashCode(v) }
        override fun equals(other: Any?): Boolean = other is ExitState && s.pc == other.s.pc && s.site === other.s.site &&
            s.values.size == other.s.values.size && s.values.indices.all { s.values[it] === other.s.values[it] }
    }

    /**
     * Every exit's code. Those to one state (the guards moved before a loop, the checks of one element access) share
     * it, the assumption that failed passed as a number: the code at an exit loads the whole state, and `run` must stay
     * within the size the platform compiles.
     */
    private fun emitExits() {
        val groups = LinkedHashMap<Any, ArrayList<Exit>>()
        for (e in exits) groups.getOrPut(if (e.counted && e.suspend == null && !e.tierUp) ExitState(e.state) else e) { ArrayList() }.add(e)
        var spec = -1
        for ((n, g) in groups.values.withIndex()) {
            if (g.size == 1) {
                mv.visitLabel(g[0].label)
                emitExit(n, g[0])
                continue
            }
            if (spec < 0) spec = temp()
            val all = Label()
            for ((k, e) in g.withIndex()) {
                mv.visitLabel(e.label)
                iconst(e.spec)
                if (k < g.size - 1) mv.visitJumpInsn(GOTO, all)
            }
            mv.visitLabel(all)
            mv.visitVarInsn(ISTORE, spec)
            emitExit(n, g[0], spec)
        }
    }

    /** [values] without constants, a virtual allocation standing for its inputs (recursively), each once. */
    private fun expand(values: List<Value>): List<Value> {
        val out = LinkedHashSet<Value>()
        val seen = HashSet<Value>()
        fun add(v: Value) {
            if (v is Const) return
            if (v is Inst && v.virtual) {
                if (seen.add(v)) v.inputs.forEach { add(it) }
            } else out.add(v)
        }
        values.forEach { add(it) }
        return out.toList()
    }

    private fun typeOf(kind: Byte) = ks.rep(kind).desc

    private fun exitMethod(n: Int, e: Exit, params: List<Value>, desc: String, specParam: Boolean) {
        val m = MethodNode(ASM9, ACC_PRIVATE or ACC_FINAL, "exit$n", desc, null, null)
        exitMethods.add(m)
        m.visitCode()
        val slot = HashMap<Value, Int>()
        var next = 2 // this, the frame
        for (v in params) {
            slot[v] = next
            next += ks.rep(v.kind).slots
        }
        val specLocal = next
        if (specParam) next++
        val firstFree = next
        val em = newEmitter(m, firstFree)
        val made = HashMap<Value, Int>()
        val boxed = HashMap<Value, Int>()
        fun value(v: Value) {
            if (v === KEEP) em.getstatic(VM_DEOPT, "KEEP", OBJ)
            else if (v is Const) constObject(em, v)
            else if (v is Inst && v.virtual) {
                // an object not allocated: allocated now from its inputs (an array of them), once for every place the
                // state holds it
                made[v]?.let { m.visitVarInsn(ALOAD, it); return }
                fun keep() {
                    m.visitInsn(DUP)
                    val l = em.temp()
                    m.visitVarInsn(ASTORE, l)
                    made[v] = l
                }
                // (one of its inputs may hold it, and have made it by now)
                fun madeByNow(): Boolean {
                    val l = made[v] ?: return false
                    m.visitInsn(POP)
                    m.visitVarInsn(ALOAD, l)
                    return true
                }
                if (holdsItself(v)) {
                    value(v.inputs[0])
                    if (madeByNow()) return
                    allocateEmpty(em, v)
                    keep()
                    for (j in 1 until v.inputs.size) {
                        m.visitInsn(DUP)
                        em.iconst(j - 1)
                        value(v.inputs[j])
                        fillVirtual(em, v)
                    }
                    return
                }
                em.iconst(v.inputs.size)
                m.visitTypeInsn(ANEWARRAY, "java/lang/Object")
                for ((j, x) in v.inputs.withIndex()) {
                    m.visitInsn(DUP)
                    em.iconst(j)
                    value(x)
                    m.visitInsn(AASTORE)
                }
                if (madeByNow()) return
                allocateVirtual(em, v)
                keep()
            } else if (e.suspend != null && ks.rep(v.kind) != Rep.OBJECT) {
                // (what a generator yields is often in a register too: one box for both)
                boxed[v]?.let { m.visitVarInsn(ALOAD, it); return }
                m.visitVarInsn(ks.rep(v.kind).load, slot[v]!!)
                ks.convert(em, v.kind, ks.any)
                m.visitInsn(DUP)
                m.visitVarInsn(ASTORE, em.temp().also { boxed[v] = it })
            } else {
                m.visitVarInsn(ks.rep(v.kind).load, slot[v]!!)
                ks.convert(em, v.kind, ks.any)
            }
        }
        fun array(values: Array<Value>) {
            em.iconst(values.size)
            m.visitTypeInsn(ANEWARRAY, "java/lang/Object")
            for ((j, v) in values.withIndex()) {
                m.visitInsn(DUP)
                em.iconst(j)
                value(v)
                m.visitInsn(AASTORE)
            }
        }
        /** The language's own registers of the function compiled to the frame (those the interpreter reads yet). */
        fun hidden() {
            for (k in 0 until g.hidden) hiddenOf(s0(e.state), k)?.let { v -> leaveHidden(em, k) { value(v) } }
        }
        // the calls compiled inlined, innermost first (the language's records, each inside the next), then the frame's state
        val inner = em.temp()
        m.visitInsn(ACONST_NULL)
        m.visitVarInsn(ASTORE, inner)
        var s = e.state
        while (true) {
            val site = s.site ?: break
            inlinedRecord(em, site, s, inner, ::value, ::array)
            m.visitVarInsn(ASTORE, inner)
            s = site.callerState
        }
        if (e.suspend != null) {
            // (a suspension: in the function compiled, never in a call inlined) the state straight into the frame's slots
            // (its frame is an interpreted one: they are there), then the language's suspension
            val slots = em.temp()
            m.visitVarInsn(ALOAD, L_FRAME)
            m.visitFieldInsn(GETFIELD, frameClass, "slots", CONSTS_D)
            m.visitVarInsn(ASTORE, slots)
            hidden()
            val held = slotsOf(s)
            val headers = headersBefore(e.suspend.block!!)
            for ((k, v) in held.withIndex()) {
                if (stillIn(k, v, headers)) continue
                m.visitVarInsn(ALOAD, slots)
                em.iconst(k)
                value(v)
                m.visitInsn(AASTORE)
            }
            m.visitVarInsn(ALOAD, L_FRAME)
            em.iconst(s.pc)
            em.iconst(held.size)
            suspendCall(em, e.suspend, ::value)
            m.visitInsn(ARETURN)
            m.visitMaxs(0, 0)
            m.visitEnd()
            return
        }
        if (e.tierUp || e.reenter) {
            // (at a loop header of the function compiled) the later version goes on, from the header's registers, or this one
            hidden()
            m.visitVarInsn(ALOAD, L_FRAME)
            em.iconst(s.pc)
            array(slotsOf(s))
            if (e.reenter) {
                m.visitVarInsn(ALOAD, 0)
                m.visitMethodInsn(INVOKESTATIC, VM_DEOPT, "reenter", "(${VM_FRAME_D}I${CONSTS_D}L$COMPILED_CODE;)$OBJ", false)
            } else m.visitMethodInsn(INVOKESTATIC, VM_DEOPT, "tierUp", "(${VM_FRAME_D}I$CONSTS_D)$OBJ", false)
            m.visitInsn(ARETURN)
            m.visitMaxs(0, 0)
            m.visitEnd()
            return
        }
        hidden()
        if (e.counted) m.visitVarInsn(ALOAD, 0)
        m.visitVarInsn(ALOAD, L_FRAME)
        em.iconst(s.pc)
        array(slotsOf(s))
        m.visitVarInsn(ALOAD, inner)
        if (e.counted) {
            if (specParam) m.visitVarInsn(ILOAD, specLocal) else em.iconst(e.spec)
            m.visitMethodInsn(INVOKESTATIC, SUPER, "exit", "(L$SUPER;${VM_FRAME_D}I$CONSTS_D${OBJ}I)$OBJ", false)
        } else stressExit(em)
        m.visitInsn(ARETURN)
        m.visitMaxs(0, 0)
        m.visitEnd()
    }

    /**
     * Whether slot [k] of the frame still holds [v] at a suspension: read from there where the activation resumed (nothing
     * writes the slots until it suspends again), or register [k]'s value around a loop, each way in the same. An activation
     * that came into the code at one of [headers], the loops on the way to the suspension, has in the slots what the
     * registers were there: register [k] has to have been the same then.
     */
    private fun stillIn(k: Int, v: Value, headers: List<Block>): Boolean {
        val seen = HashSet<Value>()
        fun still(x: Value): Boolean = when (x) {
            is Inst -> x.op == Ir.RESUME_SLOT && x.a == k && x.b == 0 && (x in seen || seen.add(x))
            is Phi -> !seen.add(x) || x.block.entryRegs.let { it == null || it.getOrNull(k) === x } && x.inputs.all { still(it) }
            else -> false
        }
        return still(v) && headers.all { it.entryRegs!![k] in seen }
    }

    /** The headers of loops of the function compiled from which [b] is reached without a suspension between. */
    private fun headersBefore(b: Block): List<Block> {
        val seen = HashSet<Block>()
        val work = ArrayDeque(listOf(b))
        while (work.isNotEmpty()) {
            val x = work.removeLast()
            if (!seen.add(x) || x.resumeEntry) continue
            work.addAll(x.preds)
            if (x.catchEntry) for (y in g.blocks) if (y.raises === x) work.add(y)
        }
        return seen.filter { it.loopHeader && it.site == null && it.entryRegs != null }
    }

    /** State [s] of the function compiled at the outermost of the calls [s] is in. */
    private fun s0(s: FrameState): FrameState {
        var x = s
        while (true) x = (x.site ?: return x).callerState
    }

    /** The values of [s] that the interpreter's frame has slots for: the bytecode's registers, then the operand stack. */
    protected fun slotsOf(s: FrameState): Array<Value> {
        val h = s.site?.hidden ?: g.hidden
        if (h == 0) return s.values
        val n = (s.site?.code ?: g.code).numRegs
        return Array(s.values.size - h) { s.values[if (it < n) it else it + h] }
    }

    /** The language's own register [k] in [s] (GraphBuilder.Body.hidden), null where it is dead or the frame has it. */
    protected fun hiddenOf(s: FrameState, k: Int): Value? =
        s.values[(s.site?.code ?: g.code).numRegs + k].takeIf { it !== KEEP && !(it is Const && it.dead) }

    /** In an exit method: the frame's own register [k] becomes what [value] pushes. */
    protected open fun leaveHidden(em: Emit, k: Int, value: () -> Unit): Unit = throw JitBailout("no registers of its own")

    /** Pushes the frame's own register [k] (an Object). */
    protected open fun loadHidden(k: Int): Unit = throw JitBailout("no registers of its own")

    // ------------------------------------------------------------------ values

    /**
     * Whether the code of every instruction reads its inputs' locals before it stores its result, and those are read
     * nowhere else: a phi may then share a local with its inputs ([Coalesce]).
     */
    protected open val storesLast: Boolean get() = false

    /**
     * The input that [i]'s result is, a check's: it has that one's local. Each local of its own would be held in a register
     * all through a loop that the check was moved out of. Null: a value of its own.
     */
    protected open fun itself(i: Inst): Value? = null

    /** The graph's phis and instructions, each at its number ([Value.id]). */
    private val values = ArrayList<Value>()

    private fun allocate() {
        for (b in g.blocks) {
            for (p in b.phis) { p.id = values.size; values.add(p) }
            for (i in b.insts) { i.id = values.size; values.add(i) }
        }
        val used = HashSet<Value>()
        for (b in g.blocks) {
            for (p in b.phis) used.addAll(p.inputs)
            for (i in b.insts) {
                used.addAll(i.inputs)
                i.state?.let { s -> used.addAll(s.values); s.site?.let { used.addAll(it.values()) } } // an exit reads them
            }
            // a loop that leaves the code to enter it again passes its header's registers
            if (g.reenters && ks.speculates && b.site == null && b.loopHeader) b.entryRegs?.let { used.addAll(it) }
            // a move to the tier's code at a loop header passes the header's registers as each back edge gives them
            if (g.tierUp && b.site == null && b.loopHeader) b.entryRegs?.let { regs -> for (p in b.preds) used.addAll(edgeRegs(p, b, regs)) }
        }
        // a value read in its own block only shares its local with others of the block (an instruction on a local past
        // the first 256 takes 4 bytes, and `run` must stay within the size the platform compiles)
        val last = blockLocals(used)
        if (storesLast) for (web in Coalesce(g, used, values).run()) {
            val l = slotFor(web[0].kind)
            for (v in web) {
                local[v] = l
                last.remove(v)
            }
        }
        val same = HashMap<Inst, Value>()
        for (b in g.blocks) for (i in b.insts) if (i.hasResult && i in used && !i.virtual && i !in local) {
            var v: Value = itself(i) ?: continue
            v = same[v] ?: v
            // (one with a local that is used again after it has none to give)
            if (v is Const || v in last || v in local || v.kind != i.kind) continue
            same[i] = v
            last.remove(i)
        }
        for (b in g.blocks) {
            for (p in b.phis) if (p !in local) local[p] = slotFor(p.kind)
            for (i in b.insts) if (i.hasResult && i in used && !i.virtual && i !in last && i !in local && i !in same) local[i] = slotFor(i.kind)
        }
        for ((i, v) in same) local[i] = local[v] ?: throw JitBailout("v${v.id}, which v${i.id} is, has no local")
        val base = next
        var end = base
        for (b in g.blocks) {
            next = base
            val free = Array(3) { ArrayList<Int>() }
            val held = ArrayList<Inst>()
            for ((k, i) in b.insts.withIndex()) {
                // (kept past its last reader and the instruction after that: what one computes may be emitted with the next)
                val it = held.iterator()
                while (it.hasNext()) {
                    val v = it.next()
                    if (last[v]!! + 1 >= k) continue
                    free[ks.rep(v.kind).slots].add(local[v]!!)
                    it.remove()
                }
                if (i !in last) continue
                local[i] = free[ks.rep(i.kind).slots].removeLastOrNull() ?: slotFor(i.kind)
                held.add(i)
            }
            end = maxOf(end, next)
        }
        next = end
    }

    /**
     * Of the values [used], those only their own block reads (its instructions, their exits, the copies into the next
     * block's phis at its end), with the index of the last instruction that does. Not a value a register of a block's
     * start or a record of an inlined call holds: other code reads those.
     */
    private fun blockLocals(used: Set<Value>): HashMap<Inst, Int> {
        val last = HashMap<Inst, Int>()
        val shared = HashSet<Value>()
        val at = HashMap<Value, Block>()
        for (b in g.blocks) for (i in b.insts) if (i.hasResult && i in used && !i.virtual) at[i] = b
        fun read(v: Value, b: Block, k: Int) {
            if (v !is Inst) return
            if (at[v] === b) last.merge(v, k, ::maxOf) else shared.add(v)
        }
        for (b in g.blocks) {
            b.entryRegs?.let { shared.addAll(expand(it.asList())) }
            b.site?.let { shared.addAll(expand(it.values())) }
            for (p in b.phis) for ((k, v) in p.inputs.withIndex()) read(v, b.preds[k], b.preds[k].insts.size)
            for ((k, i) in b.insts.withIndex()) {
                for (v in expand(i.inputs.asList())) read(v, b, k)
                i.state?.let { s ->
                    for (v in expand(s.values.asList())) read(v, b, k)
                    s.site?.let { shared.addAll(expand(it.values())) }
                }
            }
        }
        last.keys.removeAll(shared)
        return last
    }

    protected fun slotFor(kind: Byte): Int = alloc(ks.rep(kind).slots)

    protected fun kindOf(v: Value): Byte = kinds.of(v)

    /** Pushes [v] as kind [want]: unchanged, an int widened, or boxed. */
    protected fun load(v: Value, want: Byte) {
        if (v is Const) return pushConst(v, want)
        duals[v]?.let { return loadDual(v, it, want) }
        val l = local[v] ?: throw JitBailout("v${v.id} has no local (${v.javaClass.simpleName} ${(v as? Inst)?.let { g.ops.info(it.op).name + " result " + it.hasResult } ?: ""})")
        val k = v.kind
        mv.visitVarInsn(ks.rep(k).load, l)
        ks.convert(this, k, want)
    }

    /**
     * Values held unboxed though of kind "any": the local of the double each is where its own local ([local]) holds null.
     * For values that are numbers wherever they are used, but for exits, which box them.
     */
    protected val duals = HashMap<Value, Int>()

    /** [load] of a value of [duals]: [d] is the local of its number. */
    protected open fun loadDual(v: Value, d: Int, want: Byte): Unit = throw IllegalStateException()

    /** Stores the value of kind [k] on the JVM stack as [i]'s result, or drops it when nothing uses [i]. */
    protected fun done(i: Inst, k: Byte) {
        if (k != i.kind) throw JitBailout("${g.ops.info(i.op).name} gives kind $k, not ${i.kind}")
        val l = local[i]
        if (l == null) ks.rep(k).pop(mv)
        else mv.visitVarInsn(ks.rep(k).store, l)
    }

    protected fun store(v: Value) {
        mv.visitVarInsn(ks.rep(v.kind).store, local[v]!!)
    }

    // ------------------------------------------------------------------ entries

    private fun prologue() {
        entry()
        loadConstants()
        mv.visitVarInsn(ASTORE, L_CONSTS)
        loadAgent()
        mv.visitVarInsn(ASTORE, L_AGENT)
        iconst(BUDGET)
        mv.visitVarInsn(ISTORE, L_BUDGET)
        // homes start with a value of their kind (the verifier wants them assigned where a handler reads them)
        for ((r, k) in homeKind) {
            val l = slotFor(k)
            homeLocal[r] = l
            ks.initial(this, k)
            mv.visitVarInsn(ks.rep(k).store, l)
        }
        constsLocal[g.code] = L_CONSTS
        val codes = LinkedHashSet<dev.mooner.neonjs.compiler.CodeUnit>()
        for (b in g.blocks) {
            b.site?.let { codes.add(it.code) }
            for (p in b.phis) for (v in p.inputs) if (v is Const && v.k >= 0 && v.code != null) codes.add(v.code)
            for (i in b.insts) for (v in i.inputs) if (v is Const && v.k >= 0 && v.code != null) codes.add(v.code)
        }
        codes.remove(g.code)
        dataLocal = temp()
        mv.visitVarInsn(ALOAD, 0)
        mv.visitFieldInsn(GETFIELD, SUPER, "data", CONSTS_D)
        mv.visitVarInsn(ASTORE, dataLocal)
        for (cb in codes) {
            val l = temp()
            mv.visitVarInsn(ALOAD, dataLocal)
            iconst(g.dataIndex(cb.constants))
            mv.visitInsn(AALOAD)
            mv.visitTypeInsn(CHECKCAST, CONSTS_D)
            mv.visitVarInsn(ASTORE, l)
            constsLocal[cb] = l
        }
    }

    /**
     * On-stack replacement: an interpreted frame continues at the loop header in its pc. Entries are the loop headers
     * the interpreter may stop at (targets of backward jumps) with an empty operand stack whose live values are all in
     * registers there (always so in bytecode, checked anyway); elsewhere the code returns JitRt.NO_OSR.
     */
    private fun osrEntries() {
        val targets = backEdgeTargets()
        // where suspended activations resume (an entry each), and, for code that suspends, its start (pc 0: a generator's
        // or an async function's frame is an interpreted one from the start)
        val resumes = g.blocks.filter { it.resumeEntry }.sortedBy { it.pc }
        val start = g.startsInterpreted
        if (targets.isEmpty() && resumes.isEmpty() && !start) return
        val live = liveIn()
        // the blocks of each loop LICM made an entry block for: an entry inside it makes that block's code again too (what
        // the loop it enters relies on, guards included, was moved out of the loops around it as well)
        val index = HashMap<Block, Int>()
        for ((k, b) in g.blocks.withIndex()) index[b] = k
        val bodies = HashMap<Block, Set<Block>>()
        for (h in g.blocks) if (h.loopHeader && h.loopEntry != null) {
            bodies[h] = Licm.body(g, h, h.preds.filter { index[it]!! >= index[h]!! })
        }
        /** The entry blocks of the loops around [b], outermost first. */
        fun around(b: Block): List<Block> = g.blocks.filter { h -> h !== b && bodies[h]?.contains(b) == true }.map { it.loopEntry!! }
        /**
         * Whether an entry at [b] with registers [regs] has every value live there, the entry blocks [made] (made again
         * in order, from registers) having theirs (a register's value without a local, dead there, is not loaded).
         */
        fun enterable(b: Block, regs: Array<Value>, made: List<Block>, more: List<Value> = emptyList()): Boolean {
            val defined = HashSet<Value>()
            fun ok(v: Value) = v is Const || v in defined || (regs.any { it === v } && local[v] != null) || fromFrame(v)
            for (e in made) for (i in e.insts) if (!i.isTerminator) {
                if (!i.inputs.all { ok(it) }) return false
                defined.add(i)
            }
            return live[b]!!.all { ok(it) } && more.all { ok(it) }
        }
        // what a block where an activation resumes, and those after it, take from before the suspension: only what the frame
        // has all along, read again before the block (its handler's range begins there)
        val kept = HashMap<Block, List<Inst>>()
        val resumeAt = LinkedHashMap<Block, Label>()
        for (r in resumes) {
            for (v in live[r]!!) if (!fromFrame(v)) throw JitBailout("a value kept across a suspension")
            val frames = g.entry.insts.filter { fromFrame(it) && local[it] != null }
            if (frames.isEmpty()) continue
            val after = HashSet<Block>()
            val work = ArrayDeque(listOf(r))
            while (work.isNotEmpty()) {
                val b = work.removeLast()
                if (!after.add(b)) continue
                if (b.term.op != Ir.SUSPEND) work.addAll(b.succs)
                b.handler?.let { work.add(it) }
            }
            val read = HashSet<Value>()
            for (b in after) {
                for (i in b.insts) {
                    read.addAll(i.inputs)
                    i.state?.let { read.addAll(expand(it.values.asList() + (it.site?.values() ?: emptyList()))) }
                }
                for (p in b.phis) read.addAll(p.inputs)
            }
            kept[r] = frames.filter { it in read }
        }
        var declined = 0
        // (a loop copied on a closure test, Unswitch: entered at its header, which tests first, the copy's header not)
        val entries = g.blocks.filter { b ->
            val regs = b.entryRegs
            val tw = b.twin
            if (b.site != null || regs == null || b.entryDepth != 0 || b.twinOf != null || java.util.Arrays.binarySearch(targets, b.pc) < 0) return@filter false
            // (a pc where an activation resumes is that entry, with the stack it resumes with)
            if (resumes.any { it.pc == b.pc }) return@filter false
            val out = around(b)
            val can = if (tw == null) enterable(b, regs, out + listOfNotNull(b.loopEntry)) else {
                val test = b.dispatch!!
                tw.entryRegs != null && enterable(b, regs, out + test + listOfNotNull(b.loopEntry), test.term.inputs.toList()) &&
                    enterable(tw, tw.entryRegs!!, out + test + listOfNotNull(tw.loopEntry))
            }
            if (!can) declined++
            else if (g.reenters && !ks.speculates) entryReads[b] = HashSet<Value>(live[b]!!).also { reads ->
                for (h in listOfNotNull(b, tw)) {
                    reads.addAll(live[h]!!)
                    for (e in out + listOfNotNull(b.dispatch.takeIf { tw != null }, h.loopEntry)) for (i in e.insts) reads.addAll(i.inputs)
                }
            }
            can
        }.sortedBy { it.pc }
        g.osrDeclined = declined
        g.osrPcs = entries.map { it.pc }.distinct().toIntArray()
        val normal = Label()
        val none = Label()
        beforeOsr(normal)
        frame()
        mv.visitFieldInsn(GETFIELD, frameClass, "slots", CONSTS_D)
        getstatic(frameClass, "NO_SLOTS", CONSTS_D)
        mv.visitJumpInsn(IF_ACMPEQ, normal)
        if (entries.isNotEmpty() || resumes.isNotEmpty() || start) {
            val starts = Array(entries.size) { Label() }
            frame()
            mv.visitFieldInsn(GETFIELD, frameClass, "pc", "I")
            if (resumes.isEmpty() && !start) mv.visitLookupSwitchInsn(none, IntArray(entries.size) { entries[it].pc }, starts)
            else {
                val keys = java.util.TreeMap<Int, Label>()
                // (pc 0 is the start of an activation; a loop there is entered with a pc of its own, by Jit.osr)
                for ((k, b) in entries.withIndex()) keys[if (b.pc == 0) VmRt.LOOP_AT_START else b.pc] = starts[k]
                for (r in resumes) keys[r.pc] = if (kept[r].isNullOrEmpty()) label[r]!! else Label().also { resumeAt[r] = it }
                keys[0] = normal
                mv.visitLookupSwitchInsn(none, keys.keys.toIntArray(), keys.values.toTypedArray())
            }
            val slots = temp()
            /**
             * The interpreter's registers into the locals of header [b]'s values. What the code takes for granted of one may
             * rest on a speculation the interpreter did not make: a kind (a profiled load's, say), a constant (what a call
             * compiled inlined returned, a property that was absent), what a test of it gives, two registers holding one
             * value. Each register live at the header is held against it, used by the code or not (what was decided by it may
             * be all it was for), before any is read; one that is not so means no entry this time.
             */
            fun registers(b: Block) {
                frame()
                mv.visitFieldInsn(GETFIELD, frameClass, "slots", CONSTS_D)
                mv.visitVarInsn(ASTORE, slots)
                val regs = b.entryRegs!!
                val named = g.code.numRegs
                val kinds = CharArray(regs.size) { r -> regs[r].let { v -> if (v is Const || r >= named) '.' else ks.osrCode(v) } }
                if (kinds.any { it != '.' }) {
                    mv.visitVarInsn(ALOAD, slots)
                    ks.osrCheck(this, String(kinds).trimEnd('.'))
                    mv.visitJumpInsn(IFEQ, none)
                }
                val first = LinkedHashMap<Value, Int>()
                for ((r, v) in regs.withIndex()) {
                    if (r >= named) continue
                    if (!ks.speculates) {
                        if (v !is Const) first.putIfAbsent(v, r)
                        continue
                    }
                    val same = if (v is Const) (if (v.dead) continue else -1) else first.putIfAbsent(v, r) ?: continue
                    mv.visitVarInsn(ALOAD, slots)
                    iconst(r)
                    if (v is Const) pushConst(v, ks.any) else {
                        mv.visitVarInsn(ALOAD, slots)
                        iconst(same)
                        mv.visitInsn(AALOAD)
                    }
                    mv.visitMethodInsn(INVOKESTATIC, VM_RT, "slotIs", "(${CONSTS_D}I$OBJ)Z", false)
                    mv.visitJumpInsn(IFEQ, none)
                }
                for ((v, r) in first) {
                    if (local[v] == null) continue
                    mv.visitVarInsn(ALOAD, slots)
                    iconst(r)
                    ks.osrRead(this, v)
                    store(v)
                }
                // the language's own, which no slot holds
                for (r in named until regs.size) regs[r].let { v ->
                    if (v is Const) return@let
                    if (v in first) {
                        // (a register has the same one)
                        loadHidden(r - named)
                        mv.visitVarInsn(ALOAD, slots)
                        iconst(first[v]!!)
                        mv.visitInsn(AALOAD)
                        mv.visitJumpInsn(IF_ACMPNE, none)
                    } else if (local[v] != null) {
                        loadHidden(r - named)
                        store(v)
                    }
                }
            }
            /**
             * Block [e]'s code again (an entry block, the test before a copied loop), its exits resuming at header [b]
             * (a register's value without a local, which nothing of the code reads: what the frame has in it).
             */
            fun again(e: Block, b: Block) {
                val regs = b.entryRegs!!
                val state = FrameState(b.pc, Array(regs.size) { r -> regs[r].let { v -> if (v is Const || local[v] != null) v else KEEP } }, b.site)
                // (all of them first: an instruction may exit to the state of the one before it)
                val own = e.insts.map { it.state }
                for (i in e.insts) if (i.state != null) i.state = state
                beginBlock(e)
                for (i in e.insts) if (!i.isTerminator) {
                    inst(i)
                    afterInst(i)
                }
                for ((k, i) in e.insts.withIndex()) i.state = own[k]
            }
            for ((r, l) in resumeAt) {
                mv.visitLabel(l)
                for (v in kept[r]!!) inst(v)
                mv.visitJumpInsn(GOTO, label[r])
            }
            /** Into header [b]: what LICM moved before the loop, its exits resuming at the header with the registers loaded. */
            fun enter(b: Block) {
                b.loopEntry?.let { again(it, b) }
                mv.visitJumpInsn(GOTO, label[b])
            }
            val always = g.entry.insts.filter { fromFrame(it) && local[it] != null }
            for ((k, b) in entries.withIndex()) {
                mv.visitLabel(starts[k])
                for (v in always) inst(v)
                registers(b)
                for (e in around(b)) again(e, b)
                val tw = b.twin
                if (tw == null) {
                    enter(b)
                    continue
                }
                // a loop copied on a closure test: the test, then the loop or its copy (whose registers are its own)
                val test = b.dispatch!!
                again(test, b)
                val copy = Label()
                mv.visitJumpInsn(branch(test.term), copy)
                enter(b)
                mv.visitLabel(copy)
                registers(tw)
                enter(tw)
            }
        }
        mv.visitLabel(none)
        osrDeclined()
        mv.visitLabel(normal)
    }

    /**
     * Whether the frame has [v], an instruction of the entry block, for as long as the activation runs: where the code is
     * entered from the frame (a loop, a resumption) it is read again.
     */
    protected open fun fromFrame(v: Value): Boolean = false

    /** Before the entries by on-stack replacement read the frame: jumps to [normal] where there is none (an EntryMethod's). */
    protected open fun beforeOsr(normal: Label) {}

    /** Returns from code without an entry at the frame's pc, having changed nothing: VmRt.NO_OSR. */
    protected open fun osrDeclined() {
        getstatic(VM_RT, "NO_OSR", OBJ)
        returnValue()
    }

    /** The number of [v], which it gets now where it is of no block of the graph. */
    private fun numberOf(v: Value): Int {
        if (v.id !in values.indices || values[v.id] !== v) {
            v.id = values.size
            values.add(v)
        }
        return v.id
    }

    /** The values live when each block with registers of its start, or where an activation resumes, begins (its phis included), but constants. */
    private fun liveIn(): Map<Block, Set<Value>> {
        // by the values' numbers (allocate gave them): what each block reads before it is assigned there, and assigns
        val n = values.size
        val blocks = g.blocks
        val at = HashMap<Block, Int>(blocks.size * 2)
        for ((k, b) in blocks.withIndex()) at[b] = k
        val reads = Array(blocks.size) { BitSet(n) }
        val assigns = Array(blocks.size) { BitSet(n) }
        for ((k, b) in blocks.withIndex()) {
            val r = reads[k]
            val a = assigns[k]
            fun read(v: Value) {
                if (v !is Const) numberOf(v).let { if (!a.get(it)) r.set(it) }
            }
            for (i in b.insts) {
                for (v in i.inputs) read(v)
                i.state?.let { s ->
                    for (v in expand(s.values.asList() + (s.site?.values() ?: emptyList()))) read(v)
                }
                a.set(i.id)
            }
            for (s in b.succs) {
                val e = s.preds.indexOf(b)
                for (p in s.phis) read(p.inputs[e])
            }
            // (a block's phis are live at its start, and end there for the blocks before it)
            for (p in b.phis) r.set(p.id)
        }
        val live = Array(blocks.size) { reads[it].clone() as BitSet }
        val work = java.util.ArrayDeque<Int>()
        val queued = BitSet()
        for (k in blocks.indices.reversed()) { work.add(k); queued.set(k) }
        val out = BitSet(n)
        while (work.isNotEmpty()) {
            val k = work.poll()
            queued.clear(k)
            out.clear()
            for (s in blocks[k].succs) {
                val l = live[at[s]!!]
                if (s.phis.isEmpty()) out.or(l) else out.or((l.clone() as BitSet).also { for (p in s.phis) it.clear(p.id) })
            }
            out.andNot(assigns[k])
            // (an exception leaves a block anywhere in it)
            blocks[k].raises?.let { out.or(live[at[it]!!]) }
            val l = live[k]
            val had = l.cardinality()
            l.or(out)
            if (l.cardinality() != had) {
                for (p in blocks[k].preds) at[p]?.let { if (!queued.get(it)) { queued.set(it); work.add(it) } }
                if (blocks[k].catchEntry) for ((p, b) in blocks.withIndex()) if (b.raises === blocks[k] && !queued.get(p)) { queued.set(p); work.add(p) }
            }
        }
        val sets = HashMap<Block, Set<Value>>()
        for ((k, b) in blocks.withIndex()) if (b.entryRegs != null || b.resumeEntry) {
            val set = HashSet<Value>()
            var v = live[k].nextSetBit(0)
            while (v >= 0) {
                set.add(values[v])
                v = live[k].nextSetBit(v + 1)
            }
            sets[b] = set
        }
        return sets
    }

    // ------------------------------------------------------------------ blocks

    /** Where the temporaries of an instruction start: past the locals kept to the end of the block ([keptTemp]). */
    private var kept = 0

    /** A local the rest of the block keeps (taken before the instruction's own temporaries, which it is past). */
    protected fun keptTemp(): Int = temp().also { kept = next }

    /** Before the instructions of [b]. */
    protected open fun beginBlock(b: Block) {}

    /** After the code of [i]. */
    protected open fun afterInst(i: Inst) {}

    private fun emitBlock(b: Block) {
        mv.visitLabel(label[b])
        storedPc = -2
        curSite = b.site
        val blockTemps = next
        kept = next
        beginBlock(b)
        for (i in b.insts) {
            if (i.isTerminator) terminator(b, i)
            else if (i.op == Ir.RESUME_SLOT) resumeSlot(i)
            else inst(i)
            afterInst(i)
            // (the temporaries of an instruction are the next one's)
            next = kept
        }
        next = blockTemps
        mv.visitLabel(endLabel[b])
    }

    /** Where a suspended activation resumes: slot [Inst.a] of the frame, as the interpreter holds it. */
    private fun resumeSlot(i: Inst) {
        if (i.b == 1) loadHidden(i.a) else {
            frame()
            mv.visitFieldInsn(GETFIELD, frameClass, "slots", CONSTS_D)
            iconst(i.a)
            mv.visitInsn(AALOAD)
        }
        if (i.kind == ks.any) return done(i, ks.any)
        val t = temp()
        mv.visitVarInsn(ASTORE, t)
        ks.resumed(this, i.kind, t, otherKind ?: Label().also { otherKind = it })
        done(i, i.kind)
    }

    /** Where the code leaves, nothing changed yet, when what an activation resumes with is not of the kind it takes it for. */
    private var otherKind: Label? = null

    /** The edge from [b] to [s]: the interrupt check of a back edge, the copies into [s]'s phis, the jump. */
    protected fun edge(b: Block, s: Block) {
        val back = index[s]!! <= index[b]!!
        val tierUp = back && g.tierUp && s.site == null && java.util.Arrays.binarySearch(g.osrPcs, s.pc) >= 0
        if (tierUp) tierUpCheck(b, s)
        if (s.phis.isNotEmpty()) {
            val k = s.preds.indexOf(b)
            // (an input in the phi's own local is there already)
            fun there(p: Phi) = local[p].let { it != null && it == local[p.inputs[k]] }
            for (p in s.phis) if (!there(p)) load(p.inputs[k], p.kind)
            for (p in s.phis.asReversed()) if (!there(p)) store(p)
        }
        if (back && !tierUp) {
            if (g.reenters && reenterable(s)) reenterCheck(s) else interruptCheck(label[s]!!)
        }
        mv.visitJumpInsn(GOTO, label[s])
    }

    /**
     * The interrupt check at the end of a back edge to [header]: jumps there itself but where its budget is down to [to]
     * (at least that: it has run out, or the turns since the last check are worth one here).
     */
    private fun interruptCheck(header: Label, to: Int = 0) {
        mv.visitIincInsn(L_BUDGET, -1)
        mv.visitVarInsn(ILOAD, L_BUDGET)
        if (to == 0) mv.visitJumpInsn(IFGT, header) else {
            iconst(to)
            mv.visitJumpInsn(IF_ICMPGT, header)
        }
        mv.visitVarInsn(ALOAD, L_AGENT)
        mv.visitMethodInsn(INVOKEVIRTUAL, agentClass, "checkInterrupt", "()V", false)
        iconst(BUDGET)
        mv.visitVarInsn(ISTORE, L_BUDGET)
    }

    /**
     * Whether a loop at header [s] may leave the code and enter it again there: it has an entry, and the header's registers.
     * (Those the code does not hold are not read there again. But where it speculates, an entry looks at each.)
     */
    private fun reenterable(s: Block): Boolean =
        s.site == null && s.entryDepth == 0 && java.util.Arrays.binarySearch(g.osrPcs, s.pc) >= 0 &&
            (if (ks.speculates) s.entryRegs.let { regs -> regs != null && regs.all { it is Const || local[it] != null } } else s in entryReads)

    /**
     * What an entry by on-stack replacement at a loop's header reads, by the header: the values live there, and what the
     * code made again before it (what LICM moved out of the loops around) is computed from, which may be of no use in them.
     */
    private val entryReads = HashMap<Block, Set<Value>>()

    /**
     * The registers of header [s] as an exit passes them to enter the code again there ([reenterable]). Where the entry
     * does not look at each, null for those it does not read ([entryReads]): passed, they would be held to the loop's end
     * for it, in registers that ART then lacks in the loop.
     */
    private fun reenterState(s: Block): FrameState {
        val regs = s.entryRegs!!
        if (ks.speculates) return FrameState(s.pc, regs.clone(), null)
        val read = entryReads[s]!!
        return FrameState(s.pc, Array(regs.size) { r -> regs[r].takeIf { it in read && local[it] != null } ?: NULL }, null)
    }


    /** The headers of loops with other loops in them, whatever call those are of. */
    private val outer: Set<Block> by lazy {
        g.blocks.filterTo(HashSet()) { h ->
            h.loopHeader && Licm.body(g, h, h.preds.filter { index[it]!! >= index[h]!! }).any { it !== h && it.loopHeader }
        }
    }

    /** The exits that leave the code to enter it again at a loop's header, by that. */
    private val reentries = HashMap<Block, Label>()

    /**
     * The end of a back edge to loop header [s], the header's phis assigned: the interrupt check, and where it is made,
     * whether the loop is to leave the code and enter it again (T2Code.reenter). Turns of loops in this one use up the same
     * budget, and those of calls compiled inlined have no entry to leave for: a loop around others looks as soon as half
     * of it is gone, or it would hardly ever be its turn.
     */
    private fun reenterCheck(s: Block) {
        interruptCheck(label[s]!!, if (T2.REENTER_STRESS > 0) BUDGET else if (s in outer) BUDGET / 2 else 0)
        mv.visitVarInsn(ALOAD, 0)
        mv.visitMethodInsn(INVOKESTATIC, VM_RT, "reenter", "($OBJ)Z", false)
        mv.visitJumpInsn(IFEQ, label[s])
        mv.visitJumpInsn(GOTO, reentries.getOrPut(s) {
            Label().also { exits.add(Exit(it, reenterState(s), counted = false, reenter = true)) }
        })
    }

    protected fun trivialEdge(b: Block, s: Block) = s.phis.isEmpty() && index[s]!! > index[b]!!

    /** Header [s]'s registers [regs] as the edge from [b] gives them (a phi of the header: its input on that edge). */
    private fun edgeRegs(b: Block, s: Block, regs: Array<Value>): Array<Value> {
        val k = s.preds.indexOf(b)
        return Array(regs.size) { r -> regs[r].let { v -> if (v is Phi && v.block === s && k >= 0) v.inputs[k] else v } }
    }

    /**
     * A back edge to loop header [s] of a baseline compiled with the tier on: the interrupt check, and where its budget
     * ran out, whether the block's code installed now is a later version with an entry at [s] (JitRt.canTierUp); if it
     * is, the code leaves for it with the header's registers (Deopt.tierUp), as the baseline compiler's code does.
     */
    private fun tierUpCheck(b: Block, s: Block) {
        val ok = Label()
        mv.visitIincInsn(L_BUDGET, -1)
        mv.visitVarInsn(ILOAD, L_BUDGET)
        mv.visitJumpInsn(IFGT, ok)
        mv.visitVarInsn(ALOAD, L_AGENT)
        mv.visitMethodInsn(INVOKEVIRTUAL, agentClass, "checkInterrupt", "()V", false)
        iconst(BUDGET)
        mv.visitVarInsn(ISTORE, L_BUDGET)
        frame()
        mv.visitVarInsn(ALOAD, 0)
        iconst(s.pc)
        mv.visitMethodInsn(INVOKESTATIC, VM_RT, "canTierUp", "(${VM_FRAME_D}${OBJ}I)Z", false)
        mv.visitJumpInsn(IFEQ, ok)
        val l = Label()
        // (a phi without a local was removed: the register is dead at the header, GraphBuilder.removeDeadPhis)
        val regs = edgeRegs(b, s, s.entryRegs!!)
        for (r in regs.indices) regs[r].let { v -> if (v is Phi && local[v] == null) regs[r] = Const(deadValue) }
        exits.add(Exit(l, FrameState(s.pc, regs, null), counted = false, tierUp = true))
        mv.visitJumpInsn(GOTO, l)
        mv.visitLabel(ok)
    }

    private fun terminator(b: Block, i: Inst) {
        when (i.op) {
            Ir.GOTO, Ir.TRY -> edge(b, i.targets[0])
            Ir.SWITCH -> {
                switchIndex(i)
                val stubs = Array(i.targets.size) { Label() }
                if (i.targets.size == 1) {
                    mv.visitInsn(POP)
                    mv.visitJumpInsn(GOTO, stubs[0])
                } else mv.visitTableSwitchInsn(0, i.targets.size - 2, stubs.last(), *stubs.copyOf(i.targets.size - 1))
                for ((k, t) in i.targets.withIndex()) {
                    mv.visitLabel(stubs[k])
                    edge(b, t)
                }
            }
            Ir.BRANCH -> {
                val jump = branch(i)
                val (taken, notTaken) = i.targets
                if (trivialEdge(b, taken)) {
                    mv.visitJumpInsn(jump, label[taken])
                    edge(b, notTaken)
                } else {
                    val t = Label()
                    mv.visitJumpInsn(jump, t)
                    edge(b, notTaken)
                    mv.visitLabel(t)
                    edge(b, taken)
                }
            }
            Ir.RETURN -> {
                val v = i.inputs[0]
                val dual = duals[v]
                if (g.numResult && ks.isNumeric(kindOf(v))) {
                    load(v, g.dialect.number)
                    returnResult()
                } else if (g.numResult && dual != null) {
                    // the number as it is held; what is none, as such
                    val odd = Label()
                    mv.visitVarInsn(ALOAD, local[v]!!)
                    mv.visitJumpInsn(IFNONNULL, odd)
                    mv.visitVarInsn(DLOAD, dual)
                    returnResult()
                    mv.visitLabel(odd)
                    mv.visitVarInsn(ALOAD, local[v]!!)
                    returnValue()
                } else {
                    load(v, ks.any)
                    returnValue()
                }
            }
            Ir.LEAVE -> {
                val l = Label()
                exits.add(specExit(l, i, loop = true))
                mv.visitJumpInsn(GOTO, l)
            }
            // (its target, where the activation resumes, is entered by the entry dispatch only)
            Ir.SUSPEND -> {
                val l = Label()
                exits.add(Exit(l, i.state!!, counted = false, suspend = i))
                mv.visitJumpInsn(GOTO, l)
            }
            else -> if (!otherTerminator(i)) throw JitBailout("terminator ${g.ops.info(i.op).name}")
        }
    }

    // ------------------------------------------------------------------ the language's

    /**
     * The class of the language's frames: the owner of the frame fields the code reads (`slots`, `pc`), the parameter of
     * its exit methods. The core's [VmFrame] (dev.mooner.neonjs.vm.VmFrame), or the language's subclass, which [entry]
     * casts the frame `run` gets to.
     */
    protected open val frameClass: String get() = VM_FRAME
    private val frameDesc: String get() = "L$frameClass;"

    /** At the start of `run`: the frame in L_FRAME as the language's [frameClass] (`run` takes a VmFrame). */
    protected open fun entry() {}

    /** Pushes the constants of the code unit compiled. */
    protected open fun loadConstants() {
        frame()
        mv.visitMethodInsn(INVOKEVIRTUAL, VM_FRAME, "getUnit", "()$CODE_UNIT_D", false)
        mv.visitFieldInsn(GETFIELD, CODE_UNIT, "constants", CONSTS_D)
    }

    /** Pushes the agent running the frame (as [agentClass]). */
    protected open fun loadAgent() {
        frame()
        mv.visitMethodInsn(INVOKEVIRTUAL, VM_FRAME, "getAgent", "()$VM_AGENT_D", false)
    }

    /** The code of [i], an instruction that is no terminator (nothing for a virtual one, which exits allocate). */
    protected abstract fun inst(i: Inst)

    /**
     * The test of BRANCH [i]: its condition evaluated on the JVM stack, as the int an `IFxx` jump tests; returns that
     * jump's opcode, taken towards [Inst.targets]' first.
     */
    protected abstract fun branch(i: Inst): Int

    /** The index SWITCH [i] goes by, an int on the JVM stack (k: its target k, anything else: its last). */
    protected abstract fun switchIndex(i: Inst)

    /** The code of a terminator but GOTO, BRANCH, SWITCH and RETURN (a throw); false where [i] is none of the language's. */
    protected abstract fun otherTerminator(i: Inst): Boolean

    /** Pushes constant [c] as kind [want]. */
    protected abstract fun pushConst(c: Const, want: Byte)

    /** In an exit method ([em] its emitter): pushes constant [c] as the Object the interpreter holds. */
    protected abstract fun constObject(em: Emit, c: Const)

    /** In an exit method: allocates virtual [v] (ScalarReplacement) from the array of its inputs' values on the stack. */
    protected abstract fun allocateVirtual(em: Emit, v: Inst)

    /**
     * Whether what [v]'s inputs after the first hold may be [v] itself: it is then made of the first alone ([allocateEmpty]:
     * on the stack, the object left there) and given the others one by one ([fillVirtual]: the object, k and the value taken).
     */
    protected open fun holdsItself(v: Inst): Boolean = false
    protected open fun allocateEmpty(em: Emit, v: Inst): Unit = throw IllegalStateException()
    protected open fun fillVirtual(em: Emit, v: Inst): Unit = throw IllegalStateException()

    /**
     * In an exit method: the record of call [site] compiled inlined, at [state] in its body, the record of the call
     * inlined in it in local [inner] (or null), left on the JVM stack: what the language's resumer ([T2Code.resumer])
     * takes. [value] pushes one value as the interpreter holds it, [array] several in an Object[].
     */
    protected abstract fun inlinedRecord(em: Emit, site: InlineSite, state: FrameState, inner: Int, value: (Value) -> Unit, array: (Array<Value>) -> Unit)

    /** In an exit method of the deopt stress mode: leaves for the interpreter, given the frame, pc, values and record. */
    protected abstract fun stressExit(em: Emit)

    /**
     * In a suspension's exit method ([Ir.SUSPEND] [i]), the state written to the frame's slots (registers, then the
     * operand stack) and the frame, the pc it resumes at and the state's size (its sp) on the JVM stack: the language's
     * suspension, [value] pushing its input as the interpreter holds it; leaves what the code returns (the interpreter's
     * SUSPENDED) on the stack.
     */
    protected abstract fun suspendCall(em: Emit, i: Inst, value: (Value) -> Unit)

    /** An emitter of the language's code for exit method [m], its locals from [first] on. */
    protected abstract fun newEmitter(m: MethodVisitor, first: Int): Emit

    /** What the interpreter holds in a register it writes before reading it again (a dead one), as exits pass it. */
    protected abstract val deadValue: Any?

    /** The loop headers the interpreter may enter the code at (on-stack replacement), sorted. */
    protected abstract fun backEdgeTargets(): IntArray

    /** Frame.pc = the statement of [i], before something that can throw or call (stack traces and errors read it). */
    protected fun storePc(i: Inst) {
        if (i.stmt < 0 || i.stmt == storedPc) return
        frame()
        iconst(i.stmt)
        // an inlined body's position: Frame.pc stays at its call
        mv.visitFieldInsn(PUTFIELD, frameClass, if (curSite != null) "inlinePc" else "pc", "I")
        storedPc = i.stmt
        if (lineNumbers) {
            // the JS line as the JVM line number, so profilers attribute samples of this code to the script's lines (an
            // inlined body's: its own code's)
            val line = g.dialect.lineAt(curSite?.code ?: g.code, i.stmt)
            if (line in 1..65535 && line != lastLine) {
                val l = Label()
                mv.visitLabel(l)
                mv.visitLineNumber(line, l)
                lastLine = line
            }
        }
    }

    /** Whether the code gets line numbers ([storePc]); the last one given. */
    private val lineNumbers = LINE_NUMBERS && !g.baselineCode
    private var lastLine = -1

    companion object {
        /** In the state of an exit taken as a loop is entered: what the frame has in the register (VmDeopt.KEEP). */
        private val KEEP = Const(null)
        private val NULL = Const(null)

        /** The class [name] (internal form) implementing CompiledCode with [g]'s code, for class file [version]. */
        /** The first local past those `run` keeps for good and the parameters of the method (Graph.direct). */
        private fun firstLocal(g: Graph) =
            g.method?.let { maxOf(L_REGS, 1 + it.slots) } ?: if (g.direct < 0) L_REGS else maxOf(L_REGS, (if (g.body) 2 else 4) + paramSlots(g.direct, g.numbers))

        /** The locals [n] parameters take, those of [numbers] doubles (then with `odd`). */
        fun paramSlots(n: Int, numbers: Int) = n + Integer.bitCount(numbers) + (if (numbers != 0) 1 else 0)

        private fun paramsDesc(n: Int, numbers: Int) =
            (0 until n).joinToString("") { if (numbers shr it and 1 != 0) "D" else OBJ } + (if (numbers != 0) OBJ else "")

        /**
         * The descriptor of T2Code.direct[n]: the caller's frame, the function, `this`, [n] arguments, those of
         * [numbers] doubles; or, with [num], of T2Code.number[n].
         */
        fun directDesc(n: Int, numbers: Int = 0, num: Boolean = false) =
            "($VM_FRAME_D$OBJ$OBJ" + paramsDesc(n, numbers) + ")" + (if (num) "D" else OBJ)

        fun directName(n: Int, num: Boolean = false) = (if (num) "number" else "direct") + n

        /** The descriptor of a method with [n] parameters whose frame is made already (Graph.body). */
        fun bodyDesc(g: Graph) = "($VM_FRAME_D" + paramsDesc(g.direct, g.numbers) + ")" + (if (g.numResult) "D" else OBJ)

        const val SUPER = "dev/mooner/neonjs/jit/opt/T2Code"

        /** The back edges between two interrupt checks. */
        private const val BUDGET = 4096
        private const val INIT_D = "([Ljava/lang/Object;$CODE_UNIT_D)V"

        /**
         * The class [name] (internal form): a T2Code with [g]'s code, constructed with the graph's data and the code
         * block, for class file [version].
         */
        /**
         * Whether the tier's code (not its baselines, whose classes are shared by their bytes) gets the JS lines as line
         * numbers: `-Dneonjs.jit.lineNumbers=false` leaves them out.
         */
        @JvmField val LINE_NUMBERS = System.getProperty("neonjs.jit.lineNumbers") != "false"

        fun generate(g: Graph, name: String, version: Int): ByteArray = emit(g, name, version).bytes()

        /** Debugging: `-Dneonjs.jit.splitDebug` prints every attempt to split a method (MethodSplitter) and its sizes. */
        private val SPLIT_DEBUG = System.getProperty("neonjs.jit.splitDebug") != null
        /**
         * With an earlier run's counts (SplitProfile), the blocks of a split method that are put apart: those that
         * ran fewer times than the method's most-run block by this factor (`-Dneonjs.jit.splitCold`; 0: none are).
         */
        private val SPLIT_COLD = Integer.getInteger("neonjs.jit.splitCold", 4096)
        /** Testing: of every split method, the blocks moved are those a number of their own picks, all but one in this many. */
        private val SPLIT_COLD_STRESS = Integer.getInteger("neonjs.jit.splitColdStress", 0)
        private val SPLIT_REGIONS = System.getProperty("neonjs.jit.splitDebug") == "regions"

        /**
         * With an earlier run's counts, the bytes of the blocks that ran most that are put together as one region,
         * the core (MethodSplitter.outline), in hundredths of the most bytes a region may have: what moves locals in
         * and out of it comes on top. `-Dneonjs.jit.splitCore`; 0: no core. Only for a dialect whose code gains by it
         * ([hotCode]).
         */
        private val SPLIT_CORE = Integer.getInteger("neonjs.jit.splitCore", 80)
        /** How many cores are tried for a method, each of fewer bytes, before it is split without one. */
        private const val SPLIT_CORE_TRIES = 4
        /** A core is made only of blocks that ran this many hundredths of the times all the method's blocks ran. */
        private val SPLIT_CORE_SHARE = Integer.getInteger("neonjs.jit.splitCoreShare", 50)
        /** Testing: every split method gets a core, of blocks a number of their own picks (`-Dneonjs.jit.splitCoreStress`). */
        private val SPLIT_CORE_STRESS = java.lang.Boolean.getBoolean("neonjs.jit.splitCoreStress")

        /** The code of [g] for class [name] (internal form), generated once: written as it is, or with `run` split. */
        internal fun emit(g: Graph, name: String, version: Int): Emitted {
            // run is made in a tree first, to number its locals by use (renumber), and to split it where it is too large
            val desc = g.method?.desc ?: if (g.direct < 0) "($VM_FRAME_D)$OBJ" else if (g.body) bodyDesc(g) else directDesc(g.direct, g.numbers, g.numResult)
            val mv = MethodNode(ASM9, ACC_PUBLIC or ACC_FINAL, g.codeMethod, desc, null, null)
            mv.visitCode()
            // (the generator is handed a class writer for the dialects' sake: it writes nothing to it)
            val gen = g.dialect.codegen(g, mv, Kinds(g.kindSystem), JitClassWriter(), name)
            gen.emit()
            mv.visitMaxs(0, 0)
            mv.visitEnd()
            renumber(mv, firstLocal(g))
            val source = if (LINE_NUMBERS && !g.baselineCode) g.dialect.sourceNameOf(g.code) else null
            return Emitted(name, version, source, gen.exitMethods, mv, gen.hotCode, "$name ${g.code.name}",
                if (g.direct >= 0 || g.method != null) { cw -> g.dialect.directEntries(g, cw, name) } else null, g.dialect.codeClass,
                { cw, init -> g.dialect.members(g, cw, init, name) })
        }

        /**
         * A class the tier generated, before it is written: [run] and the [exits] it calls, as trees.
         */
        internal class Emitted(
            private val name: String, private val version: Int, private val source: String?,
            private val exits: List<MethodNode>, private var run: MethodNode,
            /** The dialect's form of `run`'s code where its blocks that ran most are put together ([IrCodegen.hotCode]). */
            private val hotCode: HotCode? = null,
            /** What the code is called where the splitting is told of (`-Dneonjs.jit.splitDebug`). */
            private val label: String = name,
            /** Writes the methods a direct entry's class has besides (Graph.direct). */
            private val entries: ((org.objectweb.asm.ClassWriter) -> Unit)? = null,
            /** The class's superclass ([Dialect.codeClass]). */
            private val superName: String = SUPER,
            /** Writes its fields and what its constructor gives them ([Dialect.members]). */
            private val members: (org.objectweb.asm.ClassWriter, MethodVisitor) -> Unit = { _, _ -> },
            /** Writes the class's header and its constructor, where they are not a [T2Code]'s. */
            private val head: ((org.objectweb.asm.ClassWriter) -> Unit)? = null,
        ) {
            /** The regions of the last [split], and the bytes of the largest. */
            @JvmField var regions = 0
            @JvmField var largest = 0

            /** [cw] with the class started: its header and its constructor. */
            private fun <W : org.objectweb.asm.ClassWriter> writer(cw: W): W {
                if (head != null) return cw.also(head)
                cw.visit(version, ACC_PUBLIC or ACC_FINAL or ACC_SUPER, name, null, superName, null)
                source?.let { cw.visitSource(it, null) }
                val init = cw.visitMethod(ACC_PUBLIC, "<init>", INIT_D, null, null)
                init.visitCode()
                init.visitVarInsn(ALOAD, 0)
                init.visitVarInsn(ALOAD, 1)
                init.visitVarInsn(ALOAD, 2)
                init.visitMethodInsn(INVOKESPECIAL, superName, "<init>", INIT_D, false)
                members(cw, init)
                init.visitInsn(RETURN)
                init.visitMaxs(0, 0)
                init.visitEnd()
                return cw
            }

            /** The class with `run` as one method (an org.objectweb.asm.MethodTooLargeException past the JVM's 64 KB). */
            fun bytes(): ByteArray {
                val cw = writer(JitClassWriter())
                for (m in exits) m.accept(cw)
                run.accept(cw)
                entries?.invoke(cw)
                cw.visitEnd()
                return cw.toByteArray()
            }

            /** Why the class cannot be written with `run` as one method, where [size] found that. */
            @JvmField var tooLarge: org.objectweb.asm.MethodTooLargeException? = null

            /**
             * The bytes of `run`'s code where they are more than [limit] (Int.MAX_VALUE: more than a method holds,
             * [tooLarge]), and no more than [limit] where they are not. Found without the class's frames, which take
             * most of the time of writing a large method: the class is not written to learn that it has to be split.
             */
            fun size(limit: Int): Int {
                // (the estimate is never under the size of a method without jumps too far for two bytes)
                val about = estimate()
                if (about <= limit) return about
                val cw = writer(org.objectweb.asm.ClassWriter(0))
                for (m in exits) m.accept(cw)
                run.accept(cw)
                entries?.invoke(cw)
                cw.visitEnd()
                return try {
                    codeLength(cw.toByteArray(), run.name)
                } catch (e: org.objectweb.asm.MethodTooLargeException) {
                    tooLarge = e
                    Int.MAX_VALUE
                }
            }

            /**
             * The bytes of the blocks copied into the ways of a loop's switch before `run` was split (-1: not yet),
             * and `run` as it was before, where some were.
             */
            private var unshared = -1
            private var uncopied: MethodNode? = null

            /** The bytes of `run`'s code, about ([MethodSplitter.estimate]). */
            fun estimate(): Int = MethodSplitter.estimate(run)

            /**
             * The class with `run` split into regions of [target] bytes or so, none of more than [limit]
             * ([MethodSplitter]), nor of [wide] where it has more than 256 locals and stack slots; a JitBailout where
             * the code cannot be split so.
             */
            fun split(target: Int, limit: Int, wide: Int = limit): ByteArray {
                this.wide = wide
                separate(run, L_REGS)
                MethodSplitter.breakBlocks(run)
                // (with what an earlier run counted, SplitProfile: the blocks that ran seldom put at the end; in a
                // run that counts, the blocks made to count. Of `run` as it was generated, which is what has the
                // same blocks in both runs)
                var count: ((Int) -> Long)? = null
                var hot = 1L
                var first: MethodSplitter? = null
                if (SPLIT_COLD_STRESS > 1) {
                    // (testing: blocks taken by their numbers; with a core, counts as different as the numbers are)
                    count = if (SPLIT_CORE_STRESS) { b -> (b * -1640531527 ushr 16).let { if (it % SPLIT_COLD_STRESS == 0) 0L else 1L + it } }
                    else { b -> if ((b * -1640531527 ushr 16) % SPLIT_COLD_STRESS == 0) 1L else 0L }
                    first = MethodSplitter(name, run)
                } else if (dev.mooner.neonjs.jit.SplitProfile.active) {
                    val key = MethodSplitter.keyOf(run, name)
                    if (dev.mooner.neonjs.jit.SplitProfile.counts()) {
                        first = MethodSplitter(name, run)
                        val from = dev.mooner.neonjs.jit.SplitProfile.countingFrom(key, first.blocks)
                        if (from >= 0) first.count(from)
                    } else if (SPLIT_COLD > 0) dev.mooner.neonjs.jit.SplitProfile.of(key)?.let { ran ->
                        // (a method no count was read for is split as it is, with nothing more done for it)
                        first = MethodSplitter(name, run)
                        hot = ran.max() / SPLIT_COLD
                        if (hot > 0 && ran.size == first!!.blocks) count = { ran[it] }
                    }
                }
                val by = count
                if (by != null) {
                    var whole = first!!
                    // With a core where the dialect's code gains by one: the blocks that ran most, as many as come to
                    // a part of a region's bytes; fewer where the region they make comes out too large; then none.
                    var cores = if ((hotCode != null || SPLIT_CORE_STRESS) && SPLIT_CORE > 0) SPLIT_CORE_TRIES else 0
                    // (the core's blocks are taken by the bytes they have in the form they will be in)
                    var sized: MethodSplitter? = null
                    if (hotCode != null && cores > 0) {
                        sized = MethodSplitter(name, copy().also { hotCode.apply(it, null) })
                        if (sized.blocks != whole.blocks) cores = 0
                    }
                    var budget = limit * SPLIT_CORE / 100
                    var last = 0L
                    while (true) {
                        // (after the tries with a core, one without)
                        var at = 0L
                        if (cores-- > 0) {
                            at = (sized ?: whole).coreAt(by, budget, if (SPLIT_CORE_STRESS) 0 else SPLIT_CORE_SHARE)
                            // (the same blocks again would come out the same)
                            while (at != 0L && at == last) {
                                budget = budget * 3 / 4
                                at = (sized ?: whole).coreAt(by, budget, if (SPLIT_CORE_STRESS) 0 else SPLIT_CORE_SHARE)
                            }
                            if (at == 0L) cores = 0
                            last = at
                        }
                        val coreless = at == 0L
                        val was = copy()
                        val layout = whole.outline(by, hot, at)
                        if (layout == null) {
                            if (coreless) break
                            continue
                        }
                        // (the method's code in its other form, but for the blocks that ran seldom: those run as
                        // the JVM's interpreter runs them, where a call is the faster)
                        val changed = if (at > 0) hotCode?.apply(run, layout.cold) ?: 0 else 0
                        if (SPLIT_DEBUG) System.err.println("T2 split $label: ${whole.blocks} blocks, those that ran under $hot times moved" +
                            (if (at > 0) ", those that ran $at times or more the core, $changed places in their other form" else ""))
                        oversize = 0
                        try {
                            return split(layout, target, limit).also {
                                dev.mooner.neonjs.jit.SplitProfile.applied()
                                cored = at > 0
                            }
                        } catch (e: JitBailout) {
                            // (the method as it was)
                            if (SPLIT_DEBUG) System.err.println("T2 split $label: with blocks moved, ${e.message}")
                            run = was
                            uncopied = null
                            unshared = -1
                            whole = MethodSplitter(name, run)
                        }
                        if (coreless) break
                        // a core that came out too large: one of blocks of fewer bytes, by as much as it was too
                        // large and a tenth more (what moves its locals grows with it, not as fast); otherwise by a quarter
                        budget = if (oversize > limit) (budget.toLong() * limit / oversize * 9 / 10).toInt() else budget * 3 / 4
                    }
                }
                return split(null, target, limit)
            }

            /** The most bytes of a region of more than 256 locals and stack slots. */
            private var wide = Int.MAX_VALUE

            /** The bytes of the region the last split failed for, where it failed for one that cannot be cut and is too large. */
            private var oversize = 0

            /** Whether the last [split] made a core. */
            @JvmField var cored = false

            private fun copy(): MethodNode =
                MethodNode(ASM9, run.access, run.name, run.desc, run.signature, run.exceptions?.toTypedArray()).also { run.accept(it) }

            private fun split(layout0: MethodSplitter.Layout?, target: Int, limit: Int): ByteArray {
                var layout = layout0
                var before: MethodSplitter.Layout? = null
                // (once: the blocks the ways of a loop's switch share, copied into each way)
                if (unshared < 0) unshared = MethodSplitter.unshare(run, core = layout?.inCore(run.instructions)) {
                    uncopied = copy().also { c ->
                        if (layout != null) before = layout!!.onto(run.instructions, c.instructions) ?: throw JitBailout("split: a copy of other code")
                    }
                }
                var splitter = MethodSplitter(name, run, layout)
                // (with the copies, code that cannot be cut may be too large for a region; a region for each way of
                // a large switch may be more regions than `run` has room to call; and a region's calls of other
                // regions take more bytes than leaving through `run`: then without each, in that order)
                while (true) {
                    try {
                        return split(splitter, target, limit)
                    } catch (e: JitBailout) {
                        if (SPLIT_DEBUG) System.err.println("T2 split $label: ${e.message}")
                        val plain = uncopied
                        if (plain != null) {
                            run = plain
                            uncopied = null
                            unshared = 0
                            layout = before
                            splitter = MethodSplitter(name, run, layout)
                        } else if (layout?.core != null) throw e
                        // (a core is all of this or nothing: without it the method is split again)
                        else if (splitter.arms) splitter.arms = false else if (splitter.direct) splitter.direct = false else throw e
                    }
                }
            }

            private fun split(splitter: MethodSplitter, target: Int, limit: Int): ByteArray {
                // what moves locals between regions comes on top of the code's own bytes: regions of less than the
                // limit, and one that comes out past it is cut in two, as often as it takes
                var starts = splitter.partition(minOf(target, limit) * 3 / 4)
                var size = 0
                repeat(12) {
                    val s = splitter.split(starts)
                    fun written(cw: org.objectweb.asm.ClassWriter): ByteArray {
                        writer(cw)
                        for (m in s.regions) m.accept(cw)
                        s.run.accept(cw)
                        for (m in exits) m.accept(cw)
                        cw.visitEnd()
                        return cw.toByteArray()
                    }
                    val large = BooleanArray(s.regions.size)
                    // (where one may be too large, the sizes first, without the frames: those take most of the time)
                    val sure = MethodSplitter.estimate(s.run) <= limit && s.regions.all { MethodSplitter.estimate(it) <= minOf(limit, wide) }
                    val bytes = try {
                        written(if (sure) JitClassWriter() else org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS))
                    } catch (e: org.objectweb.asm.MethodTooLargeException) {
                        size = e.codeSize
                        if (!e.methodName.startsWith("r$")) throw JitBailout("split: ${e.methodName} of $size bytes")
                        large[e.methodName.substring(2).toInt()] = true
                        null
                    }
                    if (bytes != null) {
                        val sizes = codeSizes(bytes)
                        if (sizes["run"]!!.bytes > limit) throw JitBailout("split: ${s.regions.size} regions")
                        size = 0
                        var fit = true
                        for ((r, m) in s.regions.withIndex()) sizes[m.name]!!.let {
                            size = maxOf(size, it.bytes)
                            large[r] = it.bytes > limit || it.slots > 256 && it.bytes > wide
                            if (large[r]) fit = false
                        }
                        if (SPLIT_DEBUG) System.err.println("T2 split $label: code ${estimate()} regions ${s.regions.size}" +
                            " bytes ${s.regions.sumOf { sizes[it.name]!!.bytes }} largest $size nums ${s.nums} refs ${s.refs}" +
                            " entries ${s.counts.sumOf { it[0] }} reads ${s.counts.sumOf { it[1] }} exits ${s.counts.sumOf { it[2] }}" +
                            " writes ${s.counts.sumOf { it[3] }} copied ${s.counts.sumOf { it[4] }} calls ${s.counts.sumOf { it[5] }}" +
                            " in ${s.counts.count { it[5] > 0 }} shared blocks copied $unshared")
                        if (SPLIT_REGIONS) for ((r, m) in s.regions.withIndex()) System.err.println("  ${m.name}: bytes ${sizes[m.name]!!.bytes} slots ${sizes[m.name]!!.slots}" +
                            " entries ${s.counts[r][0]} reads ${s.counts[r][1]} exits ${s.counts[r][2]} writes ${s.counts[r][3]}" +
                            " copied ${s.counts[r][4]} calls ${s.counts[r][5]}")
                        if (fit) {
                            regions = s.regions.size
                            largest = size
                            return if (sure) bytes else written(JitClassWriter())
                        }
                    }
                    starts = splitter.halve(starts, large) ?: throw JitBailout("split: a region of $size bytes").also { oversize = size }
                }
                throw JitBailout("split: a region of $size bytes")
            }
        }

        /**
         * Numbers [m]'s locals from [first] on by how often its code uses them, the most used first. Every value of the
         * graph has a local of its own (and every temporary of the code), often hundreds; a local past 255 takes a
         * `wide` instruction of twice the size, and HotSpot and ART leave a method above a size uncompiled (HotSpot
         * past 8,000 bytes). Locals are kept as they are if one is used with two sizes (a double's second half alone).
         */
        internal fun renumber(m: MethodNode, first: Int) {
            val uses = HashMap<Int, Int>()
            val size = HashMap<Int, Int>()
            fun use(v: Int, n: Int): Boolean {
                if (v < first) return true
                uses.merge(v, 1, Int::plus)
                return size.put(v, n).let { it == null || it == n }
            }
            for (insn in m.instructions) {
                val ok = when (insn) {
                    is VarInsnNode -> use(insn.`var`, if (insn.opcode in WIDE_VARS) 2 else 1)
                    is IincInsnNode -> use(insn.`var`, 1)
                    else -> true
                }
                if (!ok) return
            }
            val taken = HashSet<Int>()
            for ((v, n) in size) if (n == 2) taken.add(v + 1)
            if (size.keys.any { it in taken }) return // a double's second half used on its own
            val to = HashMap<Int, Int>()
            var next = first
            for (v in uses.keys.sortedWith(compareByDescending<Int> { uses[it]!! }.thenBy { it })) {
                to[v] = next
                next += size[v]!!
            }
            for (insn in m.instructions) when (insn) {
                is VarInsnNode -> to[insn.`var`]?.let { insn.`var` = it }
                is IincInsnNode -> to[insn.`var`]?.let { insn.`var` = it }
            }
        }

        /**
         * Gives the locals of [m] from [first] on that hold values of several kinds (blockLocals: the values of one block
         * share locals by their size) one local for each kind. A load reads what a store of its kind left, or the JVM's
         * verifier would not take the method; so the code does what it did. The splitter needs it: a local a region
         * hands to another has a home of one kind (MethodSplitter).
         */
        internal fun separate(m: MethodNode, first: Int) {
            fun kind(insn: VarInsnNode) = if (insn.opcode >= ISTORE) insn.opcode - ISTORE else insn.opcode - ILOAD
            val kinds = HashMap<Int, Int>()
            var next = first
            for (insn in m.instructions) when (insn) {
                is VarInsnNode -> {
                    kinds.merge(insn.`var`, 1 shl kind(insn), Int::or)
                    next = maxOf(next, insn.`var` + 2)
                }
                is IincInsnNode -> {
                    kinds.merge(insn.`var`, 1, Int::or)
                    next = maxOf(next, insn.`var` + 2)
                }
            }
            // (a wide value's second half used on its own as well)
            fun wide(v: Int) = (kinds[v] ?: 0) and 0b1010 != 0
            val mixed = kinds.filter { (v, k) -> v >= first && (Integer.bitCount(k) > 1 || wide(v) && kinds.containsKey(v + 1) || wide(v - 1)) }.keys
            if (mixed.isEmpty()) return
            val to = HashMap<Int, Int>()
            fun local(v: Int, k: Int) = if (v !in mixed) v else to.getOrPut(v * 8 + k) { next.also { next += if (k == 1 || k == 3) 2 else 1 } }
            for (insn in m.instructions) when (insn) {
                is VarInsnNode -> insn.`var` = local(insn.`var`, kind(insn))
                is IincInsnNode -> insn.`var` = local(insn.`var`, 0)
            }
            m.maxLocals = maxOf(m.maxLocals, next)
        }

        private val WIDE_VARS = intArrayOf(DLOAD, DSTORE, LLOAD, LSTORE)

        /** The bytes of code of method [method] of class file [bytes] (its first of that name), or -1 without one. */
        internal fun codeLength(bytes: ByteArray, method: String): Int = codeSizes(bytes)[method]?.bytes ?: -1

        /** A method's bytes of code, and the slots its locals and its stack take. */
        internal class CodeSize(@JvmField val bytes: Int, @JvmField val slots: Int)

        /** The sizes of the methods with code of class file [bytes], by name (the first's of a name). */
        internal fun codeSizes(bytes: ByteArray): Map<String, CodeSize> {
            val sizes = HashMap<String, CodeSize>()
            val r = org.objectweb.asm.ClassReader(bytes)
            val buf = CharArray(r.maxStringLength)
            var p = r.header + 6
            p += 2 + 2 * r.readUnsignedShort(p) // interfaces
            var q = p + 2
            repeat(r.readUnsignedShort(p)) { // fields
                var attrs = r.readUnsignedShort(q + 6)
                q += 8
                while (attrs-- > 0) q += 6 + r.readInt(q + 2)
            }
            val methods = r.readUnsignedShort(q)
            q += 2
            repeat(methods) {
                val name = r.readUTF8(q + 2, buf)
                var attrs = r.readUnsignedShort(q + 6)
                q += 8
                while (attrs-- > 0) {
                    // Code: max_stack, max_locals, code_length
                    if (r.readUTF8(q, buf) == "Code") {
                        sizes.putIfAbsent(name, CodeSize(r.readInt(q + 10), r.readUnsignedShort(q + 6) + r.readUnsignedShort(q + 8)))
                    }
                    q += 6 + r.readInt(q + 2)
                }
            }
            return sizes
        }
    }
}
