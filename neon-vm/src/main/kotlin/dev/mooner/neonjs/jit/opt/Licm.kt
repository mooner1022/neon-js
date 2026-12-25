package dev.mooner.neonjs.jit.opt

/**
 * Loop-invariant code motion (docs/OPTIMIZING_TIER.md, P4): guards and loads in a loop whose inputs come from outside
 * it, and whose result nothing in the loop can change, move to a block of their own before the loop's header (its
 * [Block.loopEntry]), which runs once each time the loop is entered instead of once per iteration.
 *
 * - Moved: shape-guarded slot loads, global loads, number checks, closure guards, closure environments and `this` bound
 *   without allocating, loads of the header's own environment, and arithmetic of numbers, from the
 *   blocks that run on every iteration (those dominating every back edge).
 * - From the other blocks, up to [MOST] of a loop, those that check all they take for granted ([OpTable.earlyOf]): of two
 *   ways a loop takes in turn (a call of two classes' methods inlined, say), neither runs each time round, and what both
 *   ask of the values from outside was asked each time. Not where what decides on the way is the same all through the
 *   loop (`if (o) o.x`: it may never be taken), nor of a value of which two things are asked. One that fails before the
 *   loop is asked where it was from then on ([Failures.setLate]).
 * - Loads move only out of loops whose instructions cannot run code of their own nor write anything but slots through
 *   a shape ([clean]): there, shapes do not change, so a slot load stays only where the loop stores into the same slot
 *   of the same shape, and an environment load where the loop stores into any environment.
 * - A moved instruction that exits resumes the interpreter at the loop header as the loop is entered: the header's
 *   registers on the edge into it. On-stack replacement at the header runs the entry block's code again, with the
 *   registers it loads (IrCodegen.osrEntries).
 */
internal object Licm {
    /** The most instructions moved out of one loop from blocks it may not get to: each costs where the loop does not. */
    private val MOST = Integer.getInteger("neonjs.jit.t2EarlyChecks", 96)

    fun run(g: Graph, kinds: Kinds, replace: (Phi, Value) -> Unit) {
        // inner loops first (later in reverse post order): what leaves them can then leave the loops around them
        for (h in g.blocks.filter { it.loopHeader }.asReversed()) hoist(g, h, kinds, replace)
        for ((k, b) in g.blocks.withIndex()) b.id = k
    }

    /**
     * The blocks of loop [h]: those from which its back edges (from [latches]) are reached without passing it, by jumps or
     * by an exception. (One that always throws goes on only in its handler: what it does is done in the loop all the same.)
     */
    fun body(g: Graph, h: Block, latches: List<Block>): Set<Block> {
        val body = HashSet<Block>()
        body.add(h)
        val work = ArrayDeque(latches)
        while (work.isNotEmpty()) {
            val b = work.removeLast()
            if (!body.add(b)) continue
            work.addAll(b.preds)
            if (b.catchEntry) for (x in g.blocks) if (x.raises === b) work.add(x)
        }
        return body
    }

    /**
     * Whether loop [h], [body] being its blocks ([Licm.body]), is entered at [h] only.
     * A `continue` out of a `try` with a `finally` makes loops that are not: the handler and the `continue` enter the
     * `finally` block, which goes back to the loop's own header, and either is a header to the other. The blocks then go
     * back to the method's entry, or a handler's. What moved before one of the two ways in would not run on the other.
     */
    fun natural(h: Block, body: Set<Block>): Boolean = body.none { it !== h && it.preds.isEmpty() }

    private fun hoist(g: Graph, h: Block, kinds: Kinds, replace: (Phi, Value) -> Unit) {
        val regs = h.entryRegs ?: return
        if (h.entryDepth != 0 || h.catchEntry) return
        val index = HashMap<Block, Int>()
        for ((k, b) in g.blocks.withIndex()) index[b] = k
        val hi = index[h]!!
        val latches = h.preds.filter { index[it]!! >= hi }
        val outside = h.preds.filter { index[it]!! < hi }
        if (latches.isEmpty() || outside.size != 1) return
        val pre = outside[0]
        if (pre.succs.count { it === h } != 1) return
        val body = body(g, h, latches)
        if (!natural(h, body)) return
        var opaque = false
        var arrays = false
        var envStores = false
        // whether the loop changes the activation's environment, and the variables (their numbers in any) it stores
        var envChanges = false
        val envVars = HashSet<Int>()
        val stores = ArrayList<Pair<Any?, Int>>()
        val replaced = ArrayList<Pair<Any?, Int>>()
        val elements = ArrayList<Inst>()
        val ops = g.ops
        for (b in body) for (i in b.insts) {
            val f = ops.info(i.op).flagsOf(i)
            if (f and OpInfo.WRITES_ELEMENT != 0) elements.add(i)
            if (f and OpInfo.CHANGES_ENV != 0) envChanges = true
            if (f and OpInfo.WRITES_ARRAY != 0) arrays = true
            when {
                // (an object made in the loop: no value from outside it is that one)
                f and OpInfo.WRITES_FIRST != 0 && i.inputs[0].let { v -> v is Inst && v.block in body && ops.info(v.op).flagsOf(v) and OpInfo.MAKES_NEW != 0 } -> {}
                f and OpInfo.WRITES_SLOT != 0 -> {
                    val at = ops.info(i.op).locations(i, g)
                    stores.addAll(at)
                    if (f and OpInfo.IN_PLACE == 0) replaced.addAll(at)
                }
                f and OpInfo.WRITES_ENV != 0 -> {
                    envStores = true
                    envVars.add(i.b)
                }
                !ops.clean(i, kinds) -> opaque = true
            }
        }
        val idom = IrVerifier.dominators(g, index)
        fun dominates(a: Block, b: Block): Boolean {
            var x: Block? = b
            while (x != null) {
                if (x === a) return true
                val d = idom[x]
                x = if (d == null || d === x || index[d] == null) null else d
            }
            return false
        }
        fun stored(shape: Any?, slot: Int) = stores.any { it.first === shape && it.second == slot }
        fun movable(i: Inst, b: Block): Boolean = when (ops.info(i.op).hoistOf(i)) {
            OpInfo.HOIST_ALWAYS -> true
            OpInfo.HOIST_NUMERIC -> ops.numeric(i, kinds)
            // numbers of numbers (ART does not move them where an exit's call is in the loop); an exit of theirs (an int32
            // overflow) is a guard like any other
            OpInfo.HOIST_NUMERIC_ARITH -> ops.numeric(i, kinds)
            OpInfo.HOIST_LOAD -> !opaque
            OpInfo.HOIST_ARRAY_LOAD -> !opaque && !arrays
            OpInfo.HOIST_ELEMENT -> !opaque && !arrays && elements.all { ops.info(i.op).keeps(i, it) }
            OpInfo.HOIST_OBJECT_LOAD -> !opaque && stores.all { ops.info(i.op).outlives(it) }
            OpInfo.HOIST_SLOT_LOAD -> !opaque && ops.info(i.op).location(i, g)!!.let { (token, slot) -> !stored(token, slot) }
            OpInfo.HOIST_CONTAINER -> !opaque && ops.info(i.op).location(i, g)!!.let { (token, slot) -> replaced.none { it.first === token && it.second == slot } }
            // its environment: the header's body's, the same where no instruction of the loop changes the frame's; or its input
            OpInfo.HOIST_ENV_LOAD -> !opaque && !envStores && !envChanges && (i.inputs.isNotEmpty() || b.site === h.site)
            OpInfo.HOIST_ENV_CONSTANT -> !envChanges && i.b !in envVars && b.site === h.site
            else -> false
        }
        val e = Block(-1, h.pc, h.site)
        val k = h.preds.indexOf(pre)
        // (what allocations not made hold on the way in: a version of their own, for it is not what they hold in the loop)
        val entering = LinkedHashMap<Inst, Inst>()
        fun enter(v: Value): Value = when {
            v is Phi && v.block === h -> v.inputs[k]
            v is Inst && v.virtual && v.block in body -> entering[v] ?: Inst(v.op, v.inputs, v.a, v.b, v.c, v.pc, v.stmt).also { c ->
                c.hasResult = true
                c.virtual = true
                c.kind = v.kind
                c.origin = v.origin
                c.block = e
                entering[v] = c
                c.inputs = Array(v.inputs.size) { enter(v.inputs[it]) }
            }
            else -> v
        }
        val state by lazy(LazyThreadSafetyMode.NONE) {
            FrameState(h.pc, Array(regs.size) { enter(regs[it]) }, h.site?.let { StateCopies().site(h.entrySite ?: it, ::enter) })
        }
        fun inside(v: Value) = (v is Inst && v.block in body) || (v is Phi && v.block in body)
        val always = body.filterTo(HashSet()) { b -> latches.all { dominates(b, it) } }
        var most = if ((g.code.t2Failed?.early ?: 0) < Failures.MOST_EARLY) MOST else 0
        // whether v is the same all through the loop, computed in it or not (a load still in it is of what the loop writes)
        fun same(v: Value, depth: Int = 0): Boolean = !inside(v) || v is Inst && depth < 8 && v.inputs.isNotEmpty() &&
            ops.info(v.op).let { it.hoistOf(v) < OpInfo.HOIST_LOAD && it.flagsOf(v) and OpInfo.ALLOCATES == 0 } &&
            ops.clean(v, kinds) && ops.quiet(v, kinds) && v.inputs.all { same(it, depth + 1) }
        /** Whether the loop goes from [d] round without getting to [b]. */
        fun passes(d: Block, b: Block): Boolean {
            val seen = hashSetOf(d, b)
            val work = ArrayDeque(d.succs.filter { it in body && it !== h })
            while (work.isNotEmpty()) {
                val x = work.removeLast()
                if (!seen.add(x)) continue
                if (x in latches) return true
                work.addAll(x.succs.filter { it in body && it !== h })
            }
            return d in latches
        }
        // whether what decides that b runs may change from one time round to the next
        val decided = HashMap<Block, Boolean>()
        fun varies(b: Block): Boolean = decided.getOrPut(b) {
            var d = idom[b]
            while (d != null && d in body) {
                val t = d.term
                if ((t.op == Ir.BRANCH || t.op == Ir.SWITCH) && same(t.inputs[0]) && passes(d, b)) return@getOrPut false
                if (d in always) break
                d = idom[d].takeIf { it !== d }
            }
            d != null
        }
        fun late(i: Inst, b: Block) = (i.origin ?: b.site?.code ?: g.code).let { it.t2Failed?.isLate(i.place(it)) == true }
        // what the loop asks of each value (one of the loop may have moved out by the time); null where the answers differ
        val asked by lazy(LazyThreadSafetyMode.NONE) {
            val of = HashMap<Value, HashMap<Any, Any?>?>()
            for (b in body + e) for (i in b.insts) {
                val v = i.inputs.firstOrNull() ?: continue
                if (i.state == null) continue
                val (q, a) = ops.asks(i, g) ?: continue
                if (v in of && of[v] == null) continue
                val m = of.getOrPut(v) { HashMap() }!!
                if (late(i, b) || q in m && m[q] != a) of[v] = null else m[q] = a
            }
            of
        }
        /** Whether [i], [movable] and of invariant inputs, may run before the loop though [b] may not run in it. */
        fun early(i: Inst, b: Block): Boolean {
            val how = ops.earlyOf(i)
            if (how == OpInfo.EARLY_NEVER || most <= 0 || i.known != 0 || i.relied || late(i, b) || !varies(b)) return false
            return when (how) {
                // (a constant still asked about is none that passes: a call without the argument, on a way it does not take)
                OpInfo.EARLY_CHECK -> i.state != null && (i.inputs.isEmpty() || i.inputs[0] !is Const && (ops.asks(i, g) == null || asked[i.inputs[0]] != null))
                OpInfo.EARLY_CLOSURE -> e.insts.any { it.op == Ir.CHECK_CLOSURE && it.inputs[0] === i.inputs[0] }
                OpInfo.EARLY_QUIET -> !opaque && !envStores && !envChanges
                else -> true
            }
        }
        for (b in body.sortedBy { index[it] }) {
            val each = b in always
            // (what came of either way, from what is before the loop now)
            if (b !== h) for (p in b.phis.toList()) {
                val v = p.inputs[0]
                if (v is Inst && !inside(v) && p.inputs.all { it is Inst && !inside(it) && (it === v || ops.alike(v, it)) }) replace(p, v)
            }
            val it = b.insts.iterator()
            while (it.hasNext()) {
                val i = it.next()
                if (i.isTerminator || i.virtual || !movable(i, b) || i.inputs.any { v -> inside(v) }) continue
                if (!each) {
                    if (!early(i, b)) continue
                    most--
                    i.early = true
                }
                it.remove()
                if (i.origin == null) i.origin = b.site?.code ?: g.code
                i.block = e
                if (i.state != null) i.state = state
                ops.info(i.op).moved(i)
                e.insts.add(i)
            }
        }
        if (e.insts.isEmpty()) return
        e.insts.addAll(0, entering.values)
        val goto = Inst(Ir.GOTO, arrayOf<Value>(), 0, 0, 0, h.pc, -1)
        goto.targets = listOf(h)
        goto.block = e
        e.insts.add(goto)
        // an exception there (none but the JVM's own) goes where it would before the loop
        e.handler = if (pre.handler === h.handler) h.handler else null
        e.preds.add(pre)
        pre.term.targets = pre.term.targets.map { if (it === h) e else it }
        h.preds[k] = e
        h.loopEntry = e
        g.blocks.add(hi, e)
    }
}
