package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.jit.JT

/**
 * `s += x` in a loop: the string is appended to in place (docs/OPTIMIZING_TIER.md, "Strings that grow in loops"), where the
 * code alone holds it. A string is immutable, so each `+=` made one, of which only the last is ever seen.
 *
 * An ADD of a string on such a cycle ([JsIr.APPENDS]) makes a Rope that this activation owns (a token of its own), and
 * appends to one it owns. What it made goes only to phis and further ADDs: any other instruction that takes such a value
 * is preceded by a [JsIr.CLOSE_STRING] of it, after which nobody owns it. An exit ends the activation, and with it the
 * token's use. In place is only right where nothing else reads the string as it was: an ADD after which another value
 * that may be the same string is still to be read (by an exit's state too) closes its operand first, and makes a new one.
 *
 * Runs last: nothing moves an instruction, or replaces a value, after it.
 */
internal class Appends(private val g: Graph, private val kinds: Kinds) {
    private val adds = LinkedHashSet<Inst>()
    /** What may be a string an ADD of [adds] made: those, and the phis they reach. */
    private val strings = HashSet<Value>()

    fun run() {
        find()
        if (adds.isEmpty()) return
        val live = liveOut()
        for ((k, b) in g.blocks.withIndex()) block(b, live[k])
    }

    private fun isAny(v: Value) = kinds.of(v) == JT.ANY

    /** The ADDs whose result comes to be their left operand again, of a string as far as is known. */
    private fun find() {
        val phisOf = HashMap<Value, ArrayList<Value>>()
        val candidates = ArrayList<Inst>()
        for (b in g.blocks) {
            for (p in b.phis) for (v in p.inputs) if (v !== p && (v is Phi || v is Inst && v.op == Op.ADD)) phisOf.getOrPut(v) { ArrayList(2) }.add(p)
            for (i in b.insts) if (i.op == Op.ADD && !i.virtual && isAny(i) && isAny(i.inputs[0])) candidates.add(i)
        }
        if (candidates.isEmpty()) return
        val lefts = HashMap<Value, ArrayList<Inst>>()
        for (i in candidates) lefts.getOrPut(i.inputs[0]) { ArrayList(2) }.add(i)
        for (a in candidates) {
            // (forwards from it: phis, and the ADDs that append to those)
            val seen = HashSet<Value>()
            val work = ArrayList<Value>()
            work.add(a)
            var cycle = false
            var string = textual(a.inputs[1])
            while (work.isNotEmpty() && seen.size < MOST) {
                val v = work.removeAt(work.size - 1)
                if (v is Phi) for (x in v.inputs) if (textual(x)) string = true
                for (c in lefts[v].orEmpty()) if (c === a) cycle = true else if (seen.add(c)) work.add(c)
                for (p in phisOf[v].orEmpty()) if (seen.add(p)) work.add(p)
            }
            if (cycle && string) adds.add(a)
        }
        val work = ArrayList<Value>(adds)
        while (work.isNotEmpty()) {
            val v = work.removeAt(work.size - 1)
            if (strings.add(v)) work.addAll(phisOf[v].orEmpty())
        }
        // (one a phi of another kind takes would be converted there: there is none, but the rest is left as it is then)
        if (strings.any { !isAny(it) }) {
            adds.clear()
            strings.clear()
        }
    }

    private fun textual(v: Value) = JsIr.isString(v) || v is Inst && (v.op == Op.CONCAT || v.op == Op.TO_PART)

    /** What of [strings] [v] is or, an allocation not made, holds. */
    private fun each(v: Value, seen: HashSet<Value>?, f: (Value) -> Unit) {
        if (v in strings) f(v)
        if (v is Inst && v.virtual) {
            val s = seen ?: HashSet()
            if (s.add(v)) for (x in v.inputs) each(x, s, f)
        }
    }

    private fun stateOf(i: Inst, f: (Value) -> Unit) {
        val s = i.state ?: return
        for (v in s.values) each(v, null, f)
        s.site?.values()?.forEach { each(it, null, f) }
    }

    /** [live] before block [b] from what is live after it. */
    private fun backwards(b: Block, live: HashSet<Value>) {
        for (i in b.insts.asReversed()) {
            live.remove(i)
            stateOf(i) { live.add(it) }
            if (!i.virtual) for (v in i.inputs) each(v, null) { live.add(it) }
        }
    }

    private fun liveOut(): Array<HashSet<Value>> {
        val at = HashMap<Block, Int>()
        for ((k, b) in g.blocks.withIndex()) at[b] = k
        val ins = Array(g.blocks.size) { HashSet<Value>() }
        val outs = Array(g.blocks.size) { HashSet<Value>() }
        do {
            var more = false
            for (k in g.blocks.indices.reversed()) {
                val b = g.blocks[k]
                val out = outs[k]
                // (what a handler of a call compiled inlined reads of before the call: wherever an exception leaves the block)
                b.raises?.let { h -> out.addAll(ins[at[h]!!]) }
                for (s in b.succs) {
                    for (v in ins[at[s]!!]) if (v !is Phi || v.block !== s) out.add(v)
                    val e = s.preds.indexOf(b)
                    for (p in s.phis) each(p.inputs[e], null) { out.add(it) }
                }
                val live = HashSet(out)
                backwards(b, live)
                if (ins[k].addAll(live)) more = true
            }
        } while (more)
        return outs
    }

    private fun block(b: Block, out: HashSet<Value>) {
        // where another value that may be the string appended to is read later
        val held = HashSet<Inst>()
        val live = HashSet(out)
        for (i in b.insts.asReversed()) {
            live.remove(i)
            if (i in adds && live.isNotEmpty()) held.add(i)
            stateOf(i) { live.add(it) }
            if (!i.virtual) for (v in i.inputs) each(v, null) { live.add(it) }
        }
        val closed = HashSet<Value>()
        var k = 0
        while (k < b.insts.size) {
            val i = b.insts[k]
            if (!i.virtual && !reads(i)) for ((n, x) in i.inputs.withIndex()) {
                if (n == 0 && i in adds && i !in held) continue
                each(x, null) { v ->
                    if (closed.add(v)) b.insts.add(k++, Inst(JsIr.CLOSE_STRING, arrayOf(v), 0, 0, 0, i.pc, i.stmt).also { it.block = b })
                }
            }
            if (i in adds) i.c = JsIr.APPENDS
            k++
        }
    }

    /** Whether [i] only looks at a string, and at nothing of it but its length. */
    private fun reads(i: Inst) = i.op == JsIr.LENGTH || i.op == Ir.BRANCH || i.op == Op.TYPEOF || i.op == JsIr.TYPEOF_IS

    private companion object {
        const val MOST = 200
    }
}
