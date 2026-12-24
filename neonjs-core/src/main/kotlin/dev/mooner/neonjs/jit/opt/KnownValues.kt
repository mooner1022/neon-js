package dev.mooner.neonjs.jit.opt

import dev.mooner.neonjs.compiler.Op
import dev.mooner.neonjs.runtime.JSObject
import dev.mooner.neonjs.runtime.MathIntrinsic
import dev.mooner.neonjs.runtime.Null
import dev.mooner.neonjs.runtime.Undefined
import dev.mooner.neonjs.runtime.Uninitialized

/**
 * What a value can be as far as the instructions that make it say: a constant's own sort, the sorts an operation's
 * result can have, all of a phi's inputs'. In a body compiled inlined the arguments are values of the caller, often
 * constants or left out, so that the tests of a default value, `??` or `?.` go one way ([goes]) and its variables are
 * known to be initialized ([initialized]).
 */
internal object KnownValues {
    private const val UNDEFINED = 1
    private const val NULL = 2
    /** `false`, 0, NaN, "" and 0n; every other value but these and undefined and null (document.all is [ANY]'s). */
    private const val FALSY = 4
    private const val TRUTHY = 8
    private const val UNINITIALIZED = 16
    private const val PRIMITIVE = FALSY or TRUTHY
    /** A value of the program: any but the mark of a variable not initialized. */
    private const val ANY = UNDEFINED or NULL or FALSY or TRUTHY or 32
    const val ALL = ANY or UNINITIALIZED

    /**
     * Whether conditional jump [op] on [v] is always taken (true), never (false), or not known (null). What was asked is
     * relied on where the answer is known, here and below: the checks that say what [v] is stay (Inst.relied).
     */
    fun goes(op: Int, v: Value): Boolean? {
        val taken = when (op) {
            Op.JUMP_IF_TRUE -> TRUTHY
            Op.JUMP_IF_FALSE -> UNDEFINED or NULL or FALSY
            Op.JUMP_IF_NULLISH -> UNDEFINED or NULL
            Op.JUMP_IF_NOT_NULLISH -> FALSY or TRUTHY
            Op.JUMP_IF_UNDEFINED -> UNDEFINED
            Op.JUMP_IF_NOT_UNDEFINED -> NULL or FALSY or TRUTHY
            else -> return null
        }
        val guards = ArrayList<Inst>()
        return isOf(taken, sorts(v, guards))?.also { relyOn(guards) }
    }

    /** Whether conditional jump [op] is taken for a value that [before] was [taken] for, or not; null: not known. */
    fun goesAfter(op: Int, before: Int, taken: Boolean): Boolean? = if (op == before) taken else if (op == opposite(before)) !taken else null

    /** The conditional jump taken for just the values [op] is not taken for. */
    private fun opposite(op: Int): Int = when (op) {
        Op.JUMP_IF_TRUE -> Op.JUMP_IF_FALSE
        Op.JUMP_IF_FALSE -> Op.JUMP_IF_TRUE
        Op.JUMP_IF_NULLISH -> Op.JUMP_IF_NOT_NULLISH
        Op.JUMP_IF_NOT_NULLISH -> Op.JUMP_IF_NULLISH
        Op.JUMP_IF_UNDEFINED -> Op.JUMP_IF_NOT_UNDEFINED
        Op.JUMP_IF_NOT_UNDEFINED -> Op.JUMP_IF_UNDEFINED
        else -> -1
    }

    private fun relyOn(guards: List<Inst>) {
        for (i in guards) i.relied = true
    }

    /** Whether a value of the sorts [s] is of [wanted]: true or false for all of them, or null. */
    private fun isOf(wanted: Int, s: Int): Boolean? =
        if (s and (ALL xor ANY or 32) != 0 || s == 0) null else if (s and wanted == s) true else if (s and wanted == 0) false else null

    fun initialized(v: Value): Boolean = isNone(UNINITIALIZED, v)

    fun notNullish(v: Value): Boolean = isNone(UNDEFINED or NULL or UNINITIALIZED or 32, v)

    /** Whether [v] is no object, by what makes it (a phi by its inputs, [depth] deep). */
    fun primitive(v: Value, depth: Int): Boolean = when {
        v is Const -> v.value !is dev.mooner.neonjs.runtime.JSObject
        // (its inputs come after the graph is built)
        v is Phi -> depth > 0 && v.inputs.isNotEmpty() && v.inputs.all { it === v || primitive(it, depth - 1) }
        v !is Inst -> false
        else -> when (v.op) {
            Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.EXP, Op.SHL, Op.SAR, Op.SHR, Op.BAND, Op.BOR, Op.BXOR, Op.EQ, Op.NE, Op.SEQ, Op.SNE, Op.LT, Op.GT,
            Op.LE, Op.GE, Op.NEG, Op.BNOT, Op.NOT, Op.INC, Op.DEC, Op.TO_NUMBER, Op.TO_NUMERIC, Op.TYPEOF, Op.CONCAT, Op.TO_PART, Op.INSTANCEOF, Op.IN,
            JsIr.MATH, JsIr.LENGTH, JsIr.CHECK_NUMBER, JsIr.CHECK_STRING, JsIr.CHECK_INT32, JsIr.CHAR_CODE, JsIr.CHAR_AT, JsIr.NUMBER_STRING -> true
            JsIr.DIRECT -> dev.mooner.neonjs.builtins.Direct.entries[v.a].result != 'O'
            else -> false
        }
    }

    private fun isNone(sorts: Int, v: Value): Boolean {
        val guards = ArrayList<Inst>()
        return (sorts(v, guards) and sorts == 0).also { if (it) relyOn(guards) }
    }

    /** The sorts [v] can be: all that reach it through phis (0: none do). The checks that say so are added to [guards]. */
    private fun sorts(v: Value, guards: ArrayList<Inst>): Int {
        if (v !is Phi) return sort(v, guards)
        val seen = HashSet<Value>()
        val work = ArrayDeque<Value>()
        work.add(v)
        var s = 0
        while (work.isNotEmpty()) {
            val x = work.removeLast()
            if (!seen.add(x)) continue
            if (seen.size > MAX_VALUES) return ALL
            // (a loop's, while the graph is built: what reaches it is not known yet)
            if (x is Phi && x.inputs.isEmpty()) return ALL
            if (x is Phi) work.addAll(x.inputs) else s = s or sort(x, guards)
            if (s == ALL) return s
        }
        return s
    }

    /**
     * What a comparison or a negation of values known gives: TRUTHY or FALSY, or both. (Of the operands that are phis
     * nothing is asked: one may be this instruction's own.)
     */
    private fun result(v: Inst, guards: ArrayList<Inst>, depth: Int): Int {
        val a = v.inputs[0]
        fun of(x: Value) = if (x is Phi || depth == MAX_DEPTH) ALL else sort(x, guards, depth + 1)
        val known: Boolean? = if (v.op == Op.NOT) isOf(UNDEFINED or NULL or FALSY, of(a)) else {
            val b = v.inputs[1]
            val x = (a as? Const)?.value
            val y = (b as? Const)?.value
            if (x is Double && y is Double) when (v.op) {
                Op.LT -> x < y
                Op.GT -> x > y
                Op.LE -> x <= y
                Op.GE -> x >= y
                Op.SEQ, Op.EQ -> x == y
                else -> x != y
            }
            else if (x !== Undefined && x !== Null && y !== Undefined && y !== Null) null
            else {
                // an operand that is undefined or null, and what the other can be
                val s = of(if (y === Undefined || y === Null) a else b)
                val c = if (y === Undefined || y === Null) y else x
                val equal = when (v.op) {
                    Op.SEQ, Op.SNE -> isOf(if (c === Undefined) UNDEFINED else NULL, s)
                    Op.EQ, Op.NE -> isOf(UNDEFINED or NULL, s)
                    else -> null
                }
                if (v.op == Op.SNE || v.op == Op.NE) equal?.not() else equal
            }
        }
        return if (known == null) PRIMITIVE else if (known) TRUTHY else FALSY
    }

    private fun sort(v: Value, guards: ArrayList<Inst>, depth: Int = 0): Int = when (v) {
        is Const -> when (val c = v.value) {
            Undefined -> UNDEFINED
            Null -> NULL
            Uninitialized -> UNINITIALIZED
            is Boolean -> if (c) TRUTHY else FALSY
            is Double -> if (c == 0.0 || c != c) FALSY else TRUTHY
            is String -> if (c.isEmpty()) FALSY else TRUTHY
            is JSObject -> if (c.special and JSObject.HTMLDDA == 0) TRUTHY else ANY
            else -> if (c == null) ALL else ANY
        }
        is Inst -> when (v.op) {
            Op.EQ, Op.NE, Op.SEQ, Op.SNE, Op.LT, Op.GT, Op.LE, Op.GE, Op.NOT -> result(v, guards, depth)
            // (numbers, strings, BigInts, booleans)
            Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.EXP, Op.SHL, Op.SAR, Op.SHR, Op.BAND, Op.BOR, Op.BXOR, Op.NEG, Op.BNOT,
            Op.INC, Op.DEC, Op.TO_NUMBER, Op.TO_NUMERIC, Op.TO_PART, Op.CONCAT, Op.INSTANCEOF, Op.IN, Op.TYPEOF, JsIr.MATH,
            JsIr.CHAR_CODE, JsIr.TYPEOF_IS, JsIr.INSTANCE_OF, JsIr.ELEM_IN, JsIr.PREDICATE, JsIr.NUMBER_STRING, JsIr.ONE_OF -> PRIMITIVE
            // (`s[i]`, which exits where there is no character, undefined there)
            JsIr.CHAR_AT -> if (v.a == JsIr.CHAR_OPEN) PRIMITIVE or UNDEFINED else PRIMITIVE.also { if (v.a == 1) guards.add(v) }
            // (what passed an exit, the instruction's own)
            JsIr.CHECK_NUMBER, JsIr.CHECK_INT32, JsIr.CHECK_STRING, JsIr.LENGTH, JsIr.TYPED_LENGTH, JsIr.CELL_LOAD -> PRIMITIVE.also { guards.add(v) }
            JsIr.CHECK_CLASS -> TRUTHY.also { guards.add(v) }
            JsIr.ARRAY_PROTO -> TRUTHY
            JsIr.CHECK_TDZ -> ANY.also { guards.add(v) }
            Op.NEW_OBJECT, Op.NEW_OBJECT_LITERAL, Op.NEW_ARRAY, Op.NEW_ARRAY_OF, Op.TEMPLATE_OBJECT, Op.MAKE_CLOSURE, Op.CREATE_REST, JsIr.NEW_INSTANCE,
            JsIr.NEW_THIS, JsIr.ARRAY_LITERAL -> TRUTHY
            JsIr.DIRECT -> if (dev.mooner.neonjs.builtins.Direct.entries[v.a].result.let { it == 'O' || it == 'U' }) ANY else PRIMITIVE
            JsIr.BUILTIN -> if (v.a == MathIntrinsic.ARRAY_PUSH || v.a == MathIntrinsic.MAP_HAS || v.a == MathIntrinsic.SET_HAS) PRIMITIVE else ANY
            JsIr.PARAM, Op.CALL, Op.NEW, Op.GET_PROP, Op.GET_ELEM, JsIr.LOAD_SLOT, JsIr.LOAD_SLOTS, JsIr.ELEM_LOAD, JsIr.ARRAY_ITEM, JsIr.HOST_CALL, JsIr.CALL_LIST,
            JsIr.HOST_GET -> ANY
            else -> ALL
        }
        else -> ALL
    }

    /**
     * What the code takes for granted of [v] whatever its kind, for JitRt.osrKinds ([holds]): the sorts it can be, and
     * [STRING] where it is a string; [ALL]: nothing.
     */
    fun assumed(v: Value): Int = when {
        // (an object of a class: no register is held against that)
        v is Inst && v.op == JsIr.CHECK_CLASS -> 0
        JsIr.isString(v) -> PRIMITIVE or STRING
        else -> sorts(v, ArrayList())
    }

    /** Whether [v] is as [assumed] says. */
    fun holds(v: Any?, assumed: Int): Boolean = assumed and sortOf(v) != 0 && (assumed and STRING == 0 || v is CharSequence)

    /** The sort of value [v] of an interpreter's register (0: none was put there). */
    private fun sortOf(v: Any?): Int = when (v) {
        null -> 0
        Undefined -> UNDEFINED
        Null -> NULL
        Uninitialized -> UNINITIALIZED
        is Boolean -> if (v) TRUTHY else FALSY
        is Double -> if (v == 0.0 || v != v) FALSY else TRUTHY
        is CharSequence -> if (v.isEmpty()) FALSY else TRUTHY
        is dev.mooner.neonjs.runtime.JSBigInt -> if (v.isZero) FALSY else TRUTHY
        is JSObject -> if (v.special and JSObject.HTMLDDA == 0) TRUTHY else 32
        else -> TRUTHY
    }

    const val STRING = 64
    private const val MAX_VALUES = 64
    private const val MAX_DEPTH = 8
}
