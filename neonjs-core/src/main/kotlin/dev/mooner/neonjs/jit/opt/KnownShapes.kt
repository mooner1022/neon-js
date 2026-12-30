package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.runtime.Shape
import kotlin.math.abs
import kotlin.math.round

/**
 * What the shape checks established, used again (docs/OPTIMIZING_TIER.md, P4). A LOAD_SLOT, STORE_SLOT or ADD_SLOT past
 * its checks makes facts about its object: its shape (an ADD_SLOT's: the one it moved to), that it is extensible (an
 * ADD_SLOT checked it; NewThis makes such an object), the prototypes' shapes it checked; and the value of a slot read,
 * written or added, by object, slot and property (and, read from a prototype, by the receiver's shape and the
 * prototypes'): a slot of an object holds one property while its shape only moves on by additions. The facts hold until something may change shapes or run code (any instruction
 * but those [keeps] knows), an ADD_SLOT of another object of the same shape (that object, perhaps: it moved on), and,
 * for the prototypes' shapes and the values read from them, an ADD_SLOT of any other object (one of the prototypes,
 * perhaps, its new property hiding the one read); a STORE_SLOT ends the
 * values held of its slot. A number check (CHECK_NUMBER, CHECK_INT32) of a value checked so before is that check.
 *
 * Likewise what else an instruction read before is read once: whatever LICM moves out of any loop (`this`, a closure's
 * environment, a guard) for good, its other loads until code runs or something else writes ([Pure], [Load]), a variable of an
 * environment until one of its number is stored or code runs, a constant one for as long as the activation keeps its
 * environment ([Env]).
 *
 * A check whose fact holds is not made ([Inst.known]; with none left, no exit), and a LOAD_SLOT of a value held is that
 * value. Where facts hold from block to block: [Facts].
 */
internal object KnownShapes {
    /** [Inst.known] bits: the receiver's shape, that it is extensible, the prototypes' shapes. */
    const val SHAPE = 1
    const val EXTENSIBLE = 2
    const val CHAIN = 4
    /** Of a STORE_SLOT: its value is a number, written into the slot's cell where it has one (IrBuilder.cells). */
    const val NUMBER = 8

    /** JavaScript's facts for [g] (with kinds [kinds]: which instructions keep them). */
    fun rules(g: Graph, kinds: Kinds): FactRules = Rules(g, kinds)

    /** What is known of an object: its shape, whether it is extensible, its prototypes' shapes. */
    private data class Obj(val v: Value)
    private data class Fact(val shape: Any?, val extensible: Boolean, val chain: List<Any?>?)
    /**
     * A slot's value: an own slot's by object, slot and the property the accessing instruction's shape has there ([of]:
     * a [Prop]), a prototype's by the receiver, its shape and the prototypes'.
     */
    private data class Key(val obj: Value, val of: Any?, val slot: Int, val chain: List<Any?>?)
    /** The cell (SLOT_CELL) of an object's slot, of property [of]. */
    private data class Cell(val obj: Value, val of: Any?, val slot: Int)

    private data class Prop(val key: Any, val attrs: Int)

    /**
     * The property in [slot] of the objects of [shape], the same for all the shapes such an object moves on through. An
     * access through another shape, whose objects have another property there, is no access to it: it leaves the code
     * by its check, and is not to be given the value read before in place of it. The shape itself where that cannot be
     * told: this thread may not see yet what the context's put into a layout that grew ([JsIr.slotKey]).
     */
    private fun propOf(shape: Any?, slot: Int): Any? {
        val s = shape as Shape
        val key = JsIr.slotKey(s, slot) ?: return s
        val attrs = s.layout!!.flags.getOrElse(slot) { 0 }
        return if (attrs == 0) s else Prop(key, attrs)
    }
    /** A check of a value: the check (CHECK_NUMBER, CHECK_INT32 or CHECK_STRING) and the value. */
    private data class Check(val op: Int, val v: Value)

    /** An instruction by what it computes: from its inputs alone, or from the heap too, as it is until something writes it. */
    private data class Pure(val op: Int, val a: Int, val b: Int, val c: Int, val inputs: List<Value>)
    private data class Load(val op: Int, val a: Int, val b: Int, val c: Int, val inputs: List<Value>, val ofArray: Boolean = false)
    /** Variable [slot] of the environment [hops] out of [env], an inlined body's, or the activation's (null). */
    private data class Env(val env: Value?, val hops: Int, val slot: Int, val constant: Boolean)

    /** That iterating an array only reads it (null: PLAIN_ITERATION), or that [v] is such an array (PLAIN_ITERABLE). */
    private data class Iterated(val v: Value?)

    /** An object made here that no value but [v] is, nor any object or environment holds: no code but this reaches it. */
    private data class Fresh(val v: Value)

    /**
     * The element at [index] (a value, or a constant's) of what holds the elements of an array, [data], as an access of [form]
     * takes them ([dev.mooner.neonjs.compiler.ElemForm]); [off]: a typed array's view's start.
     */
    private data class Element(val form: Int, val data: Value, val index: Any?, val off: Value?)

    private class Rules(private val g: Graph, private val kinds: Kinds) : FactRules {
        private fun element(i: Inst, ctx: Facts.Ctx) =
            Element(i.a, ctx.r(i.inputs[0]), index(i, ctx), if (!ElemForm.isArray(i.a) && ElemForm.isPart(i.a)) ctx.r(i.inputs.last()) else null)

        private fun index(i: Inst, ctx: Facts.Ctx): Any? = ctx.r(i.inputs[1]).let { if (it is Const) it.value else it }

        /** ELEM_STORE [i]: what it may be a store to. */
        private fun writtenElement(i: Inst, facts: HashMap<Any, Any>, ctx: Facts.Ctx) {
            val at = index(i, ctx)
            facts.entries.removeIf { (k, v) ->
                k is Element && !apart(k.index, at) && !JsOps.keepsElement(k.form, i, Obj(v as Value) in facts || Pure(JsIr.ELEM_OBJ, ElemForm.ARRAY, 0, 0, listOf(v)) in facts)
            }
        }

        /** Whether two indices are never the same: constants, or a value and what is a constant away from it. */
        private fun apart(a: Any?, b: Any?): Boolean {
            if (a is Double && b is Double) return a != b
            val x = away(a)
            val y = away(b)
            return x.first === y.first && x.second != y.second
        }

        /**
         * [v] as a value and a constant added to it: a whole number, and small, for the sum may wrap around at 32 bits. (An access
         * exits for an index that is no element's: other sums are exact.)
         */
        private fun away(v: Any?): Pair<Any?, Double> {
            if (v !is Inst || !kinds.system.isNumeric(kinds.of(v))) return v to 0.0
            fun constant(x: Value) = (x as? Const)?.value as? Double
            val d = when (v.op) {
                Op.INC -> 1.0
                Op.DEC -> -1.0
                Op.ADD -> constant(v.inputs[1])
                Op.SUB -> constant(v.inputs[1])?.let { -it }
                else -> null
            }
            return if (d == null || d != round(d) || abs(d) > 1 shl 30 || !kinds.system.isNumeric(kinds.of(v.inputs[0]))) v to 0.0 else v.inputs[0] to d
        }

        /** The objects made that a phi may be too. */
        private val merged = HashSet<Value>().also { m -> for (b in g.blocks) for (p in b.phis) m.addAll(p.inputs) }

        /** Objects made that [i] gives away: whatever takes them but as the receiver of an access to a slot. */
        private fun escapes(i: Inst, facts: HashMap<Any, Any>, ctx: Facts.Ctx, inLoop: Boolean) {
            if (i.virtual) return
            val receiver = i.op == JsIr.LOAD_SLOT || i.op == JsIr.STORE_SLOT || i.op == JsIr.ADD_SLOT || i.op == JsIr.SLOT_CELL || i.op == JsIr.CHECK_SHAPE || i.op == JsIr.CHECK_ABSENT
            for ((k, x) in i.inputs.withIndex()) if (k > 0 || !receiver) {
                val v = ctx.r(x)
                if (v !is Inst || v.op != JsIr.NEW_INSTANCE) continue
                // (`this` of sloppy code is the object itself: [transfer])
                if (!inLoop && i.op == JsIr.INLINE_THIS && i.a == 0 && k == 1 && i !in merged && Obj(v) in facts) continue
                facts.remove(Fresh(v))
            }
        }

        override fun transfer(i: Inst, facts: HashMap<Any, Any>, ctx: Facts.Ctx) {
            fun objs(v: Value) = facts[Obj(v)] as Fact?
            escapes(i, facts, ctx, false)
            if (changesIteration(i)) facts.keys.removeIf { it is Iterated }
            when (i.op) {
                JsIr.PLAIN_ITERATION -> {
                    val held = facts[Iterated(null)]
                    if (held != null) ctx.drop(held as Value) else facts[Iterated(null)] = i
                }
                // (a Map's entry, [Inst.a] 1, is another at each step)
                JsIr.PLAIN_ITERABLE -> if (i.a != 1) {
                    val k = Iterated(ctx.r(i.inputs[0]))
                    val both = i.a == 2 || i.c == 2 || Iterated(null) in facts
                    val held = facts[k]
                    if (held != null && both) return ctx.drop(held as Value)
                    facts[k] = i
                    if (!both) facts[Iterated(null)] = i
                }
                JsIr.CHECK_NUMBER, JsIr.CHECK_INT32, JsIr.CHECK_STRING -> {
                    val k = Check(i.op, ctx.r(i.inputs[0]))
                    val held = facts[k]
                    if (held != null) ctx.drop(held as Value) else facts[k] = i
                }
                JsIr.LOAD_SLOT, JsIr.STORE_SLOT -> {
                    val obj = ctx.r(i.inputs[0])
                    val shape = g.data[i.a]
                    val chain = chainOf(g, i.c)
                    val key = Key(obj, if (chain == null) propOf(shape, i.b) else shape, i.b, chain)
                    if (i.op == JsIr.LOAD_SLOT) {
                        // (the value read before, unless written since: also where the object's shape changed since
                        // through an ADD_SLOT, which leaves the values; no check is made, so no fact either)
                        val held = facts[key]
                        if (held != null) {
                            ctx.drop(held as Value)
                            return
                        }
                    }
                    val fact = objs(obj)
                    val same = fact != null && fact.shape === shape
                    var known = if (same) SHAPE else 0
                    if (chain == null || (same && fact.chain == chain)) known = known or CHAIN
                    mark(i, known, SHAPE or CHAIN)
                    facts[Obj(obj)] = Fact(shape, same && fact.extensible, chain ?: if (same) fact.chain else null)
                    if (i.op == JsIr.LOAD_SLOT) facts[key] = i
                    else {
                        written(i, obj, facts)
                        facts[key] = ctx.r(i.inputs[1])
                    }
                }
                JsIr.SLOT_CELL -> {
                    val obj = ctx.r(i.inputs[0])
                    val shape = g.data[i.a]
                    val cell = Cell(obj, propOf(shape, i.b), i.b)
                    val held = facts[cell]
                    if (held != null) {
                        ctx.drop(held as Value)
                        return
                    }
                    val fact = objs(obj)
                    val same = fact != null && fact.shape === shape
                    // (its state stays: the slot's value may be no number)
                    i.known = if (same) SHAPE else 0
                    facts[Obj(obj)] = Fact(shape, same && fact.extensible, if (same) fact.chain else null)
                    facts[cell] = i
                }
                JsIr.STORE_SLOTS -> if (i.b == 1) ended(i, facts) else writtenIn((g.data[i.a] as JsIr.SlotCases).slots, facts)
                JsIr.CELL_LOAD -> {
                    val key = Key(ctx.r((ctx.r(i.inputs[0]) as Inst).inputs[0]), propOf(g.data[i.a], i.b), i.b, null)
                    val held = facts[key]
                    // (a value read as any other is not known to be a number)
                    if (held != null && kinds.system.isNumeric(kinds.of(held as Value))) ctx.drop(held) else facts[key] = i
                }
                JsIr.CELL_STORE -> {
                    val obj = ctx.r((ctx.r(i.inputs[0]) as Inst).inputs[0])
                    facts.keys.removeIf { k -> k is Key && k.slot == i.b }
                    facts[Key(obj, propOf(g.data[i.a], i.b), i.b, null)] = ctx.r(i.inputs[1])
                }
                // (a hole as it is stands for no value)
                JsIr.ELEM_LOAD -> if (i.c != JsIr.ELEM_HOLES) {
                    val k = element(i, ctx)
                    val held = facts[k] as Value?
                    val kind = kinds.of(i)
                    if (held != null && (kind == kinds.of(held) || !kinds.system.isNumeric(kind))) ctx.drop(held) else facts[k] = i
                }
                JsIr.ELEM_STORE -> {
                    writtenElement(i, facts, ctx)
                    if (ElemForm.isArray(i.a)) facts[element(i, ctx)] = ctx.r(i.inputs[2])
                }
                JsIr.ADD_SLOT -> {
                    val obj = ctx.r(i.inputs[0])
                    val shape = g.data[i.a]
                    val chain = chainOf(g, i.c)
                    val fact = objs(obj)
                    val same = fact != null && fact.shape === shape
                    var known = if (same) SHAPE else 0
                    if (fact != null && fact.extensible) known = known or EXTENSIBLE
                    if (chain == null || (same && fact.chain == chain)) known = known or CHAIN
                    mark(i, known, SHAPE or EXTENSIBLE or CHAIN)
                    // another object of that shape may be this one, and any other's prototypes may include it: then
                    // the property added hides the one a prototype's slot held for its receivers
                    if (Fresh(obj) in facts) facts.keys.removeIf { k -> k is Key && k.obj === obj && k.chain != null }
                    else {
                        facts.keys.removeIf { it is Load && it.op == JsIr.CHECK_CHAIN }
                        val fresh = facts.keys.mapNotNullTo(HashSet()) { (it as? Fresh)?.v }
                        facts.entries.removeIf { (k, v) -> k is Obj && k.v !== obj && k.v !in fresh && (v as Fact).shape === shape }
                        for (e in facts.entries) {
                            val v = e.value
                            if (e.key is Obj && (v as Fact).chain != null) e.setValue(v.copy(chain = null))
                        }
                        facts.keys.removeIf { k -> k is Key && k.chain != null }
                    }
                    val next = g.data[i.b] as Shape
                    facts[Obj(obj)] = Fact(next, true, chain)
                    // (appended: the last slot of the shape it moved to)
                    facts[Key(obj, propOf(next, next.size - 1), next.size - 1, null)] = ctx.r(i.inputs[1])
                }
                // a new object: extensible (a class's field initializers run code, which may change that)
                JsIr.NEW_THIS -> if (i.a == 0) facts[Obj(i)] = Fact(null, true, null) else ended(i, facts)
                JsIr.NEW_INSTANCE -> {
                    facts[Obj(i)] = Fact(g.data[i.a], true, null)
                    if (i !in merged) facts[Fresh(i)] = true
                }
                JsIr.CHECK_SHAPE -> {
                    val obj = ctx.r(i.inputs[0])
                    val shape = g.data[i.a]
                    val fact = objs(obj)
                    if (fact != null && fact.shape === shape) ctx.drop(obj) else facts[Obj(obj)] = Fact(shape, false, null)
                }
                JsIr.CHECK_ABSENT -> {
                    val obj = ctx.r(i.inputs[0])
                    val shape = g.data[i.a]
                    val chain = chainOf(g, i.c)
                    val fact = objs(obj)
                    val same = fact != null && fact.shape === shape
                    if (same && (chain == null || fact.chain == chain)) return ctx.drop(obj)
                    i.known = if (same) SHAPE else 0
                    facts[Obj(obj)] = Fact(shape, same && fact.extensible, chain)
                }
                JsIr.ENV_LOAD -> {
                    val k = Env(if (i.inputs.isEmpty()) null else ctx.r(i.inputs[0]), i.a, i.b, i.c and JsIr.ENV_CONSTANT != 0)
                    val held = facts[k] ?: facts[k.copy(constant = !k.constant)]
                    if (held != null) ctx.drop(held as Value) else facts[k] = i
                }
                // a global binding's value, until something writes it or code runs; a constant's for good
                JsIr.LOAD_GLOBAL_LEX -> {
                    val k = global(i)
                    val held = facts[k]
                    if (held != null) ctx.drop(held as Value) else facts[k] = i
                }
                JsIr.STORE_GLOBAL_LEX -> {
                    // (read or written before: initialized, which it stays)
                    if (global(i) in facts) i.state = null
                    facts[global(i)] = ctx.r(i.inputs[1])
                }
                // (an object is `this` as it is: sloppy code boxes what is none)
                JsIr.INLINE_THIS -> if (i.a == 0 && objs(ctx.r(i.inputs[1])) != null) ctx.drop(ctx.r(i.inputs[1])) else ended(i, facts)
                Op.STORE_ENV -> {
                    ended(i, facts)
                    val v = ctx.r(i.inputs[0])
                    if (!(v is Const && v.value === dev.mooner.neonjs.runtime.Uninitialized)) facts[Env(i.inputs.getOrNull(1)?.let { ctx.r(it) }, i.a, i.b, false)] = v
                }
                else -> {
                    ended(i, facts)
                    val k: Any = when (if (i.op == Ir.IS_CLOSURE || i.isTerminator) OpInfo.HOIST_NEVER else g.ops.info(i.op).hoistOf(i)) {
                        OpInfo.HOIST_ALWAYS -> Pure(i.op, i.a, i.b, i.c, i.inputs.map { ctx.r(it) })
                        OpInfo.HOIST_LOAD -> Load(i.op, i.a, i.b, i.c, i.inputs.map { ctx.r(it) })
                        OpInfo.HOIST_ARRAY_LOAD -> Load(i.op, i.a, i.b, i.c, i.inputs.map { ctx.r(it) }, true)
                        else -> return
                    }
                    val held = facts[k]
                    if (held != null) ctx.drop(held as Value) else facts[k] = i
                }
            }
        }

        /** The global binding [i] reads or writes. */
        private fun global(i: Inst): Any = if (i.c == 1) Pure(JsIr.LOAD_GLOBAL_LEX, i.a, i.b, 1, emptyList()) else Load(JsIr.LOAD_GLOBAL_LEX, i.a, i.b, 0, emptyList())

        /** What STORE_SLOT [i] of [obj] ends: what is known of the slot in every object that may be that one. */
        private fun written(i: Inst, obj: Value, facts: HashMap<Any, Any>) {
            val fresh = Fresh(obj) in facts
            fun other(o: Value) = o !== obj && (fresh || Fresh(o) in facts)
            val ends = facts.keys.filter { k ->
                // (a prototype's slot is no object's that nothing holds)
                k is Key && k.slot == i.b && !(if (k.chain != null) fresh && k.obj !== obj else other(k.obj)) ||
                    k is Cell && k.slot == i.b && i.known and NUMBER == 0 && !other(k.obj)
            }
            facts.keys.removeAll(ends.toSet())
        }

        /** What a write of one of [slots] of some object ends (STORE_SLOTS): what is known of them in all that something else holds. */
        private fun writtenIn(slots: IntArray, facts: HashMap<Any, Any>) {
            val fresh = facts.keys.mapNotNullTo(HashSet()) { (it as? Fresh)?.v }
            facts.keys.removeIf { k -> k is Key && k.slot in slots && (k.chain != null || k.obj !in fresh) || k is Cell && k.slot in slots && k.obj !in fresh }
        }

        /** What [i] may end: of objects, of what loads read, of environments. */
        private fun ended(i: Inst, facts: HashMap<Any, Any>) {
            if (!g.ops.keepsObjects(i, kinds)) forgetObjects(facts)
            val f = g.ops.info(i.op).flagsOf(i)
            if (!g.ops.clean(i, kinds)) facts.keys.removeIf { it is Load || it is Element }
            else if (g.ops.writesArray(i, kinds)) facts.keys.removeIf { it is Load && it.ofArray || it is Element }
            else if (f and OpInfo.WRITES_ELEMENT != 0) facts.keys.removeIf { it is Element && !JsOps.keepsElement(it.form, i, false) }
            if (f and OpInfo.WRITES_ENV != 0) facts.keys.removeIf { it is Env && it.slot == i.b }
            if (f and OpInfo.CHANGES_ENV != 0) facts.keys.removeIf { it is Env && it.env == null }
            if (g.ops.runsCode(i, kinds)) facts.keys.removeIf { it is Env && !it.constant }
        }

        /**
         * Whether [i] may change what iterating an array is: it runs code, or writes a property that has to do with that
         * (a value written into a slot, or a property added, is no other's).
         */
        private fun changesIteration(i: Inst): Boolean = when (i.op) {
            JsIr.STORE_SLOT, JsIr.CELL_STORE -> JsIr.iterationSlot(g.data[i.a], i.b)
            JsIr.STORE_SLOTS -> i.b == 1 || (g.data[i.a] as JsIr.SlotCases).let { c -> c.shapes.indices.any { JsIr.iterationSlot(g.data[c.shapes[it]], c.slots[it]) } }
            JsIr.ADD_SLOT -> (g.data[i.b] as Shape).let { JsIr.iterationSlot(it, it.size - 1) }
            JsIr.STORE_GLOBAL_LEX -> false
            else -> !g.ops.keepsObjects(i, kinds)
        }

        override fun loop(i: Inst, facts: HashMap<Any, Any>, ctx: Facts.Ctx, inside: (Value) -> Boolean) {
            escapes(i, facts, ctx, true)
            if (changesIteration(i)) facts.keys.removeIf { it is Iterated }
            // (an object the loop makes: no value from before it is that one)
            if ((i.op == JsIr.STORE_SLOT || i.op == JsIr.ADD_SLOT) && i.inputs[0].let { it is Inst && it.op == JsIr.NEW_INSTANCE && inside(it) }) return
            when (i.op) {
                JsIr.CHECK_NUMBER, JsIr.CHECK_INT32, JsIr.CHECK_STRING, JsIr.LOAD_SLOT, JsIr.SLOT_CELL, JsIr.CELL_LOAD, JsIr.CHECK_SHAPE, JsIr.CHECK_ABSENT -> {}
                JsIr.STORE_SLOT -> written(i, ctx.r(i.inputs[0]), facts)
                JsIr.ELEM_STORE -> writtenElement(i, facts, ctx)
                JsIr.STORE_SLOTS -> if (i.b == 1) ended(i, facts) else writtenIn((g.data[i.a] as JsIr.SlotCases).slots, facts)
                JsIr.CELL_STORE -> facts.keys.removeIf { it is Key && it.slot == i.b }
                JsIr.STORE_GLOBAL_LEX -> facts.remove(global(i))
                // (the object it adds to may be any of its shape, or a prototype of any)
                JsIr.ADD_SLOT -> {
                    facts.keys.removeIf { it is Load && it.op == JsIr.CHECK_CHAIN }
                    val shape = g.data[i.a]
                    val fresh = facts.keys.mapNotNullTo(HashSet()) { (it as? Fresh)?.v }
                    facts.entries.removeIf { (k, v) -> k is Obj && (k.v === ctx.r(i.inputs[0]) || k.v !in fresh) && (v as Fact).shape === shape || k is Key && k.chain != null }
                    for (e in facts.entries) {
                        val v = e.value
                        if (e.key is Obj && (v as Fact).chain != null) e.setValue(v.copy(chain = null))
                    }
                }
                else -> ended(i, facts)
            }
        }
    }

    /**
     * Something may change shapes or run code: what is known of objects goes (number checks stay), but for those nothing
     * else reaches ([Fresh]), whose prototypes only may have changed.
     */
    private fun forgetObjects(facts: HashMap<Any, Any>) {
        val fresh = facts.keys.mapNotNull { (it as? Fresh)?.v }
        if (fresh.isEmpty()) {
            facts.keys.removeIf { it is Obj || it is Key || it is Cell }
            return
        }
        facts.keys.removeIf { it is Obj && it.v !in fresh || it is Key && (it.obj !in fresh || it.chain != null) || it is Cell && it.obj !in fresh }
        for (v in fresh) (facts[Obj(v)] as Fact?)?.let { if (it.chain != null) facts[Obj(v)] = it.copy(chain = null) }
    }

    /** [i] needs no check of [known]; with all of [needed] known, it has no exit. */
    private fun mark(i: Inst, known: Int, needed: Int) {
        i.known = known or (i.known and NUMBER)
        if (known and needed == needed) i.state = null
    }

    /** The prototypes' shapes a check compares (the graph's data [c], an array), or null for none. */
    private fun chainOf(g: Graph, c: Int): List<Any?>? = if (c < 0) null else (g.data[c] as Array<*>).toList()
}
