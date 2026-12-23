package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.jit.JitBailout
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.IincInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.LookupSwitchInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.MultiANewArrayInsnNode
import org.objectweb.asm.tree.TableSwitchInsnNode
import org.objectweb.asm.tree.TryCatchBlockNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import org.objectweb.asm.tree.analysis.BasicInterpreter
import org.objectweb.asm.tree.analysis.BasicValue
import org.objectweb.asm.tree.analysis.Frame
import java.util.BitSet

/**
 * Splits the `run` method of a class the tier generated into methods a JVM compiles. A JVM method holds 64 KB of code
 * at most, and HotSpot compiles none of more than 8,000 bytes (T2.MAX_CODE): a function whose code is past that would
 * not be compiled at all, whatever its language.
 *
 * The code is cut into regions, each a run of consecutive basic blocks and a private method of the same class,
 * `int r$k(long[] nums, Object[] refs, int entry)`. `run` becomes a loop that calls the region the last one named:
 * a region returns `region << 16 | entry` for where the code goes on, or -1 once the function's result is in
 * `refs[0]`. A region keeps the method's locals as its own JVM locals. Leaving for another region, it writes into the
 * two arrays (the home of each such local: numbers as their bits in `nums`, references in `refs`) the locals its code
 * may have assigned on the way from its entry to the block it leaves from, and that a block that block leaves for
 * reads ([dirty]); an entry reads from them what the region's code uses from there on before assigning it. So a loop
 * that fits a region runs in it without touching the arrays, which is what the cuts are chosen for.
 *
 * Why the arrays hold the right values: where the code crosses to a block, the home of every local live there is
 * current. A local the region assigned is written on the way out; one it did not assign, and that is live at the
 * target, was live where the region was entered, with nothing between to change it.
 *
 * It works on the bytecode alone, for any dialect's code: what it has to know of the method it finds out itself.
 * - [Flow]: the basic blocks and the locals live at each.
 * - [analyze]: the type of each live local where each block starts, as the JVM's verifier has it (a reference read
 *   back from `refs` is cast to it, and the verifier accepts the region as it did the method), and the height of the
 *   operand stack there. Only a block that starts with an empty stack starts a region; a jump that carries values on
 *   the stack keeps its source and target in one region.
 * - An exception handler in another region than the code it covers is entered through `refs[0]`, as a return is left.
 * - A block that ends the method and is only jumped to (an exit to the interpreter, a trap) is copied into each
 *   region that jumps to it: leaving compiled code costs no round through the arrays.
 * - A loop that fits no region (an interpreter's: a switch with an arm per instruction) is cut at the ways of its
 *   switch ([partition]), and the region it starts in calls the regions of its arms itself, not through `run`
 *   ([region]). Before that, the few small blocks every arm ends in are copied into each arm ([unshare]): they
 *   would be a region between each arm and the switch, entered and left on every turn of the loop.
 *
 * Whatever it cannot split is a [JitBailout]: the function keeps the code it had.
 */
internal class MethodSplitter(private val owner: String, private val m: MethodNode, layout: Layout? = null) {
    /**
     * How a method's blocks were moved ([outline]): the place each block had before, by its first instruction; the
     * first instruction of the blocks that were put at the end; and, where the blocks that ran most were put together
     * (the core), the first instruction of the first of them and of the block after the last ([coreEnd] null: none
     * follows).
     */
    class Layout(
        @JvmField val rank: java.util.IdentityHashMap<AbstractInsnNode, Int>, @JvmField val cold: AbstractInsnNode?,
        @JvmField val core: AbstractInsnNode? = null, @JvmField val coreEnd: AbstractInsnNode? = null,
    ) {
        /** This of [to], a copy of the code this is of ([from]: the same instructions in the same order); null if it is not one. */
        fun onto(from: InsnList, to: InsnList): Layout? {
            if (from.size() != to.size()) return null
            val a = from.toArray()
            val b = to.toArray()
            val places = java.util.IdentityHashMap<AbstractInsnNode, Int>()
            var first: AbstractInsnNode? = null
            var coreFirst: AbstractInsnNode? = null
            var coreLast: AbstractInsnNode? = null
            for (i in a.indices) {
                rank[a[i]]?.let { places[b[i]] = it }
                if (a[i] === cold) first = b[i]
                if (a[i] === core) coreFirst = b[i]
                if (a[i] === coreEnd) coreLast = b[i]
            }
            return Layout(places, first, coreFirst, coreLast)
        }

        /** The instructions of the core, as they lie in [list] (null: there is no core). */
        fun inCore(list: InsnList): Set<AbstractInsnNode>? {
            var insn: AbstractInsnNode? = core ?: return null
            if (list.indexOf(insn) < 0) return null
            val set = HashSet<AbstractInsnNode>()
            while (insn != null && insn !== coreEnd) {
                set.add(insn)
                insn = insn.next
            }
            return set
        }
    }

    /** The method split: the new `run`, the regions, and the sizes of the two arrays an activation allocates. */
    class Split(@JvmField val run: MethodNode, @JvmField val regions: List<MethodNode>, @JvmField val nums: Int, @JvmField val refs: Int) {
        /** Per region: its entries, the locals they read, its exits (handlers included), the locals they write, the blocks copied into it, the exits that call a region. */
        @JvmField val counts = ArrayList<IntArray>()
    }

    private val list: InsnList = m.instructions
    private val flow = Flow(list, m.tryCatchBlocks, emptyList())
    private val code = flow.code
    private val nb = flow.nb

    /** Per block: the types of the locals live at its start (in the order of [Flow.liveIn]'s bits) and of the stack; null: not reached. */
    private val inLocals = arrayOfNulls<Array<BasicValue>>(nb)
    private val inStack = arrayOfNulls<Array<BasicValue>>(nb)

    /** Per block: the estimated bytes of its code; whether a region may start there; whether it is copied into the regions that jump to it. */
    private val size = IntArray(nb)
    private val cut = BooleanArray(nb)
    private val tail = BooleanArray(nb)
    /** The locals whose slot holds values of two kinds in the method: none may be one a region writes back on its way out. */
    private val mixed = BitSet()
    /** The real instructions of reached blocks before each block (try ranges that hold none are left out). */
    private val realBefore = IntArray(nb + 1)
    /** The bytes of the blocks before each block that are in regions (not [tail]). */
    private val before = IntArray(nb + 1)

    /** The homes of locals: the index in `nums` or in `refs` (0 is the result's and a thrown exception's), -1 without one. */
    private val numHome: IntArray
    private val refHome: IntArray
    private var nums = 0
    private var refs = 1
    private val counts = ArrayList<IntArray>()
    /** Whether a region may call another ([region]); not where that made a region too large to be one. */
    var direct = CALLS
    /** Whether the ways of a switch too large for a region are regions each ([partition]); not where that made too many regions. */
    var arms = ARM_REGIONS

    /** The region of each block ([split]; -1: a tail's, copied where it is jumped to). */
    private var regionOf = IntArray(0)
    /** The blocks of a jump alone that no code reaches once the jumps of other regions pass them by ([aim]). */
    private var dead = BooleanArray(0)

    /**
     * Per block: its place among the blocks as the method was written (twice its number; blocks moved by [outline]
     * keep the place they had). A jump is one back, the turn of a loop, by these places as well as by where the
     * blocks lie now. And the first of the blocks put at the end, which run seldom ([nb]: none were).
     */
    private val rank = IntArray(nb) { it * 2 }
    private var coldFrom = nb
    /**
     * The core ([outline]): the blocks that ran most, put together after the first block, from [coreFrom] until
     * [coreTo] ([nb]: there is none). They are one region ([partition]), [coreRegion], and it alone calls others
     * ([split], [region]).
     */
    private var coreFrom = nb
    private var coreTo = nb
    private var coreRegion = -1
    /**
     * With a core ([split]): the locals the core's code assigns; and per block another region is entered at, what
     * its code can do from there: the blocks of other regions it can leave for, the locals it assigns, and the
     * locals it names (those of the tails copied into it too). From that entry, not the region's from any: the core
     * goes on at those blocks itself, and a way its code has that the method's has not would read locals no code
     * before it gave a value; and what the core moves around a call is what the code called can touch.
     */
    private var coreAssigned = BitSet()
    private var leavesFrom = HashMap<Int, java.util.TreeSet<Int>>()
    private var assignedFrom = HashMap<Int, BitSet>()
    private var mentionsFrom = HashMap<Int, BitSet>()
    /** Per region: whether it is of blocks put at the end ([split]): no region calls it. */
    private var coldRegion = BooleanArray(0)

    /** The blocks of the method. */
    val blocks: Int get() = nb

    init {
        if (m.desc != "(${dev.mooner.neonjs.jit.VM_FRAME_D})Ljava/lang/Object;" || m.access and ACC_STATIC != 0) throw JitBailout("split: not a run method")
        numHome = IntArray(flow.nLocals) { -1 }
        refHome = IntArray(flow.nLocals) { -1 }
        analyze()
        classify()
        if (layout != null) {
            var prev = 0
            for (b in 0 until nb) {
                // (the block's first instruction then, which a label put before it since leaves second)
                var had: Int? = null
                var i = flow.start[b]
                while (had == null && i < flow.start[b + 1]) {
                    had = layout.rank[code[i]]
                    if (had != null && code[i] === layout.cold) coldFrom = b
                    if (had != null && code[i] === layout.core) coreFrom = b
                    if (had != null && code[i] === layout.coreEnd) coreTo = b
                    i++
                }
                // (a block made since, a jump alone or a copy: just after the block it follows)
                rank[b] = if (had != null) had * 2 else prev + 1
                prev = rank[b]
            }
        }
    }

    /**
     * Moves the blocks that ran fewer than [hot] times, by [count] (of each block's number), to the end of the
     * method, in the order they had: what runs often then lies together and is cut into regions without what does
     * not, so that an entry reads and a way out writes the locals of the code that runs, and a turn of a loop passes
     * through fewer regions. A block that went on into one that is no longer next jumps there. Blocks entered or
     * left with values on the stack stay, and a method with exception handlers is left as it is (a range is of the
     * blocks between two places). The method's blocks are other blocks afterwards: this splitter is of no use, and
     * a new one takes what this returns (null: nothing was moved, and the method is as it was).
     *
     * With [coreAt] (not 0), the blocks that ran that many times or more are moved too, to follow the method's first
     * block, in the order they had: the core, which is one region ([partition]) that keeps its locals while it calls
     * the regions around it ([region]). Most of what runs is then one method of the JVM's, compiled as one.
     */
    fun outline(count: (Int) -> Long, hot: Long, coreAt: Long = 0L): Layout? {
        if (m.tryCatchBlocks.isNotEmpty() || !m.localVariables.isNullOrEmpty()) return null
        val ran = ran(count)
        // (0: the block stays; 1: the core; 2: the end)
        val kind = IntArray(nb)
        var moved = 0
        for (b in 1 until nb) {
            if (!reached(b)) continue
            val to = if (coreAt > 0 && ran[b] >= coreAt) 1 else if (ran[b] < hot) 2 else 0
            if (to == 0 || !movable(b)) continue
            kind[b] = to
            moved++
        }
        if (moved == 0) return null
        val order = IntArray(nb)
        var n = 1
        for (b in 1 until nb) if (kind[b] == 1) order[n++] = b
        val coreEnd = n
        for (b in 1 until nb) if (kind[b] == 0) order[n++] = b
        val coldAt = n
        for (b in 1 until nb) if (kind[b] == 2) order[n++] = b
        val made = HashMap<Int, LabelNode>()
        fun head(b: Int): LabelNode = code[flow.start[b]] as? LabelNode ?: made.getOrPut(b) { LabelNode() }
        fun parted(i: Int): Boolean = order[i].let { b -> b + 1 < nb && flow.falls[b] && (i + 1 == nb || order[i + 1] != b + 1) }
        for (i in 0 until nb) if (parted(i)) head(order[i] + 1)
        val places = java.util.IdentityHashMap<AbstractInsnNode, Int>()
        val out = ArrayList<AbstractInsnNode>(code.size + 2 * moved)
        var first: AbstractInsnNode? = null
        var coreFirst: AbstractInsnNode? = null
        var coreLast: AbstractInsnNode? = null
        for (i in 0 until nb) {
            val b = order[i]
            val at = out.size
            made[b]?.let { out.add(it) }
            for (q in flow.start[b] until flow.start[b + 1]) out.add(code[q])
            if (out.size > at) {
                places[out[at]] = b
                if (i >= coldAt && first == null) first = out[at]
                if (coreEnd > 1 && i >= 1 && coreFirst == null) coreFirst = out[at]
                if (coreEnd > 1 && i >= coreEnd && coreLast == null) coreLast = out[at]
            }
            if (parted(i)) out.add(JumpInsnNode(GOTO, head(b + 1)))
        }
        // (each taken out by itself: a list cleared leaves its instructions tied to one another)
        for (insn in code) list.remove(insn)
        for (insn in out) list.add(insn)
        return Layout(places, first, coreFirst, coreLast)
    }

    /** The times each block ran, by [count]: a block of labels alone as often as the block it goes on into. */
    private fun ran(count: (Int) -> Long): LongArray {
        val ran = LongArray(nb)
        for (b in nb - 1 downTo 0) ran[b] = if (flow.last[b] < 0 && flow.falls[b] && b + 1 < nb) ran[b + 1] else count(b)
        return ran
    }

    /** Whether [outline] may move block [b]: one entered and left with nothing on the stack. */
    private fun movable(b: Int) = inStack[b]!!.isEmpty() && flow.succs[b].none { reached(it) && inStack[it]!!.isNotEmpty() }

    /**
     * The count from which the blocks that ran most, by [count], come to no more than [budget] bytes together: the
     * blocks [outline] makes the core of. 0 where there are none, or where they ran fewer than [share] hundredths of
     * the times all the blocks ran: a method whose time is not in a few of its blocks gains nothing by a core, which
     * moves every local it holds each time it is entered or left for good.
     */
    fun coreAt(count: (Int) -> Long, budget: Int, share: Int): Long {
        val ran = ran(count)
        val blocks = (1 until nb).filter { reached(it) && flow.last[it] >= 0 && ran[it] > 0 && movable(it) }.sortedByDescending { ran[it] }
        var bytes = 0
        var at = 0L
        var k = 0
        while (k < blocks.size) {
            // (the blocks of one count together, or none of them)
            var j = k
            var more = 0
            while (j < blocks.size && ran[blocks[j]] == ran[blocks[k]]) more += size[blocks[j++]]
            if (bytes + more > budget) break
            bytes += more
            at = ran[blocks[k]]
            k = j
        }
        if (at == 0L) return 0L
        var all = 0.0
        var core = 0.0
        for (b in 1 until nb) if (reached(b) && flow.last[b] >= 0) {
            all += ran[b]
            if (ran[b] >= at && movable(b)) core += ran[b]
        }
        return if (core * 100 < all * share) 0L else at
    }

    /**
     * Makes each block count the times it runs (SplitProfile.tick, as the block's number from [first] on): for a
     * later run's [outline]. A block of labels alone counts nothing. This splitter is of no use afterwards.
     */
    fun count(first: Int) {
        for (b in 0 until nb) {
            if (flow.last[b] < 0) continue
            var at = flow.start[b]
            while (code[at].opcode < 0) at++
            val tick = InsnList()
            push(tick, first + b)
            tick.add(MethodInsnNode(INVOKESTATIC, "dev/mooner/neonjs/jit/SplitProfile", "tick", "(I)V", false))
            list.insertBefore(code[at], tick)
        }
    }

    private fun reached(b: Int) = inLocals[b] != null
    private fun blockOf(l: LabelNode) = flow.blockOf[list.indexOf(l)]

    // ------------------------------------------------------------------ types

    /** A `new` object before its constructor ran (the verifier's uninitialized type): one value per instruction. */
    private class Fresh(type: Type) : BasicValue(type) {
        override fun equals(other: Any?) = this === other
        override fun hashCode() = System.identityHashCode(this)
    }

    /** The verifier's types, as far as a local read back from an array needs them: references by their class. */
    private class Types : BasicInterpreter(ASM9) {
        override fun newValue(type: Type?): BasicValue? = when (type?.sort) {
            Type.OBJECT, Type.ARRAY -> BasicValue(type)
            else -> super.newValue(type)
        }

        private val fresh = java.util.IdentityHashMap<AbstractInsnNode, Fresh>()

        override fun newOperation(insn: AbstractInsnNode): BasicValue? =
            if (insn.opcode == NEW) fresh.getOrPut(insn) { Fresh(Type.getObjectType((insn as TypeInsnNode).desc)) } else super.newOperation(insn)

        override fun binaryOperation(insn: AbstractInsnNode, value1: BasicValue, value2: BasicValue): BasicValue? {
            if (insn.opcode != AALOAD) return super.binaryOperation(insn, value1, value2)
            val t = value1.type
            return when {
                t == null -> BasicValue.REFERENCE_VALUE
                t == NULL_TYPE -> value1
                t.sort == Type.ARRAY -> newValue(Type.getType(t.descriptor.substring(1)))
                else -> BasicValue.REFERENCE_VALUE
            }
        }

        override fun merge(value1: BasicValue, value2: BasicValue): BasicValue = join(value1, value2)
    }

    /**
     * The flow of types over the blocks. A block's state holds its live locals only (a method of thousands of locals has
     * few live at a time), and one frame is worked on throughout: what it holds of other locals is left over from
     * another block and never read, since a local read is live.
     */
    private fun analyze() {
        val interp = Types()
        val frame = Frame<BasicValue>(flow.nLocals, MAX_STACK)
        for (v in 0 until flow.nLocals) frame.setLocal(v, BasicValue.UNINITIALIZED_VALUE)
        val init = arrayOfNulls<BasicValue>(flow.nLocals)
        init[0] = BasicValue(Type.getObjectType(owner))
        var p = 1
        for (t in Type.getArgumentTypes(m.desc)) {
            init[p] = interp.newValue(t)
            p += t.size
        }
        inLocals[0] = each(flow.liveIn[0]) { v -> init[v] ?: BasicValue.UNINITIALIZED_VALUE }
        inStack[0] = NO_VALUES
        val dirty = BitSet(nb)
        dirty.set(0)
        var freshLocals = false

        fun merge(s: Int, exception: BasicValue?) {
            val live = flow.liveIn[s]
            val old = inLocals[s]
            if (old == null) {
                inLocals[s] = each(live) { v -> frame.getLocal(v) }
                inStack[s] = if (exception != null) arrayOf(exception) else Array(frame.stackSize) { frame.getStack(it) }
                dirty.set(s)
                return
            }
            var changed = false
            var k = 0
            var v = live.nextSetBit(0)
            while (v >= 0) {
                val j = join(old[k], frame.getLocal(v))
                if (j != old[k]) {
                    old[k] = j
                    changed = true
                }
                k++
                v = live.nextSetBit(v + 1)
            }
            val st = inStack[s]!!
            if (st.size != (if (exception != null) 1 else frame.stackSize)) throw JitBailout("split: two stack heights at a label")
            for (i in st.indices) {
                val j = join(st[i], exception ?: frame.getStack(i))
                if (j != st[i]) {
                    st[i] = j
                    changed = true
                }
            }
            if (changed) dirty.set(s)
        }

        fun toHandlers(hs: IntArray) {
            for (ti in hs) {
                val t = m.tryCatchBlocks[ti]
                merge(blockOf(t.handler), BasicValue(Type.getObjectType(t.type ?: "java/lang/Throwable")))
            }
        }

        while (true) {
            val b = dirty.nextSetBit(0)
            if (b < 0) break
            dirty.clear(b)
            val live = flow.liveIn[b]
            val vals = inLocals[b]!!
            var k = 0
            var v = live.nextSetBit(0)
            while (v >= 0) {
                frame.setLocal(v, vals[k++])
                v = live.nextSetBit(v + 1)
            }
            frame.clearStack()
            for (s in inStack[b]!!) frame.push(s)
            val hs = flow.handlers[b]
            // (an exception leaves from any instruction of a range: the handler gets the locals as each leaves them)
            if (hs.isNotEmpty()) toHandlers(hs)
            for (i in flow.start[b] until flow.start[b + 1]) {
                val insn = code[i]
                if (insn.opcode < 0) continue
                var made: BasicValue? = null
                if (insn.opcode == INVOKESPECIAL && (insn as MethodInsnNode).name == "<init>") {
                    val at = frame.stackSize - Type.getArgumentTypes(insn.desc).size - 1
                    if (at >= 0) made = frame.getStack(at)
                }
                try {
                    frame.execute(insn, interp)
                } catch (e: Exception) {
                    throw JitBailout("split: ${e.javaClass.simpleName} at instruction $i (${e.message})")
                }
                if (made is Fresh) {
                    // the constructor ran: the object, wherever it is held
                    val done = BasicValue(made.type)
                    for (j in 0 until frame.stackSize) if (frame.getStack(j) === made) frame.setStack(j, done)
                    if (freshLocals) for (j in 0 until flow.nLocals) if (frame.getLocal(j) === made) frame.setLocal(j, done)
                }
                if (insn is VarInsnNode && insn.opcode == ASTORE && frame.getLocal(insn.`var`) is Fresh) freshLocals = true
                if (hs.isNotEmpty() && (insn is IincInsnNode || insn is VarInsnNode && insn.opcode >= ISTORE)) toHandlers(hs)
            }
            for (s in flow.succs[b]) merge(s, null)
        }
    }

    private inline fun each(live: BitSet, value: (Int) -> BasicValue): Array<BasicValue> {
        val out = arrayOfNulls<BasicValue>(live.cardinality())
        var k = 0
        var v = live.nextSetBit(0)
        while (v >= 0) {
            out[k++] = value(v)
            v = live.nextSetBit(v + 1)
        }
        @Suppress("UNCHECKED_CAST")
        return out as Array<BasicValue>
    }

    // ------------------------------------------------------------------ where to cut

    private fun classify() {
        // slots the code uses for values of two kinds (or a wide value's second half on its own)
        val kind = IntArray(flow.nLocals + 1) { -1 }
        for (insn in code) {
            val v: Int
            val k: Int
            when (insn) {
                is VarInsnNode -> {
                    v = insn.`var`
                    k = (if (insn.opcode >= ISTORE) insn.opcode - ISTORE else insn.opcode - ILOAD)
                }
                is IincInsnNode -> {
                    v = insn.`var`
                    k = 0
                }
                else -> continue
            }
            if (kind[v] >= 0 && kind[v] != k) mixed.set(v)
            kind[v] = k
        }
        // (1 and 3: long and double)
        for (v in 0 until flow.nLocals) if ((kind[v] == 1 || kind[v] == 3) && kind[v + 1] >= 0) {
            mixed.set(v)
            mixed.set(v + 1)
        }
        val handler = BooleanArray(nb)
        for (t in m.tryCatchBlocks) handler[blockOf(t.handler)] = true
        // a jump or a fall that carries values on the stack: no cut between its ends
        val held = IntArray(nb + 2)
        val jumpedTo = BooleanArray(nb)
        val fallenInto = BooleanArray(nb)
        for (b in 0 until nb) {
            var n = 0
            var real = 0
            for (i in flow.start[b] until flow.start[b + 1]) {
                n += sizeOf(code[i])
                if (code[i].opcode >= 0) real++
            }
            size[b] = if (reached(b)) n else 0
            realBefore[b + 1] = realBefore[b] + if (reached(b)) real else 0
            if (!reached(b)) continue
            for (s in flow.succs[b]) {
                if (flow.falls[b] && s == b + 1) fallenInto[s] = true else jumpedTo[s] = true
                if (inStack[s]!!.isNotEmpty()) {
                    held[minOf(b, s) + 1]++
                    held[maxOf(b, s) + 1]--
                }
            }
            // (a conditional jump to the next block both falls and jumps)
            val last = flow.last[b]
            if (last >= 0 && code[last] is JumpInsnNode && blockOf((code[last] as JumpInsnNode).label) == b + 1) jumpedTo[b + 1] = true
        }
        var depth = 0
        for (b in 0 until nb) {
            depth += held[b]
            cut[b] = b > 0 && reached(b) && inStack[b]!!.isEmpty() && depth == 0 && !handler[b]
            tail[b] = b > 0 && reached(b) && inStack[b]!!.isEmpty() && !handler[b] && flow.succs[b].isEmpty() && !flow.falls[b] &&
                jumpedTo[b] && !fallenInto[b] && flow.handlers[b].isEmpty() && code[flow.start[b]] is LabelNode && size[b] <= MAX_TAIL
            before[b + 1] = before[b] + if (tail[b]) 0 else size[b]
        }
    }

    /**
     * The regions as the first block of each (and [nb] last), for regions of about [budget] bytes: as much as fits,
     * ending where the fewest loops that fit a region are cut (the last such place).
     */
    fun partition(budget: Int): IntArray {
        // loops that fit: a jump back to a block, and what lies between
        val inLoop = IntArray(nb + 2)
        for (b in 0 until nb) if (reached(b)) for (s in flow.succs[b]) if (s <= b && rank[s] <= rank[b] && before[b + 1] - before[s] <= budget) {
            inLoop[s + 1]++
            inLoop[b + 1]--
        }
        for (b in 1..nb) inLoop[b] += inLoop[b - 1]
        // A switch whose ways do not fit a region with it (an interpreter's, in its loop: an arm per instruction):
        // each way starts a region, and so does the loop the switch is in and what follows the switch. The region
        // of the loop's start and the switch then holds no arm and calls each (region): a turn of the loop moves
        // the locals its one arm uses and no others, and a small arm is a method small enough for the JVM's
        // compiler to put where it is called.
        val forced = BooleanArray(nb + 1)
        if (arms) for (b in 0 until nb) {
            if (!reached(b) || tail[b] || flow.last[b] < 0) continue
            val last = code[flow.last[b]]
            if (last !is TableSwitchInsnNode && last !is LookupSwitchInsnNode) continue
            // (a way of the switch is where its jump ends up: an edge's block, of a jump alone, is none)
            var lo = b
            var hi = b
            var ways = 0
            for (s in flow.succs[b]) if (!tail[s]) {
                val t = through(s)
                if (tail[t]) continue
                lo = minOf(lo, t)
                hi = maxOf(hi, t)
                ways++
            }
            if (ways < ARMS || before[hi + 1] - before[lo] <= budget) continue
            for (s in flow.succs[b]) if (!tail[s]) through(s).let { if (!tail[it] && cut[it]) forced[it] = true }
            // what follows the switch and the blocks of its edges
            var e = b + 1
            while (e < nb && e in flow.succs[b] && through(e) != e) e++
            if (e < nb && cut[e]) forced[e] = true
            // the innermost loop around the switch: the last block before it that a block after it jumps back to
            var head = -1
            for (x in b until nb) if (reached(x)) for (s in flow.succs[x]) if (s <= b && rank[s] <= rank[x] && s > head) head = s
            if (head > 0 && cut[head]) forced[head] = true
        }
        // (the blocks that run seldom start regions of their own)
        for (b in coldFrom until nb) if (cut[b] && !tail[b]) {
            forced[b] = true
            break
        }
        // (the core is one region, whatever it holds: the code generator tries a smaller one where it is too large)
        var coreEnd = coreTo
        while (coreEnd < nb && tail[coreEnd]) coreEnd++
        if (coreFrom < nb) {
            // (blocks no code reaches may lie between the core and the next region)
            var next = coreEnd
            while (next < nb && !reached(next)) next++
            if (!cut[coreFrom] || tail[coreFrom] || next < nb && !cut[next]) throw JitBailout("split: the core cannot be a region")
            for (b in coreFrom + 1 until coreEnd) forced[b] = false
            forced[coreFrom] = true
            if (coreEnd < nb) forced[coreEnd] = true
        }
        val starts = ArrayList<Int>()
        val seen = IntArray(nb) { -1 }
        var from = 0
        while (from < nb) {
            starts.add(from)
            if (from == coreFrom) {
                from = coreEnd
                continue
            }
            var acc = 0
            var best = -1
            var c = from
            while (true) {
                if (!tail[c]) {
                    acc += size[c]
                    for (s in flow.succs[c]) if (tail[s] && seen[s] != from && reached(c)) {
                        seen[s] = from
                        acc += size[s]
                    }
                }
                c++
                if (c == nb) {
                    if (acc <= budget || best < 0) best = nb
                    break
                }
                if (forced[c] && !tail[c]) {
                    best = c
                    break
                }
                if (acc > budget && best >= 0) break
                if (cut[c] && !tail[c] && (best < 0 || inLoop[c] <= inLoop[best])) best = c
                if (acc > budget && best >= 0) break
            }
            // (tails between regions belong to neither: the next region starts at the first block that is none)
            from = best
        }
        starts.add(nb)
        return starts.toIntArray()
    }

    /** Where a jump to block [s] ends up: past the blocks that are a jump alone (an edge of the graph with nothing to copy). */
    private fun through(s: Int): Int {
        var t = s
        repeat(4) {
            if (!jumpAlone(t)) return t
            t = flow.succs[t][0]
        }
        return t
    }

    /** Whether block [t] is a jump and nothing else. */
    private fun jumpAlone(t: Int): Boolean {
        val l = flow.last[t]
        if (l < 0 || code[l].opcode != GOTO || tail[t] || !reached(t)) return false
        for (i in flow.start[t] until l) if (code[i].opcode >= 0) return false
        return true
    }

    /**
     * Where the code of region [r] goes on when it jumps to block [s]: a block of another region that is a jump alone
     * is passed by ([through]), or going there would be a region entered, and a call where regions call regions, for
     * a jump. (The locals live at such a block are those live where its jump goes.) Not where its jump goes to a
     * tail: that is copied into the block's region, once, and would be into every region that jumps to the block.
     */
    private fun aim(r: Int, s: Int): Int {
        if (tail[s] || regionOf[s] == r) return s
        var t = s
        repeat(4) {
            if (!jumpAlone(t)) return t
            val n = flow.succs[t][0]
            if (tail[n]) return t
            t = n
        }
        return t
    }

    /** [aim] for the label of a jump: the label to jump to in its place. */
    private fun aim(r: Int, label: LabelNode): LabelNode {
        var l = label
        var t = blockOf(l)
        if (tail[t] || regionOf[t] == r) return l
        repeat(4) {
            if (!jumpAlone(t)) return l
            val n = (code[flow.last[t]] as JumpInsnNode).label
            if (tail[blockOf(n)]) return l
            l = n
            t = blockOf(l)
        }
        return l
    }

    /**
     * [starts] with each region of [large] cut in two, as near the middle of its code as a region may start; null
     * where one of them cannot be cut.
     */
    fun halve(starts: IntArray, large: BooleanArray): IntArray? {
        val out = ArrayList<Int>()
        for (r in 0 until starts.size - 1) {
            out.add(starts[r])
            if (!large[r]) continue
            if (starts[r] == coreFrom) return null
            val mid = (before[starts[r]] + before[starts[r + 1]]) / 2
            var best = -1
            for (c in starts[r] + 1 until starts[r + 1]) {
                if (cut[c] && !tail[c] && before[c] > before[starts[r]] && (best < 0 || Math.abs(before[c] - mid) < Math.abs(before[best] - mid))) best = c
            }
            if (best < 0) return null
            out.add(best)
        }
        out.add(nb)
        return out.toIntArray()
    }

    // ------------------------------------------------------------------ the regions

    /** The method split into the regions that start at the blocks of [starts] ([partition]). */
    fun split(starts: IntArray): Split {
        java.util.Arrays.fill(numHome, -1)
        java.util.Arrays.fill(refHome, -1)
        nums = 0
        refs = 1
        counts.clear()
        val nr = starts.size - 1
        if (nr > 0x7FFF) throw JitBailout("split: $nr regions")
        val regionOf = IntArray(nb) { -1 }
        for (r in 0 until nr) for (b in starts[r] until starts[r + 1]) if (!tail[b]) regionOf[b] = r
        this.regionOf = regionOf
        // blocks of a jump alone that only other regions' code jumped to: every such jump passes them by (aim)
        val dead = BooleanArray(nb)
        this.dead = dead
        while (true) {
            val aimed = BooleanArray(nb)
            aimed[0] = true
            for (b in 0 until nb) {
                if (!reached(b) || tail[b] || dead[b]) continue
                for (s in flow.succs[b]) aimed[aim(regionOf[b], s)] = true
                for (ti in flow.handlers[b]) aimed[blockOf(m.tryCatchBlocks[ti].handler)] = true
            }
            var changed = false
            for (b in 0 until nb) if (!aimed[b] && !dead[b] && jumpAlone(b)) {
                dead[b] = true
                changed = true
            }
            if (!changed) break
        }
        // where each region is entered: the method's start, and every block another region's code goes on at
        val entries = Array(nr) { java.util.TreeSet<Int>() }
        entries[0].add(0)
        val withCore = coreFrom < nb
        for (b in 0 until nb) {
            if (!reached(b) || tail[b] || dead[b]) continue
            val r = regionOf[b]
            for (s0 in flow.succs[b]) {
                val s = aim(r, s0)
                if (tail[s] || regionOf[s] == r) continue
                if (inStack[s]!!.isNotEmpty()) throw JitBailout("split: a region entered with values on the stack")
                entries[regionOf[s]].add(s)
            }
            for (ti in flow.handlers[b]) {
                val h = blockOf(m.tryCatchBlocks[ti].handler)
                if (regionOf[h] != r) entries[regionOf[h]].add(h)
            }
        }
        val entryIndex = IntArray(nb) { -1 }
        for (r in 0 until nr) {
            if (entries[r].size > 0xFFFF) throw JitBailout("split: ${entries[r].size} entries")
            for ((k, b) in entries[r].withIndex()) entryIndex[b] = k
        }
        // A region other regions' code jumps back to (the start of a loop that fits no region) calls the regions it
        // leaves for itself, and goes on where the one called says: see region()
        val trunk = BooleanArray(nr)
        if (direct) for (b in 0 until nb) {
            if (!reached(b) || tail[b] || dead[b]) continue
            for (s0 in flow.succs[b]) aim(regionOf[b], s0).let { s -> if (s <= b && rank[s] <= rank[b] && !tail[s] && regionOf[s] != regionOf[b]) trunk[regionOf[s]] = true }
        }
        coldRegion = BooleanArray(nr) { starts[it] >= coldFrom }
        // With a core, that is the one region that calls others: the loop turns in it, wherever its blocks lay.
        coreRegion = -1
        val leavesFrom = HashMap<Int, java.util.TreeSet<Int>>()
        val assignedFrom = HashMap<Int, BitSet>()
        val mentionsFrom = HashMap<Int, BitSet>()
        val coreAssigned = BitSet()
        this.leavesFrom = leavesFrom
        this.assignedFrom = assignedFrom
        this.mentionsFrom = mentionsFrom
        this.coreAssigned = coreAssigned
        if (withCore) {
            if (!direct) throw JitBailout("split: a core that calls no region")
            for (r in 0 until nr) if (starts[r] == coreFrom) coreRegion = r
            if (coreRegion < 0) throw JitBailout("split: the core is no region")
            java.util.Arrays.fill(trunk, false)
            trunk[coreRegion] = true
            // the locals a block's code assigns and names, of the blocks asked for
            val assigns = arrayOfNulls<BitSet>(nb)
            val names = arrayOfNulls<BitSet>(nb)
            fun scan(b: Int) {
                if (names[b] != null) return
                val a = BitSet()
                val n = BitSet()
                for (i in flow.start[b] until flow.start[b + 1]) when (val insn = code[i]) {
                    is VarInsnNode -> {
                        n.set(insn.`var`)
                        if (insn.opcode >= ISTORE) a.set(insn.`var`)
                    }
                    is IincInsnNode -> {
                        n.set(insn.`var`)
                        a.set(insn.`var`)
                    }
                }
                assigns[b] = a
                names[b] = n
            }
            for (b in 0 until nb) if (regionOf[b] == coreRegion && reached(b) && !tail[b] && !dead[b]) {
                scan(b)
                coreAssigned.or(assigns[b]!!)
            }
            val seen = BitSet()
            val work = ArrayList<Int>()
            for (r in 0 until nr) if (r != coreRegion) for (e in entries[r]) {
                val leaves = java.util.TreeSet<Int>()
                val assigned = BitSet()
                val named = BitSet()
                seen.clear()
                seen.set(e)
                work.add(e)
                while (work.isNotEmpty()) {
                    val b = work.removeAt(work.size - 1)
                    scan(b)
                    assigned.or(assigns[b]!!)
                    named.or(names[b]!!)
                    for (s0 in flow.succs[b]) {
                        val s = aim(r, s0)
                        if (tail[s]) {
                            // (a tail is copied into the region: what it reads the region reads; after it the method has ended)
                            scan(s)
                            named.or(names[s]!!)
                        } else if (regionOf[s] != r) leaves.add(s) else if (!seen.get(s)) {
                            seen.set(s)
                            work.add(s)
                        }
                    }
                }
                leavesFrom[e] = leaves
                assignedFrom[e] = assigned
                mentionsFrom[e] = named
            }
        }
        // the regions each region's code may name as its way on
        val names = Array(nr) { BitSet() }
        for (b in 0 until nb) {
            if (!reached(b) || tail[b] || dead[b]) continue
            val r = regionOf[b]
            for (s0 in flow.succs[b]) aim(r, s0).let { s -> if (!tail[s] && regionOf[s] != r) names[r].set(regionOf[s]) }
            for (ti in flow.handlers[b]) regionOf[blockOf(m.tryCatchBlocks[ti].handler)].let { if (it != r) names[r].set(it) }
        }
        val regions = ArrayList<MethodNode>(nr)
        for (r in 0 until nr) regions.add(region(r, starts[r], starts[r + 1], regionOf, entries[r].toIntArray(), entryIndex, trunk, names))
        return Split(dispatcher(nr), regions, nums, refs).also { it.counts.addAll(counts) }
    }

    /**
     * The regions a region called by [r] (one that calls regions: region) may return as the way on, and that [r]
     * calls in its turn: those the ones it calls name, and the ones these name, as far as they may be called.
     */
    private fun named(r: Int, trunk: BooleanArray, names: Array<BitSet>): BitSet {
        fun callable(k: Int) = !trunk[k] && k != 0 && !coldRegion[k]
        val out = BitSet()
        val seen = BitSet()
        val work = java.util.ArrayDeque<Int>()
        var k = names[r].nextSetBit(0)
        while (k >= 0) {
            if (callable(k)) {
                seen.set(k)
                work.add(k)
            }
            k = names[r].nextSetBit(k + 1)
        }
        while (work.isNotEmpty()) {
            val l = work.poll()
            var x = names[l].nextSetBit(0)
            while (x >= 0) {
                if (callable(x)) {
                    out.set(x)
                    if (!seen.get(x)) {
                        seen.set(x)
                        work.add(x)
                    }
                }
                x = names[l].nextSetBit(x + 1)
            }
        }
        return out
    }

    /**
     * Region [r], blocks [from] until [to], as a method.
     *
     * A region of [trunk] is one that other regions' code jumps back to: a loop too large for a region starts in it,
     * and each turn of that loop would cross from it to another region and back through `run`. Such a region calls
     * the region it leaves for itself (one that is no trunk, so that no region calls itself through another) and
     * looks at what that one returns: an entry of its own is where its code goes on, without returning; a region
     * it may call ([named]: a called one left for another) it calls; anything else it returns to `run` as its own
     * way on. So a turn of the loop is a call and a return of two methods that name each other, and not two rounds
     * through a loop that calls every region there is.
     *
     * The first region, where it is no trunk, is entered by `run` alone, and once (nothing jumps back into it). It
     * calls a trunk it leaves for as the last thing it does, and returns what that returns: the method's start, its
     * loop and what follows it are then one call of `run`'s. No other region calls a trunk, and none calls the first
     * region: the calls are never more than three deep.
     *
     * The core ([outline]: the blocks that ran most) is the one trunk where there is one, and it keeps its locals
     * across what it calls. Before a call it writes, of the locals it has assigned, those the region called names;
     * after it, it reads back what that region assigns, and goes on at the block the region left for, where that is
     * one of the first few of its own. Any other way on, and every way out that is no call, writes all the locals the
     * core assigns that some block it leaves for reads (the same set wherever it leaves: one sequence), and its
     * entries read their numbers by one sequence too: the core is entered and left seldom, if the counts hold.
     */
    private fun region(
        r: Int, from: Int, to: Int, regionOf: IntArray, entries: IntArray, entryIndex: IntArray, trunk: BooleanArray, names: Array<BitSet>,
    ): MethodNode {
        val rm = MethodNode(ASM9, ACC_PRIVATE or ACC_FINAL, "r$$r", REGION_D, null, null)
        val count = IntArray(6)
        val out = rm.instructions
        val map = HashMap<LabelNode, LabelNode>()
        for (b in from until to) if (!tail[b]) for (i in flow.start[b] until flow.start[b + 1]) (code[i] as? LabelNode)?.let { map[it] = LabelNode() }
        val entryLabel = HashMap<Int, LabelNode>()
        for (e in entries) entryLabel[e] = LabelNode()
        // stubs by the block they leave from and the block they leave for, in the order the code first names them
        val exits = LinkedHashMap<Long, LabelNode>()
        val catches = LinkedHashMap<Int, LabelNode>()
        val tails = LinkedHashMap<Int, LabelNode>()
        val goOn = goOn(regionOf, entryIndex)
        val dirty = dirty(r, from, to, regionOf)
        val core = r == coreRegion
        /** The block whose code is being copied (the one a stub leaves from). */
        var cur = -1

        fun exit(b: Int, t: Int): LabelNode = exits.getOrPut(b.toLong() shl 32 or t.toLong()) { LabelNode() }

        /** Whether this region calls the region of block [t] (of another region) itself, and goes on as that one says. */
        fun calls(t: Int) = trunk[r] && !trunk[regionOf[t]] && regionOf[t] != 0 && !coldRegion[regionOf[t]]
        /** Whether this region (the first) ends in a call of the region of block [t]. */
        fun ends(t: Int) = r == 0 && !trunk[0] && trunk[regionOf[t]]

        // Leaving for another region: the locals to write to their homes are those that may have been assigned since
        // the region was entered ([dirty]) and that the block left for reads.
        val written = java.util.TreeMap<Int, BasicValue>()
        /** The locals of [may] live at block [t], into [into]: each with its type there, the same wherever it is written. */
        fun toWrite(may: BitSet, t: Int, into: BitSet) {
            val live = flow.liveIn[t]
            val types = inLocals[t]!!
            var k = 0
            var v = live.nextSetBit(0)
            while (v >= 0) {
                if (v != 0 && may.get(v)) {
                    val c = held(v, types[k])
                    if (mixed.get(v) || written.put(v, c).let { it != null && it != c }) throw JitBailout("split: local $v of two types")
                    into.set(v)
                }
                k++
                v = live.nextSetBit(v + 1)
            }
        }
        fun writes(set: BitSet) {
            var v = set.nextSetBit(0)
            while (v >= 0) {
                store(out, v, written[v]!!)
                count[3]++
                v = set.nextSetBit(v + 1)
            }
        }
        // A switch that leaves for several regions this one calls: what any of its ways out has to write is written
        // before it, once, and not in the stub of each (a switch of hundreds of ways would not fit the region).
        val early = HashMap<Int, BitSet>()
        if ((trunk[r] || r == 0) && !core) for (b in from until to) {
            if (regionOf[b] != r || !reached(b) || dead[b] || flow.last[b] < 0) continue
            val last = code[flow.last[b]]
            if (last !is TableSwitchInsnNode && last !is LookupSwitchInsnNode) continue
            var n = 0
            for (s0 in flow.succs[b]) aim(r, s0).let { s -> if (!tail[s] && regionOf[s] != r && (calls(s) || ends(s))) n++ }
            if (n < EARLY) continue
            val set = BitSet()
            for (s0 in flow.succs[b]) aim(r, s0).let { s -> if (!tail[s] && regionOf[s] != r) toWrite(dirty.out[b - from]!!, s, set) }
            early[b] = set
        }

        fun target(label: LabelNode): LabelNode {
            val l = aim(r, label)
            val t = blockOf(l)
            if (tail[t]) return tails.getOrPut(t) { LabelNode() }
            if (regionOf[t] == r) return map[l]!!
            return exit(cur, t)
        }

        fun block(b: Int, labels: Map<LabelNode, LabelNode>) {
            val live = reached(b) && !dead[b]
            for (i in flow.start[b] until flow.start[b + 1]) {
                val insn = code[i]
                when {
                    insn is LabelNode -> out.add(labels[insn]!!)
                    !live -> {}
                    insn is LineNumberNode -> labels[insn.start]?.let { out.add(LineNumberNode(insn.line, it)) }
                    insn.opcode < 0 -> {}
                    insn is VarInsnNode -> {
                        if (insn.opcode >= ISTORE && insn.`var` == 0) throw JitBailout("split: this assigned")
                        out.add(VarInsnNode(insn.opcode, shift(insn.`var`)))
                    }
                    insn is IincInsnNode -> out.add(IincInsnNode(shift(insn.`var`), insn.incr))
                    insn is JumpInsnNode -> out.add(JumpInsnNode(insn.opcode, target(insn.label)))
                    insn is TableSwitchInsnNode -> {
                        early[b]?.let { line(out, 61006); writes(it) }
                        out.add(TableSwitchInsnNode(insn.min, insn.max, target(insn.dflt), *Array(insn.labels.size) { target(insn.labels[it]) }))
                    }
                    insn is LookupSwitchInsnNode -> {
                        early[b]?.let { line(out, 61006); writes(it) }
                        out.add(LookupSwitchInsnNode(target(insn.dflt), IntArray(insn.keys.size) { insn.keys[it] }, Array(insn.labels.size) { target(insn.labels[it]) }))
                    }
                    insn.opcode == ARETURN -> {
                        // the result in refs[0], and -1: the method returns
                        out.add(VarInsnNode(ALOAD, L_REFS))
                        out.add(InsnNode(SWAP))
                        out.add(InsnNode(ICONST_0))
                        out.add(InsnNode(SWAP))
                        out.add(InsnNode(AASTORE))
                        out.add(InsnNode(ICONST_M1))
                        out.add(InsnNode(IRETURN))
                    }
                    insn.opcode in IRETURN..RETURN -> throw JitBailout("split: a return that is no reference")
                    else -> out.add(insn.clone(labels))
                }
            }
        }

        val bodyStart = LabelNode()
        val bodyEnd = LabelNode()
        out.add(bodyStart)
        for (b in from until to) {
            if (tail[b]) continue
            entryLabel[b]?.let { out.add(it) }
            cur = b
            block(b, map)
            if (reached(b) && flow.falls[b] && b + 1 < nb && regionOf[b + 1] != r) {
                if (tail[b + 1]) throw JitBailout("split: a tail fallen into")
                val t = aim(r, b + 1)
                out.add(JumpInsnNode(GOTO, if (t == b + 1) exit(b, t) else {
                    // (the next block is a jump alone: where that goes, by the label it is jumped to at)
                    var l = (code[flow.last[b + 1]] as JumpInsnNode).label
                    while (blockOf(l) != t) l = (code[flow.last[blockOf(l)]] as JumpInsnNode).label
                    if (tail[t]) tails.getOrPut(t) { LabelNode() } else if (regionOf[t] == r) map[l]!! else exit(b, t)
                }))
            }
        }
        out.add(bodyEnd)
        // exception ranges, as far as they reach into this region; a handler elsewhere is left for through a stub
        for (t in m.tryCatchBlocks) {
            val bs = blockOf(t.start)
            val be = blockOf(t.end)
            val a = maxOf(bs, from)
            val z = minOf(be, to)
            if (a >= z || realBefore[z] == realBefore[a]) continue
            // (and none whose blocks here are all passed by: a range has to hold an instruction)
            if ((a until z).none { reached(it) && !dead[it] && regionOf[it] == r && realBefore[it + 1] > realBefore[it] }) continue
            val h = blockOf(t.handler)
            rm.tryCatchBlocks.add(TryCatchBlockNode(
                if (bs >= from) map[t.start]!! else bodyStart,
                if (be < to && !tail[be]) map[t.end]!! else if (be < to) throw JitBailout("split: a range ending at a tail") else bodyEnd,
                if (regionOf[h] == r) map[t.handler]!! else catches.getOrPut(h) { LabelNode() },
                t.type))
        }
        // the blocks that end the method, each where it is jumped to from
        for ((t, l) in tails) {
            val labels = HashMap<LabelNode, LabelNode>()
            for (i in flow.start[t] until flow.start[t + 1]) (code[i] as? LabelNode)?.let { labels[it] = if (i == flow.start[t]) l else LabelNode() }
            block(t, labels)
        }
        // The core: the locals its code names (those of the tails copied into it too: a local it does not name it
        // holds no copy of), and what it writes wherever it leaves: all it assigns that a block it leaves for reads.
        val own = BitSet()
        val wall = BitSet()
        if (core) {
            for (insn in out) when (insn) {
                is VarInsnNode -> if (insn.`var` >= L_FIRST) own.set(insn.`var` - SHIFT)
                is IincInsnNode -> if (insn.`var` >= L_FIRST) own.set(insn.`var` - SHIFT)
            }
            for (key in exits.keys) toWrite(coreAssigned, key.toInt(), wall)
        }
        val resumes = LinkedHashMap<Resume, LabelNode>()
        /**
         * How the core goes on where the region it called at block [t] has returned. Of what that region assigns: the
         * numbers the core writes when it leaves are read back at once (it leaves with them, whichever way); the
         * references among those are not (a reference is read as the type its reader has), so a way out that
         * follows leaves them as the region called wrote them; and for each block of the core the region can leave
         * for from [t], the first few, the rest of what it assigns that the block reads.
         */
        fun resume(t: Int): Resume {
            val assigned = assignedFrom[t]!!
            val first = BitSet()
            val stale = BitSet()
            var x = assigned.nextSetBit(1)
            while (x >= 0) {
                if (own.get(x) && wall.get(x)) (if (written[x] == OBJECT) stale else first).set(x)
                x = assigned.nextSetBit(x + 1)
            }
            val ways = ArrayList<Pair<Int, BitSet>>()
            for (e in leavesFrom[t]!!) {
                if (regionOf[e] != r || ways.size == CORE_WAYS) continue
                val live = flow.liveIn[e]
                val types = inLocals[e]!!
                val set = BitSet()
                var ok = true
                var i = 0
                var v = live.nextSetBit(0)
                while (v >= 0 && ok) {
                    if (v != 0 && assigned.get(v) && own.get(v) && !first.get(v)) {
                        if (mixed.get(v) || !loadable(types[i])) ok = false else set.set(v)
                    }
                    i++
                    v = live.nextSetBit(v + 1)
                }
                if (ok) ways.add(e to set)
            }
            return Resume(first, stale, ways)
        }
        // Leaving for another region through `run`: where the code goes on, then the locals to write. A block's ways
        // out share one sequence (or a region with many would be mostly these): what any of them has to write. One
        // of them that the block left for does not read is written for nothing; an entry gives each a value. Blocks
        // that write the same locals share the sequence.
        fun source(key: Long) = (key ushr 32).toInt()
        val writesOf = HashMap<Int, BitSet>()
        for (key in exits.keys) {
            val s = source(key)
            if (s in early || calls(key.toInt()) || ends(key.toInt())) continue
            if (core) writesOf[s] = wall else toWrite(dirty.out[s - from]!!, key.toInt(), writesOf.getOrPut(s) { BitSet() })
        }
        val catchWrites = HashMap<Int, BitSet>()
        for (h in catches.keys) toWrite(dirty.thrown[h] ?: BitSet(), h, catchWrites.getOrPut(h) { BitSet() })
        val leaves = LinkedHashMap<BitSet, LabelNode>()
        // where a region this one called has returned, its way on where the entry was
        val back = LabelNode()
        var returns = false
        for ((key, l) in exits) {
            val s = source(key)
            val t = key.toInt()
            out.add(l); line(out, 61003)
            if (calls(t) || ends(t)) {
                // the region left for, called: the locals it reads first (its own, where the block has no sequence before it)
                if (core) {
                    // (of what the core has assigned, only what the code called can name: the rest that code
                    // neither reads nor hands on, and the core writes it when it leaves)
                    val may = dirty.out[s - from]!!.clone() as BitSet
                    may.and(mentionsFrom[t]!!)
                    writes(BitSet().also { toWrite(may, t, it) })
                } else if (s !in early) writes(BitSet().also { toWrite(dirty.out[s - from]!!, t, it) })
                out.add(VarInsnNode(ALOAD, 0))
                out.add(VarInsnNode(ALOAD, L_NUMS))
                out.add(VarInsnNode(ALOAD, L_REFS))
                push(out, entryIndex[t])
                out.add(MethodInsnNode(INVOKESPECIAL, owner, "r$${regionOf[t]}", REGION_D, false))
                if (ends(t)) out.add(InsnNode(IRETURN)) else {
                    // (its way on where the entry was: a jump back with a value on the stack is one a JVM does not
                    // enter compiled code at, and this region's loop may be all that runs)
                    out.add(VarInsnNode(ISTORE, L_ENTRY))
                    if (core) out.add(JumpInsnNode(GOTO, resumes.getOrPut(resume(t)) { LabelNode() })) else {
                        out.add(JumpInsnNode(GOTO, back))
                        returns = true
                    }
                }
                count[5]++
            } else {
                push(out, goOn[t])
                out.add(JumpInsnNode(GOTO, leaves.getOrPut(if (s in early) NO_LOCALS else writesOf[s]!!) { LabelNode() }))
            }
        }
        // where a region the core called has returned (calls that go on the same way share the sequence)
        for ((res, l) in resumes) {
            out.add(l); line(out, 61005)
            var x = res.first.nextSetBit(0)
            while (x >= 0) {
                load(out, x, written[x]!!)
                x = res.first.nextSetBit(x + 1)
            }
            for ((e, set) in res.ways) {
                val other = LabelNode()
                out.add(VarInsnNode(ILOAD, L_ENTRY))
                push(out, goOn[e])
                out.add(JumpInsnNode(IF_ICMPNE, other))
                val live = flow.liveIn[e]
                val types = inLocals[e]!!
                var i = 0
                var v = live.nextSetBit(0)
                while (v >= 0) {
                    if (set.get(v)) load(out, v, types[i])
                    i++
                    v = live.nextSetBit(v + 1)
                }
                out.add(JumpInsnNode(GOTO, entryLabel[e]!!))
                out.add(other)
            }
            // (any other way on: the core leaves, with all it holds written)
            out.add(VarInsnNode(ILOAD, L_ENTRY))
            val all = if (res.stale.isEmpty) wall else (wall.clone() as BitSet).also { it.andNot(res.stale) }
            out.add(JumpInsnNode(GOTO, leaves.getOrPut(all) { LabelNode() }))
        }
        for ((h, l) in catches) {
            // (the exception is on the stack) into refs[0]
            out.add(l); line(out, 61003)
            out.add(VarInsnNode(ALOAD, L_REFS))
            out.add(InsnNode(SWAP))
            out.add(InsnNode(ICONST_0))
            out.add(InsnNode(SWAP))
            out.add(InsnNode(AASTORE))
            push(out, goOn[h])
            out.add(JumpInsnNode(GOTO, leaves.getOrPut(catchWrites[h]!!) { LabelNode() }))
        }
        for ((set, l) in leaves) {
            out.add(l); line(out, 61004)
            writes(set)
            out.add(InsnNode(IRETURN))
        }
        // (what follows a call is made once the entries are: it goes on at one of them, and reads no local)
        val backEnd = VarInsnNode(ILOAD, L_ENTRY)
        if (returns) {
            out.add(back); line(out, 61005)
            out.add(backEnd)
            out.add(InsnNode(IRETURN))
        }
        // the entries: each reads the locals the region's code reads from there on before it assigns them
        val local = Flow(out, rm.tryCatchBlocks, entries.map { entryLabel[it]!! })
        val pre = InsnList()
        val again = LabelNode()
        val stubs = Array(entries.size) { LabelNode() }
        pre.add(again); line(pre, 61001)
        if (entries.isEmpty()) {
            // (a region of blocks that are all passed by, aim: nothing names it)
            pre.add(InsnNode(ICONST_M1))
            pre.add(InsnNode(IRETURN))
        }
        // The core's entries read their numbers by one sequence, before they part: all that any of them reads (a
        // sequence for each would be most of the core's code, and it is entered seldom). One not live at an entry is
        // read for nothing there, and written back as it was. References are each entry's own, as in any region: a
        // reference is read as the type its reader has.
        if (core) {
            val kinds = java.util.TreeMap<Int, BasicValue>()
            val rest = BitSet()
            for (e in entries) {
                val needed = local.liveIn[local.blockOf[out.indexOf(entryLabel[e]!!)]]
                val live = flow.liveIn[e]
                val types = inLocals[e]!!
                var k = 0
                var v = live.nextSetBit(0)
                var w = needed.nextSetBit(L_FIRST)
                while (w >= 0) {
                    while (v >= 0 && v < w - SHIFT) {
                        k++
                        v = live.nextSetBit(v + 1)
                    }
                    if (v != w - SHIFT) rest.set(w - SHIFT) else if (!types[k].isReference) {
                        val had = kinds.put(v, types[k])
                        if (had != null && had != types[k]) throw JitBailout("split: local $v of two types at the core's entries")
                    }
                    w = needed.nextSetBit(w + 1)
                }
            }
            var x = rest.nextSetBit(0)
            while (x >= 0) {
                val c = written[x] ?: throw JitBailout("split: a local read that is not live")
                if (c != OBJECT && !kinds.containsKey(x)) kinds[x] = c
                x = rest.nextSetBit(x + 1)
            }
            for ((v, t) in kinds) {
                written[v]?.let { if (it != held(v, t)) throw JitBailout("split: local $v of two types") }
                load(pre, v, t)
                count[1]++
            }
        }
        if (entries.size > 1) {
            pre.add(VarInsnNode(ILOAD, L_ENTRY))
            pre.add(TableSwitchInsnNode(0, entries.size - 2, stubs.last(), *stubs.copyOf(entries.size - 1)))
        }
        for ((n, e) in entries.withIndex()) {
            pre.add(stubs[n]); line(pre, 61002)
            val needed = local.liveIn[local.blockOf[out.indexOf(entryLabel[e]!!)]]
            val live = flow.liveIn[e]
            val types = inLocals[e]!!
            var k = 0
            var v = live.nextSetBit(0)
            var w = needed.nextSetBit(L_FIRST)
            while (w >= 0) {
                while (v >= 0 && v < w - SHIFT) {
                    k++
                    v = live.nextSetBit(v + 1)
                }
                val c = written[w - SHIFT]
                // (the core's numbers are read by now)
                if (core && (if (v == w - SHIFT) !types[k].isReference else c != null && c != OBJECT)) {
                    w = needed.nextSetBit(w + 1)
                    continue
                }
                if (v == w - SHIFT) {
                    if (c != null && c != held(v, types[k])) throw JitBailout("split: local $v of two types")
                    load(pre, v, types[k])
                    count[1]++
                } else {
                    // not live here: only written back on the way out, with any value
                    if (c == null) throw JitBailout("split: a local read that is not live")
                    pre.add(InsnNode(when (c) {
                        BasicValue.INT_VALUE -> ICONST_0
                        BasicValue.FLOAT_VALUE -> FCONST_0
                        BasicValue.LONG_VALUE -> LCONST_0
                        BasicValue.DOUBLE_VALUE -> DCONST_0
                        else -> ACONST_NULL
                    }))
                    pre.add(VarInsnNode(when (c) {
                        BasicValue.INT_VALUE -> ISTORE
                        BasicValue.FLOAT_VALUE -> FSTORE
                        BasicValue.LONG_VALUE -> LSTORE
                        BasicValue.DOUBLE_VALUE -> DSTORE
                        else -> ASTORE
                    }, w))
                }
                w = needed.nextSetBit(w + 1)
            }
            val st = inStack[e]!!
            if (st.isNotEmpty()) {
                // a handler: the exception, from where the region that caught it left it
                pre.add(VarInsnNode(ALOAD, L_REFS))
                pre.add(InsnNode(ICONST_0))
                pre.add(InsnNode(AALOAD))
                cast(pre, st[0])
            }
            pre.add(JumpInsnNode(GOTO, entryLabel[e]!!))
        }
        out.insert(pre)
        if (returns) {
            // the way on a called region returned: an entry of this region (as `run` would enter it), a region this
            // one calls too, or `run`'s to follow
            val other = LabelNode()
            val seq = InsnList()
            seq.add(VarInsnNode(ILOAD, L_ENTRY))
            push(seq, 16)
            seq.add(InsnNode(IUSHR))
            push(seq, r)
            seq.add(JumpInsnNode(IF_ICMPNE, other))
            seq.add(VarInsnNode(ILOAD, L_ENTRY))
            push(seq, 0xFFFF)
            seq.add(InsnNode(IAND))
            seq.add(VarInsnNode(ISTORE, L_ENTRY))
            seq.add(JumpInsnNode(GOTO, again))
            seq.add(other)
            val named = named(r, trunk, names)
            if (!named.isEmpty) {
                val keys = IntArray(named.cardinality())
                var k = named.nextSetBit(0)
                for (i in keys.indices) {
                    keys[i] = k
                    k = named.nextSetBit(k + 1)
                }
                val to = Array(keys.size) { LabelNode() }
                val last = LabelNode()
                seq.add(VarInsnNode(ILOAD, L_ENTRY))
                push(seq, 16)
                seq.add(InsnNode(IUSHR))
                seq.add(LookupSwitchInsnNode(last, keys, to))
                for (i in keys.indices) {
                    seq.add(to[i])
                    seq.add(VarInsnNode(ALOAD, 0))
                    seq.add(VarInsnNode(ALOAD, L_NUMS))
                    seq.add(VarInsnNode(ALOAD, L_REFS))
                    seq.add(VarInsnNode(ILOAD, L_ENTRY))
                    push(seq, 0xFFFF)
                    seq.add(InsnNode(IAND))
                    seq.add(MethodInsnNode(INVOKESPECIAL, owner, "r$${keys[i]}", REGION_D, false))
                    seq.add(VarInsnNode(ISTORE, L_ENTRY))
                    seq.add(JumpInsnNode(GOTO, back))
                }
                seq.add(last)
            }
            out.insertBefore(backEnd, seq)
        }
        count[0] = entries.size
        count[2] = exits.size + catches.size
        count[4] = tails.size
        counts.add(count)
        IrCodegen.renumber(rm, L_FIRST)
        return rm
    }

    /**
     * Per block of region [r] (blocks [from] until [to]; index: the block less [from]): the locals its code may have
     * assigned between the region's entry and the block's end, [out]. A region is entered with every home current, so
     * only these can differ from their homes where the block leaves the region. [thrown]: per handler outside the
     * region, the same for an exception that leaves the region's code for it. The core is not entered again where a
     * region it called returns ([region]): what it had assigned by the call it may still hold at every block of its
     * own that the region called can leave for, but for what it wrote before the call, which is as its home has it
     * afterwards (read back where the code called assigned it).
     */
    private class Dirty(@JvmField val out: Array<BitSet?>, @JvmField val thrown: HashMap<Int, BitSet>)

    private fun dirty(r: Int, from: Int, to: Int, regionOf: IntArray): Dirty {
        val out = arrayOfNulls<BitSet>(to - from)
        for (b in from until to) {
            if (regionOf[b] != r || !reached(b) || dead[b]) continue
            val d = BitSet()
            for (i in flow.start[b] until flow.start[b + 1]) when (val insn = code[i]) {
                is VarInsnNode -> if (insn.opcode >= ISTORE) d.set(insn.`var`)
                is IincInsnNode -> d.set(insn.`var`)
            }
            out[b - from] = d
        }
        fun handlerOf(ti: Int) = blockOf(m.tryCatchBlocks[ti].handler)
        var changed = true
        while (changed) {
            changed = false
            for (b in from until to) {
                val o = out[b - from] ?: continue
                fun into(s: Int, set: BitSet) {
                    if (s < from || s >= to || regionOf[s] != r) return
                    val t = out[s - from] ?: return
                    val before = t.cardinality()
                    t.or(set)
                    if (t.cardinality() != before) changed = true
                }
                for (s in flow.succs[b]) {
                    val t = aim(r, s)
                    into(t, o)
                    if (r == coreRegion && !tail[t] && regionOf[t] != r && regionOf[t] != 0 && !coldRegion[regionOf[t]]) {
                        // (the call's stub writes what of these the code called can name and the block reads: region)
                        val named = mentionsFrom[t] ?: continue
                        val live = flow.liveIn[t]
                        val rest = o.clone() as BitSet
                        var v = rest.nextSetBit(1)
                        while (v >= 0) {
                            if (named.get(v) && live.get(v)) rest.clear(v)
                            v = rest.nextSetBit(v + 1)
                        }
                        for (e in leavesFrom[t]!!) into(e, rest)
                    }
                }
                for (ti in flow.handlers[b]) into(handlerOf(ti), o)
            }
        }
        val thrown = HashMap<Int, BitSet>()
        for (b in from until to) {
            val o = out[b - from] ?: continue
            for (ti in flow.handlers[b]) handlerOf(ti).let { h -> if (regionOf[h] != r) thrown.getOrPut(h) { BitSet() }.or(o) }
        }
        return Dirty(out, thrown)
    }

    /** What a region returns to go on at each block: its region and its entry there (-1: no entry). */
    private fun goOn(regionOf: IntArray, entryIndex: IntArray) = IntArray(nb) { b -> if (entryIndex[b] < 0) -1 else regionOf[b] shl 16 or entryIndex[b] }

    private fun shift(v: Int) = if (v == 0) 0 else v + SHIFT

    /** How local [v] of type [t] is held in its home: one of the four kinds of numbers, or a reference. */
    private fun held(v: Int, t: BasicValue): BasicValue = when {
        t is Fresh || t.type == null -> throw JitBailout("split: local $v has no type at a cut")
        t == BasicValue.INT_VALUE || t == BasicValue.FLOAT_VALUE || t == BasicValue.LONG_VALUE || t == BasicValue.DOUBLE_VALUE -> t
        t.isReference -> OBJECT
        else -> throw JitBailout("split: local $v has no type at a cut")
    }

    /** Local [v] (of the method), of type [t], into its home. */
    private fun store(out: InsnList, v: Int, t: BasicValue) {
        val type = t.type
        when {
            t is Fresh || type == null -> throw JitBailout("split: local $v has no type at a cut")
            t == BasicValue.INT_VALUE || t == BasicValue.FLOAT_VALUE || t == BasicValue.LONG_VALUE || t == BasicValue.DOUBLE_VALUE -> {
                out.add(VarInsnNode(ALOAD, L_NUMS))
                push(out, home(numHome, v) { nums++ })
                when (t) {
                    BasicValue.INT_VALUE -> {
                        out.add(VarInsnNode(ILOAD, shift(v)))
                        out.add(InsnNode(I2L))
                    }
                    BasicValue.FLOAT_VALUE -> {
                        out.add(VarInsnNode(FLOAD, shift(v)))
                        out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false))
                        out.add(InsnNode(I2L))
                    }
                    BasicValue.LONG_VALUE -> out.add(VarInsnNode(LLOAD, shift(v)))
                    else -> {
                        out.add(VarInsnNode(DLOAD, shift(v)))
                        out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false))
                    }
                }
                out.add(InsnNode(LASTORE))
            }
            !t.isReference -> throw JitBailout("split: local $v has no type at a cut")
            // (only ever null where it is read: the entry makes it)
            type == BasicInterpreter.NULL_TYPE -> {}
            else -> {
                out.add(VarInsnNode(ALOAD, L_REFS))
                push(out, home(refHome, v) { refs++ })
                out.add(VarInsnNode(ALOAD, shift(v)))
                out.add(InsnNode(AASTORE))
            }
        }
    }

    /** Whether [load] reads a local of type [t] from its home. */
    private fun loadable(t: BasicValue): Boolean = t !is Fresh && t.type != null &&
        (t == BasicValue.INT_VALUE || t == BasicValue.FLOAT_VALUE || t == BasicValue.LONG_VALUE || t == BasicValue.DOUBLE_VALUE || t.isReference)

    /**
     * What the core does where a region it called has returned ([region]): the numbers it reads back at once, the
     * references it leaves as they were written, and per block it goes on at, the locals it reads besides.
     */
    private data class Resume(val first: BitSet, val stale: BitSet, val ways: List<Pair<Int, BitSet>>)

    /** Local [v] (of the method), of type [t], from its home. */
    private fun load(out: InsnList, v: Int, t: BasicValue) {
        val type = t.type
        when {
            t is Fresh || type == null -> throw JitBailout("split: local $v has no type at a cut")
            t == BasicValue.INT_VALUE || t == BasicValue.FLOAT_VALUE || t == BasicValue.LONG_VALUE || t == BasicValue.DOUBLE_VALUE -> {
                out.add(VarInsnNode(ALOAD, L_NUMS))
                push(out, home(numHome, v) { nums++ })
                out.add(InsnNode(LALOAD))
                when (t) {
                    BasicValue.INT_VALUE -> {
                        out.add(InsnNode(L2I))
                        out.add(VarInsnNode(ISTORE, shift(v)))
                    }
                    BasicValue.FLOAT_VALUE -> {
                        out.add(InsnNode(L2I))
                        out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false))
                        out.add(VarInsnNode(FSTORE, shift(v)))
                    }
                    BasicValue.LONG_VALUE -> out.add(VarInsnNode(LSTORE, shift(v)))
                    else -> {
                        out.add(MethodInsnNode(INVOKESTATIC, "java/lang/Double", "longBitsToDouble", "(J)D", false))
                        out.add(VarInsnNode(DSTORE, shift(v)))
                    }
                }
            }
            !t.isReference -> throw JitBailout("split: local $v has no type at a cut")
            type == BasicInterpreter.NULL_TYPE -> {
                out.add(InsnNode(ACONST_NULL))
                out.add(VarInsnNode(ASTORE, shift(v)))
            }
            else -> {
                out.add(VarInsnNode(ALOAD, L_REFS))
                push(out, home(refHome, v) { refs++ })
                out.add(InsnNode(AALOAD))
                cast(out, t)
                out.add(VarInsnNode(ASTORE, shift(v)))
            }
        }
    }

    private inline fun home(homes: IntArray, v: Int, next: () -> Int): Int {
        if (homes[v] < 0) homes[v] = next()
        return homes[v]
    }

    /** The reference on the stack (read from `refs`) as the type [t] the verifier has where it is used. */
    private fun cast(out: InsnList, t: BasicValue) {
        val type = t.type
        if (t is Fresh || type == null || !t.isReference || type == BasicInterpreter.NULL_TYPE) throw JitBailout("split: an exception of no type")
        if (type.internalName != "java/lang/Object") out.add(TypeInsnNode(CHECKCAST, type.internalName))
    }

    /**
     * The new `run`: the arrays, the frame in its home, then the regions one after another as each names the next.
     */
    private fun dispatcher(nr: Int): MethodNode {
        val run = MethodNode(ASM9, m.access, m.name, m.desc, null, null)
        val out = run.instructions
        line(out, 61010)
        // locals: this, the frame, nums, refs, where the code goes on
        if (nums > 0) {
            push(out, nums)
            out.add(IntInsnNode(NEWARRAY, T_LONG))
        } else out.add(InsnNode(ACONST_NULL))
        out.add(VarInsnNode(ASTORE, 2))
        push(out, refs)
        out.add(TypeInsnNode(ANEWARRAY, "java/lang/Object"))
        out.add(VarInsnNode(ASTORE, 3))
        if (refHome[1] >= 0) {
            out.add(VarInsnNode(ALOAD, 3))
            push(out, refHome[1])
            out.add(VarInsnNode(ALOAD, 1))
            out.add(InsnNode(AASTORE))
        }
        out.add(InsnNode(ICONST_0))
        out.add(VarInsnNode(ISTORE, 4))
        val loop = LabelNode()
        val next = LabelNode()
        val calls = Array(nr) { LabelNode() }
        out.add(loop); line(out, 61011)
        out.add(VarInsnNode(ALOAD, 0))
        out.add(VarInsnNode(ALOAD, 2))
        out.add(VarInsnNode(ALOAD, 3))
        out.add(VarInsnNode(ILOAD, 4))
        push(out, 0xFFFF)
        out.add(InsnNode(IAND))
        if (nr > 1) {
            out.add(VarInsnNode(ILOAD, 4))
            push(out, 16)
            out.add(InsnNode(IUSHR))
            out.add(TableSwitchInsnNode(0, nr - 2, calls.last(), *calls.copyOf(nr - 1)))
        }
        for (r in 0 until nr) {
            out.add(calls[r])
            out.add(MethodInsnNode(INVOKESPECIAL, owner, "r$$r", REGION_D, false))
            if (r < nr - 1) out.add(JumpInsnNode(GOTO, next))
        }
        out.add(next)
        out.add(InsnNode(DUP))
        out.add(VarInsnNode(ISTORE, 4))
        out.add(JumpInsnNode(IFGE, loop))
        out.add(VarInsnNode(ALOAD, 3))
        out.add(InsnNode(ICONST_0))
        out.add(InsnNode(AALOAD))
        out.add(InsnNode(ARETURN))
        return run
    }

    companion object {
        /** A region's method: `nums`, `refs` and the entry; the method's own locals but `this` come after them. */
        const val REGION_D = "([J[Ljava/lang/Object;I)I"
        private const val L_NUMS = 1
        private const val L_REFS = 2
        private const val L_ENTRY = 3
        private const val SHIFT = 3
        private const val L_FIRST = 4
        private const val MAX_STACK = 4096
        /** The most bytes of a block that is copied into the regions that jump to it. */
        private const val MAX_TAIL = 2000
        private val NO_VALUES = arrayOf<BasicValue>()
        private val NO_LOCALS = BitSet()
        /** The most blocks of the core that a region it called may leave for and the core goes on at without leaving ([region]). */
        private const val CORE_WAYS = 12
        /** The fewest regions a switch has to call for its writes to come before it (region). */
        private const val EARLY = 3
        /** Testing: `-Dneonjs.jit.splitCalls=false` has every region left through `run`, none calling another. */
        private val CALLS = System.getProperty("neonjs.jit.splitCalls") != "false"
        /** The fewest ways of a switch whose ways are regions each (partition). */
        private const val ARMS = 4
        /** Testing: `-Dneonjs.jit.splitArms=false` cuts regions by size alone. */
        private val ARM_REGIONS = System.getProperty("neonjs.jit.splitArms") != "false"

        /**
         * Profiling: `-Dneonjs.jit.splitLines` gives the code the splitter adds line numbers, for a sampling profiler
         * to tell it by: 61001 where a region is entered (the switch), 61002 an entry's reads, 61003 a way out,
         * 61004 the writes of a way out through `run`, 61005 what follows a called region's return, 61006 the writes
         * before a switch (and the switch); in `run`, 61010 the arrays and 61011 the loop.
         */
        private val LINES = System.getProperty("neonjs.jit.splitLines") != null
        /**
         * The most bytes of the blocks copied to where one way of a loop's switch jumps to them ([unshare]); 0: none
         * are. Only for a switch of [UNSHARE_WAYS] ways or more, and up to a part of the method's code in all.
         */
        private val UNSHARE = Integer.getInteger("neonjs.jit.splitUnshare", 64)
        private const val UNSHARE_WAYS = 8
        private const val UNSHARE_PART = 10

        private fun line(out: InsnList, n: Int) {
            if (!LINES) return
            val l = LabelNode()
            out.add(l)
            out.add(LineNumberNode(n, l))
        }

        /**
         * A name for [m]'s code, the same wherever the same code is generated: of its instructions and what they
         * name, the class's own name ([owner]) left out (a class of the tier has another each time). Line numbers and
         * frames are no part of it.
         */
        fun keyOf(m: MethodNode, owner: String): String {
            val md = java.security.MessageDigest.getInstance("SHA-1")
            val out = java.io.DataOutputStream(java.io.BufferedOutputStream(object : java.io.OutputStream() {
                override fun write(b: Int) = md.update(b.toByte())
                override fun write(b: ByteArray, off: Int, len: Int) = md.update(b, off, len)
            }, 8192))
            val at = java.util.IdentityHashMap<LabelNode, Int>()
            for (insn in m.instructions) if (insn is LabelNode) at[insn] = at.size
            fun str(s: String?) {
                val b = (s ?: "").replace(owner, "").toByteArray()
                out.writeInt(b.size)
                out.write(b)
            }
            fun label(l: LabelNode) = out.writeInt(at[l] ?: -1)
            for (insn in m.instructions) {
                if (insn is LabelNode) {
                    out.writeShort(-1)
                    continue
                }
                if (insn.opcode < 0) continue
                out.writeShort(insn.opcode)
                when (insn) {
                    is VarInsnNode -> out.writeInt(insn.`var`)
                    is IincInsnNode -> {
                        out.writeInt(insn.`var`)
                        out.writeInt(insn.incr)
                    }
                    is IntInsnNode -> out.writeInt(insn.operand)
                    is JumpInsnNode -> label(insn.label)
                    is LdcInsnNode -> str(insn.cst.javaClass.name + ":" + insn.cst)
                    is TypeInsnNode -> str(insn.desc)
                    is org.objectweb.asm.tree.FieldInsnNode -> {
                        str(insn.owner)
                        str(insn.name)
                        str(insn.desc)
                    }
                    is MethodInsnNode -> {
                        str(insn.owner)
                        str(insn.name)
                        str(insn.desc)
                    }
                    is InvokeDynamicInsnNode -> {
                        str(insn.name)
                        str(insn.desc)
                        str(insn.bsm.toString())
                        for (a in insn.bsmArgs) str(a.toString())
                    }
                    is TableSwitchInsnNode -> {
                        out.writeInt(insn.min)
                        label(insn.dflt)
                        for (l in insn.labels) label(l)
                    }
                    is LookupSwitchInsnNode -> {
                        for (k in insn.keys) out.writeInt(k)
                        label(insn.dflt)
                        for (l in insn.labels) label(l)
                    }
                    is MultiANewArrayInsnNode -> {
                        str(insn.desc)
                        out.writeInt(insn.dims)
                    }
                    else -> {}
                }
            }
            for (t in m.tryCatchBlocks) {
                label(t.start)
                label(t.end)
                label(t.handler)
                str(t.type)
            }
            out.flush()
            return md.digest().joinToString("") { "%02x".format(it) }.take(24)
        }

        /** The bytes of [m]'s code, about (never many fewer than it takes). */
        fun estimate(m: MethodNode): Int {
            var n = 0
            for (insn in m.instructions) n += sizeOf(insn)
            return n
        }

        /**
         * Before [m] is split: where the code of one way of a loop's switch jumps to a few small blocks that other
         * ways come to as well (what follows every arm of an interpreter's loop), a copy of those blocks is put in
         * place of the jump. Blocks the ways share are a region of their own once the method is split, and every
         * turn of the loop would pass through it: enter it, read its locals, write them, leave it. As part of each
         * way's own code they cost their bytes once more for each jump to them, and the way then leaves for where the
         * loop goes on. What is copied for one jump: the block jumped to and the shared blocks it goes on to, up to
         * [UNSHARE] bytes together. The blocks that most jumps come to are taken first, for all their jumps or for
         * none, and no more than [most] bytes are copied in all (a tenth of the method's code). Not for a jump of
         * the [core]'s (Layout.inCore) to one of its own blocks. The bytes copied; [changing] is called before the
         * first block is, if one is: [m] is as it was until then.
         */
        fun unshare(m: MethodNode, most: Int = estimate(m) / UNSHARE_PART, core: Set<AbstractInsnNode>? = null, changing: (() -> Unit)? = null): Int {
            if (UNSHARE <= 0) return 0
            val flow = Flow(m.instructions, m.tryCatchBlocks, emptyList())
            val nb = flow.nb
            val code = flow.code
            val list = m.instructions
            val size = IntArray(nb) { b -> var n = 0; for (i in flow.start[b] until flow.start[b + 1]) n += sizeOf(code[i]); n }
            // the jumps to each block, and what is copied in their place (the block first)
            val jumpsTo = LinkedHashMap<Int, ArrayList<JumpInsnNode>>()
            val setOf = HashMap<Int, IntArray>()
            val seen = HashSet<JumpInsnNode>()
            val by = IntArray(nb)
            val work = java.util.ArrayDeque<Int>()
            for (c in 0 until nb) {
                if (flow.succs[c].size < UNSHARE_WAYS || flow.last[c] < 0) continue
                val sw = code[flow.last[c]]
                if (sw !is TableSwitchInsnNode && sw !is LookupSwitchInsnNode) continue
                // the way of the switch that alone comes to each block without passing the switch (-1 none, -2 several)
                by.fill(-1)
                var loops = false
                fun mark(b: Int, way: Int) {
                    if (b == c) {
                        loops = true
                        return
                    }
                    if (by[b] == way || by[b] == -2) return
                    by[b] = if (by[b] == -1) way else -2
                    work.add(b)
                }
                for (s0 in flow.succs[c]) mark(s0, s0)
                while (work.isNotEmpty()) {
                    val x = work.poll()
                    for (y in flow.succs[x]) mark(y, by[x])
                }
                if (!loops) continue
                fun small(b: Int): Boolean = by[b] == -2 && flow.handlers[b].isEmpty() && flow.last[b] >= 0
                for (p in 0 until nb) {
                    if (by[p] < 0 || flow.last[p] < 0 || flow.handlers[p].isNotEmpty()) continue
                    val jump = code[flow.last[p]] as? JumpInsnNode ?: continue
                    if (jump.opcode != GOTO && inverse(jump.opcode) < 0) continue
                    val j = flow.blockOf[list.indexOf(jump.label)]
                    if (!small(j) || size[j] > UNSHARE || !seen.add(jump)) continue
                    // (within the core, a jump to a block the ways share crosses no region)
                    if (core != null && jump in core && code[flow.start[j]] in core) continue
                    setOf.getOrPut(j) {
                        val set = ArrayList<Int>()
                        set.add(j)
                        var bytes = size[j]
                        var i = 0
                        while (i < set.size) {
                            for (y in flow.succs[set[i]]) {
                                if (y in set || !small(y) || bytes + size[y] + 3 > UNSHARE) continue
                                set.add(y)
                                bytes += size[y] + 3
                            }
                            i++
                        }
                        // (in the method's order after the first, so that what went on into the next block still does)
                        intArrayOf(j) + set.drop(1).sorted()
                    }
                    jumpsTo.getOrPut(j) { ArrayList() }.add(jump)
                }
            }
            var copied = 0
            // the label a block starts with (one is put there if it has none)
            val made = HashMap<Int, LabelNode>()
            fun head(b: Int): LabelNode = code[flow.start[b]] as? LabelNode
                ?: made.getOrPut(b) { LabelNode().also { list.insertBefore(code[flow.start[b]], it) } }
            for ((j, jumps) in jumpsTo.entries.sortedByDescending { it.value.size }) {
                val set = setOf[j]!!
                var bytes = 3
                for (b in set) bytes += size[b] + 3
                if (copied + jumps.size * bytes > most) continue
                if (copied == 0) changing?.invoke()
                for (b in set) if (flow.falls[b]) head(b + 1)
                for (jump in jumps) {
                    val labels = object : HashMap<LabelNode, LabelNode>() {
                        override fun get(key: LabelNode): LabelNode = super.get(key) ?: key
                    }
                    for (b in set) {
                        made[b]?.let { labels[it] = LabelNode() }
                        for (i in flow.start[b] until flow.start[b + 1]) (code[i] as? LabelNode)?.let { labels[it] = LabelNode() }
                    }
                    val copy = InsnList()
                    for ((k, b) in set.withIndex()) {
                        made[b]?.let { copy.add(labels[it]) }
                        for (i in flow.start[b] until flow.start[b + 1]) {
                            val insn = code[i]
                            if (insn is org.objectweb.asm.tree.FrameNode) continue
                            copy.add(insn.clone(labels))
                        }
                        // (the block goes on into the next one: its copy does, or jumps there)
                        if (flow.falls[b] && (k + 1 == set.size || set[k + 1] != b + 1)) copy.add(JumpInsnNode(GOTO, labels[head(b + 1)]))
                    }
                    if (jump.opcode == GOTO) {
                        list.insertBefore(jump, copy)
                    } else {
                        // a conditional jump: the other way round, past the copy
                        val past = LabelNode()
                        list.insertBefore(jump, JumpInsnNode(inverse(jump.opcode), past))
                        list.insertBefore(jump, copy)
                        list.insertBefore(jump, past)
                    }
                    list.remove(jump)
                }
                copied += jumps.size * bytes
            }
            return copied
        }

        /** The conditional jump that jumps where [opcode] does not (-1: none). */
        private fun inverse(opcode: Int): Int = when (opcode) {
            IFEQ -> IFNE
            IFNE -> IFEQ
            IFLT -> IFGE
            IFGE -> IFLT
            IFGT -> IFLE
            IFLE -> IFGT
            IF_ICMPEQ -> IF_ICMPNE
            IF_ICMPNE -> IF_ICMPEQ
            IF_ICMPLT -> IF_ICMPGE
            IF_ICMPGE -> IF_ICMPLT
            IF_ICMPGT -> IF_ICMPLE
            IF_ICMPLE -> IF_ICMPGT
            IF_ACMPEQ -> IF_ACMPNE
            IF_ACMPNE -> IF_ACMPEQ
            IFNULL -> IFNONNULL
            IFNONNULL -> IFNULL
            else -> -1
        }

        private fun sizeOf(insn: AbstractInsnNode): Int = when (insn) {
            is VarInsnNode -> if (insn.`var` + SHIFT > 255) 4 else 2
            is IincInsnNode -> if (insn.`var` + SHIFT > 255 || insn.incr !in -128..127) 6 else 3
            is JumpInsnNode -> 3
            is LdcInsnNode -> 3
            is IntInsnNode -> if (insn.opcode == SIPUSH) 3 else 2
            is MethodInsnNode -> if (insn.opcode == INVOKEINTERFACE) 5 else 3
            is InvokeDynamicInsnNode -> 5
            is TableSwitchInsnNode -> 16 + 4 * insn.labels.size
            is LookupSwitchInsnNode -> 12 + 8 * insn.labels.size
            is MultiANewArrayInsnNode -> 4
            is InsnNode -> 1
            else -> if (insn.opcode < 0) 0 else 3
        }

        /** The most bytes of code without a jump that are one block ([breakBlocks]), about. */
        private const val LONG_BLOCK = 1500

        /**
         * A method is cut between its blocks: where [m] has more than [LONG_BLOCK] bytes in a row that no jump leaves
         * or comes to (a loop unrolled whole, as of a hash function), a jump to the next instruction ends the block, at
         * a place where the operand stack is as it was at the block's start.
         */
        fun breakBlocks(m: MethodNode) {
            val targets = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<LabelNode, Boolean>())
            for (insn in m.instructions) when (insn) {
                is JumpInsnNode -> targets.add(insn.label)
                is TableSwitchInsnNode -> { targets.add(insn.dflt); targets.addAll(insn.labels) }
                is LookupSwitchInsnNode -> { targets.add(insn.dflt); targets.addAll(insn.labels) }
            }
            for (t in m.tryCatchBlocks) { targets.add(t.start); targets.add(t.end); targets.add(t.handler) }
            var bytes = 0
            var depth = 0
            for (insn in m.instructions.toArray()) {
                if (insn is LabelNode && insn in targets) {
                    bytes = 0
                    depth = 0
                    continue
                }
                bytes += sizeOf(insn)
                if (insn is JumpInsnNode || insn is TableSwitchInsnNode || insn is LookupSwitchInsnNode || insn.opcode in IRETURN..RETURN || insn.opcode == ATHROW) {
                    bytes = 0
                    depth = 0
                    continue
                }
                if (insn.opcode < 0) continue
                depth += stackChange(insn)
                if (bytes > LONG_BLOCK && depth == 0) {
                    val next = LabelNode()
                    m.instructions.insert(insn, next)
                    m.instructions.insert(insn, JumpInsnNode(GOTO, next))
                    bytes = 0
                }
            }
        }

        /** How many slots more the operand stack has after [insn], which is no jump, than before it. */
        private fun stackChange(insn: AbstractInsnNode): Int = when (insn) {
            is VarInsnNode -> when (insn.opcode) {
                ILOAD, FLOAD, ALOAD -> 1
                LLOAD, DLOAD -> 2
                LSTORE, DSTORE -> -2
                else -> -1
            }
            is LdcInsnNode -> if (insn.cst is Long || insn.cst is Double) 2 else 1
            is FieldInsnNode -> Type.getType(insn.desc).size.let {
                when (insn.opcode) { GETSTATIC -> it; PUTSTATIC -> -it; GETFIELD -> it - 1; else -> -it - 1 }
            }
            is MethodInsnNode -> Type.getArgumentsAndReturnSizes(insn.desc).let { (it and 3) - (it shr 2) + if (insn.opcode == INVOKESTATIC) 1 else 0 }
            is InvokeDynamicInsnNode -> Type.getArgumentsAndReturnSizes(insn.desc).let { (it and 3) - (it shr 2) + 1 }
            is MultiANewArrayInsnNode -> 1 - insn.dims
            is IntInsnNode -> if (insn.opcode == NEWARRAY) 0 else 1
            is TypeInsnNode -> if (insn.opcode == NEW) 1 else 0
            is InsnNode -> CHANGES[insn.opcode] - 'E'
            else -> 0
        }

        /** By opcode, for those without operands: 'E' and as many letters on (or back) as slots are added (or taken). */
        private val CHANGES: String = CharArray(256) { 'E' }.also { c ->
            fun set(change: Int, vararg ops: Int) { for (o in ops) c[o] = 'E' + change }
            set(1, ACONST_NULL, ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5, FCONST_0, FCONST_1, FCONST_2)
            set(2, LCONST_0, LCONST_1, DCONST_0, DCONST_1, DUP2, DUP2_X1, DUP2_X2)
            set(-1, IALOAD, FALOAD, AALOAD, BALOAD, CALOAD, SALOAD, POP, MONITORENTER, MONITOREXIT)
            set(-3, IASTORE, FASTORE, AASTORE, BASTORE, CASTORE, SASTORE, LCMP, DCMPL, DCMPG)
            set(-4, LASTORE, DASTORE)
            set(-2, POP2, LADD, LSUB, LMUL, LDIV, LREM, LAND, LOR, LXOR, DADD, DSUB, DMUL, DDIV, DREM)
            set(1, DUP, DUP_X1, DUP_X2, I2L, I2D, F2L, F2D)
            set(-1, IADD, ISUB, IMUL, IDIV, IREM, IAND, IOR, IXOR, ISHL, ISHR, IUSHR, LSHL, LSHR, LUSHR, FADD, FSUB, FMUL, FDIV, FREM)
            set(-1, FCMPL, FCMPG, L2I, L2F, D2I, D2F)
        }.concatToString()

        private fun push(out: InsnList, n: Int) {
            out.add(when (n) {
                in -1..5 -> InsnNode(ICONST_0 + n)
                in -128..127 -> IntInsnNode(BIPUSH, n)
                in -32768..32767 -> IntInsnNode(SIPUSH, n)
                else -> LdcInsnNode(n)
            })
        }

        private val OBJECT = BasicValue.REFERENCE_VALUE

        /** [dim] dimensions of Object (none: Object). */
        private fun objects(dim: Int): BasicValue = if (dim <= 0) OBJECT else BasicValue(Type.getType("[".repeat(dim) + "Ljava/lang/Object;"))

        /**
         * What a local holding [a] on one path and [b] on another holds: as the class writer's frames have it
         * (JitClassWriter: two classes have Object in common), which is what the verifier checks the code against.
         */
        fun join(a: BasicValue, b: BasicValue): BasicValue {
            if (a === b) return a
            if (a is Fresh || b is Fresh) return BasicValue.UNINITIALIZED_VALUE
            if (a == b) return a
            val ta = a.type
            val tb = b.type
            if (ta == null || tb == null || !a.isReference || !b.isReference) return BasicValue.UNINITIALIZED_VALUE
            if (ta == BasicInterpreter.NULL_TYPE) return b
            if (tb == BasicInterpreter.NULL_TYPE) return a
            val da = if (ta.sort == Type.ARRAY) ta.dimensions else 0
            val db = if (tb.sort == Type.ARRAY) tb.dimensions else 0
            val pa = da > 0 && ta.elementType.sort != Type.OBJECT
            val pb = db > 0 && tb.elementType.sort != Type.OBJECT
            return when {
                da == db && !pa && !pb -> objects(da)
                da == db && pa && pb -> objects(da - 1)
                else -> objects(minOf(if (pa) da - 1 else da, if (pb) db - 1 else db))
            }
        }
    }
}

/**
 * The basic blocks of a method's code: where each starts, where it goes on, the exception ranges it is in, and the
 * locals live where it starts (a wide local by its first slot). A block in a range has the handler's live locals live
 * throughout: an exception leaves from any instruction.
 */
internal class Flow(list: InsnList, private val tcbs: List<TryCatchBlockNode>, leaders: List<LabelNode>) {
    @JvmField val code: Array<AbstractInsnNode> = list.toArray()
    @JvmField val nb: Int
    /** The first instruction of each block, and the code's length last. */
    @JvmField val start: IntArray
    @JvmField val blockOf: IntArray
    /** The last instruction of each block that is one (-1: labels only). */
    @JvmField val last: IntArray
    @JvmField val succs: Array<IntArray>
    /** Whether the block goes on into the next one (also as one of a conditional jump's two ways). */
    @JvmField val falls: BooleanArray
    /** The exception ranges each block is in, as indices of the method's table, in its order. */
    @JvmField val handlers: Array<IntArray>
    @JvmField val nLocals: Int
    @JvmField val liveIn: Array<BitSet>

    init {
        val n = code.size
        val leader = BooleanArray(n + 1)
        leader[0] = true
        fun mark(l: LabelNode) {
            leader[list.indexOf(l)] = true
        }
        var maxLocal = 4
        for (i in 0 until n) {
            when (val insn = code[i]) {
                is JumpInsnNode -> {
                    if (insn.opcode == JSR) throw JitBailout("split: jsr")
                    mark(insn.label)
                    leader[i + 1] = true
                }
                is TableSwitchInsnNode -> {
                    mark(insn.dflt)
                    insn.labels.forEach(::mark)
                    leader[i + 1] = true
                }
                is LookupSwitchInsnNode -> {
                    mark(insn.dflt)
                    insn.labels.forEach(::mark)
                    leader[i + 1] = true
                }
                is VarInsnNode -> {
                    if (insn.opcode == RET) throw JitBailout("split: ret")
                    maxLocal = maxOf(maxLocal, insn.`var` + 2)
                }
                is IincInsnNode -> maxLocal = maxOf(maxLocal, insn.`var` + 2)
                is InsnNode -> if (insn.opcode in IRETURN..RETURN || insn.opcode == ATHROW) leader[i + 1] = true
            }
        }
        for (t in tcbs) {
            mark(t.start)
            mark(t.end)
            mark(t.handler)
        }
        for (l in leaders) mark(l)
        nLocals = maxLocal
        var count = 0
        for (i in 0 until n) if (leader[i]) count++
        nb = count
        start = IntArray(nb + 1)
        blockOf = IntArray(n)
        var b = -1
        for (i in 0 until n) {
            if (leader[i]) start[++b] = i
            blockOf[i] = b
        }
        start[nb] = n
        last = IntArray(nb) { -1 }
        falls = BooleanArray(nb)
        succs = Array(nb) { k ->
            var l = start[k + 1] - 1
            while (l >= start[k] && code[l].opcode < 0) l--
            if (l >= start[k]) last[k] = l
            val t = if (l >= start[k]) code[l] else null
            fun blk(x: LabelNode) = blockOf[list.indexOf(x)]
            val next = k + 1 < nb
            when {
                t is JumpInsnNode && t.opcode == GOTO -> intArrayOf(blk(t.label))
                t is JumpInsnNode -> {
                    falls[k] = next
                    val j = blk(t.label)
                    if (next && j != k + 1) intArrayOf(j, k + 1) else intArrayOf(j)
                }
                t is TableSwitchInsnNode -> (t.labels.map { blk(it) } + blk(t.dflt)).distinct().toIntArray()
                t is LookupSwitchInsnNode -> (t.labels.map { blk(it) } + blk(t.dflt)).distinct().toIntArray()
                t != null && (t.opcode in IRETURN..RETURN || t.opcode == ATHROW) -> NONE
                else -> {
                    falls[k] = next
                    if (next) intArrayOf(k + 1) else NONE
                }
            }
        }
        val hs = arrayOfNulls<ArrayList<Int>>(nb)
        for ((ti, t) in tcbs.withIndex()) {
            for (k in blockOf[list.indexOf(t.start)] until blockOf[list.indexOf(t.end)]) (hs[k] ?: ArrayList<Int>().also { hs[k] = it }).add(ti)
        }
        handlers = Array(nb) { k -> hs[k]?.toIntArray() ?: NONE }
        // what each block reads before it assigns it, and what it assigns
        val uses = arrayOfNulls<IntArray>(nb)
        val defs = arrayOfNulls<IntArray>(nb)
        val defined = IntArray(nLocals) { -1 }
        val used = IntArray(nLocals) { -1 }
        val u = ArrayList<Int>()
        val d = ArrayList<Int>()
        for (k in 0 until nb) {
            u.clear()
            d.clear()
            for (i in start[k] until start[k + 1]) {
                val insn = code[i]
                val v: Int
                val reads: Boolean
                val writes: Boolean
                when (insn) {
                    is VarInsnNode -> {
                        v = insn.`var`
                        reads = insn.opcode <= ALOAD
                        writes = !reads
                    }
                    is IincInsnNode -> {
                        v = insn.`var`
                        reads = true
                        writes = true
                    }
                    else -> continue
                }
                if (reads && defined[v] != k && used[v] != k) {
                    used[v] = k
                    u.add(v)
                }
                if (writes && defined[v] != k) {
                    defined[v] = k
                    d.add(v)
                }
            }
            uses[k] = u.toIntArray()
            defs[k] = d.toIntArray()
        }
        liveIn = Array(nb) { BitSet() }
        val handlerBlock = IntArray(tcbs.size) { blockOf[list.indexOf(tcbs[it].handler)] }
        val tmp = BitSet(nLocals)
        var changed = true
        while (changed) {
            changed = false
            for (k in nb - 1 downTo 0) {
                tmp.clear()
                for (s in succs[k]) tmp.or(liveIn[s])
                for (v in defs[k]!!) tmp.clear(v)
                for (v in uses[k]!!) tmp.set(v)
                for (ti in handlers[k]) tmp.or(liveIn[handlerBlock[ti]])
                if (tmp != liveIn[k]) {
                    liveIn[k] = tmp.clone() as BitSet
                    changed = true
                }
            }
        }
    }

    private companion object {
        val NONE = IntArray(0)
    }
}
