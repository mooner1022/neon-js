package dev.mooner.neonjs.jit.opt

/**
 * Facts after guards (docs/OPTIMIZING_TIER.md, P4), whatever the language: what a check established holds along each
 * path until something may change it, so a later check of it is not made and a load of a value known is that value.
 * The facts are the language's ([FactRules]): this pass walks the blocks in reverse post order with them.
 *
 * A block with one predecessor starts with its facts, one with several with those all of them hold. A loop header
 * starts with those of the way in that nothing in the loop may end ([FactRules.loop]); a catch entry, a resumption or a
 * loop with a second way in with none.
 *
 * An interpreted activation may enter at a loop header of the function's own (not an inlined body's) from anywhere: only
 * the blocks before the loop that are made again then (IrCodegen.osrEntries: [Block.loopEntry], [Block.dispatch]) have
 * run. So those blocks start with no facts, the checks before them being none of that activation's, and what they
 * establish is all such a header starts with.
 */
object Facts {
    /**
     * What an instruction is given to change the facts with: a value an earlier one stood for ([r]: the value held in
     * place of one dropped), and [drop], which puts a value known in place of the instruction (removed).
     */
    class Ctx internal constructor(private val sub: HashMap<Value, Value>) {
        internal var dropped: Value? = null

        fun r(v: Value): Value = sub[v] ?: v

        fun drop(held: Value) {
            dropped = held
        }
    }

    /**
     * Applies [rules]' facts to [g]; [replace] puts a value held in place of an instruction dropped. Returns whether one
     * was.
     */
    fun run(g: Graph, rules: FactRules, replace: (Inst, Value) -> Unit): Boolean {
        val out = HashMap<Block, HashMap<Any, Any>>()
        // (replaced here, the builder resolves the uses after)
        val sub = HashMap<Value, Value>()
        val ctx = Ctx(sub)
        // the blocks an activation entering at a loop makes again
        val again = HashSet<Block>()
        for (b in g.blocks) if (b.loopHeader && b.site == null) {
            b.loopEntry?.let { again.add(it) }
            b.dispatch?.let { again.add(it) }
        }
        for (b in g.blocks) {
            val f = if (b in again) HashMap() else entry(b, out, rules, ctx)
            val it = b.insts.iterator()
            while (it.hasNext()) {
                val i = it.next()
                ctx.dropped = null
                rules.transfer(i, f, ctx)
                ctx.dropped?.let { held ->
                    replace(i, held)
                    sub[i] = held
                    it.remove()
                }
            }
            out[b] = f
        }
        return sub.isNotEmpty()
    }

    private fun entry(b: Block, out: Map<Block, HashMap<Any, Any>>, rules: FactRules, ctx: Ctx): HashMap<Any, Any> {
        // (what was known before a suspension may have changed while the activation was suspended)
        if (b.catchEntry || b.resumeEntry || b.preds.isEmpty()) return HashMap()
        val (ins, latches) = b.preds.partition { it in out }
        if (latches.isEmpty()) return meet(ins, out)
        if (ins.isEmpty() || !b.loopHeader || (b.site == null && b.loopEntry == null)) return HashMap()
        val f = meet(ins, out)
        if (f.isEmpty()) return f
        val body = HashSet<Block>()
        body.add(b)
        val work = ArrayDeque(latches)
        while (work.isNotEmpty()) {
            val x = work.removeLast()
            if (body.add(x)) work.addAll(x.preds)
        }
        // (a second way in, or one from a block walked already: not this loop's alone)
        if (!Licm.natural(b, body) || body.any { it !== b && it in out }) return HashMap()
        val inside = { v: Value -> v is Inst && v.block in body || v is Phi && v.block in body }
        // (until nothing more goes: what one instruction ends may be what kept others from another)
        do {
            val before = HashMap(f)
            for (x in body) for (i in x.insts) {
                rules.loop(i, f, ctx, inside)
                if (f.isEmpty()) return f
            }
        } while (f != before)
        return f
    }

    private fun meet(ins: List<Block>, out: Map<Block, HashMap<Any, Any>>): HashMap<Any, Any> {
        val f = HashMap(out[ins[0]]!!)
        for (b in ins.subList(1, ins.size)) {
            val o = out[b]!!
            f.entries.removeIf { (k, v) -> o[k] != v }
        }
        return f
    }
}

/**
 * A language's facts after guards ([Facts]): keys and what they hold, in one map (the keys of different facts of
 * different classes, values compared with `equals`).
 */
interface FactRules {
    /** Instruction [i] with [facts] holding before it: changes them as it establishes or may end some. */
    fun transfer(i: Inst, facts: HashMap<Any, Any>, ctx: Facts.Ctx)

    /**
     * Ends those of [facts], which hold as a loop is entered, that [i], an instruction of the loop, may end: what is left
     * holds each time around. Whatever [transfer] may end of any facts, this must; it adds none. The facts are of
     * values from before the loop; [inside] says of a value whether the loop makes it.
     */
    fun loop(i: Inst, facts: HashMap<Any, Any>, ctx: Facts.Ctx, inside: (Value) -> Boolean)
}
