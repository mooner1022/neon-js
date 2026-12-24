package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.Op

/**
 * A for-of of an array takes no iterator (docs/OPTIMIZING_TIER.md, "Array literals and patterns"): where the interpreter saw
 * nothing but arrays iterated by the original iterator (ValueProfile.iterated), the GET_ITERATOR checks that this is so
 * (JsIr.PLAIN_ITERABLE), each ITER_STEP compares an index of the graph with how many elements the array has and reads the
 * one there ([steps]), and an ITER_CLOSE checks that closing does nothing. The iterator's record is made at an exit only,
 * from the array and the index there (HELD_ITERATOR).
 *
 * An array read past its dense elements but not its end, or at a hole, leaves the code before the step. The array's length
 * and elements are read at each step, as the iterator reads them: the loop may change them. Whether iterating is what it
 * was is asked once, as the program would: the iterator's `next` is read as the loop starts.
 *
 * A handler (that of the loop's body, which closes the iterator; one of a `try` in the loop, whose code goes on in it) has
 * the array as any value, and the index from a home of its own ([Index]), unless it turns out to be one value too
 * (GraphBuilder.resolveHomes). In code that suspends the array comes from the register's home ([aliases]).
 */
internal class ArrayLoops(
    private val g: Graph,
    /** Whether an activation entering at a loop has to be let in: a loop of the function compiled keeps its iterator. */
    private val entered: Boolean,
    private val undefined: Const,
    private val newHome: () -> Int,
    private val replace: (Inst, Value) -> Unit,
) {
    private class Uses {
        val steps = ArrayList<Inst>()
        val closes = ArrayList<Inst>()
        val homes = ArrayList<Inst>()
        /** Where a handler closes it. */
        val throws = ArrayList<Inst>()
        /** The instructions whose exits hold it (or the calls' records they are in). */
        val exits = ArrayList<Inst>()
        /** The loop headers whose registers hold it. */
        val headers = ArrayList<Block>()
        /** The calls compiled inlined whose records have it among their caller's registers, with a block of each. */
        val calls = ArrayList<Pair<FrameState, Block>>()
        var other = false
    }

    private val uses = HashMap<Value, Uses>()
    /** What the entries of handlers read of a register's home that held one iterator all through the handler's range: which. */
    private val aliases = HashMap<Value, Inst>()

    fun run(): Boolean {
        val found = ArrayList<Inst>()
        for (b in g.blocks) for (i in b.insts) if (i.op == Op.GET_ITERATOR && i.c == 1 && i.state != null) found.add(i)
        var changed = false
        if (found.isNotEmpty()) {
            for (i in found) uses[i] = Uses()
            findAliases()
            findUses()
            for (i in found) if (loop(i, uses[i]!!)) changed = true
        }
        for (b in g.blocks) for (i in b.insts) if (i.op == Op.ITER_STEP || i.op == Op.ITER_CLOSE) i.state = null
        if (changed) steps()
        return changed
    }

    /**
     * Each ARRAY_STEP of an array and an index as what a loop over the indices would do: where the index is one of the dense
     * elements', the way on begins with reading the element (JsIr.ELEM_LOAD, whatever holds the elements), else the way out
     * with a check that this is the array's end (ARRAY_END). All leave for the interpreter before the step.
     */
    private fun steps() {
        for (b in g.blocks.toList()) {
            val s = b.insts.firstOrNull { it.op == JsIr.ARRAY_STEP } ?: continue
            val br = b.term
            if (br.op != Ir.BRANCH || br.a != Op.ITER_STEP || br.inputs[0] !== s) throw dev.mooner.neonjs.jit.JitBailout("a step without its branch")
            val (array, index) = s.inputs
            fun made(op: Int, a: Int, state: FrameState?, vararg inputs: Value) = Inst(op, arrayOf(*inputs), a, 0, 0, s.pc, s.stmt).also {
                it.hasResult = true
                it.state = state
            }
            // a block on the way to target [k]
            fun way(k: Int, vararg insts: Inst) {
                val to = br.targets[k]
                val n = Block(-1, to.pc, b.site)
                n.handler = b.handler
                n.insts.addAll(insts)
                n.insts.add(Inst(Ir.GOTO, NO_VALUES, 0, 0, 0, s.pc, -1).also { it.targets = listOf(to) })
                for (i in n.insts) i.block = n
                n.preds.add(b)
                to.preds[to.preds.indexOf(b)] = n
                br.targets = br.targets.mapIndexed { j, t -> if (j == k) n else t }
                g.blocks.add(g.blocks.indexOf(b) + 1, n)
            }
            val len = made(JsIr.DENSE_LEN, 0, null, array)
            val more = made(Op.LT, 0, null, index, len)
            // (boxed, unless they were not, or are checked to be numbers: IrBuilder.unboxedElements)
            val either = (b.site?.code ?: g.code).let { it.t2FailedAt(ElemForm.noted(it, s.pc)) }
            val form = if (either) ElemForm.EITHER else ElemForm.ARRAY
            val data = made(JsIr.ELEM_DATA, form, if (either) null else s.state, array)
            val nums = if (either) made(JsIr.ELEM_NUMS, 0, null, array) else null
            val e = if (nums != null) made(JsIr.ELEM_LOAD, form, s.state, data, index, nums, len) else made(JsIr.ELEM_LOAD, form, s.state, data, index)
            e.known = JsIr.ELEM_WITHIN
            way(1, *listOfNotNull(data, nums, e).toTypedArray())
            way(0, made(JsIr.ARRAY_END, 0, s.state, array, index).also { it.hasResult = false })
            val at = b.insts.indexOf(s)
            b.insts[at] = len
            b.insts.add(at + 1, more)
            len.block = b
            more.block = b
            b.insts.remove(br)
            b.insts.add(Inst(Ir.BRANCH, arrayOf(more), Op.JUMP_IF_FALSE, 0, 0, br.pc, br.stmt).also {
                it.targets = br.targets
                it.block = b
            })
            replace(s, e)
        }
    }

    private fun findAliases() {
        val entries = g.blocks.filter { b -> b.catchEntry && b.insts.any { it.op == Ir.LOAD_HOME } }
        if (entries.isEmpty()) return
        // by handler and home, what its range stores there
        val stored = HashMap<Pair<Block, Int>, HashSet<Value>>()
        for (b in g.blocks) for (i in b.insts) if (i.op == Ir.SET_HOME) stored.getOrPut((b.handler ?: continue) to i.a) { HashSet() }.add(i.inputs[0])
        // (a handler inside another's range hands on what it read)
        do {
            var more = false
            for (e in entries) for (l in e.insts) if (l.op == Ir.LOAD_HOME && l !in aliases) {
                val of = stored[e to l.a]?.map { v -> if (v in uses) v as Inst else aliases[v] }?.distinct()?.singleOrNull() ?: continue
                aliases[l] = of
                more = true
            }
        } while (more)
    }

    private fun findUses() {
        fun other(v: Value) {
            uses[aliases[v] ?: v]?.other = true
        }
        fun exit(i: Inst) {
            var s = i.state
            while (s != null) {
                for (v in s.values) if (v in aliases) other(v) else uses[v]?.exits?.let { if (it.lastOrNull() !== i) it.add(i) }
                s = s.site?.callerState
            }
        }
        val sites = HashSet<InlineSite>()
        for (b in g.blocks) {
            for (p in b.phis) p.inputs.forEach(::other)
            b.entryRegs?.let { e -> for (v in e) if (v in aliases) other(v) else uses[v]?.headers?.let { if (it.lastOrNull() !== b) it.add(b) } }
            for (i in b.insts) {
                for ((k, v) in i.inputs.withIndex()) {
                    val u = uses[aliases[v] ?: v] ?: continue
                    when {
                        k > 0 -> u.other = true
                        i.op == Ir.SET_HOME -> u.homes.add(i)
                        i.op == Op.ITER_CLOSE_THROW && i.inputs.size == 1 -> u.throws.add(i)
                        v in aliases -> u.other = true
                        i.op == Op.ITER_STEP && i.c == 0 && i.state != null -> u.steps.add(i)
                        i.op == Op.ITER_CLOSE && i.state != null -> u.closes.add(i)
                        else -> u.other = true
                    }
                }
                exit(i)
            }
            var s = b.site
            while (s != null && sites.add(s)) {
                s.frame.forEach(::other)
                val c = s.callerState
                for (v in c.values) if (v in aliases) other(v) else uses[v]?.calls?.let { if (it.lastOrNull()?.first !== c) it.add(c to b) }
                s = s.parent
            }
        }
    }

    private fun loop(it: Inst, u: Uses): Boolean {
        if (u.other || u.steps.isEmpty()) return false
        if (u.headers.any { h -> h.site == null }) {
            // (an activation that enters at a loop has the iterator)
            if (entered) {
                g.forLoops = true
                return false
            }
        }
        // a handler that reads a home it is kept in, for this one or another
        fun loads(s: Inst) = s.block!!.handler!!.insts.filter { x -> x.op == Ir.LOAD_HOME && x.a == s.a }
        for (s in u.homes) if (s.block!!.handler == null || loads(s).any { l -> aliases[l] !== it }) return false
        val index = Index(it, u)
        if (!index.find()) return false
        val at = it.block!!
        fun insert(b: Block, k: Int, i: Inst): Inst {
            i.block = b
            b.insts.add(k, i)
            return i
        }
        // (each instruction becomes what is in its place: the exits of the loops around this one hold their iterators)
        insert(at, at.insts.indexOf(it), Inst(JsIr.PLAIN_ITERATION, NO_VALUES, 0, 0, 0, it.pc, it.stmt)).state = it.state
        it.op = JsIr.PLAIN_ITERABLE
        it.c = 2
        val array = it
        index.build()
        val held = HashMap<Value, Inst>()
        // (made after what gives the index; the first with the array)
        fun held(n: Value): Inst = held.getOrPut(n) {
            Inst(JsIr.HELD_ITERATOR, arrayOf(array, n), 0, 0, 0, it.pc, it.stmt).also { h ->
                h.hasResult = true
                h.virtual = true
                when (n) {
                    is Phi -> insert(n.block, 0, h)
                    is Inst -> insert(n.block!!, n.block!!.insts.indexOf(n) + 1, h)
                    else -> insert(at, at.insts.indexOf(array) + 1, h)
                }
            }
        }
        fun hold(s: FrameState, n: Value) {
            for (k in s.values.indices) if (s.values[k] === it) s.values[k] = held(n)
        }
        for (i in u.exits) {
            var s = i.state
            while (s != null) {
                hold(s, index.before(i))
                s = s.site?.callerState
            }
        }
        for ((s, b) in u.calls) hold(s, index.at(b))
        for (h in u.headers) h.entryRegs!!.let { e -> for (n in e.indices) if (e[n] === it) e[n] = held(index.at(h)) }
        for (c in u.closes) {
            c.op = JsIr.PLAIN_ITERATION
            c.inputs = NO_VALUES
        }
        for (s in u.steps) {
            s.op = JsIr.ARRAY_STEP
            s.inputs = arrayOf(array, index.before(s))
        }
        for (c in u.throws) c.inputs = arrayOf(c.inputs[0], index.before(c))
        for (s in u.homes) if (loads(s).isEmpty()) s.inputs[0] = undefined
        return true
    }

    /**
     * The index the iterator is at, wherever it is used: 0 where it is made, one more after each step; where ways meet with
     * several, a phi; in a handler, what the code it covers stored last in a home for it.
     */
    private inner class Index(private val it: Inst, private val u: Uses) {
        private val home = it.block!!
        private val zero = Const(0.0)
        private val starts = HashMap<Block, Value>()
        /** The index before each instruction that needs it. */
        private val known = HashMap<Inst, Value>()
        private val users = HashSet<Inst>()
        private val needed = LinkedHashSet<Block>()

        /** Finds the blocks it is needed in; false where it is not known in one. */
        fun find(): Boolean {
            users.addAll(u.steps)
            users.addAll(u.exits)
            users.addAll(u.throws)
            val work = ArrayDeque<Block>()
            for (i in users) work.add(i.block!!)
            work.addAll(u.headers)
            for ((_, b) in u.calls) work.add(b)
            while (work.isNotEmpty()) {
                val b = work.removeLast()
                if (b === home || !needed.add(b)) continue
                val from = if (b.catchEntry) g.blocks.filter { x -> x.handler === b } else b.preds
                if (from.isEmpty() || b.catchEntry && home in from) return false
                work.addAll(from)
            }
            return true
        }

        fun build() {
            val ends = HashMap<Block, Value>()
            val homes = HashMap<Block, Int>()
            for (b in needed) if (b.catchEntry) homes[b] = newHome()
            fun through(b: Block, from: Value) {
                var n = from
                val kept = homes[b.handler]
                fun keep(at: Int) {
                    if (kept != null) b.insts.add(at, Inst(Ir.SET_HOME, arrayOf(n), kept, 0, 0, -1, -1).also { x -> x.block = b })
                }
                keep(0)
                for (i in b.insts.toList()) {
                    if (i in users) known[i] = n
                    if (i in u.steps) {
                        n = Inst(JsIr.NEXT_INDEX, arrayOf(n), 0, 0, 0, i.pc, i.stmt).also { x ->
                            x.hasResult = true
                            x.block = b
                            b.insts.add(b.insts.indexOf(i) + 1, x)
                        }
                        keep(b.insts.indexOf(n) + 1)
                    }
                }
                ends[b] = n
            }
            through(home, zero)
            for (b in g.blocks) if (b in needed) {
                val from = if (b.catchEntry) Inst(Ir.LOAD_HOME, NO_VALUES, homes[b]!!, 0, 0, b.pc, -1).also { l ->
                    l.hasResult = true
                    l.block = b
                    b.insts.add(b.insts.indexOfFirst { x -> x.op == Ir.CATCH_VALUE } + 1, l)
                } else if (b.preds.size == 1 && !b.loopHeader) ends[b.preds[0]] else null
                starts[b] = from ?: Phi(b).also { b.phis.add(it) }
                through(b, starts[b]!!)
            }
            for (b in needed) (starts[b] as? Phi)?.let { p -> if (p.block === b && p.inputs.isEmpty()) for (from in b.preds) p.inputs.add(ends[from]!!) }
        }

        fun before(i: Inst): Value = known[i]!!

        fun at(h: Block): Value = starts[h] ?: zero
    }

    private companion object {
        val NO_VALUES = arrayOf<Value>()
    }
}
