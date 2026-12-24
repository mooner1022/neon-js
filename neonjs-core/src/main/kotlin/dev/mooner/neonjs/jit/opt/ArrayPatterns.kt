package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.builtins.Direct
import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.runtime.JSArray
import dev.mooner.neonjs.runtime.Shape

/**
 * Array literals and array patterns (`[a, b] = [b, a]`, `const [k, v] = entry`, `const [q, r] = divmod(x, y)`) without
 * the objects between them (docs/OPTIMIZING_TIER.md):
 *
 * - A literal's NEW_ARRAY and ARRAY_PUSHes become one ARRAY_LITERAL of its elements. States that hold the array half
 *   made hold a virtual literal of the elements so far.
 * - A pattern's GET_ITERATOR, steps and ITER_CLOSE become reads of the array's elements, where nothing between them can
 *   run code of the program, throw, or change what iterating an array is: then the iterator is not seen by anything, and
 *   the pattern's handler (which closes it) is not reached. What the iteration is is checked once, at the start; an
 *   element that is not there exits, before its step. States hold a virtual iterator record.
 * - A literal only a pattern reads is not made: its elements are the values it is made of. Nor is one whose length and
 *   elements it has are all that is read of it (an inlined call's rest parameter, a pair returned by one), and passed
 *   on by a spread argument or `apply`.
 */
internal class ArrayPatterns(private val g: Graph, private val undefined: Value, private val replace: (Value, Value) -> Unit) {
    /**
     * What reads each value: instructions, [OTHER] for a phi or an on-stack replacement entry, and [FRAME] for the frame of
     * a call compiled inlined (its arguments, which only an exit makes, as its states' values).
     */
    private val uses = HashMap<Value, ArrayList<Any>>()
    private val gone = HashSet<Inst>()
    private var changed = false

    fun run(): Boolean {
        val news = ArrayList<Inst>()
        val iterators = ArrayList<Inst>()
        for (b in g.blocks) for (i in b.insts) when (i.op) {
            Op.NEW_ARRAY -> if (b.site?.hosted != true) news.add(i)
            Op.GET_ITERATOR -> iterators.add(i)
        }
        if (news.isEmpty() && iterators.isEmpty()) return false
        findUses()
        for (n in news) literal(n)
        // (one of others first: what is read of it may be one)
        for (n in news) (lastOf[n]?.let { resolved[it] } as? Inst)?.let { reads(it) }
        // (the inner patterns first: what they leave runs no code)
        for (i in iterators.asReversed()) pattern(i)
        // the states left on instructions that stay as they were
        for (b in g.blocks) {
            for (i in b.insts) if (i !in gone && (i.op == Op.GET_ITERATOR || i.op == Op.ITER_STEP_U || i.op == Op.ITER_REST)) i.state = null
            if (gone.isNotEmpty()) b.insts.removeAll { it in gone }
        }
        return changed
    }

    private fun findUses() {
        fun use(v: Value, by: Any) {
            if (v is Inst) uses.getOrPut(v) { ArrayList(2) }.add(by)
        }
        val sites = HashSet<InlineSite>()
        for (b in g.blocks) {
            for (p in b.phis) for (v in p.inputs) use(v, OTHER)
            b.entryRegs?.let { e -> if (b.site == null) for (v in e) use(v, OTHER) }
            for (i in b.insts) for (v in i.inputs) use(v, i)
            var s = b.site
            while (s != null && sites.add(s)) {
                for (v in s.frame) use(v, FRAME)
                s = s.parent
            }
        }
    }

    // -------------------------------------------------------------------------------------------- literals

    private fun literal(first: Inst) {
        val pushes = ArrayList<Inst>()
        var last = first
        while (pushes.size < MAX_ELEMENTS) {
            val next = uses[last]?.singleOrNull() as? Inst ?: break
            if (next.op != Op.ARRAY_PUSH || next.inputs[0] !== last || next.inputs[1] === last || next.block!!.site !== first.block!!.site) break
            pushes.add(next)
            last = next
        }
        if (pushes.isEmpty() && readings(first, NO_VALUES) == null) return
        lastOf[first] = last
        val values = Array(pushes.size) { pushes[it].inputs[1] }
        val made = HashMap<Value, Value>()
        fun make(at: Inst, n: Int, virtual: Boolean) {
            val l = Inst(JsIr.ARRAY_LITERAL, Array(n) { values[it] }, 0, 0, 0, at.pc, at.stmt)
            l.hasResult = true
            l.virtual = virtual
            insertAfter(at, l)
            gone.add(at)
            made[at] = l
            replace(at, l)
            for (v in l.inputs) if (v is Inst) uses.getOrPut(v) { ArrayList(2) }.apply { remove(at); add(l) }
            uses[at]?.let { uses[l] = it }
        }
        // (the array with no element yet is a literal of none; those half made only states hold)
        make(first, 0, pushes.isNotEmpty() || uses[first].isNullOrEmpty())
        // (nor is one nothing takes: the arguments of a call they were spread for)
        for ((k, p) in pushes.withIndex()) make(p, k + 1, k < pushes.size - 1 || uses[p].isNullOrEmpty())
        // (the last one's uses are read through [resolved])
        for ((k, v) in made) resolved[k] = v
        changed = true
    }

    private val resolved = HashMap<Value, Value>()

    /** The last push of each literal that is one ARRAY_LITERAL now. */
    private val lastOf = HashMap<Inst, Inst>()

    /**
     * What each instruction that takes the array of [elements] made at [made] reads of it: an element, its length, or null for
     * one that only leads to such; null: something else takes it, which may write it or keep it.
     */
    private fun readings(made: Inst, elements: Array<Value>): Map<Inst, Value?>? {
        val found = LinkedHashMap<Inst, Value?>()
        for (u in uses[made].orEmpty()) {
            if (u === FRAME) continue
            if (u !is Inst) return null
            if (u.virtual || u in gone) continue
            when (u.op) {
                JsIr.LENGTH -> found[u] = Const(elements.size.toDouble())
                JsIr.ELEM_OBJ -> {
                    if (u.a != ElemForm.ARRAY) return null
                    found[u] = null
                    for (d in uses[u].orEmpty()) {
                        if (d !is Inst || d.op != JsIr.ELEM_DATA && d.op != JsIr.ELEM_NUMS && d.op != JsIr.DENSE_LEN) return null
                        found[d] = null
                        for (e in uses[d].orEmpty()) {
                            // (of numbers alone: not one made here)
                            if (e !is Inst || e.op != JsIr.ELEM_LOAD || e.a == ElemForm.NUMS) return null
                            val key = (e.inputs[1] as? Const)?.value as? Double ?: return null
                            val k = key.toInt()
                            if (k !in elements.indices || k.toDouble() != key) return null
                            found[e] = elements[k]
                        }
                    }
                }
                JsIr.CHECK_CLASS -> {
                    if (u.a != 'A'.code) return null
                    found[u] = null
                    for (d in uses[u].orEmpty()) if (d !is Inst || !finds(d, u, elements.size)) return null else found[d] = oneOf(d, elements)
                }
                JsIr.ARRAY_OF -> {
                    if (u.a != elements.size && u.a >= 0) return null
                    found[u] = null
                    for (e in uses[u].orEmpty()) {
                        if (e !is Inst || e.op != JsIr.ARRAY_ITEM || e.inputs[0] !== u) return null
                        found[e] = elements.getOrNull(e.a) ?: if (e.b == 2) Const(dev.mooner.neonjs.runtime.Undefined) else return null
                    }
                }
                else -> return null
            }
        }
        return found
    }

    /** Whether [i] looks for a value among the elements of [array], and does no more with it. */
    private fun finds(i: Inst, array: Inst, size: Int): Boolean {
        if (i.op != JsIr.DIRECT || size > MOST_COMPARED || i.inputs.size != 2 || i.inputs[0] !== array || i.inputs[1] === array) return false
        val id = Direct.entries[i.a].id
        return id == Direct.ARRAY_INCLUDES || id == Direct.ARRAY_INDEX_OF
    }

    /** What [finds] gives, of the elements themselves. */
    private fun oneOf(i: Inst, elements: Array<Value>): Value =
        if (elements.isEmpty()) Const(if (Direct.entries[i.a].id == Direct.ARRAY_INCLUDES) false else -1.0)
        else Inst(JsIr.ONE_OF, arrayOf(i.inputs[1], *elements), if (Direct.entries[i.a].id == Direct.ARRAY_INCLUDES) 0 else 1, 0, 0, i.pc, i.stmt).also { it.hasResult = true }

    /** What is read of literal [l] through its prototype (a method, no property of its own) is read of the realm's Array.prototype. */
    private fun throughPrototype(l: Inst) {
        for (u in uses[l].orEmpty().toList()) {
            if (u !is Inst || u.op != JsIr.LOAD_SLOT || u.c < 0 || u in gone || u.state == null) continue
            val chain = g.data[u.c] as Array<*>
            if (chain.isEmpty() || (g.data[u.a] as Shape).ownerClass !== JSArray::class.java) continue
            val proto = Inst(JsIr.ARRAY_PROTO, NO_VALUES, u.a, 0, 0, u.pc, u.stmt)
            proto.hasResult = true
            proto.state = u.state
            insertBefore(u, proto)
            val load = Inst(JsIr.LOAD_SLOT, arrayOf(proto), g.dataIndex(chain[0]!!), u.b, if (chain.size == 1) -1 else g.dataIndex(chain.copyOfRange(1, chain.size)), u.pc, u.stmt)
            load.hasResult = u.hasResult
            load.state = u.state
            insertBefore(u, load)
            gone.add(u)
            replace(u, load)
            resolved[u] = load
            uses[proto] = arrayListOf(load)
            uses[u]?.let { uses[load] = it }
            changed = true
        }
    }

    /** Literal [l] not made, where all that takes it only reads it. */
    private fun reads(l: Inst) {
        if (l.op != JsIr.ARRAY_LITERAL || l.virtual) return
        throughPrototype(l)
        val found = readings(l, l.inputs) ?: return
        for ((i, x) in found) {
            if (x is Inst && x.op == JsIr.ONE_OF && x.block == null) {
                insertBefore(i, x)
                for (v in x.inputs) if (v is Inst) uses.getOrPut(v) { ArrayList(2) }.add(x)
            }
            if (i.op == JsIr.ARRAY_OF && i.b == 1) {
                insertBefore(i, Inst(JsIr.PLAIN_ITERATION, NO_VALUES, 0, 0, 0, i.pc, i.stmt).also { it.state = i.state })
            }
            gone.add(i)
            if (x == null) continue
            replace(i, x)
            resolved[i] = x
            if (x is Inst) uses[i]?.let { u -> uses.getOrPut(x) { ArrayList(2) }.addAll(u) }
        }
        l.virtual = true
        changed = true
    }

    private fun insertAfter(at: Inst, i: Inst) {
        val b = at.block!!
        i.block = b
        b.insts.add(b.insts.indexOf(at) + 1, i)
    }

    private fun insertBefore(at: Inst, i: Inst) {
        val b = at.block!!
        i.block = b
        b.insts.add(b.insts.indexOf(at), i)
    }

    // -------------------------------------------------------------------------------------------- patterns

    /** Where the walk over a pattern finds what it needs changed. */
    private class Region {
        /** The steps, the rest element's and the closing, with the number of steps before each. */
        val steps = LinkedHashMap<Inst, Int>()
        val closes = ArrayList<Inst>()
        val states = LinkedHashMap<FrameState, Int>()
        /** The step of a rest element, after which the iterator is done; -1: none. */
        var rest = -1
    }

    private fun pattern(it: Inst) {
        if (it.state == null) return
        val r = region(it) ?: return
        val source = it.inputs[0].let { v -> resolved[v] ?: v }
        val literal = source is Inst && source.op == JsIr.ARRAY_LITERAL && !source.virtual && uses[source]?.all { u -> u === it || u === FRAME } == true
        val entry = !literal && entryOnly(source, it, r)
        val check = Inst(if (literal) JsIr.PLAIN_ITERATION else JsIr.PLAIN_ITERABLE, if (literal) NO_VALUES else arrayOf(source), if (entry) 1 else 2, 0, 0, it.pc, it.stmt)
        check.state = it.state
        // (what is the realm's by itself: a loop checks that once, before it)
        if (!literal && !entry) insertBefore(it, Inst(JsIr.PLAIN_ITERATION, NO_VALUES, 0, 0, 0, it.pc, it.stmt).also { p -> p.state = it.state })
        check.hasResult = !literal
        if (entry) {
            (source as Inst).c = 1
            val held = Inst(JsIr.HELD_ENTRY, arrayOf(source), 0, 0, 0, it.pc, it.stmt).also { h ->
                h.hasResult = true
                h.virtual = true
                insertBefore(it, h)
            }
            it.state!!.values.let { v -> for (n in v.indices) if (v[n] === source) v[n] = held }
        }
        insertAfter(it, check)
        gone.add(it)
        val array: Value = if (literal) source else check
        val size = if (literal) (source as Inst).inputs.size else Int.MAX_VALUE
        // the record in the states, one virtual value per number of steps made
        val held = HashMap<Int, Inst>()
        fun record(k: Int) = held.getOrPut(k) {
            Inst(JsIr.HELD_ITERATOR, arrayOf(array), k, if (k > size || r.rest in 0 until k) 1 else 0, 0, it.pc, it.stmt).also { h ->
                h.hasResult = true
                h.virtual = true
                insertAfter(check, h)
            }
        }
        for ((s, k) in r.states) for (n in s.values.indices) if (s.values[n] === it) s.values[n] = record(k)
        for ((s, k) in r.steps) {
            gone.add(s)
            val v: Value = if (!literal) {
                Inst(if (s.op == Op.ITER_REST) JsIr.ARRAY_REST else JsIr.ARRAY_ITEM, arrayOf(array), k, if (entry) 1 else 0, 0, s.pc, s.stmt).also { e ->
                    e.state = s.state
                    e.hasResult = true
                    insertAfter(s, e)
                }
            } else if (s.op == Op.ITER_REST) {
                Inst(JsIr.ARRAY_LITERAL, (source as Inst).inputs.let { v -> if (k < v.size) v.copyOfRange(k, v.size) else NO_VALUES }, 0, 0, 0, s.pc, s.stmt).also { e ->
                    e.hasResult = true
                    insertAfter(s, e)
                }
            } else if (k < size) (source as Inst).inputs[k] else undefined
            uses[s]?.let { u -> if (v is Inst) uses.getOrPut(v) { ArrayList(2) }.addAll(u) }
            replace(s, v)
            resolved[s] = v
        }
        gone.addAll(r.closes)
        if (literal) (source as Inst).virtual = true
        // (the handler's copy, or the handler's own use of it: not reached from here)
        for (u in uses[it].orEmpty()) if (u is Inst && inHandler(u)) u.inputs[0] = undefined
        changed = true
    }

    /**
     * Whether [source] is the value of a for-of's step that nothing but the pattern [it] starts takes (and the loop's
     * branch, whether there is one; and the state before the pattern), and that pattern only elements 0 and 1 of it or
     * past them: then a Map's entry need not be an array.
     */
    private fun entryOnly(source: Value, it: Inst, r: Region): Boolean {
        if (source !is Inst || source.op != Op.ITER_STEP || r.rest >= 0) return false
        if (!uses[source].orEmpty().all { u -> u === it || u is Inst && u.op == Ir.BRANCH && u.block === source.block }) return false
        return inside(source, setOf(it.state!!))
    }

    /** Whether [u], which uses an iterator, does so for its handler or in it: that closes the iterator. */
    private fun inHandler(u: Inst) = u.op == Ir.SET_HOME || u.op == Op.ITER_CLOSE_THROW

    /** Whether no state but [states] holds [v]. */
    private fun inside(v: Value, states: Set<FrameState>): Boolean {
        val sites = HashSet<InlineSite>()
        for (x in g.blocks) {
            for (i in x.insts) {
                if (i in gone) continue
                var s = i.state
                while (s != null) {
                    if (s.values.any { w -> w === v } && s !in states) return false
                    s = s.site?.callerState
                }
            }
            var s = x.site
            while (s != null && sites.add(s)) {
                if (s.callerState.values.any { w -> w === v } && s.callerState !in states) return false
                s = s.parent
            }
        }
        return true
    }

    /**
     * The instructions of the pattern [it] starts, up to its ITER_CLOSE on every way: null unless they neither run code,
     * nor throw, nor change a shape, and nothing but they and exits' states there use the iterator.
     */
    private fun region(it: Inst): Region? {
        val r = Region()
        val entered = HashMap<Block, Int>()
        val work = ArrayDeque<Block>()
        // false: one state at two places
        fun state(s0: FrameState?, k: Int): Boolean {
            var s = s0
            while (s != null) {
                if (s.values.any { v -> v === it } && r.states.getOrPut(s) { k } != k) return false
                s = s.site?.callerState
            }
            return true
        }
        fun walk(b: Block, from: Int, k0: Int): Boolean {
            var k = k0
            for (n in from until b.insts.size) {
                val i = b.insts[n]
                if (i in gone) continue
                if (i.inputs.any { v -> v === it } && i.op != Ir.SET_HOME) when (i.op) {
                    Op.ITER_STEP_U, Op.ITER_REST -> {
                        if (i.state == null || !state(i.state, k)) return false
                        if (i.op == Op.ITER_REST) r.rest = k
                        r.steps[i] = k++
                        continue
                    }
                    Op.ITER_CLOSE -> {
                        r.closes.add(i)
                        return true
                    }
                    else -> return false
                }
                val f = if (i.virtual) 0 else g.ops.info(i.op).flagsOf(i)
                if (f and (OpInfo.RUNS_CODE or OpInfo.THROWS or OpInfo.WRITES_HEAP) != 0) return false
                if (!state(i.state, k)) return false
                if (i.isTerminator) {
                    if (i.targets.isEmpty()) return false
                    // (only exceptions go to the handlers' entries, and nothing here throws)
                    for (t in if (i.op == Ir.TRY) i.targets.take(1) else i.targets) {
                        val was = entered[t]
                        if (was == null) {
                            entered[t] = k
                            work.add(t)
                        } else if (was != k) return false
                    }
                    if (i.op == Ir.SUSPEND) return false
                }
            }
            return true
        }
        val b = it.block!!
        if (!walk(b, b.insts.indexOf(it) + 1, 0)) return null
        while (work.isNotEmpty()) {
            val x = work.removeFirst()
            if (x === b || x.resumeEntry) return null
            if (!walk(x, 0, entered[x]!!)) return null
        }
        if (r.closes.isEmpty()) return null
        // nothing outside uses the iterator, a state least of all
        for (u in uses[it].orEmpty()) if (u !is Inst || !(u in r.steps || u in r.closes || inHandler(u))) return null
        return if (inside(it, r.states.keys)) r else null
    }

    companion object {
        /** The most elements of a literal made at once: each is a value held until then, and in the exits before. */
        const val MAX_ELEMENTS = 16
        /** Elements of a literal a value is compared with in place, at most. */
        const val MOST_COMPARED = 16
        private val OTHER = Any()
        private val FRAME = Any()
        private val NO_VALUES = arrayOf<Value>()
    }
}
