package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.builtins.Direct
import dev.mooner.neonjs.compiler.InlinePlace
import dev.mooner.neonjs.compiler.CallFeedback
import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.KeyedSite
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.jit.Inlining
import dev.mooner.neonjs.jit.JT
import dev.mooner.neonjs.jit.JitBailout
import dev.mooner.neonjs.compiler.ValueProfile
import dev.mooner.neonjs.runtime.Null
import dev.mooner.neonjs.runtime.PropCache
import dev.mooner.neonjs.runtime.PropIC
import dev.mooner.neonjs.runtime.GlobalIC
import dev.mooner.neonjs.runtime.GlobalSite
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.PropSite
import dev.mooner.neonjs.vm.PrivateIC
import dev.mooner.neonjs.vm.PrivateSite
import dev.mooner.neonjs.runtime.MathIntrinsic
import dev.mooner.neonjs.runtime.Undefined

/**
 * JavaScript's builder of the optimizing tier's graphs ([GraphBuilder]): decodes the bytecode ([Op]), builds each
 * instruction (the generic form, or what the profiles and caches allow: a shape-guarded slot, a number checked once,
 * a builtin computed in place), and refines the kinds (which numbers stay int32s).
 *
 * Calls whose callee the interpreter's feedback or the compiler's static targets name (Inlining.plan's sources), and
 * that Inlining.eligible accepts, have the callee's body built in place ([JsBody.inline]) behind a guard that exits to
 * the interpreter, before the CALL, when the function called is not a closure of that code block in the frame's realm.
 * The callee's registers are values of the graph like the caller's, so arguments and results stay unboxed.
 *
 * Instructions the IR does not have yet ([arity] -1) are not built ([JitBailout]): such blocks keep their baseline
 * code.
 */
internal class IrBuilder(
    cb: CodeBlock,
    private val ints: Boolean,
    elems: Boolean,
    /** Whether the code gets the deopt stress mode's exits: at the start and the loop headers of each body. */
    stressExits: Boolean = false,
    /** Calls compiled inlined into one another at most (0: none). */
    private val maxInlineDepth: Int = if (Inlining.ENABLED) MAX_INLINE_DEPTH else 0,
    /** Whether the code speculates on the interpreter's value profiles and the property caches (T2.SPECULATE). */
    speculate: Boolean = T2.SPECULATE,
    /** Whether loops with a call of a parameter are copied on the closure it is (Unswitch). */
    private val unswitch: Boolean = true,
    /**
     * Whether the code may exit (false: a baseline, docs/IR_NEUTRALITY.md §5): without, a call inlined is a branch on
     * the closure to its body or to the call made as a call, and nothing else speculates ([speculate] false too).
     */
    private val exits: Boolean = true,
) : GraphBuilder(cb, Graph(cb, JsOps, JsKinds.of(ints, elems), Undefined, JsDialect), stressExits, speculate) {
    /** The block compiled, as JavaScript's (GraphBuilder's is the core's code unit). */
    private val jcb: CodeBlock = cb

    /** Bytecode ints of the bodies inlined so far (a budget). */
    private var inlined = 0

    override fun unbuildable(): String? =
        if (jcb.suspends && !T2.SUSPENDABLE) "generator or async" else null

    override fun root(): Body {
        g.startsInterpreted = jcb.suspends
        return JsBody(jcb, null)
    }

    override fun entry(start: Block): Array<Value> {
        val regs = Array<Value>(cb.numRegs + g.hidden) { dead() }
        if (g.hidden > 0) regs[cb.numRegs] = add(start, Inst(JsIr.FRAME_ENV, NO_VALUES, 0, 0, 0, -1, -1).also { it.hasResult = true })
        cb.paramRegs?.forEachIndexed { i, r ->
            if (r >= 0) regs[r] = add(start, Inst(JsIr.PARAM, NO_VALUES, i, 0, 0, -1, -1).also { it.hasResult = true })
        }
        // parameters that only ever received numbers are taken as numbers, leaving at the start otherwise
        val params = jcb.profile?.params
        // (not where such a check failed before: CodeBlock.t2Failed, the parameters' bit)
        if (speculate && params != null && !cb.t2FailedAt(cb.code.size)) {
            val entry = FrameState(0, regs.copyOf())
            cb.paramRegs?.forEachIndexed { i, r ->
                if (r >= 0 && i < params.size) numberCheck(params[i].toInt() and 0xFF)?.let { op ->
                    val check = add(start, Inst(op, arrayOf(regs[r]), 0, 0, 0, -1, -1).also { it.hasResult = true })
                    check.state = entry
                    regs[r] = check
                }
            }
        }
        return regs
    }

    override fun decided(br: Inst): Block? = KnownValues.goes(br.a, br.inputs[0])?.let { br.targets[if (it) 0 else 1] }

    override fun decided(br: Inst, v: Value, last: Inst?, held: Boolean): Block? =
        (last?.let { KnownValues.goesAfter(br.a, it.a, held) } ?: KnownValues.goes(br.a, v))?.let { br.targets[if (it) 0 else 1] }

    override fun compares(i: Inst): Boolean = JT.isCompare(i.op) || i.op == Op.NOT

    override fun decidedOn(br: Inst, i: Inst, inputs: Array<Value>): Block? =
        KnownValues.goes(br.a, Inst(i.op, inputs, i.a, i.b, i.c, i.pc, i.stmt))?.let { br.targets[if (it) 0 else 1] }

    override fun simplify() {
        frameHasIt()
        checkedAlready()
        MergedObjects(g, { i, v -> replaced[i] = v }, ::resolveAll).run()
        throughPrototypes()
        if (ints && ArrayLoops(g, cb.enteredAtLoops, dead(), ::newHome) { i, v -> replaced[i] = v }.run()) {
            resolveAll()
            removeTrivialPhis()
            // (the index a handler finds, for one)
            resolveHomes()
            removeDeadPhis()
        }
        if (ArrayPatterns(g, dead()) { i, v -> replaced[i] = v }.run()) resolveAll()
        if (VIRTUAL && VirtualEnvironments(g, cb.enteredAtLoops, { br, v -> KnownValues.goes(br.a, v)?.let { br.targets[if (it) 0 else 1] } }, ::dead) { i, v -> replaced[i] = v }.run()) {
            removeTrivialPhis()
            foldBranches(g.entry)
        }
    }

    /**
     * The environment the activation started with, in the states of exits: the frame has it, unless an interpreter that
     * was in another scope entered at a loop. Without such a loop no exit needs it kept.
     */
    private fun frameHasIt() {
        if (g.hidden == 0) return
        val at = cb.numRegs
        fun own(v: Value) = v is Inst && v.op == JsIr.FRAME_ENV
        if (g.blocks.any { b -> b.site == null && b.entryRegs?.let { !own(it[at]) } == true || b.resumeEntry }) return
        val seen = HashSet<FrameState>()
        fun state(s0: FrameState) {
            var s = s0
            while (seen.add(s)) {
                val site = s.site
                if (site != null) s = site.callerState
                else if (own(s.values[at])) s.values[at] = dead().also { it.dead = true }
            }
        }
        for (b in g.blocks) for (i in b.insts) i.state?.let { state(it) }
    }

    /** Checks of variables known to be initialized, and of values known to be neither undefined nor null: none. */
    private fun checkedAlready() {
        var any = false
        for (b in g.blocks) b.insts.removeAll { i ->
            val gone = i.op == JsIr.CHECK_TDZ && KnownValues.initialized(i.inputs[0]) || i.op == Op.REQUIRE_COERCIBLE && KnownValues.notNullish(i.inputs[0])
            if (gone && i.hasResult) {
                replaced[i] = i.inputs[0]
                any = true
            }
            gone
        }
        if (any) resolveAll()
    }

    /**
     * What was built of an object not known then to be one made here (a default's, before the branch on the argument was
     * decided), as it is built of such a one: what it asks of the prototypes asked of the prototype itself, the same for
     * every object made with it, so that the object is not needed for it (MadeObjects).
     */
    private fun throughPrototypes() {
        var any = false
        for (b in g.blocks) {
            var k = 0
            while (k < b.insts.size) {
                val i = b.insts[k++]
                if (i.op != JsIr.LOAD_SLOT && i.op != JsIr.ADD_SLOT && i.op != JsIr.CHECK_ABSENT || i.c < 0) continue
                val o = i.inputs[0]
                if (o !is Inst || o.op != JsIr.NEW_INSTANCE) continue
                val chain = g.data[i.c] as Array<*>
                fun inst(op: Int, inputs: Array<Value>, a: Int, bb: Int, c: Int): Inst = Inst(op, inputs, a, bb, c, i.pc, i.stmt).also {
                    it.block = b
                    it.state = i.state
                    it.hasResult = i.hasResult && op == i.op
                }
                val instead = if (i.op == JsIr.LOAD_SLOT) listOf(inst(JsIr.CHECK_SHAPE, arrayOf(o), i.a, 0, 0),
                    inst(JsIr.LOAD_SLOT, arrayOf(o.inputs[0]), g.dataIndex(chain[0]!!), i.b, if (chain.size == 1) -1 else shapesIndex(chain.copyOfRange(1, chain.size))))
                else listOf(inst(JsIr.CHECK_CHAIN, arrayOf(o.inputs[0]), shapesIndex(chain), 0, 0), inst(i.op, i.inputs, i.a, i.b, -1))
                b.insts[k - 1] = instead[0]
                b.insts.add(k++, instead[1])
                if (i.hasResult) {
                    replaced[i] = instead[1]
                    any = true
                }
            }
        }
        if (any) resolveAll()
    }

    override fun refineKinds(kinds: Kinds) {
        if (speculate) literalTests()
        if (speculate && compareCharacters()) kinds.infer(g)
        if (ints && lowBits(kinds)) kinds.infer(g)
        if (demandInts()) kinds.infer(g)
        if (preferDoubles()) kinds.infer(g)
        unwrap(kinds)
        intArith(kinds)
        if (speculate) cells(kinds)
        if (speculate) unboxedElements(kinds)
        foldChecks(kinds)
        if (BIG_WORDS && BigWords(g, kinds, Held(g)).run()) kinds.infer(g)
        // (elements that are objects, or the code is left right there: JsIr.ELEM_USED)
        for (b in g.blocks) for (i in b.insts) if (i.op == JsIr.ELEM_OBJ || i.op == JsIr.LOAD_SLOT || i.op == JsIr.LOAD_SLOTS || i.op == JsIr.STORE_SLOT || i.op == JsIr.SLOT_CELL) {
            val e = i.inputs[0]
            if (e is Inst && e.op == JsIr.ELEM_LOAD && e.a == ElemForm.ARRAY && e.block === b) e.c = JsIr.ELEM_USED
        }
    }

    /**
     * Elements of arrays without boxes (JsIr.ELEM_OBJ): a load whose value is checked to be a number gives a double, or exits
     * before the load (the check of an int32 stays, for its own exit); and a store of a number takes an array whose elements
     * are unboxed, or are now (JSArray.unbox), and so do the loads of the same array. Not where that failed before
     * ([ElemForm.noted]), and a constant, whose box is there, is no reason to unbox an array.
     */
    private fun unboxedElements(kinds: Kinds) {
        // (a for-of's take boxed elements until the kinds say more: ArrayLoops)
        fun numbers(i: Inst) = i.op == JsIr.ELEM_LOAD && i.b == 0 && i.c != JsIr.ELEM_HOLES && (i.a == ElemForm.EITHER || i.a == ElemForm.ARRAY && i.known == JsIr.ELEM_WITHIN)
        val loads = HashMap<Inst, Boolean>()
        val stores = ArrayList<Inst>()
        for (b in g.blocks) for (i in b.insts) {
            if (numbers(i)) loads.putIfAbsent(i, false)
            else if (i.op == JsIr.ELEM_STORE && ElemForm.isArray(i.a) && JT.isNum(kinds.of(i.inputs[2]))) stores.add(i)
            else if ((i.op == JsIr.CHECK_NUMBER || i.op == JsIr.CHECK_INT32) && i.state != null) {
                val e = i.inputs[0]
                if (e is Inst && numbers(e) && (e.pc == i.pc || !notedAt(e))) loads[e] = true
            }
        }
        if (stores.isEmpty() && loads.values.none { it }) return
        fun array(i: Inst): Any? = ((i.inputs[0] as? Inst)?.inputs?.getOrNull(0) as? Inst)?.takeIf { it.op == JsIr.ELEM_OBJ }?.inputs?.get(0)?.let { readAs(it, 0) }
        val unboxed = HashSet<Any>()
        for (i in stores) if (i.inputs[2] !is Const) array(i)?.let { unboxed.add(it) }
        if (unboxed.isNotEmpty()) for (b in g.blocks) for (i in b.insts) if ((i.op == JsIr.ELEM_LOAD || i.op == JsIr.ELEM_STORE) && notedAt(i)) unboxed.remove(array(i))
        fun access(i: Inst, number: Boolean) {
            val b = i.block!!
            val data = i.inputs[0] as? Inst ?: return
            val nums = (number || i.op == JsIr.ELEM_STORE) && array(i) in unboxed
            val form = if (nums) ElemForm.NUMS else ElemForm.EITHER
            if (form == i.a && (i.op == JsIr.ELEM_STORE || !number)) return
            fun made(op: Int, a: Int, bb: Int, state: FrameState?, vararg inputs: Value) = Inst(op, arrayOf(*inputs), a, bb, 0, i.pc, i.stmt).also {
                it.state = state
                it.hasResult = op != JsIr.ELEM_STORE
                it.block = b
                it.origin = i.origin
                it.kind = kinds.result(it)
                b.insts.add(b.insts.indexOf(i), it)
            }
            val obj = data.inputs[0]
            val n = if (i.op == JsIr.ELEM_STORE) 3 else 2
            val had = i.a != ElemForm.ARRAY
            val from = if (form == i.a) data else made(JsIr.ELEM_DATA, form, if (nums) 1 else 0, if (nums) i.state else null, obj)
            val extra = if (nums) NO_VALUES else arrayOf(if (had) i.inputs[n] else made(JsIr.ELEM_NUMS, 0, 0, null, obj))
            val len = if (had) i.inputs.last() else made(JsIr.DENSE_LEN, 0, 0, null, obj)
            val x = made(i.op, form, if (number) 1 else 0, i.state, from, *i.inputs.copyOfRange(1, n), *extra, len)
            x.known = i.known
            if (i.hasResult) replaced[i] = x else b.insts.remove(i)
        }
        for (i in stores) access(i, false)
        for ((i, number) in loads) if (number || i.c == JsIr.ELEM_NUMBERS && array(i) in unboxed) access(i, true)
        resolveAll()
        // what they took of the array before
        val used = HashSet<Value>()
        for (b in g.blocks) for (i in b.insts) used.addAll(i.inputs)
        for (b in g.blocks) b.insts.removeAll { (it.op == JsIr.ELEM_DATA || it.op == JsIr.ELEM_NUMS || it.op == JsIr.DENSE_LEN) && it !in used }
    }

    /**
     * What tells [v] from other values as the program reads it: `p.data` and `m[y]` of two accesses, most likely one array, which
     * takes both to find its elements in one form (a store that unboxes them takes away what a load of another form holds).
     */
    private fun readAs(v: Value, depth: Int): Any = when {
        v is Const -> v.value ?: v
        v !is Inst || depth == MOST_READS || g.ops.info(v.op).flagsOf(v) and (OpInfo.REMOVABLE or OpInfo.ALLOCATES) != OpInfo.REMOVABLE -> v
        else -> listOf(v.op, v.a, v.b, v.c, v.inputs.map { readAs(it, depth + 1) })
    }

    /** Whether element access [i] was noted before to find an array's elements in another form ([ElemForm.noted]). */
    private fun notedAt(i: Inst): Boolean = (i.origin ?: i.block!!.site?.code ?: g.code).let { it.t2FailedAt(ElemForm.noted(it, i.pc)) }

    /**
     * Number properties read and then written (`o.x += d`, `this.n++`) through the slot's cell (JsIr.SLOT_CELL): a
     * LOAD_SLOT whose value is checked to be a number, and the STORE_SLOTs of numbers into the same slot of the same
     * object after it in the block, with nothing between that may run code or give the slot another cell. The cell is
     * then found once for both, once for all the accesses where that is known (KnownShapes), and before a loop that
     * does not change which object it is (Licm); an access is a load or a store of a double, no box made or checked.
     */
    private fun cells(kinds: Kinds) {
        if (!CELLS) return
        val found = LinkedHashMap<Inst, Inst>()
        for (b in g.blocks) {
            val loads = HashMap<Pair<Value, Int>, Inst>()
            for ((k, i) in b.insts.withIndex()) when {
                i.op == JsIr.LOAD_SLOT -> {
                    val c = b.insts.getOrNull(k + 1)
                    if (i.c < 0 && i.state != null && c != null && !JsIr.lazySlot(g, i) && (c.op == JsIr.CHECK_NUMBER || c.op == JsIr.CHECK_INT32) &&
                        c.inputs[0] === i && c.state != null) loads.putIfAbsent(i.inputs[0] to i.b, i)
                }
                i.op == JsIr.STORE_SLOT ->
                    if (!JT.isNum(kinds.of(i.inputs[1]))) loads.keys.removeIf { it.second == i.b }
                    else loads[i.inputs[0] to i.b]?.let { if (g.data[it.a] === g.data[i.a]) found[i] = it }
                i.op == JsIr.STORE_SLOTS && i.b == 0 -> (g.data[i.a] as JsIr.SlotCases).slots.let { s -> loads.keys.removeIf { it.second in s } }
                !g.ops.clean(i, kinds) -> loads.clear()
            }
        }
        if (found.isEmpty()) return
        val cells = HashMap<Inst, Inst>()
        for (load in found.values.toSet()) {
            val insts = load.block!!.insts
            val at = insts.indexOf(load)
            val cell = Inst(JsIr.SLOT_CELL, arrayOf(load.inputs[0]), load.a, load.b, insts[at + 1].pc, load.pc, load.stmt)
            cell.state = load.state
            val value = Inst(JsIr.CELL_LOAD, arrayOf<Value>(cell), load.a, load.b, 0, load.pc, load.stmt)
            for (n in listOf(cell, value)) {
                n.hasResult = true
                n.block = load.block
                n.origin = load.origin
                n.kind = kinds.result(n)
            }
            insts[at] = cell
            insts.add(at + 1, value)
            cells[load] = cell
            replaced[load] = value
        }
        for ((store, load) in found) {
            store.op = JsIr.CELL_STORE
            store.inputs[0] = cells[load]!!
            store.state = null
        }
        // the other writes of numbers there keep the cells (the object may be the one a cell is held of)
        val slots = found.values.mapTo(HashSet()) { it.b }
        for (b in g.blocks) for (i in b.insts)
            if (i.op == JsIr.STORE_SLOT && i.b in slots && JT.isNum(kinds.of(i.inputs[1]))) i.known = i.known or KnownShapes.NUMBER
        resolveAll()
    }

    override fun afterFacts(kinds: Kinds) {
        unwrap(kinds)
        foldChecks(kinds)
    }

    /**
     * Arithmetic made to wrap around ([Inst.wraps]) for its operands were ints, and one is not any more (its check, or
     * the value it was read as, is another): on doubles again, as before. Past 2^53 a double's difference is rounded, and
     * its low bits are not those of the operands' difference.
     */
    private fun unwrap(kinds: Kinds) {
        while (true) {
            var changed = false
            for (b in g.blocks) for (i in b.insts) if (i.wraps && JsIr.intArith(i.op) && i.inputs.any { kinds.of(it) != JT.INT }) {
                i.wraps = false
                changed = true
            }
            if (!changed) return
            kinds.infer(g)
        }
    }

    override fun last(kinds: Kinds) {
        if (APPENDS) Appends(g, kinds).run()
    }

    override fun finish(kinds: Kinds) {
        if (speculate) {
            if (MadeObjects(g, kinds, { i, v -> replaced[i] = v }, ::resolveAll).run()) {
                kinds.infer(g)
                unwrap(kinds)
                foldChecks(kinds)
                removeDeadCode(kinds)
            }
            shareElems(kinds)
            fuseAdds(kinds)
            Unboxing(g, kinds).run()
        }
    }

    /**
     * What element accesses read of the array itself (ELEM_OBJ, ELEM_DATA...) read again of the same array: the value
     * read before, in the block or in the only one before it, unless an instruction since may have changed it. Not
     * across a loop's header or into the block made before a loop (Licm): on-stack replacement there makes the values
     * the loop uses again from the registers.
     */
    private fun shareElems(kinds: Kinds) {
        val out = HashMap<Block, HashMap<List<Any>, Inst>>()
        val entries = g.blocks.mapNotNullTo(HashSet()) { it.loopEntry }
        var shared = false
        for (b in g.blocks) {
            val before = if (b.loopHeader || b.catchEntry || b.resumeEntry || b in entries) null else b.preds.singleOrNull()
            val known = out[before]?.let { HashMap(it) } ?: HashMap()
            for (i in b.insts) {
                if (i.op in JsIr.ELEM_OBJ..JsIr.ELEM_OFF || i.op in LOADED) {
                    for (k in i.inputs.indices) i.inputs[k] = resolve(i.inputs[k])
                    val held = known.putIfAbsent(listOf(i.op, i.a, i.inputs[0]), i)
                    if (held != null) {
                        replaced[i] = held
                        shared = true
                    }
                } else if (g.ops.writesArray(i, kinds)) known.keys.removeIf { it[0] == JsIr.ELEM_DATA || it[0] in LOADED }
            }
            out[b] = known
        }
        if (shared) resolveAll()
    }

    /**
     * The additions of properties to an object without any (a constructor's `this.a = a; this.b = b`) as one
     * ADD_SLOTS: the values, then the last shape, in place of a transition per property. The run starts at an
     * ADD_SLOT of an object of an empty shape (its checks and its exit stay, the instruction's) and goes on over
     * ADD_SLOTs of the same object with nothing left to check (KnownShapes: the shape is the one the addition before
     * moved to).
     *
     * For an object the code just made (NEW_THIS), instructions between the additions that only compute (`this.n = a
     * + 1`: no exit, no effect, the object not among their inputs) stay before the run, which is made at its last
     * addition: nothing between sees the object, and the first addition's exit, taken later, finds what it would have.
     */
    private fun fuseAdds(kinds: Kinds) {
        val all = KnownShapes.SHAPE or KnownShapes.EXTENSIBLE or KnownShapes.CHAIN
        // (which inlined calls leave no record: their InlineEnter and InlineExit are nothing between two additions)
        QuietInlines.run(g, kinds)
        for (b in g.blocks) {
            var k = 0
            while (k < b.insts.size) {
                val first = b.insts[k]
                k++
                if (first.op != JsIr.ADD_SLOT) continue
                val from = g.data[first.a] as? dev.mooner.neonjs.runtime.Shape ?: continue
                if (!from.shared || from.size != 0) continue
                val obj = first.inputs[0]
                val fresh = obj is Inst && (obj.op == JsIr.NEW_THIS || obj.op == JsIr.NEW_INSTANCE)
                val run = arrayListOf(first)
                var blk = b
                var at = k
                while (at < blk.insts.size && run.size < dev.mooner.neonjs.runtime.ObjectLiteralSite.MAX_KEYS) {
                    val next = blk.insts[at]
                    if (next.op == JsIr.ADD_SLOT) {
                        if (next.inputs[0] !== obj || next.known != all || next.state != null || g.data[next.a] !== g.data[run.last().b]) break
                        run.add(next)
                    } else if (fresh && next.op == Ir.GOTO) {
                        // on into the one block that follows (a constructor compiled inlined is blocks of its own: a
                        // derived class's properties come after its parent's)
                        val x = next.targets.singleOrNull() ?: break
                        if (x.preds.size != 1 || x.phis.isNotEmpty() || x.loopHeader || x.catchEntry || x.resumeEntry || x.handler !== blk.handler) break
                        blk = x
                        at = 0
                        continue
                    } else if (fresh && (next.op == Ir.INLINE_ENTER || next.op == Ir.INLINE_EXIT) && next.callee?.quiet == true) {
                        // nothing
                    } else if (!fresh || next.state != null || !g.ops.removable(next, kinds) || next.inputs.any { it === obj }) break
                    at++
                }
                // (one addition too: the map of an object's first property made with it)
                val shapes = Array(run.size) { g.data[run[it].b] as dev.mooner.neonjs.runtime.Shape }
                if (shapes.withIndex().any { (n, s) -> s.size != n + 1 }) continue
                val fused = Inst(JsIr.ADD_SLOTS, arrayOf(obj, *Array(run.size) { run[it].inputs[1] }), first.a,
                    g.dataIndex(shapes.last()), first.c, first.pc, first.stmt)
                fused.state = first.state
                fused.known = first.known
                // (its exit is the first addition's, in that one's code, wherever the run ends)
                fused.origin = first.origin ?: (b.site?.code ?: g.code)
                // at the last addition's place, the others gone
                val lastBlock = run.last().block!!
                fused.block = lastBlock
                lastBlock.insts[lastBlock.insts.indexOf(run.last())] = fused
                for (r in run) if (r !== run.last()) r.block!!.insts.remove(r)
                k = if (lastBlock === b) b.insts.indexOf(fused) + 1 else k - 1
            }
        }
    }

    /**
     * A value checked as an int32 (CHECK_INT32) is held as an int, which pays only where it is used as one: a bitwise
     * operand, an element key, a comparison with what is an int in any case (a counter), or a phi so used. Where it is only used
     * as a double, it would be widened at every use (in a loop, every iteration), and two such values compare as well as the
     * doubles they are, so it is checked as a number instead, once. Returns whether a check changed (kinds are inferred
     * again then).
     */
    private fun preferDoubles(): Boolean {
        val asInt = HashSet<Value>()
        val compares = ArrayList<Inst>()
        for (b in g.blocks) {
            for (i in b.insts) when {
                JT.isBitwise(i.op) || i.op == Op.BNOT -> asInt.addAll(i.inputs)
                JT.isCompare(i.op) -> if (i.inputs[0].kind == JT.INT && i.inputs[1].kind == JT.INT) compares.add(i)
                JsIr.intArith(i.op) && i.kind == JT.INT -> asInt.addAll(i.inputs)
                i.op == Op.GET_ELEM || i.op == Op.PUT_ELEM || i.op == Op.TO_KEY_FOR_BASE || i.op == JsIr.ELEM_LOAD || i.op == JsIr.ELEM_KEY || i.op == JsIr.CHAR_AT || i.op == JsIr.CHAR_CODE -> asInt.add(i.inputs[1])
                i.op == JsIr.ELEM_IN -> asInt.add(i.inputs[0])
                i.op == JsIr.ELEM_NEXT -> asInt.add(i.inputs[1])
                i.op == JsIr.ELEM_STORE -> {
                    asInt.add(i.inputs[1])
                    if (ElemForm.isInteger(i.a)) asInt.add(i.inputs[2])
                }
            }
        }
        fun free(v: Value) = v is Const || (v is Phi || v is Inst && v.op == JsIr.CHECK_INT32) && v !in asInt
        // (what a conversion of a number gives is the number it takes: `k - x-- | 0` uses x's)
        do {
            var more = false
            for (i in compares) if (!(free(i.inputs[0]) && free(i.inputs[1])) && asInt.addAll(i.inputs)) more = true
            for (b in g.blocks) for (p in b.phis) if (p.kind == JT.INT && p in asInt && asInt.addAll(p.inputs)) more = true
            for (b in g.blocks) for (i in b.insts) {
                if ((i.op == Op.TO_NUMERIC || i.op == Op.TO_NUMBER) && i in asInt && asInt.add(i.inputs[0])) more = true
                if (i.op == Ir.RESUME_SLOT && i.kind == JT.INT && i in asInt && g.resumed(i)?.let { asInt.add(it) } == true) more = true
            }
        } while (more)
        var changed = false
        for (b in g.blocks) for (i in b.insts) if (i.op == JsIr.CHECK_INT32 && i !in asInt) {
            i.op = JsIr.CHECK_NUMBER
            changed = true
        }
        return changed
    }

    /**
     * Int32 arithmetic (JsIr.intArith) pays where its int is used as one: a bitwise operand, an element key, or the
     * operand of such arithmetic (through phis); and a remainder always (the double one is a library call). A comparison
     * costs the same on doubles: a counter only compared stays one, as the baseline's (no overflow check). Elsewhere (a sum only read as a number) it would cost an overflow check where doubles cost nothing and can
     * be moved out of a loop, so it is made on doubles: its state goes. Returns whether one changed (kinds are inferred
     * again then).
     */
    private fun demandInts(): Boolean {
        val demanded = HashSet<Value>()
        val work = ArrayDeque<Value>()
        fun demand(v: Value) {
            if (v.kind == JT.INT && demanded.add(v)) work.add(v)
        }
        for (b in g.blocks) for (i in b.insts) when {
            JT.isBitwise(i.op) || i.op == Op.BNOT -> i.inputs.forEach { demand(it) }
            i.op == Op.GET_ELEM || i.op == Op.PUT_ELEM || i.op == Op.TO_KEY_FOR_BASE || i.op == JsIr.ELEM_LOAD || i.op == JsIr.ELEM_KEY || i.op == JsIr.CHAR_AT || i.op == JsIr.CHAR_CODE -> demand(i.inputs[1])
            i.op == JsIr.ELEM_IN -> demand(i.inputs[0])
            i.op == JsIr.ELEM_NEXT -> demand(i.inputs[1])
            i.op == JsIr.ELEM_STORE -> {
                demand(i.inputs[1])
                if (ElemForm.isInteger(i.a)) demand(i.inputs[2])
            }
            i.op == Op.MOD && i.state != null && i.kind == JT.INT -> demand(i)
        }
        while (work.isNotEmpty()) {
            when (val v = work.removeLast()) {
                is Phi -> v.inputs.forEach { demand(it) }
                is Inst -> if (v.op == Ir.RESUME_SLOT) g.resumed(v)?.let { demand(it) } else if (v.op == JsIr.ELEM_KEY) demand(v.inputs[1]) else if (JsIr.intArith(v.op) || v.op == Op.TO_NUMERIC) v.inputs.forEach { demand(it) }
            }
        }
        var changed = false
        for (b in g.blocks) for (i in b.insts) if (JsIr.intArith(i.op) && i.state != null && i.kind == JT.INT && i !in demanded) {
            i.state = null
            changed = true
        }
        return changed
    }

    /**
     * After the kinds: the int32 arithmetic that stays on doubles needs no exit (its state goes); an int ADD or SUB whose
     * every use is a bitwise operator (which takes its operands to 32 bits) wraps around instead of exiting, as its
     * exact result would be truncated the same way; and so does `>>>` of numbers whose uses all are bitwise: its uint32
     * stays the int of the same bits (Inst.wraps). The interpreter may use one otherwise all the same, on a way the graph
     * does not have (a branch known not to go there while an assumption holds) or after a suspension: what holds it for
     * the interpreter holds the exact number.
     */
    private fun intArith(kinds: Kinds) {
        val uses = users()
        val held by lazy(LazyThreadSafetyMode.NONE) { Held(g) }
        val exact = HashMap<Value, Value>()
        fun truncated(v: Inst) = uses[v]?.all {
            it is Inst && (JT.isBitwise(it.op) || (it.op == JsIr.ELEM_STORE && ElemForm.truncates(it.a) && it.inputs[1] !== v))
        } == true && v !in held.fixed
        for (b in g.blocks) for (i in b.insts.toTypedArray()) {
            if (JsIr.intArith(i.op) && i.state != null) {
                if (i.kind != JT.INT) i.state = null
                else if ((i.op == Op.ADD || i.op == Op.SUB) && truncated(i)) {
                    i.wraps = true
                    i.state = null
                    if (held.holds(i)) exact[i] = virtual(JsIr.HELD_NUMBER, i.op, i, i.inputs[0], i.inputs[1])
                }
            } else if (i.op == JsIr.ELEM_STORE && i.a == ElemForm.ARRAY) {
                // an element that was only checked to be a number, stored in another: the box it has
                val c = i.inputs[2]
                if (c is Inst && (c.op == JsIr.CHECK_NUMBER || c.op == JsIr.CHECK_INT32)) c.inputs[0].let {
                    if (it is Inst && it.op == JsIr.ELEM_LOAD && it.a == ElemForm.ARRAY) i.inputs[2] = it
                }
            } else if (i.op == Op.SHR && ints && i.inputs.all { JT.isNum(kinds.of(it)) } && truncated(i)) {
                i.kind = JT.INT
                i.wraps = true
                if (held.holds(i)) exact[i] = virtual(JsIr.HELD_NUMBER, Op.SHR, i, i)
            }
        }
        if (exact.isNotEmpty()) held.replace(exact)
        boundedSteps(kinds)
    }

    /**
     * `/[a-z]/.test(s)`, where nothing but the call sees the object of the literal: `test` is read of the prototype the
     * realm's literals have, and asked without the object ([Direct.testLiteral]); an exit in between makes it.
     */
    private fun literalTests() {
        val literals = ArrayList<Inst>()
        for (b in g.blocks) for (i in b.insts) if (i.op == Op.NEW_REGEXP) literals.add(i)
        if (literals.isEmpty()) return
        val uses = users()
        val held = Held(g)
        val made = HashMap<Value, Value>()
        for (r in literals) {
            val site = (ScalarReplacement.codeOf(g, r) as CodeBlock).constants[r.a] as? dev.mooner.neonjs.compiler.RegExpSite ?: continue
            if ('g' in site.flags || 'y' in site.flags || r in held.fixed) continue
            val us = uses[r] ?: continue
            val load = us.singleOrNull { it is Inst && it.op == JsIr.LOAD_SLOT } as Inst? ?: continue
            val check = us.singleOrNull { it !== load } as? Inst ?: continue
            val chain = if (load.c < 0) null else g.data[load.c] as Array<*>
            if (chain == null || chain.size != 1 || load.state == null || check.op != JsIr.CHECK_CLASS || held.holds(check)) continue
            val test = uses[check]?.singleOrNull() as? Inst ?: continue
            if (test.op != JsIr.DIRECT || dev.mooner.neonjs.builtins.Direct.entries[test.a].id != dev.mooner.neonjs.builtins.Direct.TEST || test.inputs[0] !== check) continue
            val b = load.block!!
            val proto = Inst(JsIr.REGEXP_PROTO, NO_VALUES, 0, 0, 0, load.pc, load.stmt)
            proto.hasResult = true
            proto.state = load.state
            proto.origin = load.origin
            proto.block = b
            b.insts.add(b.insts.indexOf(load), proto)
            instead(load, Inst(JsIr.LOAD_SLOT, arrayOf(proto), g.dataIndex(chain[0]!!), load.b, -1, load.pc, load.stmt), uses, made)
            val at = g.dataIndex(site)
            val of = Inst(JsIr.DATA, NO_VALUES, at, 0, 0, test.pc, test.stmt)
            of.hasResult = true
            val t = test.block!!
            of.block = t
            t.insts.add(t.insts.indexOf(test), of)
            instead(test, Inst(JsIr.DIRECT, arrayOf(of, proto, *test.inputs.copyOfRange(1, test.inputs.size)), dev.mooner.neonjs.builtins.Direct.testLiteral.index, test.b, test.c, test.pc, test.stmt), uses, made)
            made[r] = virtual(JsIr.HELD_REGEXP, at, r)
            check.block!!.insts.remove(check)
            r.block!!.insts.remove(r)
        }
        held.replace(made)
    }

    /** [new] in the place of [old], whose [uses] read it from here on; what is held of it is replaced as [made] says. */
    private fun instead(old: Inst, new: Inst, uses: Map<Value, List<Any>>, made: HashMap<Value, Value>) {
        new.hasResult = old.hasResult
        new.state = old.state
        new.origin = old.origin
        new.kind = old.kind
        new.known = old.known
        val b = old.block!!
        new.block = b
        b.insts[b.insts.indexOf(old)] = new
        for (u in uses[old].orEmpty()) {
            if (u is Phi) for (k in u.inputs.indices) if (u.inputs[k] === old) u.inputs[k] = new
            if (u is Inst) for (k in u.inputs.indices) if (u.inputs[k] === old) u.inputs[k] = new
        }
        made[old] = new
    }

    /** The instructions that read each value (phis too); not the states of exits. */
    private fun users(): HashMap<Value, ArrayList<Any>> {
        val uses = HashMap<Value, ArrayList<Any>>()
        for (b in g.blocks) {
            for (p in b.phis) for (v in p.inputs) uses.getOrPut(v) { ArrayList() }.add(p)
            for (i in b.insts) for (v in i.inputs) uses.getOrPut(v) { ArrayList() }.add(i)
        }
        return uses
    }

    /** A virtual instruction [op] (Inst.virtual: made by the exits that hold it) after [i]. */
    private fun virtual(op: Int, a: Int, i: Inst, vararg inputs: Value): Inst {
        val e = Inst(op, arrayOf(*inputs), a, 0, 0, i.pc, i.stmt)
        e.hasResult = true
        e.virtual = true
        e.kind = JT.ANY
        val b = i.block!!
        e.block = b
        b.insts.add(b.insts.indexOf(i) + 1, e)
        return e
    }

    /**
     * Characters (`s[i]`, `s.charAt(i)`) only compared with characters, constant ones or others such: as code units
     * (CHAR_CODE), no string made. Where there is none, `s[i]` is undefined, which is neither above nor below nor equal to
     * a character, as NaN; charAt's "" is below any and equal to another, as -1 (CHAR_LESS). Two of `s[i]` that may both be
     * none are not compared for equality so (they are equal then), nor is charAt of what may be no number compared so but
     * with a constant.
     * An exit whose state holds one makes the string. One that something else takes too is read once more as a code unit,
     * for those of its uses that compare it with one constant character. Returns whether there were any (the kinds are
     * inferred again then).
     */
    private fun compareCharacters(): Boolean {
        val found = LinkedHashSet<Inst>()
        for (b in g.blocks) for (i in b.insts)
            if (i.op == JsIr.CHAR_AT && JsIr.isString(i.inputs[0]) && (i.a == 0 || i.state != null)) found.add(i)
        if (found.isEmpty()) return false
        val uses = users()
        val held = Held(g)
        val all = found.toList()
        found.removeAll { it in held.fixed }
        fun character(v: Value) = v in found || v is Const && (v.value as? String)?.length == 1
        // (the ways to say "none": 1 has none)
        fun none(v: Value): Int = if (v is Const) 1 else (v as Inst).let { if (it.a == 0 && JT.isNum(it.inputs[1].kind)) JsIr.CHAR_LESS else it.a }
        fun compared(c: Inst) = uses[c]?.all {
            it is Inst && JT.isCompare(it.op) && character(it.inputs[0]) && character(it.inputs[1]) && none(it.inputs[0]).let { a ->
                val b = none(it.inputs[1])
                if (it.op == Op.SEQ || it.op == Op.SNE || it.op == Op.EQ || it.op == Op.NE) a == 1 || b == 1 || a + b >= JsIr.CHAR_OPEN + JsIr.CHAR_LESS
                else a != 0 && b != 0
            }
        } == true
        while (found.removeAll { !compared(it) }) Unit
        val strings = HashMap<Value, Value>()
        for (c in found) {
            c.op = JsIr.CHAR_CODE
            if (none(c) == JsIr.CHAR_LESS) c.c = JsIr.CHAR_LESS
            for (u in uses[c]!!) (u as Inst).inputs.let { inputs ->
                for (k in inputs.indices) ((inputs[k] as? Const)?.value as? String)?.let { inputs[k] = Const(it[0].code.toDouble()) }
            }
            if (held.holds(c)) strings[c] = virtual(JsIr.HELD_CHAR, c.a, c, c)
        }
        held.replace(strings)
        return comparedToo(all.filter { it !in found }, uses) || found.isNotEmpty()
    }

    /** As [compareCharacters], the comparisons with a constant character of characters ([of]) something else takes too. */
    private fun comparedToo(of: List<Inst>, uses: Map<Value, List<Any>>): Boolean {
        var any = false
        for (c in of) {
            val none = if (c.a == 0 && JT.isNum(c.inputs[1].kind)) JsIr.CHAR_LESS else c.a
            val compared = uses[c]?.filter {
                it is Inst && JT.isCompare(it.op) && it.inputs.any { v -> v is Const && (v.value as? String)?.length == 1 } &&
                    (none != 0 || it.op == Op.SEQ || it.op == Op.SNE || it.op == Op.EQ || it.op == Op.NE)
            }?.distinct()
            if (compared.isNullOrEmpty()) continue
            val code = Inst(JsIr.CHAR_CODE, c.inputs.copyOf(), c.a, c.b, if (none == JsIr.CHAR_LESS) none else c.c, c.pc, c.stmt)
            code.hasResult = true
            code.state = c.state
            code.origin = c.origin
            val b = c.block!!
            code.block = b
            b.insts.add(b.insts.indexOf(c) + 1, code)
            for (u in compared) (u as Inst).inputs.let { inputs ->
                for (k in inputs.indices) {
                    if (inputs[k] === c) inputs[k] = code
                    else ((inputs[k] as? Const)?.value as? String)?.let { inputs[k] = Const(it[0].code.toDouble()) }
                }
            }
            any = true
        }
        return any
    }

    /**
     * Additions, subtractions and products of int32s of which only the low 32 bits are used in the end, by a bitwise
     * operator (`h * 31 + c | 0`, `(h << 5) - h + c | 0`): made on ints that wrap around (Inst.wraps), without a check.
     * As doubles they are exact while no value on the way can pass 2^53, so their low bits are the ints'. The interpreter
     * may use a value on the way otherwise (`h * 31 + c` where c turns out a string): an exit whose state holds one
     * makes the exact number. Returns whether there were any (the kinds are inferred again then).
     */
    private fun lowBits(kinds: Kinds): Boolean {
        val found = LinkedHashSet<Inst>()
        for (b in g.blocks) for (i in b.insts)
            if ((i.op == Op.ADD || i.op == Op.SUB || i.op == Op.MUL) && i.inputs.all { JT.isNum(kinds.of(it)) }) found.add(i)
        if (found.isEmpty()) return false
        val uses = users()
        val held = Held(g)
        val bounds = HashMap<Value, Double>()
        // the largest magnitude [v] can have, infinite where it may not be an integer
        fun bound(v: Value): Double = bounds.getOrPut(v) {
            if (v is Inst && v in found) {
                val (l, r) = bound(v.inputs[0]) to bound(v.inputs[1])
                if (v.op == Op.MUL) l * r else l + r
            } else if (kinds.of(v) != JT.INT) Double.POSITIVE_INFINITY
            else if (v is Const) Math.abs(v.value as Double)
            else 2147483648.0
        }
        fun bitwise(u: Any, v: Value) = u is Inst && (JT.isBitwise(u.op) || u.op == Op.BNOT ||
            u.op == JsIr.ELEM_STORE && ElemForm.truncates(u.a) && u.inputs[1] !== v)
        found.removeAll(found.filter { !(bound(it) <= 9007199254740992.0) }.toSet())
        fun low(i: Inst): Boolean {
            val us = uses[i] ?: return false
            return us.all { bitwise(it, i) || it is Inst && it in found } && i !in held.fixed &&
                i.inputs.all { it in found || kinds.of(it) == JT.INT }
        }
        while (found.removeAll { !low(it) }) Unit
        val exact = HashMap<Value, Inst>()
        fun exactly(i: Inst): Inst = exact.getOrPut(i) {
            virtual(JsIr.HELD_NUMBER, i.op, i, *Array(2) { k -> i.inputs[k].let { if (it is Inst && it in found) exactly(it) else it } })
        }
        for (i in found) {
            i.wraps = true
            i.state = null
            // (all of its uses bitwise ones or not: the interpreter may go where the graph does not)
            if (held.holds(i)) exactly(i)
        }
        held.replace(exact)
        return found.isNotEmpty()
    }

    /**
     * A loop counter's `++` where `i < n` holds (n an int: i is below the largest int32) cannot leave the int32 range,
     * nor `--` where `i > n` holds: no check, no exit (an exit in a loop also keeps ART from optimizing it). The test
     * holds where the branch on it goes, if that block has no other way in and dominates the step.
     */
    private fun boundedSteps(kinds: Kinds) {
        val index = HashMap<Block, Int>()
        for ((k, b) in g.blocks.withIndex()) index[b] = k
        val idom by lazy { IrVerifier.dominators(g, index) }
        fun dominates(a: Block, b: Block): Boolean {
            var x: Block? = b
            while (x != null) {
                if (x === a) return true
                val d = idom[x]
                x = if (d == null || d === x || index[d] == null) null else d
            }
            return false
        }
        // the blocks where v < n (below) or v > n (above) holds, n an int, by the branches testing it
        val below = HashMap<Value, ArrayList<Block>>()
        val above = HashMap<Value, ArrayList<Block>>()
        for (b in g.blocks) {
            val t = b.insts.lastOrNull() ?: continue
            val c = t.inputs.firstOrNull() as? Inst ?: continue
            if (t.op != Ir.BRANCH || (t.a != Op.JUMP_IF_FALSE && t.a != Op.JUMP_IF_TRUE) || c.inputs.size != 2) continue
            val holds = if (t.a == Op.JUMP_IF_FALSE) t.targets[1] else t.targets[0]
            if (holds.preds.size != 1) continue
            val (l, r) = c.inputs[0] to c.inputs[1]
            when {
                c.op == Op.LT && kinds.of(r) == JT.INT -> below.getOrPut(l) { ArrayList() }.add(holds)
                c.op == Op.GT && kinds.of(l) == JT.INT -> below.getOrPut(r) { ArrayList() }.add(holds)
                c.op == Op.GT && kinds.of(r) == JT.INT -> above.getOrPut(l) { ArrayList() }.add(holds)
                c.op == Op.LT && kinds.of(l) == JT.INT -> above.getOrPut(r) { ArrayList() }.add(holds)
            }
        }
        if (below.isEmpty() && above.isEmpty()) return
        for (b in g.blocks) for (i in b.insts) {
            if ((i.op != Op.INC && i.op != Op.DEC) || i.state == null || i.kind != JT.INT) continue
            var v = i.inputs[0]
            if (v is Inst && v.op == Op.TO_NUMERIC) v = v.inputs[0]
            val where = (if (i.op == Op.INC) below[v] else above[v]) ?: continue
            if (where.any { dominates(it, b) }) {
                i.state = null
                // (an int without its exit too: kinds inferred again, after the facts, made every such counter a double)
                i.wraps = true
            }
        }
    }

    /**
     * Number checks of values that are numbers already (a literal's property read as the value it was made of, a
     * checked load checked again): one of a number of its own kind goes, its uses taking the value; another (a double
     * of an int) only converts it and needs no exit, so its state goes (an exit in a loop keeps ART from optimizing it).
     */
    private fun foldChecks(kinds: Kinds) {
        var folded = false
        for (b in g.blocks) for (i in b.insts) {
            // (a number key is itself; the access it is for checks the array)
            if (i.op == JsIr.ELEM_KEY && JT.isNum(kinds.of(i.inputs[1]))) {
                replaced[i] = i.inputs[1]
                folded = true
                continue
            }
            // (a string or a number is a concatenation's part as it is)
            if (i.op == Op.TO_PART && (JT.isNum(kinds.of(i.inputs[0])) || resolve(i.inputs[0]).let { JsIr.isString(it) || it is Inst && it.op == Op.CONCAT })) {
                // (what it would do with another value is done where the check of this one leaves: the check stays)
                relyOnChecks(i.inputs[0])
                replaced[i] = i.inputs[0]
                folded = true
                continue
            }
            // (a number converted to one is itself; one of a constant whose check goes below would be left with another kind)
            if ((i.op == Op.TO_NUMERIC || i.op == Op.TO_NUMBER) && kinds.of(i.inputs[0]).let { JT.isNum(it) && (it == i.kind || i.inputs[0] is Const) }) {
                // (what it would do with another value is done where the check of this one leaves: the check stays)
                relyOnChecks(i.inputs[0])
                replaced[i] = i.inputs[0]
                folded = true
                continue
            }
            if (i.op != JsIr.CHECK_NUMBER && i.op != JsIr.CHECK_INT32) continue
            val k = kinds.of(i.inputs[0])
            if (!JT.isNum(k) || (i.op == JsIr.CHECK_INT32 && k != JT.INT)) continue
            // (a constant is of the kind it is used as)
            if (k == i.kind || i.inputs[0] is Const) {
                replaced[i] = i.inputs[0]
                folded = true
            } else i.state = null
        }
        if (folded) resolveAll()
    }

    /** A JavaScript function's body: its bytecode decoded, each instruction built. */
    private inner class JsBody(code: CodeBlock, site: InlineSite?, outerHandler: Block? = null) :
        Body(code, site, outerHandler, if (Environments.explicit(code)) 1 else 0) {
        /** The body's code, as JavaScript's (Body's is the core's code unit). */
        private val jcode: CodeBlock = code

        /** The register of the environment ([Body.hidden]), or -1: the same all through the body. */
        private val envReg = if (hidden > 0) nregs - 1 else -1

        /** Whether the code enters scopes or changes the frame's environment otherwise than by putting it back. */
        private val changesEnv = Environments.changes(jcode)

        /** The environment where [at] is: a value, or null where it is the frame's. */
        private fun env(at: At): Value? = if (envReg >= 0) at.regs[envReg] else site?.env

        /** The arguments of the call an inlined body is of, as they were checked for it. */
        private var called = NO_VALUES

        /** The registers of the body as it is entered: the parameters' the values of [args], the environment [env]. */
        fun entered(args: Array<Value>, env: Value): Array<Value> {
            called = args
            val regs = Array<Value>(nregs) { dead() }
            jcode.paramRegs?.forEachIndexed { i, r -> if (r >= 0 && i < args.size) regs[r] = args[i] }
            if (envReg >= 0) regs[envReg] = env
            return regs
        }

        override fun length(pc: Int): Int = Op.length(bc, pc)

        override fun operand(pc: Int, k: Int): Int = if (Op.operands[bc[pc]] >= k) bc[pc + k] else 0

        override fun targets(pc: Int): IntArray? {
            val op = bc[pc]
            val next = pc + Op.length(bc, pc)
            return when {
                op == Op.JUMP -> intArrayOf(bc[pc + 1])
                // a conditional jump to the next instruction is one edge (built as a GOTO: ToBoolean and the nullish
                // tests have no effect)
                isJumpOp(op) -> if (bc[pc + 1] == next) intArrayOf(next) else intArrayOf(bc[pc + 1], next)
                op == Op.ITER_STEP || op == Op.FOR_IN_NEXT -> intArrayOf(bc[pc + 2], next)
                op == Op.HOSTED_ELEM -> intArrayOf(bc[pc + 3], next)
                // (to its target where the activation resumed to return)
                op == Op.RESUME_DISPATCH -> if (bc[pc + 1] == next) intArrayOf(next) else intArrayOf(bc[pc + 1], next)
                op == Op.ITER_RESULT_STEP -> intArrayOf(bc[pc + 2], next)
                op == Op.ASYNC_ITER_CLOSE || op == Op.YSTAR || op == Op.YSTAR_ASYNC_CALL || op == Op.YSTAR_ASYNC_RESULT -> intArrayOf(bc[pc + 3], next)
                op == Op.JUMP_TABLE -> IntArray(bc[pc + 2] + 1) { bc[pc + 3 + it] }
                op == Op.RETURN || op == Op.THROW || op == Op.THROW_ERROR -> IntArray(0)
                else -> null
            }
        }

        override fun supported(pc: Int): Boolean {
            val op = bc[pc]
            return isJumpOp(op) || op == Op.RETURN || op == Op.THROW || op == Op.THROW_ERROR || arity(bc, op, pc) >= 0 ||
                op in BUILT_OPS
        }

        override fun regsRead(pc: Int): IntArray = named(pc).let { if (envReg >= 0 && Environments.reads(bc[pc])) it + envReg else it }

        private fun named(pc: Int): IntArray = when (bc[pc]) {
            Op.LOAD_REG, Op.LOAD_REG_TDZ, Op.CHECK_REG_TDZ, Op.ITER_STEP, Op.ITER_STEP_U, Op.ITER_REST, Op.ITER_CLOSE,
            Op.ITER_CLOSE_THROW, Op.FOR_IN_NEXT, Op.JUMP_TABLE, Op.ITER_NEXT_CALL, Op.ITER_RESULT_STEP, Op.ASYNC_ITER_CLOSE ->
                intArrayOf(bc[pc + 1])
            Op.MAKE_METHOD -> intArrayOf(bc[pc + 2])
            Op.HOSTED_ELEM -> intArrayOf(bc[pc + 1], bc[pc + 2])
            // (its old value read: `this` once only)
            Op.INIT_THIS_REG -> intArrayOf(bc[pc + 1])
            // yield*: the iterator and the mode (written where it is done, read before)
            Op.YSTAR, Op.YSTAR_ASYNC_CALL, Op.YSTAR_ASYNC_RESULT -> intArrayOf(bc[pc + 1], bc[pc + 2])
            else -> NO_REGS
        }

        override fun regWritten(pc: Int): Int = when (bc[pc]) {
            Op.STORE_REG, Op.INIT_THIS_REG -> bc[pc + 1]
            Op.PUSH_SCOPE, Op.POP_SCOPE, Op.COPY_SCOPE, Op.SET_ENV, Op.PUSH_WITH -> envReg
            else -> -1
        }

        override fun nameAt(pc: Int): String = Op.names[bc[pc]]

        override fun buildOp(at: At): Boolean = with(at) {
            if (speculate && pc == b.pc && cur === b) stepNumber(at)
            when (op) {
                // (the rest of a builtin's work, which an exit leaves to it: the code here does it itself)
                Op.NOP, Op.HOSTED_REST -> {}
                Op.PUSH_UNDEF -> stack.add(dead())
                Op.PUSH_NULL -> stack.add(Const(Null))
                Op.PUSH_TRUE -> stack.add(Const(true))
                Op.PUSH_FALSE -> stack.add(Const(false))
                Op.PUSH_INT -> stack.add(Const(a.toDouble()))
                Op.PUSH_CONST -> stack.add(Const(code.constants[a], a, code))
                Op.POP -> pop()
                Op.DUP -> stack.add(stack.lastOrNull() ?: throw JitBailout("operand stack underflow at $pc"))
                Op.DUP2 -> permute(2, intArrayOf(0, 1, 0, 1))
                Op.DUP3 -> permute(3, intArrayOf(0, 1, 2, 0, 1, 2))
                Op.SWAP -> permute(2, intArrayOf(1, 0))
                Op.ROT3 -> permute(3, intArrayOf(2, 0, 1))
                Op.ROT4 -> permute(4, intArrayOf(3, 0, 1, 2))
                Op.LOAD_REG -> stack.add(regs[a]!!)
                Op.STORE_REG -> {
                    regs[a] = pop()
                    home(a)
                }
                Op.LOAD_REG_TDZ -> regs[a]!!.let { v ->
                    // (an object a construction made, a derived constructor's `this` after its super(): initialized)
                    if (JsIr.constructed(v)) stack.add(v)
                    else stack.add(add(cur, Inst(JsIr.CHECK_TDZ, arrayOf(v), bb, 0, 0, pc, stmt).also { it.hasResult = true }))
                }
                Op.CHECK_REG_TDZ -> add(cur, Inst(JsIr.CHECK_TDZ, arrayOf(regs[a]!!), bb, 0, 0, pc, stmt))
                // an inlined body's `this` was bound when it was entered
                Op.LOAD_THIS -> site.let { s ->
                    if (s != null) stack.add(s.thisValue)
                    else stack.add(add(cur, Inst(op, NO_VALUES, if (jcode.flags and CodeBlock.DERIVED != 0) 1 else 0, 0, 0, pc, stmt).also { it.hasResult = true }))
                }
                Op.LOAD_ENV, Op.LOAD_ENV_TDZ, Op.CHECK_ENV_TDZ -> envLoad(at)
                Op.PUSH_SCOPE, Op.POP_SCOPE, Op.COPY_SCOPE, Op.GET_ENV, Op.SET_ENV, Op.STORE_ENV, Op.LOAD_IMPORT, Op.MAKE_CLOSURE,
                Op.MAKE_METHOD, Op.MAKE_CLASS -> inEnv(at)
                // an inlined body's arguments are the call's: undefined past them, those left in an array (a rest parameter)
                Op.LOAD_ARG -> site.let { s ->
                    if (s == null) inst(op, NO_VALUES, result = true)
                    else stack.add(called.let { if (a < it.size) it[a] else dead() })
                }
                Op.CREATE_REST -> site.let { s ->
                    inst(if (s == null) op else Op.NEW_ARRAY, NO_VALUES, result = true)
                    if (s != null) s.args.let { for (k in a until it.size) inst(Op.ARRAY_PUSH, arrayOf(pop(), it[k]), result = true) }
                }
                Op.TO_KEY_FOR_BASE -> {
                    // (obj key -- obj key'); of the array the GET_ELEM after it reads, a number stays itself
                    if (elemKey(at)) return false
                    val key = pop()
                    val obj = pop()
                    stack.add(obj)
                    inst(op, arrayOf(obj, key), result = true)
                }
                Op.SET_FUNCTION_NAME -> {
                    // (key fn -- key fn)
                    if (stack.size < 2) throw JitBailout("operand stack underflow at $pc")
                    inst(op, arrayOf(stack[stack.size - 2], stack[stack.size - 1]), result = false)
                }
                Op.JUMP -> {
                    end()
                    goto(cur, blockAt[a]!!)
                    return true
                }
                Op.ITER_STEP, Op.FOR_IN_NEXT -> {
                    if (op == Op.ITER_STEP && iterNext(at)) return true
                    // the next value (ITER_STEP: NotFound when done; FOR_IN_NEXT: null), pushed where it goes on
                    val before = if (op == Op.ITER_STEP && patternAt(pc)) state(pc) else null
                    val v = add(cur, Inst(op, arrayOf(regs[a]!!), a, bb, 0, pc, stmt).also { it.hasResult = true })
                    v.state = before
                    val done = blockAt[bb]!!
                    edgeOut[b] = done to Array(nregs + stack.size) { if (it < nregs) regs[it]!! else stack[it - nregs] }
                    stack.add(v)
                    end()
                    add(cur, Inst(Ir.BRANCH, arrayOf(v), op, 0, 0, pc, stmt)).targets = listOf(done, blockAt[pc + len]!!)
                    return true
                }
                Op.JUMP_TABLE -> {
                    // reg count t0..t(count-1) default: operands the fixed decoding above does not read
                    val reg = bc[pc + 1]
                    val count = bc[pc + 2]
                    end()
                    add(cur, Inst(Ir.SWITCH, arrayOf(regs[reg]!!), 0, 0, 0, pc, stmt)).targets = List(count + 1) { blockAt[bc[pc + 3 + it]]!! }
                    return true
                }
                Op.HOSTED_ELEM -> {
                    hostedElem(at)
                    return true
                }
                Op.ITER_STEP_U, Op.ITER_REST -> {
                    val before = if (patternAt(pc)) state(pc) else null
                    inst(op, arrayOf(regs[a]!!), result = true).state = before
                }
                Op.GET_ITERATOR -> {
                    val before = if (patternAt(pc)) state(pc) else null
                    val i = inst(op, arrayOf(pop()), result = true)
                    i.state = before
                    if (before != null && (jcode.profile?.values?.get(pc)?.toInt() ?: 0) == ValueProfile.ARRAY) i.c = 1
                }
                Op.ITER_CLOSE, Op.ITER_CLOSE_THROW -> {
                    val before = if (op == Op.ITER_CLOSE && patternAt(pc)) state(pc) else null
                    inst(op, arrayOf(regs[a]!!), result = false).state = before
                }
                // suspensions: the generator's start, a yield, an await (its promise made first, in the code)
                Op.GENERATOR_INIT -> suspend(op, null, received = false)
                Op.YIELD, Op.YIELD_RAW -> suspend(op, pop(), received = true)
                Op.AWAIT, Op.AWAIT_IGNORE, Op.AWAIT_CATCH -> {
                    val p = add(cur, Inst(JsIr.AWAIT_VALUE, arrayOf(pop()), op, 0, 0, pc, stmt).also { it.hasResult = true })
                    suspend(op, p, received = true)
                    // (AWAIT_IGNORE and AWAIT_CATCH resume with the rejection as a value)
                    if (op == Op.AWAIT) add(cur, Inst(JsIr.AWAIT_RESUMED, arrayOf(stack.last()), 0, 0, 0, pc, stmt))
                }
                Op.ITER_NEXT_CALL -> inst(op, arrayOf(regs[a]!!), result = true)
                // await using: whether a resource is left (pushed last), and what to await for it
                Op.DISPOSE_STEP -> {
                    val d = pop()
                    val more = add(cur, Inst(JsIr.DISPOSE_MORE, arrayOf(d), 0, 0, 0, pc, stmt).also { it.hasResult = true })
                    stack.add(add(cur, Inst(JsIr.DISPOSE_AWAIT_VALUE, arrayOf(d, more), 0, 0, 0, pc, stmt).also { it.hasResult = true }))
                    stack.add(more)
                }
                // async iteration: the next value, or NotFound to the target where it is done (and pushed only on the way on)
                Op.ITER_RESULT_STEP, Op.ASYNC_ITER_CLOSE -> {
                    val inputs = if (op == Op.ITER_RESULT_STEP) arrayOf(regs[a]!!, pop()) else arrayOf(regs[a]!!)
                    val v = add(cur, Inst(op, inputs, a, bb, c, pc, stmt).also { it.hasResult = true })
                    val done = blockAt[if (op == Op.ITER_RESULT_STEP) bb else c]!!
                    edgeOut[b] = done to Array(nregs + stack.size) { if (it < nregs) regs[it]!! else stack[it - nregs] }
                    stack.add(v)
                    end()
                    add(cur, Inst(Ir.BRANCH, arrayOf(v), Op.ITER_STEP, 0, 0, pc, stmt)).targets = listOf(done, blockAt[pc + len]!!)
                    return true
                }
                // yield*: a step, then its mode register and the value on the stack, to the target where it is done
                Op.YSTAR, Op.YSTAR_ASYNC_CALL, Op.YSTAR_ASYNC_RESULT -> {
                    val step = add(cur, Inst(op, arrayOf(regs[a]!!, regs[bb]!!, pop()), a, bb, c, pc, stmt).also { it.hasResult = true })
                    fun part(p: Int, vararg inputs: Value) = add(cur, Inst(p, arrayOf(*inputs), op, 0, 0, pc, stmt).also { it.hasResult = true })
                    val done = part(JsIr.YSTAR_DONE, step)
                    stack.add(part(JsIr.YSTAR_VALUE, step))
                    regs[bb] = part(JsIr.YSTAR_MODE, step, regs[bb]!!)
                    home(bb)
                    end()
                    add(cur, Inst(Ir.BRANCH, arrayOf(done), Op.JUMP_IF_TRUE, 0, 0, pc, stmt)).targets = listOf(blockAt[c]!!, blockAt[pc + len]!!)
                    return true
                }
                // how the activation resumed, with the value it resumed with on the stack: throw it, return, or go on
                Op.RESUME_DISPATCH -> {
                    val test = add(cur, Inst(op, arrayOf(stack.lastOrNull() ?: throw JitBailout("operand stack underflow at $pc")), a, 0, 0, pc, stmt))
                    test.hasResult = true
                    end()
                    if (a == pc + len) {
                        goto(cur, blockAt[a]!!)
                        return true
                    }
                    add(cur, Inst(Ir.BRANCH, arrayOf(test), Op.JUMP_IF_TRUE, 0, 0, pc, stmt)).targets = listOf(blockAt[a]!!, blockAt[pc + len]!!)
                    return true
                }
                Op.JUMP_IF_TRUE, Op.JUMP_IF_FALSE, Op.JUMP_IF_NULLISH, Op.JUMP_IF_NOT_NULLISH, Op.JUMP_IF_UNDEFINED,
                Op.JUMP_IF_NOT_UNDEFINED -> {
                    val never = coldAt(pc)
                    if (never >= 0) {
                        stack.lastOrNull()?.let { if (it in sometimes) asked.add(it) }
                        oneWay(at, never != a)
                        return true
                    }
                    val cond = pop()
                    if (cond in sometimes) asked.add(cond)
                    end()
                    if (a == pc + len) {
                        goto(cur, blockAt[a]!!)
                        return true
                    }
                    val i = add(cur, Inst(Ir.BRANCH, arrayOf(cond), op, 0, 0, pc, stmt))
                    i.targets = listOf(blockAt[a]!!, blockAt[pc + len]!!)
                    return true
                }
                Op.RETURN -> {
                    var v = pop()
                    val s = site
                    if (s != null && s.construct && !s.derived && v !== s.thisValue) {
                        // a construction gives `this` unless the body returns an object
                        v = if (v is Const && v.value !is JSObject) s.thisValue
                        else add(cur, Inst(JsIr.CONSTRUCT_RESULT, arrayOf(v, s.thisValue), 0, 0, 0, pc, stmt).also { it.hasResult = true })
                    }
                    end()
                    val j = join
                    if (j == null) add(cur, Inst(Ir.RETURN, arrayOf(v), 0, 0, 0, pc, stmt))
                    else {
                        // an inlined body returns to the block after its call
                        goto(cur, j)
                        j.preds.add(cur)
                        returned.add(v)
                    }
                    return true
                }
                Op.THROW -> {
                    add(cur, Inst(Ir.THROW, arrayOf(pop()), 0, 0, 0, pc, stmt))
                    end()
                    return true
                }
                Op.THROW_ERROR -> {
                    add(cur, Inst(Ir.THROW_ERROR, NO_VALUES, a, bb, 0, pc, stmt))
                    end()
                    return true
                }
                Op.GET_PROP -> {
                    val ic = if (code.t2FailedAt(pc)) null else monomorphic(code, pc, code.constants[a], PropCache.DATA, stack.last())
                    if (ic == null && (getter(at) || builtinGetter(at) || absent(at))) return false
                    if (ic == null && typedLength(at, code.constants[a])) return false
                    if (ic == null && stringMethod(at, code.constants[a])) return false
                    if (ic == null && ints && speculate && !code.t2FailedAt(pc) && (code.constants[a] as? PropSite)?.key == "length" &&
                        (jcode.profile?.values?.get(pc)?.toInt() ?: 0) and 0xFF == ValueProfile.INT) {
                        // an array's or a string's length, read in place
                        val l = before(Inst(JsIr.LENGTH, arrayOf(stack.last()), 0, 0, 0, pc, stmt))
                        pop()
                        add(cur, l).hasResult = true
                        stack.add(l)
                    } else if (ic == null) {
                        val member = hostMemberAt(pc, a)
                        val hosts = dev.mooner.neonjs.interop.HostInvokers
                        if (member != null && hosts.singleMethod(member)) {
                            // a host object's method, as the site's cache names it for the class it saw: bound without
                            // the lookup; another receiver leaves before the instruction
                            val m = before(Inst(JsIr.HOST_METHOD, arrayOf(stack.last()), g.dataIndex(member), 0, 0, pc, stmt))
                            pop()
                            add(cur, m).hasResult = true
                            stack.add(m)
                        } else if (member != null && hosts.readMember(member)) {
                            // its field or bean property: read by the member's invoker
                            val obj = pop()
                            stack.add(add(cur, Inst(JsIr.HOST_GET, arrayOf(obj), a, g.dataIndex(member), 0, pc, stmt).also { it.hasResult = true }))
                        } else if (!slotCases(at)) inst(op, arrayOf(pop()), result = true)
                    }
                    else {
                        // the receiver's shape (and its prototypes', for an inherited property) as the cache saw it,
                        // then the slot; anything else leaves before the instruction
                        val load = loadSlot(at, stack.last(), ic)
                        pop()
                        add(cur, load).hasResult = true
                        stack.add(load)
                    }
                }
                Op.NEW_OBJECT_LITERAL -> if (!literal(at)) generic(at)
                Op.SPREAD_OBJECT -> if (!spreadLiteral(at)) generic(at)
                Op.DEFINE_FIELD, Op.COPY_DATA_PROPS -> if (!literalField(at)) generic(at)
                Op.SET_PROTO, Op.DEFINE_FIELD_ELEM -> {
                    if (stack.size > 1) unknownFields(stack[stack.size - arity(bc, op, pc)])
                    generic(at)
                }
                Op.GET_PRIVATE -> privateGet(at)
                Op.PUT_PRIVATE -> privatePut(at)
                Op.LOAD_GLOBAL -> {
                    val ic = if (speculate) globalAt(at) else null
                    if (ic == null) inst(op, NO_VALUES, result = true)
                    else {
                        // the binding, or the global object's slot, the cache saw; anything else leaves before the
                        // instruction
                        val from = globalHolder(at, ic)
                        if (globalValue(ic, from)) return false
                        val load = before(
                            if (ic.shape == null) Inst(JsIr.LOAD_GLOBAL_LEX, arrayOf(from), g.dataIndex(ic.token), ic.index, if (ic.constant) 1 else 0, pc, stmt)
                            else Inst(JsIr.LOAD_SLOT, arrayOf(from), g.dataIndex(ic.shape), ic.slot, -1, pc, stmt),
                        )
                        add(cur, load).hasResult = true
                        stack.add(load)
                    }
                }
                Op.PUT_PROP -> putProp(at)
                Op.STORE_GLOBAL -> storeGlobal(at)
                Op.INIT_THIS_REG -> {
                    // a derived constructor's `this`, from super(): its register and the frame's (JitRt.initThisReg);
                    // compiled inlined, the register only (the frame is the caller's), after the check that it was not
                    // initialized, which a register still holding the constant it started with needs not
                    if (site == null) regs[a] = inst(op, arrayOf(pop(), regs[a]!!), result = false).also { it.hasResult = true }
                    else {
                        val v = pop()
                        val old = regs[a]!!
                        if (!(old is Const && old.value === dev.mooner.neonjs.runtime.Uninitialized)) add(cur, Inst(JsIr.CHECK_UNINIT, arrayOf(old), 0, 0, 0, pc, stmt))
                        regs[a] = v
                    }
                    home(a)
                }
                Op.LOAD_FUNCTION, Op.LOAD_NEW_TARGET, Op.DERIVED_RETURN, Op.SUPER_CALL, Op.SUPER_CALL_SPREAD, Op.INIT_INSTANCE -> if (!classOp(at)) generic(at)
                Op.GET_SUPER_PROP -> superProp(at)
                Op.INSTANCEOF -> if (!instanceOf(at)) generic(at)
                // a method's home object: compiled inlined, the callee closure's
                Op.LOAD_HOME -> site.let { s -> if (s == null) generic(at) else stack.add(add(cur, Inst(JsIr.CLOSURE_HOME, arrayOf(s.fn), 0, 0, 0, pc, stmt).also { it.hasResult = true })) }
                Op.NEW, Op.NEW_SPREAD -> constructed(at)
                Op.CALL, Op.TAIL_CALL, Op.CALL_SPREAD, Op.APPLY_ARGS -> called(at)
                Op.ARRAY_SPREAD -> if (!spread(at)) generic(at)
                Op.ARGS_LENGTH, Op.ARGS_ELEM, Op.SPREAD_ARGS -> if (!argument(at)) generic(at)
                Op.SEQ, Op.SNE, Op.EQ, Op.NE -> equality(at)
                Op.GET_ELEM, Op.PUT_ELEM -> {
                    val form = elemForm(pc, pc)
                    if (form == 0) {
                        if (!keyed(at) && !forInValue(at)) generic(at)
                    } else if (op == Op.PUT_ELEM && form and ElemForm.OPEN != 0) {
                        nextElement(at)
                    } else if (form and (ElemForm.OPEN or ElemForm.HOLES) != 0) {
                        openElement(at, form)
                        return false
                    } else {
                        element(at, form)
                        // (a typed array's element is a number as it is)
                        if (!ElemForm.isArray(form)) return false
                    }
                }
                else -> generic(at)
            }
            // a load whose values were only numbers: a number from here on, or an exit after the load
            // (a builtin's elements: checked for its callback, [numberArgs]; but reduce's first, which starts its result)
            if (speculate && (op == Op.GET_PROP || op == Op.GET_PRIVATE || op == Op.GET_ELEM && (site?.hosted != true || (code.dialectData as HostedSite).reduces) || op == Op.LOAD_ENV || op == Op.LOAD_ENV_TDZ ||
                    op == Op.LOAD_GLOBAL || op == Op.CALL || op == Op.APPLY_ARGS || op == Op.ARGS_ELEM || op == Op.ITER_STEP_U) && !code.t2FailedAt(pc)) {
                val top = stack.lastOrNull()
                val bits = if (site?.hosted == true && op == Op.GET_ELEM) (code.dialectData as HostedSite).elements
                    else jcode.profile?.values?.get(pc)?.toInt()?.and(0xFF) ?: 0
                // (`a.at(k)`'s element is noted at the CALL's operand: [elementAt])
                val element = op == Op.CALL && top is Inst && top.op == JsIr.ELEM_LOAD && top.pc == pc + 1
                if (top is Inst && top.pc == pc && top.block?.site == site && bits and ValueProfile.NULLISH != 0)
                    numberCheck(bits and ValueProfile.NULLISH.inv())?.let { sometimes[top] = it }
                if (top is Inst && (top.pc == pc || element) && top.block?.site == site) numberCheck(bits)?.let {
                    // (where an element was another value than expected before, only what it is now)
                    val check = if ((op == Op.GET_ELEM || element) && code.t2FailedAt(ElemForm.noted(code, top.pc))) JsIr.CHECK_NUMBER else it
                    val i = Inst(check, arrayOf(top), 0, 0, 0, pc, stmt)
                    i.state = state(pc + len)
                    i.hasResult = true
                    add(cur, i)
                    stack[stack.size - 1] = i
                }
            }
            false
        }

        /**
         * The conditional jump [at] is at, which was always [taken] or never was: a check of that, and the code on that way.
         * An exit has a value on the stack for which the interpreter goes the other way, not the one tested.
         */
        private fun oneWay(at: At, taken: Boolean) = with(at) {
            val cond = stack.last()
            if (KnownValues.goes(op, cond) != taken) {
                val s = state(pc)
                val holds = Const(true)
                s.values[s.values.size - 1] = when (op) {
                    Op.JUMP_IF_TRUE, Op.JUMP_IF_FALSE -> if (taken == (op == Op.JUMP_IF_TRUE)) Const(false) else holds
                    Op.JUMP_IF_NULLISH -> if (taken) holds else Const(Null)
                    Op.JUMP_IF_NOT_NULLISH -> if (taken) Const(Null) else holds
                    Op.JUMP_IF_UNDEFINED -> if (taken) holds else Const(Undefined)
                    else -> if (taken) Const(Undefined) else holds
                }
                add(cur, Inst(JsIr.CHECK_WAY, arrayOf(cond), op, if (taken) ValueProfile.WAY_TAKEN else ValueProfile.WAY_NOT, 0, pc, stmt)).state = s
            }
            pop()
            end()
            goto(cur, blockAt[if (taken) a else pc + len]!!)
        }

        /**
         * A way no activation went in [COLD_TIMES] or more: most often what happens to go wrong, an error made and thrown,
         * which would be in the loop, and need its handler, all the same. In code whose loops it is compiled for
         * (CodeUnit.enteredAtLoops) what comes after a loop has not run yet: a way out of the loop is built, unless it is to
         * throw.
         */
        override fun neverTaken(pc: Int): Int {
            val op = bc[pc]
            if (op < Op.JUMP_IF_TRUE || op > Op.JUMP_IF_NOT_UNDEFINED || !speculate || !exits || COLD_TIMES == 0) return -1
            val way = jcode.profile?.onlyWay(pc, COLD_TIMES) ?: 0
            val next = pc + Op.length(bc, pc)
            if (way == 0 || bc[pc + 1] == next || code.t2FailedAt(pc) || g.code.t2Cold >= T2Code.MOST_COLD) return -1
            val never = if (way == ValueProfile.WAY_TAKEN) next else bc[pc + 1]
            return if (jcode.enteredAtLoops && leavesLoop(pc, never) && !throws(never)) -1 else never
        }

        /** (A loop that suspends is none: where it resumes would have no code.) */
        override fun unseen(pc: Int, end: Int): Boolean {
            val p = jcode.profile ?: return false
            if (!exits || g.code.t2Loops >= T2Code.MOST_LOOPS) return false
            val elems = p.elems
            var notes = false
            var at = pc
            while (at <= end) {
                if (p.values[at].toInt() != 0 || elems != null && elems[at].toInt() != 0) return false
                when (bc[at]) {
                    in Op.JUMP_IF_TRUE..Op.JUMP_IF_NOT_UNDEFINED, Op.GET_ELEM, Op.PUT_ELEM, Op.CALL, Op.GET_PROP -> notes = true
                    Op.YIELD, Op.YIELD_RAW, Op.AWAIT, Op.AWAIT_IGNORE, Op.AWAIT_CATCH, Op.DISPOSE_AWAITED -> return false
                }
                at += Op.length(bc, at)
            }
            return notes
        }

        /** Whether [to] is outside the innermost loop around [pc] (or there is none). */
        private fun leavesLoop(pc: Int, to: Int): Boolean = back.filter { pc in it }.minByOrNull { it.last - it.first }?.let { to !in it } ?: true

        /** Whether every way from [from] throws in the end. */
        private fun throws(from: Int): Boolean {
            val seen = HashSet<Int>()
            val work = ArrayDeque(listOf(from))
            while (work.isNotEmpty()) {
                var pc = work.removeLast()
                while (seen.add(pc)) {
                    if (seen.size > MOST_THROWING) return false
                    if (bc[pc] == Op.THROW) break
                    val t = targets(pc)
                    if (t == null) pc += Op.length(bc, pc) else {
                        if (t.isEmpty()) return false
                        work.addAll(t.toList())
                        break
                    }
                }
            }
            return true
        }

        /** The CALL, TAIL_CALL or CALL_SPREAD whose feedback is that of the call made through it (CallFeedback.inner), or -1. */
        private var through = -1

        /** The array whose elements are the last arguments of the call being built, as many as there are (ARRAY_OF of any number), or null. */
        private var list: Value? = null

        /** Those made for a CALL_SPREAD ([spread]): the arguments before them, and the state before the ARRAY_SPREAD. */
        private val lists = HashMap<Value, Pair<List<Value>, FrameState>>()

        /** What the interpreter saw the call at [pc] call. */
        private fun feedback(pc: Int): CallFeedback? = jcode.callFeedback?.getOrNull(pc)?.let { if (pc == through) it.inner else it }

        /** NEW and NEW_SPREAD: a construction in place where the feedback has the constructor ([called]). */
        private fun constructed(at: At) {
            with(at) {
                val argc = if (op == Op.NEW) a else spreadCall(at, 2)
                if (argc < 0) return generic(at)
                val target = inlineTarget(pc, construct = true)
                // (a class's without a constructor of its own is its parent's)
                if (target == null && newOfDefaultDerived(at, argc)) return
                if (target == null && op == Op.NEW) {
                    val id = intrinsicAt(pc, argc, construct = true)
                    if (id != 0 && direct(at, id, argc, construct = true)) return
                }
                if (target != null && stack.size > argc) cur = inline(cur, target, pc, argc, stmt, regs, stack, construct = true, given = given)
                else asCall(at, Op.NEW, argc, argc + 1)
            }
        }

        /** The [n] operands on the stack as instruction [op] of [argc] arguments. */
        private fun asCall(at: At, op: Int, argc: Int, n: Int) {
            with(at) {
                if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                val inputs = Array(n) { stack[stack.size - n + it] }
                repeat(n) { stack.removeAt(stack.size - 1) }
                stack.add(add(cur, Inst(op, inputs, argc, 0, 0, pc, stmt)).also { it.hasResult = true })
            }
        }

        /**
         * A call: in place where the feedback has what it calls, a function's body or a builtin.
         *
         * A tail call in a body built in place is a call like any other: the frame it would replace is not there, the one
         * that is is the caller's. One of the function compiled is built in place too, but for a function that makes tail
         * calls itself: these would be calls in this frame, and two functions that call each other so without end need
         * their frames replaced.
         */
        private fun called(at: At) {
            with(at) {
                var argc: Int
                if (op == Op.CALL_SPREAD) {
                    argc = spreadCall(at, 3)
                    if (argc < 0) return generic(at)
                } else if (op == Op.APPLY_ARGS) {
                    argc = applyArguments(at)
                    if (argc < 0) return generic(at)
                } else {
                    if (site?.hosted == true) numberArgs(at, a)
                    argc = callThis(at, a)
                }
                // (through `call` or `apply` it is the builtin the interpreter calls from this frame, which stays)
                val last = op == Op.TAIL_CALL && pc != through
                val tail = last && site == null
                val several = inlineTargets(pc, tail)
                var target = several?.first() ?: inlineTarget(pc)
                val list = list
                if (list != null) {
                    this@JsBody.list = null
                    argc = listed(at, argc, list, several ?: listOfNotNull(target))
                    if (argc < 0) return
                }
                if (tail && target != null && DirectCalls.tailCalls(target)) target = null
                val replaces = last && (bc[pc + len] == Op.RETURN || bc[pc + len] == Op.JUMP)
                if (target == null && (builtin(at, argc) || hostedCall(at, argc) || hostedCallback(at, argc))) {
                    // computed in place
                } else if (target == null || stack.size < argc + 2) {
                    val n = argc + 2
                    if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                    val inputs = Array(n) { stack[stack.size - n + it] }
                    repeat(n) { stack.removeAt(stack.size - 1) }
                    if (pc == through) callable(cur, inputs[0], pc, stmt)
                    // a host method read above (HOST_METHOD): called through its invoker
                    val host = argc <= HOST_CALL_ARGS && (inputs[0] as? Inst)?.op == JsIr.HOST_METHOD
                    val flags = if (tail) 0 else (if (replaces) JsIr.CALL_TAIL else 0) or (if (pc == through) JsIr.CALL_THROUGH else 0)
                    stack.add(add(cur, Inst(if (tail) Op.TAIL_CALL else if (host) JsIr.HOST_CALL else Op.CALL, inputs, argc, if (host) 0 else flags, 0, pc, stmt)).also { it.hasResult = true })
                } else {
                    cur = inline(cur, target, pc, argc, stmt, regs, stack, given = given, shownAt = if (replaces) pc + len else pc,
                        rest = several?.drop(1) ?: emptyList(), listed = list != null)
                }
                through = -1
            }
        }

        /**
         * A call whose last arguments are [l]'s elements, after [argc] on the stack: where all it may call ([targets]) say how
         * many they read, that many, undefined for those not there (the number of arguments then); else it is made here
         * (CALL_LIST), and the result is -1.
         */
        private fun listed(at: At, argc: Int, l: Value, targets: List<CodeBlock>): Int {
            with(at) {
                val most = targets.maxOfOrNull { if (readsList(it)) Int.MAX_VALUE else maxOf(it.formalCount, it.paramRegs?.size ?: 0) }
                if (most == null || most > MAX_SPREAD || code.t2FailedAt(pc)) {
                    val n = argc + 2
                    if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                    val inputs = Array(n + 1) { if (it < n) stack[stack.size - n + it] else l }
                    repeat(n) { stack.removeAt(stack.size - 1) }
                    if (pc == through) callable(cur, inputs[0], pc, stmt)
                    stack.add(add(cur, Inst(JsIr.CALL_LIST, inputs, argc, if (pc == through) JsIr.CALL_THROUGH else 0, 0, pc, stmt)).also { it.hasResult = true })
                    through = -1
                    return -1
                }
                for (k in 0 until most - argc) stack.add(add(cur, Inst(JsIr.ARRAY_ITEM, arrayOf(l), k, 2, 0, pc, stmt)).also { it.hasResult = true; it.state = given })
                return maxOf(argc, most)
            }
        }

        /** Whether [cb] may read arguments that are no parameters. */
        private fun readsList(cb: CodeBlock): Boolean {
            val c = cb.code
            var pc = 0
            while (pc < c.size) {
                when (c[pc]) {
                    Op.CREATE_ARGUMENTS, Op.CREATE_REST, Op.ARGS_LENGTH, Op.ARGS_ELEM, Op.APPLY_ARGS, Op.SPREAD_ARGS, Op.CALL_EVAL, Op.CALL_EVAL_SPREAD, Op.DECLARE_EVAL -> return true
                }
                pc += Op.length(c, pc)
            }
            return false
        }

        /** Function.prototype.call or apply ([through]) called on [fn] in the place of what the call's operands were: a function, or the builtin's error. */
        private fun callable(b: Block, fn: Value, pc: Int, stmt: Int) {
            if (jcode.callFeedback!![pc]!!.intrinsic == MathIntrinsic.BOUND) return // (what is bound can be called)
            add(b, Inst(JsIr.CHECK_FUNCTION, arrayOf(fn), jcode.callFeedback!![pc]!!.intrinsic, 0, 0, pc, stmt))
        }

        /**
         * The CALL of [argc] arguments where the feedback saw Function.prototype.call or apply, or a bound function: the
         * operands of the call it makes in place of its own ([At.given] being the state with those), behind a check that
         * it is that builtin, or one bound to as many arguments. The number of arguments of that call, or [argc]. (What fails here is noted inside the CALL: [numberArgs].)
         */
        private fun callThis(at: At, argc: Int): Int {
            with(at) {
                if (!speculate || !exits || code.t2FailedAt(pc + 1) || stack.size < argc + 2) return argc
                val fb = jcode.callFeedback?.getOrNull(pc) ?: return argc
                if (!MathIntrinsic.callsThis(fb.intrinsic) || fb.inner == null || fb.count >= Inlining.MIN_COUNT) return argc
                val ops = Array(argc + 2) { stack[stack.size - argc - 2 + it] }
                val list = if (fb.intrinsic == MathIntrinsic.FN_APPLY && argc > 1) ops[3] else null
                val none = list is Const && (list.value === dev.mooner.neonjs.runtime.Undefined || list.value === Null)
                // (a list of another number of elements each time, or of many: read where the call is, [listed])
                val any = LISTS && list != null && !none && (fb.length == -2 || fb.length > MAX_SPREAD)
                if (list != null && !none && !any && fb.length !in 0..MAX_SPREAD) return argc
                if (fb.intrinsic == MathIntrinsic.BOUND && fb.length !in 0..MAX_SPREAD) return argc
                val before = state(pc)
                val made = ArrayList<Value>()
                if (fb.intrinsic == MathIntrinsic.BOUND) {
                    val fn = add(cur, Inst(JsIr.CHECK_BOUND, arrayOf(ops[0]), fb.length, 0, 0, pc + 1, stmt)).also { it.hasResult = true; it.state = before }
                    for (k in -2 until fb.length) made.add(add(cur, Inst(JsIr.BOUND_PART, arrayOf(fn), k, 0, 0, pc, stmt)).also { it.hasResult = true })
                    for (k in 0 until argc) made.add(ops[2 + k])
                    give(at, argc + 2, made, before)
                    through = pc
                    return made.size - 2
                }
                add(cur, Inst(JsIr.CHECK_INTRINSIC, arrayOf(ops[0]), fb.intrinsic, 0, 0, pc + 1, stmt)).state = before
                made.add(ops[1])
                made.add(if (argc > 0) ops[2] else dead())
                if (fb.intrinsic == MathIntrinsic.FN_CALL) for (k in 1 until argc) made.add(ops[2 + k])
                else if (any) this@JsBody.list = arrayOfAny(at, list!!, 0, pc + 1, before)
                else if (list != null && !none) items(at, list, fb.length, 0, pc + 1, before, made)
                give(at, argc + 2, made, before)
                through = pc
                return made.size - 2
            }
        }

        /** The call's arguments, in the function compiled or one of whose instructions reading them left before: not to be read here. */
        private val argumentsLeft: Boolean by lazy { argumentsFailed(jcode) }

        /** The frame's arguments (ARGS_ARRAY), or those of the call this body is of. */
        private fun argsArray(at: At): Inst {
            val s = site
            val i = Inst(JsIr.ARGS_ARRAY, s?.args ?: NO_VALUES, if (s == null) 0 else 1, 0, 0, at.pc, at.stmt)
            if (s == null) i.state = at.state(at.pc)
            return add(at.cur, i).also { it.hasResult = true }
        }

        /** The [n] arguments of the call, as many as it always had; in a body built in place, those there are. */
        private fun argumentValues(at: At, n: Int): List<Value> {
            site?.let { return it.args.asList() }
            val array = argsArray(at)
            add(at.cur, Inst(JsIr.CHECK_ARGS, arrayOf(array), n, 0, 0, at.pc, at.stmt)).state = array.state
            return List(n) { k -> add(at.cur, Inst(Op.LOAD_ARG, NO_VALUES, k, 0, 0, at.pc, at.stmt)).also { it.hasResult = true } }
        }

        /** ARGS_LENGTH, ARGS_ELEM and SPREAD_ARGS, of the arguments themselves; false: as the interpreter does it. */
        private fun argument(at: At): Boolean {
            with(at) {
                if (!speculate || !exits || argumentsLeft) return if (site == null) false else throw JitBailout("arguments of an inlined body")
                val s = site
                when (op) {
                    Op.ARGS_LENGTH -> stack.add(if (s != null) Const(s.args.size.toDouble())
                        else add(cur, Inst(JsIr.ARGS_COUNT, arrayOf(argsArray(at)), 0, 0, 0, pc, stmt)).also { it.hasResult = true })
                    Op.ARGS_ELEM -> {
                        val before = state(pc)
                        val key = stack.last()
                        val k = if (s == null) null else (key as? Const)?.value as? Double
                        if (k != null && k >= 0 && k < s!!.args.size && k == Math.rint(k)) {
                            pop()
                            stack.add(s.args[k.toInt()])
                            return true
                        }
                        val array = argsArray(at)
                        pop()
                        stack.add(add(cur, Inst(JsIr.ARGS_ITEM, arrayOf(array, key), 0, 0, 0, pc, stmt)).also { it.hasResult = true; it.state = before })
                    }
                    else -> {
                        val n = if (s != null) 0 else jcode.callFeedback?.getOrNull(pc)?.length ?: -1
                        if (n !in 0..MAX_SPREAD) return false
                        add(cur, before(Inst(JsIr.PLAIN_ITERATION, NO_VALUES, 0, 0, 0, pc, stmt)))
                        for (v in argumentValues(at, n)) stack.add(add(cur, Inst(Op.ARRAY_PUSH, arrayOf(pop(), v), 0, 0, 0, pc, stmt)).also { it.hasResult = true })
                    }
                }
                return true
            }
        }

        /** APPLY_ARGS (apply f this -- r): the operands of the call of f in place of its own, as [callThis]. */
        private fun applyArguments(at: At): Int {
            with(at) {
                val fb = jcode.callFeedback?.getOrNull(pc)
                val n = if (site != null) 0 else fb?.length ?: -1
                if (!speculate || !exits || argumentsLeft || fb == null || fb.intrinsic != MathIntrinsic.FN_APPLY || fb.inner == null || n !in 0..MAX_SPREAD) {
                    return if (site == null) -1 else throw JitBailout("arguments of an inlined body")
                }
                if (stack.size < 3) throw JitBailout("operand stack underflow at $pc")
                val before = state(pc)
                val (fn, target, thisArg) = stack.subList(stack.size - 3, stack.size).toList()
                add(cur, Inst(JsIr.CHECK_INTRINSIC, arrayOf(fn), MathIntrinsic.FN_APPLY, 0, 0, pc + 1, stmt)).state = before
                val made = arrayListOf(target, thisArg)
                made.addAll(argumentValues(at, n))
                give(at, 3, made, before)
                through = pc
                return made.size - 2
            }
        }

        /** The [n] operands on top of the stack replaced by [values]; [before] is the state with those they were. */
        private fun give(at: At, n: Int, values: List<Value>, before: FrameState) {
            repeat(n) { at.stack.removeAt(at.stack.size - 1) }
            at.stack.addAll(values)
            at.given = before
        }

        /** Array [v], of any number of elements ([spread]: iterated). */
        private fun arrayOfAny(at: At, v: Value, spread: Int, notedAt: Int, before: FrameState): Inst =
            add(at.cur, Inst(JsIr.ARRAY_OF, arrayOf(v), -1, spread, 0, notedAt, at.stmt)).also { it.hasResult = true; it.state = before }

        /** The [n] elements of array [v] added to [out]: ARRAY_OF ([spread]: iterated), then an ARRAY_ITEM each. */
        private fun items(at: At, v: Value, n: Int, spread: Int, notedAt: Int, before: FrameState, out: MutableList<Value>) {
            fun made(i: Inst) = add(at.cur, i).also { it.hasResult = true; it.state = before }
            val array = made(Inst(JsIr.ARRAY_OF, arrayOf(v), n, spread, 0, notedAt, at.stmt))
            for (k in 0 until n) out.add(made(Inst(JsIr.ARRAY_ITEM, arrayOf(array), k, 0, 0, notedAt, at.stmt)))
        }

        /** ARRAY_SPREAD (arr v -- arr) of an array of as many elements as every one the interpreter saw there: each pushed. */
        private fun spread(at: At): Boolean {
            with(at) {
                if (!speculate || !exits || code.t2FailedAt(pc) || stack.size < 2) return false
                val n = jcode.callFeedback?.getOrNull(pc)?.length ?: return false
                val values = ArrayList<Value>()
                if (LISTS && (n == -2 || n > MAX_SPREAD) && bc[pc + 1] == Op.CALL_SPREAD) {
                    val first = elementsOf(stack[stack.size - 2]) ?: return false
                    if (first.size > MAX_LIST_FIRST) return false
                    val before = state(pc)
                    val l = arrayOfAny(at, stack.last(), 1, pc, before)
                    lists[l] = Pair(first, before)
                    repeat(2) { pop() }
                    stack.add(l)
                    return true
                }
                if (n !in 0..MAX_SPREAD) return false
                items(at, stack.last(), n, 1, pc, state(pc), values)
                pop()
                for (v in values) stack.add(add(cur, Inst(Op.ARRAY_PUSH, arrayOf(pop(), v), 0, 0, 0, pc, stmt)).also { it.hasResult = true })
                return true
            }
        }

        /**
         * CALL_SPREAD (fn this arr -- r), or a construction, of [n] operands, of an array just made of values known here:
         * they are the operands. Their number, or -1.
         */
        private fun spreadCall(at: At, n: Int): Int {
            with(at) {
                if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                lists[stack.last()]?.let { (first, before) ->
                    list = stack.last()
                    give(at, 1, first, before)
                    return first.size
                }
                val values = elementsOf(stack.last()) ?: return -1
                give(at, 1, values, state(pc))
                return values.size
            }
        }

        /** The elements of an array just made, of values known here; else null. */
        private fun elementsOf(array: Value): List<Value>? {
            val values = ArrayList<Value>()
            var v = array
            while (true) {
                if (v !is Inst || v.block?.site !== site) return null
                if (v.op == Op.NEW_ARRAY) break
                if (v.op != Op.ARRAY_PUSH || values.size == 2 * MAX_SPREAD) return null
                values.add(v.inputs[1])
                v = v.inputs[0]
            }
            values.reverse()
            return values
        }

        /**
         * The CALL of [argc] arguments where the feedback saw one builtin called (MathIntrinsic): computed in place behind
         * a guard that leaves before the call for anything else. False where it is to be made as a call.
         */
        private fun builtin(at: At, argc: Int): Boolean {
            with(at) {
                val id = intrinsicAt(pc, argc)
                if (id == 0) return false
                if (id >= Direct.FIRST) return direct(at, id, argc)
                val keyed = when (id) {
                    MathIntrinsic.MAP_GET -> Direct.MAP_GET
                    MathIntrinsic.MAP_HAS -> Direct.MAP_HAS
                    MathIntrinsic.MAP_SET -> Direct.MAP_SET
                    MathIntrinsic.SET_HAS -> Direct.SET_HAS
                    MathIntrinsic.SET_ADD -> Direct.SET_ADD
                    else -> 0
                }
                if (id == MathIntrinsic.ARRAY_PUSH && direct(at, Direct.ARRAY_PUSH, argc, id)) return true
                if (keyed != 0 && direct(at, keyed, argc, id)) return true
                val n = argc + 2
                if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                val fn = stack[stack.size - n]
                val code = id == MathIntrinsic.CHAR_CODE_AT
                // (a method read of a string: its `this` is one; charAt in place only of such)
                val ofString = (code || id == MathIntrinsic.CHAR_AT) && (fn as? Inst)?.op == JsIr.STRING_SLOT
                if (id == MathIntrinsic.CHAR_AT && !ofString) return false
                val thisV = stack[stack.size - n + 1]
                val args = Array(argc) { stack[stack.size - argc + it] }
                // (in place where the method was read of a number, with a radix known here)
                val radix = if (argc == 0) 10 else ((args[0] as? Const)?.value as? Double)?.let { if (it in 2.0..36.0) it.toInt() else 0 } ?: 0
                if (id == MathIntrinsic.NUMBER_TO_STRING && (radix == 0 || (fn as? Inst)?.op != JsIr.STRING_SLOT || fn.c != 1)) return false
                val before = state(pc)
                add(cur, Inst(JsIr.CHECK_INTRINSIC, arrayOf(fn), id, 0, 0, pc, stmt)).state = before
                // (a list's elements, taken to be numbers: what is made of them runs no code then)
                if (id == MathIntrinsic.MIN || id == MathIntrinsic.MAX) for (k in args.indices) args[k].let {
                    if (it is Inst && it.op == JsIr.ARRAY_ITEM) args[k] = add(cur, Inst(JsIr.CHECK_NUMBER, arrayOf(it), 0, 0, 0, pc, stmt)).also { c -> c.hasResult = true; c.state = before }
                }
                val r = when {
                    ofString -> {
                        val string = add(cur, Inst(JsIr.CHECK_STRING, arrayOf(thisV), 0, 0, 0, pc, stmt))
                        string.hasResult = true
                        string.state = before
                        Inst(if (code) JsIr.CHAR_CODE else JsIr.CHAR_AT, arrayOf(string, args[0]), 0, 0, 0, pc, stmt).also {
                            // (of a site that gave code units only: an int, leaving for the NaN past the ends)
                            if (code && ints && (jcode.profile?.values?.get(pc)?.toInt() ?: 0) and 0xFF == ValueProfile.INT) it.state = before
                        }
                    }
                    code -> Inst(JsIr.CHAR_CODE, arrayOf(thisV, args[0]), 0, 0, 0, pc, stmt)
                    id == MathIntrinsic.NUMBER_TO_STRING -> {
                        val number = add(cur, Inst(JsIr.CHECK_NUMBER, arrayOf(thisV), 0, 0, 0, pc, stmt))
                        number.hasResult = true
                        number.state = before
                        Inst(JsIr.NUMBER_STRING, arrayOf(number), radix, 0, 0, pc, stmt)
                    }
                    MathIntrinsic.isInPlace(id) -> Inst(JsIr.BUILTIN, arrayOf(fn, thisV, *args), id, 0, 0, pc, stmt)
                    MathIntrinsic.isPredicate(id) -> Inst(JsIr.PREDICATE, args, id, 0, 0, pc, stmt)
                    argc > 2 -> {
                        var m = args[0]
                        for (k in 1 until argc - 1) m = add(cur, Inst(JsIr.MATH, arrayOf(m, args[k]), id, 0, 0, pc, stmt)).also { it.hasResult = true }
                        Inst(JsIr.MATH, arrayOf(m, args[argc - 1]), id, 0, 0, pc, stmt)
                    }
                    else -> Inst(JsIr.MATH, args, id, 0, 0, pc, stmt)
                }
                repeat(n) { stack.removeAt(stack.size - 1) }
                stack.add(add(cur, r.also { it.hasResult = true }))
                return true
            }
        }

        /** The CALL (or, [construct], the NEW) of [argc] arguments of builtin [id] of [Direct]: its static method, behind checks of what it takes. */
        private fun direct(at: At, id: Int, argc: Int, builtin: Int = id, construct: Boolean = false): Boolean {
            if (id == Direct.ARRAY_AT && argc == 1 && elementAt(at)) return true
            with(at) {
                val n = if (construct) argc + 1 else argc + 2
                if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                val fn = stack[stack.size - n]
                val ops = Array(argc + 1) { stack[stack.size - argc - 1 + it] }
                val kinds = CharArray(argc + 1) {
                    val v = ops[it]
                    if (JsIr.isString(v)) 'S' else if (JsIr.likelyBigInt(v)) 'B' else if (JsIr.likelyNumber(v)) 'N' else if (v is Const || it == 1 && Direct.keyed(id)) '?' else 0.toChar()
                }
                val e = Direct.entry(id, argc, kinds) ?: return false
                val before = state(pc)
                add(cur, Inst(JsIr.CHECK_INTRINSIC, arrayOf(fn), builtin, 0, 0, pc, stmt)).state = before
                val inputs = ArrayList<Value>(argc + 1)
                for (k in ops.indices) {
                    val c = e.params[k]
                    if (c == '-') continue
                    if (c == 'F') {
                        inputs.add(fn)
                        continue
                    }
                    inputs.add(if (c == '*' || c == 'B' || c == 'S' && kinds[k] == 'S') ops[k]
                        else add(cur, Inst(if (c == 'S') JsIr.CHECK_STRING else if (c == 'N') JsIr.CHECK_NUMBER else JsIr.CHECK_CLASS, arrayOf(ops[k]), if (Direct.isClass(c)) c.code else 0, 0, 0, pc, stmt))
                            .also { it.hasResult = true; it.state = before })
                }
                if (id == Direct.ARRAY_PUSH || id == Direct.ARRAY_POP) inputs[0] = add(cur, Inst(JsIr.APPENDABLE, arrayOf(inputs[0]), 0, 0, 0, pc, stmt)).also { it.hasResult = true; it.state = before }
                if (e.function) inputs.add(fn)
                repeat(n) { stack.removeAt(stack.size - 1) }
                val r = add(cur, Inst(JsIr.DIRECT, inputs.toTypedArray(), e.index, 0, 0, pc, stmt))
                r.hasResult = e.result != 'U'
                if (e.leaves) r.state = before
                // (fill gives the array)
                stack.add(if (r.hasResult) r else if (id == Direct.ARRAY_FILL) inputs[0] else dead())
                return true
            }
        }

        /**
         * `a.at(k)` of a constant: the element, read as `a[k]` or `a[a.length - 1]` is. No element there, or a hole, leaves,
         * noted at the operand of the CALL: then the builtin's method is called ([direct]); false.
         */
        private fun elementAt(at: At): Boolean {
            with(at) {
                if (stack.size < 3 || code.t2FailedAt(pc + 1)) return false
                val k = (stack.last() as? Const)?.value as? Double ?: return false
                if (Math.abs(k) > 1e6 || k != Math.rint(k)) return false
                val (fn, array) = stack.subList(stack.size - 3, stack.size - 1).toList()
                add(cur, before(Inst(JsIr.CHECK_INTRINSIC, arrayOf(fn), Direct.ARRAY_AT, 0, 0, pc, stmt)))
                val numbers = numberCheck(jcode.profile?.values?.get(pc)?.toInt()?.and(0xFF) ?: 0) != null
                val form = if (numbers || code.t2FailedAt(ElemForm.noted(code, pc + 1))) ElemForm.EITHER else ElemForm.ARRAY
                val key = if (k >= 0) Const(k + 0.0) else {
                    val obj = add(cur, before(Inst(JsIr.ELEM_OBJ, arrayOf(array), ElemForm.ARRAY, 0, 0, pc + 1, stmt))).also { it.hasResult = true }
                    val length = add(cur, before(Inst(JsIr.LENGTH, arrayOf(obj), 0, 0, 0, pc + 1, stmt))).also { it.hasResult = true }
                    add(cur, before(Inst(Op.SUB, arrayOf(length, Const(-k)), 0, 0, 0, pc + 1, stmt))).also { it.hasResult = true }
                }
                val e = arrayElement(at, form, array, key, notedAt = pc + 1)
                if (numbers) e.c = JsIr.ELEM_NUMBERS
                repeat(3) { stack.removeAt(stack.size - 1) }
                stack.add(e)
                return true
            }
        }

        /**
         * The CALL of [argc] arguments where the feedback saw one builtin that calls a function for each element of an
         * array: its bytecode built in place ([HostedSite]), as a call of a function is ([inline]), behind a guard that
         * leaves before the call for anything else. False where it is to be made as a call.
         */
        private fun hostedCall(at: At, argc: Int): Boolean {
            with(at) {
                if (!speculate || !exits || maxInlineDepth == 0 || code.t2FailedAt(pc) || stack.size < argc + 2) return false
                val fn = stack[stack.size - argc - 2]
                val h = hostedSite(pc, argc, fn) ?: return false
                if (inlined + h.block.code.size > INLINE_BUDGET) return false
                val enter = before(Inst(JsIr.HOSTED_ENTER, arrayOf(fn, stack[stack.size - argc - 1], stack[stack.size - argc]), g.dataIndex(h), 0, 0, pc, stmt))
                add(cur, enter).hasResult = true
                cur = inline(cur, h.block, pc, argc, stmt, regs, stack, hosted = enter)
                return true
            }
        }

        /** The builtin's bytecode for the CALL at [pc] of [fn] ([hostedCall]), with what the feedback saw there; or null. */
        private fun hostedSite(pc: Int, argc: Int, fn: Value): HostedSite? {
            var fb = feedback(pc)
            if (fb == null && T2.STRESS) {
                // (nothing has run: a method of the name is taken for the builtin)
                val at = fn as? Inst ?: return null
                if (at.block?.site !== site || at.pc !in bc.indices || bc[at.pc] != Op.GET_PROP) return null
                val id = HostedSite.named((code.constants[bc[at.pc + 1]] as? PropSite)?.key)
                if (id == 0) return null
                @Suppress("UNCHECKED_CAST")
                val seen = (jcode.dialectData ?: HashMap<Int, CallFeedback>().also { jcode.dialectData = it }) as HashMap<Int, CallFeedback>
                fb = seen.getOrPut(pc) { CallFeedback().also { it.intrinsic = id } }
            }
            if (fb == null || fb.count >= Inlining.MIN_COUNT || !HostedSite.covers(fb.intrinsic, argc)) return null
            val h = (fb.hosted as HostedSite?)?.takeIf { it.id == fb.intrinsic && it.argc == argc }
                ?: HostedSite(fb.intrinsic, argc).also { fb.hosted = it }
            h.learn(fb.callback, fb.elements)
            return h
        }

        /**
         * HOSTED_ELEM: the element read in place, one that is not there leaving before the instruction; where that
         * failed before, through the helper, and a branch on whether there is one.
         */
        private fun hostedElem(at: At) {
            with(at) {
                val absent = blockAt[c]!!
                val next = blockAt[pc + len]!!
                val o = regs[a]!!
                val k = regs[bb]!!
                if (elemForm(pc, pc) == 0) {
                    val v = add(cur, Inst(op, arrayOf(o, k), 0, 0, 0, pc, stmt).also { it.hasResult = true })
                    edgeOut[b] = absent to Array(nregs + stack.size) { if (it < nregs) regs[it]!! else stack[it - nregs] }
                    stack.add(v)
                    end()
                    add(cur, Inst(Ir.BRANCH, arrayOf(v), Op.ITER_STEP, 0, 0, pc, stmt)).targets = listOf(absent, next)
                    return
                }
                never(absent)
                stack.add(arrayElement(at, ElemForm.EITHER, o, k))
                end()
                goto(cur, next)
            }
        }

        /**
         * A builtin's CALL of its callback, about to be built: the elements among its [argc] arguments are numbers where
         * all were (else the call is the interpreter's). Checked for the callback only: what the builtin does with them
         * (filter's result, sort's) takes them as they are, no box made again. A failure is noted inside the CALL, where
         * no other is: the callback stays in place.
         */
        private fun numberArgs(at: At, argc: Int) {
            with(at) {
                val h = code.dialectData as HostedSite
                if (!speculate || code.t2FailedAt(pc + 1)) return
                val check = numberCheck(h.elements) ?: return
                val s = state(pc)
                for (k in 0 until h.elementArgs) {
                    val i = stack.size - argc + h.firstElement + k
                    stack[i] = add(cur, Inst(check, arrayOf(stack[i]), 0, 0, 0, pc + 1, stmt)).also { it.hasResult = true; it.state = s }
                }
            }
        }

        /**
         * A builtin's CALL of its callback ([HostedSite]) that is not built in place: with the arguments the function
         * the feedback saw takes, behind a guard that it is that function. The others (the index and the array, mostly)
         * are not made, and nothing misses them: such a function has no `arguments` (DirectCalls.params).
         */
        private fun hostedCallback(at: At, argc: Int): Boolean {
            with(at) {
                if (site?.hosted != true || !speculate || code.t2FailedAt(pc) || stack.size < argc + 2) return false
                val target = feedback(pc)?.target ?: return false
                val n = DirectCalls.params(target)
                if (n !in 0 until argc) return false
                val ops = Array(argc + 2) { stack[stack.size - argc - 2 + it] }
                add(cur, before(Inst(Ir.CHECK_CLOSURE, arrayOf(ops[0]), g.dataIndex(target), 0, 0, pc, stmt)))
                repeat(argc + 2) { stack.removeAt(stack.size - 1) }
                stack.add(add(cur, Inst(Op.CALL, ops.copyOf(n + 2).requireNoNulls(), n, 0, 0, pc, stmt)).also { it.hasResult = true })
                return true
            }
        }

        /**
         * The form ([ElemForm]) of the elements the GET_ELEM or PUT_ELEM at [pc] reads or writes, where the interpreter
         * saw one only and the code may rely on it (no such speculation failed at [at] before); 0 otherwise. One that is
         * [ElemForm.OPEN], or has [ElemForm.HOLES], relies on less, whatever failed at [at] ([openElement]).
         */
        private fun elemForm(pc: Int, at: Int): Int {
            if (!speculate || !exits) return 0
            val f = (jcode.profile?.elems ?: return 0)[pc].toInt() and 0xFF
            if (f == ElemForm.NONE) return 0
            if (f and (ElemForm.OPEN or ElemForm.HOLES) != 0) return if (site?.hosted == true || code.t2FailedAt(ElemForm.opened(code, pc))) 0 else f
            return if (code.t2FailedAt(at)) 0 else f
        }

        /**
         * The element of array [o] at [k] read in place, or [v] written there, the array's elements being of [form]. What
         * takes numbers without boxes is found once the kinds are known ([unboxedElements]).
         */
        private fun arrayElement(at: At, form: Int, o: Value, k: Value, v: Value? = null, notedAt: Int = at.pc): Inst {
            with(at) {
                fun made(op: Int, a: Int, vararg inputs: Value): Inst = add(cur, Inst(op, arrayOf(*inputs), a, 0, 0, notedAt, stmt)).also { it.hasResult = op != JsIr.ELEM_STORE }
                val obj = before(made(JsIr.ELEM_OBJ, ElemForm.ARRAY, o))
                val data = made(JsIr.ELEM_DATA, form, obj)
                if (form != ElemForm.EITHER) before(data)
                val more = when (form) {
                    ElemForm.ARRAY -> NO_VALUES
                    ElemForm.NUMS -> arrayOf<Value>(made(JsIr.DENSE_LEN, 0, obj))
                    else -> arrayOf<Value>(made(JsIr.ELEM_NUMS, 0, obj), made(JsIr.DENSE_LEN, 0, obj))
                }
                return before(if (v == null) made(JsIr.ELEM_LOAD, form, data, k, *more) else made(JsIr.ELEM_STORE, form, data, k, v, *more))
            }
        }

        /** GET_ELEM or PUT_ELEM of elements of [form], in place (JsIr.ELEM_OBJ...). */
        private fun element(at: At, form: Int) {
            with(at) {
                val store = op == Op.PUT_ELEM
                val n = if (store) 3 else 2
                if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                val ops = Array(n) { stack[stack.size - n + it] }
                if (form == ElemForm.STRING) {
                    val s = add(cur, before(Inst(JsIr.CHECK_STRING, arrayOf(ops[0]), 0, 0, 0, pc, stmt))).also { it.hasResult = true }
                    val c = add(cur, before(Inst(JsIr.CHAR_AT, arrayOf(s, ops[1]), 1, 0, 0, pc, stmt))).also { it.hasResult = true }
                    repeat(n) { stack.removeAt(stack.size - 1) }
                    stack.add(c)
                    return
                }
                if (ElemForm.isArray(form)) {
                    // (sort's own arrays, which only it writes: boxed for good)
                    val hosted = if (site?.hosted == true) code.dialectData as HostedSite else null
                    val numbers = !store && numberCheck(jcode.profile?.values?.get(pc)?.toInt()?.and(0xFF) ?: 0) != null
                    val f = when {
                        hosted != null -> if (hosted.reduces) ElemForm.EITHER else ElemForm.ARRAY
                        code.t2FailedAt(ElemForm.noted(code, pc)) -> ElemForm.EITHER
                        form == ElemForm.NUMS && store || form == ElemForm.ARRAY && numbers -> ElemForm.EITHER
                        else -> form
                    }
                    val e = arrayElement(at, f, ops[0], ops[1], if (store) ops[2] else null)
                    if (f == ElemForm.EITHER && numbers) e.c = JsIr.ELEM_NUMBERS
                    repeat(n) { stack.removeAt(stack.size - 1) }
                    stack.add(if (store) ops[2] else e)
                    return
                }
                fun made(op: Int, a: Int, vararg inputs: Value): Inst =
                    add(cur, before(Inst(op, arrayOf(*inputs), a, 0, 0, pc, stmt))).also { it.hasResult = op != JsIr.ELEM_STORE }
                val obj = made(JsIr.ELEM_OBJ, ElemForm.of(form), ops[0])
                val data = made(JsIr.ELEM_DATA, form, obj)
                val view = if (ElemForm.isPart(form)) arrayOf<Value>(made(JsIr.ELEM_LEN, form, obj), made(JsIr.ELEM_OFF, form, obj)) else NO_VALUES
                val access = if (store) made(JsIr.ELEM_STORE, form, data, ops[1], ops[2], *view) else made(JsIr.ELEM_LOAD, form, data, ops[1], *view)
                repeat(n) { stack.removeAt(stack.size - 1) }
                stack.add(if (store) ops[2] else access)
            }
        }

        /**
         * GET_ELEM where the interpreter saw indices without an element too, or holes ([ElemForm.OPEN], [ElemForm.HOLES]): the
         * element where the index is one of them, else undefined, once nothing else is known to be read there; what becomes
         * of undefined goes its own way ([threadBranches]: `a[i] || 0`, `a[i] === undefined`), and an element is what it is
         * without it. Its exits are noted by [ElemForm.opened].
         */
        private fun openElement(at: At, form: Int) {
            with(at) {
                if (stack.size < 2) throw JitBailout("operand stack underflow at $pc")
                val (o, key) = stack.subList(stack.size - 2, stack.size).toList()
                val place = ElemForm.opened(code, pc)
                val before = state(pc)
                fun Inst.exits() = also { it.state = before }
                fun made(b: Block, op: Int, a: Int, vararg inputs: Value): Inst = add(b, Inst(op, arrayOf(*inputs), a, 0, 0, place, stmt)).also { it.hasResult = op != JsIr.ELEM_ABSENT }
                if (ElemForm.code(form) == ElemForm.STRING) {
                    val s = made(cur, JsIr.CHECK_STRING, 0, o).exits()
                    val c = made(cur, JsIr.CHAR_AT, JsIr.CHAR_OPEN, s, key).exits()
                    repeat(2) { pop() }
                    stack.add(c)
                    return
                }
                val array = ElemForm.isArray(form)
                val part = ElemForm.isPart(form)
                val kinds = (jcode.profile?.values?.get(pc)?.toInt()?.and(0xFF) ?: 0) and ValueProfile.NULLISH.inv()
                val number = if (array && form and ElemForm.HOLES == 0) numberCheck(kinds) else null
                val was = form and (ElemForm.OPEN or ElemForm.HOLES).inv()
                val f = if (array && (code.t2FailedAt(ElemForm.noted(code, place)) || was == ElemForm.ARRAY && number != null)) ElemForm.EITHER else was
                val obj = made(cur, JsIr.ELEM_OBJ, ElemForm.of(f), o).exits()
                val k = made(cur, JsIr.ELEM_KEY, f, obj, key).exits()
                val data = made(cur, JsIr.ELEM_DATA, f, obj)
                if (f != ElemForm.EITHER) data.exits()
                val count = if (array) made(cur, JsIr.DENSE_LEN, 0, obj) else made(cur, JsIr.ELEM_LEN, f, obj)
                val more: Array<Value> = when {
                    !array -> if (part) arrayOf(count, made(cur, JsIr.ELEM_OFF, f, obj)) else NO_VALUES
                    f == ElemForm.ARRAY -> NO_VALUES
                    f == ElemForm.NUMS -> arrayOf(count)
                    else -> arrayOf(made(cur, JsIr.ELEM_NUMS, 0, obj), count)
                }
                val within = made(cur, JsIr.ELEM_IN, 0, k, count)
                val (yes, no, end) = List(3) { newBlock(pc, site).also { it.handler = cur.handler } }
                add(cur, Inst(Ir.BRANCH, arrayOf(within), Op.JUMP_IF_TRUE, 0, 0, pc, stmt)).targets = listOf(yes, no)
                yes.preds.add(cur)
                no.preds.add(cur)
                var e = made(yes, JsIr.ELEM_LOAD, f, data, k, *more).exits()
                if (array) e.known = JsIr.ELEM_WITHIN
                if (form and ElemForm.HOLES != 0) {
                    e.c = JsIr.ELEM_HOLES
                    e = made(yes, JsIr.ELEM_PRESENT, 0, e, obj, k).exits()
                }
                if (array) made(no, JsIr.ELEM_ABSENT, 0, obj, k).exits()
                repeat(2) { pop() }
                if (number != null) {
                    if (f == ElemForm.EITHER) e.c = JsIr.ELEM_NUMBERS
                    stack.add(e)
                    e = made(yes, if (code.t2FailedAt(ElemForm.noted(code, place))) JsIr.CHECK_NUMBER else number, 0, e).also { it.state = state(pc + len) }
                    pop()
                }
                goto(yes, end)
                goto(no, end)
                end.preds.add(yes)
                end.preds.add(no)
                stack.add(Phi(end).also { p ->
                    end.phis.add(p)
                    p.inputs.add(e)
                    p.inputs.add(Const(Undefined))
                })
                cur = end
            }
        }

        /** PUT_ELEM where the interpreter saw arrays written right after their last elements too ([ElemForm.OPEN]). */
        private fun nextElement(at: At) {
            with(at) {
                if (stack.size < 3) throw JitBailout("operand stack underflow at $pc")
                val (o, key, v) = stack.subList(stack.size - 3, stack.size).toList()
                val before = state(pc)
                fun made(op: Int, a: Int, vararg inputs: Value): Inst =
                    add(cur, Inst(op, arrayOf(*inputs), a, 0, 0, ElemForm.opened(code, pc), stmt)).also { it.hasResult = op != JsIr.ELEM_NEXT; it.state = before }
                made(JsIr.ELEM_NEXT, 0, made(JsIr.APPENDABLE, 0, made(JsIr.ELEM_OBJ, ElemForm.ARRAY, o)), key, v)
                repeat(3) { pop() }
                stack.add(v)
            }
        }

        /** TO_KEY_FOR_BASE of the key of the array the GET_ELEM after it reads in place (JsIr.ELEM_KEY); false: not so. */
        private fun elemKey(at: At): Boolean {
            with(at) {
                val form = (if (bc.size > pc + 2 && bc[pc + 1] == Op.DUP2 && bc[pc + 2] == Op.GET_ELEM) elemForm(pc + 2, pc) else 0) and (ElemForm.OPEN or ElemForm.HOLES).inv()
                if (form == 0 || code.t2FailedAt(pc) || form == ElemForm.STRING || stack.size < 2) return false
                val o = add(cur, before(Inst(JsIr.ELEM_OBJ, arrayOf(stack[stack.size - 2]), ElemForm.of(form), 0, 0, pc, stmt)))
                o.hasResult = true
                val k = add(cur, before(Inst(JsIr.ELEM_KEY, arrayOf(o, stack.last()), form, 0, 0, pc, stmt)))
                k.hasResult = true
                pop()
                stack.add(k)
                return true
            }
        }

        /** GET_PROP of property site [site] where it reads String.prototype's own of a string, or Number.prototype's of a number (a method; false: not so). */
        private fun stringMethod(at: At, site: Any?): Boolean {
            with(at) {
                val e = (site as? PropSite ?: return false).entry ?: return false
                if (!speculate || !exits || code.t2FailedAt(pc) || e.link != null || e.kind != PropCache.DATA) return false
                val chain = e.chain
                val number = e.shape.ownerClass === java.lang.Double::class.java
                if (!number && e.shape.ownerClass !== CharSequence::class.java || chain == null || chain.size != 1 || !chain[0].cacheable) return false
                g.rely(code, pc, PropGrounds(site, e))
                val s = add(cur, before(Inst(if (number) JsIr.CHECK_NUMBER else JsIr.CHECK_STRING, arrayOf(stack.last()), 0, 0, 0, pc, stmt))).also { it.hasResult = true }
                val m = add(cur, before(Inst(JsIr.STRING_SLOT, arrayOf(s), g.dataIndex(chain[0]), e.slot, if (number) 1 else 0, pc, stmt)))
                m.hasResult = true
                pop()
                stack.add(m)
                return true
            }
        }

        /** The entry of private element site [k] where the optimizing tier compiles it: one shape and name, and, [store], a field. */
        private fun monomorphicPrivate(at: At, k: Int, store: Boolean): PrivateIC? {
            if (!speculate || !exits || code.t2FailedAt(at.pc)) return null
            val e = (code.constants[k] as? PrivateSite)?.entry ?: return null
            // (an accessor's element is no value: what it is stands in the slot, as the site's shape has it)
            return if (e.link != null || !e.shape.cacheable || store && !e.field || !e.field && !e.method) null else e
        }

        /** INSTANCEOF (v target -- b) of a function without a `Symbol.hasInstance` of its own (false: not so). */
        private fun instanceOf(at: At): Boolean {
            with(at) {
                val site = code.constants[a] as dev.mooner.neonjs.runtime.InstanceOfSite
                if (!exits || code.t2FailedAt(pc) || stack.size < 2) return false
                val ordinary = site.ordinary ?: return false
                val h = monomorphic(code, pc, site.handler, PropCache.DATA) ?: return false
                val p = monomorphic(code, pc, site.prototype, PropCache.DATA) ?: return false
                g.rely(code, pc, PropGrounds(site.handler, h, PropGrounds(site.prototype, p)))
                // (the shape is that of functions alone, by their class; the handler is read, not the shape's for good: one
                // function's may be another realm's)
                if (h.shape !== p.shape) return false
                val target = stack.last()
                val handler = add(cur, loadSlot(at, target, h)).also { it.hasResult = true }
                add(cur, before(Inst(JsIr.CHECK_IS, arrayOf(handler), g.dataIndex(ordinary), 0, 0, pc, stmt)))
                val proto = add(cur, loadSlot(at, target, p)).also { it.hasResult = true }
                val v = stack[stack.size - 2]
                // (an object made here: its prototype is known without it)
                val made = v is Inst && v.op == JsIr.NEW_INSTANCE
                val r = add(cur, before(Inst(JsIr.INSTANCE_OF, arrayOf(if (made) (v as Inst).inputs[0] else v, proto), if (made) 1 else 0, 0, 0, pc, stmt)))
                r.hasResult = true
                pop()
                pop()
                stack.add(r)
                return true
            }
        }

        /** GET_PRIVATE (obj name -- value): the slot, behind the checks of the name and the shape the site saw. */
        private fun privateGet(at: At) {
            with(at) {
                val e = monomorphicPrivate(at, a, false)
                if (e == null || stack.size < 2) return generic(at)
                add(cur, before(Inst(JsIr.CHECK_IS, arrayOf(stack.last()), g.dataIndex(e.name), 0, 0, pc, stmt)))
                val load = before(Inst(JsIr.LOAD_SLOT, arrayOf(stack[stack.size - 2]), g.dataIndex(e.shape), e.slot, -1, pc, stmt))
                add(cur, load).hasResult = true
                pop()
                pop()
                stack.add(if (e.field) load else add(cur, Inst(JsIr.PRIVATE_METHOD, arrayOf(load), 0, 0, 0, pc, stmt).also { it.hasResult = true }))
            }
        }

        /** PUT_PRIVATE (obj name v -- v), as [privateGet]. */
        private fun privatePut(at: At) {
            with(at) {
                val e = monomorphicPrivate(at, a, true)
                if (e == null || stack.size < 3) return generic(at)
                add(cur, before(Inst(JsIr.CHECK_IS, arrayOf(stack[stack.size - 2]), g.dataIndex(e.name), 0, 0, pc, stmt)))
                val store = before(Inst(JsIr.STORE_SLOT, arrayOf(stack[stack.size - 3], stack.last()), g.dataIndex(e.shape), e.slot, -1, pc, stmt))
                add(cur, store)
                val v = pop()
                pop()
                pop()
                stack.add(v)
            }
        }

        /** GET_PROP of property site [site] where it reads `length` of typed arrays through its getter (false: not so). */
        private fun typedLength(at: At, site: Any?): Boolean {
            with(at) {
                if ((site as? PropSite)?.key != "length" || !exits || code.t2FailedAt(pc)) return false
                val e = monomorphic(code, pc, site, PropCache.GETTER) ?: return false
                if (e.chain == null || e.shape.ownerClass !== dev.mooner.neonjs.builtins.JSTypedArray::class.java) return false
                val obj = stack.last()
                val get = add(cur, before(Inst(JsIr.LOAD_SLOT, arrayOf(obj), g.dataIndex(e.shape), e.slot, g.dataIndex(e.chain), pc, stmt)))
                get.hasResult = true
                val l = add(cur, before(Inst(JsIr.TYPED_LENGTH, arrayOf(obj, get), MathIntrinsic.TYPED_LENGTH, 0, 0, pc, stmt)))
                l.hasResult = true
                pop()
                stack.add(l)
                return true
            }
        }

        /** GET_PROP where the cache saw one builtin's getter that [Direct] has (a Map's size): called as such a function is (false: not so). */
        private fun builtinGetter(at: At): Boolean {
            with(at) {
                if (!exits || code.t2FailedAt(pc)) return false
                val e = monomorphic(code, pc, code.constants[a], PropCache.GETTER, stack.last()) ?: return false
                val method = (if (Direct.gets(e.builtin)) Direct.entry(e.builtin, 0, CharArray(1)) else null) ?: return false
                val load = add(cur, loadSlot(at, stack.last(), e)).also { it.hasResult = true }
                val fn = add(cur, Inst(JsIr.ACCESSOR, arrayOf(load), 0, 0, 0, pc, stmt)).also { it.hasResult = true }
                add(cur, before(Inst(JsIr.CHECK_INTRINSIC, arrayOf(fn), e.builtin, 0, 0, pc, stmt)))
                val receiver = add(cur, before(Inst(JsIr.CHECK_CLASS, arrayOf(stack.last()), method.params[0].code, 0, 0, pc, stmt))).also { it.hasResult = true }
                val r = add(cur, before(Inst(JsIr.DIRECT, arrayOf(receiver), method.index, 0, 0, pc, stmt))).also { it.hasResult = true }
                pop()
                stack.add(r)
                return true
            }
        }

        /** GET_ELEM (obj key -- value) of the key a for-in loop is at: with the loop's iterator, which knows its slot. */
        private fun forInValue(at: At): Boolean {
            with(at) {
                val key = stack.lastOrNull()
                if (op != Op.GET_ELEM || key !is Inst || key.op != Op.FOR_IN_NEXT || stack.size < 2) return false
                pop()
                inst(op, arrayOf(pop(), key, key.inputs[0]), result = true)
                return true
            }
        }

        /** An instruction built as it is: its operands from the stack, its result pushed. */
        private fun generic(at: At) {
            with(at) {
                val n = arity(bc, op, pc)
                if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                // arithmetic that may stay on ints (Kinds): an exit before it, its operands on the stack, where the
                // result is not an int32 (not where that failed before)
                val before = if (speculate && ints && JsIr.intArith(op) && !code.t2FailedAt(pc)) state(pc) else null
                val inputs = Array(n) { stack[stack.size - n + it] }
                if (asked.isNotEmpty() && speculate && exits && takesNumbers(op) && inputs.none { JsIr.isString(it) }) numbers(at, inputs)
                repeat(n) { stack.removeAt(stack.size - 1) }
                inst(op, inputs, result = pushes(op)).state = before
            }
        }

        private fun takesNumbers(op: Int) = JsIr.intArith(op) || JT.isBitwise(op) || op == Op.DIV || op == Op.LT || op == Op.GT || op == Op.LE || op == Op.GE || op == Op.BNOT ||
            op == Op.TO_NUMERIC || op == Op.TO_NUMBER

        /**
         * Those of [inputs], operands of arithmetic, that were numbers or nothing where they were made, and which the program
         * asked for that before (`(m.get(k) || 0) + 1`, `v === undefined ? 1 : v + 1`): numbers here, or an exit before
         * the instruction, noted at a place of its own.
         */
        private fun numbers(at: At, inputs: Array<Value>) {
            with(at) {
                val place = ElemForm.opened(code, pc)
                if (code.t2FailedAt(place)) return
                for ((k, v) in inputs.withIndex()) {
                    val check = known(v, 0) ?: continue
                    if (check != 0) inputs[k] = add(cur, Inst(check, arrayOf(v), 0, 0, 0, place, stmt)).also { it.hasResult = true; it.state = state(pc) }
                }
            }
        }

        /** The check of [v], one of [asked] or a phi of those and numbers; 0 for a number; null for anything else. */
        private fun known(v: Value, depth: Int): Int? {
            if (v in asked) return sometimes[v]
            if (JsIr.likelyNumber(v)) return 0
            if (v !is Phi || depth > 2) return null
            var check = 0
            for (x in givenTo(v).ifEmpty { return null }) {
                val c = if (x === v) 0 else known(x, depth + 1) ?: return null
                if (c != 0 && check != JsIr.CHECK_NUMBER) check = c
                if (c == 0 && (x as? Const)?.value.let { it is Double && it != it.toInt().toDouble() }) check = JsIr.CHECK_NUMBER
            }
            return check
        }

        /**
         * What a class constructor's body does besides a function's, where the tier builds it otherwise than as the
         * instruction (false: [generic]). In a body compiled inlined the function is the callee's closure, new.target
         * that closure too (a derived constructor's, inlined at a `new` of it), and a derived constructor's
         * DERIVED_RETURN is `this` where that is known to be the result (else the instruction's pair, which the
         * construction checks once the body is left: JsIr.DERIVED_RESULT). A super() whose feedback names a base
         * constructor is built in place ([superCall]), and the INIT_INSTANCE of a class without instance elements
         * (CodeBlock.PLAIN_INSTANCES) is nothing.
         */
        private fun classOp(at: At): Boolean {
            with(at) {
                val s = site
                when (op) {
                    Op.SUPER_CALL -> return superCall(at, a)
                    Op.SUPER_CALL_SPREAD -> {
                        val argc = spreadCall(at, 3)
                        if (argc < 0) return false
                        if (!superCall(at, argc)) asCall(at, Op.SUPER_CALL, argc, argc + 2)
                        return true
                    }
                    Op.INIT_INSTANCE -> {
                        // (obj fn -- obj)
                        if (jcode.flags and CodeBlock.PLAIN_INSTANCES == 0) return initInstance(at)
                        pop()
                        return true
                    }
                }
                if (s == null) return false
                when (op) {
                    Op.LOAD_FUNCTION -> stack.add(s.fn)
                    Op.LOAD_NEW_TARGET -> {
                        if (!s.derived) throw JitBailout("new.target in a call compiled inlined")
                        stack.add(s.newTarget)
                    }
                    else -> {
                        // DERIVED_RETURN (value this -- result): `this` at once where the value is the undefined of a
                        // body without a return and `this` the object its super() made
                        val thisV = pop()
                        val v = pop()
                        if (v is Const && v.value === dev.mooner.neonjs.runtime.Undefined && JsIr.constructed(thisV)) stack.add(thisV)
                        else stack.add(add(cur, Inst(op, arrayOf(v, thisV), 0, 0, 0, pc, stmt).also { it.hasResult = true }))
                    }
                }
                return true
            }
        }

        /**
         * GET_SUPER_PROP (this base -- value): where the site's cache saw one way of reading the key from the home
         * object's prototype, a data property (a method of the parent class), the value from that slot behind the
         * shapes' checks (LOAD_SLOT of base: another shape leaves before the instruction), which the call that follows
         * can be inlined on; else the instruction.
         */
        private fun superProp(at: At) {
            with(at) {
                val ic = if (code.t2FailedAt(pc)) null else monomorphic(code, pc, code.constants[a], PropCache.DATA)
                if (ic == null || stack.size < 2) return generic(at)
                val chain = ic.chain
                val load = before(Inst(JsIr.LOAD_SLOT, arrayOf(stack.last()), g.dataIndex(ic.shape), ic.slot,
                    if (chain == null) -1 else g.dataIndex(chain), pc, stmt))
                pop()
                pop()
                add(cur, load).hasResult = true
                stack.add(load)
            }
        }

        /**
         * The object a construction of base constructor [target] (closure [fn], checked) gives its body as `this`, made in
         * [b] for [newTarget] (null: [fn]), a closure of [maker] where that is known.
         *
         * Where [maker]'s closures were seen to have one `prototype` (CodeBlock.instances), and what [target]'s class
         * gives an instance runs no code (vm.InstancePlan), a plain object of a known shape, with those properties
         * added: what is relied on is checked before, and leaves to [before], the state before the instruction. Else
         * JsIr.NEW_THIS.
         */
        private fun newInstance(b: Block, fn: Value, newTarget: Value?, maker: CodeBlock?, target: CodeBlock, before: FrameState?, pc: Int, stmt: Int): Value {
            val from = maker?.instances
            val root = from?.root
            val elements = elementsFlag(target)
            val plan = if (elements == 0) null else target.instancePlan as? dev.mooner.neonjs.vm.InstancePlan
            val shapes = if (root == null || plan == null) null else shapesOf(plan, root)
            if (!speculate || before == null || root == null || code.t2FailedAt(pc) || elements != 0 && shapes == null) {
                val inputs = if (newTarget == null) arrayOf(fn) else arrayOf(fn, newTarget)
                return add(b, Inst(JsIr.NEW_THIS, inputs, elements, 0, 0, pc, stmt)).also { it.hasResult = true }
            }
            g.rely(code, pc, InstanceGrounds(maker, from))
            val proto = add(b, Inst(JsIr.CTOR_PROTO, arrayOf(newTarget ?: fn), g.dataIndex(from.shape), from.slot, g.dataIndex(from.roots), pc, stmt))
            proto.hasResult = true
            proto.state = before
            if (plan != null) add(b, Inst(JsIr.CHECK_PLAN, arrayOf(fn), g.dataIndex(plan), 0, 0, pc, stmt)).state = before
            val o = add(b, Inst(JsIr.NEW_INSTANCE, arrayOf(proto), g.dataIndex(root), 0, 0, pc, stmt))
            o.hasResult = true
            madeShapes[o] = root
            if (plan != null) addPlan(b, o, plan, shapes!!, null, pc, stmt)
            return o
        }

        /**
         * The shapes an object of shape [from] takes as the properties of [plan] are added to it, [from] first; null: none
         * did so far (only the thread that runs the context may make them), or one is there already.
         */
        private fun shapesOf(plan: dev.mooner.neonjs.vm.InstancePlan, from: dev.mooner.neonjs.runtime.Shape): Array<dev.mooner.neonjs.runtime.Shape>? {
            var s = from
            val out = arrayListOf(s)
            for (k in plan.keys.indices) {
                s = s.appended(plan.keys[k], plan.attrs[k]) ?: return null
                out.add(s)
            }
            return out.toTypedArray()
        }

        /** The properties of [plan] added to [o] in [b], through [shapes]; [first] is what the first addition leaves to where its checks are needed. */
        private fun addPlan(b: Block, o: Value, plan: dev.mooner.neonjs.vm.InstancePlan, shapes: Array<dev.mooner.neonjs.runtime.Shape>, first: FrameState?, pc: Int, stmt: Int) {
            for ((k, v) in plan.values.withIndex()) {
                val value = if (v === Undefined || v === Null || v is Boolean || v is Double && v == v.toInt().toDouble() && !(v == 0.0 && 1.0 / v < 0)) Const(v)
                else add(b, Inst(JsIr.DATA, NO_VALUES, g.dataIndex(v), 0, 0, pc, stmt)).also { it.hasResult = true }
                val add = add(b, Inst(JsIr.ADD_SLOT, arrayOf(o, value), g.dataIndex(shapes[k]), g.dataIndex(shapes[k + 1]), -1, pc, stmt))
                if (k == 0) add.state = first
            }
            if (o in madeShapes) madeShapes[o] = shapes.last()
        }

        /**
         * INIT_INSTANCE (obj fn -- obj), what a derived class's constructor does once its super() returned, where the
         * elements run no code and the object always had one shape: those properties added in place. False: as the
         * instruction.
         */
        private fun initInstance(at: At): Boolean {
            with(at) {
                if (!speculate || !exits || code.t2FailedAt(pc) || stack.size < 2) return false
                val plan = jcode.instancePlan as? dev.mooner.neonjs.vm.InstancePlan ?: return false
                val from = madeShapes[stack[stack.size - 2]] ?: plan.onlyStep()?.before ?: return false
                val shapes = shapesOf(plan, from) ?: return false
                val before = state(pc)
                val fn = pop()
                add(cur, Inst(JsIr.CHECK_PLAN, arrayOf(fn), g.dataIndex(plan), 0, 0, pc, stmt)).state = before
                addPlan(cur, stack.last(), plan, shapes, before, pc, stmt)
                return true
            }
        }

        /** NEW_THIS's operand for a construction of [target]: 1 where its class has instance elements to initialize. */
        private fun elementsFlag(target: CodeBlock): Int =
            if (target.flags and CodeBlock.CLASS_CTOR != 0 && target.flags and CodeBlock.PLAIN_INSTANCES == 0) 1 else 0

        /**
         * SUPER_CALL (func newTarget args -- result) where the feedback names the parent constructed there: behind a
         * guard on the closure (an exit before the instruction, as an inlined call's), the parent's body built in place,
         * as a construction's at a NEW. For a base constructor (a function, or a class that extends nothing) the object
         * is made for new.target first (JsIr.NEW_THIS); a class's default constructor has no body to build. That of a
         * derived class makes it by its own super(), for the same new.target ([constructDerived]). False where it is
         * built as the instruction.
         */
        private fun superCall(at: At, argc: Int): Boolean {
            with(at) {
                if (!speculate || !exits || code.t2FailedAt(pc)) return false
                val target = jcode.callFeedback?.getOrNull(pc)?.takeIf { it.count >= Inlining.MIN_COUNT }?.target ?: return false
                if (!roomInside(site?.depth ?: 0, target)) return false
                val derived = derivedToBuild(target)
                val built = if (derived) null else baseToBuild(target)
                if (built == false) return false
                val bodiless = built == true
                val n = argc + 2
                if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                val ops = ArrayList(stack.subList(stack.size - n, stack.size))
                val fn = ops[0]
                val guard = add(cur, Inst(Ir.CHECK_CLOSURE, arrayOf(fn), g.dataIndex(target), 0, 0, pc, stmt))
                guard.state = state(pc)
                repeat(n) { stack.removeAt(stack.size - 1) }
                if (derived) {
                    constructDerived(at, fn, ops[1], target, Array(argc) { ops[2 + it] })
                    return true
                }
                // (new.target in a body compiled inlined: the class constructed there)
                var s = site
                while (s != null && s.fn !== ops[1]) s = s.parent
                constructBase(at, fn, ops[1], s?.code as CodeBlock?, target, Array(argc) { ops[2 + it] }, bodiless, guard.state!!)
                return true
            }
        }

        /**
         * Whether [target] is a base constructor a super() can be built as, here: one with a body to build in place
         * (null), or a class's default one, which has none (true); false: neither, or no room left for it.
         */
        private fun baseToBuild(target: CodeBlock): Boolean? {
            val f = target.flags
            val bodiless = f and CodeBlock.CONSTRUCTOR != 0 && f and CodeBlock.DEFAULT_CTOR != 0 && f and (CodeBlock.DERIVED or CodeBlock.NO_JIT) == 0
            if (!bodiless && !Inlining.constructible(target, MAX_CALLEE_CODE)) return false
            if (!fits(target, bodiless)) return false
            return if (bodiless) true else null
        }

        /** Whether the body of [target] ([bodiless]: it has none) may be built at a super() here: not within itself, and with room left. */
        private fun fits(target: CodeBlock, bodiless: Boolean): Boolean {
            if (Inlining.readsArguments(target) && !argumentsKnown(target)) return false
            if (target === cb) return false
            var up = site
            while (up != null) {
                if (up.code === target) return false
                up = up.parent
            }
            return bodiless || inlined + target.code.size <= INLINE_BUDGET
        }

        /** Whether [target] is a derived class's constructor whose body can be built in place at a super(). */
        private fun derivedToBuild(target: CodeBlock): Boolean = Inlining.constructibleDerived(target, MAX_CALLEE_CODE) && fits(target, false)

        /**
         * The construction of derived constructor [target] (closure [fn], checked) by a super() for [newTarget], with
         * [args], the instruction's operands off the stack: its body in place, which makes the object by its own super();
         * its result is pushed.
         */
        private fun constructDerived(at: At, fn: Value, newTarget: Value, target: CodeBlock, args: Array<Value>) {
            with(at) {
                given = null
                val callerState = state(pc)
                inlined += target.code.size
                T2.inlinedCalls.incrementAndGet()
                val enter = add(cur, Inst(Ir.INLINE_ENTER, arrayOf(fn), pc, 0, 0, pc, stmt))
                val env = add(cur, Inst(JsIr.CLOSURE_ENV, arrayOf(fn), 0, 0, 0, pc, stmt).also { it.hasResult = true })
                val calleeSite = InlineSite(site, target, pc, callerState, jsFrame(fn, newTarget, args, env), SITE_CONSTRUCT or SITE_DERIVED or SITE_SUPER)
                enter.callee = calleeSite
                g.dataIndex(target.constants)
                val body = JsBody(target, calleeSite, cur.handler)
                val end = newBlock(pc, site)
                end.handler = cur.handler
                body.join = end
                body.build(cur, body.entered(args, env))
                var result: Value = when (body.returned.size) {
                    0 -> dead() // it never returns: the block is not reached
                    1 -> body.returned[0]
                    else -> Phi(end).also { p -> end.phis.add(p); p.inputs.addAll(body.returned) }
                }
                add(end, Inst(Ir.INLINE_EXIT, NO_VALUES, 0, 0, 0, pc, stmt)).callee = calleeSite
                // (as at a NEW, [inline])
                if (body.returned.any { !JsIr.constructed(it) }) result = add(end, Inst(JsIr.DERIVED_RESULT, arrayOf(result), 0, 0, 0, pc, stmt).also { it.hasResult = true })
                stack.add(result)
                cur = end
            }
        }

        /**
         * The construction of base constructor [target] (closure [fn], checked) for [newTarget] ([maker]'s closure, where
         * that is known) with [args], the instruction's operands off the stack: the object made for new.target
         * ([newInstance], leaving to [before]), then [target]'s body in place as a construction's (none where
         * [bodiless]); its result is pushed.
         */
        private fun constructBase(at: At, fn: Value, newTarget: Value, maker: CodeBlock?, target: CodeBlock, args: Array<Value>, bodiless: Boolean, before: FrameState) {
            with(at) {
                // (the operands gone, as they were or as they were made of others)
                given = null
                val callerState = state(pc)
                val made = newInstance(at.cur, fn, newTarget, maker, target, before, pc, stmt)
                if (bodiless) {
                    stack.add(made)
                    return
                }
                inlined += target.code.size
                T2.inlinedCalls.incrementAndGet()
                val enter = add(cur, Inst(Ir.INLINE_ENTER, arrayOf(fn), pc, 0, 0, pc, stmt))
                val env = add(cur, Inst(JsIr.CLOSURE_ENV, arrayOf(fn), 0, 0, 0, pc, stmt).also { it.hasResult = true })
                val calleeSite = InlineSite(site, target, pc, callerState, jsFrame(fn, made, args, env), SITE_CONSTRUCT)
                enter.callee = calleeSite
                g.dataIndex(target.constants)
                val body = JsBody(target, calleeSite, cur.handler)
                val end = newBlock(pc, site)
                end.handler = cur.handler
                body.join = end
                body.build(cur, body.entered(args, env))
                val result: Value = when (body.returned.size) {
                    0 -> dead() // it never returns: the block is not reached
                    1 -> body.returned[0]
                    else -> Phi(end).also { p -> end.phis.add(p); p.inputs.addAll(body.returned) }
                }
                add(end, Inst(Ir.INLINE_EXIT, NO_VALUES, 0, 0, 0, pc, stmt)).callee = calleeSite
                stack.add(result)
                cur = end
            }
        }

        /**
         * NEW (fn args -- result) of a derived class without a constructor of its own, nor instance elements
         * (CodeBlock.PLAIN_INSTANCES: its construction is its parent's, for it as new.target), where its constructions
         * always constructed the same base constructor (CodeBlock.superTarget): behind guards on the class and on its
         * parent (the function's prototype), exits before the instruction, the parent's construction is built in
         * place ([constructBase]). False where it is built as the instruction.
         */
        private fun newOfDefaultDerived(at: At, argc: Int): Boolean {
            with(at) {
                if (!speculate || !exits || code.t2FailedAt(pc) || stack.size < argc + 1) return false
                val cls = jcode.callFeedback?.getOrNull(pc)?.takeIf { it.count >= Inlining.MIN_COUNT }?.target ?: return false
                val want = CodeBlock.CONSTRUCTOR or CodeBlock.DERIVED or CodeBlock.DEFAULT_CTOR or CodeBlock.PLAIN_INSTANCES
                if (cls.flags and (want or CodeBlock.NO_JIT) != want || cls.superMixed) return false
                val parent = cls.superTarget ?: return false
                if (!roomInside(site?.depth ?: 0, parent)) return false
                val built = baseToBuild(parent)
                if (built == false) return false
                val bodiless = built == true
                val n = argc + 1
                val ops = ArrayList(stack.subList(stack.size - n, stack.size))
                val fn = ops[0]
                val before = state(pc)
                add(cur, Inst(Ir.CHECK_CLOSURE, arrayOf(fn), g.dataIndex(cls), 0, 0, pc, stmt)).state = before
                val proto = add(cur, Inst(Op.GET_PROTO_OF, arrayOf(fn), 0, 0, 0, pc, stmt).also { it.hasResult = true })
                add(cur, Inst(Ir.CHECK_CLOSURE, arrayOf(proto), g.dataIndex(parent), 0, 0, pc, stmt)).state = before
                repeat(n) { stack.removeAt(stack.size - 1) }
                constructBase(at, proto, fn, cls, parent, Array(argc) { ops[1 + it] }, bodiless, before)
                return true
            }
        }

        /**
         * At the start of a block: the value an ITER_STEP left on the stack for the block that goes on (a for-of's
         * element) is, where the steps there only gave numbers, a number from here on, or an exit before the block's
         * first instruction. (A method of its own, as [equality]: [buildOp] stays under the size the JVM compiles.)
         */
        private fun stepNumber(at: At) {
            with(at) {
                val top = stack.lastOrNull()
                if (top is Inst && top.op == Op.ITER_STEP && top.block?.site == site && top.pc + Op.length(bc, top.pc) == pc && !code.t2FailedAt(top.pc)) {
                    numberCheck(jcode.profile?.values?.get(top.pc)?.toInt()?.and(0xFF) ?: 0)?.let { check ->
                        val i = Inst(check, arrayOf(top), 0, 0, 0, top.pc, stmt)
                        i.state = state(pc)
                        i.hasResult = true
                        add(cur, i)
                        stack[stack.size - 1] = i
                    }
                }
            }
        }

        /**
         * Whether an array pattern's GET_ITERATOR or step at [pc] gets an exit's state, for [ArrayPatterns] (which takes
         * it back where it leaves the instruction): not where the pattern left there before.
         */
        private fun patternAt(pc: Int) = speculate && exits && !code.t2FailedAt(pc)

        /**
         * GET_PROP (obj -- value) where the cache saw one getter of the program's: the function's body in place, behind the
         * checks of the shapes and of the function in the accessor. False: not so, or not to be inlined.
         */
        private fun getter(at: At): Boolean = accessor(at, PropCache.GETTER)

        /** PUT_PROP (obj v -- v), as [getter]: the setter's result is dropped. */
        private fun setter(at: At): Boolean = accessor(at, PropCache.SETTER)

        /** GET_PROP of a property neither the object nor its prototypes had: undefined where they are still of those shapes. */
        private fun absent(at: At): Boolean {
            with(at) {
                if (!exits || code.t2FailedAt(pc)) return false
                val obj = stack.lastOrNull() ?: return false
                val e = monomorphic(code, pc, code.constants[a], PropCache.ABSENT, obj) ?: return false
                val chain = e.chain?.takeIf { it.isNotEmpty() }
                if (obj is Inst && obj.op == JsIr.NEW_INSTANCE && chain != null) {
                    add(cur, before(Inst(JsIr.CHECK_SHAPE, arrayOf(obj), g.dataIndex(e.shape), 0, 0, pc, stmt)))
                    add(cur, before(Inst(JsIr.CHECK_CHAIN, arrayOf(obj.inputs[0]), shapesIndex(chain), 0, 0, pc, stmt)))
                } else add(cur, before(Inst(JsIr.CHECK_ABSENT, arrayOf(obj), g.dataIndex(e.shape), 0, if (chain == null) -1 else shapesIndex(chain), pc, stmt)))
                pop()
                stack.add(dead())
                return true
            }
        }

        /**
         * NEW_OBJECT_LITERAL (v1..vn -- obj) as an object made by `new` is: a plain object, then its properties added, of the
         * shapes the site's objects had. It is then made where something first takes it, or not at all (MadeObjects).
         */
        private fun literal(at: At): Boolean {
            with(at) {
                if (!speculate || !exits || code.t2FailedAt(pc)) return false
                val site = code.constants[a] as dev.mooner.neonjs.runtime.ObjectLiteralSite
                val n = site.keys.size
                val made = site.made ?: return false
                if (n > MadeObjects.MAX_FIELDS || stack.size < n || !made.shape.cacheable) return false
                val root = dev.mooner.neonjs.runtime.Shape.plainRoot(made.roots) ?: return false
                val shapes = arrayListOf(root)
                for (key in site.keys) shapes.add(shapes.last().appended(key, dev.mooner.neonjs.runtime.Attr.ALL) ?: return false)
                if (shapes.last() !== made.shape) return false
                val proto = add(cur, before(Inst(JsIr.OBJECT_PROTO, NO_VALUES, g.dataIndex(made.roots!!), 0, 0, pc, stmt)))
                proto.hasResult = true
                val o = add(cur, Inst(JsIr.NEW_INSTANCE, arrayOf(proto), g.dataIndex(root), 0, 0, pc, stmt))
                o.hasResult = true
                val values = Array(n) { stack[stack.size - n + it] }
                repeat(n) { stack.removeAt(stack.size - 1) }
                for ((k, v) in values.withIndex())
                    add(cur, Inst(JsIr.ADD_SLOT, arrayOf(o, v), g.dataIndex(shapes[k]), g.dataIndex(shapes[k + 1]), -1, pc, stmt))
                madeShapes[o] = shapes.last()
                literalKeys[o] = site.keys
                stack.add(o)
                return true
            }
        }

        /**
         * SPREAD_OBJECT (src -- obj) where the site saw sources of one shape: as the literal of its properties, read one by
         * one. What it checks is before the instruction, which then runs no code.
         */
        private fun spreadLiteral(at: At): Boolean {
            with(at) {
                if (!speculate || !exits || code.t2FailedAt(pc) || stack.isEmpty()) return false
                val copy = spreadCopy(code.constants[a], stack.last()) ?: return false
                val to = copy.to ?: return false
                if (copy.keys.size > MadeObjects.MAX_FIELDS || !to.cacheable) return false
                val root = dev.mooner.neonjs.runtime.Shape.plainRoot(copy.roots) ?: return false
                val shapes = arrayListOf(root)
                for (key in copy.keys) shapes.add(shapes.last().appended(key!!, dev.mooner.neonjs.runtime.Attr.ALL) ?: return false)
                if (shapes.last() !== to) return false
                val proto = add(cur, before(Inst(JsIr.OBJECT_PROTO, NO_VALUES, g.dataIndex(copy.roots!!), 0, 0, pc, stmt)))
                proto.hasResult = true
                val values = spreadValues(at, copy)
                val o = add(cur, Inst(JsIr.NEW_INSTANCE, arrayOf(proto), g.dataIndex(root), 0, 0, pc, stmt))
                o.hasResult = true
                for ((k, v) in values.withIndex())
                    add(cur, Inst(JsIr.ADD_SLOT, arrayOf(o, v), g.dataIndex(shapes[k]), g.dataIndex(shapes[k + 1]), -1, pc, stmt))
                madeShapes[o] = to
                spreadKeys[o] = copy.keys.toMutableList()
                stack.add(o)
                return true
            }
        }

        private fun unknownFields(o: Value) {
            if (spreadKeys.remove(o) != null) madeShapes.remove(o)
        }

        /** What spread site [site] copies of [src], where that is known from the source's shape; else null. */
        private fun spreadCopy(site: Any?, src: Value): dev.mooner.neonjs.runtime.SpreadSite.Copy? {
            site as dev.mooner.neonjs.runtime.SpreadSite
            val copy = site.copy ?: return null
            val made = madeShapes[src]
            if (if (made != null) copy.from !== made else site.changes > 1) return null
            return copy.takeIf { it.plain && it.from.cacheable && it.slots.none { s -> JsIr.lazySlot(it.from, s) } }
        }

        /** The values of the properties of the source, which leaves the stack: read before the instruction, which has no effect then. */
        private fun spreadValues(at: At, copy: dev.mooner.neonjs.runtime.SpreadSite.Copy): Array<Value> {
            with(at) {
                val src = stack.last()
                val values = Array<Value>(copy.slots.size) {
                    add(cur, before(Inst(JsIr.LOAD_SLOT, arrayOf(src), g.dataIndex(copy.from), copy.slots[it], -1, pc, stmt))).also { v -> v.hasResult = true }
                }
                pop()
                return values
            }
        }

        /**
         * DEFINE_FIELD (obj value -- obj) and COPY_DATA_PROPS (obj src -- obj) of a literal that [spreadLiteral] started, all of
         * whose properties are known then (only the literal has the object): each property written, or added. False: as the
         * instruction, after which they are not known any more.
         */
        private fun literalField(at: At): Boolean {
            with(at) {
                val o = stack.getOrNull(stack.size - 2) ?: return false
                val keys = spreadKeys[o] ?: return false
                val copy = if (op == Op.COPY_DATA_PROPS) spreadCopy(code.constants[a], stack.last()) else null
                val new = if (op == Op.DEFINE_FIELD) arrayOf(code.constants[a]) else copy?.keys
                val shapes = arrayListOf(madeShapes[o]!!)
                if (new != null && !code.t2FailedAt(pc)) for (key in new) if (key !in keys) {
                    shapes.add(shapes.last().appended(key!!, dev.mooner.neonjs.runtime.Attr.ALL)?.takeIf { it.cacheable } ?: break)
                }
                if (new == null || code.t2FailedAt(pc) || shapes.size - 1 != new.count { it !in keys } || keys.size + shapes.size - 1 > MadeObjects.MAX_FIELDS) {
                    unknownFields(o)
                    return false
                }
                // (what it checks of the object is so: only this code writes it)
                val exit = state(pc)
                val values = if (copy != null) spreadValues(at, copy) else arrayOf(pop())
                var next = 1
                for ((k, key) in new.withIndex()) {
                    val slot = keys.indexOf(key)
                    val shape = g.dataIndex(shapes[next - 1])
                    val i = if (slot >= 0) Inst(JsIr.STORE_SLOT, arrayOf(o, values[k]), shape, slot, -1, pc, stmt)
                    else Inst(JsIr.ADD_SLOT, arrayOf(o, values[k]), shape, g.dataIndex(shapes[next++]), -1, pc, stmt).also { keys.add(key) }
                    if (k == 0) i.state = exit
                    add(cur, i)
                }
                madeShapes[o] = shapes.last()
                return true
            }
        }

        /**
         * ITER_STEP (-- value; to its target where the iterator is done) of an iterator whose `next` is a function of the
         * program, with that built in place. Each of its returns goes on by itself: where it gives an object literal, `done`
         * and `value` are what that was made of, and it need not be made (MadeObjects); else ITER_RESULT_STEP reads them.
         * Of an exit in the function the interpreter goes on with the step (Deopt.finishCall).
         */
        private fun iterNext(at: At): Boolean {
            with(at) {
                if (!speculate || !exits || code.t2FailedAt(pc)) return false
                val target = jcode.callFeedback?.getOrNull(pc)?.takeIf { it.count >= Inlining.MIN_COUNT }?.target ?: return false
                if (!inlines(target, false)) return false
                val rec = regs[a]!!
                val before = state(pc)
                fun of(op: Int) = add(cur, Inst(op, arrayOf(rec), 0, 0, 0, pc, stmt)).also { it.hasResult = true }
                val fn = of(JsIr.ITER_FUNCTION)
                stack.add(of(JsIr.ITER_OBJECT))
                val end = inline(cur, target, pc, 0, stmt, regs, stack, accessor = fn, given = before)
                val result = stack.removeAt(stack.size - 1)
                val calleeSite = end.insts[0].callee
                fun block() = newBlock(pc, site).also { it.handler = end.handler }
                // where the function returned, each with its result, before the blocks that only merge them
                class Return(val from: Block, val to: Block, val value: Value)
                val found = ArrayList<Return>()
                val merging = arrayListOf(end)
                fun find(to: Block, r: Value) {
                    for ((k, from) in to.preds.withIndex()) {
                        val x = if (r is Phi && r.block === to) r.inputs[k] else r
                        if (x is Phi && x.block === from && from.insts.size == 1 && from.term.op == Ir.GOTO && merging.size < MAX_RETURNS) {
                            merging.add(from)
                            find(from, x)
                        } else found.add(Return(from, to, x))
                    }
                }
                find(end, result)
                val returns = if (found.size !in 1..MAX_RETURNS || found.any { r -> r.from.term.targets.count { it === r.to } != 1 }) listOf(end to result) else {
                    for (m in merging) {
                        m.preds.clear()
                        m.phis.clear()
                    }
                    found.map { r ->
                        val b = block()
                        r.from.term.let { t -> t.targets = t.targets.map { if (it === r.to) b else it } }
                        b.preds.add(r.from)
                        add(b, Inst(Ir.INLINE_EXIT, NO_VALUES, 0, 0, 0, pc, stmt)).callee = calleeSite
                        b to r.value
                    }
                }
                // the steps that gave a value, and those that ended the loop
                val more = block()
                val ended = block()
                val value = Phi(more)
                more.phis.add(value)
                fun branch(b: Block, on: Value, op: Int, v: Value) {
                    val (yes, no) = block() to block()
                    add(b, Inst(Ir.BRANCH, arrayOf(on), op, 0, 0, pc, stmt)).targets = listOf(yes, no)
                    yes.preds.add(b)
                    no.preds.add(b)
                    goto(yes, ended)
                    ended.preds.add(yes)
                    goto(no, more)
                    more.preds.add(no)
                    value.inputs.add(v)
                }
                for ((b, r) in returns) {
                    val made = b.preds.singleOrNull()?.let { iterResult(it, r) }
                    val done = made?.first
                    if (made == null) {
                        val v = add(b, Inst(Op.ITER_RESULT_STEP, arrayOf(rec, r), a, bb, 0, pc, stmt)).also { it.hasResult = true }
                        branch(b, v, Op.ITER_STEP, v)
                    } else if (done !is Const) branch(b, done!!, Op.JUMP_IF_TRUE, made.second)
                    else {
                        val to = if (dev.mooner.neonjs.runtime.Ops.toBoolean(done.value)) ended else more
                        goto(b, to)
                        to.preds.add(b)
                        if (to === more) value.inputs.add(made.second)
                    }
                }
                val last = blockAt[bb]!!
                val next = blockAt[pc + len]!!
                edgeOut[b] = last to Array(nregs + stack.size) { if (it < nregs) regs[it]!! else stack[it - nregs] }
                stack.add(if (more.preds.isEmpty()) dead() else value)
                if (more.preds.isEmpty() || ended.preds.isEmpty()) {
                    // (it never ends, or never goes on: a branch whose way is known, which foldBranches takes out)
                    cur = if (more.preds.isEmpty()) ended else more
                    if (cur === ended) more.phis.clear()
                    end()
                    add(cur, Inst(Ir.BRANCH, arrayOf(Const(cur === ended)), Op.JUMP_IF_TRUE, 0, 0, pc, stmt)).targets = listOf(last, next)
                } else {
                    cur = more
                    end()
                    goto(more, next)
                    goto(ended, last)
                    edgeFrom[b] = last to ended
                }
                return true
            }
        }

        /**
         * `done` and `value` of [r] where that is an object literal made last before block [from] ends, with nothing after
         * it but returns (of a function `next` calls to make it, too); else null.
         */
        private fun iterResult(from: Block, r: Value): Pair<Value, Value>? {
            if (r !is Inst || r.op != JsIr.NEW_INSTANCE) return null
            val keys = literalKeys[r] ?: return null
            val slots = ArrayList<Value>()
            var b = from
            while (true) {
                for (i in b.insts.asReversed()) when {
                    i === r -> break
                    i.op == Ir.GOTO || i.op == Ir.INLINE_EXIT || i.op == Ir.STRESS_EXIT -> {}
                    i.op == JsIr.ADD_SLOT && i.inputs[0] === r -> slots.add(0, i.inputs[1])
                    else -> return null
                }
                if (b === r.block) break
                b = b.preds.singleOrNull() ?: return null
            }
            val done = keys.indexOf("done")
            val value = keys.indexOf("value")
            if (done !in slots.indices) return null
            val d = slots[done]
            // (of a step that ends the loop `value` is not read)
            if (value < 0) return if (d is Const && dev.mooner.neonjs.runtime.Ops.toBoolean(d.value)) d to dead() else null
            return if (value in slots.indices) d to slots[value] else null
        }

        private fun accessor(at: At, kind: Int): Boolean {
            with(at) {
                if (!exits || code.t2FailedAt(pc)) return false
                if (stack.size < (if (kind == PropCache.GETTER) 1 else 2)) return false
                val e = monomorphic(code, pc, code.constants[a], kind, stack[stack.size - (if (kind == PropCache.GETTER) 1 else 2)]) ?: return false
                val target = e.target ?: return false
                val n = if (kind == PropCache.GETTER) 1 else 2
                if (!inlines(target, false) || stack.size < n) return false
                val load = add(cur, loadSlot(at, stack[stack.size - n], e)).also { it.hasResult = true }
                val fn = add(cur, Inst(JsIr.ACCESSOR, arrayOf(load), if (kind == PropCache.GETTER) 0 else 1, 0, 0, pc, stmt)).also { it.hasResult = true }
                cur = inline(cur, target, pc, n - 1, stmt, regs, stack, accessor = fn)
                return true
            }
        }

        /**
         * The LOAD_SLOT of entry [e] of a property cache read of [obj], to be added, its checks leaving before the
         * instruction. Of an object made here, a prototype's slot is read from the prototype itself, the same for all
         * the objects made with it: read and checked once.
         */
        private fun loadSlot(at: At, obj: Value, e: PropIC): Inst {
            with(at) {
                val chain = e.chain?.takeIf { it.isNotEmpty() }
                if (chain == null || obj !is Inst || obj.op != JsIr.NEW_INSTANCE)
                    return before(Inst(JsIr.LOAD_SLOT, arrayOf(obj), g.dataIndex(e.shape), e.slot, if (chain == null) -1 else g.dataIndex(chain), pc, stmt))
                add(cur, before(Inst(JsIr.CHECK_SHAPE, arrayOf(obj), g.dataIndex(e.shape), 0, 0, pc, stmt)))
                return before(Inst(JsIr.LOAD_SLOT, arrayOf(obj.inputs[0]), g.dataIndex(chain[0]), e.slot,
                    if (chain.size == 1) -1 else shapesIndex(chain.copyOfRange(1, chain.size)), pc, stmt))
            }
        }

        /**
         * GET_PROP (obj -- value) of a data property, or PUT_PROP (obj v -- v) of an own one, where the cache saw objects of
         * several shapes, each looked for in turn; where an exit was taken there before (or a check of the value failed),
         * with the helper for all others.
         */
        private fun slotCases(at: At): Boolean {
            with(at) {
                val site = code.constants[a] as? PropSite ?: return false
                val failed = code.t2FailedAt(pc) || !exits
                if (!speculate || site.fills > PropCache.MAX_POLY) return false
                val first = site.entry ?: return false
                val seen = generateSequence(first) { it.link }.toList()
                val store = op == Op.PUT_PROP
                if (seen.size < (if (failed) 1 else 2) || seen.any { e ->
                        e.kind != (if (store) PropCache.STORE else PropCache.DATA) || !e.shape.cacheable || e.shape.ownerClass === CharSequence::class.java ||
                            e.shape.ownerClass === java.lang.Double::class.java ||
                            JsIr.lazySlot(e.chain?.lastOrNull() ?: e.shape, e.slot)
                    }) return false
                val cases = JsIr.SlotCases(IntArray(seen.size) { g.dataIndex(seen[it].shape) },
                    IntArray(seen.size) { k -> seen[k].chain?.takeIf { it.isNotEmpty() }?.let { shapesIndex(it) } ?: -1 },
                    IntArray(seen.size) { seen[it].slot }, a)
                val v = if (store) stack.last() else null
                g.rely(code, pc, PropGrounds(site, first))
                val i = Inst(if (store) JsIr.STORE_SLOTS else JsIr.LOAD_SLOTS, if (v != null) arrayOf(stack[stack.size - 2], v) else arrayOf(stack.last()),
                    g.dataIndex(cases), if (failed) 1 else 0, 0, pc, stmt)
                if (!failed) before(i)
                pop()
                if (store) pop()
                add(cur, i).hasResult = !store
                stack.add(v ?: i)
                return true
            }
        }

        /** PUT_PROP (obj v -- v), through what its site's cache saw. */
        private fun putProp(at: At) {
            with(at) {
                if (putSlot(at, code.constants[a], 2) || setter(at) || slotCases(at)) return
                val v = pop()
                inst(op, arrayOf(pop(), v), result = true)
            }
        }

        private var globalObject: Inst? = null

        /**
         * What the cache of the global variable's site at [at] holds, to speculate on; null where that failed before, or the
         * program went on declaring others: each is another shape of the global object, and fails every site's in turn.
         */
        private fun globalAt(at: At): GlobalIC? {
            val site = code.constants[at.a] as? GlobalSite ?: return null
            if (code.t2FailedAt(at.pc) || (g.code.t2Failed?.moved ?: 0) >= Failures.MOST_MOVED) return null
            return site.cache?.also { g.rely(code, at.pc, GlobalGrounds(site, it)) }
        }

        /** What holds the global variable of cache entry [ic]: its binding, or the global object, where no lexical variable hides it. */
        private fun globalHolder(at: At, ic: GlobalIC): Inst {
            with(at) {
                if (ic.shape == null) return add(cur, before(Inst(JsIr.GLOBAL_BINDING, NO_VALUES, g.dataIndex(ic.token), ic.index, 0, pc, stmt))).also { it.hasResult = true }
                add(cur, before(Inst(JsIr.CHECK_EPOCH, NO_VALUES, ic.epoch, 0, 0, pc, stmt)))
                // (one for the accesses of a block: what is read and written through one value is seen to be one slot)
                globalObject?.let { if (it.block === cur) return it }
                return add(cur, Inst(JsIr.GLOBAL_OBJECT, NO_VALUES, 0, 0, 0, pc, stmt)).also { it.hasResult = true; globalObject = it }
            }
        }

        /** A global constant whose value the cache holds: that value, while the environment is the one it saw ([binding], which checks it). */
        private fun At.globalValue(ic: GlobalIC, binding: Inst): Boolean {
            stack.add(Const(ic.value ?: return false))
            binding.relied = true
            return true
        }

        /** STORE_GLOBAL (v --) of a variable the site's cache saw, which can be written; else as the instruction. */
        private fun storeGlobal(at: At) {
            with(at) {
                val ic = if (speculate && exits) globalAt(at) else null
                if (ic == null || (if (ic.shape == null) ic.constant else JsIr.lazySlot(ic.shape, ic.slot))) return generic(at)
                val to = globalHolder(at, ic)
                add(cur, before(
                    if (ic.shape == null) Inst(JsIr.STORE_GLOBAL_LEX, arrayOf(to, stack.last()), g.dataIndex(ic.token), ic.index, 0, pc, stmt)
                    else Inst(JsIr.STORE_SLOT, arrayOf(to, stack.last()), g.dataIndex(ic.shape), ic.slot, -1, pc, stmt)))
                pop()
            }
        }

        /**
         * The write of property site [site] by the instruction with [n] operands, the object first and the value last (which
         * is its result): in place where the cache saw one layout, of a property to write or to add; false: not so.
         */
        private fun putSlot(at: At, site: Any?, n: Int): Boolean {
            with(at) {
                val obj = stack.getOrNull(stack.size - n)
                if (obj == null || code.t2FailedAt(pc)) return false
                val ic = monomorphic(code, pc, site, PropCache.STORE, obj)
                if (ic != null) {
                    // a writable own data property of the shape the cache saw
                    if (JsIr.lazySlot(ic.shape, ic.slot)) return false
                    add(cur, before(Inst(JsIr.STORE_SLOT, arrayOf(obj, stack.last()), g.dataIndex(ic.shape), ic.slot, -1, pc, stmt)))
                } else {
                    // a new own property, through the transition the cache saw
                    val add = monomorphic(code, pc, site, PropCache.ADD, obj) ?: return false
                    var chain = add.chain
                    if (chain != null && obj is Inst && obj.op == JsIr.NEW_INSTANCE) {
                        // (an object made here: its prototypes checked by themselves, once for all such)
                        add(cur, before(Inst(JsIr.CHECK_CHAIN, arrayOf(obj.inputs[0]), shapesIndex(chain), 0, 0, pc, stmt)))
                        chain = null
                    }
                    add(cur, before(Inst(JsIr.ADD_SLOT, arrayOf(obj, stack.last()),
                        g.dataIndex(add.shape), g.dataIndex(add.next), if (chain == null) -1 else g.dataIndex(chain), pc, stmt)))
                    if (obj in madeShapes) madeShapes[obj] = add.next!!
                }
                val v = pop()
                repeat(n - 1) { pop() }
                stack.add(v)
                return true
            }
        }

        /**
         * GET_ELEM (obj key -- value) or PUT_ELEM (obj key v -- v) where the key always was one symbol or string
         * ([KeyedSite]): a read or write of the property it names, behind a check that it is that one; false: not so.
         */
        private fun keyed(at: At): Boolean {
            with(at) {
                val s = jcode.profile?.keyed?.get(pc) ?: return false
                val n = if (op == Op.PUT_ELEM) 3 else 2
                if (!speculate || !exits || s === KeyedSite.SEVERAL || code.t2FailedAt(pc) || stack.size < n) return false
                val obj = stack[stack.size - n]
                val load = if (op == Op.GET_ELEM) monomorphic(code, pc, s.site, PropCache.DATA, obj) ?: return false else null
                val put = if (load != null) null else monomorphic(code, pc, s.site, PropCache.STORE, obj) ?: monomorphic(code, pc, s.site, PropCache.ADD, obj) ?: return false
                if (put != null && put.kind == PropCache.STORE && JsIr.lazySlot(put.shape, put.slot)) return false
                val key = stack[stack.size - n + 1]
                if (key !is Const || key.value !== s.key) add(cur, before(Inst(JsIr.CHECK_IS, arrayOf(key), g.dataIndex(s.key), 0, 0, pc, stmt)))
                if (load == null) return putSlot(at, s.site, n)
                val v = loadSlot(at, obj, load)
                pop()
                pop()
                add(cur, v).hasResult = true
                stack.add(v)
                return true
            }
        }

        /** LOAD_ENV and LOAD_ENV_TDZ, a variable's value; CHECK_ENV_TDZ, that it is initialized. */
        private fun envLoad(at: At) {
            with(at) {
                val checked = op != Op.LOAD_ENV
                val inputs = env(at).let { if (it == null) NO_VALUES else arrayOf(it) }
                if (checked && (!speculate || !exits || code.t2FailedAt(pc))) {
                    inst(op, inputs, result = op != Op.CHECK_ENV_TDZ)
                    return
                }
                val constant = op != Op.CHECK_ENV_TDZ && jcode.constantPcs?.get(pc) == true
                val load = Inst(JsIr.ENV_LOAD, inputs, a, bb,
                    (if (constant) JsIr.ENV_CONSTANT else 0) or (if (checked) JsIr.ENV_CHECKED else 0), pc, stmt)
                if (checked) before(load)
                add(cur, load).hasResult = true
                if (op != Op.CHECK_ENV_TDZ) stack.add(load)
            }
        }

        /**
         * What enters or leaves a scope, writes a variable or makes a function: with the environment a value of the graph
         * ([env]), an input; else as the instruction, which takes the frame's.
         */
        private fun inEnv(at: At) {
            with(at) {
                val e = env(at)
                val given = if (e == null) NO_VALUES else arrayOf(e)
                if (envReg >= 0) when (op) {
                    Op.PUSH_SCOPE, Op.COPY_SCOPE, Op.POP_SCOPE -> {
                        val to = if (op == Op.PUSH_SCOPE) JsIr.NEW_ENV else if (op == Op.COPY_SCOPE) JsIr.COPY_ENV else JsIr.ENV_PARENT
                        regs[envReg] = add(cur, Inst(to, given, a, 0, 0, pc, stmt).also { it.hasResult = true })
                        return home(envReg)
                    }
                    Op.GET_ENV -> {
                        stack.add(e!!)
                        return
                    }
                    Op.SET_ENV -> {
                        regs[envReg] = pop()
                        return home(envReg)
                    }
                }
                // (a `try` keeps the environment for its handler: with no scope entered, that is the one there all along)
                if (envReg < 0 && !changesEnv) {
                    if (op == Op.SET_ENV) {
                        pop()
                        return
                    }
                    if (op == Op.GET_ENV && e != null) {
                        stack.add(e)
                        return
                    }
                }
                when (op) {
                    Op.STORE_ENV -> inst(op, arrayOf(pop(), *given), result = false)
                    Op.LOAD_IMPORT -> inst(op, given, result = true)
                    Op.MAKE_METHOD -> inst(op, arrayOf(regs[bb]!!, *given), result = true)
                    // (an arrow function takes `this`, which an inlined body has of its call)
                    Op.MAKE_CLOSURE -> inst(op, site.let { s -> if (s != null && Environments.arrow(jcode, a)) arrayOf(e!!, s.thisValue) else given }, result = true)
                    Op.MAKE_CLASS -> {
                        // ([heritage] [name] -- proto ctor): the helper's pair, then each value of it
                        val n = (if (bb and 1 != 0) 1 else 0) + (if (bb and 2 != 0) 1 else 0)
                        if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
                        val inputs = Array(n) { stack[stack.size - n + it] }
                        repeat(n) { stack.removeAt(stack.size - 1) }
                        val pair = add(cur, Inst(op, arrayOf(*inputs, *given), a, bb, c, pc, stmt).also { it.hasResult = true })
                        for (k in 0..1) stack.add(add(cur, Inst(JsIr.PART, arrayOf<Value>(pair), k, 0, 0, pc, stmt).also { it.hasResult = true }))
                    }
                    else -> generic(at)
                }
            }
        }

        /** SEQ, SNE, EQ, NE. */
        private fun equality(at: At) {
            with(at) {
                // `typeof v === "name"` (either order; == is === of two strings): one test of v, the TYPEOF left
                // without a use
                if (stack.size < 2) throw JitBailout("operand stack underflow at $pc")
                val l = stack[stack.size - 2]
                val r = stack[stack.size - 1]
                // (one a call compiled inlined gave a variable is what the variable holds: where the interpreter enters a loop
                // since, it may hold another)
                fun typeOfNamed(x: Value, name: Value) = (x as? Inst)?.takeIf { t ->
                    t.op == Op.TYPEOF && name is Const && name.value is String && (t.block!!.site === site || regs.none { it === t })
                }
                fun nullish(v: Value) = v is Const && (v.value === dev.mooner.neonjs.runtime.Undefined || v.value === Null)
                if (l in sometimes && nullish(r)) asked.add(l) else if (r in sometimes && nullish(l)) asked.add(r)
                val t = typeOfNamed(l, r) ?: typeOfNamed(r, l)
                val type = if (t == null) -1 else JsIr.typeCode(((if (t === l) r else l) as Const).value as String)
                repeat(2) { stack.removeAt(stack.size - 1) }
                if (type >= 0) {
                    val neg = if (op == Op.SNE || op == Op.NE) 1 else 0
                    stack.add(add(cur, Inst(JsIr.TYPEOF_IS, arrayOf(t!!.inputs[0]), type, neg, 0, pc, stmt).also { it.hasResult = true }))
                } else inst(op, arrayOf(l, r), result = true)
            }
        }

        // -------------------------------------------------------------- inlined calls

        /**
         * The host member (a HostMember) the GET_PROP at [pc] of site constant [k] read last, where the site saw host
         * objects only; else null.
         */
        private fun hostMemberAt(pc: Int, k: Int): Any? {
            if (!speculate || code.t2FailedAt(pc)) return null
            val s = code.constants[k] as? PropSite ?: return null
            if (s.entry != null) return null
            return dev.mooner.neonjs.interop.HostInvokers.memberOf(s.aux)
        }

        /** The code block to compile the CALL at [pc] (or, [construct], the NEW) inlined with, or null. */
        private fun inlineTarget(pc: Int, construct: Boolean = false): CodeBlock? {
            // (where a call made there was another function before, CodeBlock.t2Failed, the call is made as a call when
            // it is another again: inline)
            val target = (if (jcode.callFeedback == null) (if (construct) null else jcode.callHint(pc))
            else feedback(pc)?.takeIf { it.count >= Inlining.MIN_COUNT }?.target) ?: return null
            return if (inlines(target, construct)) target else null
        }

        /**
         * The code blocks to compile the CALL at [pc] inlined with where it called several functions, no more than the
         * feedback holds and all small: each in place behind a test of its own. Null where that is not so.
         */
        private fun inlineTargets(pc: Int, tail: Boolean): List<CodeBlock>? {
            if (!speculate || jcode.callFeedback == null) return null
            val fb = feedback(pc) ?: return null
            val all = fb.targets?.filterNotNull() ?: return null
            if (fb.more || fb.intrinsic != 0 || all.size < 2 || fb.changes!!.sum() < Inlining.MIN_COUNT) return null
            if (inlined + all.sumOf { it.code.size } > INLINE_BUDGET) return null
            if (all.any { it.code.size > MAX_SHARED_CODE || !inlines(it, false) || tail && DirectCalls.tailCalls(it) }) return null
            return all.indices.sortedByDescending { fb.changes!![it] }.map { all[it] }
        }

        /** Whether [target]'s body may be built inside [depth] inlined calls: a small one deeper than others ([SMALL_CODE]). */
        private fun roomInside(depth: Int, target: CodeBlock): Boolean =
            depth < maxInlineDepth || maxInlineDepth > 0 && depth < InlinePlace.MOST && target.code.size <= SMALL_CODE

        /** Whether a call (or, [construct], a construction) of [target] here may be compiled inlined. */
        private fun inlines(target: CodeBlock, construct: Boolean): Boolean {
            // (a builtin's bytecode around a callback is no call that counts)
            val depth = generateSequence(site) { it.parent }.count { !it.hosted }
            if (!roomInside(depth, target)) return false
            // (helpers read the strictness of the innermost call the frame records, JitRt.strict: a body that runs one is
            // not quiet, QuietInlines, and records its call)
            if (if (construct) !(Inlining.constructible(target, MAX_CALLEE_CODE) || Inlining.constructibleDerived(target, MAX_CALLEE_CODE))
                else !Inlining.eligibleInTier(target, MAX_CALLEE_CODE)) return false
            // recursion is inlined once, at the function compiled (as the baseline does): further copies only grow it
            if (depth > 0) {
                if (target === cb) return false
                var s = site
                while (s != null) {
                    if (s.code === target) return false
                    s = s.parent
                }
            }
            if (inlined + target.code.size > INLINE_BUDGET) return false
            // (its arguments are here, not in a frame: only where nothing asks for the object)
            if (Inlining.readsArguments(target) && (!speculate || !exits || !argumentsKnown(target))) return false
            return true
        }

        /** The builtin (MathIntrinsic, Direct) the CALL (or, [construct], the NEW) at [pc] with [argc] arguments always called, or 0. */
        private fun intrinsicAt(pc: Int, argc: Int, construct: Boolean = false): Int {
            if (!speculate || code.t2FailedAt(pc)) return 0
            val id = feedback(pc)?.intrinsic ?: return 0
            return when {
                id <= 0 || MathIntrinsic.callsThis(id) -> 0
                !(if (construct) Direct.constructs(id) else Direct.calls(id)) -> 0
                id >= Direct.FIRST || id == MathIntrinsic.NUMBER_TO_STRING && argc == 0 -> id
                // (Math.max of more than two is of two, and that and the next; as many as a list spread in place has)
                (id == MathIntrinsic.MIN || id == MathIntrinsic.MAX) && argc in 2..MAX_SPREAD -> id
                else -> if (MathIntrinsic.arity(id) == argc) id else 0
            }
        }

        /**
         * The CALL at [pc] of [argc] arguments (or, [construct], the NEW) with [target]'s body built in place, from block
         * [cur], with the caller's [regs] and [stack] (the call's operands on top, its result there after). Returns the
         * block where the body's returns meet, where the caller goes on. With [hosted], [target] is a builtin's
         * bytecode, and [hosted] its function, checked already: the function called is the builtin ([hostedCall]). With
         * [accessor], the instruction is a property's read or write and [accessor] the getter or setter ([accessor]).
         * [given] is the state before the instruction where it had other operands (At.given), [shownAt] where the caller is
         * while the body runs, for a trace of the stack.
         */
        private fun inline(cur: Block, target: CodeBlock, pc: Int, argc: Int, stmt: Int, regs: Array<Value?>, stack: ArrayList<Value>,
                           construct: Boolean = false, hosted: Value? = null, accessor: Value? = null, given: FrameState? = null,
                           shownAt: Int = pc, rest: List<CodeBlock> = emptyList(), listed: Boolean = false): Block {
            // (fn, this, args) or (fn, args), or an accessor's (this, args)
            val n = if (construct || accessor != null) argc + 1 else argc + 2
            if (stack.size < n) throw JitBailout("operand stack underflow at $pc")
            inlined += target.code.size
            T2.inlinedCalls.incrementAndGet()
            val ops = ArrayList(stack.subList(stack.size - n, stack.size))
            if (accessor != null) ops.add(0, accessor)
            val fn = hosted ?: ops[0]
            // where the guard failed before (CodeBlock.t2Failed: a callback site that gets several functions), another
            // function is called as a call, on a branch of its own; elsewhere the guard leaves before the call, which the
            // interpreter then makes. A parameter never assigned is the same all through a loop: its site is built so
            // tentatively, the guard's state kept (Unswitch copies the loop on the test, or makes it a guard)
            // (or one of [rest], tested for there)
            val known = exits && !code.t2FailedAt(pc)
            val polymorphic = hosted == null && accessor == null && (!known || rest.isNotEmpty())
            // (with [listed], the arguments are those the function called reads: no other is called with them)
            val tentative = !polymorphic && !listed && hosted == null && unswitch && speculate && site == null && unassignedParams.any { regs[it] === fn }
            var start = cur
            var other: Block? = null
            // (the state the guard leaves to, where there is one: what else is checked before the body does too)
            var guarded: FrameState? = null
            var tested: FrameState? = null
            if (polymorphic || tentative) {
                val test = add(cur, Inst(Ir.IS_CLOSURE, arrayOf(fn), g.dataIndex(target), if (tentative) 1 else 0, 0, pc, stmt).also { it.hasResult = true })
                if (tentative) tested = given ?: FrameState(pc, Array(nregs + stack.size) { if (it < nregs) regAt(pc, it, regs[it]!!) else stack[it - nregs] }, site)
                test.state = tested
                if (polymorphic && known) tested = given ?: FrameState(pc, Array(nregs + stack.size) { if (it < nregs) regAt(pc, it, regs[it]!!) else stack[it - nregs] }, site)
                start = newBlock(pc, site).also { it.handler = cur.handler }
                other = newBlock(pc, site).also { it.handler = cur.handler }
                add(cur, Inst(Ir.BRANCH, arrayOf(test), Op.JUMP_IF_FALSE, 0, 0, pc, stmt)).targets = listOf(other, start)
                start.preds.add(cur)
                other.preds.add(cur)
            } else if (hosted == null) {
                val guard = add(cur, Inst(Ir.CHECK_CLOSURE, arrayOf(fn), g.dataIndex(target), 0, 0, pc, stmt))
                guarded = given ?: FrameState(pc, Array(nregs + stack.size) { if (it < nregs) regAt(pc, it, regs[it]!!) else stack[it - nregs] }, site)
                guard.state = guarded
            }
            // parameters that only ever received numbers are taken as such, as at the start of the function ([entry]), with
            // an exit before the call: the values of a slot or an array are of no kind known here
            val taken = Array(argc) { ops[ops.size - argc + it] }
            val params = (target as CodeBlock).profile?.params
            val before = guarded ?: tested
            if (speculate && before != null && params != null && !target.t2FailedAt(target.code.size)) for (k in 0 until minOf(argc, params.size)) {
                val v = taken[k]
                if (v is Inst && !JsIr.likelyNumber(v)) numberCheck(params[k].toInt() and 0xFF)?.let { op ->
                    val check = add(start, Inst(op, arrayOf(v), 0, 0, 0, -1, stmt))
                    check.hasResult = true
                    check.origin = target
                    check.state = before
                    taken[k] = check
                }
            }
            repeat(n) { stack.removeAt(stack.size - 1) }
            // (a setter: the value assigned, whatever it returns)
            if (accessor != null && argc == 1) stack.add(ops[2])
            // (where the caller goes on after the call: what is live at the call is)
            val callerState = FrameState(pc, Array(nregs + stack.size) { if (it < nregs) regAt(pc, it, regs[it]!!) else stack[it - nregs] }, site)
            // a construction's `this`, made before the body is entered (as Interpreter.constructClosure makes it)
            // (a derived class's `this` is its super()'s, in a register of the body: SITE_DERIVED)
            val derivedCtor = construct && target.flags and CodeBlock.DERIVED != 0
            val made = if (!construct || derivedCtor) null else newInstance(start, fn, null, target, target, guarded, pc, stmt)
            val enter = add(start, Inst(Ir.INLINE_ENTER, arrayOf(fn), shownAt, 0, 0, pc, stmt))
            val env = add(start, Inst(JsIr.CLOSURE_ENV, arrayOf(fn), 0, 0, 0, pc, stmt).also { it.hasResult = true })
            val thisValue = if (made != null) made else if (hosted != null) ops[1] else if (!construct && readsThis(target)) {
                // (strict code's is what it is called with)
                if (target.flags and (CodeBlock.STRICT or CodeBlock.ARROW) == CodeBlock.STRICT) ops[1]
                else add(start, Inst(JsIr.INLINE_THIS, arrayOf(fn, ops[1]), if (target.flags and CodeBlock.ARROW != 0) 1 else 0, 0, 0, pc, stmt).also { it.hasResult = true })
            } else dead()
            val args = Array(argc) { ops[ops.size - argc + it] }
            val calleeSite = InlineSite(site, target, pc, callerState, jsFrame(fn, thisValue, args, env),
                if (!construct) (if (shownAt != pc) SITE_TAIL else 0) else if (derivedCtor) SITE_CONSTRUCT or SITE_DERIVED else SITE_CONSTRUCT)
            enter.callee = calleeSite
            g.dataIndex(target.constants)
            val body = JsBody(target, calleeSite, cur.handler)
            // where the body's returns meet (and the call ends), then, with a call made as a call, where both meet
            val end = newBlock(pc, site)
            end.handler = cur.handler
            body.join = end
            body.build(start, body.entered(taken, env))
            var result: Value = when (body.returned.size) {
                0 -> dead() // it never returns: the block is not reached
                1 -> body.returned[0]
                else -> Phi(end).also { p -> end.phis.add(p); p.inputs.addAll(body.returned) }
            }
            add(end, Inst(Ir.INLINE_EXIT, NO_VALUES, 0, 0, 0, pc, stmt)).callee = calleeSite
            // a derived constructor's result, checked where the construction is, the body left (its errors are the
            // caller's, as Interpreter.constructClosure's): not needed where every return gave the object super() made
            if (derivedCtor && body.returned.any { !JsIr.constructed(it) }) {
                result = add(end, Inst(JsIr.DERIVED_RESULT, arrayOf(result), 0, 0, 0, pc, stmt).also { it.hasResult = true })
            }
            if (other == null) {
                if (accessor == null || argc == 0) stack.add(result)
                return end
            }
            val called: Value
            if (rest.isNotEmpty()) {
                val s = ArrayList(stack)
                s.addAll(ops)
                other = inline(other, rest[0], pc, argc, stmt, regs, s, given = given, shownAt = shownAt, rest = rest.drop(1))
                called = s.last()
            } else {
                if (pc == through) callable(other, fn, pc, stmt)
                // (a tail call of the function compiled stays one: its frame does not wait for it)
                val tail = !construct && site == null && bc[pc] == Op.TAIL_CALL && pc != through
                val flags = if (construct || tail) 0 else (if (shownAt != pc) JsIr.CALL_TAIL else 0) or (if (pc == through) JsIr.CALL_THROUGH else 0)
                called = add(other, Inst(if (construct) Op.NEW else if (tail) Op.TAIL_CALL else Op.CALL, ops.toTypedArray(), argc, flags, 0, pc, stmt).also { it.hasResult = true })
            }
            val join = newBlock(pc, site)
            join.handler = cur.handler
            if (body.returned.isNotEmpty()) {
                goto(end, join)
                join.preds.add(end)
            }
            goto(other, join)
            join.preds.add(other)
            stack.add(if (join.preds.size == 1) called else Phi(join).also { p -> join.phis.add(p); p.inputs.add(result); p.inputs.add(called) })
            return join
        }
    }


    /**
     * The check that makes a value of profile kinds [bits] (ValueProfile) a number: CHECK_INT32 when it was always an
     * int32, CHECK_NUMBER when always a number, null when something else was seen or nothing was.
     */
    private fun numberCheck(bits: Int): Int? = when {
        bits == 0 || bits and (ValueProfile.INT or ValueProfile.DOUBLE).inv() != 0 -> null
        bits == ValueProfile.INT && ints -> JsIr.CHECK_INT32
        else -> JsIr.CHECK_NUMBER
    }

    /**
     * The shape each object made in place (JsIr.NEW_INSTANCE) was last given, as the bodies are built: which of a site's
     * entries is its (a parent class's constructor, whose site sees each subclass's objects). What the code relies on is
     * checked all the same: a property added on one way only makes this another object's.
     */
    private val madeShapes = HashMap<Value, dev.mooner.neonjs.runtime.Shape>()

    /** Values that were numbers or, sometimes, undefined or null, with the check for the numbers ([numberCheck]). */
    private val sometimes = HashMap<Value, Int>()
    /** Those of [sometimes] that the program tested for being undefined, null or falsy, where the code was built so far. */
    private val asked = HashSet<Value>()

    /** The keys of the object literals among them, in order: what each was given last where it is made. */
    private val literalKeys = HashMap<Value, Array<Any>>()

    /** The keys of the literals that start with a spread, in the order of their slots, as they are built. */
    private val spreadKeys = HashMap<Value, MutableList<Any?>>()

    /** The index of [shapes] in the code's data, one for all arrays of the same. */
    private fun shapesIndex(shapes: Array<*>): Int {
        val k = g.data.indexOfFirst { it is Array<*> && it.isArrayOf<dev.mooner.neonjs.runtime.Shape>() && it.contentEquals(shapes) }
        return if (k >= 0) k else g.dataIndex(shapes)
    }

    /**
     * The entry of property site [site] (a PropSite) when it is monomorphic, or that for [obj]'s shape where that is known
     * ([madeShapes]), with the one [kind] the optimizing tier
     * compiles: an own or inherited data property to read (DATA), a writable own data property to write (STORE), a new
     * own property to add (ADD). What is made of it at [pc] of [code] is made on what the cache holds (Graph.rely).
     */
    private fun monomorphic(code: dev.mooner.neonjs.compiler.CodeUnit, pc: Int, site: Any?, kind: Int, obj: Value? = null): PropIC? {
        if (!speculate || site !is PropSite) return null
        var e = site.entry ?: return null
        val shape = madeShapes[obj]
        // (the last of two, where the first failed: PropGrounds)
        if (shape == null && e.link != null && e.link!!.link == null && code.t2Failed?.hasMoved(pc) == true) e = e.withLink(null)
        g.rely(code, pc, PropGrounds(site, e))
        if (shape != null) {
            while (e.shape !== shape) e = e.link ?: return null
            return if (e.kind == kind && shape.cacheable) e else null
        }
        // (a string's, a number's or a symbol's entry: Realm.stringShape, numberShape, symbolShape, for receivers that are no objects)
        if (e.link != null || e.kind != kind || !e.shape.cacheable || e.shape.ownerClass === CharSequence::class.java ||
            e.shape.ownerClass === java.lang.Double::class.java || e.shape.ownerClass === dev.mooner.neonjs.runtime.JSSymbol::class.java) return null
        if (kind == PropCache.STORE && e.chain != null) return null
        return e
    }

    /** The registers of parameters the function never assigns (no STORE_REG there): the same value all through it. */
    private val unassignedParams: IntArray by lazy {
        val stored = HashSet<Int>()
        val code = cb.code
        var pc = 0
        while (pc < code.size) {
            if (code[pc] == Op.STORE_REG) stored.add(code[pc + 1])
            pc += Op.length(code, pc)
        }
        (cb.paramRegs ?: IntArray(0)).filter { it >= 0 && it !in stored }.toIntArray()
    }

    private fun readsThis(target: CodeBlock): Boolean {
        val code = target.code
        var pc = 0
        while (pc < code.size) {
            if (code[pc] == Op.LOAD_THIS || code[pc] == Op.MAKE_CLOSURE && Environments.arrow(target, code[pc + 1])) return true
            pc += Op.length(code, pc)
        }
        return false
    }
    companion object {
        /** The most arguments of a call made through a host method's invoker in place (HOST_CALL). */
        const val HOST_CALL_ARGS = 4
        /** The most returns of an iterator's `next` that go on each by itself. */
        const val MAX_RETURNS = 6
        /** The most elements of an array spread, or given to `apply`, that are a call's arguments in place. */
        const val MAX_SPREAD = 8
        /** Most arguments before a list of any number of them (CALL_LIST). */
        const val MAX_LIST_FIRST = 2
        /** `-Dneonjs.jit.lists=false`: calls with lists of no one length are made as the baseline makes them. */
        private val LISTS = System.getProperty("neonjs.jit.lists") != "false"
        private val NO_REGS = IntArray(0)
        /** How far [readAs] looks. */
        private const val MOST_READS = 6
        /** What else is read of an array for its elements, or of a typed one ([shareElems]). */
        private val LOADED = setOf<Any>(JsIr.TYPED_LENGTH, JsIr.DENSE_LEN, JsIr.ELEM_NUMS)
        /** `-Dneonjs.jit.appends=false`: no string is appended to in place ([Appends]), to compare. */
        private val APPENDS = System.getProperty("neonjs.jit.appends") != "false"
        /** `-Dneonjs.jit.virtualEnvs=false`: every scope entered and every function is made ([VirtualEnvironments]), to compare. */
        private val VIRTUAL = System.getProperty("neonjs.jit.virtualEnvs") != "false"

        /** Whether an instruction of [code] that reads the call's arguments left where they were not all that is asked for. */
        fun argumentsFailed(code: CodeBlock): Boolean {
            if (code.t2Failed == null) return false
            var pc = 0
            while (pc < code.code.size) {
                if (code.code[pc] in Op.ARGS_LENGTH..Op.SPREAD_ARGS && (code.t2FailedAt(pc) || code.code[pc] == Op.APPLY_ARGS && code.t2FailedAt(pc + 1))) return true
                pc += Op.length(code.code, pc)
            }
            return false
        }

        /** Whether those of a call of [code] built in place are all its instructions need: each `apply` seen was the builtin. */
        fun argumentsKnown(code: CodeBlock): Boolean {
            if (argumentsFailed(code)) return false
            var pc = 0
            while (pc < code.code.size) {
                if (code.code[pc] == Op.APPLY_ARGS && code.callFeedback?.getOrNull(pc).let { it == null || it.intrinsic != MathIntrinsic.FN_APPLY || it.inner == null }) return false
                pc += Op.length(code.code, pc)
            }
            return true
        }

        /** Instructions with no [arity] that the builder builds itself (iteration, the finally dispatch, methods). */
        private val BUILT_OPS = setOf(Op.GET_ITERATOR, Op.ITER_STEP, Op.FOR_IN_NEXT, Op.JUMP_TABLE, Op.ITER_STEP_U, Op.ITER_REST,
            Op.ITER_CLOSE, Op.ITER_CLOSE_THROW, Op.HOSTED_ELEM, Op.MAKE_METHOD, Op.MAKE_CLASS, Op.INIT_THIS_REG, Op.GENERATOR_INIT, Op.YIELD,
            Op.YIELD_RAW, Op.AWAIT, Op.AWAIT_IGNORE, Op.AWAIT_CATCH, Op.RESUME_DISPATCH, Op.ITER_NEXT_CALL, Op.ITER_RESULT_STEP,
            Op.ASYNC_ITER_CLOSE, Op.YSTAR, Op.YSTAR_ASYNC_CALL, Op.YSTAR_ASYNC_RESULT, Op.DISPOSE_STEP)

        /** `-Dneonjs.jit.cells=false`: no cells held ([cells]). */
        /** How often a jump went one way alone for the other not to be built (`-Dneonjs.jit.t2Cold`, up to 63; 0: always built). */
        private val COLD_TIMES = Integer.getInteger("neonjs.jit.t2Cold", 50)
        /** How many instructions are looked at for whether they throw. */
        private const val MOST_THROWING = 100
        /** `-Dneonjs.jit.bigWords=false`: BigInts are objects always ([BigWords]). */
        private val BIG_WORDS = System.getProperty("neonjs.jit.bigWords") != "false"
        private val CELLS = dev.mooner.neonjs.runtime.PropertyMap.CELLS && System.getProperty("neonjs.jit.cells") != "false"

        /** Calls compiled inlined into one another at most; bytecode ints of one callee and of all of them, at most. */
        const val MAX_INLINE_DEPTH = 3
        const val MAX_CALLEE_CODE = 400

        /** A body of at most this many ints is built inside more calls than that, up to as many as a frame can tell apart. */
        const val SMALL_CODE = 60

        /** Largest body inlined where a call has several ([inlineTargets]). */
        const val MAX_SHARED_CODE = 120
        const val INLINE_BUDGET = 2000

        fun isJumpOp(op: Int) = op == Op.JUMP || op == Op.JUMP_IF_TRUE || op == Op.JUMP_IF_FALSE || op == Op.JUMP_IF_NULLISH ||
            op == Op.JUMP_IF_NOT_NULLISH || op == Op.JUMP_IF_UNDEFINED || op == Op.JUMP_IF_NOT_UNDEFINED

        /** Whether bytecode instruction [op] (one [arity] knows) leaves a result on the stack. */
        fun pushes(op: Int): Boolean = when (op) {
            Op.STORE_ENV, Op.CHECK_ENV_TDZ, Op.STORE_NAME, Op.STORE_NAME_VAR, Op.INIT_NAME, Op.STORE_GLOBAL,
            Op.INIT_GLOBAL_LEX, Op.INIT_THIS_ENV, Op.INIT_THIS_NAME, Op.PUSH_SCOPE, Op.POP_SCOPE, Op.COPY_SCOPE, Op.SET_ENV,
            Op.PUSH_WITH, Op.ADD_FIELD, Op.ADD_PRIVATE_METHOD, Op.STATIC_PRIVATE_METHOD, Op.RUN_FIELD, Op.DEBUGGER,
            Op.DECLARE_GLOBALS, Op.DECLARE_EVAL, Op.ADD_DISPOSABLE, Op.DISPOSE_SYNC, Op.DISPOSE_AWAITED, Op.DISPOSE_END, Op.CLASS_ELEMENT, Op.CLASS_FINISH,
            Op.CLASS_STATIC_INIT -> false
            else -> true
        }

        /**
         * The number of stack values bytecode instruction [op] at [pc] of [code] takes as inputs, for those the IR has as
         * instructions of their own (a helper call, JvmEmitter.emitHelper, or a specialized form); -1 for the others.
         * Each pushes at most one value ([pushes]).
         */
        fun arity(code: IntArray, op: Int, pc: Int): Int {
            val a = if (Op.operands[op] >= 1) code[pc + 1] else 0
            val b = if (Op.operands[op] >= 2) code[pc + 2] else 0
            return when (op) {
                Op.NOP, Op.HOSTED_REST, Op.PUSH_UNDEF, Op.PUSH_NULL, Op.PUSH_TRUE, Op.PUSH_FALSE, Op.PUSH_INT, Op.PUSH_CONST, Op.POP, Op.DUP,
                Op.DUP2, Op.DUP3, Op.SWAP, Op.ROT3, Op.ROT4, Op.LOAD_REG, Op.STORE_REG, Op.LOAD_REG_TDZ, Op.CHECK_REG_TDZ,
                Op.TO_KEY_FOR_BASE, Op.SET_FUNCTION_NAME -> 0 // built by IrBuilder itself
                Op.LOAD_ENV, Op.LOAD_ENV_TDZ, Op.CHECK_ENV_TDZ, Op.LOAD_IMPORT, Op.LOAD_NAME, Op.LOAD_NAME_TYPEOF,
                Op.DELETE_NAME, Op.RESOLVE_NAME, Op.LOAD_GLOBAL, Op.LOAD_GLOBAL_TYPEOF, Op.LOAD_THIS, Op.LOAD_FUNCTION,
                Op.LOAD_NEW_TARGET, Op.LOAD_HOME, Op.CREATE_ARGUMENTS, Op.CREATE_REST, Op.LOAD_ARG, Op.ARGS_LENGTH, Op.NEW_OBJECT,
                Op.NEW_ARRAY, Op.MAKE_CLOSURE, Op.NEW_PRIVATE_NAME, Op.TEMPLATE_OBJECT, Op.NEW_REGEXP, Op.IMPORT_META,
                Op.DISPOSE_NEW, Op.PUSH_SCOPE, Op.POP_SCOPE, Op.COPY_SCOPE, Op.GET_ENV, Op.DEBUGGER, Op.RESUME_MODE -> 0
                Op.STORE_ENV, Op.STORE_NAME, Op.STORE_NAME_VAR, Op.INIT_NAME, Op.STORE_GLOBAL, Op.INIT_GLOBAL_LEX,
                Op.INIT_THIS_ENV, Op.INIT_THIS_NAME, Op.SET_ENV, Op.PUSH_WITH, Op.GET_REF, Op.GET_PROP, Op.DELETE_PROP,
                Op.TO_PROPERTY_KEY, Op.SPREAD_OBJECT, Op.GET_SUPER_BASE, Op.NEG, Op.TO_NUMBER, Op.NOT, Op.BNOT, Op.TYPEOF, Op.TO_NUMERIC,
                Op.INC, Op.DEC, Op.TO_PART, Op.TO_OBJECT, Op.REQUIRE_COERCIBLE, Op.CHECK_OBJECT, Op.GET_PROTO_OF, Op.ARGS_ELEM, Op.SPREAD_ARGS, Op.PROMISE_OF,
                Op.ARRAY_HOLE, Op.NEW_ARRAY_OF, Op.HOSTED_COPY, Op.GET_ASYNC_ITERATOR, Op.DISPOSE_END, Op.FOR_IN_START, Op.CLASS_FINISH, Op.CLASS_STATIC_INIT -> 1
                Op.HOSTED_SORTED, Op.PUT_REF, Op.PUT_PROP, Op.GET_ELEM, Op.DELETE_ELEM, Op.GET_PRIVATE, Op.HAS_PRIVATE, Op.ADD, Op.SUB, Op.MUL,
                Op.DIV, Op.MOD, Op.EXP, Op.SHL, Op.SAR, Op.SHR, Op.BAND, Op.BOR, Op.BXOR, Op.EQ, Op.NE, Op.SEQ, Op.SNE,
                Op.LT, Op.GT, Op.LE, Op.GE, Op.INSTANCEOF, Op.IN, Op.NEW_SPREAD, Op.INIT_INSTANCE, Op.ARRAY_PUSH, Op.GET_SUPER_PROP,
                Op.ARRAY_SPREAD, Op.DEFINE_FIELD, Op.COPY_DATA_PROPS, Op.SET_PROTO, Op.DYNAMIC_IMPORT,
                Op.DYNAMIC_IMPORT_PHASE, Op.ADD_DISPOSABLE, Op.CLASS_DEF_NEW, Op.CLASS_DECORATE, Op.DERIVED_RETURN -> 2
                Op.GET_SUPER, Op.PUT_ELEM, Op.PUT_PRIVATE, Op.CALL_SPREAD, Op.APPLY_ARGS, Op.SUPER_CALL_SPREAD, Op.DEFINE_FIELD_ELEM,
                Op.DEFINE_GETTER, Op.DEFINE_SETTER, Op.DEFINE_METHOD, Op.ADD_FIELD, Op.ADD_PRIVATE_METHOD,
                Op.STATIC_PRIVATE_METHOD, Op.RUN_FIELD, Op.DISPOSE_SYNC, Op.CALL_EVAL_SPREAD, Op.DISPOSE_BEGIN, Op.DISPOSE_AWAITED -> 3
                Op.PUT_SUPER, Op.CLASS_ELEMENT -> 4
                Op.CALL, Op.TAIL_CALL, Op.CALL_EVAL, Op.SUPER_CALL -> a + 2
                Op.NEW -> a + 1
                Op.CONCAT -> a
                Op.COPY_DATA_PROPS_EXCL -> a + 2
                Op.NEW_OBJECT_LITERAL -> b
                Op.DECLARE_GLOBALS, Op.DECLARE_EVAL -> b
                else -> -1
            }
        }
    }
}
