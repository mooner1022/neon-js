package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.runtime.Shape

/**
 * Objects made by `new` in place (JsIr.NEW_INSTANCE) are made where something first takes them, all at once, or not at
 * all (docs/OPTIMIZING_TIER.md): until then no code but this reaches one, its properties are values of the graph, and a
 * write only gives the slot another. What the interpreter needs at an exit there is a virtual object
 * (JsIr.HELD_OBJECT), one for each state of the object, which the exit allocates.
 *
 * That place is one, on every way to a use ([Place]): the last block, and the last instruction of it, before all that
 * takes the object as an object, in no loop the object was not made in. Everything before it has to see one state of the
 * object at each place, or the object is made earlier: one written on one way to a place only is made before.
 *
 * The states of exits in a call compiled inlined share that call's record ([InlineSite]: `this`, the arguments, what the
 * caller holds), which has the object itself; an exit before the object is made gets a copy of the records with the
 * object as it is there.
 */
internal class MadeObjects(
    private val g: Graph, private val kinds: Kinds,
    private val replace: (Value, Value) -> Unit, private val resolveAll: () -> Unit,
) {
    private val index = HashMap<Block, Int>()
    private val idom: Map<Block, Block>
    /** The blocks an activation entering at a loop runs again (Facts): nothing is made there. */
    private val again = HashSet<Block>()

    /** By the entry of a handler of a call compiled inlined: the blocks whose exceptions it takes. */
    private val covered: Map<Block, List<Block>> = g.blocks.filter { it.raises != null }.groupBy { it.raises!! }

    init {
        for ((k, b) in g.blocks.withIndex()) index[b] = k
        idom = IrVerifier.dominators(g, index)
        for (b in g.blocks) if (b.loopHeader && b.site == null) {
            b.loopEntry?.let { again.add(it) }
            b.dispatch?.let { again.add(it) }
        }
    }

    /** Before instruction [at] of [block]. */
    private data class Place(val block: Block, val at: Int)

    fun run(): Boolean {
        var changed = false
        // (the last made first: an object held by one not made any more is looked at after it, in the next round)
        for (round in 0 until MAX_ROUNDS) {
            val made = g.blocks.flatMap { b -> b.insts.filter { it.op == JsIr.NEW_INSTANCE } }
            if (made.isEmpty() || made.size > MAX_OBJECTS) break
            var gone = false
            for (o in made.asReversed()) {
                val r = Object(o).run()
                if (r != KEPT) changed = true
                if (r == GONE) gone = true
            }
            if (!gone) break
        }
        return changed
    }

    private fun dominates(a: Block, b: Block): Boolean {
        var x: Block? = b
        while (x != null) {
            if (x === a) return true
            val d = idom[x]
            x = if (d == null || d === x || index[d] == null) null else d
        }
        return false
    }

    /** The block all of whose ways to [b] pass, not one that runs again; null: none. */
    private fun above(b: Block): Block? {
        var d = idom[b]
        while (d != null && d in again) d = idom[d]
        return d?.takeIf { it in index }
    }

    private fun common(a: Block, b: Block): Block? {
        var x: Block? = a
        while (x != null && !dominates(x, b)) x = idom[x]?.takeIf { it in index }
        while (x != null && x in again) x = above(x)
        return x
    }

    private fun end(b: Block) = Place(b, b.insts.size - 1)

    /** Object [o]: where it is made, and what is before that. */
    private inner class Object(private val o: Inst) {
        private val home = o.block!!
        /** What needs the object made: each before the place given. */
        private val needs = ArrayList<Place>()
        /** Where it is made (null: nowhere), and the blocks reached from there without making another. */
        private var place: Place? = null
        private var after: Set<Block> = emptySet()
        /** Its version there. */
        private var here: Inst? = null

        /** The object's version before each instruction that sees it while it is not made: the one that wrote it last (or [o]). */
        private val seen = LinkedHashMap<Inst, Inst>()
        private val fields = HashMap<Inst, Array<Value>>()
        private val held = HashMap<Inst, Inst>()

        fun run(): Int {
            if (!findNeeds()) return KEPT
            for (round in 0 until 200) {
                val n = needs.size
                if (!findPlace()) return KEPT
                val p = place
                // (nothing between: made as it is)
                if (p != null && p.block === home && p.at <= home.insts.indexOf(o) + 1) return KEPT
                if (!findVersions()) return KEPT
                if (needs.size == n) return change()
            }
            return KEPT
        }

        /** The uses that take it as an object. False: it is seen where nothing can be made before. */
        private fun findNeeds(): Boolean {
            for (b in g.blocks) {
                for (p in b.phis) for ((k, v) in p.inputs.withIndex()) if (v === o) needs.add(end(b.preds[k]))
                // (a register where on-stack replacement enters: made before the loop)
                if (b.site == null && b.entryRegs?.any { it === o } == true) needs.add(end(above(b) ?: return false))
                for ((k, i) in b.insts.withIndex()) if (i.inputs.any { it === o } && !i.virtual && !access(i)) needs.add(Place(b, k))
            }
            return true
        }

        /** Whether [i], which takes the object, only reads or writes its slots, with nothing of it to check. */
        private fun access(i: Inst): Boolean {
            for (k in 1 until i.inputs.size) if (i.inputs[k] === o) return false
            return when (i.op) {
                JsIr.LOAD_SLOT, JsIr.STORE_SLOT -> i.c < 0 && i.state == null
                JsIr.ADD_SLOT, JsIr.ADD_SLOTS -> i.state == null
                JsIr.SLOT_CELL -> i.known and KnownShapes.SHAPE != 0
                else -> false
            }
        }

        /** Whether [i] reads or writes a slot of it, through a cell or not. */
        private fun of(i: Inst): Boolean = when (i.op) {
            JsIr.LOAD_SLOT, JsIr.STORE_SLOT, JsIr.ADD_SLOT, JsIr.ADD_SLOTS, JsIr.SLOT_CELL -> i.inputs[0] === o
            JsIr.CELL_LOAD, JsIr.CELL_STORE -> (i.inputs[0] as Inst).let { it.op == JsIr.SLOT_CELL && it.inputs[0] === o }
            else -> false
        }

        private fun writes(i: Inst) = (i.op == JsIr.STORE_SLOT || i.op == JsIr.ADD_SLOT || i.op == JsIr.ADD_SLOTS || i.op == JsIr.CELL_STORE) && of(i)

        private fun findPlace(): Boolean {
            place = null
            after = emptySet()
            if (needs.isEmpty()) return true
            var b: Block = needs[0].block
            for (n in needs) b = common(b, n.block) ?: return false
            if (b in again) b = above(b) ?: return false
            while (true) {
                if (!dominates(home, b)) return false
                // (in a loop it was made outside of: before that)
                after = reachedFrom(b)
                if (b === home || b !in after) break
                b = above(b) ?: return false
            }
            place = needs.filter { it.block === b }.minOfOrNull { it.at }?.let { Place(b, it) } ?: end(b)
            return true
        }

        private fun reachedFrom(b: Block): Set<Block> {
            val out = HashSet<Block>()
            val work = ArrayDeque<Block>()
            fun after(x: Block) {
                work.addAll(x.succs)
                x.raises?.let { work.add(it) }
            }
            after(b)
            while (work.isNotEmpty()) {
                val x = work.removeLast()
                if (x !== home && out.add(x)) after(x)
            }
            return out
        }

        /** The first instruction of [b] with the object made. */
        private fun madeFrom(b: Block): Int = place.let { p -> if (p == null) Int.MAX_VALUE else if (b === p.block) p.at else if (dominates(p.block, b)) 0 else Int.MAX_VALUE }

        /**
         * The versions seen while the object is not made; what sees none or several, or is reached with the object made
         * and not made, needs it made ([needs]). False where nothing helps.
         */
        private fun findVersions(): Boolean {
            seen.clear()
            fields.clear()
            val out = HashMap<Block, Any?>()
            val last = HashMap<Block, Inst>()
            fun entering(b: Block): Any? {
                var v: Any? = null
                fun from(x: Any?) {
                    if (x != null) v = if (v == null || v === x) x else SEVERAL
                }
                for (p in b.preds) from(out[p])
                // (an exception leaves a block anywhere: before a write of it or after)
                covered[b]?.forEach { from(if (last[it] != null) SEVERAL else out[it]) }
                return v
            }
            val from = g.blocks.associateWith { madeFrom(it) }
            for (b in g.blocks) for ((k, i) in b.insts.withIndex()) if (i === o || writes(i) && k < from[b]!!) last[b] = i
            do {
                var changed = false
                for (b in g.blocks) {
                    val v = last[b] ?: entering(b)
                    if (out[b] !== v) {
                        out[b] = v
                        changed = true
                    }
                }
            } while (changed)
            val superseded = HashSet<Inst>()
            val holders = ArrayList<Pair<Place, Inst>>()
            for (b in g.blocks) {
                var v = entering(b)
                for ((k, i) in b.insts.withIndex()) {
                    if (k >= from[b]!!) {
                        if (b === place!!.block) here = v as? Inst ?: return need(end(above(b) ?: return false))
                        break
                    }
                    if (i === o) {
                        v = o
                        continue
                    }
                    val of = of(i)
                    val holds = i.virtual && i.inputs.any { it === o }
                    // (a cell's exit is where the slot holds no number: not this one's)
                    if (!of && !holds && !(i.state != null && mentions(i.state!!))) continue
                    if (v !is Inst || b in after || !fits(i, v) || cellLeaves(i)) return need(Place(b, k))
                    seen[i] = v
                    // (it would hold another once the object is made, and must hold the last version)
                    if (holds) {
                        if (place != null) return need(Place(b, k))
                        holders.add(Place(b, k) to v)
                    }
                    if (writes(i)) {
                        superseded.add(v)
                        v = i
                    }
                }
            }
            for ((at, v) in holders) if (v in superseded) return need(at)
            return place == null || fieldsOf(here!!).size <= MAX_FIELDS
        }

        private fun need(p: Place): Boolean {
            needs.add(p)
            return true
        }

        /** Whether what [i] reads or writes of version [v] is there, a number for a cell. */
        private fun fits(i: Inst, v: Inst): Boolean {
            if (!of(i)) return true
            val f = fieldsOf(v)
            return when (i.op) {
                JsIr.ADD_SLOT, JsIr.ADD_SLOTS -> (g.data[i.b] as Shape).size == f.size + i.inputs.size - 1
                JsIr.SLOT_CELL, JsIr.CELL_LOAD -> i.b < f.size && kinds.system.isNumeric(kinds.of(f[i.b]))
                else -> i.b < f.size
            }
        }

        /** Whether [i] is a cell something uses where the object is made. */
        private fun cellLeaves(i: Inst): Boolean = i.op == JsIr.SLOT_CELL && i.inputs[0] === o && g.blocks.any { b ->
            b.phis.any { p -> p.inputs.any { it === i } } ||
                b.insts.withIndex().any { (k, x) -> x.inputs.any { it === i } && (x.op != JsIr.CELL_LOAD && x.op != JsIr.CELL_STORE || k >= madeFrom(b)) }
        }

        /** The properties version [v] has. */
        private fun fieldsOf(v: Inst): Array<Value> = fields[v] ?: when {
            v === o -> NO_VALUES
            v.op == JsIr.ADD_SLOT || v.op == JsIr.ADD_SLOTS -> arrayOf(*fieldsOf(seen[v]!!), *v.inputs.copyOfRange(1, v.inputs.size))
            else -> fieldsOf(seen[v]!!).copyOf().also { it[v.b] = v.inputs[1] }
        }.also { fields[v] = it }

        private fun shapeOf(v: Inst): Int = if (v === o) o.a else if (v.op == JsIr.ADD_SLOT || v.op == JsIr.ADD_SLOTS) v.b else shapeOf(seen[v]!!)

        private fun change(): Int {
            val p = place
            val at = p?.let { it.block.insts[it.at] }
            for ((i, v) in seen) {
                val s = i.state
                if (s != null && !(i.op == JsIr.SLOT_CELL && of(i)) && mentions(s)) i.state = Copies(heldAt(v)).state(s)
                if (i.virtual) for (k in i.inputs.indices) if (i.inputs[k] === o) i.inputs[k] = heldAt(v)
                if (i.op == JsIr.LOAD_SLOT && of(i) || i.op == JsIr.CELL_LOAD && of(i)) replace(i, fieldsOf(v)[i.b])
            }
            val gone = seen.keys.filterTo(HashSet<Inst>()) { writes(it) || it.op == JsIr.SLOT_CELL && of(it) }
            if (p == null) {
                // (what is left of it is in the calls' own records, which hold what the call began with)
                replace(o, heldAt(o))
            } else {
                home.insts.remove(o)
                o.block = p.block
                p.block.insts.add(p.block.insts.indexOf(at), o)
                val f = fieldsOf(here!!)
                if (f.isNotEmpty()) {
                    val all = Inst(JsIr.ADD_SLOTS, arrayOf(o, *f), o.a, shapeOf(here!!), -1, o.pc, o.stmt)
                    all.known = KnownShapes.SHAPE or KnownShapes.EXTENSIBLE or KnownShapes.CHAIN
                    all.origin = o.origin ?: (home.site?.code ?: g.code)
                    all.block = p.block
                    p.block.insts.add(p.block.insts.indexOf(at), all)
                }
            }
            for (b in g.blocks) b.insts.removeAll { it in gone }
            resolveAll()
            return if (p == null) GONE else MOVED
        }

        private fun heldAt(v: Inst): Inst = held.getOrPut(v) {
            Inst(JsIr.HELD_OBJECT, arrayOf(o.inputs[0], *fieldsOf(v)), shapeOf(v), 0, 0, v.pc, v.stmt).also { h ->
                h.hasResult = true
                h.virtual = true
                h.kind = kinds.result(h)
                val b = v.block!!
                h.block = b
                b.insts.add(b.insts.indexOf(v) + 1, h)
            }
        }

        /** Whether the interpreter gets the object at [s]. */
        private fun mentions(s: FrameState): Boolean = s.values.any { it === o } || s.site?.let { mentions(it) } == true

        private fun mentions(s: InlineSite): Boolean = s.frame.any { it === o } || mentions(s.callerState) || s.parent?.let { mentions(it) } == true

        private val copies = HashMap<Value, HashMap<InlineSite, InlineSite>>()

        /** Copies of states and the calls' records with [held] in place of the object; one for each, as exits alike are one. */
        private inner class Copies(private val held: Value) {
            private val sites = copies.getOrPut(held) { HashMap() }

            private fun value(v: Value) = if (v === o) held else v

            fun state(s: FrameState): FrameState = if (!mentions(s)) s else FrameState(s.pc, Array(s.values.size) { value(s.values[it]) }, s.site?.let { site(it) })

            private fun site(s: InlineSite): InlineSite = if (!mentions(s)) s else sites.getOrPut(s) {
                InlineSite(s.parent?.let { site(it) }, s.code, s.callPc, state(s.callerState), Array(s.frame.size) { value(s.frame[it]) }, s.flags).also {
                    it.quiet = s.quiet
                    it.hidden = s.hidden
                }
            }
        }
    }

    companion object {
        /** Objects a function makes at most for this to look at them, and properties of one: every exit that holds one has code to make it. */
        const val MAX_OBJECTS = 64
        const val MAX_FIELDS = 24
        private const val MAX_ROUNDS = 4
        private const val KEPT = 0
        private const val MOVED = 1
        private const val GONE = 2
        private val SEVERAL = Any()
        private val NO_VALUES = arrayOf<Value>()
    }
}
