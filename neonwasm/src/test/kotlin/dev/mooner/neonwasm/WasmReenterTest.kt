package dev.mooner.neonwasm

import dev.mooner.neonjs.jit.Jit
import dev.mooner.neonjs.jit.VmDeopt
import dev.mooner.neonjs.jit.opt.T2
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
import dev.mooner.neonwasm.WasmBytes.module
import dev.mooner.neonwasm.WasmBytes.types
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Loops that leave a function's code and enter it again at once (T2.REENTER), as they do on ART: WasmRt.reenter. */
class WasmReenterTest {
    private companion object {
        const val EXTERNREF = 0x6F
        const val HELPER = 0
        const val REC = 6
        const val DEEP = 9

        /** The end of a loop that runs until local [n] is 0. */
        fun turn(n: Int) = bytes(0x20, n, 0x41, 1, 0x6B, 0x22, n, 0x0D, 0, 0x0B)

        val names = listOf("helper", "calls", "mixed", "nine", "two", "ref", "rec", "trap", "tail", "deep")
        val module: ByteArray = module(
            types(
                funcType(listOf(I32), listOf(I32)), // 0
                funcType(listOf(I32, I64, F32, F64), listOf(F64)), // 1
                funcType(List(9) { I32 }, listOf(I32)), // 2: more than JVM parameters are used for
                funcType(listOf(I32), listOf(I32, I64)), // 3: two results
                funcType(listOf(EXTERNREF, I32), listOf(EXTERNREF)), // 4
            ),
            funcs(0, 0, 1, 2, 3, 4, 0, 0, 0, 0),
            exports(*names.mapIndexed { k, n -> export(n, ExternKind.FUNC, k) }.toTypedArray()),
            code(
                // helper(x) = x * x ^ 5
                body(listOf(), bytes(0x20, 0, 0x20, 0, 0x6C, 0x41, 5, 0x73, 0x0B)),
                // calls(n): the sum of helper(n), helper(n - 1), ... helper(1)
                body(listOf(1 to I32), bytes(0x03, 0x40, 0x20, 1, 0x20, 0, 0x10, HELPER, 0x6A, 0x21, 1) + turn(0) + bytes(0x20, 1, 0x0B)),
                // mixed(a, b, c, d): in a turns of 3 turns, b = b * 3 + a, c = c / 2 + 1, d += c; d + b (a local that nothing reads)
                body(listOf(1 to I32, 1 to I64), bytes(
                    0x20, 1, 0x21, 5, 0x03, 0x40, 0x41, 3, 0x21, 4, 0x03, 0x40,
                    0x20, 1, 0x42, 3, 0x7E, 0x20, 0, 0xAC, 0x7C, 0x21, 1,
                    0x20, 2, 0x43, 0, 0, 0, 0x3F, 0x94, 0x43, 0, 0, 0x80, 0x3F, 0x92, 0x21, 2,
                    0x20, 3, 0x20, 2, 0xBB, 0xA0, 0x21, 3,
                ) + turn(4) + turn(0) + bytes(0x20, 3, 0x20, 1, 0xB9, 0xA0, 0x0B)),
                // nine(a...): i turns of a = a * 31 + b + h
                body(listOf(), bytes(0x03, 0x40, 0x20, 0, 0x41, 31, 0x6C, 0x20, 1, 0x6A, 0x20, 7, 0x6A, 0x21, 0) + turn(8) + bytes(0x20, 0, 0x0B)),
                // two(n) = (0, s), n turns of s = s * 7 + n
                body(listOf(1 to I64), bytes(0x03, 0x40, 0x20, 1, 0x42, 7, 0x7E, 0x20, 0, 0xAC, 0x7C, 0x21, 1) + turn(0) + bytes(0x20, 0, 0x20, 1, 0x0B)),
                // ref(r, n) = r, through another local at each turn
                body(listOf(1 to EXTERNREF), bytes(0x03, 0x40, 0x20, 0, 0x21, 2, 0x20, 2, 0x21, 0) + turn(1) + bytes(0x20, 2, 0x0B)),
                // rec(n) = n == 0 ? 1 : 3 turns of s += rec(n - 1)
                body(listOf(2 to I32), bytes(
                    0x20, 0, 0x45, 0x04, 0x40, 0x41, 1, 0x0F, 0x0B, 0x41, 3, 0x21, 1,
                    0x03, 0x40, 0x20, 2, 0x20, 0, 0x41, 1, 0x6B, 0x10, REC, 0x6A, 0x21, 2,
                ) + turn(1) + bytes(0x20, 2, 0x0B)),
                // trap(n): n turns of s += 60 / (n - 1), whose last divides by 0
                body(listOf(1 to I32), bytes(0x03, 0x40, 0x20, 1, 0x41, 60, 0x20, 0, 0x41, 1, 0x6B, 0x6D, 0x6A, 0x21, 1) + turn(0) + bytes(0x20, 1, 0x0B)),
                // tail(n) = helper(n + (n - 1) + ... + 1), a tail call
                body(listOf(1 to I32), bytes(0x03, 0x40, 0x20, 1, 0x20, 0, 0x6A, 0x21, 1) + turn(0) + bytes(0x20, 1, 0x12, HELPER, 0x0B)),
                // deep(n) = n == 0 ? 0 : deep(n - 1) + 1
                body(listOf(), bytes(0x20, 0, 0x45, 0x04, 0x7F, 0x41, 0, 0x05, 0x20, 0, 0x41, 1, 0x6B, 0x10, DEEP, 0x41, 1, 0x6A, 0x0B, 0x0B)),
            ),
        )
    }

    /** What the functions give, and how deep calls may go after each: an activation leaves the depth as it found it. */
    private fun results(mode: Int, tier: Boolean): List<String> {
        val config = VmConfig().apply {
            executionMode = mode
            tier2 = tier
            jitThreshold = 2
            backgroundJit = false
            maxCallDepth = 60
        }
        val inst = WasmContext(config).instantiate(WasmModule.decode(module)) { _, _ -> null }
        val out = ArrayList<String>()
        fun call(f: String, vararg args: Any?) {
            val r = try {
                inst.function(f)!!.call(*args).joinToString()
            } catch (e: WasmTrap) {
                "trap: ${e.message}"
            }
            out.add("$f(${args.joinToString()}) = $r")
        }
        for (n in listOf(1, 2, 7, 5000)) {
            call("calls", n)
            call("mixed", n, 12345678901L, 0.75f, -2.5)
            call("nine", 1, 2, 3, 4, 5, 6, 7, 8, n)
            call("two", n)
            call("ref", "r$n", n)
            call("trap", n)
            call("tail", n)
            call("rec", minOf(n, 7))
            for (d in 57..61) call("deep", d)
        }
        call("rec", 60)
        call("calls", 3)
        return out
    }

    @Test
    fun loopsEnteredAgainGiveTheSame() {
        val saved = T2.REENTER_STRESS
        try {
            // (from the start: with -Dneonwasm.executionMode=compiled these compile too, classes the runs after them take)
            T2.REENTER_STRESS = 1
            val expected = results(Jit.MODE_INTERPRETER, false)
            assertTrue(expected.any { it.startsWith("deep") && "trap" in it } && expected.any { it.startsWith("deep") && "trap" !in it }, expected.toString())
            for (stress in listOf(1, 2, 3)) for (mode in listOf(Jit.MODE_COMPILED, Jit.MODE_ADAPTIVE)) for (tier in listOf(true, false)) {
                T2.REENTER_STRESS = stress
                val before = VmDeopt.reentries.get()
                assertEquals(expected, results(mode, tier), "one turn in $stress, mode $mode, tier2 $tier")
                val n = VmDeopt.reentries.get() - before
                assertTrue(n > 25_000 / stress || System.getProperty("neonwasm.executionMode") == "interpreter", "entered again $n times")
            }
        } finally {
            T2.REENTER_STRESS = saved
        }
    }
}
