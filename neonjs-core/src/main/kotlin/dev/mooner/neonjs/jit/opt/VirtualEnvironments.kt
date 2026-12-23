package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.CodeBlock
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.compiler.ScopeInfo
import dev.mooner.neonjs.jit.JitBailout
import dev.mooner.neonjs.runtime.Realm
import dev.mooner.neonjs.runtime.Undefined
import dev.mooner.neonjs.runtime.Uninitialized
import dev.mooner.neonjs.vm.JSClosure
import dev.mooner.neonjs.vm.Rt

/**
 * Environments and functions that nothing but the code compiled sees are not made (docs/OPTIMIZING_TIER.md, "Scopes and
 * functions that are not made"). `s` in `let s = 0; a.forEach(x => { s += x })`, the callback built in place, is a
 * variable of the code like any other, and there is no callback.
 *
 * An environment (NEW_ENV, COPY_ENV) stays unmade while it is only read, written, copied, left, closed over by functions
 * that stay unmade themselves and entered as the parent of others; a function (MAKE_CLOSURE) while it is only called in
 * place, stored in such environments and told apart from others. Anything else that takes one ([use]) makes it, wherever
 * that is, and with it what it holds. The interpreter gets them at an exit, made there from what they hold at that point
 * (JsIr.HELD_ENV, HELD_CLOSURE).
 *
 * The variables' values are found by going over the blocks as they run ([walk]): a write gives the variable another, a
 * read is the one it has, and where ways meet with different ones there is a phi. That is first assumed not to be so
 * around loops, and the walk made again with what turned out ([phis], [made], [left]: they only grow) until nothing does.
 *
 * The environment of a `for (let ...)`, copied for each turn, is a phi of the loop's header: an environment of its own here,
 * which starts as the one that comes in; that one is none's from there on ([left]).
 */
internal class VirtualEnvironments(
    private val g: Graph,
    /** Whether an activation entering at a loop has to be let in: what is held there is made. */
    private val entered: Boolean,
    private val goes: (Inst, Value) -> Block?,
    private val dead: () -> Const,
    private val replace: (Value, Value) -> Unit,
) {
    /** What an environment's variables are from one point on: the one after instruction [after] of [block], or its start (null). */
    private class Version(@JvmField val slots: Array<Value>, @JvmField val block: Block, @JvmField val after: Inst?)

    /** A phi of variable [slot] of [env] at the start of [block]. */
    private data class Merge(val block: Block, val env: Value, val slot: Int)

    private val infos = HashMap<Value, ScopeInfo>()
    private val codes = HashMap<Inst, CodeBlock>()
    private val made = HashSet<Value>()
    private val phis = LinkedHashMap<Merge, Phi>()
    private val left = HashSet<Pair<Block, Value>>()
    private var grown = false
    private var decides = true

    /** Of the last walk: the values instructions stand for, the environments' parents and the functions' environments. */
    private val stands = HashMap<Value, Value>()
    private val parents = HashMap<Value, Value>()
    private val scopes = HashMap<Value, Value>()
    private val gone = HashSet<Inst>()
    private val other = HashMap<Inst, Inst>()
    private val before = HashMap<Inst, Map<Value, Version>>()
    private val starts = HashMap<Block, Map<Value, Version>>()
    private val ends = HashMap<Block, Map<Value, Version>>()
    private val reached = HashSet<Pair<Block, Block>>()

    private val frame: Value by lazy(LazyThreadSafetyMode.NONE) {
        g.entry.insts.firstOrNull { it.op == JsIr.FRAME_ENV } ?: Inst(JsIr.FRAME_ENV, arrayOf(), 0, 0, 0, -1, -1).also {
            it.hasResult = true
            it.block = g.entry
            added = it
        }
    }
    private var added: Inst? = null

    private fun codeOf(i: Inst) = (i.block!!.site?.code ?: g.code) as CodeBlock

    /** Whether anything was left unmade: the uses of what is replaced are to be resolved, and branches may be decided. */
    fun run(): Boolean {
        if (!candidates()) return false
        var rounds = 0
        do {
            if (++rounds > MAX_ROUNDS) return false
            grown = false
            walk()
        } while (grown)
        if (infos.keys.all { it in made } && codes.keys.all { it in made }) return false
        change()
        return true
    }

    // ------------------------------------------------------------------ what there is

    private fun candidates(): Boolean {
        val fixed = Environments.keepsFrames(g.code as CodeBlock)
        for (b in g.blocks) for (i in b.insts) when (i.op) {
            JsIr.NEW_ENV -> infos[i] = codeOf(i).constants[i.a] as ScopeInfo
            Op.MAKE_CLOSURE -> {
                val code = codeOf(i).constants[i.a] as CodeBlock
                // (without an input it takes the frame's environment, and an arrow function the frame's `this`)
                if (i.inputs.isEmpty() && !fixed) continue
                if (i.inputs.size < 2 && code.flags and CodeBlock.ARROW != 0 && g.code.flags and CodeBlock.DERIVED != 0) continue
                codes[i] = code
            }
        }
        if (infos.isEmpty() && codes.isEmpty()) return false
        // the copies, whose variables are those of what they copy, and the phis of environments
        do {
            var more = false
            for (b in g.blocks) {
                for (p in b.phis) if (p !in infos) {
                    val from = p.inputs.filter { it !== p }
                    val known = from.mapNotNull { infos[it] }
                    if (known.isEmpty() || known.any { it !== known[0] }) continue
                    infos[p] = known[0]
                    more = true
                }
                for (i in b.insts) if (i.op == JsIr.COPY_ENV && i !in infos) {
                    infos[i] = infos[i.inputs[0]] ?: continue
                    more = true
                }
            }
        } while (more)
        if (infos.size + codes.size > MAX_MADE || infos.values.any { it.size > MAX_SLOTS } || infos.size * g.blocks.size > MAX_WORK) return false
        // a phi stands for the environments made on each way in, each of them only there
        val merged = HashMap<Value, Int>()
        for (b in g.blocks) for (p in b.phis) for (v in p.inputs) if (v !== p && v in infos) merged.merge(v, 1, Int::plus)
        for (b in g.blocks) for (p in b.phis) if (p in infos) {
            if (!p.inputs.all { it === p || it is Inst && it in infos && merged[it] == 1 }) made.add(p)
        }
        return true
    }

    /** What [v] stands for as far as the walk has come. */
    private fun r(v: Value): Value {
        var x = v
        while (true) x = stands[x] ?: return x
    }

    private fun held(v: Value) = v !in made && (v in infos || v is Inst && v in codes)

    /** [v] is needed as what it is. */
    private fun make(v: Value) {
        if (made.add(v)) grown = true
    }

    private fun use(v0: Value) {
        val v = r(v0)
        if (held(v)) make(v)
    }

    /** [v] is held at a loop to be entered. */
    private fun atLoop(v: Value) {
        if (held(r(v))) g.forLoops = true
        use(v)
    }

    // ------------------------------------------------------------------ the walk

    private fun walk() {
        stands.clear()
        parents.clear()
        scopes.clear()
        gone.clear()
        other.clear()
        before.clear()
        starts.clear()
        ends.clear()
        reached.clear()
        for (b in g.blocks) for (p in b.phis) if (p in infos) {
            val each = p.inputs.filter { it !== p }
            if (p in made) each.forEach { if (it !in made) make(it) } else if (each.any { it in made }) make(p)
        }
        if (grown) return
        for (b in g.blocks) {
            if (b !== g.entry && !b.catchEntry && b.preds.none { it to b in reached }) continue
            val now = enter(b)
            starts[b] = HashMap(now)
            b.entryRegs?.let { regs -> for (v in regs) if (entered && b.site == null) atLoop(v) else mentioned(v, now) }
            b.site?.let { s -> if (b.loopHeader) mentions(s).forEach { mentioned(it, now) } }
            for (i in b.insts) {
                i.state?.let { s ->
                    val m = mentions(s)
                    if (m.isNotEmpty()) {
                        for (v in m) mentioned(v, now)
                        before[i] = HashMap(now)
                    }
                }
                step(i, b, now)
            }
            ends[b] = now
            val t = b.term
            val one = if (decides && t.op == Ir.BRANCH && t.targets.size == 2) goes(t, r(t.inputs[0])) else null
            for (s in t.targets) if (one == null || s === one) reached.add(b to s)
        }
        check()
    }

    /** What the environments hold where [b] starts, by the ways in walked already. */
    private fun enter(b: Block): HashMap<Value, Version> {
        val now = HashMap<Value, Version>()
        if (b.catchEntry || b.resumeEntry) return now
        val ins = b.preds.indices.filter { b.preds[it] to b in reached && b.preds[it] in ends }
        if (ins.isEmpty()) return now
        for ((e, v) in ends[b.preds[ins[0]]]!!) {
            if (b to e in left) continue
            val all = ins.map { ends[b.preds[it]]!![e] ?: return@map null }
            if (all.any { it == null }) continue
            now[e] = merge(b, e, all.map { it!! }) ?: v
        }
        for (p in b.phis) if (held(p)) {
            for (v in p.inputs) if (v !== p) {
                now.remove(v)
                if (left.add(b to v)) grown = true
            }
            val from = ins.mapNotNull { k -> p.inputs[k].let { v -> ends[b.preds[k]]!![v] } }
            if (from.size == ins.size) {
                now[p] = merge(b, p, from) ?: from[0]
                parents[p] = parents[p.inputs[ins[0]]]!!
            } else make(p)
        }
        return now
    }

    /** The versions [all] of [e] as one, from the start of [b]; null where they are the same one. */
    private fun merge(b: Block, e: Value, all: List<Version>): Version? {
        val first = all[0]
        val n = first.slots.size
        if (all.all { it === first } && (phis.isEmpty() || (0 until n).none { Merge(b, e, it) in phis })) return null
        return Version(Array(n) { k ->
            phis[Merge(b, e, k)] ?: first.slots[k].takeIf { v -> all.all { same(it.slots[k], v) } } ?: phi(b, e, k)
        }, b, null)
    }

    private fun phi(b: Block, e: Value, k: Int): Phi = Phi(b).also { phis[Merge(b, e, k)] = it }

    private fun same(a: Value, b: Value) = a === b || a is Const && b is Const && a.k < 0 && b.k < 0 && a.value == b.value

    private fun uninitialized(v: Value) = v is Const && v.value === Uninitialized

    /** What was assumed at the starts of loops against what comes around them. */
    private fun check() {
        // (a block come to from one after it only: without the ways branches are known not to go, each has one before)
        if (decides && reached.any { it.second !in starts }) {
            decides = false
            grown = true
            return
        }
        for ((b, now) in starts) {
            val ins = b.preds.indices.filter { b.preds[it] to b in reached && b.preds[it] in ends }
            for (p in b.phis) if (!held(p)) for (k in ins) use(p.inputs[k])
            for ((e, v) in now) {
                for (k in ins) {
                    val of = if (e is Phi && e.block === b) e.inputs[k] else e
                    val end = ends[b.preds[k]]!![of]
                    if (of !== e && parents[of] !== parents[e]) make(e)
                    if (end == null) {
                        if (left.add(b to e)) grown = true
                        if (e is Phi && e.block === b) make(e)
                        break
                    }
                    for (n in v.slots.indices) {
                        val m = Merge(b, e, n)
                        val x = end.slots[n]
                        if (m !in phis && !same(x, v.slots[n])) {
                            phi(b, e, n)
                            grown = true
                        }
                        // (one of what is not made is it made; a variable not initialized on one way only is no value)
                        if (m in phis) {
                            if (held(x)) make(x)
                            if (uninitialized(x)) make(e)
                        }
                    }
                }
            }
        }
    }

    /** The values of [s], and of the calls it is in, that may be what is not made. */
    private fun mentions(s: FrameState): List<Value> = ofState.getOrPut(s) { (s.values.filter { may(it) } + (s.site?.let { mentions(it) } ?: emptyList())).distinct() }
    private fun mentions(s: InlineSite): List<Value> = ofSite.getOrPut(s) {
        (s.frame.filter { may(it) } + mentions(s.callerState) + (s.parent?.let { mentions(it) } ?: emptyList())).distinct()
    }
    private val ofState = HashMap<FrameState, List<Value>>()
    private val ofSite = HashMap<InlineSite, List<Value>>()

    private fun may(v: Value) = v in infos || v is Inst && when (v.op) {
        JsIr.ENV_LOAD, Op.LOAD_ENV, Op.LOAD_ENV_TDZ, JsIr.CLOSURE_ENV, JsIr.ENV_PARENT, JsIr.INLINE_THIS -> true
        else -> v in codes
    }

    /** An exit holds [v0]: what it holds has to be known there. */
    private fun mentioned(v0: Value, now: Map<Value, Version>) {
        val v = r(v0)
        if (!held(v)) return
        val seen = HashSet<Value>()
        fun each(x: Value) {
            if (!held(x) || !seen.add(x)) return
            if (x in infos) {
                val at = now[x] ?: return make(x)
                each(parents[x] ?: return)
                at.slots.forEach { each(it) }
            } else each(scopes[x] ?: return make(x))
        }
        each(v)
    }

    /** From environment [e0], [hops] out: as far as they are not made, the one there and how many are left. */
    private fun out(e0: Value, hops: Int): Pair<Value, Int> {
        var e = r(e0)
        var h = hops
        while (h > 0 && held(e)) {
            e = parents[e] ?: break
            h--
        }
        return e to h
    }

    private fun step(i: Inst, b: Block, now: HashMap<Value, Version>) {
        when (i.op) {
            JsIr.NEW_ENV -> {
                val parent = r(i.inputs[0])
                if (i in made) return use(parent)
                parents[i] = parent
                val flags = infos[i]!!.flags
                now[i] = Version(Array(flags.size) { if (flags[it] and ScopeInfo.F_TDZ != 0) UNSET else Const(Undefined) }, b, i)
            }
            JsIr.COPY_ENV -> {
                val from = r(i.inputs[0])
                val v = if (held(from)) now[from] else null
                if (i in made || i !in infos) return use(from)
                if (v == null) {
                    use(from)
                    return make(i)
                }
                parents[i] = parents[from]!!
                now[i] = Version(v.slots, b, i)
            }
            Op.MAKE_CLOSURE -> {
                val env = if (i.inputs.isEmpty()) (if (i in codes) frame else return) else r(i.inputs[0])
                if (i.inputs.size > 1) use(i.inputs[1])
                if (i in codes && i !in made) scopes[i] = env else use(env)
            }
            JsIr.ENV_PARENT -> r(i.inputs[0]).let { e -> if (held(e)) parents[e]?.let { stands[i] = it } ?: use(e) }
            JsIr.CLOSURE_ENV -> r(i.inputs[0]).let { f -> if (held(f)) scopes[f]?.let { stands[i] = it } ?: use(f) }
            JsIr.ENV_LOAD, Op.LOAD_ENV, Op.LOAD_ENV_TDZ, Op.CHECK_ENV_TDZ, Op.LOAD_IMPORT -> if (i.inputs.isNotEmpty()) variable(i, 0, now, b)
            Op.STORE_ENV -> if (i.inputs.size > 1) variable(i, 1, now, b) else use(i.inputs[0])
            Ir.CHECK_CLOSURE -> r(i.inputs[0]).let { f -> if (held(f)) if (codes[f] === g.data[i.a]) gone.add(i) else make(f) }
            Ir.IS_CLOSURE -> r(i.inputs[0]).let { f -> if (held(f)) if (f in codes && i.b == 0) stands[i] = Const(codes[f] === g.data[i.a]) else make(f) }
            JsIr.CHECK_FUNCTION -> r(i.inputs[0]).let { f -> if (held(f)) if (f in codes) gone.add(i) else make(f) }
            JsIr.INLINE_THIS -> {
                val f = r(i.inputs[0])
                use(i.inputs[1])
                if (!held(f) || (codes[f] ?: return make(f)).flags and CodeBlock.ARROW == 0) return
                f as Inst
                stands[i] = if (f.inputs.size > 1) r(f.inputs[1]) else own(f)
            }
            // (what the frame's records get: a function of its code, [StandIn])
            Ir.INLINE_ENTER -> r(i.inputs[0]).let { f -> if (held(f) && f !in codes) make(f) }
            JsIr.HOSTED_ENTER -> {
                use(i.inputs[0])
                use(i.inputs[1])
                r(i.inputs[2]).let { f -> if (held(f) && f !in codes) make(f) }
            }
            else -> for (v in i.inputs) use(v)
        }
    }

    private val ownThis = HashMap<Inst, Inst>()

    /** The `this` arrow function [f] of the function compiled has: the frame's. */
    private fun own(f: Inst) = ownThis.getOrPut(f) {
        Inst(Op.LOAD_THIS, arrayOf(), 0, 0, 0, f.pc, f.stmt).also {
            it.hasResult = true
            it.block = f.block
        }
    }

    /** [i] reads, tests or writes a variable of its input [at]. */
    private fun variable(i: Inst, at: Int, now: HashMap<Value, Version>, b: Block) {
        val (e, h) = out(i.inputs[at], i.a)
        val written = if (i.op == Op.STORE_ENV) r(i.inputs[0]) else null
        if (!held(e)) {
            written?.let { use(it) }
            // (another way to the same variable, not through what is not made)
            if (h != i.a) {
                val x = Inst(i.op, arrayOf(*i.inputs), h, i.b, i.c, i.pc, i.stmt)
                x.inputs[at] = e
                x.hasResult = i.hasResult
                x.kind = i.kind
                x.state = i.state
                x.origin = i.origin
                x.relied = i.relied
                x.block = b
                other[i] = x
                if (i.hasResult) stands[i] = x
            }
            return
        }
        val v = now[e]
        if (v == null || h > 0 || i.op == Op.LOAD_IMPORT) return make(e)
        if (written != null) {
            now[e] = Version(v.slots.copyOf().also { it[i.b] = written }, b, i)
            gone.add(i)
            return
        }
        val x = v.slots[i.b]
        if (uninitialized(x)) return make(e)
        if (i.op == Op.CHECK_ENV_TDZ || !i.hasResult) gone.add(i) else stands[i] = x
    }

    // ------------------------------------------------------------------ the change

    private val copies = StateCopies()
    private val inserted = HashMap<Inst, ArrayList<Inst>>()
    private val first = HashMap<Block, ArrayList<Inst>>()
    private val order = HashMap<Any, Int>()

    private fun change() {
        for ((k, b) in g.blocks.withIndex()) {
            order[b] = k
            for ((n, i) in b.insts.withIndex()) order[i] = n
        }
        for ((m, p) in phis) {
            val (b, e, k) = m
            if (starts[b]?.get(e)?.slots?.get(k) !== p) continue
            for (n in b.preds.indices) {
                val end = if (b.preds[n] to b in reached) ends[b.preds[n]] else null
                p.inputs.add(if (end == null) dead() else end[if (e is Phi && e.block === b) e.inputs[n] else e]!!.slots[k])
            }
            b.phis.add(p)
        }
        val standIns = HashMap<CodeBlock, StandIn>()
        for (b in g.blocks) {
            val at = starts[b] ?: continue // (not reached: gone once its branch is decided)
            b.entryRegs?.let { regs -> for (r in regs.indices) regs[r] = heldAt(regs[r], at) }
            if (b.loopHeader) b.site?.let { s -> copies.site(s) { heldAt(it, at) }.let { if (it !== s) b.entrySite = it } }
            for (i in b.insts) {
                val x = other[i] ?: if (i in gone || i in stands) continue else i
                before[i]?.let { now -> x.state = copies.state(i.state!!) { heldAt(it, now) } }
                for (k in i.inputs.indices) {
                    if (i.op != Ir.INLINE_ENTER && i.op != JsIr.HOSTED_ENTER && i.op != JsIr.INLINE_THIS) break
                    val f = r(i.inputs[k])
                    if (!held(f)) continue
                    val s = Inst(JsIr.STAND_IN, arrayOf(), g.dataIndex(standIns.getOrPut(codes[f]!!) { StandIn(codes[f]!!) }), 0, 0, i.pc, i.stmt)
                    s.hasResult = true
                    i.inputs[k] = s
                    inserted.getOrPut(i) { ArrayList() }.add(0, s)
                }
            }
        }
        val not = HashSet<Value>()
        for (v in infos.keys) if (held(v)) not.add(v)
        for (v in codes.keys) if (held(v)) not.add(v)
        for (b in g.blocks) {
            val out = ArrayList<Inst>(b.insts.size)
            fun add(i: Inst) {
                i.block = b
                out.add(i)
            }
            if (b === g.entry) added?.let { add(it) }
            first[b]?.forEach { add(it) }
            for (i in b.insts) {
                val news = inserted[i].orEmpty()
                for (n in news) if (n.op == JsIr.STAND_IN) add(n)
                if (i !in gone && i !in stands && i !in not) add(other[i] ?: i) else if (other[i] != null) add(other[i]!!)
                ownThis[i]?.let { add(it) }
                for (n in news) if (n.op != JsIr.STAND_IN) add(n)
            }
            b.insts.clear()
            b.insts.addAll(out)
        }
        nothingLeft(not)
        for ((i, v) in stands) replace(i, v)
        // (what is left of them is in the calls' own records, which no exit reads)
        for (v in not) replace(v, dead())
    }

    /** Whatever still takes one of [not], which nothing makes, would get another value: the function is not compiled then. */
    private fun nothingLeft(not: Set<Value>) {
        val seen = HashSet<Any>()
        fun look(v: Value) {
            if (r(v) in not) throw JitBailout("a scope or function left unmade is needed")
        }
        fun look(s: FrameState) {
            if (!seen.add(s)) return
            s.values.forEach { look(it) }
            var site = s.site
            while (site != null && seen.add(site)) {
                look(site.callerState)
                site.frame.forEach { look(it) }
                site = site.parent
            }
        }
        for (b in g.blocks) {
            if (b !in starts) continue
            for (p in b.phis) if (p !in not) p.inputs.forEach { look(it) }
            for (i in b.insts) {
                i.inputs.forEach { look(it) }
                i.state?.let { look(it) }
            }
            b.entryRegs?.forEach { look(it) }
        }
    }

    private val holders = HashMap<List<Any>, Inst>()

    /** What an exit where the environments are [now] holds for [v0]. */
    private fun heldAt(v0: Value, now: Map<Value, Version>): Value {
        val v = r(v0)
        return if (held(v)) holder(v, now) else v0
    }

    private fun holder(v: Value, now: Map<Value, Version>): Inst {
        // it is the same as long as everything it leads to is
        val key = ArrayList<Any>()
        var last: Pair<Block, Inst?>? = null
        fun later(b: Block, after: Inst?) {
            val l = last
            val at = order[b]!!
            if (l == null || at > order[l.first]!! || at == order[l.first]!! && (if (after == null) -1 else order[after]!!) > (l.second?.let { order[it]!! } ?: -1)) last = b to after
        }
        fun each(x: Value) {
            if (!held(x) || x in key) return
            key.add(x)
            if (x in infos) {
                val at = now[x]!!
                key.add(at)
                later(at.block, at.after)
                each(parents[x]!!)
                at.slots.forEach { each(it) }
            } else {
                later((x as Inst).block!!, x)
                each(scopes[x]!!)
            }
        }
        each(v)
        holders[key]?.let { return it }
        fun of(x: Value): Value = if (held(x)) holder(x, now) else x
        val (b, after) = last!!
        val at = v as? Inst
        val h = if (v in infos) Inst(JsIr.HELD_ENV, arrayOf(), g.dataIndex(infos[v]!!), 0, 0, at?.pc ?: b.pc, at?.stmt ?: -1)
            else Inst(JsIr.HELD_CLOSURE, arrayOf(), g.dataIndex(codes[v as Inst]!!), 0, 0, v.pc, v.stmt)
        h.hasResult = true
        h.virtual = true
        holders[key] = h
        (if (after == null) first.getOrPut(b) { ArrayList() } else inserted.getOrPut(after) { ArrayList() }).add(h)
        h.block = b
        h.inputs = if (v in infos) arrayOf(of(parents[v]!!), *Array(now[v]!!.slots.size) { of(now[v]!!.slots[it]) })
            else arrayOf(of(scopes[v]!!), *(if ((v as Inst).inputs.size > 1) arrayOf(r(v.inputs[1])) else arrayOf()))
        return h
    }

    companion object {
        /** Scopes entered and functions made in a function at most for this to look at it, variables of a scope, and scopes times blocks. */
        const val MAX_MADE = 200
        const val MAX_SLOTS = 64
        const val MAX_WORK = 200_000
        private const val MAX_ROUNDS = 100
        private val UNSET = Const(Uninitialized)
    }
}

/** What the frame's records of the calls compiled inlined get for a function that is not made: one of its code, with its name (JsIr.STAND_IN). */
internal class StandIn(@JvmField val code: CodeBlock) {
    @Volatile private var closure: JSClosure? = null

    fun closureIn(realm: Realm): JSClosure {
        val c = closure
        if (c != null && c.realm === realm) return c
        return Rt.makeClosure(realm, code, null, null).also { closure = it }
    }
}
