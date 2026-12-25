package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.runtime.VmConfig
import dev.mooner.neonwasm.WasmBytes.F32
import dev.mooner.neonwasm.WasmBytes.F64
import dev.mooner.neonwasm.WasmBytes.I32
import dev.mooner.neonwasm.WasmBytes.I64
import dev.mooner.neonwasm.WasmBytes.body
import dev.mooner.neonwasm.WasmBytes.bytes
import dev.mooner.neonwasm.WasmBytes.cat
import dev.mooner.neonwasm.WasmBytes.code
import dev.mooner.neonwasm.WasmBytes.export
import dev.mooner.neonwasm.WasmBytes.exports
import dev.mooner.neonwasm.WasmBytes.funcType
import dev.mooner.neonwasm.WasmBytes.funcs
import dev.mooner.neonwasm.WasmBytes.importFunc
import dev.mooner.neonwasm.WasmBytes.imports
import dev.mooner.neonwasm.WasmBytes.memory
import dev.mooner.neonwasm.WasmBytes.module
import dev.mooner.neonwasm.WasmBytes.types
import dev.mooner.neonwasm.WasmBytes.u32
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * Every load and store at the edges of memory and far past them, and with memories that grow or have no bytes: the
 * interpreter's results and traps in compiled code too, whose accesses the JVM may not check (RawMemory:
 * `-Pneonwasm.rawMemory=true` makes them so here as on ART).
 */
@Timeout(120)
class WasmMemoryTest {
    private companion object {
        const val PAGE = 65536
        val LOADS = 0x28..0x35
        val STORES = 0x36..0x3E
        val OFFSETS = listOf(0, 1, PAGE - 8, PAGE - 1, PAGE, Int.MAX_VALUE, Int.MIN_VALUE, -8, -1)

        fun type(op: Int) = when (op) {
            0x28, in 0x2C..0x2F, 0x36, 0x3A, 0x3B -> I32
            0x2A, 0x38 -> F32
            0x2B, 0x39 -> F64
            else -> I64
        }

        fun size(op: Int) = when (op) {
            0x29, 0x2B, 0x37, 0x39 -> 8
            0x28, 0x2A, 0x34, 0x35, 0x36, 0x38, 0x3E -> 4
            0x2E, 0x2F, 0x32, 0x33, 0x3B, 0x3D -> 2
            else -> 1
        }

        /** The functions `load(address)` or `store(address, value)` of [op], one for each of [OFFSETS]. */
        fun accesses(op: Int, pages: Int): ByteArray {
            val t = type(op)
            val load = op in LOADS
            return module(
                types(if (load) funcType(listOf(I32), listOf(t)) else funcType(listOf(I32, t), listOf())),
                funcs(*IntArray(OFFSETS.size)), memory(pages, 3),
                exports(export("memory", ExternKind.MEMORY, 0), *OFFSETS.indices.map { export("f$it", ExternKind.FUNC, it) }.toTypedArray()),
                code(*OFFSETS.map { o ->
                    body(listOf(), cat(if (load) bytes(0x20, 0, op, 0) else bytes(0x20, 0, 0x20, 1, op, 0), u32(o), bytes(0x0B)))
                }.toTypedArray()),
            )
        }

        fun context(mode: Int) = WasmContext(VmConfig().apply { executionMode = mode; tier2 = true })

        /**
         * - `grow(n)`: stores 7 at the first address past memory once it has grown, and loads it;
         * - `call(a)`: calls `env.grow`, then loads `a`, in a loop that loaded 0 before;
         * - `loop(a, n)`: n loads of the one address `a` + 0xFFFFFFF0: nothing in the loop changes it.
         */
        val growing = module(
            types(funcType(listOf(I32), listOf(I32)), funcType(listOf(), listOf()), funcType(listOf(I32, I32), listOf(I32))),
            imports(importFunc("env", "grow", 1)),
            funcs(0, 0, 2), memory(1, 4),
            exports(export("memory", ExternKind.MEMORY, 0), export("grow", ExternKind.FUNC, 1), export("call", ExternKind.FUNC, 2), export("loop", ExternKind.FUNC, 3)),
            code(
                body(listOf(1 to I32), bytes(
                    0x41, 0, 0x28, 2, 0, 0x1A, // the bytes read before
                    0x3F, 0, 0x41, 16, 0x74, 0x21, 1, 0x20, 0, 0x40, 0, 0x1A,
                    0x20, 1, 0x41, 7, 0x36, 2, 0, 0x20, 1, 0x28, 2, 0, 0x0B,
                )),
                body(listOf(2 to I32), bytes(
                    0x03, 0x40,
                    0x41, 0, 0x28, 2, 0, 0x1A, 0x10, 0,
                    0x20, 1, 0x20, 0, 0x28, 2, 0, 0x6A, 0x21, 1,
                    0x20, 0, 0x41, 5, 0x36, 2, 0,
                    0x20, 2, 0x41, 1, 0x6A, 0x22, 2, 0x41, 2, 0x48, 0x0D, 0, 0x0B,
                    0x20, 1, 0x0B,
                )),
                body(listOf(1 to I32), cat(
                    bytes(0x03, 0x40, 0x20, 1, 0x45, 0x45, 0x04, 0x40, 0x20, 2, 0x20, 0, 0x28, 0), u32(-16),
                    bytes(0x6A, 0x21, 2, 0x20, 1, 0x41, 1, 0x6B, 0x21, 1, 0x0C, 1, 0x0B, 0x0B, 0x20, 2, 0x0B),
                )),
            ),
        )
    }

    @Test
    fun everyAccessAtEveryEdge() {
        val addresses = listOf(0, 1, 7, 8, PAGE - 9, PAGE - 8, PAGE - 7, PAGE - 4, PAGE - 3, PAGE - 2, PAGE - 1, PAGE, 2 * PAGE - 1,
            Int.MAX_VALUE, Int.MIN_VALUE, -PAGE, -9, -8, -4, -2, -1)
        for (pages in listOf(0, 1, 2)) for (op in LOADS + STORES) {
            val m = WasmModule.decode(accesses(op, pages))
            for (mode in listOf(Jit.MODE_INTERPRETER, Jit.MODE_COMPILED)) {
                val i = context(mode).instantiate(m)
                val mem = i.memory("memory")!!
                for ((k, off) in OFFSETS.withIndex()) for (a in addresses) {
                    val what = "0x${op.toString(16)} of ${a.toUInt()} + ${off.toUInt()}, $pages pages, mode $mode"
                    for (n in mem.bytes.indices) mem.bytes[n] = (n * 31 + (n shr 8) + 129).toByte()
                    val before = mem.bytes.copyOf()
                    val ea = (a.toLong() and 0xFFFFFFFFL) + (off.toLong() and 0xFFFFFFFFL)
                    val f = i.function("f$k")!!
                    val bits = 0x8182838485868788uL.toLong()
                    val value: Any = when (type(op)) {
                        I32 -> bits.toInt()
                        I64 -> bits
                        F32 -> Float.fromBits(bits.toInt())
                        else -> Double.fromBits(bits)
                    }
                    val run = { if (op in LOADS) f.call(a) else f.call(a, value) }
                    if (ea + size(op) > before.size) {
                        assertEquals("out of bounds memory access", assertThrows(WasmTrap::class.java, { run() }, what).message, what)
                        assertArrayEquals(before, mem.bytes, what)
                        continue
                    }
                    val at = ea.toInt()
                    if (op in LOADS) {
                        var w = 0L
                        for (n in size(op) - 1 downTo 0) w = (w shl 8) or (before[at + n].toLong() and 0xFF)
                        val signed = op in setOf(0x2C, 0x2E, 0x30, 0x32, 0x34)
                        if (signed) w = w shl (64 - 8 * size(op)) shr (64 - 8 * size(op))
                        val got = when (val r = run()[0]) {
                            is Int -> r.toLong() and 0xFFFFFFFFL
                            is Long -> r
                            is Float -> r.toRawBits().toLong() and 0xFFFFFFFFL
                            else -> (r as Double).toRawBits()
                        }
                        assertEquals(if (type(op) == I32 || type(op) == F32) w and 0xFFFFFFFFL else w, got, what)
                    } else {
                        run()
                        for (n in 0 until size(op)) before[at + n] = (bits ushr (8 * n)).toByte()
                        assertArrayEquals(before, mem.bytes, what)
                    }
                }
            }
        }
    }

    @Test
    fun aMemoryThatGrows() {
        for (mode in listOf(Jit.MODE_INTERPRETER, Jit.MODE_COMPILED)) {
            lateinit var i: WasmInstance
            val context = context(mode)
            i = context.instantiate(WasmModule.decode(growing)) { _, _ ->
                HostFunction(FuncType(intArrayOf(), intArrayOf())) { i.memory("memory")!!.grow(1, context.agent); null }
            }
            assertEquals(7, i.function("grow")!!.call(1)[0], "mode $mode")
            assertEquals(2, i.memory("memory")!!.pages)
            // (the third page is there after the first turn's call, the fourth after the second's)
            assertEquals(5, i.function("call")!!.call(2 * PAGE)[0], "mode $mode")
            assertEquals(4, i.memory("memory")!!.pages)
            assertEquals("out of bounds memory access", assertThrows(WasmTrap::class.java) { i.function("grow")!!.call(1) }.message)
        }
    }

    /** An address the loop does not change, 4 GB past memory: checked before it is read, however often, or not read at all. */
    @Test
    fun aLoopsAddressOutOfBounds() {
        for (mode in listOf(Jit.MODE_INTERPRETER, Jit.MODE_COMPILED)) {
            val f = context(mode).instantiate(WasmModule.decode(growing)) { _, _ -> HostFunction(FuncType(intArrayOf(), intArrayOf())) { null } }.function("loop")!!
            repeat(3000) {
                assertEquals(0, f.call(-1, 0)[0])
                assertEquals("out of bounds memory access", assertThrows(WasmTrap::class.java) { f.call(-1, 1000) }.message)
            }
        }
    }

    /**
     * A float held as one, since an instruction makes it one on another path (WasmKinds.join), keeps the bits it had where
     * none did, a signaling NaN's too: `f(bits, n)`, n times the f64 of `bits` doubled; `g`, the f32.
     */
    @Test
    fun aFloatNothingComputedKeepsItsBits() {
        fun doubling(t: Int, from: Int, add: Int, to: Int) = body(listOf(1 to t), bytes(
            0x20, 0, from, 0x21, 2,
            0x02, 0x40, 0x03, 0x40, 0x20, 1, 0x45, 0x0D, 1, 0x20, 2, 0x20, 2, add, 0x21, 2, 0x20, 1, 0x41, 1, 0x6B, 0x21, 1, 0x0C, 0, 0x0B, 0x0B,
            0x20, 2, to, 0x0B,
        ))
        val m = WasmModule.decode(module(
            types(funcType(listOf(I64, I32), listOf(I64)), funcType(listOf(I32, I32), listOf(I32))),
            funcs(0, 1), exports(export("f", ExternKind.FUNC, 0), export("g", ExternKind.FUNC, 1)),
            code(doubling(F64, 0xBF, 0xA0, 0xBD), doubling(F32, 0xBE, 0x92, 0xBC)),
        ))
        for (mode in listOf(Jit.MODE_INTERPRETER, Jit.MODE_COMPILED)) {
            val i = context(mode).instantiate(m)
            val f = i.function("f")!!
            val g = i.function("g")!!
            repeat(3000) {
                for (b in longArrayOf(0x7FF0000000000001L, -0xFFFFFFFFFFFFFL, 0x7FF8000000001234L, Long.MIN_VALUE, 1L, 0x3FF0000000000000L)) {
                    assertEquals(b, f.call(b, 0)[0], "mode $mode")
                    if (!Double.fromBits(b).isNaN()) assertEquals((Double.fromBits(b) * 8).toRawBits(), f.call(b, 3)[0], "mode $mode")
                }
                for (b in intArrayOf(0x7F800001, -0x7FFFFF, 0x7FC01234, Int.MIN_VALUE, 1, 0x3F800000)) {
                    assertEquals(b, g.call(b, 0)[0], "mode $mode")
                    if (!Float.fromBits(b).isNaN()) assertEquals((Float.fromBits(b) * 8).toRawBits(), g.call(b, 3)[0], "mode $mode")
                }
            }
        }
    }
}
