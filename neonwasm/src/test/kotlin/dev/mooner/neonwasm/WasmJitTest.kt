package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.CodeDefiners
import dev.mooner.neonjs.jit.CompiledCode
import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.SplitProfile
import dev.mooner.neonjs.jit.VmDeopt
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.jit.opt.T2Code
import dev.mooner.neonjs.runtime.VmConfig
import dev.mooner.neonwasm.WasmBytes.F32
import dev.mooner.neonwasm.WasmBytes.F64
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
import dev.mooner.neonwasm.WasmBytes.memory
import dev.mooner.neonwasm.WasmBytes.module
import dev.mooner.neonwasm.WasmBytes.types
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * Compiled code against the interpreter (docs/NEONWASM.md §2, "Compiled code"): the same functions in each execution
 * mode, loops that move to compiled code while they run (on-stack replacement) and from the baseline to the tier's
 * code, and traps that leave compiled code. The spec tests run in each mode too (`-Pneonwasm.executionMode`); these
 * are the paths their short functions do not take.
 */
@Timeout(120)
class WasmJitTest {
    private companion object {
        const val EXTERNREF = 0x6F

        /**
         * - `types(n, r)`: a loop over a local of every type, with a call of the host in it;
         * - `nested(n)`: a loop in a loop, a value beneath both on the operand stack, the outer one with a result;
         * - `table(n)`: a loop whose back edges are a `br_table`'s, with a local it reads and never uses;
         * - `div(n)`: a loop that divides by zero in its last iteration; `load(a)`: a load at `a`;
         * - `dead(n)`: a loop in a loop that reads, for nothing, a local the outer one writes (at the inner loop's
         *   header the local's value is one nothing uses: what a move to the tier's code there passes for it).
         */
        val bytes: ByteArray = module(
            types(
                funcType(listOf(I32, EXTERNREF), listOf(F64)),
                funcType(listOf(I32), listOf()),
                funcType(listOf(I32), listOf(I32)),
            ),
            imports(importFunc("env", "tick", 1)),
            funcs(0, 2, 2, 2, 2, 2),
            memory(1),
            exports(
                export("types", ExternKind.FUNC, 1), export("nested", ExternKind.FUNC, 2), export("table", ExternKind.FUNC, 3),
                export("div", ExternKind.FUNC, 4), export("load", ExternKind.FUNC, 5), export("dead", ExternKind.FUNC, 6),
            ),
            code(
                // locals: n r | i a:i64 x:f32 y:f64 q:externref
                body(listOf(1 to I32, 1 to I64, 1 to F32, 1 to F64, 1 to EXTERNREF), bytes(
                    0x03, 0x40,
                    0x20, 3, 0x42, 31, 0x7E, 0x20, 2, 0xAD, 0x7C, 0x21, 3, // a = a * 31 + u64(i)
                    0x20, 4, 0x43, 0, 0, 0, 0x3F, 0x92, 0x21, 4, // x += 0.5
                    0x20, 5, 0x20, 4, 0xBB, 0x44, 0, 0, 0, 0, 0, 0, 0xD0, 0x3F, 0xA2, 0xA0, 0x21, 5, // y += f64(x) * 0.25
                    0x20, 1, 0x21, 6, // q = r
                    0x20, 2, 0x10, 0, // tick(i)
                    0x20, 2, 0x20, 6, 0xD1, 0x41, 1, 0x6A, 0x6A, 0x22, 2, // i += ref.is_null(q) + 1
                    0x20, 0, 0x48, 0x0D, 0, // while (i < n)
                    0x0B,
                    0x20, 5, 0x20, 3, 0xB9, 0xA0, // y + f64(a)
                    0x0B,
                )),
                // locals: n | i j s
                body(listOf(3 to I32), bytes(
                    0x41, 0xE8, 0x07, // 1000, beneath the loops
                    0x03, 0x7F,
                    0x41, 0, 0x21, 2, // j = 0
                    0x03, 0x40,
                    0x20, 3, 0x20, 1, 0x20, 2, 0x73, 0x6A, 0x21, 3, // s += i ^ j
                    0x20, 2, 0x41, 1, 0x6A, 0x22, 2, 0x41, 0xE4, 0x00, 0x48, 0x0D, 0, // while (++j < 100)
                    0x0B,
                    0x20, 1, 0x41, 1, 0x6A, 0x22, 1, 0x20, 0, 0x48, 0x0D, 0, // while (++i < n)
                    0x20, 3,
                    0x0B,
                    0x6A,
                    0x0B,
                )),
                // locals: n | i s d
                body(listOf(3 to I32), bytes(
                    0x02, 0x40, 0x03, 0x40,
                    0x20, 3, 0x1A, 0x20, 1, 0x21, 3, // d read and dropped, then d = i
                    0x20, 2, 0x20, 1, 0x41, 3, 0x71, 0x6A, 0x21, 2, // s += i & 3
                    0x20, 1, 0x41, 1, 0x6A, 0x22, 1, 0x20, 0, 0x4E, 0x0D, 1, // if (++i >= n) break
                    0x20, 1, 0x41, 1, 0x71, 0x0E, 2, 0, 0, 1, // br_table (i & 1): the loop, the loop, else out
                    0x0B, 0x0B,
                    0x20, 2,
                    0x0B,
                )),
                // locals: n | i s
                body(listOf(2 to I32), bytes(
                    0x03, 0x40,
                    0x20, 2, 0x41, 0xE8, 0x07, 0x20, 0, 0x20, 1, 0x6B, 0x6D, 0x6A, 0x21, 2, // s += 1000 / (n - i)
                    0x20, 1, 0x41, 1, 0x6A, 0x22, 1, 0x20, 0, 0x4C, 0x0D, 0, // while (++i <= n)
                    0x0B,
                    0x20, 2,
                    0x0B,
                )),
                body(listOf(), bytes(0x20, 0, 0x28, 2, 0, 0x0B)),
                // locals: n | i j s d
                body(listOf(4 to I32), bytes(
                    0x03, 0x40,
                    0x41, 0, 0x21, 2, // j = 0
                    0x03, 0x40,
                    0x20, 4, 0x1A, // d read and dropped
                    0x20, 3, 0x20, 2, 0x6A, 0x21, 3, // s += j
                    0x20, 2, 0x41, 1, 0x6A, 0x22, 2, 0x41, 0x32, 0x48, 0x0D, 0, // while (++j < 50)
                    0x0B,
                    0x20, 1, 0x21, 4, // d = i
                    0x20, 1, 0x41, 1, 0x6A, 0x22, 1, 0x20, 0, 0x48, 0x0D, 0, // while (++i < n)
                    0x0B,
                    0x20, 3,
                    0x0B,
                )),
            ),
        )

        fun types(n: Int, r: Any?): Double {
            var i = 0
            var a = 0L
            var x = 0f
            var y = 0.0
            do {
                a = a * 31 + i
                x += 0.5f
                y += x.toDouble() * 0.25
                i += if (r == null) 2 else 1
            } while (i < n)
            return y + a.toDouble()
        }

        fun nested(n: Int): Int {
            var s = 0
            var i = 0
            do {
                for (j in 0 until 100) s += i xor j
            } while (++i < n)
            return 1000 + s
        }

        fun table(n: Int): Int {
            var s = 0
            var i = 0
            do {
                s += i and 3
            } while (++i < n)
            return s
        }
    }

    /**
     * What a loop carries round shares JVM locals where it can (Coalesce): not where two values trade places, where one
     * is read past the assignment of the next, or where one is held through a loop inside.
     */
    @Test
    fun valuesALoopCarriesKeepApart() {
        fun get(k: Int) = bytes(0x20, k)
        fun set(k: Int) = bytes(0x21, k)
        val inc = bytes(0x20, 6, 0x41, 1, 0x6A, 0x22, 6, 0x20, 0, 0x49, 0x0D, 0, 0x0B) // if (++i < n) continue; end
        // locals: n 0; a 1, b 2, c 3, d 4, s 5, i 6, j 7
        val start = WasmBytes.cat(bytes(0x41, 1), set(1), bytes(0x41, 2), set(2), bytes(0x41, 3), set(3), bytes(0x41, 5), set(4))
        val end = WasmBytes.cat(*(1..5).map { k -> WasmBytes.cat(if (k == 1) bytes(0x41, 0) else bytes(), get(k), bytes(0x41, 31, 0x6C, 0x6A), if (k < 5) bytes(0x41, 7, 0x77) else bytes()) }.toTypedArray(), bytes(0x0B))
        val loops = listOf(
            // a, b = b, a + 1
            WasmBytes.cat(get(1), get(2), set(1), bytes(0x41, 1, 0x6A), set(2)),
            // a, b, c, d = b, c, d, a ^ i
            WasmBytes.cat(get(2), get(3), get(4), get(1), get(6), bytes(0x73), set(4), set(3), set(2), set(1)),
            // t = a; a = a * 3 + 1; s = s + t; if (a & 4) b = t else { c = t; d = a }
            WasmBytes.cat(get(1), get(1), bytes(0x41, 3, 0x6C, 0x41, 1, 0x6A), set(1), bytes(0x22, 7), get(5), bytes(0x6A), set(5),
                get(1), bytes(0x41, 4, 0x71, 0x04, 0x40), get(7), set(2), bytes(0x05), get(7), set(3), get(1), set(4), bytes(0x0B)),
            // j = 0; do { a, b = b, a + j; s = s ^ c } while (++j < 3); c, d = d, c
            WasmBytes.cat(bytes(0x41, 0), set(7), bytes(0x03, 0x40), get(2), get(1), get(7), bytes(0x6A), set(2), set(1), get(5), get(3), bytes(0x73), set(5),
                bytes(0x20, 7, 0x41, 1, 0x6A, 0x22, 7, 0x41, 3, 0x49, 0x0D, 0, 0x0B), get(4), get(3), set(4), set(3)),
            // switch (i % 3) { 0: a, c = c, a; 1: b = a; a = i; 2: d, a = a, d } with s = s + a at each
            WasmBytes.cat(bytes(0x02, 0x40, 0x02, 0x40, 0x02, 0x40, 0x02, 0x40), get(6), bytes(0x41, 3, 0x70, 0x0E, 2, 0, 1, 2, 0x0B),
                get(1), get(3), set(1), set(3), get(5), get(1), bytes(0x6A), set(5), bytes(0x0C, 2, 0x0B),
                get(1), set(2), get(6), set(1), get(5), get(1), bytes(0x6A), set(5), bytes(0x0C, 1, 0x0B),
                get(4), get(1), set(4), set(1), get(5), get(1), bytes(0x6A), set(5), bytes(0x0B)),
        )
        val module = module(
            types(funcType(listOf(I32), listOf(I32))),
            funcs(*IntArray(loops.size)),
            exports(*loops.indices.map { export("f$it", ExternKind.FUNC, it) }.toTypedArray()),
            code(*loops.map { body(listOf(7 to I32), WasmBytes.cat(start, bytes(0x03, 0x40), it, inc, end)) }.toTypedArray()),
        )
        fun expected(f: Int, n: Int): Int {
            var a = 1; var b = 2; var c = 3; var d = 5; var s = 0
            for (i in 0 until maxOf(n, 1)) when (f) {
                0 -> { val t = a; a = b; b = t + 1 }
                1 -> { val t = a xor i; a = b; b = c; c = d; d = t }
                2 -> { val t = a; a = a * 3 + 1; s += t; if (a and 4 != 0) b = t else { c = t; d = a } }
                3 -> { for (j in 0 until 3) { val t = a + j; a = b; b = t; s = s xor c }; val t = c; c = d; d = t }
                else -> {
                    when (i % 3) {
                        0 -> { val t = a; a = c; c = t }
                        1 -> { b = a; a = i }
                        else -> { val t = d; d = a; a = t }
                    }
                    s += a
                }
            }
            var r = 0
            for ((k, v) in intArrayOf(a, b, c, d, s).withIndex()) r = (r + v * 31).let { if (k < 4) Integer.rotateLeft(it, 7) else it }
            return r
        }
        for ((name, config) in modes) {
            val inst = WasmContext(config()).instantiate(WasmModule.decode(module))
            for (f in loops.indices) for (n in intArrayOf(1, 2, 3, 4, 7, 100, 20_000)) assertEquals(expected(f, n), inst.function("f$f")!!.call(n)[0], "f$f($n), $name")
        }
    }

    /**
     * `big(n)`: a loop of `n` iterations over a `br_table` of [arms] ways, each of [steps] steps that mix the counter
     * into a sum: the shape of an interpreter's main loop, and of whatever size it is asked to be.
     */
    private fun big(arms: Int, steps: Int): ByteArray = bigOf(arms, steps, 0)

    /** [big], and with [few] its loop turns through every arm for 256 turns and through the first few from then on. */
    private fun bigOf(arms: Int, steps: Int, few: Int): ByteArray {
        val o = java.io.ByteArrayOutputStream()
        o.write(bytes(0x03, 0x40, 0x02, 0x40)) // loop, block (out)
        repeat(arms) { o.write(bytes(0x02, 0x40)) }
        o.write(bytes(0x20, 1)); o.write(bytes(0x41)); o.write(WasmBytes.s32(arms))
        // (with [few]: every arm for the first 256 turns, the first few of them from then on)
        if (few > 0) { o.write(bytes(0x41)); o.write(WasmBytes.s32(few)); o.write(bytes(0x20, 1, 0x41)); o.write(WasmBytes.s32(256)); o.write(bytes(0x49, 0x1B)) }
        o.write(bytes(0x70)) // i % arms
        o.write(bytes(0x0E)); o.write(WasmBytes.u32(arms - 1))
        for (j in 0 until arms) o.write(WasmBytes.u32(j))
        for (j in 0 until arms) {
            o.write(bytes(0x0B))
            for (m in 0 until steps) {
                // s = rotl(s, 5) ^ (i + c)
                o.write(bytes(0x20, 2, 0x41, 5, 0x77, 0x20, 1, 0x41)); o.write(WasmBytes.s32(j * 131 + m)); o.write(bytes(0x6A, 0x73, 0x21, 2))
            }
            if (j < arms - 1) { o.write(bytes(0x0C)); o.write(WasmBytes.u32(arms - 1 - j)) }
        }
        o.write(bytes(0x0B))
        o.write(bytes(0x20, 1, 0x41, 1, 0x6A, 0x22, 1, 0x20, 0, 0x48, 0x0D, 0, 0x0B, 0x20, 2, 0x0B)) // while (++i < n); s
        return module(
            types(funcType(listOf(I32), listOf(I32))),
            funcs(0),
            exports(export("big", ExternKind.FUNC, 0)),
            code(body(listOf(2 to I32), o.toByteArray())),
        )
    }

    private fun big(n: Int, arms: Int, steps: Int, few: Int = 0): Int {
        var s = 0
        var i = 0
        do {
            val j = Integer.remainderUnsigned(i, if (few > 0 && i >= 256) few else arms)
            for (m in 0 until steps) s = Integer.rotateLeft(s, 5) xor (i + (j * 131 + m))
        } while (++i < n)
        return s
    }

    private fun config(mode: Int, tier: Boolean) = VmConfig().apply {
        executionMode = mode
        tier2 = tier
    }

    /** The modes: interpreted, compiled at the first call, that with the tier's code, and compiled once hot. */
    private val modes = listOf(
        "interpreter" to { config(Jit.MODE_INTERPRETER, false) },
        "compiled" to { config(Jit.MODE_COMPILED, false) },
        "compiled, tier" to { config(Jit.MODE_COMPILED, true) },
        "adaptive, tier" to { config(Jit.MODE_ADAPTIVE, true) },
        "adaptive, tier, compiling on the calling thread" to { config(Jit.MODE_ADAPTIVE, true).apply { backgroundJit = false } },
    )

    private fun instance(config: VmConfig, tick: (Int) -> Unit = {}): WasmInstance {
        val host = HostFunction(FuncType(intArrayOf(I32), intArrayOf())) { a ->
            tick(a[0] as Int)
            null
        }
        // (a module's functions keep their code: each instance its own module)
        return WasmContext(config).instantiate(WasmModule.decode(bytes)) { _, _ -> host }
    }

    @Test
    fun everyModeGivesTheSameResults() {
        val ref = Any()
        for ((name, config) in modes) {
            val inst = instance(config())
            // (long enough for a loop to be compiled while it runs, and again for calls of compiled code)
            repeat(2) {
                assertEquals(types(300_000, ref), inst.function("types")!!.call(300_000, ref)[0], "types, $name")
                assertEquals(types(300_000, null), inst.function("types")!!.call(300_000, null)[0], "types of null, $name")
                assertEquals(nested(4000), inst.function("nested")!!.call(4000)[0], "nested, $name")
                assertEquals(table(400_000), inst.function("table")!!.call(400_000)[0], "table, $name")
                assertEquals(6000 * 1225, inst.function("dead")!!.call(6000)[0], "dead, $name")
            }
            assertEquals(0, inst.context.agent.depth, name)
            // (a function the JIT gives up on runs interpreted, with the same results: these are compiled)
            if (inst.context.config.executionMode == Jit.MODE_COMPILED) {
                for ((k, f) in listOf(0 to "types", 1 to "nested", 2 to "table", 5 to "dead")) {
                    assertTrue(inst.module.codes[k].unit.baseline != null, "$f is compiled ($name)")
                }
            }
        }
    }

    @Test
    fun aFunctionPastTheCoresSizeLimitIsCompiled() {
        // (the core compiles no block of more than Jit.MAX_CODE_SIZE instructions; wasm's functions have a limit of
        // their own, WasmUnit.MAX_CODE, and the core splits their code into methods the JVM compiles)
        val module = big(64, 40)
        val size = WasmModule.decode(module).codes[0].code.size
        assertTrue(size > Jit.MAX_CODE_SIZE, "the function is past the core's limit: $size ints")
        assumeTrue(size <= WasmUnit.MAX_CODE) // (-Dneonwasm.jit.maxCode)
        for ((name, config) in modes) {
            val inst = WasmContext(config()).instantiate(WasmModule.decode(module))
            // (long enough for the loop to be compiled while it runs, and again for a call of compiled code)
            repeat(2) { assertEquals(big(100_000, 64, 40), inst.function("big")!!.call(100_000)[0], name) }
            assertEquals(big(1, 64, 40), inst.function("big")!!.call(0)[0], name)
            if (inst.context.config.executionMode == Jit.MODE_COMPILED) {
                assertTrue(inst.module.codes[0].unit.baseline != null, "compiled ($name)")
            }
        }
    }

    /**
     * A function whose code is split, in a run that counts how often its blocks run and in one that has those counts
     * ([SplitProfile]): most arms of its loop's switch run a few times and then no more, and are put apart from
     * those that go on running, in regions of their own. The results are the same, of the turns that run every arm
     * too.
     */
    @Test
    fun theBlocksOfASplitFunctionThatRanSeldomArePutApart() {
        val module = bigOf(64, 40, 8)
        assumeTrue(WasmModule.decode(module).codes[0].code.size <= WasmUnit.MAX_CODE) // (-Dneonwasm.jit.maxCode)
        val file = java.io.File.createTempFile("split", ".profile")
        try {
            SplitProfile.clear()
            SplitProfile.record()
            val counting = WasmContext(config(Jit.MODE_COMPILED, true).apply { backgroundJit = false }).instantiate(WasmModule.decode(module))
            assumeTrue(counting.context.jit) // (-Dneonwasm.executionMode=interpreter)
            assertEquals(big(100_000, 64, 40, 8), counting.function("big")!!.call(100_000)[0], "counting")
            SplitProfile.save(file)
            SplitProfile.clear()
            // (no method was split and ran: -Dneonjs.jit.split=false, or the mode compiles the function later)
            assumeTrue(SplitProfile.load(file) > 0)
            val before = SplitProfile.used
            val inst = WasmContext(config(Jit.MODE_COMPILED, true).apply { backgroundJit = false }).instantiate(WasmModule.decode(module))
            repeat(2) { assertEquals(big(100_000, 64, 40, 8), inst.function("big")!!.call(100_000)[0]) }
            assertEquals(big(300, 64, 40, 8), inst.function("big")!!.call(300)[0])
            assertEquals(big(1, 64, 40, 8), inst.function("big")!!.call(0)[0])
            assertTrue(inst.module.codes[0].unit.baseline != null, "compiled")
            assertTrue(SplitProfile.used > before, "the function was split with blocks moved")
        } finally {
            SplitProfile.clear()
            file.delete()
        }
    }

    @Test
    fun aLoopMovesFromTheBaselineToTheTiersCodeAtItsHeader() {
        // (a function's first code is its only code otherwise: the test below. Tests run one at a time)
        val once = T2.ONCE
        T2.ONCE = false
        try {
            var install: () -> Unit = {}
            val inst = instance(config(Jit.MODE_COMPILED, true).apply { backgroundJit = false }) { i -> if (i == 5000) install() }
            assumeTrue(inst.context.jit) // (-Dneonwasm.executionMode=interpreter)
            val ref = Any()
            val f = inst.function("types")!!
            f.call(10, ref)
            val unit = inst.module.codes[0].unit
            val base = unit.baseline as CompiledCode?
            assumeTrue(base != null) // (-Dneonwasm.executionMode=adaptive: not compiled at its first call)
            assertTrue(!(base as T2Code).whole, "a baseline the tier's code goes over")
            val tier = unit.compiled.takeIf { it !== base } ?: T2.compile(unit, CodeDefiners.default)
            assertTrue(tier != null, "the tier compiles the function")
            // the call starts in the baseline; the tier's code is installed while its loop runs
            unit.compiled = base
            install = { Jit.install(unit, tier as CompiledCode) }
            val before = VmDeopt.tierUps.get()
            assertEquals(types(300_000, ref), f.call(300_000, ref)[0])
            assertTrue(VmDeopt.tierUps.get() > before, "the loop went on in the tier's code")
            assertEquals(0, inst.context.agent.depth)
            assertEquals(types(300_000, null), f.call(300_000, null)[0])
        } finally {
            T2.ONCE = once
        }
    }

    /**
     * With the tier on, a function is compiled once: its first code is made with the tier's passes and stays (wasm's
     * code speculates on nothing, so there is no baseline to go back to), and its loops can be entered as a
     * baseline's can.
     */
    @Test
    fun aFunctionIsCompiledOnceWithTheTiersPasses() {
        assumeTrue(!T2.STRESS && T2.ONCE)
        val inst = instance(config(Jit.MODE_COMPILED, true).apply { backgroundJit = false })
        assumeTrue(inst.context.jit) // (-Dneonwasm.executionMode=interpreter)
        val ref = Any()
        val f = inst.function("types")!!
        assertEquals(types(300_000, ref), f.call(300_000, ref)[0])
        val unit = inst.module.codes[0].unit
        val code = unit.baseline as T2Code?
        assumeTrue(code != null) // (-Dneonwasm.executionMode=adaptive: not compiled at its first call)
        assertTrue(code!!.whole, "the first code is the only code")
        assertTrue(unit.compiled === code, "nothing is installed over it")
        assertTrue(code.osrPcs.isNotEmpty(), "its loop has an entry")
        // the same function without the tier: its baseline, which is not the only code a tier would give it
        val plain = instance(config(Jit.MODE_COMPILED, false).apply { backgroundJit = false })
        assertEquals(types(300_000, ref), plain.function("types")!!.call(300_000, ref)[0])
        assertTrue(!(plain.module.codes[0].unit.baseline as T2Code).whole, "without the tier: a baseline")
    }

    @Test
    fun aTrapLeavesCompiledCodeAndTheContextGoesOn() {
        for ((name, config) in modes) {
            val inst = instance(config())
            repeat(3) {
                val e = assertThrows(WasmTrap::class.java, { inst.function("div")!!.call(100_000) }, name)
                assertEquals("integer divide by zero", e.message, name)
                assertEquals(0, inst.context.agent.depth, name)
                assertEquals(nested(50), inst.function("nested")!!.call(50)[0], name)
                val oob = assertThrows(WasmTrap::class.java, { inst.function("load")!!.call(65534) }, name)
                assertEquals("out of bounds memory access", oob.message, name)
                assertEquals(0, inst.function("load")!!.call(65532)[0], name)
            }
        }
    }

    /**
     * Every load and store, with offsets from none to 2^32 - 1, at the addresses around the memory's end and
     * around where the address and the offset wrap (their sum has 33 bits): compiled code reads, writes and traps
     * as the interpreter does. Compiled code's accesses are the JVM's own on the memory's bytes, checked as an index
     * of them (`-Dneonwasm.jit.siteAccess`, WasmCodegen.SITE_ACCESS; AccessInPlace), or calls of the runtime's.
     */
    @Test
    fun anAccessOfMemoryIsCheckedAsTheInterpreterChecksIt() {
        val loads = intArrayOf(I32, I64, F32, F64, I32, I32, I32, I32, I64, I64, I64, I64, I64, I64)   // 0x28..0x35
        val stores = intArrayOf(I32, I64, F32, F64, I32, I32, I64, I64, I64)                           // 0x36..0x3E
        val widths = intArrayOf(4, 8, 4, 8, 1, 1, 2, 2, 1, 1, 2, 2, 4, 4, 4, 8, 4, 8, 1, 2, 1, 2, 4)
        val offsets = intArrayOf(0, 1, 8, 65528, 65535, 65536, 0x7FFFFFF8, 0x7FFFFFFF, Int.MIN_VALUE, -8, -1)
        val kinds = listOf(I32, I64, F32, F64)
        val funcTypes = ArrayList<Int>()
        val bodies = ArrayList<ByteArray>()
        val names = ArrayList<ByteArray>()
        for (op in 0x28..0x3E) for ((k, off) in offsets.withIndex()) {
            val store = op >= 0x36
            funcTypes.add(if (store) 4 + kinds.indexOf(stores[op - 0x36]) else kinds.indexOf(loads[op - 0x28]))
            bodies.add(body(listOf(), WasmBytes.cat(
                if (store) bytes(0x20, 0, 0x20, 1) else bytes(0x20, 0), bytes(op, 0), WasmBytes.u32(off), bytes(0x0B))))
            names.add(export("f${op}_$k", ExternKind.FUNC, bodies.size - 1))
        }
        val pattern = ByteArray(32) { (0x81 + 7 * it).toByte() }
        val module = module(
            types(*(kinds.map { funcType(listOf(I32), listOf(it)) } + kinds.map { funcType(listOf(I32, it), listOf()) }).toTypedArray()),
            funcs(*funcTypes.toIntArray()),
            memory(1),
            exports(*(names + export("memory", ExternKind.MEMORY, 0)).toTypedArray()),
            code(*bodies.toTypedArray()),
            WasmBytes.section(11, WasmBytes.vec(listOf(0, 65536 - 32).map { at ->
                WasmBytes.cat(bytes(0, 0x41), WasmBytes.s32(at), bytes(0x0B), WasmBytes.u32(pattern.size), pattern)
            })),
        )
        val values = mapOf<Int, Any>(I32 to 0x11223344, I64 to 0x1122334455667788L, F32 to 1.5f, F64 to -2.5)

        /** What every call does, in order: a result, or a trap's message; then the memory's bytes. */
        fun run(config: VmConfig): Pair<List<Any?>, ByteArray> {
            val inst = WasmContext(config).instantiate(WasmModule.decode(module))
            val out = ArrayList<Any?>()
            for (op in 0x28..0x3E) for ((k, off) in offsets.withIndex()) {
                val w = widths[op - 0x28]
                val f = inst.function("f${op}_$k")!!
                val end = 65536 - off - w   // the last address in bounds, where the offset leaves one
                for (a in intArrayOf(0, 1, 24, end - 1, end, end + 1, 65535, 65536, Int.MAX_VALUE, Int.MIN_VALUE, -off - w, -off, -off + 1, -8, -1)) {
                    out.add(try {
                        if (op >= 0x36) f.call(a, values[stores[op - 0x36]]).size else f.call(a)[0]
                    } catch (e: WasmTrap) {
                        e.message
                    })
                }
            }
            assertEquals(0, inst.context.agent.depth)
            return out to inst.memory("memory")!!.bytes
        }
        val (expected, memory) = run(config(Jit.MODE_INTERPRETER, false))
        // (of 3,795 accesses: most are out of bounds, some four hundred in)
        assertTrue(expected.count { it == "out of bounds memory access" } > 3000 && expected.count { it is Number } > 300, "both kinds")
        for ((name, config) in modes.drop(1)) {
            val (got, bytes) = run(config())
            assertEquals(expected, got, name)
            assertTrue(memory.contentEquals(bytes), "the memory after the stores, $name")
        }
    }

    /**
     * A host function's IndexOutOfBoundsException passes the wasm code that called the function as itself, in every
     * mode: compiled code's own, of an access out of its memory's bounds, is a trap (WasmRt.outOfBounds).
     */
    @Test
    fun aHostFunctionsIndexExceptionIsNotATrap() {
        for ((name, config) in modes) {
            val thrown = ArrayIndexOutOfBoundsException("the host's")
            // (late in the loop: by then it runs compiled in the modes that compile it once hot)
            val inst = instance(config()) { i -> if (i == 60_000) throw thrown }
            repeat(3) {
                val e = assertThrows(IndexOutOfBoundsException::class.java, { inst.function("types")!!.call(100_000, null) }, name)
                assertTrue(e === thrown, name)
                assertEquals(0, inst.context.agent.depth, name)
                val oob = assertThrows(WasmTrap::class.java, { inst.function("load")!!.call(-4) }, name)
                assertEquals("out of bounds memory access", oob.message, name)
            }
        }
    }

    /**
     * Tail calls (`return_call`, `return_call_indirect`): the function called runs in the caller's place, so a chain
     * of them a million long takes no stack, of wasm's depth or the JVM's; its arguments are where a call has them
     * whatever was beneath them and however many the caller had; it may be the host's; and a loop that moved to
     * compiled code while it ran hands the function it ends in to the interpreter's caller.
     */
    @Test
    fun aTailCallRunsInItsCallersPlace() {
        val c99 = WasmBytes.cat(bytes(0x41), WasmBytes.s32(99))
        val module = module(
            types(
                funcType(listOf(I32, I64), listOf(I64)),
                funcType(listOf(I32), listOf(I32)),
                funcType(listOf(I32, I32, I32, I32), listOf(I32)),
                funcType(listOf(I32, EXTERNREF), listOf(EXTERNREF)),
            ),
            imports(importFunc("env", "twice", 1)),
            funcs(0, 1, 1, 2, 1, 2, 1, 1, 3, 1),
            // a table of 6: even, odd, sum4 (of another type), the host's; two elements of none
            WasmBytes.section(4, WasmBytes.vec(listOf(bytes(0x70, 0, 6)))),
            exports(
                export("count", ExternKind.FUNC, 1), export("even", ExternKind.FUNC, 2), export("wide", ExternKind.FUNC, 5),
                export("narrow", ExternKind.FUNC, 6), export("loop", ExternKind.FUNC, 7), export("pick", ExternKind.FUNC, 9),
                export("indirect", ExternKind.FUNC, 10),
            ),
            WasmBytes.section(9, WasmBytes.vec(listOf(WasmBytes.cat(bytes(0, 0x41, 0, 0x0B), WasmBytes.vec(listOf(2, 3, 4, 0).map { WasmBytes.u32(it) }))))),
            code(
                // 1 count(n, acc): n == 0 ? acc : count(n - 1, acc + n)
                body(listOf(), bytes(0x20, 0, 0x45, 0x04, 0x40, 0x20, 1, 0x0F, 0x0B,
                    0x20, 0, 0x41, 1, 0x6B, 0x20, 1, 0x20, 0, 0xAD, 0x7C, 0x12, 1, 0x0B)),
                // 2 even(n): n == 0 ? 1 : table[1](n - 1); 3 odd(n): n == 0 ? 0 : table[0](n - 1)
                body(listOf(), bytes(0x20, 0, 0x45, 0x04, 0x40, 0x41, 1, 0x0F, 0x0B, 0x20, 0, 0x41, 1, 0x6B, 0x41, 1, 0x13, 1, 0, 0x0B)),
                body(listOf(), bytes(0x20, 0, 0x45, 0x04, 0x40, 0x41, 0, 0x0F, 0x0B, 0x20, 0, 0x41, 1, 0x6B, 0x41, 0, 0x13, 1, 0, 0x0B)),
                // 4 sum4(a, b, c, d): a + 3b + 5c + 7d
                body(listOf(), bytes(0x20, 0, 0x20, 1, 0x41, 3, 0x6C, 0x6A, 0x20, 2, 0x41, 5, 0x6C, 0x6A, 0x20, 3, 0x41, 7, 0x6C, 0x6A, 0x0B)),
                // 5 wide(n): sum4(n, n + 1, n + 2, n + 3), with a value beneath the arguments
                body(listOf(), WasmBytes.cat(c99, bytes(0x20, 0, 0x20, 0, 0x41, 1, 0x6A, 0x20, 0, 0x41, 2, 0x6A, 0x20, 0, 0x41, 3, 0x6A, 0x12, 4, 0x0B))),
                // 6 narrow(a, b, c, d): twice(d - a), the host's
                body(listOf(), bytes(0x20, 3, 0x20, 0, 0x6B, 0x12, 0, 0x0B)),
                // 7 loop(n): s = s * 31 + i for i < n, then plus1(s); locals i, s
                body(listOf(2 to I32), bytes(0x03, 0x40, 0x20, 2, 0x41, 31, 0x6C, 0x20, 1, 0x6A, 0x21, 2,
                    0x20, 1, 0x41, 1, 0x6A, 0x22, 1, 0x20, 0, 0x49, 0x0D, 0, 0x0B, 0x20, 2, 0x12, 8, 0x0B)),
                // 8 plus1(x)
                body(listOf(), bytes(0x20, 0, 0x41, 1, 0x6A, 0x0B)),
                // 9 pick(n, r): n == 0 ? r : pick(n - 1, r)
                body(listOf(), bytes(0x20, 0, 0x45, 0x04, 0x40, 0x20, 1, 0x0F, 0x0B, 0x20, 0, 0x41, 1, 0x6B, 0x20, 1, 0x12, 9, 0x0B)),
                // 10 indirect(i): table[i](5)
                body(listOf(), bytes(0x41, 5, 0x20, 0, 0x13, 1, 0, 0x0B)),
            ),
        )
        fun loop(n: Int): Int {
            var s = 0
            var i = 0
            do { s = s * 31 + i } while (++i < n)
            return s + 1
        }
        val ref = Any()
        for ((name, config) in modes) {
            var hostCalls = 0
            val twice = HostFunction(FuncType(intArrayOf(I32), intArrayOf(I32))) { a ->
                hostCalls++
                arrayOf(2 * (a[0] as Int))
            }
            val inst = WasmContext(config()).instantiate(WasmModule.decode(module)) { _, _ -> twice }
            fun call(f: String, vararg args: Any?) = inst.function(f)!!.call(*args)[0]
            repeat(3) {
                assertEquals(500_000_500_000L, call("count", 1_000_000, 0L), "count, $name")
                assertEquals(0, call("even", 1_000_001), "even, $name")
                assertEquals(1, call("even", 300_000), "even, $name")
                assertEquals(40 + 3 * 41 + 5 * 42 + 7 * 43, call("wide", 40), "wide, $name")
                assertEquals(2 * (9 - 4), call("narrow", 4, 0, 0, 9), "narrow, $name")
                assertEquals(loop(300_000), call("loop", 300_000), "loop, $name")
                assertTrue(call("pick", 100_000, ref) === ref, "pick, $name")
                assertEquals(null, call("pick", 3, null), "pick of null, $name")
                assertEquals(0, call("indirect", 0), "indirect, $name")
                assertEquals(1, call("indirect", 1), "indirect, $name")
                assertEquals(10, call("indirect", 3), "indirect, the host's, $name")
                for ((i, message) in listOf(2 to "indirect call type mismatch", 4 to "uninitialized element", 6 to "undefined element", -1 to "undefined element")) {
                    assertEquals(message, assertThrows(WasmTrap::class.java, { call("indirect", i) }, name).message, "indirect $i, $name")
                    assertEquals(0, inst.context.agent.depth, name)
                }
                assertEquals(0, inst.context.agent.depth, name)
            }
            assertEquals(6, hostCalls, name)
        }
        // the function called has to return what the caller returns: count gives an i64 where even gives an i32
        fun invalid(body: ByteArray) = assertThrows(WasmInvalidException::class.java) {
            WasmModule.decode(module(
                types(funcType(listOf(I32, I64), listOf(I64)), funcType(listOf(I32), listOf(I32))),
                funcs(0, 1),
                WasmBytes.section(4, WasmBytes.vec(listOf(bytes(0x70, 0, 1)))),
                code(body(listOf(), bytes(0x20, 1, 0x0B)), body(listOf(), body)),
            ))
        }.message
        assertEquals("type mismatch", invalid(bytes(0x20, 0, 0x42, 0, 0x12, 0, 0x0B)))
        assertEquals("type mismatch", invalid(bytes(0x20, 0, 0x42, 0, 0x41, 0, 0x13, 0, 0, 0x0B)))
        assertEquals("unknown function 2", invalid(bytes(0x20, 0, 0x12, 2, 0x0B)))
        // (an argument of the wrong type)
        assertEquals("type mismatch", invalid(bytes(0x42, 0, 0x12, 1, 0x0B)))
    }
}
