package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.runtime.Shape

/**
 * Objects made in place (JsIr.NEW_INSTANCE) on each of the ways to a block, one of which it goes on with (the results of
 * two classes' methods, compiled inlined; `c ? { x: 1 } : { x: 2 }`), are one object made there, whose properties are
 * phis of theirs: where they are of one shape and nothing but the block took them. Those made before have no use then,
 * and this one is looked at as any other ([MadeObjects]); a phi of objects takes them, and all had to be made for it.
 */
internal class MergedObjects(private val g: Graph, private val replace: (Value, Value) -> Unit, private val resolveAll: () -> Unit) {
    private val index = HashMap<Block, Int>()
    private lateinit var idom: Map<Block, Block>

    fun run(): Boolean {
        var changed = false
        // (what is merged may be merged again, further on)
        for (round in 0 until MAX_ROUNDS) {
            if (!once()) break
            resolveAll()
            changed = true
        }
        return changed
    }

    private fun once(): Boolean {
        val merges = g.blocks.flatMap { b -> if (b.loopHeader || b.catchEntry || b.resumeEntry) emptyList() else b.phis.filter { p -> p.inputs.size > 1 && p.inputs.all { it.made() } } }
        if (merges.isEmpty()) return false
        if (index.isEmpty()) {
            for ((k, b) in g.blocks.withIndex()) index[b] = k
            idom = IrVerifier.dominators(g, index)
        }
        return merges.any { merge(it) }
    }

    private fun Value.made() = this is Inst && op == JsIr.NEW_INSTANCE

    /** One object in place of [p]; false: not so, and nothing changed. */
    private fun merge(p: Phi): Boolean {
        val b = p.block
        if (b.preds.any { index[it]!! >= index[b]!! }) return false
        val phis = b.phis.filter { q -> q.inputs.indices.all { q.inputs[it] === p.inputs[it] } }
        val ways = p.inputs.indices.map { k -> Made(p.inputs[k] as Inst, b.preds[k]).takeIf { it.look(b, phis) } ?: return false }
        val first = ways[0]
        if (ways.any { it.shape !== first.shape }) return false
        fun one(of: (Made) -> Value): Value {
            val v = of(first)
            return if (ways.all { of(it) === v }) v else Phi(b).also { n ->
                b.phis.add(n)
                for (w in ways) n.inputs.add(of(w))
            }
        }
        // (after the end of the calls whose results they are)
        var at = b.insts.indexOfFirst { it.op != Ir.INLINE_EXIT }
        val next = b.insts[at]
        fun add(op: Int, inputs: Array<Value>, a: Int, to: Int, c: Int) = Inst(op, inputs, a, to, c, if (next.pc >= 0) next.pc else b.pc, next.stmt).also {
            it.block = b
            b.insts.add(at++, it)
        }
        val o = add(JsIr.NEW_INSTANCE, arrayOf(one { it.o.inputs[0] }), first.o.a, 0, 0)
        o.hasResult = true
        for (k in first.fields.indices) add(JsIr.ADD_SLOT, arrayOf(o, one { it.fields[k] }), if (k == 0) first.o.a else first.shapes[k - 1], first.shapes[k], -1)
        for (q in phis) replace(q, o)
        return true
    }

    /** Object [o] as it is at the end of [pred]. */
    private inner class Made(val o: Inst, private val pred: Block) {
        val fields = ArrayList<Value>()
        /** The shapes it had, each property added (their numbers in the graph's data). */
        val shapes = ArrayList<Int>()
        var shape = g.data[o.a] as Shape

        /** Whether nothing else has it than [phis] of [to], and what was written to it is known there. */
        fun look(to: Block, phis: List<Phi>): Boolean {
            if (!freshAt(to)) return false
            val writes = ArrayList<Inst>()
            for (x in g.blocks) {
                if (x.phis.any { q -> q !in phis && q.inputs.any { it === o } } || x.entryRegs?.any { it === o } == true) return false
                for (i in x.insts) for ((k, v) in i.inputs.withIndex()) if (v === o) {
                    if (k > 0) return false
                    when (i.op) {
                        JsIr.LOAD_SLOT, JsIr.CHECK_SHAPE, JsIr.CHECK_ABSENT -> {}
                        JsIr.ADD_SLOT, JsIr.STORE_SLOT -> if (dominates(x, pred)) writes.add(i) else return false
                        else -> return false
                    }
                }
            }
            if (shape.size != 0) return false
            // (each on every way there, so one after the other)
            for (w in writes) {
                if (g.data[w.a] !== shape) return false
                if (w.op == JsIr.STORE_SLOT) {
                    if (w.c >= 0 || w.b >= fields.size) return false
                    fields[w.b] = w.inputs[1]
                } else {
                    shape = g.data[w.b] as Shape
                    fields.add(w.inputs[1])
                    shapes.add(w.b)
                    if (shape.size != fields.size || fields.size > MadeObjects.MAX_FIELDS) return false
                }
            }
            return true
        }

        /** Whether it is another each time the program comes from [pred] to [to]: none is there twice, written in between. */
        private fun freshAt(to: Block): Boolean {
            val home = o.block!!
            val seen = HashSet<Block>()
            val work = ArrayDeque(listOf(to))
            while (work.isNotEmpty()) {
                val x = work.removeLast()
                if (x === home || !seen.add(x)) continue
                if (x === pred) return false
                work.addAll(x.succs)
                x.raises?.let { work.add(it) }
            }
            return true
        }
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

    private companion object {
        const val MAX_ROUNDS = 32
    }
}
