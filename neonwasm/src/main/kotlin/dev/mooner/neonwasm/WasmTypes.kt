package dev.mooner.neonwasm

/**
 * Value types, as their binary encodings (WebAssembly 2.0, §5.3.1). Kept as Ints everywhere: the validator's operand
 * stack holds them, with [UNKNOWN] for a value of unreachable code.
 */
object ValType {
    const val I32 = 0x7F
    const val I64 = 0x7E
    const val F32 = 0x7D
    const val F64 = 0x7C
    const val V128 = 0x7B
    const val FUNCREF = 0x70
    const val EXTERNREF = 0x6F
    /** The operand of unreachable code: matches any type (the validation algorithm's "Unknown"). */
    const val UNKNOWN = -1

    @JvmStatic fun isNum(t: Int) = t == I32 || t == I64 || t == F32 || t == F64
    @JvmStatic fun isRef(t: Int) = t == FUNCREF || t == EXTERNREF
    @JvmStatic fun isValue(t: Int) = isNum(t) || isRef(t) || t == V128

    /** The slots of the value stack a value of type [t] takes: a v128 two (its low 64 bits, then its high), any other one. */
    @JvmStatic fun slots(t: Int) = if (t == V128) 2 else 1

    /** The slots values of [types] take. */
    @JvmStatic fun slots(types: IntArray): Int {
        var n = types.size
        for (t in types) if (t == V128) n++
        return n
    }

    /** [types] slot by slot: each half of a v128 an i64. ([types] itself where none is a v128.) */
    @JvmStatic internal fun slotTypes(types: IntArray): IntArray {
        val n = slots(types)
        if (n == types.size) return types
        val out = IntArray(n)
        var k = 0
        for (t in types) {
            if (t == V128) { out[k++] = I64; out[k++] = I64 } else out[k++] = t
        }
        return out
    }

    @JvmStatic fun name(t: Int): String = when (t) {
        I32 -> "i32"
        I64 -> "i64"
        F32 -> "f32"
        F64 -> "f64"
        V128 -> "v128"
        FUNCREF -> "funcref"
        EXTERNREF -> "externref"
        UNKNOWN -> "unknown"
        else -> "0x" + Integer.toHexString(t)
    }
}

/** A function type: its parameters' and results' value types. Equal by structure, as call_indirect compares them. */
class FuncType(@JvmField val params: IntArray, @JvmField val results: IntArray) {
    /** The slots of the value stack the parameters take, and the results ([ValType.slots]). */
    @JvmField val paramSlots: Int = ValType.slots(params)
    @JvmField val resultSlots: Int = ValType.slots(results)
    /** The parameters and the results slot by slot ([ValType.slotTypes]). */
    @JvmField internal val paramSlotTypes: IntArray = ValType.slotTypes(params)
    @JvmField internal val resultSlotTypes: IntArray = ValType.slotTypes(results)

    /** Whether compiled code calls a function of this type with its arguments as JVM parameters ([WasmCode]). */
    @JvmField internal val direct: Boolean =
        paramSlots <= WasmCode.MAX_SLOTS && resultSlots <= 1 && params.none(ValType::isRef) && results.none(ValType::isRef)

    override fun equals(other: Any?) =
        other === this || other is FuncType && params.contentEquals(other.params) && results.contentEquals(other.results)

    override fun hashCode() = params.contentHashCode() * 31 + results.contentHashCode()

    override fun toString() = "(func" + params.joinToString("") { " (param ${ValType.name(it)})" } +
        results.joinToString("") { " (result ${ValType.name(it)})" } + ")"

    companion object {
        @JvmField val EMPTY = FuncType(IntArray(0), IntArray(0))
    }
}

/**
 * A v128 (the SIMD proposal's vector of 128 bits) as [WasmFunction.call] takes and gives one, and a global's value:
 * its low 64 bits and its high 64, lane 0 the lowest bits of [lo].
 */
class V128(@JvmField val lo: Long, @JvmField val hi: Long) {
    override fun equals(other: Any?) = other === this || other is V128 && lo == other.lo && hi == other.hi

    override fun hashCode() = lo.hashCode() * 31 + hi.hashCode()

    override fun toString() = "v128 0x%016x%016x".format(hi, lo)
}

/** Limits of a table (elements) or a memory (pages): unsigned 32-bit values, [max] -1 where there is none. */
class Limits(@JvmField val min: Long, @JvmField val max: Long) {
    val hasMax: Boolean get() = max >= 0

    /** Import matching (§4.5.2): at least as large, and a maximum where the import has one, no larger. */
    fun matches(required: Limits) = min >= required.min && (!required.hasMax || hasMax && max <= required.max)

    override fun toString() = if (hasMax) "$min $max" else "$min"
}

class TableType(@JvmField val elemType: Int, @JvmField val limits: Limits)
class MemType(@JvmField val limits: Limits)
class GlobalType(@JvmField val valType: Int, @JvmField val mutable: Boolean)

/** The kinds of imports and exports, as encoded. */
object ExternKind {
    const val FUNC = 0
    const val TABLE = 1
    const val MEMORY = 2
    const val GLOBAL = 3

    fun name(k: Int) = when (k) {
        FUNC -> "func"
        TABLE -> "table"
        MEMORY -> "memory"
        GLOBAL -> "global"
        else -> "kind $k"
    }
}

/** Base of NeonWasm's errors. */
open class WasmException(message: String) : RuntimeException(message)

/** A module's binary is not well-formed (decoding, §5). */
class WasmMalformedException(message: String) : WasmException(message)

/** A module is well-formed but not valid (validation, §3). */
class WasmInvalidException(message: String) : WasmException(message)

/** A module's imports cannot be resolved or do not match (instantiation, §4.5.4 steps 1-4). */
class WasmLinkException(message: String) : WasmException(message)

/**
 * A trap (§4.4.1): execution stopped by an instruction, a segment out of bounds during instantiation, or the call
 * stack exhausted. Code past the trap does not run; what it changed in memories, tables and globals stays.
 */
class WasmTrap(message: String) : WasmException(message)
