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
    private const val ALL = ANY or UNINITIALIZED

    /** Whether conditional jump [op] on [v] is always taken (true), never (false), or not known (null). */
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
        val s = sorts(v)
        return if (s and (ALL xor ANY or 32) != 0 || s == 0) null else if (s and taken == s) true else if (s and taken == 0) false else null
    }

    fun initialized(v: Value): Boolean = sorts(v) and UNINITIALIZED == 0

    fun notNullish(v: Value): Boolean = sorts(v).let { it and (UNDEFINED or NULL or UNINITIALIZED or 32) == 0 }

    /** The sorts [v] can be: all that reach it through phis (0: none do). */
    private fun sorts(v: Value): Int {
        if (v !is Phi) return sort(v)
        val seen = HashSet<Value>()
        val work = ArrayDeque<Value>()
        work.add(v)
        var s = 0
        while (work.isNotEmpty()) {
            val x = work.removeLast()
            if (!seen.add(x)) continue
            if (seen.size > MAX_VALUES) return ALL
            if (x is Phi) work.addAll(x.inputs) else s = s or sort(x)
            if (s == ALL) return s
        }
        return s
    }

    private fun sort(v: Value): Int = when (v) {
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
            // (numbers, strings, BigInts, booleans)
            Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.EXP, Op.SHL, Op.SAR, Op.SHR, Op.BAND, Op.BOR, Op.BXOR, Op.NEG, Op.BNOT,
            Op.INC, Op.DEC, Op.TO_NUMBER, Op.TO_NUMERIC, Op.TO_PART, Op.CONCAT, Op.EQ, Op.NE, Op.SEQ, Op.SNE, Op.LT, Op.GT,
            Op.LE, Op.GE, Op.INSTANCEOF, Op.IN, Op.NOT, Op.TYPEOF, JsIr.MATH, JsIr.CHECK_NUMBER, JsIr.CHECK_INT32, JsIr.CHECK_STRING,
            JsIr.CHAR_CODE, JsIr.CHAR_AT, JsIr.LENGTH, JsIr.TYPED_LENGTH, JsIr.TYPEOF_IS, JsIr.INSTANCE_OF, JsIr.PREDICATE,
            JsIr.NUMBER_STRING, JsIr.CELL_LOAD -> PRIMITIVE
            Op.NEW_OBJECT, Op.NEW_OBJECT_LITERAL, Op.NEW_ARRAY, Op.NEW_ARRAY_OF, Op.MAKE_CLOSURE, Op.CREATE_REST, JsIr.NEW_INSTANCE,
            JsIr.NEW_THIS, JsIr.ARRAY_LITERAL, JsIr.CHECK_CLASS -> TRUTHY
            JsIr.DIRECT -> if (dev.mooner.neonjs.builtins.Direct.entries[v.a].result.let { it == 'O' || it == 'U' }) ANY else PRIMITIVE
            JsIr.BUILTIN -> if (v.a == MathIntrinsic.ARRAY_PUSH || v.a == MathIntrinsic.MAP_HAS || v.a == MathIntrinsic.SET_HAS) PRIMITIVE else ANY
            JsIr.PARAM, JsIr.CHECK_TDZ, Op.CALL, Op.NEW, Op.GET_PROP, Op.GET_ELEM, JsIr.LOAD_SLOT, JsIr.ELEM_LOAD, JsIr.ARRAY_ITEM, JsIr.HOST_CALL,
            JsIr.HOST_GET -> ANY
            else -> ALL
        }
        else -> ALL
    }

    private const val MAX_VALUES = 64
}
