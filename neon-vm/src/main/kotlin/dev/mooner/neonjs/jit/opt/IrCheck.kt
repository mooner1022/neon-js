package dev.mooner.neonjs.jit.opt

/** Text form of a graph, for tests and debugging. */
object IrPrinter {
    fun print(g: Graph): String {
        val sb = StringBuilder()
        for (b in g.blocks) {
            sb.append(b).append(" (pc ").append(b.pc).append(')')
            if (b.preds.isNotEmpty()) sb.append(" <- ").append(b.preds.joinToString(", "))
            if (b.loopHeader) sb.append(" loop")
            sb.append('\n')
            for (p in b.phis) sb.append("  ").append(p).append(" = phi ").append(p.inputs.joinToString(", ")).append(g.kindSystem.name(p.kind)).append('\n')
            for (i in b.insts) {
                sb.append("  ")
                if (i.hasResult) sb.append(i).append(" = ")
                sb.append(g.ops.info(i.op).name)
                if (i.op == Ir.BRANCH) sb.append('(').append(g.ops.info(i.a).name).append(')')
                else sb.append(g.ops.operandText(i))
                if (i.inputs.isNotEmpty()) sb.append(' ').append(i.inputs.joinToString(", "))
                i.state?.let { s -> sb.append(" [pc ").append(s.pc).append(": ").append(s.values.joinToString(", ")).append(']') }
                if (i.targets.isNotEmpty()) sb.append(" -> ").append(i.targets.joinToString(", "))
                if (i.hasResult) sb.append(g.kindSystem.name(i.kind))
                if (i.virtual) sb.append(" virtual")
                if (i.wraps) sb.append(" wraps")
                if (i.known != 0) sb.append(" known=").append(i.known)
                if (i.callee?.quiet == true) sb.append(" quiet")
                sb.append('\n')
            }
        }
        return sb.toString()
    }
}

/**
 * Checks the invariants the passes and the code generator rely on: every block ends with its one terminator, its
 * predecessors are the blocks whose terminators target it (as often as they do), every phi has an input per
 * predecessor, and every value is defined before its uses on every path (SSA dominance), those an exception takes into a
 * handler included.
 */
object IrVerifier {
    class Error(msg: String) : IllegalStateException(msg)

    fun verify(g: Graph) {
        val index = HashMap<Block, Int>()
        for ((k, b) in g.blocks.withIndex()) index[b] = k
        val defined = HashMap<Value, Block>()
        for (b in g.blocks) {
            if (b.insts.isEmpty() || !b.term.isTerminator) fail("$b does not end with a terminator")
            for ((k, i) in b.insts.withIndex()) {
                if (i.isTerminator && k != b.insts.size - 1) fail("$b: terminator $i before its end")
                if (i.block !== b) fail("$i is not in $b")
                defined[i] = b
            }
            for (p in b.phis) {
                if (p.block !== b) fail("$p is not in $b")
                if (p.inputs.size != b.preds.size) fail("$p has ${p.inputs.size} inputs for ${b.preds.size} predecessors")
                defined[p] = b
            }
            for (s in b.succs) if (index[s] == null) fail("$b targets $s, not in the graph")
        }
        for (b in g.blocks) {
            val expected = g.blocks.flatMap { p -> p.succs.filter { it === b }.map { p } }
            if (expected.sortedBy { index[it] } != b.preds.sortedBy { index[it] }) fail("$b has predecessors ${b.preds}, targeted by $expected")
        }
        val idom = dominators(g, index)
        fun dominates(a: Block, b: Block): Boolean {
            var x: Block? = b
            while (x != null) {
                if (x === a) return true
                val d = idom[x]
                x = if (d === x || d == null) null else d
            }
            return false
        }
        for (b in g.blocks) b.raises?.let { h ->
            val d = idom[h]
            if (d == null || d === b || !dominates(d, b)) fail("an exception in $b goes to $h, which $d dominates but not $b")
        }
        for (b in g.blocks) {
            for (p in b.phis) for ((k, v) in p.inputs.withIndex()) {
                val d = defined[v] ?: continue // a constant
                if (!dominates(d, b.preds[k])) fail("$p: input $v (in $d) does not dominate predecessor ${b.preds[k]}")
            }
            val seen = HashSet<Value>()
            for (i in b.insts) {
                // (an exit in a call compiled inlined reads the calls' records too, a virtual object what it is made of)
                val read = i.inputs.toList() + (i.state?.let { it.values.toList() + (it.site?.values() ?: emptyList()) } ?: emptyList())
                for (v in read) {
                    if (v is Const) continue
                    val d = defined[v] ?: fail("$i uses $v, defined nowhere")
                    if (d === b) {
                        // (allocations not made may hold each other)
                        if (v is Inst && v !in seen && !(i.virtual && v.virtual)) fail("$i uses $v before its definition")
                    } else if (!dominates(d, b)) fail("$i uses $v (in $d), which does not dominate $b")
                }
                seen.add(i)
            }
        }
    }

    /**
     * Immediate dominators (Cooper, Harvey and Kennedy). The entry and the catch entries (which exceptions reach) hang
     * from a root that is no block ([ROOT], index -1).
     */
    fun dominators(g: Graph, index0: Map<Block, Int>): Map<Block, Block> {
        // (by the blocks' places, the root's being 0: this runs for every loop of a function)
        val n = g.blocks.size
        val preds = Array(n) { k -> g.blocks[k].preds.let { p -> IntArray(p.size) { (index0[p[it]] ?: -2) + 1 } } }
        val idom = IntArray(n + 1) { -1 }
        idom[0] = 0
        for (k in 0 until n) if (g.blocks[k] === g.entry || preds[k].isEmpty()) idom[k + 1] = 0
        var changed = true
        while (changed) {
            changed = false
            for (k in 0 until n) {
                if (g.blocks[k] === g.entry || preds[k].isEmpty()) continue
                var d = -1
                for (p in preds[k]) {
                    if (p < 0 || idom[p] < 0) continue
                    if (d < 0) {
                        d = p
                        continue
                    }
                    var a = p
                    while (a != d) {
                        while (a > d) a = idom[a]
                        while (d > a) d = idom[d]
                    }
                }
                if (d >= 0 && idom[k + 1] != d) {
                    idom[k + 1] = d
                    changed = true
                }
            }
        }
        val out = HashMap<Block, Block>(2 * n + 2)
        out[ROOT] = ROOT
        for (k in 0 until n) if (idom[k + 1] >= 0) out[g.blocks[k]] = if (idom[k + 1] == 0) ROOT else g.blocks[idom[k + 1] - 1]
        return out
    }

    private val ROOT = Block(-1, -1)

    private fun fail(msg: String): Nothing = throw Error(msg)
}
