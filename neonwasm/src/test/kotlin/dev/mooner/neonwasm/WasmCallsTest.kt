package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.opt.T2
import dev.mooner.neonjs.runtime.ExecutionTimeoutException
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
import dev.mooner.neonwasm.WasmBytes.module
import dev.mooner.neonwasm.WasmBytes.section
import dev.mooner.neonwasm.WasmBytes.types
import dev.mooner.neonwasm.WasmBytes.vec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * Calls (WasmCalls.kt): of every shape a function's type can have, with JVM parameters and on the value stack, between
 * functions compiled, interpreted and the host's, each mode's results against the interpreter's; and the limits, which
 * hold in calls that pass neither the interpreter nor a frame.
 */
@Timeout(120)
class WasmCallsTest {
    private companion object {
        const val EXTERNREF = 0x6F
        val i32s = { n: Int -> List(n) { I32 } }

        val bytes: ByteArray = module(
            types(
                funcType(listOf(I32), listOf(I32)), // 0
                funcType(listOf(I32, I64, F32, F64), listOf(F64)), // 1
                funcType(i32s(9), listOf(I32)), // 2: more than JVM parameters are used for
                funcType(i32s(8), listOf(I64)), // 3: as many as they are
                funcType(listOf(I32), listOf(I32, I64)), // 4: two results
                funcType(listOf(EXTERNREF, I32), listOf(EXTERNREF)), // 5
                funcType(listOf(I32), listOf()), // 6
                funcType(listOf(F32), listOf(F32)), // 7
            ),
            imports(importFunc("env", "host", 0), importFunc("env", "sink", 6)),
            //    2  3  4  5  6  7  8  9 10 11 12 13 14 15 16
            funcs(0, 1, 2, 3, 4, 5, 0, 0, 0, 0, 0, 7, 0, 0, 0),
            section(4, vec(listOf(bytes(0x70, 0, 4)))),
            exports(*listOf("rec", "mixed", "nine", "eight", "two", "ref", "shapes", "deep", "viaHost", "elem", "fib", "half", "floats", "ackermann", "leafLoop")
                .mapIndexed { k, n -> export(n, ExternKind.FUNC, k + 2) }.toTypedArray(), export("table", ExternKind.TABLE, 0)),
            // the table: rec, the host's function, nothing, a function of another type
            section(9, vec(listOf(
                cat(bytes(0, 0x41, 0, 0x0B), vec(listOf(bytes(2), bytes(0)))),
                cat(bytes(0, 0x41, 3, 0x0B), vec(listOf(bytes(3)))),
            ))),
            code(
                // rec(n) = n == 0 ? 0 : rec(n - 1) + 1
                body(listOf(), bytes(0x20, 0, 0x45, 0x04, 0x7F, 0x41, 0, 0x05, 0x20, 0, 0x41, 1, 0x6B, 0x10, 2, 0x41, 1, 0x6A, 0x0B, 0x0B)),
                // mixed(a, b, c, d) = a + b + c + d, as f64s
                body(listOf(), bytes(0x20, 0, 0xB7, 0x20, 1, 0xB9, 0xA0, 0x20, 2, 0xBB, 0xA0, 0x20, 3, 0xA0, 0x0B)),
                // nine(a...) = a - b + c - ... + i
                body(listOf(), bytes(0x20, 0, 0x20, 1, 0x6B, 0x20, 2, 0x6A, 0x20, 3, 0x6B, 0x20, 4, 0x6A, 0x20, 5, 0x6B, 0x20, 6, 0x6A, 0x20, 7, 0x6B, 0x20, 8, 0x6A, 0x0B)),
                // eight(a...) = u64(a) << 32 | u64(h - b)
                body(listOf(), bytes(0x20, 0, 0xAD, 0x42, 32, 0x86, 0x20, 7, 0x20, 1, 0x6B, 0xAD, 0x84, 0x0B)),
                // two(n) = (n + 1, i64(n) * n)
                body(listOf(), bytes(0x20, 0, 0x41, 1, 0x6A, 0x20, 0, 0xAC, 0x20, 0, 0xAC, 0x7E, 0x0B)),
                // ref(r, n) = n ? r : null
                body(listOf(), bytes(0x20, 0, 0xD0, 0x6F, 0x20, 1, 0x1C, 1, 0x6F, 0x0B)),
                // shapes(n): each of them called with values below it on the operand stack
                body(listOf(1 to I64, 1 to I32), bytes(
                    0x41, 7, // beneath
                    0x20, 0, 0x20, 0, 0xAC, 0x20, 0, 0xB2, 0x20, 0, 0xB7, 0x10, 3, 0xAA, // i32(mixed(n, n, n, n))
                    0x20, 0, 0x41, 1, 0x41, 2, 0x41, 3, 0x41, 4, 0x41, 5, 0x41, 6, 0x41, 7, 0x41, 8, 0x10, 4, 0x6A, // + nine(n, 1..8)
                    0x20, 0, 0x41, 1, 0x41, 2, 0x41, 3, 0x41, 4, 0x41, 5, 0x41, 6, 0x41, 7, 0x10, 5, // eight(n, 1..7)
                    0x22, 1, 0xA7, 0x6A, 0x20, 1, 0x42, 32, 0x88, 0xA7, 0x6A, // + its low half + its high half
                    0x20, 0, 0x10, 6, 0xA7, 0x21, 2, 0x6A, 0x20, 2, 0x6A, // + both of two(n)
                    0xD0, 0x6F, 0x20, 0, 0x10, 7, 0xD1, 0x6A, // + (ref(null, n) is null)
                    0x20, 0, 0x10, 1, // sink(n)
                    0x6A,
                    0x0B,
                )),
                // deep(n): rec(n) between calls on the value stack, whose array the recursion makes grow
                body(listOf(), bytes(
                    0x20, 0, 0x20, 0, 0x20, 0, 0x20, 0, 0x20, 0, 0x20, 0, 0x20, 0, 0x20, 0, 0x20, 0, 0x10, 2, 0x10, 4, // nine(n x 8, rec(n))
                    0x20, 0, 0x10, 2, 0x6A,
                    0x20, 0, 0x10, 6, 0xA7, 0x6A, 0x20, 0, 0x10, 2, 0x6A, 0x6A, 0x0B, // + rec(n) + two(n)[0] + i32(two(n)[1]) + rec(n)
                )),
                // viaHost(n) = host(n) + n
                body(listOf(), bytes(0x20, 0, 0x10, 0, 0x20, 0, 0x6A, 0x0B)),
                // elem(i) = table[i](i + 5)
                body(listOf(), bytes(0x20, 0, 0x41, 5, 0x6A, 0x20, 0, 0x11, 0, 0, 0x0B)),
                // fib(n)
                body(listOf(), bytes(
                    0x20, 0, 0x41, 2, 0x48, 0x04, 0x7F, 0x20, 0, 0x05,
                    0x20, 0, 0x41, 1, 0x6B, 0x10, 12, 0x20, 0, 0x41, 2, 0x6B, 0x10, 12, 0x6A, 0x0B, 0x0B,
                )),
                // half(x) = x / 2
                body(listOf(), bytes(0x20, 0, 0x43, 0, 0, 0, 0x3F, 0x94, 0x0B)),
                // floats(b): the bits of half(the f32 of bits b)
                body(listOf(), bytes(0x20, 0, 0xBE, 0x10, 13, 0xBC, 0x0B)),
                // ackermann(n) = n == 0 ? 1 : ackermann(n - 1) + ackermann(n - 1), its result unused once too
                body(listOf(), bytes(
                    0x20, 0, 0x45, 0x04, 0x7F, 0x41, 1, 0x05,
                    0x20, 0, 0x41, 1, 0x6B, 0x10, 15, 0x1A, 0x20, 0, 0x41, 1, 0x6B, 0x10, 15, 0x41, 1, 0x74, 0x0B, 0x0B,
                )),
                // leafLoop(n): s = 0; do s += half(8) while (--n); s
                body(listOf(1 to I32), bytes(
                    0x03, 0x40, 0x20, 1, 0x43, 0, 0, 0, 0x41, 0x10, 13, 0xA8, 0x6A, 0x21, 1, 0x20, 0, 0x41, 1, 0x6B, 0x22, 0, 0x0D, 0, 0x0B, 0x20, 1, 0x0B,
                )),
            ),
        )

        class Run(mode: String, limit: Long = 0, maxDepth: Int = 3000) {
            val sunk = ArrayList<Any?>()
            val context = WasmContext(VmConfig().apply {
                executionMode = when (mode) { "interpreter" -> Jit.MODE_INTERPRETER; "adaptive" -> Jit.MODE_ADAPTIVE; else -> Jit.MODE_COMPILED }
                tier2 = mode != "baseline"
                jitThreshold = 2
                backgroundJit = false
                maxCallDepth = maxDepth
                maxExecutionMillis = limit
            })
            lateinit var instance: WasmInstance
            val module = WasmModule.decode(bytes)

            init {
                instance = context.instantiate(module) { _, name ->
                    if (name == "sink") HostFunction(FuncType(intArrayOf(I32), intArrayOf())) { sunk.add(it[0]); null }
                    // (calls back into the module, in the calls that called it)
                    else HostFunction(FuncType(intArrayOf(I32), intArrayOf(I32))) { arrayOf(call("rec", (it[0] as Int) / 2) as Int * 100) }
                }
            }

            fun call(name: String, vararg args: Any?): Any? = instance.function(name)!!.call(*args).let { if (it.size == 1) it[0] else it.toList() }
        }

        val MODES = listOf("interpreter", "baseline", "compiled", "adaptive")
    }

    @Test
    fun everyShapeOfCall() {
        val expected = ArrayList<Any?>()
        for (mode in MODES) {
            val r = Run(mode)
            val got = ArrayList<Any?>()
            for (round in 0 until 4) for (n in listOf(0, 1, 5, 40)) {
                got.add(r.call("shapes", n))
                got.add(r.call("viaHost", n))
                got.add(r.call("two", n))
                got.add(r.call("mixed", n, 1L shl 40, 0.5f, -2.0))
                got.add(r.call("nine", n, 2, 3, 4, 5, 6, 7, 8, 9))
                got.add(r.call("eight", n, 2, 3, 4, 5, 6, 7, 1))
                got.add(r.call("ref", "r", n))
                got.add(r.call("ackermann", minOf(n, 6)))
                got.add(r.call("leafLoop", n + 1))
                got.add(r.call("fib", minOf(n, 15)))
            }
            got.add(r.sunk)
            if (mode == "interpreter") expected.addAll(got) else assertEquals(expected, got, mode)
        }
    }

    /** The value stack's array, which code calling on it holds, is another after a deep recursion under one of its calls. */
    @Test
    fun theValueStackGrowsUnderACall() {
        for (mode in MODES) for (n in listOf(3, 2500)) {
            val r = Run(mode)
            // nine(n x 8, rec(n)) = n; twice rec(n); two(n) = (n + 1, n * n)
            assertEquals(n + n + (n + 1) + n * n + n, r.call("deep", n), "$mode $n")
            assertEquals(0, r.context.agent.depth, mode)
        }
    }

    @Test
    fun elementsOfTables() {
        for (mode in MODES) {
            val r = Run(mode)
            repeat(4) {
                assertEquals(5, r.call("elem", 0), mode)
                assertEquals(300, r.call("elem", 1), "$mode: the host's, which calls back")
                fun trap(i: Int) = assertThrows(WasmTrap::class.java) { r.call("elem", i) }.message
                assertEquals("uninitialized element", trap(2), mode)
                assertEquals("indirect call type mismatch", trap(3), mode)
                assertEquals("undefined element", trap(4), mode)
                assertEquals("undefined element", trap(-1), mode)
                assertEquals(0, r.context.agent.depth, mode)
            }
        }
    }

    /** A float passed and returned keeps its bits, a NaN's payload where the arithmetic keeps it. */
    @Test
    fun floatsKeepTheirBits() {
        for (mode in MODES) {
            val r = Run(mode)
            for (b in listOf(0, Int.MIN_VALUE, 0x40000000, 0x7F800000, 0x7FC01234, 0xFFC00001.toInt(), 1)) {
                val half = java.lang.Float.floatToRawIntBits(java.lang.Float.intBitsToFloat(b) * 0.5f)
                assertEquals(half, r.call("floats", b), "$mode ${Integer.toHexString(b)}")
            }
        }
    }

    @Test
    fun theCallDepthIsLimited() {
        for (mode in MODES) {
            val r = Run(mode, maxDepth = 500)
            repeat(4) {
                assertEquals(499, r.call("rec", 499), mode)
                assertEquals("call stack exhausted", assertThrows(WasmTrap::class.java) { r.call("rec", 500) }.message, mode)
                assertEquals(0, r.context.agent.depth, mode)
            }
        }
    }

    /** Recursion that never gets deep, and a loop whose work is in a function that calls nothing: the time limit ends both. */
    @Test
    fun callsAreInterrupted() {
        for (mode in MODES) for ((name, n) in listOf("fib" to 60, "leafLoop" to 0)) {
            val r = Run(mode, limit = 200)
            val t = System.nanoTime()
            assertThrows(ExecutionTimeoutException::class.java, { r.call(name, n) }, mode)
            assertTrue((System.nanoTime() - t) / 1e6 < 5000, "$mode $name")
            assertEquals(3, r.call("rec", 3), "$mode: and it goes on")
        }
    }

    /** A thread whose stack holds fewer calls than the limit allows: the trap, and the context goes on. */
    @Test
    fun theThreadsStackRunsOut() {
        for (mode in MODES) {
            var failure: Throwable? = null
            val t = Thread(null, {
                try {
                    val r = Run(mode, maxDepth = 100_000_000)
                    repeat(3) {
                        assertEquals("call stack exhausted", assertThrows(WasmTrap::class.java) { r.call("rec", 50_000_000) }.message, mode)
                        assertEquals(20, r.call("rec", 20), mode)
                        assertEquals(0, r.context.agent.depth, mode)
                    }
                } catch (e: Throwable) {
                    failure = e
                }
            }, "small-stack", 1L shl 20)
            t.start()
            t.join()
            failure?.let { throw it }
        }
    }

    /** A function reached through a table runs with its own instance's globals and memory, in the context of its caller. */
    @Test
    fun aFunctionOfAnotherInstance() {
        // get(d) = global += d; and call(i, d) = table[i](d) of an imported table
        val callee = module(
            types(funcType(listOf(I32), listOf(I32))), funcs(0),
            section(6, vec(listOf(bytes(I32, 1, 0x41, 10, 0x0B)))),
            exports(export("get", ExternKind.FUNC, 0)),
            code(body(listOf(), bytes(0x23, 0, 0x20, 0, 0x6A, 0x24, 0, 0x23, 0, 0x0B))),
        )
        val caller = module(
            types(funcType(listOf(I32), listOf(I32)), funcType(listOf(I32, I32), listOf(I32))),
            section(2, vec(listOf(cat(WasmBytes.name("m"), WasmBytes.name("t"), bytes(1, 0x70, 0, 2)), importFunc("m", "f", 0)))),
            funcs(1),
            exports(export("call", ExternKind.FUNC, 1)),
            code(body(listOf(), bytes(0x20, 1, 0x20, 0, 0x11, 0, 0, 0x41, 1, 0x10, 0, 0x6A, 0x0B))),
        )
        for (mode in listOf(Jit.MODE_INTERPRETER, Jit.MODE_COMPILED)) for (same in listOf(true, false)) {
            fun context() = WasmContext(VmConfig().apply { executionMode = mode; tier2 = true })
            val a = context()
            val m = WasmModule.decode(callee)
            val one = a.instantiate(m)
            val two = (if (same) a else context()).instantiate(m)
            val t = WasmTable(TableType(ValType.FUNCREF, Limits(2, -1)))
            t.elems[0] = one.function("get")
            t.elems[1] = two.function("get")
            val c = a.instantiate(WasmModule.decode(caller)) { _, name -> if (name == "t") t else two.function("get") }
            // (each adds to its own global, 10 at first; the import is the second instance's: + 1)
            val got = listOf(0 to 1, 1 to 5, 0 to 1, 1 to 5).map { (i, d) -> c.function("call")!!.call(i, d)[0] }
            assertEquals(listOf(11 + 11, 16 + 17, 12 + 18, 23 + 24), got, "mode $mode, one context $same")
            assertEquals(0, a.agent.depth)
        }
    }

    @Test
    fun functionsAreCalledWithJvmParameters() {
        assumeTrue(System.getProperty("neonwasm.executionMode").isNullOrEmpty() && !T2.STRESS && System.getProperty("neonjs.jit.splitStress") == null)
        val r = Run("compiled")
        r.call("shapes", 3)
        r.call("deep", 3)
        fun code(name: String) = (r.instance.function(name) as ModuleFunction).let { (it.code.unit.compiled as WasmCode) to it.link!!.entry }
        for ((name, form) in listOf("rec" to (1 or WasmCode.RESULT), "mixed" to (4 or WasmCode.RESULT), "eight" to (8 or WasmCode.RESULT), "shapes" to (1 or WasmCode.RESULT))) {
            val (compiled, entry) = code(name)
            assertEquals(form, compiled.form, name)
            assertSame(compiled, entry, name)
        }
        for (name in listOf("nine", "two", "ref")) {
            val (compiled, entry) = code(name)
            assertEquals(-1, compiled.form, name)
            assertTrue(entry is WasmStub, name)
        }
    }
}
