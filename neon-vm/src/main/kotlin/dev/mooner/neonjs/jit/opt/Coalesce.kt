package dev.mooner.neonjs.jit.opt

import java.util.TreeMap

/**
 * Which values of a graph may share a JVM local with a phi they are an input of, so that the edge has nothing to copy
 * (IrCodegen.allocate). A loop that goes round from many places with many values (an interpreter's, or what an emulator
 * emits for a guest's code) is mostly such copies otherwise.
 *
 * A value's range is where it is held: positions are numbered through the blocks in their order, two an instruction (its
 * inputs are read at the first, its result is stored at the second), with one at a block's start for its phis and one at
 * its end for what its edges read. Values whose ranges do not meet may be in one local; the phis take their inputs into
 * their set one by one, those of the innermost loops first.
 *
 * It relies on the code of an instruction: it reads the inputs before it stores the result, and nowhere else but at the
 * instruction ([IrCodegen.storesLast]).
 */
internal class Coalesce(private val g: Graph, private val used: Set<Value>) {
    private val index = HashMap<Block, Int>()
    private val start = IntArray(g.blocks.size + 1)
    /** Values that keep a local of their own: read or stored in more places than their instructions say. */
    private val pinned = HashSet<Value>()

    private class Web(first: Value, val ranges: TreeMap<Int, Int>) {
        val values = arrayListOf(first)
    }

    private val webs = HashMap<Value, Web>()

    /** The sets of two values or more, each to have one local. */
    fun run(): List<List<Value>> {
        var at = 0
        for ((k, b) in g.blocks.withIndex()) {
            index[b] = k
            start[k] = at
            at += 2 * b.insts.size + 2
        }
        start[g.blocks.size] = at
        val phis = ArrayList<Phi>()
        for (b in g.blocks) for (p in b.phis) if (p in used) phis.add(p)
        if (phis.isEmpty()) return emptyList()
        pin()
        // the values that may move together, and where each is read
        val uses = HashMap<Value, ArrayList<Int>>()
        for (p in phis) {
            if (p in pinned) continue
            uses.getOrPut(p) { ArrayList() }
            for (v in p.inputs) if (v !is Const && v.kind == p.kind && v !in pinned) uses.getOrPut(v) { ArrayList() }
        }
        val def = HashMap<Value, Int>()
        for ((k, b) in g.blocks.withIndex()) {
            fun read(v: Value, at: Int) {
                if (v !is Const) expand(v) { uses[it]?.add(at) }
            }
            for (p in b.phis) if (p in uses) def[p] = start[k]
            for ((n, i) in b.insts.withIndex()) {
                val at0 = start[k] + 1 + 2 * n
                if (i in uses) def[i] = at0 + 1
                for (v in i.inputs) read(v, at0)
                // (a state is read where the instruction leaves the code, whose code may be past its result's store)
                i.state?.let { s ->
                    for (v in s.values) read(v, at0 + 1)
                    s.site?.let { for (v in it.values()) read(v, at0 + 1) }
                }
            }
            for (s in b.succs) {
                for (p in s.phis) for ((e, q) in s.preds.withIndex()) if (q === b) read(p.inputs[e], end(k))
            }
            // on-stack replacement stores every register the block starts with: each is there at the same time
            b.entryRegs?.let { regs -> for (v in regs) read(v, start[k]) }
        }
        for ((v, u) in uses) webs[v] = Web(v, ranges(v, def[v] ?: continue, u))
        val depth = depths()
        for (p in phis.sortedByDescending { depth[index[it.block]!!] }) {
            val own = webs[p] ?: continue
            for (e in p.inputs.indices.sortedByDescending { depth[index[p.block.preds[it]] ?: 0] }) {
                val v = p.inputs[e]
                if (v !is Const && v.kind == p.kind) merge(webs[p] ?: own, webs[v] ?: continue)
            }
        }
        // (in the order of the phis: the same graph gives the same code in every run, which an earlier run's counts are of)
        val out = java.util.LinkedHashSet<Web>()
        for (p in phis) webs[p]?.let { if (it.values.size > 1) out.add(it) }
        return out.map { it.values }
    }

    /** [v], or the values a virtual allocation is made from, without constants. */
    private fun expand(v: Value, f: (Value) -> Unit) {
        if (v is Const) return
        if (v is Inst && v.virtual) for (x in v.inputs) expand(x, f) else f(v)
    }

    private fun end(k: Int) = start[k + 1] - 1

    private fun pin() {
        for (b in g.blocks) {
            // (made again by an on-stack replacement entry, after the registers are read into their locals)
            for (e in listOf(b.loopEntry, b.dispatch)) if (e != null) {
                pinned.addAll(e.insts)
                pinned.addAll(e.phis)
            }
            // (an exception may leave a block anywhere)
            if (b.catchEntry || b.resumeEntry) pinned.addAll(b.insts)
            if (b.handler != null) {
                pinned.addAll(b.insts)
                pinned.addAll(b.phis)
            }
            b.site?.let { s -> for (v in s.values()) expand(v) { pinned.add(it) } }
        }
        for (v in used) if (v is Inst && v.virtual) pinned.add(v)
    }

    /** Where [v], stored at [def], is held for the reads [uses]: from and to, by the position it starts at. */
    private fun ranges(v: Value, def: Int, uses: List<Int>): TreeMap<Int, Int> {
        val out = TreeMap<Int, Int>()
        val home = blockAt(def)
        val seen = java.util.BitSet()
        val work = ArrayList<Block>()
        val last = HashMap<Int, Int>()
        fun reach(k: Int, to: Int) {
            last.merge(k, to, ::maxOf)
            if (seen.get(k)) return
            seen.set(k)
            work.addAll(g.blocks[k].preds)
        }
        var here = def
        for (u in uses) blockAt(u).let { k -> if (k == home && u >= def) here = maxOf(here, u) else reach(k, u) }
        while (work.isNotEmpty()) {
            val k = index[work.removeLast()]!!
            if (k == home) here = end(k) else reach(k, end(k))
        }
        out[def] = here
        // (blocks that follow one another make one range)
        var from = -1
        var to = -2
        var k = seen.nextSetBit(0)
        while (k >= 0) {
            if (start[k] != to + 1) {
                if (from >= 0) out[from] = to
                from = start[k]
            }
            to = last[k]!!
            k = seen.nextSetBit(k + 1)
        }
        if (from >= 0) out[from] = to
        return out
    }

    private fun blockAt(at: Int): Int {
        val k = java.util.Arrays.binarySearch(start, at)
        return if (k >= 0) k else -k - 2
    }

    private fun merge(a: Web, b: Web) {
        if (a === b) return
        val (into, from) = if (a.ranges.size >= b.ranges.size) a to b else b to a
        for ((s, e) in from.ranges) {
            val f = into.ranges.floorEntry(e)
            if (f != null && f.value >= s) return
        }
        into.ranges.putAll(from.ranges)
        into.values.addAll(from.values)
        for (v in from.values) webs[v] = into
    }

    /** How many loops each block is in, by the blocks between a header and the last that goes back to it. */
    private fun depths(): IntArray {
        val d = IntArray(g.blocks.size + 1)
        for ((k, b) in g.blocks.withIndex()) if (b.loopHeader) {
            val to = b.preds.maxOf { index[it] ?: k }
            d[k]++
            d[to + 1]--
        }
        for (k in 1 until d.size) d[k] += d[k - 1]
        return d
    }
}
