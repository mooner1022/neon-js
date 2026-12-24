package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.builtins.Direct
import dev.mooner.neonjs.compiler.ElemForm
import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.jit.JT
import dev.mooner.neonjs.runtime.JSBigInt
import java.math.BigInteger

/**
 * BigInts of 64 bits held as JVM `long`s (docs/OPTIMIZING_TIER.md, "BigInts of 64 bits"). What a BigInt can be follows from
 * the operations that make it ([Range]): `BigInt.asUintN(64, x)`, `x & 0xffn`, a sum of such. One that always is a
 * signed or an unsigned long is held as that ([JT.S64], [JT.U64]), and an object is made of it where something takes it as one
 * (JsIr.BIG_BOX). One that may be larger is computed all the same, as its low 64 bits, where nothing else of it is
 * used: the product in `BigInt.asUintN(64, h * p)`; an exit whose state holds it computes the number (JsIr.HELD_BIG).
 *
 * No profile and no check is involved, but for a loop entered from the interpreter: its registers are held against the
 * kinds (JsKinds.osrCode), so of a value in one no more is taken for granted than its kind says ([Held.fixed]).
 */
internal class BigWords(private val g: Graph, private val kinds: Kinds, private val held: Held) {
    /** The bounds of a BigInt, null where it has none; [NONE] of a value not known to be a BigInt. */
    private class Range(val lo: BigInteger?, val hi: BigInteger?) {
        val signed: Boolean get() = lo != null && hi != null && lo >= LONG_MIN && hi <= LONG_MAX
        val unsigned: Boolean get() = lo != null && hi != null && lo.signum() >= 0 && hi <= WORD_MAX
        val fits: Boolean get() = signed || unsigned
        val finite: Boolean get() = lo != null && hi != null
        val positive: Boolean get() = lo != null && lo.signum() >= 0
        fun join(o: Range) = if (this === NONE || o === NONE) NONE
            else Range(if (lo == null || o.lo == null) null else lo.min(o.lo), if (hi == null || o.hi == null) null else hi.max(o.hi))
        fun same(o: Range) = (this === NONE) == (o === NONE) && lo == o.lo && hi == o.hi
    }

    private val ranges = HashMap<Value, Range>()
    /** What is taken for granted of those a loop may be entered with: what their kinds say. */
    private val entered = HashMap<Value, Range>()
    /** The values held as longs. */
    private val words = LinkedHashSet<Value>()
    private val uses = HashMap<Value, ArrayList<Any>>()

    /** What stands for an instruction of [words] (a phi stays itself). */
    private val raw = HashMap<Value, Value>()

    fun run(): Boolean {
        if (g.blocks.none { b -> b.insts.any { bigInts(it) } }) return false
        for (b in g.blocks) {
            for (p in b.phis) for (v in p.inputs) uses.getOrPut(v) { ArrayList() }.add(p)
            for (i in b.insts) for (v in i.inputs) uses.getOrPut(v) { ArrayList() }.add(i)
        }
        // (a phi held as an object is not known to be a BigInt: nothing holds a loop's register against that)
        val unknown = HashSet<Phi>()
        while (true) {
            analyze(unknown)
            if (enter()) continue
            choose()
            if (words.none { it is Inst }) return false
            if (!unknown.addAll(ranges.keys.filterIsInstance<Phi>().filter { ranges[it] !== NONE && it !in words })) break
            entered.clear()
        }
        rewrite()
        return true
    }

    /** Whether there is anything to look at: an operation with a BigInt for a constant, a builtin that makes one, or an array of them. */
    private fun bigInts(i: Inst) = i.op == JsIr.DIRECT && Direct.entries[i.a].id.let { it == Direct.BIG_INT || it == Direct.AS_INT_N || it == Direct.AS_UINT_N } ||
        element(i) || i.inputs.any { it is Const && it.value is JSBigInt }

    /** Whether [i] reads or writes an element of a typed array of BigInts. */
    private fun element(i: Inst) = (i.op == JsIr.ELEM_LOAD || i.op == JsIr.ELEM_STORE) && ElemForm.isBigInt(i.a)

    // ------------------------------------------------------------------ what the values can be

    private fun range(v: Value): Range? = if (v is Const) (v.value as? JSBigInt)?.let { point(it) } ?: NONE else ranges[v]?.let { if (it === NONE) it else entered[v] ?: it }

    private fun point(b: JSBigInt): Range = if (b.bitLength() > MOST_BITS) UNBOUNDED else b.toBigInteger().let { Range(it, it) }

    /** The ranges of all values, from those of their inputs; a loop's grow by steps ([grown]). [unknown]: phis taken for anything. */
    private fun analyze(unknown: Set<Phi>) {
        ranges.clear()
        val rounds = HashMap<Value, Int>()
        fun put(v: Value, r0: Range): Boolean {
            val old = ranges[v]
            var r = r0
            if (old != null) {
                r = old.join(r)
                if (r.same(old)) return false
                val n = (rounds[v] ?: 0) + 1
                rounds[v] = n
                if (n > 2 && r !== NONE) r = grown(old, r)
            }
            ranges[v] = r
            return true
        }
        do {
            var changed = false
            for (b in g.blocks) {
                for (p in b.phis) {
                    var r: Range? = if (p in unknown) NONE else null
                    if (r == null) for (v in p.inputs) range(v)?.let { x -> r = r?.join(x) ?: x }
                    if (r != null && put(p, r!!)) changed = true
                }
                for (i in b.insts) if (i.hasResult && !i.virtual) of(i)?.let { if (put(i, it)) changed = true }
            }
        } while (changed)
    }

    /** Gives the values a loop may be entered with the range of their kind; whether one was not of it, and all is to be found again. */
    private fun enter(): Boolean {
        var changed = false
        for (v in held.fixed) {
            val r = ranges[v] ?: continue
            if (v is Const || r === NONE) continue
            val had = entered[v]
            val now = if (r.unsigned && (had == null || had === UNSIGNED)) UNSIGNED else if (r.signed && (had == null || had === SIGNED)) SIGNED else UNBOUNDED
            if (now !== had) {
                entered[v] = now
                changed = true
            }
        }
        return changed
    }

    /** [r], which [old] became: a bound that moved is the next of those that matter. */
    private fun grown(old: Range, r: Range): Range = Range(
        if (r.lo == null || r.lo == old.lo) r.lo else if (r.lo >= LONG_MIN) LONG_MIN else null,
        if (r.hi == null || r.hi == old.hi) r.hi else if (r.hi <= LONG_MAX) LONG_MAX else if (r.hi <= WORD_MAX) WORD_MAX else null,
    )

    /** What [i] gives; null: not known yet, for an input is not. */
    private fun of(i: Inst): Range? {
        when (i.op) {
            Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.EXP, Op.BAND, Op.BOR, Op.BXOR, Op.SHL, Op.SAR -> {
                val a = range(i.inputs[0]) ?: return null
                val b = range(i.inputs[1]) ?: return null
                // (a BigInt and anything else: a BigInt or an error, but that a string may be added to one)
                if (a === NONE || b === NONE) {
                    if (a === b || i.op == Op.ADD) return NONE
                    // (whatever is masked)
                    val m = if (a === NONE) b else a
                    return if (i.op == Op.BAND && m.positive) limited(Range(BigInteger.ZERO, m.hi)) else UNBOUNDED
                }
                return limited(binary(i, a, b))
            }
            Op.NEG, Op.BNOT, Op.INC, Op.DEC, Op.TO_NUMERIC -> {
                val a = range(i.inputs[0]) ?: return null
                if (a === NONE) return NONE
                return limited(when (i.op) {
                    Op.NEG -> Range(a.hi?.negate(), a.lo?.negate())
                    Op.BNOT -> Range(a.hi?.not(), a.lo?.not())
                    Op.INC -> Range(a.lo?.add(BigInteger.ONE), a.hi?.add(BigInteger.ONE))
                    Op.DEC -> Range(a.lo?.subtract(BigInteger.ONE), a.hi?.subtract(BigInteger.ONE))
                    else -> a
                })
            }
            JsIr.DIRECT -> {
                val id = Direct.entries[i.a].id
                if (id == Direct.BIG_INT) return if (intOf(i) != null) INT32 else Range(DOUBLE_MOST.negate(), DOUBLE_MOST).takeIf { JT.isNum(kinds.of(i.inputs[0])) } ?: UNBOUNDED
                if (id != Direct.AS_INT_N && id != Direct.AS_UINT_N) return NONE
                val n = bitsOf(i)
                if (n < 0) return UNBOUNDED
                val x = range(i.inputs[1]) ?: return null
                val half = if (id == Direct.AS_UINT_N) BigInteger.ONE.shiftLeft(n) else BigInteger.ONE.shiftLeft(n - 1)
                val r = Range(if (id == Direct.AS_UINT_N) BigInteger.ZERO else half.negate(), half.subtract(BigInteger.ONE))
                // (what is in it already stays as it is)
                return if (x !== NONE && x.finite && x.lo!! >= r.lo && x.hi!! <= r.hi) x else r
            }
            JsIr.ELEM_LOAD -> return if (!element(i)) NONE else if (ElemForm.code(i.a) == ElemForm.BIGINT64) SIGNED else UNSIGNED
            else -> return NONE
        }
    }

    private fun limited(r: Range): Range = Range(r.lo?.takeIf { it.bitLength() <= MOST_BITS }, r.hi?.takeIf { it.bitLength() <= MOST_BITS })

    /** The int32 `BigInt(x)` is made of, if it is of one. */
    private fun intOf(i: Inst): Value? {
        var v = i.inputs[0]
        while (v is Inst && v.op == JsIr.CHECK_NUMBER && kinds.of(v.inputs[0]) == JT.INT) v = v.inputs[0]
        return v.takeIf { kinds.of(it) == JT.INT }
    }

    /** The number of bits of asIntN or asUintN [i], a constant; -1: not one it takes at once. */
    private fun bitsOf(i: Inst): Int {
        val n = (i.inputs[0] as? Const)?.value as? Double ?: return -1
        val least = if (Direct.entries[i.a].id == Direct.AS_UINT_N) 0 else 1
        return if (n.toInt().toDouble() != n || n < least || n > MOST_BITS) -1 else n.toInt()
    }

    /** The count of shift [i] where it can be one only (`64n - 23n`, say), not negative; -1 otherwise. */
    private fun countOf(i: Inst): Int {
        val n = range(i.inputs[1]) ?: return -1
        return if (n.finite && n.lo == n.hi && n.lo!!.signum() >= 0 && n.lo.bitLength() < 31 && n.lo.toInt() <= MOST_BITS) n.lo.toInt() else -1
    }

    private fun binary(i: Inst, a: Range, b: Range): Range {
        fun all(f: (BigInteger, BigInteger) -> BigInteger): Range {
            if (!a.finite || !b.finite) return UNBOUNDED
            val v = listOf(f(a.lo!!, b.lo!!), f(a.lo, b.hi!!), f(a.hi!!, b.lo), f(a.hi, b.hi))
            return Range(v.min(), v.max())
        }
        return when (i.op) {
            Op.ADD -> Range(if (a.lo == null || b.lo == null) null else a.lo.add(b.lo), if (a.hi == null || b.hi == null) null else a.hi.add(b.hi))
            Op.SUB -> Range(if (a.lo == null || b.hi == null) null else a.lo.subtract(b.hi), if (a.hi == null || b.lo == null) null else a.hi.subtract(b.lo))
            Op.MUL -> all { x, y -> x.multiply(y) }
            Op.DIV -> if (!without0(b)) UNBOUNDED else all { x, y -> x.divide(y) }.let { if (it.finite) it.join(ZERO) else it }
            Op.MOD -> {
                // (of the dividend's sign, less than either)
                if (!without0(b)) return UNBOUNDED
                val m = if (b.finite) b.lo!!.abs().max(b.hi!!.abs()).subtract(BigInteger.ONE) else null
                fun least(x: BigInteger?, y: BigInteger?) = if (x == null) y else if (y == null) x else x.min(y)
                Range(if (a.positive) BigInteger.ZERO else least(m, a.lo?.negate()?.max(BigInteger.ZERO))?.negate(),
                    if (a.hi != null && a.hi.signum() <= 0) BigInteger.ZERO else least(m, a.hi))
            }
            Op.BAND -> if (a.positive || b.positive) Range(BigInteger.ZERO, if (!a.positive) b.hi else if (!b.positive) a.hi else if (a.hi == null) b.hi else if (b.hi == null) a.hi else a.hi.min(b.hi))
                else bits(a, b)
            Op.BOR, Op.BXOR -> bits(a, b)
            Op.SHL, Op.SAR -> {
                val n = countOf(i)
                if (n < 0) UNBOUNDED else if (i.op == Op.SHL) Range(a.lo?.shiftLeft(n), a.hi?.shiftLeft(n)) else Range(a.lo?.shiftRight(n), a.hi?.shiftRight(n))
            }
            else -> UNBOUNDED
        }
    }

    /** All of as many bits as [a] and [b] have. */
    private fun bits(a: Range, b: Range): Range {
        if (!a.finite || !b.finite) return UNBOUNDED
        val most = BigInteger.ONE.shiftLeft(maxOf(maxOf(a.lo!!.bitLength(), a.hi!!.bitLength()), maxOf(b.lo!!.bitLength(), b.hi!!.bitLength())))
        return Range(if (a.positive && b.positive) BigInteger.ZERO else most.negate(), most.subtract(BigInteger.ONE))
    }

    private fun without0(r: Range) = r.lo != null && r.lo.signum() > 0 || r.hi != null && r.hi.signum() < 0

    // ------------------------------------------------------------------ which are longs

    private fun known(v: Value) = range(v).let { it != null && it !== NONE }

    /** Whether the bits of [v] can be had: of a constant, an instruction that gives a BigInt, or a phi that is one of [words]. */
    private fun usable(v: Value) = known(v) && (v !is Phi || v in words)

    private fun exact(v: Value) = usable(v) && range(v)!!.fits

    /** Whether [a] and [b] are both signed or both unsigned longs. */
    private fun alike(a: Value, b: Value) = exact(a) && exact(b) && range(a)!!.let { x -> range(b)!!.let { y -> x.signed && y.signed || x.unsigned && y.unsigned } }

    private fun choose() {
        words.clear()
        for (b in g.blocks) {
            for (p in b.phis) if (known(p) && range(p)!!.fits && p.inputs.all { known(it) }) words.add(p)
            for (i in b.insts) if (computed(i)) words.add(i)
        }
        do {
            val before = words.size
            words.removeAll(words.filter { !stays(it) }.toSet())
        } while (words.size != before)
    }

    /** Whether [i] is an operation made on longs here. */
    private fun computed(i: Inst): Boolean {
        val r = range(i) ?: return false
        if (r === NONE || i.virtual) return false
        return when (i.op) {
            // (no error to throw for its size)
            Op.ADD, Op.SUB, Op.MUL, Op.NEG, Op.BNOT, Op.INC, Op.DEC -> r.finite && i.inputs.all { known(it) }
            Op.SHL, Op.SAR -> countOf(i) >= 0 && known(i.inputs[0]) && (i.op == Op.SAR || r.finite)
            Op.BAND, Op.BOR, Op.BXOR, Op.TO_NUMERIC -> i.inputs.all { known(it) }
            Op.DIV, Op.MOD -> r.fits && i.inputs.all { known(it) } && without0(range(i.inputs[1])!!)
            JsIr.ELEM_LOAD -> true
            JsIr.DIRECT -> when (Direct.entries[i.a].id) {
                Direct.BIG_INT -> intOf(i) != null
                Direct.AS_INT_N, Direct.AS_UINT_N -> bitsOf(i) in 0..64 && known(i.inputs[1])
                else -> false
            }
            else -> false
        }
    }

    private fun stays(v: Value): Boolean {
        val fits = range(v)!!.fits
        val us = uses[v].orEmpty()
        if (v is Phi) return v.inputs.all { exact(it) } && v.inputs.any { it is Inst && it in words || it is Phi && it !== v && it in words } && us.any { it !== v && takes(it) }
        v as Inst
        val inputs = when (v.op) {
            JsIr.DIRECT -> v.inputs.size < 2 || usable(v.inputs[1])
            Op.SAR -> exact(v.inputs[0])
            Op.DIV, Op.MOD -> alike(v.inputs[0], v.inputs[1])
            JsIr.ELEM_LOAD -> true
            else -> v.inputs.all { usable(it) }
        }
        return inputs && (fits || v !in held.fixed && us.all { low(it, v) })
    }

    /** Whether [u] takes a long as such. */
    private fun takes(u: Any) = u is Value && u in words || u is Inst && (JT.isCompare(u.op) || u.op == Op.NOT || u.op == Ir.BRANCH || u.op == JsIr.ELEM_STORE && element(u))

    /** Whether [u] uses the low 64 bits of [v] only. */
    private fun low(u: Any, v: Value) = u is Inst && if (u.op == JsIr.ELEM_STORE) element(u) && u.inputs[1] !== v else u in words && when (u.op) {
        Op.SAR, Op.DIV, Op.MOD -> false
        JsIr.DIRECT -> u.inputs[1] === v
        else -> true
    }

    // ------------------------------------------------------------------ the instructions

    private fun kindOf(r: Range): Byte = if (r.signed || !r.unsigned) JT.S64 else JT.U64

    private fun rewrite() {
        for (v in words) if (v is Phi) v.kind = kindOf(range(v)!!)
        // (made before any is filled in: a loop's take each other)
        for (b in g.blocks) for (i in b.insts) if (i in words) raw[i] = made(i)
        val forExits = HashMap<Value, Value>()
        for (i in words) if (i is Inst && range(i)!!.fits) forExits[i] = raw[i]!!
        val exactly = HashMap<Value, Inst>()
        for (i in words) if (i is Inst && !range(i)!!.fits && held.holds(i)) forExits[i] = number(i, exactly)
        for (b in g.blocks) {
            val old = ArrayList(b.insts)
            b.insts.clear()
            for (i in old) {
                val n = raw[i] as Inst?
                if (n != null) {
                    fill(n, i, b)
                    b.insts.add(n)
                    // (a number for exits right after what it is computed from)
                    exactly[i]?.let { it.block = b; b.insts.add(it) }
                } else {
                    val x = taken(i, b) ?: i.also { boxInputs(it, b) }
                    b.insts.add(x)
                    if (x !== i) raw[i] = x
                }
            }
        }
        for (b in g.blocks) for (p in b.phis) for ((k, v) in p.inputs.withIndex()) {
            val pred = b.preds[k]
            if (p in words) p.inputs[k] = bits(v, pred, at(pred), atEnd = true).let { x ->
                if (x.kind == p.kind) x else inst(JsIr.BIG_OP, JsIr.BIG_COPY, p.kind.toInt(), 0, at(pred), x).also { put(it, pred, true) }
            }
            else if (v in words) p.inputs[k] = box(v, pred, at(pred), atEnd = true)
        }
        // (comparisons made here are other instructions too)
        for (b in g.blocks) {
            for (p in b.phis) for ((k, v) in p.inputs.withIndex()) if (v is Inst && v !in words) raw[v]?.let { p.inputs[k] = it }
            for (i in b.insts) for ((k, v) in i.inputs.withIndex()) if (v is Inst && v !in words) raw[v]?.let { i.inputs[k] = it }
            b.entryRegs?.let { e -> for (k in e.indices) raw[e[k]]?.let { e[k] = it } }
        }
        for ((v, n) in raw) if (v !in words) forExits[v] = n
        held.replace(forExits)
    }

    private fun at(b: Block) = b.insts.last()

    private fun put(i: Inst, b: Block, atEnd: Boolean) {
        i.block = b
        if (atEnd) b.insts.add(b.insts.size - 1, i) else b.insts.add(i)
    }

    /** An instruction where [at] is. */
    private fun inst(op: Int, a: Int, b: Int, c: Int, at: Inst, vararg inputs: Value): Inst = Inst(op, arrayOf(*inputs), a, b, c, at.pc, at.stmt).also {
        it.hasResult = true
        it.origin = at.origin
        it.block = at.block
        it.kind = kinds.result(it)
    }

    /** What computes [i] on longs, its inputs yet to come ([fill]). */
    private fun made(i: Inst): Inst {
        val r = range(i)!!
        val kind = kindOf(r).toInt()
        return when (i.op) {
            JsIr.DIRECT -> when (Direct.entries[i.a].id) {
                Direct.BIG_INT -> inst(JsIr.BIG_INT, 0, 0, 0, i, intOf(i)!!)
                Direct.AS_UINT_N -> inst(JsIr.BIG_OP, JsIr.BIG_UNSIGNED, kind, bitsOf(i), i, i.inputs[1])
                else -> inst(JsIr.BIG_OP, JsIr.BIG_SIGNED, kind, bitsOf(i), i, i.inputs[1])
            }
            JsIr.ELEM_LOAD -> inst(i.op, i.a, 1, i.c, i, *i.inputs).also {
                it.state = i.state
                it.known = i.known
                it.relied = i.relied
            }
            Op.TO_NUMERIC -> inst(JsIr.BIG_OP, JsIr.BIG_COPY, kind, 0, i, i.inputs[0])
            Op.SHL -> inst(JsIr.BIG_OP, Op.SHL, kind, minOf(countOf(i), 64), i, i.inputs[0])
            // (`>>>`'s code: of an unsigned one)
            Op.SAR -> inst(JsIr.BIG_OP, if (range(i.inputs[0])!!.signed) Op.SAR else Op.SHR, kind, minOf(countOf(i), 64), i, i.inputs[0])
            Op.DIV, Op.MOD -> inst(JsIr.BIG_OP, i.op, kind, if (i.inputs.all { range(it)!!.signed }) 0 else 1, i, i.inputs[0], i.inputs[1])
            else -> inst(JsIr.BIG_OP, i.op, kind, 0, i, *i.inputs)
        }
    }

    private fun fill(n: Inst, i: Inst, b: Block) {
        if (n.op == JsIr.ELEM_LOAD) boxInputs(n, b)
        else if (n.op != JsIr.BIG_INT) for ((k, v) in n.inputs.withIndex()) n.inputs[k] = bits(v, b, i, false)
        n.block = b
    }

    /** The bits of [v], read of it at the end of [b] (or before the jump that ends it) where it is an object. */
    private fun bits(v: Value, b: Block, at: Inst, atEnd: Boolean): Value =
        if (v in words) raw[v] ?: v else inst(JsIr.BIG_BITS, 0, kindOf(range(v)!!).toInt(), 0, at, v).also { put(it, b, atEnd) }

    private fun box(v: Value, b: Block, at: Inst, atEnd: Boolean): Inst = inst(JsIr.BIG_BOX, 0, 0, 0, at, raw[v] ?: v).also { put(it, b, atEnd) }

    /** What stands for [i], which takes BigInts and gives none: made on longs; null: as it is. */
    private fun taken(i: Inst, b: Block): Inst? {
        val v = i.inputs.firstOrNull() ?: return null
        when {
            JT.isCompare(i.op) -> {
                val w = i.inputs[1]
                if (v !in words && w !in words || !alike(v, w)) return null
                return inst(JsIr.BIG_COMPARE, i.op, if (range(v)!!.signed && range(w)!!.signed) 0 else 1, 0, i, bits(v, b, i, false), bits(w, b, i, false)).also { it.block = b }
            }
            i.op == Op.NOT && v in words -> return inst(JsIr.BIG_COMPARE, Op.SEQ, 0, 1, i, raw[v] ?: v).also { it.block = b }
            i.op == Ir.BRANCH && v in words && (i.a == Op.JUMP_IF_TRUE || i.a == Op.JUMP_IF_FALSE) -> {
                i.inputs[0] = inst(JsIr.BIG_COMPARE, Op.SNE, 0, 1, i, raw[v] ?: v).also { put(it, b, false) }
                return i
            }
            i.op == JsIr.ELEM_STORE && element(i) && usable(i.inputs[2]) -> {
                val x = bits(i.inputs[2], b, i, false)
                i.inputs[2] = NO_BITS
                boxInputs(i, b)
                i.inputs[2] = x
                return i
            }
            i.op == JsIr.DIRECT && Direct.entries[i.a].id == Direct.NUMBER && v in words -> return inst(JsIr.BIG_NUMBER, 0, 0, 0, i, raw[v] ?: v).also { it.block = b }
        }
        return null
    }

    private fun boxInputs(i: Inst, b: Block) {
        if (i.virtual) {
            // (made at exits: of the values as they are held)
            for ((k, v) in i.inputs.withIndex()) if (v in words) i.inputs[k] = raw[v] ?: v
            return
        }
        for ((k, v) in i.inputs.withIndex()) if (v in words) {
            val x = box(v, b, i, false)
            for (j in k until i.inputs.size) if (i.inputs[j] === v) i.inputs[j] = x
        }
    }

    /** The number whose low bits [i] is, for exits. */
    private fun number(i: Inst, made: HashMap<Value, Inst>): Inst = made[i] ?: run {
        val n = if (i.op == Op.SHL) 1 else i.inputs.size
        val inputs = Array(n) { k ->
            val v = i.inputs[k]
            if (v is Inst && v in words && !range(v)!!.fits) number(v, made) else raw[v] ?: v
        }
        inst(JsIr.HELD_BIG, i.op, 0, if (i.op == Op.SHL) countOf(i) else 0, i, *inputs).also {
            it.virtual = true
            it.kind = JT.ANY
            made[i] = it
        }
    }

    companion object {
        private val NO_BITS = Const(null)
        private val LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE)
        private val LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE)
        private val WORD_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)
        private val DOUBLE_MOST = BigInteger.ONE.shiftLeft(1024)
        /** Of a number computed by its low bits only, for no operation on it to be one that fails or takes long. */
        private const val MOST_BITS = 4096
        private val NONE = Range(null, null)
        private val UNBOUNDED = Range(null, null)
        private val ZERO = Range(BigInteger.ZERO, BigInteger.ZERO)
        private val SIGNED = Range(LONG_MIN, LONG_MAX)
        private val UNSIGNED = Range(BigInteger.ZERO, WORD_MAX)
        private val INT32 = Range(BigInteger.valueOf(Int.MIN_VALUE.toLong()), BigInteger.valueOf(Int.MAX_VALUE.toLong()))
    }
}
