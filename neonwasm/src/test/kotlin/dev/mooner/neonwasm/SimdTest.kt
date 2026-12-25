package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.runtime.VmConfig
import dev.mooner.neonwasm.WasmBytes.I32
import dev.mooner.neonwasm.WasmBytes.I64
import dev.mooner.neonwasm.WasmBytes.body
import dev.mooner.neonwasm.WasmBytes.bytes
import dev.mooner.neonwasm.WasmBytes.code
import dev.mooner.neonwasm.WasmBytes.export
import dev.mooner.neonwasm.WasmBytes.exports
import dev.mooner.neonwasm.WasmBytes.funcType
import dev.mooner.neonwasm.WasmBytes.funcs
import dev.mooner.neonwasm.WasmBytes.importFunc
import dev.mooner.neonwasm.WasmBytes.imports
import dev.mooner.neonwasm.WasmBytes.module
import dev.mooner.neonwasm.WasmBytes.types
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * The vector instructions (docs/NEONWASM.md, "SIMD") where the spec's tests (test/core/simd, which [SpecTest] runs in
 * every execution mode) do not reach: the tables of [Simd] against the functions of [SimdOps], and a v128 where it is
 * two slots among other values (parameters, locals, a branch's value, a call of the host, a global) and where it
 * crosses to the host as a [V128].
 */
@Timeout(120)
class SimdTest {
    private companion object {
        const val V128 = 0x7B

        /** Words whose lanes are what the instructions treat apart: zeros, ones, the signs' edges, NaNs, infinities. */
        val WORDS = longArrayOf(
            0L, -1L, 1L, 0x0123456789ABCDEFL, Long.MIN_VALUE, Long.MAX_VALUE,
            0x7F80FF017FFF8000L, 0x80007FFF00FF807FuL.toLong(), 0x7FC000003F800000L, 0x7FF8000000000000L,
            0xFFF0000000000000uL.toLong(), 0x7FF0000000000001L, 0xC0000000BF800000uL.toLong(), 0x00000020FFFFFFE1L,
        )

        /**
         * The arithmetic of two float operands, by its lanes' bits. Where both operands of a lane are NaNs, wasm leaves
         * open which quiet NaN the result is, and the JVM chooses: an addition returns its first operand's payload or
         * its second's as the JVM's interpreter or one of its compilers runs it, so two calls of one function can
         * differ there (and did, when the function was compiled between them).
         */
        val EITHER_NAN = Regex("f(32|64)(Add|Sub|Mul|Div|Min|Max)")
        const val QUIET32 = 0x7FC00000
        const val QUIET64 = 0x7FF8000000000000L

        /**
         * The result [r] of one of [EITHER_NAN] on [x] and [y], lanes of [bits] bits: a lane whose operands are both
         * NaNs is the canonical NaN where it is a quiet one, and every other lane is as it is.
         */
        fun eitherNaN(r: Long, x: Long, y: Long, bits: Int): Long {
            if (bits == 64) {
                val both = Double.fromBits(x).isNaN() && Double.fromBits(y).isNaN()
                return if (both && r and QUIET64 == QUIET64) QUIET64 else r
            }
            var out = r
            for (shift in intArrayOf(0, 32)) {
                val both = Float.fromBits((x ushr shift).toInt()).isNaN() && Float.fromBits((y ushr shift).toInt()).isNaN()
                val quiet = (r ushr shift).toInt() and QUIET32 == QUIET32
                if (both && quiet) out = (out and (0xFFFFFFFFL shl shift).inv()) or (QUIET32.toLong() shl shift)
            }
            return out
        }
    }

    /**
     * An instruction is three things that have to be one: the function [Simd.NAME] names, which compiled code calls;
     * the one the interpreter's dispatcher of its kind calls for its opcode; and [Simd.descriptor]'s type of it.
     */
    @Test
    fun anInstructionsFunctionIsTheOneTheInterpreterCalls() {
        val ops = Class.forName("dev.mooner.neonwasm.SimdOps")
        var checked = 0
        for (sub in 0..0xFF) {
            val kind = Simd.KIND[sub].toInt()
            val name = Simd.NAME[sub] ?: continue
            val d = Simd.descriptor(kind)
            val params = d.substring(1, d.indexOf(')'))
            val types = params.map { if (it == 'I') Int::class.javaPrimitiveType!! else Long::class.javaPrimitiveType!! }.toTypedArray()
            val named = ops.getDeclaredMethod(name, *types)
            assertEquals(if (d.endsWith(")I")) Int::class.javaPrimitiveType else Long::class.javaPrimitiveType, named.returnType, name)
            // (0 where two calls return the same bits, whatever the operands)
            val lanes = EITHER_NAN.matchEntire(name)?.groupValues?.get(1)?.toInt() ?: 0
            for (x in WORDS) for (y in WORDS) {
                val dispatched: Any = when (kind) {
                    Simd.W1 -> SimdOps.w1(sub, x)
                    Simd.W2 -> SimdOps.w2(sub, x, y)
                    Simd.TEST -> SimdOps.test(sub, x, y)
                    Simd.ZERO2, Simd.NARROW -> SimdOps.pair(sub, x, y)
                    Simd.SHIFT -> SimdOps.shift(sub, x, y.toInt())
                    Simd.LOAD_EXT, Simd.LOAD_SPLAT, Simd.SPLAT, Simd.LOW, Simd.HIGH -> SimdOps.half(sub, x.toInt())
                    Simd.MUL_LOW, Simd.MUL_HIGH -> SimdOps.mul(sub, x.toInt(), y.toInt())
                    // (the interpreter calls these two by their names)
                    Simd.SWIZZLE, Simd.SHUFFLE -> continue
                    else -> throw AssertionError("0x${Integer.toHexString(sub)}: a function for kind $kind")
                }
                val args = arrayOf<Any>(x, y).copyOf(params.length).mapIndexed { k, v -> if (params[k] == 'I') (v as Long).toInt() else v }
                val called = named.invoke(null, *args.toTypedArray())
                if (lanes == 0) assertEquals(called, dispatched, "$name($x, $y)")
                else assertEquals(eitherNaN(called as Long, x, y, lanes), eitherNaN(dispatched as Long, x, y, lanes), "$name($x, $y)")
            }
            checked++
        }
        // (of the 236 instructions, those a function computes a word of: the rest are moves, constants and accesses)
        assertEquals(205, checked)
    }

    /** What the tables say of an instruction is of one kind of instruction: no lane, access or scalar where it has none. */
    @Test
    fun theTablesAgree() {
        for (sub in 0..0xFF) {
            val kind = Simd.KIND[sub].toInt()
            val hex = "0x" + Integer.toHexString(sub)
            val access = kind in setOf(Simd.LOAD, Simd.LOAD_EXT, Simd.LOAD_SPLAT, Simd.LOAD_ZERO, Simd.STORE, Simd.LOAD_LANE, Simd.STORE_LANE)
            assertEquals(access, Simd.NATURAL[sub].toInt() != 0, "$hex: an access")
            val scalar = kind in setOf(Simd.SPLAT, Simd.EXTRACT, Simd.REPLACE)
            assertEquals(scalar, Simd.SCALAR[sub] != 0, "$hex: a scalar")
            val immediates = when (kind) {
                Simd.CONST, Simd.SHUFFLE -> 4
                Simd.LOAD_LANE, Simd.STORE_LANE -> 2
                Simd.EXTRACT, Simd.REPLACE -> 1
                else -> if (access) 1 else 0
            }
            assertEquals(immediates, Simd.IMMS[sub].toInt(), "$hex: immediates")
            if (kind == 0) assertEquals(null, Simd.NAME[sub], hex)
        }
    }

    private val modes = listOf(
        "interpreter" to { config(Jit.MODE_INTERPRETER, false) },
        "compiled" to { config(Jit.MODE_COMPILED, false) },
        "compiled, tier" to { config(Jit.MODE_COMPILED, true) },
        "adaptive, tier" to { config(Jit.MODE_ADAPTIVE, true) },
    )

    private fun config(mode: Int, tier: Boolean) = VmConfig().apply {
        executionMode = mode
        tier2 = tier
    }

    /**
     * - `pick(a, c, b)`: a v128 before and after an i32 among the parameters and the locals, selected, kept in a
     *   local, passed to the host and returned by it, written to a global and read from it, and a branch's value;
     * - `sum(n)`: a loop that adds to a v128 local, which moves to compiled code while it runs.
     */
    private val module: ByteArray = module(
        types(
            funcType(listOf(V128, I32, V128), listOf(V128)),
            funcType(listOf(V128), listOf(V128)),
            funcType(listOf(I32), listOf(I64)),
        ),
        imports(importFunc("env", "swap", 1)),
        funcs(0, 2),
        // g: mut v128 = (1, 2)
        WasmBytes.section(6, WasmBytes.vec(listOf(bytes(V128, 1, 0xFD, 0x0C, 1, 0, 0, 0, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0x0B)))),
        exports(export("pick", ExternKind.FUNC, 1), export("sum", ExternKind.FUNC, 2), export("g", ExternKind.GLOBAL, 0)),
        code(
            // locals: a c b | t:v128 k:i32
            body(listOf(1 to V128, 1 to I32), bytes(
                0x20, 0, 0x20, 2, 0x20, 1, 0x1B, // c ? a : b
                0x22, 3, // t = that
                0x10, 0, 0x24, 0, // g = swap(t)
                0x20, 1, 0x41, 1, 0x6A, 0x21, 4, // k = c + 1
                0x02, V128,
                0x20, 3, 0x20, 4, 0x41, 1, 0x46, 0x0D, 0, // t, where k == 1
                0x1A, 0x23, 0, // g otherwise
                0x0B,
                0x0B,
            )),
            // locals: n | i acc:v128
            body(listOf(1 to I32, 1 to V128), bytes(
                0x03, 0x40,
                0x20, 2, 0x20, 1, 0xAD, 0xFD, 0x12, 0xFD, 0xCE, 0x01, 0x21, 2, // acc = i64x2.add(acc, i64x2.splat(u64(i)))
                0x20, 1, 0x41, 1, 0x6A, 0x22, 1, 0x20, 0, 0x49, 0x0D, 0, // while (++i < n)
                0x0B,
                0x20, 2, 0xFD, 0x1D, 0, 0x20, 2, 0xFD, 0x1D, 1, 0x7C, // acc's two lanes, added
                0x0B,
            )),
        ),
    )

    @Test
    fun aV128IsTwoSlotsAmongOtherValuesAndAV128ToTheHost() {
        val a = V128(0x1111111111111111L, 0x2222222222222222L)
        val b = V128(-3L, 0x7FF8000000000001L)
        for ((name, config) in modes) {
            var seen: V128? = null
            val swap = HostFunction(FuncType(intArrayOf(ValType.V128), intArrayOf(ValType.V128))) { args ->
                val v = args[0] as V128
                seen = v
                arrayOf(V128(v.hi, v.lo))
            }
            val inst = WasmContext(config()).instantiate(WasmModule.decode(module)) { _, _ -> swap }
            val g = inst.global("g")!!
            assertEquals(V128(1, 2), g.value, name)
            repeat(3) {
                assertEquals(b, inst.function("pick")!!.call(a, 0, b)[0], "pick of the second, $name")
                assertEquals(b, seen, name)
                assertEquals(V128(b.hi, b.lo), g.value, name)
                assertEquals(V128(a.hi, a.lo), inst.function("pick")!!.call(a, 5, b)[0], "pick of the first, $name")
                assertEquals(a, seen, name)
                assertEquals(300_000L * 299_999L, inst.function("sum")!!.call(300_000)[0], "sum, $name")
            }
            g.value = a
            assertEquals(a, g.value, name)
            assertThrows(IllegalArgumentException::class.java, { inst.function("pick")!!.call(1L, 0, b) }, name)
            assertEquals(0, inst.context.agent.depth, name)
        }
    }
}
