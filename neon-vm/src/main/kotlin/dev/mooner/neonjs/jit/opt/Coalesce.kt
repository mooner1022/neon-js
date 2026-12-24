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
 * Values are told by their numbers ([Value.id], their places in [values]). It relies on the code of an instruction: it reads the inputs before it stores the result, and nowhere else but at the
 * instruction ([IrCodegen.storesLast]).
 */
internal class Coalesce(private val g: Graph, private val used: Set<Value>, private val values: List<Value>) {
    private val count = values.size
    private val index = HashMap<Block, Int>()
    private val start = IntArray(g.blocks.size + 1)
    /** Values that keep a local of their own: read or stored in more places than their instructions say. */
    private val pinned = java.util.BitSet(count)

    private class Web(first: Value, val ranges: TreeMap<Int, Int>) {
        val values = arrayListOf(first)
    }

    private val webs = arrayOfNulls<Web>(count)

    /** The sets of two values or more, each to have one local. */
    fun run(): List<List<Value>> {
        var at = 0
        for ((k, b) in g.blocks.withIndex()) {
            index[b] = k
            start[k] = at
            at += 2 * b.insts.size + 2
        }
        start[g.blocks.size] = at
        for ((k, b) in g.blocks.withIndex()) preds[k] = IntArray(b.preds.size) { index[b.preds[it]]!! }
        // (what a handler of a call compiled inlined reads of before the call is held all through what it covers)
        for ((k, b) in g.blocks.withIndex()) b.raises?.let { h -> index[h]!!.let { preds[it] = preds[it] + k } }
        val phis = ArrayList<Phi>()
        for (b in g.blocks) for (p in b.phis) if (p in used) phis.add(p)
        if (phis.isEmpty()) return emptyList()
        pin()
        // the values that may move together, and where each is read
        val uses = arrayOfNulls<Positions>(count)
        val moving = ArrayList<Value>()
        fun moves(v: Value) {
            if (!numbered(v) || pinned.get(v.id) || uses[v.id] != null) return
            uses[v.id] = Positions()
            moving.add(v)
        }
        for (p in phis) {
            if (pinned.get(p.id)) continue
            moves(p)
            for (v in p.inputs) if (v !is Const && v.kind == p.kind) moves(v)
        }
        val def = IntArray(count) { -1 }
        for ((k, b) in g.blocks.withIndex()) {
            fun read(v: Value, at: Int) {
                if (v is Inst && v.virtual) expand(v) { if (numbered(it)) uses[it.id]?.add(at) }
                else if (v !is Const && numbered(v)) uses[v.id]?.add(at)
            }
            for (p in b.phis) def[p.id] = start[k]
            for ((n, i) in b.insts.withIndex()) {
                val at0 = start[k] + 1 + 2 * n
                def[i.id] = at0 + 1
                for (v in i.inputs) read(v, at0)
                // (a state is read where the instruction leaves the code, whose code may be past its result's store)
                i.state?.let { s ->
                    for (v in s.values) read(v, at0 + 1)
                    s.site?.let { for (v in it.values()) read(v, at0 + 1) }
                }
            }
            for (s in b.succs) if (s.phis.isNotEmpty()) {
                for (e in s.preds.indices) if (s.preds[e] === b) for (p in s.phis) read(p.inputs[e], end(k))
            }
            // on-stack replacement stores every register the block starts with: each is there at the same time
            b.entryRegs?.let { regs -> for (v in regs) read(v, start[k]) }
        }
        for (v in moving) if (def[v.id] >= 0) webs[v.id] = Web(v, ranges(def[v.id], uses[v.id]!!))
        val depth = depths()
        var block: Block? = null
        var order = emptyList<Int>()
        for (p in phis.sortedByDescending { depth[index[it.block]!!] }) {
            val own = webs[p.id] ?: continue
            if (p.block !== block) {
                block = p.block
                order = p.inputs.indices.sortedByDescending { depth[index[p.block.preds[it]] ?: 0] }
            }
            for (e in order) {
                val v = p.inputs[e]
                if (v !is Const && v.kind == p.kind) merge(webs[p.id] ?: own, webs[v.id] ?: continue)
            }
        }
        // (in the order of the phis: the same graph gives the same code in every run, which an earlier run's counts are of)
        val out = java.util.LinkedHashSet<Web>()
        for (p in phis) webs[p.id]?.let { if (it.values.size > 1) out.add(it) }
        return out.map { it.values }
    }

    /** [v], or the values a virtual allocation is made from, without constants. */
    private fun expand(v: Value, f: (Value) -> Unit) {
        if (v is Const) return
        if (v !is Inst || !v.virtual) return f(v)
        // (they may hold each other)
        val seen = hashSetOf<Value>(v)
        val work = arrayListOf<Value>(v)
        while (work.isNotEmpty()) for (x in (work.removeAt(work.size - 1) as Inst).inputs) {
            if (x is Const) continue
            if (x !is Inst || !x.virtual) f(x) else if (seen.add(x)) work.add(x)
        }
    }

    private fun end(k: Int) = start[k + 1] - 1

    private fun pin() {
        for (b in g.blocks) {
            // (made again by an on-stack replacement entry, after the registers are read into their locals)
            for (e in listOf(b.loopEntry, b.dispatch)) if (e != null) {
                pin(e.insts)
                pin(e.phis)
            }
            // (an exception may leave a block anywhere)
            if (b.catchEntry || b.resumeEntry) pin(b.insts)
            if (b.handler != null) {
                pin(b.insts)
                pin(b.phis)
            }
            b.site?.let { s -> for (v in s.values()) expand(v) { if (numbered(it)) pinned.set(it.id) } }
        }
        for (v in used) if (v is Inst && v.virtual && numbered(v)) pinned.set(v.id)
    }

    /** Whether [v] is of one of the graph's blocks (one that is not keeps a local of its own). */
    private fun numbered(v: Value) = v.id in 0 until count && values[v.id] === v

    private fun pin(values: List<Value>) {
        for (v in values) if (numbered(v)) pinned.set(v.id)
    }

    /** Positions, in no order. */
    private class Positions {
        private var at = IntArray(4)
        var size = 0
            private set

        operator fun get(k: Int) = at[k]

        fun add(p: Int) {
            if (size == at.size) at = at.copyOf(2 * size)
            at[size++] = p
        }

        fun removeLast(): Int = at[--size]
    }

    /** The blocks before each, by their places; and, while [ranges] runs, the blocks to look at and the last read in each. */
    private val preds = Array(g.blocks.size) { NONE }
    private val work = Positions()
    private val last = IntArray(g.blocks.size)
    private val seen = java.util.BitSet()

    /** Where a value stored at [def] is held for the reads [uses]: from and to, by the position it starts at. */
    private fun ranges(def: Int, uses: Positions): TreeMap<Int, Int> {
        val out = TreeMap<Int, Int>()
        val home = blockAt(def)
        seen.clear()
        fun reach(k: Int, to: Int) {
            if (seen.get(k)) {
                last[k] = maxOf(last[k], to)
                return
            }
            seen.set(k)
            last[k] = to
            for (p in preds[k]) work.add(p)
        }
        var here = def
        for (n in 0 until uses.size) uses[n].let { u ->
            val k = blockAt(u)
            if (k == home && u >= def) here = maxOf(here, u) else reach(k, u)
        }
        while (work.size > 0) {
            val k = work.removeLast()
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
            to = last[k]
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
        for (v in from.values) webs[v.id] = into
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

    private companion object {
        val NONE = IntArray(0)
    }
}
