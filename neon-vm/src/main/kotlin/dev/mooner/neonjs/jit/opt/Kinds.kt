package dev.mooner.neonjs.jit.opt

/**
 * The kinds of the IR's values ([KindSystem]): a forward fixpoint in which phis start with no kind and take the join
 * of their inputs' (kinds only rise), and every instruction's result is the one its language's kind system gives for
 * its inputs' kinds. A register's home (exception handlers) holds the join of what is stored in it.
 */
class Kinds(@JvmField val system: KindSystem) {
    /** Kind of a constant. */
    fun constKind(v: Any?): Byte = system.constKind(v)

    /** Kind of [v] (a constant's, or what [infer] gave it). */
    fun of(v: Value): Byte = if (v is Const) system.constKind(v.value) else v.kind

    /** Kind of the result of [i] given its inputs' kinds. */
    fun result(i: Inst): Byte = system.resultKind(i, this)

    /**
     * Gives every phi and instruction its kind. A register's home is read (LOAD_HOME, in a handler's entry) as the join
     * of what the code stores in it (SET_HOME), found with the phis: a handler's entry waits for the kinds of the
     * values stored, so a loop around a `try` keeps its numbers where the handler keeps them too. (Read as "anything"
     * until then, a counter the handler changes made every value of the loop an Object: the handler's result meets the
     * loop's phis.) So is what a suspended activation resumes with (RESUME_SLOT): of the kind of what the suspension wrote.
     */
    fun infer(g: Graph) {
        if (!infer(g, waitForHomes = true)) infer(g, waitForHomes = false)
    }

    /**
     * [infer]; with [waitForHomes], false (the kinds are not to be used) where a home's kind did not come out as the
     * join of what is stored in it: a store whose value never got a kind (it only merges itself).
     */
    private fun infer(g: Graph, waitForHomes: Boolean): Boolean {
        val none: Byte = -1
        val any = system.any
        for (b in g.blocks) {
            for (p in b.phis) p.kind = none
            for (i in b.insts) i.kind = if (i.hasResult) none else any
        }
        // a register's home holds every value SET_HOME stores in it: their join
        val homes = HashMap<Int, Byte>()
        var changed = true
        while (changed) {
            changed = false
            homes.clear()
            for (b in g.blocks) for (i in b.insts) if (i.op == Ir.SET_HOME) {
                val k = of(i.inputs[0])
                if (k == none) continue
                val h = homes[i.a]
                homes[i.a] = if (h == null) k else system.join(h, k)
            }
            for (b in g.blocks) {
                for (p in b.phis) {
                    var k = none
                    for (v in p.inputs) {
                        val vk = of(v)
                        if (vk == none) continue
                        k = if (k == none) vk else system.join(k, vk)
                    }
                    if (k != p.kind) {
                        p.kind = k
                        changed = true
                    }
                }
                for (i in b.insts) {
                    if (!i.hasResult) continue
                    // an input without a kind yet (a phi of a loop not seen through): wait for it
                    if (i.inputs.any { of(it) == none }) continue
                    val k = when (i.op) {
                        Ir.LOAD_HOME -> homes[i.a] ?: if (waitForHomes) continue else any
                        Ir.RESUME_SLOT -> {
                            val was = (if (g.resumeKinds) g.resumed(i) else null)?.let { of(it) } ?: any
                            if (was == none) continue
                            system.resumeKind(was)
                        }
                        else -> result(i)
                    }
                    if (k != i.kind) {
                        i.kind = k
                        changed = true
                    }
                }
            }
        }
        // (a home nothing is stored in has any value: what was found without it does not hold)
        if (waitForHomes && g.blocks.any { b -> b.insts.any { it.op == Ir.LOAD_HOME && it.kind == none } }) return false
        // a phi whose inputs never got a kind only merges itself: nothing reads a number from it
        for (b in g.blocks) {
            for (p in b.phis) if (p.kind == none) p.kind = any
            for (i in b.insts) if (i.kind == none) i.kind = any
        }
        if (!waitForHomes) return true
        // every home read as the join of all that is stored in it, the values given a kind just above included
        homes.clear()
        for (b in g.blocks) for (i in b.insts) if (i.op == Ir.SET_HOME) {
            val k = of(i.inputs[0])
            homes[i.a] = homes[i.a]?.let { system.join(it, k) } ?: k
        }
        for (b in g.blocks) for (i in b.insts) if (i.op == Ir.LOAD_HOME && i.kind != (homes[i.a] ?: any)) return false
        return true
    }
}
