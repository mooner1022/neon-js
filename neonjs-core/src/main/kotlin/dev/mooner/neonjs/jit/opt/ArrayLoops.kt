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
 * A handler (that of the loop's body, which closes the iterator) finds the array in the register's home and the index in
 * one of its own.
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
        /** The instructions whose exits hold it (or the calls' records they are in). */
        val exits = ArrayList<Inst>()
        /** The loop headers whose registers hold it. */
        val headers = ArrayList<Block>()
        /** The calls compiled inlined whose records have it among their caller's registers, with a block of each. */
        val calls = ArrayList<Pair<FrameState, Block>>()
        var other = false
    }

    private val uses = HashMap<Value, Uses>()

    fun run(): Boolean {
        val found = ArrayList<Inst>()
        for (b in g.blocks) for (i in b.insts) if (i.op == Op.GET_ITERATOR && i.c == 1 && i.state != null) found.add(i)
        var changed = false
        if (found.isNotEmpty()) {
            for (i in found) uses[i] = Uses()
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

    private fun findUses() {
        fun other(v: Value) {
            uses[v]?.other = true
        }
        fun exit(i: Inst) {
            var s = i.state
            while (s != null) {
                for (v in s.values) uses[v]?.exits?.let { if (it.lastOrNull() !== i) it.add(i) }
                s = s.site?.callerState
            }
        }
        val sites = HashSet<InlineSite>()
        for (b in g.blocks) {
            for (p in b.phis) p.inputs.forEach(::other)
            b.entryRegs?.let { e -> for (v in e) uses[v]?.headers?.let { if (it.lastOrNull() !== b) it.add(b) } }
            for (i in b.insts) {
                for ((k, v) in i.inputs.withIndex()) {
                    val u = uses[v] ?: continue
                    when {
                        k > 0 -> u.other = true
                        i.op == Op.ITER_STEP && i.c == 0 && i.state != null -> u.steps.add(i)
                        i.op == Op.ITER_CLOSE && i.state != null -> u.closes.add(i)
                        i.op == Ir.SET_HOME -> u.homes.add(i)
                        else -> u.other = true
                    }
                }
                exit(i)
            }
            var s = b.site
            while (s != null && sites.add(s)) {
                s.frame.forEach(::other)
                val c = s.callerState
                for (v in c.values) uses[v]?.calls?.let { if (it.lastOrNull()?.first !== c) it.add(c to b) }
                s = s.parent
            }
        }
    }

    /** What a handler takes of the iterator: its home read, and the closing. */
    private class Handler(val load: Inst, val closes: List<Inst>)

    private fun loop(it: Inst, u: Uses): Boolean {
        if (u.other || u.steps.isEmpty()) return false
        if (u.headers.any { h -> h.site == null }) {
            // (an activation that enters at a loop has the iterator)
            if (entered) {
                g.forLoops = true
                return false
            }
        }
        val handlers = HashMap<Block, Handler?>()
        for (s in u.homes) {
            val h = s.block!!.handler ?: return false
            if (h !in handlers) handlers[h] = handler(h, s.a, it, u) ?: if (h.insts.any { x -> x.op == Ir.LOAD_HOME && x.a == s.a }) return false else null
        }
        val index = Index(it, u)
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
        val homes = HashMap<Block, Int>()
        for (s in u.homes) {
            val h = handlers[s.block!!.handler!!]
            if (h == null) {
                s.inputs[0] = undefined
                continue
            }
            val home = homes.getOrPut(s.block!!.handler!!) {
                val load = Inst(Ir.LOAD_HOME, NO_VALUES, newHome(), 0, 0, h.load.pc, -1)
                load.hasResult = true
                insert(h.load.block!!, h.load.block!!.insts.indexOf(h.load) + 1, load)
                for (c in h.closes) c.inputs = arrayOf(h.load, load)
                load.a
            }
            s.inputs[0] = array
            s.block!!.let { b -> insert(b, b.insts.indexOf(s) + 1, Inst(Ir.SET_HOME, arrayOf(index.before(s)), home, 0, 0, -1, -1)) }
        }
        return true
    }

    /** What entry [h] and the code after do with home [r], where that is only to close the iterator [it]; null: more. */
    private fun handler(h: Block, r: Int, it: Inst, u: Uses): Handler? {
        val load = h.insts.singleOrNull { x -> x.op == Ir.LOAD_HOME && x.a == r } ?: return null
        // (every block it covers keeps this iterator there)
        for (b in g.blocks) if (b.handler === h) for (i in b.insts) if (i.op == Ir.SET_HOME && i.a == r && i !in u.homes) return null
        val closes = ArrayList<Inst>()
        for (b in g.blocks) {
            if (b.phis.any { p -> p.inputs.any { it === load } } || b.entryRegs?.any { it === load } == true) return null
            for (i in b.insts) {
                if (i.inputs.any { it === load }) if (i.op == Op.ITER_CLOSE_THROW) closes.add(i) else return null
                var s = i.state
                while (s != null) {
                    if (s.values.any { it === load }) return null
                    s = s.site?.callerState
                }
            }
            var s = b.site
            while (s != null) {
                if (s.callerState.values.any { it === load } || s.frame.any { it === load }) return null
                s = s.parent
            }
        }
        return Handler(load, closes)
    }

    /**
     * The index the iterator is at, wherever it is used: 0 where it is made, one more after each step; where ways meet with
     * several, a phi.
     */
    private inner class Index(private val it: Inst, private val u: Uses) {
        private val home = it.block!!
        private val zero = Const(0.0)
        private val starts = HashMap<Block, Value>()
        /** The index before each instruction that needs it. */
        private val known = HashMap<Inst, Value>()

        fun build() {
            val users = HashSet<Inst>()
            users.addAll(u.steps)
            users.addAll(u.exits)
            users.addAll(u.homes)
            val needed = LinkedHashSet<Block>()
            val work = ArrayDeque<Block>()
            for (i in users) work.add(i.block!!)
            work.addAll(u.headers)
            for ((_, b) in u.calls) work.add(b)
            while (work.isNotEmpty()) {
                val b = work.removeLast()
                if (b !== home && needed.add(b)) work.addAll(b.preds)
            }
            val ends = HashMap<Block, Value>()
            fun through(b: Block, from: Value) {
                var n = from
                for (i in b.insts.toList()) {
                    if (i in users) known[i] = n
                    if (i in u.steps) {
                        n = Inst(JsIr.NEXT_INDEX, arrayOf(n), 0, 0, 0, i.pc, i.stmt).also { x ->
                            x.hasResult = true
                            x.block = b
                            b.insts.add(b.insts.indexOf(i) + 1, x)
                        }
                    }
                }
                ends[b] = n
            }
            through(home, zero)
            for (b in g.blocks) if (b in needed) {
                val from = if (b.preds.size == 1 && !b.loopHeader) ends[b.preds[0]] else null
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
