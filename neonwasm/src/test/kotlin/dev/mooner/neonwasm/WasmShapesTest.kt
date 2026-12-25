package dev.mooner.neonwasm

import dev.mooner.neonjs.runtime.VmConfig
import dev.mooner.neonjs.jit.CodeDefiner
import dev.mooner.neonjs.jit.CodeDefiners
import dev.mooner.neonjs.jit.GeneratedClass
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.T2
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
import dev.mooner.neonwasm.WasmBytes.memory
import dev.mooner.neonwasm.WasmBytes.module
import dev.mooner.neonwasm.WasmBytes.s32
import dev.mooner.neonwasm.WasmBytes.types
import dev.mooner.neonwasm.WasmBytes.u32
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/** Functions of different modules that differ in constants and offsets share a class ([WasmShapes]), and give what the interpreter gives. */
class WasmShapesTest {
    /** The platform's definer, counting the classes it is given; what is kept of functions compiled before is a definer's own, so each test has one. */
    private class Counting(private val by: CodeDefiner = CodeDefiners.default) : CodeDefiner by by {
        val classes = AtomicInteger()

        // (the JIT has a definer define a class to see that it works, before the first function's)
        private fun count(name: String) {
            if ("T2" in name) classes.incrementAndGet()
        }

        override fun define(name: String, bytes: ByteArray, parent: ClassLoader): Class<*> {
            count(name)
            return by.define(name, bytes, parent)
        }

        override fun defineOnce(name: String, bytes: ByteArray, parent: ClassLoader): Class<*> {
            count(name)
            return by.defineOnce(name, bytes, parent)
        }

        override fun defineAll(classes: List<GeneratedClass>, parent: ClassLoader): List<Class<*>> {
            for (c in classes) count(c.name)
            return by.defineAll(classes, parent)
        }
    }

    private fun config(mode: Int, definer: Counting) = VmConfig().apply {
        executionMode = mode
        tier2 = true
        backgroundJit = false
        codeDefiner = definer
    }

    /** Whether the classes made can be told by the functions called: not where a mode of testing makes more, or none until they are hot. */
    private val counted = !T2.STRESS && WasmContext(config(Jit.MODE_COMPILED, Counting())).config.executionMode == Jit.MODE_COMPILED

    private fun instance(module: ByteArray, definer: Counting, mode: Int = Jit.MODE_COMPILED) =
        WasmContext(config(mode, definer)).instantiate(WasmModule.decode(module))

    private fun f64(v: Double) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(v).array()

    /** Of the constants, `f(p)`: a loop that loads and stores at [offset] of p and at [offset2], and mixes the others in. */
    private fun f(offset: Int, offset2: Int, a: Int, b: Int, c: Int, d: Double, turns: Int, types: ByteArray = types(funcType(listOf(I32), listOf(I64)))): ByteArray = module(
        types, funcs(0), memory(1), exports(export("f", ExternKind.FUNC, 0)),
        code(body(listOf(1 to I32, 1 to I64, 1 to F64), cat(
            bytes(0x03, 0x40),
            // s = s * 31 + load64(p + offset) + load8_u(p + offset2)
            bytes(0x20, 2, 0x42, 31, 0x7E, 0x20, 0, 0x29, 0), u32(offset), bytes(0x7C, 0x20, 0, 0x31, 0), u32(offset2), bytes(0x7C),
            // s ^= extend((i * a + b) >> (c & 31)); store16(p + offset, s); x += d
            bytes(0x20, 1, 0x41), s32(a), bytes(0x6C, 0x41), s32(b), bytes(0x6A, 0x41), s32(c), bytes(0x75, 0xAC, 0x85, 0x21, 2),
            bytes(0x20, 0, 0x20, 2, 0x3D, 0), u32(offset),
            bytes(0x20, 3, 0x44), f64(d), bytes(0xA0, 0x21, 3),
            // i += 1; if (i < turns) continue
            bytes(0x20, 1, 0x41, 1, 0x6A, 0x22, 1, 0x41), s32(turns), bytes(0x49, 0x0D, 0, 0x0B),
            // s ^ bits(x)
            bytes(0x20, 2, 0x20, 3, 0xBD, 0x85, 0x0B),
        ))),
    )

    private val addresses = intArrayOf(0, 8, 65520, 65528, 65529, 65535, Int.MAX_VALUE, Int.MIN_VALUE, -8, -1)

    /** What `f` gives for every address, or its trap's message. */
    private fun run(inst: WasmInstance): List<Any?> = addresses.map { a ->
        try {
            inst.function("f")!!.call(a)[0]
        } catch (e: WasmTrap) {
            e.message
        }
    }

    private fun check(module: ByteArray, definer: Counting): WasmInstance {
        val inst = instance(module, definer)
        assertEquals(run(instance(module, Counting(), Jit.MODE_INTERPRETER)), run(inst))
        return inst
    }

    @Test
    fun functionsThatDifferInConstantsShareAClass() {
        val d = Counting()
        val live = ArrayList<WasmInstance>()
        fun classes(n: Int, module: ByteArray, why: String) {
            live.add(check(module, d))
            if (counted) assertEquals(n, d.classes.get(), why)
        }
        classes(1, f(0, 9, 3, 100, 1, 0.5, 5), "the first function")
        classes(1, f(0, 9, 3, 100, 1, 0.5, 5), "the same again")
        classes(2, f(16, 9, 5, 100, 1, 0.5, 5), "an offset and a constant differ: a class with fields for them")
        for ((o, a) in listOf(0 to 0, 65528 to -1, 65535 to Int.MIN_VALUE, 65536 to 7, 0x7FFFFFFF to 1, Int.MIN_VALUE to 2, -8 to 3, -1 to 4)) {
            classes(2, f(o, 9, a, 100, 1, 0.5, 5), "others at offset $o")
        }
        classes(3, f(16, 65530, 5, 100, 1, -0.0, 5), "one that was the same so far")
        classes(3, f(32, 1, 6, 100, 1, Double.NaN, 5), "any of the four")
        classes(4, f(32, 1, 6, -7, 33, 1e300, 9), "the rest")
        classes(4, f(1, 2, 3, 4, 5, 6.0, 7), "all that can differ do")
        // the first one still is what it was
        assertEquals(run(instance(f(0, 9, 3, 100, 1, 0.5, 5), Counting(), Jit.MODE_INTERPRETER)), run(instance(f(0, 9, 3, 100, 1, 0.5, 5), d)))
        for ((k, inst) in live.withIndex()) if (inst.context.jit) assertNotNull(inst.module.codes[0].unit.compiled, "the code of $k")
    }

    /** Every load and store with its offset in a field, at the memory's ends and past them: what the interpreter reads, writes and traps at. */
    @Test
    fun everyAccessTakesItsOffsetFromAField() {
        val types = intArrayOf(I32, I64, F32, F64, I32, I32, I32, I32, I64, I64, I64, I64, I64, I64, I32, I64, F32, F64, I32, I32, I64, I64, I64) // 0x28..0x3E
        val values = mapOf<Int, Any>(I32 to 0x11223344, I64 to 0x1122334455667788L, F32 to 1.5f, F64 to -2.5)
        val pattern = ByteArray(32) { (0x81 + 7 * it).toByte() }
        val d = Counting()
        for (op in 0x28..0x3E) {
            val type = types[op - 0x28]
            val store = op >= 0x36
            fun module(offset: Int) = module(
                types(if (store) funcType(listOf(I32, type), listOf()) else funcType(listOf(I32), listOf(type))), funcs(0), memory(1),
                exports(export("f", ExternKind.FUNC, 0), export("memory", ExternKind.MEMORY, 0)),
                code(body(listOf(), cat(if (store) bytes(0x20, 0, 0x20, 1) else bytes(0x20, 0), bytes(op, 0), u32(offset), bytes(0x0B)))),
                WasmBytes.section(11, WasmBytes.vec(listOf(0, 65536 - 32).map { at -> cat(bytes(0, 0x41), s32(at), bytes(0x0B), u32(pattern.size), pattern) })),
            )
            fun run(offset: Int, mode: Int, d: Counting): Pair<List<Any?>, ByteArray> {
                val inst = instance(module(offset), d, mode)
                val f = inst.function("f")!!
                val out = intArrayOf(0, 1, 24, 65536 - offset - 8, 65536 - offset - 4, 65536 - offset - 2, 65536 - offset - 1, 65536 - offset, 65535, Int.MAX_VALUE, Int.MIN_VALUE, -offset, -1).map { a ->
                    try {
                        if (store) f.call(a, values[type]).size else f.call(a)[0]
                    } catch (e: WasmTrap) {
                        e.message
                    }
                }
                return out to inst.memory("memory")!!.bytes
            }
            val before = d.classes.get()
            for (offset in intArrayOf(0, 1, 8, 65528, 65535, 65536, 0x7FFFFFF8, 0x7FFFFFFF, Int.MIN_VALUE, -8, -1)) {
                val (expected, memory) = run(offset, Jit.MODE_INTERPRETER, Counting())
                val (got, bytes) = run(offset, Jit.MODE_COMPILED, d)
                assertEquals(expected, got, "opcode $op at offset $offset")
                assertEquals(memory.contentHashCode(), bytes.contentHashCode(), "the memory after opcode $op at offset $offset")
            }
            // (one with the offset in it and one with a field, but where another opcode's code is the same)
            if (counted) assertTrue(d.classes.get() - before <= 2, "opcode $op: ${d.classes.get() - before} classes")
        }
    }

    /** Constants that had one value in the functions so far have one field: one where they differ needs a class of its own. */
    @Test
    fun constantsOfOneValueThatComeToDifferAreToldApart() {
        val d = Counting()
        val live = listOf(f(8, 8, 8, 8, 1, 1.0, 3), f(16, 16, 16, 16, 1, 1.0, 3), f(24, 24, 24, 24, 1, 1.0, 3)).map { check(it, d) }
        if (counted) assertEquals(2, d.classes.get())
        check(f(32, 40, 32, 48, 1, 1.0, 3), d)
        if (counted) assertEquals(3, d.classes.get())
        assertEquals(3, live.size)
    }

    @Test
    fun functionsOfOtherTypesAreNotTheSame() {
        val d = Counting()
        val one = check(f(8, 8, 8, 8, 1, 1.0, 3), d)
        val other = check(f(8, 8, 8, 8, 1, 1.0, 3, types(funcType(listOf(I32), listOf(I64)), funcType(listOf(), listOf()))), d)
        val module = f(8, 8, 8, 8, 1, 1.0, 3)
        // in the interpreter's mode no code is given to a function, whatever was compiled before
        val interpreted = instance(module, d, Jit.MODE_INTERPRETER)
        run(interpreted)
        if (!interpreted.context.jit) assertNull(interpreted.module.codes[0].unit.compiled)
        assertEquals(1, one.module.codes.size)
        assertEquals(1, other.module.codes.size)
    }

    /** `f(p)`: a chain of [n] steps, each with constants of its own from [seed]: more than a method holds, so it is split. */
    private fun large(n: Int, seed: Int): ByteArray {
        val o = java.io.ByteArrayOutputStream()
        for (k in 0 until n) {
            val c = (seed * 0x9E3779B9.toInt() + k * 31) * (if (k % 3 == 0) 1 else 0) + k
            // if (s & 1) s = rotl(s, 7) ^ c else s = s + load32(p + c & 1023) * 5
            o.write(bytes(0x20, 1, 0x41, 1, 0x71, 0x04, 0x40))
            o.write(bytes(0x20, 1, 0x41, 7, 0x77, 0x41)); o.write(s32(c)); o.write(bytes(0x73, 0x21, 1, 0x05))
            o.write(bytes(0x20, 1, 0x20, 0, 0x28, 0)); o.write(u32(c and 1023)); o.write(bytes(0x41, 5, 0x6C, 0x6A, 0x41)); o.write(s32(k)); o.write(bytes(0x6A, 0x21, 1, 0x0B))
        }
        o.write(bytes(0x20, 1, 0xAC, 0x0B))
        return module(
            types(funcType(listOf(I32), listOf(I64))), funcs(0), memory(1), exports(export("f", ExternKind.FUNC, 0)),
            code(body(listOf(1 to I32), o.toByteArray())), WasmBytes.data(0, ByteArray(1100) { (it * 37).toByte() }),
        )
    }

    @Test
    fun aSplitFunctionReadsItsFieldsInEveryPart() {
        val d = Counting()
        val live = (1..5).map { check(large(600, it), d) }
        if (counted) assertEquals(2, d.classes.get())
        assertEquals(5, live.size)
    }

    /** Past the fields a class may have, each function is compiled for itself. */
    @Test
    fun aFunctionOfTooManyConstantsIsCompiledForItself() {
        val d = Counting()
        fun many(seed: Int) = module(
            types(funcType(listOf(I32), listOf(I64))), funcs(0), exports(export("f", ExternKind.FUNC, 0)),
            code(body(listOf(), cat((0 until 2100).map { k ->
                cat(bytes(0x20, 0, 0x41, 3, 0x77, 0x41), s32(seed * 0x01000193 + k * 7919), bytes(0x73, 0x21, 0)) // p = rotl(p, 3) ^ c
            } + bytes(0x20, 0, 0xAC, 0x0B)))),
        )
        val live = (1..3).map { check(many(it), d) }
        if (counted) assertEquals(3, d.classes.get())
        assertEquals(3, live.size)
    }
}
