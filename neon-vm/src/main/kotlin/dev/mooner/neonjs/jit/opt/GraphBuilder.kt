package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.CodeUnit
import dev.mooner.neonjs.jit.JitBailout

/**
 * Builds the [Graph] of a code block from its bytecode, whatever its language: registers and operand stack slots
 * become SSA values, with a phi at every merge for every one of them, then the phis that merge one value (or only
 * themselves) are replaced by it and those nothing uses are dropped. The language's subclass decodes its bytecode
 * ([Body.length], [Body.targets], [Body.regsRead]), builds each instruction ([Body.buildOp]) and makes the graph's start
 * ([entry]); the order of the passes after is the core's ([build]).
 *
 * Exception handlers: each handler's entry is a block of its own that only exceptions reach; the registers a handler
 * may read are kept in homes ([Body.At.home]) wherever they change in a range it covers. Exits ([FrameState]) leave
 * registers dead at their pc as [dead], so that they keep no value alive.
 *
 * (Part of the core's interface for languages: public for NeonJS's language modules, not a stable API.)
 */
abstract class GraphBuilder(
    protected val cb: CodeUnit,
    @JvmField protected val g: Graph,
    /** Whether the code gets the deopt stress mode's exits: at the start and the loop headers of each body. */
    protected val stressExits: Boolean,
    /** Whether the code speculates on profiles and caches (T2.SPECULATE): checks that exit, and the passes using them. */
    protected val speculate: Boolean,
) {
    /** Every block made, in the order made; the graph keeps those reachable, in reverse post order. */
    protected val made = ArrayList<Block>()

    /** The homes given to the registers of bodies with exception handlers. */
    private var homes = 0

    /** A home more, for a value a pass gives a handler. */
    protected fun newHome(): Int = homes++

    /** Why [cb] cannot be built, or null (generators and async functions: not yet). */
    protected abstract fun unbuildable(): String?

    /** The body of [cb], the function compiled. */
    protected abstract fun root(): Body

    /** The registers of the function compiled at its start, made in [start] (its parameters, their checks). */
    protected abstract fun entry(start: Block): Array<Value>

    /** Where [br] (a BRANCH) always goes, or null: what the language knows of the value it tests. */
    protected open fun decided(br: Inst): Block? = null

    /**
     * Where branch [br] goes when it tests [v], the value a predecessor of its block gives it; null: either way. [last]: the
     * branch that predecessor ends with, which tests the same [v] and goes to [br]'s block where it holds ([held]) or
     * does not; null where it ends with another.
     */
    protected open fun decided(br: Inst, v: Value, last: Inst?, held: Boolean): Block? = null

    /**
     * Whether [i] is a comparison or the like: what it gives, and nothing more that it does, follows from its operands where
     * they are known. Branch [br] on it goes, with [inputs] for its operands, as [decidedOn] says (null: either way).
     */
    protected open fun compares(i: Inst): Boolean = false
    protected open fun decidedOn(br: Inst, i: Inst, inputs: Array<Value>): Block? = null

    /** After every pass, on the graph the code is generated from. */
    protected open fun last(kinds: Kinds) {}

    /** Before the passes, the graph as it was built: allocations of the language's own forms that are not to be made. */
    protected open fun simplify() {}

    /** After the first inference of kinds: the language's refinements (which values stay ints, say), inferring again. */
    protected open fun refineKinds(kinds: Kinds) {}

    /** After the facts after guards ([KnownShapes]) replaced values, kinds inferred again: the language's cleanup. */
    protected open fun afterFacts(kinds: Kinds) {}

    /** After every pass, before the graph is numbered: what the language makes of the instructions as they came out. */
    protected open fun finish(kinds: Kinds) {}

    fun build(): Graph {
        unbuildable()?.let { throw JitBailout(it) }
        val start = newBlock(-1, null)
        val root = root()
        // (not where activations came to resume with other kinds before)
        g.resumeKinds = !cb.t2FailedAt(cb.code.size + 1)
        root.build(start, entry(start))
        // values moved before a loop, or copies of it, would not be there where a suspended activation resumes: a
        // graph that suspends gets neither (LICM, Unswitch)
        val suspends = made.any { it.resumeEntry }
        order(start)
        removeTrivialPhis()
        removeDeadPhis()
        foldBranches(start)
        threadBranches(start)
        if (speculate) resolveHomes()
        if (!suspends && Unswitch.run(g, made)) {
            // (blocks no longer reached, a version's other side, go)
            g.blocks.clear()
            order(start)
            removeTrivialPhis()
            removeDeadPhis()
        }
        if (speculate) {
            simplify()
            ScalarReplacement.run(g)
        }
        dropBoxedChecks()
        val kinds = Kinds(g.kindSystem)
        kinds.infer(g)
        refineKinds(kinds)
        if (speculate && dropHandlers(start, kinds)) kinds.infer(g)
        removeDeadCode(kinds)
        if (speculate && !suspends) Licm.run(g, kinds) { p, v ->
            replaced[p] = v
            resolveAll()
        }
        if (speculate) forgetEntries()
        val facts = if (speculate) g.dialect.facts(g, kinds) else null
        if (facts != null && Facts.run(g, facts) { i, v -> replaced[i] = v }) {
            // loads that were the values written or read before: their uses have those values' kinds
            resolveAll()
            kinds.infer(g)
            afterFacts(kinds)
            removeDeadCode(kinds)
        }
        finish(kinds)
        QuietInlines.run(g, kinds)
        if (speculate) {
            // (a call that leaves no record needs no function)
            for (b in g.blocks) for (i in b.insts) if (i.op == Ir.INLINE_ENTER && i.callee?.quiet == true) i.inputs = NO_VALUES
            removeDeadCode(kinds)
            last(kinds)
        }
        number()
        return g
    }

    /**
     * What the headers of loops hold for the exits moved before them ([Licm]) and for activations entering there, where one
     * cannot: with an allocation not made among the registers there is no object for the interpreter's to be.
     */
    private fun forgetEntries() {
        for (b in g.blocks) {
            b.entrySite = null
            if (b.entryRegs?.any { it is Inst && it.virtual } == true) {
                b.entryRegs = null
                if (b.site == null) g.closed = true
            }
        }
    }

    /**
     * Results nothing uses (no instruction, phi, exit state, inlined call or on-stack replacement entry) of instructions
     * that only compute them go: arithmetic and comparisons of numbers, loads whose guards are made elsewhere, number checks
     * (their exits only test speculations nothing relies on then). An operation goes because its operands are numbers, or
     * whatever the checks of them say: of other values it might have run code. So these stay ([Inst.relied]). HotSpot's compilers remove such code; ART's keep it where an exit's
     * call in the loop keeps the registers alive (an inlined call whose result is unused: 2x on ART).
     */
    protected fun removeDeadCode(kinds: Kinds) {
        do {
            val used = HashSet<Value>()
            val sites = HashSet<InlineSite>()
            fun site(s0: InlineSite?) {
                var s = s0
                while (s != null && sites.add(s)) {
                    used.addAll(s.values())
                    s = s.parent
                }
            }
            for (b in g.blocks) {
                for (p in b.phis) used.addAll(p.inputs)
                for (i in b.insts) {
                    if (!i.virtual) used.addAll(i.inputs)
                    i.state?.let { s ->
                        used.addAll(s.values)
                        site(s.site)
                    }
                }
                b.entryRegs?.let { used.addAll(it) }
                site(b.site)
                site(b.entrySite)
            }
            // (an allocation not made uses what it holds where something holds it)
            val work = ArrayDeque(used.filter { it is Inst && it.virtual })
            while (work.isNotEmpty()) for (v in (work.removeLast() as Inst).inputs) if (used.add(v) && v is Inst && v.virtual) work.add(v)
            var removed = false
            for (b in g.blocks) if (b.insts.removeAll { i ->
                    val gone = i.hasResult && !i.relied && i !in used && (i.virtual || g.ops.removable(i, kinds))
                    if (gone && !i.virtual && !g.ops.speculates(i)) for (v in i.inputs) relyOnChecks(v)
                    gone
                }) removed = true
        } while (removed)
        removeDeadPhis()
    }

    /** The checks that say what [v] is ([OpInfo.SPECULATES]), all of a phi's, stay. */
    protected fun relyOnChecks(v: Value) {
        val seen = HashSet<Value>()
        val work = ArrayDeque<Value>()
        work.add(v)
        while (work.isNotEmpty()) {
            val x = work.removeLast()
            if (x is Phi) {
                if (seen.add(x)) work.addAll(x.inputs)
            } else if (x is Inst && g.ops.speculates(x)) x.relied = true
        }
    }

    protected fun newBlock(pc: Int, site: InlineSite?): Block = Block(-1, pc, site).also { made.add(it) }

    protected fun goto(from: Block, to: Block) {
        add(from, Inst(Ir.GOTO, NO_VALUES, 0, 0, 0, -1, -1)).targets = listOf(to)
    }

    protected fun add(b: Block, i: Inst): Inst {
        i.block = b
        b.insts.add(i)
        return i
    }

    /** What a register written before it is read holds there (an exit passes it: the interpreter's own). */
    protected fun dead() = Const(g.deadValue)
    /**
     * The code of one function in the graph: the function compiled ([site] null) or the body of a call compiled inlined.
     * Its bytecode blocks become blocks (an inlined call splits one: the instructions after the call continue in the
     * block where the callee's returns meet).
     */
    protected abstract inner class Body(
        @JvmField val code: CodeUnit,
        @JvmField val site: InlineSite?,
        /** For an inlined body: the handler around its call. */
        @JvmField val outerHandler: Block? = null,
        /**
         * How many registers of the language's own the body has, after the bytecode's: what else of an activation changes
         * as it runs (JavaScript's environment). They are registers here in all but that no bytecode names them: read and
         * written as [regsRead] and [regWritten] say, and in an exit's state, which the code generator takes them from
         * (IrCodegen.leaveHidden).
         */
        @JvmField val hidden: Int = 0,
    ) {
        val bc = code.code
        val nregs = code.numRegs + hidden

        init {
            if (site == null) g.hidden = hidden else site.hidden = hidden
        }
        /** The block of each bytecode block, by its first pc. */
        val blockAt = HashMap<Int, Block>()
        /** Bytecode blocks in reverse post order. */
        lateinit var order: List<Block>
        /** The state at the end of each bytecode block built (registers, then the stack), and of the block entering the body. */
        val stateOut = HashMap<Block, Array<Value>>()
        val depthOut = HashMap<Block, Int>()
        /** The last block of each bytecode block (itself unless a call inlined in it split it). */
        val tail = HashMap<Block, Block>()
        val stmtOf = IntArray(bc.size)
        /** For an inlined body: the block its returns jump to, and the values they return, by predecessor of it. */
        var join: Block? = null
        val returned = ArrayList<Value>()
        /** The state on the edge to [Pair.first] where it differs from [stateOut] (ITER_STEP's: without the value). */
        val edgeOut = HashMap<Block, Pair<Block, Array<Value>>>()
        /** The block the edge to [Pair.first] leaves from, where that is not the last the instruction was built as (IrBuilder.iterNext). */
        val edgeFrom = HashMap<Block, Pair<Block, Block>>()
        /** The exception entry of each handler, by its pc; the registers each may read (kept in homes where its range is). */
        val catchEntries = HashMap<Int, Block>()
        val homeRegs = HashMap<Block, IntArray>()
        /** The number of register 0's home: each body with handlers has homes of its own. */
        private var firstHome = 0

        /** Builds the body entered from [from] (which jumps to its first block) with registers [regs]. */
        fun build(from: Block, regs: Array<Value>) {
            entering = from
            scan()
            val h = code.handlers
            if (h.isNotEmpty()) {
                firstHome = homes
                homes += nregs
            }
            for (k in h.indices step 4) catchEntries.getOrPut(h[k + 2]) { newBlock(h[k + 2], site).also { it.catchEntry = true } }
            // the code reached from the start, then the handlers (reached by exceptions only)
            order = reversePostOrder(listOf(blockAt[0]!!) + catchEntries.keys.sorted().map { blockAt[it]!! })
            if (site == null && speculate && code.t2Loops < T2Code.MOST_LOOPS) {
                val made = order.toHashSet()
                g.unseen = back.map { it.first }.filter { blockAt[it] !in made || leavesAt(it) }.distinct().sorted().toIntArray()
            }
            val first = blockAt[0]!!
            // every predecessor, before any block is built: a block with more than one gets phis
            first.preds.add(from)
            for (b in order) for (s in successors(b.pc)) blockAt[s]!!.preds.add(b)
            for ((pc, e) in catchEntries) blockAt[pc]!!.preds.add(e)
            for (b in order) b.handler = coverOf(b.pc) ?: outerHandler
            liveness()
            // (those of the outer handlers among them, which its own range is in: but not those of a handler elsewhere, whose
            // register may hold a value from long ago here, an iterator that nothing else would keep: ArrayPatterns)
            for ((pc, e) in catchEntries) homeRegs[e] = (0 until nregs).filter { liveIn[pc][it] }.toIntArray()
            goto(from, first)
            stateOut[from] = regs
            depthOut[from] = 0
            for ((pc, e) in catchEntries) buildCatchEntry(e, pc)
            for (b in order) {
                if (b.preds.isNotEmpty()) buildBlock(b)
                // (every block that would go to it was built to go elsewhere: [At.never])
                else for (s in successors(b.pc)) blockAt[s]!!.preds.remove(b)
            }
            for (b in order) fillPhis(b)
            val tries = if (catchEntries.isEmpty() || !entersTries) emptyList() else tryEdges()
            // the edges out of a bytecode block leave from its last block
            for (b in order) for (k in b.preds.indices) b.preds[k].let { p -> b.preds[k] = edgeFrom[p]?.takeIf { it.first === b }?.second ?: tail[p] ?: p }
            for ((to, k, entries) in tries) enterTry(to, k, entries)
        }

        /** Whether the handlers' entries have ways in ([Ir.TRY]): not in code that suspends, which resumes past them. */
        private val entersTries = site != null || !g.startsInterpreted

        /**
         * The edges into the ranges of the handlers, each by the block it goes to and the number of that block's predecessor
         * it comes from, with the entries of those handlers. (A predecessor is a bytecode block here, a handler's entry, or
         * the block entering the body. A handler's entry is in no range, whatever its pc: what raised the exception may not
         * have been in that of the handler around it.)
         */
        private fun tryEdges(): List<Triple<Block, Int, List<Block>>> {
            val h = code.handlers
            val out = ArrayList<Triple<Block, Int, List<Block>>>()
            fun inRange(b: Block, handler: Int) = b !== entering && !b.catchEntry && h.indices.any { k ->
                k % 4 == 0 && h[k + 2] == handler && b.pc >= h[k] && b.pc < h[k + 1]
            }
            for (b in order) for ((k, p) in b.preds.withIndex()) {
                val entered = catchEntries.keys.sorted().filter { inRange(b, it) && !inRange(p, it) }
                if (entered.isNotEmpty()) out.add(Triple(b, k, entered.map { catchEntries[it]!! }))
            }
            return out
        }

        /** The block the body is entered from. */
        private var entering: Block? = null

        /** The edge from [to]'s predecessor [k] enters the ranges of the handlers with [entries]: the end of that block, or of one between. */
        private fun enterTry(to: Block, k: Int, entries: List<Block>) {
            var p = to.preds[k]
            if (p.term.op != Ir.GOTO) {
                val e = newBlock(to.pc, site)
                e.handler = p.handler
                goto(e, to)
                // (the one of the ways from there that this edge is)
                var n = (0 until k).count { to.preds[it] === p }
                p.term.targets = p.term.targets.map { t -> if (t === to && n-- == 0) e else t }
                e.preds.add(p)
                to.preds[k] = e
                p = e
            }
            p.term.op = Ir.TRY
            p.term.targets = listOf(to) + entries
            for (e in entries) e.preds.add(p)
        }

        /** The exception entry of the innermost handler whose range covers [pc] (handlers list inner ones first). */
        private fun coverOf(pc: Int): Block? {
            val h = code.handlers
            for (k in h.indices step 4) if (pc >= h[k] && pc < h[k + 1]) return catchEntries[h[k + 2]]
            return null
        }

        /**
         * A handler's entry: the exception's value on the stack (the JVM empties it, as T1's code does: handlers whose
         * code needs values below it are not built) and the registers the handler may read from their homes.
         */
        private fun buildCatchEntry(e: Block, pc: Int) {
            val caught = add(e, Inst(Ir.CATCH_VALUE, NO_VALUES, 0, 0, 0, pc, stmtOf[pc]).also { it.hasResult = true })
            val live = liveIn[pc]
            val regs = Array<Value>(nregs) { r ->
                if (live[r]) add(e, Inst(Ir.LOAD_HOME, NO_VALUES, firstHome + r, 0, 0, pc, -1).also { it.hasResult = true }) else dead()
            }
            goto(e, blockAt[pc]!!)
            stateOut[e] = arrayOf(*regs, caught)
            depthOut[e] = 1
        }

        /** Registers live before each instruction, exceptions included ([liveness]). */
        lateinit var liveIn: Array<BooleanArray>

        /**
         * [v], register [r]'s value, in the state at [pc]: undefined where the register is dead there (the interpreter
         * writes it before it reads it), so that an exit does not keep the value (nor a phi of it) alive.
         */
        fun regAt(pc: Int, r: Int, v: Value): Value = if (pc < bc.size && !liveIn[pc][r]) dead().also { it.dead = true } else v

        /** [liveIn]: the registers the bytecode may read before writing them, from each instruction on. */
        private fun liveness() {
            val pcs = ArrayList<Int>()
            var p = 0
            while (p < bc.size) {
                pcs.add(p)
                p += length(p)
            }
            liveIn = Array(bc.size) { BooleanArray(nregs) }
            var changed = true
            while (changed) {
                changed = false
                for (pc in pcs.asReversed()) {
                    val live = BooleanArray(nregs)
                    for (s in instSuccessors(pc)) {
                        val l = liveIn[s]
                        for (r in 0 until nregs) if (l[r]) live[r] = true
                    }
                    val def = regWritten(pc)
                    if (def >= 0) live[def] = false
                    for (r in regsRead(pc)) live[r] = true
                    // an exception before the instruction ends goes to the handler with the registers as they are
                    coverOf(pc)?.let { _ -> handlerOf(pc)?.let { hp -> val l = liveIn[hp]; for (r in 0 until nregs) if (l[r]) live[r] = true } }
                    if (!live.contentEquals(liveIn[pc])) {
                        liveIn[pc] = live
                        changed = true
                    }
                }
            }
        }

        private fun handlerOf(pc: Int): Int? {
            val h = code.handlers
            for (k in h.indices step 4) if (pc >= h[k] && pc < h[k + 1]) return h[k + 2]
            return null
        }

        /** The pcs control goes to after the instruction at [pc] (exceptions aside). */
        private fun instSuccessors(pc: Int): List<Int> {
            targets(pc)?.let { return it.toList() }
            val next = pc + length(pc)
            return if (next < bc.size) listOf(next) else emptyList()
        }

        // ---------------------------------------------------------- the language's bytecode

        /** The length of the instruction at [pc], in ints. */
        protected abstract fun length(pc: Int): Int

        /** Operand [k] (1, 2 or 3) of the instruction at [pc], 0 where it has none. */
        protected abstract fun operand(pc: Int, k: Int): Int

        /**
         * Where control goes after the instruction at [pc]: null when to the next instruction only (it ends no block);
         * otherwise every target, in order (none: it leaves the function), a conditional jump listing its target and
         * then the next instruction, once where they are the same.
         */
        protected abstract fun targets(pc: Int): IntArray?

        /** Whether the instruction at [pc] is one the IR has ([buildOp] builds it); a body with another is not built. */
        protected abstract fun supported(pc: Int): Boolean

        /** The registers the instruction at [pc] reads, and the one it writes (or -1). */
        protected abstract fun regsRead(pc: Int): IntArray
        protected abstract fun regWritten(pc: Int): Int

        /** The name of the instruction at [pc], for messages. */
        protected abstract fun nameAt(pc: Int): String

        /**
         * Builds the instruction [at] is at into [At.cur] (its operands on [At.stack], its registers [At.regs]).
         * Returns whether it ended the block (a jump, a return: [At.end] called and the terminator added).
         */
        protected abstract fun buildOp(at: At): Boolean

        private fun scan() {
            val leader = BooleanArray(bc.size + 1)
            val starts = BooleanArray(bc.size + 1)
            leader[0] = true
            var pc = 0
            while (pc < bc.size) {
                val len = length(pc)
                starts[pc] = true
                if (!supported(pc)) throw JitBailout("unsupported op ${nameAt(pc)}")
                targets(pc)?.let { t ->
                    for (x in t) leader[x] = true
                    leader[pc + len] = true
                }
                pc += len
            }
            // a handler's range starts and ends blocks, so that each block is in a range or not
            val h = code.handlers
            for (k in h.indices step 4) {
                leader[h[k]] = true
                leader[h[k + 1]] = true
                leader[h[k + 2]] = true
            }
            for (p in 0 until bc.size) if (leader[p] && starts[p]) blockAt[p] = Block(-1, p, site)
            val lt = code.lineTable
            var stmt = -1
            var k = 0
            for (p in bc.indices) {
                while (k < lt.size && lt[k] <= p) {
                    stmt = lt[k]
                    k += 2
                }
                stmtOf[p] = stmt
            }
        }

        private val cold = HashMap<Int, Int>()

        /** [neverTaken], asked once. */
        protected fun coldAt(pc: Int): Int = cold.getOrPut(pc) { neverTaken(pc) }

        /**
         * Of the two ways the jump at [pc] goes, the one no activation went, by the profile, and which code that speculates
         * leaves to the interpreter; -1: none, or that is not known.
         */
        protected open fun neverTaken(pc: Int): Int = -1

        private val leftOut = HashMap<Int, Boolean>()

        /**
         * Whether the block at [pc] is the header of a loop to leave out ([unseen]): the code leaves for the interpreter there
         * ([Ir.LEAVE]), and is made again once an activation was in the loop (T2Code.seen).
         */
        private fun leavesAt(pc: Int): Boolean = leftOut.getOrPut(pc) {
            val end = if (speculate) back.maxOfOrNull { if (it.first == pc) it.last else -1 } ?: -1 else -1
            end >= 0 && unseen(pc, end)
        }

        /**
         * Whether no activation has been in the loop from [pc] to [end] so far, by the profile: code made for it now would
         * know nothing of what it works on. A function whose first loop is long is compiled while that runs.
         */
        protected open fun unseen(pc: Int, end: Int): Boolean = false

        /** The loops, by the jumps back: from where to where. */
        protected val back: List<IntRange> by lazy(LazyThreadSafetyMode.NONE) {
            val out = ArrayList<IntRange>()
            var pc = 0
            while (pc < bc.size) {
                targets(pc)?.forEach { if (it <= pc) out.add(it..pc) }
                pc += length(pc)
            }
            out
        }

        /**
         * The successors of the block starting at [start], from its last instruction: a conditional jump's target, then
         * the next instruction. A conditional jump to the next instruction is one edge (built as a GOTO: ToBoolean and
         * the nullish tests have no effect). A way [neverTaken] is none: it is not built, but for an exit.
         */
        fun successors(start: Int): List<Int> {
            if (leavesAt(start)) return emptyList()
            var pc = start
            while (true) {
                targets(pc)?.let { t -> return coldAt(pc).let { never -> if (never < 0) t.toList() else t.filter { it != never } } }
                val next = pc + length(pc)
                if (next >= bc.size) throw JitBailout("control flow leaves the code")
                if (blockAt.containsKey(next)) return listOf(next)
                pc = next
            }
        }

        private fun reversePostOrder(roots: List<Block>): List<Block> {
            val post = ArrayList<Block>()
            val state = HashMap<Block, Int>() // 1 on the DFS stack, 2 done
            val stack = ArrayDeque<Pair<Block, Iterator<Int>>>()
            // (from the start first, where a handler is entered from the code it covers: a loop around a `try` is then one
            // that starts at its header, not at what the handler goes on to)
            for (first in if (entersTries) roots else roots.asReversed()) {
            if (state.containsKey(first)) continue
            state[first] = 1
            stack.addLast(first to successors(first.pc).iterator())
            while (stack.isNotEmpty()) {
                val (b, succ) = stack.last()
                if (succ.hasNext()) {
                    val s = blockAt[succ.next()]!!
                    when (state[s]) {
                        null -> {
                            state[s] = 1
                            stack.addLast(s to successors(s.pc).iterator())
                        }
                        1 -> s.loopHeader = true
                    }
                } else {
                    stack.removeLast()
                    state[b] = 2
                    post.add(b)
                }
            }
            }
            post.reverse()
            for (b in post) made.add(b)
            return post
        }

        private fun buildBlock(b: Block) {
            val regs: Array<Value?>
            val stack = ArrayList<Value>()
            val preds = b.preds
            // the state of its one predecessor (built before it), or a phi per register and stack slot
            val built = preds.firstOrNull { stateOut.containsKey(it) } ?: throw JitBailout("block at ${b.pc} has no predecessor built before it")
            val depth = stateOn(built, b).size - nregs
            if (preds.size == 1) {
                val e = stateOn(built, b)
                regs = Array(nregs) { e[it] }
                for (i in 0 until depth) stack.add(e[nregs + i])
            } else {
                regs = arrayOfNulls(nregs)
                for (r in 0 until nregs) regs[r] = Phi(b).also { b.phis.add(it) }
                for (i in 0 until depth) stack.add(Phi(b).also { b.phis.add(it) })
            }
            if (b.loopHeader) {
                // where on-stack replacement may enter (the function's own loops), and the state where LICM's exits
                // resume; a register dead there is undefined (an entry does not load it: a frame may hold anything there,
                // the baseline's a hole, which loaded would overwrite a value another register holds too)
                b.entryRegs = Array(nregs) { regAt(b.pc, it, regs[it]!!) }
                b.entryDepth = stack.size
            }
            // in a handler's range: the registers it may read where it finds them
            val at = At(b, regs, stack, homeRegs[b.handler] ?: NO_REGISTERS)
            at.homeAll()
            if (stressExits && (b.pc == 0 || b.loopHeader)) {
                add(at.cur, Inst(Ir.STRESS_EXIT, NO_VALUES, 0, 0, 0, b.pc, stmtOf[b.pc])).state = at.state(b.pc)
            }
            at.pc = b.pc
            if (leavesAt(b.pc)) {
                at.end()
                add(at.cur, Inst(Ir.LEAVE, NO_VALUES, 0, 0, 0, b.pc, stmtOf[b.pc])).state = at.state(b.pc)
                return
            }
            while (true) {
                at.decode()
                if (buildOp(at)) return
                at.pc += at.len
                val nb = blockAt[at.pc]
                if (nb != null) {
                    at.end()
                    goto(at.cur, nb)
                    return
                }
            }
        }

        /**
         * Where a block's building is ([buildBlock], [buildOp]): its first block [b] and the block instructions go to now
         * ([cur]: another after an inlined call), the registers and the operand stack, the instruction ([pc], its
         * opcode, length, operands and statement).
         */
        protected inner class At(
            @JvmField val b: Block,
            @JvmField val regs: Array<Value?>,
            @JvmField val stack: ArrayList<Value>,
            /** The registers the handler whose range covers the block may read (none: no handler), kept in their homes ([home]). */
            private val homed: IntArray,
        ) {
            @JvmField var cur: Block = b
            @JvmField var pc = 0
            @JvmField var op = 0
            @JvmField var len = 0
            @JvmField var a = 0
            @JvmField var bb = 0
            @JvmField var c = 0
            @JvmField var stmt = -1

            internal fun decode() {
                op = bc[pc]
                len = length(pc)
                a = operand(pc, 1)
                bb = operand(pc, 2)
                c = operand(pc, 3)
                stmt = stmtOf[pc]
            }

            /** The state before this instruction, where its operands on the stack were replaced by others for it; or null. */
            var given: FrameState? = null

            /** The interpreter's state at [pc] with the registers and stack as they are. */
            fun state(pc: Int) = given?.takeIf { it.pc == pc } ?: FrameState(pc, Array(nregs + stack.size) { if (it < nregs) regAt(pc, it, regs[it]!!) else stack[it - nregs] }, site)

            /** Register [r] changed: its home too, where a handler may read it. */
            fun home(r: Int) {
                if (r in homed) add(cur, Inst(Ir.SET_HOME, arrayOf(regs[r]!!), firstHome + r, 0, 0, -1, -1))
            }

            internal fun homeAll() {
                for (r in homed) home(r)
            }

            /** The block's code ends here: its state out is the registers and the stack as they are. */
            fun end() {
                tail[b] = cur
                stateOut[b] = Array(nregs + stack.size) { if (it < nregs) regs[it]!! else stack[it - nregs] }
                depthOut[b] = stack.size
            }

            fun pop(): Value = if (stack.isEmpty()) throw JitBailout("operand stack underflow at $pc") else stack.removeAt(stack.size - 1)

            /** The top [n] values of the stack in [order] (indices into them, the deepest 0). */
            fun permute(n: Int, order: IntArray) {
                if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                val top = ArrayList(stack.subList(stack.size - n, stack.size))
                repeat(n) { stack.removeAt(stack.size - 1) }
                for (k in order) stack.add(top[k])
            }

            /** Instruction [op] of the instruction's operands, added to [cur]; its result pushed where it has one. */
            fun inst(op: Int, inputs: Array<Value>, result: Boolean): Inst {
                val i = add(cur, Inst(op, inputs, a, bb, c, pc, stmt))
                i.hasResult = result
                if (result) stack.add(i)
                return i
            }

            /** An exit to the interpreter before this instruction, with its operands on the stack. */
            fun before(i: Inst): Inst {
                i.state = state(pc)
                return i
            }

            /**
             * The block's last instruction, about to be built, is built never to go to [target], one of those the
             * bytecode has it go to and which is not built yet: another way to it is one less.
             */
            fun never(target: Block) {
                target.preds.remove(b)
            }

            /**
             * The activation suspends here (a generator's yield, an async function's await): SUSPEND of kind [kind] with
             * [value] (or none), the interpreter's state at the next instruction, where it resumes; then a block of its own
             * where it does ([Block.resumeEntry]), the registers live there and the operand stack read from the frame, and,
             * where [received], the value the resumption pushed. The instructions after go on in that block.
             */
            fun suspend(kind: Int, value: Value?, received: Boolean) {
                if (site != null) throw JitBailout("a suspension in an inlined body")
                val next = pc + len
                val s = add(cur, Inst(Ir.SUSPEND, if (value == null) NO_VALUES else arrayOf(value), kind, 0, 0, pc, stmt))
                s.state = state(next)
                val e = newBlock(next, site)
                e.resumeEntry = true
                e.handler = cur.handler
                s.targets = listOf(e)
                e.preds.add(cur)
                cur = e
                fun slot(k: Int, hidden: Int = 0) = add(e, Inst(Ir.RESUME_SLOT, NO_VALUES, k, hidden, 0, next, stmt).also { it.hasResult = true })
                // (the frame's slots: the bytecode's registers, then the stack)
                val named = code.numRegs
                for (r in 0 until nregs) regs[r] = if (!liveIn[next][r]) dead() else if (r < named) slot(r) else slot(r - named, 1)
                for (k in stack.indices) stack[k] = slot(named + k)
                if (received) stack.add(slot(named + stack.size))
                homeAll()
            }
        }

        /** The state on the edge from [p] to [b]. */
        private fun stateOn(p: Block, b: Block): Array<Value> = edgeOut[p]?.takeIf { it.first === b }?.second ?: stateOut[p]!!

        /** What [p], a phi of this body, is given by the ways to its block that are built. */
        protected fun givenTo(p: Phi): List<Value> {
            val k = p.block.phis.indexOf(p)
            return if (k < 0) emptyList() else p.block.preds.mapNotNull { if (it in stateOut) stateOn(it, p.block).getOrNull(k) else null }
        }

        private fun fillPhis(b: Block) {
            if (b.phis.isEmpty()) return
            val depth = b.phis.size - nregs
            for (p in b.preds) {
                if (!stateOut.containsKey(p)) throw JitBailout("unbuilt predecessor of the block at ${b.pc}")
                val e = stateOn(p, b)
                if (e.size != nregs + depth) throw JitBailout("operand stack depth differs at ${b.pc}")
                for ((k, phi) in b.phis.withIndex()) phi.inputs.add(e[k])
            }
        }
    }

    // ------------------------------------------------------------------ the graph

    /** The exception entries of the blocks reached from [start], by jumps and by what those blocks throw. */
    private fun caught(start: Block): Set<Block> {
        val seen = HashSet<Block>()
        val found = HashSet<Block>()
        val work = ArrayDeque<Block>()
        fun reach(b: Block) {
            if (seen.add(b)) work.addLast(b)
        }
        reach(start)
        while (work.isNotEmpty()) {
            val b = work.removeLast()
            if (b.insts.isNotEmpty() && b.term.op == Ir.TRY) reach(b.succs[0]) else b.succs.forEach(::reach)
            b.handler?.let { found.add(it); reach(it) }
        }
        return found
    }

    /**
     * A block none of whose instructions throws or runs code needs no handler (a pattern's reads of an array's elements),
     * and a handler no block needs goes: without one, ART optimizes the loops of the code, a call compiled inlined may
     * leave no record ([QuietInlines]), and the registers its handlers may read are not kept for them. Returns whether one
     * went.
     */
    private fun dropHandlers(start: Block, kinds: Kinds): Boolean {
        var dropped = false
        while (true) {
            // (a call inlined in the block may throw at its start unless it is quiet)
            QuietInlines.run(g, kinds)
            var any = false
            for (b in g.blocks) if (b.handler != null && b.insts.all { i -> i.callee?.quiet ?: (g.ops.quiet(i, kinds) && i.op != Ir.SUSPEND) }) {
                b.handler = null
                any = true
            }
            if (!any) return dropped
            dropped = true
            g.blocks.clear()
            order(start)
            val read = HashSet<Int>()
            for (b in g.blocks) for (i in b.insts) if (i.op == Ir.LOAD_HOME) read.add(i.a)
            for (b in g.blocks) b.insts.removeAll { it.op == Ir.SET_HOME && it.a !in read }
            removeTrivialPhis()
            removeDeadPhis()
            // (a finally block that only one way reaches now)
            foldBranches(start)
        }
    }

    /** The ways into handlers that no code reached is in the range of any more go. */
    private fun dropEntries(live: Set<Block>) {
        for (b in made) if (b.insts.isNotEmpty() && b.term.op == Ir.TRY) {
            val t = b.term
            val gone = t.targets.drop(1).filter { it !in live }
            if (gone.isEmpty()) continue
            for (e in gone) e.preds.clear()
            t.targets = t.targets.filter { it !in gone }
            if (t.targets.size == 1) t.op = Ir.GOTO
        }
    }

    /**
     * The graph's blocks: those reachable from [start], in reverse post order, numbered so; predecessors not reachable
     * (the block after a call that never returns) are dropped with their phi inputs, and loop headers found again.
     */
    private fun order(start: Block) {
        val post = ArrayList<Block>()
        val state = HashMap<Block, Int>()
        val stack = ArrayDeque<Pair<Block, Iterator<Block>>>()
        for (b in made) b.loopHeader = false
        // from the start, and from each exception entry (which only exceptions reach) of code that is reached
        val live = caught(start)
        dropEntries(live)
        // (one with a way in is reached from the start: Ir.TRY)
        for (root in (listOf(start) + made.filter { it.catchEntry && it.preds.isEmpty() && it in live }).asReversed()) {
        if (state.containsKey(root)) continue
        state[root] = 1
        stack.addLast(root to root.succs.iterator())
        while (stack.isNotEmpty()) {
            val (b, succ) = stack.last()
            if (succ.hasNext()) {
                val s = succ.next()
                when (state[s]) {
                    null -> {
                        state[s] = 1
                        stack.addLast(s to s.succs.iterator())
                    }
                    1 -> s.loopHeader = true
                }
            } else {
                stack.removeLast()
                state[b] = 2
                post.add(b)
            }
        }
        }
        post.reverse()
        for ((k, b) in post.withIndex()) b.id = k
        for (b in post) {
            var k = 0
            while (k < b.preds.size) {
                if (state[b.preds[k]] == null) {
                    b.preds.removeAt(k)
                    for (p in b.phis) p.inputs.removeAt(k)
                } else k++
            }
            if (!b.loopHeader) b.entryRegs = null
        }
        g.blocks.addAll(post)
    }

    /**
     * The branches that always go one way ([decided]) as jumps: what only the other way reached goes, and with it the
     * values it gave to phis, which may decide others.
     */
    protected fun foldBranches(start: Block) {
        while (true) {
            var folded = false
            for (b in g.blocks) {
                val br = b.term
                if (br.op == Ir.SWITCH) {
                    // (a finally block reached in one way only: it goes on in one)
                    val k = ((br.inputs[0] as? Const)?.value as? Number)?.toInt() ?: continue
                    val n = if (k in 0 until br.targets.size - 1) k else br.targets.size - 1
                    val to = br.targets[n]
                    val gone = br.targets.filterIndexed { at, _ -> at != n }
                    br.jump(to, gone[0])
                    for (t in gone.drop(1)) t.dropPred(b)
                    folded = true
                    continue
                }
                if (br.op != Ir.BRANCH || br.targets.size != 2 || br.targets[0] === br.targets[1]) continue
                val to = decided(br) ?: continue
                br.jump(to, br.targets[if (br.targets[0] === to) 1 else 0])
                folded = true
            }
            if (!folded) return
            g.blocks.clear()
            order(start)
            removeTrivialPhis()
            removeDeadPhis()
        }
    }

    /**
     * A block that only tests a value its predecessors give it (`a?.b ?? c`, `(a || b) && c`), itself or in a comparison
     * (`a[i] === undefined`): those that give one the test is known for go where it goes, past the block, so that what they
     * give keeps its kind.
     */
    protected fun threadBranches(start: Block) {
        val kept = usedElsewhere()
        var any = false
        for (b in g.blocks) {
            val br = b.term
            val test = b.insts[0].takeIf { b.insts.size == 2 && it === br.inputs.getOrNull(0) && compares(it) && it !in kept.tests }
            if (b.insts.size != 1 && test == null || br.op != Ir.BRANCH || br.targets.size != 2 || br.targets[0] === br.targets[1]) continue
            // (a loop keeps its header, entered at one place)
            if (b.loopHeader || b.catchEntry || b.resumeEntry || b.preds.size < 2 || b.phis.any { it in kept.held } || br.targets.any { it.loopHeader || it === b }) continue
            var k = 0
            while (k < b.preds.size) {
                val from = b.preds[k]
                val last = from.term
                val v = br.inputs[0].let { if (it is Phi && it.block === b) it.inputs[k] else it }
                val same = last.op == Ir.BRANCH && last.targets.size == 2 && last.inputs[0] === v
                val to = if (last.targets.count { it === b } != 1) null
                    else if (test != null) decidedOn(br, test, Array(test.inputs.size) { n -> test.inputs[n].let { if (it is Phi && it.block === b) it.inputs[k] else it } })
                    else decided(br, v, if (same) last else null, last.targets[0] === b)
                if (to == null || last.targets.any { it === to } || kept.reachable(to, b)) {
                    k++
                    continue
                }
                val edge = to.preds.indexOf(b)
                for (p in to.phis) {
                    val x = p.inputs[edge].let { if (it is Phi && it.block === b) it.inputs[k] else it }
                    p.inputs.add(x)
                    if (x is Phi && x.block !== from) kept.add(x, from)
                }
                to.preds.add(from)
                last.targets = last.targets.map { if (it === b) to else it }
                b.preds.removeAt(k)
                for (p in b.phis) p.inputs.removeAt(k)
                any = true
            }
        }
        if (!any) return
        g.blocks.clear()
        order(start)
        removeTrivialPhis()
        removeDeadPhis()
        foldBranches(start)
    }

    /**
     * The phis used by more than the end of their block (its branch, and the phis of the blocks after it): where ([blocks]),
     * or anywhere ([held]: by the records of inlined calls). [tests]: what comparisons are used by more than a branch.
     */
    private class Uses {
        val held = HashSet<Phi>()
        val blocks = HashMap<Phi, HashSet<Block>>()
        val tests = HashSet<Value>()

        fun add(p: Phi, at: Block) {
            blocks.getOrPut(p) { HashSet() }.add(at)
        }

        /** Whether a block that uses a phi of [b] is reached from [to], not through [b]: with a way there past [b] it would have none. */
        fun reachable(to: Block, b: Block): Boolean {
            val users = b.phis.flatMapTo(HashSet()) { blocks[it] ?: emptySet() }
            if (users.isEmpty()) return false
            val seen = hashSetOf(b)
            val work = arrayListOf(to)
            while (work.isNotEmpty()) {
                val x = work.removeAt(work.size - 1)
                if (!seen.add(x)) continue
                if (x in users || seen.size > MOST_THREADED) return true
                work.addAll(x.succs)
            }
            return false
        }
    }

    private fun usedElsewhere(): Uses {
        val kept = Uses()
        val sites = HashSet<InlineSite>()
        // [at]: where, null: anywhere
        fun use(v: Value, at: Block?) {
            if (v is Phi) {
                if (at == null) kept.held.add(v) else kept.add(v, at)
            } else if (v is Inst) {
                kept.tests.add(v)
                if (v.virtual) v.inputs.forEach { use(it, at) }
            }
        }
        fun site(s0: InlineSite?) {
            var s = s0
            while (s != null && sites.add(s)) {
                s.values().forEach { use(it, null) }
                s = s.parent
            }
        }
        for (b in g.blocks) {
            for (p in b.phis) for ((k, v) in p.inputs.withIndex()) if (v !is Phi || v.block !== b.preds[k]) use(v, b.preds[k])
            for (i in b.insts) {
                // (what a block compares before its branch is a use of its end)
                val end = i === b.term || i === b.insts[0] && b.insts.size == 2 && compares(i)
                for (v in i.inputs) if (if (v is Phi) v.block !== b || !end else i !== b.term || v !is Inst || v.block !== b) use(v, b)
                i.state?.let { s ->
                    s.values.forEach { use(it, b) }
                    site(s.site)
                }
            }
            b.entryRegs?.forEach { use(it, b) }
            site(b.site)
            site(b.entrySite)
        }
        return kept
    }

    /**
     * What a handler reads of a register is the register's value, not one kept in its home ([Ir.LOAD_HOME]), where it has
     * the same one all through the handler's range, one that is there on every way into it ([Ir.TRY]): the registers a loop
     * around a `try` does not change are then the same in all of it, and those of a `try` in a loop are not stored for each
     * round. Homes no handler reads go.
     */
    protected fun resolveHomes() {
        if (g.blocks.none { it.catchEntry }) return
        while (g.blocks.any { it.catchEntry && it.preds.isNotEmpty() }) {
            // by handler, what its range stores in each home: the one value, or none that is the same
            val kept = HashMap<Block, HashMap<Int, Value?>>()
            for (b in g.blocks) {
                val of = kept.getOrPut(b.raises ?: continue) { HashMap() }
                for (i in b.insts) if (i.op == Ir.SET_HOME) {
                    val v = i.inputs[0]
                    if (i.a !in of) of[i.a] = v
                    else if (of[i.a].let { it !== v && !(it is Const && v is Const && it.value == v.value) }) of[i.a] = null
                }
            }
            val idom by lazy(LazyThreadSafetyMode.NONE) { IrVerifier.dominators(g, g.blocks.withIndex().associate { it.value to it.index }) }
            fun dominates(a: Block, b: Block): Boolean {
                var x: Block? = b
                while (x != null) {
                    if (x === a) return true
                    x = idom[x]?.takeIf { it !== x }
                }
                return false
            }
            var any = false
            for ((e, of) in kept) for (i in e.insts) if (i.op == Ir.LOAD_HOME) {
                val v = of[i.a] ?: continue
                if (v !is Const && !dominates((if (v is Phi) v.block else (v as Inst).block!!), e)) continue
                replaced[i] = v
                any = true
            }
            if (!any) break
            removeTrivialPhis()
        }
        val used = HashSet<Value>()
        for (b in g.blocks) {
            for (p in b.phis) used.addAll(p.inputs)
            b.entryRegs?.let { used.addAll(it) }
            var s = b.site
            while (s != null) {
                used.addAll(s.values())
                s = s.parent
            }
            for (i in b.insts) {
                used.addAll(i.inputs)
                i.state?.let { s0 ->
                    used.addAll(s0.values)
                    s0.site?.let { used.addAll(it.values()) }
                }
            }
        }
        val read = HashSet<Int>()
        for (b in g.blocks) if (b.catchEntry) b.insts.removeAll { i ->
            val gone = i.op == Ir.LOAD_HOME && i !in used
            if (i.op == Ir.LOAD_HOME && !gone) read.add(i.a)
            gone
        }
        for (b in g.blocks) b.insts.removeAll { it.op == Ir.SET_HOME && it.a !in read }
        removeDeadPhis()
    }

    /** Phis replaced by the one value they merge. */
    protected val replaced = HashMap<Value, Value>()

    protected fun resolve(v: Value): Value {
        var x = v
        while (true) x = replaced[x] ?: return x
    }

    protected fun removeTrivialPhis() {
        var changed = true
        while (changed) {
            changed = false
            for (b in g.blocks) for (p in b.phis) {
                if (replaced.containsKey(p)) continue
                var same: Value? = null
                var trivial = true
                for (i in p.inputs) {
                    val v = resolve(i)
                    if (v === p || v === same) continue
                    if (same != null) {
                        trivial = false
                        break
                    }
                    same = v
                }
                if (trivial) {
                    replaced[p] = same ?: dead() // a phi of only itself: a loop never entered
                    changed = true
                }
            }
        }
        resolveAll()
    }

    /**
     * A check that unboxes ([OpInfo.UNBOXES]: a number check) pays where its value is taken unboxed. Where every use takes
     * an Object (a return, a call's operand, a store), the value would only be boxed again, a new box at each check, so
     * the check goes and its uses take the value as it came.
     */
    private fun dropBoxedChecks() {
        val uses = HashMap<Value, ArrayList<Any>>()
        for (b in g.blocks) {
            for (p in b.phis) for (v in p.inputs) uses.getOrPut(v) { ArrayList() }.add(p)
            for (i in b.insts) for (v in i.inputs) uses.getOrPut(v) { ArrayList() }.add(i)
        }
        var dropped = false
        for (b in g.blocks) for (i in b.insts) {
            if (i.relied || g.ops.info(i.op).flagsOf(i) and OpInfo.UNBOXES == 0) continue
            if (uses[i].orEmpty().all { it is Inst && g.ops.objectOperands(it) }) {
                replaced[i] = i.inputs[0]
                dropped = true
            }
        }
        if (dropped) resolveAll()
    }

    /** Puts the values [replaced] gives in place of those replaced, everywhere, and removes those (phis, instructions). */
    protected fun resolveAll() {
        // (what relied on the one replaced relies on what stands for it)
        for (i in replaced.keys) if (i is Inst && i.relied) rely(resolve(i))
        val sites = HashSet<InlineSite>()
        lateinit var resolveSite: (InlineSite?) -> Unit
        fun resolveState(s: FrameState) {
            for (k in s.values.indices) s.values[k] = resolve(s.values[k])
            resolveSite(s.site)
        }
        resolveSite = { s0 ->
            var site = s0
            while (site != null && sites.add(site)) {
                resolveState(site.callerState)
                site.mapFrame { resolve(it) }
                site = site.parent
            }
        }
        for (b in g.blocks) {
            b.phis.removeAll { replaced.containsKey(it) }
            b.insts.removeAll { replaced.containsKey(it) }
            for (p in b.phis) for (k in p.inputs.indices) p.inputs[k] = resolve(p.inputs[k])
            for (i in b.insts) {
                for (k in i.inputs.indices) i.inputs[k] = resolve(i.inputs[k])
                i.state?.let { resolveState(it) }
            }
            b.entryRegs?.let { e -> for (k in e.indices) e[k] = resolve(e[k]) }
            // an inlined body reads its site's values (its environment) even where no exit is
            resolveSite(b.site)
            resolveSite(b.entrySite)
        }
    }

    protected fun removeDeadPhis() {
        val live = HashSet<Phi>()
        val work = ArrayDeque<Phi>()
        val virtual = HashSet<Inst>()
        fun use(v: Value) {
            if (v is Phi && live.add(v)) work.add(v)
            if (v is Inst && v.virtual && virtual.add(v)) v.inputs.forEach { use(it) }
        }
        for (b in g.blocks) b.entrySite?.values()?.forEach { use(it) }
        for (b in g.blocks) b.entryRegs?.forEach { if (it is Inst) use(it) }
        for (b in g.blocks) for (i in b.insts) if (!i.virtual) {
            i.inputs.forEach { use(it) }
            i.state?.let { s ->
                s.values.forEach { use(it) }
                s.site?.values()?.forEach { use(it) }
            }
        }
        // (a move to the tier's code at a header passes its registers, as does one that enters the same code again: one
        // whose every use was decided is read there)
        if (g.tierUp || speculate && Dialects.of(g.code).speculates && (T2.REENTER || T2.REENTER_STRESS > 0)) for (b in g.blocks) if (b.site == null) b.entryRegs?.forEach { use(it) }
        while (work.isNotEmpty()) {
            val p = work.removeLast()
            for (v in p.inputs) use(v)
        }
        for (b in g.blocks) b.phis.retainAll(live)
    }

    private fun number() {
        var n = 0
        for (b in g.blocks) {
            for (p in b.phis) p.id = n++
            for (i in b.insts) if (i.hasResult) i.id = n++
        }
    }
    protected companion object {
        @JvmField val NO_VALUES = arrayOf<Value>()
        private val NO_REGISTERS = IntArray(0)
        /** The most blocks looked at for a use of what a branch would be joined past ([Uses.reachable]). */
        private const val MOST_THREADED = 200
    }
}
