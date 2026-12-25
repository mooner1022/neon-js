package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.jit.JT
import java.util.BitSet

/**
 * Which ELEM_NUMS of arrays that numbers are stored to ask for the elements without boxes ([Inst.known] 1: JSArray.wanted):
 * an array that is found with boxes there takes a box for each number stored, which only its having none ends.
 *
 * What was read of an array before ([JsIr.ELEM_DATA], ELEM_NUMS) is empty once its elements lie elsewhere, and an access by
 * it exits. Two values may be one array, so this is only done where nothing read of any array before is used after.
 */
internal class Unboxing(private val g: Graph, private val kinds: Kinds) {
    /** What holds elements, or that there are none without boxes, by number. */
    private val views = HashMap<Value, Int>()

    fun run() {
        val asking = HashSet<Value>()
        for (b in g.blocks) for (i in b.insts) {
            if (i.op == JsIr.ELEM_NUMS || i.op == JsIr.ELEM_DATA && (i.a == ElemForm.ARRAY || i.a == ElemForm.EITHER)) views[i] = views.size
            // (a constant's box is there)
            else if (i.op == JsIr.ELEM_STORE && i.a == ElemForm.EITHER && i.inputs[2] !is Const && JT.isNum(kinds.of(i.inputs[2]))) asking.add(i.inputs[3])
        }
        if (asking.isEmpty()) return
        val live = liveIn()
        for (b in g.blocks) {
            if (b.insts.none { it in asking }) continue
            val now = liveOut(b, live)
            for (i in b.insts.asReversed()) {
                views[i]?.let { now.clear(it) }
                if (i in asking && i.op == JsIr.ELEM_NUMS && views.none { (v, n) -> now.get(n) && !besides(v as Inst, i) }) i.known = 1
                read(i, now)
            }
        }
    }

    /** Whether [v] is the array's of [nums] itself, looked at only where that is null. */
    private fun besides(v: Inst, nums: Inst) = v.op == JsIr.ELEM_DATA && v.a == ElemForm.EITHER && v.inputs[0] === nums.inputs[0]

    private fun read(i: Inst, live: BitSet) {
        for (v in i.inputs) views[v]?.let { live.set(it) }
    }

    /** The views used after block [b], or in what handles an exception of it. */
    private fun liveOut(b: Block, live: Map<Block, BitSet>): BitSet {
        val out = BitSet()
        for (s in b.succs) {
            out.or(live[s]!!)
            val e = s.preds.indexOf(b)
            for (p in s.phis) views[p.inputs[e]]?.let { out.set(it) }
        }
        b.raises?.let { out.or(live[it]!!) }
        return out
    }

    private fun liveIn(): Map<Block, BitSet> {
        val live = HashMap<Block, BitSet>()
        for (b in g.blocks) live[b] = BitSet()
        do {
            var more = false
            for (b in g.blocks.asReversed()) {
                val now = liveOut(b, live)
                for (i in b.insts.asReversed()) {
                    views[i]?.let { now.clear(it) }
                    read(i, now)
                }
                // (an exception leaves the block anywhere in it)
                b.raises?.let { now.or(live[it]!!) }
                if (now != live[b]) {
                    live[b] = now
                    more = true
                }
            }
        } while (more)
        return live
    }
}
